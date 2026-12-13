package com.github.tvbox.osc.util;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Connection;
import okhttp3.EventListener;
import okhttp3.Handshake;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;

/** Read-only OkHttp phase timings. Logs only a one-way URL fingerprint and transport metadata. */
public final class PlaybackHttpEventListener extends EventListener {
    public static final Factory FACTORY = PlaybackHttpEventListener::new;

    private final String requestId = PlaybackObservation.newId("http");
    private final long callStartedNs = PlaybackTraceLog.nowNs();
    private final String urlHash;
    private long phaseStartedNs;
    private long connectStartedNs;

    private PlaybackHttpEventListener(Call call) {
        Request request = call.request();
        this.urlHash = PlaybackObservation.hashUrl(request.url().toString());
    }

    private void emit(String event, long phaseNs, String extra) {
        long nowNs = PlaybackTraceLog.nowNs();
        PlaybackPerfLog.event("http_phase",
                "requestId=" + requestId
                        + ",urlHash=" + urlHash
                        + ",event=" + event
                        + ",elapsedNs=" + nowNs
                        + ",callStartedNs=" + callStartedNs
                        + ",callElapsedNs=" + Math.max(0L, nowNs - callStartedNs)
                        + ",elapsedMs=" + TimeUnit.NANOSECONDS.toMillis(Math.max(0L, nowNs - callStartedNs))
                        + ",phaseNs=" + Math.max(0L, phaseNs)
                        + ",phaseMs=" + TimeUnit.NANOSECONDS.toMillis(Math.max(0L, phaseNs))
                        + (extra == null || extra.isEmpty() ? "" : "," + extra)
                        + ",thread=" + PlaybackObservation.threadName());
    }

    @Override public void callStart(Call call) { emit("call_start", 0L, ""); }
    @Override public void dnsStart(Call call, String domainName) { phaseStartedNs = PlaybackTraceLog.nowNs(); emit("dns_start", 0L, ""); }
    @Override public void dnsEnd(Call call, String domainName, List<InetAddress> inetAddressList) {
        long d = PlaybackTraceLog.nowNs() - phaseStartedNs; emit("dns_end", d, "addressCount=" + (inetAddressList == null ? 0 : inetAddressList.size()));
    }
    @Override public void connectStart(Call call, InetSocketAddress address, Proxy proxy) {
        connectStartedNs = PlaybackTraceLog.nowNs(); emit("connect_start", 0L, "proxy=" + (proxy == null ? "none" : proxy.type()));
    }
    @Override public void secureConnectStart(Call call) { phaseStartedNs = PlaybackTraceLog.nowNs(); emit("tls_start", 0L, ""); }
    @Override public void secureConnectEnd(Call call, Handshake handshake) {
        long d = PlaybackTraceLog.nowNs() - phaseStartedNs; emit("tls_end", d, "tls=" + (handshake == null ? "none" : handshake.tlsVersion()));
    }
    @Override public void connectEnd(Call call, InetSocketAddress address, Proxy proxy, Protocol protocol) {
        long d = connectStartedNs == 0L ? 0L : PlaybackTraceLog.nowNs() - connectStartedNs; emit("connect_end", d, "protocol=" + protocol);
    }
    @Override public void connectionAcquired(Call call, Connection connection) {
        emit("connection_acquired", 0L,
                "protocol=" + (connection == null ? "unknown" : connection.protocol())
                        + ",connectionReused=" + (connectStartedNs == 0L));
    }
    @Override public void requestHeadersStart(Call call) { phaseStartedNs = PlaybackTraceLog.nowNs(); emit("request_headers_start", 0L, ""); }
    @Override public void requestHeadersEnd(Call call, Request request) {
        long d = PlaybackTraceLog.nowNs() - phaseStartedNs; emit("request_headers_end", d, "");
    }
    @Override public void responseHeadersStart(Call call) { phaseStartedNs = PlaybackTraceLog.nowNs(); emit("response_headers_start", 0L, ""); }
    @Override public void responseHeadersEnd(Call call, Response response) {
        long d = PlaybackTraceLog.nowNs() - phaseStartedNs; emit("response_headers_end", d, "http=" + response.code());
    }
    @Override public void responseBodyStart(Call call) { phaseStartedNs = PlaybackTraceLog.nowNs(); emit("response_body_start", 0L, ""); }
    @Override public void responseBodyEnd(Call call, long byteCount) {
        long d = PlaybackTraceLog.nowNs() - phaseStartedNs; emit("response_body_end", d, "bytes=" + byteCount);
    }
    @Override public void callEnd(Call call) { emit("call_end", 0L, ""); }
    @Override public void callFailed(Call call, IOException ioe) {
        emit("call_failed", 0L, "error=" + (ioe == null ? "unknown" : ioe.getClass().getSimpleName()));
    }
}
