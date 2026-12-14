# Open!batoru โหมดออฟไลน์ — โครงสร้างสถาปัตยกรรมและหน้าที่ของแต่ละไฟล์

🌐 **ภาษา / Language:** [English](ARCHITECTURE.md) | **ภาษาไทย**

เอกสารนี้อธิบายสถาปัตยกรรมและหน้าที่ของ **ทุกไฟล์ในโปรเจกต์ Open!batoru โหมดออฟไลน์** โดยตัวส่วนเสริมทำงานแยกจาก `OpenBatoru.jar` และ `LAUNCH.bat` ของตัวเกมหลักทั้งหมด

---

## ภาพรวมสถาปัตยกรรม (High-Level Architecture)

```mermaid
flowchart LR
    BAT["LAUNCH_OFFLINE_2P.bat"] -->|"คอมไพล์อัตโนมัติ & เปิดโปรแกรม"| L["OfflineLauncherApp (JavaFX)"]
    L -->|"รันเซิร์ฟเวอร์"| SRV["OfflineServerMain"]
    L -->|"เปิด Host / Guest"| C1["OpenBatoru.jar + -javaagent"]

    subgraph Server["เซิร์ฟเวอร์จำลองในเครื่อง (127.0.0.1)"]
        SRV --> GW["GatewayServer (TCP 42006)"]
        SRV --> GS["GameSession (UDP 42007+ / META 42099)"]
        GS --> AGS["AuthoritativeGameState"]
        AGS --> DFL["DeckFileLoader"]
    end

    subgraph Agent["Bytecode Agent & Hooks (ไม่แก้ OpenBatoru.jar)"]
        C1 --> OA["OfflineAgent"]
        OA --> CP["ClassPatcher (ASM)"]
        CP -->|"ฉีด Hook"| OH["OfflineHooks"]
    end

    OH <-->|"UDP + META packets"| GS
    OH -->|"เปิดเมื่อ -Doffline.ai=true"| AIC["AiController"]

    subgraph AI["สมอง AI (Heuristic & Optional Hybrid LLM)"]
        AIC --> OVR["AiOverlayResolver"]
        AIC --> PHS["AiPhaseStrategy"]
        PHS --> MPP["AiMainPhasePlanner"]
        OVR -->|"ขอตัดสินใจ"| DP["AiDecisionProvider"]
        PHS -->|"ขอตัดสินใจ"| DP
        DP --> HDP["HeuristicDecisionProvider"]
        DP --> LDP["LlmDecisionProvider"]
        HDP --> BE["AiBoardEvaluator + AiCombatAndAcceEvaluator"]
        LDP --> LPP["LlmPromptAndProtocol"]
        LDP --> DA["AiDeckAnalyzer -> AiDeckPlaybook"]
    end
```

---

## คำอธิบายหน้าที่ของทุกไฟล์ (File-by-File Reference)

### 1. สคริปต์หลัก, คอนฟิก และเอกสาร

| ไฟล์ | หน้าที่ |
| :--- | :--- |
| [LAUNCH_OFFLINE_2P.bat](LAUNCH_OFFLINE_2P.bat) | จุดเริ่มต้นหลักบน Windows — ตรวจสอบและคอมไพล์ `offline/build/offline-agent.jar` ให้อัตโนมัติหากยังไม่มีหรือโค้ดใหม่กว่า จากนั้นเปิด `OfflineLauncherApp` ด้วย JDK 21 & JavaFX 23 ที่ติดมากับ Open!batoru |
| [offline/build.bat](offline/build.bat) | คอมไพล์โค้ดทั้งหมดใน `offline/src/` เทียบกับ `OpenBatoru.jar` และแพ็กเป็น `offline/build/offline-agent.jar` พร้อม `Premain-Class: offline.agent.OfflineAgent` |
| [README.md](README.md) | คู่มือผู้ใช้ภาษาอังกฤษ (ฟีเจอร์, วิธีติดตั้ง, การตั้งค่า Ollama, ข้อจำกัดรุ่น Beta, คำสั่ง build/test) |
| [README.th.md](README.th.md) | คู่มือผู้ใช้ภาษาไทยคู่ขนานกับ `README.md` |
| [ARCHITECTURE.md](ARCHITECTURE.md) | เอกสารโครงสร้างสถาปัตยกรรมและคำอธิบายรายไฟล์ (ภาษาอังกฤษ) |
| [ARCHITECTURE.th.md](ARCHITECTURE.th.md) | ไฟล์นี้ — เอกสารโครงสร้างสถาปัตยกรรมและคำอธิบายรายไฟล์ (ภาษาไทย) |
| [.gitignore](.gitignore) | กฎแบบ whitelist สำหรับ Git เพื่อป้องกันไม่ให้ไฟล์ตัวเกมหลัก Open!batoru, ไฟล์ build, logs, cache และ `launcher.cfg` หลุดขึ้น Git |
| [LICENSE](LICENSE) | สัญญาอนุญาต MIT สำหรับซอร์สโค้ดส่วนเสริม |

---

### 2. `offline/src/offline/common/` — คอนฟิกกลางและตัวช่วยโปรโตคอล

| ไฟล์ | หน้าที่ |
| :--- | :--- |
| [OfflineConfig.java](offline/src/offline/common/OfflineConfig.java) | อ่านค่า JVM `-Doffline.*` (บทบาท HOST/GUEST, port offset, เปิด/ปิด AI, ความยาก, สมอง AI, path เด็ค, ค่า LLM endpoint/model/API key/timeout, ซ่อนหน้าต่าง) |
| [PacketUtil.java](offline/src/offline/common/PacketUtil.java) | เข้ารหัส/ถอดรหัสแพ็กเก็ต UDP ของ Open!batoru (`TOKEN$MD5_HEX_UPPER#arg0\|arg1\|...`) และคำนวณ MD5 checksum ให้ตรงกับ `PacketParser`/`UtilHash` ของเกมหลัก |
| [JsonUtil.java](offline/src/offline/common/JsonUtil.java) | ตัวช่วย escape สตริง JSON (`JsonUtil.escape`) แบบ zero-dependency ใช้ร่วมกันระหว่างตัวสร้าง Prompt LLM, Playbook cache และ Board snapshot |

---

### 3. `offline/src/offline/agent/` — Java Instrumentation และ Bytecode Hooks

| ไฟล์ | หน้าที่ |
| :--- | :--- |
| [OfflineAgent.java](offline/src/offline/agent/OfflineAgent.java) | จุดเริ่มต้น `-javaagent` (`premain`) สำหรับลงทะเบียน `ClassPatcher` เข้ากับ JVM `Instrumentation` |
| [ClassPatcher.java](offline/src/offline/agent/ClassPatcher.java) | ตัวแปลง bytecode ด้วย ASM ที่แพตช์คลาสของ Open!batoru 11 คลาสในหน่วยความจำ (เปลี่ยนปลายทาง socket ไป `127.0.0.1`, ส่งต่อ metadata ของ action/zone/hint, แก้บัค timer/cut-in/UI focus และเรียก `OfflineHooks`) |
| [OfflineHooks.java](offline/src/offline/agent/OfflineHooks.java) | ตัวเชื่อมรันไทม์ที่ถูกเรียกจาก bytecode ที่แพตช์แล้ว: ต่อเข้าเซิร์ฟเวอร์จำลองอัตโนมัติ, ส่งแพ็กเก็ตเสริม `META` (`ACTION_META`, `DINFO_META`, `CARD_HINT`, `CARD_HINT_LIST`, `DECK_SHUFFLE`, `MANUAL_DONE`) ไปยัง `GameSession`, คุมขนาดโซนเด็คให้ปลอดภัย และสตาร์ท `AiController` |

---

### 4. `offline/src/offline/server/` — เซิร์ฟเวอร์จำลองในเครื่อง (Authoritative Server)

| ไฟล์ | หน้าที่ |
| :--- | :--- |
| [OfflineServerMain.java](offline/src/offline/server/OfflineServerMain.java) | ตัวรันเซิร์ฟเวอร์หลัก; โหลดเด็ค Host/Guest, สร้าง `AuthoritativeGameState` และเปิด `GatewayServer` + `GameSession` |
| [GatewayServer.java](offline/src/offline/server/GatewayServer.java) | TCP gateway ขนาดเล็กบนพอร์ต `42006 + portOffset` ตอบกลับ handshake เวอร์ชัน/auth ของตัวเกมด้วย session key ของ Host/Guest |
| [GameSession.java](offline/src/offline/server/GameSession.java) | เซิร์ฟเวอร์ UDP หลัก (`42007 + portOffset`) + ตัวรับ `META` (`42099 + portOffset`) คุมจังหวะทั้งสองฝั่ง, ตัดสินผลโซนลับ (hidden zones), แคชคำตอบกันแพ็กเก็ตซ้ำ, retry `RRX` และกัน race condition ของ Cut-In/`META\|MOVE` |
| [GameSessionModels.java](offline/src/offline/server/GameSessionModels.java) | คลาสโครงสร้างข้อมูลโปรโตคอล (`PushEntry`, `ActionMeta`, `DinfoMeta`, `CardHintMeta`, `ChoiceSubmission`, `WaitingRq`, `ResolvedSharedResult`) และตัวช่วยจัดหมวดหมู่แพ็กเก็ตของ `GameSession` |
| [AuthoritativeGameState.java](offline/src/offline/server/AuthoritativeGameState.java) | เก็บสถานะการ์ดทุกโซนของทั้งสองฝั่งบนเซิร์ฟเวอร์ (`mainDeck`, `lrigDeck`, `hand`, `lifeCloth`, `trash`, `ener`, `looked`, `revealed`, `signi`) จัดการ Mulligan, Grow, Deck Refresh และติดตาม `revealedToOpponentInZone` |
| [DeckFileLoader.java](offline/src/offline/server/DeckFileLoader.java) | อ่านไฟล์ `.deck` (XML) แยก Main Deck, LRIG Deck, Center Lv0, เป้า Grow Lv1 และ Assist LRIG รวมถึงสแกนโฟลเดอร์ย่อยใน `decks/` |

---

### 5. `offline/src/offline/launcher/` — หน้าต่าง Launcher (JavaFX)

| ไฟล์ | หน้าที่ |
| :--- | :--- |
| [OfflineLauncherApp.java](offline/src/offline/launcher/OfflineLauncherApp.java) | หน้าต่างเลือกโหมด (`VS AI`, `AI vs AI`, `2-Side Solo`), Format, เด็ค, ระดับความยาก AI และสมอง AI (`HEURISTIC` / `LLM Hybrid`), มีปุ่ม `Detect / Test` & `Analyze AI Deck`, บันทึกค่าไว้ใน `offline/launcher.cfg` และปิดโปรเซสลูกทั้งหมดเมื่อปิดโปรแกรม |

---

### 6. `offline/src/offline/ai/` — สมอง AI (Tactical Heuristic & Hybrid LLM)

| ไฟล์ | หน้าที่ |
| :--- | :--- |
| [AiController.java](offline/src/offline/ai/AiController.java) | ลูป `AnimationTimer` (~120ms) พร้อมเกตนิ่ง 2 จังหวะ (`isIdleCoordinatorClear` + `isRuleProcessingClear` + `!guardStep` + `ActionQueue` นิ่ง) ส่งหน้าต่างที่เปิดอยู่ให้ `AiOverlayResolver` และส่งเฟสว่างให้ `AiPhaseStrategy` |
| [AiDecisionProvider.java](offline/src/offline/ai/AiDecisionProvider.java) | อินเทอร์เฟซกลางและ DTO ตัวเลือก/บริบททั้งหมด (`PromptKind`, `FreeActionKind`, `AiFreeAction`, `AiCardOption`, `AiZoneOption`, `AiCatalogOption`, `AiPromptContext`) |
| [HeuristicDecisionProvider.java](offline/src/offline/ai/HeuristicDecisionProvider.java) | สมองออฟไลน์ `0ms` ที่รวมคะแนนจาก `AiBoardEvaluator`, `AiTurnLookahead` และคำแนะนำใน `AiDeckPlaybook` |
| [LlmDecisionProvider.java](offline/src/offline/ai/LlmDecisionProvider.java) | สมองเสริม Hybrid LLM แบบ Async (เธรดเบื้องหลัง 1 ตัว + `CompletableFuture`, pre-warm Ollama, failure cooldown และสลับกลับ Heuristic อัตโนมัติเมื่อช้า/ผิดพลาด) |
| [LlmPromptAndProtocol.java](offline/src/offline/ai/LlmPromptAndProtocol.java) | ตัวสร้าง Prompt แบบ stateless, ตัวสร้าง JSON request ของ OpenAI/Ollama (`think:false`, `reasoning_effort:none`) และตัว parse JSON response ที่เข้มงวดสำหรับ `LlmDecisionProvider` |
| [AiDeckAnalyzer.java](offline/src/offline/ai/AiDeckAnalyzer.java) | ตัววิเคราะห์เด็คแบบ Zero-shot: สแกนสคริปต์การ์ดใน `.deck` (`DeckMechanic`, `ArtsTimingRole`, `mulliganKeep`, `enerPriority`, `keyCards`) และสังเคราะห์ด้วย LLM 1 ครั้ง แล้วแคชตาม SHA-256 ลง `offline/cache/playbooks/` |
| [AiDeckPlaybook.java](offline/src/offline/ai/AiDeckPlaybook.java) | โครงสร้างข้อมูล Playbook ประจำเด็ค พร้อมการแปลง JSON ไป-กลับ, กรองชื่อการ์ดที่ LLM มั่วออก และสรุปเป็นบล็อกสั้นใส่ Prompt |
| [AiAbilityClassifier.java](offline/src/offline/ai/AiAbilityClassifier.java) | แปลโค้ดความสามารถของ Open!batoru (`@A`, `@E`, `~#` Life Burst, `&E` Recollect, ค่าร่าย `%G/%R/%B/%W/%K`) เป็นแฟล็ก `AbilityProfile` และล้างข้อความการ์ดให้อ่านง่ายใน Prompt |
| [AiBoardEvaluator.java](offline/src/offline/ai/AiBoardEvaluator.java) | ฟังก์ชันให้คะแนนหลัก: ความคุ้มค่าในการเก็บการ์ด, Mulligan, Ener Charge, Discard, การลง SIGNI, Target Hint, Hand Cycle, Trash-Under และ Zone Choice |
| [AiCombatAndAcceEvaluator.java](offline/src/offline/ai/AiCombatAndAcceEvaluator.java) | คำนวณความเสี่ยง/ความเสียหาย Life Cloth (`shouldGuard`, `estimateIncomingSigniDamage`, `calculateEnerReserve`, `shouldUseDefensiveCutIn`), ให้คะแนน Acce/Catalog และตรวจความคุ้มค่าของสกิลเทียบกับบอร์ด (`isAbilityUsefulForBoard`, `scoreModeChoice`, `scoreReorderEntry`) |
| [AiMainPhasePlanner.java](offline/src/offline/ai/AiMainPhasePlanner.java) | ตัวจัดวาง SIGNI 3 เลนแบบ Exact Limit Knapsack, จัดลำดับ Main Phase (Emblem/ทรัพยากรก่อนลงบอร์ด), คำนวณมูลค่า ARTS ป้องกัน/บุก และจัดลำดับการโจมตี |
| [AiTurnLookahead.java](offline/src/offline/ai/AiTurnLookahead.java) | ระบบมองล่วงหน้า 2 เทิร์น (`ALL_IN_LETHAL`, `TEMPO_PRESSURE`, `GROW_RAMP`, `CONSERVE_DEFENSE`) และความจำแผน `TurnPlan` ข้ามคลิกเพื่อให้ AI เล่นต่อเนื่องเป็นแผนเดียว |
| [AiPhaseStrategy.java](offline/src/offline/ai/AiPhaseStrategy.java) | ไล่หา action ที่กดได้ใน Main, Attack-Pre, Attack-SIGNI, Attack-LRIG และ Defense Cut-In, กันลูปกดซ้ำไม่รู้จบ และสั่งคลิกใช้งาน action ที่เลือก |
| [AiOverlayResolver.java](offline/src/offline/ai/AiOverlayResolver.java) | ตัวจัดการและตอบหน้าต่าง `OverlayWindow` และ `Picker` ทุกชนิด (Mulligan, Ener Cost, Grow, Card List, Mode Choice, Catalog Craft, Reorder, Life Burst, Yes/No, Warn Confirmation, Zone/Card Pickers) |
| [AiOverlayUiHelper.java](offline/src/offline/ai/AiOverlayUiHelper.java) | ตัวช่วยอ่าน JavaFX UI แบบ stateless, คัดกรองการ์ดที่เลือกได้, ค้นหาชุดการ์ดย่อยแบบ Backtracking (`findValidCardSubset`), เดา `PromptKind`/`TargetHint` และตัวช่วย reflection/คลิกปุ่มสำหรับ `AiOverlayResolver` |
| [AiStateSerializer.java](offline/src/offline/ai/AiStateSerializer.java) | แคปสถานะกระดาน JavaFX `GameField` เป็น `AiBoardSnapshot` ที่เปลี่ยนแปลงไม่ได้, จำเป้าป้องกันที่ยิงไปแล้วต่อเทิร์น (`neutralizedOppCardIds`) และเป้า Acce ที่รอติด รวมถึงแปลงเป็น JSON สั้นๆ ให้ LLM |
| [AiDifficulty.java](offline/src/offline/ai/AiDifficulty.java) | ค่า Preset ความยาก (`EASY`, `NORMAL`, `HARD`) คุมการเปิด/ปิด Lookahead, Ener reserve, Cut-In และการเช็กเป้า |

---

### 7. `offline/tests/` และโฟลเดอร์รันไทม์

| พาธ | หน้าที่ |
| :--- | :--- |
| [OfflineAiTest.java](offline/tests/OfflineAiTest.java) | ชุดทดสอบยูนิตฝั่ง AI (**223 assertions**) ตรวจคะแนนบอร์ด, Limit Knapsack, 2-Turn Lookahead, ตัวแยกสกิล (`~#`), Playbook cache, ตัว parse LLM และ `JsonUtil` |
| [OfflineProtocolTest.java](offline/tests/OfflineProtocolTest.java) | ชุดทดสอบโปรโตคอลและเซิร์ฟเวอร์ (**225 assertions**) ตรวจ MD5 แพ็กเก็ต, การโหลดเด็ค, `AuthoritativeGameState`, `ClassPatcher` และการจำลองเกม UDP จริง (รวม regression tests `11p`–`11w`) |
| `offline/build/` *(ถูก ignore)* | คลาสที่คอมไพล์แล้วและไฟล์ `offline-agent.jar` |
| `offline/logs/` *(ถูก ignore)* | ไฟล์ Log ตอนรันเกม (`stdout_host.log`, `stdout_guest.log`, `stdout_server.log`) |
| `offline/cache/playbooks/` *(ถูก ignore)* | ไฟล์แคช `AiDeckPlaybook` JSON แยกตาม SHA-256 ของเด็ค |
| `offline/launcher.cfg` *(ถูก ignore)* | ค่าตั้งค่า Launcher ในเครื่อง (เด็คที่เลือก, ความยาก, LLM endpoint/model/API key) |
