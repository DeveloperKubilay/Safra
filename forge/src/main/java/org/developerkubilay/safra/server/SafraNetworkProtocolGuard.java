package org.developerkubilay.safra.server;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.util.Attribute;
import net.minecraft.network.EnumConnectionState;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.NetworkSystem;
import net.minecraft.network.Packet;
import net.minecraft.network.play.INetHandlerPlayClient;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.network.internal.FMLProxyPacket;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

public final class SafraNetworkProtocolGuard {
    private static final String ENDPOINT_GUARD_NAME = "safra:endpoint_guard";
    private static final String INIT_GUARD_NAME = "safra:init_guard";
    private static final String PROTOCOL_GUARD_NAME = "safra:protocol_guard";
    private static final Field ENDPOINTS_FIELD = findField(NetworkSystem.class, "endpoints", "field_151274_e");
    private static final Field NETWORK_MANAGERS_FIELD = findField(NetworkSystem.class, "networkManagers", "field_151272_f");
    private static final EndpointGuard ENDPOINT_GUARD = new EndpointGuard();
    private static final ProtocolGuard PROTOCOL_GUARD = new ProtocolGuard();

    private SafraNetworkProtocolGuard() {
    }

    public static void attach(MinecraftServer server) {
        if (server == null) {
            return;
        }
        NetworkSystem networkSystem = server.getNetworkSystem();
        if (networkSystem == null) {
            return;
        }
        attachEndpoints(networkSystem);
        attachNetworkManagers(networkSystem);
    }

    static ChannelOutboundHandlerAdapter createProtocolGuardHandler() {
        return PROTOCOL_GUARD;
    }

    @SuppressWarnings("unchecked")
    private static void attachEndpoints(NetworkSystem networkSystem) {
        if (ENDPOINTS_FIELD == null) {
            return;
        }
        try {
            List<ChannelFuture> endpoints = (List<ChannelFuture>) ENDPOINTS_FIELD.get(networkSystem);
            if (endpoints == null) {
                return;
            }
            List<ChannelFuture> snapshot;
            synchronized (endpoints) {
                snapshot = new ArrayList<>(endpoints);
            }
            for (ChannelFuture future : snapshot) {
                if (future == null) {
                    continue;
                }
                Channel channel = future.channel();
                if (channel == null || !channel.isOpen()) {
                    continue;
                }
                ChannelPipeline pipeline = channel.pipeline();
                if (pipeline.get(ENDPOINT_GUARD_NAME) == null) {
                    try {
                        pipeline.addFirst(ENDPOINT_GUARD_NAME, ENDPOINT_GUARD);
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        } catch (IllegalAccessException ignored) {
        }
    }

    @SuppressWarnings("unchecked")
    private static void attachNetworkManagers(NetworkSystem networkSystem) {
        if (NETWORK_MANAGERS_FIELD == null) {
            return;
        }
        try {
            List<NetworkManager> managers = (List<NetworkManager>) NETWORK_MANAGERS_FIELD.get(networkSystem);
            if (managers == null) {
                return;
            }
            List<NetworkManager> snapshot;
            synchronized (managers) {
                snapshot = new ArrayList<>(managers);
            }
            for (NetworkManager manager : snapshot) {
                if (manager == null || manager.isLocalChannel() || !manager.isChannelOpen()) {
                    continue;
                }
                Channel channel = manager.channel();
                if (channel == null || !channel.isOpen()) {
                    continue;
                }
                ensureProtocolGuard(channel.pipeline());
            }
        } catch (IllegalAccessException ignored) {
        }
    }

    private static void ensureProtocolGuard(ChannelPipeline pipeline) {
        if (pipeline != null && pipeline.get("encoder") != null && pipeline.get(PROTOCOL_GUARD_NAME) == null) {
            try {
                pipeline.addAfter("encoder", PROTOCOL_GUARD_NAME, PROTOCOL_GUARD);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static Field findField(Class<?> owner, String... names) {
        for (String name : names) {
            try {
                Field field = owner.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    @ChannelHandler.Sharable
    private static final class EndpointGuard extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (msg instanceof Channel) {
                Channel child = (Channel) msg;
                ChannelPipeline pipeline = child.pipeline();
                if (pipeline.get(INIT_GUARD_NAME) == null && pipeline.get(PROTOCOL_GUARD_NAME) == null) {
                    pipeline.addLast(INIT_GUARD_NAME, new ChildInitGuard());
                }
            }
            super.channelRead(ctx, msg);
        }
    }

    private static final class ChildInitGuard extends ChannelInboundHandlerAdapter {
        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            ChannelPipeline pipeline = ctx.pipeline();
            ensureProtocolGuard(pipeline);
            if (pipeline.context(this) != null) {
                pipeline.remove(this);
            }
            super.channelActive(ctx);
        }
    }

    @ChannelHandler.Sharable
    private static final class ProtocolGuard extends ChannelOutboundHandlerAdapter {
        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (msg instanceof FMLProxyPacket) {
                List<Packet<INetHandlerPlayClient>> parts = ((FMLProxyPacket) msg).toS3FPackets();
                if (parts.isEmpty()) {
                    promise.trySuccess();
                    return;
                }
                Attribute<EnumConnectionState> attr = ctx.channel().attr(NetworkManager.PROTOCOL_ATTRIBUTE_KEY);
                EnumConnectionState previousState = attr.get();
                if (previousState != EnumConnectionState.PLAY) {
                    attr.set(EnumConnectionState.PLAY);
                }
                try {
                    int lastIndex = parts.size() - 1;
                    for (int i = 0; i < lastIndex; i++) {
                        ctx.write(parts.get(i), ctx.voidPromise());
                    }
                    ctx.write(parts.get(lastIndex), promise);
                } finally {
                    if (previousState != EnumConnectionState.PLAY) {
                        attr.set(previousState);
                    }
                }
                return;
            }

            if (msg instanceof Packet<?>) {
                EnumConnectionState expectedState = EnumConnectionState.getFromPacket((Packet<?>) msg);
                if (expectedState != null) {
                    Attribute<EnumConnectionState> attr = ctx.channel().attr(NetworkManager.PROTOCOL_ATTRIBUTE_KEY);
                    EnumConnectionState currentState = attr.get();
                    if (currentState != expectedState) {
                        attr.set(expectedState);
                        try {
                            ctx.write(msg, promise);
                        } finally {
                            attr.set(currentState);
                        }
                        return;
                    }
                }
            }

            ctx.write(msg, promise);
        }
    }
}
