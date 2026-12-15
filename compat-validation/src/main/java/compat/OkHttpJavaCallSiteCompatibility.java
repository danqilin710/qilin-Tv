package compat;
import com.lzy.okgo.OkGo;
import okhttp3.*;
import com.github.tvbox.osc.util.OkHttpCompatibility;
import okio.*;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
/** Compile-only probes mirroring Java API call sites retained by QilinTV. */
public final class OkHttpJavaCallSiteCompatibility {
    public static String userAgent(){ return OkHttpCompatibility.userAgent(); }
    public static HttpUrl parseUrl(String value){ return HttpUrl.parse(value); }
    public static HttpUrl getUrl(String value){ return HttpUrl.get(value); }
    public static RequestBody dnsPostBody(MediaType type, ByteString query){ return RequestBody.create(type, query); }
    public static ResponseBody decodedBody(MediaType type, BufferedSource source){ return ResponseBody.create(type, -1L, source); }
    public static Source gzip(Source source){ return new GzipSource(source); }
    public static BufferedSource buffer(Source source){ return Okio.buffer(source); }
    public static void closeAndCancel(Response response, Call call){ response.close(); call.cancel(); }
    public static OkHttpClient buildClient(){ return new OkHttpClient.Builder().connectTimeout(1800,TimeUnit.MILLISECONDS).readTimeout(1800,TimeUnit.MILLISECONDS).writeTimeout(1800,TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build(); }
    public static void installOkGo(OkHttpClient client){ OkGo.getInstance().setOkHttpClient(client); }
}
