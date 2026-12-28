package com.phonecam.studio;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

public class MicPcmStreamer {
    public interface AudioCallback {
        void onPcm(byte[] pcm16Le, int sampleRateHz, int sampleCount);
    }

    private final int sampleRateHz;
    private final AudioCallback callback;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread thread;
    private AudioRecord recorder;

    public MicPcmStreamer(int sampleRateHz, AudioCallback callback) {
        this.sampleRateHz = sampleRateHz;
        this.callback = callback;
    }

    @SuppressLint("MissingPermission")
    public boolean start() {
        if (running.get()) return true;
        int minBuf = AudioRecord.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        if (minBuf <= 0) return false;
        AudioRecord rec = new AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                Math.max(minBuf * 2, 4096)
        );
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            rec.release();
            return false;
        }
        recorder = rec;
        running.set(true);
        rec.startRecording();
        thread = new Thread(() -> {
            byte[] buf = new byte[1280];
            while (running.get()) {
                int n = rec.read(buf, 0, buf.length);
                if (n > 0) {
                    callback.onPcm(Arrays.copyOf(buf, n), sampleRateHz, n / 2);
                }
            }
        }, "phonecam-mic");
        thread.start();
        return true;
    }

    public void stop() {
        running.set(false);
        if (thread != null) {
            try { thread.join(300); } catch (InterruptedException ignored) {}
            thread = null;
        }
        if (recorder != null) {
            try { recorder.stop(); } catch (Exception ignored) {}
            recorder.release();
            recorder = null;
        }
    }
}
