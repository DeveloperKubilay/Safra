package org.developerkubilay.safra.client.p2p;

import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.button.Button;
import net.minecraft.util.text.TranslationTextComponent;
import org.developerkubilay.safra.p2p.P2pClientProxy;

public final class P2pConnectingScreen extends Screen {
    private final Screen parent;
    private final Runnable cancelAction;
    private boolean canceled;
    private String statusTranslationKey = "safra.p2p.prepare_message";

    public P2pConnectingScreen(Screen parent) {
        this(parent, () -> P2pManager.getInstance().cancelPendingRewrite());
    }

    public P2pConnectingScreen(Screen parent, Runnable cancelAction) {
        super(new TranslationTextComponent("connect.connecting"));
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
        this.addButton(new Button(this.width / 2 - 100, this.height / 2 + 25, 200, 20,
            new TranslationTextComponent("gui.cancel").getString(), button -> this.onClose()));
    }

    @Override
    public void render(int mouseX, int mouseY, float partialTick) {
        this.renderBackground();
        drawCenteredString(this.font, this.title.getString(), this.width / 2, this.height / 2 - 25, 0xFFFFFF);
        drawCenteredString(this.font, new TranslationTextComponent(this.statusTranslationKey).getString(), this.width / 2, this.height / 2 - 5, 0xFFFFFF);
        super.render(mouseX, mouseY, partialTick);
    }

    @Override
    public void onClose() {
        if (this.canceled) {
            return;
        }
        this.canceled = true;
        P2pClientProxy.clearConnectAttempt();
        this.cancelAction.run();
        if (this.minecraft != null) {
            this.minecraft.displayGuiScreen(this.parent);
        }
    }
}
