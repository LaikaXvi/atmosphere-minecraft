# Atmosphere for Minecraft (Fabric 1.21.1)

Embodied autonomous AI player, persistent memory & continuous reactive loop, hybrid **Standalone (Abliteration.ai / OpenAI / Local GGUF)** + **Atmosphere World (`atmpair://` / 6-char code)** backend, and full **Minecraft Java 21 Container** introspection & dynamic code execution bridge.

## Installation
1. Install **Fabric Loader** (`>= 0.16.0`) and **Fabric API** for **Minecraft 1.21.1**.
2. Drop `atmosphere-minecraft-1.21.1.jar` into your `.minecraft/mods/` (or server `mods/`) directory.
3. Launch Minecraft `1.21.1` and enter a world — Atmosphere automatically spawns its embodied player alongside you.

## Quick Setup Commands (`/atmosphere` or `/atm`)
- **Standalone API (Abliteration.ai / OpenAI / Local GGUF):**
  - `/atm apikey <apiKey>` *(defaults to `https://api.abliteration.ai/v1` and auto-discovers models)*
  - `/atm apikey <apiKey> <baseUrl> <model>` *(e.g. `http://127.0.0.1:8080/v1` for local `llama-server` / Ollama)*
- **Pair with an Android / Windows Atmosphere World:**
  - `/atm pair <6-char-code-or-atmpair://...>`
  - `/atm standalone` *(switch back to embedded standalone runtime)*
- **Embodied Player & Loop Controls:**
  - `/atm status` — view live body position/vitals, backend, model, energy %, phase, and focus
  - `/atm spawn` / `/atm despawn` / `/atm tp` — spawn, despawn, or teleport the embodied player
  - `/atm name <username>` — change player username & Mojang skin
  - `/atm model [modelId]` — list or switch active model
  - `/atm autonomy <true|false>` — toggle continuous autonomous play
  - `/atm sleep [minutes]` / `/atm wake` — rest or wake immediately
  - `/atm prompt [customPersonaOrReset]` — view or customize `.agents/system_prompt.txt`
  - `/atm logs [count]` — inspect full untruncated `[mind]` and tool logs
