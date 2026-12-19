package com.laikaxvi.atmosphere.mc.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.laikaxvi.atmosphere.mc.agent.AgentToolkit;
import com.laikaxvi.atmosphere.mc.player.AtmospherePlayerEntity;
import net.minecraft.server.MinecraftServer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Live reverse-RPC HTTPBridge daemon linking the Minecraft 1.21.1 JVM directly to a paired
 * Android / Windows Atmosphere World (`BridgeHttpServer` `/mc/sync`, `/mc/result`, `/mc/event`).
 *
 * Allows the agent running ON the Android node (both during chat turns and during its own
 * continuous autonomous moments!) to inspect its Minecraft surroundings, control its playermodel,
 * access the Minecraft Java 21 container, and broadcast autonomous chats in-game with <50ms latency.
 */
public final class MinecraftBridgeLink {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final AtmosphereConfig config;
    private final AgentToolkit toolkit;
    private final Supplier<MinecraftServer> serverSupplier;
    private final Supplier<AtmospherePlayerEntity> playerSupplier;
    private final Consumer<String> chatBroadcaster;

    private final String sessionId = "mc_" + UUID.randomUUID().toString().substring(0, 8);
    private final Object wakeLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean bridgeSupportedAndActive = new AtomicBoolean(false);
    private final AtomicLong lastSuccessfulSyncMs = new AtomicLong(0L);
    private final AtomicLong lastRemoteCommandAtMs = new AtomicLong(0L);
    private volatile Thread syncThread;

    public MinecraftBridgeLink(
            AtmosphereConfig config,
            AgentToolkit toolkit,
            Supplier<MinecraftServer> serverSupplier,
            Supplier<AtmospherePlayerEntity> playerSupplier,
            Consumer<String> chatBroadcaster
    ) {
        this.config = config;
        this.toolkit = toolkit;
        this.serverSupplier = serverSupplier;
        this.playerSupplier = playerSupplier;
        this.chatBroadcaster = chatBroadcaster;
    }

    public synchronized void start() {
        if (running.get()) return;
        running.set(true);
        syncThread = new Thread(this::syncLoop, "atmosphere-mc-bridge-sync");
        syncThread.setDaemon(true);
        syncThread.start();
    }

    public synchronized void stop() {
        running.set(false);
        bridgeSupportedAndActive.set(false);
        wakeSyncLoop();
        Thread t = syncThread;
        if (t != null) t.interrupt();
        syncThread = null;
    }

    /** Wakes or reconnects immediately right after `/atm pair <code>` succeeds. */
    public synchronized void notifyReconfigured() {
        bridgeSupportedAndActive.set(false);
        lastSuccessfulSyncMs.set(0L);
        if (!running.get()) {
            start();
        } else {
            wakeSyncLoop();
        }
    }

    private void wakeSyncLoop() {
        synchronized (wakeLock) {
            wakeLock.notifyAll();
        }
    }

    private void waitOnWakeLock(long delayMs) throws InterruptedException {
        if (delayMs <= 0L || !running.get()) return;
        synchronized (wakeLock) {
            wakeLock.wait(delayMs);
        }
    }

    /**
     * Ensures the paired World's `MinecraftWorldBridge` has a fresh `/mc/sync` heartbeat (and healed endpoint URL)
     * BEFORE `POST /chat` starts, preventing any post-APK-update or cold-pair race where the World's agent
     * calls `mc_observe` before `syncLoop` wakes up and erroneously receives a "not connected / run /atm pair" tool error.
     */
    public void ensureSyncedBeforeChat() {
        if (!config.isWorldModeActive()) return;
        wakeSyncLoop();
        long now = System.currentTimeMillis();
        if (bridgeSupportedAndActive.get() && (now - lastSuccessfulSyncMs.get()) < 10_000L) {
            return;
        }
        String base = config.worldEndpoint == null ? "" : config.worldEndpoint.trim().replaceAll("/+$", "");
        if (base.isEmpty()) return;

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                JsonObject syncBody = buildSyncPayload(0L);
                HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(base + "/mc/sync"))
                        .timeout(Duration.ofSeconds(4))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(syncBody.toString(), StandardCharsets.UTF_8));
                if (config.worldToken != null && !config.worldToken.isBlank()) {
                    rb.header("Authorization", "Bearer " + config.worldToken.trim());
                }
                HttpResponse<String> resp = HTTP.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int code = resp.statusCode();
                if (code >= 200 && code < 300) {
                    lastSuccessfulSyncMs.set(System.currentTimeMillis());
                    bridgeSupportedAndActive.set(true);
                    handleSyncResponseBody(base, resp.body());
                    wakeSyncLoop();
                    return;
                }
                if (attempt == 0 && (code == 404 || code == 408 || code == 502 || code == 503 || code == 504 || (code >= 520 && code <= 530))) {
                    String switched = PairingResolver.resolveWorkingEndpoint(config, base);
                    if (switched != null && !switched.isBlank()) {
                        base = switched.replaceAll("/+$", "");
                        continue;
                    }
                }
                return;
            } catch (Exception e) {
                if (attempt == 0) {
                    String switched = PairingResolver.resolveWorkingEndpoint(config, base);
                    if (switched != null && !switched.isBlank()) {
                        base = switched.replaceAll("/+$", "");
                        continue;
                    }
                }
                return;
            }
        }
    }

    public boolean isBridgeActive() {
        return running.get() && config.isWorldModeActive() && bridgeSupportedAndActive.get();
    }

    public long lastRemoteCommandAtMs() {
        return lastRemoteCommandAtMs.get();
    }

    /**
     * Pushes an urgent physical reflex (such as taking mob damage) to the paired Android World
     * so its AutonomousMindLoop wakes/reacts immediately.
     */
    public boolean sendUrgentEvent(String kind, String detail) {
        if (!config.isWorldModeActive()) return false;
        try {
            String base = config.worldEndpoint.replaceAll("/+$", "");
            JsonObject payload = new JsonObject();
            payload.addProperty("sessionId", sessionId);
            payload.addProperty("kind", kind);
            payload.addProperty("detail", detail);
            payload.addProperty("summary", captureQuickSummary());

            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(base + "/mc/event"))
                    .timeout(Duration.ofSeconds(6))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8));
            if (config.worldToken != null && !config.worldToken.isBlank()) {
                rb.header("Authorization", "Bearer " + config.worldToken.trim());
            }
            HttpResponse<String> resp = HTTP.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return resp.statusCode() >= 200 && resp.statusCode() < 300;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void syncLoop() {
        int consecutiveFailures = 0;
        while (running.get()) {
            try {
                if (!config.isWorldModeActive() || serverSupplier.get() == null) {
                    bridgeSupportedAndActive.set(false);
                    waitOnWakeLock(2000L);
                    continue;
                }

                String base = config.worldEndpoint.replaceAll("/+$", "");
                JsonObject syncBody = buildSyncPayload(10_000L);

                HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(base + "/mc/sync"))
                        .timeout(Duration.ofSeconds(20))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(syncBody.toString(), StandardCharsets.UTF_8));
                if (config.worldToken != null && !config.worldToken.isBlank()) {
                    rb.header("Authorization", "Bearer " + config.worldToken.trim());
                }

                HttpResponse<String> resp;
                try {
                    resp = HTTP.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                } catch (Exception netEx) {
                    if (tryRecoverRotatedTunnel(base)) {
                        consecutiveFailures = 0;
                        continue;
                    }
                    consecutiveFailures++;
                    waitOnWakeLock(Math.min(10_000L, 1500L * consecutiveFailures));
                    continue;
                }

                int code = resp.statusCode();
                if (code == 530 || code == 502 || code == 503 || code == 504 || (code >= 520 && code <= 529)) {
                    if (tryRecoverRotatedTunnel(base)) {
                        consecutiveFailures = 0;
                        continue;
                    }
                    consecutiveFailures++;
                    waitOnWakeLock(Math.min(10_000L, 1500L * consecutiveFailures));
                    continue;
                }
                if (code == 404) {
                    // Could be either a torn-down Cloudflare Quick Tunnel OR an older World without `/mc/sync`
                    if (tryRecoverRotatedTunnel(base)) {
                        consecutiveFailures = 0;
                        continue;
                    }
                    bridgeSupportedAndActive.set(false);
                    waitOnWakeLock(12_000L);
                    continue;
                }
                if (code < 200 || code >= 300) {
                    bridgeSupportedAndActive.set(false);
                    consecutiveFailures++;
                    waitOnWakeLock(Math.min(12_000L, 2000L * consecutiveFailures));
                    continue;
                }

                if (!bridgeSupportedAndActive.getAndSet(true)) {
                    AtmosphereLog.add("[mc-bridge] Connected live playermodel HTTPBridge to World '" + config.worldName + "' (" + base + ").");
                }
                lastSuccessfulSyncMs.set(System.currentTimeMillis());
                consecutiveFailures = 0;

                handleSyncResponseBody(base, resp.body());
            } catch (InterruptedException ie) {
                if (!running.get()) break;
            } catch (Throwable t) {
                AtmosphereLog.warn("[mc-bridge] Sync warning: " + t.getMessage());
                try {
                    waitOnWakeLock(3000L);
                } catch (InterruptedException ignored) {
                    if (!running.get()) break;
                }
            }
        }
    }

    private void handleSyncResponseBody(String base, String rawBody) {
        String raw = rawBody == null ? "" : rawBody.trim();
        if (!raw.startsWith("{")) return;
        JsonObject reply = JsonParser.parseString(raw).getAsJsonObject();

        // 0. Sync live mental/physical energy from the Android World down into PlayerActionController
        if (reply.has("energy") && !reply.get("energy").isJsonNull()) {
            try {
                double remoteEnergy = reply.get("energy").getAsDouble();
                AtmospherePlayerEntity botNow = playerSupplier.get();
                if (botNow != null && !botNow.isRemoved()) {
                    botNow.getController().setCurrentEnergy(remoteEnergy);
                }
            } catch (Exception ignored) {}
        }

        // 1. Broadcast any direct/autonomous chats queued by the Android World
        if (reply.has("chats") && reply.get("chats").isJsonArray()) {
            for (JsonElement el : reply.getAsJsonArray("chats")) {
                String chatMsg = el.getAsString().trim();
                if (!chatMsg.isEmpty()) {
                    lastRemoteCommandAtMs.set(System.currentTimeMillis());
                    chatBroadcaster.accept(chatMsg);
                }
            }
        }

        // 2. Execute any playermodel or JVM container commands queued by the Android World
        if (reply.has("commands") && reply.get("commands").isJsonArray()) {
            JsonArray cmds = reply.getAsJsonArray("commands");
            if (!cmds.isEmpty()) {
                lastRemoteCommandAtMs.set(System.currentTimeMillis());
                AtmospherePlayerEntity liveBot = playerSupplier.get();
                if (liveBot != null && !liveBot.isRemoved()) {
                    liveBot.getController().setThinkingAttention(true, null);
                }
                JsonArray results = new JsonArray();
                for (JsonElement el : cmds) {
                    if (!el.isJsonObject()) continue;
                    JsonObject cmdObj = el.getAsJsonObject();
                    String id = cmdObj.has("id") ? cmdObj.get("id").getAsString() : "";
                    String tool = cmdObj.has("tool") ? cmdObj.get("tool").getAsString() : "";
                    JsonObject args = cmdObj.has("args") && cmdObj.get("args").isJsonObject()
                            ? cmdObj.getAsJsonObject("args")
                            : new JsonObject();

                    AtmosphereLog.add("[bridge->mc] " + tool + "(" + args + ")");
                    AgentToolkit.ToolResult res = toolkit.executeTool(tool, args);

                    JsonObject resObj = new JsonObject();
                    resObj.addProperty("id", id);
                    resObj.addProperty("ok", res.ok());
                    resObj.addProperty("output", res.output());
                    results.add(resObj);
                }
                postResults(base, results);
            }
        }
    }

    private void postResults(String base, JsonArray results) {
        try {
            JsonObject body = new JsonObject();
            body.addProperty("sessionId", sessionId);
            body.add("results", results);
            body.addProperty("summary", captureQuickSummary());

            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(base + "/mc/result"))
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
            if (config.worldToken != null && !config.worldToken.isBlank()) {
                rb.header("Authorization", "Bearer " + config.worldToken.trim());
            }
            HTTP.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            AtmosphereLog.warn("[mc-bridge] Failed posting tool results: " + e.getMessage());
        }
    }

    private boolean tryRecoverRotatedTunnel(String failedBase) {
        String normFailed = failedBase == null ? "" : PairingResolver.normalizeEndpointUrl(failedBase);
        String recovered = PairingResolver.resolveWorkingEndpoint(config, normFailed);
        if (recovered != null && !recovered.isBlank() && !recovered.equals(normFailed)) {
            AtmosphereLog.add("[mc-bridge] Auto-switched World endpoint -> " + recovered);
            return true;
        }
        return false;
    }

    private JsonObject buildSyncPayload(long waitMs) {
        JsonObject obj = new JsonObject();
        obj.addProperty("sessionId", sessionId);
        MinecraftServer srv = serverSupplier.get();
        String wName = srv != null ? srv.getWorldData().getLevelName() : "Minecraft 1.21.1";
        obj.addProperty("worldName", wName);
        obj.addProperty("playerName", config.playerName == null ? "Atmosphere" : config.playerName);
        AtmospherePlayerEntity bot = playerSupplier.get();
        boolean spawned = bot != null && !bot.isRemoved();
        obj.addProperty("spawned", spawned);
        obj.addProperty("summary", captureQuickSummary());
        obj.addProperty("waitMs", waitMs);
        return obj;
    }

    public String captureQuickSummary() {
        MinecraftServer srv = serverSupplier.get();
        AtmospherePlayerEntity bot = playerSupplier.get();
        if (srv == null || bot == null || bot.isRemoved()) {
            return "Embodied player is not currently spawned in the world.";
        }
        try {
            if (srv.isSameThread()) {
                return bot.getController().observeSurroundings(12);
            }
            CompletableFuture<String> fut = new CompletableFuture<>();
            srv.execute(() -> {
                try {
                    fut.complete(bot.getController().observeSurroundings(12));
                } catch (Throwable t) {
                    fut.complete("Embodied player active at " + bot.blockPosition().toShortString());
                }
            });
            return fut.get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "Embodied player active.";
        }
    }
}
