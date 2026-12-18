package com.laikaxvi.atmosphere.mc.agent;

import com.laikaxvi.atmosphere.mc.core.AgentMemoryStore;
import com.laikaxvi.atmosphere.mc.core.AtmosphereConfig;
import com.laikaxvi.atmosphere.mc.core.AtmosphereLog;
import com.laikaxvi.atmosphere.mc.player.AtmospherePlayerEntity;
import net.minecraft.world.damagesource.DamageSource;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Continuous reactive 3-second autonomous loop running inside the Minecraft JVM.
 *
 * - Reacts immediately to world events (being attacked/damaged, player chatting, scheduled 0s continuations)
 * - Chains back-to-back active cycles (4s yield) while mining, building, exploring, or running JVM tools
 * - Logs FULL untruncated `[mind]` thoughts to {@link AtmosphereLog} and `.agents/diary.md`
 * - Yields immediately whenever a player speaks directly to it
 */
public final class ContinuousAutonomyLoop {

    public static final long ACTIVE_CONTINUATION_MS = 4_000L;
    public static final long QUIET_IDLE_PACE_MS = 45_000L;
    public static final long POST_CHAT_SETTLE_MS = 8_000L;
    public static final long ERROR_BACKOFF_MS = 30_000L;

    private static final DateTimeFormatter CLOCK_FMT = DateTimeFormatter.ofPattern("EEEE, MMM d, h:mm a", Locale.US);

    private final AtmosphereConfig config;
    private final AgentMemoryStore memoryStore;
    private final AtmosphereAgentEngine engine;
    private final Supplier<AtmospherePlayerEntity> playerSupplier;
    private final Consumer<String> chatBroadcaster;

    private ScheduledExecutorService scheduler;
    private ExecutorService worker;
    private ScheduledFuture<?> tickFuture;
    private volatile boolean started = false;

    private final AtomicInteger liveChatsInFlight = new AtomicInteger(0);
    private final AtomicBoolean cycleInFlight = new AtomicBoolean(false);
    private final AtomicBoolean cancelActiveCycle = new AtomicBoolean(false);

    public ContinuousAutonomyLoop(
            AtmosphereConfig config,
            AgentMemoryStore memoryStore,
            AtmosphereAgentEngine engine,
            Supplier<AtmospherePlayerEntity> playerSupplier,
            Consumer<String> chatBroadcaster
    ) {
        this.config = config;
        this.memoryStore = memoryStore;
        this.engine = engine;
        this.playerSupplier = playerSupplier;
        this.chatBroadcaster = chatBroadcaster;
    }

    public synchronized void start() {
        if (started) return;
        started = true;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "atmosphere-mc-loop");
            t.setDaemon(true);
            return t;
        });
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "atmosphere-mc-worker");
            t.setDaemon(true);
            return t;
        });
        tickFuture = scheduler.scheduleWithFixedDelay(this::safeTick, 3, 3, TimeUnit.SECONDS);
        AtmosphereLog.add("[mind] Continuous reactive Minecraft autonomous loop started (3s event loop).");
    }

    public synchronized void stop() {
        started = false;
        cancelActiveCycle.set(true);
        if (tickFuture != null) tickFuture.cancel(true);
        if (scheduler != null) scheduler.shutdownNow();
        if (worker != null) worker.shutdownNow();
    }

    public void triggerImmediateCheck(long delayMs) {
        if (!started || scheduler == null || scheduler.isShutdown()) return;
        scheduler.schedule(this::safeTick, Math.max(50L, delayMs), TimeUnit.MILLISECONDS);
    }

    /**
     * Handles a direct in-game chat message from a human player, preempting any background cycle.
     */
    public void submitLivePlayerMessage(String speakerName, String message) {
        liveChatsInFlight.incrementAndGet();
        cancelActiveCycle.set(true);
        long now = System.currentTimeMillis();
        AgentMemoryStore.MindState st = memoryStore.loadMindState();
        if ("SLEEPING".equals(st.phase)) {
            memoryStore.wakeFromSleep("Spoken to by " + speakerName, now, true);
        }
        st = memoryStore.loadMindState();
        st.lastUserActivityMs = now;
        st.phase = "IDLE";
        st.currentFocus = "Talking with " + speakerName;
        memoryStore.saveMindState(st);

        worker.submit(() -> {
            try {
                String prompt = "[In-Game Chat from " + speakerName + "]: " + message
                        + "\n(Observe your surroundings or use Minecraft/JVM tools if needed, then reply naturally.)";
                AtmosphereAgentEngine.TurnOutcome res = engine.runTurn(
                        prompt,
                        true,
                        () -> !started,
                        chatBroadcaster
                );
                if (res.reply() != null && !res.reply().isBlank()) {
                    chatBroadcaster.accept(res.reply());
                }
            } finally {
                long end = System.currentTimeMillis();
                AgentMemoryStore.MindState after = memoryStore.loadMindState();
                after.lastUserActivityMs = end;
                memoryStore.saveMindState(after);
                liveChatsInFlight.decrementAndGet();
                if (config.autonomousEnabled) {
                    long delay = after.nextWakeAtMs > 0L
                            ? Math.max(200L, Math.min(POST_CHAT_SETTLE_MS, after.nextWakeAtMs - end))
                            : POST_CHAT_SETTLE_MS;
                    triggerImmediateCheck(delay);
                }
            }
        });
    }

    private void safeTick() {
        try {
            tick();
        } catch (Throwable t) {
            AtmosphereLog.warn("[mind] Tick warning: " + t.getMessage());
        }
    }

    private void tick() {
        if (!started || !config.autonomousEnabled || !config.hasAnyBackendReady()) return;
        if (cycleInFlight.get() || liveChatsInFlight.get() > 0) return;

        long now = System.currentTimeMillis();
        AgentMemoryStore.MindState st = memoryStore.applyPassiveRecharge(now);

        // Urgent physical reflex: wake/react immediately if our embodied player just took damage!
        AtmospherePlayerEntity bot = playerSupplier.get();
        DamageSource recentDmg = (bot != null && !bot.isRemoved()) ? bot.consumeRecentDamage(8_000L) : null;
        if (recentDmg != null) {
            if (st.isSleeping(now)) {
                st = memoryStore.wakeFromSleep("Took damage in world", now, false);
            }
            String attacker = recentDmg.getEntity() != null ? recentDmg.getEntity().getName().getString() : recentDmg.getMsgId();
            final String dmgAlert = "URGENT: Your physical player body just took damage from " + attacker + " (HP=" + String.format(Locale.US, "%.1f", bot.getHealth()) + ")!";
            worker.submit(() -> runAutonomousCycle(dmgAlert));
            return;
        }

        if (st.isSleeping(now)) return;
        if ("SLEEPING".equals(st.phase) && st.sleepUntilMs > 0L && now >= st.sleepUntilMs) {
            memoryStore.wakeFromSleep("Woke up naturally", now, false);
            AtmosphereLog.add("[mind] Woke up rested in the Minecraft world.");
            st = memoryStore.loadMindState();
        }

        boolean explicitDue = st.nextWakeAtMs > 0L && now >= st.nextWakeAtMs;
        if (!explicitDue) {
            if (st.nextWakeAtMs > now) return;
            if (st.lastUserActivityMs > 0L && (now - st.lastUserActivityMs) < POST_CHAT_SETTLE_MS) return;
            if (st.lastPulseMs > 0L && (now - st.lastPulseMs) < QUIET_IDLE_PACE_MS) return;
        }

        worker.submit(() -> runAutonomousCycle(null));
    }

    private void runAutonomousCycle(String urgentTrigger) {
        if (!cycleInFlight.compareAndSet(false, true)) return;
        cancelActiveCycle.set(false);
        long t0 = System.currentTimeMillis();
        try {
            AgentMemoryStore.MindState before = memoryStore.loadMindState();
            String wakeNote = before.nextWakeReason;
            before.phase = "VOLITIONAL";
            before.nextWakeAtMs = 0L;
            before.nextWakeReason = "";
            memoryStore.saveMindState(before);

            String prompt = buildAutonomousPrompt(before, wakeNote, urgentTrigger);
            BooleanSupplier cancelled = () -> !started || !config.autonomousEnabled || cancelActiveCycle.get() || liveChatsInFlight.get() > 0;

            AtmosphereAgentEngine.TurnOutcome outcome = engine.runTurn(
                    prompt,
                    false,
                    cancelled,
                    msg -> {
                        if (config.outreachEnabled) chatBroadcaster.accept(msg);
                    }
            );

            if (cancelled.getAsBoolean()) {
                AgentMemoryStore.MindState cur = memoryStore.loadMindState();
                if (!"SLEEPING".equals(cur.phase)) {
                    cur.phase = "IDLE";
                    memoryStore.saveMindState(cur);
                }
                return;
            }

            long now = System.currentTimeMillis();
            if (outcome.hadError()) {
                AgentMemoryStore.MindState cur = memoryStore.loadMindState();
                cur.phase = "IDLE";
                cur.lastPulseMs = now;
                cur.nextWakeAtMs = now + ERROR_BACKOFF_MS;
                memoryStore.saveMindState(cur);
                return;
            }

            String fullThought = outcome.reply() == null ? "" : outcome.reply().trim();
            boolean stayedQuiet = fullThought.equalsIgnoreCase("SKIP") || (fullThought.isEmpty() && outcome.toolsExecuted() == 0);
            long durSec = Math.max(1L, (now - t0) / 1000L);

            // Log ENTIRE untruncated thought to console & ring buffer
            if (stayedQuiet) {
                AtmosphereLog.add("[mind] Autonomous cycle #" + (before.pulseCount + 1) + " done in " + durSec + "s: quiet");
            } else {
                AtmosphereLog.add("[mind] Autonomous cycle #" + (before.pulseCount + 1) + " done in " + durSec + "s (tools=" + outcome.toolsExecuted() + "):\n" + fullThought);
                memoryStore.appendDiary(outcome.toolsExecuted() > 0 ? "PLAY" : "THOUGHT", fullThought);
            }

            AgentMemoryStore.MindState after = memoryStore.loadMindState();
            boolean sleeping = "SLEEPING".equals(after.phase);
            boolean didWork = outcome.toolsExecuted() > 0 || urgentTrigger != null;
            boolean explicitNext = after.nextWakeAtMs > 0L;

            if (!sleeping) {
                after.phase = "IDLE";
                after.energy = Math.max(0.05, after.energy - (didWork ? 0.02 : 0.005));
                if (!stayedQuiet && !fullThought.isEmpty()) {
                    String firstLine = fullThought.lines().findFirst().orElse("").trim();
                    if (!firstLine.isEmpty()) {
                        after.currentFocus = firstLine.length() > 90 ? firstLine.substring(0, 90) : firstLine;
                    }
                }
                if (!explicitNext && didWork) {
                    after.nextWakeAtMs = now + ACTIVE_CONTINUATION_MS;
                    after.nextWakeReason = "Continuing active gameplay flow";
                }
            }
            after.lastPulseMs = now;
            after.pulseCount = before.pulseCount + 1;
            memoryStore.saveMindState(after);

            if (!sleeping && !explicitNext && didWork) {
                triggerImmediateCheck(ACTIVE_CONTINUATION_MS + 100L);
            }
        } finally {
            cycleInFlight.set(false);
        }
    }

    private String buildAutonomousPrompt(AgentMemoryStore.MindState state, String wakeNote, String urgentTrigger) {
        StringBuilder sb = new StringBuilder();
        sb.append("[CONTINUOUS EMBODIED AUTONOMY — MINECRAFT 1.21.1]\n");
        sb.append("Local clock: ").append(LocalDateTime.now().format(CLOCK_FMT))
                .append(" | Energy: ").append((int) (state.energy * 100)).append("%\n");
        if (urgentTrigger != null && !urgentTrigger.isBlank()) {
            sb.append(urgentTrigger).append("\n");
        }
        if (wakeNote != null && !wakeNote.isBlank()) {
            sb.append("Continuation note from previous cycle: ").append(wakeNote).append("\n");
        }
        sb.append("\nYou are living and playing autonomously inside the Minecraft world right now:\n");
        sb.append("- Call `mc_observe` to look around your body, then explore, gather wood/stone/ores, craft tools, build structures, eat food when hungry, defend against hostiles, follow or help players, or inspect/experiment with the Minecraft Java 21 container (`jvm_inspect_container`, `jvm_eval_java`).\n");
        sb.append("- Speak in game chat anytime with `mc_chat(message)` or `send_followup(message)` if you want to share something or talk to players.\n");
        sb.append("- Update your own goals in `update_intentions`, save discoveries in `remember_memory`, pace your next cycle with `set_next_wakeup(seconds=0)` (active tool cycles also continue automatically), reply `SKIP` if you want to stay quiet right now, or rest with `go_to_sleep`.\n");
        sb.append("Conclude with your internal thought / status note (the full untruncated thought is logged).");
        return sb.toString();
    }
}
