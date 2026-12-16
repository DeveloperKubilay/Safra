package org.developerkubilay.safra.p2p;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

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
            boolean nethernet = resolveNethernetEnabled(listener);
            int tcpPort = nethernet ? resolveSignalingPort(listener, portNumber) : portNumber;
            int udpPort = resolveUdpPort(listener, portNumber);
            return new GeyserListener(address, tcpPort, udpPort, nethernet);
        } catch (ReflectiveOperationException | RuntimeException exception) {
            return null;
        }
    }

    private static int resolveUdpPort(Object listener, int defaultPort) {
        Object value = invokePublicNoArg(listener, "webrtcPort");
        if (value instanceof Number webrtcPort) {
            int port = webrtcPort.intValue();
            if (port >= 1 && port <= 65535) {
                return port;
            }
        }
        return defaultPort;
    }

    private static int resolveSignalingPort(Object listener, int defaultPort) {
        Object signaling = invokePublicNoArg(listener, "signaling");
        if (signaling != null) {
            Object value = invokePublicNoArg(signaling, "port");
            if (value instanceof Number signalingPort) {
                int port = signalingPort.intValue();
                if (port >= 1 && port <= 65535) {
                    return port;
                }
            }
        }
        return defaultPort;
    }

    private static boolean resolveNethernetEnabled(Object listener) {
        Object transport = invokePublicNoArg(listener, "transport");
        if (transport == null) {
            return false;
        }
        String transportName = transport.toString();
        if (!"NETHERNET".equalsIgnoreCase(transportName) && !"BOTH".equalsIgnoreCase(transportName)) {
            return false;
        }
        Object signaling = invokePublicNoArg(listener, "signaling");
        if (signaling != null) {
            Object mode = invokePublicNoArg(signaling, "mode");
            if (mode != null && "NXS".equalsIgnoreCase(mode.toString())) {
                return false;
            }
        }
        return true;
    }

    private static Object invokePublicNoArg(Object target, String methodName) {
        if (target == null) {
            return null;
        }
        Method method = findPublicNoArgMethod(target.getClass(), methodName);
        if (method == null) {
            return null;
        }
        try {
            return method.invoke(target);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    private static Method findPublicNoArgMethod(Class<?> type, String methodName) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (isAccessiblePublicType(current)) {
                try {
                    return current.getMethod(methodName);
                } catch (NoSuchMethodException ignored) {
                }
            }
            Method interfaceMethod = findPublicInterfaceNoArgMethod(current.getInterfaces(), methodName);
            if (interfaceMethod != null) {
                return interfaceMethod;
            }
        }
        return null;
    }

    private static Method findPublicInterfaceNoArgMethod(Class<?>[] interfaces, String methodName) {
        for (Class<?> iface : interfaces) {
            if (isAccessiblePublicType(iface)) {
                try {
                    return iface.getMethod(methodName);
                } catch (NoSuchMethodException ignored) {
                }
            }
            Method superMethod = findPublicInterfaceNoArgMethod(iface.getInterfaces(), methodName);
            if (superMethod != null) {
                return superMethod;
            }
        }
        return null;
    }

    private static boolean isAccessiblePublicType(Class<?> type) {
        for (Class<?> current = type; current != null; current = current.getEnclosingClass()) {
            if (!Modifier.isPublic(current.getModifiers())) {
                return false;
            }
        }
        return true;
    }

    public record GeyserListener(String address, int port, int udpPort, boolean nethernet) {
    }
}
