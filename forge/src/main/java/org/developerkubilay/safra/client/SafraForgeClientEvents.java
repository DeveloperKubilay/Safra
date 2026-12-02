package org.developerkubilay.safra.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.gui.GuiDisconnected;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiMultiplayer;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiScreenAddServer;
import net.minecraft.client.gui.GuiShareToLan;
import net.minecraft.client.multiplayer.GuiConnecting;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.resources.I18n;
import net.minecraft.event.ClickEvent;
import net.minecraft.util.IChatComponent;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.developerkubilay.safra.client.config.RemoteRendezvousConfigUpdater;
import org.developerkubilay.safra.client.config.SafraClientConfig;
import org.developerkubilay.safra.client.p2p.P2pErrorComponents;
import org.developerkubilay.safra.client.p2p.P2pManager;
import org.developerkubilay.safra.client.p2p.SafraGuiAddServer;
import org.developerkubilay.safra.client.p2p.SafraGuiMultiplayer;
import org.developerkubilay.safra.client.p2p.SafraGuiShareToLan;
import org.developerkubilay.safra.client.p2p.ShareCodeClickEvent;
import org.developerkubilay.safra.p2p.P2pClientProxy;
import org.lwjgl.input.Mouse;

import java.lang.reflect.Field;

public final class SafraForgeClientEvents {
    private static final Field MULTIPLAYER_PARENT_FIELD = findField(GuiMultiplayer.class, "parentScreen", "field_146798_g");
    private static final Field ADD_SERVER_PARENT_FIELD = findField(GuiScreenAddServer.class, "parentScreen", "field_146310_a");
    private static final Field ADD_SERVER_DATA_FIELD = findField(GuiScreenAddServer.class, "serverData", "field_146311_h");
    private static final Field DISCONNECTED_REASON_FIELD = findField(GuiDisconnected.class, "reason", "field_146306_a");
    private static final Field DISCONNECTED_MESSAGE_FIELD = findField(GuiDisconnected.class, "message", "field_146304_f");
    private static final Field DISCONNECTED_PARENT_FIELD = findField(GuiDisconnected.class, "parentScreen", "field_146307_h");

    static {
        P2pErrorComponents.warmUp();
        RemoteRendezvousConfigUpdater.initialize(SafraClientConfig.get());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> P2pManager.getInstance().shutdown(), "safra-p2p-shutdown"));
    }

    @SubscribeEvent
    public void onGuiOpen(GuiOpenEvent event) {
        if (event.gui instanceof GuiMainMenu) {
            P2pClientProxy.clearConnectAttempt();
            P2pManager.getInstance().shutdown();
            return;
        }
        if (event.gui instanceof GuiDisconnected) {
            P2pClientProxy.clearConnectAttempt();
            GuiDisconnected rewritten = rewriteDisconnectedScreen((GuiDisconnected) event.gui);
            if (rewritten != null) {
                event.gui = rewritten;
            }
            return;
        }
        if (event.gui instanceof GuiMultiplayer && !(event.gui instanceof SafraGuiMultiplayer)) {
            GuiMultiplayer gui = (GuiMultiplayer) event.gui;
            event.gui = new SafraGuiMultiplayer(resolveParent(gui));
            return;
        }
        if (event.gui instanceof GuiScreenAddServer) {
            GuiScreenAddServer addScreen = (GuiScreenAddServer) event.gui;
            ServerData serverData = resolveAddServerData(addScreen);
            if (serverData != null) {
                event.gui = new SafraGuiAddServer(resolveAddServerParent(addScreen), serverData);
            }
            return;
        }
        if (event.gui instanceof GuiShareToLan && !(event.gui instanceof SafraGuiShareToLan)) {
            event.gui = new SafraGuiShareToLan(Minecraft.getMinecraft().currentScreen);
        }
    }

    @SubscribeEvent
    public void onDrawScreenPost(GuiScreenEvent.DrawScreenEvent.Post event) {
        if (!(event.gui instanceof GuiConnecting)) {
            return;
        }
        String stageKey = P2pClientProxy.currentConnectingStageTranslationKey();
        if (stageKey == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        GuiScreen screen = event.gui;
        screen.drawCenteredString(mc.fontRendererObj, I18n.format(stageKey), screen.width / 2, screen.height / 2 - 34, 0xAAAAAA);
    }

    @SubscribeEvent
    public void onMouseInputPre(GuiScreenEvent.MouseInputEvent.Pre event) {
        if (!(event.gui instanceof GuiChat) || Mouse.getEventButton() != 0 || !Mouse.getEventButtonState() || GuiScreen.isShiftKeyDown()) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.ingameGUI == null) {
            return;
        }
        IChatComponent component = mc.ingameGUI.getChatGUI().getChatComponent(Mouse.getX(), Mouse.getY());
        if (component == null) {
            return;
        }
        ClickEvent clickEvent = component.getChatStyle().getChatClickEvent();
        if (clickEvent instanceof ShareCodeClickEvent) {
            GuiScreen.setClipboardString(clickEvent.getValue());
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void clientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        P2pManager.getInstance().tick(Minecraft.getMinecraft());
    }

    private static GuiScreen resolveParent(GuiMultiplayer gui) {
        if (MULTIPLAYER_PARENT_FIELD != null) {
            try {
                return (GuiScreen) MULTIPLAYER_PARENT_FIELD.get(gui);
            } catch (IllegalAccessException ignored) {
            }
        }
        return Minecraft.getMinecraft().currentScreen;
    }

    private static GuiScreen resolveAddServerParent(GuiScreenAddServer gui) {
        if (ADD_SERVER_PARENT_FIELD != null) {
            try {
                return (GuiScreen) ADD_SERVER_PARENT_FIELD.get(gui);
            } catch (IllegalAccessException ignored) {
            }
        }
        return Minecraft.getMinecraft().currentScreen;
    }

    private static ServerData resolveAddServerData(GuiScreenAddServer gui) {
        if (ADD_SERVER_DATA_FIELD != null) {
            try {
                return (ServerData) ADD_SERVER_DATA_FIELD.get(gui);
            } catch (IllegalAccessException ignored) {
            }
        }
        return null;
    }

    private static GuiDisconnected rewriteDisconnectedScreen(GuiDisconnected screen) {
        if (DISCONNECTED_REASON_FIELD == null || DISCONNECTED_MESSAGE_FIELD == null || DISCONNECTED_PARENT_FIELD == null) {
            P2pErrorComponents.disconnectFailure(null);
            return null;
        }
        try {
            String reason = (String) DISCONNECTED_REASON_FIELD.get(screen);
            IChatComponent message = (IChatComponent) DISCONNECTED_MESSAGE_FIELD.get(screen);
            GuiScreen parent = (GuiScreen) DISCONNECTED_PARENT_FIELD.get(screen);
            IChatComponent classified = P2pErrorComponents.disconnectFailure(message);
            if (classified != message && classified != null) {
                return new GuiDisconnected(parent, reason, classified);
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return null;
    }

    private static Field findField(Class<?> owner, String... names) {
        for (String name : names) {
            try {
                Field field = owner.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }
}
