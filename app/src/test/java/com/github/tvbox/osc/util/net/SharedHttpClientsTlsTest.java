package com.github.tvbox.osc.util.net;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import javax.net.ssl.HttpsURLConnection;

import okhttp3.OkHttpClient;
import okhttp3.internal.tls.OkHostnameVerifier;
import org.junit.Test;

/** TLS-4A tests for the SharedHttpClients TLS migration. */
public class SharedHttpClientsTlsTest {

    @Test
    public void sharedClientTlsUsesPlatformTrustAndDefaultHostnameVerification() {
        javax.net.ssl.SSLSocketFactory processDefault =
                HttpsURLConnection.getDefaultSSLSocketFactory();

        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        SharedHttpClients.configureSystemTls(builder);
        OkHttpClient client = builder.build();

        assertNotNull(client.sslSocketFactory());
        assertNotNull(client.x509TrustManager());
        assertTrue(client.x509TrustManager().getAcceptedIssuers().length > 0);
        assertSame(OkHostnameVerifier.INSTANCE, client.hostnameVerifier());
        assertSame("TLS setup must not mutate HttpsURLConnection process defaults",
                processDefault, HttpsURLConnection.getDefaultSSLSocketFactory());
    }
}
