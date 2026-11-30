package org.developerkubilay.safra.mixin.client;

import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import net.minecraft.network.NetworkManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.lang.reflect.Field;

@Mixin(value = NetworkManager.class, remap = false)
abstract class NetworkManagerMixin {
    @Unique
    private static Field safra$channelField;

    @Redirect(
        method = {"dispatchPacket", "func_150732_b"},
        at = @At(
            value = "INVOKE",
            target = "Lio/netty/channel/ChannelConfig;setAutoRead(Z)Lio/netty/channel/ChannelConfig;",
            remap = false
        ),
        remap = false
    )
    private ChannelConfig safra$deferAutoReadDisable(ChannelConfig config, boolean autoRead) {
        Channel channel = this.safra$getChannel();
        if (!autoRead && channel != null && !channel.eventLoop().inEventLoop()) {
            channel.eventLoop().execute(() -> config.setAutoRead(false));
            return config;
        }
        return config.setAutoRead(autoRead);
    }

    @Unique
    private Channel safra$getChannel() {
        Field field = safra$channelField;
        if (field == null) {
            for (String name : new String[]{"channel", "field_150746_k"}) {
                try {
                    Field candidate = NetworkManager.class.getDeclaredField(name);
                    candidate.setAccessible(true);
                    safra$channelField = candidate;
                    field = candidate;
                    break;
                } catch (NoSuchFieldException ignored) {
                }
            }
            if (field == null) {
                for (Field candidate : NetworkManager.class.getDeclaredFields()) {
                    if (Channel.class.isAssignableFrom(candidate.getType())) {
                        candidate.setAccessible(true);
                        safra$channelField = candidate;
                        field = candidate;
                        break;
                    }
                }
            }
        }
        if (field == null) {
            return null;
        }
        try {
            Object value = field.get(this);
            return value instanceof Channel ? (Channel) value : null;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
