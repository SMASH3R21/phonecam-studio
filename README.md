# PhoneCam Studio

A complete, cross-platform ecosystem to turn your **Android or iPhone** into a low-latency **USB & Wi-Fi webcam + microphone** for Windows, macOS, and Linux.

## What's Included

- **Desktop Hub Server (`server/`)** — Python `asyncio` server running dual **HTTP (`:8765` USB/local)** + **HTTPS (`:8766` Wi-Fi LAN)** listeners, automatic local Root CA + IP-SAN TLS cert generator, pairing tokens, mDNS discovery (`_phonecam._tcp.local.`), Android ADB USB daemon watcher, live frame processing (rotate, mirror, zoom, color EQ), test pattern generator, audio metering & virtual mic routing, and virtual webcam output (`pyvirtualcam`).
- **Desktop Studio Dashboard (`/`)** — Precision dark/light studio UI with live preview, tap-to-focus reticle, telemetry HUD (FPS, RTT latency, bitrate, dropped frames), real-time dBFS VU meter, multi-phone switcher, QR pairing dialog, snapshot capture, and local `.webm` clip recording.
- **Mobile Phone Web App / PWA (`/phone`)** — Zero-install sender for **Android & iOS** browsers with lens switching, zoom/torch/exposure/tap-to-focus constraints, Screen Wake Lock, OLED black battery-saver dim mode, and 16 kHz PCM mic streaming.
- **Native Android App (`android/`)** — Kotlin + CameraX + `AudioRecord` + OkHttp WebSocket + Android 14+ foreground service (`camera|microphone`) for lowest-latency USB/Wi-Fi streaming even while dimmed.
- **OBS / Streaming Feeds** — Chromeless Browser Source (`/viewer`), raw MJPEG stream (`/stream.mjpg`), and live snapshot (`/snapshot.jpg`).

## Quick Start

### 1. Start the Desktop Hub

**macOS / Linux:**
```bash
chmod +x start.sh scripts/*.sh
./start.sh
```

**Windows (PowerShell):**
```powershell
.\start.ps1
```

**Windows (CMD):**
```bat
start.bat
```

Optional: pass `INSTALL_VIRTUAL_IO=1 ./start.sh` (or `pip install pyvirtualcam sounddevice`) to enable system-wide virtual webcam & virtual microphone output.

Open **`http://127.0.0.1:8765/`** in your desktop browser to launch PhoneCam Studio.

---

### 2. Connect via Wi-Fi (Android & iPhone)

1. Ensure your phone and computer are on the same Wi-Fi network.
2. Click **Pair Phone** in PhoneCam Studio and scan the **Wi-Fi (HTTPS)** QR code.
3. On the first visit over LAN HTTPS, accept the local self-signed certificate warning (or download **Root CA (.pem)** from the dialog and trust it on your phone).
4. Tap **Start** on your phone!

> **Security:** LAN connections require the rotating pairing token automatically embedded in the QR code. USB loopback (`127.0.0.1`) skips the token for zero-friction local cabling.

---

### 3. Connect via USB (Lowest Latency)

#### Android (Browser PWA or Native Android App)
1. Enable **Developer Options → USB Debugging** on your phone and plug in a USB cable.
2. PhoneCam Studio automatically detects your device and runs `adb reverse tcp:8765 tcp:8765` (or run `bash scripts/setup_usb_android.sh`).
3. Choose either:
   - **Browser PWA:** open `http://127.0.0.1:8765/phone?transport=usb` in Chrome.
   - **Native Android App:** install `android/app/build/outputs/apk/debug/app-debug.apk` (downloadable straight from the **Pair Phone** dialog when built), keep **USB (ADB 127.0.0.1)** selected, and tap **Start**.

#### iPhone / iPad (USB)
1. Install `libimobiledevice` (`brew install libimobiledevice` / `apt install libimobiledevice-utils`).
2. Run `bash scripts/setup_usb_ios.sh`.
3. Open `http://127.0.0.1:8765/phone?transport=usb` in Safari.

---

### 4. Use as a System-Wide Webcam & Microphone

- **Virtual Webcam (Zoom, Meet, Discord, Teams, OBS):**
  - **Windows:** `pip install pyvirtualcam` + OBS Studio (click *Start Virtual Camera* once so the driver registers) or UnityCapture.
  - **macOS:** `pip install pyvirtualcam` + OBS Studio (macOS Virtual Camera).
  - **Linux:** `bash scripts/setup_vcam_linux.sh` + `pip install pyvirtualcam`.
- **OBS without virtual cam drivers:** Add a **Browser Source** pointing to `http://127.0.0.1:8765/viewer` or a **Media Source** pointing to `http://127.0.0.1:8765/stream.mjpg`.
- **Virtual Microphone:** See [scripts/install_virtual_mic.md](scripts/install_virtual_mic.md).

## Standalone Apps & Executables

- **Ready-to-Install Android APK (zero external deps):** `dist/PhoneCamStudio-debug.apk` (Camera2 hardware JPEG + AudioRecord PCM16 + pure-Java RFC 6455 `ws://`/`wss://` WebSocket client). Rebuild offline anytime with:
  ```bash
  bash android-standalone/build_apk.sh
  ```
- **Full Gradle / CameraX Android App:** Open `android/` in Android Studio or run `gradle assembleDebug` inside `android/`.
- **Desktop Standalone Binary (Linux x86_64):** Built at `dist/phonecam-studio` via PyInstaller (bundles Python, `aiohttp`, `pillow`, `numpy`, `cryptography`, `qrcode`, `zeroconf`, and all web assets).
- **Windows `.exe`:** Run `scripts\build_exe.bat` on Windows to generate `dist\PhoneCamStudio.exe`, or push this repo to GitHub to run `.github/workflows/build-releases.yml` (automatically builds Windows `.exe`, Linux binary, macOS binary, and Android `.apk` artifacts).

## Running Automated Tests

```bash
cd server
PYTHONPATH=. pytest -v
```
