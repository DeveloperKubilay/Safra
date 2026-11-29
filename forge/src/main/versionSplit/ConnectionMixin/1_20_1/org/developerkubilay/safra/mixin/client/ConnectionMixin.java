package org.developerkubilay.safra.mixin.client;

import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Connection.class)
abstract class ConnectionMixin {
    @Shadow
    private Channel channel;

    /**
     * Forge 1.20.1 (47.4.x) dropped Forge 1.20's {@code eventLoop().execute(...)} wrapper around
     * {@code setAutoRead(false)} in {@code Connection.sendPacket}. Deferring it back onto the Netty
     * event loop prevents {@code Server Connector} from clearing {@code OP_READ} out of order.
     */
    @Redirect(
        method = "sendPacket",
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
