package org.developerkubilay.safra.client.p2p;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.text.TranslatableText;
import org.developerkubilay.safra.p2p.P2pClientProxy;

public final class P2pConnectingScreen extends Screen {
    private final Screen parent;
    private final Runnable cancelAction;
    private boolean canceled;
    private String statusTranslationKey = "safra.p2p.prepare_message";

    public P2pConnectingScreen(Screen parent, Runnable cancelAction) {
        super(new TranslatableText("connect.connecting"));
        this.parent = parent;
        this.cancelAction = cancelAction;
        P2pClientProxy.beginConnectAttempt();
    }

    @Override
    public void tick() {
        super.tick();
        String stageKey = P2pClientProxy.currentConnectingStageTranslationKey();
        if (stageKey != null) {
            this.statusTranslationKey = stageKey;
        }
    }

    @Override
    protected void init() {
        addButton(new ButtonWidget(width / 2 - 100, height / 2 + 25, 200, 20,
            new TranslatableText("gui.cancel"), button -> cancel()));
    }

    @Override
    public void render(MatrixStack matrices, int mouseX, int mouseY, float delta) {
        renderBackground(matrices);
        drawCenteredText(matrices, textRenderer, new TranslatableText("connect.connecting"), width / 2, height / 2 - 25, 0xFFFFFF);
        drawCenteredText(matrices, textRenderer, new TranslatableText(statusTranslationKey), width / 2, height / 2 - 5, 0xFFFFFF);
        super.render(matrices, mouseX, mouseY, delta);
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return true;
    }

    @Override
    public void onClose() {
        cancel();
    }

    private void cancel() {
        if (canceled) {
            return;
        }
        canceled = true;
        P2pClientProxy.clearConnectAttempt();
        cancelAction.run();
        MinecraftClient.getInstance().openScreen(parent);
    }
}
