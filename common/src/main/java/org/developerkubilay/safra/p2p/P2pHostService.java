package org.developerkubilay.safra.p2p;

import org.developerkubilay.safra.p2p.transport.P2pDatagramTransport;
import org.developerkubilay.safra.p2p.transport.P2pDirectDatagramTransport;
import org.developerkubilay.safra.p2p.turn.P2pTurnCredentials;
import org.apache.logging.log4j.Logger;
import org.developerkubilay.safra.util.SafraLogger;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class P2pHostService implements AutoCloseable {
    private static final Logger LOGGER = SafraLogger.get(P2pHostService.class);

    private final Map<Integer, ReliableTunnelConnection> connections = new ConcurrentHashMap<>();
    private final P2pStunClient stunClient = new P2pStunClient();
    private final ScheduledExecutorService scheduler = P2pRuntime.schedulerPool(4);
    private final int tcpPort;
    private final int token;
    private final InetAddress targetAddress;
    private final String preferredRendezvousCode;
    private final String worldCode;
    private final boolean allowRelayFallback;
    private final Runnable relayReadyHandler;

    private P2pDatagramTransport transport;
    private volatile P2pDatagramTransport relayFallbackTransport;
    private final Map<String, P2pStunClient.DiscoveredEndpoint> discoveredEndpoints = new ConcurrentHashMap<>();
    private final java.util.Set<Integer> acceptedTunnelTokens = java.util.Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    private final java.util.Set<Integer> unknownTokensSeen = java.util.Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    private final ReliableTunnelConnection.PacketSender primaryPacketSender =
        (outgoingPacket, outgoingRemoteAddress) -> sendPacket(transport, outgoingPacket, outgoingRemoteAddress);
    private final ReliableTunnelConnection.PacketSender relayPacketSender =
        (outgoingPacket, outgoingRemoteAddress) -> sendPacket(relayFallbackTransport, outgoingPacket, outgoingRemoteAddress);
    private SafraRendezvousClient.HostSession rendezvousSession;
    private volatile boolean primaryTransportRelay;
    private boolean relayReadyNotified;
    private boolean relayPublished;
    private volatile boolean closed;

    public P2pHostService(int tcpPort, int token) {
        this(tcpPort, token, P2pSockets.loopbackAddress(), null, true);
    }

    public P2pHostService(int tcpPort, int token, InetAddress targetAddress) {
        this(tcpPort, token, targetAddress, null, true);
    }

    public P2pHostService(int tcpPort, int token, String preferredRendezvousCode) {
        this(tcpPort, token, P2pSockets.loopbackAddress(), preferredRendezvousCode, true);
    }

    public P2pHostService(int tcpPort, int token, String preferredRendezvousCode, Runnable relayReadyHandler) {
        this(tcpPort, token, P2pSockets.loopbackAddress(), preferredRendezvousCode, null, true, relayReadyHandler);
    }

    public P2pHostService(int tcpPort, int token, String preferredRendezvousCode, String worldCode, Runnable relayReadyHandler) {
        this(tcpPort, token, P2pSockets.loopbackAddress(), preferredRendezvousCode, worldCode, true, relayReadyHandler);
    }

    public P2pHostService(int tcpPort, int token, InetAddress targetAddress, String preferredRendezvousCode) {
        this(tcpPort, token, targetAddress, preferredRendezvousCode, true);
    }

    public P2pHostService(int tcpPort, int token, InetAddress targetAddress, String preferredRendezvousCode, boolean allowRelayFallback) {
        this(tcpPort, token, targetAddress, preferredRendezvousCode, allowRelayFallback, () -> {
        });
    }

    public P2pHostService(int tcpPort, int token, InetAddress targetAddress, String preferredRendezvousCode, boolean allowRelayFallback,
                          Runnable relayReadyHandler) {
        this(tcpPort, token, targetAddress, preferredRendezvousCode, null, allowRelayFallback, relayReadyHandler);
    }

    public P2pHostService(int tcpPort, int token, InetAddress targetAddress, String preferredRendezvousCode, String worldCode, boolean allowRelayFallback,
                          Runnable relayReadyHandler) {
        this.tcpPort = tcpPort;
        this.token = token;
        this.targetAddress = targetAddress;
        this.preferredRendezvousCode = P2pShareCode.normalizeRendezvousCode(preferredRendezvousCode);
        this.worldCode = worldCode;
        this.allowRelayFallback = allowRelayFallback;
        this.relayReadyHandler = relayReadyHandler == null ? () -> {
        } : relayReadyHandler;
    }

    public P2pShareCode start() throws IOException {
        if (closed) {
            throw new IOException("Safra P2P host service was stopped");
        }

        int preferredUdpPort = P2pOptionalIntegrations.isVoiceChatAvailable() ? 0 : tcpPort;
        P2pTransportBinding binding = P2pUdpBindingFactory.createBestHostBinding(LOGGER, stunClient, preferredUdpPort, allowRelayFallback);
        transport = binding.transport();
        primaryTransportRelay = binding.relay();
        if (closed) {
            binding.close();
            throw new IOException("Safra P2P host service was stopped");
        }

        discoveredEndpoints.clear();
        discoveredEndpoints.putAll(binding.stunEndpoints());
        if (closed) {
            binding.close();
            throw new IOException("Safra P2P host service was stopped");
        }
        InetSocketAddress publishedEndpoint = preferredEndpoint(binding.publicEndpoints());
        if (publishedEndpoint == null && !P2pConstants.useApi30Rendezvous()) {
            binding.close();
            throw new IOException("Could not discover a public UDP endpoint");
        }

        P2pRuntime.start("safra-p2p-host-recv", () -> receiveLoop(transport, primaryTransportRelay));
        if (!primaryTransportRelay && !discoveredEndpoints.isEmpty()) {
            scheduler.scheduleAtFixedRate(this::refreshStunMapping, P2pConstants.STUN_REFRESH_MS,
                P2pConstants.STUN_REFRESH_MS, TimeUnit.MILLISECONDS);
        }

        P2pShareCode directShareCode = null;
        if (publishedEndpoint != null) {
            InetAddress address = publishedEndpoint.getAddress();
            String host = address == null ? publishedEndpoint.getHostString() : address.getHostAddress();
            LOGGER.debug("Safra P2P host UDP {} transport local port {}, published endpoint {}:{}",
                primaryTransportRelay ? "TURN" : "direct", transport.getLocalPort(), host, publishedEndpoint.getPort());
            directShareCode = new P2pShareCode(host, publishedEndpoint.getPort(), token);
        } else {
            LOGGER.debug("Safra P2P host UDP {} transport local port {}, no STUN endpoint; relay-required host flow will be attempted",
                primaryTransportRelay ? "TURN" : "direct", transport.getLocalPort());
        }

        Collection<InetSocketAddress> voicePublicEndpoints = P2pOptionalIntegrations.isVoiceChatAvailable()
            ? SafraVoiceTransportManager.getInstance().awaitHostVoiceEndpoints(tcpPort, P2pConstants.VOICE_HOST_WAIT_MS)
            : java.util.Collections.<InetSocketAddress>emptyList();

        try {
            rendezvousSession = SafraRendezvousClient.startHost(
                tcpPort,
                token,
                preferredRendezvousCode,
                worldCode,
                binding.publicEndpoints(),
                voicePublicEndpoints,
                this::announceJoiner,
                SafraVoiceTransportManager.getInstance()::punchHostVoiceEndpoint,
                this::ensureRelayAvailable
            );
            SafraVoiceTransportManager.getInstance().setHostSession(rendezvousSession);
            LOGGER.debug("Safra P2P rendezvous session registered. Code: {}", rendezvousSession.code());
            return P2pShareCode.rendezvous(rendezvousSession.code());
        } catch (IOException exception) {
            if (primaryTransportRelay) {
                LOGGER.warn("Safra P2P rendezvous registration failed while TURN relay was active", exception);
                throw exception;
            }
            if (directShareCode == null) {
                throw exception;
            }
            LOGGER.warn("Safra P2P rendezvous registration failed; falling back to direct UDP share code", exception);
            acceptedTunnelTokens.add(token);
            return directShareCode;
        }
    }

    public int tcpPort() {
        return tcpPort;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        connections.values().forEach(ReliableTunnelConnection::close);
        connections.clear();
        scheduler.shutdownNow();
        if (rendezvousSession != null) {
            SafraVoiceTransportManager.getInstance().clearHostSession(rendezvousSession);
            rendezvousSession.close();
            rendezvousSession = null;
        }
        if (transport != null && !transport.isClosed()) {
            transport.close();
        }
        if (relayFallbackTransport != null && !relayFallbackTransport.isClosed()) {
            relayFallbackTransport.close();
            relayFallbackTransport = null;
        }
        LOGGER.debug("Safra P2P host UDP transport closed for local Minecraft TCP port {}", tcpPort);
    }

    private void announceJoiner(InetSocketAddress remoteAddress, int tunnelToken) {
        acceptedTunnelTokens.add(tunnelToken);
        punchRemoteEndpoint(transport, remoteAddress, tunnelToken);
    }

    private void punchRemoteEndpoint(P2pDatagramTransport activeTransport, InetSocketAddress remoteAddress, int tunnelToken) {
        if (closed || remoteAddress == null || remoteAddress.isUnresolved() || tunnelToken == 0) {
            return;
        }

        if (SafraBuildInfo.diagnostics()) {
            LOGGER.info("Safra P2P host punching UDP endpoint {} for tunnel tag {}", remoteAddress, tunnelToken);
        } else {
            LOGGER.debug("Safra P2P host punching UDP endpoint {}", remoteAddress);
        }
        for (long delay : P2pConstants.PUNCH_DELAYS_MS) {
            try {
                scheduler.schedule(() -> sendPacket(activeTransport, P2pPacket.ack(tunnelToken, 0, 0), remoteAddress), delay, TimeUnit.MILLISECONDS);
            } catch (RuntimeException exception) {
                if (!closed) {
                    LOGGER.debug("Could not schedule UDP punch packet: {}", exception.toString());
                }
            }
        }

    }

    private void refreshStunMapping() {
        if (closed || primaryTransportRelay || discoveredEndpoints.isEmpty()) {
            return;
        }

        for (P2pStunClient.DiscoveredEndpoint endpoint : discoveredEndpoints.values()) {
            if (endpoint.stunServer() == null) {
                continue;
            }
            try {
                if (transport instanceof P2pDirectDatagramTransport) {
                    P2pDirectDatagramTransport directTransport = (P2pDirectDatagramTransport) transport;
                    stunClient.sendKeepAlive(directTransport.socket(), endpoint.stunServer());
                }
            } catch (IOException exception) {
                LOGGER.debug("STUN keepalive failed: {}", exception.toString());
            }
        }
    }

    private void receiveLoop(P2pDatagramTransport activeTransport, boolean relayTransportActive) {
        byte[] buffer = new byte[65535];
        while (!closed) {
            DatagramPacket datagramPacket = new DatagramPacket(buffer, buffer.length);
            try {
                activeTransport.receive(datagramPacket);
            } catch (SocketTimeoutException ignored) {
                continue;
            } catch (IOException exception) {
                if (!closed) {
                    LOGGER.debug("Safra P2P host UDP receive error: {}", exception.toString());
                    if (activeTransport != null && !activeTransport.isClosed()) {
                        continue;
                    }
                    LOGGER.warn("Safra P2P host stopped listening on UDP: {}", exception.toString());
                }
                return;
            }

            P2pStunClient.DiscoveredEndpoint stunEndpoint = relayTransportActive ? null : matchingStunEndpoint(datagramPacket.getSocketAddress());
            if (!relayTransportActive && stunEndpoint != null) {
                P2pStunClient.DiscoveredEndpoint refreshed = stunClient.tryParseResponse(datagramPacket);
                if (refreshed != null) {
                    P2pStunClient.DiscoveredEndpoint previous =
                        discoveredEndpoints.put(refreshed.family(), refreshed.withServer(stunEndpoint.stunServer()));
                    if (SafraBuildInfo.diagnostics() && previous != null
                        && !previous.publicAddress().equals(refreshed.publicAddress())) {
                        LOGGER.info("Safra P2P host public endpoint moved from {} to {}",
                            previous.publicAddress(), refreshed.publicAddress());
                    }
                }
                continue;
            }

            P2pPacket packet = P2pPacket.decode(datagramPacket.getData(), datagramPacket.getLength());
            if (packet == null) {
                continue;
            }

            if (!acceptedTunnelTokens.contains(packet.token())) {
                if (SafraBuildInfo.diagnostics() && unknownTokensSeen.add(packet.token())) {
                    LOGGER.info("Safra P2P host dropped a packet from {} with unknown tunnel tag {}",
                        datagramPacket.getSocketAddress(), packet.token());
                }
                continue;
            }

            InetSocketAddress remoteAddress = new InetSocketAddress(datagramPacket.getAddress(), datagramPacket.getPort());
            if (packet.connectionId() == 0 && packet.type() == P2pPacket.Type.ACK && packet.acknowledgement() == 0) {
                sendPacket(activeTransport, P2pPacket.ack(packet.token(), 0, 1), remoteAddress);
                continue;
            }
            if (packet.type() == P2pPacket.Type.OPEN) {
                handleOpen(packet, remoteAddress, activeTransport);
                continue;
            }

            ReliableTunnelConnection connection = connections.get(packet.connectionId());
            if (connection != null && connection.token() == packet.token()) {
                ReliableTunnelConnection.PacketSender sender = activeTransport == relayFallbackTransport
                    ? relayPacketSender : primaryPacketSender;
                connection.updateRoute(remoteAddress, sender);
                connection.handlePacket(packet);
            }
        }
    }

    private P2pStunClient.DiscoveredEndpoint matchingStunEndpoint(java.net.SocketAddress remoteAddress) {
        for (P2pStunClient.DiscoveredEndpoint endpoint : discoveredEndpoints.values()) {
            if (endpoint.matches(remoteAddress)) {
                return endpoint;
            }
        }
        return null;
    }

    private void handleOpen(P2pPacket packet, InetSocketAddress remoteAddress, P2pDatagramTransport activeTransport) {
        ReliableTunnelConnection.PacketSender sender = activeTransport == relayFallbackTransport
            ? relayPacketSender : primaryPacketSender;
        ReliableTunnelConnection existing = connections.get(packet.connectionId());
        if (existing != null) {
            if (existing.token() != packet.token()) {
                return;
            }
            existing.updateRoute(remoteAddress, sender);
            existing.sendOpenAck();
            return;
        }

        try {
            LOGGER.debug("Safra P2P host received tunnel open {} from {}", packet.connectionId(), remoteAddress);
            Socket tcpSocket = new Socket(targetAddress, tcpPort);
            ReliableTunnelConnection connection = new ReliableTunnelConnection(
                LOGGER,
                "host",
                packet.token(),
                packet.connectionId(),
                remoteAddress,
                tcpSocket,
                sender,
                connections::remove,
                scheduler,
                false,
                null
            );
            ReliableTunnelConnection raced = connections.putIfAbsent(packet.connectionId(), connection);
            if (raced != null) {
                tcpSocket.close();
                if (raced.token() == packet.token()) {
                    raced.updateRoute(remoteAddress, sender);
                    raced.sendOpenAck();
                }
                return;
            }

            connection.start();
            connection.sendOpenAck();
            LOGGER.debug("Safra P2P host tunnel {} connected to local Minecraft TCP {}:{}", packet.connectionId(), targetAddress.getHostAddress(), tcpPort);
        } catch (IOException exception) {
            LOGGER.warn("Safra P2P host could not open local Minecraft TCP tunnel {}: {}", packet.connectionId(), exception.toString());
            sendPacket(P2pPacket.close(packet.token(), packet.connectionId()), remoteAddress);
        }
    }

    private void sendPacket(P2pDatagramTransport activeTransport, P2pPacket packet, InetSocketAddress remoteAddress) {
        if (closed || activeTransport == null || activeTransport.isClosed()) {
            return;
        }

        byte[] encoded = packet.encode();
        try {
            activeTransport.send(new DatagramPacket(encoded, encoded.length, remoteAddress));
        } catch (IOException exception) {
            LOGGER.debug("Host UDP send failed: {}", exception.toString());
        }
    }

    private void sendPacket(P2pPacket packet, InetSocketAddress remoteAddress) {
        sendPacket(transport, packet, remoteAddress);
    }

    private synchronized void ensureRelayAvailable(InetSocketAddress joinerRelayAddress, int tunnelToken) {
        if (tunnelToken != 0) {
            acceptedTunnelTokens.add(tunnelToken);
        }
        if (closed || primaryTransportRelay || !allowRelayFallback || P2pConstants.neverUseRelayServer()) {
            return;
        }

        if (relayFallbackTransport != null && !relayFallbackTransport.isClosed()) {
            publishRelayReady();
            notifyRelayReady();
            if (joinerRelayAddress != null) {
                punchRemoteEndpoint(relayFallbackTransport, joinerRelayAddress, tunnelToken);
            }
            return;
        }

        try {
            P2pTurnCredentials pendingCredentials = rendezvousSession == null ? null : rendezvousSession.consumePendingRelayCredentials();
            P2pTransportBinding relayBinding = pendingCredentials == null
                ? P2pUdpBindingFactory.createTurnBinding(LOGGER, "host")
                : P2pUdpBindingFactory.createTurnBinding(LOGGER, "host", pendingCredentials);
            relayFallbackTransport = relayBinding.transport();
            P2pRuntime.start("safra-p2p-host-relay-recv", () -> receiveLoop(relayFallbackTransport, true));
            publishRelayReady(relayBinding.publicEndpoints());
            notifyRelayReady();
            if (SafraBuildInfo.diagnostics()) {
                LOGGER.info("Safra host TURN fallback ready: {}", P2pSockets.preferredEndpoint(relayBinding.publicEndpoints()));
            } else {
                LOGGER.info("Safra host TURN fallback ready");
            }
            if (joinerRelayAddress != null) {
                punchRemoteEndpoint(relayFallbackTransport, joinerRelayAddress, tunnelToken);
            }
        } catch (IOException exception) {
            LOGGER.warn("Safra P2P host relay provisioning failed", exception);
            if (rendezvousSession != null) {
                rendezvousSession.publishRelayFailure("auto", exception.getMessage());
            }
        }
    }

    private void publishRelayReady() {
        if (!(relayFallbackTransport instanceof org.developerkubilay.safra.p2p.turn.P2pTurnDatagramTransport)) {
            return;
        }
        org.developerkubilay.safra.p2p.turn.P2pTurnDatagramTransport turnTransport =
            (org.developerkubilay.safra.p2p.turn.P2pTurnDatagramTransport) relayFallbackTransport;
        publishRelayReady(java.util.Collections.singletonList(turnTransport.relayAddress()));
    }

    private void publishRelayReady(Collection<InetSocketAddress> publicEndpoints) {
        if (relayPublished || rendezvousSession == null || publicEndpoints == null || publicEndpoints.isEmpty()) {
            return;
        }

        try {
            rendezvousSession.publishRelay(publicEndpoints, "auto");
            relayPublished = true;
        } catch (IOException exception) {
            LOGGER.warn("Safra P2P host relay publish failed", exception);
        }
    }

    private void notifyRelayReady() {
        if (relayReadyNotified || closed) {
            return;
        }
        relayReadyNotified = true;
        try {
            relayReadyHandler.run();
        } catch (RuntimeException exception) {
            LOGGER.warn("Safra P2P host relay ready handler failed", exception);
        }
    }
    private InetSocketAddress preferredEndpoint(Collection<InetSocketAddress> endpoints) {
        if (endpoints == null) {
            return null;
        }

        InetSocketAddress ipv4 = null;
        InetSocketAddress fallback = null;
        for (InetSocketAddress endpoint : endpoints) {
            if (endpoint == null || endpoint.getAddress() == null) {
                continue;
            }
            if (fallback == null) {
                fallback = endpoint;
            }
            if ("ipv4".equals(P2pSockets.addressFamily(endpoint))) {
                ipv4 = endpoint;
                break;
            }
        }
        return ipv4 != null ? ipv4 : fallback;
    }

}
