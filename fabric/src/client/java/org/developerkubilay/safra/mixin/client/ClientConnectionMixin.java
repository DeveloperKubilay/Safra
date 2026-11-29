package org.developerkubilay.safra.mixin.client;

import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import net.minecraft.network.ClientConnection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(ClientConnection.class)
abstract class ClientConnectionMixin {
    @Shadow
    private Channel channel;

    /**
     * Defers {@code setAutoRead(false)} onto the Netty event loop when invoked off-thread.
     * Otherwise {@code Server Connector} racing with {@code channelActive} can clear {@code OP_READ}
     * after {@code channelActive} completes while {@code setAutoRead(true)} inside {@code doSendPacket}
     * skips {@code channel.read()} because Netty still observes {@code autoRead == true}.
     */
    @Redirect(
        method = "sendImmediately",
        at = @At(
            value = "INVOKE",
            target = "Lio/netty/channel/ChannelConfig;setAutoRead(Z)Lio/netty/channel/ChannelConfig;"
        )
    )
    private ChannelConfig safra$deferAutoReadDisable(ChannelConfig config, boolean autoRead) {
        if (!autoRead && this.channel != null && !this.channel.eventLoop().inEventLoop()) {
            this.channel.eventLoop().execute(() -> config.setAutoRead(false));
            return config;
        }
        return config.setAutoRead(autoRead);
    }
}
