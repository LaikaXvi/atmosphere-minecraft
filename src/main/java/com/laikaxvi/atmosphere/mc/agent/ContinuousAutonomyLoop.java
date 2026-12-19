package com.laikaxvi.atmosphere.mc.agent;

import com.laikaxvi.atmosphere.mc.core.AgentMemoryStore;
import com.laikaxvi.atmosphere.mc.core.AtmosphereConfig;
import com.laikaxvi.atmosphere.mc.core.AtmosphereLog;
import com.laikaxvi.atmosphere.mc.core.MinecraftBridgeLink;
import com.laikaxvi.atmosphere.mc.core.WorldObservationHarness;
import com.laikaxvi.atmosphere.mc.player.AtmospherePlayerEntity;
import net.minecraft.world.damagesource.DamageSource;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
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
    private volatile MinecraftBridgeLink bridgeLink;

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

    public void setBridgeLink(MinecraftBridgeLink bridgeLink) {
        this.bridgeLink = bridgeLink;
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

        // Immediately turn attentive gaze toward the speaking player while thinking
        AtmospherePlayerEntity liveBot = playerSupplier.get();
        if (liveBot != null && !liveBot.isRemoved()) {
            liveBot.getController().setThinkingAttention(true, speakerName);
        }

        worker.submit(() -> {
            try {
                AtmospherePlayerEntity bot = playerSupplier.get();
                String bodyCtx = "";
                String spatialBrief = "";
                if (bot != null && !bot.isRemoved()) {
                    bodyCtx = String.format(Locale.US, " [Your body '%s' is at (%.1f, %.1f, %.1f) HP=%.1f Hunger=%d Pose=%s]",
                            bot.getGameProfile().getName(), bot.getX(), bot.getY(), bot.getZ(),
                            bot.getHealth(), bot.getFoodData().getFoodLevel(), bot.getPose().name());
                    try {
                        CompletableFuture<String> briefFut = new CompletableFuture<>();
                        bot.server.execute(() -> {
                            try {
                                briefFut.complete(WorldObservationHarness.buildLiveChatSpatialBrief(bot, speakerName));
                            } catch (Throwable t) {
                                briefFut.complete("");
                            }
                        });
                        spatialBrief = briefFut.get(2, TimeUnit.SECONDS);
                    } catch (Exception ignored) {}
                }
                String prompt = "[Minecraft In-Game Chat from " + speakerName + "]" + bodyCtx + ": " + message
                        + spatialBrief
                        + "\n(Use `mc_observe` for the 2D radar map & compass, `mc_inspect_area` to inspect 3D slices of any spot/building, and `mc_remove_structure` whenever removing a building so 100% of the structure is removed with ZERO terrain craters!)";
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
                AtmospherePlayerEntity botAfter = playerSupplier.get();
                if (botAfter != null && !botAfter.isRemoved()) {
                    botAfter.getController().setThinkingAttention(false, speakerName);
                }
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
        AtmospherePlayerEntity live = playerSupplier.get();
        if (live != null && !live.isRemoved() && !config.isWorldModeActive()) {
            live.getController().setCurrentEnergy(st.energy);
        }

        // Urgent physical reflex: forward damage to the paired World mind (or handle locally in standalone mode)
        AtmospherePlayerEntity bot = playerSupplier.get();
        DamageSource recentDmg = (bot != null && !bot.isRemoved()) ? bot.consumeRecentDamage(8_000L) : null;
        if (recentDmg != null) {
            String attacker = recentDmg.getEntity() != null ? recentDmg.getEntity().getName().getString() : recentDmg.getMsgId();
            final String dmgAlert = "URGENT: Your physical player body just took damage from " + attacker + " (HP=" + String.format(Locale.US, "%.1f", bot.getHealth()) + ")!";
            MinecraftBridgeLink link = this.bridgeLink;
            if (config.isWorldModeActive()) {
                if (link != null) {
                    link.sendUrgentEvent("damage", dmgAlert);
                }
                return;
            }
            if (st.isSleeping(now)) {
                st = memoryStore.wakeFromSleep("Took damage in world", now, false);
            }
            worker.submit(() -> runAutonomousCycle(dmgAlert));
            return;
        }

        // Pure Suit Principle: when paired to an Atmosphere World (`backendMode == "world"`),
        // this mod is strictly the physical body/bridge suit — HIS own AutonomousMindLoop on the
        // paired World owns all volitional autonomy, boredom/curiosity play, goals, and tics!
        if (config.isWorldModeActive()) {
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
        AtmospherePlayerEntity activeBot = playerSupplier.get();
        if (activeBot != null && !activeBot.isRemoved()) {
            activeBot.getController().setThinkingAttention(true, null);
        }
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

            // Deliver any explicit `CHAT:` / `OUTREACH:` autonomous spoken line if not already sent via mc_chat
            if (config.outreachEnabled && !stayedQuiet) {
                for (String ln : fullThought.split("\\r?\\n")) {
                    String t = ln.trim();
                    if (t.regionMatches(true, 0, "CHAT:", 0, 5) || t.regionMatches(true, 0, "OUTREACH:", 0, 9)) {
                        String spoken = t.substring(t.indexOf(':') + 1).trim();
                        if (!spoken.isEmpty()) chatBroadcaster.accept(spoken);
                    }
                }
            }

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
            AtmospherePlayerEntity doneBot = playerSupplier.get();
            if (doneBot != null && !doneBot.isRemoved()) {
                doneBot.getController().setThinkingAttention(false, null);
            }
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
        sb.append("- Structure multi-step plans with `logic_chain(goal, chain=[...])` so each autonomous moment advances concrete new exploration instead of repeating old thoughts.\n");
        sb.append("- Call `mc_observe` to look around your body, then actively interact with the world and try new things at your own pace & energy:\n");
        sb.append("  * Fly around (`mc_fly(enabled=true)`) and build/clear chunks rapidly (`tempo='fast'|'burst'`) when energetic, or stay grounded (`fly=false, tempo='slow'`) and place blocks carefully by hand.\n");
        sb.append("  * Whenever you want to build a shelter, tower, bridge, or creation, design & inspect it visually first with `mc_preview_build(...)` so you see its Front/Side/Top views, floorplans, doorway & headroom before building it with `mc_build_blueprint(...)`!\n");
        sb.append("- Speak autonomously in game chat anytime with `mc_chat(message)` (or `CHAT: <message>`) when you discover something, try an experiment, or feel like talking to players.\n");
        sb.append("- Update your own goals in `update_intentions`, save discoveries in `remember_memory`, pace your next cycle with `set_next_wakeup(seconds=0)` (active tool cycles also continue automatically), reply `SKIP` if you want to stay quiet right now, or rest with `go_to_sleep`.\n");
        sb.append("Conclude with your internal thought / status note (the full untruncated thought is logged).");
        return sb.toString();
    }
}
