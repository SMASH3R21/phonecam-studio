"""USB tunnel watcher for Android (ADB reverse) and iOS (usbmuxd / iproxy)."""

from __future__ import annotations

import asyncio
import logging
import shutil
from dataclasses import asdict, dataclass

logger = logging.getLogger(__name__)


@dataclass
class UsbDevice:
    serial: str
    platform: str  # "android" | "ios"
    state: str  # "device" | "unauthorized" | "offline" | "connected"
    model: str
    tunnel_active: bool = False
    usb_url: str = ""

    def to_dict(self) -> dict[str, object]:
        return asdict(self)


def parse_adb_devices_output(output: str) -> list[UsbDevice]:
    """Parse `adb devices -l` stdout cleanly."""
    devices: list[UsbDevice] = []
    for raw_line in output.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("List of devices") or line.startswith("*"):
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        model = serial
        for token in parts[2:]:
            if token.startswith("model:"):
                model = token.split(":", 1)[1].replace("_", " ")
                break
        devices.append(UsbDevice(serial=serial, platform="android", state=state, model=model))
    return devices


def parse_idevice_list_output(output: str) -> list[UsbDevice]:
    """Parse `idevice_id -l` stdout for connected iOS USB devices."""
    devices: list[UsbDevice] = []
    for raw_line in output.splitlines():
        udid = raw_line.strip()
        if not udid:
            continue
        devices.append(
            UsbDevice(
                serial=udid,
                platform="ios",
                state="connected",
                model=f"iPhone/iPad ({udid[:8]})",
            )
        )
    return devices


class UsbBridge:
    """Monitors USB-attached Android & iOS phones and manages reverse port tunnels."""

    def __init__(self, http_port: int, https_port: int) -> None:
        self.http_port = http_port
        self.https_port = https_port
        self.adb_path: str | None = shutil.which("adb")
        self.idevice_id_path: str | None = shutil.which("idevice_id")
        self.iproxy_path: str | None = shutil.which("iproxy")
        self.devices: list[UsbDevice] = []
        self._tunneled_serials: set[str] = set()
        self._iproxy_procs: dict[str, asyncio.subprocess.Process] = {}
        self._task: asyncio.Task[None] | None = None
        self._stop_event = asyncio.Event()

    def status_summary(self) -> dict[str, object]:
        return {
            "adb_available": bool(self.adb_path),
            "ios_tools_available": bool(self.idevice_id_path and self.iproxy_path),
            "devices": [d.to_dict() for d in self.devices],
            "android_tunnel_cmd": f"adb reverse tcp:{self.http_port} tcp:{self.http_port}",
            "ios_tunnel_cmd": f"iproxy -R {self.http_port}:{self.http_port}",
            "usb_phone_url": f"http://127.0.0.1:{self.http_port}/phone?transport=usb",
        }

    async def _run_cmd(self, *args: str, timeout: float = 4.0) -> tuple[int, str]:
        try:
            proc = await asyncio.create_subprocess_exec(
                *args,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
            stdout, stderr = await asyncio.wait_for(proc.communicate(), timeout=timeout)
            text = (stdout or b"").decode("utf-8", errors="replace")
            if proc.returncode != 0 and stderr:
                text += "\n" + stderr.decode("utf-8", errors="replace")
            return proc.returncode or 0, text
        except (FileNotFoundError, asyncio.TimeoutError, OSError) as exc:
            return -1, str(exc)

    async def setup_android_reverse(self, serial: str | None = None) -> tuple[bool, str]:
        """Run `adb reverse` so the phone's localhost:port routes directly over USB."""
        if not self.adb_path:
            return False, "adb not found on PATH. Install Android Platform Tools."
        base = [self.adb_path]
        if serial:
            base.extend(["-s", serial])
        rc1, out1 = await self._run_cmd(
            *base, "reverse", f"tcp:{self.http_port}", f"tcp:{self.http_port}"
        )
        rc2, out2 = await self._run_cmd(
            *base, "reverse", f"tcp:{self.https_port}", f"tcp:{self.https_port}"
        )
        if rc1 == 0:
            if serial:
                self._tunneled_serials.add(serial)
            msg = (
                f"USB reverse tunnel ready on tcp:{self.http_port}"
                + (f" & tcp:{self.https_port}" if rc2 == 0 else "")
            )
            return True, msg
        return False, (out1 or out2).strip() or "Failed to set adb reverse tunnel"

    async def scan_once(self) -> list[UsbDevice]:
        found: list[UsbDevice] = []
        active_serials: set[str] = set()

        if self.adb_path:
            rc, out = await self._run_cmd(self.adb_path, "devices", "-l")
            if rc == 0:
                android_devices = parse_adb_devices_output(out)
                for dev in android_devices:
                    active_serials.add(dev.serial)
                    if dev.state == "device":
                        if dev.serial not in self._tunneled_serials:
                            ok, _ = await self.setup_android_reverse(dev.serial)
                            dev.tunnel_active = ok
                        else:
                            dev.tunnel_active = True
                        dev.usb_url = f"http://127.0.0.1:{self.http_port}/phone?transport=usb"
                    found.append(dev)

        if self.idevice_id_path:
            rc, out = await self._run_cmd(self.idevice_id_path, "-l")
            if rc == 0:
                ios_devices = parse_idevice_list_output(out)
                for dev in ios_devices:
                    active_serials.add(dev.serial)
                    dev.tunnel_active = dev.serial in self._iproxy_procs
                    dev.usb_url = f"http://127.0.0.1:{self.http_port}/phone?transport=usb"
                    found.append(dev)

        # Drop stale tunnel records for unplugged devices
        self._tunneled_serials.intersection_update(active_serials)
        self.devices = found
        return found

    async def _watch_loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                await self.scan_once()
            except Exception as exc:
                logger.debug("USB scan error: %s", exc)
            try:
                await asyncio.wait_for(self._stop_event.wait(), timeout=3.0)
            except asyncio.TimeoutError:
                pass

    def start(self) -> None:
        if self._task is None:
            self._stop_event.clear()
            self._task = asyncio.create_task(self._watch_loop(), name="usb-bridge-watch")

    async def stop(self) -> None:
        self._stop_event.set()
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
            self._task = None
        for proc in self._iproxy_procs.values():
            proc.terminate()
        self._iproxy_procs.clear()
