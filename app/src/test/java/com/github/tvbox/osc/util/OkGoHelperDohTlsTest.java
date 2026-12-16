package com.github.tvbox.osc.util;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.InetAddress;
import java.util.Collections;

import javax.net.ssl.SSLPeerUnverifiedException;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.internal.tls.OkHostnameVerifier;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.junit.Test;

/** TLS-3 tests for OkGo clients; Exo and SharedHttpClients are intentionally out of scope. */
public class OkGoHelperDohTlsTest {

    @Test
    public void dohTlsUsesPlatformTrustAndKeepsDefaultHostnameVerification() {
        OkHttpClient.Builder builder = new OkHttpClient.Builder();

        OkGoHelper.configureSystemTls(builder);

        OkHttpClient client = builder.build();
        assertNotNull(client.sslSocketFactory());
        assertNotNull(client.x509TrustManager());
        assertTrue(client.x509TrustManager().getAcceptedIssuers().length > 0);
        assertSame(OkHostnameVerifier.INSTANCE, client.hostnameVerifier());
    }

    @Test
    public void okGoDefaultAndNoRedirectClientsShareSystemTrustConfiguration() {
        OkGoHelper.OkGoClientPair pair =
                OkGoHelper.buildOkGoClients(new OkHttpClient.Builder());

        assertNotNull(pair.defaultClient.x509TrustManager());
        assertTrue(pair.defaultClient.x509TrustManager().getAcceptedIssuers().length > 0);
        assertSame(OkHostnameVerifier.INSTANCE, pair.defaultClient.hostnameVerifier());
        assertSame(pair.defaultClient.sslSocketFactory(), pair.noRedirectClient.sslSocketFactory());
        assertSame(pair.defaultClient.x509TrustManager(), pair.noRedirectClient.x509TrustManager());
        assertSame(pair.defaultClient.hostnameVerifier(), pair.noRedirectClient.hostnameVerifier());
        assertTrue(pair.defaultClient.followRedirects());
        assertTrue(pair.defaultClient.followSslRedirects());
        assertFalse(pair.noRedirectClient.followRedirects());
        assertFalse(pair.noRedirectClient.followSslRedirects());
    }

    @Test
    public void okHttpDefaultHostnameVerifierRejectsWrongHostWithTrustedTestCertificate() throws Exception {
        HeldCertificate certificate = new HeldCertificate.Builder()
                .addSubjectAlternativeName("localhost")
                .build();
        HandshakeCertificates serverTls = new HandshakeCertificates.Builder()
                .heldCertificate(certificate)
                .build();
        HandshakeCertificates testTrust = new HandshakeCertificates.Builder()
                .addTrustedCertificate(certificate.certificate())
                .build();

        try (MockWebServer server = new MockWebServer()) {
            server.useHttps(serverTls.sslSocketFactory(), false);
            server.enqueue(new MockResponse().setBody("must not be received"));
            server.start();

            OkHttpClient client = new OkHttpClient.Builder()
                    .sslSocketFactory(testTrust.sslSocketFactory(), testTrust.trustManager())
                    .dns(host -> Collections.singletonList(InetAddress.getByName("127.0.0.1")))
                    // Test-only CA trust; deliberately do not override hostname verification.
                    .build();
            Request request = new Request.Builder()
                    .url(server.url("/identity").newBuilder().host("wrong-host.test").build())
                    .build();

            try (Response ignored = client.newCall(request).execute()) {
                fail("Trusted localhost certificate must not authenticate wrong-host.test");
            } catch (SSLPeerUnverifiedException expected) {
                assertTrue(expected.getMessage().contains("wrong-host.test"));
            }
        }
    }
}
