package org.developerkubilay.safra.client.p2p;

import com.mojang.authlib.GameProfile;
import net.minecraft.entity.player.ServerPlayerEntity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.server.management.OpEntry;
import net.minecraft.server.management.OpList;
import net.minecraft.server.management.UserList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.UUID;

public final class SafraHostPermissions {
    private static final Logger LOGGER = LoggerFactory.getLogger(SafraHostPermissions.class);
    private static final int HOST_OPERATOR_LEVEL = 4;
    private static volatile Grant grant;

    private SafraHostPermissions() {
    }

    public static void activate(IntegratedServer server, UUID hostId, long generation, boolean grantHostOperator) {
        P2pManager manager = P2pManager.getInstance();
        synchronized (manager) {
            if (!grantHostOperator || hostId == null || !manager.isHosting() || manager.getHostStartGeneration() != generation) {
                return;
            }
            ServerPlayerEntity player = server.getPlayerList().getPlayerByUUID(hostId);
            if (player == null) {
                return;
            }
            GameProfile profile = player.getGameProfile();
            boolean insertedEntry = applyGrant(server, profile);
            grant = new Grant(server, hostId, profile, insertedEntry);
            server.getPlayerList().updatePermissionLevel(player);
        }
    }

    public static boolean isGranted(MinecraftServer server, GameProfile profile) {
        Grant current = grant;
        return current != null && profile != null && current.server.get() == server && current.hostId.equals(profile.getId());
    }

    public static void reset() {
        Grant current = grant;
        grant = null;
        IntegratedServer server = current == null ? null : current.server.get();
        if (server == null) {
            return;
        }
        if (current.insertedEntry) {
            clearGrant(server, current.profile);
        }
        server.execute(() -> {
            if (server.isServerRunning()) {
                ServerPlayerEntity player = server.getPlayerList().getPlayerByUUID(current.hostId);
                if (player != null) {
                    server.getPlayerList().updatePermissionLevel(player);
                }
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, OpEntry> opsValues(OpList ops) {
        for (String fieldName : new String[]{"values", "field_152696_d"}) {
            try {
                Field valuesField = UserList.class.getDeclaredField(fieldName);
                valuesField.setAccessible(true);
                return (Map<String, OpEntry>) valuesField.get(ops);
            } catch (ReflectiveOperationException ignored) {
            }
        }
        for (Field field : UserList.class.getDeclaredFields()) {
            if (Map.class.isAssignableFrom(field.getType()) && !Modifier.isStatic(field.getModifiers())) {
                try {
                    field.setAccessible(true);
                    return (Map<String, OpEntry>) field.get(ops);
                } catch (ReflectiveOperationException ignored) {
                }
            }
        }
        LOGGER.debug("Safra host operator grant could not access the ops list");
        return null;
    }

    private static boolean applyGrant(IntegratedServer server, GameProfile profile) {
        if (profile == null || profile.getId() == null) {
            return false;
        }
        OpList ops = server.getPlayerList().getOppedPlayers();
        Map<String, OpEntry> values = opsValues(ops);
        if (values == null) {
            return false;
        }
        String key = profile.getId().toString();
        if (values.containsKey(key)) {
            return false;
        }
        values.put(key, new OpEntry(profile, HOST_OPERATOR_LEVEL, false));
        return true;
    }

    private static void clearGrant(IntegratedServer server, GameProfile profile) {
        if (profile == null || profile.getId() == null) {
            return;
        }
        Map<String, OpEntry> values = opsValues(server.getPlayerList().getOppedPlayers());
        if (values != null) {
            values.remove(profile.getId().toString());
        }
    }

    private static final class Grant {
        private final WeakReference<IntegratedServer> server;
        private final UUID hostId;
        private final GameProfile profile;
        private final boolean insertedEntry;

        private Grant(IntegratedServer server, UUID hostId, GameProfile profile, boolean insertedEntry) {
            this.server = new WeakReference<>(server);
            this.hostId = hostId;
            this.profile = profile;
            this.insertedEntry = insertedEntry;
        }
    }
}
