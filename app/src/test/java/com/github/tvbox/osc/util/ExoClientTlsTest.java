package com.github.tvbox.osc.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import javax.net.ssl.HttpsURLConnection;

import okhttp3.OkHttpClient;
import okhttp3.internal.tls.OkHostnameVerifier;
import org.junit.Test;

/** TLS-4B regression tests for the Exo OkHttp transport. */
public class ExoClientTlsTest {

    @Test
    public void exoTlsUsesPlatformTrustAndDoesNotMutateGlobalHttpsDefaults() {
        javax.net.ssl.SSLSocketFactory processDefault =
                HttpsURLConnection.getDefaultSSLSocketFactory();

        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectionSpecs(OkGoHelper.getConnectionSpec());

        OkGoHelper.configureExoTls(builder);

        OkHttpClient client = builder.build();
        assertNotNull(client.sslSocketFactory());
        assertNotNull(client.x509TrustManager());
        assertTrue(client.x509TrustManager().getAcceptedIssuers().length > 0);
        assertSame(OkHostnameVerifier.INSTANCE, client.hostnameVerifier());
        assertSame(processDefault, HttpsURLConnection.getDefaultSSLSocketFactory());
        assertEquals(OkGoHelper.getConnectionSpec(), client.connectionSpecs());
    }
}
