package org.developerkubilay.safra.mixin.client;

import net.minecraft.client.gui.screen.ConnectScreen;
import net.minecraft.text.Text;
import net.minecraft.text.TranslatableText;
import org.developerkubilay.safra.p2p.P2pClientProxy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ConnectScreen.class)
abstract class ConnectScreenMixin {
    @Shadow
    private Text status;

    @Inject(method = "tick", at = @At("TAIL"))
    private void safra$updateP2pConnectingStatus(CallbackInfo ci) {
        String stageKey = P2pClientProxy.currentConnectingStageTranslationKey();
        if (stageKey != null) {
            this.status = new TranslatableText(stageKey);
        }
    }
}
