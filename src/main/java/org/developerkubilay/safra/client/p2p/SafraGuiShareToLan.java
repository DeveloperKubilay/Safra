package org.developerkubilay.safra.client.p2p;

import com.mojang.authlib.GameProfile;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;
import net.minecraft.event.ClickEvent;
import net.minecraft.event.HoverEvent;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.world.World;
import net.minecraft.world.WorldSettings;
import org.developerkubilay.safra.client.config.RemoteRendezvousConfigUpdater;
import org.developerkubilay.safra.client.config.SafraClientConfig;
import org.developerkubilay.safra.p2p.P2pHostSupport;
import org.developerkubilay.safra.p2p.P2pShareCode;
import org.apache.logging.log4j.Logger;
import org.developerkubilay.safra.util.SafraLogger;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class SafraGuiShareToLan extends GuiScreen {
    private static final Logger SAFRA_LOGGER = SafraLogger.get("Safra");
    private final GuiScreen parent;
    private String gameMode = "survival";
    private boolean allowCommands;
    private GuiButton gameModeButton;
    private GuiButton commandsButton;
    private GuiButton p2pButton;
    private GuiButton onlineModeButton;

    public SafraGuiShareToLan(GuiScreen parent) {
        this.parent = parent;
    }

    @Override
    public void initGui() {
        ForgeLanSessionState.loadFromConfig();
        ForgeLanSessionState.initializeGameRules(this.mc);
        this.allowCommands = ForgeLanSessionState.isAllowCommandsEnabled();
        this.buttonList.clear();
        this.buttonList.add(this.gameModeButton = new GuiButton(0, this.width / 2 - 155, this.height - 112, 150, 20, getGameModeText()));
        this.buttonList.add(this.commandsButton = new GuiButton(1, this.width / 2 + 5, this.height - 112, 150, 20, getAllowCommandsText()));
        this.buttonList.add(this.p2pButton = new GuiButton(2, this.width / 2 - 155, this.height - 88, 150, 20, getP2pText()));
        this.buttonList.add(this.onlineModeButton = new GuiButton(3, this.width / 2 + 5, this.height - 88, 150, 20, getOnlineModeText()));
        this.buttonList.add(new GuiButton(4, this.width / 2 - 155, this.height - 52, 150, 20, I18n.format("selectServer.open")));
        this.buttonList.add(new GuiButton(5, this.width / 2 + 5, this.height - 52, 150, 20, I18n.format("gui.cancel")));
        this.buttonList.add(new GuiButton(6, this.width / 2 - 100, this.height - 28, 200, 20, I18n.format("safra.p2p.server_settings.short")));
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (button.id == 0) {
            cycleGameMode();
            button.displayString = getGameModeText();
            return;
        }
        if (button.id == 1) {
            this.allowCommands = !this.allowCommands;
            ForgeLanSessionState.setAllowCommandsEnabled(this.allowCommands);
            button.displayString = getAllowCommandsText();
            return;
        }
        if (button.id == 2) {
            ForgeLanSessionState.setP2pEnabled(!ForgeLanSessionState.isP2pEnabled());
            button.displayString = getP2pText();
            return;
        }
        if (button.id == 3) {
            ForgeLanSessionState.setOnlineModeEnabled(!ForgeLanSessionState.isOnlineModeEnabled());
            button.displayString = getOnlineModeText();
            return;
        }
        if (button.id == 5) {
            this.mc.displayGuiScreen(parent);
            return;
        }
        if (button.id == 6) {
            this.mc.displayGuiScreen(new SafraLanServerSettingsScreen(this));
            return;
        }
        if (button.id == 4) {
            openLan();
        }
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        this.drawDefaultBackground();
        this.drawCenteredString(this.fontRendererObj, I18n.format("lanServer.title"), this.width / 2, 50, 0xFFFFFF);
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    private void openLan() {
        IntegratedServer server = this.mc.getIntegratedServer();
        if (server == null) {
            return;
        }

        try {
            for (String getter : new String[]{"getServerHostname", "func_71211_k", "getHostname"}) {
                try {
                    java.lang.reflect.Method getMethod = server.getClass().getMethod(getter);
                    Object current = getMethod.invoke(server);
                    if (current == null) {
                        for (String setter : new String[]{"setServerHostname", "func_71189_e", "setHostname"}) {
                            try {
                                java.lang.reflect.Method setMethod = server.getClass().getMethod(setter, String.class);
                                setMethod.invoke(server, "127.0.0.1");
                                break;
                            } catch (NoSuchMethodException ignored) {}
                        }
                    }
                    break;
                } catch (NoSuchMethodException ignored) {}
            }
        } catch (Throwable ignored) {
        }

        server.setOnlineMode(ForgeLanSessionState.isOnlineModeEnabled());
        String port = server.shareToLAN(resolveGameType(), this.allowCommands);
        if (port == null) {
            this.mc.ingameGUI.getChatGUI().printChatMessage(new ChatComponentTranslation("commands.publish.failed"));
            this.mc.displayGuiScreen(null);
            return;
        }

        if (!SafraClientConfig.get().getOpenToLanGameRules().isEmpty()) {
            ForgeLanGameRules.applyToServer(server, ForgeLanSessionState.getGameRuleSnapshot());
        }
        this.mc.ingameGUI.getChatGUI().printChatMessage(new ChatComponentTranslation("commands.publish.started", port));
        this.mc.displayGuiScreen(null);

        if (!ForgeLanSessionState.isP2pEnabled()) {
            P2pManager.getInstance().stopHosting();
            return;
        }

        final int tcpPort = parseLanPort(port);
        if (tcpPort <= 0) {
            P2pManager.getInstance().stopHosting();
            this.mc.ingameGUI.getChatGUI().printChatMessage(
                new ChatComponentTranslation("safra.p2p.host.failed", "Invalid LAN port: " + port)
                    .setChatStyle(new ChatStyle().setColor(EnumChatFormatting.RED))
            );
            return;
        }
        this.mc.ingameGUI.getChatGUI().printChatMessage(new ChatComponentTranslation("safra.p2p.host.starting"));
        String fixedCode = ForgeLanSessionState.isFixedCodeEnabled() ? ForgeLanSessionState.getFixedCode() : null;
        World overworld = server.worldServerForDimension(0);
        String worldCode = P2pHostSupport.formatWorldCode(server.getWorldName(), overworld == null ? 0L : overworld.getSeed());
        GameProfile hostProfile = this.mc.thePlayer == null ? null : this.mc.thePlayer.getGameProfile();
        boolean grantHostOperator = ForgeLanSessionState.isGrantHostOperatorEnabled();
        P2pManager manager = P2pManager.getInstance();
        synchronized (manager) {
            CompletableFuture<P2pShareCode> future = manager.startHostingAsync(tcpPort, fixedCode, worldCode, () -> mc.func_152344_a(new Runnable() {
                @Override
                public void run() {
                    publishRelayWarning();
                }
            }));
            long generation = manager.getHostStartGeneration();
            future.whenComplete((shareCode, throwable) -> mc.func_152344_a(new Runnable() {
                @Override
                public void run() {
                    if (mc.theWorld == null || mc.getIntegratedServer() != server || manager.getHostStartGeneration() != generation) {
                        return;
                    }
                    if (throwable != null) {
                        Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null ? throwable.getCause() : throwable;
                        if (cause instanceof CancellationException) {
                            return;
                        }
                        String message = cause.getMessage() == null ? cause.toString() : cause.getMessage();
                        SAFRA_LOGGER.warn("Safra P2P could not start on local TCP port {}", tcpPort, cause);
                        mc.ingameGUI.getChatGUI().printChatMessage(new ChatComponentTranslation("safra.p2p.host.failed", message).setChatStyle(new ChatStyle().setColor(EnumChatFormatting.RED)));
                        return;
                    }
                    SafraHostPermissions.activate(server, hostProfile, generation, grantHostOperator);
                    publishShareCode(tcpPort, shareCode);
                }
            }));
        }
    }

    private void publishRelayWarning() {
        this.mc.ingameGUI.getChatGUI().printChatMessage(
            new ChatComponentTranslation("safra.p2p.host.relay_warning")
                .setChatStyle(new ChatStyle().setColor(EnumChatFormatting.YELLOW))
        );
        String discordUrl = RemoteRendezvousConfigUpdater.discordUrl();
        this.mc.ingameGUI.getChatGUI().printChatMessage(clickableLink(discordUrl));
        String youtubeUrl = RemoteRendezvousConfigUpdater.youtubeUrl();
        if (!youtubeUrl.isEmpty()) {
            this.mc.ingameGUI.getChatGUI().printChatMessage(clickableLink(youtubeUrl));
        }
    }

    private static ChatComponentText clickableLink(String url) {
        ChatComponentText link = new ChatComponentText(url);
        ChatStyle style = new ChatStyle().setColor(EnumChatFormatting.BLUE).setUnderlined(Boolean.TRUE);
        try {
            Class<?> clickEventClass = Class.forName("net.minecraft.event.ClickEvent");
            Class<?> actionClass = Class.forName("net.minecraft.event.ClickEvent$Action");
            Object action = Enum.valueOf((Class<Enum>) actionClass, "OPEN_URL");
            Object clickEvent = clickEventClass.getConstructor(actionClass, String.class).newInstance(action, url);
            for (String methodName : new String[]{"setChatClickEvent", "func_150241_a", "setClickEvent"}) {
                try {
                    style.getClass().getMethod(methodName, clickEventClass).invoke(style, clickEvent);
                    break;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
        }
        link.setChatStyle(style);
        return link;
    }

    private void publishShareCode(int tcpPort, P2pShareCode shareCode) {
        String shareCodeText = shareCode.toDisplayCode();
        boolean hidden = SafraClientConfig.get().isDontSayCode();
        SAFRA_LOGGER.info("Safra P2P server opened on local TCP port {}. Share code: {}",
            tcpPort, hidden ? "hidden" : shareCodeText);
        GuiScreen.setClipboardString(shareCodeText);
        if (!hidden) {
            ChatComponentText display = new ChatComponentText(shareCodeText);
            display.setChatStyle(new ChatStyle()
                .setColor(EnumChatFormatting.AQUA)
                .setUnderlined(Boolean.TRUE)
                .setChatClickEvent(new ShareCodeClickEvent(shareCodeText))
                .setChatHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new ChatComponentTranslation("safra.p2p.copy_hint"))));
            this.mc.ingameGUI.getChatGUI().printChatMessage(new ChatComponentTranslation("safra.p2p.host.started", display));
        }
        if (RemoteRendezvousConfigUpdater.hasNewerModVersion()) {
            this.mc.ingameGUI.getChatGUI().printChatMessage(
                new ChatComponentTranslation("safra.p2p.host.update_available", RemoteRendezvousConfigUpdater.latestModVersion())
                    .setChatStyle(new ChatStyle().setColor(EnumChatFormatting.YELLOW))
            );
        }
        if (!hidden) {
            this.mc.ingameGUI.getChatGUI().printChatMessage(new ChatComponentTranslation("safra.p2p.host.copied"));
        }
        this.mc.ingameGUI.getChatGUI().printChatMessage(new ChatComponentTranslation("safra.p2p.host.instructions"));
    }

    private void cycleGameMode() {
        if ("survival".equals(gameMode)) {
            gameMode = "creative";
        } else if ("creative".equals(gameMode)) {
            gameMode = "adventure";
        } else {
            gameMode = "survival";
        }
    }

    private WorldSettings.GameType resolveGameType() {
        WorldSettings.GameType type = WorldSettings.getGameTypeById(0);
        if ("creative".equals(gameMode)) {
            type = WorldSettings.GameType.CREATIVE;
        } else if ("adventure".equals(gameMode)) {
            type = WorldSettings.GameType.ADVENTURE;
        }
        return type == null ? WorldSettings.GameType.SURVIVAL : type;
    }

    private String getGameModeText() {
        return I18n.format("selectWorld.gameMode") + ": " + I18n.format("selectWorld.gameMode." + gameMode);
    }

    private String getAllowCommandsText() {
        return I18n.format(this.allowCommands ? "safra.p2p.allow_commands.on" : "safra.p2p.allow_commands.off");
    }

    private String getP2pText() {
        return I18n.format(ForgeLanSessionState.isP2pEnabled() ? "safra.p2p.button.on" : "safra.p2p.button.off");
    }

    private String getOnlineModeText() {
        return I18n.format(ForgeLanSessionState.isOnlineModeEnabled() ? "safra.p2p.online_mode.short.on" : "safra.p2p.online_mode.short.off");
    }

    private static int parseLanPort(String port) {
        if (port == null) {
            return -1;
        }
        try {
            int parsed = Integer.parseInt(port.trim());
            return parsed > 0 && parsed <= 65535 ? parsed : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }
}
