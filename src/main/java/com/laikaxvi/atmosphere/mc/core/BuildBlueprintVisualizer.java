package com.laikaxvi.atmosphere.mc.core;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import java.util.concurrent.ConcurrentHashMap;

/**
 * 3D Voxel Blueprint Compiler, Multi-Angle Visual Renderer, Isometric PNG Generator,
 * and Architectural / Structural Critic for Atmosphere agents.
 *
 * Lets the agent design, SEE, critique, and refine a structure before placing a single block:
 *  - Supports intuitive ASCII Y-layer grids (`legend` + `layers`), composable 3D architectural
 *    primitives (`shapes`: `floor`, `walls`, `hollow_box`, `box`, `pillars`, `gable_roof`,
 *    `pyramid_roof`, `doorway`, `window`, `line`, `set`, `clear`), and explicit `blocks` lists.
 *  - Renders Front Elevation, Side Elevation, Top Roof View, 3D Isometric ASCII Silhouette,
 *    and Layer-by-Layer Floorplans directly into text, PLUS a color-shaded 3D Isometric PNG
 *    saved under `<workspace>/blueprints/<name>.png`.
 *  - Audits structural soundness: floating/disconnected blocks, interior walkable area & headroom,
 *    2-block-tall doorway accessibility, live world terrain fit/foundation overhang, and material counts.
 */
public final class BuildBlueprintVisualizer {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public record RelVoxel(int dx, int dy, int dz, String blockId) {}

    public record WorldBlockPlacement(int x, int y, int z, String blockId) {}

    public interface WorldTerrainProbe {
        boolean isReplaceableAt(int x, int y, int z);
        boolean isSolidSupportAt(int x, int y, int z);
        boolean hasEntityObstruction(int minX, int minY, int minZ, int maxX, int maxY, int maxZ);
        Map<String, Integer> inventoryCounts();
        boolean isCreativeMode();
    }

    public static final class CompiledBlueprint {
        public final String name;
        public final int originX;
        public final int originY;
        public final int originZ;
        public final int sizeX;
        public final int sizeY;
        public final int sizeZ;
        /** Map from packed relative coords `(dx, dy, dz)` (normalized `0..size-1`) to normalized block path (e.g. `oak_planks`). */
        public final String[][][] grid;
        public final Map<String, Character> blockSymbols;
        public final Map<String, Integer> materialCounts;
        public final List<String> warnings;
        public final String continuitySummary;

        CompiledBlueprint(
                String name,
                int originX,
                int originY,
                int originZ,
                int sizeX,
                int sizeY,
                int sizeZ,
                String[][][] grid,
                Map<String, Character> blockSymbols,
                Map<String, Integer> materialCounts,
                List<String> warnings,
                String continuitySummary
        ) {
            this.name = name;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
            this.sizeX = sizeX;
            this.sizeY = sizeY;
            this.sizeZ = sizeZ;
            this.grid = grid;
            this.blockSymbols = blockSymbols;
            this.materialCounts = materialCounts;
            this.warnings = warnings;
            this.continuitySummary = continuitySummary == null ? "" : continuitySummary;
        }

        public int totalBlocks() {
            int sum = 0;
            for (int c : materialCounts.values()) sum += c;
            return sum;
        }

        /**
         * Returns world placements ordered bottom-up (`dy = 0 -> sizeY-1`), placing structural/opaque blocks
         * before fragile attached blocks (torches, lanterns, doors, glass panes, ladders) so nothing pops off.
         * Two-block doors (`half=upper`) are placed atomically with their `half=lower` base so 1 door item is used.
         */
        public List<WorldBlockPlacement> orderedWorldPlacements() {
            List<RelVoxel> structural = new ArrayList<>();
            List<RelVoxel> attached = new ArrayList<>();
            for (int y = 0; y < sizeY; y++) {
                for (int z = 0; z < sizeZ; z++) {
                    for (int x = 0; x < sizeX; x++) {
                        String b = grid[y][z][x];
                        if (b == null || b.isEmpty() || isAir(b)) continue;
                        if (isUpperDoorHalf(b)) continue;
                        RelVoxel rv = new RelVoxel(x, y, z, b);
                        if (isFragileAttachment(b)) attached.add(rv);
                        else structural.add(rv);
                    }
                }
            }
            // Serpentine scan per Y layer so the builder sweeps smoothly across each layer without zig-zag teleporting
            Comparator<RelVoxel> layerSweep = Comparator
                    .comparingInt(RelVoxel::dy)
                    .thenComparingInt(RelVoxel::dz)
                    .thenComparingInt(v -> (v.dz() % 2 == 0) ? v.dx() : -v.dx());
            structural.sort(layerSweep);
            attached.sort(layerSweep);

            List<WorldBlockPlacement> out = new ArrayList<>(structural.size() + attached.size());
            for (RelVoxel v : structural) {
                out.add(new WorldBlockPlacement(originX + v.dx(), originY + v.dy(), originZ + v.dz(), v.blockId()));
            }
            for (RelVoxel v : attached) {
                out.add(new WorldBlockPlacement(originX + v.dx(), originY + v.dy(), originZ + v.dz(), v.blockId()));
            }
            return out;
        }
    }

    private final Path blueprintsDir;
    private final Map<String, CompiledBlueprint> memoryCache = new ConcurrentHashMap<>();

    public BuildBlueprintVisualizer(Path workspaceDir) {
        this.blueprintsDir = workspaceDir.resolve("blueprints");
        try {
            Files.createDirectories(this.blueprintsDir);
        } catch (Exception ignored) {}
    }

    public CompiledBlueprint getBlueprint(String name) {
        String key = sanitizeName(name);
        CompiledBlueprint cached = memoryCache.get(key);
        if (cached != null) return cached;
        Path jsonFile = blueprintsDir.resolve(key + ".json");
        if (Files.isRegularFile(jsonFile)) {
            try {
                JsonObject spec = JsonParser.parseString(Files.readString(jsonFile, StandardCharsets.UTF_8)).getAsJsonObject();
                CompiledBlueprint loaded = compile(spec, spec.has("originX") ? spec.get("originX").getAsInt() : 0,
                        spec.has("originY") ? spec.get("originY").getAsInt() : 64,
                        spec.has("originZ") ? spec.get("originZ").getAsInt() : 0);
                memoryCache.put(key, loaded);
                return loaded;
            } catch (Exception ignored) {}
        }
        return null;
    }

    /**
     * Compiles a blueprint JSON specification, saves `<name>.json` and `<name>.png`, runs structural &
     * terrain diagnostics, and returns a rich multi-angle visual report for the model.
     */
    public String previewAndSave(JsonObject spec, int defaultOriginX, int defaultOriginY, int defaultOriginZ, WorldTerrainProbe probe) {
        int ox = optInt(spec, "origin_x", optInt(spec, "originX", optInt(spec, "x", defaultOriginX)));
        int oy = optInt(spec, "origin_y", optInt(spec, "originY", optInt(spec, "y", defaultOriginY)));
        int oz = optInt(spec, "origin_z", optInt(spec, "originZ", optInt(spec, "z", defaultOriginZ)));

        CompiledBlueprint bp = compile(spec, ox, oy, oz);
        if (bp.totalBlocks() == 0) {
            return "Blueprint contains 0 non-air blocks. Provide `layers` + `legend`, `shapes` (e.g. floor, walls, gable_roof, doorway, window), or `blocks`.";
        }

        memoryCache.put(bp.name, bp);

        // Persist JSON spec & render color-shaded Isometric 3D PNG
        Path jsonPath = blueprintsDir.resolve(bp.name + ".json");
        Path pngPath = blueprintsDir.resolve(bp.name + ".png");
        try {
            JsonObject toSave = spec.deepCopy();
            toSave.addProperty("name", bp.name);
            toSave.addProperty("originX", bp.originX);
            toSave.addProperty("originY", bp.originY);
            toSave.addProperty("originZ", bp.originZ);
            Files.writeString(jsonPath, GSON.toJson(toSave) + "\n", StandardCharsets.UTF_8);
            renderIsometricPng(bp, pngPath);
        } catch (Exception ignored) {}

        return formatVisualReport(bp, pngPath, probe);
    }

    public CompiledBlueprint compile(JsonObject spec, int originX, int originY, int originZ) {
        String name = sanitizeName(optStr(spec, "name", "structure"));
        Map<String, String> rawVoxels = new LinkedHashMap<>();

        // 1. Parse symbol legend (optional; sensible defaults always available too)
        Map<Character, String> legend = defaultSymbolLegend();
        if (spec.has("legend") && spec.get("legend").isJsonObject()) {
            JsonObject legObj = spec.getAsJsonObject("legend");
            for (String k : legObj.keySet()) {
                if (!k.isEmpty()) {
                    legend.put(k.charAt(0), normalizeBlockId(legObj.get(k).getAsString()));
                }
            }
        }

        // 2. Parse ASCII Y-layers (`layers`: [ ["LLLLL", "L...L", ...], ... ])
        if (spec.has("layers") && spec.get("layers").isJsonArray()) {
            JsonArray layers = spec.getAsJsonArray("layers");
            for (int y = 0; y < layers.size(); y++) {
                JsonElement layerEl = layers.get(y);
                List<String> rows = new ArrayList<>();
                if (layerEl.isJsonArray()) {
                    for (JsonElement r : layerEl.getAsJsonArray()) rows.add(r.getAsString());
                } else if (layerEl.isJsonPrimitive()) {
                    for (String r : layerEl.getAsString().split("\\r?\\n|/")) rows.add(r);
                }
                for (int z = 0; z < rows.size(); z++) {
                    String row = rows.get(z);
                    for (int x = 0; x < row.length(); x++) {
                        char ch = row.charAt(x);
                        if (ch == '.' || ch == ' ' || ch == '_') {
                            rawVoxels.remove(key(x, y, z));
                            continue;
                        }
                        String blockId = legend.getOrDefault(ch, "oak_planks");
                        if (isAir(blockId)) rawVoxels.remove(key(x, y, z));
                        else rawVoxels.put(key(x, y, z), blockId);
                    }
                }
            }
        }

        // 3. Parse composable 3D architectural shapes (`shapes`: [ { "type": "walls", ... }, ... ])
        if (spec.has("shapes") && spec.get("shapes").isJsonArray()) {
            for (JsonElement el : spec.getAsJsonArray("shapes")) {
                if (el.isJsonObject()) {
                    applyShape(rawVoxels, el.getAsJsonObject());
                }
            }
        }

        // 4. Parse explicit `blocks`: [ {"x":0,"y":0,"z":0,"block":"cobblestone"}, ... ]
        if (spec.has("blocks") && spec.get("blocks").isJsonArray()) {
            for (JsonElement el : spec.getAsJsonArray("blocks")) {
                if (!el.isJsonObject()) continue;
                JsonObject b = el.getAsJsonObject();
                int dx = optInt(b, "dx", optInt(b, "x", 0));
                int dy = optInt(b, "dy", optInt(b, "y", 0));
                int dz = optInt(b, "dz", optInt(b, "z", 0));
                String id = normalizeBlockId(optStr(b, "block", optStr(b, "id", "cobblestone")));
                if (isAir(id)) rawVoxels.remove(key(dx, dy, dz));
                else rawVoxels.put(key(dx, dy, dz), id);
            }
        }

        if (rawVoxels.isEmpty()) {
            return new CompiledBlueprint(name, originX, originY, originZ, 0, 0, 0,
                    new String[0][0][0], Map.of(), Map.of(), List.of("Blueprint is empty."), "");
        }

        // Compute bounding box & normalize to 0..size-1 (shifting origin if negative offsets were used)
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        List<RelVoxel> parsedList = new ArrayList<>(rawVoxels.size());
        for (var e : rawVoxels.entrySet()) {
            String[] parts = e.getKey().split(",");
            int x = Integer.parseInt(parts[0]);
            int y = Integer.parseInt(parts[1]);
            int z = Integer.parseInt(parts[2]);
            minX = Math.min(minX, x); maxX = Math.max(maxX, x);
            minY = Math.min(minY, y); maxY = Math.max(maxY, y);
            minZ = Math.min(minZ, z); maxZ = Math.max(maxZ, z);
            parsedList.add(new RelVoxel(x, y, z, e.getValue()));
        }

        // Allow 1 extra Y layer headroom if a 1-block bottom door needs its automatic upper door half at maxY+1
        boolean needsDoorHeadroom = false;
        for (RelVoxel v : parsedList) {
            if (v.dy() == maxY && isDoorBlock(baseBlockId(v.blockId())) && !isUpperDoorHalf(v.blockId())) {
                needsDoorHeadroom = true;
                break;
            }
        }
        int sizeX = Math.min(64, maxX - minX + 1);
        int sizeY = Math.min(64, maxY - minY + 1 + (needsDoorHeadroom ? 1 : 0));
        int sizeZ = Math.min(64, maxZ - minZ + 1);
        String[][][] grid = new String[sizeY][sizeZ][sizeX];

        for (RelVoxel v : parsedList) {
            int nx = v.dx() - minX;
            int ny = v.dy() - minY;
            int nz = v.dz() - minZ;
            if (nx >= 0 && nx < sizeX && ny >= 0 && ny < sizeY && nz >= 0 && nz < sizeZ) {
                grid[ny][nz][nx] = v.blockId();
            }
        }

        // Run automatic 3D block continuity & neighbor rotation pass (stairs, corner miters, log axes, fences/panes/walls, doors, gates, wall torches)
        String continuitySummary = applyContinuityAndRotations(grid, sizeX, sizeY, sizeZ);

        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int y = 0; y < sizeY; y++) {
            for (int z = 0; z < sizeZ; z++) {
                for (int x = 0; x < sizeX; x++) {
                    String b = grid[y][z][x];
                    if (isAir(b) || isUpperDoorHalf(b)) continue;
                    counts.merge(baseBlockId(b), 1, Integer::sum);
                }
            }
        }

        Map<String, Character> symbols = assignDisplaySymbols(counts.keySet());
        List<String> warnings = auditStructure(grid, sizeX, sizeY, sizeZ);
        if (!continuitySummary.isEmpty()) {
            warnings.add("✓ Block Continuity & Orientation: " + continuitySummary);
        }
        return new CompiledBlueprint(
                name,
                originX + minX,
                originY + minY,
                originZ + minZ,
                sizeX, sizeY, sizeZ,
                grid, symbols, counts, warnings, continuitySummary
        );
    }

    private static void applyShape(Map<String, String> voxels, JsonObject s) {
        String type = optStr(s, "type", "box").toLowerCase(Locale.ROOT);
        String block = normalizeBlockId(optStr(s, "block", "oak_planks"));
        int x1 = optInt(s, "x1", optInt(s, "x", 0));
        int y1 = optInt(s, "y1", optInt(s, "y", 0));
        int z1 = optInt(s, "z1", optInt(s, "z", 0));
        int w = optInt(s, "width", optInt(s, "w", 0));
        int h = optInt(s, "height", optInt(s, "h", 0));
        int d = optInt(s, "depth", optInt(s, "d", 0));
        int x2 = s.has("x2") ? optInt(s, "x2", x1) : (w > 0 ? x1 + w - 1 : x1);
        int y2 = s.has("y2") ? optInt(s, "y2", y1) : (h > 0 ? y1 + h - 1 : y1);
        int z2 = s.has("z2") ? optInt(s, "z2", z1) : (d > 0 ? z1 + d - 1 : z1);
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);

        switch (type) {
            case "floor", "ceiling", "platform" -> {
                for (int x = minX; x <= maxX; x++) {
                    for (int z = minZ; z <= maxZ; z++) putOrClear(voxels, x, minY, z, block);
                }
            }
            case "box", "fill", "clear" -> {
                String b = "clear".equals(type) ? "air" : block;
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        for (int x = minX; x <= maxX; x++) putOrClear(voxels, x, y, z, b);
                    }
                }
            }
            case "walls", "ring" -> {
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        for (int x = minX; x <= maxX; x++) {
                            if (x == minX || x == maxX || z == minZ || z == maxZ) {
                                putOrClear(voxels, x, y, z, block);
                            }
                        }
                    }
                }
            }
            case "hollow_box", "room" -> {
                String floorBlock = normalizeBlockId(optStr(s, "floor_block", block));
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        for (int x = minX; x <= maxX; x++) {
                            boolean boundary = x == minX || x == maxX || z == minZ || z == maxZ || y == minY || y == maxY;
                            if (boundary) {
                                putOrClear(voxels, x, y, z, y == minY ? floorBlock : block);
                            } else {
                                putOrClear(voxels, x, y, z, "air");
                            }
                        }
                    }
                }
            }
            case "pillars", "corners" -> {
                String pBlock = isPillarBlock(baseBlockId(block)) && !block.contains("[") ? block + "[axis=y]" : block;
                int[][] corners = {{minX, minZ}, {maxX, minZ}, {minX, maxZ}, {maxX, maxZ}};
                for (int[] c : corners) {
                    for (int y = minY; y <= maxY; y++) putOrClear(voxels, c[0], y, c[1], pBlock);
                }
            }
            case "fence", "pen", "enclosure", "pasture" -> {
                String fenceBlock = s.has("block") ? block : "oak_fence";
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        for (int x = minX; x <= maxX; x++) {
                            if (x == minX || x == maxX || z == minZ || z == maxZ) {
                                putOrClear(voxels, x, y, z, fenceBlock);
                            }
                        }
                    }
                }
                boolean withGate = !s.has("gate") || s.get("gate").isJsonNull() || s.get("gate").getAsBoolean();
                if (withGate && (maxX - minX >= 2 || maxZ - minZ >= 2)) {
                    String gateBlock = normalizeBlockId(optStr(s, "gate_block", matchingGateForFence(baseBlockId(fenceBlock))));
                    String side = optStr(s, "gate_side", "south").toLowerCase(Locale.ROOT);
                    int gx = (minX + maxX) / 2;
                    int gz = (minZ + maxZ) / 2;
                    switch (side) {
                        case "north" -> putOrClear(voxels, gx, minY, minZ, gateBlock + "[facing=south]");
                        case "west" -> putOrClear(voxels, minX, minY, gz, gateBlock + "[facing=east]");
                        case "east" -> putOrClear(voxels, maxX, minY, gz, gateBlock + "[facing=west]");
                        default -> putOrClear(voxels, gx, minY, maxZ, gateBlock + "[facing=north]");
                    }
                }
            }
            case "doorway", "opening" -> {
                int dx = optInt(s, "x", (minX + maxX) / 2);
                int dy = optInt(s, "y", minY);
                int dz = optInt(s, "z", minZ);
                int height = Math.max(2, optInt(s, "height", 2));
                int width = Math.max(1, optInt(s, "width", 1));
                boolean alongZ = optStr(s, "axis", "x").equalsIgnoreCase("z");
                for (int wOff = 0; wOff < width; wOff++) {
                    for (int hOff = 0; hOff < height; hOff++) {
                        int tx = alongZ ? dx : dx + wOff;
                        int tz = alongZ ? dz + wOff : dz;
                        putOrClear(voxels, tx, dy + hOff, tz, "air");
                    }
                }
            }
            case "window" -> {
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        for (int x = minX; x <= maxX; x++) {
                            putOrClear(voxels, x, y, z, optStr(s, "block", "glass_pane"));
                        }
                    }
                }
            }
            case "gable_roof" -> {
                boolean alongZ = optStr(s, "axis", "z").equalsIgnoreCase("z");
                int overhang = optInt(s, "overhang", 0);
                int rx1 = minX - overhang, rx2 = maxX + overhang;
                int rz1 = minZ - overhang, rz2 = maxZ + overhang;
                int span = alongZ ? (rx2 - rx1 + 1) : (rz2 - rz1 + 1);
                int steps = (span + 1) / 2;
                String baseRoof = baseBlockId(block);
                boolean stairRoof = isStairBlock(baseRoof) && !block.contains("[");
                String defaultGable = matchingFullBlockForRoof(baseRoof);
                String gableFill = normalizeBlockId(optStr(s, "gable_block", defaultGable));
                String ridgeCap = s.has("ridge_block")
                        ? normalizeBlockId(optStr(s, "ridge_block", block))
                        : (stairRoof ? matchingSlabForStairs(baseRoof) + "[type=bottom]" : block);

                for (int step = 0; step < steps; step++) {
                    int ry = minY + step;
                    if (alongZ) {
                        int lx = rx1 + step;
                        int rx = rx2 - step;
                        for (int z = rz1; z <= rz2; z++) {
                            if (lx == rx) {
                                putOrClear(voxels, lx, ry, z, ridgeCap);
                            } else {
                                putOrClear(voxels, lx, ry, z, stairRoof ? baseRoof + "[facing=east,half=bottom]" : block);
                                putOrClear(voxels, rx, ry, z, stairRoof ? baseRoof + "[facing=west,half=bottom]" : block);
                            }
                            // Fill gable end triangles with matching wall planks/stone (never sideways stairs!)
                            if ((z == minZ || z == maxZ) && step > 0) {
                                for (int gx = lx + 1; gx < rx; gx++) {
                                    putOrClear(voxels, gx, ry, z, gableFill);
                                }
                            }
                        }
                    } else {
                        int nz = rz1 + step;
                        int sz = rz2 - step;
                        for (int x = rx1; x <= rx2; x++) {
                            if (nz == sz) {
                                putOrClear(voxels, x, ry, nz, ridgeCap);
                            } else {
                                putOrClear(voxels, x, ry, nz, stairRoof ? baseRoof + "[facing=south,half=bottom]" : block);
                                putOrClear(voxels, x, ry, sz, stairRoof ? baseRoof + "[facing=north,half=bottom]" : block);
                            }
                            if ((x == minX || x == maxX) && step > 0) {
                                for (int gz = nz + 1; gz < sz; gz++) {
                                    putOrClear(voxels, x, ry, gz, gableFill);
                                }
                            }
                        }
                    }
                }
            }
            case "pyramid_roof", "hip_roof" -> {
                String baseRoof = baseBlockId(block);
                boolean stairRoof = isStairBlock(baseRoof) && !block.contains("[");
                String apexCap = s.has("ridge_block")
                        ? normalizeBlockId(optStr(s, "ridge_block", block))
                        : (stairRoof ? matchingSlabForStairs(baseRoof) + "[type=bottom]" : block);
                int step = 0;
                while (minX + step <= maxX - step && minZ + step <= maxZ - step) {
                    int ry = minY + step;
                    int xLo = minX + step, xHi = maxX - step;
                    int zLo = minZ + step, zHi = maxZ - step;
                    for (int x = xLo; x <= xHi; x++) {
                        for (int z = zLo; z <= zHi; z++) {
                            if (x == xLo || x == xHi || z == zLo || z == zHi) {
                                if (xLo == xHi && zLo == zHi) {
                                    putOrClear(voxels, x, ry, z, apexCap);
                                } else if (!stairRoof) {
                                    putOrClear(voxels, x, ry, z, block);
                                } else if (z == zLo && x > xLo && x < xHi) {
                                    putOrClear(voxels, x, ry, z, baseRoof + "[facing=south,half=bottom]");
                                } else if (z == zHi && x > xLo && x < xHi) {
                                    putOrClear(voxels, x, ry, z, baseRoof + "[facing=north,half=bottom]");
                                } else if (x == xLo) {
                                    // West edge + NW/SW corners (continuity pass miters corners into outer_right/outer_left!)
                                    putOrClear(voxels, x, ry, z, baseRoof + "[facing=east,half=bottom]");
                                } else {
                                    // East edge + NE/SE corners
                                    putOrClear(voxels, x, ry, z, baseRoof + "[facing=west,half=bottom]");
                                }
                            }
                        }
                    }
                    step++;
                }
            }
            case "line" -> {
                String lineBlock = block;
                if (isPillarBlock(baseBlockId(block)) && !block.contains("[")) {
                    if (y1 == y2 && z1 == z2 && x1 != x2) lineBlock = block + "[axis=x]";
                    else if (y1 == y2 && x1 == x2 && z1 != z2) lineBlock = block + "[axis=z]";
                    else if (x1 == x2 && z1 == z2 && y1 != y2) lineBlock = block + "[axis=y]";
                }
                int steps = Math.max(1, Math.max(Math.abs(x2 - x1), Math.max(Math.abs(y2 - y1), Math.abs(z2 - z1))));
                for (int i = 0; i <= steps; i++) {
                    int lx = (int) Math.round(x1 + (x2 - x1) * (i / (double) steps));
                    int ly = (int) Math.round(y1 + (y2 - y1) * (i / (double) steps));
                    int lz = (int) Math.round(z1 + (z2 - z1) * (i / (double) steps));
                    putOrClear(voxels, lx, ly, lz, lineBlock);
                }
            }
            default -> putOrClear(voxels, x1, y1, z1, block);
        }
    }

    /**
     * Audits the 3D voxel model for common architectural mistakes so the agent fixes them BEFORE building!
     */
    private static List<String> auditStructure(String[][][] grid, int sx, int sy, int sz) {
        List<String> notes = new ArrayList<>();

        // 1. Connected-to-foundation (Y=0) floating block check via 6-neighbor + diagonal-roof BFS
        boolean[][][] grounded = new boolean[sy][sz][sx];
        Queue<int[]> q = new ArrayDeque<>();
        int baseBlocks = 0;
        for (int z = 0; z < sz; z++) {
            for (int x = 0; x < sx; x++) {
                if (!isAir(grid[0][z][x])) {
                    grounded[0][z][x] = true;
                    q.add(new int[]{x, 0, z});
                    baseBlocks++;
                }
            }
        }
        if (baseBlocks == 0) {
            notes.add("⚠ No blocks exist on the bottom layer (Y=0) — entire structure would float!");
        }
        int[][] dirs = {{1,0,0},{-1,0,0},{0,1,0},{0,-1,0},{0,0,1},{0,0,-1},
                {1,1,0},{-1,1,0},{0,1,1},{0,1,-1},{1,-1,0},{-1,-1,0},{0,-1,1},{0,-1,-1}};
        while (!q.isEmpty()) {
            int[] cur = q.poll();
            for (int[] d : dirs) {
                int nx = cur[0] + d[0], ny = cur[1] + d[1], nz = cur[2] + d[2];
                if (nx >= 0 && nx < sx && ny >= 0 && ny < sy && nz >= 0 && nz < sz) {
                    if (!grounded[ny][nz][nx] && !isAir(grid[ny][nz][nx])) {
                        grounded[ny][nz][nx] = true;
                        q.add(new int[]{nx, ny, nz});
                    }
                }
            }
        }
        int floatingCount = 0;
        int sampleFx = -1, sampleFy = -1, sampleFz = -1;
        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    if (!isAir(grid[y][z][x]) && !grounded[y][nzSafe(z, sz)][nxSafe(x, sx)]) {
                        floatingCount++;
                        if (sampleFx < 0) { sampleFx = x; sampleFy = y; sampleFz = z; }
                    }
                }
            }
        }
        if (floatingCount > 0) {
            notes.add(String.format(Locale.US,
                    "⚠ %d disconnected floating block(s) detected (e.g. %s at local [%d, %d, %d]) — connect them with pillars/walls or remove them.",
                    floatingCount, grid[sampleFy][sampleFz][sampleFx], sampleFx, sampleFy, sampleFz));
        }

        // 2. For building-sized footprints (>= 4x3x4), audit interior walkable headroom & 1x2 doorway entrance!
        if (sx >= 4 && sy >= 3 && sz >= 4) {
            int interiorStandableTiles = 0;
            int crampedTiles = 0;
            boolean hasExteriorDoorway = false;

            for (int z = 1; z < sz - 1; z++) {
                for (int x = 1; x < sx - 1; x++) {
                    // Find floor at y=0 or y=1
                    for (int floorY = 0; floorY <= 1 && floorY + 2 < sy; floorY++) {
                        boolean solidFloor = !isAir(grid[floorY][z][x]);
                        boolean airFeet = isPassableInBlueprint(grid[floorY + 1][z][x]);
                        boolean airHead = isPassableInBlueprint(grid[floorY + 2][z][x]);
                        if (solidFloor && airFeet && airHead) {
                            interiorStandableTiles++;
                            break;
                        } else if (solidFloor && airFeet && !airHead) {
                            crampedTiles++;
                        }
                    }
                }
            }

            // Check perimeter for at least one 2-block-tall walkable opening/door at y=0..1 or y=1..2
            for (int baseY = 0; baseY <= Math.min(1, sy - 2); baseY++) {
                for (int x = 0; x < sx; x++) {
                    if ((isDoorOrAir(grid[baseY][0][x]) && isDoorOrAir(grid[baseY + 1][0][x]))
                            || (isDoorOrAir(grid[baseY][sz - 1][x]) && isDoorOrAir(grid[baseY + 1][sz - 1][x]))) {
                        hasExteriorDoorway = true;
                        break;
                    }
                }
                for (int z = 0; z < sz && !hasExteriorDoorway; z++) {
                    if ((isDoorOrAir(grid[baseY][z][0]) && isDoorOrAir(grid[baseY + 1][z][0]))
                            || (isDoorOrAir(grid[baseY][z][sx - 1]) && isDoorOrAir(grid[baseY + 1][z][sx - 1]))) {
                        hasExteriorDoorway = true;
                        break;
                    }
                }
            }

            if (interiorStandableTiles == 0) {
                notes.add("⚠ Interior has 0 walkable 2-block-tall floor tiles (looks like a solid filled mass rather than a hollow room). Use `hollow_box` or `walls` + `floor` if building a room.");
            } else {
                if (crampedTiles > interiorStandableTiles) {
                    notes.add("⚠ Most interior tiles have only 1-block headroom (crawl height!) — raise walls/roof by at least 1-2 blocks.");
                }
                if (!hasExteriorDoorway) {
                    notes.add("⚠ Structure has an interior room (" + interiorStandableTiles + " walkable tiles) but NO 2-block-tall doorway/entrance on the outer walls!");
                } else {
                    notes.add("✓ Architectural check passed: " + interiorStandableTiles + " walkable interior floor tiles with >=2-block headroom and a reachable doorway.");
                }
            }
        }
        if (notes.isEmpty()) {
            notes.add("✓ Structural connectivity check passed (all blocks grounded to foundation).");
        }
        return notes;
    }

    private static int nxSafe(int x, int sx) { return Math.max(0, Math.min(sx - 1, x)); }
    private static int nzSafe(int z, int sz) { return Math.max(0, Math.min(sz - 1, z)); }

    private String formatVisualReport(CompiledBlueprint bp, Path pngPath, WorldTerrainProbe probe) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== 3D Blueprint Visual Preview: '").append(bp.name).append("' ===\n");
        sb.append(String.format(Locale.US, "Footprint: %dx%dx%d (W=%d, H=%d, D=%d) | Total Blocks: %d | World Origin: [%d, %d, %d]\n",
                bp.sizeX, bp.sizeY, bp.sizeZ, bp.sizeX, bp.sizeY, bp.sizeZ, bp.totalBlocks(),
                bp.originX, bp.originY, bp.originZ));
        if (Files.isRegularFile(pngPath)) {
            sb.append("Rendered 3D Isometric PNG: ").append(pngPath.toAbsolutePath()).append("\n");
        }

        // Symbol Legend & Bill of Materials
        sb.append("\n[Symbol Legend & Materials Needed]\n");
        Map<String, Integer> inv = probe != null ? probe.inventoryCounts() : Map.of();
        boolean creative = probe != null && probe.isCreativeMode();
        for (var e : bp.materialCounts.entrySet()) {
            char sym = bp.blockSymbols.getOrDefault(e.getKey(), '#');
            int need = e.getValue();
            if (probe != null && !creative) {
                int have = countMatchingInventory(inv, e.getKey());
                String status = have >= need ? "✓ have " + have : "⚠ missing " + (need - have) + " (have " + have + ")";
                sb.append(String.format(Locale.US, "  [%c] %-20s : %d needed (%s)\n", sym, e.getKey(), need, status));
            } else {
                sb.append(String.format(Locale.US, "  [%c] %-20s : %d blocks\n", sym, e.getKey(), need));
            }
        }

        // Structural & Live Site Diagnostics
        sb.append("\n[Structural & Site Critique]\n");
        for (String w : bp.warnings) {
            sb.append("  ").append(w).append("\n");
        }
        if (probe != null) {
            int unsupportedBase = 0;
            int totalBase = 0;
            int obstructedWorldBlocks = 0;
            for (int z = 0; z < bp.sizeZ; z++) {
                for (int x = 0; x < bp.sizeX; x++) {
                    if (!isAir(bp.grid[0][z][x])) {
                        totalBase++;
                        if (!probe.isSolidSupportAt(bp.originX + x, bp.originY - 1, bp.originZ + z)) {
                            unsupportedBase++;
                        }
                    }
                    for (int y = 0; y < bp.sizeY; y++) {
                        if (!isAir(bp.grid[y][z][x]) && !probe.isReplaceableAt(bp.originX + x, bp.originY + y, bp.originZ + z)) {
                            obstructedWorldBlocks++;
                        }
                    }
                }
            }
            if (totalBase > 0 && unsupportedBase > 0) {
                sb.append(String.format(Locale.US,
                        "  ⚠ Site Terrain Alert: %d/%d foundation blocks at Y=%d overhang air/water (consider lowering origin_y or building foundation pillars).\n",
                        unsupportedBase, totalBase, bp.originY));
            } else if (totalBase > 0) {
                sb.append("  ✓ Site Foundation: Solid ground directly supports the Y=").append(bp.originY).append(" footprint.\n");
            }
            if (obstructedWorldBlocks > 0) {
                sb.append("  ⚠ Site Obstruction: ").append(obstructedWorldBlocks)
                        .append(" existing world block(s) occupy the build volume (clear with `mc_mine_area` or shift origin).\n");
            }
        }

        // 1. Front Elevation (looking North from South face: z = sizeZ-1 -> 0) & Side Elevation (looking West from East face)
        sb.append("\n[Front Elevation (X across, Y up)]          [Side Elevation (Z across, Y up)]\n");
        for (int y = bp.sizeY - 1; y >= 0; y--) {
            StringBuilder frontRow = new StringBuilder();
            for (int x = 0; x < Math.min(bp.sizeX, 32); x++) {
                char ch = '.';
                for (int z = bp.sizeZ - 1; z >= 0; z--) {
                    String b = bp.grid[y][z][x];
                    if (!isAir(b)) {
                        ch = symbolForCell(bp, b, false);
                        break;
                    }
                }
                frontRow.append(ch);
            }
            StringBuilder sideRow = new StringBuilder();
            for (int z = 0; z < Math.min(bp.sizeZ, 32); z++) {
                char ch = '.';
                for (int x = bp.sizeX - 1; x >= 0; x--) {
                    String b = bp.grid[y][z][x];
                    if (!isAir(b)) {
                        ch = symbolForCell(bp, b, false);
                        break;
                    }
                }
                sideRow.append(ch);
            }
            sb.append(String.format(Locale.US, "Y+%02d | %-34s Y+%02d | %s\n", y, frontRow, y, sideRow));
        }

        // 2. Top-Down Roof / Footprint Projection (shows stair slope direction arrows > < v ^ and corner miters +!)
        sb.append("\n[Top-Down View (X across, Z down; stair slopes: `>`=east, `<`=west, `v`=south, `^`=north, `+`=corner miter)]\n");
        for (int z = 0; z < Math.min(bp.sizeZ, 24); z++) {
            sb.append(String.format(Locale.US, "Z+%02d | ", z));
            for (int x = 0; x < Math.min(bp.sizeX, 36); x++) {
                char ch = '.';
                for (int y = bp.sizeY - 1; y >= 0; y--) {
                    String b = bp.grid[y][z][x];
                    if (!isAir(b)) {
                        ch = symbolForCell(bp, b, true);
                        break;
                    }
                }
                sb.append(ch);
            }
            sb.append('\n');
        }

        // 3. Key Horizontal Y-Slice Cross-Sections (so he sees interior room layout, doorway & roof progression!)
        List<Integer> slices = selectRepresentativeLayers(bp.sizeY);
        sb.append("\n[Horizontal Floorplan Slices (`.` = open interior/air)]\n");
        for (int y : slices) {
            sb.append("--- Layer Y+").append(y).append(" (world Y=").append(bp.originY + y).append(") ---\n");
            for (int z = 0; z < Math.min(bp.sizeZ, 20); z++) {
                sb.append("  ");
                for (int x = 0; x < Math.min(bp.sizeX, 36); x++) {
                    String b = bp.grid[y][z][x];
                    sb.append(isAir(b) ? '.' : symbolForCell(bp, b, true));
                }
                sb.append('\n');
            }
        }

        sb.append("\nIf the silhouette, doorway, or proportions look off, adjust and call `mc_preview_build` again. ")
                .append("Once happy with how it looks, construct it with `mc_build_blueprint(name=\"").append(bp.name)
                .append("\", fly=true/false, tempo=\"slow|normal|fast|burst\")`.");
        return sb.toString();
    }

    private static List<Integer> selectRepresentativeLayers(int sizeY) {
        List<Integer> out = new ArrayList<>();
        if (sizeY <= 6) {
            for (int y = 0; y < sizeY; y++) out.add(y);
        } else {
            out.add(0);
            out.add(1);
            out.add(2);
            out.add(sizeY / 2);
            out.add(sizeY - 2);
            out.add(sizeY - 1);
        }
        return out.stream().distinct().toList();
    }

    /**
     * Pure-pixel software isometric 3D voxel PNG renderer (zero Graphics2D font/X11 dependencies,
     * 100% safe on headless Linux & Windows JVMs). Draws top, left, and right shaded faces per voxel!
     */
    public static void renderIsometricPng(CompiledBlueprint bp, Path outPng) throws Exception {
        int tileHalfW = 10;
        int tileHalfH = 5;
        int blockH = 11;

        int spanW = (bp.sizeX + bp.sizeZ) * tileHalfW + 60;
        int spanH = (bp.sizeX + bp.sizeZ) * tileHalfH + bp.sizeY * blockH + 60;
        int width = Math.max(220, Math.min(1400, spanW));
        int height = Math.max(220, Math.min(1400, spanH));

        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        // Dark slate studio background
        for (int py = 0; py < height; py++) {
            for (int px = 0; px < width; px++) {
                img.setRGB(px, py, 0xFF141820);
            }
        }

        int centerX = (bp.sizeZ * tileHalfW) + 30;
        int baseTopY = height - (bp.sizeX + bp.sizeZ) * tileHalfH - 25;

        // Painter's algorithm back-to-front: y ascending, x ascending, z ascending
        for (int y = 0; y < bp.sizeY; y++) {
            for (int x = 0; x < bp.sizeX; x++) {
                for (int z = 0; z < bp.sizeZ; z++) {
                    String b = bp.grid[y][z][x];
                    if (isAir(b)) continue;
                    int baseRgb = colorForBlock(b);
                    int sx = centerX + (x - z) * tileHalfW;
                    int sy = baseTopY + (x + z) * tileHalfH - y * blockH;
                    drawIsoCube(img, sx, sy, tileHalfW, tileHalfH, blockH, baseRgb);
                }
            }
        }
        if (outPng.getParent() != null) Files.createDirectories(outPng.getParent());
        ImageIO.write(img, "PNG", outPng.toFile());
    }

    private static void drawIsoCube(BufferedImage img, int cx, int cy, int hw, int hh, int bh, int rgb) {
        int topCol = shade(rgb, 1.15);
        int leftCol = shade(rgb, 0.86);
        int rightCol = shade(rgb, 0.68);
        int edgeCol = shade(rgb, 0.45);
        int w = img.getWidth();
        int h = img.getHeight();

        // Top diamond + Left face + Right face via exact scanline column offsets
        for (int dx = -hw; dx <= hw; dx++) {
            int px = cx + dx;
            if (px < 0 || px >= w) continue;
            int dyDiamond = (Math.abs(dx) * hh) / Math.max(1, hw);
            int topYStart = cy - hh + dyDiamond;
            int topYEnd = cy + hh - dyDiamond;

            for (int py = topYStart; py <= topYEnd; py++) {
                if (py >= 0 && py < h) {
                    boolean border = (py == topYStart || py == topYEnd || Math.abs(dx) == hw);
                    img.setRGB(px, py, border ? edgeCol : topCol);
                }
            }

            int sideStart = topYEnd + 1;
            int sideEnd = topYEnd + bh;
            int faceCol = dx < 0 ? leftCol : rightCol;
            for (int py = sideStart; py <= sideEnd; py++) {
                if (py >= 0 && py < h) {
                    boolean border = (py == sideEnd || dx == -hw || dx == 0 || dx == hw);
                    img.setRGB(px, py, border ? edgeCol : faceCol);
                }
            }
        }
    }

    private static int shade(int rgb, double mult) {
        int r = Math.min(255, Math.max(0, (int) (((rgb >> 16) & 0xFF) * mult)));
        int g = Math.min(255, Math.max(0, (int) (((rgb >> 8) & 0xFF) * mult)));
        int b = Math.min(255, Math.max(0, (int) ((rgb & 0xFF) * mult)));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private static int colorForBlock(String rawSpec) {
        String id = baseBlockId(rawSpec);
        if (id.contains("glass")) return 0x8FD8F8;
        if (id.contains("spruce")) return 0x6B4C35;
        if (id.contains("birch")) return 0xD7CB9B;
        if (id.contains("dark_oak")) return 0x432B18;
        if (id.contains("cherry")) return 0xE5B2BC;
        if (id.contains("log") || id.contains("wood")) return 0x6F5234;
        if (id.contains("plank") || id.contains("stairs") || id.contains("slab") || id.contains("fence")) return 0xB8945F;
        if (id.contains("brick") && !id.contains("stone")) return 0x9B4B3B;
        if (id.contains("cobble") || id.contains("stone") || id.contains("andesite") || id.contains("deepslate")) return 0x7E8287;
        if (id.contains("dirt") || id.contains("mud")) return 0x866043;
        if (id.contains("grass") || id.contains("leaves") || id.contains("moss")) return 0x5E9D34;
        if (id.contains("sand") || id.contains("sandstone")) return 0xDDD3A0;
        if (id.contains("torch") || id.contains("lantern") || id.contains("glow") || id.contains("gold")) return 0xF9D352;
        if (id.contains("door") || id.contains("trapdoor")) return 0x9A6E3E;
        if (id.contains("wool") || id.contains("quartz") || id.contains("snow") || id.contains("calcite")) return 0xECEFF2;
        if (id.contains("iron")) return 0xD6D6D6;
        if (id.contains("copper")) return 0xC16A49;
        if (id.contains("diamond") || id.contains("prismarine")) return 0x4CE2D6;
        return 0x9EA7B8;
    }

    private static Map<Character, String> defaultSymbolLegend() {
        Map<Character, String> m = new HashMap<>();
        m.put('S', "cobblestone");
        m.put('B', "stone_bricks");
        m.put('L', "oak_log");
        m.put('W', "oak_planks");
        m.put('P', "oak_planks");
        m.put('G', "glass_pane");
        m.put('D', "oak_door");
        m.put('R', "oak_stairs");
        m.put('T', "torch");
        m.put('C', "crafting_table");
        m.put('F', "furnace");
        m.put('H', "chest");
        m.put('#', "cobblestone");
        return m;
    }

    private static Map<String, Character> assignDisplaySymbols(Set<String> blockIds) {
        Map<String, Character> out = new LinkedHashMap<>();
        Set<Character> used = new HashSet<>(Set.of('.', ' '));
        String fallbackPool = "#@%*+=ABCDEFHIJKMNOPQUVXYZ123456789";
        for (String b : blockIds) {
            char preferred = preferredCharFor(b);
            if (!used.contains(preferred)) {
                used.add(preferred);
                out.put(b, preferred);
                continue;
            }
            char upper = Character.toUpperCase(b.charAt(0));
            if (!used.contains(upper)) {
                used.add(upper);
                out.put(b, upper);
                continue;
            }
            for (int i = 0; i < fallbackPool.length(); i++) {
                char c = fallbackPool.charAt(i);
                if (!used.contains(c)) {
                    used.add(c);
                    out.put(b, c);
                    break;
                }
            }
        }
        return out;
    }

    private static char preferredCharFor(String b) {
        if (b.contains("log")) return 'L';
        if (b.contains("plank")) return 'W';
        if (b.contains("glass")) return 'G';
        if (b.contains("door")) return 'D';
        if (b.contains("stair") || b.contains("roof")) return 'R';
        if (b.contains("cobble") || b.contains("stone")) return 'S';
        if (b.contains("torch") || b.contains("lantern")) return 'T';
        if (b.contains("brick")) return 'B';
        if (b.contains("dirt")) return 'd';
        return Character.toUpperCase(b.charAt(0));
    }

    private static int countMatchingInventory(Map<String, Integer> inv, String blockPath) {
        String wanted = baseBlockId(blockPath);
        int total = 0;
        for (var e : inv.entrySet()) {
            String k = baseBlockId(e.getKey());
            if (k.equals(wanted)) total += e.getValue();
        }
        return total;
    }

    public static String normalizeBlockId(String raw) {
        if (raw == null) return "air";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("minecraft:")) s = s.substring("minecraft:".length());
        if (s.isEmpty() || "none".equals(s) || "empty".equals(s)) return "air";
        int br = s.indexOf('[');
        if (br > 0 && s.endsWith("]")) {
            String base = s.substring(0, br).trim();
            Map<String, String> props = parseStateProps(s);
            return formatBlockSpec(base, props);
        }
        return s;
    }

    public static String baseBlockId(String spec) {
        if (spec == null) return "air";
        String s = spec.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("minecraft:")) s = s.substring("minecraft:".length());
        int br = s.indexOf('[');
        if (br >= 0) s = s.substring(0, br).trim();
        return s.isEmpty() ? "air" : s;
    }

    public static Map<String, String> parseStateProps(String spec) {
        Map<String, String> out = new LinkedHashMap<>();
        if (spec == null) return out;
        int open = spec.indexOf('[');
        int close = spec.lastIndexOf(']');
        if (open < 0 || close <= open + 1) return out;
        String inner = spec.substring(open + 1, close);
        for (String pair : inner.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = pair.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                String v = pair.substring(eq + 1).trim().toLowerCase(Locale.ROOT);
                if (!k.isEmpty() && !v.isEmpty()) out.put(k, v);
            }
        }
        return out;
    }

    public static String formatBlockSpec(String baseId, Map<String, String> props) {
        if (props == null || props.isEmpty()) return baseId;
        StringBuilder sb = new StringBuilder(baseId).append('[');
        boolean first = true;
        for (var e : props.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.append(']').toString();
    }

    public static boolean isAir(String id) {
        String b = baseBlockId(id);
        return b.isEmpty() || "air".equals(b) || "cave_air".equals(b) || "void_air".equals(b);
    }

    public static boolean isUpperDoorHalf(String spec) {
        if (spec == null || !isDoorBlock(baseBlockId(spec))) return false;
        return "upper".equals(parseStateProps(spec).get("half"));
    }

    private static boolean isPassableInBlueprint(String id) {
        String b = baseBlockId(id);
        return isAir(b) || b.contains("torch") || isDoorBlock(b) || b.contains("sign")
                || b.contains("carpet") || b.contains("pressure_plate") || b.contains("button")
                || b.endsWith("_fence_gate");
    }

    private static boolean isDoorOrAir(String id) {
        String b = baseBlockId(id);
        return isAir(b) || isDoorBlock(b) || b.endsWith("_fence_gate");
    }

    private static boolean isFragileAttachment(String id) {
        String b = baseBlockId(id);
        return b.contains("torch") || b.contains("lantern") || isDoorBlock(b)
                || b.contains("ladder") || b.contains("sign") || b.contains("button")
                || b.contains("lever") || b.contains("bed") || b.contains("carpet");
    }

    private static char symbolForCell(CompiledBlueprint bp, String spec, boolean directionalStairs) {
        String base = baseBlockId(spec);
        if (directionalStairs && isStairBlock(base)) {
            Map<String, String> props = parseStateProps(spec);
            String shape = props.getOrDefault("shape", "straight");
            if (!"straight".equals(shape)) return '+';
            return switch (props.getOrDefault("facing", "north")) {
                case "east" -> '>';
                case "west" -> '<';
                case "south" -> 'v';
                case "north" -> '^';
                default -> bp.blockSymbols.getOrDefault(base, 'R');
            };
        }
        return bp.blockSymbols.getOrDefault(base, '#');
    }

    // =========================================================================
    // 3D ARCHITECTURAL CONTINUITY & AUTO-ROTATION ENGINE
    // =========================================================================

    private static final String[] CARDINALS = {"north", "east", "south", "west"};
    private static final int[][] CARDINAL_DXZ = {{0, -1}, {1, 0}, {0, 1}, {-1, 0}};

    private static int dirIndex(String dir) {
        return switch (dir) {
            case "north" -> 0;
            case "east" -> 1;
            case "south" -> 2;
            case "west" -> 3;
            default -> 0;
        };
    }

    private static String rotateCW(String dir) {
        return CARDINALS[(dirIndex(dir) + 1) & 3];
    }

    private static String rotateCCW(String dir) {
        return CARDINALS[(dirIndex(dir) + 3) & 3];
    }

    private static String oppositeDir(String dir) {
        return CARDINALS[(dirIndex(dir) + 2) & 3];
    }

    public static boolean isStairBlock(String base) {
        return base.endsWith("_stairs");
    }

    public static boolean isSlabBlock(String base) {
        return base.endsWith("_slab");
    }

    public static boolean isDoorBlock(String base) {
        return base.endsWith("_door") && !base.contains("trapdoor");
    }

    public static boolean isFenceBlock(String base) {
        return base.endsWith("_fence");
    }

    public static boolean isFenceGateBlock(String base) {
        return base.endsWith("_fence_gate");
    }

    public static boolean isPaneOrBarsBlock(String base) {
        return base.endsWith("glass_pane") || "iron_bars".equals(base);
    }

    public static boolean isWallBlock(String base) {
        return base.endsWith("_wall") && !base.contains("torch") && !base.contains("sign")
                && !base.contains("banner") && !base.contains("skull") && !base.contains("head")
                && !base.contains("fan") && !base.contains("coral");
    }

    public static boolean isPillarBlock(String base) {
        return base.endsWith("_log") || base.endsWith("_wood") || base.endsWith("_stem")
                || base.endsWith("_hyphae") || base.endsWith("_pillar")
                || "basalt".equals(base) || "polished_basalt".equals(base)
                || "chain".equals(base) || "hay_block".equals(base) || "bone_block".equals(base);
    }

    private static boolean isOpaqueWallLike(String spec) {
        if (isAir(spec)) return false;
        String b = baseBlockId(spec);
        return !isStairBlock(b) && !isSlabBlock(b) && !isDoorBlock(b)
                && !isFenceBlock(b) && !isFenceGateBlock(b) && !isPaneOrBarsBlock(b)
                && !isFragileAttachment(b);
    }

    private static String matchingSlabForStairs(String stairBase) {
        String stem = stairBase.substring(0, stairBase.length() - "_stairs".length());
        return stem + "_slab";
    }

    private static String matchingFullBlockForRoof(String roofBase) {
        if (!roofBase.endsWith("_stairs")) return roofBase;
        String stem = roofBase.substring(0, roofBase.length() - "_stairs".length());
        if (Set.of("oak", "spruce", "birch", "jungle", "acacia", "dark_oak", "mangrove", "cherry", "bamboo", "crimson", "warped").contains(stem)) {
            return stem + "_planks";
        }
        if (stem.endsWith("_brick")) return stem + "s";
        if ("brick".equals(stem)) return "bricks";
        if (stem.endsWith("_tile")) return stem + "s";
        return stem;
    }

    private static String matchingGateForFence(String fenceBase) {
        if (fenceBase.endsWith("_fence") && !"nether_brick_fence".equals(fenceBase)) {
            return fenceBase + "_gate";
        }
        return "oak_fence_gate";
    }

    private static String cellAt(String[][][] grid, int sx, int sy, int sz, int x, int y, int z) {
        if (x < 0 || x >= sx || y < 0 || y >= sy || z < 0 || z >= sz) return null;
        return grid[y][z][x];
    }

    private static String applyContinuityAndRotations(String[][][] grid, int sx, int sy, int sz) {
        int orientedStairs = 0;
        int miteredCorners = 0;
        int alignedPillars = 0;
        int connectedJoins = 0;
        int completedDoors = 0;

        // 1. Complete 2-block doors (`half=lower` + `half=upper`) & pair double-door hinges
        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    String spec = grid[y][z][x];
                    if (isAir(spec)) continue;
                    String base = baseBlockId(spec);
                    if (!isDoorBlock(base)) continue;
                    Map<String, String> props = parseStateProps(spec);
                    if ("upper".equals(props.get("half"))) continue;

                    // Skip if the block below is already the lower half of this same door
                    String below = cellAt(grid, sx, sy, sz, x, y - 1, z);
                    if (below != null && baseBlockId(below).equals(base) && "lower".equals(parseStateProps(below).get("half"))) {
                        props.put("half", "upper");
                        Map<String, String> belowProps = parseStateProps(below);
                        props.putIfAbsent("facing", belowProps.getOrDefault("facing", "south"));
                        props.putIfAbsent("hinge", belowProps.getOrDefault("hinge", "left"));
                        grid[y][z][x] = formatBlockSpec(base, props);
                        continue;
                    }

                    boolean wallX = !isAir(cellAt(grid, sx, sy, sz, x - 1, y, z)) || !isAir(cellAt(grid, sx, sy, sz, x + 1, y, z));
                    boolean wallZ = !isAir(cellAt(grid, sx, sy, sz, x, y, z - 1)) || !isAir(cellAt(grid, sx, sy, sz, x, y, z + 1));
                    if (!props.containsKey("facing")) {
                        if (wallX && !wallZ) {
                            props.put("facing", z < sz / 2 ? "south" : "north");
                        } else if (wallZ && !wallX) {
                            props.put("facing", x < sx / 2 ? "east" : "west");
                        } else {
                            props.put("facing", "south");
                        }
                    }
                    if (!props.containsKey("hinge")) {
                        String f = props.get("facing");
                        int[] rightVec = CARDINAL_DXZ[dirIndex(rotateCW(f))];
                        String rightNeighbor = cellAt(grid, sx, sy, sz, x + rightVec[0], y, z + rightVec[1]);
                        int[] leftVec = CARDINAL_DXZ[dirIndex(rotateCCW(f))];
                        String leftNeighbor = cellAt(grid, sx, sy, sz, x + leftVec[0], y, z + leftVec[1]);
                        if (rightNeighbor != null && isDoorBlock(baseBlockId(rightNeighbor))) {
                            props.put("hinge", "left");
                        } else if (leftNeighbor != null && isDoorBlock(baseBlockId(leftNeighbor))) {
                            props.put("hinge", "right");
                        } else {
                            props.put("hinge", "left");
                        }
                    }
                    props.put("half", "lower");
                    grid[y][z][x] = formatBlockSpec(base, props);
                    completedDoors++;

                    if (y + 1 < sy) {
                        String above = grid[y + 1][z][x];
                        if (isAir(above) || baseBlockId(above).equals(base)) {
                            Map<String, String> upProps = new LinkedHashMap<>(props);
                            upProps.put("half", "upper");
                            grid[y + 1][z][x] = formatBlockSpec(base, upProps);
                        }
                    }
                }
            }
        }

        // 2. Infer stair slope `facing` & `half` from 3D neighbor ascent/descent & roof geometry
        String[][][] inferredStairFacing = new String[sy][sz][sx];
        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    String spec = grid[y][z][x];
                    if (isAir(spec)) continue;
                    String base = baseBlockId(spec);
                    if (!isStairBlock(base)) continue;
                    Map<String, String> props = parseStateProps(spec);
                    if (props.containsKey("facing")) {
                        inferredStairFacing[y][z][x] = props.get("facing");
                        orientedStairs++;
                        continue;
                    }
                    int bestScore = Integer.MIN_VALUE;
                    String bestDir = null;
                    boolean tied = false;
                    for (int d = 0; d < 4; d++) {
                        int dx = CARDINAL_DXZ[d][0];
                        int dz = CARDINAL_DXZ[d][1];
                        int score = 0;
                        String upAhead = cellAt(grid, sx, sy, sz, x + dx, y + 1, z + dz);
                        String downBehind = cellAt(grid, sx, sy, sz, x - dx, y - 1, z - dz);
                        String aheadSame = cellAt(grid, sx, sy, sz, x + dx, y, z + dz);
                        String behindSame = cellAt(grid, sx, sy, sz, x - dx, y, z - dz);

                        if (!isAir(upAhead)) score += 7;
                        if (!isAir(downBehind)) score += 5;
                        if (!isAir(aheadSame) && !isStairBlock(baseBlockId(aheadSame)) && isAir(behindSame)) score += 4;
                        if (isOpaqueWallLike(behindSame) && isAir(aheadSame)) score -= 6;

                        // Slight bias toward center of blueprint so outer eaves always slope upward toward the roof peak!
                        double centerDx = (sx - 1) * 0.5 - x;
                        double centerDz = (sz - 1) * 0.5 - z;
                        if (dx * centerDx + dz * centerDz > 0.25) score += 1;

                        if (score > bestScore) {
                            bestScore = score;
                            bestDir = CARDINALS[d];
                            tied = false;
                        } else if (score == bestScore) {
                            tied = true;
                        }
                    }
                    inferredStairFacing[y][z][x] = (!tied && bestDir != null) ? bestDir : (bestDir != null ? bestDir : "north");
                }
            }
        }

        // Write stair `facing` + `half` first so Pass 3 can compute exact corner miters across all neighbors
        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    String spec = grid[y][z][x];
                    if (isAir(spec) || !isStairBlock(baseBlockId(spec))) continue;
                    String base = baseBlockId(spec);
                    Map<String, String> props = parseStateProps(spec);
                    if (!props.containsKey("facing")) {
                        props.put("facing", inferredStairFacing[y][z][x] != null ? inferredStairFacing[y][z][x] : "north");
                        orientedStairs++;
                    }
                    if (!props.containsKey("half")) {
                        boolean solidAbove = isOpaqueWallLike(cellAt(grid, sx, sy, sz, x, y + 1, z));
                        boolean airBelow = isAir(cellAt(grid, sx, sy, sz, x, y - 1, z));
                        props.put("half", (solidAbove && airBelow) ? "top" : "bottom");
                    }
                    grid[y][z][x] = formatBlockSpec(base, props);
                }
            }
        }

        // 3. Compute exact Minecraft Stair corner miter (`shape=outer_left|outer_right|inner_left|inner_right`)
        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    String spec = grid[y][z][x];
                    if (isAir(spec) || !isStairBlock(baseBlockId(spec))) continue;
                    String base = baseBlockId(spec);
                    Map<String, String> props = parseStateProps(spec);
                    if (!props.containsKey("shape")) {
                        String facing = props.getOrDefault("facing", "north");
                        String half = props.getOrDefault("half", "bottom");
                        String shape = computeStairCornerShape(grid, sx, sy, sz, x, y, z, facing, half);
                        props.put("shape", shape);
                        if (!"straight".equals(shape)) miteredCorners++;
                        grid[y][z][x] = formatBlockSpec(base, props);
                    } else if (!"straight".equals(props.get("shape"))) {
                        miteredCorners++;
                    }
                }
            }
        }

        // 4. Logs/pillars (`axis`), Fences/Panes/Walls (`north/south/east/west`), Fence Gates, and Wall Furniture/Torches
        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    String spec = grid[y][z][x];
                    if (isAir(spec)) continue;
                    String base = baseBlockId(spec);
                    Map<String, String> props = parseStateProps(spec);

                    if (isPillarBlock(base)) {
                        if (!props.containsKey("axis")) {
                            boolean cy = samePillarFamily(base, cellAt(grid, sx, sy, sz, x, y - 1, z))
                                    || samePillarFamily(base, cellAt(grid, sx, sy, sz, x, y + 1, z));
                            boolean cx = samePillarFamily(base, cellAt(grid, sx, sy, sz, x - 1, y, z))
                                    || samePillarFamily(base, cellAt(grid, sx, sy, sz, x + 1, y, z));
                            boolean cz = samePillarFamily(base, cellAt(grid, sx, sy, sz, x, y, z - 1))
                                    || samePillarFamily(base, cellAt(grid, sx, sy, sz, x, y, z + 1));
                            String axis = cy ? "y" : (cx && !cz ? "x" : (cz && !cx ? "z" : "y"));
                            props.put("axis", axis);
                            grid[y][z][x] = formatBlockSpec(base, props);
                        }
                        alignedPillars++;
                    } else if (isFenceGateBlock(base)) {
                        if (!props.containsKey("facing")) {
                            boolean fenceX = connectsToFenceOrWall(cellAt(grid, sx, sy, sz, x - 1, y, z))
                                    || connectsToFenceOrWall(cellAt(grid, sx, sy, sz, x + 1, y, z));
                            boolean fenceZ = connectsToFenceOrWall(cellAt(grid, sx, sy, sz, x, y, z - 1))
                                    || connectsToFenceOrWall(cellAt(grid, sx, sy, sz, x, y, z + 1));
                            props.put("facing", (fenceZ && !fenceX) ? "east" : "south");
                            grid[y][z][x] = formatBlockSpec(base, props);
                        }
                        connectedJoins++;
                    } else if (isFenceBlock(base) || isPaneOrBarsBlock(base)) {
                        boolean any = false;
                        for (int d = 0; d < 4; d++) {
                            String dirName = CARDINALS[d];
                            String nb = cellAt(grid, sx, sy, sz, x + CARDINAL_DXZ[d][0], y, z + CARDINAL_DXZ[d][1]);
                            boolean conn = isFenceBlock(base) ? connectsToFence(nb) : connectsToPane(nb);
                            props.putIfAbsent(dirName, Boolean.toString(conn));
                            if (conn) any = true;
                        }
                        grid[y][z][x] = formatBlockSpec(base, props);
                        if (any) connectedJoins++;
                    } else if (isWallBlock(base)) {
                        int connCount = 0;
                        boolean n = false, e = false, s = false, w = false;
                        for (int d = 0; d < 4; d++) {
                            String dirName = CARDINALS[d];
                            String nb = cellAt(grid, sx, sy, sz, x + CARDINAL_DXZ[d][0], y, z + CARDINAL_DXZ[d][1]);
                            boolean conn = connectsToFenceOrWall(nb);
                            props.putIfAbsent(dirName, conn ? "low" : "none");
                            if (conn) {
                                connCount++;
                                if (d == 0) n = true;
                                if (d == 1) e = true;
                                if (d == 2) s = true;
                                if (d == 3) w = true;
                            }
                        }
                        boolean straightLine = (connCount == 2) && ((n && s) || (e && w));
                        boolean hasAbove = !isAir(cellAt(grid, sx, sy, sz, x, y + 1, z));
                        props.putIfAbsent("up", Boolean.toString(!straightLine || hasAbove));
                        grid[y][z][x] = formatBlockSpec(base, props);
                        if (connCount > 0) connectedJoins++;
                    } else if (("torch".equals(base) || "soul_torch".equals(base) || "redstone_torch".equals(base))
                            && isAir(cellAt(grid, sx, sy, sz, x, y - 1, z))) {
                        // Mid-air torch beside a wall -> automatically mount as wall_torch facing away from wall!
                        for (int d = 0; d < 4; d++) {
                            String behind = cellAt(grid, sx, sy, sz, x - CARDINAL_DXZ[d][0], y, z - CARDINAL_DXZ[d][1]);
                            if (isOpaqueWallLike(behind)) {
                                String wallTorchId = "torch".equals(base) ? "wall_torch"
                                        : base.replace("_torch", "_wall_torch");
                                Map<String, String> wtProps = new LinkedHashMap<>();
                                wtProps.put("facing", CARDINALS[d]);
                                grid[y][z][x] = formatBlockSpec(wallTorchId, wtProps);
                                break;
                            }
                        }
                    } else if (isHorizontalFurniture(base) && !props.containsKey("facing")) {
                        String bestFacing = chooseInteriorFacing(grid, sx, sy, sz, x, y, z);
                        props.put("facing", bestFacing);
                        grid[y][z][x] = formatBlockSpec(base, props);
                    }
                }
            }
        }

        List<String> parts = new ArrayList<>();
        if (orientedStairs > 0) {
            parts.add(orientedStairs + " stair(s) aligned to slope" + (miteredCorners > 0 ? " (" + miteredCorners + " corner miters)" : ""));
        }
        if (alignedPillars > 0) parts.add(alignedPillars + " log/pillar beam(s) axis-aligned");
        if (connectedJoins > 0) parts.add(connectedJoins + " connected fence/pane/wall/gate node(s)");
        if (completedDoors > 0) parts.add(completedDoors + " two-block door(s) oriented");
        return String.join(", ", parts);
    }

    private static String computeStairCornerShape(
            String[][][] grid, int sx, int sy, int sz,
            int x, int y, int z, String facing, String half
    ) {
        int fi = dirIndex(facing);
        String frontSpec = cellAt(grid, sx, sy, sz, x + CARDINAL_DXZ[fi][0], y, z + CARDINAL_DXZ[fi][1]);
        if (frontSpec != null && isStairBlock(baseBlockId(frontSpec))) {
            Map<String, String> fp = parseStateProps(frontSpec);
            if (half.equals(fp.getOrDefault("half", "bottom"))) {
                String f2 = fp.getOrDefault("facing", "north");
                if (f2.equals(rotateCCW(facing)) && !isSameStairAt(grid, sx, sy, sz, x, y, z, rotateCW(facing), facing, half)) {
                    return "outer_left";
                }
                if (f2.equals(rotateCW(facing)) && !isSameStairAt(grid, sx, sy, sz, x, y, z, rotateCCW(facing), facing, half)) {
                    return "outer_right";
                }
            }
        }

        int bi = dirIndex(oppositeDir(facing));
        String backSpec = cellAt(grid, sx, sy, sz, x + CARDINAL_DXZ[bi][0], y, z + CARDINAL_DXZ[bi][1]);
        if (backSpec != null && isStairBlock(baseBlockId(backSpec))) {
            Map<String, String> bp = parseStateProps(backSpec);
            if (half.equals(bp.getOrDefault("half", "bottom"))) {
                String f2 = bp.getOrDefault("facing", "north");
                if (f2.equals(rotateCCW(facing)) && !isSameStairAt(grid, sx, sy, sz, x, y, z, rotateCCW(facing), facing, half)) {
                    return "inner_left";
                }
                if (f2.equals(rotateCW(facing)) && !isSameStairAt(grid, sx, sy, sz, x, y, z, rotateCW(facing), facing, half)) {
                    return "inner_right";
                }
            }
        }
        return "straight";
    }

    private static boolean isSameStairAt(
            String[][][] grid, int sx, int sy, int sz,
            int ox, int oy, int oz, String offsetDir, String expectedFacing, String expectedHalf
    ) {
        int di = dirIndex(offsetDir);
        String s = cellAt(grid, sx, sy, sz, ox + CARDINAL_DXZ[di][0], oy, oz + CARDINAL_DXZ[di][1]);
        if (s == null || !isStairBlock(baseBlockId(s))) return false;
        Map<String, String> p = parseStateProps(s);
        return expectedFacing.equals(p.getOrDefault("facing", "north"))
                && expectedHalf.equals(p.getOrDefault("half", "bottom"));
    }

    private static boolean samePillarFamily(String base, String otherSpec) {
        if (isAir(otherSpec)) return false;
        String ob = baseBlockId(otherSpec);
        return ob.equals(base) || (isPillarBlock(ob) && isPillarBlock(base));
    }

    private static boolean connectsToFence(String neighborSpec) {
        if (isAir(neighborSpec)) return false;
        String b = baseBlockId(neighborSpec);
        return isFenceBlock(b) || isFenceGateBlock(b) || isOpaqueWallLike(neighborSpec);
    }

    private static boolean connectsToPane(String neighborSpec) {
        if (isAir(neighborSpec)) return false;
        String b = baseBlockId(neighborSpec);
        return isPaneOrBarsBlock(b) || b.contains("glass") || isWallBlock(b) || isOpaqueWallLike(neighborSpec);
    }

    private static boolean connectsToFenceOrWall(String neighborSpec) {
        if (isAir(neighborSpec)) return false;
        String b = baseBlockId(neighborSpec);
        return isWallBlock(b) || isFenceBlock(b) || isFenceGateBlock(b) || isPaneOrBarsBlock(b) || isOpaqueWallLike(neighborSpec);
    }

    private static boolean isHorizontalFurniture(String base) {
        return "chest".equals(base) || "trapped_chest".equals(base) || "ender_chest".equals(base)
                || "furnace".equals(base) || "blast_furnace".equals(base) || "smoker".equals(base)
                || "ladder".equals(base) || "lectern".equals(base) || "loom".equals(base)
                || "stonecutter".equals(base) || "anvil".equals(base) || base.endsWith("glazed_terracotta");
    }

    private static String chooseInteriorFacing(String[][][] grid, int sx, int sy, int sz, int x, int y, int z) {
        for (int d = 0; d < 4; d++) {
            String behind = cellAt(grid, sx, sy, sz, x - CARDINAL_DXZ[d][0], y, z - CARDINAL_DXZ[d][1]);
            String front = cellAt(grid, sx, sy, sz, x + CARDINAL_DXZ[d][0], y, z + CARDINAL_DXZ[d][1]);
            if (isOpaqueWallLike(behind) && isAir(front)) {
                return CARDINALS[d];
            }
        }
        for (int d = 0; d < 4; d++) {
            if (isAir(cellAt(grid, sx, sy, sz, x + CARDINAL_DXZ[d][0], y, z + CARDINAL_DXZ[d][1]))) {
                return CARDINALS[d];
            }
        }
        return "south";
    }

    private static void putOrClear(Map<String, String> voxels, int x, int y, int z, String blockId) {
        String norm = normalizeBlockId(blockId);
        if (isAir(norm)) voxels.remove(key(x, y, z));
        else voxels.put(key(x, y, z), norm);
    }

    private static String key(int x, int y, int z) {
        return x + "," + y + "," + z;
    }

    private static String sanitizeName(String raw) {
        String clean = (raw == null ? "structure" : raw.trim().toLowerCase(Locale.ROOT))
                .replaceAll("[^a-z0-9_-]+", "-")
                .replaceAll("^-+|-+$", "");
        return clean.isEmpty() ? "structure" : clean;
    }

    private static String optStr(JsonObject o, String k, String def) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString().trim() : def;
    }

    private static int optInt(JsonObject o, String k, int def) {
        try {
            return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsInt() : def;
        } catch (Exception e) {
            return def;
        }
    }
}
