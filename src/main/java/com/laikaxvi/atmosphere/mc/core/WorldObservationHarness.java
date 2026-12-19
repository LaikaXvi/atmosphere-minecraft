package com.laikaxvi.atmosphere.mc.core;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/**
 * 3D Spatial Observation, Directional Compass, Top-Down Radar Map, Gaze Raycaster,
 * Connected Man-Made Structure Detector, and Surgical Demolition / Crater-Guardrail Harness.
 *
 * Gives the agent genuine geometric & directional sight in Minecraft:
 *  - Explicit egocentric <-> world-cardinal coordinate compass (`Forward/Back/Left/Right` <-> `N/S/E/W`, `±X/±Z`)
 *  - Top-down 2D ASCII radar map centered on `@` with world X/Z axes, terrain vs structures, players, and mobs
 *  - Multi-ray panoramic vision cone (up to 64m) + human speaker eye-gaze raycast ("what the player is looking at")
 *  - 3D flood-fill connected man-made structure detector (`Structure #1: X=[..], Y=[..], Z=[..]` separated cleanly from natural earth)
 *  - Live 3D area cross-section inspector (`inspectArea`) rendering Elevations & Y-Slices of existing world blocks
 *  - Surgical structure block extractor (`extractConnectedStructure`) that removes 100% of a building without touching natural ground
 */
public final class WorldObservationHarness {

    /**
     * Pure world reader interface so both live {@link ServerLevel} worlds and headless JUnit 5 tests
     * run through the exact same spatial & structural detection engine.
     */
    public interface WorldReader {
        String blockPathAt(int x, int y, int z);
        int topNonAirY(int x, int z, int refY);
        default String entityMarkerAt(int x, int z) { return null; }
    }

    public record DetectedStructure(
            int index,
            int minX, int minY, int minZ,
            int maxX, int maxY, int maxZ,
            int naturalGroundY,
            List<BlockPos> orderedDemolitionPositions,
            Map<String, Integer> blockCounts
    ) {
        public int sizeX() { return maxX - minX + 1; }
        public int sizeY() { return maxY - minY + 1; }
        public int sizeZ() { return maxZ - minZ + 1; }
        public int totalBlocks() { return orderedDemolitionPositions.size(); }
        public double centerX() { return (minX + maxX) * 0.5 + 0.5; }
        public double centerY() { return (minY + maxY) * 0.5 + 0.5; }
        public double centerZ() { return (minZ + maxZ) * 0.5 + 0.5; }

        public boolean containsOrTouches(int x, int y, int z, int margin) {
            return x >= minX - margin && x <= maxX + margin
                    && y >= minY - margin && y <= maxY + margin
                    && z >= minZ - margin && z <= maxZ + margin;
        }

        public String topMaterialsSummary(int limit) {
            List<Map.Entry<String, Integer>> list = new ArrayList<>(blockCounts.entrySet());
            list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            List<String> out = new ArrayList<>();
            for (int i = 0; i < Math.min(limit, list.size()); i++) {
                out.add(list.get(i).getKey() + "(" + list.get(i).getValue() + ")");
            }
            return String.join(", ", out);
        }
    }

    private WorldObservationHarness() {}

    public static WorldReader forServerLevel(ServerLevel level, ServerPlayer self, int entityScanRadius) {
        Map<Long, String> entityMarkers = new HashMap<>();
        if (self != null) {
            AABB box = self.getBoundingBox().inflate(Math.max(16, entityScanRadius));
            for (Entity e : level.getEntities(self, box, Entity::isAlive)) {
                long k = packXZ(e.getBlockX(), e.getBlockZ());
                if (e instanceof ServerPlayer) {
                    entityMarkers.put(k, "P");
                } else if (e instanceof Monster && !"P".equals(entityMarkers.get(k))) {
                    entityMarkers.put(k, "H");
                } else if (e instanceof LivingEntity && !entityMarkers.containsKey(k)) {
                    entityMarkers.put(k, "A");
                }
            }
        }
        return new WorldReader() {
            @Override
            public String blockPathAt(int x, int y, int z) {
                if (y < level.getMinBuildHeight() || y >= level.getMaxBuildHeight()) return "air";
                if (!level.hasChunk(x >> 4, z >> 4)) return "air";
                BlockState st = level.getBlockState(new BlockPos(x, y, z));
                if (st.isAir()) return "air";
                return BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
            }

            @Override
            public int topNonAirY(int x, int z, int refY) {
                if (!level.hasChunk(x >> 4, z >> 4)) return refY;
                int hm = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                return Math.max(level.getMinBuildHeight(), hm);
            }

            @Override
            public String entityMarkerAt(int x, int z) {
                return entityMarkers.get(packXZ(x, z));
            }
        };
    }

    // =========================================================================
    // 1. EGOCENTRIC <-> CARDINAL COMPASS & DIRECTION DESCRIPTOR
    // =========================================================================

    public static String formatCompassReference(float yawDeg, int naturalGroundY) {
        DirectionAxes ax = computeAxes(yawDeg);
        return String.format(Locale.US,
                "Coordinate Compass (You face %s, yaw=%.0f° | Natural Ground Surface Y=%d):\n"
                        + "  • Forward = %-12s | Back  = %s\n"
                        + "  • Left    = %-12s | Right = %s\n"
                        + "  • Up = +Y (above ground is Y >= %d; digging Y <= %d gouges into the earth!)",
                ax.forwardLabel, Mth.wrapDegrees(yawDeg), naturalGroundY,
                ax.forwardLabel, ax.backLabel,
                ax.leftLabel, ax.rightLabel,
                naturalGroundY + 1, naturalGroundY);
    }

    public static String describeRelativePosition(
            double fromX, double fromY, double fromZ, float fromYawDeg,
            double toX, double toY, double toZ
    ) {
        double dx = toX - fromX;
        double dy = toY - fromY;
        double dz = toZ - fromZ;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        if (horiz < 0.6 && Math.abs(dy) < 1.5) {
            return "right at your position (0m)";
        }
        String cardinal = eightWayCardinal(dx, dz);
        float targetYaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F;
        float relYaw = Mth.wrapDegrees(targetYaw - fromYawDeg);
        String ego = egocentricSector(relYaw);
        String vert = Math.abs(dy) < 1.5 ? "same elevation"
                : (dy > 0 ? String.format(Locale.US, "+%.0fm higher", dy) : String.format(Locale.US, "%.0fm lower", dy));
        return String.format(Locale.US, "%.1fm %s (%s, %s, dX=%+.0f, dZ=%+.0f)",
                Math.sqrt(dx * dx + dy * dy + dz * dz), cardinal, ego, vert, dx, dz);
    }

    public static int[] offsetForNamedDirection(String dirName, float currentYawDeg, int distance) {
        String d = dirName == null ? "ahead" : dirName.trim().toLowerCase(Locale.ROOT);
        DirectionAxes ax = computeAxes(currentYawDeg);
        return switch (d) {
            case "north", "-z", "n" -> new int[]{0, -distance};
            case "south", "+z", "s" -> new int[]{0, distance};
            case "east", "+x", "e" -> new int[]{distance, 0};
            case "west", "-x", "w" -> new int[]{-distance, 0};
            case "back", "behind", "backward" -> new int[]{-ax.fwdDx * distance, -ax.fwdDz * distance};
            case "left" -> new int[]{ax.leftDx * distance, ax.leftDz * distance};
            case "right" -> new int[]{-ax.leftDx * distance, -ax.leftDz * distance};
            default -> new int[]{ax.fwdDx * distance, ax.fwdDz * distance};
        };
    }

    private record DirectionAxes(
            int fwdDx, int fwdDz,
            int leftDx, int leftDz,
            String forwardLabel, String backLabel,
            String leftLabel, String rightLabel,
            char arrowChar
    ) {}

    private static DirectionAxes computeAxes(float yawDeg) {
        float w = Mth.wrapDegrees(yawDeg);
        // Minecraft yaw: 0 = South (+Z), 90 = West (-X), -90 = East (+X), ±180 = North (-Z)
        if (w >= -45.0F && w < 45.0F) {
            return new DirectionAxes(0, 1, 1, 0, "South (+Z)", "North (-Z)", "East (+X)", "West (-X)", 'v');
        } else if (w >= 45.0F && w < 135.0F) {
            return new DirectionAxes(-1, 0, 0, 1, "West (-X)", "East (+X)", "South (+Z)", "North (-Z)", '<');
        } else if (w >= -135.0F && w < -45.0F) {
            return new DirectionAxes(1, 0, 0, -1, "East (+X)", "West (-X)", "North (-Z)", "South (+Z)", '>');
        } else {
            return new DirectionAxes(0, -1, -1, 0, "North (-Z)", "South (+Z)", "West (-X)", "East (+X)", '^');
        }
    }

    private static String eightWayCardinal(double dx, double dz) {
        double angle = Math.toDegrees(Math.atan2(dz, dx)); // 0=East(+X), 90=South(+Z), -90=North(-Z), ±180=West(-X)
        if (angle >= -22.5 && angle < 22.5) return "East (+X)";
        if (angle >= 22.5 && angle < 67.5) return "South-East (+X,+Z)";
        if (angle >= 67.5 && angle < 112.5) return "South (+Z)";
        if (angle >= 112.5 && angle < 157.5) return "South-West (-X,+Z)";
        if (angle >= -67.5 && angle < -22.5) return "North-East (+X,-Z)";
        if (angle >= -112.5 && angle < -67.5) return "North (-Z)";
        if (angle >= -157.5 && angle < -112.5) return "North-West (-X,-Z)";
        return "West (-X)";
    }

    private static String egocentricSector(float relYaw) {
        if (relYaw >= -22.5F && relYaw <= 22.5F) return "Dead Ahead";
        if (relYaw > 22.5F && relYaw <= 67.5F) return "Ahead-Right";
        if (relYaw > 67.5F && relYaw <= 112.5F) return "Right";
        if (relYaw > 112.5F && relYaw <= 157.5F) return "Behind-Right";
        if (relYaw < -22.5F && relYaw >= -67.5F) return "Ahead-Left";
        if (relYaw < -67.5F && relYaw >= -112.5F) return "Left";
        if (relYaw < -112.5F && relYaw >= -157.5F) return "Behind-Left";
        return "Directly Behind";
    }

    // =========================================================================
    // 2. TOP-DOWN 2D SPATIAL RADAR MAP (NORTH UP -Z, WEST LEFT -X, EAST RIGHT +X)
    // =========================================================================

    public static String renderTopDownRadarMap(
            WorldReader world,
            int centerX, int centerY, int centerZ,
            float yawDeg,
            int mapRadius
    ) {
        int r = Math.max(5, Math.min(16, mapRadius));
        DirectionAxes ax = computeAxes(yawDeg);
        int refGroundY = estimateNaturalGroundY(world, centerX, centerY, centerZ);

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US,
                "[Top-Down 2D Spatial Map — X=%d..%d (West->East), Z=%d..%d (North->South) | You='%c' at [%d,%d,%d]]\n",
                centerX - r, centerX + r, centerZ - r, centerZ + r, ax.arrowChar, centerX, centerY, centerZ));
        sb.append("Legend: ").append(ax.arrowChar).append("=You(facing ").append(ax.forwardLabel)
                .append(") P=Player H=Hostile A=Animal | W=Wood/Roof B=Stone/Brick L=LogPillar G=Glass F=Fence/Wall D=Door U=Chest/Table | T=Tree ~=Water !=Lava _=Pit ^=Hill .=Ground\n");

        for (int z = centerZ - r; z <= centerZ + r; z++) {
            String dirTag = (z == centerZ - r) ? "N " : ((z == centerZ + r) ? "S " : "  ");
            sb.append(String.format(Locale.US, "%sZ=%-5d | ", dirTag, z));
            for (int x = centerX - r; x <= centerX + r; x++) {
                if (x == centerX && z == centerZ) {
                    sb.append(ax.arrowChar);
                    continue;
                }
                String ent = world.entityMarkerAt(x, z);
                if (ent != null) {
                    sb.append(ent.charAt(0));
                    continue;
                }
                sb.append(classifyColumnGlyph(world, x, z, centerY, refGroundY));
            }
            if (z == centerZ) sb.append("  <-- Your Z=").append(centerZ).append(" (West -X <-- @ --> East +X)");
            sb.append('\n');
        }
        sb.append(String.format(Locale.US, "          X: %-8d %s ^ X=%d %s %d\n",
                centerX - r,
                " ".repeat(Math.max(0, r - 6)),
                centerX,
                " ".repeat(Math.max(0, r - 6)),
                centerX + r));
        return sb.toString().trim();
    }

    private static char classifyColumnGlyph(WorldReader world, int x, int z, int centerY, int refGroundY) {
        int topY = Math.min(centerY + 18, world.topNonAirY(x, z, centerY));
        int minScanY = Math.max(centerY - 10, refGroundY - 6);

        // Scan top-down in this column for visible structure, fluid, tree, or ground
        char topManMade = 0;
        boolean sawTreeLeaves = false;
        boolean sawLog = false;
        int highestSolidY = Integer.MIN_VALUE;
        String highestSolidId = "air";

        for (int y = topY; y >= minScanY; y--) {
            String id = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(x, y, z));
            if (BuildBlueprintVisualizer.isAir(id) || isGroundFoliage(id)) continue;
            if (highestSolidY == Integer.MIN_VALUE) {
                highestSolidY = y;
                highestSolidId = id;
            }
            if ("lava".equals(id)) return '!';
            if ("water".equals(id) && topManMade == 0) return '~';
            if (id.endsWith("_leaves")) {
                sawTreeLeaves = true;
                continue;
            }
            if (isCoreManMadeBlock(id)) {
                topManMade = glyphForStructuralBlock(id);
                break;
            }
            if (id.endsWith("_log") || id.endsWith("_wood") || id.endsWith("_stem")) {
                sawLog = true;
                if (!sawTreeLeaves && hasAdjacentCoreManMade(world, x, y, z)) {
                    topManMade = 'L';
                    break;
                }
            }
            if (isNaturalGroundBlock(id)) {
                break;
            }
        }

        if (topManMade != 0) return topManMade;
        if (sawTreeLeaves || sawLog) return 'T';
        if (highestSolidY == Integer.MIN_VALUE) return '_';
        if ("water".equals(highestSolidId)) return '~';
        if (highestSolidY <= refGroundY - 3) return '_';
        if (highestSolidY >= refGroundY + 3) return '^';
        return '.';
    }

    private static char glyphForStructuralBlock(String id) {
        if (id.contains("door")) return 'D';
        if (id.contains("glass") || "iron_bars".equals(id)) return 'G';
        if (id.endsWith("_fence") || id.endsWith("_fence_gate") || id.endsWith("_wall")) return 'F';
        if ("chest".equals(id) || "trapped_chest".equals(id) || "barrel".equals(id)
                || "crafting_table".equals(id) || id.contains("furnace") || "smoker".equals(id)
                || id.endsWith("_bed") || "anvil".equals(id)) return 'U';
        if (id.contains("plank") || id.contains("stair") || id.contains("slab") || id.contains("wood") || id.startsWith("stripped_")) {
            if (id.contains("stone") || id.contains("cobble") || id.contains("brick") || id.contains("deepslate") || id.contains("quartz")) {
                return 'B';
            }
            return 'W';
        }
        if (id.contains("cobble") || id.contains("brick") || id.contains("stone") || id.contains("concrete") || id.contains("quartz") || id.contains("copper")) {
            return 'B';
        }
        return '#';
    }

    // =========================================================================
    // 3. 3D CONNECTED MAN-MADE STRUCTURE DETECTOR & SURGICAL EXTRACTOR
    // =========================================================================

    /**
     * Scans a radius around `(centerX, centerY, centerZ)` and clusters all connected man-made buildings,
     * cabins, towers, roofs, pens, and walls into distinct {@link DetectedStructure} bounding boxes —
     * cleanly excluding natural terrain (`grass_block`, `dirt`, `stone`, `sand`, `water`, wild trees)!
     */
    public static List<DetectedStructure> detectNearbyStructures(
            WorldReader world,
            int centerX, int centerY, int centerZ,
            int scanRadius
    ) {
        int r = Math.max(6, Math.min(36, scanRadius));
        int minY = centerY - 8;
        int maxY = centerY + 22;
        Set<Long> visited = new HashSet<>();
        List<DetectedStructure> rawClusters = new ArrayList<>();

        for (int y = minY; y <= maxY; y++) {
            for (int z = centerZ - r; z <= centerZ + r; z++) {
                for (int x = centerX - r; x <= centerX + r; x++) {
                    long packed = BlockPos.asLong(x, y, z);
                    if (visited.contains(packed)) continue;
                    String id = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(x, y, z));
                    if (!isCoreManMadeBlock(id)) continue;

                    DetectedStructure cluster = floodFillStructure(world, x, y, z, visited, 0, 4096);
                    if (cluster != null && cluster.totalBlocks() >= 3) {
                        rawClusters.add(cluster);
                    }
                }
            }
        }

        // Sort nearest to observer first and assign 1-based Structure IDs (#1, #2, ...)
        rawClusters.sort(Comparator.comparingDouble(s ->
                distSq(centerX + 0.5, centerY + 0.5, centerZ + 0.5, s.centerX(), s.centerY(), s.centerZ())));

        List<DetectedStructure> out = new ArrayList<>(rawClusters.size());
        for (int i = 0; i < rawClusters.size(); i++) {
            DetectedStructure s = rawClusters.get(i);
            out.add(new DetectedStructure(
                    i + 1,
                    s.minX(), s.minY(), s.minZ(),
                    s.maxX(), s.maxY(), s.maxZ(),
                    s.naturalGroundY(),
                    s.orderedDemolitionPositions(),
                    s.blockCounts()
            ));
        }
        return out;
    }

    /**
     * Traces a single connected man-made structure starting at or within 3 blocks of `(seedX, seedY, seedZ)`
     * for surgical removal (`mc_remove_structure`), ensuring 100% of the building (both halves, roof, pillars,
     * doors, torches, windows) is collected while ZERO natural terrain (`grass_block`, `dirt`, `stone`, etc.) is harmed!
     */
    public static DetectedStructure extractConnectedStructureAt(
            WorldReader world,
            int seedX, int seedY, int seedZ,
            int maxBlocks
    ) {
        BlockPos start = findNearestStructuralSeed(world, seedX, seedY, seedZ, 4);
        if (start == null) return null;
        return floodFillStructure(world, start.getX(), start.getY(), start.getZ(), new HashSet<>(), 1, Math.max(64, maxBlocks));
    }

    private static BlockPos findNearestStructuralSeed(WorldReader world, int sx, int sy, int sz, int searchR) {
        BlockPos best = null;
        double bestD = Double.MAX_VALUE;
        for (int dy = -searchR; dy <= searchR; dy++) {
            for (int dx = -searchR; dx <= searchR; dx++) {
                for (int dz = -searchR; dz <= searchR; dz++) {
                    int x = sx + dx, y = sy + dy, z = sz + dz;
                    String id = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(x, y, z));
                    if (isCoreManMadeBlock(id) || (isContextualLogOrTerracotta(id) && hasAdjacentCoreManMade(world, x, y, z))) {
                        double d = dx * dx + dy * dy + dz * dz;
                        if (d < bestD) {
                            bestD = d;
                            best = new BlockPos(x, y, z);
                        }
                    }
                }
            }
        }
        return best;
    }

    private static DetectedStructure floodFillStructure(
            WorldReader world,
            int seedX, int seedY, int seedZ,
            Set<Long> visited,
            int index,
            int maxBlocks
    ) {
        Queue<BlockPos> q = new ArrayDeque<>();
        BlockPos seed = new BlockPos(seedX, seedY, seedZ);
        visited.add(seed.asLong());
        q.add(seed);

        List<BlockPos> collected = new ArrayList<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        int minX = seedX, maxX = seedX;
        int minY = seedY, maxY = seedY;
        int minZ = seedZ, maxZ = seedZ;

        while (!q.isEmpty() && collected.size() < maxBlocks) {
            BlockPos cur = q.poll();
            String curId = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(cur.getX(), cur.getY(), cur.getZ()));
            if (BuildBlueprintVisualizer.isAir(curId) || isNaturalGroundBlock(curId)) continue;

            collected.add(cur);
            counts.merge(curId, 1, Integer::sum);
            minX = Math.min(minX, cur.getX()); maxX = Math.max(maxX, cur.getX());
            minY = Math.min(minY, cur.getY()); maxY = Math.max(maxY, cur.getY());
            minZ = Math.min(minZ, cur.getZ()); maxZ = Math.max(maxZ, cur.getZ());

            boolean curIsCore = isCoreManMadeBlock(curId);

            // Bridge up to 2 blocks across doorways, windows, or half-damaged walls for Core Man-Made blocks,
            // and 1 block (26-neighbor) for attached corner log pillars / roof beams so wild forest trees aren't absorbed!
            int reach = curIsCore ? 2 : 1;
            for (int dy = -reach; dy <= reach; dy++) {
                for (int dx = -reach; dx <= reach; dx++) {
                    for (int dz = -reach; dz <= reach; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        int nx = cur.getX() + dx;
                        int ny = cur.getY() + dy;
                        int nz = cur.getZ() + dz;
                        if (Math.abs(nx - seedX) > 48 || Math.abs(nz - seedZ) > 48 || Math.abs(ny - seedY) > 48) continue;
                        long np = BlockPos.asLong(nx, ny, nz);
                        if (visited.contains(np)) continue;

                        String nid = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(nx, ny, nz));
                        if (BuildBlueprintVisualizer.isAir(nid) || isNaturalGroundBlock(nid)) continue;

                        boolean accept = false;
                        if (isCoreManMadeBlock(nid)) {
                            accept = true;
                        } else if (isContextualLogOrTerracotta(nid) && Math.abs(dx) <= 1 && Math.abs(dy) <= 1 && Math.abs(dz) <= 1) {
                            // Include structural log pillars/beams, but exclude natural tree trunks crowned by wild leaves
                            if (!isLikelyWildTreeLog(world, nx, ny, nz)) {
                                accept = true;
                            }
                        }
                        if (accept) {
                            visited.add(np);
                            q.add(new BlockPos(nx, ny, nz));
                        }
                    }
                }
            }
        }

        if (collected.isEmpty()) return null;

        // Order demolition top-down (maxY -> minY), breaking fragile attachments (torches, doors, panes) first on each layer
        collected.sort((a, b) -> {
            if (a.getY() != b.getY()) return Integer.compare(b.getY(), a.getY());
            String idA = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(a.getX(), a.getY(), a.getZ()));
            String idB = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(b.getX(), b.getY(), b.getZ()));
            boolean fragA = isFragileFirstOnDemolish(idA);
            boolean fragB = isFragileFirstOnDemolish(idB);
            if (fragA != fragB) return fragA ? -1 : 1;
            if (a.getZ() != b.getZ()) return Integer.compare(a.getZ(), b.getZ());
            return Integer.compare(a.getX(), b.getX());
        });

        int naturalGroundY = estimatePerimeterGroundY(world, minX, minY, minZ, maxX, maxZ);
        return new DetectedStructure(index, minX, minY, minZ, maxX, maxY, maxZ, naturalGroundY, collected, counts);
    }

    // =========================================================================
    // 4. LIVE 3D WORLD AREA CROSS-SECTION INSPECTOR (`mc_inspect_area`)
    // =========================================================================

    public static String inspectWorldArea(
            WorldReader world,
            int centerX, int centerY, int centerZ,
            int radius,
            int observerX, int observerY, int observerZ, float observerYaw
    ) {
        int r = Math.max(2, Math.min(14, radius));
        int groundY = estimateNaturalGroundY(world, centerX, centerY, centerZ);
        int minY = Math.min(groundY - 1, centerY - 2);
        int maxY = minY + 1;

        Map<String, Integer> structuralCounts = new LinkedHashMap<>();
        Map<String, Integer> terrainCounts = new LinkedHashMap<>();

        // Discover vertical extent of non-air blocks in [centerX-r..centerX+r, centerZ-r..centerZ+r]
        for (int y = groundY - 2; y <= Math.max(centerY, groundY) + 18; y++) {
            for (int z = centerZ - r; z <= centerZ + r; z++) {
                for (int x = centerX - r; x <= centerX + r; x++) {
                    String id = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(x, y, z));
                    if (BuildBlueprintVisualizer.isAir(id) || isGroundFoliage(id)) continue;
                    maxY = Math.max(maxY, y);
                    if (isCoreManMadeBlock(id) || (isContextualLogOrTerracotta(id) && hasAdjacentCoreManMade(world, x, y, z))) {
                        structuralCounts.merge(id, 1, Integer::sum);
                    } else {
                        terrainCounts.merge(id, 1, Integer::sum);
                    }
                }
            }
        }
        maxY = Math.min(minY + 18, maxY);

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US,
                "=== 3D World Area Inspection around [%d, %d, %d] (radius=%d, X=%d..%d, Y=%d..%d, Z=%d..%d) ===\n",
                centerX, centerY, centerZ, r, centerX - r, centerX + r, minY, maxY, centerZ - r, centerZ + r));
        sb.append("Direction from you: ")
                .append(describeRelativePosition(observerX, observerY, observerZ, observerYaw, centerX, centerY, centerZ))
                .append(" | Natural Ground Surface Y=").append(groundY).append('\n');

        DetectedStructure targetStruct = extractConnectedStructureAt(world, centerX, Math.max(centerY, groundY + 1), centerZ, 4096);
        if (targetStruct != null) {
            sb.append(String.format(Locale.US,
                    "Detected Structure Here: %dx%dx%d (%d man-made blocks) spanning X=[%d..%d], Y=[%d..%d], Z=[%d..%d] | Materials: %s\n",
                    targetStruct.sizeX(), targetStruct.sizeY(), targetStruct.sizeZ(), targetStruct.totalBlocks(),
                    targetStruct.minX(), targetStruct.maxX(), targetStruct.minY(), targetStruct.maxY(),
                    targetStruct.minZ(), targetStruct.maxZ(), targetStruct.topMaterialsSummary(6)));
            sb.append("  Tip: Call `mc_remove_structure(x=").append(targetStruct.minX())
                    .append(", y=").append(targetStruct.minY()).append(", z=").append(targetStruct.minZ())
                    .append(")` to cleanly demolish 100% of this structure without digging any hole in the ground!\n");
        } else {
            sb.append("Detected Structure Here: (none — natural terrain / open area)\n");
        }

        if (!structuralCounts.isEmpty()) {
            sb.append("Man-Made Blocks in Scan: ").append(formatTopMap(structuralCounts, 8)).append('\n');
        }
        if (!terrainCounts.isEmpty()) {
            sb.append("Natural Terrain in Scan: ").append(formatTopMap(terrainCounts, 6)).append('\n');
        }

        // Front Elevation (X across, Y up — showing only above-ground / structural silhouette cleanly)
        int span = 2 * r + 1;
        sb.append("\n[Front Elevation (X=").append(centerX - r).append("..").append(centerX + r)
                .append(") — `#`/`W`/`B`/`L`/`G`/`D` = Structure, `=` = Ground Y=").append(groundY).append(", `.` = Air]\n");
        for (int y = maxY; y >= minY; y--) {
            sb.append(String.format(Locale.US, "Y=%-4d | ", y));
            for (int x = centerX - r; x <= centerX + r; x++) {
                char ch = '.';
                for (int z = centerZ + r; z >= centerZ - r; z--) {
                    String id = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(x, y, z));
                    if (BuildBlueprintVisualizer.isAir(id) || isGroundFoliage(id)) continue;
                    if (isCoreManMadeBlock(id)) {
                        ch = glyphForStructuralBlock(id);
                        break;
                    } else if (isContextualLogOrTerracotta(id) && hasAdjacentCoreManMade(world, x, y, z)) {
                        ch = 'L';
                        break;
                    } else if (ch == '.') {
                        ch = (y <= groundY) ? '=' : 'T';
                    }
                }
                sb.append(ch);
            }
            if (y == groundY) sb.append("  <-- Natural Ground Surface (Y=").append(groundY).append(")");
            sb.append('\n');
        }

        // Representative Y-layer slices above ground
        int sliceStart = Math.max(minY, groundY);
        int shownSlices = 0;
        sb.append("\n[Horizontal Y-Layer Slices (North -Z at top, West -X left -> East +X right)]\n");
        for (int y = sliceStart; y <= maxY && shownSlices < 5; y++) {
            if (y > sliceStart + 2 && y < maxY - 1 && (maxY - sliceStart) > 5) continue;
            shownSlices++;
            sb.append("--- World Y=").append(y).append(y == groundY ? " (Ground Surface)" : " (+" + (y - groundY) + " above ground)").append(" ---\n");
            for (int z = centerZ - r; z <= centerZ + r; z++) {
                sb.append(String.format(Locale.US, "Z=%-5d | ", z));
                for (int x = centerX - r; x <= centerX + r; x++) {
                    String id = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(x, y, z));
                    char ch;
                    if (BuildBlueprintVisualizer.isAir(id) || isGroundFoliage(id)) ch = '.';
                    else if (isCoreManMadeBlock(id)) ch = glyphForStructuralBlock(id);
                    else if (isContextualLogOrTerracotta(id) && hasAdjacentCoreManMade(world, x, y, z)) ch = 'L';
                    else if ("water".equals(id)) ch = '~';
                    else if (isNaturalGroundBlock(id)) ch = '=';
                    else ch = 'T';
                    sb.append(ch);
                }
                sb.append(span <= 25 ? "" : "").append('\n');
            }
        }
        return sb.toString().trim();
    }

    // =========================================================================
    // 5. LIVE SERVER GAZE CONE, HUMAN SPEAKER GAZE & FULL OBSERVATION REPORT
    // =========================================================================

    public static String buildPanoramicAndStructureSection(ServerPlayer self, int radius) {
        ServerLevel level = self.serverLevel();
        BlockPos center = self.blockPosition();
        WorldReader reader = forServerLevel(level, self, radius);
        int groundY = estimateNaturalGroundY(reader, center.getX(), center.getY(), center.getZ());

        StringBuilder sb = new StringBuilder();
        sb.append(formatCompassReference(self.getYRot(), groundY)).append('\n');

        // 1. Panoramic Multi-Ray Forward Vision Cone (up to 64m!)
        sb.append("Forward Vision Cone (64m multi-ray scan):\n");
        Vec3 eye = self.getEyePosition();
        int[][] angles = {
                {0, 0},     // Dead Ahead
                {-25, 0},   // Ahead-Left
                {25, 0},    // Ahead-Right
                {0, -18},   // Upper Ahead (roofs/treetops)
                {0, 18}     // Lower Ahead (foundation/ground)
        };
        String[] labels = {"Dead Ahead", "Ahead-Left (-25°)", "Ahead-Right (+25°)", "Upward Ahead", "Downward Ahead"};
        Set<BlockPos> seenHits = new HashSet<>();
        int rayHits = 0;
        for (int i = 0; i < angles.length; i++) {
            Vec3 dir = Vec3.directionFromRotation(
                    Mth.clamp(self.getXRot() + angles[i][1], -89.0F, 89.0F),
                    self.getYRot() + angles[i][0]
            );
            BlockHitResult hit = level.clip(new ClipContext(eye, eye.add(dir.scale(64.0)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, self));
            if (hit.getType() == HitResult.Type.BLOCK) {
                BlockPos hp = hit.getBlockPos();
                if (!seenHits.add(hp) && i > 0) continue;
                rayHits++;
                double d = Math.sqrt(eye.distanceToSqr(Vec3.atCenterOf(hp)));
                String bid = reader.blockPathAt(hp.getX(), hp.getY(), hp.getZ());
                sb.append(String.format(Locale.US, "  • %-18s : %s at [%d, %d, %d] (%.1fm, %s face)\n",
                        labels[i], bid, hp.getX(), hp.getY(), hp.getZ(), d, hit.getDirection().getName()));
            }
        }
        if (rayHits == 0) {
            sb.append("  • Clear open sky / horizon ahead (> 64m)\n");
        }

        // 2. Detect Connected Structures & Buildings Nearby (with exact bounding boxes & directions!)
        List<DetectedStructure> structures = detectNearbyStructures(reader, center.getX(), center.getY(), center.getZ(), Math.max(radius, 24));
        if (!structures.isEmpty()) {
            sb.append("Detected Nearby Structures / Buildings (exact 3D bounds — natural earth excluded):\n");
            for (int i = 0; i < Math.min(6, structures.size()); i++) {
                DetectedStructure s = structures.get(i);
                String rel = describeRelativePosition(self.getX(), self.getY(), self.getZ(), self.getYRot(),
                        s.centerX(), s.minY(), s.centerZ());
                sb.append(String.format(Locale.US,
                        "  • Structure #%d: %dx%dx%d (%d blocks) | Bounds: X=[%d..%d], Y=[%d..%d] (ground Y=%d), Z=[%d..%d]\n"
                                + "    Direction: %s | Materials: %s\n",
                        s.index(), s.sizeX(), s.sizeY(), s.sizeZ(), s.totalBlocks(),
                        s.minX(), s.maxX(), s.minY(), s.maxY(), s.naturalGroundY(), s.minZ(), s.maxZ(),
                        rel, s.topMaterialsSummary(5)));
            }
        } else {
            sb.append("Detected Nearby Structures / Buildings: (none within ").append(Math.max(radius, 24)).append("m — natural landscape)\n");
        }

        // 3. Human Players' Relative Direction & Exact Eye-Gaze Target!
        List<ServerPlayer> humans = level.getEntitiesOfClass(ServerPlayer.class, self.getBoundingBox().inflate(64.0), p -> p != self);
        if (!humans.isEmpty()) {
            sb.append("Human Player Spatial & Gaze Tracking:\n");
            for (ServerPlayer p : humans) {
                sb.append("  • ").append(describePlayerGazeAndRelation(self, p, reader, structures)).append('\n');
            }
        }

        // 4. Top-Down 2D Spatial Radar Map
        sb.append(renderTopDownRadarMap(reader, center.getX(), center.getY(), center.getZ(), self.getYRot(), Math.min(12, Math.max(8, radius))));
        return sb.toString();
    }

    /**
     * Concise (< 10 lines) instant spatial & speaker-gaze brief attached directly to incoming Minecraft chat messages
     * so when a player points at a building and says "remove this building" or "put a roof there", the agent immediately
     * knows the exact coordinates, direction, ground surface Y, and full 3D bounding box of the structure!
     */
    public static String buildLiveChatSpatialBrief(ServerPlayer self, String speakerName) {
        if (self == null || self.isRemoved()) return "";
        ServerLevel level = self.serverLevel();
        BlockPos c = self.blockPosition();
        WorldReader reader = forServerLevel(level, self, 28);
        int groundY = estimateNaturalGroundY(reader, c.getX(), c.getY(), c.getZ());
        List<DetectedStructure> structures = detectNearbyStructures(reader, c.getX(), c.getY(), c.getZ(), 28);

        StringBuilder sb = new StringBuilder();
        DirectionAxes ax = computeAxes(self.getYRot());
        sb.append(String.format(Locale.US,
                "\n[Live Spatial Awareness] You ('%s') are at [%d, %d, %d] (natural ground Y=%d) facing %s (Left=%s, Right=%s, Back=%s).\n",
                self.getGameProfile().getName(), c.getX(), c.getY(), c.getZ(), groundY,
                ax.forwardLabel, ax.leftLabel, ax.rightLabel, ax.backLabel));

        ServerPlayer speaker = null;
        if (speakerName != null && !speakerName.isBlank()) {
            for (ServerPlayer p : level.getServer().getPlayerList().getPlayers()) {
                if (p != self && p.getGameProfile().getName().equalsIgnoreCase(speakerName.trim())) {
                    speaker = p;
                    break;
                }
            }
        }
        if (speaker != null && speaker.serverLevel() == level) {
            sb.append("[Speaker Position & Gaze] ").append(describePlayerGazeAndRelation(self, speaker, reader, structures)).append('\n');
        }
        if (!structures.isEmpty()) {
            sb.append("[Nearby Detected Structures] ");
            List<String> items = new ArrayList<>();
            for (int i = 0; i < Math.min(3, structures.size()); i++) {
                DetectedStructure s = structures.get(i);
                items.add(String.format(Locale.US, "#%d (%dx%dx%d, %d blocks at X=[%d..%d], Y=[%d..%d], Z=[%d..%d], ground Y=%d, %s)",
                        s.index(), s.sizeX(), s.sizeY(), s.sizeZ(), s.totalBlocks(),
                        s.minX(), s.maxX(), s.minY(), s.maxY(), s.minZ(), s.maxZ(), s.naturalGroundY(),
                        s.topMaterialsSummary(3)));
            }
            sb.append(String.join(" ; ", items)).append('\n');
        }
        return sb.toString();
    }

    private static String describePlayerGazeAndRelation(
            ServerPlayer self,
            ServerPlayer human,
            WorldReader reader,
            List<DetectedStructure> structures
    ) {
        String rel = describeRelativePosition(self.getX(), self.getY(), self.getZ(), self.getYRot(),
                human.getX(), human.getY(), human.getZ());
        DirectionAxes hAx = computeAxes(human.getYRot());
        Vec3 hEye = human.getEyePosition();
        Vec3 hLook = human.getViewVector(1.0F);
        BlockHitResult hit = human.serverLevel().clip(new ClipContext(
                hEye, hEye.add(hLook.scale(64.0)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, human));

        String gazeNote;
        if (hit.getType() == HitResult.Type.BLOCK) {
            BlockPos gp = hit.getBlockPos();
            String bid = reader.blockPathAt(gp.getX(), gp.getY(), gp.getZ());
            DetectedStructure hitStruct = null;
            for (DetectedStructure s : structures) {
                if (s.containsOrTouches(gp.getX(), gp.getY(), gp.getZ(), 1)) {
                    hitStruct = s;
                    break;
                }
            }
            if (hitStruct == null) {
                hitStruct = extractConnectedStructureAt(reader, gp.getX(), gp.getY(), gp.getZ(), 2048);
            }
            if (hitStruct != null && hitStruct.totalBlocks() >= 3) {
                gazeNote = String.format(Locale.US,
                        "looking directly at %s [%d, %d, %d] -> Structure (%dx%dx%d, %d blocks, exact bounds X=[%d..%d], Y=[%d..%d], Z=[%d..%d], natural ground Y=%d)",
                        bid, gp.getX(), gp.getY(), gp.getZ(),
                        hitStruct.sizeX(), hitStruct.sizeY(), hitStruct.sizeZ(), hitStruct.totalBlocks(),
                        hitStruct.minX(), hitStruct.maxX(), hitStruct.minY(), hitStruct.maxY(), hitStruct.minZ(), hitStruct.maxZ(),
                        hitStruct.naturalGroundY());
            } else {
                gazeNote = String.format(Locale.US, "looking at %s [%d, %d, %d]", bid, gp.getX(), gp.getY(), gp.getZ());
            }
        } else {
            gazeNote = "looking toward open sky/horizon " + hAx.forwardLabel;
        }
        return String.format(Locale.US, "%s is at [%d, %d, %d] (%s from you), facing %s, %s",
                human.getGameProfile().getName(), human.getBlockX(), human.getBlockY(), human.getBlockZ(),
                rel, hAx.forwardLabel, gazeNote);
    }

    // =========================================================================
    // 6. DESTRUCTIVE-SCALE & CRATER GUARDRAILS (`/fill` & `mc_mine_area`)
    // =========================================================================

    /**
     * Checks a `/fill` command before execution so an accidental coordinate mistake never carves a 500x500 crater.
     * Returns null if safe to execute, or a clear spatial guardrail explanation if blocked.
     */
    public static String checkFillCommandGuardrail(String rawCommand, Vec3 originPos, boolean confirmLarge) {
        if (confirmLarge || rawCommand == null) return null;
        String clean = rawCommand.trim().replaceFirst("^/+", "").trim();
        String[] tok = clean.split("\\s+");
        if (tok.length < 8 || !"fill".equalsIgnoreCase(tok[0])) return null;

        Integer x1 = parseCoordToken(tok[1], originPos.x);
        Integer y1 = parseCoordToken(tok[2], originPos.y);
        Integer z1 = parseCoordToken(tok[3], originPos.z);
        Integer x2 = parseCoordToken(tok[4], originPos.x);
        Integer y2 = parseCoordToken(tok[5], originPos.y);
        Integer z2 = parseCoordToken(tok[6], originPos.z);
        if (x1 == null || y1 == null || z1 == null || x2 == null || y2 == null || z2 == null) return null;

        long sx = Math.abs((long) x2 - x1) + 1L;
        long sy = Math.abs((long) y2 - y1) + 1L;
        long sz = Math.abs((long) z2 - z1) + 1L;
        long vol = sx * sy * sz;

        if (sx > 40 || sz > 40 || vol > 12_000L) {
            return String.format(Locale.US,
                    "Safety Guardrail Blocked Massive `/fill`: [%d,%d,%d]..[%d,%d,%d] spans %dx%dx%d = %,d blocks! "
                            + "Running a massive `/fill` blindly risks carving a giant crater in the terrain. "
                            + "To remove a building cleanly with ZERO terrain damage, call `mc_remove_structure(x, y, z)` (or inspect bounds first with `mc_observe` / `mc_inspect_area`). "
                            + "If the user explicitly requested a massive >12,000-block `/fill`, pass `confirm_large=true`.",
                    x1, y1, z1, x2, y2, z2, sx, sy, sz, vol);
        }
        return null;
    }

    private static Integer parseCoordToken(String token, double origin) {
        try {
            if (token.startsWith("~")) {
                String rest = token.substring(1).trim();
                double off = rest.isEmpty() ? 0.0 : Double.parseDouble(rest);
                return (int) Math.floor(origin + off);
            }
            return (int) Math.floor(Double.parseDouble(token));
        } catch (Exception e) {
            return null;
        }
    }

    // =========================================================================
    // 7. BLOCK CLASSIFICATION (MAN-MADE STRUCTURES VS NATURAL EARTH/TREES)
    // =========================================================================

    public static boolean isCoreManMadeBlock(String rawId) {
        String id = BuildBlueprintVisualizer.baseBlockId(rawId);
        if (BuildBlueprintVisualizer.isAir(id) || isNaturalGroundBlock(id) || isGroundFoliage(id)) return false;
        return id.endsWith("_planks") || id.endsWith("_stairs") || id.endsWith("_slab")
                || "cobblestone".equals(id) || "mossy_cobblestone".equals(id)
                || id.endsWith("_bricks") || "bricks".equals(id) || "brick_wall".equals(id)
                || id.startsWith("smooth_") || id.startsWith("polished_") || id.startsWith("cut_")
                || id.startsWith("chiseled_") || id.startsWith("waxed_") || id.startsWith("stripped_")
                || id.endsWith("_wall") || id.endsWith("_fence") || id.endsWith("_fence_gate")
                || id.contains("glass") || "iron_bars".equals(id) || "chain".equals(id)
                || id.endsWith("_door") || id.endsWith("_trapdoor")
                || id.endsWith("_wool") || id.endsWith("_carpet") || id.contains("concrete")
                || id.endsWith("glazed_terracotta")
                || "crafting_table".equals(id) || id.contains("furnace") || "smoker".equals(id)
                || "chest".equals(id) || "trapped_chest".equals(id) || "ender_chest".equals(id)
                || "barrel".equals(id) || "anvil".equals(id) || "chipped_anvil".equals(id) || "damaged_anvil".equals(id)
                || "bookshelf".equals(id) || "chiseled_bookshelf".equals(id) || "lectern".equals(id)
                || "loom".equals(id) || "stonecutter".equals(id) || "grindstone".equals(id)
                || "smithing_table".equals(id) || "cartography_table".equals(id) || "fletching_table".equals(id)
                || id.contains("torch") || id.contains("lantern") || "ladder".equals(id) || "scaffolding".equals(id)
                || id.endsWith("_bed") || "bell".equals(id) || "composter".equals(id) || "hay_block".equals(id)
                || id.contains("sign") || id.endsWith("_banner")
                || id.contains("copper") && !id.endsWith("_ore")
                || id.startsWith("quartz_") || id.startsWith("purpur_") || id.contains("prismarine")
                || id.contains("piston") || "observer".equals(id) || "hopper".equals(id)
                || "dropper".equals(id) || "dispenser".equals(id) || "repeater".equals(id) || "comparator".equals(id)
                || "redstone_lamp".equals(id) || "redstone_wire".equals(id) || "lever".equals(id)
                || id.endsWith("_button") || id.endsWith("_pressure_plate") || id.endsWith("rail")
                || "note_block".equals(id) || "jukebox".equals(id) || "enchanting_table".equals(id) || "brewing_stand".equals(id);
    }

    public static boolean isContextualLogOrTerracotta(String rawId) {
        String id = BuildBlueprintVisualizer.baseBlockId(rawId);
        return id.endsWith("_log") || id.endsWith("_wood") || id.endsWith("_stem") || id.endsWith("_hyphae")
                || "terracotta".equals(id) || (id.endsWith("_terracotta") && !id.endsWith("glazed_terracotta"));
    }

    public static boolean isNaturalGroundBlock(String rawId) {
        String id = BuildBlueprintVisualizer.baseBlockId(rawId);
        return "grass_block".equals(id) || "dirt".equals(id) || "coarse_dirt".equals(id) || "rooted_dirt".equals(id)
                || "podzol".equals(id) || "mycelium".equals(id) || "mud".equals(id) || "clay".equals(id)
                || "dirt_path".equals(id) || "farmland".equals(id)
                || "stone".equals(id) || "deepslate".equals(id) || "granite".equals(id) || "diorite".equals(id)
                || "andesite".equals(id) || "tuff".equals(id) || "calcite".equals(id) || "dripstone_block".equals(id)
                || "bedrock".equals(id) || "sand".equals(id) || "red_sand".equals(id) || "sandstone".equals(id)
                || "red_sandstone".equals(id) || "gravel".equals(id) || "netherrack".equals(id)
                || "end_stone".equals(id) || "soul_sand".equals(id) || "soul_soil".equals(id) || "basalt".equals(id)
                || "water".equals(id) || "lava".equals(id) || "ice".equals(id) || "packed_ice".equals(id)
                || "blue_ice".equals(id) || "snow_block".equals(id) || "moss_block".equals(id)
                || id.endsWith("_ore") || id.startsWith("raw_");
    }

    private static boolean isGroundFoliage(String id) {
        return "short_grass".equals(id) || "grass".equals(id) || "tall_grass".equals(id)
                || "fern".equals(id) || "large_fern".equals(id) || "dead_bush".equals(id)
                || "dandelion".equals(id) || "poppy".equals(id) || id.endsWith("_tulip")
                || "azure_bluet".equals(id) || "oxeye_daisy".equals(id) || "cornflower".equals(id)
                || "allium".equals(id) || "blue_orchid".equals(id) || "lily_of_the_valley".equals(id)
                || "sunflower".equals(id) || "lilac".equals(id) || "rose_bush".equals(id) || "peony".equals(id)
                || "snow".equals(id) || "vine".equals(id) || "sugar_cane".equals(id);
    }

    private static boolean isFragileFirstOnDemolish(String id) {
        return id.contains("torch") || id.contains("lantern") || id.endsWith("_door")
                || id.contains("sign") || id.endsWith("_button") || "lever".equals(id)
                || "ladder".equals(id) || id.endsWith("_carpet") || id.endsWith("_bed")
                || id.endsWith("_pressure_plate") || "redstone_wire".equals(id);
    }

    private static boolean hasAdjacentCoreManMade(WorldReader world, int x, int y, int z) {
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    if (isCoreManMadeBlock(world.blockPathAt(x + dx, y + dy, z + dz))) return true;
                }
            }
        }
        return false;
    }

    private static boolean isLikelyWildTreeLog(WorldReader world, int x, int y, int z) {
        if (hasAdjacentCoreManMade(world, x, y, z)) return false;
        for (int dy = 1; dy <= 6; dy++) {
            String above = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(x, y + dy, z));
            if (above.endsWith("_leaves")) return true;
            if (isCoreManMadeBlock(above)) return false;
        }
        return false;
    }

    public static int estimateNaturalGroundY(WorldReader world, int x, int refY, int z) {
        int top = Math.min(refY + 24, world.topNonAirY(x, z, refY));
        for (int y = top; y >= refY - 24; y--) {
            String id = BuildBlueprintVisualizer.baseBlockId(world.blockPathAt(x, y, z));
            if (isNaturalGroundBlock(id) && !"water".equals(id)) {
                return y;
            }
        }
        return refY - 1;
    }

    private static int estimatePerimeterGroundY(WorldReader world, int minX, int minY, int minZ, int maxX, int maxZ) {
        List<Integer> samples = new ArrayList<>();
        int[][] probes = {
                {minX - 1, minZ - 1}, {maxX + 1, minZ - 1},
                {minX - 1, maxZ + 1}, {maxX + 1, maxZ + 1},
                {(minX + maxX) / 2, minZ - 1}, {(minX + maxX) / 2, maxZ + 1},
                {minX - 1, (minZ + maxZ) / 2}, {maxX + 1, (minZ + maxZ) / 2}
        };
        for (int[] p : probes) {
            samples.add(estimateNaturalGroundY(world, p[0], minY + 2, p[1]));
        }
        samples.sort(Integer::compareTo);
        return samples.isEmpty() ? (minY - 1) : samples.get(samples.size() / 2);
    }

    private static String formatTopMap(Map<String, Integer> counts, int limit) {
        List<Map.Entry<String, Integer>> list = new ArrayList<>(counts.entrySet());
        list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        List<String> out = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, list.size()); i++) {
            out.add(list.get(i).getKey() + "(" + list.get(i).getValue() + ")");
        }
        return String.join(", ", out);
    }

    private static double distSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x1 - x2, dy = y1 - y2, dz = z1 - z2;
        return dx * dx + dy * dy + dz * dz;
    }

    private static long packXZ(int x, int z) {
        return (((long) x) << 32) ^ (z & 0xFFFFFFFFL);
    }
}
