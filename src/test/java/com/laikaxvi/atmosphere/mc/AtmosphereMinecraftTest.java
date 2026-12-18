package com.laikaxvi.atmosphere.mc;

import com.google.gson.JsonArray;
import com.laikaxvi.atmosphere.mc.agent.AgentToolkit;
import com.laikaxvi.atmosphere.mc.core.AgentMemoryStore;
import com.laikaxvi.atmosphere.mc.core.AtmosphereConfig;
import com.laikaxvi.atmosphere.mc.core.PairingResolver;
import com.laikaxvi.atmosphere.mc.jvm.JvmContainerBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AtmosphereMinecraftTest {

    @Test
    void pairingResolverDecodesAtmpairAndPairFragment() throws Exception {
        String payload = "{\"url\":\"https://demo.trycloudflare.com/chat\",\"token\":\"sec_123\",\"name\":\"Pixel 9 World\"}";
        String b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));

        PairingResolver.ResolvedWorld r1 = PairingResolver.resolve("atmpair://" + b64);
        assertEquals("https://demo.trycloudflare.com", r1.endpointUrl());
        assertEquals("sec_123", r1.token());
        assertEquals("Pixel 9 World", r1.name());

        PairingResolver.ResolvedWorld r2 = PairingResolver.resolve("https://demo.trycloudflare.com/pair#" + b64);
        assertEquals("https://demo.trycloudflare.com", r2.endpointUrl());
        assertEquals("sec_123", r2.token());
    }

    @Test
    void memoryStorePersistsUntruncatedDiarySleepAndZeroSecondContinuation(@TempDir Path tmpDir) {
        AgentMemoryStore store = new AgentMemoryStore(tmpDir);
        String longThought = "Exploring the lush cave beneath spawn. ".repeat(40).trim();
        store.appendDiary("THOUGHT", longThought);
        String diary = store.recentDiary(5);
        assertTrue(diary.contains(longThought), "Full multi-hundred-char thought must not be truncated");

        long t0 = 1_000_000L;
        AgentMemoryStore.MindState init = new AgentMemoryStore.MindState();
        init.energy = 0.25;
        store.saveMindState(init);
        store.enterSleep(40, "Nighttime rest", t0);
        assertTrue(store.loadMindState().isSleeping(t0 + 5_000L));

        AgentMemoryStore.MindState woke = store.wakeFromSleep("Player spoke", t0 + 20 * 60_000L, true);
        assertEquals("IDLE", woke.phase);
        assertTrue(woke.energy >= 0.62, "Half-slept window must preserve recharged energy");

        AgentMemoryStore.MindState cont = store.scheduleNextWakeDelayMs(0L, "Continue mining vein", t0 + 50_000L);
        assertEquals(t0 + 50_000L, cont.nextWakeAtMs);
    }

    @Test
    void jvmContainerBridgeInspectsReflectsAndCompilesLiveJava21() {
        JvmContainerBridge bridge = new JvmContainerBridge();

        String clsInfo = bridge.inspectClass("java.lang.StringBuilder", "append");
        assertTrue(clsInfo.contains("Class: java.lang.StringBuilder"));
        assertTrue(clsInfo.contains("append("));

        // Construct a StringBuilder reflectively, invoke append, and read toString via live handle
        JsonArray initArgs = new JsonArray();
        initArgs.add("Atmosphere");
        String created = bridge.accessMember(null, null, "java.lang.StringBuilder", null, "new", initArgs);
        assertTrue(created.contains("$obj_1"), "Expected handle in: " + created);

        JsonArray appendArgs = new JsonArray();
        appendArgs.add("+Minecraft1.21.1");
        bridge.accessMember(null, null, "$obj_1", "append", "invoke", appendArgs);
        String strOut = bridge.accessMember(null, null, "$obj_1", "toString", "invoke", new JsonArray());
        assertTrue(strOut.contains("Atmosphere+Minecraft1.21.1"), "Got: " + strOut);

        // Live in-memory Java 21 compilation & execution inside the container
        String evalOut = bridge.evalJava(
                null,
                null,
                "bindings.put(\"answer\", 21 * 2); return \"Java21Eval:\" + bindings.get(\"answer\");",
                ""
        );
        assertTrue(evalOut.contains("Java21Eval:42"), "Expected compiled Java 21 eval result, got: " + evalOut);
    }

    @Test
    void toolkitParsesXmlFallbackAndExecutesWorkspaceAndFollowupTools(@TempDir Path tmpDir) {
        AtmosphereConfig cfg = AtmosphereConfig.load(tmpDir.resolve("atmosphere.json"));
        AgentMemoryStore store = new AgentMemoryStore(tmpDir.resolve("atmosphere"));
        JvmContainerBridge bridge = new JvmContainerBridge();
        List<String> chats = new ArrayList<>();

        AgentToolkit tk = new AgentToolkit(cfg, store, bridge, () -> null, () -> null, chats::add);
        assertTrue(tk.toolDefinitions().size() >= 24);

        var parsed = tk.parseFallbackToolCalls(
                "Let me check! <tool_call>{\"name\":\"send_followup\",\"arguments\":{\"message\":\"Found diamonds!\"}}</tool_call>"
        );
        assertEquals(1, parsed.size());
        assertEquals("send_followup", parsed.get(0).name());

        AgentToolkit.ToolResult chatRes = tk.executeTool(parsed.get(0).name(), parsed.get(0).args());
        assertTrue(chatRes.ok());
        assertEquals(List.of("Found diamonds!"), chats);
    }
}
