package com.laikaxvi.atmosphere.mc.player;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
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
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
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
        CompletableFuture<String> fut = new CompletableFuture<>();
        taskQueue.addLast(new EmbodiedTask() {
            private int ticks = 0;
            private final Vec3 dest = new Vec3(x, y, z);

            @Override
            public boolean tick() {
                if (ticks == 0) {
                    followPlayerName = null;
                    moveTarget = null;
                    stuckTicks = 0;
                }
                ticks++;
                double dx = dest.x - self.getX();
                double dz = dest.z - self.getZ();
                double horiz = Math.sqrt(dx * dx + dz * dz);
                if (horiz <= 0.85 && Math.abs(dest.y - self.getY()) <= 2.4) {
                    self.setSprinting(false);
                    fut.complete(String.format(Locale.US, "Arrived at (%.1f, %.1f, %.1f).", self.getX(), self.getY(), self.getZ()));
                    return true;
                }
                stepToward(dest, wantSprint && horiz > 2.2);
                // Cap synchronous wait at 180 ticks (9s) for far treks, continuing background walk if still en route
                if (ticks >= 180) {
                    moveTo(dest.x, dest.y, dest.z, wantSprint);
                    fut.complete(String.format(Locale.US,
                            "Walked to (%.1f, %.1f, %.1f) — %.1fm remaining toward (%.1f, %.1f, %.1f), continuing on foot.",
                            self.getX(), self.getY(), self.getZ(), horiz, dest.x, dest.y, dest.z));
                    return true;
                }
                return false;
            }

            @Override
            public String description() {
                return String.format(Locale.US, "Walking to (%.0f, %.0f, %.0f)", x, y, z);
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
        // 1. Sequential physical action queue (one action at a time, humanized pace)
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
        aimGazeAt(target.x, target.y + 1.1, target.z, 20.0F);
        double dx = target.x - self.getX();
        double dz = target.z - self.getZ();
        double horiz = Math.sqrt(dx * dx + dz * dz);
        if (horiz < 1.0e-4) return;

        double speed = wantSprint ? 0.25 : 0.175;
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
        int r = Math.max(4, Math.min(24, radius));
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
        sb.append(String.format(Locale.US, "Health: %.1f/%.1f | Hunger: %d/20 | XP: %d | Activity: %s\n",
                self.getHealth(), self.getMaxHealth(), self.getFoodData().getFoodLevel(),
                self.experienceLevel, activeActivitySummary()));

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
                sb.append(String.format(Locale.US, "  - %s (count=%d, nearest=[%d, %d, %d])\n",
                        entry.getKey(), blockCounts.getOrDefault(entry.getKey(), 1), p.getX(), p.getY(), p.getZ()));
            }
        }
        return sb.toString().trim();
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
        int targetCount = Math.max(1, Math.min(12, count));
        self.server.execute(() -> {
            List<BlockPos> targets = findNearestMatchingBlocks(q, 16, targetCount);
            if (targets.isEmpty()) {
                fut.complete("No blocks matching '" + q + "' found within 16 blocks of " + self.blockPosition().toShortString() + ".");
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
                    double dist = Math.sqrt(self.getEyePosition().distanceToSqr(center));
                    // 1. Walk smoothly into human survival reach (<= 4.4m) first
                    if (dist > 4.45) {
                        walkTicks++;
                        if (walkTicks > 150) {
                            // Skip unreachable block after 7.5s of walking
                            idx++;
                            resetBlockState();
                            continue;
                        }
                        stepToward(new Vec3(center.x, pos.getY(), center.z), dist > 6.5);
                        return false;
                    }
                    self.setSprinting(false);

                    // 2. Equip best tool & turn head smoothly to aim at the block before swinging
                    if (!toolSelectedForCurrent) {
                        selectBestToolFor(state);
                        toolSelectedForCurrent = true;
                    }
                    aimGazeAt(center.x, center.y, center.z, 22.0F);
                    if (breakProgress == 0.0F && !isAimAligned(16.0F)) {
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
                    if (!equipItemInMainHand(blockOrItemId, true)) {
                        fut.complete("No placeable block matching '" + blockOrItemId + "' found in inventory.");
                        return true;
                    }
                    ItemStack held = self.getMainHandItem();
                    if (!(held.getItem() instanceof BlockItem blockItem)) {
                        fut.complete("Held item " + describeStack(held) + " is not a placeable block.");
                        return true;
                    }

                    // Walk into human placement reach (<= 4.5m) if far away
                    double dist = Math.sqrt(self.getEyePosition().distanceToSqr(Vec3.atCenterOf(targetPos)));
                    if (dist > 4.55) {
                        if (phaseTicks > 140) {
                            fut.complete(String.format(Locale.US, "Could not get within reach of [%d, %d, %d] (%.1fm away).", x, y, z, dist));
                            return true;
                        }
                        stepToward(new Vec3(x + 0.5, y, z + 0.5), dist > 6.5);
                        return false;
                    }
                    self.setSprinting(false);

                    // Check if placing a solid block here would intersect our own body or trap our head!
                    boolean solidBlock = !blockItem.getBlock().defaultBlockState().getCollisionShape(level, targetPos).isEmpty();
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
                ItemStack held = self.getMainHandItem();
                if (!(held.getItem() instanceof BlockItem blockItem)) {
                    return "Held item is no longer a placeable block.";
                }
                Block block = blockItem.getBlock();
                boolean solid = !block.defaultBlockState().getCollisionShape(level, pos).isEmpty();
                if (solid && self.getBoundingBox().deflate(0.03).intersects(new AABB(pos))) {
                    return "Aborted placement at [" + pos.toShortString() + "] because your body is still inside that block space.";
                }
                self.swing(InteractionHand.MAIN_HAND, true);
                BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
                InteractionResult res = self.gameMode.useItemOn(self, level, held, InteractionHand.MAIN_HAND, hit);
                if (!res.consumesAction() && level.getBlockState(pos).canBeReplaced()) {
                    BlockState placedState = block.defaultBlockState();
                    level.setBlock(pos, placedState, 3);
                    SoundType st = placedState.getSoundType();
                    level.playSound(null, pos, st.getPlaceSound(), SoundSource.BLOCKS,
                            (st.getVolume() + 1.0F) / 2.0F, st.getPitch() * 0.8F);
                    if (!self.getAbilities().instabuild) {
                        held.shrink(1);
                    }
                    return "Placed " + BuiltInRegistries.BLOCK.getKey(block) + " at [" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + "].";
                }
                return res.consumesAction()
                        ? "Placed " + BuiltInRegistries.BLOCK.getKey(block) + " at [" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + "]."
                        : "Could not place block at [" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + "] (obstructed).";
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
                    tablePos = findNearestBlock(Blocks.CRAFTING_TABLE, 8);
                }
                ticks++;
                if (tablePos != null) {
                    Vec3 tc = Vec3.atCenterOf(tablePos);
                    double d = Math.sqrt(self.getEyePosition().distanceToSqr(tc));
                    if (d > 4.2 && ticks < 80) {
                        stepToward(new Vec3(tc.x, tablePos.getY(), tc.z), false);
                        return false;
                    }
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
                        fut.complete("No matching target entity within 14 blocks.");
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
                aimGazeAt(target.getX(), target.getEyeY(), target.getZ(), 24.0F);
                double dist = self.distanceTo(target);
                if (dist > 3.35) {
                    if (ticks > 100) {
                        self.setSprinting(false);
                        fut.complete(String.format(Locale.US, "Chased %s (still %.1fm away).", target.getName().getString(), dist));
                        return true;
                    }
                    stepToward(target.position(), true);
                    return false;
                }
                self.setSprinting(false);
                if (self.getAttackStrengthScale(0.5F) >= 0.88F || ticks % 12 == 0) {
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
            private int ticks = 0;
            private boolean inReach = false;
            private int aimTicks = 0;

            @Override
            public boolean tick() {
                ticks++;
                Vec3 center = Vec3.atCenterOf(pos);
                double dist = Math.sqrt(self.getEyePosition().distanceToSqr(center));
                if (!inReach && dist > 4.45) {
                    if (ticks > 120) {
                        fut.complete("Could not reach block at [" + x + ", " + y + ", " + z + "].");
                        return true;
                    }
                    stepToward(new Vec3(center.x, pos.getY(), center.z), dist > 6.5);
                    return false;
                }
                inReach = true;
                self.setSprinting(false);
                aimGazeAt(center.x, center.y, center.z, 20.0F);
                aimTicks++;
                if (aimTicks < 4 && !isAimAligned(12.0F)) return false;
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
        List<Entity> candidates = level.getEntities(self, self.getBoundingBox().inflate(14.0),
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
        boolean hasNearbyCraftingTable = findNearestBlock(Blocks.CRAFTING_TABLE, 5) != null;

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
        if (Math.sqrt(self.distanceToSqr(x + 0.5, y + 0.5, z + 0.5)) > 6.0) {
            return "Container at [" + x + ", " + y + ", " + z + "] is > 6m away — move closer first.";
        }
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

    private static String describeStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return "empty";
        return BuiltInRegistries.ITEM.getKey(stack.getItem()) + " x" + stack.getCount();
    }
}
