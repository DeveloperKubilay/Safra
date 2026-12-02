package org.developerkubilay.safra.client.p2p;

import com.mojang.authlib.GameProfile;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.server.management.UserList;
import net.minecraft.server.management.UserListOps;
import net.minecraft.server.management.UserListOpsEntry;
import org.apache.logging.log4j.Logger;
import org.developerkubilay.safra.util.SafraLogger;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.UUID;

public final class SafraHostPermissions {
    private static final Logger LOGGER = SafraLogger.get(SafraHostPermissions.class);
    private static final int HOST_OPERATOR_LEVEL = 4;
    private static volatile Grant grant;

    private SafraHostPermissions() {
    }

    public static void activate(IntegratedServer server, GameProfile fallbackProfile, long generation, boolean grantHostOperator) {
        P2pManager manager = P2pManager.getInstance();
        synchronized (manager) {
            UUID hostId = fallbackProfile == null ? null : fallbackProfile.getId();
            if (!grantHostOperator || hostId == null || !manager.isHosting() || manager.getHostStartGeneration() != generation) {
                return;
            }
            GameProfile profile = resolveProfile(server, hostId, fallbackProfile);
            if (!applyGrant(server, profile)) {
                return;
            }
            grant = new Grant(server, hostId, profile);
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
        clearGrant(server, current.profile);
    }

    private static GameProfile resolveProfile(IntegratedServer server, UUID hostId, GameProfile fallbackProfile) {
        for (Object entry : server.getConfigurationManager().playerEntityList) {
            if (entry instanceof EntityPlayerMP) {
                EntityPlayerMP player = (EntityPlayerMP) entry;
                GameProfile profile = player.getGameProfile();
                if (hostId.equals(player.getUniqueID()) || (profile != null && hostId.equals(profile.getId()))) {
                    return profile != null ? profile : fallbackProfile;
                }
            }
        }
        return fallbackProfile;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, UserListOpsEntry> opsValues(UserListOps ops) {
        for (String fieldName : new String[]{"field_152696_d", "values"}) {
            try {
                Field valuesField = UserList.class.getDeclaredField(fieldName);
                valuesField.setAccessible(true);
                return (Map<String, UserListOpsEntry>) valuesField.get(ops);
            } catch (ReflectiveOperationException ignored) {
            }
        }
        for (Field field : UserList.class.getDeclaredFields()) {
            if (Map.class.isAssignableFrom(field.getType()) && !java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                try {
                    field.setAccessible(true);
                    return (Map<String, UserListOpsEntry>) field.get(ops);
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
        UserListOps ops = server.getConfigurationManager().func_152603_m();
        Map<String, UserListOpsEntry> values = opsValues(ops);
        if (values == null) {
            return false;
        }
        values.put(profile.getId().toString(), new UserListOpsEntry(profile, HOST_OPERATOR_LEVEL));
        return true;
    }

    private static void clearGrant(IntegratedServer server, GameProfile profile) {
        if (profile == null || profile.getId() == null) {
            return;
        }
        UserListOps ops = server.getConfigurationManager().func_152603_m();
        Map<String, UserListOpsEntry> values = opsValues(ops);
        if (values != null) {
            values.remove(profile.getId().toString());
        }
    }

    private static final class Grant {
        private final WeakReference<IntegratedServer> server;
        private final UUID hostId;
        private final GameProfile profile;

        private Grant(IntegratedServer server, UUID hostId, GameProfile profile) {
            this.server = new WeakReference<IntegratedServer>(server);
            this.hostId = hostId;
            this.profile = profile;
        }
    }
}
