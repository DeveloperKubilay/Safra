package org.developerkubilay.safra.client.p2p;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerAddress;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.server.integrated.IntegratedServer;
import org.developerkubilay.safra.client.config.SafraClientConfig;
import org.developerkubilay.safra.p2p.P2pClientProxy;
import org.developerkubilay.safra.p2p.P2pConstants;
import org.developerkubilay.safra.p2p.P2pErrorKind;
import org.developerkubilay.safra.p2p.P2pHostService;
import org.developerkubilay.safra.p2p.P2pHostSupport;
import org.developerkubilay.safra.p2p.P2pRuntime;
import org.developerkubilay.safra.p2p.P2pShareCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

public final class P2pManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(P2pManager.class);
    private static final P2pManager INSTANCE = new P2pManager();
    private static final Executor BACKGROUND_EXECUTOR = command -> P2pRuntime.start("safra-p2p-background", command);

    private volatile P2pHostService hostService;
    private volatile P2pHostService startingHostService;
    private volatile CompletableFuture<P2pShareCode> hostStartFuture;
    private volatile P2pClientProxy startingClientProxy;
    private volatile P2pClientProxy activeClientProxy;
    private volatile CompletableFuture<RewriteResult> rewriteFuture;
    private boolean pendingClientFailureContext;
    private boolean pendingDirectShareFailureContext;
    private P2pErrorKind pendingFailureKind = P2pErrorKind.OTHER;
    private long hostStartGeneration;
    private long rewriteGeneration;

    private P2pManager() {
    }

    public static P2pManager getInstance() {
        return INSTANCE;
    }

    public void warmUpHost() {
        P2pHostSupport.warmUp();
    }

    public synchronized CompletableFuture<P2pShareCode> startHostingAsync(int tcpPort) {
        return startHostingAsync(tcpPort, null, null);
    }

    public synchronized CompletableFuture<P2pShareCode> startHostingAsync(int tcpPort, String fixedCode) {
        return startHostingAsync(tcpPort, fixedCode, null);
    }

    public synchronized CompletableFuture<P2pShareCode> startHostingAsync(int tcpPort, String fixedCode, Runnable relayReadyHandler) {
        return startHostingAsync(tcpPort, fixedCode, null, relayReadyHandler);
    }

    public synchronized CompletableFuture<P2pShareCode> startHostingAsync(int tcpPort, String fixedCode, String worldCode, Runnable relayReadyHandler) {
        stopHosting();
        P2pHostSupport.warmUp();

        String rendezvousCode = P2pConstants.useApi30Rendezvous()
            ? P2pHostSupport.resolvePreferredRendezvousCode(fixedCode)
            : org.developerkubilay.safra.p2p.P2pShareCode.normalizeRendezvousCode(fixedCode);
        int token = P2pConstants.useApi30Rendezvous()
            ? P2pHostSupport.createRendezvousShareToken(rendezvousCode)
            : P2pHostSupport.createShareToken();
        P2pHostService service = new P2pHostService(tcpPort, token, rendezvousCode, worldCode, relayReadyHandler);
        long generation = ++hostStartGeneration;
        startingHostService = service;

        CompletableFuture<P2pShareCode> future = CompletableFuture.supplyAsync(() -> {
            try {
                P2pShareCode shareCode = service.start();
                synchronized (P2pManager.this) {
                    if (hostStartGeneration != generation || startingHostService != service) {
                        service.close();
                        throw new CancellationException("Safra P2P host start was replaced");
                    }

                    startingHostService = null;
                    hostService = service;
                    return shareCode;
                }
            } catch (IOException exception) {
                service.close();
                synchronized (P2pManager.this) {
                    if (startingHostService == service) {
                        startingHostService = null;
                    }
                }
                throw new CompletionException(exception);
            } catch (RuntimeException exception) {
                service.close();
                synchronized (P2pManager.this) {
                    if (startingHostService == service) {
                        startingHostService = null;
                    }
                }
                throw exception;
            }
        }, BACKGROUND_EXECUTOR);

        hostStartFuture = future;
        return future;
    }

    public synchronized void stopHosting() {
        hostStartGeneration++;
        SafraHostPermissions.reset();
        P2pHostService starting = startingHostService;
        startingHostService = null;
        if (starting != null) {
            LOGGER.info("Safra P2P pending host service stopping");
            starting.close();
        }

        CompletableFuture<P2pShareCode> pendingFuture = hostStartFuture;
        hostStartFuture = null;
        if (pendingFuture != null) {
            pendingFuture.cancel(false);
        }

        if (hostService != null) {
            LOGGER.info("Safra P2P host service stopping");
            hostService.close();
            hostService = null;
        }
    }

    public synchronized boolean isHosting() {
        return hostService != null || startingHostService != null;
    }

    public synchronized long getHostStartGeneration() {
        return hostStartGeneration;
    }

    public synchronized RewriteResult createRewrite(ServerData originalServerInfo) throws IOException {
        long generation = ++rewriteGeneration;
        cancelPendingRewriteInternal();
        return createRewrite(originalServerInfo, generation);
    }

    public CompletableFuture<RewriteResult> createRewriteAsync(ServerData originalServerInfo) {
        Objects.requireNonNull(originalServerInfo, "originalServerInfo");
        ServerData snapshot = new ServerData(originalServerInfo.serverName, originalServerInfo.serverIP, true);
        snapshot.copyFrom(originalServerInfo);
        safra$setLan(snapshot, true);

        long generation;
        synchronized (this) {
            generation = ++rewriteGeneration;
            cancelPendingRewriteInternal();
        }

        CompletableFuture<RewriteResult> future = CompletableFuture.supplyAsync(() -> {
            try {
                return createRewrite(snapshot, generation);
            } catch (IOException exception) {
                throw new CompletionException(exception);
            }
        }, BACKGROUND_EXECUTOR);

        synchronized (this) {
            if (rewriteGeneration != generation) {
                future.cancel(false);
            } else if (!future.isDone()) {
                rewriteFuture = future;
            }
        }
        return future;
    }

    public synchronized void cancelPendingRewrite() {
        rewriteGeneration++;
        cancelPendingRewriteInternal();
    }

    private RewriteResult createRewrite(ServerData originalServerInfo, long generation) throws IOException {
        Objects.requireNonNull(originalServerInfo, "originalServerInfo");
        P2pShareCode shareCode = P2pShareCode.parse(originalServerInfo.serverIP);

        P2pClientProxy[] proxyRef = new P2pClientProxy[1];
        P2pClientProxy proxy = new P2pClientProxy(shareCode, () -> {
            synchronized (P2pManager.this) {
                if (activeClientProxy == proxyRef[0]) {
                    pendingFailureKind = activeClientProxy.failureKind();
                    activeClientProxy = null;
                }
                if (startingClientProxy == proxyRef[0]) {
                    startingClientProxy = null;
                }
            }
        });
        proxyRef[0] = proxy;
        synchronized (this) {
            if (rewriteGeneration != generation) {
                throw new CancellationException("Safra P2P connection prepare was canceled");
            }
            pendingClientFailureContext = false;
            pendingDirectShareFailureContext = false;
            pendingFailureKind = P2pErrorKind.OTHER;
            startingClientProxy = proxy;
        }
        int localPort;
        try {
            localPort = proxy.start();
        } catch (IOException exception) {
            proxy.close();
            synchronized (this) {
                if (startingClientProxy == proxy) {
                    startingClientProxy = null;
                }
            }
            throw exception;
        }

        synchronized (this) {
            if (rewriteGeneration != generation || startingClientProxy != proxy) {
                proxy.close();
                throw new CancellationException("Safra P2P connection prepare was canceled");
            }

            startingClientProxy = null;
            activeClientProxy = proxy;
            rewriteFuture = null;
            pendingClientFailureContext = true;
            pendingDirectShareFailureContext = !shareCode.isRendezvous();
        }
        String localAddress = P2pConstants.LOCAL_PROXY_HOST + ":" + localPort;
        ServerData rewritten = new ServerData(originalServerInfo.serverName, localAddress, true);
        rewritten.copyFrom(originalServerInfo);
        safra$setLan(rewritten, true);
        rewritten.serverIP = localAddress;
        String worldCode = proxy.worldCode();
        rewritten.serverName = worldCode != null && !worldCode.trim().isEmpty() ? worldCode : shareCode.toDisplayCode();
        return new RewriteResult(ServerAddress.fromString(rewritten.serverIP), rewritten);
    }

    public synchronized void shutdown() {
        stopHosting();
        cancelPendingRewriteInternal();
        pendingClientFailureContext = false;
        pendingDirectShareFailureContext = false;
        pendingFailureKind = P2pErrorKind.OTHER;
        SafraHostPermissions.reset();
    }

    public synchronized void stopActiveSessionOnDisconnect() {
        stopHosting();
        P2pClientProxy starting = startingClientProxy;
        startingClientProxy = null;
        if (starting != null) {
            starting.close();
        }

        CompletableFuture<RewriteResult> pendingFuture = rewriteFuture;
        rewriteFuture = null;
        if (pendingFuture != null) {
            pendingFuture.cancel(false);
        }

        if (activeClientProxy != null) {
            pendingFailureKind = activeClientProxy.failureKind();
            activeClientProxy.close();
            activeClientProxy = null;
        }
    }

    public void tick(Minecraft client) {
        P2pHostService service = hostService;
        if (service == null && startingHostService == null) {
            return;
        }

        if (client.world == null) {
            stopHosting();
            return;
        }
        if (service == null) {
            return;
        }

        IntegratedServer server = client.getIntegratedServer();
        if (server == null) {
            stopHosting();
            return;
        }

        int currentPort = server.getServerPort();
        if (currentPort != service.tcpPort()) {
            LOGGER.info("Safra P2P host service stopping because LAN port changed from {} to {}", service.tcpPort(), currentPort);
            stopHosting();
        }
    }

    public static boolean isP2pStoredAddress(String address) {
        return P2pShareCode.isStoredAddress(address);
    }

    public static boolean isLikelyP2pAddress(String address) {
        if (address == null || address.trim().isEmpty()) {
            return false;
        }

        if (isP2pStoredAddress(address)) {
            return true;
        }

        return P2pShareCode.normalizeRendezvousCode(address) != null;
    }

    public static boolean isP2pConnectionAddress(String address) {
        return isP2pStoredAddress(address)
            || SafraClientConfig.get().isDirectConnectP2pEnabled() && P2pShareCode.isLegacyDisplayAddress(address);
    }

    public static boolean isValidP2pAddress(String address) {
        try {
            P2pShareCode.parse(address);
            return true;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    public static String toStoredAddress(String address) {
        return P2pShareCode.parse(address).toStoredAddress();
    }

    public static String toDisplayAddress(String address) {
        return P2pShareCode.toDisplayAddress(address);
    }

    public synchronized ClientFailureContext consumeClientFailureContext() {
        boolean p2p = pendingClientFailureContext || activeClientProxy != null;
        boolean direct = pendingDirectShareFailureContext
            || activeClientProxy != null && !activeClientProxy.usesRendezvousShareCode();
        P2pErrorKind kind = activeClientProxy == null ? pendingFailureKind : activeClientProxy.failureKind();
        pendingClientFailureContext = false;
        pendingDirectShareFailureContext = false;
        pendingFailureKind = P2pErrorKind.OTHER;
        return new ClientFailureContext(p2p, direct, kind);
    }

    private void cancelPendingRewriteInternal() {
        P2pClientProxy starting = startingClientProxy;
        startingClientProxy = null;
        if (starting != null) {
            starting.close();
        }

        CompletableFuture<RewriteResult> pendingFuture = rewriteFuture;
        rewriteFuture = null;
        if (pendingFuture != null) {
            pendingFuture.cancel(false);
        }

        if (activeClientProxy != null) {
            activeClientProxy.close();
            activeClientProxy = null;
        }
    }

    private static void safra$setLan(ServerData target, boolean lan) {
        if (target == null) {
            return;
        }
        for (String fieldName : new String[]{"lanServer", "field_181042_l", "lan", "field_78842_g", "field_105417_", "f_105417_"}) {
            try {
                java.lang.reflect.Field field = ServerData.class.getDeclaredField(fieldName);
                field.setAccessible(true);
                field.setBoolean(target, lan);
                if (target.isOnLAN() == lan) {
                    return;
                }
            } catch (ReflectiveOperationException ignored) {
            }
        }
        for (java.lang.reflect.Field field : ServerData.class.getDeclaredFields()) {
            if (field.getType() == boolean.class && !java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                try {
                    field.setAccessible(true);
                    boolean previous = field.getBoolean(target);
                    field.setBoolean(target, lan);
                    if (target.isOnLAN() == lan) {
                        return;
                    }
                    field.setBoolean(target, previous);
                } catch (Exception ignored) {
                }
            }
        }
    }

    public static final class RewriteResult {
        private final ServerAddress serverAddress;
        private final ServerData serverInfo;

        public RewriteResult(ServerAddress serverAddress, ServerData serverInfo) {
            this.serverAddress = serverAddress;
            this.serverInfo = serverInfo;
        }

        public ServerAddress serverAddress() {
            return serverAddress;
        }

        public ServerData serverInfo() {
            return serverInfo;
        }
    }

    public static final class ClientFailureContext {
        private final boolean p2p;
        private final boolean directShareAddress;
        private final P2pErrorKind kind;

        public ClientFailureContext(boolean p2p, boolean directShareAddress, P2pErrorKind kind) {
            this.p2p = p2p;
            this.directShareAddress = directShareAddress;
            this.kind = kind == null ? P2pErrorKind.OTHER : kind;
        }

        public boolean p2p() {
            return p2p;
        }

        public boolean directShareAddress() {
            return directShareAddress;
        }

        public P2pErrorKind kind() {
            return kind;
        }
    }
}
