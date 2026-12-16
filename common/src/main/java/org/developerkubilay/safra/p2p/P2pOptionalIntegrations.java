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
            int udpPort = resolveUdpPort(listener, portNumber);
            boolean nethernet = resolveNethernetEnabled(listener);
            return new GeyserListener(address, portNumber, udpPort, nethernet);
        } catch (ReflectiveOperationException | RuntimeException exception) {
            return null;
        }
    }

    private static int resolveUdpPort(Object listener, int defaultPort) {
        try {
            Object value = listener.getClass().getMethod("webrtcPort").invoke(listener);
            if (value instanceof Number webrtcPort) {
                int port = webrtcPort.intValue();
                if (port >= 1 && port <= 65535) {
                    return port;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return defaultPort;
    }

    private static boolean resolveNethernetEnabled(Object listener) {
        try {
            Object transport = listener.getClass().getMethod("transport").invoke(listener);
            if (transport == null) {
                return false;
            }
            String transportName = transport.toString();
            if (!"NETHERNET".equalsIgnoreCase(transportName) && !"BOTH".equalsIgnoreCase(transportName)) {
                return false;
            }
            try {
                Object signaling = listener.getClass().getMethod("signaling").invoke(listener);
                if (signaling != null) {
                    Object mode = signaling.getClass().getMethod("mode").invoke(signaling);
                    if (mode != null && "NXS".equalsIgnoreCase(mode.toString())) {
                        return false;
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return false;
        }
    }

    public record GeyserListener(String address, int port, int udpPort, boolean nethernet) {
    }
}
