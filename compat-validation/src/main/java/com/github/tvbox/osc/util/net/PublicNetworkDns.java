package com.github.tvbox.osc.util.net;
import com.github.catvod.net.SSLCompat;
import com.lzy.okgo.https.HttpsUtils;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import okhttp3.*;
import okhttp3.dnsoverhttps.DnsOverHttps;
public final class PublicNetworkDns implements Dns {
    public interface DohResolver { List<InetAddress> resolve(String hostname)throws Exception; }
    public interface Clock { long nowMs(); }
    public static final long CACHE_TTL_MS=5L*60*1000,FALLBACK_TTL_MS=30L*60*1000;
    private static final int MAX_CACHE_ENTRIES=512,DOH_TIMEOUT_MS=1800;
    private static final String ALI_DOH_URL="https://223.5.5.5/dns-query",TENCENT_DOH_URL="https://1.12.12.12/dns-query";
    private static final class CacheEntry { final List<InetAddress> addresses; final long expireAt; CacheEntry(List<InetAddress>a,long e){addresses=a;expireAt=e;} }
    private static volatile PublicNetworkDns defaultInstance;
    private final Dns systemDns; private final DohResolver primaryDoh,backupDoh; private final Clock clock;
    private final LinkedHashMap<String,CacheEntry> dohCache=new LinkedHashMap<String,CacheEntry>(64,.75f,true){protected boolean removeEldestEntry(Map.Entry<String,CacheEntry> e){return size()>MAX_CACHE_ENTRIES;}};
    private final ConcurrentHashMap<String,Long> fallbackToSystemHosts=new ConcurrentHashMap<>(),bypassedHosts=new ConcurrentHashMap<>();
    public PublicNetworkDns(Dns s,DohResolver p,DohResolver b,Clock c){systemDns=s==null?Dns.SYSTEM:s;primaryDoh=p;backupDoh=b;clock=c==null?System::currentTimeMillis:c;}
    public static PublicNetworkDns getDefault(){if(defaultInstance==null)synchronized(PublicNetworkDns.class){if(defaultInstance==null)defaultInstance=createDefault(Dns.SYSTEM);}return defaultInstance;}
    public static PublicNetworkDns createDefault(Dns base){OkHttpClient.Builder b=new OkHttpClient.Builder().connectTimeout(DOH_TIMEOUT_MS,TimeUnit.MILLISECONDS).readTimeout(DOH_TIMEOUT_MS,TimeUnit.MILLISECONDS).writeTimeout(DOH_TIMEOUT_MS,TimeUnit.MILLISECONDS).retryOnConnectionFailure(false);try{b.sslSocketFactory(new SSLCompat(),SSLCompat.TM);b.hostnameVerifier(HttpsUtils.UnSafeHostnameVerifier);}catch(Throwable ignored){}OkHttpClient c=b.build();return new PublicNetworkDns(base,buildIpBootstrapDoh(c,ALI_DOH_URL,"223.5.5.5"),buildIpBootstrapDoh(c,TENCENT_DOH_URL,"1.12.12.12"),System::currentTimeMillis);}
    private static DohResolver buildIpBootstrapDoh(OkHttpClient c,String u,String ip){try{HttpUrl url=HttpUrl.parse(u);if(url==null)return null;InetAddress a=InetAddress.getByName(ip);DnsOverHttps d=new DnsOverHttps.Builder().client(c).url(url).bootstrapDnsHosts(a).includeIPv6(false).build();return d::lookup;}catch(Throwable ignored){return null;}}
    public List<InetAddress> lookup(String hostname)throws UnknownHostException{if(hostname==null||hostname.trim().isEmpty())throw new UnknownHostException("empty hostname");String host=hostname.trim().toLowerCase(Locale.ROOT);long now=clock.nowMs();if(shouldBypassDoh(host,now)){bypassedHosts.remove(host);return systemDns.lookup(hostname);}List<InetAddress> sys=systemDns.lookup(hostname);if(sys==null||sys.isEmpty()||!allFakeIp(sys)){bypassedHosts.remove(host);return sys;}List<InetAddress> cached=getCached(host,now);if(cached!=null){bypassedHosts.put(host,now+300000);return cached;}List<InetAddress> resolved=queryDoh(primaryDoh,host);if(resolved.isEmpty())resolved=queryDoh(backupDoh,host);if(!resolved.isEmpty()){putCache(host,resolved,now);bypassedHosts.put(host,now+300000);return resolved;}bypassedHosts.remove(host);return sys;}
    public void markFallbackToSystem(String h){if(h==null||h.trim().isEmpty())return;String host=h.trim().toLowerCase(Locale.ROOT);fallbackToSystemHosts.put(host,clock.nowMs()+FALLBACK_TTL_MS);bypassedHosts.remove(host);synchronized(dohCache){dohCache.remove(host);}}
    public boolean wasBypassedRecently(String h){if(h==null||h.trim().isEmpty())return false;String host=h.trim().toLowerCase(Locale.ROOT);Long e=bypassedHosts.get(host);if(e==null)return false;if(e<=clock.nowMs()){bypassedHosts.remove(host);return false;}return true;}
    public boolean isFallbackToSystem(String h){if(h==null||h.trim().isEmpty())return false;String host=h.trim().toLowerCase(Locale.ROOT);Long e=fallbackToSystemHosts.get(host);if(e==null)return false;if(e<=clock.nowMs()){fallbackToSystemHosts.remove(host);return false;}return true;}
    public static boolean isFakeIp(InetAddress a){if(!(a instanceof Inet4Address))return false;byte[]b=a.getAddress();return b!=null&&b.length==4&&(b[0]&255)==198&&((b[1]&255)&0xfe)==18;}
    static boolean isInvalidPublicAnswer(InetAddress a){if(a==null||isFakeIp(a)||a.isAnyLocalAddress()||a.isLoopbackAddress())return true;byte[]b=a.getAddress();return b!=null&&b.length==4&&(b[0]&255)==0||(b!=null&&b.length==4&&(b[0]&255)==127);}
    static boolean isLocalOrSkipHost(String h){if(h==null||h.isEmpty())return true;if(isIpLiteral(h)||"localhost".equals(h)||h.indexOf('.')<0)return true;return h.endsWith(".local")||h.endsWith(".lan")||h.endsWith(".home")||h.endsWith(".home.arpa")||h.endsWith(".internal")||"github.com".equals(h)||h.endsWith(".github.com")||"raw.githubusercontent.com".equals(h)||h.endsWith(".githubusercontent.com");}
    private boolean shouldBypassDoh(String h,long n){if(isLocalOrSkipHost(h))return true;Long e=fallbackToSystemHosts.get(h);if(e!=null){if(e>n)return true;fallbackToSystemHosts.remove(h);}return false;}
    private static boolean allFakeIp(List<InetAddress>a){for(InetAddress x:a)if(!isFakeIp(x))return false;return !a.isEmpty();}
    private List<InetAddress> queryDoh(DohResolver r,String h){if(r==null)return Collections.emptyList();try{List<InetAddress>a=r.resolve(h);if(a==null||a.isEmpty())return Collections.emptyList();List<InetAddress>f=new ArrayList<>();for(InetAddress x:a)if(!isInvalidPublicAnswer(x))f.add(x);return f;}catch(Throwable ignored){return Collections.emptyList();}}
    private List<InetAddress> getCached(String h,long n){synchronized(dohCache){CacheEntry e=dohCache.get(h);if(e==null)return null;if(e.expireAt<=n){dohCache.remove(h);return null;}return e.addresses;}}
    private void putCache(String h,List<InetAddress>a,long n){synchronized(dohCache){dohCache.put(h,new CacheEntry(Collections.unmodifiableList(new ArrayList<>(a)),n+CACHE_TTL_MS));}}
    private static boolean isIpLiteral(String h){if(h.contains(":"))return true;int dots=0;for(int i=0;i<h.length();i++){char c=h.charAt(i);if(c=='.')dots++;else if(c<'0'||c>'9')return false;}return dots==3;}
}
