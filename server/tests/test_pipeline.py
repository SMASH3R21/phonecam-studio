"""End-to-end automated verification suite for PhoneCam Studio."""

from __future__ import annotations

import asyncio
import io
import json
import math
import struct
import tempfile
import time
from pathlib import Path

import numpy as np
import pytest
from aiohttp import WSMsgType, web
from aiohttp.test_utils import TestClient, TestServer
from PIL import Image

from phonecam_server.app import PhoneCamServer
from phonecam_server.cert_manager import ensure_lan_certificates
from phonecam_server.config import ServerConfig
from phonecam_server.discovery import make_qr_png, make_qr_svg
from phonecam_server.protocol import FrameFlags, MsgType, decode_packet, encode_packet
from phonecam_server.usb_bridge import parse_adb_devices_output, parse_idevice_list_output
from phonecam_server.virtual_cam import process_jpeg_frame, render_test_pattern


def _make_sample_jpeg(width: int = 320, height: int = 180, color: tuple[int, int, int] = (40, 140, 220)) -> bytes:
    img = Image.new("RGB", (width, height), color)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=85)
    return buf.getvalue()


def test_binary_protocol_roundtrip() -> None:
    payload = b"\xff\xd8\xff\xe0testjpeg"
    raw = encode_packet(
        MsgType.VIDEO_JPEG,
        seq=42,
        timestamp_ms=1700000000123,
        payload=payload,
        flags=FrameFlags.REAR_CAMERA | FrameFlags.PRIORITY,
        param1=1280,
        param2=720,
        param3=90,
    )
    assert len(raw) == 24 + len(payload)
    pkt = decode_packet(raw)
    assert pkt.msg_type == MsgType.VIDEO_JPEG
    assert pkt.seq == 42
    assert pkt.timestamp_ms == 1700000000123
    assert pkt.flags == (FrameFlags.REAR_CAMERA | FrameFlags.PRIORITY)
    assert pkt.width == 1280
    assert pkt.height == 720
    assert pkt.rotation_deg == 90
    assert pkt.payload == payload


def test_binary_protocol_rejects_bad_magic() -> None:
    with pytest.raises(ValueError):
        decode_packet(b"BAD" + b"\x00" * 30)


def test_usb_parsers() -> None:
    adb_out = (
        "List of devices attached\n"
        "R5CT12345AB\tdevice usb:1-1 product:dm3q model:SM_S918B device:dm3q\n"
        "emulator-5554\tunauthorized transport_id:2\n"
    )
    devs = parse_adb_devices_output(adb_out)
    assert len(devs) == 2
    assert devs[0].model == "SM S918B"
    assert devs[0].state == "device"
    assert devs[1].state == "unauthorized"

    ios_out = "00008110-001234567890001E\n"
    ios = parse_idevice_list_output(ios_out)
    assert len(ios) == 1
    assert ios[0].platform == "ios"


def test_cert_generation_and_qr() -> None:
    with tempfile.TemporaryDirectory() as tmp:
        ca, cert, key = ensure_lan_certificates(Path(tmp), ["192.168.1.42", "10.0.0.5"])
        assert ca.exists() and cert.exists() and key.exists()
        # Re-run reuses leaf cert
        ca2, cert2, key2 = ensure_lan_certificates(Path(tmp), ["192.168.1.42", "10.0.0.5"])
        assert (ca, cert, key) == (ca2, cert2, key2)

    png = make_qr_png("https://192.168.1.42:8766/phone?token=abc")
    assert png.startswith(b"\x89PNG")
    svg = make_qr_svg("http://127.0.0.1:8765/phone?transport=usb")
    assert "<svg" in svg


def test_frame_transforms_and_test_pattern() -> None:
    jpeg, rgb = render_test_pattern(640, 360, 7)
    assert jpeg.startswith(b"\xff\xd8")
    assert rgb.shape == (360, 640, 3)

    # Fast-path untouched
    out_same, arr_none, _, _ = process_jpeg_frame(jpeg)
    assert out_same is jpeg and arr_none is None

    # Rotation + mirror + zoom + target size + RGB output
    out_tx, arr_tx, w, h = process_jpeg_frame(
        jpeg,
        rotation=90,
        mirror=True,
        zoom=1.5,
        brightness=1.1,
        contrast=1.1,
        saturation=0.9,
        target_size=(320, 180),
        fit="cover",
        need_rgb=True,
    )
    assert out_tx.startswith(b"\xff\xd8")
    assert (w, h) == (320, 180)
    assert arr_tx is not None and arr_tx.shape == (180, 320, 3)


def test_server_end_to_end_pipeline() -> None:
    async def _run() -> None:
        with tempfile.TemporaryDirectory() as tmp:
            cfg = ServerConfig(
                enable_https=False,
                enable_mdns=False,
                enable_adb_watch=False,
                enable_virtual_cam=False,
                require_token_lan=True,
                data_dir=Path(tmp),
            )
            srv = PhoneCamServer(cfg)
            async with TestClient(TestServer(srv._app)) as client:
                # 1. Pages load cleanly
                for path in ("/", "/phone", "/viewer", "/api/status", "/api/qr.png", "/api/qr.svg"):
                    resp = await client.get(path)
                    assert resp.status == 200, f"{path} returned {resp.status}"

                # 2. Studio dashboard WS connects and receives initial state
                studio_ws = await client.ws_connect("/ws/studio")
                init_msg = await studio_ws.receive_json(timeout=3)
                assert init_msg["type"] == "state"

                # 3. Phone connects via USB (loopback bypasses token)
                phone_ws = await client.ws_connect("/ws/phone?transport=usb")
                await phone_ws.send_json(
                    {
                        "type": "hello",
                        "device_id": "test-phone-1",
                        "name": "Pixel 9 Test",
                        "platform": "android-native",
                        "transport": "usb",
                        "capabilities": {"torch": True, "zoom": True, "mic": True},
                    }
                )
                welcome = await phone_ws.receive_json(timeout=3)
                assert welcome["type"] == "welcome"
                assert welcome["active"] is True

                # 4. Studio sends camera settings change -> phone receives it
                resp = await client.post("/api/settings", json={"zoom": 2.0, "torch": True, "resolution": "1080p"})
                assert resp.status == 200
                settings_msg = None
                for _ in range(5):
                    m = await phone_ws.receive_json(timeout=3)
                    if m.get("type") == "settings":
                        settings_msg = m
                        break
                assert settings_msg is not None
                assert settings_msg["zoom"] == 2.0
                assert settings_msg["torch"] is True
                assert settings_msg["resolution"] == "1080p"

                # 5. Phone sends binary JPEG video frame -> studio receives transformed frame & snapshot works
                sample_jpg = _make_sample_jpeg(320, 180, (24, 180, 220))
                vid_pkt = encode_packet(
                    MsgType.VIDEO_JPEG,
                    seq=1,
                    timestamp_ms=int(time.time() * 1000),
                    payload=sample_jpg,
                    param1=320,
                    param2=180,
                )
                await phone_ws.send_bytes(vid_pkt)

                received_video = False
                for _ in range(8):
                    msg = await studio_ws.receive(timeout=3)
                    if msg.type == WSMsgType.BINARY:
                        pkt = decode_packet(msg.data)
                        if pkt.msg_type == MsgType.VIDEO_JPEG and pkt.payload.startswith(b"\xff\xd8"):
                            received_video = True
                            break
                assert received_video, "Studio did not receive video frame from phone"

                snap = await client.get("/snapshot.jpg")
                assert snap.status == 200
                snap_bytes = await snap.read()
                assert snap_bytes.startswith(b"\xff\xd8")

                # 6. Phone sends 16kHz PCM16 sine wave -> AudioBridge updates dBFS & relays to /ws/audio
                audio_ws = await client.ws_connect("/ws/audio")
                samples = [int(16000 * math.sin(2 * math.pi * 440 * i / 16000)) for i in range(640)]
                pcm = struct.pack(f"<{len(samples)}h", *samples)
                aud_pkt = encode_packet(
                    MsgType.AUDIO_PCM16,
                    seq=1,
                    timestamp_ms=int(time.time() * 1000),
                    payload=pcm,
                    param1=16000,
                    param2=1,
                    param3=len(samples),
                )
                await phone_ws.send_bytes(aud_pkt)
                relayed = await audio_ws.receive_bytes(timeout=3)
                relayed_pkt = decode_packet(relayed)
                assert relayed_pkt.msg_type == MsgType.AUDIO_PCM16
                assert srv.audio.level_dict()["dbfs"] > -20.0

                # 7. Test focus dispatch studio -> phone
                await studio_ws.send_json({"type": "focus", "x": 0.35, "y": 0.65})
                focus_msg = None
                for _ in range(5):
                    m = await phone_ws.receive_json(timeout=3)
                    if m.get("type") == "focus":
                        focus_msg = m
                        break
                assert focus_msg == {"type": "focus", "x": 0.35, "y": 0.65}

                # 8. Test token rotation endpoint
                r_tok = await client.post("/api/token/rotate")
                assert r_tok.status == 200
                tok_data = await r_tok.json()
                assert tok_data["pairing_token"] == cfg.pairing_token

                await audio_ws.close()
                await phone_ws.close()
                await studio_ws.close()

    asyncio.run(_run())
