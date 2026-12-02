package org.developerkubilay.safra.client.p2p;

import net.minecraft.client.gui.screen.ConnectingScreen;
import net.minecraft.client.gui.screen.DisconnectedScreen;
import net.minecraft.client.gui.screen.MultiplayerScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ServerSelectionList;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.network.ServerPinger;
import net.minecraft.util.text.TranslationTextComponent;
import org.developerkubilay.safra.p2p.P2pClientProxy;

import java.net.UnknownHostException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

public final class SafraMultiplayerScreen extends MultiplayerScreen {
    private final ServerPinger safraServerPinger = new ServerPinger() {
        @Override
        public void ping(ServerData serverData) throws UnknownHostException {
            if (serverData != null && P2pManager.isLikelyP2pAddress(serverData.serverIP)) {
                serverData.pingToServer = 0L;
                serverData.serverMOTD = new TranslationTextComponent("safra.p2p.server_list_motd").getString();
                serverData.populationInfo = new TranslationTextComponent("safra.p2p.server_list_status").getString();
                serverData.playerList = "";
                serverData.pinged = true;
                return;
            }
            super.ping(serverData);
        }
    };

    public SafraMultiplayerScreen(Screen parentScreen) {
        super(parentScreen);
    }

    @Override
    public ServerPinger getOldServerPinger() {
        return this.safraServerPinger;
    }

    @Override
    public void tick() {
        super.tick();
        this.safraServerPinger.pingPendingNetworks();
    }

    @Override
    public void removed() {
        super.removed();
        this.safraServerPinger.clearPendingNetworks();
    }

    @Override
    public void connectToSelected() {
        if (this.serverListSelector != null) {
            ServerSelectionList.Entry selected = this.serverListSelector.getSelected();
            if (selected instanceof ServerSelectionList.NormalEntry) {
                ServerData serverData = ((ServerSelectionList.NormalEntry) selected).getServerData();
                if (serverData != null && P2pManager.isLikelyP2pAddress(serverData.serverIP)) {
                    connectP2p(serverData);
                    return;
                }
            }
        }
        super.connectToSelected();
    }

    private void connectP2p(ServerData serverData) {
        if (this.minecraft == null) {
            return;
        }
        ServerData snapshot = new ServerData(serverData.serverName, serverData.serverIP, serverData.isOnLAN());
        snapshot.copyFrom(serverData);
        P2pConnectingScreen progressScreen = new P2pConnectingScreen(this, () -> P2pManager.getInstance().cancelPendingRewrite());
        this.minecraft.displayGuiScreen(progressScreen);
        P2pManager.getInstance().createRewriteAsync(snapshot).whenComplete((rewriteResult, throwable) ->
            this.minecraft.execute(() -> {
                if (this.minecraft == null || this.minecraft.currentScreen != progressScreen) {
                    return;
                }
                if (throwable != null) {
                    P2pClientProxy.clearConnectAttempt();
                    Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null ? throwable.getCause() : throwable;
                    if (!(cause instanceof CancellationException)) {
                        this.minecraft.displayGuiScreen(new DisconnectedScreen(this, "connect.failed", P2pErrorComponents.preparationFailure(cause)));
                    }
                    return;
                }
                this.minecraft.displayGuiScreen(new ConnectingScreen(this, this.minecraft, rewriteResult.serverInfo()));
            }));
    }
}
