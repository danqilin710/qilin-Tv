package com.github.catvod.net;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

public class SystemTlsTest {

    @Test
    public void createsPlatformTrustedSocketFactoryAndTrustManager() throws Exception {
        SSLSocketFactory processDefaultBefore = HttpsURLConnection.getDefaultSSLSocketFactory();

        SystemTls.Configuration configuration = SystemTls.create();

        assertNotNull(configuration.socketFactory());
        assertNotNull(configuration.trustManager());
        assertTrue(configuration.trustManager().getAcceptedIssuers().length > 0);
        assertSame(processDefaultBefore, HttpsURLConnection.getDefaultSSLSocketFactory());
    }

    @Test
    public void platformTrustManagerRejectsAnEmptyServerCertificateChain() throws Exception {
        SystemTls.Configuration configuration = SystemTls.create();
        try {
            configuration.trustManager().checkServerTrusted(new X509Certificate[0], "RSA");
            fail("An empty server certificate chain must not be trusted");
        } catch (CertificateException | IllegalArgumentException expected) {
            // Android/platform trust managers may report an empty chain as either
            // CertificateException or IllegalArgumentException. Both are rejection.
        }
    }
}
