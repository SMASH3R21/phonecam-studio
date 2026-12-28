package com.phonecam.studio.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Exact Kotlin mirror of the 24-byte big-endian PhoneCam Studio binary protocol v1.
 */
object StreamProtocol {
    const val MAGIC: Byte = 0x50 // 'P'
    const val VERSION: Byte = 0x01
    const val HEADER_SIZE = 24

    const val TYPE_VIDEO_JPEG: Byte = 0x01
    const val TYPE_AUDIO_PCM16: Byte = 0x02
    const val TYPE_HEARTBEAT: Byte = 0x03

    const val FLAG_MIRRORED: Byte = 0x01
    const val FLAG_REAR_CAMERA: Byte = 0x02
    const val FLAG_PRIORITY: Byte = 0x04

    fun encode(
        msgType: Byte,
        seq: Int,
        timestampMs: Long,
        payload: ByteArray,
        flags: Byte = 0,
        param1: Int = 0,
        param2: Int = 0,
        param3: Int = 0,
    ): ByteArray {
        val out = ByteBuffer.allocate(HEADER_SIZE + payload.size)
        out.order(ByteOrder.BIG_ENDIAN)
        out.put(MAGIC)
        out.put(VERSION)
        out.put(msgType)
        out.put(flags)
        out.putInt(seq)
        out.putLong(timestampMs)
        out.putShort((param1 and 0xFFFF).toShort())
        out.putShort((param2 and 0xFFFF).toShort())
        out.putShort((param3 and 0xFFFF).toShort())
        out.putShort(0)
        out.put(payload)
        return out.array()
    }
}
