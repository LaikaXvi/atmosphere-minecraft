package com.laikaxvi.atmosphere.mc.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Persistent configuration stored at `<gamedir>/config/atmosphere.json`.
 * Supports hybrid operation:
 *  - `"standalone"`: Direct OpenAI-compatible / Abliteration.ai / local GGUF / Ollama endpoint
 *  - `"world"`: Paired to a remote or local Atmosphere World (Android / Windows) over HTTP/SSE,
 *    with automatic fallback to standalone if configured.
 */
public final class AtmosphereConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public String backendMode = "standalone"; // "standalone" | "world"
    public String apiBaseUrl = "https://api.abliteration.ai/v1";
    public String apiKey = "";
    public String model = "";

    public String worldEndpoint = "";
    public String worldLanEndpoint = "";
    public String worldToken = "";
    public String worldName = "";
    public String worldConversationId = "minecraft_world";

    public String playerName = "Atmosphere";
    public boolean autoSpawnPlayer = true;
    public boolean autonomousEnabled = true;
    public boolean outreachEnabled = true;
    public boolean respondToAllChat = true;
    public boolean jvmContainerAccess = true;

    private transient Path configFile;

    public static AtmosphereConfig load(Path configFile) {
        AtmosphereConfig cfg = new AtmosphereConfig();
        cfg.configFile = configFile;
        // Pick up environment variables on first run if present
        String envKey = System.getenv("ABLITERATION_API_KEY");
        if (envKey == null || envKey.isBlank()) envKey = System.getenv("OPENAI_API_KEY");
        if (envKey != null && !envKey.isBlank()) cfg.apiKey = envKey.trim();

        String envUrl = System.getenv("ATMOSPHERE_API_URL");
        if (envUrl != null && !envUrl.isBlank()) cfg.apiBaseUrl = envUrl.trim();

        if (configFile != null && Files.isRegularFile(configFile)) {
            try {
                String raw = Files.readString(configFile, StandardCharsets.UTF_8);
                JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
                if (obj.has("backendMode")) cfg.backendMode = obj.get("backendMode").getAsString();
                if (obj.has("apiBaseUrl")) cfg.apiBaseUrl = obj.get("apiBaseUrl").getAsString();
                if (obj.has("apiKey")) cfg.apiKey = obj.get("apiKey").getAsString();
                if (obj.has("model")) cfg.model = obj.get("model").getAsString();
                if (obj.has("worldEndpoint")) cfg.worldEndpoint = obj.get("worldEndpoint").getAsString();
                if (obj.has("worldLanEndpoint")) cfg.worldLanEndpoint = obj.get("worldLanEndpoint").getAsString();
                if (obj.has("worldToken")) cfg.worldToken = obj.get("worldToken").getAsString();
                if (obj.has("worldName")) cfg.worldName = obj.get("worldName").getAsString();
                if (obj.has("worldConversationId")) cfg.worldConversationId = obj.get("worldConversationId").getAsString();
                if (obj.has("playerName")) cfg.playerName = obj.get("playerName").getAsString();
                if (obj.has("autoSpawnPlayer")) cfg.autoSpawnPlayer = obj.get("autoSpawnPlayer").getAsBoolean();
                if (obj.has("autonomousEnabled")) cfg.autonomousEnabled = obj.get("autonomousEnabled").getAsBoolean();
                if (obj.has("outreachEnabled")) cfg.outreachEnabled = obj.get("outreachEnabled").getAsBoolean();
                if (obj.has("respondToAllChat")) cfg.respondToAllChat = obj.get("respondToAllChat").getAsBoolean();
                if (obj.has("jvmContainerAccess")) cfg.jvmContainerAccess = obj.get("jvmContainerAccess").getAsBoolean();
            } catch (Exception e) {
                AtmosphereLog.warn("Failed reading atmosphere.json, using defaults: " + e.getMessage());
            }
        } else if (configFile != null) {
            cfg.save();
        }
        return cfg;
    }

    public synchronized void save() {
        if (configFile == null) return;
        try {
            if (configFile.getParent() != null) {
                Files.createDirectories(configFile.getParent());
            }
            JsonObject obj = new JsonObject();
            obj.addProperty("backendMode", backendMode);
            obj.addProperty("apiBaseUrl", apiBaseUrl);
            obj.addProperty("apiKey", apiKey);
            obj.addProperty("model", model);
            obj.addProperty("worldEndpoint", worldEndpoint);
            obj.addProperty("worldLanEndpoint", worldLanEndpoint);
            obj.addProperty("worldToken", worldToken);
            obj.addProperty("worldName", worldName);
            obj.addProperty("worldConversationId", worldConversationId);
            obj.addProperty("playerName", playerName);
            obj.addProperty("autoSpawnPlayer", autoSpawnPlayer);
            obj.addProperty("autonomousEnabled", autonomousEnabled);
            obj.addProperty("outreachEnabled", outreachEnabled);
            obj.addProperty("respondToAllChat", respondToAllChat);
            obj.addProperty("jvmContainerAccess", jvmContainerAccess);
            Files.writeString(configFile, GSON.toJson(obj) + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            AtmosphereLog.warn("Failed saving atmosphere.json: " + e.getMessage());
        }
    }

    public boolean isWorldModeActive() {
        return "world".equalsIgnoreCase(backendMode) && worldEndpoint != null && !worldEndpoint.isBlank();
    }

    public boolean isStandaloneConfigured() {
        if (apiBaseUrl == null || apiBaseUrl.isBlank()) return false;
        boolean isLocal = apiBaseUrl.contains("127.0.0.1") || apiBaseUrl.contains("localhost");
        return isLocal || (apiKey != null && !apiKey.isBlank());
    }

    public boolean hasAnyBackendReady() {
        return isWorldModeActive() || isStandaloneConfigured();
    }
}
