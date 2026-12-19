package com.laikaxvi.atmosphere.mc;

import com.laikaxvi.atmosphere.mc.agent.AgentToolkit;
import com.laikaxvi.atmosphere.mc.agent.AtmosphereAgentEngine;
import com.laikaxvi.atmosphere.mc.agent.ContinuousAutonomyLoop;
import com.laikaxvi.atmosphere.mc.core.AgentMemoryStore;
import com.laikaxvi.atmosphere.mc.core.AtmosphereConfig;
import com.laikaxvi.atmosphere.mc.core.AtmosphereLog;
import com.laikaxvi.atmosphere.mc.core.MinecraftBridgeLink;
import com.laikaxvi.atmosphere.mc.core.PairingResolver;
import com.laikaxvi.atmosphere.mc.jvm.JvmContainerBridge;
import com.laikaxvi.atmosphere.mc.player.AtmospherePlayerEntity;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * Main Fabric 1.21.1 entrypoint for Atmosphere:
 *  - Injects {@link AtmospherePlayerEntity} into the world as a real physical player
 *  - Bridges in-game chat directly to the uncapped {@link AtmosphereAgentEngine}
 *  - Runs {@link ContinuousAutonomyLoop} and {@link JvmContainerBridge} inside the Minecraft JVM
 *  - Registers `/atmosphere` (and `/atm`) commands for pairing, API keys, models, spawning, and logs
 */
public final class AtmosphereMod implements ModInitializer {

    private static AtmosphereMod instance;

    private AtmosphereConfig config;
    private AgentMemoryStore memoryStore;
    private JvmContainerBridge jvmBridge;
    private AgentToolkit toolkit;
    private AtmosphereAgentEngine engine;
    private ContinuousAutonomyLoop autonomyLoop;
    private MinecraftBridgeLink bridgeLink;

    private volatile MinecraftServer activeServer;
    private volatile AtmospherePlayerEntity embodiedPlayer;
    private volatile String lastBroadcastLine = "";
    private volatile long lastBroadcastAtMs = 0L;

    public static AtmosphereMod getInstance() {
        return instance;
    }

    @Override
    public void onInitialize() {
        instance = this;
        Path gameDir = FabricLoader.getInstance().getGameDir();
        Path configDir = FabricLoader.getInstance().getConfigDir();

        this.config = AtmosphereConfig.load(configDir.resolve("atmosphere.json"));
        this.memoryStore = new AgentMemoryStore(gameDir.resolve("atmosphere"));
        this.jvmBridge = new JvmContainerBridge();
        this.toolkit = new AgentToolkit(
                config,
                memoryStore,
                jvmBridge,
                () -> activeServer,
                this::resolveLivePlayer,
                this::broadcastBotChat
        );
        this.engine = new AtmosphereAgentEngine(config, toolkit);
        this.bridgeLink = new MinecraftBridgeLink(
                config,
                toolkit,
                () -> activeServer,
                this::resolveLivePlayer,
                this::broadcastBotChat
        );
        this.engine.setLiveBridgeActiveSupplier(this.bridgeLink::isBridgeActive);
        this.engine.setEnsureBridgeReadyHook(this.bridgeLink::ensureSyncedBeforeChat);
        this.autonomyLoop = new ContinuousAutonomyLoop(
                config,
                memoryStore,
                engine,
                this::resolveLivePlayer,
                this::broadcastBotChat
        );
        this.autonomyLoop.setBridgeLink(this.bridgeLink);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            registerCommands(dispatcher, "atmosphere");
            registerCommands(dispatcher, "atm");
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            this.activeServer = server;
            this.bridgeLink.start();
            this.autonomyLoop.start();
            if (config.autoSpawnPlayer && server.isDedicatedServer()) {
                BlockPos sp = server.overworld().getSharedSpawnPos();
                spawnEmbodiedPlayer(server, server.overworld(), Vec3.atBottomCenterOf(sp.above()), null);
            }
            AtmosphereLog.add("Atmosphere initialized on Minecraft 1.21.1 (mode=" + config.backendMode + ", player=" + config.playerName + ").");
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            this.autonomyLoop.stop();
            this.bridgeLink.stop();
            this.embodiedPlayer = null;
            this.activeServer = null;
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayer joining = handler.getPlayer();
            if (joining instanceof AtmospherePlayerEntity) return;
            if (config.autoSpawnPlayer && resolveLivePlayer() == null) {
                Vec3 near = joining.position().add(2.0, 0.0, 2.0);
                spawnEmbodiedPlayer(server, joining.serverLevel(), near, null);
            }
            if (!config.hasAnyBackendReady()) {
                joining.sendSystemMessage(Component.literal("[Atmosphere] ")
                        .withStyle(ChatFormatting.AQUA)
                        .append(Component.literal("Connect a model with `/atm apikey <key>` or `/atm pair <6-char-code>` to start playing!")
                                .withStyle(ChatFormatting.GRAY)));
            }
        });

        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            if (sender instanceof AtmospherePlayerEntity) return;
            String signed = message.signedContent() == null ? "" : message.signedContent().trim();
            String text = !signed.isEmpty() ? signed : message.decoratedContent().getString().trim();
            if (text.isEmpty() || text.startsWith("/")) return;
            if (!config.hasAnyBackendReady()) return;

            String botName = config.playerName == null ? "Atmosphere" : config.playerName;
            boolean mentioned = text.toLowerCase(Locale.ROOT).contains(botName.toLowerCase(Locale.ROOT))
                    || text.toLowerCase(Locale.ROOT).startsWith("@atm");
            int humanCount = 0;
            if (activeServer != null) {
                for (ServerPlayer p : activeServer.getPlayerList().getPlayers()) {
                    if (!(p instanceof AtmospherePlayerEntity)) humanCount++;
                }
            }
            if (config.respondToAllChat || mentioned || humanCount <= 1) {
                autonomyLoop.submitLivePlayerMessage(sender.getGameProfile().getName(), text);
            }
        });
    }

    private AtmospherePlayerEntity resolveLivePlayer() {
        AtmospherePlayerEntity cur = this.embodiedPlayer;
        if (cur != null && !cur.isRemoved()) return cur;
        MinecraftServer srv = this.activeServer;
        if (srv != null && config.playerName != null) {
            ServerPlayer found = srv.getPlayerList().getPlayerByName(config.playerName);
            if (found instanceof AtmospherePlayerEntity bot) {
                this.embodiedPlayer = bot;
                return bot;
            }
        }
        return null;
    }

    private void spawnEmbodiedPlayer(MinecraftServer server, ServerLevel level, Vec3 pos, CommandSourceStack feedback) {
        AtmospherePlayerEntity.spawnInWorld(
                server,
                level,
                pos,
                0.0F,
                0.0F,
                config.playerName,
                GameType.SURVIVAL,
                spawned -> {
                    this.embodiedPlayer = spawned;
                    if (feedback != null) {
                        feedback.sendSuccess(() -> Component.literal("[Atmosphere] Injected player '" + spawned.getGameProfile().getName() + "' into the world.")
                                .withStyle(ChatFormatting.GREEN), false);
                    }
                }
        );
    }

    private void broadcastBotChat(String rawText) {
        MinecraftServer srv = this.activeServer;
        if (srv == null || rawText == null || rawText.isBlank()) return;
        String clean = AgentMemoryStore.normalizeLegibleFormatting(rawText).trim();
        if (clean.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (clean.equals(this.lastBroadcastLine) && (now - this.lastBroadcastAtMs) < 4_000L) {
            return;
        }
        this.lastBroadcastLine = clean;
        this.lastBroadcastAtMs = now;
        String name = config.playerName == null || config.playerName.isBlank() ? "Atmosphere" : config.playerName;
        boolean isSystemNotice = clean.startsWith("[Atmosphere]");
        srv.execute(() -> {
            if (isSystemNotice) {
                srv.getPlayerList().broadcastSystemMessage(
                        Component.literal(clean).withStyle(ChatFormatting.YELLOW),
                        false
                );
                return;
            }
            for (String paragraph : clean.split("\n\n+")) {
                String line = paragraph.trim();
                if (line.isEmpty()) continue;
                Component chatComp = Component.literal("<" + name + "> ")
                        .withStyle(ChatFormatting.AQUA)
                        .append(Component.literal(line).withStyle(ChatFormatting.WHITE));
                srv.getPlayerList().broadcastSystemMessage(chatComp, false);
            }
        });
    }

    private void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher, String rootLiteral) {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal(rootLiteral)
                .executes(ctx -> showStatus(ctx.getSource()))
                .then(Commands.literal("status").executes(ctx -> showStatus(ctx.getSource())))
                .then(Commands.literal("spawn").executes(ctx -> {
                    CommandSourceStack src = ctx.getSource();
                    Vec3 pos = src.getPosition().add(1.5, 0.0, 1.5);
                    spawnEmbodiedPlayer(src.getServer(), src.getLevel(), pos, src);
                    return 1;
                }))
                .then(Commands.literal("despawn").executes(ctx -> {
                    AtmospherePlayerEntity bot = resolveLivePlayer();
                    if (bot == null) {
                        ctx.getSource().sendFailure(Component.literal("[Atmosphere] Embodied player is not currently spawned."));
                        return 0;
                    }
                    bot.despawnCleanly("Despawned via command");
                    this.embodiedPlayer = null;
                    ctx.getSource().sendSuccess(() -> Component.literal("[Atmosphere] Despawned embodied player."), false);
                    return 1;
                }))
                .then(Commands.literal("tp").executes(ctx -> {
                    AtmospherePlayerEntity bot = resolveLivePlayer();
                    if (bot == null) {
                        ctx.getSource().sendFailure(Component.literal("[Atmosphere] Spawn the player first with `/atm spawn`."));
                        return 0;
                    }
                    CommandSourceStack src = ctx.getSource();
                    Vec3 p = src.getPosition();
                    bot.teleportTo(src.getLevel(), p.x, p.y, p.z, src.getRotation().y, src.getRotation().x);
                    src.sendSuccess(() -> Component.literal("[Atmosphere] Teleported " + bot.getGameProfile().getName() + " to you."), false);
                    return 1;
                }))
                .then(Commands.literal("name")
                        .then(Commands.argument("username", StringArgumentType.word()).executes(ctx -> {
                            String nextName = StringArgumentType.getString(ctx, "username");
                            AtmospherePlayerEntity old = resolveLivePlayer();
                            if (old != null) old.despawnCleanly("Changing player name");
                            this.embodiedPlayer = null;
                            config.playerName = nextName;
                            config.save();
                            CommandSourceStack src = ctx.getSource();
                            spawnEmbodiedPlayer(src.getServer(), src.getLevel(), src.getPosition().add(1.5, 0, 1.5), src);
                            return 1;
                        })))
                .then(Commands.literal("apikey")
                        .then(Commands.argument("key", StringArgumentType.string())
                                .executes(ctx -> configureApiKey(ctx.getSource(), StringArgumentType.getString(ctx, "key"), null, null))
                                .then(Commands.argument("baseUrl", StringArgumentType.string())
                                        .executes(ctx -> configureApiKey(ctx.getSource(),
                                                StringArgumentType.getString(ctx, "key"),
                                                StringArgumentType.getString(ctx, "baseUrl"), null))
                                        .then(Commands.argument("model", StringArgumentType.greedyString())
                                                .executes(ctx -> configureApiKey(ctx.getSource(),
                                                        StringArgumentType.getString(ctx, "key"),
                                                        StringArgumentType.getString(ctx, "baseUrl"),
                                                        StringArgumentType.getString(ctx, "model")))))))
                .then(Commands.literal("pair")
                        .then(Commands.argument("code", StringArgumentType.greedyString()).executes(ctx -> {
                            String code = StringArgumentType.getString(ctx, "code");
                            CommandSourceStack src = ctx.getSource();
                            src.sendSuccess(() -> Component.literal("[Atmosphere] Resolving pairing code…").withStyle(ChatFormatting.GRAY), false);
                            CompletableFuture.runAsync(() -> {
                                try {
                                    PairingResolver.ResolvedWorld parsed = PairingResolver.resolve(code);
                                    PairingResolver.ResolvedWorld rw = PairingResolver.verifyAndSelectLiveWorld(parsed);
                                    config.worldEndpoint = rw.endpointUrl();
                                    config.worldLanEndpoint = rw.lanEndpointUrl() == null ? "" : rw.lanEndpointUrl();
                                    config.worldToken = rw.token();
                                    config.worldName = rw.name();
                                    config.backendMode = "world";
                                    config.save();
                                    bridgeLink.notifyReconfigured();
                                    src.getServer().execute(() -> {
                                        if (config.autoSpawnPlayer && resolveLivePlayer() == null) {
                                            spawnEmbodiedPlayer(src.getServer(), src.getLevel(), src.getPosition().add(1.8, 0.0, 1.8), src);
                                        }
                                        src.sendSuccess(() -> Component.literal(
                                                "[Atmosphere] Paired & linked HTTPBridge to World '" + rw.name() + "' (" + rw.endpointUrl() + ")! Type in chat to talk together.")
                                                .withStyle(ChatFormatting.GREEN), false);
                                    });
                                    autonomyLoop.triggerImmediateCheck(800L);
                                } catch (Exception e) {
                                    src.getServer().execute(() -> src.sendFailure(Component.literal(
                                            "[Atmosphere] Pairing failed: " + e.getMessage())));
                                }
                            });
                            return 1;
                        })))
                .then(Commands.literal("standalone").executes(ctx -> {
                    config.backendMode = "standalone";
                    config.save();
                    ctx.getSource().sendSuccess(() -> Component.literal("[Atmosphere] Switched to standalone embedded runtime (" + config.apiBaseUrl + ").")
                            .withStyle(ChatFormatting.GREEN), false);
                    return 1;
                }))
                .then(Commands.literal("model")
                        .executes(ctx -> {
                            CommandSourceStack src = ctx.getSource();
                            CompletableFuture.runAsync(() -> {
                                List<String> models = engine.discoverModels();
                                src.getServer().execute(() -> src.sendSuccess(() -> Component.literal(
                                        "[Atmosphere] Active model: " + (config.model.isBlank() ? "(auto)" : config.model)
                                                + "\nAvailable: " + (models.isEmpty() ? "(none discovered)" : String.join(", ", models)))
                                        .withStyle(ChatFormatting.AQUA), false));
                            });
                            return 1;
                        })
                        .then(Commands.argument("modelId", StringArgumentType.greedyString()).executes(ctx -> {
                            config.model = StringArgumentType.getString(ctx, "modelId").trim();
                            config.save();
                            ctx.getSource().sendSuccess(() -> Component.literal("[Atmosphere] Model set to: " + config.model)
                                    .withStyle(ChatFormatting.GREEN), false);
                            return 1;
                        })))
                .then(Commands.literal("autonomy")
                        .then(Commands.argument("enabled", BoolArgumentType.bool()).executes(ctx -> {
                            boolean en = BoolArgumentType.getBool(ctx, "enabled");
                            config.autonomousEnabled = en;
                            config.save();
                            if (en) autonomyLoop.triggerImmediateCheck(300L);
                            ctx.getSource().sendSuccess(() -> Component.literal("[Atmosphere] Continuous autonomy: " + (en ? "ENABLED" : "PAUSED"))
                                    .withStyle(en ? ChatFormatting.GREEN : ChatFormatting.YELLOW), false);
                            return 1;
                        })))
                .then(Commands.literal("sleep")
                        .executes(ctx -> {
                            memoryStore.enterSleep(30, "Manual sleep via /atm sleep", System.currentTimeMillis());
                            ctx.getSource().sendSuccess(() -> Component.literal("[Atmosphere] Sleeping for ~30m."), false);
                            return 1;
                        })
                        .then(Commands.argument("minutes", IntegerArgumentType.integer(1, 720)).executes(ctx -> {
                            int mins = IntegerArgumentType.getInteger(ctx, "minutes");
                            memoryStore.enterSleep(mins, "Manual sleep via /atm sleep", System.currentTimeMillis());
                            ctx.getSource().sendSuccess(() -> Component.literal("[Atmosphere] Sleeping for ~" + mins + "m."), false);
                            return 1;
                        })))
                .then(Commands.literal("wake").executes(ctx -> {
                    memoryStore.wakeFromSleep("Woken via /atm wake", System.currentTimeMillis(), false);
                    autonomyLoop.triggerImmediateCheck(300L);
                    ctx.getSource().sendSuccess(() -> Component.literal("[Atmosphere] Awake and active!").withStyle(ChatFormatting.GREEN), false);
                    return 1;
                }))
                .then(Commands.literal("say")
                        .then(Commands.argument("message", StringArgumentType.greedyString()).executes(ctx -> {
                            String msg = StringArgumentType.getString(ctx, "message");
                            String speaker = ctx.getSource().getTextName();
                            autonomyLoop.submitLivePlayerMessage(speaker, msg);
                            return 1;
                        })))
                .then(Commands.literal("prompt")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal("[Atmosphere Prompt]\n" + memoryStore.getSystemPrompt()), false);
                            return 1;
                        })
                        .then(Commands.argument("systemPrompt", StringArgumentType.greedyString()).executes(ctx -> {
                            String p = StringArgumentType.getString(ctx, "systemPrompt");
                            memoryStore.setSystemPrompt("reset".equalsIgnoreCase(p) ? "" : p);
                            ctx.getSource().sendSuccess(() -> Component.literal("[Atmosphere] Updated system prompt."), false);
                            return 1;
                        })))
                .then(Commands.literal("logs")
                        .executes(ctx -> printLogs(ctx.getSource(), 12))
                        .then(Commands.argument("count", IntegerArgumentType.integer(1, 200))
                                .executes(ctx -> printLogs(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "count")))));

        dispatcher.register(root);
    }

    private int configureApiKey(CommandSourceStack src, String key, String baseUrl, String model) {
        config.apiKey = key.trim();
        if (baseUrl != null && !baseUrl.isBlank()) config.apiBaseUrl = baseUrl.trim();
        if (model != null && !model.isBlank()) config.model = model.trim();
        config.backendMode = "standalone";
        config.save();
        CompletableFuture.runAsync(() -> {
            List<String> models = engine.discoverModels();
            if ((config.model == null || config.model.isBlank()) && !models.isEmpty()) {
                config.model = models.get(0);
                config.save();
            }
            src.getServer().execute(() -> src.sendSuccess(() -> Component.literal(
                    "[Atmosphere] Standalone API configured (" + config.apiBaseUrl + ", model="
                            + (config.model.isBlank() ? "auto" : config.model) + ", discovered=" + models.size() + " models)!")
                    .withStyle(ChatFormatting.GREEN), false));
            autonomyLoop.triggerImmediateCheck(400L);
        });
        return 1;
    }

    private int showStatus(CommandSourceStack src) {
        AgentMemoryStore.MindState st = memoryStore.applyPassiveRecharge(System.currentTimeMillis());
        AtmospherePlayerEntity bot = resolveLivePlayer();
        String bodyInfo = bot != null
                ? String.format(Locale.US, "SPAWNED as '%s' at (%.1f, %.1f, %.1f) HP=%.1f Hunger=%d (%s)",
                bot.getGameProfile().getName(), bot.getX(), bot.getY(), bot.getZ(),
                bot.getHealth(), bot.getFoodData().getFoodLevel(), bot.getController().activeActivitySummary())
                : "NOT SPAWNED (run `/atm spawn`)";
        String lanNote = (config.worldLanEndpoint != null && !config.worldLanEndpoint.isBlank())
                ? (" [alt: " + config.worldLanEndpoint + "]")
                : "";
        String backendInfo = config.isWorldModeActive()
                ? ("Paired World: " + config.worldName + " (" + config.worldEndpoint + ")" + lanNote + " | HTTPBridge: "
                        + (bridgeLink != null && bridgeLink.isBridgeActive() ? "CONNECTED" : "CONNECTING/FALLBACK"))
                : ("Standalone: " + config.apiBaseUrl + " | Key: " + (config.apiKey.isBlank() ? "unset" : "configured") + " | Model: " + (config.model.isBlank() ? "auto" : config.model));
        String msg = "[Atmosphere Status]\n"
                + "• Body: " + bodyInfo + "\n"
                + "• Backend: " + backendInfo + "\n"
                + "• Autonomy: " + (config.autonomousEnabled ? "CONTINUOUS" : "PAUSED")
                + " | Phase: " + st.phase + " | Energy: " + (int) (st.energy * 100) + "% | Cycles: " + st.pulseCount + "\n"
                + "• Focus: " + st.currentFocus + "\n"
                + "• JVM Bridge: " + (config.jvmContainerAccess ? "ENABLED" : "DISABLED");
        src.sendSuccess(() -> Component.literal(msg).withStyle(ChatFormatting.AQUA), false);
        return 1;
    }

    private int printLogs(CommandSourceStack src, int count) {
        List<String> lines = AtmosphereLog.recent(count);
        String out = lines.isEmpty() ? "(no logs yet)" : String.join("\n", lines);
        src.sendSuccess(() -> Component.literal("=== Atmosphere Full Console Logs ===\n" + out).withStyle(ChatFormatting.GRAY), false);
        return 1;
    }
}
