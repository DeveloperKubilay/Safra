package org.developerkubilay.safra.client.p2p;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiDisconnected;
import net.minecraft.client.gui.GuiListExtended;
import net.minecraft.client.gui.GuiMultiplayer;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.ServerListEntryNormal;
import net.minecraft.client.gui.ServerSelectionList;
import net.minecraft.client.multiplayer.GuiConnecting;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.network.OldServerPinger;
import net.minecraft.client.resources.I18n;
import org.developerkubilay.safra.p2p.P2pClientProxy;
import org.apache.logging.log4j.Logger;
import org.developerkubilay.safra.util.SafraLogger;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.UnknownHostException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

public class SafraGuiMultiplayer extends GuiMultiplayer {
    private static final Logger LOGGER = SafraLogger.get(SafraGuiMultiplayer.class);
    private static final Field SERVER_LIST_SELECTOR_FIELD = findField(GuiMultiplayer.class, "serverListSelector", "field_146803_h");
    private static final Field SELECTED_SERVER_FIELD = findField(GuiMultiplayer.class, "selectedServer", "field_146811_z");
    private static final Method GET_SELECTED_METHOD = findMethod(ServerSelectionList.class, "func_148193_k", "getSelected");
    private static final Method GET_LIST_ENTRY_METHOD = findMethod(GuiListExtended.class, "getListEntry", "func_148180_b", int.class);
    private static final Method GET_SERVER_DATA_METHOD = findMethod(ServerListEntryNormal.class, "getServerData", "func_148296_a");

    private final OldServerPinger safraServerPinger = new OldServerPinger() {
        @Override
        public void ping(ServerData server) throws UnknownHostException {
            if (server != null && P2pManager.isLikelyP2pAddress(server.serverIP)) {
                server.pingToServer = 0L;
                server.version = 47;
                server.populationInfo = I18n.format("safra.p2p.server_list_status");
                server.serverMOTD = I18n.format("safra.p2p.server_list_motd");
                server.playerList = "";
                server.field_78841_f = true;
                return;
            }
            super.ping(server);
        }
    };

    public SafraGuiMultiplayer(GuiScreen parentScreen) {
        super(parentScreen);
    }

    @Override
    public OldServerPinger getOldServerPinger() {
        return this.safraServerPinger;
    }

    @Override
    public void updateScreen() {
        super.updateScreen();
        this.safraServerPinger.pingPendingNetworks();
    }

    @Override
    public void onGuiClosed() {
        super.onGuiClosed();
        this.safraServerPinger.clearPendingNetworks();
    }

    @Override
    protected void actionPerformed(GuiButton button) throws IOException {
        if (button.id == 4) {
            this.mc.displayGuiScreen(new SafraDirectConnectScreen(this, new ServerData("", "", false)));
            return;
        }
        if (button.id == 1 && connectSelectedP2p()) {
            return;
        }
        super.actionPerformed(button);
    }

    @Override
    public void connectToSelected() {
        if (connectSelectedP2p()) {
            return;
        }
        super.connectToSelected();
    }

    private boolean connectSelectedP2p() {
        ServerData selected = getSelectedServer();
        if (selected == null || !P2pManager.isLikelyP2pAddress(selected.serverIP)) {
            return false;
        }

        ServerData snapshot = new ServerData(selected.serverName, selected.serverIP, selected.func_181041_d());
        snapshot.copyFrom(selected);

        P2pConnectingScreen progressScreen = new P2pConnectingScreen(this, () -> P2pManager.getInstance().cancelPendingRewrite());
        this.mc.displayGuiScreen(progressScreen);
        P2pManager.getInstance().createRewriteAsync(snapshot).whenComplete((rewriteResult, throwable) ->
            this.mc.addScheduledTask(() -> {
                if (this.mc == null || this.mc.currentScreen != progressScreen) {
                    return;
                }
                if (throwable != null) {
                    P2pClientProxy.clearConnectAttempt();
                    Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null
                        ? throwable.getCause()
                        : throwable;
                    if (!(cause instanceof CancellationException)) {
                        this.mc.displayGuiScreen(new GuiDisconnected(this, "connect.failed", P2pErrorComponents.preparationFailure(cause)));
                    }
                    return;
                }
                this.mc.displayGuiScreen(new GuiConnecting(this, this.mc, rewriteResult.serverInfo()));
            })
        );
        return true;
    }

    private ServerData getSelectedServer() {
        try {
            if (SERVER_LIST_SELECTOR_FIELD != null && GET_SELECTED_METHOD != null && GET_LIST_ENTRY_METHOD != null) {
                Object selector = SERVER_LIST_SELECTOR_FIELD.get(this);
                if (selector != null) {
                    int selectedIndex = (Integer) GET_SELECTED_METHOD.invoke(selector);
                    if (selectedIndex < 0) {
                        return null;
                    }
                    Object entry = GET_LIST_ENTRY_METHOD.invoke(selector, selectedIndex);
                    if (entry instanceof ServerListEntryNormal) {
                        if (GET_SERVER_DATA_METHOD != null) {
                            return (ServerData) GET_SERVER_DATA_METHOD.invoke(entry);
                        }
                        return ((ServerListEntryNormal) entry).getServerData();
                    }
                    return null;
                }
            }
            if (SELECTED_SERVER_FIELD != null) {
                return (ServerData) SELECTED_SERVER_FIELD.get(this);
            }
        } catch (ReflectiveOperationException exception) {
            LOGGER.warn("Could not read selected server in multiplayer screen", exception);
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

    private static Method findMethod(Class<?> owner, String nameA, String nameB, Class<?>... parameterTypes) {
        for (String name : new String[]{nameA, nameB}) {
            try {
                Method method = owner.getDeclaredMethod(name, parameterTypes);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }
}
