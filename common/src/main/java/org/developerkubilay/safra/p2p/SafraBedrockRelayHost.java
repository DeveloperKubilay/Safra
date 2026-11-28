package org.developerkubilay.safra.p2p;

import org.developerkubilay.safra.p2p.turn.P2pTurnCredentials;
import org.developerkubilay.safra.p2p.turn.P2pTurnDatagramTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class SafraBedrockRelayHost implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(SafraBedrockRelayHost.class);
    private static final byte[] HOST_HELLO = "BRLY_HOST".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HOST_OK = "BRLY_OK".getBytes(StandardCharsets.US_ASCII);
    private static final String TCP_HELLO_PREFIX = "BRLY_TCP1 ";
    private static final String TCP_OK = "BRLY_TCP_OK";
    private static final int TCP_OPEN = 1;
    private static final int TCP_DATA = 2;
    private static final int TCP_CLOSE = 3;
    private static final int TCP_PING = 4;
    private static final int TCP_MAX_FRAME = 65_536;
    private static final long PERMISSION_CACHE_MS = 210_000L;
    private static final Pattern CONTENT_LENGTH_PATTERN = Pattern.compile("(?im)^Content-Length:\\s*(\\d+)");
    private static final Pattern CHUNKED_PATTERN = Pattern.compile("(?im)^Transfer-Encoding:\\s*.*\\bchunked\\b\\r?\\n?");
    private static final Pattern EXPECT_100_PATTERN = Pattern.compile("(?im)^Expect:\\s*100-continue\\s*\\r?\\n?");
    private static final Pattern SDP_CANDIDATE_PATTERN = Pattern.compile("(?m)^a=candidate:\\S+\\s+\\S+\\s+\\S+\\s+\\S+\\s+(\\S+)\\s+\\d+.*$");
    private static final int MAX_DATAGRAM_SIZE = 65_507;
    private static final long PLAYER_IDLE_MS = 150_000L;
    private static final long HOST_HEARTBEAT_SECONDS = 15L;
    private final String sessionCode;
    private final Consumer<String> readyHandler;
    private final Runnable unavailableHandler;
    private final ScheduledExecutorService scheduler = P2pRuntime.schedulerPool(1);
    private final Map<Integer, PlayerTunnel> players = new ConcurrentHashMap<>();
    private final Map<Integer, TcpSignalingTunnel> tcpConns = new ConcurrentHashMap<>();
    private final Map<InetSocketAddress, TurnPeerBridge> turnPeers = new ConcurrentHashMap<>();
    private final Map<InetAddress, Long> permittedTurnIps = new ConcurrentHashMap<>();
    private final Object tcpWriteLock = new Object();
    private final Object turnInitLock = new Object();

    private volatile DatagramSocket relaySocket;
    private volatile Socket tcpRelaySocket;
    private volatile OutputStream tcpRelayOut;
    private volatile P2pTurnDatagramTransport bedrockTurn;
    private volatile InetSocketAddress relayAddress;
    private volatile Set<String> relayHostIps = Set.of();
    private volatile InetSocketAddress geyserAddress;
    private volatile InetSocketAddress geyserWebrtcAddress;
    private volatile boolean closed;

    SafraBedrockRelayHost(String sessionCode, Consumer<String> readyHandler, Runnable unavailableHandler) {
        this.sessionCode = sessionCode;
        this.readyHandler = readyHandler;
        this.unavailableHandler = unavailableHandler;
    }

    void start() {
        P2pRuntime.start("safra-bedrock-relay-start", this::startRelay);
    }

    private void startRelay() {
        try {
            P2pOptionalIntegrations.GeyserListener listener = awaitGeyserListener();
            if (listener == null || closed) {
                return;
            }
            geyserAddress = resolveGeyserAddress(listener.address(), listener.port());
            geyserWebrtcAddress = resolveGeyserAddress(listener.address(), listener.webrtcPort());

            SafraRendezvousClient.BedrockRelay relayRequest = SafraRendezvousClient.requestBedrockRelay(sessionCode);
            if (relayRequest == null || closed) {
                notifyUnavailable();
                return;
            }

            String strippedRelayHost = stripBrackets(relayRequest.host());
            relayHostIps = resolveHostIpStrings(strippedRelayHost);
            relayAddress = new InetSocketAddress(InetAddress.getByName(strippedRelayHost), relayRequest.port());

            boolean tcpReady = !relayRequest.token().isBlank() && connectTcpTunnel(relayRequest.token());
            if (closed) {
                return;
            }
            if (tcpReady) {
                P2pRuntime.start("safra-bedrock-tcp", this::readTcpFrames);
                readyHandler.accept(displayAddress(relayRequest.host(), relayRequest.port()));
                scheduler.scheduleAtFixedRate(this::sendHeartbeat, HOST_HEARTBEAT_SECONDS, HOST_HEARTBEAT_SECONDS, TimeUnit.SECONDS);
                scheduler.scheduleAtFixedRate(this::removeIdlePlayers, 30, 30, TimeUnit.SECONDS);
            }

            DatagramSocket socket = new DatagramSocket();
            socket.connect(relayAddress);
            socket.setSoTimeout(1_000);
            relaySocket = socket;

            if (!registerHost(socket)) {
                socket.close();
                relaySocket = null;
                if (!tcpReady && !closed) {
                    notifyUnavailable();
                }
                return;
            }
            if (closed) {
                return;
            }
            if (!tcpReady) {
                readyHandler.accept(displayAddress(relayRequest.host(), relayRequest.port()));
                scheduler.scheduleAtFixedRate(this::sendHeartbeat, HOST_HEARTBEAT_SECONDS, HOST_HEARTBEAT_SECONDS, TimeUnit.SECONDS);
                scheduler.scheduleAtFixedRate(this::removeIdlePlayers, 30, 30, TimeUnit.SECONDS);
            }
            receiveRelayPackets(socket);
        } catch (IOException | RuntimeException exception) {
            if (!closed) {
                LOGGER.warn("Safra Bedrock relay could not start: {}", exception.toString());
                notifyUnavailable();
            }
        }
    }

    private P2pOptionalIntegrations.GeyserListener awaitGeyserListener() {
        for (int attempt = 0; attempt < 20 && !closed; attempt++) {
            P2pOptionalIntegrations.GeyserListener listener = P2pOptionalIntegrations.geyserListener();
            if (listener != null) {
                return listener;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(250);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        if (!closed) {
            LOGGER.warn("Safra found Geyser but its Bedrock listener was not ready");
        }
        return null;
    }

    private boolean registerHost(DatagramSocket socket) throws IOException {
        byte[] buffer = new byte[32];
        for (int attempt = 0; attempt < 10 && !closed; attempt++) {
            socket.send(new DatagramPacket(HOST_HELLO, HOST_HELLO.length));
            try {
                DatagramPacket response = new DatagramPacket(buffer, buffer.length);
                socket.receive(response);
                if (response.getLength() == HOST_OK.length
                    && Arrays.equals(HOST_OK, Arrays.copyOf(response.getData(), response.getLength()))) {
                    return true;
                }
            } catch (SocketTimeoutException ignored) {
            }
        }
        return false;
    }

    private void receiveRelayPackets(DatagramSocket socket) {
        byte[] buffer = new byte[MAX_DATAGRAM_SIZE];
        while (!closed) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
                if (packet.getLength() == HOST_OK.length
                    && Arrays.equals(HOST_OK, Arrays.copyOf(packet.getData(), packet.getLength()))) {
                    continue;
                }
                if (packet.getLength() < 3) {
                    continue;
                }
                int playerId = (packet.getData()[0] & 0xff) << 8 | packet.getData()[1] & 0xff;
                PlayerTunnel player = players.computeIfAbsent(playerId, this::createPlayerTunnel);
                if (player != null) {
                    try {
                        player.sendToGeyser(packet.getData(), 2, packet.getLength() - 2);
                    } catch (IOException exception) {
                        if (players.remove(playerId, player)) {
                            player.close();
                        }
                        LOGGER.debug("Safra local Geyser tunnel {} send failed: {}", playerId, exception.toString());
                    }
                }
            } catch (SocketTimeoutException ignored) {
            } catch (IOException exception) {
                if (!closed) {
                    LOGGER.warn("Safra Bedrock relay receive failed: {}", exception.toString());
                }
                return;
            }
        }
    }

    private PlayerTunnel createPlayerTunnel(int playerId) {
        try {
            PlayerTunnel player = new PlayerTunnel(playerId, geyserAddress);
            player.start();
            if (SafraBuildInfo.diagnostics()) {
                LOGGER.info("Safra relayed Bedrock player {} to the local Geyser on {}", playerId, geyserAddress);
            }
            return player;
        } catch (IOException exception) {
            LOGGER.warn("Safra could not open local Geyser tunnel for Bedrock player {}: {}", playerId, exception.toString());
            return null;
        }
    }

    private void sendHeartbeat() {
        if (closed) {
            return;
        }
        DatagramSocket socket = relaySocket;
        if (socket != null && !socket.isClosed()) {
            try {
                socket.send(new DatagramPacket(HOST_HELLO, HOST_HELLO.length));
            } catch (IOException exception) {
                if (!closed) {
                    LOGGER.warn("Safra Bedrock relay heartbeat failed: {}", exception.toString());
                }
            }
        }
        sendTcpFrame(TCP_PING, 0, null, 0, 0);
    }

    private void removeIdlePlayers() {
        long cutoff = System.currentTimeMillis() - PLAYER_IDLE_MS;
        players.forEach((playerId, player) -> {
            if (player.lastSeen < cutoff && players.remove(playerId, player)) {
                player.close();
            }
        });
        turnPeers.forEach((peerAddr, bridge) -> {
            if (bridge.lastSeen < cutoff && turnPeers.remove(peerAddr, bridge)) {
                bridge.close();
            }
        });
    }

    private void notifyUnavailable() {
        if (!closed) {
            close();
            unavailableHandler.run();
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        scheduler.shutdownNow();
        DatagramSocket socket = relaySocket;
        if (socket != null) {
            socket.close();
        }
        closeQuietly(tcpRelaySocket);
        tcpConns.values().forEach(TcpSignalingTunnel::close);
        tcpConns.clear();
        if (bedrockTurn != null) {
            bedrockTurn.close();
        }
        turnPeers.values().forEach(TurnPeerBridge::close);
        turnPeers.clear();
        players.values().forEach(PlayerTunnel::close);
        players.clear();
    }

    private InetSocketAddress resolveGeyserAddress(String rawHost, int port) throws IOException {
        String host = stripBrackets(rawHost);
        InetAddress address = InetAddress.getByName(host);
        if (address.isAnyLocalAddress()) {
            address = InetAddress.getByName(host.contains(":") ? "::1" : "127.0.0.1");
        }
        return new InetSocketAddress(address, port);
    }

    private Set<String> resolveHostIpStrings(String host) {
        Set<String> ips = new LinkedHashSet<>();
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                ips.add(address.getHostAddress());
            }
        } catch (IOException ignored) {
        }
        return Set.copyOf(ips);
    }

    private boolean connectTcpTunnel(String token) {
        Socket socket = new Socket();
        try {
            socket.connect(relayAddress, 8_000);
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            out.write((TCP_HELLO_PREFIX + token + "\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String ack = readLineAscii(in, 64);
            if (!TCP_OK.equals(ack)) {
                LOGGER.warn("Safra Bedrock TCP tunnel rejected by relay: {}", ack);
                closeQuietly(socket);
                return false;
            }
            socket.setSoTimeout(0);
            tcpRelaySocket = socket;
            tcpRelayOut = out;
            if (SafraBuildInfo.diagnostics()) {
                LOGGER.info("Safra Bedrock TCP signaling tunnel active on {}", relayAddress);
            }
            return true;
        } catch (IOException exception) {
            closeQuietly(socket);
            if (!closed) {
                LOGGER.warn("Safra Bedrock TCP signaling tunnel failed: {}", exception.toString());
            }
            return false;
        }
    }

    private void readTcpFrames() {
        Socket socket = tcpRelaySocket;
        if (socket == null) {
            return;
        }
        try {
            DataInputStream dataIn = new DataInputStream(socket.getInputStream());
            while (!closed) {
                int type;
                try {
                    type = dataIn.readUnsignedByte();
                } catch (EOFException eof) {
                    return;
                }
                int connId = dataIn.readUnsignedShort();
                int length = dataIn.readInt();
                if (length < 0 || length > TCP_MAX_FRAME) {
                    return;
                }
                byte[] payload = new byte[length];
                if (length > 0) {
                    dataIn.readFully(payload);
                }
                if (type == TCP_OPEN) {
                    String clientIp = new String(payload, StandardCharsets.UTF_8);
                    TcpSignalingTunnel conn = new TcpSignalingTunnel(connId, clientIp);
                    tcpConns.put(connId, conn);
                    conn.start();
                } else if (type == TCP_DATA) {
                    TcpSignalingTunnel conn = tcpConns.get(connId);
                    if (conn != null) {
                        conn.offer(payload);
                    }
                } else if (type == TCP_CLOSE) {
                    TcpSignalingTunnel conn = tcpConns.remove(connId);
                    if (conn != null) {
                        conn.close();
                    }
                }
            }
        } catch (IOException exception) {
            if (!closed) {
                LOGGER.warn("Safra Bedrock TCP signaling tunnel closed: {}", exception.toString());
            }
        } finally {
            closeQuietly(socket);
            tcpRelaySocket = null;
            tcpRelayOut = null;
            tcpConns.values().forEach(TcpSignalingTunnel::close);
            tcpConns.clear();
        }
    }

    private void sendTcpFrame(int type, int connId, byte[] data, int offset, int length) {
        OutputStream out = tcpRelayOut;
        if (out == null || closed) {
            return;
        }
        synchronized (tcpWriteLock) {
            try {
                byte[] header = new byte[7];
                header[0] = (byte) type;
                header[1] = (byte) (connId >>> 8);
                header[2] = (byte) connId;
                header[3] = (byte) (length >>> 24);
                header[4] = (byte) (length >>> 16);
                header[5] = (byte) (length >>> 8);
                header[6] = (byte) length;
                out.write(header);
                if (length > 0 && data != null) {
                    out.write(data, offset, length);
                }
                out.flush();
            } catch (IOException exception) {
                closeQuietly(tcpRelaySocket);
            }
        }
    }

    private P2pTurnDatagramTransport ensureBedrockTurn() {
        P2pTurnDatagramTransport existing = bedrockTurn;
        if (existing != null && !existing.isClosed()) {
            return existing;
        }
        if (closed || P2pConstants.neverUseRelayServer()) {
            return null;
        }
        synchronized (turnInitLock) {
            existing = bedrockTurn;
            if (existing != null && !existing.isClosed()) {
                return existing;
            }
            try {
                P2pTurnCredentials credentials = SafraRendezvousClient.requestBedrockTurn(sessionCode);
                P2pTurnDatagramTransport turn = P2pTurnDatagramTransport.open(LOGGER, "bedrock", credentials);
                bedrockTurn = turn;
                P2pRuntime.start("safra-bedrock-turn-recv", () -> receiveTurnPackets(turn));
                if (SafraBuildInfo.diagnostics()) {
                    LOGGER.info("Safra Bedrock Cloudflare TURN fallback ready: {}", turn.relayAddress());
                } else {
                    LOGGER.debug("Safra Bedrock Cloudflare TURN fallback ready: {}", turn.relayAddress());
                }
                return turn;
            } catch (IOException exception) {
                LOGGER.warn("Safra Bedrock TURN fallback unavailable: {}", exception.toString());
                return null;
            }
        }
    }

    private void permitTurnIps(P2pTurnDatagramTransport turn, String clientIp, String offerSdp) {
        if (turn == null || turn.isClosed()) {
            return;
        }
        Set<InetAddress> targets = new LinkedHashSet<>();
        addPublicAddress(targets, clientIp);
        Matcher matcher = SDP_CANDIDATE_PATTERN.matcher(offerSdp);
        while (matcher.find()) {
            addPublicAddress(targets, matcher.group(1));
        }
        long now = System.currentTimeMillis();
        for (InetAddress address : targets) {
            Long lastPermitted = permittedTurnIps.get(address);
            if (lastPermitted != null && now - lastPermitted < PERMISSION_CACHE_MS) {
                continue;
            }
            try {
                turn.createPermission(address);
                permittedTurnIps.put(address, now);
            } catch (IOException exception) {
                LOGGER.debug("Safra Bedrock TURN permission failed for {}: {}", address.getHostAddress(), exception.toString());
            }
        }
    }

    private static void addPublicAddress(Set<InetAddress> targets, String rawIp) {
        if (rawIp == null || rawIp.isBlank() || !looksLikeIpLiteral(rawIp)) {
            return;
        }
        try {
            InetAddress address = InetAddress.getByName(rawIp);
            if (!address.isAnyLocalAddress()
                && !address.isLoopbackAddress()
                && !address.isLinkLocalAddress()
                && !address.isSiteLocalAddress()
                && !address.isMulticastAddress()) {
                targets.add(address);
            }
        } catch (IOException ignored) {
        }
    }

    private static boolean looksLikeIpLiteral(String value) {
        return value.indexOf('.') >= 0 && value.chars().allMatch(c -> (c >= '0' && c <= '9') || c == '.')
            || value.indexOf(':') >= 0;
    }

    private void receiveTurnPackets(P2pTurnDatagramTransport turn) {
        byte[] buffer = new byte[MAX_DATAGRAM_SIZE];
        while (!closed && !turn.isClosed()) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                turn.receive(packet);
            } catch (IOException exception) {
                if (!closed && !turn.isClosed()) {
                    LOGGER.debug("Safra Bedrock TURN receive failed: {}", exception.toString());
                }
                return;
            }
            if (!(packet.getSocketAddress() instanceof InetSocketAddress remoteAddress)) {
                continue;
            }
            TurnPeerBridge bridge = turnPeers.computeIfAbsent(remoteAddress, this::createTurnPeerBridge);
            if (bridge != null) {
                try {
                    bridge.sendToGeyser(packet.getData(), packet.getOffset(), packet.getLength());
                } catch (IOException exception) {
                    if (turnPeers.remove(remoteAddress, bridge)) {
                        bridge.close();
                    }
                }
            }
        }
    }

    private TurnPeerBridge createTurnPeerBridge(InetSocketAddress remotePeer) {
        try {
            TurnPeerBridge bridge = new TurnPeerBridge(remotePeer, geyserWebrtcAddress);
            bridge.start();
            return bridge;
        } catch (IOException exception) {
            LOGGER.warn("Safra could not open local WebRTC bridge for {}: {}", remotePeer, exception.toString());
            return null;
        }
    }

    private String rewriteAnswerSdp(String sdp, InetSocketAddress turnAddress) {
        String eol = sdp.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = sdp.split("\r\n|\n", -1);
        List<String> out = new ArrayList<>(lines.length + 2);
        String turnIp = turnAddress.getAddress().getHostAddress();
        String relayCandidate = "a=candidate:safra1 1 udp 16777215 " + turnIp + " " + turnAddress.getPort()
            + " typ relay raddr 0.0.0.0 rport 0";
        boolean inserted = false;
        for (String line : lines) {
            if (line.startsWith("a=candidate:")) {
                String[] parts = line.split(" ");
                if (parts.length >= 5 && relayHostIps.contains(parts[4])) {
                    continue;
                }
            }
            if (!inserted && line.equals("a=end-of-candidates")) {
                out.add(relayCandidate);
                inserted = true;
            }
            out.add(line);
        }
        if (!inserted) {
            int insertAt = out.size();
            while (insertAt > 0 && out.get(insertAt - 1).isEmpty()) {
                insertAt--;
            }
            out.add(insertAt, relayCandidate);
        }
        return String.join(eol, out);
    }

    private static String readLineAscii(InputStream in, int maxLen) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(32);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                return out.toString(StandardCharsets.US_ASCII);
            }
            if (b != '\r' && out.size() < maxLen) {
                out.write(b);
            }
        }
        return out.toString(StandardCharsets.US_ASCII);
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private String displayAddress(String relayHost, int relayPort) {
        String host = stripBrackets(relayHost);
        return host.contains(":") ? "[" + host + "]:" + relayPort : host + ":" + relayPort;
    }

    private String stripBrackets(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    private final class PlayerTunnel implements AutoCloseable {
        private final int playerId;
        private final DatagramSocket socket;
        private volatile long lastSeen = System.currentTimeMillis();

        private PlayerTunnel(int playerId, InetSocketAddress localGeyserAddress) throws IOException {
            this.playerId = playerId;
            socket = new DatagramSocket();
            socket.connect(localGeyserAddress);
            socket.setSoTimeout(1_000);
        }

        private void start() {
            P2pRuntime.start("safra-bedrock-player-" + playerId, this::receiveFromGeyser);
        }

        private void sendToGeyser(byte[] data, int offset, int length) throws IOException {
            socket.send(new DatagramPacket(data, offset, length));
            lastSeen = System.currentTimeMillis();
        }

        private void receiveFromGeyser() {
            byte[] payload = new byte[MAX_DATAGRAM_SIZE - 2];
            try {
                while (!closed && !socket.isClosed()) {
                    DatagramPacket packet = new DatagramPacket(payload, payload.length);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException ignored) {
                        continue;
                    }
                    byte[] frame = new byte[packet.getLength() + 2];
                    frame[0] = (byte) (playerId >>> 8);
                    frame[1] = (byte) playerId;
                    System.arraycopy(packet.getData(), packet.getOffset(), frame, 2, packet.getLength());
                    DatagramSocket activeRelaySocket = relaySocket;
                    if (activeRelaySocket != null && !activeRelaySocket.isClosed()) {
                        activeRelaySocket.send(new DatagramPacket(frame, frame.length));
                        lastSeen = System.currentTimeMillis();
                    }
                }
            } catch (IOException exception) {
                if (!closed && !socket.isClosed()) {
                    LOGGER.debug("Safra local Geyser tunnel {} closed: {}", playerId, exception.toString());
                }
            } finally {
                players.remove(playerId, this);
                close();
            }
        }

        @Override
        public void close() {
            socket.close();
        }
    }

    private final class TurnPeerBridge implements AutoCloseable {
        private final InetSocketAddress peerAddress;
        private final DatagramSocket socket;
        private volatile long lastSeen = System.currentTimeMillis();

        private TurnPeerBridge(InetSocketAddress peerAddress, InetSocketAddress localWebrtcAddress) throws IOException {
            this.peerAddress = peerAddress;
            socket = new DatagramSocket();
            socket.connect(localWebrtcAddress);
            socket.setSoTimeout(1_000);
        }

        private void start() {
            P2pRuntime.start("safra-bedrock-turn-peer", this::receiveFromGeyser);
        }

        private void sendToGeyser(byte[] data, int offset, int length) throws IOException {
            socket.send(new DatagramPacket(data, offset, length));
            lastSeen = System.currentTimeMillis();
        }

        private void receiveFromGeyser() {
            byte[] buffer = new byte[MAX_DATAGRAM_SIZE];
            try {
                while (!closed && !socket.isClosed()) {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException ignored) {
                        continue;
                    }
                    P2pTurnDatagramTransport turn = bedrockTurn;
                    if (turn == null || turn.isClosed()) {
                        return;
                    }
                    turn.send(new DatagramPacket(packet.getData(), packet.getOffset(), packet.getLength(), peerAddress));
                    lastSeen = System.currentTimeMillis();
                }
            } catch (IOException exception) {
                if (!closed && !socket.isClosed()) {
                    LOGGER.debug("Safra Bedrock TURN bridge {} closed: {}", peerAddress, exception.toString());
                }
            } finally {
                turnPeers.remove(peerAddress, this);
                close();
            }
        }

        @Override
        public void close() {
            socket.close();
        }
    }

    private final class TcpSignalingTunnel implements AutoCloseable {
        private final int connId;
        private final String clientIp;
        private final BlockingQueue<byte[]> incoming = new LinkedBlockingQueue<>();
        private final ByteArrayOutputStream readBuf = new ByteArrayOutputStream();
        private volatile boolean connClosed;
        private volatile Socket geyserSocket;

        private TcpSignalingTunnel(int connId, String clientIp) {
            this.connId = connId;
            this.clientIp = clientIp;
        }

        private void start() {
            P2pRuntime.start("safra-bedrock-tcp-" + connId, this::run);
        }

        private void offer(byte[] data) {
            if (!connClosed && data.length > 0) {
                incoming.offer(data);
            }
        }

        private void run() {
            try (Socket local = new Socket()) {
                local.connect(geyserAddress, 3_000);
                local.setTcpNoDelay(true);
                geyserSocket = local;
                OutputStream localOut = local.getOutputStream();
                InputStream localIn = local.getInputStream();

                while (!closed && !connClosed) {
                    HttpMessage req = readIncomingHttp(localOut, localIn);
                    if (req == null) {
                        return;
                    }
                    String firstLine = req.startLine();
                    if (SafraBuildInfo.diagnostics()) {
                        LOGGER.info("Safra Bedrock TCP #{} ({}): {}", connId, clientIp, firstLine);
                    } else {
                        LOGGER.debug("Safra Bedrock TCP #{} ({}): {}", connId, clientIp, firstLine);
                    }
                    boolean isJoin = firstLine.startsWith("POST /v1/join/");
                    P2pTurnDatagramTransport turn = null;
                    if (isJoin) {
                        turn = ensureBedrockTurn();
                        permitTurnIps(turn, clientIp, new String(req.body(), StandardCharsets.UTF_8));
                        if (SafraBuildInfo.diagnostics()) {
                            LOGGER.info("Safra Bedrock NetherNet signaling join from {} (TURN={})",
                                clientIp, turn != null && turn.relayAddress() != null ? turn.relayAddress() : "off");
                        } else {
                            LOGGER.debug("Safra Bedrock NetherNet signaling join from {} (TURN={})",
                                clientIp, turn != null && turn.relayAddress() != null ? turn.relayAddress() : "off");
                        }
                    }

                    localOut.write(req.header().getBytes(StandardCharsets.ISO_8859_1));
                    if (req.body().length > 0) {
                        localOut.write(req.body());
                    }
                    localOut.flush();

                    HttpMessage resp = readStreamHttp(localIn);
                    if (resp == null) {
                        return;
                    }

                    byte[] respBody = resp.body();
                    String respHeader = resp.header();
                    if (isJoin && resp.startLine().contains(" 200 ") && turn != null && turn.relayAddress() != null) {
                        String rewritten = rewriteAnswerSdp(new String(respBody, StandardCharsets.UTF_8), turn.relayAddress());
                        respBody = rewritten.getBytes(StandardCharsets.UTF_8);
                        respHeader = replaceContentLength(respHeader, respBody.length);
                    }

                    sendTcpChunked(respHeader.getBytes(StandardCharsets.ISO_8859_1));
                    sendTcpChunked(respBody);
                }
            } catch (IOException exception) {
                if (!closed && !connClosed) {
                    LOGGER.debug("Safra Bedrock TCP conn {} closed: {}", connId, exception.toString());
                }
            } finally {
                tcpConns.remove(connId, this);
                close();
                sendTcpFrame(TCP_CLOSE, connId, null, 0, 0);
            }
        }

        private void sendTcpChunked(byte[] bytes) {
            for (int off = 0; off < bytes.length; off += TCP_MAX_FRAME) {
                int len = Math.min(TCP_MAX_FRAME, bytes.length - off);
                sendTcpFrame(TCP_DATA, connId, bytes, off, len);
            }
        }

        private HttpMessage readIncomingHttp(OutputStream localOut, InputStream localIn) throws IOException {
            boolean sentContinue = false;
            while (!connClosed && !closed) {
                byte[] current = readBuf.toByteArray();
                if (current.length > 0 && (current[0] < 'A' || current[0] > 'Z')) {
                    forwardRaw(current, localOut, localIn);
                    return null;
                }
                int headerEnd = indexOfHeaderEnd(current);
                if (headerEnd != -1) {
                    String header = new String(current, 0, headerEnd, StandardCharsets.ISO_8859_1);
                    if (!sentContinue && EXPECT_100_PATTERN.matcher(header).find()) {
                        sentContinue = true;
                        sendTcpChunked("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    }
                    if (CHUNKED_PATTERN.matcher(header).find()) {
                        ChunkedResult chunked = parseChunkedBody(current, headerEnd);
                        if (chunked != null) {
                            readBuf.reset();
                            if (current.length > chunked.totalEnd()) {
                                readBuf.write(current, chunked.totalEnd(), current.length - chunked.totalEnd());
                            }
                            String normalized = replaceContentLength(
                                CHUNKED_PATTERN.matcher(EXPECT_100_PATTERN.matcher(header).replaceAll("")).replaceAll(""),
                                chunked.body().length
                            );
                            return new HttpMessage(normalized, chunked.body());
                        }
                    } else {
                        int contentLength = Math.max(0, parseContentLength(header));
                        int total = headerEnd + contentLength;
                        if (current.length >= total) {
                            byte[] body = Arrays.copyOfRange(current, headerEnd, total);
                            readBuf.reset();
                            if (current.length > total) {
                                readBuf.write(current, total, current.length - total);
                            }
                            return new HttpMessage(EXPECT_100_PATTERN.matcher(header).replaceAll(""), body);
                        }
                    }
                }
                byte[] next;
                try {
                    next = incoming.take();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                if (next.length == 0) {
                    return null;
                }
                readBuf.write(next);
            }
            return null;
        }

        private ChunkedResult parseChunkedBody(byte[] data, int offset) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int pos = offset;
            while (true) {
                int lineEnd = -1;
                for (int i = pos; i <= data.length - 2; i++) {
                    if (data[i] == '\r' && data[i + 1] == '\n') {
                        lineEnd = i;
                        break;
                    }
                }
                if (lineEnd == -1) {
                    return null;
                }
                String sizeLine = new String(data, pos, lineEnd - pos, StandardCharsets.US_ASCII);
                int semi = sizeLine.indexOf(';');
                if (semi != -1) {
                    sizeLine = sizeLine.substring(0, semi);
                }
                int chunkSize;
                try {
                    chunkSize = Integer.parseInt(sizeLine.trim(), 16);
                } catch (NumberFormatException exception) {
                    throw new IOException("Invalid HTTP chunk size: " + sizeLine);
                }
                if (chunkSize == 0) {
                    if (data.length < lineEnd + 4) {
                        return null;
                    }
                    return new ChunkedResult(out.toByteArray(), lineEnd + 4);
                }
                int dataStart = lineEnd + 2;
                if (data.length < dataStart + chunkSize + 2) {
                    return null;
                }
                out.write(data, dataStart, chunkSize);
                pos = dataStart + chunkSize + 2;
            }
        }

        private void forwardRaw(byte[] initial, OutputStream localOut, InputStream localIn) throws IOException {
            if (SafraBuildInfo.diagnostics()) {
                LOGGER.info("Safra Bedrock TCP #{} ({}): non-HTTP/TLS probe ({}B)", connId, clientIp, initial.length);
            } else {
                LOGGER.debug("Safra Bedrock TCP #{} ({}): non-HTTP/TLS probe ({}B)", connId, clientIp, initial.length);
            }
            localOut.write(initial);
            localOut.flush();
            Socket local = geyserSocket;
            if (local != null) {
                local.setSoTimeout(2_000);
            }
            byte[] buf = new byte[8192];
            try {
                int read;
                while (!closed && !connClosed && (read = localIn.read(buf)) != -1) {
                    sendTcpFrame(TCP_DATA, connId, buf, 0, read);
                }
            } catch (SocketTimeoutException ignored) {
            }
        }

        private HttpMessage readStreamHttp(InputStream in) throws IOException {
            ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
            int state = 0;
            while (state < 4) {
                int b = in.read();
                if (b == -1) {
                    return null;
                }
                headerBytes.write(b);
                if (b == '\r' && (state == 0 || state == 2)) state++;
                else if (b == '\n' && (state == 1 || state == 3)) state++;
                else state = (b == '\r') ? 1 : 0;
            }
            String header = headerBytes.toString(StandardCharsets.ISO_8859_1);
            int contentLength = parseContentLength(header);
            if (contentLength >= 0) {
                byte[] body = in.readNBytes(contentLength);
                if (body.length < contentLength) {
                    throw new EOFException("Truncated HTTP response from Geyser");
                }
                return new HttpMessage(header, body);
            }
            return new HttpMessage(header, in.readAllBytes());
        }

        private int indexOfHeaderEnd(byte[] data) {
            for (int i = 0; i <= data.length - 4; i++) {
                if (data[i] == '\r' && data[i + 1] == '\n' && data[i + 2] == '\r' && data[i + 3] == '\n') {
                    return i + 4;
                }
            }
            return -1;
        }

        private int parseContentLength(String header) {
            if (CHUNKED_PATTERN.matcher(header).find()) {
                return -1;
            }
            Matcher matcher = CONTENT_LENGTH_PATTERN.matcher(header);
            return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
        }

        private String replaceContentLength(String header, int newLength) {
            Matcher matcher = CONTENT_LENGTH_PATTERN.matcher(header);
            if (matcher.find()) {
                return matcher.replaceFirst("Content-Length: " + newLength);
            }
            return header.substring(0, header.length() - 2) + "Content-Length: " + newLength + "\r\n\r\n";
        }

        @Override
        public void close() {
            connClosed = true;
            incoming.offer(new byte[0]);
            closeQuietly(geyserSocket);
        }
    }

    private record HttpMessage(String header, byte[] body) {
        String startLine() {
            int cr = header.indexOf('\r');
            return cr == -1 ? header : header.substring(0, cr);
        }
    }

    private record ChunkedResult(byte[] body, int totalEnd) {
    }
}
