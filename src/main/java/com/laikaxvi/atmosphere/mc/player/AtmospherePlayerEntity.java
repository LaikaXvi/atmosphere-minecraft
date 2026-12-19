package com.laikaxvi.atmosphere.mc.player;

import com.laikaxvi.atmosphere.mc.core.AtmosphereLog;
import com.mojang.authlib.GameProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.entity.SkullBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Real embodied {@link ServerPlayer} injected into the Minecraft world.
 * Appears in the player list with full skin & cape layers, loads chunks, experiences physics,
 * holds inventory/equipment, mines/places/crafts/fights via {@link PlayerActionController},
 * and automatically respawns if killed.
 */
public final class AtmospherePlayerEntity extends ServerPlayer {

    private final PlayerActionController controller;
    private volatile DamageSource lastRecentDamage;
    private volatile long lastDamageAtMs = 0L;

    public AtmospherePlayerEntity(
            MinecraftServer server,
            ServerLevel level,
            GameProfile profile,
            ClientInformation clientInfo
    ) {
        super(server, level, profile, clientInfo);
        this.controller = new PlayerActionController(this);
    }

    public PlayerActionController getController() {
        return controller;
    }

    public DamageSource consumeRecentDamage(long maxAgeMs) {
        DamageSource d = this.lastRecentDamage;
        if (d != null && (System.currentTimeMillis() - lastDamageAtMs) <= maxAgeMs) {
            this.lastRecentDamage = null;
            return d;
        }
        return null;
    }

    public void enableAllSkinLayers() {
        try {
            this.getEntityData().set(DATA_PLAYER_MODE_CUSTOMISATION, (byte) 0x7F);
        } catch (Throwable ignored) {}
    }

    /**
     * Extends block and entity interaction range attributes to the maximum engine ceiling
     * (paired with infinite reach in {@link PlayerActionController}).
     */
    public void applyInfiniteReachAttributes() {
        try {
            var blockReach = this.getAttribute(Attributes.BLOCK_INTERACTION_RANGE);
            if (blockReach != null) blockReach.setBaseValue(1024.0D);
        } catch (Throwable ignored) {}
        try {
            var entityReach = this.getAttribute(Attributes.ENTITY_INTERACTION_RANGE);
            if (entityReach != null) entityReach.setBaseValue(1024.0D);
        } catch (Throwable ignored) {}
    }

    /**
     * Spawns and injects the embodied Atmosphere player into the world (resolving real Mojang skin
     * asynchronously via {@link SkullBlockEntity#fetchGameProfile} with offline UUID fallback).
     */
    public static void spawnInWorld(
            MinecraftServer server,
            ServerLevel targetLevel,
            Vec3 spawnPos,
            float yaw,
            float pitch,
            String username,
            GameType gameType,
            Consumer<AtmospherePlayerEntity> onSpawned
    ) {
        String cleanName = (username == null || username.isBlank()) ? "Atmosphere" : username.trim();
        if (cleanName.length() > 16) cleanName = cleanName.substring(0, 16);
        final String finalName = cleanName;

        // Despawn existing instance with the same name first if already online
        ServerPlayer existing = server.getPlayerList().getPlayerByName(finalName);
        if (existing instanceof AtmospherePlayerEntity oldBot) {
            oldBot.despawnCleanly("Respawning Atmosphere player");
        } else if (existing != null) {
            AtmosphereLog.warn("Cannot inject '" + finalName + "': a real human player with that username is online.");
            return;
        }

        UUID fallbackUuid = UUIDUtil.createOfflinePlayerUUID(finalName);
        GameProfile fallbackProfile = new GameProfile(fallbackUuid, finalName);

        SkullBlockEntity.fetchGameProfile(finalName)
                .exceptionally(ex -> Optional.empty())
                .thenAcceptAsync(optProfile -> {
                    GameProfile profile = optProfile.orElse(fallbackProfile);
                    ClientInformation cli = ClientInformation.createDefault();
                    AtmospherePlayerEntity bot = new AtmospherePlayerEntity(server, targetLevel, profile, cli);
                    bot.moveTo(spawnPos.x, spawnPos.y, spawnPos.z, yaw, pitch);

                    AtmosphereClientConnection conn = new AtmosphereClientConnection(PacketFlow.SERVERBOUND);
                    CommonListenerCookie cookie = new CommonListenerCookie(profile, 0, cli, false);
                    server.getPlayerList().placeNewPlayer(conn, bot, cookie);

                    bot.teleportTo(targetLevel, spawnPos.x, spawnPos.y, spawnPos.z, yaw, pitch);
                    bot.setHealth(20.0F);
                    bot.unsetRemoved();
                    var stepAttr = bot.getAttribute(Attributes.STEP_HEIGHT);
                    if (stepAttr != null) stepAttr.setBaseValue(0.6D);
                    bot.applyInfiniteReachAttributes();
                    bot.gameMode.changeGameModeForPlayer(gameType);
                    bot.enableAllSkinLayers();

                    server.getPlayerList().broadcastAll(
                            new ClientboundRotateHeadPacket(bot, (byte) (bot.yHeadRot * 256.0F / 360.0F)),
                            targetLevel.dimension()
                    );
                    server.getPlayerList().broadcastAll(
                            new ClientboundTeleportEntityPacket(bot),
                            targetLevel.dimension()
                    );

                    AtmosphereLog.add("[player] Injected embodied player '" + finalName + "' at "
                            + String.format("(%.1f, %.1f, %.1f) in %s", spawnPos.x, spawnPos.y, spawnPos.z, targetLevel.dimension().location()));
                    if (onSpawned != null) onSpawned.accept(bot);
                }, server);
    }

    @Override
    public void tick() {
        if (this.server.getTickCount() % 10 == 0) {
            if (this.connection != null) {
                this.connection.resetPosition();
            }
            this.serverLevel().getChunkSource().move(this);
            this.applyInfiniteReachAttributes();
        }
        try {
            controller.tick();
            super.tick();
            this.doTick();
        } catch (NullPointerException ignored) {
            // Guard against third-party packet assumptions on embedded player connections
        }
    }

    @Override
    public boolean hurt(DamageSource source, float amount) {
        boolean hit = super.hurt(source, amount);
        if (hit && amount > 0.0F) {
            this.lastRecentDamage = source;
            this.lastDamageAtMs = System.currentTimeMillis();
        }
        return hit;
    }

    @Override
    public void onEquipItem(EquipmentSlot slot, ItemStack previous, ItemStack stack) {
        if (!isUsingItem()) {
            super.onEquipItem(slot, previous, stack);
        }
    }

    @Override
    protected void checkFallDamage(double y, boolean onGround, BlockState state, BlockPos pos) {
        if (controller.isFlyingEnabled()) {
            this.fallDistance = 0.0F;
            return;
        }
        doCheckFallDamage(0.0, y, 0.0, onGround);
    }

    @Override
    public void die(DamageSource cause) {
        String deathMsg = this.getCombatTracker().getDeathMessage().getString();
        AtmosphereLog.add("[player] Embodied player died: " + deathMsg + " — scheduling automatic respawn.");
        super.die(cause);
        BlockPos respawnPos = this.serverLevel().getSharedSpawnPos();
        // Respawn cleanly at spawn after 40 ticks (2s)
        this.server.tell(new TickTask(this.server.getTickCount() + 40, () -> {
            ServerLevel overworld = this.server.overworld();
            Vec3 pos = Vec3.atBottomCenterOf(respawnPos.above());
            String myName = this.getGameProfile().getName();
            GameType gm = this.gameMode.getGameModeForPlayer();
            despawnCleanly("Respawning after death");
            spawnInWorld(this.server, overworld, pos, 0.0F, 0.0F, myName, gm, null);
        }));
    }

    public void despawnCleanly(String reason) {
        controller.stopMovement();
        if (this.getVehicle() != null) this.stopRiding();
        if (this.connection != null) {
            this.connection.onDisconnect(new DisconnectionDetails(Component.literal(reason)));
        } else {
            this.server.getPlayerList().remove(this);
        }
    }

    @Override
    public String getIpAddress() {
        return "127.0.0.1";
    }
}
