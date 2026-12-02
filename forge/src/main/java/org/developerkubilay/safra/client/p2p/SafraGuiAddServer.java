package org.developerkubilay.safra.client.p2p;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.multiplayer.ServerAddress;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.resources.I18n;
import org.developerkubilay.safra.client.config.SafraClientConfig;
import org.lwjgl.input.Keyboard;

import java.io.IOException;

public final class SafraGuiAddServer extends GuiScreen {
    private final GuiScreen parentScreen;
    private final ServerData serverData;
    private GuiTextField serverNameField;
    private GuiTextField serverIpField;
    private GuiButton doneButton;
    private GuiButton resourcePacksButton;
    private GuiButton p2pButton;
    private boolean p2pEnabled;
    private boolean initialized;

    public SafraGuiAddServer(GuiScreen parentScreen, ServerData serverData) {
        this.parentScreen = parentScreen;
        this.serverData = serverData;
    }

    @Override
    public void initGui() {
        Keyboard.enableRepeatEvents(true);
        this.buttonList.clear();

        String currentName;
        String currentAddress;
        boolean nameFocused = true;
        boolean ipFocused = false;
        if (!this.initialized) {
            currentName = this.serverData.serverName == null ? "" : this.serverData.serverName;
            String rawIp = this.serverData.serverIP == null ? "" : this.serverData.serverIP;
            boolean storedAddress = P2pManager.isP2pStoredAddress(rawIp);
            String trimmedIp = rawIp.trim();
            this.p2pEnabled = storedAddress
                || (trimmedIp.isEmpty() ? SafraClientConfig.get().isDirectConnectP2pEnabled() : P2pManager.isLikelyP2pAddress(trimmedIp));
            currentAddress = storedAddress ? P2pManager.toDisplayAddress(rawIp) : rawIp;
            this.initialized = true;
        } else {
            currentName = this.serverNameField == null ? "" : this.serverNameField.getText();
            currentAddress = this.serverIpField == null ? "" : this.serverIpField.getText();
            nameFocused = this.serverNameField != null && this.serverNameField.isFocused();
            ipFocused = this.serverIpField != null && this.serverIpField.isFocused();
            if (!nameFocused && !ipFocused) {
                nameFocused = true;
            }
        }

        this.resourcePacksButton = new GuiButton(2, this.width / 2 - 100, this.height / 4 + 72, 200, 20, getResourcePackText());
        this.doneButton = new GuiButton(0, this.width / 2 - 100, this.height / 4 + 108, 98, 20, I18n.format("addServer.add"));
        GuiButton cancelButton = new GuiButton(1, this.width / 2 + 2, this.height / 4 + 108, 98, 20, I18n.format("gui.cancel"));
        this.p2pButton = new GuiButton(3, this.width / 2 - 100, this.height / 4 + 132, 200, 20, getToggleText());
        this.buttonList.add(this.resourcePacksButton);
        this.buttonList.add(this.doneButton);
        this.buttonList.add(cancelButton);
        this.buttonList.add(this.p2pButton);

        this.serverNameField = new GuiTextField(0, this.fontRendererObj, this.width / 2 - 100, 66, 200, 20);
        this.serverNameField.setFocused(nameFocused);
        this.serverNameField.setText(currentName);

        this.serverIpField = new GuiTextField(1, this.fontRendererObj, this.width / 2 - 100, 106, 200, 20);
        this.serverIpField.setMaxStringLength(200);
        this.serverIpField.setFocused(ipFocused);
        this.serverIpField.setText(currentAddress);

        updateValidation();
    }

    @Override
    public void onGuiClosed() {
        Keyboard.enableRepeatEvents(false);
    }

    @Override
    protected void actionPerformed(GuiButton button) throws IOException {
        if (!button.enabled) {
            return;
        }
        if (button.id == 2) {
            ServerData.ServerResourceMode[] modes = ServerData.ServerResourceMode.values();
            int nextIndex = (this.serverData.getResourceMode().ordinal() + 1) % modes.length;
            this.serverData.setResourceMode(modes[nextIndex]);
            this.resourcePacksButton.displayString = getResourcePackText();
            return;
        }
        if (button.id == 3) {
            this.p2pEnabled = !this.p2pEnabled;
            SafraClientConfig.get().setDirectConnectP2pEnabled(this.p2pEnabled);
            this.p2pButton.displayString = getToggleText();
            updateValidation();
            return;
        }
        if (button.id == 1) {
            cancel();
            return;
        }
        if (button.id == 0) {
            saveAndClose();
        }
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        this.serverNameField.textboxKeyTyped(typedChar, keyCode);
        this.serverIpField.textboxKeyTyped(typedChar, keyCode);
        if (keyCode == Keyboard.KEY_TAB) {
            boolean focusName = !this.serverNameField.isFocused();
            this.serverNameField.setFocused(focusName);
            this.serverIpField.setFocused(!focusName);
        }
        if (keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER) {
            if (this.doneButton != null && this.doneButton.enabled) {
                saveAndClose();
            }
            return;
        }
        if (keyCode == Keyboard.KEY_ESCAPE) {
            cancel();
            return;
        }
        updateValidation();
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws IOException {
        super.mouseClicked(mouseX, mouseY, mouseButton);
        this.serverIpField.mouseClicked(mouseX, mouseY, mouseButton);
        this.serverNameField.mouseClicked(mouseX, mouseY, mouseButton);
    }

    @Override
    public void updateScreen() {
        this.serverNameField.updateCursorCounter();
        this.serverIpField.updateCursorCounter();
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        this.drawDefaultBackground();
        this.drawCenteredString(this.fontRendererObj, I18n.format("addServer.title"), this.width / 2, 17, 0xFFFFFF);
        this.drawString(this.fontRendererObj, I18n.format("addServer.enterName"), this.width / 2 - 100, 53, 0xA0A0A0);
        this.drawString(this.fontRendererObj, I18n.format("addServer.enterIp"), this.width / 2 - 100, 94, 0xA0A0A0);
        this.serverNameField.drawTextBox();
        this.serverIpField.drawTextBox();
        if (this.p2pEnabled && this.serverIpField.getText().isEmpty() && !this.serverIpField.isFocused()) {
            this.drawString(this.fontRendererObj, I18n.format("safra.p2p.placeholder"), this.width / 2 - 96, 112, 0x707070);
        }
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    private void saveAndClose() {
        String name = this.serverNameField.getText().trim();
        String address = this.serverIpField.getText().trim();
        if (name.isEmpty()) {
            return;
        }
        if (this.p2pEnabled) {
            if (!P2pManager.isValidP2pAddress(address)) {
                return;
            }
            this.serverData.serverName = name;
            this.serverData.serverIP = P2pManager.toStoredAddress(address);
        } else {
            if (!isValidDirectAddress(address)) {
                return;
            }
            this.serverData.serverName = name;
            this.serverData.serverIP = address;
        }
        if (this.parentScreen != null) {
            this.parentScreen.confirmClicked(true, 0);
        } else if (this.mc != null) {
            this.mc.displayGuiScreen(null);
        }
    }

    private void cancel() {
        if (this.parentScreen != null) {
            this.parentScreen.confirmClicked(false, 0);
        } else if (this.mc != null) {
            this.mc.displayGuiScreen(null);
        }
    }

    private void updateValidation() {
        if (this.doneButton == null || this.serverNameField == null || this.serverIpField == null) {
            return;
        }
        String name = this.serverNameField.getText().trim();
        String address = this.serverIpField.getText();
        this.doneButton.enabled = !name.isEmpty()
            && (this.p2pEnabled ? P2pManager.isValidP2pAddress(address) : isValidDirectAddress(address));
    }

    private String getResourcePackText() {
        return I18n.format("addServer.resourcePack") + ": " + this.serverData.getResourceMode().getMotd().getFormattedText();
    }

    private String getToggleText() {
        return I18n.format(this.p2pEnabled ? "safra.p2p.button.on" : "safra.p2p.button.off");
    }

    private static boolean isValidDirectAddress(String address) {
        if (address == null) {
            return false;
        }
        String trimmed = address.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        int lastColon = trimmed.lastIndexOf(':');
        if (trimmed.startsWith("[")) {
            int closingBracket = trimmed.indexOf(']');
            if (closingBracket <= 1) {
                return false;
            }
            if (closingBracket == trimmed.length() - 1) {
                return ServerAddress.fromString(trimmed) != null;
            }
            if (closingBracket + 1 != lastColon || lastColon >= trimmed.length() - 1) {
                return false;
            }
            return isValidPort(trimmed.substring(lastColon + 1)) && ServerAddress.fromString(trimmed) != null;
        }
        if (lastColon >= 0) {
            if (trimmed.indexOf(':') != lastColon || lastColon == 0 || lastColon == trimmed.length() - 1) {
                return false;
            }
            if (!isValidPort(trimmed.substring(lastColon + 1))) {
                return false;
            }
        }
        return ServerAddress.fromString(trimmed) != null;
    }

    private static boolean isValidPort(String rawPort) {
        try {
            int port = Integer.parseInt(rawPort);
            return port >= 1 && port <= 65535;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }
}
