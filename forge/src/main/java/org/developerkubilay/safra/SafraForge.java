package org.developerkubilay.safra;

import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.Enumeration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

@Mod(SafraForge.MOD_ID)
public final class SafraForge {
    public static final String MOD_ID = "safra";
    private static final AtomicBoolean PRELOADED = new AtomicBoolean();

    public SafraForge() {
        preloadModClassesIfNeeded();
    }

    public SafraForge(FMLJavaModLoadingContext context) {
        this();
    }

    /**
     * Forge securemodules 2.2.19-2.2.21 opens mod JARs with JDK ZipFileSystem without marking its
     * FileChannel uninterruptible, so any lazy classload on an interrupted thread permanently closes
     * the JAR channel. Preloading non-mixin classes during startup avoids hitting that bug later.
     */
    public static void preloadModClassesIfNeeded() {
        if (!PRELOADED.compareAndSet(false, true)) {
            return;
        }
        ClassLoader loader = SafraForge.class.getClassLoader();
        try {
            Class.forName("cpw.mods.util.ZipUtils", false, loader);
            return;
        } catch (Throwable ignored) {
        }

        Path jarPath = resolveOwnJarPath(loader);
        if (jarPath == null || !Files.isRegularFile(jarPath)) {
            return;
        }

        boolean isClient;
        try {
            Class.forName("net.minecraft.client.Minecraft", false, loader);
            isClient = true;
        } catch (Throwable ignored) {
            isClient = false;
        }

        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (!name.endsWith(".class")
                    || name.equals("module-info.class")
                    || name.startsWith("META-INF/")
                    || name.startsWith("org/developerkubilay/safra/mixin/")
                    || name.startsWith("org/developerkubilay/safra/voicechat/")
                    || name.startsWith("tech/kwik/cli/")
                    || (!isClient && name.startsWith("org/developerkubilay/safra/client/"))) {
                    continue;
                }
                String className = name.substring(0, name.length() - 6).replace('/', '.');
                try {
                    Class.forName(className, false, loader);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Path resolveOwnJarPath(ClassLoader loader) {
        try {
            CodeSource codeSource = SafraForge.class.getProtectionDomain().getCodeSource();
            URL location = codeSource == null ? null : codeSource.getLocation();
            if (location != null) {
                String external = location.toExternalForm();
                if (external.startsWith("jar:")) {
                    int separator = external.indexOf("!/");
                    String inner = separator >= 0 ? external.substring(4, separator) : external.substring(4);
                    URI uri = URI.create(inner);
                    if ("file".equalsIgnoreCase(uri.getScheme())) {
                        return Path.of(uri);
                    }
                } else {
                    URI uri = location.toURI();
                    if ("file".equalsIgnoreCase(uri.getScheme())) {
                        return Path.of(uri);
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            Class<?> modListClass = Class.forName("net.minecraftforge.fml.ModList", false, loader);
            Object modList = modListClass.getMethod("get").invoke(null);
            Method getModFileById = modListClass.getMethod("getModFileById", String.class);
            Object modFileInfo = getModFileById.invoke(modList, MOD_ID);
            if (modFileInfo != null) {
                Object modFile = modFileInfo.getClass().getMethod("getFile").invoke(modFileInfo);
                if (modFile != null) {
                    Object filePath = modFile.getClass().getMethod("getFilePath").invoke(modFile);
                    if (filePath instanceof Path path) {
                        return path;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
