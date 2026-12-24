# Changelog — Live Interpreter (Android)

บันทึกประวัติการพัฒนาฟีเจอร์และการแก้ไขบั๊กของแต่ละเวอร์ชัน สำหรับแท็บเล็ต **Samsung Galaxy Tab S10 FE** (และทดสอบบน Ubuntu Waydroid)

---

## [v2.1.0] — 2026-12-25 (`versionCode = 3`)

### ฟีเจอร์ใหม่ (Added)
- **Popup ซับไตเติลแบบลากปรับขนาดได้ + แสดงหลายข้อความ (`FloatingCaptionService`):**
  - เพิ่มมุมจับขวาล่าง (`◢`) ให้ลากขยายหรือหดความกว้างและความสูงของหน้าต่าง Popup ได้อิสระ พร้อมบันทึกขนาดจำไว้ในเครื่อง (`SettingsStore`)
  - อัปเกรดพื้นที่แสดงผลใน Popup เป็น `ScrollView` แสดงประวัติคำแปลย้อนหลังสูงสุด 25 ข้อความพร้อมเส้นคั่น และกล่องข้อความสดทีละคำด้านล่างสุด
  - ระบบ Smart Auto-Scroll ใน Popup: เลื่อนลงข้อความใหม่ให้อัตโนมัติ แต่จะไม่กระชากกลับหากผู้ใช้ใช้นิ้วรูดย้อนขึ้นไปอ่านประโยคก่อนหน้า
- **เพิ่ม Microsoft Translator (ฟรี ไม่ต้องใช้ API Key) ในสายแปลภาษา (`TranslationRepository`):**
  - เชื่อมต่อ Endpoint ตรง `edge.microsoft.com/translate/translatetext` แบบไม่ใช้คีย์
  - ขยายสายสำรองแปลภาษาอัตโนมัติเป็น **4 ชั้น**: `Google Translate (gtx)` ➔ `Google Translate (clients5)` ➔ **`Microsoft Translator`** ➔ `MyMemory`
  - เพิ่มตัวเลือกในหน้า ⚙️ ตั้งค่า ให้เลือกตั้ง `Microsoft Translator` เป็นตัวแปลหลักได้ด้วย
- **บันทึกบทสนทนาเป็นไฟล์ `.txt` + Auto-Save กันข้อมูลหาย (`TranscriptStorage`, `MainActivity`):**
  - เพิ่มปุ่ม **💾 บันทึกไฟล์** บนแถบด้านบน บันทึกบทสนทนาทั้งหมดพร้อมเวลากำกับ `[HH:mm:ss]` เป็นไฟล์ `Transcript_YYYY-MM-DD_HHmm.txt` ลงโฟลเดอร์ *Downloads / Documents* ผ่าน Android Storage Access Framework โดยไม่ต้องขอสิทธิ์ Storage เพิ่ม
  - เพิ่มระบบ Auto-Save สำรองบทสนทนาลงเครื่องอัตโนมัติทุกครั้งที่แปลจบประโยค และกู้คืนอัตโนมัติเมื่อเปิดแอปใหม่ (กันข้อมูลหายกรณีแบตหมดหรือเผลอปิดแอป)

---

## [v2.0.0] — 2026-12-25 (`versionCode = 2`, commit `5cd70c6`)

### สถาปัตยกรรมใหม่ทั้งหมด (Major Rewrite)
- **เปลี่ยนระบบถอดเสียงเป็น On-Device Neural Streaming ASR (`Sherpa-ONNX v2.0.4` + `Kroko 2025 Zipformer2 English`):**
  - ยกเลิกการใช้ `android.speech.SpeechRecognizer` ของระบบ Android ทั้งหมด เพื่อตัดปัญหาเสียง "ติ๊ดๆ" และช่องว่างคำหลุดตอนรีสตาร์ทอย่างถาวร (ไร้เสียงบี๊บ 100%)
  - ถอดเสียงภาษาอังกฤษสดทีละคำบนเครื่องแบบ Offline 100% พร้อมเครื่องหมาย `,` และ `.` อัตโนมัติ รองรับทั้งสถาปัตยกรรม `arm64-v8a` (Tab S10 FE) และ `x86_64` (Waydroid)
- **ระบบปรับปรุงสัญญาณเสียงพูด (`AudioSignalProcessor`):**
  - เพิ่ม High-pass DC-offset filter ตัดเสียงฮัมความถี่ต่ำ + ระบบขยายเสียงพูดอัตโนมัติ (Noise-Gated Adaptive Gain Control - AGC) ช่วยดึงเสียงพูดเบาๆ จากลำโพงหรือห้องประชุมให้ชัดโดยไม่ขยายเสียงซ่าขณะเงียบ พร้อมเปิด Hardware `NoiseSuppressor` และ `AcousticEchoCanceler`
  - เพิ่ม **แถบวัดระดับสัญญาณเสียงสด** บนหัวแอป และระบบ **Smart Auto-Scroll** ในหน้าหลัก
- **รวมศูนย์การทำงานใน Foreground Service เดียว (`LiveInterpreterService`):**
  - รองรับ `microphone` และ `mediaProjection` Foreground Service ทำให้พับแอปไปดู YouTube เต็มจอพร้อม Popup ยาว 60+ นาทีได้โดยไม่ถูก One UI 9 ตัดสิทธิ์ไมค์เบื้องหลัง
  - เพิ่มปุ่ม `A-` / `A+` ปรับขนาดตัวอักษรบน Popup และรองรับการหมุนจอ แนวตั้ง ↔ แนวนอน (`onConfigurationChanged`)

### แก้ไขบั๊กจากรุ่น v1 (Fixed)
- แก้ปัญหาเสียงระบบ "ติ๊ดๆ" ดังรบกวนทุกครั้งที่รีสตาร์ทรอบการฟัง
- แก้ปัญหาการจับเสียงสะดุดและคำพูดต้นประโยคหลุดหายระหว่างรอยต่อของ `SpeechRecognizer`

---

## [v1.0.1 – v1.0.4] — 2026-12-25 (commits `7c4c4e1` .. `2728a18`)

### แก้ไขบั๊ก (Fixed)
- **แก้ปัญหาแปลได้ 1–2 ข้อความแล้วขึ้น Error (`7c4c4e1`):**
  - *สาเหตุ:* โหมดแปลสดยิง `translate.googleapis.com` ถี่ทุก 0.85 วินาทีพร้อม `User-Agent` สั้นจนติด HTTP 429 Rate Limit และไม่มีตัวสำรอง
  - *การแก้ไข:* เพิ่มระบบแคชคำแปล, ปรับลดความถี่การแปลสด (Debounce + เช็กจำนวนตัวอักษรที่เปลี่ยน), เปลี่ยน User-Agent มาตรฐาน และเพิ่มช่องทางสำรอง `clients5.google.com` + `MyMemory` พร้อม Cooldown 60 วินาทีเมื่อติด 429
- **แก้ปัญหาไม่ยอมตัดประโยคระหว่างพูดยาวๆ แล้วเทออกมาทีเดียว 5–10 การ์ด (`3a7d72a`):**
  - *สาเหตุ:* เดิมตัดคำเฉพาะใน `onFinalResult` ซึ่งไม่ถูกเรียกจนกว่าผู้พูดจะหยุดพูดสนิท
  - *การแก้ไข:* เพิ่มการตัดประโยคแบบ Incremental ตั้งแต่ระหว่างพูดเมื่อครบ ~13–14 คำ หรือเจอเครื่องหมายจบประโยค
- **ตั้งค่าไม่พักหน้าจอตลอดเวลาที่เปิดแอป (`4aa9bf2`):** เปิด `FLAG_KEEP_SCREEN_ON` ตั้งแต่ `onCreate()`
- **แก้บั๊กตัวตัดคำเผลอกินคำประโยคใหม่ (`2728a18`):** ล้างสถานะคำที่ตัดแล้วทุกครั้งเมื่อเริ่มรอบฟังใหม่ (ก่อนย้ายสู่สถาปัตยกรรม Sherpa-ONNX เต็มรูปแบบใน v2.0.0)

---

## [v1.0.0] — 2026-12-24 (`versionCode = 1`, commit `b541d50`)

### เริ่มต้นโปรเจกต์ (Initial Release)
- สร้างแอป Android แปลภาษาเรียลไทม์ (EN ➔ TH) สไตล์ Samsung Interpreter ด้วย Kotlin + Jetpack Compose (Material 3)
- รองรับ Mic Mode, System Audio Mode (`MediaProjection`), Floating Video Popup (`SYSTEM_ALERT_WINDOW`), Android `TextToSpeech` ภาษาไทย และ CI/CD บิลด์ `app-debug.apk` อัตโนมัติบน GitHub Actions
