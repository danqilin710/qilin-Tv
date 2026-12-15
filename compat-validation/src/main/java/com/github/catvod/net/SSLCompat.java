package com.github.catvod.net;
import javax.net.ssl.*;
import java.io.IOException;
import java.net.*;
public final class SSLCompat extends SSLSocketFactory {
    public static final X509TrustManager TM = new X509TrustManager() {
        public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) {}
        public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) {}
        public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
    };
    private final SSLSocketFactory d = (SSLSocketFactory) SSLSocketFactory.getDefault();
    public String[] getDefaultCipherSuites(){ return d.getDefaultCipherSuites(); }
    public String[] getSupportedCipherSuites(){ return d.getSupportedCipherSuites(); }
    public Socket createSocket(Socket s,String h,int p,boolean a)throws IOException{return d.createSocket(s,h,p,a);}
    public Socket createSocket(String h,int p)throws IOException{return d.createSocket(h,p);}
    public Socket createSocket(String h,int p,InetAddress l,int lp)throws IOException{return d.createSocket(h,p,l,lp);}
    public Socket createSocket(InetAddress h,int p)throws IOException{return d.createSocket(h,p);}
    public Socket createSocket(InetAddress h,int p,InetAddress l,int lp)throws IOException{return d.createSocket(h,p,l,lp);}
}
