# Open!batoru Offline Mode (2-Side Solo, Tactical AI & Zero-Shot Hybrid LLM)

🌐 **Language / ภาษา:** **English** | [ภาษาไทย](README.th.md)

An unofficial, 100% offline add-on for **[Open!batoru](https://open.batoru.moe/)** (`0.19.48-beta`) that adds a local authoritative UDP game server (`127.0.0.1`), a Deck Selector launcher, **VS AI** play, **AI vs AI** bot matches, and **2-Side Solo** play — **without modifying `OpenBatoru.jar` or `LAUNCH.bat`**.

> **Prerequisite — Download Open!batoru First:**  
> This repository contains **only the offline add-on source and launcher** (`offline/` and `LAUNCH_OFFLINE_2P.bat`). It does **not** include Open!batoru binaries, card scripts, images, or decks.  
> Please download the official main client first from **[https://open.batoru.moe/](https://open.batoru.moe/)**.

---

## Features
- **Non-Invasive & Zero External Dependencies:** Does not touch `OpenBatoru.jar` or `LAUNCH.bat`. Compiles and runs directly using Open!batoru's bundled OpenJDK 21, JavaFX 23, `java.net.http`, and built-in ASM.
- **3 Play Modes:**
  - **VS AI (Single Window):** Play against a local AI opponent with the bot window hidden off-screen and automatic process cleanup on exit.
  - **AI vs AI (Watch Bots):** Pit two decks/bots against each other to test deck builds and matchups.
  - **2-Side Solo (Dual Windows):** Control both sides yourself in side-by-side windows.
- **Tactical Heuristic AI (`EASY` / `NORMAL` / `HARD` — 100% Offline, No LLM Required):**
  - Exact 3-lane Limit knapsack optimizer for SIGNI placement (`Assassin`, `Lancer`, `Double Crush`, Rise, and power matchups).
  - 2-Turn Lookahead & Turn Plan memory (`ALL_IN_LETHAL`, `TEMPO_PRESSURE`, `GROW_RAMP`, `CONSERVE_DEFENSE`).
  - Resource-first Main Phase sequencing, permanent Emblem ARTS Turn-1 priority, pre-Grow Ener/color retention, holding Defense ARTS during non-lethal own turns, LRIG-protected Guard skipping, and smart attack ordering.
  - Defense Step threat evaluation with anti-double-targeting, per-turn ARTS budgeting, and context-aware Craft / Acce selection.
- **Optional Zero-Shot Deck-Adaptive Hybrid LLM Brain (`Ollama` / `Gemini` / `OpenAI`):**
  - **Pre-Game Deck Playbook (`Analyze AI Deck`):** Automatically analyzes any `.deck` file (static card-script scan + 1-shot LLM synthesis) and caches the strategy playbook permanently by deck SHA-256 in `offline/cache/playbooks/` (`0ms` on repeat loads) — switch to any deck and play immediately with no per-card hardcoding.
  - **Non-Blocking Async LLM:** Evaluates both strategic Free Actions and Overlay Prompts (`Ener Charge`, `Search`, `Discard`, `Target`, `Mode Choice`, `Catalog Craft`, optional `Yes/No`) asynchronously on a background worker thread with strict JSON schema output, keeping JavaFX smooth and falling back cleanly to the offline Heuristic on any timeout or error.
  - **Default Local Preset:** Ollama at `http://localhost:11434/v1/chat/completions` with `qwen3:4b` (works smoothly on 6 GB VRAM GPUs). **Ollama is only needed for `LLM Hybrid` mode** — `HEURISTIC (Offline)` works out of the box with zero extra software.
- **Battle-Tested Rules & Format Support:**
  - Verified live across **97 DIVA tournament & starter decks** (49/49 live matchups + 10/10 diverse Hybrid LLM `qwen3:4b` matchups, 0 stalls, 0 crashes) and **446 automated unit/protocol assertions**.
  - Supports Solo/ARTS LRIGs, Assist LRIGs, `Unlimited Grow!`, Craft/Acce, Song Fragment (`#F`), Life Burst, Guard (including Ener-Guard), Defensive Cut-In, Crush Overrides, and multi-round Deck-Out Refresh.

---

## Setup & Usage

1. **Download and extract Open!batoru** from the official website: **[https://open.batoru.moe/](https://open.batoru.moe/)**
2. **Download or clone this repository** and copy `LAUNCH_OFFLINE_2P.bat` and the `offline/` folder into your Open!batoru root directory (alongside `OpenBatoru.jar`, `LAUNCH.bat`, `jdk/`, `cards/`, and `decks/`):
   ```text
   OpenBatoru/
   ├── OpenBatoru.jar        (from https://open.batoru.moe/)
   ├── LAUNCH.bat            (from https://open.batoru.moe/)
   ├── jdk/                  (from https://open.batoru.moe/)
   ├── cards/                (from https://open.batoru.moe/)
   ├── decks/                (from https://open.batoru.moe/)
   ├── LAUNCH_OFFLINE_2P.bat (from this repo)
   └── offline/              (from this repo)
   ```
3. **Run `LAUNCH_OFFLINE_2P.bat`** (double-click). On first run, it automatically compiles `offline/build/offline-agent.jar` using the bundled JDK.
4. **Configure your match** in the launcher:
   - Choose **Mode** (`VS AI`, `AI vs AI`, or `2-Side Solo`), **Format**, and **Decks** (subfolders inside `decks/` are scanned recursively).
   - Choose **AI Difficulty** (`EASY`, `NORMAL`, `HARD`) and **AI Brain** (`HEURISTIC (Offline)` or `LLM Hybrid`).
   - Click **Start Match**.
5. *(Optional — Local LLM Hybrid via Ollama)*
   - Install **[Ollama](https://ollama.com/)** and pull the default model: `ollama pull qwen3:4b`
   - Select **LLM Hybrid** in the launcher, click **Detect / Test**, and optionally click **Analyze AI Deck** (otherwise it auto-analyzes once before the match starts and caches the playbook permanently).
6. *(Online mode)* Your original `LAUNCH.bat` and `OpenBatoru.jar` remain completely untouched.

> **Security Note:** If you enter an API key in the launcher's LLM Hybrid settings, it is saved locally in `offline/launcher.cfg` (ignored by `.gitignore`). Do not share your `offline/launcher.cfg` file.

---

## Known Limitations (Beta)
- **Platform:** The bundled launcher (`LAUNCH_OFFLINE_2P.bat`) and build script (`offline\build.bat`) currently target **Windows**.
- **Format Coverage:** Heavily stress-tested on **DIVA** format (97 decks). **Key** and **All-Star** formats are supported, though rare legacy overlays/mechanics are less extensively tested.
- **Replays:** Automatic `.replay` file export from offline matches is not yet implemented.
- **Bug Reports:** If you encounter a stall, desync, or odd AI play, please share the deck(s) used and the logs in `offline/logs/` (`stdout_guest.log`, `stdout_host.log`, `stdout_server.log`).
- **Code Structure:** See [ARCHITECTURE.md](ARCHITECTURE.md) ([ภาษาไทย](ARCHITECTURE.th.md)) for a complete diagram and file-by-file breakdown.

---

## Build & Automated Tests

Build `offline/build/offline-agent.jar` manually from the Open!batoru root directory (close any running Open!batoru windows first):

```bat
offline\build.bat
```

Run both automated test suites in PowerShell (`OfflineAiTest` — 223 assertions, `OfflineProtocolTest` — 225 assertions):

```powershell
./jdk/bin/javac.exe -encoding UTF-8 --add-exports 'java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED' --module-path "./jdk/jfx/lib" --add-modules javafx.controls,javafx.fxml,javafx.graphics,javafx.media,javafx.base,java.net.http -cp "OpenBatoru.jar;offline/build/offline-agent.jar" -d "offline/build/test-classes" "offline/tests/OfflineAiTest.java" "offline/tests/OfflineProtocolTest.java"

./jdk/bin/java.exe --add-exports 'java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED' --module-path "./jdk/jfx/lib" --add-modules javafx.controls,javafx.fxml,javafx.graphics,javafx.media,javafx.base,java.net.http -cp "OpenBatoru.jar;offline/build/offline-agent.jar;offline/build/test-classes" OfflineAiTest

./jdk/bin/java.exe --add-exports 'java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED' --module-path "./jdk/jfx/lib" --add-modules javafx.controls,javafx.fxml,javafx.graphics,javafx.media,javafx.base,java.net.http -cp "OpenBatoru.jar;offline/build/offline-agent.jar;offline/build/test-classes" OfflineProtocolTest
```

---

## Disclaimer & Credits
- This project is an **unofficial fan-made add-on** intended strictly for **local, offline single-player practice (`127.0.0.1`)**. It does not modify `OpenBatoru.jar` and is not intended to connect to, interact with, or interfere with the official Open!batoru online servers.
- **Open!batoru** is developed and maintained at **[https://open.batoru.moe/](https://open.batoru.moe/)**. All rights to Open!batoru belong to its creators.
- **WIXOSS** is a trademark and copyright of TOMY / LRIG / Project WDA.

## License
The add-on source code in this repository is licensed under the [MIT License](LICENSE).
