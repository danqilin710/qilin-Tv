package okhttp3.dnsoverhttps;
import androidx.annotation.Nullable;
import android.util.Log;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import okhttp3.*;
import okhttp3.internal.publicsuffix.PublicSuffixDatabase;
import okio.ByteString;
import com.github.tvbox.osc.util.net.DnsHostObserver;
public class DnsOverHttps implements Dns {
    public static final MediaType DNS_MESSAGE=MediaType.get("application/dns-message");
    public static final int MAX_RESPONSE_SIZE=64*1024;
    private final OkHttpClient client; private HttpUrl url; private final boolean includeIPv6,post,resolvePrivateAddresses,resolvePublicAddresses;
    DnsOverHttps(Builder b){if(b.client==null)throw new NullPointerException("client not set");url=b.url;includeIPv6=b.includeIPv6;post=b.post;resolvePrivateAddresses=b.resolvePrivateAddresses;resolvePublicAddresses=b.resolvePublicAddresses;client=b.client.newBuilder().dns(buildBootstrapClient(b)).build();}
    public void setUrl(HttpUrl u){url=u;} private static Dns buildBootstrapClient(Builder b){return b.bootstrapDnsHosts!=null?new BootstrapDns(b.url.host(),b.bootstrapDnsHosts):b.systemDns;}
    public HttpUrl url(){return url;} public boolean post(){return post;} public boolean includeIPv6(){return includeIPv6;} public OkHttpClient client(){return client;} public boolean resolvePrivateAddresses(){return resolvePrivateAddresses;} public boolean resolvePublicAddresses(){return resolvePublicAddresses;}
    public List<InetAddress> lookup(String hostname)throws UnknownHostException{DnsHostObserver.record(hostname);if(url==null)return Dns.SYSTEM.lookup(hostname);if(!resolvePrivateAddresses||!resolvePublicAddresses){boolean p=isPrivateHost(hostname);if(p&&!resolvePrivateAddresses)throw new UnknownHostException("private hosts not resolved");if(!p&&!resolvePublicAddresses)throw new UnknownHostException("public hosts not resolved");}return lookupHttps(hostname);}
    public byte[] lookupHttpsForwardSync(String hostname)throws Throwable{ByteArrayOutputStream o=new ByteArrayOutputStream();o.write(executeRequestsSync(hostname,DnsRecordCodec.TYPE_A));o.write(executeRequestsSync(hostname,DnsRecordCodec.TYPE_AAAA));return o.toByteArray();}
    private List<InetAddress> lookupHttps(String hostname)throws UnknownHostException{List<Call> calls=new ArrayList<>(2);List<Exception> failures=new ArrayList<>(2);List<InetAddress> results=new ArrayList<>(5);buildRequest(hostname,calls,results,failures,DnsRecordCodec.TYPE_A);if(includeIPv6)buildRequest(hostname,calls,results,failures,DnsRecordCodec.TYPE_AAAA);executeRequests(hostname,calls,results,failures);return results.isEmpty()?Dns.SYSTEM.lookup(hostname):results;}
    private void buildRequest(String host,List<Call> calls,List<InetAddress> results,List<Exception> failures,int type){Request r=buildRequest(host,type);Response cached=getCacheOnlyResponse(r);if(cached!=null)processResponse(cached,host,results,failures);else calls.add(client.newCall(r));}
    private byte[] executeRequestsSync(String host,int type)throws IOException{Request r=buildRequest(host,type);Response response=getCacheOnlyResponse(r);if(response==null)response=client.newCall(r).execute();try(Response closeable=response){ResponseBody body=closeable.body();if(body==null)throw new IOException("DNS response body is null");return body.bytes();}}
    private void executeRequests(String host,List<Call> calls,List<InetAddress> responses,List<Exception> failures){CountDownLatch latch=new CountDownLatch(calls.size());for(Call call:calls)call.enqueue(new Callback(){public void onFailure(Call c,IOException e){synchronized(failures){failures.add(e);}latch.countDown();}public void onResponse(Call c,Response r){try{processResponse(r,host,responses,failures);}finally{latch.countDown();}}});try{latch.await();}catch(InterruptedException e){synchronized(failures){failures.add(e);}for(Call c:calls)c.cancel();Thread.currentThread().interrupt();}}
    private void processResponse(Response r,String host,List<InetAddress> results,List<Exception> failures){try{List<InetAddress> a=readResponse(host,r);synchronized(results){results.addAll(a);}}catch(Exception e){synchronized(failures){failures.add(e);}}}
    private Response getCacheOnlyResponse(Request r){if(!post&&client.cache()!=null)try{Response c=client.newCall(r.newBuilder().cacheControl(CacheControl.FORCE_CACHE).build()).execute();if(c.code()!=504)return c;c.close();}catch(IOException ignored){}return null;}
    private List<InetAddress> readResponse(String host,Response r)throws Exception{if(r.cacheResponse()==null&&r.protocol()!=Protocol.HTTP_2)Log.w("DnsOverHttps","Incorrect protocol: "+r.protocol());try{if(!r.isSuccessful())throw new IOException("response: "+r.code()+" "+r.message());ResponseBody body=r.body();if(body==null)throw new IOException("DNS response body is null");if(body.contentLength()>MAX_RESPONSE_SIZE)throw new IOException("response size exceeds limit");ByteString bytes=body.source().readByteString();return DnsRecordCodec.decodeAnswers(host,bytes);}finally{r.close();}}
    private Request buildRequest(String host,int type){Request.Builder b=new Request.Builder().header("Accept",DNS_MESSAGE.toString());ByteString q=DnsRecordCodec.encodeQuery(host,type);if(post)b.url(url).post(RequestBody.create(DNS_MESSAGE,q));else b.url(url.newBuilder().addQueryParameter("dns",q.base64Url().replace("=","")).build());return b.build();}
    static boolean isPrivateHost(String host){return PublicSuffixDatabase.get().getEffectiveTldPlusOne(host)==null;}
    public static final class Builder {
        @Nullable OkHttpClient client=null; @Nullable HttpUrl url=null; boolean includeIPv6=true,post=false; Dns systemDns=Dns.SYSTEM; @Nullable List<InetAddress> bootstrapDnsHosts=null; boolean resolvePrivateAddresses=false,resolvePublicAddresses=true;
        public Builder(){} public DnsOverHttps build(){return new DnsOverHttps(this);} public Builder client(OkHttpClient c){client=c;return this;} public Builder url(HttpUrl u){url=u;return this;} public Builder includeIPv6(boolean v){includeIPv6=v;return this;} public Builder post(boolean v){post=v;return this;} public Builder resolvePrivateAddresses(boolean v){resolvePrivateAddresses=v;return this;} public Builder resolvePublicAddresses(boolean v){resolvePublicAddresses=v;return this;} public Builder bootstrapDnsHosts(@Nullable List<InetAddress> h){bootstrapDnsHosts=h;return this;} public Builder bootstrapDnsHosts(InetAddress... h){return bootstrapDnsHosts(Arrays.asList(h));} public Builder systemDns(Dns d){systemDns=d;return this;}
    }
}
