package com.github.tvbox.osc.util;

import static okhttp3.ConnectionSpec.CLEARTEXT;
import static okhttp3.ConnectionSpec.COMPATIBLE_TLS;
import static okhttp3.ConnectionSpec.MODERN_TLS;
import static okhttp3.ConnectionSpec.RESTRICTED_TLS;
import com.github.catvod.net.SystemTls;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.util.net.FakeIpFallbackInterceptor;
import com.github.tvbox.osc.util.net.PublicNetworkDns;

import com.lzy.okgo.OkGo;
import com.lzy.okgo.interceptor.HttpLoggingInterceptor;
import com.lzy.okgo.model.HttpHeaders;
import com.orhanobut.hawk.Hawk;

import java.io.File;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Arrays;
import java.util.Collections;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import okhttp3.Cache;
import okhttp3.ConnectionSpec;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;
import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;

public class OkGoHelper {
    public static final long DEFAULT_MILLISECONDS = 10000;      //默认的超时时间

    //https://developer.mozilla.org/en-US/docs/Web/HTTP/Status/200
    public static HashMap<Integer, String > httpPhaseMap  = new HashMap<Integer, String>(){{
        put(200,"OK");
        put(301,"Moved Permanently");
        put(302,"Found");
        put(400,"Bad Request");
        put(401,"Unauthorized");
        put(403,"Forbidden");
        put(404,"Not Found");
        put(429,"Too Many Requests");
        put(500,"Internal Server Error");
        put(502,"Bad Gateway");
        put(503,"Service Unavailable");
        put(504,"Gateway Timeout");
    }};

    static void initExoOkHttpClient() {
        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor("OkExoPlayer");

        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.BODY);
            loggingInterceptor.setColorLevel(Level.INFO);
        } else {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.NONE);
            loggingInterceptor.setColorLevel(Level.OFF);
        }
        builder.addInterceptor(loggingInterceptor);
        builder.addInterceptor(new FakeIpFallbackInterceptor(getPublicNetworkDns()));
        builder.connectionSpecs(getConnectionSpec());
        builder.eventListenerFactory(ExoNetworkEventListener.FACTORY);
        builder.retryOnConnectionFailure(true);
        builder.followRedirects(true);
        builder.followSslRedirects(true);


        configureExoTls(builder);
        builder.dns(getEffectiveDns());

        ExoMediaSourceHelper.getInstance(App.getInstance()).setOkClient(builder.build());
    }

    public static DnsOverHttps dnsOverHttps = null;
    private static volatile PublicNetworkDns publicNetworkDns = null;

    public static PublicNetworkDns getPublicNetworkDns() {
        if (publicNetworkDns == null) {
            synchronized (OkGoHelper.class) {
                if (publicNetworkDns == null) {
                    Dns base = (dnsOverHttps != null && dnsOverHttps.url() != null) ? dnsOverHttps : Dns.SYSTEM;
                    publicNetworkDns = PublicNetworkDns.createDefault(base);
                }
            }
        }
        return publicNetworkDns;
    }

    public static Dns getEffectiveDns() {
        return getPublicNetworkDns();
    }

    public static ArrayList<String> dnsHttpsList = new ArrayList<>();

    public static List<ConnectionSpec> getConnectionSpec() {
        return Collections.unmodifiableList(Arrays.asList(RESTRICTED_TLS, MODERN_TLS, COMPATIBLE_TLS, CLEARTEXT));
    }


    public static String getDohUrl(int type) {
        switch (type) {
            case 1: {
                return "https://doh.pub/dns-query";
            }
            case 2: {
                return "https://dns.alidns.com/dns-query";
            }
            case 3: {
                return "https://doh.360.cn/dns-query";
            }
            case 4: {
                // return "https://1.1.1.1/dns-query";   // takagen99 - removed Cloudflare
                return "https://dns.google/dns-query";
            }
            case 5: {
                return "https://dns.adguard.com/dns-query";
            }
            case 6: {
                return "https://dns.quad9.net/dns-query";
            }
        }
        return "";
    }

    static void initDnsOverHttps() {
        dnsHttpsList.add("关闭");
        dnsHttpsList.add("腾讯");
        dnsHttpsList.add("阿里");
        dnsHttpsList.add("360");
        dnsHttpsList.add("Google");
        dnsHttpsList.add("AdGuard");
        dnsHttpsList.add("Quad9");
        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor("OkExoPlayer");
        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.BODY);
            loggingInterceptor.setColorLevel(Level.INFO);
        } else {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.NONE);
            loggingInterceptor.setColorLevel(Level.OFF);
        }
        builder.addInterceptor(loggingInterceptor);
        // The user-selectable DoH transport uses the platform trust store.
        // Do not call setOkHttpSsl(): that legacy helper is reserved for the
        // not-yet-migrated OkGo and Exo clients in later TLS stages.
        configureSystemTls(builder);
        builder.connectionSpecs(getConnectionSpec());
        builder.cache(new Cache(new File(App.getInstance().getCacheDir().getAbsolutePath(), "dohcache"), 10 * 1024 * 1024));
        OkHttpClient dohClient = builder.build();
        String dohUrl = getDohUrl(Hawk.get(HawkConfig.DOH_URL, 0));
        dnsOverHttps = new DnsOverHttps.Builder().client(dohClient).url(dohUrl.isEmpty() ? null : HttpUrl.get(dohUrl)).build();
        Dns base = dohUrl.isEmpty() ? Dns.SYSTEM : dnsOverHttps;
        publicNetworkDns = PublicNetworkDns.createDefault(base);
    }

    static OkHttpClient defaultClient = null;
    static OkHttpClient noRedirectClient = null;

    public static OkHttpClient getDefaultClient() {
        return defaultClient;
    }

    public static OkHttpClient getNoRedirectClient() {
        return noRedirectClient;
    }

    public static void init() {
        initDnsOverHttps();

        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor("OkGo");

        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.BODY);
            loggingInterceptor.setColorLevel(Level.INFO);
        } else {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.NONE);
            loggingInterceptor.setColorLevel(Level.OFF);
        }

        //builder.retryOnConnectionFailure(false);
        builder.connectionSpecs(getConnectionSpec());
        builder = builder.addInterceptor(loggingInterceptor)
                .addInterceptor(new FakeIpFallbackInterceptor(getPublicNetworkDns()))
                .readTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS)
                .writeTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS)
                .connectTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS)
                .dns(getEffectiveDns());
        HttpHeaders.setUserAgent(OkHttpCompatibility.userAgent());
        OkGoClientPair clients = buildOkGoClients(builder);
        OkGo.getInstance().setOkHttpClient(clients.defaultClient);
        defaultClient = clients.defaultClient;
        noRedirectClient = clients.noRedirectClient;

        initExoOkHttpClient();        
    }

    /**
     * Builds the two OkGo clients from one system-trust TLS configuration.
     * Exo keeps its separate legacy setup until TLS-4.
     */
    static OkGoClientPair buildOkGoClients(OkHttpClient.Builder builder) {
        configureSystemTls(builder);
        OkHttpClient defaultClient = builder.build();
        OkHttpClient noRedirectClient = defaultClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
        return new OkGoClientPair(defaultClient, noRedirectClient);
    }

    static final class OkGoClientPair {
        final OkHttpClient defaultClient;
        final OkHttpClient noRedirectClient;

        OkGoClientPair(OkHttpClient defaultClient, OkHttpClient noRedirectClient) {
            this.defaultClient = defaultClient;
            this.noRedirectClient = noRedirectClient;
        }
    }

    /**
     * Configures only the user-selectable DoH client with platform certificate trust.
     * OkHttp's default hostname verifier is intentionally left untouched.
     */
    static void configureSystemTls(OkHttpClient.Builder builder) {
        try {
            SystemTls.Configuration tls = SystemTls.create();
            builder.sslSocketFactory(tls.socketFactory(), tls.trustManager());
        } catch (GeneralSecurityException e) {
            // A fresh OkHttp builder already uses the platform TLS defaults.
            // Keep that secure default rather than falling back to permissive TLS.
            e.printStackTrace();
        }
    }

    /**
     * Configures Exo's OkHttp transport with platform certificate trust.
     * OkHttp's default hostname verifier remains enabled.
     */
    static void configureExoTls(OkHttpClient.Builder builder) {
        try {
            SystemTls.Configuration tls = SystemTls.create();
            builder.sslSocketFactory(tls.socketFactory(), tls.trustManager());
        } catch (GeneralSecurityException e) {
            // A fresh builder already uses platform TLS defaults; never fall back to trust-all.
            e.printStackTrace();
        }
    }

    private static class Tls12SocketFactory extends SSLSocketFactory {

        private static final String[] TLS_SUPPORT_VERSION = {"TLSv1.1", "TLSv1.2"};

        final SSLSocketFactory delegate;

        private Tls12SocketFactory(SSLSocketFactory base) {
            this.delegate = base;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            return patch(delegate.createSocket(s, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return patch(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return patch(delegate.createSocket(host, port, localHost, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return patch(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
            return patch(delegate.createSocket(address, port, localAddress, localPort));
        }

        private Socket patch(Socket s) {
            //代理SSLSocketFactory在创建一个Socket连接的时候，会设置Socket的可用的TLS版本。
            if (s instanceof SSLSocket) {
                ((SSLSocket) s).setEnabledProtocols(TLS_SUPPORT_VERSION);
            }
            return s;
        }
    }
}