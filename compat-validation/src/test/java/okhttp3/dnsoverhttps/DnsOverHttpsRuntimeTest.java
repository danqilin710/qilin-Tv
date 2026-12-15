package okhttp3.dnsoverhttps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;
import okio.Source;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class DnsOverHttpsRuntimeTest {
    private MockWebServer server;
    private AtomicBoolean responseBodyClosed;
    private Dns systemDns;

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        responseBodyClosed = new AtomicBoolean(false);
        systemDns = hostname -> {
            if ("localhost".equals(hostname)) return Dns.SYSTEM.lookup(hostname);
            return Collections.singletonList(InetAddress.getByName("203.0.113.7"));
        };
    }

    @After
    public void tearDown() throws Exception {
        if (server != null) server.shutdown();
    }

    @Test
    public void getLookupDecodesARecordAndClosesResponseBody() throws Exception {
        server.enqueue(dnsResponse(1, new byte[] {(byte) 203, 0, 113, 9}));

        DnsOverHttps doh = newBuilder(false).build();
        List<InetAddress> result = doh.lookup("video.example.com");

        assertEquals(1, result.size());
        assertEquals("203.0.113.9", result.get(0).getHostAddress());

        RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals("GET", request.getMethod());
        assertEquals(DnsOverHttps.DNS_MESSAGE.toString(), request.getHeader("Accept"));
        assertNotNull(request.getRequestUrl().queryParameter("dns"));
        assertTrue("DoH response body must be closed", responseBodyClosed.get());
    }

    @Test
    public void lookupIncludesAAndAaaaWhenIpv6Enabled() throws Exception {
        server.enqueue(dnsResponse(1, new byte[] {(byte) 198, 51, 100, 4}));
        server.enqueue(dnsResponse(28, new byte[] {
                0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0,
                0, 0, 0, 0, 0, 0, 0, 4
        }));

        DnsOverHttps doh = newBuilder(true).build();
        List<InetAddress> result = doh.lookup("dual.example.com");

        assertEquals(2, result.size());
        assertEquals(2, server.getRequestCount());
        assertTrue(result.stream().anyMatch(a -> a.getAddress().length == 4));
        assertTrue(result.stream().anyMatch(a -> a.getAddress().length == 16));
    }

    @Test
    public void httpErrorFallsBackToSystemDnsAndClosesBody() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(503).setBody("temporarily unavailable"));

        DnsOverHttps doh = newBuilder(false).build();
        List<InetAddress> result = doh.lookup("localhost");

        assertFalse("system DNS fallback should return addresses", result.isEmpty());
        for (InetAddress address : result) {\n            assertTrue("system DNS fallback should resolve localhost", address.isLoopbackAddress());\n        }
        assertTrue("error response body must be closed", responseBodyClosed.get());
    }

    @Test
    public void postModeSendsDnsMessageInRequestBody() throws Exception {
        server.enqueue(dnsResponse(1, new byte[] {(byte) 192, 0, 2, 11}));

        DnsOverHttps doh = newBuilder(false).post(true).build();
        List<InetAddress> result = doh.lookup("post.example.com");

        assertEquals("192.0.2.11", result.get(0).getHostAddress());
        RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals("POST", request.getMethod());
        assertEquals(DnsOverHttps.DNS_MESSAGE.toString(), request.getHeader("Content-Type"));
        assertTrue(request.getBodySize() > 12);
    }

    private DnsOverHttps.Builder newBuilder(boolean includeIpv6) {
        OkHttpClient client = new OkHttpClient.Builder()
                .addNetworkInterceptor(chain -> {
                    Response response = chain.proceed(chain.request());
                    ResponseBody original = response.body();
                    if (original == null) return response;
                    BufferedSource tracked = Okio.buffer(new ForwardingSource(original.source()) {
                        @Override
                        public void close() throws java.io.IOException {
                            responseBodyClosed.set(true);
                            super.close();
                        }
                    });
                    ResponseBody wrapped = new ResponseBody() {
                        @Override public MediaType contentType() { return original.contentType(); }
                        @Override public long contentLength() { return original.contentLength(); }
                        @Override public BufferedSource source() { return tracked; }
                    };
                    return response.newBuilder().body(wrapped).build();
                })
                .build();

        HttpUrl url = server.url("/dns-query");
        return new DnsOverHttps.Builder()
                .client(client)
                .url(url)
                .systemDns(systemDns)
                .includeIPv6(includeIpv6)
                .resolvePrivateAddresses(true)
                .resolvePublicAddresses(true);
    }

    private static MockResponse dnsResponse(int type, byte[] address) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(0);       // query ID
        out.writeShort(0x8180);  // response, recursion available, no error
        out.writeShort(0);       // question count (decoder accepts answer-only fixture)
        out.writeShort(1);       // answer count
        out.writeShort(0);       // authority count
        out.writeShort(0);       // additional count
        out.writeShort(0xC00C);  // compressed owner name pointer
        out.writeShort(type);
        out.writeShort(1);       // IN
        out.writeInt(60);        // TTL
        out.writeShort(address.length);
        out.write(address);
        out.flush();
        return new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", DnsOverHttps.DNS_MESSAGE.toString())
                .setBody(new Buffer().write(bytes.toByteArray()));
    }
}
