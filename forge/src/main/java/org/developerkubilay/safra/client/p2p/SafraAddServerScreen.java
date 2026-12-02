package org.developerkubilay.safra.client.p2p;

import it.unimi.dsi.fastutil.booleans.BooleanConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.IGuiEventListener;
import net.minecraft.client.gui.screen.AddServerScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.gui.widget.Widget;
import net.minecraft.client.gui.widget.button.Button;
import net.minecraft.client.multiplayer.ServerAddress;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TranslationTextComponent;
import org.developerkubilay.safra.client.config.SafraClientConfig;

import java.net.IDN;
import java.util.function.Predicate;

public final class SafraAddServerScreen extends AddServerScreen {
    private static final Predicate<String> ADDRESS_FILTER = value -> {
        if (value == null || value.isEmpty()) {
            return true;
        }
        try {
            IDN.toASCII(value.split(":")[0]);
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    };

    private final Screen parentScreen;
    private final BooleanConsumer callback;
    private final ServerData serverData;
    private TextFieldWidget nameField;
    private TextFieldWidget addressField;
    private Button resourcePackButton;
    private Button addButton;
    private Button p2pButton;
    private boolean p2pEnabled;
    private boolean p2pInitialized;

    public SafraAddServerScreen(Screen parentScreen, BooleanConsumer callback, ServerData serverData) {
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

        this.nameField = new TextFieldWidget(this.font, this.width / 2 - 100, 66, 200, 20, I18n.format("addServer.enterName"));
        this.nameField.setFocused2(true);
        this.nameField.setText(this.serverData != null && this.serverData.serverName != null ? this.serverData.serverName : "");
        this.nameField.setResponder(value -> updateValidation());
        this.children.add(this.nameField);

        this.addressField = new TextFieldWidget(this.font, this.width / 2 - 100, 106, 200, 20, I18n.format("addServer.enterIp"));
        this.addressField.setMaxStringLength(200);
        String existingAddress = this.serverData != null && this.serverData.serverIP != null ? this.serverData.serverIP : "";
        boolean storedAddress = P2pManager.isP2pStoredAddress(existingAddress);
        if (!this.p2pInitialized) {
            this.p2pEnabled = storedAddress || SafraClientConfig.get().isDirectConnectP2pEnabled();
        } else if (storedAddress) {
            this.p2pEnabled = true;
        }
        this.addressField.setText(storedAddress ? P2pManager.toDisplayAddress(existingAddress) : existingAddress);
        this.addressField.setValidator(ADDRESS_FILTER);
        this.addressField.setResponder(value -> updateValidation());
        this.children.add(this.addressField);

        this.resourcePackButton = this.addButton(new Button(
            this.width / 2 - 100,
            this.height / 4 + 72,
            200,
            20,
            getResourcePackText(),
            button -> {
                if (this.serverData != null) {
                    ServerData.ServerResourceMode[] modes = ServerData.ServerResourceMode.values();
                    this.serverData.setResourceMode(modes[(this.serverData.getResourceMode().ordinal() + 1) % modes.length]);
                }
                button.setMessage(getResourcePackText());
            }
        ));
        this.addButton = this.addButton(new Button(
            this.width / 2 - 100,
            this.height / 4 + 108,
            98,
            20,
            I18n.format("addServer.add"),
            button -> submitAddServer()
        ));
        this.addButton(new Button(
            this.width / 2 + 2,
            this.height / 4 + 108,
            98,
            20,
            I18n.format("gui.cancel"),
            button -> closeCancel()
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
                if (this.p2pEnabled && this.addressField != null) {
                    String currentAddress = this.addressField.getText();
                    if (currentAddress != null && !currentAddress.isEmpty() && !P2pManager.isValidP2pAddress(currentAddress)) {
                        this.addressField.setText("");
                    }
                }
                button.setMessage(getToggleText().getFormattedText());
                refreshAddressField();
                updateValidation();
            }
        ));

        this.setFocusedDefault(this.nameField);
        this.p2pInitialized = true;
        refreshAddressField();
        updateValidation();
    }

    @Override
    public void tick() {
        if (this.nameField != null) {
            this.nameField.tick();
        }
        if (this.addressField != null) {
            this.addressField.tick();
        }
    }

    @Override
    public void resize(Minecraft client, int width, int height) {
        String currentAddress = this.addressField == null ? "" : this.addressField.getText();
        String currentName = this.nameField == null ? "" : this.nameField.getText();
        this.init(client, width, height);
        if (this.addressField != null) {
            this.addressField.setText(currentAddress);
        }
        if (this.nameField != null) {
            this.nameField.setText(currentName);
        }
        updateValidation();
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == 256 && this.shouldCloseOnEsc()) {
            closeCancel();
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
    }

    @Override
    public void render(int mouseX, int mouseY, float partialTicks) {
        this.renderBackground();
        drawCenteredString(this.font, this.title.getFormattedText(), this.width / 2, 17, 0xFFFFFF);
        drawString(this.font, I18n.format("addServer.enterName"), this.width / 2 - 100, 53, 0xA0A0A0);
        drawString(this.font, I18n.format("addServer.enterIp"), this.width / 2 - 100, 94, 0xA0A0A0);
        if (this.nameField != null) {
            this.nameField.render(mouseX, mouseY, partialTicks);
        }
        if (this.addressField != null) {
            this.addressField.render(mouseX, mouseY, partialTicks);
        }
        for (Widget widget : this.buttons) {
            widget.render(mouseX, mouseY, partialTicks);
        }
    }

    private void closeCancel() {
        if (this.callback != null) {
            this.callback.accept(false);
        } else if (this.minecraft != null) {
            this.minecraft.displayGuiScreen(this.parentScreen);
        }
    }

    private void submitAddServer() {
        SafraClientConfig.get().setDirectConnectP2pEnabled(this.p2pEnabled);
        if (this.serverData != null) {
            this.serverData.serverName = this.nameField == null ? "" : this.nameField.getText();
            String address = this.addressField == null ? "" : this.addressField.getText();
            if (this.p2pEnabled && P2pManager.isValidP2pAddress(address)) {
                address = P2pManager.toStoredAddress(address);
            }
            if (this.addressField != null) {
                this.addressField.setText(address);
            }
            this.serverData.serverIP = address;
        }
        if (this.callback != null) {
            this.callback.accept(true);
        }
    }

    private void refreshAddressField() {
        if (this.addressField != null) {
            this.addressField.setSuggestion(this.p2pEnabled ? I18n.format("safra.p2p.placeholder") : null);
        }
    }

    private void updateValidation() {
        if (this.addButton == null || this.addressField == null || this.nameField == null) {
            return;
        }
        String address = this.addressField.getText();
        String name = this.nameField.getText();
        boolean validAddress = this.p2pEnabled
            ? P2pManager.isValidP2pAddress(address)
            : (address != null && !address.isEmpty() && address.split(":").length > 0 && ServerAddress.fromString(address) != null);
        this.addButton.active = validAddress && name != null && !name.isEmpty();
    }

    private String getResourcePackText() {
        ServerData.ServerResourceMode mode = this.serverData == null
            ? ServerData.ServerResourceMode.PROMPT
            : this.serverData.getResourceMode();
        return I18n.format("addServer.resourcePack") + ": " + mode.getMotd().getFormattedText();
    }

    private ITextComponent getToggleText() {
        return new TranslationTextComponent(this.p2pEnabled ? "safra.p2p.button.on" : "safra.p2p.button.off");
    }
}
