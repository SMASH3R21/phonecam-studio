"""Binary wire protocol v1 shared between Python server, Web PWA, and Android."""

from __future__ import annotations

import struct
from dataclasses import dataclass
from enum import IntEnum

MAGIC = 0x50  # 'P'
VERSION = 0x01
HEADER_STRUCT = struct.Struct(">BBBBIQHHHH")
HEADER_SIZE = HEADER_STRUCT.size  # 24 bytes


class MsgType(IntEnum):
    VIDEO_JPEG = 0x01
    AUDIO_PCM16 = 0x02
    HEARTBEAT = 0x03


class FrameFlags(IntEnum):
    NONE = 0x00
    MIRRORED = 0x01
    REAR_CAMERA = 0x02
    PRIORITY = 0x04


@dataclass(slots=True)
class BinaryPacket:
    msg_type: MsgType
    flags: int
    seq: int
    timestamp_ms: int
    param1: int
    param2: int
    param3: int
    payload: bytes

    @property
    def width(self) -> int:
        return self.param1

    @property
    def height(self) -> int:
        return self.param2

    @property
    def rotation_deg(self) -> int:
        return self.param3

    @property
    def sample_rate_hz(self) -> int:
        return self.param1

    @property
    def channels(self) -> int:
        return self.param2

    @property
    def sample_count(self) -> int:
        return self.param3


def encode_packet(
    msg_type: MsgType,
    seq: int,
    timestamp_ms: int,
    payload: bytes,
    *,
    flags: int = 0,
    param1: int = 0,
    param2: int = 0,
    param3: int = 0,
) -> bytes:
    """Pack a 24-byte header followed by raw payload bytes."""
    header = HEADER_STRUCT.pack(
        MAGIC,
        VERSION,
        int(msg_type),
        flags & 0xFF,
        seq & 0xFFFFFFFF,
        timestamp_ms & 0xFFFFFFFFFFFFFFFF,
        param1 & 0xFFFF,
        param2 & 0xFFFF,
        param3 & 0xFFFF,
        0,
    )
    return header + payload


def decode_packet(data: bytes) -> BinaryPacket:
    """Unpack and validate a binary PhoneCam protocol packet."""
    if len(data) < HEADER_SIZE:
        raise ValueError(f"Packet too short: {len(data)} bytes (expected >= {HEADER_SIZE})")
    magic, version, msg_type, flags, seq, ts_ms, p1, p2, p3, _reserved = HEADER_STRUCT.unpack_from(data, 0)
    if magic != MAGIC:
        raise ValueError(f"Invalid magic byte: 0x{magic:02x}")
    if version != VERSION:
        raise ValueError(f"Unsupported protocol version: {version}")
    try:
        parsed_type = MsgType(msg_type)
    except ValueError as exc:
        raise ValueError(f"Unknown message type: 0x{msg_type:02x}") from exc
    return BinaryPacket(
        msg_type=parsed_type,
        flags=flags,
        seq=seq,
        timestamp_ms=ts_ms,
        param1=p1,
        param2=p2,
        param3=p3,
        payload=data[HEADER_SIZE:],
    )
