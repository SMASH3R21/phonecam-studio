#!/usr/bin/env bash
set -euo pipefail

VIDEO_NR="${1:-2}"
LABEL="${2:-PhoneCam Studio}"

if ! modinfo v4l2loopback >/dev/null 2>&1; then
  echo "v4l2loopback kernel module not installed."
  echo "Install with: sudo apt install v4l2loopback-dkms v4l2loopback-utils"
  exit 1
fi

echo "Loading v4l2loopback as /dev/video${VIDEO_NR} (${LABEL})..."
sudo modprobe v4l2loopback devices=1 "video_nr=${VIDEO_NR}" "card_label=${LABEL}" exclusive_caps=1
echo "Virtual webcam device ready at /dev/video${VIDEO_NR}"
ls -l "/dev/video${VIDEO_NR}" || true
