#!/usr/bin/env bash
set -euo pipefail

HTTP_PORT="${1:-8765}"
HTTPS_PORT="${2:-8766}"

if ! command -v adb >/dev/null 2>&1; then
  echo "Error: adb not found. Install Android Platform Tools and re-run."
  exit 1
fi

echo "Connected Android devices:"
adb devices -l

echo "Setting up USB reverse port tunnels..."
adb reverse "tcp:${HTTP_PORT}" "tcp:${HTTP_PORT}"
adb reverse "tcp:${HTTPS_PORT}" "tcp:${HTTPS_PORT}"
adb reverse --list

echo ""
echo "Ready! Open on your Android phone:"
echo "  • Browser (PWA): http://127.0.0.1:${HTTP_PORT}/phone?transport=usb"
echo "  • Native App   : Select USB (ADB 127.0.0.1), port ${HTTP_PORT}, tap Start"
