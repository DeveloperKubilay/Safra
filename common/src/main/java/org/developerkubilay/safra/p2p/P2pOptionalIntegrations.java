package org.developerkubilay.safra.p2p;

import java.lang.reflect.Method;

public final class P2pOptionalIntegrations {
    private static final String VOICECHAT_API_CLASS = "de.maxhenkel.voicechat.api.ClientVoicechatSocket";
    private static final String GEYSER_API_CLASS = "org.geysermc.geyser.api.GeyserApi";

    private static volatile Boolean voiceChatAvailable;
    private static volatile Boolean geyserAvailable;

    private P2pOptionalIntegrations() {
    }

    public static boolean isVoiceChatAvailable() {
        Boolean cached = voiceChatAvailable;
        if (cached == null) {
            cached = isClassPresent(VOICECHAT_API_CLASS);
            voiceChatAvailable = cached;
        }
        return cached;
    }

    public static boolean isGeyserAvailable() {
        Boolean cached = geyserAvailable;
        if (cached == null) {
            cached = isClassPresent(GEYSER_API_CLASS);
            geyserAvailable = cached;
        }
        return cached;
    }

    private static boolean isClassPresent(String className) {
        try {
            Class.forName(className, false, P2pOptionalIntegrations.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException exception) {
            return false;
        }
    }

    public static GeyserListener geyserListener() {
        if (!isGeyserAvailable()) {
            return null;
        }

        try {
            Class<?> apiClass = Class.forName(GEYSER_API_CLASS);
            Object api = apiClass.getMethod("api").invoke(null);
            if (api == null) {
                return null;
            }
            Method listenerMethod = apiClass.getMethod("bedrockListener");
            Object listener = listenerMethod.invoke(api);
            if (listener == null) {
                return null;
            }
            Class<?> listenerType = listenerMethod.getReturnType();
            Object addressValue = listenerType.getMethod("address").invoke(listener);
            Object portValue = listenerType.getMethod("port").invoke(listener);
            if (!(addressValue instanceof String address) || !(portValue instanceof Number port)) {
                return null;
            }
            int portNumber = port.intValue();
            if (address.isBlank() || portNumber < 1 || portNumber > 65535) {
                return null;
            }
            return new GeyserListener(address, portNumber, resolveWebrtcPort(listener, portNumber));
        } catch (ReflectiveOperationException | RuntimeException exception) {
            return null;
        }
    }

    private static int resolveWebrtcPort(Object listener, int fallbackPort) {
        for (Class<?> iface : listener.getClass().getInterfaces()) {
            try {
                Object value = iface.getMethod("webrtcPort").invoke(listener);
                if (value instanceof Number port) {
                    int number = port.intValue();
                    return number >= 1 && number <= 65535 ? number : fallbackPort;
                }
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return fallbackPort;
    }

    public record GeyserListener(String address, int port, int webrtcPort) {
    }
}
