package org.developerkubilay.safra.client.p2p;

import net.minecraft.world.GameRules;
import org.developerkubilay.safra.client.config.SafraClientConfig;
import org.developerkubilay.safra.p2p.P2pHostSupport;
import net.minecraft.client.MinecraftClient;

import java.util.LinkedHashMap;
import java.util.Map;

public final class FabricLanSessionState {
    private static volatile boolean p2pEnabled = true;
    private static volatile boolean onlineModeEnabled = false;
    private static volatile boolean allowCommandsEnabled;
    private static volatile boolean grantHostOperatorEnabled;
    private static volatile boolean fixedCodeEnabled;
    private static volatile String fixedCode = "";
    private static volatile Map<String, String> gameRuleSnapshot = java.util.Collections.emptyMap();
    private static volatile Map<String, String> defaultGameRuleSnapshot = java.util.Collections.emptyMap();

    private FabricLanSessionState() {
    }

    public static void loadFromConfig() {
        SafraClientConfig config = SafraClientConfig.get();
        p2pEnabled = config.isOpenToLanP2pEnabled();
        if (p2pEnabled) {
            P2pHostSupport.warmUp();
        }
        onlineModeEnabled = config.isOpenToLanOnlineModeEnabled();
        allowCommandsEnabled = config.isOpenToLanAllowCommandsEnabled();
        grantHostOperatorEnabled = config.isOpenToLanGrantHostOperator();
        fixedCodeEnabled = config.isOpenToLanFixedCodeEnabled();
        fixedCode = config.getOpenToLanFixedCode();
        gameRuleSnapshot = new LinkedHashMap<>(config.getOpenToLanGameRules());
    }

    public static void initializeGameRules(MinecraftClient client, GameRules rules) {
        if (defaultGameRuleSnapshot.isEmpty()) {
            defaultGameRuleSnapshot = new LinkedHashMap<>(FabricLanGameRules.createDefaultSnapshot(client));
        }
        gameRuleSnapshot = new LinkedHashMap<>(defaultGameRuleSnapshot);
        gameRuleSnapshot.putAll(SafraClientConfig.get().getOpenToLanGameRules());
    }

    public static boolean isP2pEnabled() {
        return p2pEnabled;
    }

    public static void setP2pEnabled(boolean enabled) {
        p2pEnabled = enabled;
        SafraClientConfig.get().setOpenToLanP2pEnabled(enabled);
        if (enabled) {
            P2pHostSupport.warmUp();
        }
    }

    public static boolean isOnlineModeEnabled() {
        return onlineModeEnabled;
    }

    public static void setOnlineModeEnabled(boolean enabled) {
        onlineModeEnabled = enabled;
        SafraClientConfig.get().setOpenToLanOnlineModeEnabled(enabled);
    }

    public static boolean isAllowCommandsEnabled() {
        return allowCommandsEnabled;
    }

    public static void setAllowCommandsEnabled(boolean enabled) {
        allowCommandsEnabled = enabled;
        SafraClientConfig.get().setOpenToLanAllowCommandsEnabled(enabled);
    }

    public static boolean isGrantHostOperatorEnabled() {
        return grantHostOperatorEnabled;
    }

    public static void setGrantHostOperatorEnabled(boolean enabled) {
        grantHostOperatorEnabled = enabled;
        SafraClientConfig.get().setOpenToLanGrantHostOperator(enabled);
    }

    public static boolean isFixedCodeEnabled() {
        return fixedCodeEnabled;
    }

    public static void setFixedCodeEnabled(boolean enabled) {
        fixedCodeEnabled = enabled;
        SafraClientConfig.get().setOpenToLanFixedCodeEnabled(enabled);
    }

    public static String getFixedCode() {
        if (fixedCode.trim().isEmpty()) {
            fixedCode = SafraClientConfig.get().ensureOpenToLanFixedCode();
        }
        return fixedCode;
    }

    public static String regenerateFixedCode() {
        fixedCode = org.developerkubilay.safra.p2p.P2pShareCode.createRendezvousCode(
            org.developerkubilay.safra.p2p.P2pShareCode.FIXED_RENDEZVOUS_CODE_LENGTH
        );
        SafraClientConfig.get().setOpenToLanFixedCode(fixedCode);
        return fixedCode;
    }

    public static Map<String, String> getGameRuleSnapshot() {
        return new LinkedHashMap<>(gameRuleSnapshot);
    }

    public static void setGameRuleSnapshot(Map<String, String> snapshot) {
        gameRuleSnapshot = new LinkedHashMap<>(snapshot);
        if (defaultGameRuleSnapshot.isEmpty()) {
            return;
        }
        Map<String, String> delta = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : snapshot.entrySet()) {
            if (!entry.getValue().equals(defaultGameRuleSnapshot.get(entry.getKey()))) {
                delta.put(entry.getKey(), entry.getValue());
            }
        }
        SafraClientConfig.get().setOpenToLanGameRules(delta);
    }

    public static void resetGameRules() {
        gameRuleSnapshot = defaultGameRuleSnapshot.isEmpty()
            ? java.util.Collections.<String, String>emptyMap()
            : new LinkedHashMap<>(defaultGameRuleSnapshot);
        SafraClientConfig.get().setOpenToLanGameRules(java.util.Collections.<String, String>emptyMap());
    }

    public static void resetServerSettings() {
        allowCommandsEnabled = false;
        grantHostOperatorEnabled = false;
        fixedCodeEnabled = true;
        resetGameRules();
        SafraClientConfig config = SafraClientConfig.get();
        config.setOpenToLanAllowCommandsEnabled(false);
        config.setOpenToLanGrantHostOperator(false);
        config.setOpenToLanFixedCodeEnabled(true);
    }
}
