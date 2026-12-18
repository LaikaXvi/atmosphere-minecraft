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
                List<String> warnings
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
        }

        public int totalBlocks() {
            int sum = 0;
            for (int c : materialCounts.values()) sum += c;
            return sum;
        }

        /**
         * Returns world placements ordered bottom-up (`dy = 0 -> sizeY-1`), placing structural/opaque blocks
         * before fragile attached blocks (torches, lanterns, doors, glass panes, ladders) so nothing pops off.
         */
        public List<WorldBlockPlacement> orderedWorldPlacements() {
            List<RelVoxel> structural = new ArrayList<>();
            List<RelVoxel> attached = new ArrayList<>();
            for (int y = 0; y < sizeY; y++) {
                for (int z = 0; z < sizeZ; z++) {
                    for (int x = 0; x < sizeX; x++) {
                        String b = grid[y][z][x];
                        if (b == null || b.isEmpty() || isAir(b)) continue;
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
                    new String[0][0][0], Map.of(), Map.of(), List.of("Blueprint is empty."));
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

        int sizeX = Math.min(64, maxX - minX + 1);
        int sizeY = Math.min(64, maxY - minY + 1);
        int sizeZ = Math.min(64, maxZ - minZ + 1);
        String[][][] grid = new String[sizeY][sizeZ][sizeX];
        Map<String, Integer> counts = new LinkedHashMap<>();

        for (RelVoxel v : parsedList) {
            int nx = v.dx() - minX;
            int ny = v.dy() - minY;
            int nz = v.dz() - minZ;
            if (nx >= 0 && nx < sizeX && ny >= 0 && ny < sizeY && nz >= 0 && nz < sizeZ) {
                grid[ny][nz][nx] = v.blockId();
                counts.merge(v.blockId(), 1, Integer::sum);
            }
        }

        Map<String, Character> symbols = assignDisplaySymbols(counts.keySet());
        List<String> warnings = auditStructure(grid, sizeX, sizeY, sizeZ);
        return new CompiledBlueprint(
                name,
                originX + minX,
                originY + minY,
                originZ + minZ,
                sizeX, sizeY, sizeZ,
                grid, symbols, counts, warnings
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
                int[][] corners = {{minX, minZ}, {maxX, minZ}, {minX, maxZ}, {maxX, maxZ}};
                for (int[] c : corners) {
                    for (int y = minY; y <= maxY; y++) putOrClear(voxels, c[0], y, c[1], block);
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
                for (int step = 0; step < steps; step++) {
                    int ry = minY + step;
                    if (alongZ) {
                        for (int z = rz1; z <= rz2; z++) {
                            putOrClear(voxels, rx1 + step, ry, z, block);
                            putOrClear(voxels, rx2 - step, ry, z, block);
                            // Fill gable end triangles cleanly
                            if ((z == minZ || z == maxZ) && step > 0) {
                                for (int gx = rx1 + step + 1; gx < rx2 - step; gx++) {
                                    putOrClear(voxels, gx, ry, z, normalizeBlockId(optStr(s, "gable_block", block)));
                                }
                            }
                        }
                    } else {
                        for (int x = rx1; x <= rx2; x++) {
                            putOrClear(voxels, x, ry, rz1 + step, block);
                            putOrClear(voxels, x, ry, rz2 - step, block);
                            if ((x == minX || x == maxX) && step > 0) {
                                for (int gz = rz1 + step + 1; gz < rz2 - step; gz++) {
                                    putOrClear(voxels, x, ry, gz, normalizeBlockId(optStr(s, "gable_block", block)));
                                }
                            }
                        }
                    }
                }
            }
            case "pyramid_roof" -> {
                int step = 0;
                while (minX + step <= maxX - step && minZ + step <= maxZ - step) {
                    int ry = minY + step;
                    for (int x = minX + step; x <= maxX - step; x++) {
                        for (int z = minZ + step; z <= maxZ - step; z++) {
                            if (x == minX + step || x == maxX - step || z == minZ + step || z == maxZ - step) {
                                putOrClear(voxels, x, ry, z, block);
                            }
                        }
                    }
                    step++;
                }
            }
            case "line" -> {
                int steps = Math.max(1, Math.max(Math.abs(x2 - x1), Math.max(Math.abs(y2 - y1), Math.abs(z2 - z1))));
                for (int i = 0; i <= steps; i++) {
                    int lx = (int) Math.round(x1 + (x2 - x1) * (i / (double) steps));
                    int ly = (int) Math.round(y1 + (y2 - y1) * (i / (double) steps));
                    int lz = (int) Math.round(z1 + (z2 - z1) * (i / (double) steps));
                    putOrClear(voxels, lx, ly, lz, block);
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
                        ch = bp.blockSymbols.getOrDefault(b, '#');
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
                        ch = bp.blockSymbols.getOrDefault(b, '#');
                        break;
                    }
                }
                sideRow.append(ch);
            }
            sb.append(String.format(Locale.US, "Y+%02d | %-34s Y+%02d | %s\n", y, frontRow, y, sideRow));
        }

        // 2. Top-Down Roof / Footprint Projection
        sb.append("\n[Top-Down View (X across, Z down)]\n");
        for (int z = 0; z < Math.min(bp.sizeZ, 24); z++) {
            sb.append(String.format(Locale.US, "Z+%02d | ", z));
            for (int x = 0; x < Math.min(bp.sizeX, 36); x++) {
                char ch = '.';
                for (int y = bp.sizeY - 1; y >= 0; y--) {
                    String b = bp.grid[y][z][x];
                    if (!isAir(b)) {
                        ch = bp.blockSymbols.getOrDefault(b, '#');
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
                    sb.append(isAir(b) ? '.' : bp.blockSymbols.getOrDefault(b, '#'));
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

    private static int colorForBlock(String id) {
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
        int total = 0;
        for (var e : inv.entrySet()) {
            String k = normalizeBlockId(e.getKey());
            if (k.equals(blockPath)) total += e.getValue();
        }
        return total;
    }

    public static String normalizeBlockId(String raw) {
        if (raw == null) return "air";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("minecraft:")) s = s.substring("minecraft:".length());
        if (s.isEmpty() || "none".equals(s) || "empty".equals(s)) return "air";
        return s;
    }

    public static boolean isAir(String id) {
        return id == null || id.isEmpty() || "air".equals(id) || "cave_air".equals(id) || "void_air".equals(id);
    }

    private static boolean isPassableInBlueprint(String id) {
        return isAir(id) || id.contains("torch") || id.contains("door") || id.contains("sign")
                || id.contains("carpet") || id.contains("pressure_plate") || id.contains("button");
    }

    private static boolean isDoorOrAir(String id) {
        return isAir(id) || id.contains("door") || id.contains("gate");
    }

    private static boolean isFragileAttachment(String id) {
        return id.contains("torch") || id.contains("lantern") || id.contains("door")
                || id.contains("ladder") || id.contains("sign") || id.contains("button")
                || id.contains("lever") || id.contains("bed") || id.contains("carpet");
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
