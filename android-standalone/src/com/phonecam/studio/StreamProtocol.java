package com.phonecam.studio;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Exact 24-byte big-endian PhoneCam Studio binary wire protocol v1.
 */
public final class StreamProtocol {
    public static final byte MAGIC = 0x50; // 'P'
    public static final byte VERSION = 0x01;
    public static final int HEADER_SIZE = 24;

    public static final byte TYPE_VIDEO_JPEG = 0x01;
    public static final byte TYPE_AUDIO_PCM16 = 0x02;
    public static final byte TYPE_HEARTBEAT = 0x03;

    public static final byte FLAG_REAR_CAMERA = 0x02;

    private StreamProtocol() {}

    public static byte[] encode(
            byte msgType,
            int seq,
            long timestampMs,
            byte[] payload,
            byte flags,
            int param1,
            int param2,
            int param3
    ) {
        ByteBuffer buf = ByteBuffer.allocate(HEADER_SIZE + payload.length);
        buf.order(ByteOrder.BIG_ENDIAN);
        buf.put(MAGIC);
        buf.put(VERSION);
        buf.put(msgType);
        buf.put(flags);
        buf.putInt(seq);
        buf.putLong(timestampMs);
        buf.putShort((short) (param1 & 0xFFFF));
        buf.putShort((short) (param2 & 0xFFFF));
        buf.putShort((short) (param3 & 0xFFFF));
        buf.putShort((short) 0);
        buf.put(payload);
        return buf.array();
    }
}
