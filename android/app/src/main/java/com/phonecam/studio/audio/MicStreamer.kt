package com.phonecam.studio.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean

class MicStreamer(
    private val sampleRateHz: Int = 16000,
    private val onPcmChunk: (pcm16Le: ByteArray, sampleRate: Int, sampleCount: Int) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var recorder: AudioRecord? = null

    val isRunning: Boolean
        get() = running.get()

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running.get()) return true
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return false
        val bufSize = maxOf(minBuf * 2, 4096)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufSize,
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return false
        }
        recorder = rec
        running.set(true)
        rec.startRecording()

        worker = Thread({
            val chunk = ByteArray(1280) // 40ms @ 16kHz int16 mono
            while (running.get()) {
                val read = rec.read(chunk, 0, chunk.size)
                if (read > 0) {
                    val copy = chunk.copyOf(read)
                    onPcmChunk(copy, sampleRateHz, read / 2)
                }
            }
        }, "phonecam-mic-thread").apply { start() }
        return true
    }

    fun stop() {
        running.set(false)
        try {
            worker?.join(400)
        } catch (_: InterruptedException) {
        }
        worker = null
        recorder?.run {
            try {
                stop()
            } catch (_: IllegalStateException) {
            }
            release()
        }
        recorder = null
    }
}
