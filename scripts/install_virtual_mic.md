# Routing Phone Microphone to Zoom / Discord / Meet / Teams

PhoneCam Studio receives 16 kHz mono PCM16 audio directly from your phone over USB or Wi-Fi and can route it to any OS virtual audio cable via `sounddevice`.

## 1. Install `sounddevice`

```bash
pip install sounddevice
```

## 2. Create a Virtual Microphone Loopback Device

### Windows
1. Install **VB-CABLE Virtual Audio Device** (free).
2. In PhoneCam Studio → **Sources → Virtual Audio Output**, select **`CABLE Input (VB-Audio Virtual Cable)`** and click **Route**.
3. In Zoom / Discord / Meet / Teams, pick **`CABLE Output (VB-Audio Virtual Cable)`** as your Microphone.

### macOS
1. Install **BlackHole 2ch** (`brew install blackhole-2ch`).
2. In PhoneCam Studio → **Sources → Virtual Audio Output**, select **`BlackHole 2ch`** and click **Route**.
3. In your conference app, pick **`BlackHole 2ch`** as your Microphone.

### Linux (PipeWire / PulseAudio)
Create a virtual sink & remapped mic source:

```bash
pactl load-module module-null-sink sink_name=PhoneCamSink sink_properties=device.description=PhoneCam_Audio
pactl load-module module-remap-source master=PhoneCamSink.monitor source_name=PhoneCamMic source_properties=device.description=PhoneCam_Microphone
```

In PhoneCam Studio, route audio to **`PhoneCam_Audio`**, then select **`PhoneCam_Microphone`** in Meet/Zoom/Discord/OBS.
