package com.github.catvod.net;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.util.LinkedList;
import java.util.List;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Legacy TLS protocol compatibility wrapper.
 *
 * <p>Uses the platform certificate trust store and never changes process-wide
 * HttpsURLConnection defaults. Hostname verification remains the responsibility
 * of the HTTPS connection implementation.
 */
public class SSLCompat extends SSLSocketFactory {

    private static String[] protocols;
    private final SSLSocketFactory factory;

    static {
        try {
            SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
            try {
                List<String> supportedProtocols = new LinkedList<>();
                for (String protocol : socket.getSupportedProtocols()) {
                    if (!protocol.toUpperCase(java.util.Locale.US).contains("SSL")) {
                        supportedProtocols.add(protocol);
                    }
                }
                protocols = supportedProtocols.toArray(new String[0]);
            } finally {
                socket.close();
            }
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * Retains the legacy no-argument construction API while using platform trust.
     * No process-wide TLS defaults are modified.
     */
    public SSLCompat() {
        try {
            factory = SystemTls.create().socketFactory();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to initialize platform TLS", e);
        }
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return factory.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return factory.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
        return upgradeTLS(factory.createSocket(s, host, port, autoClose));
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return upgradeTLS(factory.createSocket(host, port));
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        return upgradeTLS(factory.createSocket(host, port, localHost, localPort));
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return upgradeTLS(factory.createSocket(host, port));
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        return upgradeTLS(factory.createSocket(address, port, localAddress, localPort));
    }

    private Socket upgradeTLS(Socket socket) {
        if (socket instanceof SSLSocket && protocols != null) {
            ((SSLSocket) socket).setEnabledProtocols(protocols);
        }
        return socket;
    }
}
