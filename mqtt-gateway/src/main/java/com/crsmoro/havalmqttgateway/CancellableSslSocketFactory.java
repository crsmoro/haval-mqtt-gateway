package com.crsmoro.havalmqttgateway;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.HashSet;
import java.util.Set;
import javax.net.ssl.SSLSocketFactory;

/** Tracks the provider's actual sockets without changing TLS, hostname or SNI behavior. */
final class CancellableSslSocketFactory extends SSLSocketFactory {
    private final SSLSocketFactory delegate;
    private final Set<Socket> sockets = new HashSet<>();
    private boolean stopped;

    CancellableSslSocketFactory(SSLSocketFactory delegate) { this.delegate = delegate; }
    synchronized void shutdown() {
        stopped = true;
        for (Socket socket : sockets) {
            try { socket.close(); } catch (IOException ignored) { }
        }
        sockets.clear();
    }
    private Socket register(Socket socket) { sockets.add(socket); return socket; }
    private void checkOpen() throws SocketException { if (stopped) throw new SocketException("TLS factory is shut down"); }
    @Override public String[] getDefaultCipherSuites() { return delegate.getDefaultCipherSuites(); }
    @Override public String[] getSupportedCipherSuites() { return delegate.getSupportedCipherSuites(); }
    @Override public synchronized Socket createSocket() throws IOException { checkOpen(); return register(delegate.createSocket()); }
    @Override public synchronized Socket createSocket(String host, int port) throws IOException { checkOpen(); return register(delegate.createSocket(host, port)); }
    @Override public synchronized Socket createSocket(InetAddress host, int port) throws IOException { checkOpen(); return register(delegate.createSocket(host, port)); }
    @Override public synchronized Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException { checkOpen(); return register(delegate.createSocket(host, port, local, localPort)); }
    @Override public synchronized Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException { checkOpen(); return register(delegate.createSocket(host, port, local, localPort)); }
    @Override public synchronized Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException { checkOpen(); return register(delegate.createSocket(socket, host, port, autoClose)); }
}
