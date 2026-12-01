package org.developerkubilay.safra.p2p;

import org.developerkubilay.safra.p2p.transport.P2pDirectDatagramTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class P2pClientProxyTest {
    @Test
    void retriesALostRouteProbeWithoutClosingTheOriginalTransport() throws Exception {
        try (Fixture fixture = new Fixture();
             DatagramSocket host = new DatagramSocket(0, P2pSockets.loopbackAddress());
             P2pDirectDatagramTransport candidate = new P2pDirectDatagramTransport(P2pSockets.datagramSocket())) {
            host.setSoTimeout(3_000);
            FutureTask<Void> responder = new FutureTask<Void>(() -> {
                DatagramPacket request = new DatagramPacket(new byte[1_210], 1_210);
                host.receive(request);
                request.setLength(1_210);
                host.receive(request);
                byte[] response = P2pPacket.ack(7, 0, 1).encode();
                host.send(new DatagramPacket(response, response.length, request.getSocketAddress()));
                return null;
            });
            P2pRuntime.start("safra-test-route-reply", responder);
            assertTrue(fixture.probe(candidate, (InetSocketAddress) host.getLocalSocketAddress()));
            responder.get(2, TimeUnit.SECONDS);
            assertFalse(fixture.original.isClosed());
            assertSame(fixture.original, get(fixture.proxy, "transport"));
            assertEquals(0, candidate.socket().getSoTimeout());
        }
    }

    @Test
    void rejectsWrongTokenAndStopsWhenTheOriginalRouteRecovers() throws Exception {
        try (Fixture fixture = new Fixture();
             DatagramSocket host = new DatagramSocket(0, P2pSockets.loopbackAddress());
             P2pDirectDatagramTransport candidate = new P2pDirectDatagramTransport(P2pSockets.datagramSocket())) {
            host.setSoTimeout(3_000);
            FutureTask<Void> responder = new FutureTask<Void>(() -> {
                DatagramPacket request = new DatagramPacket(new byte[1_210], 1_210);
                host.receive(request);
                byte[] response = P2pPacket.ack(999, 0, 1).encode();
                host.send(new DatagramPacket(response, response.length, request.getSocketAddress()));
                set(fixture.proxy, "lastPacketReceivedNanos", System.nanoTime());
                return null;
            });
            P2pRuntime.start("safra-test-route-reply", responder);
            assertFalse(fixture.probe(candidate, (InetSocketAddress) host.getLocalSocketAddress()));
            responder.get(2, TimeUnit.SECONDS);
            assertFalse(fixture.original.isClosed());
            assertSame(fixture.original, get(fixture.proxy, "transport"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void closingTheProxyAlsoClosesSocketsWaitingForRetry() throws Exception {
        try (P2pClientProxy proxy = new P2pClientProxy(new P2pShareCode("127.0.0.1", 25565, 7, null), () -> { });
             Socket socket = new Socket()) {
            ((Set<Socket>) get(proxy, "pendingRetrySockets")).add(socket);
            proxy.close();
            assertTrue(socket.isClosed());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void replacingARouteStartsItsReceiverAndClosesThePreviousSocket() throws Exception {
        try (Fixture fixture = new Fixture();
             DatagramSocket host = new DatagramSocket(0, P2pSockets.loopbackAddress());
             P2pDirectDatagramTransport candidate = new P2pDirectDatagramTransport(P2pSockets.datagramSocket())) {
            Class<?> routeClass = Class.forName(P2pClientProxy.class.getName() + "$RelayRoute");
            Constructor<?> constructor = routeClass.getDeclaredConstructor(P2pTransportBinding.class, InetSocketAddress.class, int.class);
            constructor.setAccessible(true);
            Object route = constructor.newInstance(
                new P2pTransportBinding(candidate, Collections.<InetSocketAddress>emptyList(),
                    Collections.<String, P2pStunClient.DiscoveredEndpoint>emptyMap(), false),
                host.getLocalSocketAddress(),
                7
            );
            Method activate = P2pClientProxy.class.getDeclaredMethod("activateRoute", routeClass);
            activate.setAccessible(true);
            activate.invoke(fixture.proxy, route);
            byte[] response = P2pPacket.openAck(7, 9).encode();
            host.send(new DatagramPacket(response, response.length,
                new InetSocketAddress(P2pSockets.loopbackAddress(), candidate.socket().getLocalPort())));
            Map<Integer, ReliableTunnelConnection> connections =
                (Map<Integer, ReliableTunnelConnection>) get(fixture.proxy, "connections");
            long deadline = System.currentTimeMillis() + 2_000L;
            while (!connections.get(9).isOpened() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertTrue(connections.get(9).isOpened());
            assertTrue(fixture.original.isClosed());
            assertFalse(candidate.isClosed());
        }
    }

    @Test
    void doesNotTriggerRecoveryDuringShortLagHiccup() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Method needsRecovery = P2pClientProxy.class.getDeclaredMethod("needsRecovery");
            needsRecovery.setAccessible(true);
            set(fixture.proxy, "lastPacketReceivedNanos", System.nanoTime() - TimeUnit.SECONDS.toNanos(5));
            assertFalse(((Boolean) needsRecovery.invoke(fixture.proxy)).booleanValue());
            set(fixture.proxy, "lastPacketReceivedNanos", System.nanoTime() - TimeUnit.SECONDS.toNanos(8));
            assertTrue(((Boolean) needsRecovery.invoke(fixture.proxy)).booleanValue());
        }
    }

    @Test
    void monitoredSocketDetectsLocalClientCancelImmediatelyAndPreservesPrefetchedBytes() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, P2pSockets.loopbackAddress());
             Socket client = new Socket(P2pSockets.loopbackAddress(), listener.getLocalPort());
             Socket accepted = listener.accept()) {
            final CountDownLatch disconnected = new CountDownLatch(1);
            P2pClientProxy.MonitoredClientSocket monitored =
                new P2pClientProxy.MonitoredClientSocket(accepted, socket -> disconnected.countDown());
            monitored.startWatching();
            client.getOutputStream().write(new byte[]{1, 2, 3, 4});
            client.getOutputStream().flush();
            Thread.sleep(100L);

            byte[] prefix = readExactly(monitored.getInputStream(), 4);
            assertArrayEquals(new byte[]{1, 2, 3, 4}, prefix);
            client.getOutputStream().write(new byte[]{5, 6});
            client.getOutputStream().flush();
            assertArrayEquals(new byte[]{5, 6}, readExactly(monitored.getInputStream(), 2));
            assertEquals(1L, disconnected.getCount());
            monitored.close();
        }

        try (ServerSocket listener = new ServerSocket(0, 1, P2pSockets.loopbackAddress());
             Socket client = new Socket(P2pSockets.loopbackAddress(), listener.getLocalPort());
             Socket accepted = listener.accept()) {
            final CountDownLatch disconnected = new CountDownLatch(1);
            P2pClientProxy.MonitoredClientSocket monitored =
                new P2pClientProxy.MonitoredClientSocket(accepted, socket -> disconnected.countDown());
            monitored.startWatching();
            client.close();
            assertTrue(disconnected.await(500L, TimeUnit.MILLISECONDS));
            assertTrue(monitored.isRemoteClosed());
            monitored.close();
        }
    }

    @Test
    void monitoredSocketReportsAvailableBytesAfterPrefetchedStreamCompletes() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, P2pSockets.loopbackAddress());
             Socket client = new Socket(P2pSockets.loopbackAddress(), listener.getLocalPort());
             Socket accepted = listener.accept()) {
            P2pClientProxy.MonitoredClientSocket monitored =
                new P2pClientProxy.MonitoredClientSocket(accepted, socket -> { });
            monitored.startWatching();
            client.getOutputStream().write(new byte[]{1, 2, 3, 4});
            client.getOutputStream().flush();
            Thread.sleep(100L);

            InputStream in = monitored.getInputStream();
            assertArrayEquals(new byte[]{1, 2, 3, 4}, readExactly(in, 4));
            assertEquals(0, in.available());

            client.getOutputStream().write(new byte[]{5, 6, 7});
            client.getOutputStream().flush();
            long deadline = System.currentTimeMillis() + 1_000L;
            while (in.available() <= 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(5L);
            }
            assertTrue(in.available() > 0);
            assertArrayEquals(new byte[]{5, 6, 7}, readExactly(in, 3));
            monitored.close();
        }
    }

    @Test
    void sendPingElicitsAcknowledgementFromPeer() throws Exception {
        ScheduledExecutorService scheduler = P2pRuntime.schedulerPool(2);
        List<P2pPacket> clientSent = Collections.synchronizedList(new ArrayList<P2pPacket>());
        List<P2pPacket> hostSent = Collections.synchronizedList(new ArrayList<P2pPacket>());
        try (ServerSocket listener = new ServerSocket(0, 1, P2pSockets.loopbackAddress());
             Socket clientSide = new Socket(P2pSockets.loopbackAddress(), listener.getLocalPort());
             Socket serverSide = listener.accept()) {
            ReliableTunnelConnection clientConn = new ReliableTunnelConnection(
                LoggerFactory.getLogger(getClass()),
                "client",
                7,
                11,
                new InetSocketAddress(P2pSockets.loopbackAddress(), 1),
                clientSide,
                (packet, addr) -> clientSent.add(packet),
                id -> { },
                scheduler,
                true
            );
            ReliableTunnelConnection hostConn = new ReliableTunnelConnection(
                LoggerFactory.getLogger(getClass()),
                "host",
                7,
                11,
                new InetSocketAddress(P2pSockets.loopbackAddress(), 2),
                serverSide,
                (packet, addr) -> hostSent.add(packet),
                id -> { },
                scheduler,
                false
            );
            try {
                clientConn.handlePacket(P2pPacket.openAck(7, 11));
                assertTrue(clientConn.isOpened());
                clientSent.clear();
                clientConn.sendPing();
                assertEquals(1, clientSent.size());
                P2pPacket ping = clientSent.get(0);
                assertEquals(P2pPacket.Type.DATA, ping.type());
                assertEquals(0, ping.sequence());
                hostConn.handlePacket(ping);
                assertFalse(hostSent.isEmpty());
                assertEquals(P2pPacket.Type.ACK, hostSent.get(hostSent.size() - 1).type());
            } finally {
                clientConn.close();
                hostConn.close();
            }
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void matchesOnlyTheOpenProxySocketEndpoint() throws Exception {
        try (P2pClientProxy proxy = new P2pClientProxy(new P2pShareCode("127.0.0.1", 25565, 7, null), () -> { });
             ServerSocket server = new ServerSocket(0, 16, P2pSockets.loopbackAddress())) {
            InetSocketAddress endpoint = (InetSocketAddress) server.getLocalSocketAddress();
            assertFalse(proxy.matchesProxyEndpoint(endpoint));
            set(proxy, "proxyServer", server);
            assertTrue(proxy.matchesProxyEndpoint(endpoint));
            assertFalse(proxy.matchesProxyEndpoint(null));
            assertFalse(proxy.matchesProxyEndpoint(new InetSocketAddress(P2pSockets.loopbackAddress(), 0)));
            assertFalse(proxy.matchesProxyEndpoint(InetSocketAddress.createUnresolved("localhost", endpoint.getPort())));
            assertFalse(proxy.matchesProxyEndpoint(new InetSocketAddress("192.0.2.1", endpoint.getPort())));
            assertFalse(proxy.matchesProxyEndpoint(new InetSocketAddress("127.0.0.2", endpoint.getPort())));
            proxy.close();
            assertFalse(proxy.matchesProxyEndpoint(endpoint));
        }
    }

    @Test
    void rejectsAClosedProxyListener() throws Exception {
        try (P2pClientProxy proxy = new P2pClientProxy(new P2pShareCode("127.0.0.1", 25565, 7, null), () -> { });
             ServerSocket server = new ServerSocket(0, 16, P2pSockets.loopbackAddress())) {
            InetSocketAddress endpoint = (InetSocketAddress) server.getLocalSocketAddress();
            set(proxy, "proxyServer", server);
            server.close();
            assertFalse(proxy.matchesProxyEndpoint(endpoint));
        }
    }

    @Test
    void classifiesEmptyHeaderParserErrorsAsRateLimited() {
        assertEquals(P2pErrorKind.RATE_LIMITED,
            P2pErrorKind.classify("java.io.IOException: HTTP/1.1 header parser received no bytes"));
    }

    private static byte[] readExactly(InputStream in, int length) throws IOException {
        byte[] result = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(result, offset, length - offset);
            if (read < 0) {
                throw new IOException("Unexpected EOF");
            }
            offset += read;
        }
        return result;
    }

    private static Object get(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class Fixture implements AutoCloseable {
        private final P2pClientProxy proxy = new P2pClientProxy(new P2pShareCode("127.0.0.1", 25565, 7, null), () -> { });
        private final P2pDirectDatagramTransport original = new P2pDirectDatagramTransport(P2pSockets.datagramSocket());

        @SuppressWarnings("unchecked")
        private Fixture() throws Exception {
            Class<?> backendInterface = Class.forName(SafraRendezvousClient.class.getName() + "$JoinSessionBackend");
            Object backend = Proxy.newProxyInstance(
                backendInterface.getClassLoader(),
                new Class<?>[]{backendInterface},
                (proxyObj, method, args) -> {
                    if ("tunnelToken".equals(method.getName()) || "hostTcpPort".equals(method.getName())) {
                        return 0;
                    }
                    return null;
                }
            );
            Constructor<?> constructor = SafraRendezvousClient.JoinSession.class.getDeclaredConstructor(String.class, backendInterface);
            constructor.setAccessible(true);
            set(proxy, "rendezvousSession", constructor.newInstance("test", backend));
            set(proxy, "transport", original);
            set(proxy, "tunnelToken", 7);
            set(proxy, "tunnelEstablished", Boolean.TRUE);
            set(proxy, "lastPacketReceivedNanos", System.nanoTime() - TimeUnit.SECONDS.toNanos(10));
            ReliableTunnelConnection connection = new ReliableTunnelConnection(
                LoggerFactory.getLogger(getClass()),
                "test",
                7,
                9,
                new InetSocketAddress(P2pSockets.loopbackAddress(), 1),
                new Socket(),
                (packet, remoteAddress) -> { },
                id -> { },
                P2pRuntime.singleScheduler(),
                true,
                null
            );
            ((Map<Integer, ReliableTunnelConnection>) get(proxy, "connections")).put(9, connection);
        }

        private boolean probe(P2pDirectDatagramTransport candidate, InetSocketAddress address) throws Exception {
            Method method = P2pClientProxy.class.getDeclaredMethod(
                "probeDirectRoute", P2pTransportBinding.class, InetSocketAddress.class, int.class, long.class);
            method.setAccessible(true);
            return ((Boolean) method.invoke(
                proxy,
                new P2pTransportBinding(candidate, Collections.<InetSocketAddress>emptyList(),
                    Collections.<String, P2pStunClient.DiscoveredEndpoint>emptyMap(), false),
                address,
                7,
                4_000L
            )).booleanValue();
        }

        @Override
        public void close() {
            proxy.close();
            original.close();
        }
    }
}
