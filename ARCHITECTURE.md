# Open!batoru Offline Mode — Project Architecture & File Map

🌐 **Language / ภาษา:** **English** | [ภาษาไทย](ARCHITECTURE.th.md)

This document explains how every file in the **Open!batoru Offline Mode** repository works together, without modifying `OpenBatoru.jar` or `LAUNCH.bat`.

---

## High-Level Architecture

```mermaid
flowchart LR
    BAT["LAUNCH_OFFLINE_2P.bat"] -->|"compiles if needed & launches"| L["OfflineLauncherApp (JavaFX)"]
    L -->|"spawns"| SRV["OfflineServerMain"]
    L -->|"spawns Host / Guest"| C1["OpenBatoru.jar + -javaagent"]

    subgraph Server["Local Authoritative Server (127.0.0.1)"]
        SRV --> GW["GatewayServer (TCP 42006)"]
        SRV --> GS["GameSession (UDP 42007+ / META 42099)"]
        GS --> AGS["AuthoritativeGameState"]
        AGS --> DFL["DeckFileLoader"]
    end

    subgraph Agent["Bytecode Agent & Hooks (No OpenBatoru.jar edits)"]
        C1 --> OA["OfflineAgent"]
        OA --> CP["ClassPatcher (ASM)"]
        CP -->|"injects hooks"| OH["OfflineHooks"]
    end

    OH <-->|"UDP + META packets"| GS
    OH -->|"starts when -Doffline.ai=true"| AIC["AiController"]

    subgraph AI["AI Brain (Heuristic & Optional Hybrid LLM)"]
        AIC --> OVR["AiOverlayResolver"]
        AIC --> PHS["AiPhaseStrategy"]
        PHS --> MPP["AiMainPhasePlanner"]
        OVR -->|"delegates"| DP["AiDecisionProvider"]
        PHS -->|"delegates"| DP
        DP --> HDP["HeuristicDecisionProvider"]
        DP --> LDP["LlmDecisionProvider"]
        HDP --> BE["AiBoardEvaluator + AiCombatAndAcceEvaluator"]
        LDP --> LPP["LlmPromptAndProtocol"]
        LDP --> DA["AiDeckAnalyzer -> AiDeckPlaybook"]
    end
```

---

## File-by-File Reference

### 1. Root Scripts, Configuration & Documentation

| File | Purpose |
| :--- | :--- |
| [LAUNCH_OFFLINE_2P.bat](LAUNCH_OFFLINE_2P.bat) | Main Windows entry point. Auto-compiles `offline/build/offline-agent.jar` via `offline/build.bat` if missing or stale, then launches `OfflineLauncherApp` using Open!batoru's bundled JDK 21 & JavaFX 23. |
| [offline/build.bat](offline/build.bat) | Compiles all Java sources in `offline/src/` against `OpenBatoru.jar` and packages `offline/build/offline-agent.jar` with `Premain-Class: offline.agent.OfflineAgent`. |
| [README.md](README.md) | English user guide: features, setup instructions, Ollama setup, known beta limitations, build/test commands, and disclaimer. |
| [README.th.md](README.th.md) | Thai user guide ([ภาษาไทย](README.th.md)) mirroring `README.md`. |
| [ARCHITECTURE.md](ARCHITECTURE.md) | This file — English architecture overview and file-by-file reference. |
| [ARCHITECTURE.th.md](ARCHITECTURE.th.md) | Thai architecture overview and file-by-file reference ([ภาษาไทย](ARCHITECTURE.th.md)). |
| [.gitignore](.gitignore) | Whitelist-style ignore rules so upstream Open!batoru binaries/assets, build outputs, logs, caches, and `launcher.cfg` are never committed. |
| [LICENSE](LICENSE) | MIT License for the offline add-on source code. |

---

### 2. `offline/src/offline/common/` — Shared Config & Wire Helpers

| File | Purpose |
| :--- | :--- |
| [OfflineConfig.java](offline/src/offline/common/OfflineConfig.java) | Reads JVM `-Doffline.*` properties (role, port offset, AI mode/difficulty/brain, deck path, LLM endpoint/model/API key/timeout, hidden window flag). |
| [PacketUtil.java](offline/src/offline/common/PacketUtil.java) | Encodes/decodes Open!batoru UDP packets (`TOKEN$MD5_HEX_UPPER#arg0\|arg1\|...`) and computes MD5 checksums matching upstream `PacketParser`/`UtilHash`. |
| [JsonUtil.java](offline/src/offline/common/JsonUtil.java) | Shared zero-dependency JSON string escaper (`JsonUtil.escape`) used by LLM prompt builders, deck playbooks, and board snapshots. |

---

### 3. `offline/src/offline/agent/` — Java Instrumentation & Bytecode Hooks

| File | Purpose |
| :--- | :--- |
| [OfflineAgent.java](offline/src/offline/agent/OfflineAgent.java) | `-javaagent` `premain` entry point; registers `ClassPatcher` on the JVM `Instrumentation` instance. |
| [ClassPatcher.java](offline/src/offline/agent/ClassPatcher.java) | ASM bytecode transformer that patches 11 Open!batoru classes in memory (routing sockets to `127.0.0.1`, forwarding action/zone/hint metadata, fixing offline timer/cut-in/UI focus, and triggering `OfflineHooks`). |
| [OfflineHooks.java](offline/src/offline/agent/OfflineHooks.java) | Runtime bridge called by patched bytecode: auto-connects the client at startup, sends `META` sideband packets (`ACTION_META`, `DINFO_META`, `CARD_HINT`, `CARD_HINT_LIST`, `DECK_SHUFFLE`, `MANUAL_DONE`) to `GameSession`, clamps deck counts safely, and starts `AiController`. |

---

### 4. `offline/src/offline/server/` — Local Authoritative Server

| File | Purpose |
| :--- | :--- |
| [OfflineServerMain.java](offline/src/offline/server/OfflineServerMain.java) | Standalone server process entry point; loads Host/Guest decks, initializes `AuthoritativeGameState`, and starts `GatewayServer` + `GameSession`. |
| [GatewayServer.java](offline/src/offline/server/GatewayServer.java) | Minimal TCP gateway on port `42006 + portOffset` answering client version/auth handshakes with local Host/Guest session keys. |
| [GameSession.java](offline/src/offline/server/GameSession.java) | Authoritative UDP game server (`42007 + portOffset`) + `META` listener (`42099 + portOffset`). Synchronizes both clients, resolves hidden-zone actions, caches idempotent replies, retries `RRX` pushes, and guards against localhost Cut-In/`META\|MOVE` races. |
| [GameSessionModels.java](offline/src/offline/server/GameSessionModels.java) | Protocol record structures (`PushEntry`, `ActionMeta`, `DinfoMeta`, `CardHintMeta`, `ChoiceSubmission`, `WaitingRq`, `ResolvedSharedResult`) and stateless packet/action classification helpers for `GameSession`. |
| [AuthoritativeGameState.java](offline/src/offline/server/AuthoritativeGameState.java) | Server-side authoritative zone & card state for both players (`mainDeck`, `lrigDeck`, `hand`, `lifeCloth`, `trash`, `ener`, `looked`, `revealed`, `signi`), handling Mulligan, Grow, Deck Refresh, and hidden-zone token expansion (`revealedToOpponentInZone`). |
| [DeckFileLoader.java](offline/src/offline/server/DeckFileLoader.java) | Parses `.deck` XML files (resolving Main Deck, LRIG Deck, Level-0 Center, Level-1 Grow target, and Assist LRIGs) and recursively scans `decks/`. |

---

### 5. `offline/src/offline/launcher/` — JavaFX Launcher UI

| File | Purpose |
| :--- | :--- |
| [OfflineLauncherApp.java](offline/src/offline/launcher/OfflineLauncherApp.java) | JavaFX Deck Selector & Match Launcher UI. Lets players pick Mode (`VS AI`, `AI vs AI`, `2-Side Solo`), Format, Decks, AI Difficulty, and AI Brain (`HEURISTIC` / `LLM Hybrid`), runs `Detect / Test` & `Analyze AI Deck`, persists settings in `offline/launcher.cfg`, spawns server + client processes, and cleans them up on exit. |

---

### 6. `offline/src/offline/ai/` — Tactical Heuristic & Hybrid LLM AI

| File | Purpose |
| :--- | :--- |
| [AiController.java](offline/src/offline/ai/AiController.java) | JavaFX `AnimationTimer` loop (~120ms cadence) with a strict 2-tick idle gate (`isIdleCoordinatorClear` + `isRuleProcessingClear` + `!guardStep` + `ActionQueue` settled). Routes active overlays to `AiOverlayResolver` and idle phases to `AiPhaseStrategy`. |
| [AiDecisionProvider.java](offline/src/offline/ai/AiDecisionProvider.java) | Strategy interface and immutable option/context DTOs (`PromptKind`, `FreeActionKind`, `AiFreeAction`, `AiCardOption`, `AiZoneOption`, `AiCatalogOption`, `AiPromptContext`). |
| [HeuristicDecisionProvider.java](offline/src/offline/ai/HeuristicDecisionProvider.java) | Zero-latency (`0ms`) offline decision provider combining `AiBoardEvaluator`, `AiTurnLookahead`, and `AiDeckPlaybook` hints. |
| [LlmDecisionProvider.java](offline/src/offline/ai/LlmDecisionProvider.java) | Non-blocking async Hybrid LLM provider (single background worker thread, `CompletableFuture` polling, Ollama pre-warming, failure cooldown, and automatic fallback to `HeuristicDecisionProvider`). |
| [LlmPromptAndProtocol.java](offline/src/offline/ai/LlmPromptAndProtocol.java) | Stateless prompt builders, OpenAI/Ollama JSON schema request builders (`think:false`, `reasoning_effort:none`), and strict JSON response parsers for `LlmDecisionProvider`. |
| [AiDeckAnalyzer.java](offline/src/offline/ai/AiDeckAnalyzer.java) | Zero-shot deck analyzer: inspects `.deck` card scripts statically (`DeckMechanic` tags, `ArtsTimingRole`, `mulliganKeep`, `enerPriority`, `keyCards`) and optionally refines via 1-shot LLM synthesis, caching by SHA-256 in `offline/cache/playbooks/`. |
| [AiDeckPlaybook.java](offline/src/offline/ai/AiDeckPlaybook.java) | Immutable per-deck strategy playbook model with JSON serialization/deserialization, LLM output sanitization, and compact prompt formatting. |
| [AiAbilityClassifier.java](offline/src/offline/ai/AiAbilityClassifier.java) | Parses Open!batoru's raw ability markup (`@A`, `@E`, `~#` Life Burst, `&E` Recollect, `%G/%R/%B/%W/%K` costs) into structured `AbilityProfile` flags and cleans card text for LLM prompts. |
| [AiBoardEvaluator.java](offline/src/offline/ai/AiBoardEvaluator.java) | Core heuristic scoring for card retention, Mulligan, Ener Charge, Discard, SIGNI lane play, Target hints, Hand Cycling, Trash-Under, and Zone choices. |
| [AiCombatAndAcceEvaluator.java](offline/src/offline/ai/AiCombatAndAcceEvaluator.java) | Combat threat & Life Cloth lethal math (`shouldGuard`, `estimateIncomingSigniDamage`, `calculateEnerReserve`, `shouldUseDefensiveCutIn`), Acce/Catalog scoring, and board-context ability usefulness (`isAbilityUsefulForBoard`, `scoreModeChoice`, `scoreReorderEntry`). |
| [AiMainPhasePlanner.java](offline/src/offline/ai/AiMainPhasePlanner.java) | Exact 3-lane Limit Knapsack SIGNI placement optimizer, Main Phase action sequencing, Defense/Attack-Pre ARTS value scoring, and Combat attack-order prioritization. |
| [AiTurnLookahead.java](offline/src/offline/ai/AiTurnLookahead.java) | 2-Turn Strategic Lookahead (`ALL_IN_LETHAL`, `TEMPO_PRESSURE`, `GROW_RAMP`, `CONSERVE_DEFENSE`) and cross-action `TurnPlan` memory so the AI sticks to a coherent plan across clicks. |
| [AiPhaseStrategy.java](offline/src/offline/ai/AiPhaseStrategy.java) | Enumerates legal free actions in Main, Attack-Pre, Attack-SIGNI, Attack-LRIG, and Defense Cut-In phases, prevents infinite retry loops, and executes the chosen action. |
| [AiOverlayResolver.java](offline/src/offline/ai/AiOverlayResolver.java) | Dispatches and resolves all Open!batoru JavaFX `OverlayWindow`s and standalone `Picker`s (Mulligan, Ener Cost, Grow, Card List, Mode Choice, Catalog Craft, Reorder, Life Burst, Yes/No, Warn Confirmation, Zone/Card Pickers). |
| [AiOverlayUiHelper.java](offline/src/offline/ai/AiOverlayUiHelper.java) | Stateless UI inspection, candidate validation, multi-card subset backtracking (`findValidCardSubset`), prompt/target hint inference, and JavaFX/reflection helpers for `AiOverlayResolver`. |
| [AiStateSerializer.java](offline/src/offline/ai/AiStateSerializer.java) | Captures live JavaFX `GameField` state into immutable `AiBoardSnapshot`s, tracks per-turn defense targets (`neutralizedOppCardIds`) and pending Acce attach targets, and serializes compact JSON for LLM prompts. |
| [AiDifficulty.java](offline/src/offline/ai/AiDifficulty.java) | Difficulty presets (`EASY`, `NORMAL`, `HARD`) controlling lookahead, Ener reserves, cut-in defense, and target awareness. |

---

### 7. `offline/tests/` & Runtime Directories

| Path | Purpose |
| :--- | :--- |
| [OfflineAiTest.java](offline/tests/OfflineAiTest.java) | Standalone unit test suite (**223 assertions**) covering board scoring, 3-lane knapsack, 2-turn lookahead, ability classification (`~#`), deck analyzer/playbook cache, LLM parsers, and `JsonUtil`. |
| [OfflineProtocolTest.java](offline/tests/OfflineProtocolTest.java) | Protocol & integration test suite (**225 assertions**) covering packet MD5, deck loading, authoritative state, ASM `ClassPatcher` verification, and live UDP `GameSession` simulations (including regressions `11p`–`11w`). |
| `offline/build/` *(ignored)* | Compiled classes and packaged `offline-agent.jar`. |
| `offline/logs/` *(ignored)* | Runtime logs from matches (`stdout_host.log`, `stdout_guest.log`, `stdout_server.log`). |
| `offline/cache/playbooks/` *(ignored)* | SHA-256 cached `AiDeckPlaybook` JSON files. |
| `offline/launcher.cfg` *(ignored)* | Local launcher settings (selected decks, difficulty, LLM endpoint/model/API key). |
