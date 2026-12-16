package com.github.tvbox.osc.util.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;
import org.junit.Test;

/**
 * Network integration tests. These tests use real public DoH endpoints and a
 * default OkHttp TLS configuration; they do not call the app's production
 * createDefault() method or alter production DNS behavior.
 */
public class RealDohIntegrationTest {
    private static final String ALI_URL = "https://dns.alidns.com/dns-query";
    private static final String ALI_IP = "223.5.5.5";
    private static final String TENCENT_URL = "https://doh.pub/dns-query";
    private static final String TENCENT_IP = "1.12.12.12";

    private static OkHttpClient secureClient(long timeoutMs) {
        return new OkHttpClient.Builder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build();
    }

    private static DnsOverHttps doh(String url, String bootstrapIp, long timeoutMs) throws Exception {
        return new DnsOverHttps.Builder()
                .client(secureClient(timeoutMs))
                .url(HttpUrl.get(url))
                .bootstrapDnsHosts(InetAddress.getByName(bootstrapIp))
                .includeIPv6(false)
                .build();
    }

    private static void assertPublicAnswers(List<InetAddress> addresses) {
        assertNotNull("DoH returned null", addresses);
        assertFalse("DoH returned no addresses", addresses.isEmpty());
        for (InetAddress address : addresses) {
            assertFalse("DoH returned FakeIP: " + address, PublicNetworkDns.isFakeIp(address));
            assertFalse("DoH returned loopback: " + address, address.isLoopbackAddress());
            assertFalse("DoH returned unspecified address: " + address, address.isAnyLocalAddress());
        }
    }

    private static boolean hasTimeoutCause(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof SocketTimeoutException) return true;
        }
        return false;
    }

    @Test
    public void realAliDohUsesValidHostnameTlsAndReturnsAddresses() throws Exception {
        assertPublicAnswers(doh(ALI_URL, ALI_IP, 4000).lookup("example.com"));
    }

    @Test
    public void realTencentDohUsesValidHostnameTlsAndReturnsAddresses() throws Exception {
        assertPublicAnswers(doh(TENCENT_URL, TENCENT_IP, 4000).lookup("example.com"));
    }

    @Test
    public void mismatchedHostnameTlsIdentityIsRejected() throws Exception {
        // A deliberately unrelated hostname is bootstrapped to the real Ali DNS IP.
        // The server certificate must not be accepted for this hostname.
        DnsOverHttps mismatchedIdentity = doh("https://not-the-doh-host.invalid/dns-query", ALI_IP, 2500);
        try {
            mismatchedIdentity.lookup("example.com");
            fail("TLS hostname verification unexpectedly accepted an unrelated hostname");
        } catch (IOException expected) {
            // Expected: the endpoint certificate is not valid for the IP literal.
        }
    }

    @Test
    public void actualTlsHandshakeTimeoutIsBounded() throws Exception {
        final CountDownLatch accepted = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread peer = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    accepted.countDown();
                    Thread.sleep(1800);
                } catch (Exception ignored) {
                }
            }, "qilin-doh-timeout-peer");
            peer.setDaemon(true);
            peer.start();

            String url = "https://timeout.test:" + server.getLocalPort() + "/dns-query";
            DnsOverHttps timeoutDoh = doh(url, "127.0.0.1", 500);
            long started = System.nanoTime();
            try {
                timeoutDoh.lookup("example.com");
                fail("Expected TLS handshake/read timeout");
            } catch (IOException expected) {
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertTrue("Expected a socket timeout, got: " + expected, hasTimeoutCause(expected));
                assertTrue("Timeout exceeded configured bound: " + elapsedMs + "ms", elapsedMs < 3000);
                assertTrue("Local TLS peer was not reached", accepted.await(1, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    public void primaryTlsFailureFallsBackToRealBackupDoh() throws Exception {
        Dns systemFakeIp = host -> Collections.singletonList(InetAddress.getByName("198.18.0.7"));
        DnsOverHttps badPrimary = doh("https://not-the-doh-host.invalid/dns-query", ALI_IP, 2500);
        DnsOverHttps realBackup = doh(TENCENT_URL, TENCENT_IP, 4000);

        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger backupCalls = new AtomicInteger();
        PublicNetworkDns.DohResolver primary = host -> {
            primaryCalls.incrementAndGet();
            return badPrimary.lookup(host);
        };
        PublicNetworkDns.DohResolver backup = host -> {
            backupCalls.incrementAndGet();
            return realBackup.lookup(host);
        };
        PublicNetworkDns dns = new PublicNetworkDns(
                systemFakeIp, primary, backup, System::currentTimeMillis
        );

        List<InetAddress> result = dns.lookup("example.com");
        assertPublicAnswers(result);
        assertEquals(1, primaryCalls.get());
        assertEquals("Real backup DoH was not invoked after primary TLS failure", 1, backupCalls.get());
        assertTrue("Successful backup result was not marked as DoH bypass", dns.wasBypassedRecently("example.com"));
    }

    @Test
    public void bothDohFailuresFallBackToSystemDnsResult() throws Exception {
        Dns systemFakeIp = host -> Collections.singletonList(InetAddress.getByName("198.18.0.9"));
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger backupCalls = new AtomicInteger();
        PublicNetworkDns.DohResolver primary = host -> {
            primaryCalls.incrementAndGet();
            throw new SocketTimeoutException("injected primary endpoint timeout");
        };
        PublicNetworkDns.DohResolver backup = host -> {
            backupCalls.incrementAndGet();
            throw new SocketTimeoutException("injected backup endpoint timeout");
        };
        PublicNetworkDns dns = new PublicNetworkDns(systemFakeIp, primary, backup, System::currentTimeMillis);

        List<InetAddress> result = dns.lookup("example.com");
        assertTrue("System DNS fallback result missing", result != null && result.size() == 1);
        assertTrue("Expected original system FakeIP fallback", PublicNetworkDns.isFakeIp(result.get(0)));
        assertEquals(1, primaryCalls.get());
        assertEquals(1, backupCalls.get());
        assertFalse("Failed DoH must not be marked as bypassed", dns.wasBypassedRecently("example.com"));
    }
}
