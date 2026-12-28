"""Shared runtime state, device registry, and live telemetry tracker."""

from __future__ import annotations

import asyncio
import time
from collections import deque
from dataclasses import dataclass, field
from typing import Any

from aiohttp import web


DEFAULT_SETTINGS: dict[str, Any] = {
    "resolution": "720p",
    "fps": 30,
    "quality": 80,
    "facing": "environment",
    "camera_id": "",
    "zoom": 1.0,
    "torch": False,
    "exposure": 0.0,
    "mirror": False,
    "rotation": 0,
    "brightness": 1.0,
    "contrast": 1.0,
    "saturation": 1.0,
    "fit": "cover",
    "mic_enabled": False,
    "mic_gain": 1.0,
    "mic_muted": False,
}


@dataclass
class ConnectedPhone:
    device_id: str
    name: str
    platform: str
    transport: str
    remote_ip: str
    ws: web.WebSocketResponse
    connected_at: float = field(default_factory=time.time)
    capabilities: dict[str, Any] = field(default_factory=dict)
    app_version: str = "1.0.0"
    last_seq: int = -1
    frames_received: int = 0
    frames_dropped: int = 0
    bytes_received: int = 0
    width: int = 0
    height: int = 0
    rtt_ms: float = 0.0
    last_frame_at: float = 0.0
    frame_times: deque[float] = field(default_factory=lambda: deque(maxlen=90))
    byte_events: deque[tuple[float, int]] = field(default_factory=lambda: deque(maxlen=120))

    def record_frame(self, seq: int, size_bytes: int, width: int, height: int) -> None:
        now = time.monotonic()
        if self.last_seq >= 0 and seq > self.last_seq + 1:
            self.frames_dropped += min(seq - self.last_seq - 1, 1000)
        self.last_seq = seq
        self.frames_received += 1
        self.bytes_received += size_bytes
        self.last_frame_at = now
        if width > 0:
            self.width = width
        if height > 0:
            self.height = height
        self.frame_times.append(now)
        self.byte_events.append((now, size_bytes))

    def current_fps(self) -> float:
        now = time.monotonic()
        cutoff = now - 2.0
        recent = [t for t in self.frame_times if t >= cutoff]
        if len(recent) < 2:
            return 0.0
        span = recent[-1] - recent[0]
        return round((len(recent) - 1) / span, 1) if span > 0 else 0.0

    def current_mbps(self) -> float:
        now = time.monotonic()
        cutoff = now - 2.0
        recent = [(t, b) for t, b in self.byte_events if t >= cutoff]
        if len(recent) < 2:
            return 0.0
        span = recent[-1][0] - recent[0][0]
        total_bytes = sum(b for _, b in recent)
        return round((total_bytes * 8.0) / (span * 1_000_000.0), 2) if span > 0 else 0.0

    def to_dict(self, is_active: bool) -> dict[str, Any]:
        return {
            "device_id": self.device_id,
            "name": self.name,
            "platform": self.platform,
            "transport": self.transport,
            "remote_ip": self.remote_ip,
            "app_version": self.app_version,
            "connected_at": self.connected_at,
            "active": is_active,
            "capabilities": self.capabilities,
            "width": self.width,
            "height": self.height,
            "fps": self.current_fps(),
            "bitrate_mbps": self.current_mbps(),
            "latency_ms": round(self.rtt_ms, 1),
            "frames_received": self.frames_received,
            "frames_dropped": self.frames_dropped,
        }


class HubState:
    """Central runtime state for connected phones, studio dashboards, and latest frame."""

    def __init__(self) -> None:
        self.phones: dict[str, ConnectedPhone] = {}
        self.active_device_id: str | None = None
        self.studio_clients: set[web.WebSocketResponse] = set()
        self.audio_clients: set[web.WebSocketResponse] = set()
        self.settings: dict[str, Any] = dict(DEFAULT_SETTINGS)
        self.test_pattern_enabled: bool = False
        self.latest_jpeg: bytes = b""
        self.latest_width: int = 0
        self.latest_height: int = 0
        self.latest_seq: int = 0
        self.frame_event = asyncio.Event()
        self.started_at: float = time.time()

    def register_phone(self, phone: ConnectedPhone) -> None:
        self.phones[phone.device_id] = phone
        if self.active_device_id is None or self.active_device_id not in self.phones:
            self.active_device_id = phone.device_id
            self.test_pattern_enabled = False

    def unregister_phone(self, device_id: str) -> None:
        self.phones.pop(device_id, None)
        if self.active_device_id == device_id:
            self.active_device_id = next(iter(self.phones.keys()), None)

    @property
    def active_phone(self) -> ConnectedPhone | None:
        if self.active_device_id and self.active_device_id in self.phones:
            return self.phones[self.active_device_id]
        return None

    def set_latest_frame(self, jpeg_bytes: bytes, width: int, height: int) -> None:
        self.latest_jpeg = jpeg_bytes
        if width > 0:
            self.latest_width = width
        if height > 0:
            self.latest_height = height
        self.latest_seq += 1
        self.frame_event.set()
        self.frame_event = asyncio.Event()

    def update_settings(self, patch: dict[str, Any]) -> dict[str, Any]:
        allowed_numeric = {
            "fps": (1, 120, int),
            "quality": (30, 95, int),
            "zoom": (1.0, 5.0, float),
            "exposure": (-2.0, 2.0, float),
            "rotation": (0, 270, int),
            "brightness": (0.4, 2.0, float),
            "contrast": (0.4, 2.0, float),
            "saturation": (0.0, 2.0, float),
            "mic_gain": (0.0, 3.0, float),
        }
        updated: dict[str, Any] = {}
        for key, value in patch.items():
            if key in allowed_numeric:
                lo, hi, caster = allowed_numeric[key]
                try:
                    num = caster(value)
                except (TypeError, ValueError):
                    continue
                if key == "rotation":
                    num = (num // 90 * 90) % 360
                else:
                    num = max(lo, min(hi, num))
                self.settings[key] = num
                updated[key] = num
            elif key in ("torch", "mirror", "mic_enabled", "mic_muted"):
                val = bool(value)
                self.settings[key] = val
                updated[key] = val
            elif key == "resolution" and value in ("480p", "720p", "1080p", "4k"):
                self.settings[key] = value
                updated[key] = value
            elif key == "facing" and value in ("user", "environment"):
                self.settings[key] = value
                updated[key] = value
            elif key == "fit" and value in ("cover", "contain"):
                self.settings[key] = value
                updated[key] = value
            elif key == "camera_id" and isinstance(value, str):
                self.settings[key] = value[:128]
                updated[key] = self.settings[key]
        return updated

    def telemetry_dict(self) -> dict[str, Any]:
        active = self.active_phone
        if active:
            return {
                "source": active.name,
                "transport": active.transport,
                "platform": active.platform,
                "width": self.latest_width or active.width,
                "height": self.latest_height or active.height,
                "fps": active.current_fps(),
                "bitrate_mbps": active.current_mbps(),
                "latency_ms": round(active.rtt_ms, 1),
                "frames_received": active.frames_received,
                "frames_dropped": active.frames_dropped,
            }
        return {
            "source": "Test Pattern" if self.test_pattern_enabled else "Idle",
            "transport": "local" if self.test_pattern_enabled else "none",
            "platform": "generator" if self.test_pattern_enabled else "none",
            "width": self.latest_width,
            "height": self.latest_height,
            "fps": 30.0 if self.test_pattern_enabled else 0.0,
            "bitrate_mbps": 0.0,
            "latency_ms": 0.0,
            "frames_received": self.latest_seq,
            "frames_dropped": 0,
        }
