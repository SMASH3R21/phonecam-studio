"""Cross-platform virtual webcam output and frame processing pipeline."""

from __future__ import annotations

import io
import logging
import platform
import time
from typing import Any

import numpy as np
from PIL import Image, ImageDraw, ImageEnhance, ImageOps

logger = logging.getLogger(__name__)


def _os_virtual_cam_hint() -> str:
    sysname = platform.system().lower()
    if "windows" in sysname:
        return "Install pyvirtualcam + OBS Studio (Start/Stop Virtual Camera once) or UnityCapture."
    if "darwin" in sysname:
        return "Install pyvirtualcam + OBS Studio (macOS Virtual Camera backend)."
    return "Run scripts/setup_vcam_linux.sh (loads v4l2loopback) and install pyvirtualcam."


def process_jpeg_frame(
    jpeg_bytes: bytes,
    *,
    rotation: int = 0,
    mirror: bool = False,
    zoom: float = 1.0,
    brightness: float = 1.0,
    contrast: float = 1.0,
    saturation: float = 1.0,
    target_size: tuple[int, int] | None = None,
    fit: str = "cover",
    jpeg_quality: int = 82,
    need_rgb: bool = False,
) -> tuple[bytes, np.ndarray | None, int, int]:
    """Optionally transform JPEG frame and return `(out_jpeg, rgb_ndarray, width, height)`.

    Fast-paths untouched frames when `need_rgb` is False and no visual transforms are active.
    """
    rot = rotation % 360
    has_transform = (
        rot != 0
        or mirror
        or abs(zoom - 1.0) > 0.01
        or abs(brightness - 1.0) > 0.01
        or abs(contrast - 1.0) > 0.01
        or abs(saturation - 1.0) > 0.01
        or target_size is not None
    )
    if not has_transform and not need_rgb:
        return jpeg_bytes, None, 0, 0

    with Image.open(io.BytesIO(jpeg_bytes)) as img:
        img = img.convert("RGB")
        if rot:
            # PIL rotates counter-clockwise for positive angles; negate for clockwise degrees.
            img = img.rotate(-rot, expand=True)
        if mirror:
            img = ImageOps.mirror(img)
        if zoom > 1.01:
            w, h = img.size
            crop_w = max(16, int(w / zoom))
            crop_h = max(16, int(h / zoom))
            left = (w - crop_w) // 2
            top = (h - crop_h) // 2
            img = img.crop((left, top, left + crop_w, top + crop_h))
        if abs(brightness - 1.0) > 0.01:
            img = ImageEnhance.Brightness(img).enhance(brightness)
        if abs(contrast - 1.0) > 0.01:
            img = ImageEnhance.Contrast(img).enhance(contrast)
        if abs(saturation - 1.0) > 0.01:
            img = ImageEnhance.Color(img).enhance(saturation)

        if target_size is not None:
            tw, th = target_size
            if img.size != (tw, th):
                if fit == "contain":
                    img = ImageOps.pad(img, (tw, th), color=(11, 15, 22))
                else:
                    img = ImageOps.fit(img, (tw, th), method=Image.Resampling.BILINEAR)

        width, height = img.size
        rgb_arr = np.asarray(img, dtype=np.uint8) if need_rgb else None
        if has_transform:
            out_buf = io.BytesIO()
            img.save(out_buf, format="JPEG", quality=max(30, min(95, jpeg_quality)))
            out_jpeg = out_buf.getvalue()
        else:
            out_jpeg = jpeg_bytes
        return out_jpeg, rgb_arr, width, height


def render_test_pattern(width: int, height: int, tick: int) -> tuple[bytes, np.ndarray]:
    """Generate a broadcast-style diagnostic test pattern for webcam calibration."""
    img = Image.new("RGB", (width, height), (14, 18, 26))
    draw = ImageDraw.Draw(img)

    # SMPTE-inspired top bars
    bars = [
        (215, 220, 226),
        (228, 198, 56),
        (46, 196, 206),
        (48, 186, 108),
        (210, 88, 128),
        (216, 68, 62),
        (44, 106, 220),
    ]
    bar_h = int(height * 0.62)
    bw = width / len(bars)
    for i, color in enumerate(bars):
        draw.rectangle([int(i * bw), 0, int((i + 1) * bw) + 1, bar_h], fill=color)

    # Middle motion bar to verify live FPS & latency
    strip_top = bar_h
    strip_bot = int(height * 0.72)
    draw.rectangle([0, strip_top, width, strip_bot], fill=(22, 27, 36))
    marker_w = max(24, width // 14)
    pos_x = int(((tick * 12) % (width + marker_w)) - marker_w)
    draw.rectangle([pos_x, strip_top + 6, pos_x + marker_w, strip_bot - 6], fill=(56, 189, 248))

    # Bottom info card
    draw.rectangle([0, strip_bot, width, height], fill=(12, 16, 23))
    cx = width // 2
    cy = strip_bot + (height - strip_bot) // 2
    ts_str = time.strftime("%H:%M:%S")
    label = f"PHONECAM STUDIO  |  TEST SIGNAL  |  {width}x{height}  |  {ts_str}  |  F#{tick:05d}"
    draw.text((max(24, cx - len(label) * 3), cy - 6), label, fill=(226, 232, 240))

    # Corner alignment ticks
    margin = 24
    tick_len = 28
    c = (248, 250, 252)
    for sx, sy, dx, dy in (
        (margin, margin, tick_len, tick_len),
        (width - margin, margin, -tick_len, tick_len),
        (margin, height - margin, tick_len, -tick_len),
        (width - margin, height - margin, -tick_len, -tick_len),
    ):
        draw.line([(sx, sy), (sx + dx, sy)], fill=c, width=3)
        draw.line([(sx, sy), (sx, sy + dy)], fill=c, width=3)

    rgb = np.asarray(img, dtype=np.uint8)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=85)
    return buf.getvalue(), rgb


class VirtualCamBridge:
    """Wraps `pyvirtualcam` with graceful fallback when OS virtual drivers aren't present."""

    def __init__(
        self,
        width: int = 1280,
        height: int = 720,
        fps: int = 30,
        device: str | None = None,
        enabled: bool = True,
    ) -> None:
        self.width = width
        self.height = height
        self.fps = fps
        self.device = device
        self.enabled = enabled
        self._cam: Any = None
        self._available = False
        self.backend_name: str = ""
        self.active_device: str = ""
        self.last_error: str = ""
        self.frames_sent: int = 0

        try:
            import pyvirtualcam  # type: ignore

            self._pyvirtualcam = pyvirtualcam
            self._available = True
        except ImportError:
            self._pyvirtualcam = None
            self._available = False
            self.last_error = f"pyvirtualcam not installed. {_os_virtual_cam_hint()}"

    @property
    def is_running(self) -> bool:
        return self._cam is not None

    def start(self) -> bool:
        if not self.enabled or not self._available or self._cam is not None:
            return False
        try:
            kwargs: dict[str, Any] = {
                "width": self.width,
                "height": self.height,
                "fps": self.fps,
                "fmt": self._pyvirtualcam.PixelFormat.RGB,
            }
            if self.device:
                kwargs["device"] = self.device
            self._cam = self._pyvirtualcam.Camera(**kwargs)
            self.backend_name = str(getattr(self._cam, "backend", "unknown"))
            self.active_device = str(getattr(self._cam, "device", "virtual"))
            self.last_error = ""
            logger.info("Virtual camera active: %s (%s)", self.active_device, self.backend_name)
            return True
        except Exception as exc:
            self.last_error = f"{exc}. {_os_virtual_cam_hint()}"
            self._cam = None
            logger.info("Virtual camera unavailable: %s", exc)
            return False

    def stop(self) -> None:
        if self._cam is not None:
            try:
                self._cam.close()
            except Exception:
                pass
            self._cam = None
            self.active_device = ""

    def reconfigure(self, width: int, height: int, fps: int, enabled: bool) -> bool:
        changed = (width != self.width) or (height != self.height) or (fps != self.fps)
        self.width = width
        self.height = height
        self.fps = fps
        self.enabled = enabled
        if not enabled:
            self.stop()
            return False
        if changed and self._cam is not None:
            self.stop()
        if self._cam is None:
            return self.start()
        return True

    def send_rgb(self, frame_rgb: np.ndarray) -> bool:
        if self._cam is None:
            return False
        try:
            if frame_rgb.shape[1] != self.width or frame_rgb.shape[0] != self.height:
                img = Image.fromarray(frame_rgb)
                img = ImageOps.fit(img, (self.width, self.height), method=Image.Resampling.BILINEAR)
                frame_rgb = np.asarray(img, dtype=np.uint8)
            self._cam.send(frame_rgb)
            self.frames_sent += 1
            return True
        except Exception as exc:
            self.last_error = str(exc)
            self.stop()
            return False

    def status_dict(self) -> dict[str, object]:
        return {
            "library_installed": self._available,
            "enabled": self.enabled,
            "active": self.is_running,
            "device": self.active_device or self.device or "",
            "backend": self.backend_name,
            "width": self.width,
            "height": self.height,
            "fps": self.fps,
            "frames_sent": self.frames_sent,
            "error": self.last_error,
            "setup_hint": _os_virtual_cam_hint(),
        }
