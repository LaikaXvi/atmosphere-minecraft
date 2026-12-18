package com.laikaxvi.atmosphere.mc.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structured logic-chain decomposition & anti-spiral compaction for the Minecraft agent runtime
 * (mirrors Android's `ThoughtChainFramework.kt`).
 */
public final class ThoughtChainHelper {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "that", "this", "with", "you", "your", "are", "was", "were", "have", "has",
            "had", "not", "but", "what", "all", "can", "will", "just", "from", "they", "been", "some", "more",
            "when", "who", "how", "out", "about", "into", "than", "them", "then", "now", "only", "its", "also",
            "very", "much", "like", "know", "think", "really", "there", "their", "here", "where", "would",
            "could", "should", "going", "want", "need", "make", "made", "still", "even", "back", "right", "well"
    );
    private static final Pattern CODE_FENCE = Pattern.compile("```[\\s\\S]*?(?:```|$)");

    private ThoughtChainHelper() {}

    public static String systemCognitiveProtocol() {
        return "\n[Cognitive Logic-Chain & Anti-Spiral Framework]\n"
                + "1. Decompose multi-thought inputs or goals into sequential logic links (`Observation/Premise -> Tool Action/Inference -> Outcome`) via `logic_chain`.\n"
                + "2. Execute actions directly (`mc_observe`, `mc_move_to`, `mc_mine_block`, `mc_craft`, `jvm_*`) rather than writing long speculative monologues.\n"
                + "3. One pass per point: resolve each thought link once, advance immediately, drop settled subjects, and keep spoken chat replies concise (1-3 tight paragraphs, zero repetitive spiraling).\n";
    }

    public static String executeLogicChainTool(Path workspaceDir, JsonObject args) {
        try {
            Path agentsDir = workspaceDir.resolve(".agents");
            Files.createDirectories(agentsDir);
            Path file = agentsDir.resolve("thought_chain.json");

            if (args.has("clear") && args.get("clear").getAsBoolean()) {
                Files.deleteIfExists(file);
                return "Cleared active logic chain.";
            }

            String goal = optStr(args, "goal", optStr(args, "objective", ""));
            JsonArray rawChain = args.has("chain") && args.get("chain").isJsonArray()
                    ? args.getAsJsonArray("chain")
                    : (args.has("links") && args.get("links").isJsonArray() ? args.getAsJsonArray("links") : new JsonArray());

            JsonArray normalized = new JsonArray();
            int idx = 1;
            boolean hasActive = false;
            for (JsonElement el : rawChain) {
                if (normalized.size() >= 12) break;
                JsonObject link = new JsonObject();
                if (el.isJsonObject()) {
                    JsonObject o = el.getAsJsonObject();
                    String thought = optStr(o, "thought", optStr(o, "premise", optStr(o, "title", "")));
                    if (thought.isEmpty()) continue;
                    String st = normalizeStatus(optStr(o, "status", idx == 1 ? "in_progress" : "pending"));
                    if ("in_progress".equals(st)) hasActive = true;
                    link.addProperty("id", optStr(o, "id", "L" + idx));
                    link.addProperty("thought", thought);
                    link.addProperty("action", optStr(o, "action", optStr(o, "inference", "")));
                    link.addProperty("status", st);
                    normalized.add(link);
                    idx++;
                } else if (el.isJsonPrimitive()) {
                    String thought = el.getAsString().trim();
                    if (thought.isEmpty()) continue;
                    String st = idx == 1 ? "in_progress" : "pending";
                    if ("in_progress".equals(st)) hasActive = true;
                    link.addProperty("id", "L" + idx);
                    link.addProperty("thought", thought);
                    link.addProperty("action", "");
                    link.addProperty("status", st);
                    normalized.add(link);
                    idx++;
                }
            }

            if (normalized.isEmpty() && Files.isRegularFile(file)) {
                JsonObject prev = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
                String completeId = optStr(args, "complete_id", optStr(args, "done_id", ""));
                if (goal.isEmpty()) goal = optStr(prev, "goal", "");
                JsonArray oldArr = prev.has("links") ? prev.getAsJsonArray("links") : new JsonArray();
                boolean promoted = false;
                for (JsonElement el : oldArr) {
                    JsonObject copy = el.getAsJsonObject().deepCopy();
                    String id = optStr(copy, "id", "");
                    String st = optStr(copy, "status", "pending");
                    if (!completeId.isEmpty() && id.equalsIgnoreCase(completeId)) {
                        st = "done";
                    } else if (!completeId.isEmpty() && !promoted && "pending".equals(st)) {
                        st = "in_progress";
                        promoted = true;
                    }
                    if ("in_progress".equals(st)) hasActive = true;
                    copy.addProperty("status", st);
                    normalized.add(copy);
                }
            }

            if (normalized.isEmpty()) {
                return "Provide `chain` array of `{thought, action, status}` links to structure your logic chain.";
            }
            if (!hasActive) {
                for (JsonElement el : normalized) {
                    JsonObject o = el.getAsJsonObject();
                    if ("pending".equals(optStr(o, "status", ""))) {
                        o.addProperty("status", "in_progress");
                        break;
                    }
                }
            }

            JsonObject saved = new JsonObject();
            saved.addProperty("goal", goal);
            saved.add("links", normalized);
            saved.addProperty("updatedAtMs", System.currentTimeMillis());
            Files.writeString(file, GSON.toJson(saved) + "\n", StandardCharsets.UTF_8);

            StringBuilder sb = new StringBuilder();
            int done = 0;
            for (JsonElement el : normalized) {
                if ("done".equals(optStr(el.getAsJsonObject(), "status", ""))) done++;
            }
            sb.append("Logic chain updated (").append(done).append("/").append(normalized.size()).append(" complete)");
            if (!goal.isEmpty()) sb.append(" — Goal: ").append(goal);
            sb.append("\n");
            for (JsonElement el : normalized) {
                JsonObject o = el.getAsJsonObject();
                String st = optStr(o, "status", "pending");
                String mark = "done".equals(st) ? "[x]" : ("in_progress".equals(st) ? "[>]" : "[ ]");
                sb.append("  ").append(mark).append(" ").append(optStr(o, "id", "")).append(": ").append(optStr(o, "thought", ""));
                String act = optStr(o, "action", "");
                if (!act.isEmpty()) sb.append(" -> ").append(act);
                sb.append("\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "Logic chain error: " + e.getMessage();
        }
    }

    public static String compactSpiralParagraphs(String rawText) {
        if (rawText == null) return "";
        String trimmed = rawText.trim();
        if (trimmed.length() < 220) return trimmed;

        List<String> blocks = splitPreservingCodeFences(trimmed);
        if (blocks.size() <= 1) return trimmed;

        List<String> kept = new ArrayList<>();
        List<Set<String>> seenWords = new ArrayList<>();
        List<Set<String>> seenTrigrams = new ArrayList<>();
        int proseCount = 0;

        for (String b : blocks) {
            String block = b.trim();
            if (block.isEmpty()) continue;
            boolean structured = block.startsWith("```") || block.startsWith("- ") || block.startsWith("* ")
                    || block.startsWith("|") || block.startsWith("#") || block.startsWith(">")
                    || block.matches("^\\d+\\.\\s[\\s\\S]*");
            if (structured) {
                kept.add(block);
                continue;
            }
            Set<String> words = contentWords(block);
            Set<String> tris = charTrigrams(block);
            boolean duplicate = false;
            if (words.size() >= 4) {
                double wordThresh = proseCount >= 3 ? 0.40 : 0.50;
                double triThresh = proseCount >= 3 ? 0.44 : 0.54;
                for (int i = 0; i < seenWords.size(); i++) {
                    if (jaccard(words, seenWords.get(i)) >= wordThresh || jaccard(tris, seenTrigrams.get(i)) >= triThresh) {
                        duplicate = true;
                        break;
                    }
                }
            }
            if (duplicate) continue;
            if (proseCount >= 5) {
                Set<String> unionPrev = new HashSet<>();
                for (Set<String> prev : seenWords) unionPrev.addAll(prev);
                long novel = words.stream().filter(w -> !unionPrev.contains(w)).count();
                double novelRatio = words.isEmpty() ? 0.0 : (double) novel / (double) words.size();
                if (novelRatio < 0.55) continue;
            }
            kept.add(block);
            if (!words.isEmpty()) {
                seenWords.add(words);
                seenTrigrams.add(tris);
            }
            proseCount++;
        }
        return kept.isEmpty() ? trimmed : String.join("\n\n", kept);
    }

    private static List<String> splitPreservingCodeFences(String text) {
        List<String> out = new ArrayList<>();
        Matcher m = CODE_FENCE.matcher(text);
        int cursor = 0;
        while (m.find()) {
            if (m.start() > cursor) {
                for (String p : text.substring(cursor, m.start()).split("\\n\\s*\\n+")) {
                    if (!p.isBlank()) out.add(p.trim());
                }
            }
            out.add(m.group().trim());
            cursor = m.end();
        }
        if (cursor < text.length()) {
            for (String p : text.substring(cursor).split("\\n\\s*\\n+")) {
                if (!p.isBlank()) out.add(p.trim());
            }
        }
        return out;
    }

    private static Set<String> contentWords(String text) {
        Set<String> out = new HashSet<>();
        Matcher m = Pattern.compile("[a-zA-Z0-9']{3,}").matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String w = m.group();
            if (!STOP_WORDS.contains(w)) out.add(w);
        }
        return out;
    }

    private static Set<String> charTrigrams(String text) {
        String clean = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]+", " ").replaceAll("\\s+", " ").trim();
        Set<String> out = new HashSet<>();
        if (clean.length() < 6) {
            if (!clean.isEmpty()) out.add(clean);
            return out;
        }
        for (int i = 0; i <= clean.length() - 3; i++) {
            out.add(clean.substring(i, i + 3));
        }
        return out;
    }

    private static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        int inter = 0;
        for (String x : a) if (b.contains(x)) inter++;
        int union = a.size() + b.size() - inter;
        return union <= 0 ? 0.0 : (double) inter / (double) union;
    }

    private static String normalizeStatus(String raw) {
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "active", "in_progress", "running" -> "in_progress";
            case "done", "complete", "completed" -> "done";
            case "skipped", "dropped" -> "skipped";
            default -> "pending";
        };
    }

    private static String optStr(JsonObject o, String key, String def) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString().trim() : def;
    }
}
