# Open!batoru Offline Mode (2-Side Solo, Tactical AI & Hybrid LLM)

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
- **Tactical Heuristic AI (`EASY` / `NORMAL` / `HARD`):**
  - Exact 3-lane Limit knapsack optimizer for SIGNI placement (matches `Assassin`, `Lancer`, `Double Crush`, and power matchups).
  - Resource-first Main Phase sequencing, pre-Grow card & color retention, early Main-Phase ARTS patience, and smart attack ordering.
  - Defense Step threat evaluation with anti-double-targeting and per-turn ARTS budgeting.
  - Context-aware Acce / Craft selection (e.g., choosing optimally between power buffs, Ener Charge triggers, and on-attack removal based on the lane state).
- **Optional Hybrid LLM Brain (`Ollama` / `Gemini` / `OpenAI`):**
  - Built-in zero-dependency OpenAI-compatible `/chat/completions` client (default preset: local **Ollama** at `http://localhost:11434/v1/chat/completions`, e.g. `qwen2.5:7b`).
  - Runs strategic decisions asynchronously without freezing the JavaFX UI and automatically falls back to the offline heuristic on timeout or error.
- **Full Format & Rules Support:** Works with **Diva**, **Key**, and **All-Star** formats — including Assist LRIGs, `Unlimited Grow!`, Craft/Acce, Life Burst, Guard, Defensive Cut-In, and Deck-Out Refresh.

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
   - Choose **Mode** (`VS AI`, `AI vs AI`, or `2-Side Solo`), **Format**, and **Decks** for both sides.
   - Choose **AI Difficulty** (`EASY`, `NORMAL`, `HARD`) and **AI Brain** (`HEURISTIC (Offline)` or `LLM Hybrid`).
   - Click **Start Match**.
5. *(Optional — Online mode)* Your original `LAUNCH.bat` and `OpenBatoru.jar` remain completely untouched.

> **Security Note:** If you enter an API key in the launcher's LLM Hybrid settings, it is saved locally in `offline/launcher.properties` (ignored by `.gitignore`). Do not share your `offline/launcher.properties` file.

---

## Build & Automated Tests

Build `offline/build/offline-agent.jar` manually from the Open!batoru root directory (close any running Open!batoru windows first):

```bat
offline\build.bat
```

Run both automated test suites in PowerShell (`OfflineAiTest` — 93 assertions, `OfflineProtocolTest` — 170 assertions):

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
