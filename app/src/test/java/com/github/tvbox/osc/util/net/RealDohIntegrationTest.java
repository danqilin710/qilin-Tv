package com.github.tvbox.osc.util.net;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;
import org.junit.Assume;
import org.junit.Test;

/**
 * Optional external connectivity checks against public DoH providers.
 *
 * <p>These tests are deliberately opt-in because public network availability is
 * not a deterministic assertion of local TLS identity, timeout, or fallback logic.
 * Run with -Dqilin.runExternalDohTests=true.
 */
public class RealDohIntegrationTest {
    private static final String ALI_URL = "https://dns.alidns.com/dns-query";
    private static final String ALI_IP = "223.5.5.5";
    private static final String TENCENT_URL = "https://doh.pub/dns-query";
    private static final String TENCENT_IP = "1.12.12.12";

    private static OkHttpClient secureClient() {
        return new OkHttpClient.Builder()
                .connectTimeout(4000, TimeUnit.MILLISECONDS)
                .readTimeout(4000, TimeUnit.MILLISECONDS)
                .writeTimeout(4000, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build();
    }

    private static DnsOverHttps doh(String url, String bootstrapIp) throws Exception {
        return new DnsOverHttps.Builder()
                .client(secureClient())
                .url(HttpUrl.get(url))
                .bootstrapDnsHosts(InetAddress.getByName(bootstrapIp))
                .includeIPv6(false)
                .build();
    }

    private static void requireExternalNetworkOptIn() {
        Assume.assumeTrue(
                "External DoH connectivity test is opt-in; set -Dqilin.runExternalDohTests=true",
                Boolean.getBoolean("qilin.runExternalDohTests")
        );
    }

    private static void assertPublicAnswers(List<InetAddress> addresses) {
        assertNotNull("DoH returned null", addresses);
        org.junit.Assert.assertFalse("DoH returned no addresses", addresses.isEmpty());
        for (InetAddress address : addresses) {
            assertFalse("DoH returned FakeIP: " + address, PublicNetworkDns.isFakeIp(address));
            assertFalse("DoH returned loopback: " + address, address.isLoopbackAddress());
            assertFalse("DoH returned unspecified address: " + address, address.isAnyLocalAddress());
        }
    }

    @Test
    public void realAliDohUsesValidHostnameTlsAndReturnsAddresses() throws Exception {
        requireExternalNetworkOptIn();
        assertPublicAnswers(doh(ALI_URL, ALI_IP).lookup("example.com"));
    }

    @Test
    public void realTencentDohUsesValidHostnameTlsAndReturnsAddresses() throws Exception {
        requireExternalNetworkOptIn();
        assertPublicAnswers(doh(TENCENT_URL, TENCENT_IP).lookup("example.com"));
    }
}
