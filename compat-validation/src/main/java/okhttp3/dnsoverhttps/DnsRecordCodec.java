package okhttp3.dnsoverhttps;
import java.net.*;
import java.nio.charset.Charset;
import java.util.*;
import okio.Buffer;
import okio.ByteString;
import okio.Utf8;
class DnsRecordCodec {
    static final int TYPE_A=1, TYPE_AAAA=28;
    private static final byte SERVFAIL=2, NXDOMAIN=3;
    private static final Charset ASCII=Charset.forName("ASCII");
    static ByteString encodeQuery(String host,int type) {
        Buffer buf=new Buffer(); buf.writeShort(0); buf.writeShort(256); buf.writeShort(1); buf.writeShort(0); buf.writeShort(0); buf.writeShort(0);
        Buffer name=new Buffer(); for(String label:host.split("\\.")){ long n=Utf8.size(label); if(n!=label.length()) throw new IllegalArgumentException(host); name.writeByte((byte)n); name.writeUtf8(label); }
        name.writeByte(0); name.copyTo(buf,0,name.size()); buf.writeShort(type); buf.writeShort(1); return buf.readByteString();
    }
    static List<InetAddress> decodeAnswers(String host,ByteString bytes)throws Exception {
        List<InetAddress> out=new ArrayList<>(); Buffer b=new Buffer(); b.write(bytes); b.readShort(); int flags=b.readShort()&65535;
        if((flags>>15)==0)throw new IllegalArgumentException("not a response"); byte code=(byte)(flags&15);
        if(code==NXDOMAIN||code==SERVFAIL)throw new UnknownHostException(host);
        int q=b.readShort()&65535, a=b.readShort()&65535; b.readShort(); b.readShort();
        for(int i=0;i<q;i++){skipName(b);b.readShort();b.readShort();}
        for(int i=0;i<a;i++){skipName(b);int type=b.readShort()&65535;b.readShort();b.readInt();int len=b.readShort()&65535;if(type==TYPE_A||type==TYPE_AAAA){byte[] ip=new byte[len];b.read(ip);out.add(InetAddress.getByAddress(ip));}else b.skip(len);}
        return out;
    }
    private static void skipName(Buffer b)throws java.io.EOFException { int n=b.readByte(); if(n<0)b.skip(1); else while(n>0){b.skip(n);n=b.readByte();} }
}
