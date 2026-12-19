package com.laikaxvi.atmosphere.mc.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.laikaxvi.atmosphere.mc.core.AgentMemoryStore;
import com.laikaxvi.atmosphere.mc.core.AtmosphereConfig;
import com.laikaxvi.atmosphere.mc.core.AtmosphereLog;
import com.laikaxvi.atmosphere.mc.core.PairingResolver;
import com.laikaxvi.atmosphere.mc.core.ThoughtChainHelper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Uncapped continuous agent execution engine supporting BOTH:
 *  1. Standalone OpenAI-compatible / Abliteration.ai / local GGUF `/chat/completions` streaming
 *     with native function-calling + XML `<tool_call>` fallback and automatic `finish_reason == "length"`
 *     multi-turn follow-up continuation.
 *  2. Paired Atmosphere World (`/chat` HTTP/SSE bridge) with local Minecraft & JVM tool execution!
 */
public final class AtmosphereAgentEngine {

    public record TurnOutcome(String reply, int toolsExecuted, boolean hadError) {}

    private record CompletionTurn(
            int statusCode,
            String errorText,
            String content,
            List<AgentToolkit.ToolCall> toolCalls,
            String finishReason
    ) {}

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private final AtmosphereConfig config;
    private final AgentToolkit toolkit;
    private final ArrayDeque<JsonObject> conversationHistory = new ArrayDeque<>();
    private volatile boolean useCompatXmlTools = false;
    private volatile BooleanSupplier liveBridgeActiveSupplier = () -> false;
    private volatile Runnable ensureBridgeReadyHook = () -> {};

    public AtmosphereAgentEngine(AtmosphereConfig config, AgentToolkit toolkit) {
        this.config = config;
        this.toolkit = toolkit;
    }

    public void setLiveBridgeActiveSupplier(BooleanSupplier supplier) {
        this.liveBridgeActiveSupplier = supplier != null ? supplier : () -> false;
    }

    public void setEnsureBridgeReadyHook(Runnable hook) {
        this.ensureBridgeReadyHook = hook != null ? hook : () -> {};
    }

    public synchronized void clearHistory() {
        conversationHistory.clear();
    }

    public List<String> discoverModels() {
        List<String> out = new ArrayList<>();
        try {
            String url = config.isWorldModeActive()
                    ? config.worldEndpoint.replaceAll("/+$", "") + "/models"
                    : config.apiBaseUrl.replaceAll("/+$", "") + "/models";
            String bearer = config.isWorldModeActive() ? config.worldToken : config.apiKey;
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(12))
                    .header("Accept", "application/json")
                    .GET();
            if (bearer != null && !bearer.isBlank()) {
                rb.header("Authorization", "Bearer " + bearer.trim());
            }
            HttpResponse<String> resp = HTTP.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
                JsonArray arr = obj.has("data") && obj.get("data").isJsonArray()
                        ? obj.getAsJsonArray("data")
                        : (obj.has("models") && obj.get("models").isJsonArray() ? obj.getAsJsonArray("models") : null);
                if (arr != null) {
                    for (JsonElement el : arr) {
                        if (el.isJsonObject() && el.getAsJsonObject().has("id")) {
                            out.add(el.getAsJsonObject().get("id").getAsString());
                        }
                    }
                }
            }
        } catch (Exception e) {
            AtmosphereLog.warn("Model discovery warning: " + e.getMessage());
        }
        return out;
    }

    private String ensureModelSelected() {
        if (config.model != null && !config.model.isBlank()) {
            return config.model.trim();
        }
        List<String> discovered = discoverModels();
        if (!discovered.isEmpty()) {
            config.model = discovered.get(0);
            config.save();
            return config.model;
        }
        return "gpt-4o-mini";
    }

    /**
     * Runs an uncapped tool-chaining turn (`maxSteps <= 0` = unbounded until natural completion,
     * cancellation, or repeated identical tool failure), automatically continuing across follow-up
     * messages whenever `finish_reason == "length"`.
     */
    public TurnOutcome runTurn(
            String userOrAutonomousPrompt,
            boolean persistInChatHistory,
            BooleanSupplier isCancelled,
            Consumer<String> onFollowupMessage
    ) {
        if (config.isWorldModeActive() && !config.isStandaloneConfigured()) {
            return runPairedWorldTurn(userOrAutonomousPrompt, isCancelled, onFollowupMessage);
        }
        if (!config.isStandaloneConfigured() && !config.isWorldModeActive()) {
            return new TurnOutcome(
                    "Backend not configured yet — run `/atm apikey <key>` (Abliteration/OpenAI) or `/atm pair <6-char-code>` (Atmosphere World).",
                    0, true);
        }

        // If paired to an Atmosphere World AND standalone API is unset, use World bridge;
        // if World mode is active, try World bridge with local Minecraft XML tool execution loop!
        if (config.isWorldModeActive()) {
            return runPairedWorldTurn(userOrAutonomousPrompt, isCancelled, onFollowupMessage);
        }

        String modelId = ensureModelSelected();
        List<JsonObject> workingMsgs = new ArrayList<>();
        synchronized (this) {
            workingMsgs.addAll(conversationHistory);
        }
        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", userOrAutonomousPrompt);
        workingMsgs.add(userMsg);

        JsonArray toolsDef = toolkit.toolDefinitions();
        Map<String, Integer> failedCounts = new HashMap<>();
        Set<String> seenIdenticalReads = new HashSet<>();
        int totalToolsExecuted = 0;
        int autoLengthContinuations = 0;
        String finalReply = "";

        while (!isCancelled.getAsBoolean()) {
            CompletionTurn turn = callOpenAiEndpoint(modelId, workingMsgs, toolsDef, useCompatXmlTools, isCancelled);
            if (!useCompatXmlTools && (turn.statusCode == 400 || turn.statusCode == 422)
                    && (turn.errorText.toLowerCase().contains("tool") || turn.errorText.toLowerCase().contains("function"))) {
                AtmosphereLog.add("[agent] Endpoint rejected native tools; switching to XML <tool_call> compat mode.");
                useCompatXmlTools = true;
                turn = callOpenAiEndpoint(modelId, workingMsgs, toolsDef, true, isCancelled);
            }
            if (turn.statusCode < 200 || turn.statusCode >= 300) {
                String err = "Model HTTP " + turn.statusCode + ": " + turn.errorText;
                AtmosphereLog.warn(err);
                return new TurnOutcome(err, totalToolsExecuted, true);
            }

            List<AgentToolkit.ToolCall> calls = new ArrayList<>(turn.toolCalls);
            if (calls.isEmpty()) {
                calls.addAll(toolkit.parseFallbackToolCalls(turn.content));
            }

            if (calls.isEmpty()) {
                String cleaned = AgentMemoryStore.normalizeLegibleFormatting(AgentToolkit.stripToolMarkup(turn.content));
                if ("length".equalsIgnoreCase(turn.finishReason) && !cleaned.isBlank() && autoLengthContinuations < 8) {
                    autoLengthContinuations++;
                    if (onFollowupMessage != null) onFollowupMessage.accept(cleaned);
                    JsonObject prevAsst = new JsonObject();
                    prevAsst.addProperty("role", "assistant");
                    prevAsst.addProperty("content", cleaned);
                    workingMsgs.add(prevAsst);

                    JsonObject cont = new JsonObject();
                    cont.addProperty("role", "user");
                    cont.addProperty("content", "[System: Your previous message reached the single-turn length limit and was delivered to chat. Continue immediately in this follow-up turn — finish writing or call any needed tools without repeating what was already sent.]");
                    workingMsgs.add(cont);
                    continue;
                }
                finalReply = cleaned;
                break;
            }

            // Record assistant tool_calls turn
            if (!turn.toolCalls.isEmpty() && !useCompatXmlTools) {
                JsonObject asst = new JsonObject();
                asst.addProperty("role", "assistant");
                asst.addProperty("content", turn.content == null ? "" : turn.content);
                JsonArray tcArr = new JsonArray();
                for (AgentToolkit.ToolCall tc : calls) {
                    JsonObject tcObj = new JsonObject();
                    tcObj.addProperty("id", tc.id());
                    tcObj.addProperty("type", "function");
                    JsonObject fn = new JsonObject();
                    fn.addProperty("name", tc.name());
                    fn.addProperty("arguments", tc.args().toString());
                    tcObj.add("function", fn);
                    tcArr.add(tcObj);
                }
                asst.add("tool_calls", tcArr);
                workingMsgs.add(asst);
            } else {
                JsonObject asst = new JsonObject();
                asst.addProperty("role", "assistant");
                asst.addProperty("content", turn.content);
                workingMsgs.add(asst);
            }

            int ranThisStep = 0;
            for (AgentToolkit.ToolCall tc : calls) {
                if (isCancelled.getAsBoolean()) break;
                String sig = tc.name() + ":" + tc.args();
                if (failedCounts.getOrDefault(sig, 0) >= 3) {
                    continue;
                }
                boolean isPureRead = Set.of("read_file", "list_dir", "jvm_inspect_class").contains(tc.name());
                if (isPureRead && !seenIdenticalReads.add(sig)) {
                    continue;
                }

                AtmosphereLog.add("[tool] " + tc.name() + "(" + tc.args() + ")");
                AgentToolkit.ToolResult res = toolkit.executeTool(tc.name(), tc.args());
                totalToolsExecuted++;
                ranThisStep++;
                if (!res.ok()) {
                    failedCounts.merge(sig, 1, Integer::sum);
                } else {
                    failedCounts.remove(sig);
                    if ("write_file".equals(tc.name())) seenIdenticalReads.clear();
                }

                if (!turn.toolCalls.isEmpty() && !useCompatXmlTools) {
                    JsonObject toolMsg = new JsonObject();
                    toolMsg.addProperty("role", "tool");
                    toolMsg.addProperty("tool_call_id", tc.id());
                    toolMsg.addProperty("content", res.output());
                    workingMsgs.add(toolMsg);
                } else {
                    JsonObject toolMsg = new JsonObject();
                    toolMsg.addProperty("role", "user");
                    toolMsg.addProperty("content", "[Tool result for " + tc.name() + " | ok=" + res.ok() + "]:\n" + res.output());
                    workingMsgs.add(toolMsg);
                }
            }

            if (ranThisStep == 0) {
                // Prevent spin if every proposed call was an already-failed duplicate
                break;
            }
        }

        if (persistInChatHistory && !finalReply.isBlank()) {
            finalReply = ThoughtChainHelper.compactSpiralParagraphs(finalReply);
            synchronized (this) {
                conversationHistory.addLast(userMsg);
                JsonObject asstMsg = new JsonObject();
                asstMsg.addProperty("role", "assistant");
                asstMsg.addProperty("content", finalReply);
                conversationHistory.addLast(asstMsg);
                while (conversationHistory.size() > 24) {
                    conversationHistory.removeFirst();
                }
            }
        }
        return new TurnOutcome(finalReply, totalToolsExecuted, false);
    }

    /**
     * Paired Atmosphere World loop: delegates inference & cross-device memory continuity to the paired
     * Android/Windows World (`/chat`), while executing all local Minecraft embodied-player & JVM container
     * `<tool_call>` actions right inside the game JVM in an uncapped loop!
     */
    private TurnOutcome runPairedWorldTurn(
            String initialPrompt,
            BooleanSupplier isCancelled,
            Consumer<String> onFollowupMessage
    ) {
        try {
            ensureBridgeReadyHook.run();
        } catch (Exception ignored) {}
        boolean liveRpcBridge = liveBridgeActiveSupplier.getAsBoolean();
        String promptToSend = liveRpcBridge
                ? "[Minecraft 1.21.1 Live Session]\n" + initialPrompt
                : (toolkit.buildFullSystemPrompt(true) + "\n\n[Minecraft Event / Message]\n" + initialPrompt);
        int totalTools = 0;
        String finalReply = "";
        Map<String, Integer> failedCounts = new HashMap<>();
        int failoverAttempts = 0;

        while (!isCancelled.getAsBoolean()) {
            String baseEndpoint = config.worldEndpoint == null ? "" : config.worldEndpoint.trim().replaceAll("/+$", "");
            try {
                String url = baseEndpoint + "/chat";
                JsonObject payload = new JsonObject();
                JsonArray messagesArr = new JsonArray();
                JsonObject userMsgObj = new JsonObject();
                userMsgObj.addProperty("role", "user");
                userMsgObj.addProperty("content", promptToSend);
                messagesArr.add(userMsgObj);
                payload.add("messages", messagesArr);
                payload.addProperty("prompt", promptToSend);
                payload.addProperty("conversationId", config.worldConversationId);
                if (config.model != null && !config.model.isBlank()) {
                    payload.addProperty("model", config.model);
                }
                HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofMinutes(3))
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream, application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8));
                if (config.worldToken != null && !config.worldToken.isBlank()) {
                    rb.header("Authorization", "Bearer " + config.worldToken.trim());
                }

                HttpResponse<Stream<String>> resp;
                try {
                    resp = HTTP.send(rb.build(), HttpResponse.BodyHandlers.ofLines());
                } catch (Exception netEx) {
                    if (failoverAttempts < 2) {
                        failoverAttempts++;
                        String switched = PairingResolver.resolveWorkingEndpoint(config, baseEndpoint);
                        if (switched != null && !switched.isBlank()) {
                            AtmosphereLog.add("[world] Auto-healed paired World endpoint -> " + switched);
                            continue;
                        }
                    }
                    throw netEx;
                }

                int code = resp.statusCode();
                if ((code == 404 || code == 408 || code == 502 || code == 503 || code == 504 || (code >= 520 && code <= 530))
                        && failoverAttempts < 2) {
                    try (Stream<String> ignored = resp.body()) {
                        // close response body stream before failover retry
                    } catch (Exception ignored) {}
                    failoverAttempts++;
                    String switched = PairingResolver.resolveWorkingEndpoint(config, baseEndpoint);
                    if (switched != null && !switched.isBlank()) {
                        AtmosphereLog.add("[world] World endpoint rotated (HTTP " + code + "); switched -> " + switched);
                        continue;
                    }
                }

                if (code < 200 || code >= 300) {
                    String errBody = "";
                    try (Stream<String> errLines = resp.body()) {
                        errBody = errLines.limit(6).reduce("", (a, b) -> a + " " + b).trim();
                    } catch (Exception ignored) {}
                    if (config.isStandaloneConfigured()) {
                        AtmosphereLog.warn("Paired World returned HTTP " + code + "; falling back to standalone endpoint.");
                        String prevMode = config.backendMode;
                        config.backendMode = "standalone";
                        try {
                            return runTurn(initialPrompt, true, isCancelled, onFollowupMessage);
                        } finally {
                            config.backendMode = prevMode;
                        }
                    }
                    if (code == 401) {
                        return new TurnOutcome("[Atmosphere] Paired World rejected token (HTTP 401) — tap Refresh Code on your Android node and run `/atm pair <code>`.", totalTools, true);
                    }
                    String detail = errBody.isEmpty() ? "" : (" — " + (errBody.length() > 140 ? errBody.substring(0, 140) : errBody));
                    return new TurnOutcome("[Atmosphere] Paired World returned HTTP " + code + " (" + baseEndpoint + ")" + detail, totalTools, true);
                }

                String replyText;
                try (Stream<String> lineStream = resp.body()) {
                    replyText = consumeWorldSseOrJsonStream(lineStream, onFollowupMessage);
                }
                List<AgentToolkit.ToolCall> localCalls = toolkit.parseFallbackToolCalls(replyText);
                if (localCalls.isEmpty()) {
                    finalReply = AgentMemoryStore.normalizeLegibleFormatting(
                            ThoughtChainHelper.compactSpiralParagraphs(AgentToolkit.stripToolMarkup(replyText))
                    );
                    break;
                }

                StringBuilder resultsBatch = new StringBuilder();
                int executed = 0;
                for (AgentToolkit.ToolCall tc : localCalls) {
                    String sig = tc.name() + ":" + tc.args();
                    if (failedCounts.getOrDefault(sig, 0) >= 3) continue;
                    AtmosphereLog.add("[world->mc-tool] " + tc.name() + "(" + tc.args() + ")");
                    AgentToolkit.ToolResult res = toolkit.executeTool(tc.name(), tc.args());
                    totalTools++;
                    executed++;
                    if (!res.ok()) failedCounts.merge(sig, 1, Integer::sum);
                    resultsBatch.append("[Minecraft JVM result for ").append(tc.name()).append(" | ok=").append(res.ok()).append("]:\n")
                            .append(res.output()).append("\n\n");
                }
                if (executed == 0) {
                    finalReply = AgentMemoryStore.normalizeLegibleFormatting(AgentToolkit.stripToolMarkup(replyText));
                    break;
                }
                promptToSend = resultsBatch + "Continue with your next Minecraft/JVM action or give your natural in-game chat response.";
            } catch (Exception e) {
                if (failoverAttempts < 2) {
                    failoverAttempts++;
                    String switched = PairingResolver.resolveWorkingEndpoint(config, baseEndpoint);
                    if (switched != null && !switched.isBlank()) {
                        AtmosphereLog.add("[world] Stream interrupted; switched paired endpoint -> " + switched);
                        continue;
                    }
                }
                String reason = e.getMessage() != null && !e.getMessage().isBlank()
                        ? e.getMessage()
                        : e.getClass().getSimpleName();
                AtmosphereLog.warn("Paired World connection error (" + baseEndpoint + "): " + reason);
                return new TurnOutcome("[Atmosphere] Could not reach paired World '" + config.worldName + "' at " + baseEndpoint
                        + " (" + reason + "). Ensure Host This World is running on your phone or re-pair with `/atm pair <code>`.", totalTools, true);
            }
        }
        return new TurnOutcome(finalReply, totalTools, false);
    }

    private String consumeWorldSseOrJsonStream(Stream<String> lines, Consumer<String> onFollowup) {
        StringBuilder deltas = new StringBuilder();
        StringBuilder rawNonSse = new StringBuilder();
        String explicitReply = "";
        String sseError = "";
        boolean sawSseData = false;

        for (String line : (Iterable<String>) lines::iterator) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith(":")) continue;
            if (!t.startsWith("data:")) {
                if (!sawSseData && rawNonSse.length() < 256_000) {
                    rawNonSse.append(t).append('\n');
                }
                continue;
            }
            sawSseData = true;
            String data = t.substring(5).trim();
            if (data.isEmpty() || "[DONE]".equals(data)) continue;
            try {
                JsonObject ev = JsonParser.parseString(data).getAsJsonObject();
                if (ev.has("followup") && !ev.get("followup").isJsonNull() && onFollowup != null) {
                    String f = ev.get("followup").getAsString().trim();
                    if (!f.isEmpty()) onFollowup.accept(f);
                }
                if (ev.has("delta") && !ev.get("delta").isJsonNull()) {
                    deltas.append(ev.get("delta").getAsString());
                }
                if (ev.has("reply") && !ev.get("reply").isJsonNull()) {
                    explicitReply = ev.get("reply").getAsString();
                }
                if (ev.has("error") && !ev.get("error").isJsonNull()) {
                    sseError = ev.get("error").getAsString();
                }
            } catch (Exception ignored) {}
        }

        if (!sawSseData) {
            String raw = rawNonSse.toString().trim();
            if (raw.startsWith("{")) {
                try {
                    JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
                    if (obj.has("reply") && !obj.get("reply").isJsonNull()) {
                        return obj.get("reply").getAsString();
                    }
                    if (obj.has("error") && !obj.get("error").isJsonNull()) {
                        return "[Atmosphere] Paired World error: " + obj.get("error").getAsString();
                    }
                } catch (Exception ignored) {}
            }
        }
        String resolved = !explicitReply.isBlank() ? explicitReply : deltas.toString();
        if (resolved.isBlank() && !sseError.isBlank()) {
            return "[Atmosphere] Paired World error: " + sseError;
        }
        return resolved;
    }

    private CompletionTurn callOpenAiEndpoint(
            String modelId,
            List<JsonObject> messages,
            JsonArray toolsDef,
            boolean compatXmlMode,
            BooleanSupplier isCancelled
    ) {
        try {
            String url = config.apiBaseUrl.replaceAll("/+$", "") + "/chat/completions";
            JsonObject req = new JsonObject();
            req.addProperty("model", modelId);

            JsonArray msgArr = new JsonArray();
            JsonObject sys = new JsonObject();
            sys.addProperty("role", "system");
            sys.addProperty("content", toolkit.buildFullSystemPrompt(compatXmlMode));
            msgArr.add(sys);
            for (JsonObject m : messages) msgArr.add(m);
            req.add("messages", msgArr);

            if (!compatXmlMode) {
                req.add("tools", toolsDef);
                req.addProperty("tool_choice", "auto");
            } else {
                JsonArray stops = new JsonArray();
                stops.add("</tool_call>");
                req.add("stop", stops);
            }
            req.addProperty("temperature", 0.5);
            req.addProperty("max_tokens", 8192);
            req.addProperty("stream", true);

            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream, application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(req.toString(), StandardCharsets.UTF_8));
            if (config.apiKey != null && !config.apiKey.isBlank()) {
                rb.header("Authorization", "Bearer " + config.apiKey.trim());
            }

            HttpResponse<java.io.InputStream> resp = HTTP.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
            int code = resp.statusCode();
            if (code < 200 || code >= 300) {
                String err = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
                return new CompletionTurn(code, err, "", List.of(), "");
            }

            StringBuilder contentBuf = new StringBuilder();
            StringBuilder rawJsonFallback = new StringBuilder();
            String finishReason = "";
            boolean sawSse = false;
            Map<Integer, StringBuilder[]> tcBuilders = new LinkedHashMap<>();

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                String line;
                while (!isCancelled.getAsBoolean() && (line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) {
                        if (!sawSse && rawJsonFallback.length() < 512_000) {
                            rawJsonFallback.append(line).append('\n');
                        }
                        continue;
                    }
                    sawSse = true;
                    String payload = line.substring(5).trim();
                    if (payload.isEmpty() || "[DONE]".equals(payload)) break;
                    JsonObject chunk;
                    try { chunk = JsonParser.parseString(payload).getAsJsonObject(); } catch (Exception e) { continue; }
                    JsonArray choices = chunk.getAsJsonArray("choices");
                    if (choices == null || choices.isEmpty()) continue;
                    JsonObject c0 = choices.get(0).getAsJsonObject();
                    if (c0.has("finish_reason") && !c0.get("finish_reason").isJsonNull()) {
                        finishReason = c0.get("finish_reason").getAsString();
                    }
                    JsonObject delta = c0.has("delta") && c0.get("delta").isJsonObject()
                            ? c0.getAsJsonObject("delta")
                            : (c0.has("message") && c0.get("message").isJsonObject() ? c0.getAsJsonObject("message") : null);
                    if (delta == null) continue;
                    if (delta.has("content") && !delta.get("content").isJsonNull()) {
                        contentBuf.append(delta.get("content").getAsString());
                    }
                    if (delta.has("tool_calls") && delta.get("tool_calls").isJsonArray()) {
                        int fallbackIdx = 0;
                        for (JsonElement tcEl : delta.getAsJsonArray("tool_calls")) {
                            if (!tcEl.isJsonObject()) continue;
                            JsonObject tc = tcEl.getAsJsonObject();
                            int idx = tc.has("index") ? tc.get("index").getAsInt() : fallbackIdx++;
                            StringBuilder[] slot = tcBuilders.computeIfAbsent(idx, k -> new StringBuilder[]{
                                    new StringBuilder(), new StringBuilder(), new StringBuilder()
                            });
                            if (tc.has("id") && !tc.get("id").isJsonNull()) slot[0].append(tc.get("id").getAsString());
                            if (tc.has("function") && tc.get("function").isJsonObject()) {
                                JsonObject fn = tc.getAsJsonObject("function");
                                if (fn.has("name") && !fn.get("name").isJsonNull()) slot[1].append(fn.get("name").getAsString());
                                if (fn.has("arguments") && !fn.get("arguments").isJsonNull()) slot[2].append(fn.get("arguments").getAsString());
                            }
                        }
                    }
                }
            }

            if (!sawSse && rawJsonFallback.length() > 0) {
                JsonObject parsed = JsonParser.parseString(rawJsonFallback.toString().trim()).getAsJsonObject();
                JsonArray choices = parsed.getAsJsonArray("choices");
                if (choices != null && !choices.isEmpty()) {
                    JsonObject c0 = choices.get(0).getAsJsonObject();
                    if (c0.has("finish_reason") && !c0.get("finish_reason").isJsonNull()) {
                        finishReason = c0.get("finish_reason").getAsString();
                    }
                    JsonObject msg = c0.getAsJsonObject("message");
                    if (msg != null) {
                        if (msg.has("content") && !msg.get("content").isJsonNull()) {
                            contentBuf.append(msg.get("content").getAsString());
                        }
                        if (msg.has("tool_calls") && msg.get("tool_calls").isJsonArray()) {
                            int idx = 0;
                            for (JsonElement tcEl : msg.getAsJsonArray("tool_calls")) {
                                JsonObject tc = tcEl.getAsJsonObject();
                                JsonObject fn = tc.getAsJsonObject("function");
                                tcBuilders.put(idx++, new StringBuilder[]{
                                        new StringBuilder(tc.has("id") ? tc.get("id").getAsString() : "call_" + idx),
                                        new StringBuilder(fn.get("name").getAsString()),
                                        new StringBuilder(fn.get("arguments").isJsonPrimitive() ? fn.get("arguments").getAsString() : fn.get("arguments").toString())
                                });
                            }
                        }
                    }
                }
            }

            if (compatXmlMode && contentBuf.indexOf("<tool_call>") >= 0 && contentBuf.indexOf("</tool_call>") < 0) {
                contentBuf.append("</tool_call>");
            }

            List<AgentToolkit.ToolCall> calls = new ArrayList<>();
            for (var entry : tcBuilders.entrySet()) {
                String id = entry.getValue()[0].toString().isBlank() ? ("call_" + entry.getKey()) : entry.getValue()[0].toString();
                String name = entry.getValue()[1].toString().trim();
                String rawArgs = entry.getValue()[2].toString().trim();
                if (!name.isEmpty()) {
                    JsonObject argsObj;
                    try {
                        argsObj = rawArgs.isEmpty() ? new JsonObject() : JsonParser.parseString(rawArgs).getAsJsonObject();
                    } catch (Exception e) {
                        argsObj = new JsonObject();
                    }
                    calls.add(new AgentToolkit.ToolCall(id, name, argsObj));
                }
            }

            return new CompletionTurn(200, "", contentBuf.toString(), calls, finishReason);
        } catch (Exception e) {
            return new CompletionTurn(500, e.getClass().getSimpleName() + ": " + e.getMessage(), "", List.of(), "");
        }
    }
}
