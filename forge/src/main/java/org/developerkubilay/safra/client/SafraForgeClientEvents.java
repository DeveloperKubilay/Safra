package org.developerkubilay.safra.client;

import it.unimi.dsi.fastutil.booleans.BooleanConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screen.AddServerScreen;
import net.minecraft.client.gui.screen.ChatScreen;
import net.minecraft.client.gui.screen.ConnectingScreen;
import net.minecraft.client.gui.screen.DisconnectedScreen;
import net.minecraft.client.gui.screen.MainMenuScreen;
import net.minecraft.client.gui.screen.MultiplayerScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ServerListScreen;
import net.minecraft.client.gui.screen.ShareToLanScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TranslationTextComponent;
import net.minecraft.util.text.event.ClickEvent;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.developerkubilay.safra.SafraForge;
import org.developerkubilay.safra.client.config.RemoteRendezvousConfigUpdater;
import org.developerkubilay.safra.client.config.SafraClientConfig;
import org.developerkubilay.safra.client.p2p.P2pErrorComponents;
import org.developerkubilay.safra.client.p2p.P2pManager;
import org.developerkubilay.safra.client.p2p.SafraAddServerScreen;
import org.developerkubilay.safra.client.p2p.SafraDirectConnectScreen;
import org.developerkubilay.safra.client.p2p.SafraMultiplayerScreen;
import org.developerkubilay.safra.client.p2p.SafraShareToLanScreen;
import org.developerkubilay.safra.client.p2p.ShareCodeClickEvent;
import org.developerkubilay.safra.p2p.P2pClientProxy;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

@Mod.EventBusSubscriber(modid = SafraForge.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
public final class SafraForgeClientEvents {
    private static final Field LAN_LAST_SCREEN_FIELD = findField(ShareToLanScreen.class, "lastScreen", "field_146598_a");
    private static final Field MULTIPLAYER_PARENT_FIELD = findField(MultiplayerScreen.class, "parentScreen", "field_146798_g");
    private static final Field DIRECT_CALLBACK_FIELD = findField(ServerListScreen.class, "field_213027_d");
    private static final Field DIRECT_SERVER_DATA_FIELD = findField(ServerListScreen.class, "serverData", "field_146301_f");
    private static final Field ADD_SERVER_CALLBACK_FIELD = findField(AddServerScreen.class, "field_213032_b");
    private static final Field ADD_SERVER_DATA_FIELD = findField(AddServerScreen.class, "serverData", "field_146311_h");
    private static final Field DISCONNECTED_MESSAGE_FIELD = findField(DisconnectedScreen.class, "message", "field_146304_f");
    private static final Field DISCONNECTED_NEXT_SCREEN_FIELD = findField(DisconnectedScreen.class, "nextScreen", "field_146307_h");
    private static Field connectingStatusField;

    static {
        P2pErrorComponents.warmUp();
        RemoteRendezvousConfigUpdater.initialize(SafraClientConfig.get());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> P2pManager.getInstance().shutdown(), "safra-p2p-shutdown"));
    }

    private SafraForgeClientEvents() {
    }

    @SubscribeEvent
    public static void onGuiOpen(GuiOpenEvent event) {
        Screen gui = event.getGui();
        if (gui instanceof MainMenuScreen) {
            P2pClientProxy.clearConnectAttempt();
            P2pManager.getInstance().shutdown();
            return;
        }
        if (gui instanceof DisconnectedScreen) {
            P2pClientProxy.clearConnectAttempt();
            DisconnectedScreen rewritten = rewriteDisconnectedScreen((DisconnectedScreen) gui);
            if (rewritten != null) {
                event.setGui(rewritten);
            }
            return;
        }
        if (gui instanceof MultiplayerScreen && !(gui instanceof SafraMultiplayerScreen)) {
            Screen parent = readField(MULTIPLAYER_PARENT_FIELD, gui, Minecraft.getInstance().currentScreen);
            event.setGui(new SafraMultiplayerScreen(parent));
            return;
        }
        if (gui instanceof ShareToLanScreen && !(gui instanceof SafraShareToLanScreen)) {
            Screen lastScreen = readField(LAN_LAST_SCREEN_FIELD, gui, Minecraft.getInstance().currentScreen);
            event.setGui(new SafraShareToLanScreen(lastScreen));
            return;
        }
        if (gui instanceof ServerListScreen && !(gui instanceof SafraDirectConnectScreen)) {
            BooleanConsumer callback = readField(DIRECT_CALLBACK_FIELD, gui, null);
            ServerData serverData = readField(DIRECT_SERVER_DATA_FIELD, gui, null);
            if (callback != null) {
                event.setGui(new SafraDirectConnectScreen(Minecraft.getInstance().currentScreen, callback, serverData));
            }
            return;
        }
        if (gui instanceof AddServerScreen && !(gui instanceof SafraAddServerScreen)) {
            BooleanConsumer callback = readField(ADD_SERVER_CALLBACK_FIELD, gui, null);
            ServerData serverData = readField(ADD_SERVER_DATA_FIELD, gui, null);
            if (callback != null) {
                event.setGui(new SafraAddServerScreen(Minecraft.getInstance().currentScreen, callback, serverData));
            }
        }
    }

    @SubscribeEvent
    public static void clientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        P2pManager.getInstance().tick(client);
        if (client != null && client.currentScreen instanceof ConnectingScreen) {
            updateConnectingStatus((ConnectingScreen) client.currentScreen);
        }
    }

    @SubscribeEvent
    public static void onDrawScreenPost(GuiScreenEvent.DrawScreenEvent.Post event) {
        if (event.getGui() instanceof ConnectingScreen) {
            updateConnectingStatus((ConnectingScreen) event.getGui());
        }
    }

    @SubscribeEvent
    public static void onMouseClickedPre(GuiScreenEvent.MouseClickedEvent.Pre event) {
        if (!(event.getGui() instanceof ChatScreen) || event.getButton() != 0 || Screen.hasShiftDown()) {
            return;
        }
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.ingameGUI == null) {
            return;
        }
        ITextComponent component = client.ingameGUI.getChatGUI().getTextComponent(event.getMouseX(), event.getMouseY());
        if (component == null) {
            return;
        }
        ClickEvent clickEvent = component.getStyle().getClickEvent();
        if (clickEvent instanceof ShareCodeClickEvent) {
            client.keyboardListener.setClipboardString(clickEvent.getValue());
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void clientLoggingOut(ClientPlayerNetworkEvent.LoggedOutEvent event) {
        Minecraft client = Minecraft.getInstance();
        if (client != null && (client.world != null || client.getIntegratedServer() != null)) {
            P2pManager.getInstance().stopActiveSessionOnDisconnect();
        }
    }

    private static void updateConnectingStatus(ConnectingScreen screen) {
        String stageKey = P2pClientProxy.currentConnectingStageTranslationKey();
        if (stageKey == null) {
            return;
        }
        Field field = findConnectingStatusField();
        if (field == null) {
            return;
        }
        try {
            field.set(screen, new TranslationTextComponent(stageKey));
        } catch (IllegalAccessException ignored) {
        }
    }

    private static DisconnectedScreen rewriteDisconnectedScreen(DisconnectedScreen screen) {
        if (DISCONNECTED_MESSAGE_FIELD == null || DISCONNECTED_NEXT_SCREEN_FIELD == null) {
            P2pErrorComponents.disconnectFailure(null);
            return null;
        }
        try {
            ITextComponent message = (ITextComponent) DISCONNECTED_MESSAGE_FIELD.get(screen);
            Screen nextScreen = (Screen) DISCONNECTED_NEXT_SCREEN_FIELD.get(screen);
            ITextComponent classified = P2pErrorComponents.disconnectFailure(message);
            if (classified != message && classified != null) {
                ITextComponent title = screen.getTitle();
                String reasonKey = title instanceof TranslationTextComponent
                    ? ((TranslationTextComponent) title).getKey()
                    : "connect.failed";
                return new DisconnectedScreen(nextScreen, reasonKey, classified);
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return null;
    }

    private static Field findConnectingStatusField() {
        Field cached = connectingStatusField;
        if (cached != null) {
            return cached;
        }
        for (String name : new String[]{"field_209515_s", "status", "field_146371_g"}) {
            try {
                Field candidate = ConnectingScreen.class.getDeclaredField(name);
                if (ITextComponent.class.isAssignableFrom(candidate.getType())) {
                    candidate.setAccessible(true);
                    connectingStatusField = candidate;
                    return candidate;
                }
            } catch (NoSuchFieldException ignored) {
            }
        }
        for (Field candidate : ConnectingScreen.class.getDeclaredFields()) {
            if (!Modifier.isStatic(candidate.getModifiers()) && ITextComponent.class.isAssignableFrom(candidate.getType())) {
                candidate.setAccessible(true);
                connectingStatusField = candidate;
                return candidate;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <T> T readField(Field field, Object target, T fallback) {
        if (field == null || target == null) {
            return fallback;
        }
        try {
            return (T) field.get(target);
        } catch (IllegalAccessException ignored) {
            return fallback;
        }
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
