package org.developerkubilay.safra.p2p.turn;

import org.developerkubilay.safra.p2p.P2pRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.apache.logging.log4j.Logger;
import org.developerkubilay.safra.util.SafraLogger;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
class P2pTurnDatagramTransportTest {
    @Test
    void retriesRefreshWhileTheExistingAllocationIsStillValid() throws Exception {
        try (Fixture fixture = new Fixture()) {
            set(fixture.transport, "allocationExpiresAtNanos", System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
            invoke(fixture.transport, "refreshAllocationSafely");
            assertFalse(fixture.transport.isClosed());
            fixture.discardRequest();
            FutureTask<Integer> reply = fixture.reply(P2pTurnProtocol.TURN_REFRESH_RESPONSE, 120);
            assertEquals(P2pTurnProtocol.TURN_REFRESH_REQUEST, reply.get(4, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while ((long) get(fixture.transport, "allocationExpiresAtNanos") - System.nanoTime() < TimeUnit.SECONDS.toNanos(100)
                && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue((long) get(fixture.transport, "allocationExpiresAtNanos") - System.nanoTime() > TimeUnit.SECONDS.toNanos(100));
            assertFalse(fixture.transport.isClosed());
        }
    }

    @Test
    void closesAnExpiredAllocationInsteadOfRetryingForever() throws Exception {
        try (Fixture fixture = new Fixture()) {
            set(fixture.transport, "allocationExpiresAtNanos", System.nanoTime() - 1);
            invoke(fixture.transport, "refreshAllocationSafely");
            assertTrue(fixture.transport.isClosed());
        }
    }

    @Test
    void schedulesShortAllocationsBeforeTheyExpire() throws Exception {
        try (Fixture fixture = new Fixture()) {
            set(fixture.transport, "grantedLifetimeSeconds", 10);
            invoke(fixture.transport, "scheduleRefresh");
            ScheduledFuture<?> task = (ScheduledFuture<?>) get(fixture.transport, "refreshTask");
            assertTrue(task.getDelay(TimeUnit.MILLISECONDS) > 0);
            assertTrue(task.getDelay(TimeUnit.MILLISECONDS) <= 5_000);
        }
    }

    @Test
    void recreatesExpiredPermissionsEvenWhenTheyRemainInTheCache() throws Exception {
        try (Fixture fixture = new Fixture()) {
            InetSocketAddress peer = new InetSocketAddress("192.0.2.1", 25565);
            Constructor<?> constructor = Class.forName(P2pTurnDatagramTransport.class.getName() + "$PeerChannel")
                .getDeclaredConstructor(int.class, InetSocketAddress.class);
            constructor.setAccessible(true);
            Map<String, Object> permissions = permissions(fixture.transport);
            permissions.put(P2pTurnProtocol.permissionKey(peer), constructor.newInstance(0x4000, peer));
            FutureTask<Integer> reply = fixture.reply(P2pTurnProtocol.TURN_CHANNEL_BIND_RESPONSE, null);
            Method method = P2pTurnDatagramTransport.class.getDeclaredMethod("ensureChannel", InetSocketAddress.class);
            method.setAccessible(true);
            method.invoke(fixture.transport, peer);
            assertEquals(P2pTurnProtocol.TURN_CHANNEL_BIND_REQUEST, reply.get(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void retriesPermissionRenewalAfterATransientFailure() throws Exception {
        try (Fixture fixture = new Fixture()) {
            InetSocketAddress peer = new InetSocketAddress("192.0.2.1", 25565);
            Constructor<?> constructor = Class.forName(P2pTurnDatagramTransport.class.getName() + "$PeerChannel")
                .getDeclaredConstructor(int.class, InetSocketAddress.class);
            constructor.setAccessible(true);
            Object permission = constructor.newInstance(0x4000, peer);
            long oldExpiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            set(permission, "expiresAtNanos", System.nanoTime() + TimeUnit.MINUTES.toNanos(5));
            set(permission, "permissionExpiresAtNanos", oldExpiry);
            Map<String, Object> permissions = permissions(fixture.transport);
            permissions.put(P2pTurnProtocol.permissionKey(peer), permission);
            invoke(fixture.transport, "renewChannels");
            assertSame(permission, permissions.get(P2pTurnProtocol.permissionKey(peer)));
            assertEquals(oldExpiry, get(permission, "permissionExpiresAtNanos"));
            fixture.discardRequest();
            FutureTask<Integer> reply = fixture.reply(P2pTurnProtocol.TURN_CHANNEL_BIND_RESPONSE, null);
            invoke(fixture.transport, "renewChannels");
            assertEquals(P2pTurnProtocol.TURN_CHANNEL_BIND_REQUEST, reply.get(2, TimeUnit.SECONDS));
            assertTrue((long) get(permission, "permissionExpiresAtNanos") > oldExpiry);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> permissions(P2pTurnDatagramTransport transport) throws Exception {
        return (Map<String, Object>) get(transport, "channelsByPeer");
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

    private static void invoke(Object target, String name) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        method.invoke(target);
    }

    @Test
    void sendsDeallocateRefreshOnCloseWhenAllocationIsActive() throws Exception {
        try (Fixture fixture = new Fixture()) {
            set(fixture.transport, "relayAddress", new InetSocketAddress("192.0.2.10", 3478));
            set(fixture.transport, "realm", "testrealm");
            set(fixture.transport, "nonce", "testnonce");
            FutureTask<Integer> deallocate = new FutureTask<Integer>(() -> {
                DatagramPacket request = new DatagramPacket(new byte[2_048], 2_048);
                fixture.server.receive(request);
                P2pTurnMessage parsed = P2pTurnMessage.parse(request.getData(), request.getLength());
                assertEquals(P2pTurnProtocol.TURN_REFRESH_REQUEST, parsed.type());
                byte[] lifetime = parsed.attribute(P2pTurnProtocol.ATTR_LIFETIME);
                org.junit.jupiter.api.Assertions.assertNotNull(lifetime);
                assertEquals(0, ByteBuffer.wrap(lifetime).getInt());
                return parsed.type();
            });
            P2pRuntime.start("safra-test-turn-deallocate", deallocate);
            fixture.transport.close();
            assertEquals(P2pTurnProtocol.TURN_REFRESH_REQUEST, deallocate.get(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void staggersUdpRaceToSecondaryAndCancelsSlowPrimary() throws Exception {
        final DatagramSocket silentPrimary = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        final DatagramSocket fastSecondary = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        final java.util.concurrent.atomic.AtomicInteger primaryPackets = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.CountDownLatch stopPrimary = new java.util.concurrent.CountDownLatch(1);
        P2pTurnDatagramTransport transport = null;
        try {
            silentPrimary.setSoTimeout(200);
            P2pRuntime.start("safra-test-silent-turn", () -> {
                byte[] buf = new byte[2_048];
                while (stopPrimary.getCount() > 0 && !silentPrimary.isClosed()) {
                    try {
                        silentPrimary.receive(new DatagramPacket(buf, buf.length));
                        primaryPackets.incrementAndGet();
                    } catch (java.net.SocketTimeoutException ignored) {
                    } catch (Exception ignored) {
                        break;
                    }
                }
            });
            InetSocketAddress relayed = new InetSocketAddress("192.0.2.50", 45000);
            FutureTask<Void> secondaryTask = startMockTurnAllocateServer(fastSecondary, relayed, null);
            P2pTurnCredentials credentials = new P2pTurnCredentials(
                java.util.Arrays.asList(
                    new P2pTurnCredentials.TurnServer("127.0.0.1", silentPrimary.getLocalPort()),
                    new P2pTurnCredentials.TurnServer("127.0.0.1", fastSecondary.getLocalPort())
                ),
                "user",
                "password",
                600
            );
            long startMs = System.currentTimeMillis();
            transport = P2pTurnDatagramTransport.open(SafraLogger.get(getClass()), "test-race", credentials);
            long elapsedMs = System.currentTimeMillis() - startMs;
            secondaryTask.get(3, TimeUnit.SECONDS);
            assertEquals(relayed, transport.relayAddress());
            assertTrue(primaryPackets.get() >= 1);
            assertTrue(elapsedMs < 3_500L, "Expected staggered race to finish before full dual-timeout, took " + elapsedMs + "ms");
        } finally {
            stopPrimary.countDown();
            if (transport != null) {
                transport.close();
            }
            silentPrimary.close();
            fastSecondary.close();
        }
    }

    @Test
    void skipsSecondaryUdpRaceWhenPrimaryRespondsPromptly() throws Exception {
        final DatagramSocket fastPrimary = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        final DatagramSocket unusedSecondary = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        final java.util.concurrent.atomic.AtomicInteger secondaryPackets = new java.util.concurrent.atomic.AtomicInteger();
        P2pTurnDatagramTransport transport = null;
        try {
            InetSocketAddress relayed = new InetSocketAddress("192.0.2.60", 46000);
            FutureTask<Void> primaryTask = startMockTurnAllocateServer(fastPrimary, relayed, null);
            unusedSecondary.setSoTimeout(300);
            P2pRuntime.start("safra-test-unused-turn", () -> {
                byte[] buf = new byte[2_048];
                while (!unusedSecondary.isClosed()) {
                    try {
                        unusedSecondary.receive(new DatagramPacket(buf, buf.length));
                        secondaryPackets.incrementAndGet();
                    } catch (java.net.SocketTimeoutException ignored) {
                    } catch (Exception ignored) {
                        break;
                    }
                }
            });
            P2pTurnCredentials credentials = new P2pTurnCredentials(
                java.util.Arrays.asList(
                    new P2pTurnCredentials.TurnServer("127.0.0.1", fastPrimary.getLocalPort()),
                    new P2pTurnCredentials.TurnServer("127.0.0.1", unusedSecondary.getLocalPort())
                ),
                "user",
                "password",
                600
            );
            transport = P2pTurnDatagramTransport.open(SafraLogger.get(getClass()), "test-fast-primary", credentials);
            primaryTask.get(3, TimeUnit.SECONDS);
            assertEquals(relayed, transport.relayAddress());
            assertEquals(0, secondaryPackets.get());
        } finally {
            if (transport != null) {
                transport.close();
            }
            fastPrimary.close();
            unusedSecondary.close();
        }
    }

    private static FutureTask<Void> startMockTurnAllocateServer(DatagramSocket server,
                                                                InetSocketAddress relayedAddress,
                                                                java.util.concurrent.atomic.AtomicInteger receivedCount) {
        FutureTask<Void> task = new FutureTask<Void>(() -> {
            server.setSoTimeout(4_000);
            for (int step = 0; step < 2; step++) {
                DatagramPacket packet = new DatagramPacket(new byte[2_048], 2_048);
                server.receive(packet);
                if (receivedCount != null) {
                    receivedCount.incrementAndGet();
                }
                P2pTurnMessage request = P2pTurnMessage.parse(packet.getData(), packet.getLength());
                org.junit.jupiter.api.Assertions.assertNotNull(request);
                assertEquals(P2pTurnProtocol.TURN_ALLOCATE_REQUEST, request.type());
                byte[] response = request.attribute(P2pTurnProtocol.ATTR_MESSAGE_INTEGRITY) == null
                    ? buildTurnErrorResponse(0x0113, request.transactionId(), 401, "Unauthorized", "testrealm", "testnonce")
                    : buildTurnAllocateSuccess(request.transactionId(), relayedAddress, 600);
                server.send(new DatagramPacket(response, response.length, packet.getSocketAddress()));
            }
            return null;
        });
        P2pRuntime.start("safra-test-mock-turn", task);
        return task;
    }

    private static byte[] buildTurnErrorResponse(int type, byte[] transactionId, int code,
                                                 String reason, String realm, String nonce) throws Exception {
        java.io.ByteArrayOutputStream attrs = new java.io.ByteArrayOutputStream();
        byte[] reasonBytes = reason.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] errorVal = new byte[4 + reasonBytes.length];
        errorVal[2] = (byte) (code / 100);
        errorVal[3] = (byte) (code % 100);
        System.arraycopy(reasonBytes, 0, errorVal, 4, reasonBytes.length);
        writeTurnAttr(attrs, P2pTurnProtocol.ATTR_ERROR_CODE, errorVal);
        writeTurnAttr(attrs, P2pTurnProtocol.ATTR_REALM, realm.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        writeTurnAttr(attrs, P2pTurnProtocol.ATTR_NONCE, nonce.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return wrapStunMessage(type, transactionId, attrs.toByteArray());
    }

    private static byte[] buildTurnAllocateSuccess(byte[] transactionId, InetSocketAddress relayed, int lifetime) throws Exception {
        java.io.ByteArrayOutputStream attrs = new java.io.ByteArrayOutputStream();
        byte[] rawIp = relayed.getAddress().getAddress();
        ByteBuffer xor = ByteBuffer.allocate(8);
        xor.put((byte) 0).put((byte) 0x01);
        xor.putShort((short) (relayed.getPort() ^ (P2pTurnProtocol.MAGIC_COOKIE >>> 16)));
        byte[] cookie = ByteBuffer.allocate(4).putInt(P2pTurnProtocol.MAGIC_COOKIE).array();
        for (int i = 0; i < 4; i++) {
            xor.put((byte) (rawIp[i] ^ cookie[i]));
        }
        writeTurnAttr(attrs, P2pTurnProtocol.ATTR_XOR_RELAYED_ADDRESS, xor.array());
        writeTurnAttr(attrs, P2pTurnProtocol.ATTR_LIFETIME, ByteBuffer.allocate(4).putInt(lifetime).array());
        return wrapStunMessage(P2pTurnProtocol.TURN_ALLOCATE_RESPONSE, transactionId, attrs.toByteArray());
    }

    private static void writeTurnAttr(java.io.ByteArrayOutputStream out, int type, byte[] value) throws Exception {
        out.write((type >>> 8) & 0xFF);
        out.write(type & 0xFF);
        out.write((value.length >>> 8) & 0xFF);
        out.write(value.length & 0xFF);
        out.write(value);
        int padding = (4 - (value.length & 3)) & 3;
        for (int i = 0; i < padding; i++) {
            out.write(0);
        }
    }

    private static byte[] wrapStunMessage(int type, byte[] transactionId, byte[] attrs) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write((type >>> 8) & 0xFF);
        out.write(type & 0xFF);
        out.write((attrs.length >>> 8) & 0xFF);
        out.write(attrs.length & 0xFF);
        out.write(ByteBuffer.allocate(4).putInt(P2pTurnProtocol.MAGIC_COOKIE).array());
        out.write(transactionId);
        out.write(attrs);
        return out.toByteArray();
    }

    private static final class Fixture implements AutoCloseable {
        private final DatagramSocket server = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        private final P2pTurnDatagramTransport transport;

        private Fixture() throws Exception {
            DatagramSocket client = new DatagramSocket(0, InetAddress.getLoopbackAddress());
            client.connect(server.getLocalSocketAddress());
            server.setSoTimeout(4_000);
            Constructor<?> constructor = P2pTurnDatagramTransport.class.getDeclaredConstructor(Logger.class, String.class,
                DatagramSocket.class, Socket.class, InetSocketAddress.class, String.class, int.class, String.class, String.class);
            constructor.setAccessible(true);
            transport = (P2pTurnDatagramTransport) constructor.newInstance(SafraLogger.get(getClass()), "test", client, null,
                server.getLocalSocketAddress(), "UDP", 100, "user", "password");
            set(transport, "realm", "test");
            set(transport, "nonce", "test");
            P2pRuntime.start("safra-test-turn-recv", () -> {
                try {
                    invoke(transport, "receiveLoop");
                } catch (Exception exception) {
                    throw new RuntimeException(exception);
                }
            });
        }

        private FutureTask<Integer> reply(int responseType, Integer lifetime) {
            FutureTask<Integer> reply = new FutureTask<Integer>(() -> {
                DatagramPacket request = new DatagramPacket(new byte[2_048], 2_048);
                server.receive(request);
                byte[] response = new byte[lifetime == null ? 20 : 28];
                ByteBuffer buffer = ByteBuffer.wrap(response);
                buffer.putShort((short) responseType).putShort((short) (response.length - 20))
                    .putInt(P2pTurnProtocol.MAGIC_COOKIE).put(request.getData(), 8, 12);
                if (lifetime != null) {
                    buffer.putShort((short) P2pTurnProtocol.ATTR_LIFETIME).putShort((short) 4).putInt(lifetime);
                }
                server.send(new DatagramPacket(response, response.length, request.getSocketAddress()));
                return Short.toUnsignedInt(ByteBuffer.wrap(request.getData()).getShort());
            });
            P2pRuntime.start("safra-test-turn-reply", reply);
            return reply;
        }

        private void discardRequest() throws Exception {
            server.setSoTimeout(25);
            try {
                while (true) {
                    server.receive(new DatagramPacket(new byte[2_048], 2_048));
                }
            } catch (java.net.SocketTimeoutException ignored) {
            } finally {
                server.setSoTimeout(4_000);
            }
        }

        @Override
        public void close() {
            transport.close();
            server.close();
        }
    }
}
