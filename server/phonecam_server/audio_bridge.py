"""Real-time phone microphone PCM bridge, metering, and optional OS virtual mic output."""

from __future__ import annotations

import logging
import math
import queue
import threading
import time
from typing import Any

import numpy as np

logger = logging.getLogger(__name__)


class AudioBridge:
    """Processes int16 mono PCM chunks from the active phone and feeds optional audio outputs."""

    def __init__(self, sample_rate: int = 16000, output_device: str | int | None = None) -> None:
        self.sample_rate = sample_rate
        self.output_device = output_device
        self.muted = False
        self.gain = 1.0
        self.rms = 0.0
        self.peak = 0.0
        self.dbfs = -60.0
        self.clipping = False
        self.chunks_received = 0
        self.last_chunk_at = 0.0
        self.overruns = 0
        self._sd: Any = None
        self._stream: Any = None
        self._queue: queue.Queue[np.ndarray] = queue.Queue(maxsize=40)
        self._lock = threading.Lock()
        self.output_active = False
        self.output_error = ""

        try:
            import sounddevice as sd  # type: ignore

            self._sd = sd
        except Exception as exc:
            self._sd = None
            self.output_error = f"sounddevice not installed ({exc}). Install for OS virtual mic routing."

    @property
    def library_installed(self) -> bool:
        return self._sd is not None

    def list_output_devices(self) -> list[dict[str, object]]:
        if not self._sd:
            return []
        result: list[dict[str, object]] = []
        try:
            for idx, dev in enumerate(self._sd.query_devices()):
                if int(dev.get("max_output_channels", 0)) > 0:
                    result.append(
                        {
                            "index": idx,
                            "name": str(dev.get("name", f"Device {idx}")),
                            "channels": int(dev.get("max_output_channels", 1)),
                            "sample_rate": int(dev.get("default_samplerate", 48000)),
                        }
                    )
        except Exception as exc:
            self.output_error = str(exc)
        return result

    def start_output(self, device: str | int | None = None, sample_rate: int | None = None) -> bool:
        if not self._sd:
            return False
        self.stop_output()
        if device is not None:
            self.output_device = device
        if sample_rate is not None:
            self.sample_rate = sample_rate
        try:
            def _callback(outdata: np.ndarray, frames: int, _time_info: Any, _status: Any) -> None:
                filled = 0
                outdata.fill(0)
                while filled < frames:
                    try:
                        chunk = self._queue.get_nowait()
                    except queue.Empty:
                        break
                    take = min(frames - filled, len(chunk))
                    outdata[filled : filled + take, 0] = chunk[:take]
                    filled += take

            self._stream = self._sd.OutputStream(
                samplerate=self.sample_rate,
                channels=1,
                dtype="float32",
                device=self.output_device,
                callback=_callback,
                blocksize=512,
            )
            self._stream.start()
            self.output_active = True
            self.output_error = ""
            return True
        except Exception as exc:
            self.output_active = False
            self.output_error = str(exc)
            logger.info("Audio output stream not started: %s", exc)
            return False

    def stop_output(self) -> None:
        if self._stream is not None:
            try:
                self._stream.stop()
                self._stream.close()
            except Exception:
                pass
            self._stream = None
        self.output_active = False

    def ingest_pcm16(self, pcm_bytes: bytes, sample_rate: int = 16000) -> bytes:
        """Process little-endian int16 mono PCM, update meters, and return scaled PCM16 bytes."""
        if len(pcm_bytes) < 2:
            return b""
        # Ensure even byte length for int16 view
        even_len = len(pcm_bytes) - (len(pcm_bytes) % 2)
        samples_i16 = np.frombuffer(pcm_bytes[:even_len], dtype="<i2").astype(np.float32) / 32768.0
        if self.muted:
            scaled = np.zeros_like(samples_i16)
        else:
            scaled = np.clip(samples_i16 * float(self.gain), -1.0, 1.0)

        rms = float(np.sqrt(np.mean(np.square(scaled)))) if scaled.size else 0.0
        peak = float(np.max(np.abs(scaled))) if scaled.size else 0.0
        dbfs = 20.0 * math.log10(max(rms, 1e-4))

        with self._lock:
            self.rms = rms
            self.peak = peak
            self.dbfs = round(max(-60.0, min(0.0, dbfs)), 1)
            self.clipping = peak >= 0.98
            self.chunks_received += 1
            self.last_chunk_at = time.monotonic()

        if self.output_active and scaled.size:
            if sample_rate != self.sample_rate and self.sample_rate > 0:
                ratio = self.sample_rate / float(sample_rate)
                target_len = max(1, int(scaled.size * ratio))
                xs = np.linspace(0.0, 1.0, scaled.size)
                xq = np.linspace(0.0, 1.0, target_len)
                resampled = np.interp(xq, xs, scaled).astype(np.float32)
            else:
                resampled = scaled
            try:
                self._queue.put_nowait(resampled)
            except queue.Full:
                self.overruns += 1
                try:
                    self._queue.get_nowait()
                    self._queue.put_nowait(resampled)
                except (queue.Empty, queue.Full):
                    pass

        return (scaled * 32767.0).astype("<i2").tobytes()

    def level_dict(self) -> dict[str, object]:
        stale = (time.monotonic() - self.last_chunk_at) > 0.75 if self.last_chunk_at else True
        return {
            "type": "audio_level",
            "rms": 0.0 if stale else round(self.rms, 4),
            "peak": 0.0 if stale else round(self.peak, 4),
            "dbfs": -60.0 if stale else self.dbfs,
            "clipping": False if stale else self.clipping,
            "muted": self.muted,
            "gain": round(self.gain, 2),
            "active": not stale,
        }

    def status_dict(self) -> dict[str, object]:
        return {
            "library_installed": self.library_installed,
            "output_active": self.output_active,
            "output_device": self.output_device,
            "sample_rate": self.sample_rate,
            "chunks_received": self.chunks_received,
            "overruns": self.overruns,
            "muted": self.muted,
            "gain": round(self.gain, 2),
            "error": self.output_error,
            "devices": self.list_output_devices(),
        }
