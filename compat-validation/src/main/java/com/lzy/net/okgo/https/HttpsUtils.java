package com.lzy.net.okgo.https;
import javax.net.ssl.HostnameVerifier;
public final class HttpsUtils {
    public static final HostnameVerifier UnSafeHostnameVerifier = (hostname, session) -> true;
}
