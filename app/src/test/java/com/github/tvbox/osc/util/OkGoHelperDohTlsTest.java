package com.github.tvbox.osc.util;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import okhttp3.OkHttpClient;
import okhttp3.internal.tls.OkHostnameVerifier;
import org.junit.Test;

/** Verifies TLS isolation for the user-selectable DoH transport. */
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
}
