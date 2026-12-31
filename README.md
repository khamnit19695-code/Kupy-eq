# kupy eq — Cross-App System-Wide DSP App

โปรเจกต์แอป **kupy eq — Studio Console DSP** ที่ดัดแปลงจาก `kupy_eq_redesign-rvucsc.html` ให้รองรับ **Raspberry Pi**, **Android** และ **Android TV** โดยเน้นการ **ประมวลผลเสียงข้ามแอป (System-Wide Audio DSP) แบบไม่แชร์หน้าจอ (No MediaProjection / No Screen Capture)**

## โครงสร้างโปรเจกต์

```text
kupy-eq-app/
├── web/
│   ├── index.html          # UI หลัก + KupyCrossAppBridge (ตรวจจับ Android / Raspberry Pi อัตโนมัติ)
│   └── manifest.json       # สำหรับติดตั้งแบบ Web App / PWA
├── android/                # โปรเจกต์ Android & Android TV (Kotlin + Gradle)
│   └── app/src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/kupy/eq/
│       │   ├── MainActivity.kt     # WebView + KupyNative JS Bridge
│       │   └── EqDspService.kt     # ForegroundService ใช้ DynamicsProcessing / Equalizer ข้ามแอป
│       └── assets/www/index.html
└── raspberry-pi/           # ระบบเสียง System-Wide สำหรับ Raspberry Pi
    ├── server.py           # Python HTTP + REST API (/api/status, /api/state)
    ├── setup_pi.sh         # สคริปต์ติดตั้งอัตโนมัติ (PipeWire + systemd)
    └── kupy-eq.service     # systemd service เปิดอัตโนมัติเมื่อบูต
```

## 1. Android & Android TV (ไม่แชร์จอ)

- ใช้ **`DynamicsProcessing` (31-Band, API 28+)** และ fallback เป็น **`Equalizer` + `BassBoost`**
- เกาะที่ **global output mix (`audioSessionId = 0`)** และดักฟัง **`ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION`** ของแอปอื่น (เช่น Spotify, YouTube Music, VLC)
- รองรับ **Android TV** (`LEANBACK_LAUNCHER`, ไม่บังคับ touchscreen, มีโหมดทีวีใน UI)
- วิธี Build APK:
  1. เปิดโฟลเดอร์ `kupy-eq-app/android/` ด้วย **Android Studio**
  2. Sync Gradle แล้วกด **Build > Build Bundle(s) / APK(s) > Build APK(s)**
  3. ติดตั้งลงมือถือหรือ Android TV (`adb install app-debug.apk`)

## 2. Raspberry Pi (System-Wide Cross-App Audio)

- รันเซิร์ฟเวอร์ Python 3 น้ำหนักเบา (ไม่ใช้แพ็กเกจภายนอก) เสิร์ฟหน้า UI ที่พอร์ต `8080`
- ตรวจจับ backend เสียงอัตโนมัติ: **CamillaDSP** → **PipeWire** → **PulseAudio**
- วิธีติดตั้ง:
  ```bash
  cd kupy-eq-app/raspberry-pi
  chmod +x setup_pi.sh
  ./setup_pi.sh
  ```
- เปิดใช้งานจากเบราว์เซอร์หรือมือถือในวง LAN: `http://<IP-ของ-Raspberry-Pi>:8080`
- หากต้องการรันทดสอบแบบชั่วคราว:
  ```bash
  python3 raspberry-pi/server.py
  ```
