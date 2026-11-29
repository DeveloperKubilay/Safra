package org.developerkubilay.safra.mixin.client;

import net.minecraft.network.ClientConnection;
import org.spongepowered.asm.mixin.Mixin;

/**
 * 1.20.2+ removed {@code setAutoRead(false)} during handshake/login packet sends,
 * so no Netty event-loop deferral hook is needed for 1.20.2 through 1.20.6.
 */
@Mixin(ClientConnection.class)
abstract class ClientConnectionMixin {
}
