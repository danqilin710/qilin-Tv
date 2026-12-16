package com.github.tvbox.osc.util.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.Call;
import okhttp3.Connection;
import okhttp3.Dns;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * PublicNetworkDns 与 FakeIpFallbackInterceptor 单元测试。
 */
public class PublicNetworkDnsTest {

    @Test
    public void normalPublicIpAndLocalOrGithubHostsNeverCallDoh() throws Exception {
        AtomicInteger dohCalls = new AtomicInteger(0);
        Dns sysDns = host -> {
            if ("github.com".equals(host) || "nas.local".equals(host) || "localhost".equals(host)) {
                return Collections.singletonList(InetAddress.getByName("198.18.0.5"));
            }
            return Collections.singletonList(InetAddress.getByName("114.114.114.114"));
        };
        PublicNetworkDns.DohResolver doh = host -> {
            dohCalls.incrementAndGet();
            return Collections.singletonList(InetAddress.getByName("1.2.3.4"));
        };

        PublicNetworkDns dns = new PublicNetworkDns(sysDns, doh, doh, System::currentTimeMillis);
        // 普通宽带公网 IP：0 次 DoH
        assertEquals("114.114.114.114", dns.lookup("cdn.example.com").get(0).getHostAddress());
        // 内网/本地/GitHub 域：即便系统返回 FakeIP 也跳过 DoH
        assertEquals("198.18.0.5", dns.lookup("localhost").get(0).getHostAddress());
        assertEquals("198.18.0.5", dns.lookup("nas.local").get(0).getHostAddress());
        assertEquals("198.18.0.5", dns.lookup("github.com").get(0).getHostAddress());
        assertEquals(0, dohCalls.get());
    }

    @Test
    public void fakeIpTriggersPrimaryThenBackupDohAndCachesFor5Minutes() throws Exception {
        AtomicLong now = new AtomicLong(1_000_000L);
        AtomicInteger primaryCalls = new AtomicInteger(0);
        AtomicInteger backupCalls = new AtomicInteger(0);

        Dns sysDns = host -> Collections.singletonList(InetAddress.getByName("198.18.0.1"));
        PublicNetworkDns.DohResolver primary = host -> {
            if (primaryCalls.incrementAndGet() == 1) {
                throw new IOException("ali timeout");
            }
            return Collections.singletonList(InetAddress.getByName("203.0.113.10"));
        };
        PublicNetworkDns.DohResolver backup = host -> {
            backupCalls.incrementAndGet();
            return Arrays.asList(
                    InetAddress.getByName("127.0.0.2"), // 应被过滤
                    InetAddress.getByName("198.19.0.1"), // FakeIP 应被过滤
                    InetAddress.getByName("203.0.113.20")
            );
        };

        PublicNetworkDns dns = new PublicNetworkDns(sysDns, primary, backup, now::get);

        // 首次：主 DoH 失败，自动切备 DoH，并过滤掉 127.0.0.2 与 198.19.0.1
        List<InetAddress> first = dns.lookup("vod.cdn.cn");
        assertEquals(1, first.size());
        assertEquals("203.0.113.20", first.get(0).getHostAddress());
        assertEquals(1, primaryCalls.get());
        assertEquals(1, backupCalls.get());
        assertTrue(dns.wasBypassedRecently("vod.cdn.cn"));

        // 5 分钟内命中缓存，不再发 DoH
        now.addAndGet(60_000L);
        List<InetAddress> cached = dns.lookup("vod.cdn.cn");
        assertEquals("203.0.113.20", cached.get(0).getHostAddress());
        assertEquals(1, primaryCalls.get());
        assertEquals(1, backupCalls.get());

        // 超过 5 分钟缓存过期，重新请求主 DoH 成功
        now.addAndGet(PublicNetworkDns.CACHE_TTL_MS);
        List<InetAddress> refreshed = dns.lookup("vod.cdn.cn");
        assertEquals("203.0.113.10", refreshed.get(0).getHostAddress());
        assertEquals(2, primaryCalls.get());
    }

    @Test
    public void primaryAndBackupFailuresFallBackToSystemDnsExactlyOnce() throws Exception {
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger backupCalls = new AtomicInteger();
        Dns systemDns = host -> Collections.singletonList(InetAddress.getByName("198.18.0.9"));
        PublicNetworkDns.DohResolver primary = host -> {
            primaryCalls.incrementAndGet();
            throw new IOException("injected primary TLS identity failure");
        };
        PublicNetworkDns.DohResolver backup = host -> {
            backupCalls.incrementAndGet();
            throw new IOException("injected backup TLS identity failure");
        };

        PublicNetworkDns dns = new PublicNetworkDns(systemDns, primary, backup, System::currentTimeMillis);
        List<InetAddress> result = dns.lookup("fallback.example");

        assertEquals(1, result.size());
        assertEquals("198.18.0.9", result.get(0).getHostAddress());
        assertEquals(1, primaryCalls.get());
        assertEquals(1, backupCalls.get());
        assertFalse(dns.wasBypassedRecently("fallback.example"));
    }

    @Test
    public void invalidDohAnswersFallBackToSystemDnsSafely() throws Exception {
        Dns sysDns = host -> Collections.singletonList(InetAddress.getByName("198.18.0.9"));
        PublicNetworkDns.DohResolver badDoh = host -> Arrays.asList(
                InetAddress.getByName("0.0.0.0"),
                InetAddress.getByName("127.0.0.2"),
                InetAddress.getByName("198.18.1.1")
        );
        PublicNetworkDns dns = new PublicNetworkDns(sysDns, badDoh, null, System::currentTimeMillis);
        List<InetAddress> res = dns.lookup("private.corp.example");
        assertEquals("198.18.0.9", res.get(0).getHostAddress());
        assertFalse(dns.wasBypassedRecently("private.corp.example"));
    }

    @Test
    public void fallbackInterceptorMarksHostFor30MinAndRetriesOnce() throws Exception {
        AtomicLong now = new AtomicLong(5_000_000L);
        Dns sysDns = host -> Collections.singletonList(InetAddress.getByName("198.18.0.2"));
        PublicNetworkDns.DohResolver doh = host -> Collections.singletonList(InetAddress.getByName("203.0.113.55"));
        PublicNetworkDns dns = new PublicNetworkDns(sysDns, doh, null, now::get);

        // 先触发一次 FakeIP 绕过
        assertEquals("203.0.113.55", dns.lookup("overseas.video.example").get(0).getHostAddress());
        assertTrue(dns.wasBypassedRecently("overseas.video.example"));

        FakeIpFallbackInterceptor interceptor = new FakeIpFallbackInterceptor(dns);
        final AtomicInteger attempts = new AtomicInteger(0);
        final Request req = new Request.Builder().url("https://overseas.video.example/index.m3u8").build();

        Response resp = interceptor.intercept(new FakeChain(req) {
            @Override
            public Response proceed(Request request) throws IOException {
                if (attempts.incrementAndGet() == 1) {
                    throw new IOException("connect timed out");
                }
                return new Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(ResponseBody.create(MediaType.get("text/plain"), "ok"))
                        .build();
            }
        });

        assertEquals(200, resp.code());
        assertEquals(2, attempts.get());
        assertTrue(dns.isFallbackToSystem("overseas.video.example"));

        // 30 分钟内直走系统 DNS（返回 FakeIP 走旁路由代理）
        assertEquals("198.18.0.2", dns.lookup("overseas.video.example").get(0).getHostAddress());
        // 30 分钟后自动恢复检测
        now.addAndGet(PublicNetworkDns.FALLBACK_TTL_MS + 1);
        assertFalse(dns.isFallbackToSystem("overseas.video.example"));
    }

    private abstract static class FakeChain implements Interceptor.Chain {
        private final Request req;
        private final Call fakeCall = new okhttp3.OkHttpClient().newCall(
                new Request.Builder().url("https://example.com/").build());

        FakeChain(Request req) {
            this.req = req;
        }

        @Override public Request request() { return req; }
        @Override public Connection connection() { return null; }
        @Override public Call call() { return fakeCall; }
        @Override public int connectTimeoutMillis() { return 1000; }
        @Override public Interceptor.Chain withConnectTimeout(int timeout, java.util.concurrent.TimeUnit unit) { return this; }
        @Override public int readTimeoutMillis() { return 1000; }
        @Override public Interceptor.Chain withReadTimeout(int timeout, java.util.concurrent.TimeUnit unit) { return this; }
        @Override public int writeTimeoutMillis() { return 1000; }
        @Override public Interceptor.Chain withWriteTimeout(int timeout, java.util.concurrent.TimeUnit unit) { return this; }
    }
}
