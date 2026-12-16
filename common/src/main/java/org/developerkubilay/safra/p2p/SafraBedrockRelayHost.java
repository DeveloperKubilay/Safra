package org.developerkubilay.safra.p2p;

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
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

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
    private static final int TCP_PONG = 5;
    private static final int MAX_TCP_FRAME = 65_536;
    private static final int TCP_LOCAL_BUFFER_SIZE = 16_384;
    private static final int TCP_CONNECT_TIMEOUT_MS = 5_000;
    private static final long TCP_RECONNECT_DELAY_MS = 2_000L;
    private static final int MAX_HTTP_HEADER_BYTES = 8_192;
    private static final int MAX_DATAGRAM_SIZE = 65_507;
    private static final long PLAYER_IDLE_MS = 150_000L;
    private static final long HOST_HEARTBEAT_SECONDS = 15L;
    private final String sessionCode;
    private final Consumer<String> readyHandler;
    private final Runnable unavailableHandler;
    private final ScheduledExecutorService scheduler = P2pRuntime.schedulerPool(2);
    private final Map<Integer, PlayerTunnel> players = new ConcurrentHashMap<>();
    private final Map<Integer, TcpPlayerTunnel> tcpPlayers = new ConcurrentHashMap<>();
    private final Object tcpWriteLock = new Object();

    private volatile DatagramSocket relaySocket;
    private volatile InetSocketAddress relayAddress;
    private volatile InetSocketAddress geyserTcpAddress;
    private volatile InetSocketAddress geyserUdpAddress;
    private volatile String relayHostHeaderValue;
    private volatile String relayToken;
    private volatile boolean nethernetActive;
    private volatile Socket tcpRelaySocket;
    private volatile OutputStream tcpRelayOut;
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
            geyserTcpAddress = resolveGeyserAddress(listener.address(), listener.port());
            geyserUdpAddress = resolveGeyserAddress(listener.address(), listener.udpPort());

            SafraRendezvousClient.BedrockRelay relayRequest = SafraRendezvousClient.requestBedrockRelay(sessionCode, listener.nethernet());
            if (relayRequest == null || closed) {
                notifyUnavailable();
                return;
            }

            InetAddress resolvedRelayIp = InetAddress.getByName(stripBrackets(relayRequest.host()));
            relayAddress = new InetSocketAddress(resolvedRelayIp, relayRequest.port());
            relayHostHeaderValue = formatHostHeader(resolvedRelayIp, relayRequest.port());
            relayToken = relayRequest.token();
            nethernetActive = listener.nethernet() && relayToken != null && !relayToken.isBlank();

            DatagramSocket socket = new DatagramSocket();
            socket.connect(relayAddress);
            socket.setSoTimeout(1_000);
            relaySocket = socket;

            if (!registerHost(socket) || closed) {
                notifyUnavailable();
                return;
            }

            if (nethernetActive) {
                try {
                    openTcpRelayConnection();
                } catch (IOException exception) {
                    if (!closed) {
                        LOGGER.warn("Safra Bedrock NetherNet TCP relay handshake failed: {}", exception.toString());
                        notifyUnavailable();
                    }
                    return;
                }
                P2pRuntime.start("safra-bedrock-tcp-relay", this::receiveTcpRelayLoop);
            }

            String bedrockDisplayAddress = displayAddress(relayRequest.host(), relayRequest.port());
            LOGGER.info("Safra Bedrock relay started on {} (mode={})", bedrockDisplayAddress, nethernetActive ? "nethernet" : "raknet");
            readyHandler.accept(bedrockDisplayAddress);
            scheduler.scheduleAtFixedRate(this::sendHeartbeat, HOST_HEARTBEAT_SECONDS, HOST_HEARTBEAT_SECONDS, TimeUnit.SECONDS);
            if (nethernetActive) {
                scheduler.scheduleAtFixedRate(this::sendTcpPing, HOST_HEARTBEAT_SECONDS, HOST_HEARTBEAT_SECONDS, TimeUnit.SECONDS);
            }
            scheduler.scheduleAtFixedRate(this::removeIdlePlayers, 30, 30, TimeUnit.SECONDS);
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

    private void openTcpRelayConnection() throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(relayAddress, TCP_CONNECT_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSoTimeout(TCP_CONNECT_TIMEOUT_MS);

            OutputStream outputStream = socket.getOutputStream();
            outputStream.write((TCP_HELLO_PREFIX + relayToken + "\n").getBytes(StandardCharsets.UTF_8));
            outputStream.flush();

            String responseLine = readAsciiLine(socket.getInputStream(), 64);
            if (!TCP_OK.equals(responseLine)) {
                throw new IOException("Unexpected Bedrock TCP relay handshake response: " + responseLine);
            }

            socket.setSoTimeout(0);
            synchronized (tcpWriteLock) {
                closeQuietly(tcpRelaySocket);
                tcpRelaySocket = socket;
                tcpRelayOut = outputStream;
            }
        } catch (IOException | RuntimeException exception) {
            closeQuietly(socket);
            throw exception;
        }
    }

    private static String readAsciiLine(InputStream inputStream, int maxLength) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(32);
        while (buffer.size() < maxLength) {
            int nextByte = inputStream.read();
            if (nextByte == -1) {
                throw new EOFException("Bedrock TCP relay closed during handshake");
            }
            if (nextByte == '\n') {
                return buffer.toString(StandardCharsets.UTF_8).trim();
            }
            buffer.write(nextByte);
        }
        throw new IOException("Bedrock TCP relay handshake line exceeded maximum length");
    }

    private void receiveTcpRelayLoop() {
        while (!closed) {
            Socket activeSocket = tcpRelaySocket;
            if (activeSocket == null || activeSocket.isClosed()) {
                try {
                    TimeUnit.MILLISECONDS.sleep(TCP_RECONNECT_DELAY_MS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (closed) {
                    return;
                }
                try {
                    openTcpRelayConnection();
                    activeSocket = tcpRelaySocket;
                } catch (IOException exception) {
                    if (!closed) {
                        LOGGER.debug("Safra Bedrock TCP relay reconnect failed: {}", exception.toString());
                    }
                    continue;
                }
            }

            try {
                DataInputStream input = new DataInputStream(activeSocket.getInputStream());
                while (!closed && !activeSocket.isClosed()) {
                    int type = input.readUnsignedByte();
                    int connId = input.readUnsignedShort();
                    int length = input.readInt();
                    if (length < 0 || length > MAX_TCP_FRAME) {
                        throw new IOException("Invalid Bedrock TCP relay frame length: " + length);
                    }
                    byte[] payload = new byte[length];
                    if (length > 0) {
                        input.readFully(payload);
                    }
                    handleTcpRelayFrame(type, connId, payload);
                }
            } catch (IOException exception) {
                if (!closed) {
                    LOGGER.debug("Safra Bedrock TCP relay connection lost: {}", exception.toString());
                }
                synchronized (tcpWriteLock) {
                    if (tcpRelaySocket == activeSocket) {
                        tcpRelaySocket = null;
                        tcpRelayOut = null;
                    }
                }
                closeQuietly(activeSocket);
                closeAllTcpPlayers();
            }
        }
    }

    private void handleTcpRelayFrame(int type, int connId, byte[] payload) {
        switch (type) {
            case TCP_OPEN -> openTcpPlayerTunnel(connId);
            case TCP_DATA -> {
                TcpPlayerTunnel tunnel = tcpPlayers.get(connId);
                if (tunnel != null) {
                    tunnel.sendToGeyser(payload);
                }
            }
            case TCP_CLOSE -> {
                TcpPlayerTunnel tunnel = tcpPlayers.remove(connId);
                if (tunnel != null) {
                    tunnel.close();
                }
            }
            case TCP_PONG -> {
            }
            default -> {
            }
        }
    }

    private void openTcpPlayerTunnel(int connId) {
        TcpPlayerTunnel previous = tcpPlayers.remove(connId);
        if (previous != null) {
            previous.close();
        }
        try {
            TcpPlayerTunnel tunnel = new TcpPlayerTunnel(connId, geyserTcpAddress);
            tcpPlayers.put(connId, tunnel);
            tunnel.start();
        } catch (IOException exception) {
            LOGGER.debug("Safra local Geyser TCP tunnel {} open failed: {}", connId, exception.toString());
            sendTcpFrame(TCP_CLOSE, connId, null, 0);
        }
    }

    private void sendTcpPing() {
        if (closed || !nethernetActive) {
            return;
        }
        sendTcpFrame(TCP_PING, 0, null, 0);
    }

    private void sendTcpFrame(int type, int connId, byte[] data, int length) {
        if (closed) {
            return;
        }
        synchronized (tcpWriteLock) {
            OutputStream outputStream = tcpRelayOut;
            if (outputStream == null) {
                return;
            }
            byte[] frame = new byte[7 + length];
            frame[0] = (byte) type;
            frame[1] = (byte) ((connId >>> 8) & 0xff);
            frame[2] = (byte) (connId & 0xff);
            frame[3] = (byte) ((length >>> 24) & 0xff);
            frame[4] = (byte) ((length >>> 16) & 0xff);
            frame[5] = (byte) ((length >>> 8) & 0xff);
            frame[6] = (byte) (length & 0xff);
            if (length > 0 && data != null) {
                System.arraycopy(data, 0, frame, 7, length);
            }
            try {
                outputStream.write(frame);
                outputStream.flush();
            } catch (IOException exception) {
                if (!closed) {
                    LOGGER.debug("Safra Bedrock TCP relay write failed: {}", exception.toString());
                }
                Socket activeSocket = tcpRelaySocket;
                tcpRelaySocket = null;
                tcpRelayOut = null;
                closeQuietly(activeSocket);
            }
        }
    }

    private void closeAllTcpPlayers() {
        tcpPlayers.values().forEach(TcpPlayerTunnel::close);
        tcpPlayers.clear();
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
            PlayerTunnel player = new PlayerTunnel(playerId, geyserUdpAddress);
            player.start();
            if (SafraBuildInfo.diagnostics()) {
                LOGGER.info("Safra relayed Bedrock player {} to the local Geyser on {}", playerId, geyserUdpAddress);
            }
            return player;
        } catch (IOException exception) {
            LOGGER.warn("Safra could not open local Geyser tunnel for Bedrock player {}: {}", playerId, exception.toString());
            return null;
        }
    }

    private void sendHeartbeat() {
        DatagramSocket socket = relaySocket;
        if (closed || socket == null || socket.isClosed()) {
            return;
        }
        try {
            socket.send(new DatagramPacket(HOST_HELLO, HOST_HELLO.length));
        } catch (IOException exception) {
            if (!closed) {
                LOGGER.warn("Safra Bedrock relay heartbeat failed: {}", exception.toString());
            }
        }
    }

    private void removeIdlePlayers() {
        long cutoff = System.currentTimeMillis() - PLAYER_IDLE_MS;
        players.forEach((playerId, player) -> {
            if (player.lastSeen < cutoff && players.remove(playerId, player)) {
                player.close();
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
        synchronized (tcpWriteLock) {
            closeQuietly(tcpRelaySocket);
            tcpRelaySocket = null;
            tcpRelayOut = null;
        }
        closeAllTcpPlayers();
        players.values().forEach(PlayerTunnel::close);
        players.clear();
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private InetSocketAddress resolveGeyserAddress(String rawHost, int port) throws IOException {
        String host = stripBrackets(rawHost);
        InetAddress address = InetAddress.getByName(host);
        if (address.isAnyLocalAddress()) {
            address = InetAddress.getByName(host.contains(":") ? "::1" : "127.0.0.1");
        }
        return new InetSocketAddress(address, port);
    }

    private String formatHostHeader(InetAddress address, int port) {
        String host = address.getHostAddress();
        return address instanceof Inet6Address ? "[" + host + "]:" + port : host + ":" + port;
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

    private final class TcpPlayerTunnel implements AutoCloseable {
        private final int connId;
        private final Socket socket;
        private final OutputStream out;
        private final HttpHostRewriter hostRewriter;
        private volatile boolean tunnelClosed;

        private TcpPlayerTunnel(int connId, InetSocketAddress localGeyserAddress) throws IOException {
            this.connId = connId;
            socket = new Socket();
            try {
                socket.connect(localGeyserAddress, TCP_CONNECT_TIMEOUT_MS);
                socket.setTcpNoDelay(true);
                out = socket.getOutputStream();
                hostRewriter = new HttpHostRewriter(relayHostHeaderValue);
            } catch (IOException | RuntimeException exception) {
                closeQuietly(socket);
                throw exception;
            }
        }

        private void start() {
            P2pRuntime.start("safra-bedrock-tcp-player-" + connId, this::receiveFromGeyser);
        }

        private synchronized void sendToGeyser(byte[] data) {
            if (closed || tunnelClosed || socket.isClosed()) {
                return;
            }
            try {
                hostRewriter.write(data, 0, data.length, out);
                out.flush();
            } catch (IOException exception) {
                if (!closed && !tunnelClosed) {
                    LOGGER.debug("Safra local Geyser TCP tunnel {} send failed: {}", connId, exception.toString());
                }
                if (tcpPlayers.remove(connId, this)) {
                    close();
                    sendTcpFrame(TCP_CLOSE, connId, null, 0);
                }
            }
        }

        private void receiveFromGeyser() {
            byte[] buffer = new byte[TCP_LOCAL_BUFFER_SIZE];
            try {
                InputStream inputStream = socket.getInputStream();
                while (!closed && !tunnelClosed && !socket.isClosed()) {
                    int read = inputStream.read(buffer);
                    if (read == -1) {
                        break;
                    }
                    if (read > 0) {
                        sendTcpFrame(TCP_DATA, connId, buffer, read);
                    }
                }
            } catch (IOException exception) {
                if (!closed && !tunnelClosed && !socket.isClosed()) {
                    LOGGER.debug("Safra local Geyser TCP tunnel {} closed: {}", connId, exception.toString());
                }
            } finally {
                if (tcpPlayers.remove(connId, this)) {
                    close();
                    sendTcpFrame(TCP_CLOSE, connId, null, 0);
                }
            }
        }

        @Override
        public void close() {
            tunnelClosed = true;
            closeQuietly(socket);
        }
    }

    private static final class HttpHostRewriter {
        private static final String[] HTTP_METHODS = {
            "GET ", "POST ", "HEAD ", "OPTIONS ", "PUT ", "DELETE "
        };

        private enum Mode {
            HEADER,
            BODY,
            PASSTHROUGH
        }

        private final String targetHostHeader;
        private final ByteArrayOutputStream headerBuffer = new ByteArrayOutputStream(512);
        private Mode mode = Mode.HEADER;
        private long remainingBodyBytes;

        private HttpHostRewriter(String targetHostHeader) {
            this.targetHostHeader = targetHostHeader;
        }

        private void write(byte[] data, int offset, int length, OutputStream out) throws IOException {
            int pos = offset;
            int end = offset + length;
            while (pos < end) {
                if (mode == Mode.PASSTHROUGH) {
                    out.write(data, pos, end - pos);
                    return;
                }
                if (mode == Mode.BODY) {
                    int toWrite = (int) Math.min(end - pos, remainingBodyBytes);
                    if (toWrite > 0) {
                        out.write(data, pos, toWrite);
                        pos += toWrite;
                        remainingBodyBytes -= toWrite;
                    }
                    if (remainingBodyBytes == 0) {
                        mode = Mode.HEADER;
                    }
                    continue;
                }

                headerBuffer.write(data[pos++]);
                byte[] buffered = headerBuffer.toByteArray();
                if (!looksLikeHttpRequestPrefix(buffered)) {
                    out.write(buffered);
                    if (pos < end) {
                        out.write(data, pos, end - pos);
                    }
                    headerBuffer.reset();
                    mode = Mode.PASSTHROUGH;
                    return;
                }
                if (buffered.length > MAX_HTTP_HEADER_BYTES) {
                    out.write(buffered);
                    if (pos < end) {
                        out.write(data, pos, end - pos);
                    }
                    headerBuffer.reset();
                    mode = Mode.PASSTHROUGH;
                    return;
                }
                if (endsWithHeaderDelimiter(buffered)) {
                    processHeaderBlock(buffered, out);
                    headerBuffer.reset();
                }
            }
        }

        private void processHeaderBlock(byte[] rawHeader, OutputStream out) throws IOException {
            String headerText = new String(rawHeader, 0, rawHeader.length - 4, StandardCharsets.ISO_8859_1);
            String[] lines = headerText.split("\r\n", -1);
            StringBuilder rewritten = new StringBuilder(headerText.length() + 32);
            boolean hostReplaced = false;
            boolean passthroughAfterHeader = false;
            long contentLength = 0L;

            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                if (i == 0) {
                    rewritten.append(line).append("\r\n");
                    continue;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String value = line.substring(colon + 1).trim();
                    if ("host".equals(name)) {
                        rewritten.append("Host: ").append(targetHostHeader).append("\r\n");
                        hostReplaced = true;
                        continue;
                    }
                    if ("transfer-encoding".equals(name) && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                        passthroughAfterHeader = true;
                    } else if ("upgrade".equals(name)) {
                        passthroughAfterHeader = true;
                    } else if ("content-length".equals(name)) {
                        try {
                            long parsed = Long.parseLong(value);
                            if (parsed >= 0L) {
                                contentLength = parsed;
                            }
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                rewritten.append(line).append("\r\n");
            }
            if (!hostReplaced) {
                rewritten.append("Host: ").append(targetHostHeader).append("\r\n");
            }
            rewritten.append("\r\n");
            out.write(rewritten.toString().getBytes(StandardCharsets.ISO_8859_1));

            if (passthroughAfterHeader) {
                mode = Mode.PASSTHROUGH;
            } else if (contentLength > 0L) {
                remainingBodyBytes = contentLength;
                mode = Mode.BODY;
            } else {
                mode = Mode.HEADER;
            }
        }

        private static boolean looksLikeHttpRequestPrefix(byte[] bytes) {
            if (bytes.length == 0) {
                return true;
            }
            String prefix = new String(bytes, 0, Math.min(bytes.length, 8), StandardCharsets.ISO_8859_1);
            for (String method : HTTP_METHODS) {
                if (bytes.length < method.length()) {
                    if (method.startsWith(prefix)) {
                        return true;
                    }
                } else if (prefix.startsWith(method)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean endsWithHeaderDelimiter(byte[] bytes) {
            int len = bytes.length;
            return len >= 4
                && bytes[len - 4] == '\r'
                && bytes[len - 3] == '\n'
                && bytes[len - 2] == '\r'
                && bytes[len - 1] == '\n';
        }
    }
}
