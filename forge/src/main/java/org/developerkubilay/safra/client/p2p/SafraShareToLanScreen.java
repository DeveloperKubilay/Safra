package org.developerkubilay.safra.client.p2p;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ShareToLanScreen;
import net.minecraft.client.gui.widget.button.Button;
import net.minecraft.client.resources.I18n;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.HTTPUtil;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.StringTextComponent;
import net.minecraft.util.text.Style;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.util.text.TranslationTextComponent;
import net.minecraft.util.text.event.ClickEvent;
import net.minecraft.util.text.event.HoverEvent;
import net.minecraft.world.GameType;
import net.minecraft.world.dimension.DimensionType;
import net.minecraft.world.server.ServerWorld;
import org.developerkubilay.safra.client.config.RemoteRendezvousConfigUpdater;
import org.developerkubilay.safra.client.config.SafraClientConfig;
import org.developerkubilay.safra.p2p.P2pHostSupport;
import org.developerkubilay.safra.p2p.P2pShareCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class SafraShareToLanScreen extends ShareToLanScreen {
    private static final Logger SAFRA_LOGGER = LoggerFactory.getLogger("Safra P2P");

    private final Screen lastScreen;
    private String gameMode = "survival";
    private boolean allowCheats;
    private Button gameModeButton;
    private Button allowCheatsButton;
    private Button p2pButton;
    private Button onlineModeButton;

    public SafraShareToLanScreen(Screen lastScreen) {
        super(lastScreen);
        this.lastScreen = lastScreen;
    }

    @Override
    protected void init() {
        ForgeLanSessionState.loadFromConfig();
        this.allowCheats = ForgeLanSessionState.isAllowCommandsEnabled();
        if (this.minecraft != null && this.minecraft.getIntegratedServer() != null) {
            ForgeLanSessionState.initializeGameRules(this.minecraft);
        }

        this.addButton(new Button(
            this.width / 2 - 155,
            this.height - 28,
            150,
            20,
            I18n.format("lanServer.start"),
            button -> startLan()
        ));
        this.addButton(new Button(
            this.width / 2 + 5,
            this.height - 28,
            150,
            20,
            I18n.format("gui.cancel"),
            button -> {
                if (this.minecraft != null) {
                    this.minecraft.displayGuiScreen(this.lastScreen);
                }
            }
        ));
        this.gameModeButton = this.addButton(new Button(
            this.width / 2 - 155,
            100,
            150,
            20,
            I18n.format("selectWorld.gameMode"),
            button -> {
                cycleGameMode();
                updateDisplayNames();
            }
        ));
        this.allowCheatsButton = this.addButton(new Button(
            this.width / 2 + 5,
            100,
            150,
            20,
            I18n.format("selectWorld.allowCommands"),
            button -> {
                this.allowCheats = !this.allowCheats;
                ForgeLanSessionState.setAllowCommandsEnabled(this.allowCheats);
                updateDisplayNames();
            }
        ));
        updateDisplayNames();

        this.p2pButton = this.addButton(new Button(
            this.width / 2 - 100,
            156,
            98,
            20,
            getToggleText().getFormattedText(),
            button -> {
                ForgeLanSessionState.setP2pEnabled(!ForgeLanSessionState.isP2pEnabled());
                button.setMessage(getToggleText().getFormattedText());
            }
        ));
        this.onlineModeButton = this.addButton(new Button(
            this.width / 2 + 2,
            156,
            98,
            20,
            getOnlineModeText().getFormattedText(),
            button -> {
                ForgeLanSessionState.setOnlineModeEnabled(!ForgeLanSessionState.isOnlineModeEnabled());
                button.setMessage(getOnlineModeText().getFormattedText());
            }
        ));
        this.addButton(new Button(
            this.width / 2 - 100,
            180,
            200,
            20,
            new TranslationTextComponent("safra.p2p.server_settings.short").getFormattedText(),
            button -> {
                if (this.minecraft != null) {
                    this.minecraft.displayGuiScreen(new SafraLanServerSettingsScreen(this));
                }
            }
        ));
    }

    private void cycleGameMode() {
        if ("spectator".equals(this.gameMode)) {
            this.gameMode = "creative";
        } else if ("creative".equals(this.gameMode)) {
            this.gameMode = "adventure";
        } else if ("adventure".equals(this.gameMode)) {
            this.gameMode = "survival";
        } else {
            this.gameMode = "spectator";
        }
    }

    private void updateDisplayNames() {
        if (this.gameModeButton != null) {
            this.gameModeButton.setMessage(
                I18n.format("selectWorld.gameMode") + ": " + I18n.format("selectWorld.gameMode." + this.gameMode)
            );
        }
        if (this.allowCheatsButton != null) {
            this.allowCheatsButton.setMessage(
                I18n.format("selectWorld.allowCommands") + " " + I18n.format(this.allowCheats ? "options.on" : "options.off")
            );
        }
    }

    private void startLan() {
        Minecraft client = this.minecraft;
        if (client == null) {
            return;
        }
        client.displayGuiScreen(null);
        int port = HTTPUtil.getSuitableLanPort();
        IntegratedServer server = client.getIntegratedServer();
        if (server == null) {
            return;
        }

        server.setOnlineMode(ForgeLanSessionState.isOnlineModeEnabled());
        if (ForgeLanSessionState.isP2pEnabled()) {
            server.setPreventProxyConnections(false);
        }
        if (server.getServerHostname() == null) {
            server.setHostname("127.0.0.1");
        }
        SAFRA_LOGGER.debug("Safra LAN auth settings: onlineMode={}, preventProxyConnections={}",
            server.isServerInOnlineMode(), server.getPreventProxyConnections());

        boolean started = server.shareToLAN(GameType.getByName(this.gameMode), this.allowCheats, port);
        ITextComponent publishMessage = started
            ? new TranslationTextComponent("commands.publish.started", port)
            : new TranslationTextComponent("commands.publish.failed");
        client.ingameGUI.getChatGUI().printChatMessage(publishMessage);

        P2pManager manager = P2pManager.getInstance();
        if (!started || !ForgeLanSessionState.isP2pEnabled()) {
            manager.stopHosting();
            return;
        }

        if (!SafraClientConfig.get().getOpenToLanGameRules().isEmpty()) {
            ForgeLanGameRules.applyToServer(server, ForgeLanSessionState.getGameRuleSnapshot());
        }
        int tcpPort = server.getServerPort();
        client.ingameGUI.getChatGUI().printChatMessage(new TranslationTextComponent("safra.p2p.host.starting"));
        String fixedCode = ForgeLanSessionState.isFixedCodeEnabled() ? ForgeLanSessionState.getFixedCode() : null;
        ServerWorld world = server.func_71218_a(DimensionType.OVERWORLD);
        String worldCode = P2pHostSupport.formatWorldCode(server.getWorldName(), world == null ? 0L : world.getSeed());
        UUID hostId = client.player == null ? null : client.player.getGameProfile().getId();
        boolean grantHostOperator = ForgeLanSessionState.isGrantHostOperatorEnabled();
        synchronized (manager) {
            CompletableFuture<P2pShareCode> future = manager.startHostingAsync(tcpPort, fixedCode, worldCode,
                () -> client.execute(() -> {
                    if (client.world != null && client.getIntegratedServer() == server && manager.isHosting()) {
                        publishRelayWarning(client);
                    }
                }));
            long generation = manager.getHostStartGeneration();
            future.whenComplete((shareCode, throwable) -> {
                if (throwable == null) {
                    server.execute(() -> SafraHostPermissions.activate(server, hostId, generation, grantHostOperator));
                }
                client.execute(() -> {
                    if (client.world == null || client.getIntegratedServer() != server || manager.getHostStartGeneration() != generation) {
                        return;
                    }
                    if (throwable != null) {
                        publishStartFailure(client, tcpPort, throwable);
                    } else {
                        publishShareCode(client, tcpPort, shareCode);
                    }
                });
            });
        }
    }

    private static ITextComponent getToggleText() {
        return new TranslationTextComponent(ForgeLanSessionState.isP2pEnabled() ? "safra.p2p.button.on" : "safra.p2p.button.off");
    }

    private static ITextComponent getOnlineModeText() {
        return new TranslationTextComponent(
            ForgeLanSessionState.isOnlineModeEnabled()
                ? "safra.p2p.online_mode.short.on"
                : "safra.p2p.online_mode.short.off"
        );
    }

    private static void publishRelayWarning(Minecraft client) {
        client.ingameGUI.getChatGUI().printChatMessage(
            withStyle(new TranslationTextComponent("safra.p2p.host.relay_warning"), TextFormatting.YELLOW));
        client.ingameGUI.getChatGUI().printChatMessage(clickableLink(RemoteRendezvousConfigUpdater.discordUrl()));
        String youtubeUrl = RemoteRendezvousConfigUpdater.youtubeUrl();
        if (!youtubeUrl.isEmpty()) {
            client.ingameGUI.getChatGUI().printChatMessage(clickableLink(youtubeUrl));
        }
    }

    private static void publishShareCode(Minecraft client, int tcpPort, P2pShareCode shareCode) {
        String shareCodeText = shareCode.toDisplayCode();
        boolean hidden = SafraClientConfig.get().isDontSayCode();
        SAFRA_LOGGER.info("Safra P2P server opened on local TCP port {}. Share code: {}", tcpPort, hidden ? "hidden" : shareCodeText);
        client.keyboardListener.setClipboardString(shareCodeText);
        if (!hidden) {
            ITextComponent shareText = new StringTextComponent(shareCodeText).setStyle(new Style()
                .setColor(TextFormatting.AQUA)
                .setUnderlined(true)
                .setClickEvent(new ShareCodeClickEvent(shareCodeText))
                .setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new TranslationTextComponent("safra.p2p.copy_hint")))
                .setInsertion(shareCodeText));
            client.ingameGUI.getChatGUI().printChatMessage(new TranslationTextComponent("safra.p2p.host.started", shareText));
        }
        if (RemoteRendezvousConfigUpdater.hasNewerModVersion()) {
            client.ingameGUI.getChatGUI().printChatMessage(withStyle(
                new TranslationTextComponent("safra.p2p.host.update_available", RemoteRendezvousConfigUpdater.latestModVersion()), TextFormatting.YELLOW));
        }
        if (!hidden) {
            client.ingameGUI.getChatGUI().printChatMessage(new TranslationTextComponent("safra.p2p.host.copied"));
        }
        client.ingameGUI.getChatGUI().printChatMessage(new TranslationTextComponent("safra.p2p.host.instructions"));
    }

    private static void publishStartFailure(Minecraft client, int tcpPort, Throwable throwable) {
        Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null ? throwable.getCause() : throwable;
        if (cause instanceof CancellationException) {
            return;
        }
        String message = cause.getMessage() == null ? cause.toString() : cause.getMessage();
        SAFRA_LOGGER.warn("Safra P2P could not start on local TCP port {}", tcpPort, cause);
        client.ingameGUI.getChatGUI().printChatMessage(withStyle(new TranslationTextComponent("safra.p2p.host.failed", message), TextFormatting.RED));
    }

    private static ITextComponent withStyle(ITextComponent text, TextFormatting color) {
        return text.setStyle(new Style().setColor(color));
    }

    private static ITextComponent clickableLink(String url) {
        return new StringTextComponent(url).setStyle(new Style().setColor(TextFormatting.BLUE).setUnderlined(true)
            .setClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url)));
    }
}
