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
import org.developerkubilay.safra.p2p.P2pClientProxy;
import org.apache.logging.log4j.Logger;
import org.developerkubilay.safra.util.SafraLogger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

public class SafraGuiMultiplayer extends GuiMultiplayer {
    private static final Logger LOGGER = SafraLogger.get(SafraGuiMultiplayer.class);
    private static final Field SELECTION_LIST_FIELD = findField(GuiMultiplayer.class, "field_146803_h", "serverListSelector");
    private static final Field SELECTED_SERVER_FIELD = findField(GuiMultiplayer.class, "field_146811_z", "selectedServer");
    private static final Method GET_SELECTED_INDEX_METHOD = findMethod(ServerSelectionList.class, "func_148193_k", "getSelected");
    private static final Method GET_LIST_ENTRY_METHOD = findMethod(GuiListExtended.class, "getListEntry", "func_148180_b", Integer.TYPE);
    private static final Method GET_SERVER_DATA_METHOD = findMethod(ServerListEntryNormal.class, "func_148296_a", "getServerData");

    public SafraGuiMultiplayer(GuiScreen parentScreen) {
        super(parentScreen);
    }

    @Override
    protected void actionPerformed(GuiButton button) {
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
    public void func_146796_h() {
        if (connectSelectedP2p()) {
            return;
        }
        super.func_146796_h();
    }

    private boolean connectSelectedP2p() {
        ServerData selected = getSelectedServer();
        if (selected == null || !P2pManager.isLikelyP2pAddress(selected.serverIP)) {
            return false;
        }

        ServerData snapshot = new ServerData(selected.serverName, selected.serverIP, selected.func_152585_d());
        snapshot.func_152583_a(selected);

        P2pConnectingScreen progressScreen = new P2pConnectingScreen(this, () -> P2pManager.getInstance().cancelPendingRewrite());
        this.mc.displayGuiScreen(progressScreen);
        P2pManager.getInstance().createRewriteAsync(snapshot).whenComplete((rewriteResult, throwable) ->
            this.mc.func_152344_a(() -> {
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
            if (SELECTION_LIST_FIELD != null && GET_SELECTED_INDEX_METHOD != null && GET_LIST_ENTRY_METHOD != null) {
                Object selectionList = SELECTION_LIST_FIELD.get(this);
                if (selectionList != null) {
                    int index = ((Integer) GET_SELECTED_INDEX_METHOD.invoke(selectionList)).intValue();
                    if (index < 0) {
                        return null;
                    }
                    Object entry = GET_LIST_ENTRY_METHOD.invoke(selectionList, Integer.valueOf(index));
                    if (entry instanceof ServerListEntryNormal) {
                        if (GET_SERVER_DATA_METHOD != null) {
                            return (ServerData) GET_SERVER_DATA_METHOD.invoke(entry);
                        }
                        return ((ServerListEntryNormal) entry).func_148296_a();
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
