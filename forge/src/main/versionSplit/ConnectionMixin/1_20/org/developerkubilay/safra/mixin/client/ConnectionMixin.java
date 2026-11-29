package org.developerkubilay.safra.mixin.client;

import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Forge 1.20 (46.0.14) already dispatches {@code setAutoRead(false)} via
 * {@code channel.eventLoop().execute(...)}, so no redirect is needed here.
 */
@Mixin(Connection.class)
abstract class ConnectionMixin {
}
