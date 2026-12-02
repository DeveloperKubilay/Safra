package org.developerkubilay.safra.client.config;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.developerkubilay.safra.p2p.P2pConstants;
import org.developerkubilay.safra.p2p.RemoteRendezvousConfigParser;
import org.developerkubilay.safra.p2p.SafraBuildInfo;
import org.apache.logging.log4j.Logger;
import org.developerkubilay.safra.util.SafraLogger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class RemoteRendezvousConfigUpdater {
    private static final Logger LOGGER = SafraLogger.get(RemoteRendezvousConfigUpdater.class);
    private static final String DEFAULT_DISCORD_URL = "https://discord.gg/NHjBvRxDXP";
    private static final OkHttpClient HTTP_CLIENT = new OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build();
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static volatile String latestModVersion = "";
    private static volatile List<String> latestModVersions = java.util.Collections.emptyList();
    private static volatile String discordUrl = DEFAULT_DISCORD_URL;
    private static volatile String youtubeUrl = "";

    private RemoteRendezvousConfigUpdater() {
    }

    public static void initialize(BaseSafraClientConfig config) {
        if (config == null) {
            return;
        }

        if (!P2pConstants.hasExplicitRendezvousUrlOverride()
            && !P2pConstants.DEFAULT_RENDEZVOUS_URL.equals(config.getRendezvousUrl())) {
            config.setRendezvousUrl(P2pConstants.DEFAULT_RENDEZVOUS_URL);
        }
        P2pConstants.setRuntimeRendezvousUrl(config.getRendezvousUrl());
        P2pConstants.setRuntimeNeverUseRelayServer(config.isNeverUseRelayServer());
        P2pConstants.setRuntimeSiteApiVersion(config.getSiteApiVersion());
        P2pConstants.applyDefaultRendezvousUrlIfAbsent();
        if (!STARTED.compareAndSet(false, true)) {
            return;
        }

        fetchRemoteConfig(config, 0);
    }

    private static void fetchRemoteConfig(final BaseSafraClientConfig config, final int index) {
        if (index >= P2pConstants.REMOTE_CONFIG_URLS.size()) {
            return;
        }

        final String url = P2pConstants.REMOTE_CONFIG_URLS.get(index);
        Request request;
        try {
            request = new Request.Builder()
                .url(url)
                .header("User-Agent", SafraBuildInfo.userAgent())
                .get()
                .build();
        } catch (RuntimeException exception) {
            fetchRemoteConfig(config, index + 1);
            return;
        }

        HTTP_CLIENT.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException exception) {
                LOGGER.debug("Safra remote rendezvous config refresh failed for {}: {}", url, exception.toString());
                fetchRemoteConfig(config, index + 1);
            }

            @Override
            public void onResponse(Call call, Response response) throws IOException {
                try {
                    if (response.isSuccessful() && response.body() != null) {
                        if (applyRemoteConfig(config, response.body().string())) {
                            return;
                        }
                    }
                    fetchRemoteConfig(config, index + 1);
                } finally {
                    response.close();
                }
            }
        });
    }

    private static boolean applyRemoteConfig(BaseSafraClientConfig config, String body) {
        try {
            if (body == null || body.trim().isEmpty()) {
                return false;
            }

            JsonObject json = new JsonParser().parse(body).getAsJsonObject();
            JsonElement discordElement = json.get("discord");
            if (discordElement != null && discordElement.isJsonPrimitive() && isValidDiscordUrl(discordElement.getAsString())) {
                discordUrl = discordElement.getAsString().trim();
            }
            JsonElement youtubeElement = json.get("youtube");
            if (youtubeElement != null && youtubeElement.isJsonPrimitive()) {
                String value = youtubeElement.getAsString().trim();
                youtubeUrl = isValidYoutubeUrl(value) ? value : "";
            } else {
                youtubeUrl = "";
            }
            List<String> latestVersions = parseLatestModVersions(json);
            latestModVersions = latestVersions;
            if (latestVersions.isEmpty()) {
                latestModVersion = "";
            } else {
                latestModVersion = latestVersions.get(latestVersions.size() - 1);
            }
            String remoteUrl = RemoteRendezvousConfigParser.parseRemoteUrl(json, config.getSiteApiVersion(), "client");
            if (!P2pConstants.isValidRendezvousUrl(remoteUrl)) {
                config.setRendezvousUrl("");
                P2pConstants.applyDefaultRendezvousUrlIfAbsent();
                return false;
            }

            config.setRendezvousUrl(remoteUrl);
            P2pConstants.setRuntimeRendezvousUrl(remoteUrl);
            return true;
        } catch (RuntimeException exception) {
            LOGGER.debug("Safra remote rendezvous config could not be applied: {}", exception.toString());
            return false;
        }
    }

    public static String latestModVersion() {
        return latestModVersion;
    }

    public static String discordUrl() {
        return discordUrl;
    }

    public static String youtubeUrl() {
        return youtubeUrl;
    }

    private static boolean isValidDiscordUrl(String value) {
        try {
            java.net.URI uri = java.net.URI.create(value == null ? "" : value.trim());
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean isValidYoutubeUrl(String value) {
        try {
            java.net.URI uri = java.net.URI.create(value == null ? "" : value.trim());
            String host = uri.getHost();
            return "https".equalsIgnoreCase(uri.getScheme())
                && host != null
                && ("youtube.com".equalsIgnoreCase(host)
                    || host.toLowerCase(Locale.ROOT).endsWith(".youtube.com")
                    || "youtu.be".equalsIgnoreCase(host));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    public static boolean hasNewerModVersion() {
        List<String> latest = latestModVersions;
        if (latest == null || latest.isEmpty()) {
            return false;
        }

        String current = SafraBuildInfo.modVersion();
        if (current == null || current.trim().isEmpty() || "unknown".equalsIgnoreCase(current)) {
            return false;
        }

        String normalizedCurrent = current.trim();
        for (String version : latest) {
            if (normalizedCurrent.equals(version)) {
                return false;
            }
        }
        return true;
    }

    private static List<String> parseLatestModVersions(JsonObject json) {
        if (json == null) {
            return java.util.Collections.emptyList();
        }

        JsonElement latestElement = json.get("latest");
        if (latestElement == null || latestElement.isJsonNull() || !latestElement.isJsonObject()) {
            return java.util.Collections.emptyList();
        }

        String minecraftVersion = SafraBuildInfo.minecraftVersion();
        if (minecraftVersion == null || minecraftVersion.trim().isEmpty() || "unknown".equalsIgnoreCase(minecraftVersion)) {
            return java.util.Collections.emptyList();
        }

        JsonElement versionElement = latestElement.getAsJsonObject().get(minecraftVersion.trim());
        if (versionElement == null || versionElement.isJsonNull()) {
            return java.util.Collections.emptyList();
        }

        LinkedHashSet<String> versions = new LinkedHashSet<>();
        if (versionElement.isJsonPrimitive()) {
            addVersion(versions, versionElement);
        } else if (versionElement.isJsonArray()) {
            for (JsonElement element : versionElement.getAsJsonArray()) {
                addVersion(versions, element);
            }
        }

        return versions.isEmpty() ? java.util.Collections.<String>emptyList() : new ArrayList<>(versions);
    }

    private static void addVersion(LinkedHashSet<String> versions, JsonElement versionElement) {
        if (versionElement == null || versionElement.isJsonNull() || !versionElement.isJsonPrimitive()) {
            return;
        }

        String remoteVersion = versionElement.getAsString();
        if (remoteVersion == null) {
            return;
        }

        String normalized = remoteVersion.trim();
        if (!normalized.trim().isEmpty()) {
            versions.add(normalized);
        }
    }
}
