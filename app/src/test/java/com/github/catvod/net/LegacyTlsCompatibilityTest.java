package com.github.catvod.net;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.github.tvbox.osc.util.urlhttp.SSLSocketFactoryCompat;

import java.security.cert.CertificateException;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.tls.HeldCertificate;
import okhttp3.tls.HandshakeCertificates;
import org.junit.Test;

public class LegacyTlsCompatibilityTest {

    @Test
    public void sslCompatUsesPlatformTrustWithoutChangingGlobalFactory() throws Exception {
        SSLSocketFactory originalGlobalFactory =
                HttpsURLConnection.getDefaultSSLSocketFactory();
        SSLSocketFactory factory = new SSLCompat();
        assertSame("SSLCompat must not replace process defaults",
                originalGlobalFactory, HttpsURLConnection.getDefaultSSLSocketFactory());
        assertRejectsUntrustedCertificate(factory, originalGlobalFactory);
    }

    @Test
    public void deprecatedTrustAllCertAliasUsesPlatformTrust() throws Exception {
        SSLSocketFactory originalGlobalFactory =
                HttpsURLConnection.getDefaultSSLSocketFactory();
        SSLSocketFactory factory =
                new SSLSocketFactoryCompat(SSLSocketFactoryCompat.trustAllCert);
        assertSame("SSLSocketFactoryCompat must not replace process defaults",
                originalGlobalFactory, HttpsURLConnection.getDefaultSSLSocketFactory());
        assertRejectsUntrustedCertificate(factory, originalGlobalFactory);
    }

    private void assertRejectsUntrustedCertificate(
            SSLSocketFactory factory,
            SSLSocketFactory originalGlobalFactory) throws Exception {
        assertNotNull(originalGlobalFactory);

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

            try (SSLSocket socket = (SSLSocket) factory.createSocket(
                    "localhost", server.getPort())) {
                try {
                    socket.startHandshake();
                    fail("A self-signed server certificate must be rejected");
                } catch (SSLHandshakeException expected) {
                    assertTrue("Expected certificate-chain rejection",
                            hasCause(expected, CertificateException.class)
                                    || expected.getMessage() != null);
                }
            }

            assertSame("Legacy TLS wrappers must not modify process defaults",
                    originalGlobalFactory, HttpsURLConnection.getDefaultSSLSocketFactory());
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
