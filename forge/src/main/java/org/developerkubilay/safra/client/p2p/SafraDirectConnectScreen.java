package org.developerkubilay.safra.client.p2p;

import it.unimi.dsi.fastutil.booleans.BooleanConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.IGuiEventListener;
import net.minecraft.client.gui.screen.ConnectingScreen;
import net.minecraft.client.gui.screen.DisconnectedScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ServerListScreen;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.gui.widget.Widget;
import net.minecraft.client.gui.widget.button.Button;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TranslationTextComponent;
import org.developerkubilay.safra.client.config.SafraClientConfig;
import org.developerkubilay.safra.p2p.P2pClientProxy;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

public final class SafraDirectConnectScreen extends ServerListScreen {
    private final Screen parentScreen;
    private final BooleanConsumer callback;
    private final ServerData serverData;
    private TextFieldWidget ipField;
    private Button selectButton;
    private Button p2pButton;
    private boolean p2pEnabled;
    private boolean p2pInitialized;

    public SafraDirectConnectScreen(Screen parentScreen, BooleanConsumer callback, ServerData serverData) {
        super(callback, serverData);
        this.parentScreen = parentScreen;
        this.callback = callback;
        this.serverData = serverData;
    }

    @Override
    protected void init() {
        if (this.minecraft != null) {
            this.minecraft.keyboardListener.enableRepeatEvents(true);
        }
        this.buttons.clear();
        this.children.clear();

        this.selectButton = this.addButton(new Button(
            this.width / 2 - 100,
            this.height / 4 + 108,
            200,
            20,
            I18n.format("selectServer.select"),
            button -> submitDirectConnect()
        ));
        this.p2pButton = this.addButton(new Button(
            this.width / 2 - 100,
            this.height / 4 + 132,
            200,
            20,
            getToggleText().getFormattedText(),
            button -> {
                this.p2pEnabled = !this.p2pEnabled;
                SafraClientConfig.get().setDirectConnectP2pEnabled(this.p2pEnabled);
                if (this.p2pEnabled && this.ipField != null) {
                    String typedAddress = this.ipField.getText();
                    if (typedAddress != null && !typedAddress.isEmpty() && !P2pManager.isValidP2pAddress(typedAddress)) {
                        this.ipField.setText("");
                    }
                }
                button.setMessage(getToggleText().getFormattedText());
                refreshAddressField();
                updateValidation();
            }
        ));
        this.addButton(new Button(
            this.width / 2 - 100,
            this.height / 4 + 156,
            200,
            20,
            I18n.format("gui.cancel"),
            button -> {
                if (this.callback != null) {
                    this.callback.accept(false);
                } else if (this.minecraft != null) {
                    this.minecraft.displayGuiScreen(this.parentScreen);
                }
            }
        ));

        this.ipField = new TextFieldWidget(this.font, this.width / 2 - 100, 116, 200, 20, I18n.format("addServer.enterIp"));
        this.ipField.setMaxStringLength(200);
        this.ipField.setFocused2(true);

        String initialAddress = this.serverData != null && this.serverData.serverIP != null && !this.serverData.serverIP.isEmpty()
            ? this.serverData.serverIP
            : (this.minecraft != null ? this.minecraft.gameSettings.lastServer : "");
        if (initialAddress == null) {
            initialAddress = "";
        }

        boolean storedAddress = P2pManager.isP2pStoredAddress(initialAddress);
        boolean likelyP2pAddress = P2pManager.isLikelyP2pAddress(initialAddress);
        if (!this.p2pInitialized) {
            this.p2pEnabled = likelyP2pAddress || SafraClientConfig.get().isDirectConnectP2pEnabled();
        } else if (storedAddress) {
            this.p2pEnabled = true;
        }
        this.ipField.setText(storedAddress ? P2pManager.toDisplayAddress(initialAddress) : initialAddress);
        this.ipField.setResponder(value -> updateValidation());

        this.children.add(this.ipField);
        this.setFocusedDefault(this.ipField);

        this.p2pInitialized = true;
        this.p2pButton.setMessage(getToggleText().getFormattedText());
        refreshAddressField();
        updateValidation();
    }

    @Override
    public void tick() {
        if (this.ipField != null) {
            this.ipField.tick();
        }
    }

    @Override
    public void resize(Minecraft client, int width, int height) {
        String current = this.ipField == null ? "" : this.ipField.getText();
        this.init(client, width, height);
        if (this.ipField != null) {
            this.ipField.setText(current);
            updateValidation();
        }
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (this.getFocused() == this.ipField && (keyCode == 257 || keyCode == 335)) {
            if (this.selectButton != null && this.selectButton.active) {
                submitDirectConnect();
            }
            return true;
        }
        if (keyCode == 256 && this.shouldCloseOnEsc()) {
            if (this.callback != null) {
                this.callback.accept(false);
            } else if (this.minecraft != null) {
                this.minecraft.displayGuiScreen(this.parentScreen);
            }
            return true;
        }
        if (keyCode == 258) {
            boolean forward = !hasShiftDown();
            if (!this.changeFocus(forward)) {
                this.changeFocus(forward);
            }
            return true;
        }
        IGuiEventListener focused = this.getFocused();
        return focused != null && focused.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void removed() {
        if (this.minecraft != null) {
            this.minecraft.keyboardListener.enableRepeatEvents(false);
        }
        String storedAddress = persistStoredAddress();
        if (this.minecraft != null) {
            this.minecraft.gameSettings.lastServer = storedAddress;
            this.minecraft.gameSettings.saveOptions();
        }
    }

    @Override
    public void render(int mouseX, int mouseY, float partialTicks) {
        this.renderBackground();
        drawCenteredString(this.font, this.title.getFormattedText(), this.width / 2, 20, 0xFFFFFF);
        drawString(this.font, I18n.format("addServer.enterIp"), this.width / 2 - 100, 100, 0xA0A0A0);
        if (this.ipField != null) {
            this.ipField.render(mouseX, mouseY, partialTicks);
        }
        for (Widget widget : this.buttons) {
            widget.render(mouseX, mouseY, partialTicks);
        }
    }

    private void submitDirectConnect() {
        if (this.minecraft == null) {
            return;
        }
        String rawAddress = this.ipField == null ? "" : this.ipField.getText();
        String storedAddress = persistStoredAddress();
        this.minecraft.gameSettings.lastServer = storedAddress;
        this.minecraft.gameSettings.saveOptions();

        if (!this.p2pEnabled || !P2pManager.isValidP2pAddress(rawAddress)) {
            if (this.callback != null) {
                this.callback.accept(true);
            }
            return;
        }

        ServerData target = this.serverData == null
            ? new ServerData(I18n.format("selectServer.defaultName"), storedAddress, false)
            : this.serverData;
        target.serverIP = storedAddress;

        Screen fallbackParent = this.parentScreen != null ? this.parentScreen : this;
        P2pConnectingScreen progressScreen = new P2pConnectingScreen(fallbackParent, () -> P2pManager.getInstance().cancelPendingRewrite());
        this.minecraft.displayGuiScreen(progressScreen);
        P2pManager.getInstance().createRewriteAsync(target).whenComplete((rewriteResult, throwable) ->
            this.minecraft.execute(() -> {
                if (this.minecraft == null || this.minecraft.currentScreen != progressScreen) {
                    return;
                }
                if (throwable != null) {
                    P2pClientProxy.clearConnectAttempt();
                    Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null ? throwable.getCause() : throwable;
                    if (!(cause instanceof CancellationException)) {
                        this.minecraft.displayGuiScreen(new DisconnectedScreen(fallbackParent, "connect.failed", P2pErrorComponents.preparationFailure(cause)));
                    }
                    return;
                }
                this.minecraft.displayGuiScreen(new ConnectingScreen(fallbackParent, this.minecraft, rewriteResult.serverInfo()));
            }));
    }

    private String persistStoredAddress() {
        SafraClientConfig.get().setDirectConnectP2pEnabled(this.p2pEnabled);
        if (this.ipField == null) {
            return this.serverData != null && this.serverData.serverIP != null ? this.serverData.serverIP : "";
        }
        String address = this.ipField.getText();
        if (address == null) {
            address = "";
        }
        if (this.p2pEnabled && P2pManager.isValidP2pAddress(address)) {
            address = P2pManager.toStoredAddress(address);
        }
        this.ipField.setText(address);
        if (this.serverData != null) {
            this.serverData.serverIP = address;
        }
        return address;
    }

    private void refreshAddressField() {
        if (this.ipField != null) {
            this.ipField.setSuggestion(this.p2pEnabled ? I18n.format("safra.p2p.placeholder") : null);
        }
    }

    private void updateValidation() {
        if (this.selectButton == null || this.ipField == null) {
            return;
        }
        String address = this.ipField.getText();
        this.selectButton.active = this.p2pEnabled
            ? P2pManager.isValidP2pAddress(address)
            : isValidDirectAddress(address);
    }

    private ITextComponent getToggleText() {
        return new TranslationTextComponent(this.p2pEnabled ? "safra.p2p.button.on" : "safra.p2p.button.off");
    }

    private static boolean isValidDirectAddress(String address) {
        if (address == null) {
            return false;
        }
        String trimmed = address.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        int separator = trimmed.lastIndexOf(':');
        if (separator < 0) {
            return true;
        }
        if (separator == trimmed.length() - 1) {
            return false;
        }
        try {
            int port = Integer.parseInt(trimmed.substring(separator + 1));
            return port >= 1 && port <= 65535;
        } catch (NumberFormatException exception) {
            return false;
        }
    }
}
