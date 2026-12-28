import {
  FrameFlags,
  MsgType,
  attachDialogLightDismiss,
  encodePacket,
  syncSliderVars,
} from "/assets/shared/protocol.js";

const $ = (id) => document.getElementById(id);

const video = $("camera-video");
const captureCanvas = $("capture-canvas");
const captureCtx = captureCanvas.getContext("2d", { alpha: false });

const RES_MAP = {
  "480p": [854, 480],
  "720p": [1280, 720],
  "1080p": [1920, 1080],
  "4k": [3840, 2160],
};

const params = new URLSearchParams(location.search);
const savedId = localStorage.getItem("phonecam_device_id") || `web-${Math.random().toString(36).slice(2, 10)}`;
localStorage.setItem("phonecam_device_id", savedId);

const savedName = localStorage.getItem("phonecam_name") || detectFriendlyName();
const transport = params.get("transport") || (location.hostname === "127.0.0.1" || location.hostname === "localhost" ? "usb" : "wifi");
const pairingToken = params.get("token") || "";

function detectFriendlyName() {
  const ua = navigator.userAgent;
  if (/iPhone/i.test(ua)) return "iPhone Camera";
  if (/iPad/i.test(ua)) return "iPad Camera";
  if (/Android/i.test(ua)) return "Android Web Camera";
  return "Web Camera";
}

function defaultWsUrl() {
  const proto = location.protocol === "https:" ? "wss:" : "ws:";
  const q = new URLSearchParams({ transport });
  if (pairingToken) q.set("token", pairingToken);
  return `${proto}//${location.host}/ws/phone?${q.toString()}`;
}

let ws = null;
let mediaStream = null;
let audioStream = null;
let audioCtx = null;
let audioProc = null;
let wakeLock = null;
let streaming = false;
let shouldStream = false;
let videoLoopTimer = null;
let frameInFlight = false;
let seq = 0;
let audioSeq = 0;
let sentCount = 0;
let lastFpsTick = performance.now();
let currentFps = 0;
let rttMs = 0;
let reconnectTimer = null;

const settings = {
  resolution: "720p",
  fps: 30,
  quality: 80,
  facing: "environment",
  camera_id: "",
  zoom: 1.0,
  torch: false,
  exposure: 0.0,
  mic_enabled: false,
};

function setConnStatus(mode, text) {
  const pill = $("conn-pill");
  pill.classList.remove("live", "connecting", "error");
  if (mode) pill.classList.add(mode);
  $("conn-text").textContent = text;
}

function showError(msg) {
  const el = $("error-banner");
  if (!msg) {
    el.hidden = true;
    el.textContent = "";
  } else {
    el.hidden = false;
    el.textContent = msg;
  }
}

async function requestWakeLock() {
  if (!("wakeLock" in navigator)) return;
  try {
    wakeLock = await navigator.wakeLock.request("screen");
  } catch {
    // Non-fatal
  }
}

async function releaseWakeLock() {
  if (wakeLock) {
    try { await wakeLock.release(); } catch {}
    wakeLock = null;
  }
}

async function enumerateCameras() {
  if (!navigator.mediaDevices || !navigator.mediaDevices.enumerateDevices) return [];
  try {
    const devs = await navigator.mediaDevices.enumerateDevices();
    const cams = devs
      .filter((d) => d.kind === "videoinput")
      .map((d, i) => ({ id: d.deviceId, label: d.label || `Camera ${i + 1}` }));
    const sel = $("select-lens");
    sel.textContent = "";
    const autoOpt = document.createElement("option");
    autoOpt.value = "";
    autoOpt.textContent = "Auto (Front/Rear)";
    sel.appendChild(autoOpt);
    for (const c of cams) {
      const opt = document.createElement("option");
      opt.value = c.id;
      opt.textContent = c.label;
      sel.appendChild(opt);
    }
    sel.value = settings.camera_id;
    return cams;
  } catch {
    return [];
  }
}

async function startCamera() {
  if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
    showError("Camera API requires HTTPS (Wi-Fi) or http://127.0.0.1 (USB ADB reverse).");
    return false;
  }
  stopCamera();
  const [w, h] = RES_MAP[settings.resolution] || [1280, 720];
  const videoConstraints = {
    width: { ideal: w },
    height: { ideal: h },
    frameRate: { ideal: settings.fps, max: Math.max(30, settings.fps) },
  };
  if (settings.camera_id) {
    videoConstraints.deviceId = { exact: settings.camera_id };
  } else {
    videoConstraints.facingMode = { ideal: settings.facing };
  }

  try {
    mediaStream = await navigator.mediaDevices.getUserMedia({ video: videoConstraints, audio: false });
    video.srcObject = mediaStream;
    await video.play();
    showError("");
    await applyHardwareConstraints();
    const cams = await enumerateCameras();
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ type: "capabilities", capabilities: getCapabilities(cams) }));
    }
    return true;
  } catch (err) {
    showError(`Camera error: ${err.message}`);
    return false;
  }
}

function stopCamera() {
  if (mediaStream) {
    mediaStream.getTracks().forEach((t) => t.stop());
    mediaStream = null;
  }
}

function getActiveVideoTrack() {
  return mediaStream ? mediaStream.getVideoTracks()[0] || null : null;
}

function getCapabilities(cams = []) {
  const track = getActiveVideoTrack();
  const caps = track && typeof track.getCapabilities === "function" ? track.getCapabilities() : {};
  return {
    cameras: cams,
    torch: Boolean(caps.torch),
    zoom: Boolean(caps.zoom),
    exposure: Boolean(caps.exposureCompensation),
    focus: Boolean(caps.focusMode),
    mic: true,
  };
}

async function applyHardwareConstraints() {
  const track = getActiveVideoTrack();
  if (!track || typeof track.getCapabilities !== "function") return;
  const caps = track.getCapabilities();
  const adv = {};
  if (caps.torch && typeof settings.torch === "boolean") {
    adv.torch = settings.torch;
  }
  if (caps.zoom && typeof settings.zoom === "number") {
    const zMin = caps.zoom.min ?? 1;
    const zMax = caps.zoom.max ?? 5;
    adv.zoom = Math.max(zMin, Math.min(zMax, settings.zoom));
  }
  if (caps.exposureCompensation && typeof settings.exposure === "number") {
    const eMin = caps.exposureCompensation.min ?? -2;
    const eMax = caps.exposureCompensation.max ?? 2;
    adv.exposureCompensation = Math.max(eMin, Math.min(eMax, settings.exposure));
  }
  if (Object.keys(adv).length > 0) {
    try {
      await track.applyConstraints({ advanced: [adv] });
    } catch {
      // Some mobile drivers ignore unsupported constraint subsets
    }
  }
}

async function startMic() {
  if (audioStream) return;
  try {
    audioStream = await navigator.mediaDevices.getUserMedia({
      audio: {
        echoCancellation: true,
        noiseSuppression: true,
        autoGainControl: false,
      },
      video: false,
    });
    const AudioCtor = window.AudioContext || window.webkitAudioContext;
    audioCtx = new AudioCtor();
    const source = audioCtx.createMediaStreamSource(audioStream);
    audioProc = audioCtx.createScriptProcessor(2048, 1, 1);
    const inRate = audioCtx.sampleRate;
    const outRate = 16000;

    audioProc.onaudioprocess = (ev) => {
      if (!streaming || !ws || ws.readyState !== WebSocket.OPEN || !settings.mic_enabled) return;
      const input = ev.inputBuffer.getChannelData(0);
      const ratio = inRate / outRate;
      const outLen = Math.max(1, Math.floor(input.length / ratio));
      const pcm16 = new Int16Array(outLen);
      for (let i = 0; i < outLen; i++) {
        const sample = input[Math.min(input.length - 1, Math.floor(i * ratio))];
        pcm16[i] = Math.max(-32768, Math.min(32767, Math.round(sample * 32767)));
      }
      const pkt = encodePacket({
        msgType: MsgType.AUDIO_PCM16,
        seq: audioSeq++,
        timestampMs: Date.now(),
        param1: outRate,
        param2: 1,
        param3: outLen,
        payload: new Uint8Array(pcm16.buffer),
      });
      ws.send(pkt);
    };

    source.connect(audioProc);
    audioProc.connect(audioCtx.destination);
    $("btn-mic").setAttribute("aria-pressed", "true");
  } catch (err) {
    showError(`Microphone error: ${err.message}`);
    settings.mic_enabled = false;
    $("btn-mic").setAttribute("aria-pressed", "false");
  }
}

function stopMic() {
  if (audioProc) {
    audioProc.disconnect();
    audioProc = null;
  }
  if (audioCtx) {
    audioCtx.close().catch(() => {});
    audioCtx = null;
  }
  if (audioStream) {
    audioStream.getTracks().forEach((t) => t.stop());
    audioStream = null;
  }
  $("btn-mic").setAttribute("aria-pressed", "false");
}

function scheduleVideoPump() {
  clearTimeout(videoLoopTimer);
  if (!streaming) return;
  const intervalMs = Math.max(15, Math.round(1000 / Math.max(5, settings.fps)));
  videoLoopTimer = setTimeout(sendNextFrame, intervalMs);
}

function sendNextFrame() {
  if (!streaming || !ws || ws.readyState !== WebSocket.OPEN) return;
  // Adaptive backpressure: skip frame if previous encode or socket buffer is busy
  if (frameInFlight || ws.bufferedAmount > 450_000 || video.readyState < 2 || !video.videoWidth) {
    scheduleVideoPump();
    return;
  }
  const [targetW, targetH] = RES_MAP[settings.resolution] || [1280, 720];
  const vw = video.videoWidth;
  const vh = video.videoHeight;
  const scale = Math.min(1, Math.max(targetW, targetH) / Math.max(vw, vh));
  const cw = Math.max(2, Math.round(vw * scale));
  const ch = Math.max(2, Math.round(vh * scale));
  if (captureCanvas.width !== cw || captureCanvas.height !== ch) {
    captureCanvas.width = cw;
    captureCanvas.height = ch;
  }
  captureCtx.drawImage(video, 0, 0, cw, ch);
  frameInFlight = true;
  const q = Math.max(0.35, Math.min(0.95, settings.quality / 100));
  captureCanvas.toBlob(
    async (blob) => {
      frameInFlight = false;
      if (!blob || !streaming || !ws || ws.readyState !== WebSocket.OPEN) {
        scheduleVideoPump();
        return;
      }
      const bytes = new Uint8Array(await blob.arrayBuffer());
      const flags = settings.facing === "environment" ? FrameFlags.REAR_CAMERA : 0;
      const pkt = encodePacket({
        msgType: MsgType.VIDEO_JPEG,
        seq: seq++,
        timestampMs: Date.now(),
        flags,
        param1: cw,
        param2: ch,
        param3: 0,
        payload: bytes,
      });
      try {
        ws.send(pkt);
        sentCount++;
        const now = performance.now();
        if (now - lastFpsTick >= 1000) {
          currentFps = (sentCount * 1000) / (now - lastFpsTick);
          sentCount = 0;
          lastFpsTick = now;
          $("stats-pill").textContent = `${currentFps.toFixed(1)} fps · ${Math.round(rttMs)} ms`;
        }
      } catch {
        // Socket closed mid-send
      }
      scheduleVideoPump();
    },
    "image/jpeg",
    q
  );
}

async function applyRemoteSettings(msg) {
  let restartCam = false;
  if (msg.resolution && msg.resolution !== settings.resolution) {
    settings.resolution = msg.resolution;
    $("select-res").value = msg.resolution;
    restartCam = true;
  }
  if (typeof msg.fps === "number" && msg.fps !== settings.fps) {
    settings.fps = msg.fps;
    $("select-fps").value = String(msg.fps);
  }
  if (typeof msg.quality === "number") {
    settings.quality = msg.quality;
    $("slider-quality").value = String(msg.quality);
    syncSliderVars($("slider-quality"));
    $("val-quality").textContent = `${Math.round(msg.quality)}%`;
  }
  if (msg.facing && msg.facing !== settings.facing) {
    settings.facing = msg.facing;
    restartCam = true;
  }
  if (typeof msg.camera_id === "string" && msg.camera_id !== settings.camera_id) {
    settings.camera_id = msg.camera_id;
    $("select-lens").value = msg.camera_id;
    restartCam = true;
  }
  if (typeof msg.zoom === "number") settings.zoom = msg.zoom;
  if (typeof msg.exposure === "number") settings.exposure = msg.exposure;
  if (typeof msg.torch === "boolean") {
    settings.torch = msg.torch;
    $("btn-torch").setAttribute("aria-pressed", String(settings.torch));
  }
  if (typeof msg.mic_enabled === "boolean" && msg.mic_enabled !== settings.mic_enabled) {
    settings.mic_enabled = msg.mic_enabled;
    if (streaming && settings.mic_enabled) await startMic();
    else if (!settings.mic_enabled) stopMic();
  }
  if (restartCam && mediaStream) {
    await startCamera();
  } else {
    await applyHardwareConstraints();
  }
}

async function connectSocket() {
  clearTimeout(reconnectTimer);
  const url = $("input-ws-url").value.trim() || defaultWsUrl();
  setConnStatus("connecting", "Connecting…");
  ws = new WebSocket(url);
  ws.binaryType = "arraybuffer";

  ws.addEventListener("open", async () => {
    const cams = await enumerateCameras();
    ws.send(
      JSON.stringify({
        type: "hello",
        device_id: savedId,
        name: $("input-name").value.trim() || savedName,
        platform: /Android/i.test(navigator.userAgent)
          ? "android-web"
          : /iPhone|iPad/i.test(navigator.userAgent)
          ? "ios-web"
          : "desktop-web",
        transport,
        app_version: "1.0.0",
        capabilities: getCapabilities(cams),
      })
    );
    streaming = true;
    setConnStatus("live", `Live (${transport.toUpperCase()})`);
    $("btn-stream").setAttribute("aria-pressed", "true");
    $("stream-btn-label").textContent = "Stop";
    if (settings.mic_enabled) await startMic();
    scheduleVideoPump();
  });

  ws.addEventListener("message", async (ev) => {
    if (typeof ev.data !== "string") return;
    try {
      const msg = JSON.parse(ev.data);
      if (msg.type === "welcome" && msg.settings) {
        await applyRemoteSettings(msg.settings);
      } else if (msg.type === "settings") {
        await applyRemoteSettings(msg);
      } else if (msg.type === "focus") {
        const track = getActiveVideoTrack();
        if (track && typeof track.applyConstraints === "function") {
          try {
            await track.applyConstraints({
              advanced: [{ pointsOfInterest: [{ x: msg.x ?? 0.5, y: msg.y ?? 0.5 }] }],
            });
          } catch {}
        }
      } else if (msg.type === "ping") {
        ws.send(JSON.stringify({ type: "pong", server_ts_ms: msg.server_ts_ms }));
      } else if (msg.type === "pong" && msg.client_ts_ms) {
        rttMs = Math.max(0, Date.now() - msg.client_ts_ms);
      } else if (msg.type === "error") {
        showError(msg.message || "Connection rejected.");
      }
    } catch {}
  });

  ws.addEventListener("close", () => {
    streaming = false;
    clearTimeout(videoLoopTimer);
    if (shouldStream) {
      setConnStatus("connecting", "Reconnecting…");
      reconnectTimer = setTimeout(() => { void connectSocket(); }, 1800);
    } else {
      setConnStatus("", "Ready");
      $("btn-stream").setAttribute("aria-pressed", "false");
      $("stream-btn-label").textContent = "Start";
    }
  });
}

async function startStreaming() {
  shouldStream = true;
  await requestWakeLock();
  const ok = mediaStream ? true : await startCamera();
  if (!ok) {
    shouldStream = false;
    return;
  }
  await connectSocket();
}

async function stopStreaming() {
  shouldStream = false;
  streaming = false;
  clearTimeout(reconnectTimer);
  clearTimeout(videoLoopTimer);
  stopMic();
  if (ws) {
    ws.close();
    ws = null;
  }
  await releaseWakeLock();
  setConnStatus("", "Ready");
  $("btn-stream").setAttribute("aria-pressed", "false");
  $("stream-btn-label").textContent = "Start";
}

function init() {
  if ("serviceWorker" in navigator) {
    navigator.serviceWorker.register("/assets/phone/sw.js").catch(() => {});
  }
  $("input-name").value = savedName;
  $("input-ws-url").value = defaultWsUrl();
  syncSliderVars($("slider-quality"));

  const dlg = $("dialog-settings");
  attachDialogLightDismiss(dlg);
  $("btn-settings").addEventListener("click", () => dlg.showModal());
  $("btn-close-settings").addEventListener("click", () => dlg.close());

  $("input-name").addEventListener("change", (e) => {
    localStorage.setItem("phonecam_name", e.target.value.trim() || detectFriendlyName());
  });
  $("select-lens").addEventListener("change", (e) => {
    settings.camera_id = e.target.value;
    void startCamera();
  });
  $("select-res").addEventListener("change", (e) => {
    settings.resolution = e.target.value;
    void startCamera();
  });
  $("select-fps").addEventListener("change", (e) => {
    settings.fps = Number(e.target.value);
  });
  $("slider-quality").addEventListener("input", (e) => {
    settings.quality = Number(e.target.value);
    $("val-quality").textContent = `${settings.quality}%`;
    syncSliderVars(e.target);
  });

  $("btn-stream").addEventListener("click", () => {
    if (shouldStream) void stopStreaming();
    else void startStreaming();
  });

  $("btn-flip").addEventListener("click", () => {
    settings.camera_id = "";
    settings.facing = settings.facing === "environment" ? "user" : "environment";
    void startCamera();
  });

  $("btn-torch").addEventListener("click", () => {
    settings.torch = !settings.torch;
    $("btn-torch").setAttribute("aria-pressed", String(settings.torch));
    void applyHardwareConstraints();
  });

  $("btn-mic").addEventListener("click", () => {
    settings.mic_enabled = !settings.mic_enabled;
    if (settings.mic_enabled && shouldStream) void startMic();
    else stopMic();
  });

  $("btn-dim").addEventListener("click", () => { $("dim-overlay").hidden = false; });
  $("btn-wake").addEventListener("click", () => { $("dim-overlay").hidden = true; });

  // Measure RTT periodically
  setInterval(() => {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ type: "ping", client_ts_ms: Date.now() }));
    }
  }, 2000);

  // Preview camera right away when allowed
  void startCamera();
}

init();
