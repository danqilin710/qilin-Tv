package com.github.tvbox.osc.util.urlhttp;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.github.catvod.net.SSLCompat;

import java.security.cert.CertificateException;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocketFactory;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.tls.HeldCertificate;
import okhttp3.tls.HandshakeCertificates;
import org.junit.Test;

/**
 * Verifies RealRequest does not inherit a legacy process-wide trust-all factory.
 */
public class RealRequestLegacyGlobalTlsTest {

    @Test
    public void realRequestIgnoresLegacyGlobalFactoryAndUsesPlatformTrust() throws Exception {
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

                // Install the real legacy process-wide trust-all factory.
                new SSLCompat();
                SSLSocketFactory legacyFactory =
                        HttpsURLConnection.getDefaultSSLSocketFactory();

                assertNotNull(legacyFactory);
                assertNotSame("SSLCompat must replace the process default factory",
                        originalFactory, legacyFactory);

                // The local self-signed certificate is not in the platform trust
                // store. If RealRequest inherits the global trust-all factory,
                // this request succeeds. It must instead reject the certificate.
                RealResponse response =
                        new RealRequest().getData(server.url("/legacy").toString(), null);

                assertNotNull(response.exception);
                assertTrue("Expected certificate-chain rejection, got: "
                                + response.exception,
                        hasCause(response.exception, SSLHandshakeException.class)
                                || hasCause(response.exception, CertificateException.class));

                // The global default remains installed, but RealRequest did not
                // use it for this connection.
                assertSame(legacyFactory,
                        HttpsURLConnection.getDefaultSSLSocketFactory());
            }
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(originalFactory);
        }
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
