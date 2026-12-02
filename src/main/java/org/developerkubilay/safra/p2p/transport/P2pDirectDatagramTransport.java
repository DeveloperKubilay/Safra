package org.developerkubilay.safra.p2p.transport;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.net.SocketAddress;

import org.developerkubilay.safra.p2p.P2pConstants;

public final class P2pDirectDatagramTransport implements P2pDatagramTransport {
    private final DatagramSocket socket;
    private final Object sendMonitor = new Object();

    public P2pDirectDatagramTransport(DatagramSocket socket) {
        this.socket = socket;
        try {
            socket.setSoTimeout(P2pConstants.DIRECT_TRANSPORT_SO_TIMEOUT_MS);
        } catch (SocketException ignored) {
        }
    }

    public DatagramSocket socket() {
        return socket;
    }

    @Override
    public void receive(DatagramPacket packet) throws IOException {
        socket.receive(packet);
    }

    @Override
    public void send(DatagramPacket packet) throws IOException {
        synchronized (sendMonitor) {
            socket.send(packet);
        }
    }

    @Override
    public int getLocalPort() {
        return socket.getLocalPort();
    }

    @Override
    public SocketAddress getLocalSocketAddress() {
        return socket.getLocalSocketAddress();
    }

    @Override
    public boolean isClosed() {
        return socket.isClosed();
    }

    @Override
    public void close() {
        socket.close();
    }
}
