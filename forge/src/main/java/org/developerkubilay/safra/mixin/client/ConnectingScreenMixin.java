package org.developerkubilay.safra.mixin.client;

import net.minecraft.client.gui.screen.ConnectingScreen;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TranslationTextComponent;
import org.developerkubilay.safra.p2p.P2pClientProxy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

@Mixin(value = ConnectingScreen.class, remap = false)
abstract class ConnectingScreenMixin {
    @Unique
    private static Field safra$statusField;

    @Inject(method = {"tick", "func_231023_e_"}, at = @At("TAIL"), remap = false)
    private void safra$updateP2pConnectingStatus(CallbackInfo ci) {
        String stageKey = P2pClientProxy.currentConnectingStageTranslationKey();
        if (stageKey == null) {
            return;
        }
        Field field = safra$findStatusField();
        if (field == null) {
            return;
        }
        try {
            field.set(this, new TranslationTextComponent(stageKey));
        } catch (IllegalAccessException ignored) {
        }
    }

    @Unique
    private static Field safra$findStatusField() {
        Field field = safra$statusField;
        if (field != null) {
            return field;
        }
        for (String name : new String[]{"field_209515_s", "status", "field_146371_g"}) {
            try {
                Field candidate = ConnectingScreen.class.getDeclaredField(name);
                if (ITextComponent.class.isAssignableFrom(candidate.getType())) {
                    candidate.setAccessible(true);
                    safra$statusField = candidate;
                    return candidate;
                }
            } catch (NoSuchFieldException ignored) {
            }
        }
        for (Field candidate : ConnectingScreen.class.getDeclaredFields()) {
            if (!Modifier.isStatic(candidate.getModifiers()) && ITextComponent.class.isAssignableFrom(candidate.getType())) {
                candidate.setAccessible(true);
                safra$statusField = candidate;
                return candidate;
            }
        }
        return null;
    }
}
