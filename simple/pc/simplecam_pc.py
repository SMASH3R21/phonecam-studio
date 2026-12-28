"""SimpleCam PC — Plug-and-play phone webcam receiver for Windows, macOS, and Linux.

Double-click SimpleCam.exe:
  1. Opens the clean webcam window automatically.
  2. Broadcasts your PC on home Wi-Fi so the SimpleCam Android app finds it automatically.
  3. Automatically sets up USB tunneling (adb reverse) if an Android phone is plugged in.
  4. Sends video straight to your OS Virtual Camera (OBS Virtual Camera / UnityCapture / v4l2loopback).
"""

from __future__ import annotations

import argparse
import asyncio
import io
import json
import os
import platform
import shutil
import socket
import sys
import threading
import time
import webbrowser
from typing import Any

import numpy as np
from aiohttp import WSMsgType, web
from PIL import Image, ImageOps

HTTP_PORT = 8765
DISCOVERY_PORT = 47475

HTML_PAGE = r"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>SimpleCam</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; }
  body {
    margin: 0;
    min-height: 100vh;
    background: #0b0f16;
    color: #eef2f7;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    display: flex;
    flex-direction: column;
    align-items: center;
    padding: 20px;
    gap: 16px;
  }
  header {
    width: 100%;
    max-width: 960px;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
  }
  h1 { margin: 0; font-size: 22px; font-weight: 700; letter-spacing: -0.02em; }
  .pill {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    padding: 7px 14px;
    border-radius: 999px;
    font-size: 13px;
    font-weight: 600;
    background: #161d29;
    border: 1px solid #2b3648;
  }
  .dot { width: 9px; height: 9px; border-radius: 50%; background: #fbbf24; }
  .pill.live .dot { background: #34d399; }
  .stage {
    position: relative;
    width: 100%;
    max-width: 960px;
    aspect-ratio: 16 / 9;
    background: #05070a;
    border: 1px solid #263042;
    border-radius: 16px;
    overflow: hidden;
    display: grid;
    place-items: center;
  }
  img#preview {
    width: 100%;
    height: 100%;
    object-fit: contain;
    display: none;
  }
  .waiting {
    text-align: center;
    padding: 28px;
    max-width: 460px;
    line-height: 1.55;
  }
  .waiting h2 { margin: 0 0 10px; font-size: 20px; }
  .waiting ol { text-align: left; color: #cbd5e1; padding-left: 20px; margin: 12px 0; }
  .waiting li { margin-bottom: 6px; }
  .ip-box {
    display: inline-block;
    margin-top: 8px;
    padding: 6px 12px;
    border-radius: 8px;
    background: #161d29;
    border: 1px solid #334155;
    font-family: ui-monospace, monospace;
    font-size: 13px;
    color: #38bdf8;
  }
  .controls {
    width: 100%;
    max-width: 960px;
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    background: #111722;
    border: 1px solid #263042;
    border-radius: 14px;
    padding: 12px 16px;
  }
  .btns { display: flex; flex-wrap: wrap; gap: 8px; }
  button {
    padding: 9px 16px;
    border-radius: 10px;
    border: 1px solid #334155;
    background: #1d2636;
    color: #f1f5f9;
    font-size: 14px;
    font-weight: 600;
    cursor: pointer;
  }
  button:hover { background: #273449; }
  button.primary { background: #38bdf8; border-color: #38bdf8; color: #061826; }
  .vcam { font-size: 13px; color: #94a3b8; }
  .vcam strong { color: #e2e8f0; }
</style>
</head>
<body>
  <header>
    <h1>SimpleCam</h1>
    <div id="pill" class="pill"><span class="dot"></span><span id="status">Waiting for phone…</span></div>
  </header>

  <main class="stage">
    <img id="preview" alt="Live phone camera preview">
    <div id="waiting" class="waiting">
      <h2>Connect Your Phone in 2 Steps</h2>
      <ol>
        <li>Open <strong>SimpleCam</strong> on your Android phone (same Wi-Fi, or plugged in by USB).</li>
        <li>Tap <strong>Connect</strong> — your PC shows up automatically!</li>
      </ol>
      <div class="ip-box" id="ip-hint">This PC: loading…</div>
    </div>
  </main>

  <div class="controls">
    <div class="btns">
      <button class="primary" onclick="sendAction('flip')">Flip Camera</button>
      <button onclick="sendAction('rotate')">Rotate 90°</button>
      <button onclick="sendAction('mirror')">Mirror</button>
      <button onclick="savePhoto()">Take Photo</button>
    </div>
    <div class="vcam">Virtual Webcam: <strong id="vcam-status">Checking…</strong></div>
  </div>

<script>
let streamOpen = false;
let pcIp = "";

async function sendAction(action) {
  await fetch("/api/" + action, { method: "POST" });
}

function savePhoto() {
  const a = document.createElement("a");
  a.href = "/snapshot.jpg?t=" + Date.now();
  a.download = "simplecam-photo.jpg";
  a.click();
}

function ensureStream() {
  if (streamOpen) return;
  streamOpen = true;
  const img = document.getElementById("preview");
  img.src = "/stream.mjpg?t=" + Date.now();
  img.style.display = "block";
  document.getElementById("waiting").style.display = "none";
}

async function poll() {
  try {
    const r = await fetch("/api/status");
    const s = await r.json();
    pcIp = s.ip;
    document.getElementById("ip-hint").textContent = "This PC: " + s.pc_name + "  (" + s.ip + ")";
    const pill = document.getElementById("pill");
    const st = document.getElementById("status");
    if (s.connected) {
      pill.classList.add("live");
      st.textContent = s.phone_name + " · " + s.transport.toUpperCase() + " · " + s.fps + " fps";
      ensureStream();
    } else {
      pill.classList.remove("live");
      st.textContent = "Waiting for phone…";
      document.getElementById("preview").style.display = "none";
      document.getElementById("waiting").style.display = "block";
      streamOpen = false;
    }
    document.getElementById("vcam-status").textContent = s.vcam_text;
  } catch {}
  setTimeout(poll, 1000);
}
poll();
</script>
</body>
</html>
"""


def get_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            ip = s.getsockname()[0]
            if ip and not ip.startswith("127."):
                return ip
    except OSError:
        pass
    return "127.0.0.1"


class SimpleCamHub:
    def __init__(self, port: int = HTTP_PORT) -> None:
        self.port = port
        self.pc_name = socket.gethostname()
        self.ip = get_lan_ip()
        self.phone_ws: web.WebSocketResponse | None = None
        self.phone_name = "Phone"
        self.transport = "wifi"
        self.rotation = 0
        self.mirror = False
        self.latest_jpeg: bytes = b""
        self.frame_event = asyncio.Event()
        self.frame_times: list[float] = []
        self._stop = False
        self._vcam: Any = None
        self._vcam_lib: Any = None
        self._vcam_device = ""
        self._vcam_w = 1280
        self._vcam_h = 720
        try:
            import pyvirtualcam  # type: ignore

            self._vcam_lib = pyvirtualcam
        except ImportError:
            self._vcam_lib = None

    def try_start_vcam(self) -> None:
        if self._vcam is not None or self._vcam_lib is None:
            return
        try:
            self._vcam = self._vcam_lib.Camera(
                width=self._vcam_w,
                height=self._vcam_h,
                fps=30,
                fmt=self._vcam_lib.PixelFormat.RGB,
            )
            self._vcam_device = str(getattr(self._vcam, "device", "Virtual Camera"))
            print(f"[SimpleCam] Virtual camera ready: {self._vcam_device}", flush=True)
        except Exception:
            self._vcam = None

    def vcam_text(self) -> str:
        if self._vcam is not None:
            return f"ON ({self._vcam_device})"
        if self._vcam_lib is None:
            return "Preview window only (install OBS Studio for Zoom/Meet)"
        if "windows" in platform.system().lower():
            return "Open OBS → click 'Start Virtual Camera' once"
        return "Standby (start OBS Virtual Camera or v4l2loopback)"

    def fps(self) -> float:
        now = time.monotonic()
        self.frame_times = [t for t in self.frame_times if now - t <= 2.0]
        if len(self.frame_times) < 2:
            return 0.0
        span = self.frame_times[-1] - self.frame_times[0]
        return round((len(self.frame_times) - 1) / span, 1) if span > 0 else 0.0

    def process_frame(self, jpeg_bytes: bytes) -> None:
        if self.rotation or self.mirror or self._vcam is not None:
            try:
                with Image.open(io.BytesIO(jpeg_bytes)) as img:
                    img = img.convert("RGB")
                    if self.rotation:
                        img = img.rotate(-self.rotation, expand=True)
                    if self.mirror:
                        img = ImageOps.mirror(img)
                    if self._vcam is not None:
                        vimg = ImageOps.pad(img, (self._vcam_w, self._vcam_h), color=(0, 0, 0))
                        self._vcam.send(np.asarray(vimg, dtype=np.uint8))
                    if self.rotation or self.mirror:
                        buf = io.BytesIO()
                        img.save(buf, format="JPEG", quality=80)
                        jpeg_bytes = buf.getvalue()
            except Exception:
                pass
        self.latest_jpeg = jpeg_bytes
        self.frame_times.append(time.monotonic())
        self.frame_event.set()
        self.frame_event = asyncio.Event()

    def start_beacon_thread(self) -> None:
        def _loop() -> None:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            while not self._stop:
                self.ip = get_lan_ip()
                msg = f"SIMPLECAM|{self.pc_name}|{self.port}|{self.ip}".encode("utf-8")
                try:
                    sock.sendto(msg, ("255.255.255.255", DISCOVERY_PORT))
                except OSError:
                    pass
                time.sleep(1.0)
            sock.close()

        threading.Thread(target=_loop, daemon=True, name="udp-beacon").start()

    async def adb_watch_loop(self) -> None:
        adb = shutil.which("adb")
        if not adb:
            return
        seen: set[str] = set()
        while not self._stop:
            try:
                proc = await asyncio.create_subprocess_exec(
                    adb,
                    "devices",
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.DEVNULL,
                )
                out, _ = await asyncio.wait_for(proc.communicate(), timeout=3.0)
                current: set[str] = set()
                for line in out.decode(errors="ignore").splitlines()[1:]:
                    parts = line.split()
                    if len(parts) >= 2 and parts[1] == "device":
                        serial = parts[0]
                        current.add(serial)
                        if serial not in seen:
                            rev = await asyncio.create_subprocess_exec(
                                adb,
                                "-s",
                                serial,
                                "reverse",
                                f"tcp:{self.port}",
                                f"tcp:{self.port}",
                                stdout=asyncio.subprocess.DEVNULL,
                                stderr=asyncio.subprocess.DEVNULL,
                            )
                            await asyncio.wait_for(rev.communicate(), timeout=3.0)
                            print(f"[SimpleCam] USB phone ready: {serial}", flush=True)
                seen = current
            except Exception:
                pass
            await asyncio.sleep(3.0)

    def build_app(self) -> web.Application:
        app = web.Application(client_max_size=12 * 1024 * 1024)
        app.router.add_get("/", self.handle_index)
        app.router.add_get("/ping", self.handle_ping)
        app.router.add_get("/api/status", self.handle_status)
        app.router.add_post("/api/flip", self.handle_flip)
        app.router.add_post("/api/rotate", self.handle_rotate)
        app.router.add_post("/api/mirror", self.handle_mirror)
        app.router.add_get("/snapshot.jpg", self.handle_snapshot)
        app.router.add_get("/stream.mjpg", self.handle_mjpg)
        app.router.add_get("/ws", self.handle_ws)
        return app

    async def handle_index(self, _req: web.Request) -> web.Response:
        return web.Response(text=HTML_PAGE, content_type="text/html", charset="utf-8")

    async def handle_ping(self, _req: web.Request) -> web.Response:
        return web.json_response({"ok": True, "pc_name": self.pc_name, "port": self.port})

    async def handle_status(self, _req: web.Request) -> web.Response:
        if self._vcam is None:
            self.try_start_vcam()
        return web.json_response(
            {
                "pc_name": self.pc_name,
                "ip": self.ip,
                "port": self.port,
                "connected": self.phone_ws is not None and not self.phone_ws.closed,
                "phone_name": self.phone_name,
                "transport": self.transport,
                "fps": self.fps(),
                "rotation": self.rotation,
                "mirror": self.mirror,
                "vcam_text": self.vcam_text(),
            }
        )

    async def handle_flip(self, _req: web.Request) -> web.Response:
        if self.phone_ws and not self.phone_ws.closed:
            await self.phone_ws.send_str(json.dumps({"cmd": "flip"}))
        return web.json_response({"ok": True})

    async def handle_rotate(self, _req: web.Request) -> web.Response:
        self.rotation = (self.rotation + 90) % 360
        return web.json_response({"ok": True, "rotation": self.rotation})

    async def handle_mirror(self, _req: web.Request) -> web.Response:
        self.mirror = not self.mirror
        return web.json_response({"ok": True, "mirror": self.mirror})

    async def handle_snapshot(self, _req: web.Request) -> web.Response:
        if not self.latest_jpeg:
            img = Image.new("RGB", (640, 360), (15, 23, 42))
            buf = io.BytesIO()
            img.save(buf, format="JPEG")
            return web.Response(body=buf.getvalue(), content_type="image/jpeg")
        return web.Response(
            body=self.latest_jpeg,
            content_type="image/jpeg",
            headers={"Cache-Control": "no-store"},
        )

    async def handle_mjpg(self, req: web.Request) -> web.StreamResponse:
        boundary = "simplecam"
        resp = web.StreamResponse(
            headers={
                "Content-Type": f"multipart/x-mixed-replace; boundary={boundary}",
                "Cache-Control": "no-store",
            }
        )
        await resp.prepare(req)
        try:
            while True:
                if self.latest_jpeg:
                    frame = self.latest_jpeg
                    part = (
                        f"--{boundary}\r\n"
                        f"Content-Type: image/jpeg\r\n"
                        f"Content-Length: {len(frame)}\r\n\r\n"
                    ).encode() + frame + b"\r\n"
                    await resp.write(part)
                ev = self.frame_event
                try:
                    await asyncio.wait_for(ev.wait(), timeout=0.5)
                except asyncio.TimeoutError:
                    continue
        except (ConnectionResetError, asyncio.CancelledError, web.HTTPException):
            pass
        return resp

    async def handle_ws(self, req: web.Request) -> web.WebSocketResponse:
        ws = web.WebSocketResponse(heartbeat=15.0, max_msg_size=10 * 1024 * 1024)
        await ws.prepare(req)
        self.phone_ws = ws
        remote = req.remote or ""
        self.transport = "usb" if remote in ("127.0.0.1", "::1") else "wifi"
        print(f"[SimpleCam] Phone connected via {self.transport.upper()} ({remote})", flush=True)
        try:
            async for msg in ws:
                if msg.type == WSMsgType.BINARY and msg.data:
                    self.process_frame(msg.data)
                elif msg.type == WSMsgType.TEXT:
                    try:
                        data = json.loads(msg.data)
                        if data.get("type") == "hello":
                            self.phone_name = str(data.get("name") or "Android Phone")[:48]
                            if data.get("transport"):
                                self.transport = str(data["transport"])[:8]
                            print(f"[SimpleCam] Ready: {self.phone_name}", flush=True)
                    except json.JSONDecodeError:
                        pass
        finally:
            if self.phone_ws is ws:
                self.phone_ws = None
                self.frame_times.clear()
                print("[SimpleCam] Phone disconnected", flush=True)
        return ws


async def run_server(port: int, open_browser: bool) -> None:
    hub = SimpleCamHub(port=port)
    hub.try_start_vcam()
    hub.start_beacon_thread()
    adb_task = asyncio.create_task(hub.adb_watch_loop())

    runner = web.AppRunner(hub.build_app(), access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, "0.0.0.0", port)
    await site.start()

    url = f"http://127.0.0.1:{port}/"
    print("\n========================================")
    print("  SimpleCam is Running!")
    print("========================================")
    print(f"  PC Name : {hub.pc_name}")
    print(f"  PC IP   : {hub.ip}")
    print(f"  Window  : {url}")
    print("  Open SimpleCam on your phone & tap CONNECT.")
    print("  Keep this window open while using the camera.")
    print("========================================\n", flush=True)

    if open_browser:
        threading.Timer(0.6, lambda: webbrowser.open(url)).start()

    try:
        while True:
            await asyncio.sleep(3600)
    except (KeyboardInterrupt, asyncio.CancelledError):
        pass
    finally:
        hub._stop = True
        adb_task.cancel()
        await runner.cleanup()


def main() -> None:
    parser = argparse.ArgumentParser(description="SimpleCam PC Webcam Hub")
    parser.add_argument("--port", type=int, default=HTTP_PORT)
    parser.add_argument("--no-browser", action="store_true")
    args = parser.parse_args()
    asyncio.run(run_server(args.port, open_browser=not args.no_browser))


if __name__ == "__main__":
    main()
