"""Async aiohttp server for PhoneCam Studio (dual HTTP USB/local + HTTPS Wi-Fi LAN)."""

from __future__ import annotations

import asyncio
import ipaddress
import json
import logging
import mimetypes
import secrets
import time
from pathlib import Path
from typing import Any
from urllib.parse import urlencode

from aiohttp import WSMsgType, web

from .audio_bridge import AudioBridge
from .cert_manager import build_ssl_context, ensure_lan_certificates
from .config import RESOLUTION_PRESETS, ServerConfig
from .discovery import MdnsAdvertiser, detect_lan_ips, make_qr_png, make_qr_svg
from .protocol import MsgType, decode_packet, encode_packet
from .state import ConnectedPhone, HubState
from .usb_bridge import UsbBridge
from .virtual_cam import VirtualCamBridge, process_jpeg_frame, render_test_pattern

logger = logging.getLogger(__name__)


def _is_loopback_ip(ip_str: str | None) -> bool:
    if not ip_str:
        return False
    try:
        return ipaddress.ip_address(ip_str.split("%", 1)[0]).is_loopback
    except ValueError:
        return ip_str in ("localhost", "127.0.0.1", "::1")


def _find_default_apk(explicit: Path | None) -> Path | None:
    if explicit and explicit.exists():
        return explicit
    import sys
    exe_dir = Path(sys.executable).resolve().parent
    repo_root = Path(__file__).resolve().parent.parent.parent
    candidates = [
        exe_dir / "PhoneCamStudio-debug.apk",
        exe_dir.parent / "dist" / "PhoneCamStudio-debug.apk",
        Path.cwd() / "dist" / "PhoneCamStudio-debug.apk",
        Path.cwd() / "PhoneCamStudio-debug.apk",
        repo_root / "dist" / "PhoneCamStudio-debug.apk",
        repo_root / "android" / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk",
    ]
    for candidate in candidates:
        if candidate.exists():
            return candidate
    return None


class PhoneCamServer:
    """Coordinates HTTP/HTTPS listeners, WebSockets, USB watcher, virtual camera, and audio."""

    def __init__(self, config: ServerConfig) -> None:
        self.config = config
        self.state = HubState()
        self.lan_ips = detect_lan_ips()
        self.primary_ip = self.lan_ips[0]
        self.usb = UsbBridge(config.http_port, config.https_port)
        self.vcam = VirtualCamBridge(
            width=config.virtual_cam_width,
            height=config.virtual_cam_height,
            fps=config.virtual_cam_fps,
            device=config.virtual_cam_device,
            enabled=config.enable_virtual_cam,
        )
        self.audio = AudioBridge(
            sample_rate=config.audio_sample_rate,
            output_device=config.audio_output_device,
        )
        self.mdns = MdnsAdvertiser(config.http_port, config.https_port, self.lan_ips)
        self.ca_cert_path: Path | None = None
        self.server_cert_path: Path | None = None
        self.server_key_path: Path | None = None
        self._bg_tasks: list[asyncio.Task[None]] = []
        self._app = self._build_app()
        self._runners: list[web.AppRunner] = []
        self._sites: list[web.BaseSite] = []

    def phone_wifi_url(self, ip: str | None = None) -> str:
        host = ip or self.primary_ip
        scheme = "https" if (self.config.enable_https and self.server_cert_path) else "http"
        port = self.config.https_port if scheme == "https" else self.config.http_port
        query = urlencode({"transport": "wifi", "token": self.config.pairing_token})
        return f"{scheme}://{host}:{port}/phone?{query}"

    def phone_usb_url(self) -> str:
        return f"http://127.0.0.1:{self.config.http_port}/phone?transport=usb"

    def _build_state_payload(self) -> dict[str, Any]:
        apk_path = _find_default_apk(self.config.android_apk_path)
        return {
            "type": "state",
            "uptime_s": int(time.time() - self.state.started_at),
            "settings": dict(self.state.settings),
            "active_device_id": self.state.active_device_id,
            "test_pattern": self.state.test_pattern_enabled,
            "devices": [
                phone.to_dict(phone.device_id == self.state.active_device_id)
                for phone in self.state.phones.values()
            ],
            "telemetry": self.state.telemetry_dict(),
            "audio": self.audio.status_dict(),
            "audio_level": self.audio.level_dict(),
            "virtual_cam": self.vcam.status_dict(),
            "usb": self.usb.status_summary(),
            "network": {
                "lan_ips": self.lan_ips,
                "primary_ip": self.primary_ip,
                "http_port": self.config.http_port,
                "https_port": self.config.https_port,
                "https_enabled": bool(self.server_cert_path),
                "mdns_active": self.mdns.active,
                "require_token_lan": self.config.require_token_lan,
                "pairing_token": self.config.pairing_token,
                "wifi_url": self.phone_wifi_url(),
                "wifi_urls": [
                    {"ip": ip, "url": self.phone_wifi_url(ip)} for ip in self.lan_ips
                ],
                "usb_url": self.phone_usb_url(),
                "studio_url": f"http://127.0.0.1:{self.config.http_port}/",
                "viewer_url": f"http://127.0.0.1:{self.config.http_port}/viewer",
                "mjpeg_url": f"http://127.0.0.1:{self.config.http_port}/stream.mjpg",
                "snapshot_url": f"http://127.0.0.1:{self.config.http_port}/snapshot.jpg",
                "ca_cert_url": "/api/cert/ca.pem" if self.ca_cert_path else None,
                "android_apk_available": apk_path is not None,
                "android_apk_url": "/api/download/android-apk" if apk_path else None,
            },
        }

    async def _broadcast_studio_json(self, payload: dict[str, Any]) -> None:
        if not self.state.studio_clients:
            return
        raw = json.dumps(payload)
        dead: list[web.WebSocketResponse] = []
        for ws in list(self.state.studio_clients):
            try:
                await ws.send_str(raw)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.state.studio_clients.discard(ws)

    async def _broadcast_studio_frame(self, packet_bytes: bytes) -> None:
        if not self.state.studio_clients:
            return
        dead: list[web.WebSocketResponse] = []
        for ws in list(self.state.studio_clients):
            try:
                # Drop slow consumers gracefully rather than accumulating latency
                await asyncio.wait_for(ws.send_bytes(packet_bytes), timeout=0.05)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.state.studio_clients.discard(ws)

    async def _broadcast_audio(self, packet_bytes: bytes) -> None:
        if not self.state.audio_clients:
            return
        dead: list[web.WebSocketResponse] = []
        for ws in list(self.state.audio_clients):
            try:
                await asyncio.wait_for(ws.send_bytes(packet_bytes), timeout=0.05)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.state.audio_clients.discard(ws)

    async def _push_settings_to_phones(
        self, updated: dict[str, Any], target_device_id: str | None = None
    ) -> None:
        if not updated:
            return
        msg = json.dumps({"type": "settings", **updated})
        for phone in list(self.state.phones.values()):
            if target_device_id and phone.device_id != target_device_id:
                continue
            try:
                await phone.ws.send_str(msg)
            except Exception:
                pass

    def _build_app(self) -> web.Application:
        app = web.Application(client_max_size=16 * 1024 * 1024)
        app.router.add_get("/", self.handle_studio_index)
        app.router.add_get("/phone", self.handle_phone_index)
        app.router.add_get("/phone/", self.handle_phone_index)
        app.router.add_get("/viewer", self.handle_viewer_index)
        app.router.add_get("/viewer/", self.handle_viewer_index)

        # WebSockets
        app.router.add_get("/ws/phone", self.handle_ws_phone)
        app.router.add_get("/ws/studio", self.handle_ws_studio)
        app.router.add_get("/ws/audio", self.handle_ws_audio)

        # Media feeds
        app.router.add_get("/stream.mjpg", self.handle_mjpeg_stream)
        app.router.add_get("/snapshot.jpg", self.handle_snapshot)

        # REST API
        app.router.add_get("/api/status", self.handle_api_status)
        app.router.add_get("/api/qr.png", self.handle_api_qr_png)
        app.router.add_get("/api/qr.svg", self.handle_api_qr_svg)
        app.router.add_get("/api/cert/ca.pem", self.handle_api_ca_cert)
        app.router.add_get("/api/download/android-apk", self.handle_api_download_apk)
        app.router.add_post("/api/settings", self.handle_api_settings)
        app.router.add_post("/api/usb/connect", self.handle_api_usb_connect)
        app.router.add_post("/api/test-pattern", self.handle_api_test_pattern)
        app.router.add_post("/api/devices/select", self.handle_api_select_device)
        app.router.add_post("/api/token/rotate", self.handle_api_rotate_token)
        app.router.add_post("/api/virtual-cam", self.handle_api_virtual_cam)
        app.router.add_post("/api/audio", self.handle_api_audio)

        # Static web assets (shared, studio, phone, viewer)
        app.router.add_static("/assets/", path=str(self.config.web_dir), show_index=False)
        return app

    def _serve_html(self, rel_path: str) -> web.Response:
        target = self.config.web_dir / rel_path
        if not target.exists():
            raise web.HTTPNotFound(text=f"Missing frontend asset: {rel_path}")
        return web.Response(
            text=target.read_text(encoding="utf-8"),
            content_type="text/html",
            charset="utf-8",
            headers={"Cache-Control": "no-store"},
        )

    async def handle_studio_index(self, _request: web.Request) -> web.Response:
        return self._serve_html("studio/index.html")

    async def handle_phone_index(self, _request: web.Request) -> web.Response:
        return self._serve_html("phone/index.html")

    async def handle_viewer_index(self, _request: web.Request) -> web.Response:
        return self._serve_html("viewer/index.html")

    async def handle_api_status(self, _request: web.Request) -> web.Response:
        return web.json_response(self._build_state_payload())

    async def handle_api_qr_png(self, request: web.Request) -> web.Response:
        mode = request.query.get("mode", "wifi")
        ip = request.query.get("ip")
        url = self.phone_usb_url() if mode == "usb" else self.phone_wifi_url(ip)
        png = make_qr_png(url, box_size=9)
        return web.Response(body=png, content_type="image/png", headers={"Cache-Control": "no-store"})

    async def handle_api_qr_svg(self, request: web.Request) -> web.Response:
        mode = request.query.get("mode", "wifi")
        ip = request.query.get("ip")
        url = self.phone_usb_url() if mode == "usb" else self.phone_wifi_url(ip)
        svg = make_qr_svg(url)
        return web.Response(text=svg, content_type="image/svg+xml", headers={"Cache-Control": "no-store"})

    async def handle_api_ca_cert(self, _request: web.Request) -> web.Response:
        if not self.ca_cert_path or not self.ca_cert_path.exists():
            raise web.HTTPNotFound(text="No local CA certificate generated.")
        return web.Response(
            body=self.ca_cert_path.read_bytes(),
            content_type="application/x-pem-file",
            headers={
                "Content-Disposition": 'attachment; filename="phonecam-studio-ca.pem"',
                "Cache-Control": "no-store",
            },
        )

    async def handle_api_download_apk(self, _request: web.Request) -> web.FileResponse:
        apk_path = _find_default_apk(self.config.android_apk_path)
        if not apk_path:
            raise web.HTTPNotFound(text="Android APK not built yet.")
        return web.FileResponse(
            path=apk_path,
            headers={
                "Content-Type": mimetypes.guess_type(str(apk_path))[0]
                or "application/vnd.android.package-archive",
                "Content-Disposition": 'attachment; filename="PhoneCamStudio-debug.apk"',
            },
        )

    async def _apply_settings_update(self, body: dict[str, Any]) -> dict[str, Any]:
        target = body.pop("target_device_id", None)
        updated = self.state.update_settings(body)
        if "mic_muted" in updated:
            self.audio.muted = bool(updated["mic_muted"])
        if "mic_gain" in updated:
            self.audio.gain = float(updated["mic_gain"])
        if "resolution" in updated or "fps" in updated:
            w, h = RESOLUTION_PRESETS.get(self.state.settings["resolution"], (1280, 720))
            fps = int(self.state.settings["fps"])
            self.vcam.reconfigure(w, h, fps, self.vcam.enabled)
        await self._push_settings_to_phones(updated, target_device_id=target)
        await self._broadcast_studio_json(self._build_state_payload())
        return updated

    async def handle_api_settings(self, request: web.Request) -> web.Response:
        body = await request.json()
        if not isinstance(body, dict):
            raise web.HTTPBadRequest(text="Expected JSON object")
        updated = await self._apply_settings_update(body)
        return web.json_response({"ok": True, "updated": updated, "settings": self.state.settings})

    async def handle_api_usb_connect(self, request: web.Request) -> web.Response:
        serial = None
        if request.can_read_body:
            try:
                body = await request.json()
                serial = body.get("serial")
            except Exception:
                pass
        ok, message = await self.usb.setup_android_reverse(serial=serial)
        await self.usb.scan_once()
        await self._broadcast_studio_json(self._build_state_payload())
        return web.json_response({"ok": ok, "message": message, "usb": self.usb.status_summary()})

    async def handle_api_test_pattern(self, request: web.Request) -> web.Response:
        body = await request.json() if request.can_read_body else {}
        enabled = bool(body.get("enabled", not self.state.test_pattern_enabled))
        self.state.test_pattern_enabled = enabled
        await self._broadcast_studio_json(self._build_state_payload())
        return web.json_response({"ok": True, "test_pattern": enabled})

    async def handle_api_select_device(self, request: web.Request) -> web.Response:
        body = await request.json()
        device_id = body.get("device_id")
        if device_id and device_id in self.state.phones:
            self.state.active_device_id = device_id
            self.state.test_pattern_enabled = False
            await self._broadcast_studio_json(self._build_state_payload())
            return web.json_response({"ok": True, "active_device_id": device_id})
        return web.json_response({"ok": False, "error": "Device not found"}, status=404)

    async def handle_api_rotate_token(self, _request: web.Request) -> web.Response:
        new_token = self.config.rotate_token()
        await self._broadcast_studio_json(self._build_state_payload())
        return web.json_response(
            {"ok": True, "pairing_token": new_token, "wifi_url": self.phone_wifi_url()}
        )

    async def handle_api_virtual_cam(self, request: web.Request) -> web.Response:
        body = await request.json()
        enabled = bool(body.get("enabled", self.vcam.enabled))
        w, h = RESOLUTION_PRESETS.get(self.state.settings["resolution"], (1280, 720))
        fps = int(self.state.settings["fps"])
        active = self.vcam.reconfigure(w, h, fps, enabled)
        await self._broadcast_studio_json(self._build_state_payload())
        return web.json_response({"ok": True, "active": active, "virtual_cam": self.vcam.status_dict()})

    async def handle_api_audio(self, request: web.Request) -> web.Response:
        body = await request.json()
        if "muted" in body:
            self.audio.muted = bool(body["muted"])
            self.state.settings["mic_muted"] = self.audio.muted
        if "gain" in body:
            self.audio.gain = max(0.0, min(3.0, float(body["gain"])))
            self.state.settings["mic_gain"] = self.audio.gain
        if "output_enabled" in body:
            if body["output_enabled"]:
                self.audio.start_output(device=body.get("output_device"))
            else:
                self.audio.stop_output()
        await self._broadcast_studio_json(self._build_state_payload())
        return web.json_response({"ok": True, "audio": self.audio.status_dict()})

    async def handle_snapshot(self, _request: web.Request) -> web.Response:
        if not self.state.latest_jpeg:
            jpeg_bytes, _ = render_test_pattern(640, 360, 0)
            return web.Response(
                body=jpeg_bytes,
                content_type="image/jpeg",
                headers={"Cache-Control": "no-store"},
            )
        return web.Response(
            body=self.state.latest_jpeg,
            content_type="image/jpeg",
            headers={"Cache-Control": "no-store"},
        )

    async def handle_mjpeg_stream(self, request: web.Request) -> web.StreamResponse:
        boundary = "phonecamframe"
        resp = web.StreamResponse(
            status=200,
            reason="OK",
            headers={
                "Content-Type": f"multipart/x-mixed-replace; boundary={boundary}",
                "Cache-Control": "no-store, no-cache, must-revalidate",
                "Pragma": "no-cache",
            },
        )
        await resp.prepare(request)
        try:
            if self.state.latest_jpeg:
                frame = self.state.latest_jpeg
                part = (
                    f"--{boundary}\r\n"
                    f"Content-Type: image/jpeg\r\n"
                    f"Content-Length: {len(frame)}\r\n\r\n"
                ).encode() + frame + b"\r\n"
                await resp.write(part)
            while True:
                ev = self.state.frame_event
                try:
                    await asyncio.wait_for(ev.wait(), timeout=1.0)
                except asyncio.TimeoutError:
                    if not self.state.latest_jpeg:
                        continue
                frame = self.state.latest_jpeg
                if not frame:
                    continue
                part = (
                    f"--{boundary}\r\n"
                    f"Content-Type: image/jpeg\r\n"
                    f"Content-Length: {len(frame)}\r\n\r\n"
                ).encode() + frame + b"\r\n"
                await resp.write(part)
        except (ConnectionResetError, asyncio.CancelledError, web.HTTPException):
            pass
        return resp

    async def handle_ws_audio(self, request: web.Request) -> web.WebSocketResponse:
        ws = web.WebSocketResponse(heartbeat=20.0)
        await ws.prepare(request)
        self.state.audio_clients.add(ws)
        try:
            async for _msg in ws:
                pass
        finally:
            self.state.audio_clients.discard(ws)
        return ws

    async def handle_ws_studio(self, request: web.Request) -> web.WebSocketResponse:
        ws = web.WebSocketResponse(heartbeat=20.0)
        await ws.prepare(request)
        self.state.studio_clients.add(ws)
        await ws.send_str(json.dumps(self._build_state_payload()))
        if self.state.latest_jpeg:
            pkt = encode_packet(
                MsgType.VIDEO_JPEG,
                self.state.latest_seq,
                int(time.time() * 1000),
                self.state.latest_jpeg,
                param1=self.state.latest_width,
                param2=self.state.latest_height,
            )
            try:
                await ws.send_bytes(pkt)
            except Exception:
                pass
        try:
            async for msg in ws:
                if msg.type != WSMsgType.TEXT:
                    continue
                try:
                    data = json.loads(msg.data)
                except json.JSONDecodeError:
                    continue
                mtype = data.get("type")
                if mtype == "settings":
                    data.pop("type", None)
                    await self._apply_settings_update(data)
                elif mtype == "focus":
                    active = self.state.active_phone
                    if active:
                        await active.ws.send_str(json.dumps(data))
                elif mtype == "command":
                    await self._handle_studio_command(data)
        finally:
            self.state.studio_clients.discard(ws)
        return ws

    async def _handle_studio_command(self, data: dict[str, Any]) -> None:
        action = data.get("action")
        if action == "select_device":
            dev_id = data.get("device_id")
            if dev_id in self.state.phones:
                self.state.active_device_id = dev_id
                self.state.test_pattern_enabled = False
        elif action == "disconnect_device":
            dev_id = data.get("device_id")
            phone = self.state.phones.get(dev_id) if dev_id else None
            if phone:
                await phone.ws.close(message=b"Disconnected from Studio")
        elif action == "toggle_test_pattern":
            self.state.test_pattern_enabled = bool(
                data.get("enabled", not self.state.test_pattern_enabled)
            )
        elif action == "usb_connect":
            await self.usb.setup_android_reverse(serial=data.get("serial"))
            await self.usb.scan_once()
        elif action == "rotate_token":
            self.config.rotate_token()
        await self._broadcast_studio_json(self._build_state_payload())

    async def handle_ws_phone(self, request: web.Request) -> web.WebSocketResponse:
        remote_ip = request.remote or ""
        is_local = _is_loopback_ip(remote_ip)
        provided_token = request.query.get("token", "")

        ws = web.WebSocketResponse(heartbeat=15.0, max_msg_size=12 * 1024 * 1024)
        await ws.prepare(request)

        if (
            self.config.require_token_lan
            and not is_local
            and not secrets.compare_digest(provided_token, self.config.pairing_token)
        ):
            await ws.send_str(
                json.dumps(
                    {
                        "type": "error",
                        "code": "unauthorized",
                        "message": "Invalid or missing pairing token. Re-scan the QR code on your desktop.",
                    }
                )
            )
            await ws.close(code=4401, message=b"Unauthorized")
            return ws

        temp_id = f"phone-{secrets.token_hex(4)}"
        transport = "usb" if is_local else request.query.get("transport", "wifi")
        phone = ConnectedPhone(
            device_id=temp_id,
            name="Phone Camera",
            platform="web",
            transport=transport,
            remote_ip=remote_ip,
            ws=ws,
        )
        self.state.register_phone(phone)
        await self._broadcast_studio_json(self._build_state_payload())

        try:
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    await self._handle_phone_text(phone, msg.data)
                elif msg.type == WSMsgType.BINARY:
                    await self._handle_phone_binary(phone, msg.data)
                elif msg.type == WSMsgType.ERROR:
                    break
        finally:
            self.state.unregister_phone(phone.device_id)
            await self._broadcast_studio_json(self._build_state_payload())
        return ws

    async def _handle_phone_text(self, phone: ConnectedPhone, raw: str) -> None:
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            return
        mtype = data.get("type")
        if mtype == "hello":
            old_id = phone.device_id
            new_id = str(data.get("device_id") or old_id)[:64]
            if new_id != old_id:
                was_active = self.state.active_device_id == old_id
                self.state.phones.pop(old_id, None)
                phone.device_id = new_id
                self.state.phones[new_id] = phone
                if was_active:
                    self.state.active_device_id = new_id
            phone.name = str(data.get("name") or phone.name)[:64]
            phone.platform = str(data.get("platform") or phone.platform)[:32]
            if not _is_loopback_ip(phone.remote_ip):
                phone.transport = str(data.get("transport") or "wifi")[:16]
            else:
                phone.transport = "usb"
            phone.app_version = str(data.get("app_version") or "1.0.0")[:24]
            caps = data.get("capabilities")
            if isinstance(caps, dict):
                phone.capabilities = caps
            await phone.ws.send_str(
                json.dumps(
                    {
                        "type": "welcome",
                        "device_id": phone.device_id,
                        "server_ts_ms": int(time.time() * 1000),
                        "active": phone.device_id == self.state.active_device_id,
                        "settings": dict(self.state.settings),
                    }
                )
            )
            await self._broadcast_studio_json(self._build_state_payload())
        elif mtype == "ping":
            await phone.ws.send_str(
                json.dumps(
                    {
                        "type": "pong",
                        "client_ts_ms": data.get("client_ts_ms", 0),
                        "server_ts_ms": int(time.time() * 1000),
                    }
                )
            )
        elif mtype == "pong":
            sent = float(data.get("server_ts_ms", 0))
            if sent > 0:
                rtt = max(0.0, (time.time() * 1000.0) - sent)
                phone.rtt_ms = rtt if phone.rtt_ms == 0 else (phone.rtt_ms * 0.7 + rtt * 0.3)
        elif mtype == "capabilities" and isinstance(data.get("capabilities"), dict):
            phone.capabilities = data["capabilities"]
            await self._broadcast_studio_json(self._build_state_payload())

    async def _handle_phone_binary(self, phone: ConnectedPhone, raw: bytes) -> None:
        try:
            packet = decode_packet(raw)
        except ValueError as exc:
            logger.debug("Dropped malformed packet from %s: %s", phone.device_id, exc)
            return

        if packet.msg_type == MsgType.VIDEO_JPEG:
            phone.record_frame(packet.seq, len(packet.payload), packet.width, packet.height)
            if phone.device_id != self.state.active_device_id:
                return
            if self.state.test_pattern_enabled:
                self.state.test_pattern_enabled = False
            s = self.state.settings
            need_rgb = self.vcam.is_running
            target_size = (self.vcam.width, self.vcam.height) if need_rgb else None
            out_jpeg, rgb_arr, pw, ph = process_jpeg_frame(
                packet.payload,
                rotation=int(s["rotation"]),
                mirror=bool(s["mirror"]),
                zoom=float(s["zoom"]),
                brightness=float(s["brightness"]),
                contrast=float(s["contrast"]),
                saturation=float(s["saturation"]),
                target_size=target_size,
                fit=str(s["fit"]),
                jpeg_quality=int(s["quality"]),
                need_rgb=need_rgb,
            )
            fw = pw or packet.width
            fh = ph or packet.height
            self.state.set_latest_frame(out_jpeg, fw, fh)
            if rgb_arr is not None:
                self.vcam.send_rgb(rgb_arr)
            studio_pkt = encode_packet(
                MsgType.VIDEO_JPEG,
                packet.seq,
                packet.timestamp_ms,
                out_jpeg,
                flags=packet.flags,
                param1=fw,
                param2=fh,
                param3=0,
            )
            await self._broadcast_studio_frame(studio_pkt)
        elif packet.msg_type == MsgType.AUDIO_PCM16:
            if phone.device_id != self.state.active_device_id:
                return
            processed = self.audio.ingest_pcm16(
                packet.payload, sample_rate=packet.sample_rate_hz or 16000
            )
            if processed and self.state.audio_clients:
                out_pkt = encode_packet(
                    MsgType.AUDIO_PCM16,
                    packet.seq,
                    packet.timestamp_ms,
                    processed,
                    param1=packet.sample_rate_hz or 16000,
                    param2=1,
                    param3=len(processed) // 2,
                )
                await self._broadcast_audio(out_pkt)

    async def _telemetry_loop(self) -> None:
        while True:
            await asyncio.sleep(0.5)
            # Ping phones periodically so latency RTT stays fresh
            now_ms = int(time.time() * 1000)
            for phone in list(self.state.phones.values()):
                try:
                    await phone.ws.send_str(json.dumps({"type": "ping", "server_ts_ms": now_ms}))
                except Exception:
                    pass
            await self._broadcast_studio_json(
                {
                    "type": "telemetry",
                    "telemetry": self.state.telemetry_dict(),
                    "audio_level": self.audio.level_dict(),
                    "devices": [
                        p.to_dict(p.device_id == self.state.active_device_id)
                        for p in self.state.phones.values()
                    ],
                    "usb": self.usb.status_summary(),
                    "virtual_cam": self.vcam.status_dict(),
                }
            )

    async def _test_pattern_loop(self) -> None:
        tick = 0
        while True:
            if self.state.test_pattern_enabled:
                w, h = RESOLUTION_PRESETS.get(self.state.settings["resolution"], (1280, 720))
                fps = max(5, min(30, int(self.state.settings["fps"])))
                jpeg_bytes, rgb = render_test_pattern(w, h, tick)
                self.state.set_latest_frame(jpeg_bytes, w, h)
                if self.vcam.is_running:
                    self.vcam.send_rgb(rgb)
                pkt = encode_packet(
                    MsgType.VIDEO_JPEG,
                    tick,
                    int(time.time() * 1000),
                    jpeg_bytes,
                    param1=w,
                    param2=h,
                )
                await self._broadcast_studio_frame(pkt)
                tick += 1
                await asyncio.sleep(1.0 / fps)
            else:
                await asyncio.sleep(0.15)

    async def start(self) -> None:
        """Bind HTTP (+ optional HTTPS), start USB watcher, mDNS, virtual cam, and loops."""
        runner = web.AppRunner(self._app, access_log=None)
        await runner.setup()
        self._runners.append(runner)

        http_site = web.TCPSite(runner, host=self.config.host, port=self.config.http_port)
        await http_site.start()
        self._sites.append(http_site)
        logger.info("HTTP server listening on http://%s:%d", self.config.host, self.config.http_port)

        if self.config.enable_https:
            try:
                self.ca_cert_path, self.server_cert_path, self.server_key_path = (
                    ensure_lan_certificates(self.config.certs_dir, self.lan_ips)
                )
                ssl_ctx = build_ssl_context(self.server_cert_path, self.server_key_path)
                https_site = web.TCPSite(
                    runner, host=self.config.host, port=self.config.https_port, ssl_context=ssl_ctx
                )
                await https_site.start()
                self._sites.append(https_site)
                logger.info(
                    "HTTPS server listening on https://%s:%d",
                    self.config.host,
                    self.config.https_port,
                )
            except Exception as exc:
                logger.warning("HTTPS listener unavailable, falling back to HTTP only: %s", exc)
                self.server_cert_path = None

        if self.config.enable_mdns:
            self.mdns.start()

        if self.config.enable_adb_watch:
            self.usb.start()

        if self.config.enable_virtual_cam:
            self.vcam.start()

        self._bg_tasks = [
            asyncio.create_task(self._telemetry_loop(), name="telemetry-loop"),
            asyncio.create_task(self._test_pattern_loop(), name="test-pattern-loop"),
        ]

    async def stop(self) -> None:
        for task in self._bg_tasks:
            task.cancel()
            try:
                await task
            except asyncio.CancelledError:
                pass
        self._bg_tasks.clear()
        await self.usb.stop()
        self.mdns.stop()
        self.vcam.stop()
        self.audio.stop_output()
        for runner in self._runners:
            await runner.cleanup()
        self._runners.clear()
        self._sites.clear()
