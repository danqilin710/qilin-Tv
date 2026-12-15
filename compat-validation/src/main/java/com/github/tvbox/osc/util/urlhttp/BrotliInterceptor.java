package com.github.tvbox.osc.util.urlhttp;
import java.io.IOException;
import okhttp3.*;
import okio.*;
import com.github.tvbox.osc.util.urlhttp.internal.BrotliSource;
public class BrotliInterceptor implements Interceptor {
    public Response intercept(Chain chain)throws IOException{Request r=chain.request();if(r.header("Accept-Encoding")==null){r=r.newBuilder().header("Accept-Encoding","br,gzip").build();return uncompress(chain.proceed(r));}return chain.proceed(r);}
    public Response uncompress(Response response)throws IOException{ResponseBody body=response.body();if(body!=null){String encoding=response.header("Content-Encoding");if(encoding!=null&&!encoding.isEmpty()){Source source;if(encoding.equals("br"))source=BrotliSource.create(body.source());else if(encoding.equals("gzip"))source=new GzipSource(body.source());else return response;return response.newBuilder().removeHeader("Content-Encoding").removeHeader("Content-Length").body(ResponseBody.create(body.contentType(),-1L,Okio.buffer(source))).build();}}return response;}
}
