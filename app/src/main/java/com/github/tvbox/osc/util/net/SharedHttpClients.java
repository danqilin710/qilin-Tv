package com.github.tvbox.osc.util.net;

import com.github.catvod.net.SSLCompat;
import com.github.tvbox.osc.util.OkGoHelper;
import com.github.tvbox.osc.util.PlaybackHttpEventListener;
import com.lzy.okgo.https.HttpsUtils;

import java.util.concurrent.TimeUnit;

import okhttp3.ConnectionPool;
import okhttp3.Dns;
import okhttp3.OkHttpClient;

/**
 * 统一派生共享连接池、带 SSLCompat + PublicNetworkDns + FakeIpFallbackInterceptor 的 OkHttpClient，
 * 供 StreamProbe 与 SourceFetcher 共享底层连接池与 FakeIP 绕过能力。
 *
 * <p>不触碰 {@code CommercialHttp}（保持独立安全通道与证书钉扎）。
 */
public final class SharedHttpClients {

    private static final int PROBE_CONNECT_TIMEOUT_MS = 2500;
    private static final int PROBE_READ_TIMEOUT_MS = 3500;
    private static final int FETCHER_CONNECT_TIMEOUT_MS = 2800;
    private static final int FETCHER_READ_TIMEOUT_MS = 4000;

    private static volatile OkHttpClient baseClient;
    private static volatile OkHttpClient probeClient;
    private static volatile OkHttpClient fetcherClient;

    private SharedHttpClients() {
    }

    private static OkHttpClient base() {
        if (baseClient == null) {
            synchronized (SharedHttpClients.class) {
                if (baseClient == null) {
                    PublicNetworkDns publicDns = OkGoHelper.getPublicNetworkDns();
                    Dns effectiveDns = OkGoHelper.getEffectiveDns();
                    OkHttpClient.Builder builder = new OkHttpClient.Builder()
                            .connectionPool(new ConnectionPool(12, 60, TimeUnit.SECONDS))
                            .dns(effectiveDns)
                            .addInterceptor(new FakeIpFallbackInterceptor(publicDns))
                            .followRedirects(true)
                            .followSslRedirects(true)
                            .retryOnConnectionFailure(false);
                    try {
                        builder.sslSocketFactory(new SSLCompat(), SSLCompat.TM);
                        builder.hostnameVerifier(HttpsUtils.UnSafeHostnameVerifier);
                    } catch (Throwable ignored) {
                    }
                    baseClient = builder.build();
                }
            }
        }
        return baseClient;
    }

    public static OkHttpClient streamProbeClient() {
        if (probeClient == null) {
            synchronized (SharedHttpClients.class) {
                if (probeClient == null) {
                    probeClient = base().newBuilder()
                            .connectTimeout(PROBE_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            .readTimeout(PROBE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            .eventListenerFactory(PlaybackHttpEventListener.FACTORY)
                            .build();
                }
            }
        }
        return probeClient;
    }

    public static OkHttpClient sourceFetcherClient() {
        if (fetcherClient == null) {
            synchronized (SharedHttpClients.class) {
                if (fetcherClient == null) {
                    fetcherClient = base().newBuilder()
                            .connectTimeout(FETCHER_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            .readTimeout(FETCHER_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                            .eventListenerFactory(PlaybackHttpEventListener.FACTORY)
                            .build();
                }
            }
        }
        return fetcherClient;
    }
}
