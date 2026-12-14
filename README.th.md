# Open!batoru โหมดออฟไลน์ (เล่น 2 ฝั่งคนเดียว, AI เชิงกลยุทธ์ และ Hybrid LLM แบบ Zero-Shot)

🌐 **ภาษา / Language:** [English](README.md) | **ภาษาไทย**

ส่วนเสริมแบบออฟไลน์ 100% (Unofficial Add-on) สำหรับ **[Open!batoru](https://open.batoru.moe/)** (`0.19.48-beta`) ที่เพิ่มเซิร์ฟเวอร์เกม UDP แบบจำลองในเครื่อง (`127.0.0.1`), หน้าต่างเลือกเด็ค (Launcher), โหมด **VS AI**, โหมด **AI vs AI** และโหมด **2-Side Solo** — **โดยไม่แก้ไขไฟล์ `OpenBatoru.jar` หรือ `LAUNCH.bat` ของตัวเกมหลักเลย**

> **ข้อกำหนดเบื้องต้น — ต้องดาวน์โหลด Open!batoru ก่อน:**  
> รีโพซิทอรีนี้มี **เฉพาะซอร์สโค้ดส่วนเสริมออฟไลน์และตัวเปิดเกม** (`offline/` และ `LAUNCH_OFFLINE_2P.bat`) เท่านั้น **ไม่ได้** แนบตัวเกมหลัก Open!batoru, สคริปต์การ์ด, รูปภาพ หรือไฟล์เด็คมาด้วย  
> กรุณาดาวน์โหลดตัวเกมหลักจากเว็บไซต์ทางการก่อนที่ **[https://open.batoru.moe/](https://open.batoru.moe/)**

---

## ฟีเจอร์หลัก
- **ไม่ยุ่งกับไฟล์เกมหลัก & ไม่ต้องลงไลบรารีเพิ่ม:** ไม่แก้ไข `OpenBatoru.jar` หรือ `LAUNCH.bat` สามารถคอมไพล์และรันได้ทันทีโดยใช้ OpenJDK 21, JavaFX 23, `java.net.http` และ ASM ที่ติดมากับ Open!batoru อยู่แล้ว
- **รองรับ 3 โหมดการเล่น:**
  - **VS AI (หน้าต่างเดียว):** เล่นสู้กับ AI ในเครื่อง โดยซ่อนหน้าต่างของบอทไว้นอกจอและปิดโปรเซสให้อัตโนมัติเมื่อปิดเกม
  - **AI vs AI (ดูบอทสู้กัน):** จับเด็ค/บอท 2 ฝั่งมาสู้กันเอง เหมาะสำหรับเทสเด็คและดูการจับคู่ (Matchup)
  - **2-Side Solo (2 หน้าต่าง):** ควบคุมทั้งสองฝั่งด้วยตัวเองผ่านหน้าต่างที่เปิดคู่กัน
- **Tactical Heuristic AI (`EASY` / `NORMAL` / `HARD` — ออฟไลน์ 100% ไม่ต้องใช้ LLM):**
  - คำนวณการจัดวาง SIGNI 3 เลนแบบ Exact Limit Knapsack (รองรับ `Assassin`, `Lancer`, `Double Crush`, `Rise` และการเทียบพลัง)
  - ระบบมองล่วงหน้า 2 เทิร์น (2-Turn Lookahead) และวางแผนเทิร์น (`ALL_IN_LETHAL`, `TEMPO_PRESSURE`, `GROW_RAMP`, `CONSERVE_DEFENSE`)
  - จัดลำดับ Main Phase โดยใช้การ์ดหาทรัพยากรก่อน, กด Emblem ARTS ถาวรเป็นใบแรกในเทิร์น 1, เก็บ Ener/สีไว้ก่อน Grow, เก็บ Defense ARTS ไว้ไม่กดทิ้งในเทิร์นบุกที่ไม่ปิดเกม, ไม่เสีย Guard ฟรีเมื่อมี LRIG กันให้ และจัดลำดับการโจมตีอย่างชาญฉลาด
  - ประเมินภัยคุกคามใน Defense Step พร้อมระบบกันยิงเป้าซ้ำ, จัดสรรโควตาการใช้ ARTS ต่อเทิร์น และเลือก Craft / Acce ตามสถานการณ์
- **ระบบสมองเสริม Zero-Shot Deck-Adaptive Hybrid LLM (`Ollama` / `Gemini` / `OpenAI` — เลือกใช้ได้):**
  - **วิเคราะห์คู่มือเด็คก่อนเริ่มเกม (`Analyze AI Deck`):** อ่านไฟล์ `.deck` ใดก็ได้โดยอัตโนมัติ (สแกนสคริปต์การ์ด + สังเคราะห์กลยุทธ์ด้วย LLM 1 ครั้ง) แล้วแคช Playbook เก็บไว้ถาวรตามค่า SHA-256 ของเด็คใน `offline/cache/playbooks/` (โหลดซ้ำใช้เวลา `0ms`) — เปลี่ยนเด็คใหม่แล้วเล่นได้ทันทีโดยไม่ต้องเขียนโค้ดดักรายใบ
  - **ทำงานแบบ Async ไม่ทำให้เกมค้าง:** ประเมินทั้งการตัดสินใจเชิงกลยุทธ์และหน้าต่าง Overlay (`Ener Charge`, `Search`, `Discard`, `Target`, `Mode Choice`, `Catalog Craft`, `Yes/No`) บนเธรดเบื้องหลังด้วย JSON Schema ที่เข้มงวด ทำให้หน้าจอ JavaFX ลื่นไหล และสลับกลับไปใช้ Heuristic ออฟไลน์ทันทีหากเกิด Timeout หรือ Error
  - **ค่าเริ่มต้นสำหรับรันในเครื่อง:** Ollama ที่ `http://localhost:11434/v1/chat/completions` ด้วยโมเดล `qwen3:4b` (รันลื่นบนการ์ดจอ VRAM 6 GB) **ต้องลง Ollama เฉพาะตอนใช้โหมด `LLM Hybrid` เท่านั้น** — โหมด `HEURISTIC (Offline)` ใช้งานได้ทันทีโดยไม่ต้องลงโปรแกรมเสริมใดๆ
- **ผ่านการทดสอบจริงกับกฎและฟอร์แมตอย่างเข้มข้น:**
  - ทดสอบเล่นจริงครบทั้ง **97 เด็ค DIVA (เด็คทัวร์นาเมนต์ & เด็คเริ่มต้น)** (49/49 แมตช์ + 10/10 แมตช์ Hybrid LLM `qwen3:4b` ไม่ค้าง ไม่แครช 0%) และผ่านการทดสอบอัตโนมัติ **446 รายการ**
  - รองรับ Solo/ARTS LRIG, Assist LRIG, `Unlimited Grow!`, Craft/Acce, Song Fragment (`#F`), Life Burst, Guard (รวมถึง Guard จาก Ener), Defensive Cut-In, Crush Override และการ Deck-Out Refresh หลายรอบ

---

## วิธีติดตั้งและใช้งาน

1. **ดาวน์โหลดและแตกไฟล์ Open!batoru** จากเว็บไซต์ทางการ: **[https://open.batoru.moe/](https://open.batoru.moe/)**
2. **ดาวน์โหลดหรือ Clone รีโพซิทอรีนี้** แล้วคัดลอกไฟล์ `LAUNCH_OFFLINE_2P.bat` และโฟลเดอร์ `offline/` ไปวางในโฟลเดอร์หลักของ Open!batoru (ให้อยู่ระดับเดียวกับ `OpenBatoru.jar`, `LAUNCH.bat`, `jdk/`, `cards/` และ `decks/`):
   ```text
   OpenBatoru/
   ├── OpenBatoru.jar        (จาก https://open.batoru.moe/)
   ├── LAUNCH.bat            (จาก https://open.batoru.moe/)
   ├── jdk/                  (จาก https://open.batoru.moe/)
   ├── cards/                (จาก https://open.batoru.moe/)
   ├── decks/                (จาก https://open.batoru.moe/)
   ├── LAUNCH_OFFLINE_2P.bat (จากรีโพซิทอรีนี้)
   └── offline/              (จากรีโพซิทอรีนี้)
   ```
3. **ดับเบิลคลิก `LAUNCH_OFFLINE_2P.bat`** ในการเปิดครั้งแรก โปรแกรมจะคอมไพล์ `offline/build/offline-agent.jar` ให้อัตโนมัติด้วย JDK ที่ติดมากับเกม
4. **ตั้งค่าแมตช์** ในหน้าต่าง Launcher:
   - เลือก **Mode** (`VS AI`, `AI vs AI` หรือ `2-Side Solo`), **Format** และ **เด็ค** (สแกนโฟลเดอร์ย่อยใน `decks/` ให้อัตโนมัติ)
   - เลือกระดับความยาก **AI Difficulty** (`EASY`, `NORMAL`, `HARD`) และสมอง **AI Brain** (`HEURISTIC (Offline)` หรือ `LLM Hybrid`)
   - กด **Start Match**
5. *(ตัวเลือกเสริม — ใช้งาน LLM Hybrid ในเครื่องผ่าน Ollama)*
   - ติดตั้ง **[Ollama](https://ollama.com/)** แล้วดึงโมเดลเริ่มต้น: `ollama pull qwen3:4b`
   - เลือก **LLM Hybrid** ใน Launcher กด **Detect / Test** และสามารถกด **Analyze AI Deck** ล่วงหน้าได้ (หากไม่กด ระบบจะวิเคราะห์ให้อัตโนมัติ 1 ครั้งก่อนเริ่มเกมและบันทึกแคชไว้ถาวร)
6. *(โหมดออนไลน์ปกติ)* ไฟล์ `LAUNCH.bat` และ `OpenBatoru.jar` เดิมของคุณจะไม่ถูกแตะต้อง สามารถเข้าเล่นออนไลน์ตามปกติได้ตลอดเวลา

> **หมายเหตุด้านความปลอดภัย:** หากคุณกรอก API Key ในตั้งค่า LLM Hybrid ค่าดังกล่าวจะถูกบันทึกไว้เฉพาะในเครื่องของคุณที่ไฟล์ `offline/launcher.cfg` (ถูกตั้งไม่ให้ส่งขึ้น Git ไว้ใน `.gitignore` แล้ว) ห้ามแชร์ไฟล์ `offline/launcher.cfg` ให้ผู้อื่น

---

## ข้อจำกัดที่ทราบ (รุ่น Beta)
- **ระบบปฏิบัติการ:** ตัวเปิดเกม (`LAUNCH_OFFLINE_2P.bat`) และสคริปต์คอมไพล์ (`offline\build.bat`) ปัจจุบันรองรับเฉพาะ **Windows**
- **การรองรับฟอร์แมต:** ผ่านการทดสอบอย่างหนักบนฟอร์แมต **DIVA** (97 เด็ค) ส่วนฟอร์แมต **Key** และ **All-Star** สามารถเล่นได้ แต่อาจยังมีหน้าต่าง Overlay หรือเมคานิคเก่าที่ยังไม่ได้ทดสอบครอบคลุมทั้งหมด
- **ไฟล์ Replay:** ยังไม่มีระบบบันทึกไฟล์ `.replay` อัตโนมัติจากแมตช์ออฟไลน์
- **การแจ้งบัค:** หากพบอาการเกมค้าง, Desync หรือ AI เล่นผิดปกติ สามารถส่งชื่อเด็คที่ใช้พร้อมไฟล์ Log ใน `offline/logs/` (`stdout_guest.log`, `stdout_host.log`, `stdout_server.log`) มาได้เลย
- **โครงสร้างโค้ด:** ดูแผนผังสถาปัตยกรรมและคำอธิบายหน้าที่ของทุกไฟล์ได้ที่ [ARCHITECTURE.th.md](ARCHITECTURE.th.md) ([English](ARCHITECTURE.md))

---

## การคอมไพล์และรันชุดทดสอบอัตโนมัติ

คอมไพล์ `offline/build/offline-agent.jar` ด้วยตนเองจากโฟลเดอร์หลักของ Open!batoru (ปิดหน้าต่าง Open!batoru ที่เปิดค้างอยู่ทั้งหมดก่อน):

```bat
offline\build.bat
```

รันชุดทดสอบอัตโนมัติทั้ง 2 ชุดใน PowerShell (`OfflineAiTest` — 223 รายการ, `OfflineProtocolTest` — 225 รายการ):

```powershell
./jdk/bin/javac.exe -encoding UTF-8 --add-exports 'java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED' --module-path "./jdk/jfx/lib" --add-modules javafx.controls,javafx.fxml,javafx.graphics,javafx.media,javafx.base,java.net.http -cp "OpenBatoru.jar;offline/build/offline-agent.jar" -d "offline/build/test-classes" "offline/tests/OfflineAiTest.java" "offline/tests/OfflineProtocolTest.java"

./jdk/bin/java.exe --add-exports 'java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED' --module-path "./jdk/jfx/lib" --add-modules javafx.controls,javafx.fxml,javafx.graphics,javafx.media,javafx.base,java.net.http -cp "OpenBatoru.jar;offline/build/offline-agent.jar;offline/build/test-classes" OfflineAiTest

./jdk/bin/java.exe --add-exports 'java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED' --module-path "./jdk/jfx/lib" --add-modules javafx.controls,javafx.fxml,javafx.graphics,javafx.media,javafx.base,java.net.http -cp "OpenBatoru.jar;offline/build/offline-agent.jar;offline/build/test-classes" OfflineProtocolTest
```

---

## ข้อจำกัดความรับผิดชอบและเครดิต
- โปรเจกต์นี้เป็น **ส่วนเสริมที่แฟนเกมพัฒนาขึ้นอย่างไม่เป็นทางการ (Unofficial Fan-Made Add-on)** เพื่อใช้สำหรับ **ฝึกซ้อมเล่นคนเดียวแบบออฟไลน์ภายในเครื่อง (`127.0.0.1`) เท่านั้น** ไม่ได้แก้ไข `OpenBatoru.jar` และไม่ได้มีเจตนาเชื่อมต่อ โต้ตอบ หรือรบกวนเซิร์ฟเวอร์ออนไลน์ทางการของ Open!batoru แต่อย่างใด
- **Open!batoru** พัฒนาและดูแลที่ **[https://open.batoru.moe/](https://open.batoru.moe/)** ลิขสิทธิ์และสิทธิ์ทั้งหมดของ Open!batoru เป็นของผู้พัฒนาต้นฉบับ
- **WIXOSS** เป็นเครื่องหมายการค้าและลิขสิทธิ์ของ TOMY / LRIG / Project WDA

## สัญญาอนุญาต (License)
ซอร์สโค้ดส่วนเสริมในรีโพซิทอรีนี้เผยแพร่ภายใต้สัญญาอนุญาต [MIT License](LICENSE)
