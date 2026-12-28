"""CLI entry point for PhoneCam Studio desktop server."""

from __future__ import annotations

import argparse
import asyncio
import logging
import signal
from pathlib import Path

from .app import PhoneCamServer
from .config import ServerConfig


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        prog="phonecam-studio",
        description="PhoneCam Studio — turn Android & iOS phones into USB/Wi-Fi webcams",
    )
    parser.add_argument("--host", default="0.0.0.0", help="Bind address (default: 0.0.0.0)")
    parser.add_argument("--http-port", type=int, default=8765, help="HTTP port (USB / Studio UI)")
    parser.add_argument("--https-port", type=int, default=8766, help="HTTPS port (Wi-Fi LAN mobile camera)")
    parser.add_argument("--no-https", action="store_true", help="Disable HTTPS listener")
    parser.add_argument("--no-mdns", action="store_true", help="Disable mDNS/Zeroconf discovery")
    parser.add_argument("--no-adb", action="store_true", help="Disable automatic ADB USB watcher")
    parser.add_argument("--no-vcam", action="store_true", help="Disable virtual webcam output")
    parser.add_argument("--no-lan-token", action="store_true", help="Allow LAN connections without pairing token")
    parser.add_argument("--vcam-device", default=None, help="Explicit virtual cam device (e.g. /dev/video2)")
    parser.add_argument("--apk", type=Path, default=None, help="Path to Android APK for dashboard download")
    parser.add_argument("--debug", action="store_true", help="Enable verbose debug logging")
    return parser.parse_args()


async def _run(config: ServerConfig) -> None:
    server = PhoneCamServer(config)
    await server.start()

    print("\n============================================================")
    print("  PhoneCam Studio is LIVE")
    print("============================================================")
    print(f"  Desktop Studio : http://127.0.0.1:{config.http_port}/")
    print(f"  OBS Viewer     : http://127.0.0.1:{config.http_port}/viewer")
    print(f"  MJPEG Stream   : http://127.0.0.1:{config.http_port}/stream.mjpg")
    print(f"  USB Phone URL  : {server.phone_usb_url()}")
    print(f"  Wi-Fi Phone URL: {server.phone_wifi_url()}")
    print(f"  Pairing Token  : {config.pairing_token}")
    print(
        f"  Virtual Camera : {'ACTIVE (' + server.vcam.active_device + ')' if server.vcam.is_running else 'Standby — ' + (server.vcam.last_error or 'disabled')}"
    )
    print("============================================================\n", flush=True)

    stop_event = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop_event.set)
        except NotImplementedError:
            pass
    try:
        await stop_event.wait()
    except KeyboardInterrupt:
        pass
    finally:
        print("\nShutting down PhoneCam Studio...")
        await server.stop()


def main() -> None:
    args = parse_args()
    logging.basicConfig(
        level=logging.DEBUG if args.debug else logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )
    config = ServerConfig(
        host=args.host,
        http_port=args.http_port,
        https_port=args.https_port,
        enable_https=not args.no_https,
        enable_mdns=not args.no_mdns,
        enable_adb_watch=not args.no_adb,
        enable_virtual_cam=not args.no_vcam,
        require_token_lan=not args.no_lan_token,
        virtual_cam_device=args.vcam_device,
        android_apk_path=args.apk,
    )
    asyncio.run(_run(config))


if __name__ == "__main__":
    main()
