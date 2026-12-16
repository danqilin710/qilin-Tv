package com.github.tvbox.osc.util.net;

import com.github.catvod.net.SystemTls;

import java.security.GeneralSecurityException;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;

/**
 * 避开旁路由透明代理 FakeIP（198.18.0.0/15）的按需公共 DoH 解析器。
 * TLS transport uses the platform trust store and OkHttp's default hostname verification.
 *
 * <p>普通宽带用户（系统 DNS 返回公网 IP）0 额外请求；仅当系统 DNS 返回结果全部命中 198.18.0.0/15 时，
 * 按需通过阿里（223.5.5.5）/ 腾讯（1.12.12.12）直连 IP Bootstrap DoH 获取真实国内 CDN 地址；
 * 内网域名、GitHub 更新域名与已回退主机始终直走系统 DNS。
 */
public final class PublicNetworkDns implements Dns {

    public interface DohResolver {
        List<InetAddress> resolve(String hostname) throws Exception;
    }

    public interface Clock {
        long nowMs();
    }

    public static final long CACHE_TTL_MS = 5L * 60 * 1000;
    public static final long FALLBACK_TTL_MS = 30L * 60 * 1000;
    private static final long BYPASS_MARK_TTL_MS = 5L * 60 * 1000;
    private static final int MAX_CACHE_ENTRIES = 512;
    private static final int DOH_TIMEOUT_MS = 1800;

    private static final String ALI_DOH_URL = "https://dns.alidns.com/dns-query";
    private static final String TENCENT_DOH_URL = "https://doh.pub/dns-query";

    private static final class CacheEntry {
        final List<InetAddress> addresses;
        final long expireAt;

        CacheEntry(List<InetAddress> addresses, long expireAt) {
            this.addresses = addresses;
            this.expireAt = expireAt;
        }
    }

    private static volatile PublicNetworkDns defaultInstance;

    private final Dns systemDns;
    private final DohResolver primaryDoh;
    private final DohResolver backupDoh;
    private final Clock clock;

    private final LinkedHashMap<String, CacheEntry> dohCache =
            new LinkedHashMap<String, CacheEntry>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
                    return size() > MAX_CACHE_ENTRIES;
                }
            };
    private final ConcurrentHashMap<String, Long> fallbackToSystemHosts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> bypassedHosts = new ConcurrentHashMap<>();

    public PublicNetworkDns(Dns systemDns, DohResolver primaryDoh, DohResolver backupDoh, Clock clock) {
        this.systemDns = systemDns == null ? Dns.SYSTEM : systemDns;
        this.primaryDoh = primaryDoh;
        this.backupDoh = backupDoh;
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    public static PublicNetworkDns getDefault() {
        if (defaultInstance == null) {
            synchronized (PublicNetworkDns.class) {
                if (defaultInstance == null) {
                    defaultInstance = createDefault(Dns.SYSTEM);
                }
            }
        }
        return defaultInstance;
    }

    public static PublicNetworkDns createDefault(Dns baseDns) {
        OkHttpClient.Builder b = new OkHttpClient.Builder()
                .connectTimeout(DOH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(DOH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .writeTimeout(DOH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false);
        try {
            SystemTls.Configuration tls = SystemTls.create();
            b.sslSocketFactory(tls.socketFactory(), tls.trustManager());
        } catch (GeneralSecurityException ignored) {
            // Keep OkHttp's platform-default TLS configuration if explicit setup fails.
            // Never fall back to a permissive trust manager or hostname verifier.
        }
        OkHttpClient dohClient = b.build();
        DohResolver ali = buildIpBootstrapDoh(dohClient, ALI_DOH_URL, "223.5.5.5");
        DohResolver tencent = buildIpBootstrapDoh(dohClient, TENCENT_DOH_URL, "1.12.12.12");
        return new PublicNetworkDns(baseDns, ali, tencent, System::currentTimeMillis);
    }

    private static DohResolver buildIpBootstrapDoh(OkHttpClient client, String urlStr, String bootstrapIp) {
        try {
            HttpUrl url = HttpUrl.parse(urlStr);
            if (url == null) return null;
            InetAddress ip = InetAddress.getByName(bootstrapIp);
            final DnsOverHttps doh = new DnsOverHttps.Builder()
                    .client(client)
                    .url(url)
                    .bootstrapDnsHosts(ip)
                    .includeIPv6(false)
                    .build();
            return doh::lookup;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        DnsHostObserver.record(hostname);
        if (hostname == null || hostname.trim().isEmpty()) {
            throw new UnknownHostException("empty hostname");
        }
        String host = hostname.trim().toLowerCase(Locale.ROOT);
        long now = clock.nowMs();

        if (shouldBypassDoh(host, now)) {
            bypassedHosts.remove(host);
            return systemDns.lookup(hostname);
        }

        List<InetAddress> sysResults = systemDns.lookup(hostname);
        if (sysResults == null || sysResults.isEmpty() || !allFakeIp(sysResults)) {
            bypassedHosts.remove(host);
            return sysResults;
        }

        // 系统 DNS 返回的全部为 198.18.0.0/15 FakeIP：查 5 分钟缓存
        List<InetAddress> cached = getCached(host, now);
        if (cached != null) {
            bypassedHosts.put(host, now + BYPASS_MARK_TTL_MS);
            return cached;
        }

        // 按需请求直连 IP DoH（阿里主、腾讯备）
        List<InetAddress> resolved = queryDoh(primaryDoh, host);
        if (resolved.isEmpty()) {
            resolved = queryDoh(backupDoh, host);
        }

        if (!resolved.isEmpty()) {
            putCache(host, resolved, now);
            bypassedHosts.put(host, now + BYPASS_MARK_TTL_MS);
            return resolved;
        }

        // DoH 不可用或返回空：安全回退系统 DNS（保证内网/私有域不受影响）
        bypassedHosts.remove(host);
        return sysResults;
    }

    /** 标记某 host 在 30 分钟内回退系统 DNS（走旁路由代理）。 */
    public void markFallbackToSystem(String hostname) {
        if (hostname == null || hostname.trim().isEmpty()) return;
        String host = hostname.trim().toLowerCase(Locale.ROOT);
        long now = clock.nowMs();
        fallbackToSystemHosts.put(host, now + FALLBACK_TTL_MS);
        bypassedHosts.remove(host);
        synchronized (dohCache) {
            dohCache.remove(host);
        }
    }

    /** 检查该 host 最近是否通过 DoH 绕过了 FakeIP。 */
    public boolean wasBypassedRecently(String hostname) {
        if (hostname == null || hostname.trim().isEmpty()) return false;
        String host = hostname.trim().toLowerCase(Locale.ROOT);
        Long expireAt = bypassedHosts.get(host);
        if (expireAt == null) return false;
        if (expireAt <= clock.nowMs()) {
            bypassedHosts.remove(host);
            return false;
        }
        return true;
    }

    public boolean isFallbackToSystem(String hostname) {
        if (hostname == null || hostname.trim().isEmpty()) return false;
        String host = hostname.trim().toLowerCase(Locale.ROOT);
        Long expireAt = fallbackToSystemHosts.get(host);
        if (expireAt == null) return false;
        if (expireAt <= clock.nowMs()) {
            fallbackToSystemHosts.remove(host);
            return false;
        }
        return true;
    }

    /** 判断 IPv4 地址是否位于 RFC 2544 基准测试网段 198.18.0.0/15（Clash/Mihomo/sing-box FakeIP）。 */
    public static boolean isFakeIp(InetAddress addr) {
        if (!(addr instanceof Inet4Address)) return false;
        byte[] b = addr.getAddress();
        if (b == null || b.length != 4) return false;
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        return b0 == 198 && (b1 & 0xFE) == 18;
    }

    static boolean isInvalidPublicAnswer(InetAddress addr) {
        if (addr == null) return true;
        if (isFakeIp(addr)) return true;
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress()) return true;
        byte[] b = addr.getAddress();
        if (b != null && b.length == 4) {
            int b0 = b[0] & 0xFF;
            if (b0 == 0 || b0 == 127) return true;
        }
        return false;
    }

    static boolean isLocalOrSkipHost(String host) {
        if (host == null || host.isEmpty()) return true;
        if (isIpLiteral(host)) return true;
        if ("localhost".equals(host) || host.indexOf('.') < 0) return true;
        if (host.endsWith(".local")
                || host.endsWith(".lan")
                || host.endsWith(".home")
                || host.endsWith(".home.arpa")
                || host.endsWith(".internal")) {
            return true;
        }
        // GitHub 更新域名走旁路由代理，不绕过
        if ("github.com".equals(host)
                || host.endsWith(".github.com")
                || "raw.githubusercontent.com".equals(host)
                || host.endsWith(".githubusercontent.com")) {
            return true;
        }
        return false;
    }

    private boolean shouldBypassDoh(String host, long now) {
        if (isLocalOrSkipHost(host)) return true;
        Long expireAt = fallbackToSystemHosts.get(host);
        if (expireAt != null) {
            if (expireAt > now) {
                return true;
            }
            fallbackToSystemHosts.remove(host);
        }
        return false;
    }

    private static boolean allFakeIp(List<InetAddress> addrs) {
        for (InetAddress a : addrs) {
            if (!isFakeIp(a)) return false;
        }
        return !addrs.isEmpty();
    }

    private List<InetAddress> queryDoh(DohResolver resolver, String host) {
        if (resolver == null) return Collections.emptyList();
        try {
            List<InetAddress> raw = resolver.resolve(host);
            if (raw == null || raw.isEmpty()) return Collections.emptyList();
            List<InetAddress> filtered = new ArrayList<>(raw.size());
            for (InetAddress addr : raw) {
                if (!isInvalidPublicAnswer(addr)) {
                    filtered.add(addr);
                }
            }
            return filtered;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private List<InetAddress> getCached(String host, long now) {
        synchronized (dohCache) {
            CacheEntry entry = dohCache.get(host);
            if (entry == null) return null;
            if (entry.expireAt <= now) {
                dohCache.remove(host);
                return null;
            }
            return entry.addresses;
        }
    }

    private void putCache(String host, List<InetAddress> addresses, long now) {
        synchronized (dohCache) {
            dohCache.put(host, new CacheEntry(Collections.unmodifiableList(new ArrayList<>(addresses)),
                    now + CACHE_TTL_MS));
        }
    }

    private static boolean isIpLiteral(String host) {
        if (host.contains(":")) return true; // IPv6
        int dots = 0;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '.') {
                dots++;
            } else if (c < '0' || c > '9') {
                return false;
            }
        }
        return dots == 3;
    }
}
