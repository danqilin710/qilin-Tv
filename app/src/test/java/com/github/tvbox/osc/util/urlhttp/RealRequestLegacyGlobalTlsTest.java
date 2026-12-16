package com.github.tvbox.osc.util.urlhttp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import com.github.catvod.net.SSLCompat;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.tls.HeldCertificate;
import okhttp3.tls.HandshakeCertificates;
import org.junit.Test;

/**
 * Reproduces the legacy process-wide TLS side effect before RealRequest is
 * migrated to a per-connection TLS configuration.
 */
public class RealRequestLegacyGlobalTlsTest {

    @Test
    public void realRequestInheritsLegacySslCompatGlobalFactory() throws Exception {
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
                server.enqueue(new MockResponse().setBody("legacy-global-factory"));
                server.start();

                // This is the exact legacy behavior: the constructor installs
                // a trust-all SSLContext factory process-wide.
                new SSLCompat();
                SSLSocketFactory legacyFactory =
                        HttpsURLConnection.getDefaultSSLSocketFactory();

                assertNotNull(legacyFactory);
                assertNotSame("SSLCompat must replace the process default factory",
                        originalFactory, legacyFactory);

                // The certificate is intentionally not trusted by the platform
                // trust store. Success therefore proves RealRequest inherited
                // the factory installed by SSLCompat.
                RealResponse response =
                        new RealRequest().getData(server.url("/legacy").toString(), null);

                assertNull("Unexpected HTTPS failure: "
                        + (response.exception == null ? "" : response.exception.toString()),
                        response.exception);
                assertEquals(200, response.code);
                assertSame(legacyFactory,
                        HttpsURLConnection.getDefaultSSLSocketFactory());
                if (response.inputStream != null) {
                    response.inputStream.close();
                }
            }
        } finally {
            // Never leak the global test mutation into other tests.
            HttpsURLConnection.setDefaultSSLSocketFactory(originalFactory);
        }
    }
}
