package com.github.catvod.net;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.junit.Test;

/** Deterministic local TLS tests; no public network endpoints are used. */
public class LocalTlsIdentityTest {

    @Test
    public void trustedCertificateWithMismatchedHostnameIsRejected() throws Exception {
        HeldCertificate certificate = new HeldCertificate.Builder()
                .addSubjectAlternativeName("localhost")
                .build();
        HandshakeCertificates serverTls = new HandshakeCertificates.Builder()
                .heldCertificate(certificate)
                .build();
        HandshakeCertificates clientTrust = new HandshakeCertificates.Builder()
                .addTrustedCertificate(certificate.certificate())
                .build();

        try (MockWebServer server = new MockWebServer()) {
            server.useHttps(serverTls.sslSocketFactory(), false);
            server.enqueue(new MockResponse().setBody("must not be received"));
            server.start();

            OkHttpClient client = new OkHttpClient.Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager())
                    .dns(hostname -> Collections.singletonList(InetAddress.getByName("127.0.0.1")))
                    // Deliberately retain OkHttp's default hostname verifier.
                    .build();

            Request request = new Request.Builder()
                    .url(server.url("/identity").newBuilder()
                            .host("wrong-host.test")
                            .build())
                    .build();

            try (Response ignored = client.newCall(request).execute()) {
                fail("A trusted certificate for localhost must not authenticate wrong-host.test");
            } catch (SSLPeerUnverifiedException expected) {
                // Certificate trust succeeds; the independent hostname check must reject it.
                assertTrue(expected.getMessage().contains("wrong-host.test"));
            }
        }
    }

    @Test
    public void tlsHandshakeThatReceivesNoServerHelloTimesOutWithinBound() throws Exception {
        final CountDownLatch accepted = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread peer = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    accepted.countDown();
                    // Accept the TCP connection but deliberately never send a TLS ServerHello.
                    Thread.sleep(1800);
                } catch (Exception ignored) {
                }
            }, "qilin-local-tls-timeout-peer");
            peer.setDaemon(true);
            peer.start();

            OkHttpClient client = new OkHttpClient.Builder()
                    .connectTimeout(700, TimeUnit.MILLISECONDS)
                    .readTimeout(700, TimeUnit.MILLISECONDS)
                    .writeTimeout(700, TimeUnit.MILLISECONDS)
                    .retryOnConnectionFailure(false)
                    .dns(hostname -> Collections.singletonList(InetAddress.getByName("127.0.0.1")))
                    .build();
            Request request = new Request.Builder()
                    .url("https://timeout.test:" + server.getLocalPort() + "/")
                    .build();

            long started = System.nanoTime();
            try (Response ignored = client.newCall(request).execute()) {
                fail("TLS handshake must time out when the peer never sends ServerHello");
            } catch (IOException expected) {
                assertTrue("Local peer was not reached", accepted.await(1, TimeUnit.SECONDS));
                assertTrue("Expected a socket timeout in the cause chain: " + expected,
                        hasTimeoutCause(expected));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertTrue("Handshake timeout exceeded bound: " + elapsedMs + "ms", elapsedMs < 2500);
            }
        }
    }

    private static boolean hasTimeoutCause(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof java.net.SocketTimeoutException) return true;
        }
        return false;
    }
}
