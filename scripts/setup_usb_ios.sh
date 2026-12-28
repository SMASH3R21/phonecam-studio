#!/usr/bin/env bash
set -euo pipefail

PORT="${1:-8765}"

if ! command -v iproxy >/dev/null 2>&1; then
  echo "iproxy (libimobiledevice) is not installed."
  echo "  macOS : brew install libimobiledevice usbmuxd"
  echo "  Linux : sudo apt install libimobiledevice-utils usbmuxd"
  echo "  Win   : Use iTunes/Apple Devices driver + libimobiledevice binaries, or Wi-Fi QR mode."
  exit 1
fi

echo "Starting reverse USB tunnel for iPhone/iPad on port ${PORT}..."
echo "Open in iOS Safari: http://127.0.0.1:${PORT}/phone?transport=usb"
echo "Press Ctrl+C to stop."
exec iproxy -R "${PORT}:${PORT}"
