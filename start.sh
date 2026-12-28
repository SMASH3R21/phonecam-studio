#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERVER_DIR="$ROOT_DIR/server"
VENV_DIR="$SERVER_DIR/.venv"

if [ ! -d "$VENV_DIR" ]; then
  echo "[PhoneCam Studio] Creating Python virtual environment..."
  python3 -m venv "$VENV_DIR"
fi

# shellcheck disable=SC1091
source "$VENV_DIR/bin/activate"

echo "[PhoneCam Studio] Ensuring core dependencies..."
python -m pip install --quiet -r "$SERVER_DIR/requirements.txt"

if [ "${INSTALL_VIRTUAL_IO:-0}" = "1" ]; then
  echo "[PhoneCam Studio] Installing optional virtual camera & audio packages..."
  python -m pip install --quiet pyvirtualcam sounddevice || true
fi

export PYTHONPATH="$SERVER_DIR${PYTHONPATH:+:$PYTHONPATH}"
exec python -m phonecam_server "$@"
