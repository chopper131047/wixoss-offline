# Open!batoru Offline Mode (2-Side Solo & Tactical Heuristic AI)

A 100% offline add-on for **Open!batoru (`0.19.48-beta`)** that adds a local authoritative UDP game server, a Deck Selector GUI, **2-Side Solo** play (dual windows), and a **Tactical Heuristic AI Opponent** (single-window VS AI) — **without modifying `OpenBatoru.jar` or `LAUNCH.bat`**.

## Features
- **Zero external dependencies**: Compiles and runs using Open!batoru's bundled OpenJDK 21 + JavaFX + built-in ASM.
- **2-Side Solo Mode**: Play both sides simultaneously in side-by-side windows.
- **VS AI Mode (Single Window)**: Play against a 100% offline Tactical Heuristic AI (`EASY` / `NORMAL` / `HARD`) with Client 2 hidden off-screen and automatic process cleanup on exit.
- **Pluggable AI Architecture**: Clean `AiDecisionProvider` interface and `AiStateSerializer.toCompactJson()` ready for future LLM (Ollama / Gemini / OpenAI-compatible) integration.
- **Full Format Support**: Works with Key, All-Star, and Diva formats (including Assist LRIGs, `Unlimited Grow!`, Craft/Acce, Life Burst, Guard, and Cut-In).

## Setup & Usage
1. Copy `LAUNCH_OFFLINE_2P.bat` and the `offline/` folder into your existing **Open!batoru** root directory (alongside `OpenBatoru.jar`, `jdk/`, `cards/`, and `decks/`).
2. Double-click **`LAUNCH_OFFLINE_2P.bat`** (automatically compiles `offline/build/offline-agent.jar` on first run).
3. Choose **Mode** (`VS AI` or `2-Side Solo`), pick decks for both sides, and click **Start Match**.

## Build & Tests
```bat
offline\build.bat
```
Automated test suites live in `offline/tests/`:
- `OfflineProtocolTest.java` — packet checksum, deck loading, authoritative state, bytecode patching, and live UDP session protocol tests.
- `OfflineAiTest.java` — heuristic evaluator, decision provider, and JSON state serialization tests.
