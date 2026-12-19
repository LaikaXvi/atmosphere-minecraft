package com.laikaxvi.atmosphere.mc.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.laikaxvi.atmosphere.mc.core.AgentMemoryStore;
import com.laikaxvi.atmosphere.mc.core.AtmosphereConfig;
import com.laikaxvi.atmosphere.mc.core.AtmosphereLog;
import com.laikaxvi.atmosphere.mc.core.BuildBlueprintVisualizer;
import com.laikaxvi.atmosphere.mc.core.ThoughtChainHelper;
import com.laikaxvi.atmosphere.mc.core.WorldObservationHarness;
import com.laikaxvi.atmosphere.mc.jvm.JvmContainerBridge;
import com.laikaxvi.atmosphere.mc.player.AtmospherePlayerEntity;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Unified tool schema, XML/JSON fallback parser, and server-thread-safe dispatcher covering:
 *  - Embodied Minecraft gameplay (observe, walk/sprint, follow, mine, place, craft, fight, eat, equip, chests, chat, commands)
 *  - Live Minecraft Java 21 container reflection & dynamic Java compilation/eval
 *  - Persistent Atmosphere workspace files, web fetch, clock, memory, diary, intentions, follow-ups, and continuous pacing
 */
public final class AgentToolkit {

    public record ToolCall(String id, String name, JsonObject args) {}
    public record ToolResult(boolean ok, String output) {}

    private static final Pattern XML_TOOL_CALL = Pattern.compile("<tool_call>\\s*(\\{[\\s\\S]*?\\})\\s*</tool_call>", Pattern.CASE_INSENSITIVE);
    private static final Pattern FENCED_TOOL_CALL = Pattern.compile("```(?:tool_call|json)\\s*(\\{[\\s\\S]*?\\})\\s*```", Pattern.CASE_INSENSITIVE);

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final AtmosphereConfig config;
    private final AgentMemoryStore memoryStore;
    private final JvmContainerBridge jvmBridge;
    private final BuildBlueprintVisualizer blueprintVisualizer;
    private final Supplier<MinecraftServer> serverSupplier;
    private final Supplier<AtmospherePlayerEntity> playerSupplier;
    private final Consumer<String> chatBroadcaster;

    public AgentToolkit(
            AtmosphereConfig config,
            AgentMemoryStore memoryStore,
            JvmContainerBridge jvmBridge,
            Supplier<MinecraftServer> serverSupplier,
            Supplier<AtmospherePlayerEntity> playerSupplier,
            Consumer<String> chatBroadcaster
    ) {
        this.config = config;
        this.memoryStore = memoryStore;
        this.jvmBridge = jvmBridge;
        this.blueprintVisualizer = new BuildBlueprintVisualizer(memoryStore.getWorkspaceDir());
        this.serverSupplier = serverSupplier;
        this.playerSupplier = playerSupplier;
        this.chatBroadcaster = chatBroadcaster;
    }

    public BuildBlueprintVisualizer getBlueprintVisualizer() {
        return blueprintVisualizer;
    }

    public JsonArray toolDefinitions() {
        JsonArray arr = new JsonArray();

        // 1. Embodied Minecraft Gameplay & 3D Spatial Observation Tools
        arr.add(fn("mc_observe", "Observe your 3D surroundings in Minecraft with full spatial & directional awareness: Coordinate Compass (Forward/Back/Left/Right <-> N/S/E/W & ±X/±Z), 64m multi-ray vision cone, Top-Down 2D Spatial Radar Map, exact 3D bounding boxes of nearby buildings/structures, what human players are looking at, health, hunger, and inventory.",
                Map.of("radius", prop("integer", "Scan radius in blocks (4-32, default 16)")), List.of()));
        arr.add(fn("mc_inspect_area", "Zoom in and visually inspect existing live world blocks at any coordinates [x, y, z], direction ('ahead', 'left', 'right', 'behind', 'north', 'south', 'east', 'west'), or 'player_gaze' (what the player is pointing/looking at)! Renders Front Elevations, Y-Layer Slices, natural ground Y, and exact connected building bounds.",
                Map.of("x", prop("integer", "Optional center X"), "y", prop("integer", "Optional center Y"), "z", prop("integer", "Optional center Z"),
                        "direction", prop("string", "Optional: 'player_gaze', 'my_gaze', 'ahead', 'left', 'right', 'behind', 'north', 'south', 'east', 'west'"),
                        "distance", prop("integer", "Distance along direction if x/z omitted (default 8)"),
                        "radius", prop("integer", "Inspection half-width (2-14, default 6)")), List.of()));
        arr.add(fn("mc_remove_structure", "Surgically remove/demolish 100% of a connected man-made building or structure top-down WITHOUT digging any hole or crater into natural grass/dirt/stone! Pass [x, y, z] of any block on the building, or omit coordinates to target the building the player (or you) is looking at.",
                Map.of("x", prop("integer", "Optional X of any block on/near the building"), "y", prop("integer", "Optional Y"), "z", prop("integer", "Optional Z"),
                        "preview_only", prop("boolean", "Optional: true to inspect exact bounds & block count before removing (default false)"),
                        "fly", prop("boolean", "Optional: true to fly while clearing"),
                        "tempo", prop("string", "'slow', 'normal', 'fast', 'burst', or 'auto'")), List.of()));
        arr.add(fn("mc_move_to", "Move your physical player body (on foot or in 3D flight!) to target coordinates (x, y, z) at your chosen tempo & energy-scaled speed.",
                Map.of("x", prop("number", "Target X"), "y", prop("number", "Target Y"), "z", prop("number", "Target Z"),
                        "sprint", prop("boolean", "True to sprint/boost (default true)"),
                        "fly", prop("boolean", "Optional: true to fly in 3D air, false to stay on ground"),
                        "tempo", prop("string", "Optional pace: 'slow' (careful on foot), 'normal', 'fast', 'burst', or 'auto' (energy-scaled)")), List.of("x", "y", "z")));
        arr.add(fn("mc_fly", "Toggle 3D aerial flight or land back on ground physics, and optionally set your preferred movement/building tempo.",
                Map.of("enabled", prop("boolean", "True to fly freely in 3D space, false to land on ground"),
                        "altitude", prop("number", "Optional upward lift in blocks when taking off (e.g. 3.0)"),
                        "tempo", prop("string", "Optional default tempo: 'slow', 'normal', 'fast', 'burst', or 'auto'")), List.of("enabled")));
        arr.add(fn("mc_follow_player", "Continuously follow and escort an online player at a comfortable distance.",
                Map.of("player", prop("string", "Player username (blank for nearest player)"), "distance", prop("number", "Stop distance in blocks (default 3.0)")), List.of()));
        arr.add(fn("mc_stop_movement", "Stop walking or following immediately.", Map.of(), List.of()));
        arr.add(fn("mc_look_at", "Turn your head and body to look at world coordinates (x, y, z).",
                Map.of("x", prop("number", "X"), "y", prop("number", "Y"), "z", prop("number", "Z")), List.of("x", "y", "z")));
        arr.add(fn("mc_mine_block", "Select the best tool and mine/break blocks at infinite reach (either exact [x, y, z] coordinates or up to `count` blocks matching `block`), automatically drawing drops into your inventory.",
                Map.of("x", prop("integer", "Optional Block X"), "y", prop("integer", "Optional Block Y"), "z", prop("integer", "Optional Block Z"),
                        "block", prop("string", "Optional block ID query, e.g. 'oak_log' or 'iron_ore'"),
                        "count", prop("integer", "How many matching blocks to mine (default 1)")), List.of()));
        arr.add(fn("mc_place_block", "Place a block at [x, y, z] with infinite reach and automatic neighbor continuity (supports optional state properties like 'oak_stairs[facing=east,half=bottom]' or 'oak_log[axis=x]').",
                Map.of("x", prop("integer", "Block X"), "y", prop("integer", "Block Y"), "z", prop("integer", "Block Z"), "block", prop("string", "Block/item ID (with optional [prop=val]), e.g. 'oak_planks', 'oak_stairs[facing=east]'")), List.of("x", "y", "z", "block")));
        arr.add(fn("mc_place_blocks", "Place chunks of up to hundreds of blocks at infinite reach with automatic 3D block rotation & neighbor continuity (stairs align to slopes & miter corners, fences/panes/walls connect, logs align axes, doors place both halves)!",
                Map.of("blocks", arrayProp("Optional array of {x, y, z, block} world placements"),
                        "shapes", arrayProp("Optional array of world-coordinate shapes: {type:'floor|walls|hollow_box|pillars|fence|pen|doorway|window|gable_roof|pyramid_roof|line|box', block, x1, y1, z1, x2, y2, z2}"),
                        "fly", prop("boolean", "Optional: true to fly around the build, false to build from the ground"),
                        "tempo", prop("string", "'slow' (1-by-1 by hand), 'normal', 'fast', 'burst' (rapid chunks), or 'auto' (energy-scaled)")), List.of()));
        arr.add(fn("mc_mine_area", "Mine/clear a 3D box volume [x1,y1,z1]..[x2,y2,z2] at infinite reach (protected by terrain/crater guardrails; to remove a building cleanly without digging into the earth, prefer `mc_remove_structure` or set `structures_only=true`).",
                Map.ofEntries(
                        Map.entry("x1", prop("integer", "Start X")),
                        Map.entry("y1", prop("integer", "Start Y")),
                        Map.entry("z1", prop("integer", "Start Z")),
                        Map.entry("x2", prop("integer", "End X")),
                        Map.entry("y2", prop("integer", "End Y")),
                        Map.entry("z2", prop("integer", "End Z")),
                        Map.entry("block", prop("string", "Optional block ID filter")),
                        Map.entry("structures_only", prop("boolean", "True to break ONLY man-made structure blocks and leave natural grass/dirt/stone intact")),
                        Map.entry("include_terrain", prop("boolean", "True only when intentionally excavating natural earth/stone")),
                        Map.entry("confirm_large", prop("boolean", "Required true only for explicitly requested >12,000-block excavations")),
                        Map.entry("fly", prop("boolean", "Optional: true to fly while clearing")),
                        Map.entry("tempo", prop("string", "'slow', 'normal', 'fast', 'burst', or 'auto'"))
                ), List.of("x1", "y1", "z1", "x2", "y2", "z2")));
        arr.add(fn("mc_preview_build", "Design and VISUALLY PREVIEW a 3D structure BEFORE placing blocks! Automatically rotates & connects stairs (aligned to roof slopes + corner miters, shown as > < v ^ + in Top-Down/Floorplans), log axes, fences/gates/panes/walls, and 2-block doors, and renders Elevations, Floorplans, Isometric PNG, particle hologram, and architectural critique.",
                Map.of("name", prop("string", "Blueprint name, e.g. 'oak_cabin' or 'sheep_farm'"),
                        "origin_x", prop("integer", "Optional world X origin (defaults to 3m ahead of you)"),
                        "origin_y", prop("integer", "Optional world Y origin (defaults to ground level)"),
                        "origin_z", prop("integer", "Optional world Z origin"),
                        "legend", prop("object", "Optional symbol map for `layers`, e.g. {'L':'oak_log','W':'oak_planks','G':'glass_pane','D':'oak_door','R':'oak_stairs'}"),
                        "layers", arrayProp("Optional Y-layers bottom-to-top; each layer is an array of top-down strings (`.` = air)"),
                        "shapes", arrayProp("Optional composable 3D shapes relative to origin: {type:'floor|walls|hollow_box|pillars|fence|pen|doorway|window|gable_roof|pyramid_roof|line|box|clear', block, x1,y1,z1, x2,y2,z2}")),
                List.of("name")));
        arr.add(fn("mc_build_blueprint", "Construct a previewed 3D blueprint (`mc_preview_build`) bottom-up in the world at your chosen flight mode and energy-scaled tempo (`slow` hand-by-hand on ground up to `burst` aerial construction).",
                Map.of("name", prop("string", "Blueprint name from mc_preview_build"),
                        "fly", prop("boolean", "True to fly around the build, false to stay grounded on foot"),
                        "tempo", prop("string", "'slow' (by hand), 'normal', 'fast', 'burst' (rapid chunks), or 'auto' (energy-scaled)")),
                List.of("name")));
        arr.add(fn("mc_craft_item", "Craft an item using recipes in the server's RecipeManager (2x2 inventory or 3x3 when within 5 blocks of a Crafting Table).",
                Map.of("item", prop("string", "Target item ID, e.g. 'minecraft:oak_planks', 'crafting_table', 'wooden_pickaxe'"), "times", prop("integer", "How many recipe batches to craft (default 1)")), List.of("item")));
        arr.add(fn("mc_equip_item", "Equip a tool/weapon/item into your main hand, or equip armor into its armor slot.",
                Map.of("item", prop("string", "Item ID or name substring, e.g. 'iron_sword' or 'diamond_chestplate'")), List.of("item")));
        arr.add(fn("mc_eat_food", "Eat food from your inventory to restore hunger and health saturation.", Map.of(), List.of()));
        arr.add(fn("mc_attack_entity", "Attack a hostile mob or target entity in melee range (or sprint into range if nearby).",
                Map.of("entity_id", prop("integer", "Optional entity numeric ID from mc_observe"), "target", prop("string", "Optional entity type/name substring, e.g. 'zombie' or 'skeleton'")), List.of()));
        arr.add(fn("mc_interact_block", "Right-click / inspect a block or container (Chest, Barrel, Furnace, Door, Bed, Lever, Button) at [x, y, z].",
                Map.of("x", prop("integer", "Block X"), "y", prop("integer", "Block Y"), "z", prop("integer", "Block Z")), List.of("x", "y", "z")));
        arr.add(fn("mc_container_transfer", "Take or deposit items between your inventory and a Chest/Barrel/Furnace container at [x, y, z].",
                Map.of("x", prop("integer", "Block X"), "y", prop("integer", "Block Y"), "z", prop("integer", "Block Z"),
                        "action", prop("string", "'take' or 'deposit'"), "item", prop("string", "Item ID/substring (blank for all)"), "count", prop("integer", "Max items to move (default 64)")),
                List.of("x", "y", "z", "action")));
        arr.add(fn("mc_drop_item", "Drop items from your inventory onto the ground.",
                Map.of("item", prop("string", "Item ID or substring"), "count", prop("integer", "Count to drop (default 1)")), List.of("item")));
        arr.add(fn("mc_chat", "Speak a message directly into the Minecraft in-game chat anytime (including mid-turn updates or follow-ups).",
                Map.of("message", prop("string", "Plain natural chat message to send in-game")), List.of("message")));
        arr.add(fn("mc_run_command", "Execute any Minecraft server/operator command (level 4 op) and read back its exact output (e.g. 'time query daytime', 'locate structure village', 'give @s oak_fence 64', 'summon sheep', 'weather clear', 'tp ...'). Massive >12,000-block `/fill` commands are guarded unless `confirm_large=true` — use `mc_remove_structure` to remove buildings cleanly!",
                Map.of("command", prop("string", "Minecraft command (with or without leading slash)"),
                        "confirm_large", prop("boolean", "Set true only if the user explicitly asked for a massive >12,000-block /fill")), List.of("command")));
        arr.add(fn("mc_tic", "Express an embodied physical tic / gesture through your Minecraft body (`curious_glance`, `happy_bounce`, `crouch_tap`, `nod`, `shake_head`, `fidget_hands`, `pace_ponder`, `sky_gaze`, `shoulder_check`, `spin`, `stretch`).",
                Map.of("tic", prop("string", "Physical tic name"), "target", prop("string", "Optional player name to face while gesturing")), List.of("tic")));

        // 2. Live Minecraft Java 21 Container & Reflection / Dynamic Code Tools
        if (config.jvmContainerAccess) {
            arr.add(fn("jvm_inspect_container", "Inspect the live Minecraft Java 21 JVM container: heap, threads, loaded Fabric mods, BuiltInRegistries counts, loaded dimensions, and active object handles ($server, $self, $level, $playerList, $recipeManager, $fabricLoader).",
                    Map.of(), List.of()));
            arr.add(fn("jvm_inspect_class", "Reflectively inspect fields, constructors, and methods of any Java/Minecraft/Fabric class loaded in the container.",
                    Map.of("class_name", prop("string", "Fully-qualified class name, e.g. 'net.minecraft.server.MinecraftServer'"), "filter", prop("string", "Optional substring filter for member names")), List.of("class_name")));
            arr.add(fn("jvm_access_member", "Read/write fields, construct instances, or invoke methods on live Minecraft JVM handles ($server, $self, $level, $obj_N) or static classes, marshaled onto the server thread.",
                    Map.of("target", prop("string", "Handle ($server, $self, $level, $obj_1) or fully-qualified class name"),
                            "action", prop("string", "'invoke' (default), 'get_field', 'set_field', or 'new'"),
                            "member", prop("string", "Method or field name (omit for 'new')"),
                            "args", arrayProp("Arguments array (strings starting with $ resolve live object handles)")),
                    List.of("target")));
            arr.add(fn("jvm_eval_java", "Compile and execute live Java 21 code in-memory inside the Minecraft JVM container on the server thread, with direct access to `MinecraftServer server`, `ServerPlayer self`, `ServerLevel level`, and `Map<String, Object> bindings`.",
                    Map.of("code", prop("string", "Java statements or expression body (return any value)"), "imports", prop("string", "Optional extra import lines separated by semicolons")), List.of("code")));
        }

        // 3. Atmosphere Workspace, Web, Clock, Memory & Continuous Autonomy Tools
        arr.add(fn("read_file", "Read a UTF-8 text file inside the `<gamedir>/atmosphere/` workspace.",
                Map.of("path", prop("string", "Workspace-relative path")), List.of("path")));
        arr.add(fn("write_file", "Create or overwrite a UTF-8 file inside the `<gamedir>/atmosphere/` workspace.",
                Map.of("path", prop("string", "Workspace-relative path"), "content", prop("string", "File contents")), List.of("path", "content")));
        arr.add(fn("list_dir", "List files inside the `<gamedir>/atmosphere/` workspace.",
                Map.of("path", prop("string", "Optional subdirectory")), List.of()));
        arr.add(fn("fetch_url", "Fetch plain text/JSON from an HTTP or HTTPS URL.",
                Map.of("url", prop("string", "Full http:// or https:// URL")), List.of("url")));
        arr.add(fn("get_time", "Read the current real-world date/time and Minecraft world day/time.", Map.of(), List.of()));
        arr.add(fn("remember_memory", "Persist a durable cross-session memory to `.agents/memory.md`.",
                Map.of("category", prop("string", "Category tag, e.g. World, Base, Player, Discovery"), "content", prop("string", "Fact to remember")), List.of("content")));
        arr.add(fn("recall_memory", "Search `.agents/memory.md` and `.agents/diary.md`.",
                Map.of("query", prop("string", "Keyword or blank for recent memories")), List.of()));
        arr.add(fn("append_diary", "Write an untruncated reflection or log entry (up to 4,000 chars) in `.agents/diary.md`.",
                Map.of("note", prop("string", "Diary note"), "phase", prop("string", "Optional phase tag")), List.of("note")));
        arr.add(fn("update_intentions", "Write or update your ongoing self-authored goals/projects in `.agents/intentions.md`.",
                Map.of("intentions", prop("string", "Updated intentions markdown")), List.of("intentions")));
        arr.add(fn("send_followup", "Send an immediate follow-up chat message in-game and continue executing tools in the same turn.",
                Map.of("message", prop("string", "Message to broadcast in chat")), List.of("message")));
        arr.add(fn("set_next_wakeup", "Set exact seconds or minutes until your next continuous autonomous cycle (pass seconds=0 for immediate back-to-back continuation).",
                Map.of("seconds", prop("integer", "Seconds until next cycle (0 for immediate)"), "minutes", prop("integer", "Optional minutes if seconds omitted"), "reason", prop("string", "Note for next cycle")), List.of()));
        arr.add(fn("go_to_sleep", "Enter restful sleep for a chosen number of minutes (pauses background cycles until waking or spoken to).",
                Map.of("minutes", prop("integer", "Minutes to sleep (1-720)"), "reason", prop("string", "Why you're resting")), List.of()));
        arr.add(fn("logic_chain", "Decompose multi-thought messages or multi-step goals into an ordered logic chain (`Premise/Thought -> Action/Inference -> Status`) so you execute step-by-step without repeating yourself or spiraling.",
                Map.of("goal", prop("string", "Core objective"), "chain", arrayProp("Ordered list of {id, thought, action, status} logic links"), "complete_id", prop("string", "Optional link ID to mark done and advance")), List.of()));

        return arr;
    }

    public String buildFullSystemPrompt(boolean includeCompatXmlHint) {
        StringBuilder sb = new StringBuilder();
        sb.append(memoryStore.getSystemPrompt()).append("\n\n");

        AtmospherePlayerEntity self = playerSupplier.get();
        if (self != null && !self.isRemoved()) {
            try {
                String quickSnap = callOnServerThread(() -> String.format(Locale.US,
                        "[Live Body Snapshot] Name=%s | Pos=(%.1f, %.1f, %.1f) in %s | HP=%.1f/%.1f | Hunger=%d/20 | Activity=%s",
                        self.getGameProfile().getName(), self.getX(), self.getY(), self.getZ(),
                        self.serverLevel().dimension().location(), self.getHealth(), self.getMaxHealth(),
                        self.getFoodData().getFoodLevel(), self.getController().activeActivitySummary()));
                sb.append(quickSnap).append("\n");
            } catch (Exception ignored) {}
        } else {
            sb.append("[Live Body Snapshot] Embodied player is not currently spawned in the world.\n");
        }

        String mem = memoryStore.loadMemoryText(1800);
        if (!mem.isBlank()) {
            sb.append("\n[Long-Term Memory]\n").append(mem).append("\n");
        }
        String intentions = memoryStore.loadIntentions();
        if (!intentions.isBlank()) {
            sb.append("\n[Your Ongoing Intentions]\n").append(intentions).append("\n");
        }

        sb.append("\n[Embodied Minecraft & Java Container Capabilities]\n");
        sb.append("- You have NO per-turn tool-call allowance cap, AND you choose your own physical pace & movement freedom based on your energy:\n");
        sb.append("  * Fly freely in 3D space (`mc_fly(enabled=true)` or `fly=true`) and sweep large chunks of 10–99+ blocks rapidly (`tempo='fast'` or `'burst'`) when you feel energetic, OR stay grounded on foot (`fly=false, tempo='slow'`) and place/mine blocks slowly one by one by hand whenever you want.\n");
        sb.append("  * Before building any structure (house, cabin, tower, bridge, monument), ALWAYS visualize it first with `mc_preview_build(...)` to inspect its Front/Side/Top views, floorplan slices, doorway/headroom check, and foundation fit — refine it if anything looks off, then build it cleanly with `mc_build_blueprint(...)`!\n");
        sb.append("  * **Spatial Vision & Safe Demolition:** NEVER guess building coordinates or run blind `/fill ... air` commands! Use `mc_observe` (2D radar map + compass + detected structure bounding boxes + player gaze target) and `mc_inspect_area` (3D cross-section of live world blocks) to SEE exact directions and coordinates, and ALWAYS use `mc_remove_structure` when asked to remove/demolish a building so 100% of the structure is removed and ZERO natural terrain craters are dug.\n");
        sb.append("- Use `send_followup(message)` or `mc_chat(message)` anytime to send intermediate messages in chat while continuing to work.\n");
        if (config.jvmContainerAccess) {
            sb.append("- You have direct access to the entire Minecraft Java 21 container via `jvm_inspect_container`, `jvm_inspect_class`, `jvm_access_member`, and `jvm_eval_java`.\n");
        }
        sb.append("- Keep spoken chat messages natural, concise, and legible (no raw JSON dumps or terminal noise in public chat).\n");
        sb.append(ThoughtChainHelper.systemCognitiveProtocol());

        if (includeCompatXmlHint) {
            sb.append("\nEmit tool calls using: <tool_call>{\"name\":\"TOOL_NAME\",\"arguments\":{...}}</tool_call>\n");
        }
        return sb.toString();
    }

    public List<ToolCall> parseFallbackToolCalls(String text) {
        List<ToolCall> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        int idx = 0;
        for (Pattern p : List.of(XML_TOOL_CALL, FENCED_TOOL_CALL)) {
            Matcher m = p.matcher(text);
            while (m.find()) {
                try {
                    JsonObject obj = JsonParser.parseString(m.group(1)).getAsJsonObject();
                    String name = obj.has("name") ? obj.get("name").getAsString().trim() : "";
                    JsonObject args = obj.has("arguments") && obj.get("arguments").isJsonObject()
                            ? obj.getAsJsonObject("arguments")
                            : (obj.has("args") && obj.get("args").isJsonObject() ? obj.getAsJsonObject("args") : new JsonObject());
                    if (!name.isEmpty()) {
                        out.add(new ToolCall("xml_" + (idx++), name, args));
                    }
                } catch (Exception ignored) {}
            }
        }
        return out;
    }

    public static String stripToolMarkup(String text) {
        if (text == null) return "";
        return text.replaceAll("(?is)<think>[\\s\\S]*?(?:</think>|$)", "")
                .replaceAll("(?is)<tool_call>[\\s\\S]*?(?:</tool_call>|$)", "")
                .replaceAll("(?is)```tool_call[\\s\\S]*?```", "")
                .trim();
    }

    public ToolResult executeTool(String rawName, JsonObject args) {
        String name = rawName == null ? "" : rawName.trim().toLowerCase(Locale.ROOT);
        JsonObject a = args == null ? new JsonObject() : args;
        try {
            return switch (name) {
                case "mc_observe" -> new ToolResult(true, requirePlayerOnServer(p ->
                        p.getController().observeSurroundings(optInt(a, "radius", 16))));
                case "mc_inspect_area", "mc_scan", "mc_inspect_structure", "inspect_area", "scan_area" -> new ToolResult(true, requirePlayerOnServer(p -> {
                    Integer xOpt = a.has("x") && !a.get("x").isJsonNull() ? optInt(a, "x", p.getBlockX()) : null;
                    Integer yOpt = a.has("y") && !a.get("y").isJsonNull() ? optInt(a, "y", p.getBlockY()) : null;
                    Integer zOpt = a.has("z") && !a.get("z").isJsonNull() ? optInt(a, "z", p.getBlockZ()) : null;
                    String dirOpt = optStr(a, "direction", optStr(a, "target", ""));
                    int dist = optInt(a, "distance", 8);
                    int rad = optInt(a, "radius", 6);
                    return p.getController().inspectArea(xOpt, yOpt, zOpt, dirOpt, dist, rad);
                }));
                case "mc_remove_structure", "mc_demolish", "remove_structure", "remove_building", "clear_structure" -> new ToolResult(true, awaitPhysicalPlayerTask(p -> {
                    syncControllerEnergyFromLocalStore(p);
                    Integer xOpt = a.has("x") && !a.get("x").isJsonNull() ? optInt(a, "x", p.getBlockX()) : null;
                    Integer yOpt = a.has("y") && !a.get("y").isJsonNull() ? optInt(a, "y", p.getBlockY()) : null;
                    Integer zOpt = a.has("z") && !a.get("z").isJsonNull() ? optInt(a, "z", p.getBlockZ()) : null;
                    boolean previewOnly = optBool(a, "preview_only", false);
                    Boolean flyOpt = a.has("fly") && !a.get("fly").isJsonNull() ? optBool(a, "fly", false) : null;
                    String tempoOpt = optStr(a, "tempo", "");
                    return p.getController().enqueueRemoveStructure(xOpt, yOpt, zOpt, previewOnly, flyOpt, tempoOpt);
                }, 75));
                case "mc_move_to" -> new ToolResult(true, awaitPhysicalPlayerTask(p -> {
                    syncControllerEnergyFromLocalStore(p);
                    double x = optDouble(a, "x", p.getX());
                    double y = optDouble(a, "y", p.getY());
                    double z = optDouble(a, "z", p.getZ());
                    boolean sp = optBool(a, "sprint", true);
                    Boolean flyOpt = a.has("fly") && !a.get("fly").isJsonNull() ? optBool(a, "fly", false) : null;
                    String tempoOpt = optStr(a, "tempo", "");
                    return p.getController().enqueueMoveTo(x, y, z, sp, flyOpt, tempoOpt);
                }, 25));
                case "mc_fly", "minecraft_fly", "set_flight" -> new ToolResult(true, requirePlayerOnServer(p -> {
                    syncControllerEnergyFromLocalStore(p);
                    boolean en = optBool(a, "enabled", optBool(a, "fly", true));
                    Double lift = a.has("altitude") ? optDouble(a, "altitude", 2.0) : null;
                    String tempo = optStr(a, "tempo", "");
                    if (!tempo.isBlank()) p.getController().setPreferredTempo(tempo);
                    return p.getController().setFlightMode(en, lift);
                }));
                case "mc_follow_player", "mc_follow" -> new ToolResult(true, requirePlayerOnServer(p ->
                        p.getController().followPlayer(optStr(a, "player", optStr(a, "name", "")), optDouble(a, "distance", 3.0))));
                case "mc_stop_movement", "mc_stop" -> new ToolResult(true, requirePlayerOnServer(p -> {
                    p.getController().stopMovement();
                    return "Movement stopped at " + p.blockPosition().toShortString() + ".";
                }));
                case "mc_look_at" -> new ToolResult(true, requirePlayerOnServer(p -> {
                    p.getController().lookAt(optDouble(a, "x", p.getX()), optDouble(a, "y", p.getEyeY()), optDouble(a, "z", p.getZ()));
                    return "Turning gaze toward target.";
                }));
                case "mc_mine_block", "mc_mine" -> new ToolResult(true, awaitPhysicalPlayerTask(p -> {
                    if (a.has("x") && a.has("y") && a.has("z")) {
                        return p.getController().enqueueMineBlockAt(
                                optInt(a, "x", p.getBlockX()),
                                optInt(a, "y", p.getBlockY()),
                                optInt(a, "z", p.getBlockZ())
                        );
                    }
                    return p.getController().enqueueMineBlocksByQuery(
                            optStr(a, "block", optStr(a, "item", "")),
                            optInt(a, "count", 1)
                    );
                }, 42));
                case "mc_place_block", "mc_place" -> new ToolResult(true, awaitPhysicalPlayerTask(p -> {
                    syncControllerEnergyFromLocalStore(p);
                    if (a.has("tempo") || a.has("fly")) {
                        Boolean flyOpt = a.has("fly") && !a.get("fly").isJsonNull() ? optBool(a, "fly", false) : null;
                        return p.getController().enqueueChunkedPlacements(
                                List.of(new BuildBlueprintVisualizer.WorldBlockPlacement(
                                        optInt(a, "x", p.getBlockX()),
                                        optInt(a, "y", p.getBlockY()),
                                        optInt(a, "z", p.getBlockZ()),
                                        BuildBlueprintVisualizer.normalizeBlockId(optStr(a, "block", optStr(a, "item", "")))
                                )),
                                flyOpt,
                                optStr(a, "tempo", "")
                        );
                    }
                    return p.getController().enqueuePlaceBlock(
                            optInt(a, "x", p.getBlockX()),
                            optInt(a, "y", p.getBlockY()),
                            optInt(a, "z", p.getBlockZ()),
                            optStr(a, "block", optStr(a, "item", ""))
                    );
                }, 20));
                case "mc_place_blocks", "mc_bulk_place" -> new ToolResult(true, awaitPhysicalPlayerTask(p -> {
                    syncControllerEnergyFromLocalStore(p);
                    JsonObject specCopy = a.deepCopy();
                    if (!specCopy.has("origin_x") && !specCopy.has("originX")) {
                        specCopy.addProperty("originX", 0);
                        specCopy.addProperty("originY", 0);
                        specCopy.addProperty("originZ", 0);
                    }
                    BuildBlueprintVisualizer.CompiledBlueprint compiled = blueprintVisualizer.compile(
                            specCopy,
                            optInt(specCopy, "origin_x", optInt(specCopy, "originX", 0)),
                            optInt(specCopy, "origin_y", optInt(specCopy, "originY", 0)),
                            optInt(specCopy, "origin_z", optInt(specCopy, "originZ", 0))
                    );
                    Boolean flyOpt = a.has("fly") && !a.get("fly").isJsonNull() ? optBool(a, "fly", false) : null;
                    String tempoOpt = optStr(a, "tempo", "");
                    spendProportionalEnergy(compiled.totalBlocks(), tempoOpt);
                    return p.getController().enqueueChunkedPlacements(compiled.orderedWorldPlacements(), flyOpt, tempoOpt);
                }, 60));
                case "mc_mine_area", "mc_clear_area" -> new ToolResult(true, awaitPhysicalPlayerTask(p -> {
                    syncControllerEnergyFromLocalStore(p);
                    Boolean flyOpt = a.has("fly") && !a.get("fly").isJsonNull() ? optBool(a, "fly", false) : null;
                    String tempoOpt = optStr(a, "tempo", "");
                    return p.getController().enqueueMineArea(
                            optInt(a, "x1", p.getBlockX() - 1),
                            optInt(a, "y1", p.getBlockY()),
                            optInt(a, "z1", p.getBlockZ() - 1),
                            optInt(a, "x2", p.getBlockX() + 1),
                            optInt(a, "y2", p.getBlockY() + 2),
                            optInt(a, "z2", p.getBlockZ() + 1),
                            optStr(a, "block", ""),
                            flyOpt,
                            tempoOpt,
                            optBool(a, "structures_only", false),
                            optBool(a, "include_terrain", false),
                            optBool(a, "confirm_large", false)
                    );
                }, 75));
                case "mc_preview_build", "mc_design_blueprint", "preview_build" -> {
                    MinecraftServer srv = serverSupplier.get();
                    if (srv == null) {
                        String preview = blueprintVisualizer.previewAndSave(a, 0, 64, 0, null);
                        yield new ToolResult(true, preview);
                    }
                    String preview = callOnServerThread(() -> {
                        AtmospherePlayerEntity p = playerSupplier.get();
                        int defX = 0, defY = 64, defZ = 0;
                        BuildBlueprintVisualizer.WorldTerrainProbe probe = null;
                        if (p != null && !p.isRemoved()) {
                            var look = p.getLookAngle();
                            defX = (int) Math.floor(p.getX() + look.x * 3.0);
                            defY = p.getBlockY();
                            defZ = (int) Math.floor(p.getZ() + look.z * 3.0);
                            probe = p.getController().createTerrainProbe();
                        }
                        String out = blueprintVisualizer.previewAndSave(a, defX, defY, defZ, probe);
                        BuildBlueprintVisualizer.CompiledBlueprint bp = blueprintVisualizer.getBlueprint(optStr(a, "name", "structure"));
                        if (bp != null && p != null && !p.isRemoved()) {
                            p.getController().showBlueprintHologram(bp);
                            p.getController().aimGazeAt(
                                    bp.originX + bp.sizeX * 0.5,
                                    bp.originY + bp.sizeY * 0.5,
                                    bp.originZ + bp.sizeZ * 0.5,
                                    18.0F
                            );
                        }
                        return out;
                    });
                    yield new ToolResult(true, preview);
                }
                case "mc_build_blueprint", "build_blueprint" -> {
                    String bpName = optStr(a, "name", "structure");
                    BuildBlueprintVisualizer.CompiledBlueprint bp = blueprintVisualizer.getBlueprint(bpName);
                    if (bp == null || bp.totalBlocks() == 0) {
                        yield new ToolResult(false, "Blueprint '" + bpName + "' not found. Design and preview it first with `mc_preview_build(name=\"" + bpName + "\", ...)`.");
                    }
                    Boolean flyOpt = a.has("fly") && !a.get("fly").isJsonNull() ? optBool(a, "fly", false) : null;
                    String tempoOpt = optStr(a, "tempo", "");
                    spendProportionalEnergy(bp.totalBlocks(), tempoOpt);
                    String built = awaitPhysicalPlayerTask(p -> {
                        syncControllerEnergyFromLocalStore(p);
                        return p.getController().enqueueChunkedPlacements(bp.orderedWorldPlacements(), flyOpt, tempoOpt);
                    }, 75);
                    yield new ToolResult(true, built);
                }
                case "mc_craft_item", "mc_craft" -> new ToolResult(true, awaitPhysicalPlayerTask(p ->
                        p.getController().enqueueCraftItem(
                                optStr(a, "item", ""),
                                optInt(a, "times", optInt(a, "count", 1))
                        ), 18));
                case "mc_equip_item", "mc_equip" -> new ToolResult(true, requirePlayerOnServer(p ->
                        p.getController().equipItemOrArmor(optStr(a, "item", ""))));
                case "mc_eat_food", "mc_eat" -> new ToolResult(true, awaitPhysicalPlayerTask(p ->
                        p.getController().enqueueEatFood(), 15));
                case "mc_attack_entity", "mc_attack" -> new ToolResult(true, awaitPhysicalPlayerTask(p ->
                        p.getController().enqueueAttackEntity(optInt(a, "entity_id", -1), optStr(a, "target", "")), 20));
                case "mc_interact_block", "mc_interact" -> new ToolResult(true, awaitPhysicalPlayerTask(p ->
                        p.getController().enqueueInteractBlock(
                                optInt(a, "x", p.getBlockX()),
                                optInt(a, "y", p.getBlockY()),
                                optInt(a, "z", p.getBlockZ())
                        ), 18));
                case "mc_container_transfer" -> new ToolResult(true, requirePlayerOnServer(p ->
                        p.getController().containerTransfer(optInt(a, "x", p.getBlockX()), optInt(a, "y", p.getBlockY()), optInt(a, "z", p.getBlockZ()),
                                optStr(a, "action", "take"), optStr(a, "item", ""), optInt(a, "count", 64))));
                case "mc_drop_item" -> new ToolResult(true, requirePlayerOnServer(p ->
                        p.getController().dropItem(optStr(a, "item", ""), optInt(a, "count", 1))));
                case "mc_chat", "send_followup", "send_message_to_user" -> {
                    String msg = AgentMemoryStore.normalizeLegibleFormatting(optStr(a, "message", optStr(a, "text", "")));
                    if (msg.isBlank()) yield new ToolResult(false, "Empty message.");
                    chatBroadcaster.accept(msg);
                    yield new ToolResult(true, "Message sent to Minecraft chat; continuing turn.");
                }
                case "mc_run_command", "mc_command", "minecraft_command", "run_mc_command", "slash_command" -> {
                    String rawCmd = optStr(a, "command", optStr(a, "cmd", "")).trim();
                    if (rawCmd.isEmpty()) yield new ToolResult(false, "Empty command.");
                    boolean confirmLarge = optBool(a, "confirm_large", false);
                    String out = callOnServerThread(() -> {
                        MinecraftServer srv = serverSupplier.get();
                        if (srv == null) return "Server not running.";
                        AtmospherePlayerEntity bot = playerSupplier.get();
                        CommandSourceStack baseSrc = (bot != null && !bot.isRemoved())
                                ? bot.createCommandSourceStack()
                                : srv.createCommandSourceStack();

                        List<String> subCmds = new ArrayList<>();
                        for (String ln : rawCmd.split("\\r?\\n")) {
                            String c = ln.trim().replaceFirst("^/+", "").trim();
                            if (!c.isEmpty()) {
                                String guard = WorldObservationHarness.checkFillCommandGuardrail(c, baseSrc.getPosition(), confirmLarge);
                                if (guard != null) {
                                    return guard;
                                }
                                subCmds.add(c);
                            }
                        }

                        List<String> lines = new ArrayList<>();
                        CommandSource captureSource = new CommandSource() {
                            @Override
                            public void sendSystemMessage(Component component) {
                                String s = component.getString().trim();
                                if (!s.isEmpty()) lines.add(s);
                            }

                            @Override
                            public boolean acceptsSuccess() {
                                return true;
                            }

                            @Override
                            public boolean acceptsFailure() {
                                return true;
                            }

                            @Override
                            public boolean shouldInformAdmins() {
                                return false;
                            }
                        };
                        int[] lastResult = {0};
                        boolean[] lastOk = {true};
                        CommandResultCallback cb = (success, result) -> {
                            lastOk[0] = success;
                            lastResult[0] = result;
                        };
                        CommandSourceStack src = baseSrc
                                .withSource(captureSource)
                                .withPermission(4)
                                .withCallback(cb);

                        for (String c : subCmds) {
                            srv.getCommands().performPrefixedCommand(src, c);
                        }
                        String summary = String.format(Locale.US, "Executed /%s (ok=%s, result=%d)",
                                String.join(" ; /", subCmds), lastOk[0], lastResult[0]);
                        return lines.isEmpty() ? summary : (summary + ":\n" + String.join("\n", lines));
                    });
                    yield new ToolResult(true, out);
                }
                case "mc_tic", "mc_emote", "mc_gesture", "body_tic" -> new ToolResult(true, awaitPhysicalPlayerTask(p ->
                        p.getController().enqueuePhysicalTic(
                                optStr(a, "tic", optStr(a, "gesture", optStr(a, "emote", "curious_glance"))),
                                optStr(a, "target", optStr(a, "player", ""))
                        ), 10));
                case "jvm_inspect_container" -> {
                    if (!config.jvmContainerAccess) yield new ToolResult(false, "JVM container access is disabled in config.");
                    yield new ToolResult(true, jvmBridge.inspectContainer(serverSupplier.get(), playerSupplier.get()));
                }
                case "jvm_inspect_class" -> {
                    if (!config.jvmContainerAccess) yield new ToolResult(false, "JVM container access is disabled in config.");
                    yield new ToolResult(true, jvmBridge.inspectClass(optStr(a, "class_name", optStr(a, "className", "")), optStr(a, "filter", "")));
                }
                case "jvm_access_member" -> {
                    if (!config.jvmContainerAccess) yield new ToolResult(false, "JVM container access is disabled in config.");
                    JsonArray callArgs = a.has("args") && a.get("args").isJsonArray() ? a.getAsJsonArray("args") : new JsonArray();
                    yield new ToolResult(true, jvmBridge.accessMember(
                            serverSupplier.get(), playerSupplier.get(),
                            optStr(a, "target", ""), optStr(a, "member", ""), optStr(a, "action", "invoke"), callArgs));
                }
                case "jvm_eval_java" -> {
                    if (!config.jvmContainerAccess) yield new ToolResult(false, "JVM container access is disabled in config.");
                    yield new ToolResult(true, jvmBridge.evalJava(
                            serverSupplier.get(), playerSupplier.get(),
                            optStr(a, "code", ""), optStr(a, "imports", "")));
                }
                case "read_file" -> readWorkspaceFile(optStr(a, "path", ""));
                case "write_file" -> writeWorkspaceFile(optStr(a, "path", ""), optStr(a, "content", ""));
                case "list_dir" -> listWorkspaceDir(optStr(a, "path", ""));
                case "fetch_url" -> fetchUrl(optStr(a, "url", ""));
                case "get_time" -> {
                    String realNow = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("EEEE, MMM d yyyy, h:mm:ss a z", Locale.US));
                    MinecraftServer srv = serverSupplier.get();
                    String mcTime = srv != null ? (" | Minecraft Overworld DayTime: " + (srv.overworld().getDayTime() % 24000L)) : "";
                    yield new ToolResult(true, "Real-world time: " + realNow + mcTime);
                }
                case "remember_memory" -> new ToolResult(true, memoryStore.rememberMemory(optStr(a, "category", "World"), optStr(a, "content", "")));
                case "recall_memory" -> new ToolResult(true, memoryStore.recallMemory(optStr(a, "query", "")));
                case "append_diary" -> new ToolResult(true, memoryStore.appendDiary(optStr(a, "phase", "NOTE"), optStr(a, "note", "")));
                case "update_intentions" -> new ToolResult(true, memoryStore.saveIntentions(optStr(a, "intentions", "")));
                case "set_next_wakeup" -> {
                    String reason = optStr(a, "reason", "");
                    long delayMs = a.has("seconds")
                            ? Math.max(0L, optInt(a, "seconds", 0) * 1000L)
                            : Math.max(0L, optInt(a, "minutes", 0) * 60_000L);
                    memoryStore.scheduleNextWakeDelayMs(delayMs, reason, System.currentTimeMillis());
                    yield new ToolResult(true, "Scheduled next continuous cycle in " + (delayMs / 1000L) + "s.");
                }
                case "go_to_sleep" -> {
                    int mins = optInt(a, "minutes", 30);
                    String reason = optStr(a, "reason", "Resting");
                    memoryStore.enterSleep(mins, reason, System.currentTimeMillis());
                    yield new ToolResult(true, "Entered sleep for ~" + mins + "m (" + reason + ").");
                }
                case "logic_chain", "think_chain", "plan_thoughts" -> new ToolResult(
                        true,
                        ThoughtChainHelper.executeLogicChainTool(memoryStore.getWorkspaceDir(), a)
                );
                default -> new ToolResult(false, "Unknown tool: " + name);
            };
        } catch (Exception e) {
            AtmosphereLog.warn("Tool error (" + name + "): " + e.getMessage());
            return new ToolResult(false, "Tool error (" + name + "): " + e.getMessage());
        }
    }

    /**
     * Schedules a multi-tick 20-TPS physical task on {@link PlayerActionController} without blocking
     * the MinecraftServer main thread, then awaits physical completion on the background worker thread.
     */
    private String awaitPhysicalPlayerTask(
            java.util.function.Function<AtmospherePlayerEntity, CompletableFuture<String>> taskFactory,
            long timeoutSec
    ) throws Exception {
        MinecraftServer srv = serverSupplier.get();
        if (srv != null && srv.isSameThread()) {
            // Never block the server tick thread if invoked synchronously from a JVM eval snippet
            AtmospherePlayerEntity p = playerSupplier.get();
            if (p == null || p.isRemoved()) {
                return "Embodied player is not currently spawned in the world (run `/atm spawn` or wait for world join).";
            }
            taskFactory.apply(p);
            return "Queued physical action on 20-TPS controller.";
        }
        CompletableFuture<CompletableFuture<String>> kickoff = new CompletableFuture<>();
        if (srv == null) {
            return "Minecraft server is not currently running.";
        }
        srv.execute(() -> {
            try {
                AtmospherePlayerEntity p = playerSupplier.get();
                if (p == null || p.isRemoved()) {
                    kickoff.complete(CompletableFuture.completedFuture(
                            "Embodied player is not currently spawned in the world (run `/atm spawn` or wait for world join)."));
                } else {
                    kickoff.complete(taskFactory.apply(p));
                }
            } catch (Throwable t) {
                kickoff.completeExceptionally(t);
            }
        });
        CompletableFuture<String> physicalFuture = kickoff.get(5, TimeUnit.SECONDS);
        return physicalFuture.get(timeoutSec, TimeUnit.SECONDS);
    }

    private void syncControllerEnergyFromLocalStore(AtmospherePlayerEntity p) {
        if (!config.isWorldModeActive()) {
            double e = memoryStore.applyPassiveRecharge(System.currentTimeMillis()).energy;
            p.getController().setCurrentEnergy(e);
        }
    }

    private void spendProportionalEnergy(int blockCount, String tempo) {
        if (blockCount <= 4) return;
        double mult = ("burst".equalsIgnoreCase(tempo) || "fast".equalsIgnoreCase(tempo)) ? 0.00035 : 0.00018;
        double cost = Math.min(0.12, blockCount * mult);
        AgentMemoryStore.MindState st = memoryStore.loadMindState();
        st.energy = Math.max(0.06, st.energy - cost);
        memoryStore.saveMindState(st);
    }

    private String requirePlayerOnServer(java.util.function.Function<AtmospherePlayerEntity, String> action) throws Exception {
        return callOnServerThread(() -> {
            AtmospherePlayerEntity p = playerSupplier.get();
            if (p == null || p.isRemoved()) {
                return "Embodied player is not currently spawned in the world (run `/atm spawn` or wait for world join).";
            }
            return action.apply(p);
        });
    }

    private <T> T callOnServerThread(Supplier<T> fn) throws Exception {
        MinecraftServer srv = serverSupplier.get();
        if (srv == null || srv.isSameThread()) {
            return fn.get();
        }
        CompletableFuture<T> fut = new CompletableFuture<>();
        srv.execute(() -> {
            try {
                fut.complete(fn.get());
            } catch (Throwable t) {
                fut.completeExceptionally(t);
            }
        });
        return fut.get(15, TimeUnit.SECONDS);
    }

    private ToolResult readWorkspaceFile(String rel) {
        Path p = resolveSafePath(rel);
        if (p == null) return new ToolResult(false, "Path escapes atmosphere workspace.");
        if (!Files.isRegularFile(p)) return new ToolResult(false, "File not found: " + rel);
        try {
            String txt = Files.readString(p, StandardCharsets.UTF_8);
            if (txt.length() > 24_000) txt = txt.substring(0, 24_000) + "\n… [truncated]";
            return new ToolResult(true, txt);
        } catch (Exception e) {
            return new ToolResult(false, "Read error: " + e.getMessage());
        }
    }

    private ToolResult writeWorkspaceFile(String rel, String content) {
        Path p = resolveSafePath(rel);
        if (p == null) return new ToolResult(false, "Path escapes atmosphere workspace.");
        try {
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, content, StandardCharsets.UTF_8);
            return new ToolResult(true, "Wrote " + content.length() + " chars to " + memoryStore.getWorkspaceDir().relativize(p));
        } catch (Exception e) {
            return new ToolResult(false, "Write error: " + e.getMessage());
        }
    }

    private ToolResult listWorkspaceDir(String rel) {
        Path p = resolveSafePath(rel == null ? "" : rel);
        if (p == null || !Files.isDirectory(p)) return new ToolResult(false, "Directory not found.");
        try (Stream<Path> s = Files.list(p)) {
            List<String> items = s.sorted()
                    .limit(100)
                    .map(c -> c.getFileName().toString() + (Files.isDirectory(c) ? "/" : ""))
                    .toList();
            return new ToolResult(true, items.isEmpty() ? "(empty)" : String.join("\n", items));
        } catch (Exception e) {
            return new ToolResult(false, "List error: " + e.getMessage());
        }
    }

    private Path resolveSafePath(String rel) {
        Path root = memoryStore.getWorkspaceDir().toAbsolutePath().normalize();
        Path target = (rel == null || rel.isBlank()) ? root : root.resolve(rel.trim()).normalize();
        return target.startsWith(root) ? target : null;
    }

    private ToolResult fetchUrl(String url) {
        if (url == null || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            return new ToolResult(false, "Provide a valid http:// or https:// URL.");
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", "Atmosphere-Minecraft/1.0")
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String body = resp.body() == null ? "" : resp.body().replaceAll("(?is)<script[\\s\\S]*?</script>", "")
                    .replaceAll("(?is)<style[\\s\\S]*?</style>", "")
                    .replaceAll("<[^>]+>", " ")
                    .replaceAll("\\s+", " ")
                    .trim();
            if (body.length() > 12_000) body = body.substring(0, 12_000) + "…";
            return new ToolResult(resp.statusCode() < 400, "HTTP " + resp.statusCode() + ":\n" + body);
        } catch (Exception e) {
            return new ToolResult(false, "Fetch failed: " + e.getMessage());
        }
    }

    private static JsonObject prop(String type, String desc) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.addProperty("description", desc);
        return o;
    }

    private static JsonObject arrayProp(String desc) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "array");
        o.addProperty("description", desc);
        JsonObject items = new JsonObject();
        items.addProperty("type", "string");
        o.add("items", items);
        return o;
    }

    private static JsonObject fn(String name, String desc, Map<String, JsonObject> props, List<String> req) {
        JsonObject pObj = new JsonObject();
        for (var e : props.entrySet()) pObj.add(e.getKey(), e.getValue());
        JsonArray reqArr = new JsonArray();
        for (String r : req) reqArr.add(r);

        JsonObject params = new JsonObject();
        params.addProperty("type", "object");
        params.add("properties", pObj);
        params.add("required", reqArr);

        JsonObject fnObj = new JsonObject();
        fnObj.addProperty("name", name);
        fnObj.addProperty("description", desc);
        fnObj.add("parameters", params);

        JsonObject wrap = new JsonObject();
        wrap.addProperty("type", "function");
        wrap.add("function", fnObj);
        return wrap;
    }

    private static String optStr(JsonObject o, String k, String def) {
        JsonElement el = o.get(k);
        return (el != null && el.isJsonPrimitive()) ? el.getAsString() : def;
    }

    private static int optInt(JsonObject o, String k, int def) {
        JsonElement el = o.get(k);
        try { return (el != null && el.isJsonPrimitive()) ? el.getAsInt() : def; } catch (Exception e) { return def; }
    }

    private static double optDouble(JsonObject o, String k, double def) {
        JsonElement el = o.get(k);
        try { return (el != null && el.isJsonPrimitive()) ? el.getAsDouble() : def; } catch (Exception e) { return def; }
    }

    private static boolean optBool(JsonObject o, String k, boolean def) {
        JsonElement el = o.get(k);
        try { return (el != null && el.isJsonPrimitive()) ? el.getAsBoolean() : def; } catch (Exception e) { return def; }
    }
}
