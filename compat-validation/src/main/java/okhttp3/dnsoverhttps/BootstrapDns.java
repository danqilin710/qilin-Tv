package okhttp3.dnsoverhttps;
import java.net.*;
import java.util.List;
import okhttp3.Dns;
final class BootstrapDns implements Dns {
    private final String host; private final List<InetAddress> addresses;
    BootstrapDns(String host, List<InetAddress> addresses) { this.host=host; this.addresses=addresses; }
    public List<InetAddress> lookup(String hostname) throws UnknownHostException {
        if (!host.equals(hostname)) throw new UnknownHostException(hostname);
        return addresses;
    }
}
