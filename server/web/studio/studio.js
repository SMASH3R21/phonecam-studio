import {
  MsgType,
  attachDialogLightDismiss,
  decodePacket,
  initSwitchFallbacks,
  syncSliderVars,
} from "/assets/shared/protocol.js";

const $ = (id) => document.getElementById(id);

const canvas = $("preview-canvas");
const ctx = canvas.getContext("2d");
const emptyOverlay = $("empty-overlay");
const focusReticle = $("focus-reticle");

let ws = null;
let appState = null;
let qrMode = "wifi";
let selectedLanIp = "";
let peakHold = 0;
let peakHoldAt = 0;
let decodingFrame = false;
let pendingFramePayload = null;
let mediaRecorder = null;
let recordedChunks = [];
let toastTimer = null;

function showToast(msg) {
  const el = $("toast");
  el.textContent = msg;
  el.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { el.hidden = true; }, 2800);
}

function sendWs(obj) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(obj));
  }
}

async function patchSettings(patch) {
  try {
    await fetch("/api/settings", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(patch),
    });
  } catch (err) {
    showToast(`Failed to update setting: ${err.message}`);
  }
}

function connectStudioWs() {
  const proto = location.protocol === "https:" ? "wss:" : "ws:";
  ws = new WebSocket(`${proto}//${location.host}/ws/studio`);
  ws.binaryType = "arraybuffer";

  ws.addEventListener("open", () => {
    setConnectionBadge("waiting");
  });

  ws.addEventListener("message", (event) => {
    if (event.data instanceof ArrayBuffer) {
      const pkt = decodePacket(event.data);
      if (pkt && pkt.msgType === MsgType.VIDEO_JPEG) {
        queueFrameRender(pkt.payload);
      }
      return;
    }
    try {
      const msg = JSON.parse(event.data);
      if (msg.type === "state") {
        appState = msg;
        renderState(msg);
      } else if (msg.type === "telemetry") {
        updateTelemetry(msg.telemetry);
        updateAudioMeter(msg.audio_level);
        if (Array.isArray(msg.devices)) renderDeviceList(msg.devices);
        if (msg.usb) renderUsbList(msg.usb);
        if (msg.virtual_cam) renderVcamStatus(msg.virtual_cam);
      }
    } catch {
      // Ignore malformed JSON frames
    }
  });

  ws.addEventListener("close", () => {
    setConnectionBadge("offline");
    setTimeout(connectStudioWs, 1500);
  });
}

function queueFrameRender(jpegBytes) {
  pendingFramePayload = jpegBytes;
  if (!decodingFrame) {
    void drainNextFrame();
  }
}

async function drainNextFrame() {
  if (!pendingFramePayload) {
    decodingFrame = false;
    return;
  }
  decodingFrame = true;
  const payload = pendingFramePayload;
  pendingFramePayload = null;
  try {
    const blob = new Blob([payload], { type: "image/jpeg" });
    const bitmap = await createImageBitmap(blob);
    if (canvas.width !== bitmap.width || canvas.height !== bitmap.height) {
      canvas.width = bitmap.width;
      canvas.height = bitmap.height;
    }
    ctx.drawImage(bitmap, 0, 0);
    bitmap.close();
    emptyOverlay.hidden = true;
  } catch {
    // Drop corrupt frame cleanly
  }
  if (pendingFramePayload) {
    queueMicrotask(() => { void drainNextFrame(); });
  } else {
    decodingFrame = false;
  }
}

function setConnectionBadge(mode, label) {
  const pill = $("signal-badge");
  const text = $("signal-text");
  pill.classList.remove("status-live", "status-test", "status-idle");
  if (mode === "live") {
    pill.classList.add("status-live");
    text.textContent = label || "Phone live";
  } else if (mode === "test") {
    pill.classList.add("status-test");
    text.textContent = "Test signal active";
  } else if (mode === "offline") {
    pill.classList.add("status-idle");
    text.textContent = "Reconnecting…";
  } else {
    pill.classList.add("status-idle");
    text.textContent = "Waiting for phone";
  }
}

function renderState(state) {
  const hasActivePhone = state.devices && state.devices.length > 0;
  const testOn = Boolean(state.test_pattern);

  if (hasActivePhone) {
    const active = state.devices.find((d) => d.active) || state.devices[0];
    setConnectionBadge("live", `${active.name} (${active.transport.toUpperCase()})`);
    emptyOverlay.hidden = true;
  } else if (testOn) {
    setConnectionBadge("test");
    emptyOverlay.hidden = true;
  } else {
    setConnectionBadge("waiting");
    emptyOverlay.hidden = false;
  }

  const testBtn = $("btn-test-pattern");
  testBtn.setAttribute("aria-pressed", String(testOn));

  applySettingsToControls(state.settings || {});
  renderDeviceList(state.devices || []);
  renderUsbList(state.usb || {});
  renderVcamStatus(state.virtual_cam || {});
  renderAudioStatus(state.audio || {});
  updateTelemetry(state.telemetry || {});
  updateAudioMeter(state.audio_level || {});
  renderNetworkModal(state.network || {});
}

function applySettingsToControls(s) {
  if (!s) return;
  const setVal = (id, val, outId, fmt) => {
    const el = $(id);
    if (!el || val === undefined || document.activeElement === el) return;
    el.value = String(val);
    if (el.type === "range") syncSliderVars(el);
    if (outId && fmt) $(outId).textContent = fmt(val);
  };

  setVal("select-res", s.resolution);
  setVal("select-fps", s.fps);
  setVal("select-fit", s.fit);
  setVal("slider-zoom", s.zoom, "val-zoom", (v) => `${Number(v).toFixed(1)}×`);
  setVal("slider-exposure", s.exposure, "val-exposure", (v) => `${Number(v) >= 0 ? "+" : ""}${Number(v).toFixed(1)} EV`);
  setVal("slider-quality", s.quality, "val-quality", (v) => `${Math.round(Number(v))}%`);
  setVal("slider-brightness", s.brightness, "val-brightness", (v) => `${Math.round(Number(v) * 100)}%`);
  setVal("slider-contrast", s.contrast, "val-contrast", (v) => `${Math.round(Number(v) * 100)}%`);
  setVal("slider-saturation", s.saturation, "val-saturation", (v) => `${Math.round(Number(v) * 100)}%`);
  setVal("slider-mic-gain", s.mic_gain, "val-mic-gain", (v) => `${Math.round(Number(v) * 100)}%`);

  $("toggle-torch").checked = Boolean(s.torch);
  $("toggle-mirror").checked = Boolean(s.mirror);
  $("toggle-mic-stream").checked = Boolean(s.mic_enabled);

  const muted = Boolean(s.mic_muted);
  $("btn-mic-mute").setAttribute("aria-pressed", String(muted));
  $("mic-mute-label").textContent = muted ? "Mic Muted" : "Mic Live";

  $("btn-facing-env").setAttribute("aria-pressed", String(s.facing !== "user"));
  $("btn-facing-user").setAttribute("aria-pressed", String(s.facing === "user"));

  document.querySelectorAll(".rot-btn").forEach((btn) => {
    btn.setAttribute("aria-pressed", String(Number(btn.dataset.rot) === Number(s.rotation || 0)));
  });
}

function renderDeviceList(devices) {
  $("device-count").textContent = String(devices.length);
  const ul = $("device-list");
  ul.textContent = "";
  if (!devices.length) {
    const li = document.createElement("li");
    li.className = "empty-row";
    li.textContent = "No phone connected yet. Open Pair Phone to connect via Wi-Fi or USB.";
    ul.appendChild(li);
    return;
  }

  for (const dev of devices) {
    const li = document.createElement("li");
    li.className = `device-row${dev.active ? " active" : ""}`;

    const meta = document.createElement("div");
    meta.className = "device-meta";
    const name = document.createElement("div");
    name.className = "device-name";
    name.textContent = dev.name;
    const sub = document.createElement("div");
    sub.className = "device-sub";
    sub.textContent = `${dev.transport.toUpperCase()} · ${dev.platform} · ${dev.fps} fps · ${dev.latency_ms} ms`;
    meta.append(name, sub);

    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = `studio-btn btn-xs${dev.active ? " btn-primary" : ""}`;
    btn.textContent = dev.active ? "Active" : "Switch";
    btn.addEventListener("click", () => {
      sendWs({ type: "command", action: "select_device", device_id: dev.device_id });
    });

    li.append(meta, btn);
    ul.appendChild(li);

    if (dev.active && dev.capabilities && Array.isArray(dev.capabilities.cameras)) {
      const sel = $("select-camera-id");
      const current = sel.value;
      if (sel.options.length - 1 !== dev.capabilities.cameras.length) {
        sel.textContent = "";
        const def = document.createElement("option");
        def.value = "";
        def.textContent = "Auto (Default Lens)";
        sel.appendChild(def);
        for (const cam of dev.capabilities.cameras) {
          const opt = document.createElement("option");
          opt.value = cam.id || "";
          opt.textContent = cam.label || cam.id || "Camera";
          sel.appendChild(opt);
        }
        sel.value = current;
      }
    }
  }
}

function renderUsbList(usb) {
  const ul = $("usb-list");
  ul.textContent = "";
  const devices = usb.devices || [];
  if (!devices.length) {
    const li = document.createElement("li");
    li.className = "empty-row";
    li.textContent = usb.adb_available
      ? "No phone detected on USB. Plug in Android (USB debugging on) or iPhone."
      : "adb not found on PATH. Install Android Platform Tools for auto USB tunneling.";
    ul.appendChild(li);
    return;
  }
  for (const dev of devices) {
    const li = document.createElement("li");
    li.className = "device-row";
    const meta = document.createElement("div");
    meta.className = "device-meta";
    const name = document.createElement("div");
    name.className = "device-name";
    name.textContent = `${dev.model} (${dev.platform})`;
    const sub = document.createElement("div");
    sub.className = "device-sub";
    sub.textContent = `${dev.state} · ${dev.tunnel_active ? "Tunnel active" : "Ready to tunnel"}`;
    meta.append(name, sub);

    if (dev.platform === "android") {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "studio-btn btn-xs";
      btn.textContent = dev.tunnel_active ? "Re-tunnel" : "Tunnel";
      btn.addEventListener("click", () => triggerUsbConnect(dev.serial));
      li.append(meta, btn);
    } else {
      li.append(meta);
    }
    ul.appendChild(li);
  }
}

function renderVcamStatus(vcam) {
  const tag = $("vcam-state-tag");
  tag.classList.toggle("ok", Boolean(vcam.active));
  tag.textContent = vcam.active ? "Active" : "Standby";
  $("toggle-vcam").checked = Boolean(vcam.enabled);
  const detail = vcam.active
    ? `Streaming ${vcam.width}×${vcam.height} @ ${vcam.fps} fps to ${vcam.device} (${vcam.backend}).`
    : (vcam.error || vcam.setup_hint || "Virtual camera standby.");
  $("vcam-detail").textContent = detail;
  $("out-vcam-text").textContent = detail;
}

function renderAudioStatus(audio) {
  const sel = $("select-audio-device");
  const devs = audio.devices || [];
  if (sel.dataset.count !== String(devs.length)) {
    sel.dataset.count = String(devs.length);
    sel.textContent = "";
    if (!devs.length) {
      const opt = document.createElement("option");
      opt.value = "";
      opt.textContent = audio.library_installed ? "No output devices found" : "Install sounddevice for OS routing";
      sel.appendChild(opt);
    } else {
      for (const d of devs) {
        const opt = document.createElement("option");
        opt.value = String(d.index);
        opt.textContent = d.name;
        sel.appendChild(opt);
      }
    }
  }
  $("btn-audio-out").setAttribute("aria-pressed", String(Boolean(audio.output_active)));
  $("btn-audio-out").textContent = audio.output_active ? "Active" : "Route";
  $("audio-detail").textContent = audio.output_active
    ? `Routing phone mic to device #${audio.output_device} (${audio.sample_rate} Hz).`
    : (audio.error || "Select a virtual audio cable (VB-Cable, BlackHole, PulseAudio Null Sink) to use phone as a system microphone.");
}

function updateTelemetry(t) {
  if (!t) return;
  $("hud-source").textContent = t.source || "Idle";
  $("hud-transport").textContent = (t.transport || "—").toUpperCase();
  $("hud-res").textContent = `${t.width || 0}×${t.height || 0}`;
  $("hud-fps").textContent = Number(t.fps || 0).toFixed(1);
  $("hud-rtt").textContent = `${Math.round(Number(t.latency_ms || 0))} ms`;
  $("hud-mbps").textContent = `${Number(t.bitrate_mbps || 0).toFixed(2)} Mbps`;
  $("hud-dropped").textContent = String(t.frames_dropped || 0);
}

function updateAudioMeter(level) {
  if (!level) return;
  const dbfs = Number(level.dbfs ?? -60);
  const pct = Math.max(0, Math.min(100, ((dbfs + 60) / 60) * 100));
  const now = performance.now();
  if (pct >= peakHold || now - peakHoldAt > 1200) {
    peakHold = pct;
    peakHoldAt = now;
  }
  $("audio-meter-fill").style.inlineSize = `${pct.toFixed(1)}%`;
  $("audio-meter-peak").style.insetInlineStart = `${Math.min(99, peakHold).toFixed(1)}%`;
  $("audio-dbfs").textContent = `${dbfs.toFixed(1)} dB`;
  $("audio-meter-role").setAttribute("aria-valuenow", String(Math.round(dbfs)));
  $("audio-clip").hidden = !level.clipping;
}

function renderNetworkModal(net) {
  const ipSelect = $("select-lan-ip");
  const ips = net.lan_ips || [];
  if (ipSelect.dataset.sig !== ips.join(",")) {
    ipSelect.dataset.sig = ips.join(",");
    ipSelect.textContent = "";
    for (const ip of ips) {
      const opt = document.createElement("option");
      opt.value = ip;
      opt.textContent = ip;
      ipSelect.appendChild(opt);
    }
    selectedLanIp = net.primary_ip || ips[0] || "";
    ipSelect.value = selectedLanIp;
  }
  $("usb-url-hint").textContent = net.usb_url || "http://127.0.0.1:8765/phone?transport=usb";
  $("ios-cmd-hint").textContent = `iproxy -R ${net.http_port || 8765}:${net.http_port || 8765}`;
  $("link-android-apk").hidden = !net.android_apk_available;
  updateQrDisplay();
}

function updateQrDisplay() {
  if (!appState || !appState.network) return;
  const net = appState.network;
  if (qrMode === "usb") {
    $("pair-qr-img").src = `/api/qr.png?mode=usb&_=${Date.now()}`;
    $("pair-url-text").textContent = net.usb_url;
  } else {
    const match = (net.wifi_urls || []).find((x) => x.ip === selectedLanIp);
    const url = match ? match.url : net.wifi_url;
    $("pair-qr-img").src = `/api/qr.png?mode=wifi&ip=${encodeURIComponent(selectedLanIp)}&t=${encodeURIComponent(net.pairing_token || "")}`;
    $("pair-url-text").textContent = url;
  }
}

async function triggerUsbConnect(serial) {
  try {
    const res = await fetch("/api/usb/connect", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(serial ? { serial } : {}),
    });
    const data = await res.json();
    $("usb-status-msg").textContent = data.message || "";
    showToast(data.ok ? "USB tunnel ready" : `USB: ${data.message}`);
  } catch (err) {
    showToast(`USB error: ${err.message}`);
  }
}

function bindTabs() {
  const tabs = Array.from(document.querySelectorAll('[role="tab"]'));
  tabs.forEach((tab) => {
    tab.addEventListener("click", () => {
      tabs.forEach((t) => {
        const selected = t === tab;
        t.setAttribute("aria-selected", String(selected));
        $(t.getAttribute("aria-controls")).hidden = !selected;
      });
    });
    tab.addEventListener("keydown", (e) => {
      const idx = tabs.indexOf(tab);
      if (e.key === "ArrowRight") {
        tabs[(idx + 1) % tabs.length].click();
        tabs[(idx + 1) % tabs.length].focus();
      } else if (e.key === "ArrowLeft") {
        tabs[(idx - 1 + tabs.length) % tabs.length].click();
        tabs[(idx - 1 + tabs.length) % tabs.length].focus();
      }
    });
  });
}

function bindControls() {
  // Dialog open/close + Safari closedby fallback
  const pairDlg = $("dialog-pair");
  const outDlg = $("dialog-outputs");
  attachDialogLightDismiss(pairDlg);
  attachDialogLightDismiss(outDlg);

  $("btn-pair").addEventListener("click", () => { updateQrDisplay(); pairDlg.showModal(); });
  $("empty-pair-wifi").addEventListener("click", () => { qrMode = "wifi"; updateQrDisplay(); pairDlg.showModal(); });
  $("empty-usb-btn").addEventListener("click", () => { void triggerUsbConnect(); });
  $("empty-test-btn").addEventListener("click", () => sendWs({ type: "command", action: "toggle_test_pattern", enabled: true }));
  $("btn-outputs").addEventListener("click", () => outDlg.showModal());

  document.querySelectorAll("[data-close-dialog]").forEach((btn) => {
    btn.addEventListener("click", () => $(btn.dataset.closeDialog).close());
  });

  $("qr-mode-wifi").addEventListener("click", () => {
    qrMode = "wifi";
    $("qr-mode-wifi").setAttribute("aria-pressed", "true");
    $("qr-mode-usb").setAttribute("aria-pressed", "false");
    updateQrDisplay();
  });
  $("qr-mode-usb").addEventListener("click", () => {
    qrMode = "usb";
    $("qr-mode-wifi").setAttribute("aria-pressed", "false");
    $("qr-mode-usb").setAttribute("aria-pressed", "true");
    updateQrDisplay();
  });
  $("select-lan-ip").addEventListener("change", (e) => {
    selectedLanIp = e.target.value;
    updateQrDisplay();
  });
  $("btn-copy-pair-url").addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText($("pair-url-text").textContent);
      showToast("Pairing URL copied");
    } catch {
      showToast("Copy unavailable — select the URL manually");
    }
  });
  $("btn-rotate-token").addEventListener("click", async () => {
    await fetch("/api/token/rotate", { method: "POST" });
    showToast("Pairing token rotated");
  });

  $("btn-test-pattern").addEventListener("click", () => {
    const next = $("btn-test-pattern").getAttribute("aria-pressed") !== "true";
    sendWs({ type: "command", action: "toggle_test_pattern", enabled: next });
  });

  $("btn-usb-refresh").addEventListener("click", () => { void triggerUsbConnect(); });

  $("btn-snapshot").addEventListener("click", () => {
    const link = document.createElement("a");
    link.href = canvas.toDataURL("image/png");
    link.download = `phonecam-${Date.now()}.png`;
    link.click();
    showToast("Snapshot saved");
  });

  $("btn-record").addEventListener("click", () => {
    if (mediaRecorder && mediaRecorder.state === "recording") {
      mediaRecorder.stop();
      return;
    }
    try {
      const stream = canvas.captureStream(30);
      recordedChunks = [];
      mediaRecorder = new MediaRecorder(stream, { mimeType: "video/webm;codecs=vp9" });
    } catch {
      try {
        mediaRecorder = new MediaRecorder(canvas.captureStream(30));
      } catch (err) {
        showToast(`Recording unavailable: ${err.message}`);
        return;
      }
    }
    mediaRecorder.ondataavailable = (ev) => {
      if (ev.data.size > 0) recordedChunks.push(ev.data);
    };
    mediaRecorder.onstop = () => {
      const blob = new Blob(recordedChunks, { type: "video/webm" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = `phonecam-clip-${Date.now()}.webm`;
      a.click();
      URL.revokeObjectURL(url);
      $("btn-record").classList.remove("recording");
      $("btn-record").setAttribute("aria-pressed", "false");
      $("record-label").textContent = "Record";
      showToast("Recording saved (.webm)");
    };
    mediaRecorder.start();
    $("btn-record").classList.add("recording");
    $("btn-record").setAttribute("aria-pressed", "true");
    $("record-label").textContent = "Stop";
    showToast("Recording preview canvas…");
  });

  $("btn-theme").addEventListener("click", () => {
    const root = document.documentElement;
    const isLight = root.dataset.theme === "light" || (!root.dataset.theme && matchMedia("(prefers-color-scheme: light)").matches);
    root.dataset.theme = isLight ? "dark" : "light";
  });

  // Tap-to-focus on preview canvas
  canvas.addEventListener("click", (event) => {
    const rect = canvas.getBoundingClientRect();
    const x = Math.max(0, Math.min(1, (event.clientX - rect.left) / rect.width));
    const y = Math.max(0, Math.min(1, (event.clientY - rect.top) / rect.height));
    focusReticle.style.insetInlineStart = `${event.clientX - canvas.parentElement.getBoundingClientRect().left}px`;
    focusReticle.style.insetBlockStart = `${event.clientY - canvas.parentElement.getBoundingClientRect().top}px`;
    focusReticle.hidden = false;
    void focusReticle.offsetWidth;
    sendWs({ type: "focus", x: Number(x.toFixed(3)), y: Number(y.toFixed(3)) });
  });

  // Camera & image settings bindings
  $("btn-facing-env").addEventListener("click", () => patchSettings({ facing: "environment", camera_id: "" }));
  $("btn-facing-user").addEventListener("click", () => patchSettings({ facing: "user", camera_id: "" }));
  $("select-camera-id").addEventListener("change", (e) => patchSettings({ camera_id: e.target.value }));
  $("select-res").addEventListener("change", (e) => patchSettings({ resolution: e.target.value }));
  $("select-fps").addEventListener("change", (e) => patchSettings({ fps: Number(e.target.value) }));
  $("select-fit").addEventListener("change", (e) => patchSettings({ fit: e.target.value }));
  $("toggle-torch").addEventListener("change", (e) => patchSettings({ torch: e.target.checked }));
  $("toggle-mirror").addEventListener("change", (e) => patchSettings({ mirror: e.target.checked }));
  $("toggle-mic-stream").addEventListener("change", (e) => patchSettings({ mic_enabled: e.target.checked }));

  $("btn-mic-mute").addEventListener("click", () => {
    const nextMuted = $("btn-mic-mute").getAttribute("aria-pressed") !== "true";
    patchSettings({ mic_muted: nextMuted });
  });

  $("toggle-vcam").addEventListener("change", async (e) => {
    await fetch("/api/virtual-cam", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ enabled: e.target.checked }),
    });
  });

  $("btn-audio-out").addEventListener("click", async () => {
    const active = $("btn-audio-out").getAttribute("aria-pressed") === "true";
    const devVal = $("select-audio-device").value;
    await fetch("/api/audio", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        output_enabled: !active,
        output_device: devVal ? Number(devVal) : null,
      }),
    });
  });

  document.querySelectorAll(".rot-btn").forEach((btn) => {
    btn.addEventListener("click", () => patchSettings({ rotation: Number(btn.dataset.rot) }));
  });

  $("btn-reset-color").addEventListener("click", () => {
    patchSettings({ brightness: 1.0, contrast: 1.0, saturation: 1.0 });
  });

  const sliderMap = [
    ["slider-zoom", "zoom", "val-zoom", (v) => `${Number(v).toFixed(1)}×`],
    ["slider-exposure", "exposure", "val-exposure", (v) => `${Number(v) >= 0 ? "+" : ""}${Number(v).toFixed(1)} EV`],
    ["slider-quality", "quality", "val-quality", (v) => `${Math.round(Number(v))}%`],
    ["slider-brightness", "brightness", "val-brightness", (v) => `${Math.round(Number(v) * 100)}%`],
    ["slider-contrast", "contrast", "val-contrast", (v) => `${Math.round(Number(v) * 100)}%`],
    ["slider-saturation", "saturation", "val-saturation", (v) => `${Math.round(Number(v) * 100)}%`],
    ["slider-mic-gain", "mic_gain", "val-mic-gain", (v) => `${Math.round(Number(v) * 100)}%`],
  ];

  sliderMap.forEach(([id, key, outId, fmt]) => {
    const el = $(id);
    syncSliderVars(el);
    let timer = null;
    el.addEventListener("input", () => {
      syncSliderVars(el);
      const val = Number(el.value);
      if (outId) $(outId).textContent = fmt(val);
      el.setAttribute("aria-valuetext", fmt(val));
      clearTimeout(timer);
      timer = setTimeout(() => { void patchSettings({ [key]: val }); }, 60);
    });
  });
}

initSwitchFallbacks();
bindTabs();
bindControls();
connectStudioWs();
