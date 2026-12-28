"""Runtime configuration for PhoneCam Studio desktop server."""

from __future__ import annotations

import os
import secrets
import sys
from dataclasses import dataclass, field
from pathlib import Path


def _default_web_dir() -> Path:
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return Path(getattr(sys, "_MEIPASS")) / "web"
    return Path(__file__).resolve().parent.parent / "web"


RESOLUTION_PRESETS: dict[str, tuple[int, int]] = {
    "480p": (854, 480),
    "720p": (1280, 720),
    "1080p": (1920, 1080),
    "4k": (3840, 2160),
}


@dataclass
class ServerConfig:
    """Configuration values populated from CLI arguments or environment."""

    host: str = "0.0.0.0"
    http_port: int = 8765
    https_port: int = 8766
    enable_https: bool = True
    enable_mdns: bool = True
    enable_adb_watch: bool = True
    enable_virtual_cam: bool = True
    require_token_lan: bool = True
    pairing_token: str = field(default_factory=lambda: secrets.token_urlsafe(6))
    virtual_cam_width: int = 1280
    virtual_cam_height: int = 720
    virtual_cam_fps: int = 30
    virtual_cam_device: str | None = None
    audio_sample_rate: int = 16000
    audio_output_device: str | int | None = None
    data_dir: Path = field(
        default_factory=lambda: Path(
            os.environ.get("PHONECAM_DATA_DIR", Path.home() / ".phonecam-studio")
        )
    )
    web_dir: Path = field(default_factory=_default_web_dir)
    android_apk_path: Path | None = None

    @property
    def certs_dir(self) -> Path:
        return self.data_dir / "certs"

    def rotate_token(self) -> str:
        self.pairing_token = secrets.token_urlsafe(6)
        return self.pairing_token
