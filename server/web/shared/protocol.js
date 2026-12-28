/**
 * PhoneCam Studio binary wire protocol v1 (shared by Phone PWA, Studio Dashboard, OBS Viewer).
 * Matches server/phonecam_server/protocol.py and Android StreamProtocol.kt byte-for-byte.
 *
 * Header (24 bytes, big-endian):
 *   0:     magic (0x50 = 'P')
 *   1:     version (0x01)
 *   2:     msg_type (1=VIDEO_JPEG, 2=AUDIO_PCM16, 3=HEARTBEAT)
 *   3:     flags (bit 0=mirrored, bit 1=rear camera, bit 2=priority)
 *   4..7:  seq (uint32)
 *   8..15: timestamp_ms (uint64)
 *  16..17: param1 (uint16: video width / audio sample_rate_hz)
 *  18..19: param2 (uint16: video height / audio channels)
 *  20..21: param3 (uint16: video rotation_deg / audio sample_count)
 *  22..23: reserved (uint16 = 0)
 */

export const PHONECAM_MAGIC = 0x50;
export const PHONECAM_VERSION = 0x01;
export const HEADER_SIZE = 24;

export const MsgType = Object.freeze({
  VIDEO_JPEG: 0x01,
  AUDIO_PCM16: 0x02,
  HEARTBEAT: 0x03,
});

export const FrameFlags = Object.freeze({
  NONE: 0x00,
  MIRRORED: 0x01,
  REAR_CAMERA: 0x02,
  PRIORITY: 0x04,
});

export function encodePacket({
  msgType,
  seq,
  timestampMs = Date.now(),
  flags = 0,
  param1 = 0,
  param2 = 0,
  param3 = 0,
  payload,
}) {
  const payloadBytes = payload instanceof Uint8Array ? payload : new Uint8Array(payload || 0);
  const buffer = new ArrayBuffer(HEADER_SIZE + payloadBytes.byteLength);
  const view = new DataView(buffer);
  view.setUint8(0, PHONECAM_MAGIC);
  view.setUint8(1, PHONECAM_VERSION);
  view.setUint8(2, msgType & 0xff);
  view.setUint8(3, flags & 0xff);
  view.setUint32(4, seq >>> 0, false);
  view.setBigUint64(8, BigInt(Math.max(0, Math.trunc(timestampMs))), false);
  view.setUint16(16, param1 & 0xffff, false);
  view.setUint16(18, param2 & 0xffff, false);
  view.setUint16(20, param3 & 0xffff, false);
  view.setUint16(22, 0, false);
  if (payloadBytes.byteLength > 0) {
    new Uint8Array(buffer, HEADER_SIZE).set(payloadBytes);
  }
  return buffer;
}

export function decodePacket(arrayBuffer) {
  if (!(arrayBuffer instanceof ArrayBuffer) || arrayBuffer.byteLength < HEADER_SIZE) {
    return null;
  }
  const view = new DataView(arrayBuffer);
  if (view.getUint8(0) !== PHONECAM_MAGIC || view.getUint8(1) !== PHONECAM_VERSION) {
    return null;
  }
  const msgType = view.getUint8(2);
  const flags = view.getUint8(3);
  const seq = view.getUint32(4, false);
  const timestampMs = Number(view.getBigUint64(8, false));
  const param1 = view.getUint16(16, false);
  const param2 = view.getUint16(18, false);
  const param3 = view.getUint16(20, false);
  const payload = new Uint8Array(arrayBuffer, HEADER_SIZE);
  return { msgType, flags, seq, timestampMs, param1, param2, param3, payload };
}

export function syncSliderVars(input) {
  if (!input) return;
  input.style.setProperty("--attr-min", input.min || "0");
  input.style.setProperty("--attr-max", input.max || "100");
  input.style.setProperty("--control-value", input.value);
}

export function attachDialogLightDismiss(dialog) {
  if (!dialog || "closedBy" in HTMLDialogElement.prototype) return;
  dialog.addEventListener("click", (event) => {
    if (event.target !== dialog) return;
    const rect = dialog.getBoundingClientRect();
    const inside =
      rect.top <= event.clientY &&
      event.clientY <= rect.top + rect.height &&
      rect.left <= event.clientX &&
      event.clientX <= rect.left + rect.width;
    if (!inside) dialog.close();
  });
}

export function initSwitchFallbacks() {
  if ("switch" in HTMLInputElement.prototype) return;
  document.querySelectorAll('input[type="checkbox"][switch]').forEach((el) => {
    el.classList.add("switch-fallback");
    el.setAttribute("role", "switch");
  });
}
