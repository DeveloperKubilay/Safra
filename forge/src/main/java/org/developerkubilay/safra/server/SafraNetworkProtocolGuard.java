package org.developerkubilay.safra.server;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import net.minecraft.network.EnumConnectionState;
import net.minecraft.network.EnumPacketDirection;
import net.minecraft.network.NettyPacketEncoder;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.NetworkSystem;
import net.minecraft.network.Packet;
import net.minecraft.network.PacketBuffer;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.network.internal.FMLProxyPacket;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.Marker;
import org.apache.logging.log4j.MarkerManager;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

public final class SafraNetworkProtocolGuard {
    private static final String ENDPOINT_GUARD_NAME = "safra:endpoint_guard";
    private static final String INIT_GUARD_NAME = "safra:init_guard";
    private static final String PROTOCOL_GUARD_NAME = "safra:protocol_guard";
    private static final String ENCODER_NAME = "encoder";
    private static final Field ENDPOINTS_FIELD = findField(NetworkSystem.class, "endpoints", "field_151274_e");
    private static final Field NETWORK_MANAGERS_FIELD = findField(NetworkSystem.class, "networkManagers", "field_151272_f");
    private static final Field ENCODER_DIRECTION_FIELD = findField(NettyPacketEncoder.class, "direction", "field_152500_c");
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

    private static void attachEndpoints(NetworkSystem networkSystem) {
        if (ENDPOINTS_FIELD == null) {
            return;
        }
        try {
            @SuppressWarnings("unchecked")
            List<ChannelFuture> endpoints = (List<ChannelFuture>) ENDPOINTS_FIELD.get(networkSystem);
            if (endpoints == null) {
                return;
            }
            List<ChannelFuture> snapshot;
            synchronized (endpoints) {
                snapshot = new ArrayList<ChannelFuture>(endpoints);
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

    private static void attachNetworkManagers(NetworkSystem networkSystem) {
        if (NETWORK_MANAGERS_FIELD == null) {
            return;
        }
        try {
            @SuppressWarnings("unchecked")
            List<NetworkManager> managers = (List<NetworkManager>) NETWORK_MANAGERS_FIELD.get(networkSystem);
            if (managers == null) {
                return;
            }
            List<NetworkManager> snapshot;
            synchronized (managers) {
                snapshot = new ArrayList<NetworkManager>(managers);
            }
            for (NetworkManager manager : snapshot) {
                if (manager == null || manager.isLocalChannel() || !manager.isChannelOpen()) {
                    continue;
                }
                final Channel channel = manager.channel();
                if (channel == null || !channel.isOpen()) {
                    continue;
                }
                ChannelPipeline pipeline = channel.pipeline();
                if (isGuarded(pipeline)) {
                    continue;
                }
                if (channel.isRegistered() && !channel.eventLoop().inEventLoop()) {
                    channel.eventLoop().execute(new Runnable() {
                        @Override
                        public void run() {
                            if (channel.isOpen()) {
                                ensureProtocolGuard(channel.pipeline());
                            }
                        }
                    });
                } else {
                    ensureProtocolGuard(pipeline);
                }
            }
        } catch (IllegalAccessException ignored) {
        }
    }

    private static boolean isGuarded(ChannelPipeline pipeline) {
        return pipeline != null
                && pipeline.get(PROTOCOL_GUARD_NAME) != null
                && pipeline.get(ENCODER_NAME) instanceof SafraPacketEncoder;
    }

    private static void ensureProtocolGuard(ChannelPipeline pipeline) {
        if (pipeline == null) {
            return;
        }
        ChannelHandler encoder = pipeline.get(ENCODER_NAME);
        if (encoder == null) {
            return;
        }
        if (pipeline.get(PROTOCOL_GUARD_NAME) == null) {
            try {
                pipeline.addAfter(ENCODER_NAME, PROTOCOL_GUARD_NAME, PROTOCOL_GUARD);
            } catch (RuntimeException ignored) {
            }
        }
        if (encoder instanceof NettyPacketEncoder && !(encoder instanceof SafraPacketEncoder)) {
            EnumPacketDirection direction = resolveDirection(encoder);
            try {
                pipeline.replace(encoder, ENCODER_NAME, new SafraPacketEncoder(direction));
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static EnumPacketDirection resolveDirection(ChannelHandler encoder) {
        if (ENCODER_DIRECTION_FIELD != null) {
            try {
                Object value = ENCODER_DIRECTION_FIELD.get(encoder);
                if (value instanceof EnumPacketDirection) {
                    return (EnumPacketDirection) value;
                }
            } catch (IllegalAccessException ignored) {
            }
        }
        return EnumPacketDirection.CLIENTBOUND;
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
    private static final class ProtocolGuard extends ChannelOutboundHandlerAdapter {
        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (msg instanceof FMLProxyPacket) {
                List<Packet<net.minecraft.network.play.INetHandlerPlayClient>> packets = ((FMLProxyPacket) msg).toS3FPackets();
                if (packets.isEmpty()) {
                    promise.trySuccess();
                    return;
                }
                int last = packets.size() - 1;
                for (int i = 0; i < last; i++) {
                    ctx.write(packets.get(i), ctx.voidPromise());
                }
                ctx.write(packets.get(last), promise);
                return;
            }
            ctx.write(msg, promise);
        }
    }

    private static final class SafraPacketEncoder extends NettyPacketEncoder {
        private static final Logger LOGGER = LogManager.getLogger(NettyPacketEncoder.class);
        private static final Marker PACKET_SENT_MARKER = MarkerManager.getMarker("PACKET_SENT", NetworkManager.NETWORK_PACKETS_MARKER);
        private final EnumPacketDirection encodeDirection;

        private SafraPacketEncoder(EnumPacketDirection direction) {
            super(direction);
            this.encodeDirection = direction;
        }

        @Override
        protected void encode(ChannelHandlerContext ctx, Packet<?> packet, ByteBuf out) throws Exception {
            EnumConnectionState channelProtocol = ctx.channel().attr(NetworkManager.PROTOCOL_ATTRIBUTE_KEY).get();
            EnumConnectionState packetProtocol = EnumConnectionState.getFromPacket(packet);
            EnumConnectionState protocol = channelProtocol != null ? channelProtocol : packetProtocol;
            if (protocol == null) {
                throw new RuntimeException("ConnectionProtocol unknown: " + packet.toString());
            }
            Integer packetId = protocol.getPacketId(this.encodeDirection, packet);
            if (packetId == null && packetProtocol != null && packetProtocol != protocol) {
                protocol = packetProtocol;
                packetId = protocol.getPacketId(this.encodeDirection, packet);
            }
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug(PACKET_SENT_MARKER, "OUT: [{}:{}] {}", protocol, packetId, packet.getClass().getName());
            }
            if (packetId == null) {
                throw new IOException("Can't serialize unregistered packet");
            }
            PacketBuffer buffer = new PacketBuffer(out);
            buffer.writeVarInt(packetId.intValue());
            try {
                packet.writePacketData(buffer);
            } catch (Throwable throwable) {
                LOGGER.error(throwable);
            }
        }
    }

    @ChannelHandler.Sharable
    private static final class EndpointGuard extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (msg instanceof Channel) {
                Channel child = (Channel) msg;
                ChannelPipeline pipeline = child.pipeline();
                if (pipeline.get(INIT_GUARD_NAME) == null && !(pipeline.get(ENCODER_NAME) instanceof SafraPacketEncoder)) {
                    pipeline.addLast(INIT_GUARD_NAME, new ChildInitGuard());
                }
            }
            super.channelRead(ctx, msg);
        }
    }

    private static final class ChildInitGuard extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRegistered(ChannelHandlerContext ctx) throws Exception {
            super.channelRegistered(ctx);
            ensureProtocolGuard(ctx.pipeline());
        }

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
}
