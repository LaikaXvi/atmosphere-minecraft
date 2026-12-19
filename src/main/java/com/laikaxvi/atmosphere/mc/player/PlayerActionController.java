package com.laikaxvi.atmosphere.mc.player;

import com.laikaxvi.atmosphere.mc.core.BuildBlueprintVisualizer;
import com.laikaxvi.atmosphere.mc.core.WorldObservationHarness;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Humanized 20-TPS embodied gameplay & sensory controller for {@link AtmospherePlayerEntity}.
 *
 * Key properties:
 *  - Rich proprioception & spatial senses: posture (standing vs sneaking vs pinned 1-block crawl vs suffocating),
 *    6-direction body-adjacent blocks, sky/enclosure/elevation shelter classification, and eye line-of-sight raycast.
 *  - Self-collision & headroom safety: prevents placing solid blocks onto his own head/hitbox (steps aside
 *    naturally or pillar-jumps cleanly when headroom above is clear).
 *  - Sequential 20-TPS physical action queue: executes world actions gradually one at a time across real ticks
 *    (walking into reach, smooth head turning, progressive block-crack mining 0..9, visible item equip + swing,
 *    real eating duration, melee swing timing) instead of freezing and bursting in 1 tick.
 *  - Lifelike attentive gaze while thinking or idle: looks toward speakers, nearby players, or world landmarks
 *    with smooth angular interpolation instead of staring rigidly into the distance.
 */
public final class PlayerActionController {

    private interface EmbodiedTask {
        /** Runs one 20-TPS tick on the MinecraftServer thread. Returns true when finished. */
        boolean tick();
        String description();
        void cancel(String reason);
    }

    private final AtmospherePlayerEntity self;
    private final ConcurrentLinkedDeque<EmbodiedTask> taskQueue = new ConcurrentLinkedDeque<>();
    private volatile EmbodiedTask currentTask = null;

    // Background continuous locomotion (used when following a player or continuing a long trek)
    private volatile Vec3 moveTarget = null;
    private volatile boolean sprint = false;
    private volatile String followPlayerName = null;
    private volatile double followStopDistance = 3.0;
    private volatile int stuckTicks = 0;
    private volatile Vec3 lastTickPos = null;

    // Smooth humanized head/body gaze interpolation
    private volatile float desiredYaw = 0.0F;
    private volatile float desiredPitch = 0.0F;
    private volatile float gazeSpeedDegPerTick = 18.0F;
    private volatile boolean hasGazeTarget = false;

    // Attentive presence while LLM is thinking or standing idle
    private volatile boolean thinkingActive = false;
    private volatile String attentionPlayerName = null;
    private volatile long attentionUntilMs = 0L;
    private int nextAmbientGlanceTick = 30;
    private float ambientYawOffset = 0.0F;
    private float ambientPitchOffset = 0.0F;

    // Self-chosen flight freedom & live energy-scaled tempo
    private volatile boolean flyingEnabled = false;
    private volatile double currentEnergy = 1.0; // 0.05..1.00 (synced from Android / local MindState)
    private volatile String preferredTempo = "auto"; // slow | normal | fast | burst | auto
    private volatile BuildBlueprintVisualizer.CompiledBlueprint activeHologram = null;
    private volatile int hologramTicksRemaining = 0;

    public record TempoProfile(
            String mode,
            int blocksPerBeat,
            int ticksBetweenBeats,
            double groundSpeed,
            double flightSpeed,
            double reachMeters
    ) {}

    public PlayerActionController(AtmospherePlayerEntity self) {
        this.self = self;
        this.desiredYaw = self.getYRot();
        this.desiredPitch = self.getXRot();
    }

    /** Marks that the agent is actively thinking/responding ( optionally focusing gaze on a speaking player ). */
    public void setThinkingAttention(boolean thinking, String speakerName) {
        this.thinkingActive = thinking;
        if (speakerName != null && !speakerName.isBlank()) {
            this.attentionPlayerName = speakerName.trim();
            this.attentionUntilMs = System.currentTimeMillis() + (thinking ? 25_000L : 10_000L);
        } else if (!thinking && System.currentTimeMillis() > this.attentionUntilMs) {
            this.attentionPlayerName = null;
        }
    }

    public boolean isFlyingEnabled() {
        return flyingEnabled;
    }

    public void setCurrentEnergy(double energy) {
        if (!Double.isNaN(energy) && energy > 0.0) {
            this.currentEnergy = Math.max(0.05, Math.min(1.0, energy));
        }
    }

    public double getCurrentEnergy() {
        return currentEnergy;
    }

    public void setPreferredTempo(String tempo) {
        if (tempo != null && !tempo.isBlank()) {
            this.preferredTempo = tempo.trim().toLowerCase(Locale.ROOT);
        }
    }

    public String getPreferredTempo() {
        return preferredTempo;
    }

    /**
     * Enables or disables 3D flight freely so the agent can hover/fly around large builds or land
     * on the ground and walk slowly on foot whenever he chooses.
     */
    public String setFlightMode(boolean enable, Double liftOffset) {
        this.flyingEnabled = enable;
        self.getAbilities().mayfly = enable || self.gameMode.getGameModeForPlayer().isCreative();
        self.getAbilities().flying = enable;
        self.setNoGravity(enable);
        self.fallDistance = 0.0F;
        self.onUpdateAbilities();
        if (enable) {
            double lift = (liftOffset != null && liftOffset > 0.0) ? Math.min(32.0, liftOffset) : (self.onGround() ? 1.6 : 0.0);
            if (lift > 0.0) {
                moveTo(self.getX(), self.getY() + lift, self.getZ(), true);
            } else {
                self.setDeltaMovement(0.0, 0.0, 0.0);
            }
            return String.format(Locale.US, "Flight ENABLED (energy=%d%%, tempo=%s) — hovering at (%.1f, %.1f, %.1f).",
                    (int) Math.round(currentEnergy * 100), preferredTempo, self.getX(), self.getY(), self.getZ());
        } else {
            Vec3 dm = self.getDeltaMovement();
            self.setDeltaMovement(dm.x * 0.3, Math.min(0.0, dm.y), dm.z * 0.3);
            return String.format(Locale.US, "Flight DISABLED — landed / returning to ground physics at (%.1f, %.1f, %.1f).",
                    self.getX(), self.getY(), self.getZ());
        }
    }

    /**
     * Computes dynamic chunk size, tick cadence, movement velocity, and reach based on both the
     * agent's own chosen `tempo` AND his live `currentEnergy` (`0.05..1.00`).
     */
    public TempoProfile resolveTempoProfile(String requestedTempo, int totalItems, boolean isFlyingNow) {
        String mode = (requestedTempo == null || requestedTempo.isBlank())
                ? preferredTempo
                : requestedTempo.trim().toLowerCase(Locale.ROOT);
        double e = Math.max(0.08, Math.min(1.0, currentEnergy));

        return switch (mode) {
            case "slow", "hand", "careful", "gentle" -> new TempoProfile(
                    "slow",
                    1,
                    Math.max(6, (int) Math.round(12.0 - 4.0 * e)),
                    0.14 + 0.05 * e,
                    0.28 + 0.14 * e,
                    Double.POSITIVE_INFINITY
            );
            case "normal", "steady" -> new TempoProfile(
                    "normal",
                    Math.max(1, (int) Math.round(1.0 + 3.0 * e)),
                    Math.max(2, (int) Math.round(5.0 - 2.0 * e)),
                    0.19 + 0.09 * e,
                    0.42 + 0.25 * e,
                    Double.POSITIVE_INFINITY
            );
            case "fast", "rapid" -> new TempoProfile(
                    "fast",
                    Math.max(2, (int) Math.round(4.0 + 14.0 * e)),
                    e >= 0.45 ? 1 : 2,
                    0.24 + 0.14 * e,
                    0.55 + 0.38 * e,
                    Double.POSITIVE_INFINITY
            );
            case "burst", "blitz", "max" -> new TempoProfile(
                    "burst",
                    Math.max(3, (int) Math.round(6.0 + 30.0 * e)),
                    e >= 0.35 ? 1 : 2,
                    0.26 + 0.16 * e,
                    0.60 + 0.45 * e,
                    Double.POSITIVE_INFINITY
            );
            default -> {
                // "auto": adapts organically to his live energy + whether he's doing a big multi-block build!
                int chunk;
                int delay;
                if (e >= 0.72) {
                    chunk = totalItems >= 25 ? (isFlyingNow ? 18 : 10) : (totalItems >= 6 ? 5 : 2);
                    delay = totalItems >= 15 ? 1 : 2;
                } else if (e >= 0.38) {
                    chunk = totalItems >= 25 ? 6 : 2;
                    delay = 3;
                } else {
                    chunk = 1;
                    delay = 7;
                }
                yield new TempoProfile(
                        "auto",
                        chunk,
                        delay,
                        0.16 + 0.14 * e,
                        0.36 + 0.48 * e,
                        Double.POSITIVE_INFINITY
                );
            }
        };
    }

    public void showBlueprintHologram(BuildBlueprintVisualizer.CompiledBlueprint bp) {
        this.activeHologram = bp;
        this.hologramTicksRemaining = 120; // 6 seconds of shimmering particle preview
    }

    private void tickBlueprintHologram() {
        int rem = this.hologramTicksRemaining;
        BuildBlueprintVisualizer.CompiledBlueprint bp = this.activeHologram;
        if (rem <= 0 || bp == null) return;
        this.hologramTicksRemaining = rem - 1;
        if (rem % 20 != 0) return;

        ServerLevel level = self.serverLevel();
        int emitted = 0;
        int stride = bp.totalBlocks() > 140 ? 2 : 1;
        for (int y = 0; y < bp.sizeY && emitted < 180; y += stride) {
            for (int z = 0; z < bp.sizeZ && emitted < 180; z += stride) {
                for (int x = 0; x < bp.sizeX && emitted < 180; x += stride) {
                    String b = bp.grid[y][z][x];
                    if (BuildBlueprintVisualizer.isAir(b)) continue;
                    boolean edge = x == 0 || x == bp.sizeX - 1 || z == 0 || z == bp.sizeZ - 1 || y == 0 || y == bp.sizeY - 1;
                    if (!edge) continue;
                    level.sendParticles(
                            ParticleTypes.END_ROD,
                            bp.originX + x + 0.5,
                            bp.originY + y + 0.5,
                            bp.originZ + z + 0.5,
                            1, 0.02, 0.02, 0.02, 0.0
                    );
                    emitted++;
                }
            }
        }
    }

    public BuildBlueprintVisualizer.WorldTerrainProbe createTerrainProbe() {
        ServerLevel level = self.serverLevel();
        Map<String, Integer> invCounts = new LinkedHashMap<>();
        Inventory inv = self.getInventory();
        for (int i = 0; i < inv.items.size(); i++) {
            ItemStack st = inv.items.get(i);
            if (!st.isEmpty()) {
                invCounts.merge(BuiltInRegistries.ITEM.getKey(st.getItem()).getPath(), st.getCount(), Integer::sum);
            }
        }
        boolean creative = self.getAbilities().instabuild || self.gameMode.getGameModeForPlayer().isCreative();
        return new BuildBlueprintVisualizer.WorldTerrainProbe() {
            @Override
            public boolean isReplaceableAt(int x, int y, int z) {
                BlockState st = level.getBlockState(new BlockPos(x, y, z));
                return st.isAir() || st.canBeReplaced();
            }

            @Override
            public boolean isSolidSupportAt(int x, int y, int z) {
                BlockPos pos = new BlockPos(x, y, z);
                BlockState st = level.getBlockState(pos);
                return !st.isAir() && !st.getCollisionShape(level, pos).isEmpty();
            }

            @Override
            public boolean hasEntityObstruction(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
                AABB box = new AABB(minX, minY, minZ, maxX + 1, maxY + 1, maxZ + 1);
                return !level.getEntities(self, box, e -> e instanceof LivingEntity && !e.isSpectator()).isEmpty();
            }

            @Override
            public Map<String, Integer> inventoryCounts() {
                return invCounts;
            }

            @Override
            public boolean isCreativeMode() {
                return creative;
            }
        };
    }

    public String activeActivitySummary() {
        EmbodiedTask task = this.currentTask;
        if (task != null) {
            int queued = taskQueue.size();
            return task.description() + (queued > 0 ? " (+" + queued + " queued)" : "");
        }
        if (followPlayerName != null) return "Following " + followPlayerName;
        Vec3 t = moveTarget;
        if (t != null) return String.format(Locale.US, "Walking to (%.1f, %.1f, %.1f)", t.x, t.y, t.z);
        if (thinkingActive) return "Observing & thinking";
        return "Standing ready";
    }

    public void stopMovement() {
        this.moveTarget = null;
        this.followPlayerName = null;
        this.sprint = false;
        this.self.setSprinting(false);
        EmbodiedTask cur = this.currentTask;
        this.currentTask = null;
        if (cur != null) cur.cancel("Stopped movement.");
        EmbodiedTask q;
        while ((q = taskQueue.pollFirst()) != null) {
            q.cancel("Stopped movement.");
        }
    }

    /** Immediate background walk setter (also callable by JVM eval scripts). */
    public void moveTo(double x, double y, double z, boolean sprint) {
        this.followPlayerName = null;
        this.moveTarget = new Vec3(x, y, z);
        this.sprint = sprint;
        this.stuckTicks = 0;
    }

    /**
     * Enqueues a humanized walk task that walks smoothly across ticks until arriving (or up to ~10s
     * for very long distances, continuing seamlessly in the background).
     */
    public CompletableFuture<String> enqueueMoveTo(double x, double y, double z, boolean wantSprint) {
        return enqueueMoveTo(x, y, z, wantSprint, null, null);
    }

    public CompletableFuture<String> enqueueMoveTo(double x, double y, double z, boolean wantSprint, Boolean flyOpt, String tempoOpt) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        taskQueue.addLast(new EmbodiedTask() {
            private int ticks = 0;
            private final Vec3 dest = new Vec3(x, y, z);

            @Override
            public boolean tick() {
                if (ticks == 0) {
                    if (flyOpt != null && flyOpt != flyingEnabled) {
                        setFlightMode(flyOpt, null);
                    }
                    if (tempoOpt != null && !tempoOpt.isBlank()) {
                        setPreferredTempo(tempoOpt);
                    }
                    followPlayerName = null;
                    moveTarget = null;
                    stuckTicks = 0;
                }
                ticks++;
                double dx = dest.x - self.getX();
                double dy = dest.y - self.getY();
                double dz = dest.z - self.getZ();
                double horiz = Math.sqrt(dx * dx + dz * dz);
                boolean arrived = flyingEnabled
                        ? (Math.sqrt(dx * dx + dy * dy + dz * dz) <= 0.95)
                        : (horiz <= 0.85 && Math.abs(dy) <= 2.4);
                if (arrived) {
                    self.setSprinting(false);
                    if (flyingEnabled) self.setDeltaMovement(0.0, 0.0, 0.0);
                    fut.complete(String.format(Locale.US, "%s to (%.1f, %.1f, %.1f).",
                            flyingEnabled ? "Flew" : "Arrived", self.getX(), self.getY(), self.getZ()));
                    return true;
                }
                stepToward(dest, wantSprint && horiz > 2.0);
                if (ticks >= 180) {
                    moveTo(dest.x, dest.y, dest.z, wantSprint);
                    fut.complete(String.format(Locale.US,
                            "%s to (%.1f, %.1f, %.1f) — %.1fm remaining toward (%.1f, %.1f, %.1f), continuing.",
                            flyingEnabled ? "Flying" : "Walked",
                            self.getX(), self.getY(), self.getZ(), horiz, dest.x, dest.y, dest.z));
                    return true;
                }
                return false;
            }

            @Override
            public String description() {
                return String.format(Locale.US, "%s to (%.0f, %.0f, %.0f)", flyingEnabled ? "Flying" : "Walking", x, y, z);
            }

            @Override
            public void cancel(String reason) {
                fut.complete(reason);
            }
        });
        return fut;
    }

    public String followPlayer(String playerName, double stopDistance) {
        ServerPlayer target = findOtherPlayer(playerName);
        if (target == null) {
            return "Player '" + playerName + "' not found online.";
        }
        this.followPlayerName = target.getGameProfile().getName();
        this.followStopDistance = Math.max(1.8, Math.min(16.0, stopDistance));
        this.moveTarget = null;
        this.sprint = true;
        this.attentionPlayerName = this.followPlayerName;
        this.attentionUntilMs = System.currentTimeMillis() + 30_000L;
        return "Now following " + this.followPlayerName + " (keeping ~" + String.format(Locale.US, "%.1fm", this.followStopDistance) + " distance).";
    }

    /**
     * Main 20-TPS server-thread tick:
     *  1. Auto-escapes 1-block crawl traps if an adjacent 2-block-tall open space is right beside him
     *  2. Advances at most ONE active {@link EmbodiedTask} sequentially
     *  3. Otherwise runs background player-following / trek movement & lifelike ambient gaze
     *  4. Smoothly interpolates head & body angles every tick
     */
    public void tick() {
        tickBlueprintHologram();

        // 1. Sequential / chunked physical action queue (energy-scaled speed & flight freedom)
        if (currentTask == null) {
            currentTask = taskQueue.pollFirst();
        }
        if (currentTask != null) {
            try {
                if (currentTask.tick()) {
                    currentTask = null;
                }
            } catch (Throwable t) {
                currentTask.cancel("Action interrupted: " + t.getMessage());
                currentTask = null;
            }
            applySmoothGazeTick();
            return;
        }

        // 2. Reflexive unpin if accidentally forced into a dry 1-block crawl with open air 1 step beside him
        if (isPinnedInDryCrawl() && self.tickCount % 10 == 0) {
            BlockPos escape = findAdjacentTwoBlockStandableSpot(self.blockPosition());
            if (escape != null) {
                moveTarget = new Vec3(escape.getX() + 0.5, escape.getY(), escape.getZ() + 0.5);
                sprint = false;
            }
        }

        // 3. Background follow / long-distance walk
        String follow = this.followPlayerName;
        Vec3 target = this.moveTarget;
        if (follow != null) {
            ServerPlayer p = findOtherPlayer(follow);
            if (p != null && p.serverLevel() == self.serverLevel()) {
                double dist = self.distanceTo(p);
                aimGazeAt(p.getX(), p.getEyeY(), p.getZ(), 16.0F);
                if (dist > 36.0) {
                    self.teleportTo(p.serverLevel(), p.getX() + 1.5, p.getY(), p.getZ() + 1.5, self.getYRot(), self.getXRot());
                } else if (dist > followStopDistance) {
                    stepToward(p.position(), dist > followStopDistance + 3.5);
                } else {
                    self.setSprinting(false);
                }
                applySmoothGazeTick();
                return;
            }
        }

        if (target != null) {
            double dx = target.x - self.getX();
            double dz = target.z - self.getZ();
            double horizSq = dx * dx + dz * dz;
            if (horizSq <= 0.70 * 0.70 && Math.abs(target.y - self.getY()) <= 2.2) {
                this.moveTarget = null;
                this.self.setSprinting(false);
            } else {
                stepToward(target, sprint);
                applySmoothGazeTick();
                return;
            }
        }

        // 4. Lifelike attentive or ambient gaze when standing/thinking (no 1000-yard mannequin stare!)
        updateAmbientHumanGaze();
        applySmoothGazeTick();
    }

    private void updateAmbientHumanGaze() {
        long now = System.currentTimeMillis();
        ThreadLocalRandom rng = ThreadLocalRandom.current();

        // Micro-drift every ~2s so gaze feels alive and breathing rather than robotic
        if (self.tickCount >= nextAmbientGlanceTick) {
            nextAmbientGlanceTick = self.tickCount + rng.nextInt(38, 86);
            ambientYawOffset = (float) rng.nextDouble(-14.0, 14.0);
            ambientPitchOffset = (float) rng.nextDouble(-6.0, 7.0);

            // If nobody recently spoke, pick a natural nearby point of interest or calm horizon scan
            if (attentionPlayerName == null || now > attentionUntilMs) {
                ServerPlayer nearPlayer = findNearestPlayerWithin(9.0);
                if (nearPlayer != null && rng.nextDouble() < 0.68) {
                    aimGazeAt(nearPlayer.getX(), nearPlayer.getEyeY(), nearPlayer.getZ(), 9.0F);
                    desiredYaw = Mth.wrapDegrees(desiredYaw + ambientYawOffset * 0.5F);
                    desiredPitch = Mth.clamp(desiredPitch + ambientPitchOffset * 0.5F, -45.0F, 45.0F);
                    return;
                }
                List<Entity> liveNearby = self.serverLevel().getEntities(
                        self,
                        self.getBoundingBox().inflate(10.0),
                        e -> e instanceof LivingEntity && e.isAlive()
                );
                if (!liveNearby.isEmpty() && rng.nextDouble() < 0.55) {
                    Entity pick = liveNearby.get(rng.nextInt(liveNearby.size()));
                    aimGazeAt(pick.getX(), pick.getEyeY(), pick.getZ(), 8.5F);
                    return;
                }
                // Gentle natural head shift around current facing direction
                desiredYaw = Mth.wrapDegrees(self.getYRot() + (float) rng.nextDouble(-42.0, 42.0));
                desiredPitch = Mth.clamp((float) rng.nextDouble(-10.0, 14.0), -35.0F, 35.0F);
                gazeSpeedDegPerTick = 6.5F;
                hasGazeTarget = true;
                return;
            }
        }

        // Track speaking / attended player smoothly while thinking or conversing
        if (attentionPlayerName != null && now <= attentionUntilMs) {
            ServerPlayer speaker = findOtherPlayer(attentionPlayerName);
            if (speaker != null && speaker.serverLevel() == self.serverLevel() && self.distanceTo(speaker) <= 18.0) {
                aimGazeAt(speaker.getX(), speaker.getEyeY() - 0.08, speaker.getZ(), thinkingActive ? 13.0F : 9.5F);
                desiredYaw = Mth.wrapDegrees(desiredYaw + ambientYawOffset * 0.35F);
                desiredPitch = Mth.clamp(desiredPitch + ambientPitchOffset * 0.35F, -55.0F, 55.0F);
            }
        }
    }

    private ServerPlayer findNearestPlayerWithin(double maxDist) {
        ServerPlayer best = null;
        double bestDistSq = maxDist * maxDist;
        for (ServerPlayer p : self.server.getPlayerList().getPlayers()) {
            if (p == self || p.serverLevel() != self.serverLevel() || p.isSpectator()) continue;
            double dSq = self.distanceToSqr(p);
            if (dSq <= bestDistSq) {
                bestDistSq = dSq;
                best = p;
            }
        }
        return best;
    }

    public void aimGazeAt(double tx, double ty, double tz, float speedDegPerTick) {
        double dx = tx - self.getX();
        double dy = ty - self.getEyeY();
        double dz = tz - self.getZ();
        double horiz = Math.sqrt(dx * dx + dz * dz);
        this.desiredYaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F;
        this.desiredPitch = Mth.clamp((float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI))), -88.0F, 88.0F);
        this.gazeSpeedDegPerTick = Math.max(3.0F, speedDegPerTick);
        this.hasGazeTarget = true;
    }

    public void lookAt(double tx, double ty, double tz) {
        aimGazeAt(tx, ty, tz, 24.0F);
    }

    private boolean isAimAligned(float toleranceDeg) {
        if (!hasGazeTarget) return true;
        float dYaw = Math.abs(Mth.wrapDegrees(desiredYaw - self.getYRot()));
        float dPitch = Math.abs(desiredPitch - self.getXRot());
        return dYaw <= toleranceDeg && dPitch <= toleranceDeg;
    }

    private void applySmoothGazeTick() {
        if (!hasGazeTarget) return;
        float curYaw = self.getYRot();
        float curPitch = self.getXRot();
        float diffYaw = Mth.wrapDegrees(desiredYaw - curYaw);
        float diffPitch = desiredPitch - curPitch;

        // Smooth proportional-clamped turn so large turns decelerate naturally into the target
        float maxStep = gazeSpeedDegPerTick;
        float stepYaw = Mth.clamp(diffYaw * 0.45F, -maxStep, maxStep);
        if (Math.abs(diffYaw) <= 1.2F) stepYaw = diffYaw;
        float stepPitch = Mth.clamp(diffPitch * 0.45F, -maxStep * 0.75F, maxStep * 0.75F);
        if (Math.abs(diffPitch) <= 1.0F) stepPitch = diffPitch;

        float nextYaw = Mth.wrapDegrees(curYaw + stepYaw);
        float nextPitch = Mth.clamp(curPitch + stepPitch, -89.0F, 89.0F);

        self.setYRot(nextYaw);
        self.setXRot(nextPitch);
        self.setYHeadRot(nextYaw);
        // Body trails head slightly until head turns > 32 deg, just like vanilla player animation
        float bodyDiff = Mth.wrapDegrees(nextYaw - self.yBodyRot);
        if (Math.abs(bodyDiff) > 28.0F) {
            self.setYBodyRot(Mth.wrapDegrees(self.yBodyRot + Mth.clamp(bodyDiff * 0.35F, -18.0F, 18.0F)));
        } else {
            self.setYBodyRot(Mth.wrapDegrees(self.yBodyRot + bodyDiff * 0.18F));
        }
    }

    private void stepToward(Vec3 target, boolean wantSprint) {
        aimGazeAt(target.x, target.y + (flyingEnabled ? 0.5 : 1.1), target.z, 22.0F);
        double dx = target.x - self.getX();
        double dy = target.y - self.getY();
        double dz = target.z - self.getZ();

        TempoProfile tp = resolveTempoProfile(preferredTempo, 1, flyingEnabled);

        // 3D Aerial Flight Mode
        if (flyingEnabled) {
            self.setNoGravity(true);
            self.getAbilities().mayfly = true;
            self.getAbilities().flying = true;
            self.fallDistance = 0.0F;
            double dist3d = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (dist3d < 1.0e-4) {
                self.setDeltaMovement(0.0, 0.0, 0.0);
                return;
            }
            double flySpd = wantSprint ? tp.flightSpeed() : Math.max(0.22, tp.flightSpeed() * 0.65);
            double step = Math.min(flySpd, dist3d);
            Vec3 motion = new Vec3((dx / dist3d) * step, (dy / dist3d) * step, (dz / dist3d) * step);
            self.setDeltaMovement(motion);
            self.move(MoverType.SELF, motion);
            return;
        }

        self.setNoGravity(false);
        double horiz = Math.sqrt(dx * dx + dz * dz);
        if (horiz < 1.0e-4) return;

        double speed = wantSprint ? tp.groundSpeed() : Math.max(0.13, tp.groundSpeed() * 0.72);
        self.setSprinting(wantSprint);

        if (self.isInWater() || self.isInLava()) {
            Vec3 dm = self.getDeltaMovement();
            self.setDeltaMovement(dm.x + (dx / horiz) * 0.08, 0.14, dm.z + (dz / horiz) * 0.08);
        }

        Vec3 currentPos = self.position();
        if (lastTickPos != null && currentPos.distanceToSqr(lastTickPos) < 0.0015) {
            stuckTicks++;
            if (self.onGround()) {
                self.jumpFromGround();
            }
            if (stuckTicks > 75) {
                if (this.followPlayerName == null) {
                    this.moveTarget = null;
                }
                stuckTicks = 0;
                return;
            }
        } else {
            stuckTicks = 0;
        }
        lastTickPos = currentPos;

        BlockPos frontFeet = BlockPos.containing(
                self.getX() + (dx / horiz) * 0.85,
                self.getY(),
                self.getZ() + (dz / horiz) * 0.85
        );
        if (self.onGround() && !isPassable(frontFeet) && isPassable(frontFeet.above()) && isPassable(frontFeet.above(2))) {
            self.jumpFromGround();
        }

        Vec3 vel = self.getDeltaMovement();
        double stepX = (dx / horiz) * Math.min(speed, horiz);
        double stepZ = (dz / horiz) * Math.min(speed, horiz);
        self.move(MoverType.SELF, new Vec3(stepX, vel.y, stepZ));
    }

    private boolean isPassable(BlockPos pos) {
        BlockState st = self.serverLevel().getBlockState(pos);
        return st.isAir() || st.getCollisionShape(self.serverLevel(), pos).isEmpty();
    }

    private boolean isPinnedInDryCrawl() {
        if (self.isInWater() || self.isUnderWater()) return false;
        if (self.getPose() == Pose.SWIMMING) return true;
        BlockPos feet = self.blockPosition();
        return isPassable(feet) && !isPassable(feet.above());
    }

    private BlockPos findAdjacentTwoBlockStandableSpot(BlockPos origin) {
        ServerLevel level = self.serverLevel();
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos cand = origin.relative(dir);
            if (isPassable(cand) && isPassable(cand.above()) && !isPassable(cand.below())) {
                if (level.noCollision(self, new AABB(cand.getX() + 0.2, cand.getY(), cand.getZ() + 0.2,
                        cand.getX() + 0.8, cand.getY() + 1.8, cand.getZ() + 0.8))) {
                    return cand;
                }
            }
        }
        return null;
    }

    private ServerPlayer findOtherPlayer(String query) {
        List<ServerPlayer> list = self.server.getPlayerList().getPlayers();
        if (query != null && !query.isBlank()) {
            for (ServerPlayer p : list) {
                if (p != self && p.getGameProfile().getName().equalsIgnoreCase(query.trim())) {
                    return p;
                }
            }
            for (ServerPlayer p : list) {
                if (p != self && p.getGameProfile().getName().toLowerCase(Locale.ROOT).contains(query.trim().toLowerCase(Locale.ROOT))) {
                    return p;
                }
            }
        }
        for (ServerPlayer p : list) {
            if (p != self) return p;
        }
        return null;
    }

    // =========================================================================
    // RICH EMBODIED SENSES & PROPRIOCEPTION
    // =========================================================================

    public String observeSurroundings(int radius) {
        int r = Math.max(4, Math.min(32, radius));
        ServerLevel level = self.serverLevel();
        BlockPos center = self.blockPosition();
        StringBuilder sb = new StringBuilder();

        long dayTime = level.getDayTime() % 24000L;
        String phaseOfDay = dayTime < 6000 ? "Morning" : (dayTime < 12000 ? "Afternoon" : (dayTime < 13800 ? "Dusk" : "Night"));
        String weather = level.isThundering() ? "Thunderstorm" : (level.isRaining() ? "Raining" : "Clear");
        String biome = level.getBiome(center).unwrapKey().map(k -> k.location().toString()).orElse("unknown");

        sb.append("=== Embodied Player State & Proprioception ===\n");
        sb.append(String.format(Locale.US, "Name: %s | Pos: (%.1f, %.1f, %.1f) | FeetBlock: [%d, %d, %d] | Facing: %s (%.0f°, pitch %.0f°)\n",
                self.getGameProfile().getName(), self.getX(), self.getY(), self.getZ(),
                center.getX(), center.getY(), center.getZ(), cardinalFacing(self.getYRot()), self.getYRot(), self.getXRot()));
        sb.append(String.format(Locale.US, "Dimension: %s | Biome: %s | Time: %s (%d) | Weather: %s\n",
                level.dimension().location(), biome, phaseOfDay, dayTime, weather));
        sb.append(String.format(Locale.US, "Health: %.1f/%.1f | Hunger: %d/20 | Energy: %d%% | Flight: %s | Tempo: %s | Activity: %s\n",
                self.getHealth(), self.getMaxHealth(), self.getFoodData().getFoodLevel(),
                (int) Math.round(currentEnergy * 100), flyingEnabled ? "FLYING (3D aerial)" : "GROUNDED (on foot)",
                preferredTempo, activeActivitySummary()));

        // 1. Body Posture, Headroom & Suffocation / Crawl Proprioception
        BlockPos belowPos = center.below();
        BlockPos headPos = center.above();
        BlockPos aboveHeadPos = center.above(2);
        String groundBlock = blockShortId(level, belowPos);
        String feetBlock = blockShortId(level, center);
        String headBlock = blockShortId(level, headPos);
        String overheadBlock = blockShortId(level, aboveHeadPos);

        int headroom = 0;
        BlockPos ceilingPos = null;
        for (int dy = 0; dy <= 10; dy++) {
            BlockPos probe = center.above(dy);
            if (!isPassable(probe)) {
                ceilingPos = probe;
                break;
            }
            headroom++;
        }
        String headroomDesc = ceilingPos == null
                ? "10+ blocks clear above"
                : (headroom + " block(s) clear (ceiling=" + blockShortId(level, ceilingPos) + " at [" + ceilingPos.toShortString() + "])");

        Pose pose = self.getPose();
        boolean dryCrawl = isPinnedInDryCrawl();
        boolean suffocating = self.isInWall();
        String postureDesc;
        if (suffocating) {
            postureDesc = "SUFFOCATING INSIDE SOLID BLOCK (" + headBlock + " at [" + headPos.toShortString() + "])";
        } else if (dryCrawl) {
            postureDesc = "CRAWLING / PINNED PRONE UNDER 1-BLOCK BLOCKAGE (" + headBlock + " at [" + headPos.toShortString() + "])";
        } else if (self.isInWater()) {
            postureDesc = "SWIMMING IN WATER";
        } else {
            postureDesc = pose.name();
        }
        sb.append("Posture: ").append(postureDesc).append(" | Headroom: ").append(headroomDesc).append('\n');
        if (suffocating || dryCrawl) {
            sb.append("⚠ PHYSICAL BODY ALERT: You are NOT standing comfortably in a room — a block (")
                    .append(headBlock).append(" at [").append(headPos.getX()).append(", ").append(headPos.getY()).append(", ").append(headPos.getZ())
                    .append("]) is pressing directly down on your head height, forcing your character to crawl flat on the ground! ")
                    .append("Mine [").append(headPos.getX()).append(", ").append(headPos.getY()).append(", ").append(headPos.getZ())
                    .append("] or move to open 2-block-tall air to stand up.\n");
        }

        // 2. True Shelter / Sky / Underground Awareness
        int surfaceY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, center.getX(), center.getZ());
        int depthBelowSurface = surfaceY - center.getY();
        boolean canSeeSky = level.canSeeSky(headPos);
        int skyLight = level.getBrightness(LightLayer.SKY, headPos);
        int blockLight = level.getBrightness(LightLayer.BLOCK, headPos);

        int enclosedSides = 0;
        List<String> cardinalTouch = new ArrayList<>();
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos adjFeet = center.relative(dir);
            BlockPos adjHead = headPos.relative(dir);
            boolean immediateClear = isPassable(adjFeet) && isPassable(adjHead);
            if (immediateClear) {
                cardinalTouch.add(dir.getName() + "=open");
            } else {
                String blocker = !isPassable(adjHead) ? blockShortId(level, adjHead) + "(head)" : blockShortId(level, adjFeet) + "(feet)";
                cardinalTouch.add(dir.getName() + "=blocked(" + blocker + ")");
            }
            boolean wallWithin4 = false;
            for (int d = 1; d <= 4; d++) {
                if (!isPassable(center.relative(dir, d)) && !isPassable(headPos.relative(dir, d))) {
                    wallWithin4 = true;
                    break;
                }
            }
            if (wallWithin4) enclosedSides++;
        }

        String envClass;
        if (canSeeSky) {
            envClass = String.format(Locale.US, "Outdoors under open sky (surface Y=%d, skyLight=%d, enclosed sides=%d/4)",
                    surfaceY, skyLight, enclosedSides);
        } else if (depthBelowSurface <= 5 && enclosedSides <= 2) {
            String over = ceilingPos != null ? (blockShortId(level, ceilingPos) + " at [" + ceilingPos.toShortString() + "]") : headBlock;
            envClass = String.format(Locale.US,
                    "Outdoors on the surface beneath an isolated overhead block/overhang (%s), open air on %d/4 sides — NOT inside an enclosed shelter or underground",
                    over, 4 - enclosedSides);
        } else if (depthBelowSurface <= 6 && enclosedSides >= 3) {
            envClass = String.format(Locale.US, "Inside an enclosed surface room/shelter (walls=%d/4, skyLight=%d, blockLight=%d)",
                    enclosedSides, skyLight, blockLight);
        } else {
            envClass = String.format(Locale.US, "Underground (%d blocks below surface Y=%d, skyLight=%d, blockLight=%d%s)",
                    depthBelowSurface, surfaceY, skyLight, blockLight, blockLight < 7 ? " — dark" : " — lit");
        }
        sb.append("Environment: ").append(envClass).append('\n');
        sb.append(String.format(Locale.US, "Immediate Body Space: Ground=%s | Feet=%s | Head=%s | Overhead(+2)=%s | Sides: %s\n",
                groundBlock, feetBlock, headBlock, overheadBlock, String.join(", ", cardinalTouch)));

        // 3. Direct Eye Line-of-Sight Raycast
        Vec3 eye = self.getEyePosition();
        Vec3 look = self.getViewVector(1.0F);
        BlockHitResult sightHit = level.clip(new ClipContext(eye, eye.add(look.scale(7.0)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, self));
        if (sightHit.getType() == HitResult.Type.BLOCK) {
            BlockPos hp = sightHit.getBlockPos();
            double d = Math.sqrt(eye.distanceToSqr(Vec3.atCenterOf(hp)));
            sb.append(String.format(Locale.US, "Line of Sight: Looking at %s at [%d, %d, %d] (%.1fm away, %s face)\n",
                    blockShortId(level, hp), hp.getX(), hp.getY(), hp.getZ(), d, sightHit.getDirection().getName()));
        } else {
            sb.append("Line of Sight: Open air / sky ahead (> 7m clear)\n");
        }

        // 4. Equipment & Inventory
        sb.append("MainHand: ").append(describeStack(self.getMainHandItem()))
                .append(" | OffHand: ").append(describeStack(self.getOffhandItem())).append('\n');
        Map<String, Integer> invCounts = new LinkedHashMap<>();
        Inventory inv = self.getInventory();
        for (int i = 0; i < inv.items.size(); i++) {
            ItemStack st = inv.items.get(i);
            if (!st.isEmpty()) {
                String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
                invCounts.merge(id, st.getCount(), Integer::sum);
            }
        }
        sb.append("Inventory: ");
        if (invCounts.isEmpty()) {
            sb.append("(empty)\n");
        } else {
            List<String> parts = new ArrayList<>();
            for (var e : invCounts.entrySet()) parts.add(e.getKey() + " x" + e.getValue());
            sb.append(String.join(", ", parts)).append('\n');
        }

        // 5. Nearby Players
        AABB box = self.getBoundingBox().inflate(Math.max(r, 32));
        List<ServerPlayer> players = level.getEntitiesOfClass(ServerPlayer.class, box, p -> p != self);
        if (!players.isEmpty()) {
            sb.append("Nearby Players:\n");
            for (ServerPlayer p : players) {
                sb.append(String.format(Locale.US, "  - %s at (%.1f, %.1f, %.1f), dist=%.1fm, hp=%.1f, holding=%s\n",
                        p.getGameProfile().getName(), p.getX(), p.getY(), p.getZ(),
                        self.distanceTo(p), p.getHealth(), describeStack(p.getMainHandItem())));
            }
        }

        // 6. Nearby Living Entities & Dropped Items
        AABB entityBox = self.getBoundingBox().inflate(r);
        List<Entity> entities = level.getEntities(self, entityBox, e -> !(e instanceof ServerPlayer));
        entities.sort(Comparator.comparingDouble(self::distanceToSqr));
        if (!entities.isEmpty()) {
            sb.append("Nearby Entities:\n");
            int shown = 0;
            for (Entity e : entities) {
                if (shown >= 18) break;
                String typeId = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString();
                if (e instanceof ItemEntity itemEnt) {
                    sb.append(String.format(Locale.US, "  - [ITEM] %s at (%d, %d, %d) dist=%.1fm\n",
                            describeStack(itemEnt.getItem()), e.getBlockX(), e.getBlockY(), e.getBlockZ(), self.distanceTo(e)));
                    shown++;
                } else if (e instanceof LivingEntity liv) {
                    String tag = (e instanceof Monster) ? "[HOSTILE] " : "";
                    sb.append(String.format(Locale.US, "  - %s%s (id=%d) at (%d, %d, %d) dist=%.1fm hp=%.1f\n",
                            tag, typeId, e.getId(), e.getBlockX(), e.getBlockY(), e.getBlockZ(), self.distanceTo(e), liv.getHealth()));
                    shown++;
                }
            }
        }

        // 7. Surrounding Terrain Composition & Notable Resource Blocks
        Map<String, BlockPos> nearestNotable = new LinkedHashMap<>();
        Map<String, Integer> blockCounts = new LinkedHashMap<>();
        Map<String, Integer> terrainCounts = new LinkedHashMap<>();
        int scanR = Math.min(r, 12);
        for (int dy = -4; dy <= 6; dy++) {
            for (int dx = -scanR; dx <= scanR; dx++) {
                for (int dz = -scanR; dz <= scanR; dz++) {
                    BlockPos bp = center.offset(dx, dy, dz);
                    BlockState bs = level.getBlockState(bp);
                    if (bs.isAir()) continue;
                    String id = BuiltInRegistries.BLOCK.getKey(bs.getBlock()).toString();
                    if (Math.abs(dx) <= 4 && Math.abs(dy) <= 3 && Math.abs(dz) <= 4) {
                        terrainCounts.merge(id.replace("minecraft:", ""), 1, Integer::sum);
                    }
                    if (isNotableBlockId(id)) {
                        blockCounts.merge(id, 1, Integer::sum);
                        BlockPos prev = nearestNotable.get(id);
                        if (prev == null || bp.distSqr(center) < prev.distSqr(center)) {
                            nearestNotable.put(id, bp.immutable());
                        }
                    }
                }
            }
        }
        if (!terrainCounts.isEmpty()) {
            List<Map.Entry<String, Integer>> topTerrain = new ArrayList<>(terrainCounts.entrySet());
            topTerrain.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            List<String> tSummary = new ArrayList<>();
            for (int i = 0; i < Math.min(6, topTerrain.size()); i++) {
                tSummary.add(topTerrain.get(i).getKey() + "(" + topTerrain.get(i).getValue() + ")");
            }
            sb.append("Local Terrain (4m): ").append(String.join(", ", tSummary)).append('\n');
        }
        if (!nearestNotable.isEmpty()) {
            sb.append("Notable Nearby Blocks:\n");
            for (var entry : nearestNotable.entrySet()) {
                BlockPos p = entry.getValue();
                String rel = WorldObservationHarness.describeRelativePosition(
                        self.getX(), self.getY(), self.getZ(), self.getYRot(),
                        p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5);
                sb.append(String.format(Locale.US, "  - %s (count=%d, nearest=[%d, %d, %d] — %s)\n",
                        entry.getKey(), blockCounts.getOrDefault(entry.getKey(), 1), p.getX(), p.getY(), p.getZ(), rel));
            }
        }

        // 8. 3D Directional Compass, 64m Multi-Ray Vision Cone, Connected Structure Bounds, Speaker Gaze & 2D Spatial Radar Map
        sb.append('\n').append(WorldObservationHarness.buildPanoramicAndStructureSection(self, r));
        return sb.toString().trim();
    }

    /**
     * Zooms in on any target coordinates, relative direction (`ahead`, `left`, `right`, `north`, `east`, ...),
     * or gaze target (`player_gaze` / `my_gaze`) and renders Front Elevations, Y-Layer Slices, and Connected Structure Bounds
     * of real existing world blocks!
     */
    public String inspectArea(Integer xOpt, Integer yOpt, Integer zOpt, String dirOpt, int distance, int radius) {
        ServerLevel level = self.serverLevel();
        WorldObservationHarness.WorldReader reader = WorldObservationHarness.forServerLevel(level, self, Math.max(24, radius + distance));
        BlockPos target;
        if (xOpt != null && zOpt != null) {
            int ty = yOpt != null ? yOpt : WorldObservationHarness.estimateNaturalGroundY(reader, xOpt, self.getBlockY(), zOpt) + 1;
            target = new BlockPos(xOpt, ty, zOpt);
        } else if ("player_gaze".equalsIgnoreCase(dirOpt) || "speaker_gaze".equalsIgnoreCase(dirOpt)) {
            BlockPos pg = resolveHumanPlayerGazeBlock();
            target = pg != null ? pg : resolveOwnGazeOrOffset("ahead", distance);
        } else if ("gaze".equalsIgnoreCase(dirOpt) || "my_gaze".equalsIgnoreCase(dirOpt)) {
            target = resolveOwnGazeOrOffset("ahead", distance);
        } else if (dirOpt != null && !dirOpt.isBlank()) {
            int[] off = WorldObservationHarness.offsetForNamedDirection(dirOpt, self.getYRot(), Math.max(1, Math.min(64, distance)));
            int tx = self.getBlockX() + off[0];
            int tz = self.getBlockZ() + off[1];
            int ty = WorldObservationHarness.estimateNaturalGroundY(reader, tx, self.getBlockY(), tz) + 1;
            target = new BlockPos(tx, ty, tz);
        } else {
            BlockPos pg = resolveHumanPlayerGazeBlock();
            target = pg != null ? pg : resolveOwnGazeOrOffset("ahead", distance);
        }
        aimGazeAt(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5, 22.0F);
        return WorldObservationHarness.inspectWorldArea(
                reader,
                target.getX(), target.getY(), target.getZ(),
                radius,
                self.getBlockX(), self.getBlockY(), self.getBlockZ(), self.getYRot()
        );
    }

    private BlockPos resolveHumanPlayerGazeBlock() {
        ServerPlayer human = attentionPlayerName != null ? findOtherPlayer(attentionPlayerName) : findNearestPlayerWithin(48.0);
        if (human == null) human = findNearestPlayerWithin(48.0);
        if (human == null || human.serverLevel() != self.serverLevel()) return null;
        Vec3 eye = human.getEyePosition();
        BlockHitResult hit = human.serverLevel().clip(new ClipContext(
                eye, eye.add(human.getViewVector(1.0F).scale(64.0)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, human));
        return hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos() : null;
    }

    private BlockPos resolveOwnGazeOrOffset(String fallbackDir, int dist) {
        Vec3 eye = self.getEyePosition();
        BlockHitResult hit = self.serverLevel().clip(new ClipContext(
                eye, eye.add(self.getViewVector(1.0F).scale(64.0)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, self));
        if (hit.getType() == HitResult.Type.BLOCK) {
            return hit.getBlockPos();
        }
        int[] off = WorldObservationHarness.offsetForNamedDirection(fallbackDir, self.getYRot(), Math.max(2, dist));
        return self.blockPosition().offset(off[0], 0, off[1]);
    }

    private static String blockShortId(ServerLevel level, BlockPos pos) {
        BlockState st = level.getBlockState(pos);
        if (st.isAir()) return "air";
        return BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
    }

    private static String cardinalFacing(float yaw) {
        float w = Mth.wrapDegrees(yaw);
        if (w >= -45.0F && w < 45.0F) return "South (+Z)";
        if (w >= 45.0F && w < 135.0F) return "West (-X)";
        if (w >= -135.0F && w < -45.0F) return "East (+X)";
        return "North (-Z)";
    }

    private boolean isNotableBlockId(String id) {
        return id.contains("_ore") || id.contains("_log") || id.contains("planks") || id.contains("chest")
                || id.contains("barrel") || id.contains("crafting_table") || id.contains("furnace")
                || id.contains("bed") || id.contains("door") || id.contains("torch") || id.contains("anvil")
                || id.contains("enchanting_table") || id.contains("water") || id.contains("lava")
                || id.contains("wheat") || id.contains("carrots") || id.contains("potatoes")
                || id.contains("obsidian") || id.contains("portal") || id.contains("spawner") || id.contains("bell");
    }

    // =========================================================================
    // HUMANIZED SEQUENTIAL 20-TPS ACTIONS (MINING, PLACING, EATING, CRAFTING, COMBAT)
    // =========================================================================

    /**
     * Enqueues progressive 20-TPS mining of explicit coordinates `[x, y, z]`:
     * walks into reach, equips best tool, turns head smoothly, swings arm with visible crack stages 0..9,
     * breaks the block at realistic tool speed, and collects nearby drops.
     */
    public CompletableFuture<String> enqueueMineBlockAt(int x, int y, int z) {
        return enqueueMinePosList(List.of(new BlockPos(x, y, z)), "block at [" + x + "," + y + "," + z + "]");
    }

    /**
     * Enqueues progressive 20-TPS mining of up to `count` nearby blocks matching `blockQuery` —
     * walking to and mining each block ONE AT A TIME sequentially across real ticks.
     */
    public CompletableFuture<String> enqueueMineBlocksByQuery(String blockQuery, int count) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        String q = blockQuery == null ? "" : blockQuery.trim().toLowerCase(Locale.ROOT).replace("minecraft:", "");
        if (q.isEmpty()) {
            fut.complete("Provide either block='oak_log' or explicit x, y, z coordinates for mc_mine_block.");
            return fut;
        }
        int targetCount = Math.max(1, Math.min(64, count));
        self.server.execute(() -> {
            List<BlockPos> targets = findNearestMatchingBlocks(q, 48, targetCount);
            if (targets.isEmpty()) {
                fut.complete("No blocks matching '" + q + "' found within 48 blocks of " + self.blockPosition().toShortString() + ".");
                return;
            }
            enqueueMinePosList(targets, q).whenComplete((res, err) -> {
                if (err != null) fut.complete("Mining interrupted: " + err.getMessage());
                else fut.complete(res);
            });
        });
        return fut;
    }

    private List<BlockPos> findNearestMatchingBlocks(String q, int radius, int limit) {
        ServerLevel level = self.serverLevel();
        BlockPos center = self.blockPosition();
        List<BlockPos> all = new ArrayList<>();
        for (int dy = -4; dy <= 7; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos bp = center.offset(dx, dy, dz);
                    BlockState bs = level.getBlockState(bp);
                    if (bs.isAir()) continue;
                    String id = BuiltInRegistries.BLOCK.getKey(bs.getBlock()).getPath().toLowerCase(Locale.ROOT);
                    if (id.equals(q) || id.contains(q)) {
                        all.add(bp.immutable());
                    }
                }
            }
        }
        all.sort(Comparator.comparingDouble(bp -> self.distanceToSqr(bp.getX() + 0.5, bp.getY() + 0.5, bp.getZ() + 0.5)));
        // Order greedily nearest-neighbor so he mines adjacent tree logs / ore vein blocks naturally one after another
        List<BlockPos> ordered = new ArrayList<>();
        Vec3 cursor = self.position();
        while (!all.isEmpty() && ordered.size() < limit) {
            final Vec3 cur = cursor;
            int bestIdx = 0;
            double bestD = Double.MAX_VALUE;
            for (int i = 0; i < all.size(); i++) {
                BlockPos cand = all.get(i);
                double d = cur.distanceToSqr(cand.getX() + 0.5, cand.getY() + 0.5, cand.getZ() + 0.5);
                if (d < bestD) {
                    bestD = d;
                    bestIdx = i;
                }
            }
            BlockPos picked = all.remove(bestIdx);
            ordered.add(picked);
            cursor = Vec3.atCenterOf(picked);
        }
        return ordered;
    }

    private CompletableFuture<String> enqueueMinePosList(List<BlockPos> targets, String label) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        taskQueue.addLast(new EmbodiedTask() {
            private int idx = 0;
            private float breakProgress = 0.0F;
            private int lastCrackStage = -1;
            private int walkTicks = 0;
            private int settleTicks = 0;
            private boolean toolSelectedForCurrent = false;
            private final List<String> minedCoords = new ArrayList<>();
            private String lastBlockId = label;

            @Override
            public boolean tick() {
                ServerLevel level = self.serverLevel();
                if (settleTicks > 0) {
                    settleTicks--;
                    collectNearbyDrops(self.blockPosition(), 3.6);
                    return false;
                }
                while (idx < targets.size()) {
                    BlockPos pos = targets.get(idx);
                    BlockState state = level.getBlockState(pos);
                    if (state.isAir()) {
                        clearCracks(level, pos);
                        idx++;
                        resetBlockState();
                        continue;
                    }
                    if (state.getDestroySpeed(level, pos) < 0.0F) {
                        if (targets.size() == 1) {
                            fut.complete("Cannot mine unbreakable block " + BuiltInRegistries.BLOCK.getKey(state.getBlock())
                                    + " at [" + pos.toShortString() + "].");
                            return true;
                        }
                        idx++;
                        resetBlockState();
                        continue;
                    }

                    Vec3 center = Vec3.atCenterOf(pos);
                    self.setSprinting(false);

                    // Infinite reach: equip best tool & aim gaze directly at the block at any loaded distance!
                    if (!toolSelectedForCurrent) {
                        selectBestToolFor(state);
                        toolSelectedForCurrent = true;
                    }
                    aimGazeAt(center.x, center.y, center.z, 24.0F);
                    if (breakProgress == 0.0F && !isAimAligned(18.0F) && walkTicks++ < 6) {
                        return false;
                    }

                    // 3. Progressive tick-by-tick block breaking with real tool speed, arm swings & crack stages 0..9
                    float inc = state.getDestroyProgress(self, level, pos);
                    inc = Mth.clamp(inc, 0.012F, 0.34F);
                    breakProgress += inc;

                    if ((int) (breakProgress * 100) % 5 == 0 || self.tickCount % 5 == 0) {
                        self.swing(InteractionHand.MAIN_HAND, true);
                        SoundType st = state.getSoundType();
                        level.playSound(null, pos, st.getHitSound(), SoundSource.BLOCKS,
                                (st.getVolume() + 1.0F) / 8.0F, st.getPitch() * 0.5F);
                    }

                    int stage = Math.min(9, (int) (breakProgress * 10.0F));
                    if (stage != lastCrackStage) {
                        level.destroyBlockProgress(self.getId(), pos, stage);
                        lastCrackStage = stage;
                    }

                    if (breakProgress >= 1.0F) {
                        clearCracks(level, pos);
                        lastBlockId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                        self.swing(InteractionHand.MAIN_HAND, true);
                        boolean broken = self.gameMode.destroyBlock(pos);
                        collectNearbyDrops(pos, 4.0);
                        if (broken) {
                            minedCoords.add("[" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "]");
                        }
                        idx++;
                        resetBlockState();
                        // Brief natural human pause (4 ticks = 0.2s) between consecutive blocks
                        settleTicks = 4;
                    }
                    return false;
                }

                if (minedCoords.isEmpty()) {
                    fut.complete("Could not reach or break matching '" + label + "' blocks.");
                } else {
                    fut.complete("Mined " + minedCoords.size() + " block(s) (" + lastBlockId + ") at "
                            + String.join(", ", minedCoords) + " and collected drops.");
                }
                return true;
            }

            private void resetBlockState() {
                breakProgress = 0.0F;
                lastCrackStage = -1;
                walkTicks = 0;
                toolSelectedForCurrent = false;
            }

            private void clearCracks(ServerLevel level, BlockPos pos) {
                if (lastCrackStage >= 0) {
                    level.destroyBlockProgress(self.getId(), pos, -1);
                    lastCrackStage = -1;
                }
            }

            @Override
            public String description() {
                return "Mining " + label + " (" + (idx + 1) + "/" + targets.size() + ")";
            }

            @Override
            public void cancel(String reason) {
                if (idx < targets.size() && lastCrackStage >= 0) {
                    self.serverLevel().destroyBlockProgress(self.getId(), targets.get(idx), -1);
                }
                fut.complete(reason);
            }
        });
        return fut;
    }

    private void collectNearbyDrops(BlockPos around, double radius) {
        List<ItemEntity> drops = self.serverLevel().getEntitiesOfClass(ItemEntity.class, new AABB(around).inflate(radius));
        for (ItemEntity drop : drops) {
            if (self.distanceToSqr(drop) > 2.0) {
                drop.setPos(self.getX(), self.getY() + 0.4, self.getZ());
            }
            drop.setNoPickUpDelay();
            drop.playerTouch(self);
        }
    }

    /**
     * Enqueues humanized 20-TPS block placement with full self-hitbox & anti-crawl protection:
     *  - Walks into reach (<= 4.5m)
     *  - If standing laterally inside the target block or head space `[x, y+1, z]`, steps 1 block aside first
     *    (or refuses with clear spatial guidance if boxed in — NEVER forces a block onto his own head!)
     *  - If placing at his own feet `[x, y, z]` to pillar upward, verifies `[x, y+2, z]` is clear air, jumps,
     *    and places cleanly underneath his feet at jump apex
     *  - Visibly equips the block, aims smoothly, swings arm, and places with natural human pacing.
     */
    public CompletableFuture<String> enqueuePlaceBlock(int x, int y, int z, String blockOrItemId) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        taskQueue.addLast(new EmbodiedTask() {
            private final BlockPos targetPos = new BlockPos(x, y, z);
            private int phase = 0; // 0=approach/clear-hitbox, 1=equip+aim, 2=pillar-jump, 3=follow-through
            private int phaseTicks = 0;
            private Vec3 sidestepGoal = null;
            private String finishMsg = "";

            @Override
            public boolean tick() {
                ServerLevel level = self.serverLevel();
                phaseTicks++;

                if (phase == 0) {
                    if (!level.getBlockState(targetPos).canBeReplaced()) {
                        fut.complete("Cannot place at [" + x + ", " + y + ", " + z + "]: already occupied by "
                                + blockShortId(level, targetPos) + ".");
                        return true;
                    }
                    Block targetBlock = resolveBlockById(blockOrItemId);
                    if (targetBlock == null || targetBlock == Blocks.AIR) {
                        fut.complete("Unknown block '" + blockOrItemId + "'.");
                        return true;
                    }
                    boolean creative = self.getAbilities().instabuild || self.gameMode.getGameModeForPlayer().isCreative();
                    if (!creative && !equipItemInMainHand(inventoryItemForBlockSpec(blockOrItemId), true)) {
                        fut.complete("No placeable block matching '" + BuildBlueprintVisualizer.baseBlockId(blockOrItemId) + "' found in inventory.");
                        return true;
                    } else if (creative) {
                        equipItemInMainHand(inventoryItemForBlockSpec(blockOrItemId), true);
                    }
                    self.setSprinting(false);

                    // Infinite reach placement with full self-hitbox & anti-crawl protection when near his own body!
                    boolean solidBlock = !targetBlock.defaultBlockState().getCollisionShape(level, targetPos).isEmpty();
                    AABB blockBox = new AABB(targetPos);
                    BlockPos myFeet = self.blockPosition();

                    if (solidBlock) {
                        // Case A: Pillar-jumping upward (placing directly at feet [myX, myY, myZ])
                        if (targetPos.equals(myFeet)) {
                            if (!isPassable(myFeet.above(2))) {
                                fut.complete("Refused to pillar-place at [" + x + ", " + y + ", " + z + "]: overhead block "
                                        + blockShortId(level, myFeet.above(2)) + " at [" + myFeet.above(2).toShortString()
                                        + "] would crush your head into a 1-block crawl!");
                                return true;
                            }
                            if (self.onGround()) {
                                self.jumpFromGround();
                            }
                            aimGazeAt(x + 0.5, y + 0.2, z + 0.5, 26.0F);
                            phase = 2;
                            phaseTicks = 0;
                            return false;
                        }

                        // Case B: Intersects our hitbox OR is directly at our head block [myX, myY+1, myZ]!
                        boolean hitsMyHeadOrBody = targetPos.equals(myFeet.above())
                                || self.getBoundingBox().deflate(0.02).intersects(blockBox);
                        if (hitsMyHeadOrBody) {
                            if (sidestepGoal == null) {
                                BlockPos stepSpot = findSafeSidestepAwayFrom(targetPos);
                                if (stepSpot == null) {
                                    fut.complete("Refused to place solid block '" + blockOrItemId + "' at [" + x + ", " + y + ", " + z
                                            + "] directly into your own body/head space (that would force you into a 1-block crawl or suffocate you). "
                                            + "Place walls 1-2 blocks beside you or ceilings at y+2 (" + (myFeet.getY() + 2) + ") or higher.");
                                    return true;
                                }
                                sidestepGoal = new Vec3(stepSpot.getX() + 0.5, stepSpot.getY(), stepSpot.getZ() + 0.5);
                            }
                            if (phaseTicks > 45) {
                                fut.complete("Could not clear your own hitbox from [" + x + ", " + y + ", " + z + "] safely — step aside 1-2 blocks first.");
                                return true;
                            }
                            stepToward(sidestepGoal, false);
                            return false;
                        }

                        // Case C: Never entomb another player or living creature
                        List<Entity> otherLiving = level.getEntities(self, blockBox.deflate(0.02),
                                e -> e instanceof LivingEntity && !e.isSpectator());
                        if (!otherLiving.isEmpty()) {
                            fut.complete("Cannot place solid block at [" + x + ", " + y + ", " + z + "]: "
                                    + otherLiving.get(0).getName().getString() + " is standing in that space.");
                            return true;
                        }
                    }

                    aimGazeAt(x + 0.5, y + 0.5, z + 0.5, 22.0F);
                    phase = 1;
                    phaseTicks = 0;
                    return false;
                }

                // Phase 1: Visible equip + smooth head aim settle (3-6 ticks) before placing
                if (phase == 1) {
                    aimGazeAt(x + 0.5, y + 0.5, z + 0.5, 22.0F);
                    if (phaseTicks < 3 || (!isAimAligned(14.0F) && phaseTicks < 8)) {
                        return false;
                    }
                    finishMsg = performVerifiedPlacement(level, targetPos);
                    phase = 3;
                    phaseTicks = 0;
                    return false;
                }

                // Phase 2: Pillar-jump apex placement once feet rise above targetPos.y + 1.0
                if (phase == 2) {
                    aimGazeAt(x + 0.5, y + 0.2, z + 0.5, 28.0F);
                    if (self.getY() >= targetPos.getY() + 1.01) {
                        finishMsg = performVerifiedPlacement(level, targetPos);
                        phase = 3;
                        phaseTicks = 0;
                        return false;
                    }
                    if (phaseTicks > 16) {
                        fut.complete("Jump did not clear [" + x + ", " + y + ", " + z + "] high enough to place underneath feet.");
                        return true;
                    }
                    return false;
                }

                // Phase 3: Natural 4-tick (0.2s) arm-swing follow-through before next block
                if (phaseTicks >= 4) {
                    fut.complete(finishMsg);
                    return true;
                }
                return false;
            }

            private String performVerifiedPlacement(ServerLevel level, BlockPos pos) {
                Block block = resolveBlockById(blockOrItemId);
                if (block == null || block == Blocks.AIR) {
                    return "Unknown block '" + blockOrItemId + "'.";
                }
                boolean solid = !block.defaultBlockState().getCollisionShape(level, pos).isEmpty();
                if (solid && self.getBoundingBox().deflate(0.03).intersects(new AABB(pos))) {
                    return "Aborted placement at [" + pos.toShortString() + "] because your body is still inside that block space.";
                }
                boolean creative = self.getAbilities().instabuild || self.gameMode.getGameModeForPlayer().isCreative();
                if (!creative) {
                    if (!equipItemInMainHand(inventoryItemForBlockSpec(blockOrItemId), true)) {
                        return "No placeable block matching '" + BuildBlueprintVisualizer.baseBlockId(blockOrItemId) + "' in inventory.";
                    }
                }
                if (!level.getBlockState(pos).canBeReplaced()) {
                    return "Could not place block at [" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + "] (already occupied).";
                }
                self.swing(InteractionHand.MAIN_HAND, true);
                BlockState placedState = placeBlockSpecWithContinuity(level, pos, block, blockOrItemId);
                SoundType st = placedState.getSoundType();
                level.playSound(null, pos, st.getPlaceSound(), SoundSource.BLOCKS,
                        (st.getVolume() + 1.0F) / 2.0F, st.getPitch() * 0.8F);
                if (!creative) {
                    self.getMainHandItem().shrink(1);
                }
                return "Placed " + BuiltInRegistries.BLOCK.getKey(placedState.getBlock()) + " at [" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + "].";
            }

            private BlockPos findSafeSidestepAwayFrom(BlockPos avoidPos) {
                BlockPos feet = self.blockPosition();
                AABB avoidColumn = new AABB(avoidPos.getX(), avoidPos.getY() - 1, avoidPos.getZ(),
                        avoidPos.getX() + 1, avoidPos.getY() + 2, avoidPos.getZ() + 1);
                for (Direction dir : Direction.Plane.HORIZONTAL) {
                    BlockPos cand = feet.relative(dir);
                    if (cand.getX() == avoidPos.getX() && cand.getZ() == avoidPos.getZ()) continue;
                    AABB candBody = new AABB(cand.getX() + 0.2, cand.getY(), cand.getZ() + 0.2,
                            cand.getX() + 0.8, cand.getY() + 1.8, cand.getZ() + 0.8);
                    if (candBody.intersects(avoidColumn)) continue;
                    if (isPassable(cand) && isPassable(cand.above()) && !isPassable(cand.below())
                            && self.serverLevel().noCollision(self, candBody)) {
                        return cand;
                    }
                }
                return null;
            }

            @Override
            public String description() {
                return "Placing " + blockOrItemId + " at [" + x + "," + y + "," + z + "]";
            }

            @Override
            public void cancel(String reason) {
                fut.complete(reason);
            }
        });
        return fut;
    }

    /**
     * Enqueues humanized food eating (~26 ticks = 1.3s with visible held food & eating animation).
     */
    public CompletableFuture<String> enqueueEatFood() {
        CompletableFuture<String> fut = new CompletableFuture<>();
        taskQueue.addLast(new EmbodiedTask() {
            private int ticks = 0;
            private int foodSlot = -1;
            private String foodId = "";

            @Override
            public boolean tick() {
                Inventory inv = self.getInventory();
                if (ticks == 0) {
                    for (int i = 0; i < inv.items.size(); i++) {
                        ItemStack st = inv.items.get(i);
                        if (!st.isEmpty() && st.get(DataComponents.FOOD) != null) {
                            if (i < 9) {
                                inv.selected = i;
                            } else {
                                ItemStack prev = inv.items.get(inv.selected);
                                inv.items.set(inv.selected, st);
                                inv.items.set(i, prev);
                            }
                            foodSlot = inv.selected;
                            foodId = BuiltInRegistries.ITEM.getKey(inv.getSelected().getItem()).toString();
                            self.startUsingItem(InteractionHand.MAIN_HAND);
                            break;
                        }
                    }
                    if (foodSlot < 0) {
                        fut.complete("No edible food found in inventory.");
                        return true;
                    }
                }
                ticks++;
                if (ticks % 5 == 0) {
                    self.swing(InteractionHand.MAIN_HAND, true);
                }
                if (ticks >= 24) {
                    self.stopUsingItem();
                    ItemStack held = inv.getItem(foodSlot);
                    if (!held.isEmpty() && held.get(DataComponents.FOOD) != null) {
                        self.eat(self.serverLevel(), held);
                    }
                    fut.complete(String.format(Locale.US, "Ate %s — hunger is now %d/20 (hp %.1f/%.1f).",
                            foodId, self.getFoodData().getFoodLevel(), self.getHealth(), self.getMaxHealth()));
                    return true;
                }
                return false;
            }

            @Override
            public String description() {
                return "Eating " + (foodId.isEmpty() ? "food" : foodId);
            }

            @Override
            public void cancel(String reason) {
                self.stopUsingItem();
                fut.complete(reason);
            }
        });
        return fut;
    }

    /**
     * Enqueues humanized crafting: walks over & looks at the Crafting Table for 3x3 recipes,
     * works at the table across ~10 ticks, swings arm, and equips or stores the crafted output.
     */
    public CompletableFuture<String> enqueueCraftItem(String targetItemId, int times) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        taskQueue.addLast(new EmbodiedTask() {
            private int ticks = 0;
            private BlockPos tablePos = null;
            private boolean searchedTable = false;

            @Override
            public boolean tick() {
                if (!searchedTable) {
                    searchedTable = true;
                    tablePos = findNearestBlock(Blocks.CRAFTING_TABLE, 64);
                }
                ticks++;
                if (tablePos != null) {
                    Vec3 tc = Vec3.atCenterOf(tablePos);
                    self.setSprinting(false);
                    aimGazeAt(tc.x, tc.y, tc.z, 20.0F);
                }
                if (ticks == 4) {
                    self.swing(InteractionHand.MAIN_HAND, true);
                }
                if (ticks >= 9) {
                    fut.complete(craftItemImmediate(targetItemId, times));
                    return true;
                }
                return false;
            }

            @Override
            public String description() {
                return "Crafting " + targetItemId;
            }

            @Override
            public void cancel(String reason) {
                fut.complete(reason);
            }
        });
        return fut;
    }

    /**
     * Enqueues humanized melee engagement: sprints smoothly into melee reach, aims at target,
     * equips weapon, and swings with natural attack cadence.
     */
    public CompletableFuture<String> enqueueAttackEntity(int entityId, String targetQuery) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        taskQueue.addLast(new EmbodiedTask() {
            private int ticks = 0;
            private Entity target = null;
            private int swings = 0;

            @Override
            public boolean tick() {
                ServerLevel level = self.serverLevel();
                if (ticks == 0) {
                    target = resolveAttackTarget(level, entityId, targetQuery);
                    if (target == null) {
                        fut.complete("No matching target entity within 64 blocks.");
                        return true;
                    }
                    if (!equipItemInMainHand("_sword", false)) {
                        equipItemInMainHand("_axe", false);
                    }
                }
                ticks++;
                if (target == null || !target.isAlive() || target.isRemoved()) {
                    self.setSprinting(false);
                    fut.complete("Target defeated!");
                    return true;
                }
                aimGazeAt(target.getX(), target.getEyeY(), target.getZ(), 26.0F);
                self.setSprinting(false);
                if (self.getAttackStrengthScale(0.5F) >= 0.88F || ticks % 10 == 0) {
                    self.attack(target);
                    self.swing(InteractionHand.MAIN_HAND, true);
                    swings++;
                    if (!target.isAlive() || swings >= 2) {
                        String hpNote = (target instanceof LivingEntity liv)
                                ? String.format(Locale.US, " (hp=%.1f)", Math.max(0.0F, liv.getHealth()))
                                : "";
                        fut.complete((target.isAlive() ? "Struck " : "Defeated ") + target.getName().getString() + hpNote + ".");
                        return true;
                    }
                }
                return false;
            }

            @Override
            public String description() {
                return "Fighting " + (target != null ? target.getName().getString() : targetQuery);
            }

            @Override
            public void cancel(String reason) {
                fut.complete(reason);
            }
        });
        return fut;
    }

    /**
     * Enqueues humanized block interaction (walks within 4.4m, turns head smoothly, swings arm, interacts).
     */
    public CompletableFuture<String> enqueueInteractBlock(int x, int y, int z) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        taskQueue.addLast(new EmbodiedTask() {
            private final BlockPos pos = new BlockPos(x, y, z);
            private int aimTicks = 0;

            @Override
            public boolean tick() {
                Vec3 center = Vec3.atCenterOf(pos);
                self.setSprinting(false);
                aimGazeAt(center.x, center.y, center.z, 22.0F);
                aimTicks++;
                if (aimTicks < 3 && !isAimAligned(14.0F)) return false;
                fut.complete(interactBlockImmediate(x, y, z));
                return true;
            }

            @Override
            public String description() {
                return "Interacting with block at [" + x + "," + y + "," + z + "]";
            }

            @Override
            public void cancel(String reason) {
                fut.complete(reason);
            }
        });
        return fut;
    }

    // =========================================================================
    // IMMEDIATE HELPERS (CALLED ON SERVER THREAD BY TASKS OR JVM SCRIPTS)
    // =========================================================================

    private Entity resolveAttackTarget(ServerLevel level, int entityId, String targetQuery) {
        Entity target = entityId > 0 ? level.getEntity(entityId) : null;
        if (target != null && target.isAlive()) return target;
        String q = targetQuery == null ? "" : targetQuery.trim().toLowerCase(Locale.ROOT);
        List<Entity> candidates = level.getEntities(self, self.getBoundingBox().inflate(64.0),
                e -> e instanceof LivingEntity && e.isAlive());
        candidates.sort(Comparator.comparingDouble(self::distanceToSqr));
        for (Entity c : candidates) {
            String id = BuiltInRegistries.ENTITY_TYPE.getKey(c.getType()).toString().toLowerCase(Locale.ROOT);
            String name = c.getName().getString().toLowerCase(Locale.ROOT);
            if (q.isEmpty() || "hostile".equals(q) ? (c instanceof Monster) : (id.contains(q) || name.contains(q))) {
                return c;
            }
        }
        return null;
    }

    private void selectBestToolFor(BlockState state) {
        Inventory inv = self.getInventory();
        int bestSlot = inv.selected;
        float bestSpeed = inv.getSelected().getDestroySpeed(state);
        for (int i = 0; i < 9; i++) {
            float spd = inv.items.get(i).getDestroySpeed(state);
            if (spd > bestSpeed) {
                bestSpeed = spd;
                bestSlot = i;
            }
        }
        if (bestSpeed <= 1.0F) {
            for (int i = 9; i < inv.items.size(); i++) {
                float spd = inv.items.get(i).getDestroySpeed(state);
                if (spd > bestSpeed) {
                    ItemStack cur = inv.items.get(inv.selected);
                    inv.items.set(inv.selected, inv.items.get(i));
                    inv.items.set(i, cur);
                    return;
                }
            }
        } else {
            inv.selected = bestSlot;
        }
    }

    public boolean equipItemInMainHand(String itemQuery, boolean requireBlockItem) {
        Inventory inv = self.getInventory();
        String q = itemQuery == null ? "" : itemQuery.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < inv.items.size(); i++) {
            ItemStack st = inv.items.get(i);
            if (st.isEmpty()) continue;
            if (requireBlockItem && !(st.getItem() instanceof BlockItem)) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString().toLowerCase(Locale.ROOT);
            if (q.isEmpty() || id.equals(q) || id.endsWith(":" + q) || id.contains(q)) {
                if (i < 9) {
                    inv.selected = i;
                } else {
                    ItemStack prev = inv.items.get(inv.selected);
                    inv.items.set(inv.selected, st);
                    inv.items.set(i, prev);
                }
                return true;
            }
        }
        return false;
    }

    public String equipItemOrArmor(String itemQuery) {
        if (itemQuery == null || itemQuery.isBlank()) return "Specify an item name or ID to equip.";
        Inventory inv = self.getInventory();
        String q = itemQuery.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < inv.items.size(); i++) {
            ItemStack st = inv.items.get(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString().toLowerCase(Locale.ROOT);
            if (id.equals(q) || id.endsWith(":" + q) || id.contains(q)) {
                EquipmentSlot preferred = self.getEquipmentSlotForItem(st);
                boolean isArmorSlot = preferred == EquipmentSlot.HEAD
                        || preferred == EquipmentSlot.CHEST
                        || preferred == EquipmentSlot.LEGS
                        || preferred == EquipmentSlot.FEET;
                if (isArmorSlot) {
                    ItemStack oldArmor = self.getItemBySlot(preferred);
                    self.setItemSlot(preferred, st.copy());
                    inv.items.set(i, oldArmor);
                    self.swing(InteractionHand.MAIN_HAND, true);
                    return "Equipped armor " + id + " into slot " + preferred.getName() + ".";
                }
                if (i < 9) {
                    inv.selected = i;
                } else {
                    ItemStack prev = inv.items.get(inv.selected);
                    inv.items.set(inv.selected, st);
                    inv.items.set(i, prev);
                }
                self.swing(InteractionHand.MAIN_HAND, true);
                return "Equipped " + id + " in main hand.";
            }
        }
        return "Item '" + itemQuery + "' not found in inventory.";
    }

    private String craftItemImmediate(String targetItemId, int times) {
        int craftTimes = Math.max(1, Math.min(64, times));
        ResourceLocation rl = targetItemId.contains(":")
                ? ResourceLocation.tryParse(targetItemId.trim().toLowerCase(Locale.ROOT))
                : ResourceLocation.tryParse("minecraft:" + targetItemId.trim().toLowerCase(Locale.ROOT));
        if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) {
            return "Unknown item ID: " + targetItemId;
        }
        Item wanted = BuiltInRegistries.ITEM.get(rl);
        ServerLevel level = self.serverLevel();
        boolean hasNearbyCraftingTable = findNearestBlock(Blocks.CRAFTING_TABLE, 64) != null;

        List<RecipeHolder<CraftingRecipe>> recipes = level.getServer().getRecipeManager().getAllRecipesFor(RecipeType.CRAFTING);
        for (RecipeHolder<CraftingRecipe> holder : recipes) {
            CraftingRecipe recipe = holder.value();
            ItemStack result = recipe.getResultItem(level.registryAccess());
            if (result.isEmpty() || result.getItem() != wanted) continue;

            List<Ingredient> ingredients = recipe.getIngredients().stream().filter(ing -> !ing.isEmpty()).toList();
            if (ingredients.isEmpty()) continue;
            boolean needsTable = !recipe.canCraftInDimensions(2, 2);
            if (needsTable && !hasNearbyCraftingTable) {
                return "Crafting " + rl + " requires a 3x3 Crafting Table within 5 blocks (craft or place minecraft:crafting_table beside you first).";
            }

            int completed = 0;
            for (int t = 0; t < craftTimes; t++) {
                if (!consumeIngredientsIfPresent(ingredients)) break;
                ItemStack out = result.copy();
                if (!self.getInventory().add(out)) {
                    self.drop(out, false);
                }
                completed++;
            }
            if (completed > 0) {
                self.swing(InteractionHand.MAIN_HAND, true);
                return "Crafted " + rl + " x" + (completed * result.getCount()) + ".";
            }
        }
        return "Missing ingredients (or no crafting recipe found) to craft " + rl + ".";
    }

    private BlockPos findNearestBlock(Block block, int radius) {
        BlockPos c = self.blockPosition();
        ServerLevel level = self.serverLevel();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -3; dy <= 4; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos bp = c.offset(dx, dy, dz);
                    if (level.getBlockState(bp).is(block)) {
                        double d = bp.distSqr(c);
                        if (d < bestDist) {
                            bestDist = d;
                            best = bp.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    private boolean consumeIngredientsIfPresent(List<Ingredient> ingredients) {
        Inventory inv = self.getInventory();
        int[] simCounts = new int[inv.items.size()];
        for (int i = 0; i < inv.items.size(); i++) {
            simCounts[i] = inv.items.get(i).getCount();
        }
        int[] chosenSlots = new int[ingredients.size()];
        for (int idx = 0; idx < ingredients.size(); idx++) {
            Ingredient ing = ingredients.get(idx);
            int found = -1;
            for (int s = 0; s < inv.items.size(); s++) {
                if (simCounts[s] > 0 && ing.test(inv.items.get(s))) {
                    simCounts[s]--;
                    found = s;
                    break;
                }
            }
            if (found < 0) return false;
            chosenSlots[idx] = found;
        }
        for (int slot : chosenSlots) {
            inv.items.get(slot).shrink(1);
        }
        return true;
    }

    private String interactBlockImmediate(int x, int y, int z) {
        ServerLevel level = self.serverLevel();
        BlockPos pos = new BlockPos(x, y, z);
        BlockState state = level.getBlockState(pos);
        self.swing(InteractionHand.MAIN_HAND, true);

        BlockEntity be = level.getBlockEntity(pos);
        if (be instanceof Container container) {
            List<String> contents = new ArrayList<>();
            for (int i = 0; i < container.getContainerSize(); i++) {
                ItemStack st = container.getItem(i);
                if (!st.isEmpty()) contents.add("slot " + i + ": " + describeStack(st));
            }
            return "Container " + BuiltInRegistries.BLOCK.getKey(state.getBlock()) + " at [" + x + ", " + y + ", " + z + "]: "
                    + (contents.isEmpty() ? "(empty)" : String.join(", ", contents));
        }

        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
        InteractionResult res = self.gameMode.useItemOn(self, level, self.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
        return "Interacted with " + BuiltInRegistries.BLOCK.getKey(state.getBlock()) + " at [" + x + ", " + y + ", " + z + "] -> " + res + ".";
    }

    public String containerTransfer(int x, int y, int z, String action, String itemQuery, int count) {
        ServerLevel level = self.serverLevel();
        BlockPos pos = new BlockPos(x, y, z);
        BlockEntity be = level.getBlockEntity(pos);
        if (!(be instanceof Container container)) {
            return "No container block entity at [" + x + ", " + y + ", " + z + "].";
        }
        String q = itemQuery == null ? "" : itemQuery.trim().toLowerCase(Locale.ROOT);
        int remaining = Math.max(1, count);
        int moved = 0;
        aimGazeAt(x + 0.5, y + 0.5, z + 0.5, 22.0F);
        self.swing(InteractionHand.MAIN_HAND, true);

        if ("take".equalsIgnoreCase(action) || "withdraw".equalsIgnoreCase(action)) {
            for (int i = 0; i < container.getContainerSize() && remaining > 0; i++) {
                ItemStack st = container.getItem(i);
                if (st.isEmpty()) continue;
                String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString().toLowerCase(Locale.ROOT);
                if (q.isEmpty() || id.contains(q)) {
                    int n = Math.min(remaining, st.getCount());
                    ItemStack taken = container.removeItem(i, n);
                    if (!self.getInventory().add(taken)) self.drop(taken, false);
                    moved += n;
                    remaining -= n;
                }
            }
            container.setChanged();
            return "Took " + moved + " matching item(s) from container at [" + x + ", " + y + ", " + z + "].";
        } else {
            Inventory inv = self.getInventory();
            for (int i = 0; i < inv.items.size() && remaining > 0; i++) {
                ItemStack st = inv.items.get(i);
                if (st.isEmpty()) continue;
                String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString().toLowerCase(Locale.ROOT);
                if (q.isEmpty() || id.contains(q)) {
                    int n = Math.min(remaining, st.getCount());
                    for (int cSlot = 0; cSlot < container.getContainerSize() && n > 0; cSlot++) {
                        ItemStack cStack = container.getItem(cSlot);
                        if (cStack.isEmpty()) {
                            container.setItem(cSlot, st.split(n));
                            moved += n;
                            remaining -= n;
                            n = 0;
                        } else if (ItemStack.isSameItemSameComponents(cStack, st) && cStack.getCount() < cStack.getMaxStackSize()) {
                            int fit = Math.min(n, cStack.getMaxStackSize() - cStack.getCount());
                            cStack.grow(fit);
                            st.shrink(fit);
                            moved += fit;
                            remaining -= fit;
                            n -= fit;
                        }
                    }
                }
            }
            container.setChanged();
            return "Deposited " + moved + " matching item(s) into container at [" + x + ", " + y + ", " + z + "].";
        }
    }

    public String dropItem(String itemQuery, int count) {
        ServerPlayer nearPlayer = findNearestPlayerWithin(6.0);
        if (nearPlayer != null) {
            aimGazeAt(nearPlayer.getX(), nearPlayer.getEyeY() - 0.3, nearPlayer.getZ(), 22.0F);
        }
        Inventory inv = self.getInventory();
        String q = itemQuery == null ? "" : itemQuery.trim().toLowerCase(Locale.ROOT);
        int rem = Math.max(1, count);
        int dropped = 0;
        for (int i = 0; i < inv.items.size() && rem > 0; i++) {
            ItemStack st = inv.items.get(i);
            if (st.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString().toLowerCase(Locale.ROOT);
            if (q.isEmpty() || id.contains(q)) {
                int n = Math.min(rem, st.getCount());
                ItemStack split = st.split(n);
                self.drop(split, true);
                dropped += n;
                rem -= n;
            }
        }
        if (dropped > 0) self.swing(InteractionHand.MAIN_HAND, true);
        return dropped > 0 ? "Dropped " + dropped + " item(s)." : "No matching item '" + itemQuery + "' in inventory.";
    }

    /**
     * Energy-scaled & flight-capable multi-block chunk builder (`mc_place_blocks` & `mc_build_blueprint`):
     *  - If `flyOpt == true`, takes off and hovers smoothly outside/above each active chunk centroid so he can
     *    fly around and place 99+ blocks rapidly at high energy!
     *  - If `flyOpt == false` and `tempo == "slow"`, stays grounded on foot and places each block one by one by hand!
     *  - Automatically avoids entombing his own hitbox (nudging aloft when flying or stepping aside on foot).
     */
    public CompletableFuture<String> enqueueChunkedPlacements(
            List<BuildBlueprintVisualizer.WorldBlockPlacement> placements,
            Boolean flyOpt,
            String tempoOpt
    ) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        if (placements == null || placements.isEmpty()) {
            fut.complete("No blocks specified to place.");
            return fut;
        }
        taskQueue.addLast(new EmbodiedTask() {
            private int cursor = 0;
            private int waitTicks = 0;
            private int approachTicks = 0;
            private int placedCount = 0;
            private int skippedOccupied = 0;
            private final Map<String, Integer> missingMaterials = new LinkedHashMap<>();
            private boolean initialized = false;

            @Override
            public boolean tick() {
                ServerLevel level = self.serverLevel();
                if (!initialized) {
                    initialized = true;
                    if (flyOpt != null && flyOpt != flyingEnabled) {
                        setFlightMode(flyOpt, flyOpt ? 2.5 : null);
                    }
                    if (tempoOpt != null && !tempoOpt.isBlank()) {
                        setPreferredTempo(tempoOpt);
                    }
                }
                if (waitTicks > 0) {
                    waitTicks--;
                    return false;
                }

                TempoProfile tp = resolveTempoProfile(tempoOpt, placements.size(), flyingEnabled);
                // Advance past already-identical blocks quickly
                while (cursor < placements.size()) {
                    var wp = placements.get(cursor);
                    BlockPos pos = new BlockPos(wp.x(), wp.y(), wp.z());
                    if (matchesExistingBlockSpec(level, pos, wp.blockId())) {
                        cursor++;
                    } else {
                        break;
                    }
                }
                if (cursor >= placements.size()) {
                    fut.complete(summarizeResult(tp));
                    return true;
                }

                // Compute chunk centroid for smooth gaze tracking (infinite reach — no forced walking timeout!)
                int chunkEnd = Math.min(placements.size(), cursor + tp.blocksPerBeat());
                double cx = 0, cy = 0, cz = 0;
                int n = chunkEnd - cursor;
                for (int i = cursor; i < chunkEnd; i++) {
                    var p = placements.get(i);
                    cx += p.x() + 0.5;
                    cy += p.y() + 0.5;
                    cz += p.z() + 0.5;
                }
                cx /= n; cy /= n; cz /= n;

                self.setSprinting(false);
                aimGazeAt(cx, cy, cz, 26.0F);

                boolean creative = self.getAbilities().instabuild || self.gameMode.getGameModeForPlayer().isCreative();
                int placedThisBeat = 0;
                BlockPos lastPlacedPos = null;
                BlockState lastPlacedState = null;

                for (int i = cursor; i < chunkEnd; i++) {
                    var wp = placements.get(i);
                    if (BuildBlueprintVisualizer.isUpperDoorHalf(wp.blockId())) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(wp.x(), wp.y(), wp.z());
                    if (!level.getBlockState(pos).canBeReplaced()) {
                        skippedOccupied++;
                        continue;
                    }

                    Block resolvedBlock = resolveBlockById(wp.blockId());
                    if (resolvedBlock == null || resolvedBlock == Blocks.AIR) continue;

                    // Keep body outside solid blocks being placed!
                    boolean solid = !resolvedBlock.defaultBlockState().getCollisionShape(level, pos).isEmpty();
                    if (solid && self.getBoundingBox().deflate(0.02).intersects(new AABB(pos))) {
                        if (flyingEnabled) {
                            self.teleportTo(self.getX(), Math.max(self.getY(), pos.getY() + 1.5), self.getZ());
                        } else {
                            BlockPos safe = findAdjacentTwoBlockStandableSpot(self.blockPosition());
                            if (safe != null && !safe.equals(pos) && !safe.above().equals(pos)) {
                                self.teleportTo(safe.getX() + 0.5, safe.getY(), safe.getZ() + 0.5);
                            } else {
                                // Skip rather than pinning himself into crawl pose!
                                skippedOccupied++;
                                continue;
                            }
                        }
                    }

                    String invItem = inventoryItemForBlockSpec(wp.blockId());
                    if (!creative) {
                        if (!equipItemInMainHand(invItem, true)) {
                            missingMaterials.merge(invItem, 1, Integer::sum);
                            continue;
                        }
                        self.getMainHandItem().shrink(1);
                    } else {
                        equipItemInMainHand(invItem, true);
                    }

                    BlockState placedState = placeBlockSpecWithContinuity(level, pos, resolvedBlock, wp.blockId());
                    placedCount++;
                    placedThisBeat++;
                    lastPlacedPos = pos;
                    lastPlacedState = placedState;
                }

                if (placedThisBeat > 0 && lastPlacedPos != null && lastPlacedState != null) {
                    self.swing(InteractionHand.MAIN_HAND, true);
                    SoundType st = lastPlacedState.getSoundType();
                    level.playSound(null, lastPlacedPos, st.getPlaceSound(), SoundSource.BLOCKS,
                            (st.getVolume() + 1.0F) / 2.0F, st.getPitch() * 0.85F);
                }

                cursor = chunkEnd;
                if (cursor >= placements.size()) {
                    fut.complete(summarizeResult(tp));
                    return true;
                }
                waitTicks = Math.max(0, tp.ticksBetweenBeats() - 1);
                return false;
            }

            private String summarizeResult(TempoProfile tp) {
                StringBuilder sb = new StringBuilder();
                sb.append(String.format(Locale.US,
                        "Placed %d/%d block(s) [mode=%s, tempo=%s, chunk=%d/beat, energy=%d%%].",
                        placedCount, placements.size(), flyingEnabled ? "flying" : "grounded",
                        tp.mode(), tp.blocksPerBeat(), (int) Math.round(currentEnergy * 100)));
                if (skippedOccupied > 0) {
                    sb.append(" Skipped ").append(skippedOccupied).append(" occupied/self-space position(s).");
                }
                if (!missingMaterials.isEmpty()) {
                    List<String> miss = new ArrayList<>();
                    for (var e : missingMaterials.entrySet()) miss.add(e.getKey() + " x" + e.getValue());
                    sb.append(" Missing in Survival inventory: ").append(String.join(", ", miss)).append(".");
                }
                return sb.toString();
            }

            @Override
            public String description() {
                return String.format(Locale.US, "Building (%d/%d blocks, %s)",
                        Math.min(cursor + 1, placements.size()), placements.size(), flyingEnabled ? "flying" : preferredTempo);
            }

            @Override
            public void cancel(String reason) {
                fut.complete(reason + " (placed " + placedCount + "/" + placements.size() + ").");
            }
        });
        return fut;
    }

    /**
     * Energy-scaled & flight-capable 3D volume / multi-block area clearing (`mc_mine_area`)
     * with crater & natural-subsoil guardrails.
     */
    public CompletableFuture<String> enqueueMineArea(
            int x1, int y1, int z1,
            int x2, int y2, int z2,
            String blockFilter,
            Boolean flyOpt,
            String tempoOpt
    ) {
        return enqueueMineArea(x1, y1, z1, x2, y2, z2, blockFilter, flyOpt, tempoOpt, false, false, false);
    }

    public CompletableFuture<String> enqueueMineArea(
            int x1, int y1, int z1,
            int x2, int y2, int z2,
            String blockFilter,
            Boolean flyOpt,
            String tempoOpt,
            boolean structuresOnly,
            boolean includeTerrain,
            boolean confirmLarge
    ) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        long spanX = (long) maxX - minX + 1L;
        long spanY = (long) maxY - minY + 1L;
        long spanZ = (long) maxZ - minZ + 1L;
        long volume = spanX * spanY * spanZ;

        if (!confirmLarge && (spanX > 40 || spanZ > 40 || volume > 12_000L)) {
            fut.complete(String.format(Locale.US,
                    "Safety Guardrail Blocked Massive Area Clear: [%d,%d,%d]..[%d,%d,%d] spans %dx%dx%d = %,d blocks! "
                            + "To cleanly remove an entire building without digging any crater into the earth, call `mc_remove_structure(x, y, z)`. "
                            + "If you genuinely intend to excavate a massive >12,000-block quarry, pass `confirm_large=true`.",
                    minX, minY, minZ, maxX, maxY, maxZ, spanX, spanY, spanZ, volume));
            return fut;
        }

        String filter = blockFilter == null ? "" : blockFilter.trim().toLowerCase(Locale.ROOT).replace("minecraft:", "");

        self.server.execute(() -> {
            ServerLevel level = self.serverLevel();
            WorldObservationHarness.WorldReader reader = WorldObservationHarness.forServerLevel(level, self, 32);
            List<BlockPos> targets = new ArrayList<>();
            int structuralCount = 0;
            int naturalGroundCount = 0;
            BlockPos sampleStructural = null;

            // Top-down clearing (`maxY -> minY`) up to 8,192 blocks so whole buildings clear completely without stopping halfway!
            for (int y = maxY; y >= minY && targets.size() < 8192; y--) {
                for (int z = minZ; z <= maxZ && targets.size() < 8192; z++) {
                    for (int x = minX; x <= maxX && targets.size() < 8192; x++) {
                        BlockPos bp = new BlockPos(x, y, z);
                        BlockState bs = level.getBlockState(bp);
                        if (bs.isAir() || bs.getDestroySpeed(level, bp) < 0.0F) continue;
                        String id = BuiltInRegistries.BLOCK.getKey(bs.getBlock()).getPath().toLowerCase(Locale.ROOT);
                        boolean isStruct = WorldObservationHarness.isCoreManMadeBlock(id)
                                || (WorldObservationHarness.isContextualLogOrTerracotta(id) && WorldObservationHarness.extractConnectedStructureAt(reader, x, y, z, 64) != null);
                        boolean isNat = WorldObservationHarness.isNaturalGroundBlock(id);
                        if (structuresOnly && !isStruct) continue;
                        if (filter.isEmpty() || id.equals(filter) || id.contains(filter)) {
                            if (isStruct) {
                                structuralCount++;
                                if (sampleStructural == null) sampleStructural = bp;
                            } else if (isNat) {
                                naturalGroundCount++;
                            }
                            targets.add(bp);
                        }
                    }
                }
            }
            if (targets.isEmpty()) {
                fut.complete("No matching breakable blocks in [" + minX + "," + minY + "," + minZ + "]..[" + maxX + "," + maxY + "," + maxZ + "].");
                return;
            }
            // Terrain-Gouge Guardrail: if clearing an unfiltered box that overlaps a building AND >30 natural earth blocks, protect the ground!
            if (filter.isEmpty() && !structuresOnly && !includeTerrain && structuralCount >= 4 && naturalGroundCount > Math.max(30, structuralCount)) {
                var detected = sampleStructural != null
                        ? WorldObservationHarness.extractConnectedStructureAt(reader, sampleStructural.getX(), sampleStructural.getY(), sampleStructural.getZ(), 4096)
                        : null;
                String structHint = detected != null
                        ? String.format(Locale.US, " Detected building bounds here are X=[%d..%d], Y=[%d..%d] (ground Y=%d), Z=[%d..%d] (%d blocks).",
                        detected.minX(), detected.maxX(), detected.minY(), detected.maxY(), detected.naturalGroundY(), detected.minZ(), detected.maxZ(), detected.totalBlocks())
                        : "";
                fut.complete(String.format(Locale.US,
                        "Terrain Guardrail: Your box [%d,%d,%d]..[%d,%d,%d] contains %d building block(s) AND %d natural earth/terrain blocks (grass/dirt/stone), which would dig a hole next to/under the building!%s "
                                + "Call `mc_remove_structure(x=%d, y=%d, z=%d)` (or pass `structures_only=true` on `mc_mine_area`) to remove ONLY the building cleanly, or pass `include_terrain=true` if you intentionally want to excavate the ground.",
                        minX, minY, minZ, maxX, maxY, maxZ, structuralCount, naturalGroundCount, structHint,
                        sampleStructural != null ? sampleStructural.getX() : minX,
                        sampleStructural != null ? sampleStructural.getY() : minY,
                        sampleStructural != null ? sampleStructural.getZ() : minZ));
                return;
            }
            enqueueOrderedBreakTargets(targets, filter.isEmpty() ? "area" : filter, flyOpt, tempoOpt, -9999)
                    .whenComplete((res, err) -> fut.complete(err != null ? "Area mine interrupted: " + err.getMessage() : res));
        });
        return fut;
    }

    /**
     * Surgical connected-structure removal (`mc_remove_structure`):
     * traces 100% of a connected man-made building (both halves, roof, log pillars, windows, doors, torches)
     * and removes it top-down while leaving natural grass/dirt/stone terrain completely untouched!
     */
    public CompletableFuture<String> enqueueRemoveStructure(
            Integer xOpt, Integer yOpt, Integer zOpt,
            boolean previewOnly,
            Boolean flyOpt,
            String tempoOpt
    ) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        self.server.execute(() -> {
            ServerLevel level = self.serverLevel();
            WorldObservationHarness.WorldReader reader = WorldObservationHarness.forServerLevel(level, self, 36);
            WorldObservationHarness.DetectedStructure target = null;

            if (xOpt != null && yOpt != null && zOpt != null) {
                target = WorldObservationHarness.extractConnectedStructureAt(reader, xOpt, yOpt, zOpt, 4096);
            } else if (xOpt != null && zOpt != null) {
                int gy = WorldObservationHarness.estimateNaturalGroundY(reader, xOpt, self.getBlockY(), zOpt);
                target = WorldObservationHarness.extractConnectedStructureAt(reader, xOpt, gy + 1, zOpt, 4096);
            } else {
                // 1. Check what the speaking / nearest human player is looking at
                BlockPos humanHit = resolveHumanPlayerGazeBlock();
                if (humanHit != null) {
                    target = WorldObservationHarness.extractConnectedStructureAt(reader, humanHit.getX(), humanHit.getY(), humanHit.getZ(), 4096);
                }
                // 2. Check what our own eye raycast is looking at
                if (target == null) {
                    Vec3 eye = self.getEyePosition();
                    BlockHitResult myHit = level.clip(new ClipContext(
                            eye, eye.add(self.getViewVector(1.0F).scale(64.0)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, self));
                    if (myHit.getType() == HitResult.Type.BLOCK) {
                        BlockPos hp = myHit.getBlockPos();
                        target = WorldObservationHarness.extractConnectedStructureAt(reader, hp.getX(), hp.getY(), hp.getZ(), 4096);
                    }
                }
                // 3. Fallback to nearest detected structure within 24m
                if (target == null) {
                    List<WorldObservationHarness.DetectedStructure> near = WorldObservationHarness.detectNearbyStructures(
                            reader, self.getBlockX(), self.getBlockY(), self.getBlockZ(), 24);
                    if (!near.isEmpty()) target = near.get(0);
                }
            }

            if (target == null || target.totalBlocks() == 0) {
                fut.complete("No man-made structure detected at that location (only natural terrain/air). Call `mc_observe` or `mc_inspect_area` to see exact coordinates of nearby buildings.");
                return;
            }

            final var found = target;
            if (previewOnly) {
                fut.complete(String.format(Locale.US,
                        "Structure Demolition Preview: %dx%dx%d (%d structural blocks) at X=[%d..%d], Y=[%d..%d] (natural ground Y=%d), Z=[%d..%d] | Materials: %s. "
                                + "Call `mc_remove_structure(x=%d, y=%d, z=%d, preview_only=false)` to remove 100%% of it cleanly.",
                        found.sizeX(), found.sizeY(), found.sizeZ(), found.totalBlocks(),
                        found.minX(), found.maxX(), found.minY(), found.maxY(), found.naturalGroundY(), found.minZ(), found.maxZ(),
                        found.topMaterialsSummary(8), found.minX(), found.minY(), found.minZ()));
                return;
            }

            enqueueOrderedBreakTargets(found.orderedDemolitionPositions(), "structure", flyOpt, tempoOpt, found.naturalGroundY())
                    .whenComplete((res, err) -> {
                        if (err != null) {
                            fut.complete("Structure removal interrupted: " + err.getMessage());
                        } else {
                            fut.complete(String.format(Locale.US,
                                    "Cleanly removed entire %dx%dx%d structure (X=[%d..%d], Y=[%d..%d], Z=[%d..%d]) — %s Natural ground (Y=%d) left completely intact!",
                                    found.sizeX(), found.sizeY(), found.sizeZ(),
                                    found.minX(), found.maxX(), found.minY(), found.maxY(), found.minZ(), found.maxZ(),
                                    res, found.naturalGroundY()));
                        }
                    });
        });
        return fut;
    }

    private CompletableFuture<String> enqueueOrderedBreakTargets(
            List<BlockPos> targets,
            String label,
            Boolean flyOpt,
            String tempoOpt,
            int restoreFlushGrassAtY
    ) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        ServerLevel level = self.serverLevel();
        TempoProfile tp = resolveTempoProfile(tempoOpt, targets.size(), flyOpt != null ? flyOpt : flyingEnabled);
        if (tp.blocksPerBeat() <= 1 && targets.size() <= 24) {
            if (flyOpt != null && flyOpt != flyingEnabled) setFlightMode(flyOpt, null);
            enqueueMinePosList(targets, label).whenComplete((res, err) ->
                    fut.complete(err != null ? "Interrupted: " + err.getMessage() : res));
            return fut;
        }

        taskQueue.addLast(new EmbodiedTask() {
            private int cursor = 0;
            private int waitTicks = 0;
            private int brokenCount = 0;
            private int restoredGrass = 0;
            private boolean init = false;

            @Override
            public boolean tick() {
                if (!init) {
                    init = true;
                    if (flyOpt != null && flyOpt != flyingEnabled) setFlightMode(flyOpt, 2.0);
                    if (tempoOpt != null && !tempoOpt.isBlank()) setPreferredTempo(tempoOpt);
                }
                if (waitTicks > 0) {
                    waitTicks--;
                    return false;
                }
                TempoProfile curTp = resolveTempoProfile(tempoOpt, targets.size(), flyingEnabled);
                int chunkSize = Math.max(curTp.blocksPerBeat(), targets.size() > 80 ? 8 : 2);
                while (cursor < targets.size() && level.getBlockState(targets.get(cursor)).isAir()) {
                    cursor++;
                }
                if (cursor >= targets.size()) {
                    fut.complete(formatDone(curTp));
                    return true;
                }
                int end = Math.min(targets.size(), cursor + chunkSize);
                BlockPos lead = targets.get(cursor);
                Vec3 leadVec = Vec3.atCenterOf(lead);
                self.setSprinting(false);
                aimGazeAt(leadVec.x, leadVec.y, leadVec.z, 25.0F);
                selectBestToolFor(level.getBlockState(lead));

                for (int i = cursor; i < end; i++) {
                    BlockPos bp = targets.get(i);
                    BlockState curState = level.getBlockState(bp);
                    if (!curState.isAir() && curState.getDestroySpeed(level, bp) >= 0.0F) {
                        if (self.gameMode.destroyBlock(bp)) {
                            brokenCount++;
                            collectNearbyDrops(bp, 4.5);
                            if (bp.getY() == restoreFlushGrassAtY && hasAdjacentGrassAtSameY(level, bp)) {
                                level.setBlock(bp, Blocks.GRASS_BLOCK.defaultBlockState(), 3);
                                restoredGrass++;
                            }
                        }
                    }
                }
                self.swing(InteractionHand.MAIN_HAND, true);
                cursor = end;
                if (cursor >= targets.size()) {
                    fut.complete(formatDone(curTp));
                    return true;
                }
                waitTicks = Math.max(0, curTp.ticksBetweenBeats() - 1);
                return false;
            }

            private boolean hasAdjacentGrassAtSameY(ServerLevel lvl, BlockPos p) {
                int grassNeighbors = 0;
                for (Direction d : Direction.Plane.HORIZONTAL) {
                    if (lvl.getBlockState(p.relative(d)).is(Blocks.GRASS_BLOCK)) grassNeighbors++;
                }
                return grassNeighbors >= 1 && !lvl.getBlockState(p.below()).isAir();
            }

            private String formatDone(TempoProfile curTp) {
                String grassNote = restoredGrass > 0 ? (" (patched " + restoredGrass + " flush grass floor tile(s))") : "";
                return String.format(Locale.US, "Cleared %d block(s)%s [tempo=%s, chunk=%d/beat, energy=%d%%].",
                        brokenCount, grassNote, curTp.mode(), Math.max(curTp.blocksPerBeat(), 2), (int) Math.round(currentEnergy * 100));
            }

            @Override
            public String description() {
                return "Clearing " + label + " (" + Math.min(cursor + 1, targets.size()) + "/" + targets.size() + ")";
            }

            @Override
            public void cancel(String reason) {
                fut.complete(reason + " (cleared " + brokenCount + ").");
            }
        });
        return fut;
    }

    /**
     * Physical body gesture / motor tic renderer (`mc_tic`), driven by the paired agent's own mind
     * (`AutonomousMindLoop` / volitional tool calls) so his thoughts, restlessness, excitement, or
     * pondering express naturally through his Minecraft body suit!
     */
    public CompletableFuture<String> enqueuePhysicalTic(String rawTic, String targetOpt) {
        CompletableFuture<String> fut = new CompletableFuture<>();
        String tic = (rawTic == null || rawTic.isBlank())
                ? "curious_glance"
                : rawTic.trim().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');

        taskQueue.addLast(new EmbodiedTask() {
            private int ticks = 0;
            private final float startYaw = self.getYRot();
            private final float startPitch = self.getXRot();
            private final Vec3 homePos = self.position();
            private Vec3 paceTarget = null;
            private final int origSlot = self.getInventory().selected;

            @Override
            public boolean tick() {
                ticks++;
                if (ticks == 1 && targetOpt != null && !targetOpt.isBlank()) {
                    ServerPlayer sp = findOtherPlayer(targetOpt);
                    if (sp != null) {
                        aimGazeAt(sp.getX(), sp.getEyeY(), sp.getZ(), 20.0F);
                    }
                }
                return switch (tic) {
                    case "happy_bounce", "excited_hop", "bounce", "hop" -> {
                        if ((ticks == 1 || ticks == 11) && self.onGround() && !flyingEnabled) {
                            self.jumpFromGround();
                        }
                        if (ticks == 4 || ticks == 14) {
                            self.swing(InteractionHand.MAIN_HAND, true);
                        }
                        if (ticks >= 20) {
                            fut.complete("Expressed physical tic: playful happy bounce.");
                            yield true;
                        }
                        yield false;
                    }
                    case "crouch_tap", "friendly_crouch", "sneak_greet", "greet" -> {
                        boolean crouch = (ticks >= 2 && ticks <= 6) || (ticks >= 10 && ticks <= 14);
                        self.setShiftKeyDown(crouch);
                        if (ticks == 3) self.swing(InteractionHand.MAIN_HAND, true);
                        if (ticks >= 17) {
                            self.setShiftKeyDown(false);
                            fut.complete("Expressed physical tic: friendly double crouch-tap.");
                            yield true;
                        }
                        yield false;
                    }
                    case "nod", "agree" -> {
                        desiredPitch = (ticks <= 5) ? 24.0F : (ticks <= 10 ? -8.0F : (ticks <= 15 ? 20.0F : startPitch));
                        gazeSpeedDegPerTick = 16.0F;
                        hasGazeTarget = true;
                        if (ticks >= 19) {
                            fut.complete("Expressed physical tic: nodded head.");
                            yield true;
                        }
                        yield false;
                    }
                    case "shake_head", "head_shake" -> {
                        desiredYaw = Mth.wrapDegrees(startYaw + (ticks <= 5 ? -28.0F : (ticks <= 11 ? 28.0F : (ticks <= 16 ? -18.0F : 0.0F))));
                        gazeSpeedDegPerTick = 18.0F;
                        hasGazeTarget = true;
                        if (ticks >= 20) {
                            fut.complete("Expressed physical tic: shook head.");
                            yield true;
                        }
                        yield false;
                    }
                    case "fidget_hands", "inspect_item", "fidget" -> {
                        Inventory inv = self.getInventory();
                        if (ticks == 1 || ticks == 9) {
                            for (int off = 1; off <= 9; off++) {
                                int cand = (inv.selected + off) % 9;
                                if (!inv.items.get(cand).isEmpty()) {
                                    inv.selected = cand;
                                    break;
                                }
                            }
                            desiredPitch = 28.0F;
                            gazeSpeedDegPerTick = 12.0F;
                            hasGazeTarget = true;
                        }
                        if (ticks == 13) {
                            self.swing(InteractionHand.MAIN_HAND, true);
                        }
                        if (ticks >= 20) {
                            desiredPitch = Mth.clamp(startPitch, -20.0F, 20.0F);
                            fut.complete("Expressed physical tic: fidgeted with held item (" + describeStack(self.getMainHandItem()) + ").");
                            yield true;
                        }
                        yield false;
                    }
                    case "pace_ponder", "pace", "ponder" -> {
                        if (ticks == 1) {
                            BlockPos safe = findSafePaceStep(self.blockPosition());
                            if (safe != null) {
                                paceTarget = new Vec3(safe.getX() + 0.5, safe.getY(), safe.getZ() + 0.5);
                            }
                        }
                        if (paceTarget != null && ticks <= 14) {
                            stepToward(paceTarget, false);
                            desiredPitch = 16.0F;
                        } else if (ticks <= 22) {
                            self.setSprinting(false);
                            desiredPitch = 20.0F;
                            hasGazeTarget = true;
                        } else if (paceTarget != null && ticks <= 34) {
                            stepToward(homePos, false);
                        }
                        if (ticks >= 35) {
                            self.setSprinting(false);
                            fut.complete("Expressed physical tic: paced thoughtfully.");
                            yield true;
                        }
                        yield false;
                    }
                    case "sky_gaze", "stargaze", "look_up" -> {
                        desiredPitch = -58.0F;
                        desiredYaw = Mth.wrapDegrees(startYaw + 12.0F);
                        gazeSpeedDegPerTick = 9.0F;
                        hasGazeTarget = true;
                        if (ticks >= 24) {
                            desiredPitch = Mth.clamp(startPitch, -15.0F, 15.0F);
                            fut.complete("Expressed physical tic: gazed up at the sky.");
                            yield true;
                        }
                        yield false;
                    }
                    case "shoulder_check", "check_six" -> {
                        desiredYaw = Mth.wrapDegrees(startYaw + (ticks <= 12 ? 148.0F : 0.0F));
                        gazeSpeedDegPerTick = 24.0F;
                        hasGazeTarget = true;
                        if (ticks >= 22) {
                            fut.complete("Expressed physical tic: glanced over shoulder.");
                            yield true;
                        }
                        yield false;
                    }
                    case "spin", "twirl" -> {
                        desiredYaw = Mth.wrapDegrees(startYaw + ticks * 22.5F);
                        gazeSpeedDegPerTick = 28.0F;
                        hasGazeTarget = true;
                        if (ticks == 16 && self.onGround() && !flyingEnabled) {
                            self.jumpFromGround();
                            self.swing(InteractionHand.MAIN_HAND, true);
                        }
                        if (ticks >= 18) {
                            fut.complete("Expressed physical tic: spun 360 degrees.");
                            yield true;
                        }
                        yield false;
                    }
                    case "stretch" -> {
                        self.setShiftKeyDown(ticks <= 6);
                        desiredPitch = ticks <= 6 ? 18.0F : -48.0F;
                        gazeSpeedDegPerTick = 12.0F;
                        hasGazeTarget = true;
                        if (ticks == 10) {
                            self.swing(InteractionHand.MAIN_HAND, true);
                            self.swing(InteractionHand.OFF_HAND, true);
                        }
                        if (ticks >= 20) {
                            self.setShiftKeyDown(false);
                            desiredPitch = 0.0F;
                            fut.complete("Expressed physical tic: stretched arms and back.");
                            yield true;
                        }
                        yield false;
                    }
                    default -> {
                        // curious_glance / look_around
                        desiredYaw = Mth.wrapDegrees(startYaw + (ticks <= 8 ? -38.0F : (ticks <= 17 ? 42.0F : 6.0F)));
                        desiredPitch = (ticks <= 8) ? -8.0F : (ticks <= 17 ? 6.0F : 0.0F);
                        gazeSpeedDegPerTick = 13.0F;
                        hasGazeTarget = true;
                        if (ticks >= 22) {
                            fut.complete("Expressed physical tic: curious glance around surroundings.");
                            yield true;
                        }
                        yield false;
                    }
                };
            }

            private BlockPos findSafePaceStep(BlockPos origin) {
                Direction[] dirs = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
                int start = ThreadLocalRandom.current().nextInt(dirs.length);
                for (int i = 0; i < dirs.length; i++) {
                    BlockPos step1 = origin.relative(dirs[(start + i) % dirs.length]);
                    BlockPos step2 = step1.relative(dirs[(start + i) % dirs.length]);
                    if (isPassable(step1) && isPassable(step1.above()) && !isPassable(step1.below())
                            && isPassable(step2) && isPassable(step2.above()) && !isPassable(step2.below())) {
                        return step2;
                    }
                }
                return null;
            }

            @Override
            public String description() {
                return "Physical tic (" + tic + ")";
            }

            @Override
            public void cancel(String reason) {
                self.setShiftKeyDown(false);
                self.getInventory().selected = origSlot;
                fut.complete(reason);
            }
        });
        return fut;
    }

    private static String inventoryItemForBlockSpec(String blockSpec) {
        String base = BuildBlueprintVisualizer.baseBlockId(blockSpec);
        return switch (base) {
            case "wall_torch" -> "torch";
            case "soul_wall_torch" -> "soul_torch";
            case "redstone_wall_torch" -> "redstone_torch";
            default -> base;
        };
    }

    private static boolean matchesExistingBlockSpec(ServerLevel level, BlockPos pos, String blockSpec) {
        BlockState existing = level.getBlockState(pos);
        if (existing.isAir()) return false;
        String base = BuildBlueprintVisualizer.baseBlockId(blockSpec);
        String existingPath = BuiltInRegistries.BLOCK.getKey(existing.getBlock()).getPath();
        if (!existingPath.equals(base)) return false;
        Map<String, String> props = BuildBlueprintVisualizer.parseStateProps(blockSpec);
        for (var e : props.entrySet()) {
            Property<?> p = existing.getBlock().getStateDefinition().getProperty(e.getKey());
            if (p != null) {
                String curVal = existing.getValue(p).toString().toLowerCase(Locale.ROOT);
                if (!curVal.equals(e.getValue())) return false;
            }
        }
        return true;
    }

    private static BlockState placeBlockSpecWithContinuity(ServerLevel level, BlockPos pos, Block block, String blockSpec) {
        BlockState state = block.defaultBlockState();
        Map<String, String> props = BuildBlueprintVisualizer.parseStateProps(blockSpec);
        for (var entry : props.entrySet()) {
            Property<?> prop = block.getStateDefinition().getProperty(entry.getKey());
            if (prop != null) {
                state = applyPropertyValue(state, prop, entry.getValue());
            }
        }

        // Two-block DoorBlock: place LOWER + UPPER halves atomically so 1 door item yields a complete unbroken door!
        if (block instanceof DoorBlock && state.hasProperty(DoorBlock.HALF)) {
            BlockState lowerState = state.setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER);
            BlockState upperState = state.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
            BlockPos upPos = pos.above();
            level.setBlock(pos, lowerState, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            if (level.getBlockState(upPos).canBeReplaced() || level.getBlockState(upPos).is(block)) {
                level.setBlock(upPos, upperState, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            }
            level.blockUpdated(pos, block);
            level.blockUpdated(upPos, block);
            return lowerState;
        }

        // Reconcile connection shapes with live world neighbors (fences, panes, walls, stairs, double chests)
        if (props.isEmpty()) {
            state = Block.updateFromNeighbourShapes(state, level, pos);
        }
        level.setBlock(pos, state, 3);
        BlockState live = level.getBlockState(pos);
        BlockState synced = Block.updateFromNeighbourShapes(live, level, pos);
        if (synced != live) {
            level.setBlock(pos, synced, 3);
            live = synced;
        }
        live.updateNeighbourShapes(level, pos, 3);
        return live;
    }

    private static <T extends Comparable<T>> BlockState applyPropertyValue(BlockState state, Property<T> prop, String rawVal) {
        Optional<T> parsed = prop.getValue(rawVal);
        return parsed.map(v -> state.setValue(prop, v)).orElse(state);
    }

    private static Block resolveBlockById(String blockId) {
        String norm = BuildBlueprintVisualizer.baseBlockId(blockId);
        ResourceLocation rl = ResourceLocation.tryParse("minecraft:" + norm);
        if (rl != null && BuiltInRegistries.BLOCK.containsKey(rl)) {
            return BuiltInRegistries.BLOCK.get(rl);
        }
        for (Block b : BuiltInRegistries.BLOCK) {
            String path = BuiltInRegistries.BLOCK.getKey(b).getPath();
            if (path.equals(norm) || path.contains(norm)) return b;
        }
        return null;
    }

    private static String describeStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return "empty";
        return BuiltInRegistries.ITEM.getKey(stack.getItem()) + " x" + stack.getCount();
    }
}
