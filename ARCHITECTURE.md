# PhoneCam Studio — Architecture & Wire Protocol

PhoneCam Studio turns any Android or iOS phone into a low-latency webcam and microphone over **USB** and **Wi-Fi**, with a single cross-platform desktop hub feeding virtual cameras, OBS, and conference apps.

## Ecosystem Components

```text
┌───────────────────────────┐   ┌───────────────────────────┐
│   Phone Web App (PWA)     │   │  Native Android App       │
│   Android & iOS Browsers  │   │  Kotlin + CameraX + Audio │
│   Wi-Fi HTTPS / USB HTTP  │   │  USB ADB / Wi-Fi WSS      │
└─────────────┬─────────────┘   └─────────────┬─────────────┘
              │  Binary WS (Video+Audio) + JSON Control
              ▼
┌───────────────────────────────────────────────────────────┐
│            Desktop Hub Server (Python asyncio)            │
│  • Dual HTTP (:8765 USB/local) + HTTPS (:8766 Wi-Fi LAN)  │
│  • ADB USB daemon watcher (auto `adb reverse`)            │
│  • iOS usbmuxd / `iproxy` detection & tunnel support      │
│  • mDNS/Zeroconf discovery (`_phonecam._tcp.local.`)      │
│  • Pairing token & SAN TLS cert generator                 │
│  • Frame processor (rotate, mirror, zoom, color EQ)       │
└──┬──────────────────┬──────────────────┬──────────────────┘
   │                  │                  │
   ▼                  ▼                  ▼
Virtual Webcam   Audio Bridge       HTTP / WebSocket Feeds
(pyvirtualcam)   (sounddevice)      • Studio Dashboard (/)
• Windows OBS/   • VB-Cable (Win)   • OBS Browser (/viewer)
  UnityCapture   • BlackHole (Mac)  • MJPEG (/stream.mjpg)
• macOS OBS      • PulseAudio/      • Snapshot (/snapshot.jpg)
• Linux v4l2       PipeWire (Linux) • Telemetry & Control WS
```

## Binary Wire Protocol (v1)

Every binary WebSocket message on `/ws/phone` starts with a **24-byte big-endian header** (`struct.Struct(">BBBBIQHHHH")`):

| Offset | Size | Type   | Field            | Description |
|-------:|-----:|--------|------------------|-------------|
| 0      | 1    | uint8  | `magic`          | Constant `0x50` (`'P'`) |
| 1      | 1    | uint8  | `version`        | Protocol version `0x01` |
| 2      | 1    | uint8  | `msg_type`       | `0x01` VIDEO_JPEG, `0x02` AUDIO_PCM16, `0x03` HEARTBEAT |
| 3      | 1    | uint8  | `flags`          | Bit 0: mirrored, Bit 1: rear camera, Bit 2: priority |
| 4      | 4    | uint32 | `seq`            | Monotonic sequence number |
| 8      | 8    | uint64 | `timestamp_ms`   | Sender timestamp in milliseconds |
| 16     | 2    | uint16 | `param1`         | Video: `width` (px) · Audio: `sample_rate_hz` |
| 18     | 2    | uint16 | `param2`         | Video: `height` (px) · Audio: `channels` (1=mono) |
| 20     | 2    | uint16 | `param3`         | Video: `rotation_deg` (0/90/180/270) · Audio: `sample_count` |
| 22     | 2    | uint16 | `reserved`       | Reserved (`0`) |
| 24..   | var  | bytes  | `payload`        | Video: JPEG bytes · Audio: little-endian signed 16-bit PCM |

## JSON Control Messages (Text Frames)

- `hello` *(phone → server)*: Identifies device name, ID, platform (`android-native`, `android-web`, `ios-web`), transport (`usb` or `wifi`), and hardware capabilities (cameras, torch, zoom, exposure, focus, mic).
- `welcome` *(server → phone)*: Returns server timestamp, active selection flag, and current control settings.
- `ping` / `pong` *(bidirectional)*: Measures round-trip latency (`RTT`) independent of device clock skew.
- `settings` *(bidirectional)*: Live camera & processing controls (`resolution`, `fps`, `quality`, `facing`, `camera_id`, `zoom`, `torch`, `exposure`, `mirror`, `rotation`, `brightness`, `contrast`, `saturation`, `fit`, `mic_enabled`, `mic_gain`).
- `focus` *(studio → phone)*: Normalized tap-to-focus coordinates `{x, y}` in `[0, 1]`.
- `state` *(server → studio)*: Full hub snapshot (connected cameras, active source, telemetry, virtual cam/audio status, USB device list, LAN URLs).
- `audio_level` *(server → studio)*: Live RMS, peak, dBFS, and clipping indicators.
- `command` *(studio → server)*: Actions such as `select_device`, `disconnect_device`, `toggle_test_pattern`, `usb_connect`, `rotate_token`, and `update_virtual_cam`.

## Transport Security

- **USB Mode (loopback)**: Uses `http://127.0.0.1:8765` forwarded through `adb reverse` (Android) or `iproxy` (iOS). Mobile browsers treat `localhost` / `127.0.0.1` as a secure context, so `getUserMedia` works immediately with zero certificate warnings.
- **Wi-Fi LAN Mode**: Serves HTTPS on port `8766` with an auto-generated local CA and leaf TLS certificate containing Subject Alternative Names (SANs) for all detected LAN IPs and `.local` hostname, plus a rotating pairing token embedded in the QR code URL.
