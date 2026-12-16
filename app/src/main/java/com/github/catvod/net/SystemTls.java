package com.github.catvod.net;

import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Creates an OkHttp-compatible TLS configuration backed by the platform trust store.
 *
 * <p>This class deliberately does not install process-wide defaults and does not
 * provide a permissive hostname verifier. Callers must keep OkHttp's default
 * hostname verification enabled.
 */
public final class SystemTls {

    private SystemTls() {
    }

    public static Configuration create() throws GeneralSecurityException {
        TrustManagerFactory trustManagerFactory =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagerFactory.init((KeyStore) null);

        X509TrustManager systemTrustManager = null;
        for (TrustManager trustManager : trustManagerFactory.getTrustManagers()) {
            if (trustManager instanceof X509TrustManager) {
                if (systemTrustManager != null) {
                    throw new GeneralSecurityException(
                            "Multiple X509TrustManager instances returned by the platform");
                }
                systemTrustManager = (X509TrustManager) trustManager;
            }
        }

        if (systemTrustManager == null) {
            throw new GeneralSecurityException(
                    "Platform TrustManagerFactory did not provide an X509TrustManager");
        }

        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{systemTrustManager}, null);
        return new Configuration(context.getSocketFactory(), systemTrustManager);
    }

    public static final class Configuration {
        private final SSLSocketFactory socketFactory;
        private final X509TrustManager trustManager;

        private Configuration(SSLSocketFactory socketFactory,
                               X509TrustManager trustManager) {
            this.socketFactory = socketFactory;
            this.trustManager = trustManager;
        }

        public SSLSocketFactory socketFactory() {
            return socketFactory;
        }

        public X509TrustManager trustManager() {
            return trustManager;
        }
    }
}
