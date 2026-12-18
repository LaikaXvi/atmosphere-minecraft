package com.laikaxvi.atmosphere.mc.player;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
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
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Physical 20-TPS gameplay controller for {@link AtmospherePlayerEntity}.
 * Drives smooth walking/sprinting/jumping/swimming navigation, player-following, mining,
 * block placement, crafting, inventory/equipment management, container transfers, eating, and combat.
 */
public final class PlayerActionController {

    private final AtmospherePlayerEntity self;

    private volatile Vec3 moveTarget = null;
    private volatile boolean sprint = false;
    private volatile String followPlayerName = null;
    private volatile double followStopDistance = 3.0;
    private volatile int stuckTicks = 0;
    private volatile Vec3 lastTickPos = null;

    public PlayerActionController(AtmospherePlayerEntity self) {
        this.self = self;
    }

    public void moveTo(double x, double y, double z, boolean sprint) {
        this.followPlayerName = null;
        this.moveTarget = new Vec3(x, y, z);
        this.sprint = sprint;
        this.stuckTicks = 0;
    }

    public String followPlayer(String playerName, double stopDistance) {
        ServerPlayer target = findOtherPlayer(playerName);
        if (target == null) {
            return "Player '" + playerName + "' not found online.";
        }
        this.followPlayerName = target.getGameProfile().getName();
        this.followStopDistance = Math.max(1.5, Math.min(16.0, stopDistance));
        this.moveTarget = null;
        this.sprint = true;
        return "Now following " + this.followPlayerName + " (keeping ~" + String.format(Locale.US, "%.1fm", this.followStopDistance) + " distance).";
    }

    public void stopMovement() {
        this.moveTarget = null;
        this.followPlayerName = null;
        this.sprint = false;
        this.self.setSprinting(false);
    }

    public String activeActivitySummary() {
        if (followPlayerName != null) return "Following " + followPlayerName;
        Vec3 t = moveTarget;
        if (t != null) return String.format(Locale.US, "Walking to (%.1f, %.1f, %.1f)", t.x, t.y, t.z);
        return "Standing ready";
    }

    public void tick() {
        String follow = this.followPlayerName;
        Vec3 target = this.moveTarget;
        if (follow != null) {
            ServerPlayer p = findOtherPlayer(follow);
            if (p != null && p.serverLevel() == self.serverLevel()) {
                double dist = self.distanceTo(p);
                lookAt(p.getX(), p.getEyeY(), p.getZ());
                if (dist > 32.0) {
                    // Catch up if far behind
                    self.teleportTo(p.serverLevel(), p.getX() + 1.5, p.getY(), p.getZ() + 1.5, self.getYRot(), self.getXRot());
                    return;
                }
                if (dist > followStopDistance) {
                    stepToward(p.position(), dist > followStopDistance + 3.5);
                } else {
                    self.setSprinting(false);
                }
                return;
            }
        }

        if (target != null) {
            double dx = target.x - self.getX();
            double dz = target.z - self.getZ();
            double horizSq = dx * dx + dz * dz;
            if (horizSq <= 0.65 * 0.65 && Math.abs(target.y - self.getY()) <= 2.2) {
                this.moveTarget = null;
                this.self.setSprinting(false);
                return;
            }
            stepToward(target, sprint);
        }
    }

    private void stepToward(Vec3 target, boolean wantSprint) {
        lookAt(target.x, target.y + 1.0, target.z);
        double dx = target.x - self.getX();
        double dz = target.z - self.getZ();
        double horiz = Math.sqrt(dx * dx + dz * dz);
        if (horiz < 1.0e-4) return;

        double speed = wantSprint ? 0.27 : 0.20;
        self.setSprinting(wantSprint);

        // Swim upward when in water or lava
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
            if (stuckTicks > 70) {
                // Unstick or stop after 3.5s against an unbreakable wall
                if (currentPos.distanceTo(target) <= 8.0 && isPassable(BlockPos.containing(target))) {
                    self.teleportTo(target.x, target.y, target.z);
                }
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

        // Jump when stepping into a 1-block obstacle ahead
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

    public void lookAt(double tx, double ty, double tz) {
        double dx = tx - self.getX();
        double dy = ty - self.getEyeY();
        double dz = tz - self.getZ();
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F;
        float pitch = (float) (-(Mth.atan2(dy, horiz) * (180.0 / Math.PI)));
        self.setYRot(yaw);
        self.setXRot(Mth.clamp(pitch, -89.0F, 89.0F));
        self.setYHeadRot(yaw);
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

    /**
     * Rich 3D world perception snapshot for the model: coordinates, dimension, biome, time/weather,
     * vitals, equipment, full inventory summary, nearby players, mobs, dropped items, and nearby notable blocks.
     */
    public String observeSurroundings(int radius) {
        int r = Math.max(4, Math.min(24, radius));
        ServerLevel level = self.serverLevel();
        BlockPos center = self.blockPosition();
        StringBuilder sb = new StringBuilder();

        long dayTime = level.getDayTime() % 24000L;
        String phaseOfDay = dayTime < 6000 ? "Morning" : (dayTime < 12000 ? "Afternoon" : (dayTime < 13800 ? "Dusk" : "Night"));
        String weather = level.isThundering() ? "Thunderstorm" : (level.isRaining() ? "Raining" : "Clear");
        String biome = level.getBiome(center).unwrapKey().map(k -> k.location().toString()).orElse("unknown");

        sb.append("=== Embodied Player State ===\n");
        sb.append(String.format(Locale.US, "Name: %s | Pos: (%.1f, %.1f, %.1f) | Block: [%d, %d, %d] | Facing: %.0f°\n",
                self.getGameProfile().getName(), self.getX(), self.getY(), self.getZ(),
                center.getX(), center.getY(), center.getZ(), self.getYRot()));
        sb.append(String.format(Locale.US, "Dimension: %s | Biome: %s | Time: %s (%d) | Weather: %s\n",
                level.dimension().location(), biome, phaseOfDay, dayTime, weather));
        sb.append(String.format(Locale.US, "Health: %.1f/%.1f | Hunger: %d/20 | XP Level: %d | GameMode: %s | Activity: %s\n",
                self.getHealth(), self.getMaxHealth(), self.getFoodData().getFoodLevel(),
                self.experienceLevel, self.gameMode.getGameModeForPlayer().getName(), activeActivitySummary()));

        // Equipment & Inventory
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

        // Nearby Players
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

        // Nearby Living Entities & Dropped Items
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

        // Nearby Notable Blocks (nearest coordinates per interesting block type)
        Map<String, BlockPos> nearestNotable = new LinkedHashMap<>();
        Map<String, Integer> blockCounts = new LinkedHashMap<>();
        int scanR = Math.min(r, 12);
        for (int dy = -4; dy <= 6; dy++) {
            for (int dx = -scanR; dx <= scanR; dx++) {
                for (int dz = -scanR; dz <= scanR; dz++) {
                    BlockPos bp = center.offset(dx, dy, dz);
                    BlockState bs = level.getBlockState(bp);
                    if (bs.isAir()) continue;
                    String id = BuiltInRegistries.BLOCK.getKey(bs.getBlock()).toString();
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

    private boolean isNotableBlockId(String id) {
        return id.contains("_ore") || id.contains("_log") || id.contains("chest") || id.contains("barrel")
                || id.contains("crafting_table") || id.contains("furnace") || id.contains("bed")
                || id.contains("door") || id.contains("anvil") || id.contains("enchanting_table")
                || id.contains("water") || id.contains("lava") || id.contains("wheat")
                || id.contains("carrots") || id.contains("potatoes") || id.contains("obsidian")
                || id.contains("portal") || id.contains("spawner") || id.contains("bell");
    }

    public String mineBlock(int x, int y, int z) {
        ServerLevel level = self.serverLevel();
        BlockPos pos = new BlockPos(x, y, z);
        BlockState before = level.getBlockState(pos);
        if (before.isAir()) {
            return "Block at [" + x + ", " + y + ", " + z + "] is already air.";
        }
        double dist = Math.sqrt(self.distanceToSqr(x + 0.5, y + 0.5, z + 0.5));
        if (dist > 6.0) {
            moveTo(x + 0.5, y, z + 0.5, true);
            return String.format(Locale.US, "Target block %s at [%d, %d, %d] is %.1fm away (> 6m reach) — walking there now; call mc_mine_block again once in range.",
                    BuiltInRegistries.BLOCK.getKey(before.getBlock()), x, y, z, dist);
        }
        selectBestToolFor(before);
        lookAt(x + 0.5, y + 0.5, z + 0.5);
        self.swing(InteractionHand.MAIN_HAND, true);
        String blockId = BuiltInRegistries.BLOCK.getKey(before.getBlock()).toString();
        boolean broken = self.gameMode.destroyBlock(pos);
        // Pull any freshly dropped items within 3.5 blocks into reach
        List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, new AABB(pos).inflate(3.5));
        for (ItemEntity drop : drops) {
            drop.setNoPickUpDelay();
            drop.playerTouch(self);
        }
        return broken
                ? "Mined " + blockId + " at [" + x + ", " + y + ", " + z + "] and collected nearby drops."
                : "Could not break " + blockId + " at [" + x + ", " + y + ", " + z + "] (unbreakable or protected).";
    }

    /**
     * Scans within 16 blocks for blocks matching `blockQuery` (e.g. "oak_log", "log", "coal_ore", "stone")
     * and mines up to `count` blocks in reach, or walks toward the nearest match if > 6m away.
     */
    public String mineBlocksByQuery(String blockQuery, int count) {
        String q = blockQuery == null ? "" : blockQuery.trim().toLowerCase(Locale.ROOT).replace("minecraft:", "");
        if (q.isEmpty()) {
            return "Provide either block='oak_log' or explicit x, y, z coordinates for mc_mine_block.";
        }
        int targetCount = Math.max(1, Math.min(16, count));
        ServerLevel level = self.serverLevel();
        BlockPos center = self.blockPosition();
        List<BlockPos> matches = new ArrayList<>();
        for (int dy = -4; dy <= 7; dy++) {
            for (int dx = -16; dx <= 16; dx++) {
                for (int dz = -16; dz <= 16; dz++) {
                    BlockPos bp = center.offset(dx, dy, dz);
                    BlockState bs = level.getBlockState(bp);
                    if (bs.isAir()) continue;
                    String id = BuiltInRegistries.BLOCK.getKey(bs.getBlock()).getPath().toLowerCase(Locale.ROOT);
                    if (id.equals(q) || id.contains(q)) {
                        matches.add(bp.immutable());
                    }
                }
            }
        }
        if (matches.isEmpty()) {
            return "No blocks matching '" + q + "' found within 16 blocks of " + center.toShortString() + ".";
        }
        matches.sort(Comparator.comparingDouble(bp -> self.distanceToSqr(bp.getX() + 0.5, bp.getY() + 0.5, bp.getZ() + 0.5)));
        BlockPos first = matches.get(0);
        double firstDist = Math.sqrt(self.distanceToSqr(first.getX() + 0.5, first.getY() + 0.5, first.getZ() + 0.5));
        if (firstDist > 6.0) {
            moveTo(first.getX() + 0.5, first.getY(), first.getZ() + 0.5, true);
            return String.format(Locale.US, "Nearest '%s' is at [%d, %d, %d] (%.1fm away) — walking there now; call mc_mine_block again once in range.",
                    q, first.getX(), first.getY(), first.getZ(), firstDist);
        }
        int mined = 0;
        List<String> coords = new ArrayList<>();
        for (BlockPos bp : matches) {
            if (mined >= targetCount) break;
            double d = Math.sqrt(self.distanceToSqr(bp.getX() + 0.5, bp.getY() + 0.5, bp.getZ() + 0.5));
            if (d > 6.0) break;
            String res = mineBlock(bp.getX(), bp.getY(), bp.getZ());
            if (res.startsWith("Mined ")) {
                mined++;
                coords.add("[" + bp.getX() + "," + bp.getY() + "," + bp.getZ() + "]");
            }
        }
        if (mined < targetCount && matches.size() > mined) {
            BlockPos next = matches.get(mined);
            moveTo(next.getX() + 0.5, next.getY(), next.getZ() + 0.5, true);
            return "Mined " + mined + " '" + q + "' at " + String.join(", ", coords)
                    + "; walking toward next match at [" + next.getX() + ", " + next.getY() + ", " + next.getZ() + "].";
        }
        return "Mined " + mined + " '" + q + "' block(s) at " + String.join(", ", coords) + " and collected drops.";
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
        // Check main inventory (9..35) if no hotbar tool beats hand speed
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

    public String placeBlock(int x, int y, int z, String blockOrItemId) {
        ServerLevel level = self.serverLevel();
        BlockPos targetPos = new BlockPos(x, y, z);
        double dist = Math.sqrt(self.distanceToSqr(x + 0.5, y + 0.5, z + 0.5));
        if (dist > 6.0) {
            moveTo(x + 0.5, y, z + 0.5, false);
            return String.format(Locale.US, "Position [%d, %d, %d] is %.1fm away (> 6m reach) — walking closer first.", x, y, z, dist);
        }
        if (!equipItemInMainHand(blockOrItemId, true)) {
            return "No matching placeable block '" + blockOrItemId + "' found in inventory.";
        }
        ItemStack held = self.getMainHandItem();
        if (!(held.getItem() instanceof BlockItem blockItem)) {
            return "Held item " + describeStack(held) + " is not a placeable block.";
        }
        lookAt(x + 0.5, y + 0.5, z + 0.5);
        self.swing(InteractionHand.MAIN_HAND, true);
        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(targetPos), Direction.UP, targetPos, false);
        InteractionResult res = self.gameMode.useItemOn(self, level, held, InteractionHand.MAIN_HAND, hit);
        if (!res.consumesAction() && level.getBlockState(targetPos).canBeReplaced()) {
            Block block = blockItem.getBlock();
            level.setBlock(targetPos, block.defaultBlockState(), 3);
            if (!self.getAbilities().instabuild) {
                held.shrink(1);
            }
            return "Placed " + BuiltInRegistries.BLOCK.getKey(block) + " at [" + x + ", " + y + ", " + z + "].";
        }
        return res.consumesAction()
                ? "Placed " + BuiltInRegistries.ITEM.getKey(held.getItem()) + " at [" + x + ", " + y + ", " + z + "]."
                : "Could not place block at [" + x + ", " + y + ", " + z + "] (occupied or obstructed).";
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
                    return "Equipped armor " + id + " into slot " + preferred.getName() + ".";
                }
                if (i < 9) {
                    inv.selected = i;
                } else {
                    ItemStack prev = inv.items.get(inv.selected);
                    inv.items.set(inv.selected, st);
                    inv.items.set(i, prev);
                }
                return "Equipped " + id + " in main hand.";
            }
        }
        return "Item '" + itemQuery + "' not found in inventory.";
    }

    public String eatFood() {
        Inventory inv = self.getInventory();
        for (int i = 0; i < inv.items.size(); i++) {
            ItemStack st = inv.items.get(i);
            if (st.isEmpty()) continue;
            var food = st.get(DataComponents.FOOD);
            if (food != null) {
                String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
                self.eat(self.serverLevel(), st);
                self.swing(InteractionHand.MAIN_HAND, true);
                return String.format(Locale.US, "Ate %s — hunger is now %d/20 (hp %.1f/%.1f).",
                        id, self.getFoodData().getFoodLevel(), self.getHealth(), self.getMaxHealth());
            }
        }
        return "No edible food found in inventory.";
    }

    public String attackEntity(int entityId, String targetQuery) {
        ServerLevel level = self.serverLevel();
        Entity target = entityId > 0 ? level.getEntity(entityId) : null;
        if (target == null) {
            String q = targetQuery == null ? "" : targetQuery.trim().toLowerCase(Locale.ROOT);
            List<Entity> candidates = level.getEntities(self, self.getBoundingBox().inflate(7.0),
                    e -> e instanceof LivingEntity && e.isAlive());
            candidates.sort(Comparator.comparingDouble(self::distanceToSqr));
            for (Entity c : candidates) {
                String id = BuiltInRegistries.ENTITY_TYPE.getKey(c.getType()).toString().toLowerCase(Locale.ROOT);
                String name = c.getName().getString().toLowerCase(Locale.ROOT);
                if (q.isEmpty() ? (c instanceof Monster) : (id.contains(q) || name.contains(q))) {
                    target = c;
                    break;
                }
            }
        }
        if (target == null) {
            return "No matching target entity within range.";
        }
        double dist = self.distanceTo(target);
        if (dist > 4.5) {
            moveTo(target.getX(), target.getY(), target.getZ(), true);
            return String.format(Locale.US, "Target %s is %.1fm away — sprinting into melee range.",
                    target.getName().getString(), dist);
        }
        // Equip sword or axe if present
        equipItemInMainHand("_sword", false);
        lookAt(target.getX(), target.getEyeY(), target.getZ());
        self.attack(target);
        self.swing(InteractionHand.MAIN_HAND, true);
        String hpNote = (target instanceof LivingEntity liv)
                ? String.format(Locale.US, " (target hp=%.1f)", liv.getHealth())
                : "";
        return "Attacked " + target.getName().getString() + hpNote + ".";
    }

    public String craftItem(String targetItemId, int times) {
        int craftTimes = Math.max(1, Math.min(64, times));
        ResourceLocation rl = targetItemId.contains(":")
                ? ResourceLocation.tryParse(targetItemId.trim().toLowerCase(Locale.ROOT))
                : ResourceLocation.tryParse("minecraft:" + targetItemId.trim().toLowerCase(Locale.ROOT));
        if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) {
            return "Unknown item ID: " + targetItemId;
        }
        Item wanted = BuiltInRegistries.ITEM.get(rl);
        ServerLevel level = self.serverLevel();
        boolean hasNearbyCraftingTable = hasNearbyBlock(Blocks.CRAFTING_TABLE, 5);

        List<RecipeHolder<CraftingRecipe>> recipes = level.getServer().getRecipeManager().getAllRecipesFor(RecipeType.CRAFTING);
        for (RecipeHolder<CraftingRecipe> holder : recipes) {
            CraftingRecipe recipe = holder.value();
            ItemStack result = recipe.getResultItem(level.registryAccess());
            if (result.isEmpty() || result.getItem() != wanted) continue;

            List<Ingredient> ingredients = recipe.getIngredients().stream().filter(ing -> !ing.isEmpty()).toList();
            if (ingredients.isEmpty()) continue;
            boolean needsTable = !recipe.canCraftInDimensions(2, 2);
            if (needsTable && !hasNearbyCraftingTable) {
                return "Crafting " + rl + " requires a 3x3 Crafting Table within 5 blocks (craft or place minecraft:crafting_table first).";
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

    private boolean hasNearbyBlock(Block block, int radius) {
        BlockPos c = self.blockPosition();
        ServerLevel level = self.serverLevel();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -3; dy <= 4; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (level.getBlockState(c.offset(dx, dy, dz)).is(block)) return true;
                }
            }
        }
        return false;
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

    public String interactBlock(int x, int y, int z) {
        ServerLevel level = self.serverLevel();
        BlockPos pos = new BlockPos(x, y, z);
        if (Math.sqrt(self.distanceToSqr(x + 0.5, y + 0.5, z + 0.5)) > 6.0) {
            moveTo(x + 0.5, y, z + 0.5, false);
            return "Block at [" + x + ", " + y + ", " + z + "] is out of reach — walking there first.";
        }
        BlockState state = level.getBlockState(pos);
        lookAt(x + 0.5, y + 0.5, z + 0.5);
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
        return dropped > 0 ? "Dropped " + dropped + " item(s)." : "No matching item '" + itemQuery + "' in inventory.";
    }

    private static String describeStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return "empty";
        return BuiltInRegistries.ITEM.getKey(stack.getItem()) + " x" + stack.getCount();
    }
}
