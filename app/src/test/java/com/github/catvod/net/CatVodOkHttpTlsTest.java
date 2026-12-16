package com.github.catvod.net;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;

import okhttp3.OkHttpClient;
import okhttp3.internal.tls.OkHostnameVerifier;
import org.junit.Test;

/** TLS-5 regression tests for CatVod's independent OkHttp clients. */
public class CatVodOkHttpTlsTest {

    @Test
    public void catVodClientsUsePlatformTrustAndKeepDefaultHostnameVerification() {
        SSLSocketFactory processDefault =
                HttpsURLConnection.getDefaultSSLSocketFactory();

        // Both the CatVod DoH transport and its ordinary client use this
        // configuration helper before building their independent clients.
        OkHttpClient.Builder dohBuilder = new OkHttpClient.Builder();
        OkHttp.configureSystemTls(dohBuilder);
        OkHttpClient dohClient = dohBuilder.build();

        OkHttpClient.Builder clientBuilder = new OkHttpClient.Builder();
        OkHttp.configureSystemTls(clientBuilder);
        OkHttpClient client = clientBuilder.build();

        assertPlatformTls(dohClient);
        assertPlatformTls(client);
        assertSame(processDefault, HttpsURLConnection.getDefaultSSLSocketFactory());
    }

    private static void assertPlatformTls(OkHttpClient client) {
        assertNotNull(client.sslSocketFactory());
        assertNotNull(client.x509TrustManager());
        assertTrue(client.x509TrustManager().getAcceptedIssuers().length > 0);
        assertSame(OkHostnameVerifier.INSTANCE, client.hostnameVerifier());
    }
}
