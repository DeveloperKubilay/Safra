package org.developerkubilay.safra.client.p2p;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;
import org.developerkubilay.safra.p2p.P2pClientProxy;
import org.lwjgl.input.Keyboard;

import java.io.IOException;

public final class P2pConnectingScreen extends GuiScreen {
    private final GuiScreen parent;
    private final Runnable cancelAction;
    private boolean canceled;
    private String statusTranslationKey = "safra.p2p.prepare_message";

    public P2pConnectingScreen(GuiScreen parent) {
        this(parent, () -> P2pManager.getInstance().cancelPendingRewrite());
    }

    public P2pConnectingScreen(GuiScreen parent, Runnable cancelAction) {
        this.parent = parent;
        this.cancelAction = cancelAction;
        P2pClientProxy.beginConnectAttempt();
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        String stageKey = P2pClientProxy.currentConnectingStageTranslationKey();
        if (stageKey != null) {
            this.statusTranslationKey = stageKey;
        }
    }

    @Override
    public void initGui() {
        this.buttonList.clear();
        this.buttonList.add(new GuiButton(0, this.width / 2 - 100, this.height / 2 + 25, 200, 20, I18n.format("gui.cancel")));
    }

    @Override
    protected void actionPerformed(GuiButton button) throws IOException {
        if (button.id == 0) {
            cancel();
        }
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (keyCode == Keyboard.KEY_ESCAPE) {
            cancel();
        }
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        this.drawDefaultBackground();
        this.drawCenteredString(this.fontRendererObj, I18n.format("connect.connecting"), this.width / 2, this.height / 2 - 25, 0xFFFFFF);
        this.drawCenteredString(this.fontRendererObj, I18n.format(this.statusTranslationKey), this.width / 2, this.height / 2 - 5, 0xFFFFFF);
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    public void cancel() {
        if (this.canceled) {
            return;
        }
        this.canceled = true;
        P2pClientProxy.clearConnectAttempt();
        this.cancelAction.run();
        if (this.mc != null) {
            this.mc.displayGuiScreen(this.parent);
        }
    }
}
