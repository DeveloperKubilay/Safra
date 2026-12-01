package org.developerkubilay.safra.client.p2p;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;

import java.io.IOException;

public final class SafraLanServerSettingsScreen extends GuiScreen {
    private final GuiScreen parent;
    private GuiButton grantHostOperatorButton;
    private GuiButton fixedCodeButton;

    public SafraLanServerSettingsScreen(GuiScreen parent) {
        this.parent = parent;
    }

    @Override
    public void initGui() {
        this.buttonList.clear();
        this.grantHostOperatorButton = new GuiButton(0, this.width / 2 - 100, this.height / 4 + 24, 200, 20, getGrantHostOperatorText());
        this.fixedCodeButton = new GuiButton(1, this.width / 2 - 100, this.height / 4 + 48, 200, 20, getFixedCodeText());
        this.buttonList.add(this.grantHostOperatorButton);
        this.buttonList.add(this.fixedCodeButton);
        this.buttonList.add(new GuiButton(2, this.width / 2 - 100, this.height / 4 + 72, 200, 20, I18n.format("safra.p2p.fixed_code.refresh")));
        this.buttonList.add(new GuiButton(3, this.width / 2 - 100, this.height / 4 + 96, 200, 20, I18n.format("safra.p2p.server_settings.reset")));
        this.buttonList.add(new GuiButton(4, this.width / 2 - 100, this.height / 4 + 144, 98, 20, I18n.format("gui.done")));
        this.buttonList.add(new GuiButton(5, this.width / 2 + 2, this.height / 4 + 144, 98, 20, I18n.format("gui.back")));
    }

    @Override
    protected void actionPerformed(GuiButton button) throws IOException {
        if (button.id == 0) {
            ForgeLanSessionState.setGrantHostOperatorEnabled(!ForgeLanSessionState.isGrantHostOperatorEnabled());
            button.displayString = getGrantHostOperatorText();
        } else if (button.id == 1) {
            ForgeLanSessionState.setFixedCodeEnabled(!ForgeLanSessionState.isFixedCodeEnabled());
            button.displayString = getFixedCodeText();
        } else if (button.id == 2) {
            ForgeLanSessionState.regenerateFixedCode();
        } else if (button.id == 3) {
            ForgeLanSessionState.resetServerSettings();
            if (grantHostOperatorButton != null) {
                grantHostOperatorButton.displayString = getGrantHostOperatorText();
            }
            if (fixedCodeButton != null) {
                fixedCodeButton.displayString = getFixedCodeText();
            }
        } else if (button.id == 4 || button.id == 5) {
            this.mc.displayGuiScreen(parent);
        }
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        this.drawDefaultBackground();
        this.drawCenteredString(this.fontRendererObj, I18n.format("safra.p2p.server_settings"), this.width / 2, this.height / 4, 0xFFFFFF);
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    private String getGrantHostOperatorText() {
        return I18n.format(ForgeLanSessionState.isGrantHostOperatorEnabled()
            ? "safra.p2p.grant_host_operator.on" : "safra.p2p.grant_host_operator.off");
    }

    private String getFixedCodeText() {
        return I18n.format(ForgeLanSessionState.isFixedCodeEnabled() ? "safra.p2p.fixed_code.on" : "safra.p2p.fixed_code.off");
    }
}
