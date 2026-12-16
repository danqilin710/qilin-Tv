package com.github.tvbox.osc.util;

import android.util.Log;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.UnknownHostException;
import java.util.List;

import okhttp3.Call;
import okhttp3.Connection;
import okhttp3.EventListener;
import okhttp3.Handshake;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Opt-in-by-construction diagnostics for the Exo OkHttp transport.
 *
 * Logs only host, phase timings, response metadata and exception classes.
 * It deliberately does not log URL paths/queries, headers, cookies, tokens,
 * response bodies or resolved IP addresses.
 */
final class ExoNetworkEventListener extends EventListener {
    private static final String TAG = "QILIN_EXO_NET";

    static final Factory FACTORY = new Factory() {
        @Override
        public EventListener create(Call call) {
            return new ExoNetworkEventListener(call.request());
        }
    };

    private final String host;
    private final long startedAtNanos = System.nanoTime();
    private long phaseStartedAtNanos;
    private String phase = "CALL";

    private ExoNetworkEventListener(Request request) {
        this.host = request.url().host();
    }

    private long elapsedMs() {
        return (System.nanoTime() - startedAtNanos) / 1_000_000L;
    }

    private long phaseMs() {
        return phaseStartedAtNanos == 0L
                ? -1L
                : (System.nanoTime() - phaseStartedAtNanos) / 1_000_000L;
    }

    private void mark(String nextPhase) {
        phase = nextPhase;
        phaseStartedAtNanos = System.nanoTime();
    }

    private void log(String event, String details) {
        Log.i(TAG, "event=" + event
                + " host=" + host
                + " elapsedMs=" + elapsedMs()
                + " phase=" + phase
                + (details == null || details.isEmpty() ? "" : " " + details));
    }

    @Override
    public void callStart(Call call) {
        mark("CALL");
        log("call_start", "");
    }

    @Override
    public void dnsStart(Call call, String domainName) {
        mark("DNS");
        log("dns_start", "domain=" + domainName);
    }

    @Override
    public void dnsEnd(Call call, String domainName, List<InetAddress> addresses) {
        int ipv4 = 0;
        int ipv6 = 0;
        for (InetAddress address : addresses) {
            if (address instanceof Inet4Address) ipv4++;
            else if (address instanceof Inet6Address) ipv6++;
        }
        log("dns_end", "durationMs=" + phaseMs()
                + " addressCount=" + addresses.size()
                + " ipv4=" + ipv4 + " ipv6=" + ipv6);
    }

    @Override
    public void dnsFailed(Call call, String domainName, UnknownHostException ioe) {
        log("dns_failed", "durationMs=" + phaseMs()
                + " error=" + ioe.getClass().getSimpleName());
    }

    @Override
    public void connectStart(Call call, InetSocketAddress address, Proxy proxy) {
        mark("TCP_CONNECT");
        log("connect_start", "port=" + address.getPort()
                + " proxy=" + proxy.type());
    }

    @Override
    public void connectEnd(Call call, InetSocketAddress address, Proxy proxy, Protocol protocol) {
        log("connect_end", "durationMs=" + phaseMs()
                + " protocol=" + protocol);
    }

    @Override
    public void connectFailed(Call call, InetSocketAddress address, Proxy proxy,
                              Protocol protocol, IOException ioe) {
        log("connect_failed", "durationMs=" + phaseMs()
                + " error=" + ioe.getClass().getSimpleName());
    }

    @Override
    public void secureConnectStart(Call call) {
        mark("TLS_HANDSHAKE");
        log("tls_start", "");
    }

    @Override
    public void secureConnectEnd(Call call, Handshake handshake) {
        String tls = handshake == null ? "unknown" : handshake.tlsVersion().javaName();
        String cipher = handshake == null ? "unknown" : handshake.cipherSuite().javaName();
        log("tls_end", "durationMs=" + phaseMs()
                + " tlsVersion=" + tls + " cipher=" + cipher);
    }

    @Override
    public void requestHeadersStart(Call call) {
        mark("HTTP_REQUEST");
        log("request_headers_start", "");
    }

    @Override
    public void requestHeadersEnd(Call call, Request request) {
        log("request_headers_end", "method=" + request.method());
    }

    @Override
    public void responseHeadersStart(Call call) {
        mark("HTTP_RESPONSE");
        log("response_headers_start", "");
    }

    @Override
    public void responseHeadersEnd(Call call, Response response) {
        int redirects = 0;
        Response prior = response.priorResponse();
        while (prior != null) {
            redirects++;
            prior = prior.priorResponse();
        }
        String contentType = response.header("Content-Type", "unknown");
        String contentLength = response.header("Content-Length", "unknown");
        log("response_headers_end", "durationMs=" + phaseMs()
                + " code=" + response.code()
                + " protocol=" + response.protocol()
                + " finalHost=" + response.request().url().host()
                + " redirects=" + redirects
                + " contentType=" + contentType
                + " contentLength=" + contentLength);
    }

    @Override
    public void responseBodyStart(Call call) {
        mark("MEDIA_BODY");
        log("response_body_start", "timeToBodyMs=" + elapsedMs());
    }

    @Override
    public void responseBodyEnd(Call call, long byteCount) {
        log("response_body_end", "durationMs=" + phaseMs()
                + " bytes=" + byteCount);
    }

    @Override
    public void responseFailed(Call call, IOException ioe) {
        log("response_failed", "error=" + ioe.getClass().getSimpleName());
    }

    @Override
    public void callEnd(Call call) {
        log("call_end", "totalMs=" + elapsedMs());
    }

    @Override
    public void callFailed(Call call, IOException ioe) {
        log("call_failed", "failedAt=" + phase
                + " error=" + ioe.getClass().getSimpleName()
                + " totalMs=" + elapsedMs());
    }

    @Override
    public void canceled(Call call) {
        log("call_canceled", "totalMs=" + elapsedMs());
    }
}
