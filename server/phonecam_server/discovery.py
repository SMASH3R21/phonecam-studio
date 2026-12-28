"""LAN IP discovery, mDNS/Zeroconf service advertiser, and QR code generator."""

from __future__ import annotations

import io
import logging
import socket
from typing import Any

import qrcode
import qrcode.image.svg

logger = logging.getLogger(__name__)


def detect_lan_ips() -> list[str]:
    """Return likely LAN IPv4 addresses sorted with primary route first."""
    candidates: list[str] = []

    # Primary outbound route probe (no packet actually sent for UDP connect)
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            primary = s.getsockname()[0]
            if primary and not primary.startswith("127."):
                candidates.append(primary)
    except OSError:
        pass

    # Secondary hostname resolution
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and ip not in candidates:
                candidates.append(ip)
    except OSError:
        pass

    # Fallback via ifaddr / net interfaces if available
    try:
        import ifaddr  # type: ignore

        for adapter in ifaddr.get_adapters():
            for ip_info in adapter.ips:
                if isinstance(ip_info.ip, str):
                    ip = ip_info.ip
                    if (
                        not ip.startswith("127.")
                        and not ip.startswith("169.254.")
                        and ip not in candidates
                    ):
                        candidates.append(ip)
    except Exception:
        pass

    return candidates or ["127.0.0.1"]


def make_qr_png(url: str, box_size: int = 8) -> bytes:
    """Render a crisp high-contrast QR code PNG for phone pairing."""
    qr = qrcode.QRCode(
        version=None,
        error_correction=qrcode.constants.ERROR_CORRECT_M,
        box_size=box_size,
        border=2,
    )
    qr.add_data(url)
    qr.make(fit=True)
    img = qr.make_image(fill_color="#0f172a", back_color="#ffffff")
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return buf.getvalue()


def make_qr_svg(url: str) -> str:
    """Render a crisp scalable SVG QR code string."""
    qr = qrcode.QRCode(
        version=None,
        error_correction=qrcode.constants.ERROR_CORRECT_M,
        box_size=8,
        border=2,
    )
    qr.add_data(url)
    qr.make(fit=True)
    factory = qrcode.image.svg.SvgPathImage
    img = qr.make_image(image_factory=factory)
    buf = io.BytesIO()
    img.save(buf)
    return buf.getvalue().decode("utf-8")


class MdnsAdvertiser:
    """Publishes `_phonecam._tcp.local.` over mDNS so native apps auto-discover."""

    def __init__(self, http_port: int, https_port: int, lan_ips: list[str]) -> None:
        self.http_port = http_port
        self.https_port = https_port
        self.lan_ips = lan_ips
        self._zeroconf: Any = None
        self._service_info: Any = None
        self.active = False

    def start(self) -> bool:
        try:
            from zeroconf import ServiceInfo, Zeroconf  # type: ignore

            hostname = socket.gethostname().split(".")[0] or "PhoneCam"
            addresses = [socket.inet_aton(ip) for ip in self.lan_ips if "." in ip]
            if not addresses:
                return False
            service_type = "_phonecam._tcp.local."
            service_name = f"PhoneCam-{hostname}.{service_type}"
            self._service_info = ServiceInfo(
                type_=service_type,
                name=service_name,
                addresses=addresses,
                port=self.http_port,
                properties={
                    b"v": b"1",
                    b"https_port": str(self.https_port).encode(),
                    b"http_port": str(self.http_port).encode(),
                    b"path": b"/ws/phone",
                },
                server=f"{hostname}.local.",
            )
            self._zeroconf = Zeroconf()
            self._zeroconf.register_service(self._service_info)
            self.active = True
            logger.info("mDNS advertised %s on %s", service_name, self.lan_ips)
            return True
        except Exception as exc:
            logger.warning("mDNS discovery disabled: %s", exc)
            self.active = False
            return False

    def stop(self) -> None:
        if self._zeroconf and self._service_info:
            try:
                self._zeroconf.unregister_service(self._service_info)
                self._zeroconf.close()
            except Exception:
                pass
        self._zeroconf = None
        self._service_info = None
        self.active = False
