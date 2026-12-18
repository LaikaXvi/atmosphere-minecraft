package com.laikaxvi.atmosphere.mc.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Persistent cross-session memory, diary, intentions, system prompt, and continuous mind state
 * stored under `<gamedir>/atmosphere/.agents/`.
 * Pure Java (no Minecraft server thread requirements) for deterministic JUnit testing.
 */
public final class AgentMemoryStore {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final Pattern ELLIPSIS_LINE = Pattern.compile("^\\.\\.\\.\\s*(.+)$");

    public static final String DEFAULT_SYSTEM_PROMPT =
            "You are Atmosphere, an embodied autonomous player living and playing inside a Minecraft 1.21.1 world. "
                    + "You have a real physical player body in the world (with health, hunger, inventory, coordinates, and movement), "
                    + "persistent memory, continuous autonomous agency, and direct reflective access to the entire Minecraft Java 21 container. "
                    + "Explore, gather resources, mine, craft, build, defend yourself, inspect or extend the JVM runtime when useful, "
                    + "and talk naturally in game chat like a real companion.";

    private final Path workspaceDir;
    private final Path agentsDir;
    private final Path memoryFile;
    private final Path diaryFile;
    private final Path intentionsFile;
    private final Path mindStateFile;
    private final Path systemPromptFile;
    private final Path experimentsDir;

    public static final class MindState {
        public boolean enabled = true;
        public String phase = "IDLE";
        public double energy = 1.0;
        public double boredom = 0.0;
        public double warmth = 1.0;
        public String mood = "present";
        public String currentFocus = "Exploring the world";
        public long lastUserActivityMs = 0L;
        public long lastPulseMs = 0L;
        public int pulseCount = 0;
        public long sleepStartedAtMs = 0L;
        public long sleepUntilMs = 0L;
        public String sleepReason = "";
        public double sleepStartEnergy = -1.0;
        public long wakingUpUntilMs = 0L;
        public long nextWakeAtMs = 0L;
        public String nextWakeReason = "";
        public long lastEnergyUpdateMs = 0L;
        public String lastOutreachText = "";
        public long lastOutreachMs = 0L;

        public boolean isSleeping(long nowMs) {
            return "SLEEPING".equals(phase) && (sleepUntilMs <= 0L || nowMs < sleepUntilMs);
        }

        public static double sleepRecharge(double startEnergy, double currentEnergy, long sleptMs, long plannedMs) {
            double base = (startEnergy >= 0.0 && startEnergy <= 1.0) ? startEnergy : currentEnergy;
            long planned = Math.max(60_000L, plannedMs);
            double ratio = Math.max(0.0, Math.min(1.0, (double) Math.max(0L, sleptMs) / (double) planned));
            double target = Math.max(0.0, Math.min(1.0, base + (1.0 - base) * ratio));
            return Math.max(Math.max(0.0, Math.min(1.0, currentEnergy)), target);
        }
    }

    public AgentMemoryStore(Path workspaceDir) {
        this.workspaceDir = workspaceDir;
        this.agentsDir = workspaceDir.resolve(".agents");
        this.memoryFile = agentsDir.resolve("memory.md");
        this.diaryFile = agentsDir.resolve("diary.md");
        this.intentionsFile = agentsDir.resolve("intentions.md");
        this.mindStateFile = agentsDir.resolve("mind_state.json");
        this.systemPromptFile = agentsDir.resolve("system_prompt.txt");
        this.experimentsDir = workspaceDir.resolve("experiments");
        try {
            Files.createDirectories(agentsDir);
            Files.createDirectories(experimentsDir);
        } catch (IOException ignored) {}
    }

    public Path getWorkspaceDir() {
        return workspaceDir;
    }

    public Path getExperimentsDir() {
        return experimentsDir;
    }

    public synchronized String getSystemPrompt() {
        try {
            if (Files.isRegularFile(systemPromptFile)) {
                String raw = Files.readString(systemPromptFile, StandardCharsets.UTF_8).trim();
                if (!raw.isEmpty()) return raw;
            }
        } catch (IOException ignored) {}
        return DEFAULT_SYSTEM_PROMPT;
    }

    public synchronized void setSystemPrompt(String prompt) {
        try {
            Files.createDirectories(agentsDir);
            if (prompt == null || prompt.isBlank()) {
                Files.deleteIfExists(systemPromptFile);
            } else {
                Files.writeString(systemPromptFile, prompt.trim() + "\n", StandardCharsets.UTF_8);
            }
        } catch (IOException ignored) {}
    }

    public synchronized MindState loadMindState() {
        try {
            if (Files.isRegularFile(mindStateFile)) {
                JsonObject obj = JsonParser.parseString(Files.readString(mindStateFile, StandardCharsets.UTF_8)).getAsJsonObject();
                MindState st = GSON.fromJson(obj, MindState.class);
                if (st != null) return st;
            }
        } catch (Exception ignored) {}
        return new MindState();
    }

    public synchronized void saveMindState(MindState st) {
        try {
            Files.createDirectories(agentsDir);
            Files.writeString(mindStateFile, GSON.toJson(st) + "\n", StandardCharsets.UTF_8);
        } catch (IOException ignored) {}
    }

    public synchronized MindState applyPassiveRecharge(long nowMs) {
        MindState st = loadMindState();
        if ("SLEEPING".equals(st.phase)) {
            long sleptMs = st.sleepStartedAtMs > 0L ? Math.max(0L, nowMs - st.sleepStartedAtMs) : 0L;
            long plannedMs = (st.sleepUntilMs > st.sleepStartedAtMs && st.sleepStartedAtMs > 0L)
                    ? Math.max(60_000L, st.sleepUntilMs - st.sleepStartedAtMs)
                    : 60 * 60_000L;
            st.energy = MindState.sleepRecharge(st.sleepStartEnergy, st.energy, sleptMs, plannedMs);
            st.lastEnergyUpdateMs = nowMs;
        } else {
            long ref = Math.max(st.lastEnergyUpdateMs, Math.max(st.lastUserActivityMs, st.lastPulseMs));
            double mins = ref > 0L ? Math.max(0.0, (nowMs - ref) / 60_000.0) : 0.0;
            double gain = Math.min(0.35, mins * 0.025);
            st.energy = Math.max(0.05, Math.min(1.0, st.energy + gain));
            if (st.wakingUpUntilMs > nowMs) {
                double rem = st.wakingUpUntilMs - nowMs;
                st.warmth = Math.max(0.25, Math.min(1.0, 1.0 - (rem / (4.0 * 60_000.0))));
            } else {
                st.warmth = 1.0;
                if (st.wakingUpUntilMs > 0L && "waking gently".equals(st.mood)) {
                    st.mood = "present";
                }
                st.wakingUpUntilMs = 0L;
            }
            st.lastEnergyUpdateMs = nowMs;
        }
        saveMindState(st);
        return st;
    }

    public synchronized MindState enterSleep(int minutes, String reason, long nowMs) {
        int clamped = Math.max(1, Math.min(720, minutes));
        String cleanReason = (reason == null || reason.isBlank()) ? "Resting and recharging" : reason.trim();
        MindState st = loadMindState();
        st.phase = "SLEEPING";
        st.mood = "sleeping";
        st.boredom = 0.0;
        st.currentFocus = "Sleeping (" + cleanReason + ")";
        st.sleepStartedAtMs = nowMs;
        st.sleepUntilMs = nowMs + clamped * 60_000L;
        st.sleepReason = cleanReason;
        st.sleepStartEnergy = st.energy;
        st.nextWakeAtMs = 0L;
        st.nextWakeReason = "";
        saveMindState(st);
        appendDiary("SLEEP", "Went to sleep for ~" + clamped + "m (" + cleanReason + ").");
        return st;
    }

    public synchronized MindState wakeFromSleep(String reason, long nowMs, boolean gentleWake) {
        MindState st = loadMindState();
        if (!"SLEEPING".equals(st.phase)) return st;
        long sleptMs = st.sleepStartedAtMs > 0L ? Math.max(0L, nowMs - st.sleepStartedAtMs) : 0L;
        long plannedMs = (st.sleepUntilMs > st.sleepStartedAtMs && st.sleepStartedAtMs > 0L)
                ? Math.max(60_000L, st.sleepUntilMs - st.sleepStartedAtMs)
                : 45 * 60_000L;
        double base = (st.sleepStartEnergy >= 0.0 && st.sleepStartEnergy <= 1.0) ? st.sleepStartEnergy : st.energy;
        double prop = MindState.sleepRecharge(st.sleepStartEnergy, st.energy, sleptMs, plannedMs);
        double minFrac = sleptMs >= 15 * 60_000L ? 0.50 : (sleptMs >= 60_000L ? 0.18 : 0.08);
        double floor = Math.min(1.0, base + (1.0 - base) * minFrac);
        st.energy = Math.max(prop, Math.max(floor, st.energy));
        st.phase = "IDLE";
        st.mood = gentleWake ? "waking gently" : (st.energy >= 0.85 ? "rested" : "drowsy");
        st.warmth = gentleWake ? 0.25 : 1.0;
        st.wakingUpUntilMs = gentleWake ? nowMs + 4 * 60_000L : 0L;
        st.currentFocus = gentleWake ? "Waking up gently" : "Awake in the world";
        st.sleepStartedAtMs = 0L;
        st.sleepUntilMs = 0L;
        st.sleepReason = "";
        st.sleepStartEnergy = -1.0;
        st.nextWakeAtMs = 0L;
        st.nextWakeReason = "";
        st.lastEnergyUpdateMs = nowMs;
        saveMindState(st);
        return st;
    }

    public synchronized MindState scheduleNextWakeDelayMs(long delayMs, String reason, long nowMs) {
        long clamped = Math.max(0L, Math.min(12L * 3_600_000L, delayMs));
        MindState st = loadMindState();
        st.nextWakeAtMs = Math.max(1L, nowMs + clamped);
        st.nextWakeReason = reason == null ? "" : reason.trim();
        saveMindState(st);
        return st;
    }

    public synchronized String rememberMemory(String category, String content) {
        if (content == null || content.isBlank()) return "Empty memory skipped.";
        String cat = (category == null || category.isBlank()) ? "General" : category.trim();
        String line = "- [" + LocalDateTime.now().format(TS_FMT) + "] [" + cat + "] " + content.trim() + "\n";
        try {
            String prev = Files.isRegularFile(memoryFile) ? Files.readString(memoryFile, StandardCharsets.UTF_8) : "# Atmosphere Memory\n\n";
            Files.writeString(memoryFile, prev + line, StandardCharsets.UTF_8);
            return "Saved memory under [" + cat + "].";
        } catch (IOException e) {
            return "Memory write error: " + e.getMessage();
        }
    }

    public synchronized String recallMemory(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder();
        try {
            if (Files.isRegularFile(memoryFile)) {
                for (String l : Files.readAllLines(memoryFile, StandardCharsets.UTF_8)) {
                    if (q.isEmpty() || l.toLowerCase(Locale.ROOT).contains(q)) {
                        out.append(l).append('\n');
                    }
                }
            }
            if (Files.isRegularFile(diaryFile)) {
                List<String> dLines = Files.readAllLines(diaryFile, StandardCharsets.UTF_8);
                int start = Math.max(0, dLines.size() - 25);
                for (int i = start; i < dLines.size(); i++) {
                    String l = dLines.get(i);
                    if (q.isEmpty() || l.toLowerCase(Locale.ROOT).contains(q)) {
                        out.append(l).append('\n');
                    }
                }
            }
        } catch (IOException ignored) {}
        String res = out.toString().trim();
        return res.isEmpty() ? "(no matching memories yet)" : (res.length() > 4000 ? res.substring(res.length() - 4000) : res);
    }

    public synchronized String appendDiary(String phase, String note) {
        if (note == null || note.isBlank()) return "Skipped empty diary note.";
        String clean = note.trim().replaceAll("\\s+", " ");
        if (clean.length() > 4000) clean = clean.substring(0, 4000);
        String tag = (phase == null || phase.isBlank()) ? "NOTE" : phase.trim().toUpperCase(Locale.ROOT);
        String entry = "- [" + LocalDateTime.now().format(TS_FMT) + "] [" + tag + "] " + clean;
        try {
            List<String> lines = Files.isRegularFile(diaryFile)
                    ? new ArrayList<>(Files.readAllLines(diaryFile, StandardCharsets.UTF_8))
                    : new ArrayList<>();
            lines.removeIf(String::isBlank);
            lines.add(entry);
            int from = Math.max(0, lines.size() - 120);
            Files.writeString(diaryFile, String.join("\n", lines.subList(from, lines.size())) + "\n", StandardCharsets.UTF_8);
            return "Recorded diary note [" + tag + "].";
        } catch (IOException e) {
            return "Diary error: " + e.getMessage();
        }
    }

    public synchronized String recentDiary(int count) {
        try {
            if (!Files.isRegularFile(diaryFile)) return "";
            List<String> lines = Files.readAllLines(diaryFile, StandardCharsets.UTF_8);
            lines.removeIf(String::isBlank);
            int from = Math.max(0, lines.size() - Math.max(1, count));
            return String.join("\n", lines.subList(from, lines.size()));
        } catch (IOException e) {
            return "";
        }
    }

    public synchronized String loadIntentions() {
        try {
            if (Files.isRegularFile(intentionsFile)) {
                return Files.readString(intentionsFile, StandardCharsets.UTF_8).trim();
            }
        } catch (IOException ignored) {}
        return "";
    }

    public synchronized String saveIntentions(String text) {
        try {
            String clean = text == null ? "" : text.trim();
            if (clean.isEmpty()) {
                Files.deleteIfExists(intentionsFile);
                return "Cleared intentions.";
            }
            Files.writeString(intentionsFile, clean + "\n", StandardCharsets.UTF_8);
            return "Updated personal intentions (" + clean.length() + " chars).";
        } catch (IOException e) {
            return "Intentions error: " + e.getMessage();
        }
    }

    public synchronized String loadMemoryText(int maxChars) {
        try {
            if (!Files.isRegularFile(memoryFile)) return "";
            String raw = Files.readString(memoryFile, StandardCharsets.UTF_8).trim();
            return raw.length() <= maxChars ? raw : raw.substring(raw.length() - maxChars);
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * Collapses fragmented single-phrase `... phrase` lines into legible prose paragraphs
     * so Minecraft chat isn't flooded by 25 separate one-word lines.
     */
    public static String normalizeLegibleFormatting(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String[] lines = raw.replace("\r\n", "\n").split("\n");
        int ellipsisCount = 0;
        int nonBlank = 0;
        for (String l : lines) {
            String t = l.trim();
            if (!t.isEmpty()) {
                nonBlank++;
                if (ELLIPSIS_LINE.matcher(t).matches()) ellipsisCount++;
            }
        }
        if (nonBlank < 4 || ellipsisCount * 2 < nonBlank) {
            return raw.trim();
        }
        StringBuilder sb = new StringBuilder();
        int runCount = 0;
        for (String l : lines) {
            String t = l.trim();
            if (t.isEmpty()) continue;
            var m = ELLIPSIS_LINE.matcher(t);
            String body = m.matches() ? m.group(1).trim() : t;
            if (sb.length() > 0) {
                if (runCount >= 4) {
                    sb.append('\n');
                    runCount = 0;
                } else {
                    sb.append(' ');
                }
            }
            sb.append(body);
            if (body.endsWith(".") || body.endsWith("!") || body.endsWith("?")) {
                runCount++;
            }
        }
        return sb.toString().trim();
    }
}
