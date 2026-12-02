package org.developerkubilay.safra.p2p;

import org.apache.logging.log4j.Logger;
import org.developerkubilay.safra.util.SafraLogger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public final class P2pHostSupport {
    private static final Logger LOGGER = SafraLogger.get(P2pHostSupport.class);
    private static final AtomicBoolean WARMED_UP = new AtomicBoolean(false);

    private P2pHostSupport() {
    }

    public static void warmUp() {
        if (!WARMED_UP.compareAndSet(false, true)) {
            return;
        }

        P2pRuntime.start("safra-warmup", () -> {
            try {
                new P2pStunClient();
                Class.forName(ReliableTunnelConnection.class.getName());
                Class.forName(P2pHostService.class.getName());
                LOGGER.debug("Safra P2P classes ready");
            } catch (Exception | LinkageError exception) {
                LOGGER.debug("Safra P2P warm-up did not finish: {}", exception.toString());
            }
        });
    }

    public static int createShareToken() {
        int token;
        do {
            token = java.util.concurrent.ThreadLocalRandom.current().nextInt();
        } while (token == 0);
        return token;
    }

    public static String resolvePreferredRendezvousCode(String preferredRendezvousCode) {
        String normalized = P2pShareCode.normalizeRendezvousCode(preferredRendezvousCode);
        return normalized != null ? normalized : P2pShareCode.createRendezvousCode();
    }

    public static int createRendezvousShareToken(String rendezvousCode) {
        return P2pShareCode.rendezvousTunnelToken(rendezvousCode);
    }

    public static String formatWorldCode(String rawName, long seed) {
        if (rawName == null) {
            rawName = "World";
        }
        String cleanName = rawName.replaceAll("[\\\\/:*?\"<>|]", "").trim();
        if (cleanName.length() > 30) {
            cleanName = cleanName.substring(0, 30).trim();
        }
        if (cleanName.isEmpty()) {
            cleanName = "World";
        }
        String id = String.format(Locale.ROOT, "%06x", Long.hashCode(seed) & 0xFFFFFF);
        return cleanName + " [" + id + "]";
    }

    public static HostStartResult startDedicatedHost(int tcpPort, String serverIp, Logger logger) throws IOException {
        return startDedicatedHost(tcpPort, serverIp, null, logger);
    }

    public static HostStartResult startDedicatedHost(int tcpPort, String serverIp, String preferredRendezvousCode, Logger logger) throws IOException {
        String resolvedCode = P2pConstants.useApi30Rendezvous()
            ? resolvePreferredRendezvousCode(preferredRendezvousCode)
            : P2pShareCode.normalizeRendezvousCode(preferredRendezvousCode);
        P2pHostService service = new P2pHostService(
            tcpPort,
            P2pConstants.useApi30Rendezvous() ? createRendezvousShareToken(resolvedCode) : createShareToken(),
            resolveTargetAddress(serverIp, logger),
            resolvedCode,
            false
        );
        try {
            return new HostStartResult(service, service.start());
        } catch (IOException exception) {
            service.close();
            throw exception;
        }
    }

    private static InetAddress resolveTargetAddress(String serverIp, Logger logger) {
        if (serverIp == null || serverIp.trim().isEmpty() || "0.0.0.0".equals(serverIp) || "::".equals(serverIp)) {
            return InetAddress.getLoopbackAddress();
        }

        try {
            return InetAddress.getByName(serverIp);
        } catch (UnknownHostException exception) {
            logger.warn("Safra P2P could not resolve server-ip '{}', falling back to loopback", serverIp, exception);
            return InetAddress.getLoopbackAddress();
        }
    }

    public static final class HostStartResult {
        private final P2pHostService service;
        private final P2pShareCode shareCode;

        public HostStartResult(P2pHostService service, P2pShareCode shareCode) {
            this.service = service;
            this.shareCode = shareCode;
        }

        public P2pHostService service() {
            return service;
        }

        public P2pShareCode shareCode() {
            return shareCode;
        }
    }
}
