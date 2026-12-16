package com.github.tvbox.osc.util.urlhttp;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.tls.HeldCertificate;
import okhttp3.tls.HandshakeCertificates;
import org.junit.Test;

/**
 * Verifies RealRequest does not inherit a permissive process-wide TLS factory.
 */
public class RealRequestLegacyGlobalTlsTest {

    @Test
    public void realRequestIgnoresPermissiveGlobalFactoryAndUsesPlatformTrust() throws Exception {
        SSLSocketFactory originalFactory =
                HttpsURLConnection.getDefaultSSLSocketFactory();

        try {
            HeldCertificate certificate = new HeldCertificate.Builder()
                    .addSubjectAlternativeName("localhost")
                    .build();
            HandshakeCertificates serverTls = new HandshakeCertificates.Builder()
                    .heldCertificate(certificate)
                    .build();

            try (MockWebServer server = new MockWebServer()) {
                server.useHttps(serverTls.sslSocketFactory(), false);
                server.enqueue(new MockResponse().setBody("must-not-be-trusted"));
                server.start();

                // Simulate a legacy component installing a permissive process default.
                // This trust manager exists only in this test; production has no such path.
                SSLSocketFactory permissiveFactory = createTestOnlyPermissiveFactory();
                HttpsURLConnection.setDefaultSSLSocketFactory(permissiveFactory);
                assertSame(permissiveFactory,
                        HttpsURLConnection.getDefaultSSLSocketFactory());

                // RealRequest must use its per-connection platform trust configuration,
                // not the permissive process-wide factory installed above.
                RealResponse response =
                        new RealRequest().getData(server.url("/legacy").toString(), null);

                assertNotNull(response.exception);
                assertTrue("Expected certificate-chain rejection, got: "
                                + response.exception,
                        hasCause(response.exception, SSLHandshakeException.class)
                                || hasCause(response.exception, CertificateException.class));

                // RealRequest must neither use nor replace the process-wide factory.
                assertSame(permissiveFactory,
                        HttpsURLConnection.getDefaultSSLSocketFactory());
            }
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(originalFactory);
        }
    }

    private static SSLSocketFactory createTestOnlyPermissiveFactory() throws Exception {
        X509TrustManager permissiveTrustManager = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
                // Intentionally permissive test fixture only.
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
                // Intentionally permissive test fixture only.
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{permissiveTrustManager}, new SecureRandom());
        return context.getSocketFactory();
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
