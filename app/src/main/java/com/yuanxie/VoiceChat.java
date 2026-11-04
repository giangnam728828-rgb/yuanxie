package com.yuanxie;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;

/** User-controlled low-latency, half-duplex push-to-talk transport. */
public final class VoiceChat {
    public static final int RATE = 16000;
    private static final int CHUNK_MS = 20;
    private static volatile AudioTrack track;
    private static volatile boolean playing;
    private static final java.util.concurrent.LinkedBlockingQueue<byte[]> received = new java.util.concurrent.LinkedBlockingQueue<>(80);
    private static volatile Thread playbackThread;

    public interface Sender { void send(byte[] pcm); }

    private final Context context;
    private final Sender sender;
    private volatile boolean recording;
    private AudioRecord record;
    private Thread captureThread;

    public VoiceChat(Context context, Sender sender) {
        this.context = context.getApplicationContext();
        this.sender = sender;
    }

    public static byte[] frame(byte[] pcm) {
        if (pcm == null || pcm.length == 0) return new byte[0];
        byte[] json = ("{\"K\":1,\"S\":" + RATE + ",\"C\":1}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] out = new byte[5 + json.length + pcm.length];
        out[0] = 0;
        out[1] = (byte)(json.length >>> 24);
        out[2] = (byte)(json.length >>> 16);
        out[3] = (byte)(json.length >>> 8);
        out[4] = (byte)json.length;
        System.arraycopy(json, 0, out, 5, json.length);
        System.arraycopy(pcm, 0, out, 5 + json.length, pcm.length);
        return out;
    }

    public static void onIncoming(byte[] pcm) {
        if (pcm == null || pcm.length == 0) return;
        ensurePlayback();
        while (received.remainingCapacity() == 0) received.poll();
        received.offer(pcm);
    }

    private static synchronized void ensurePlayback() {
        if (playing) return;
        playing = true;
        playbackThread = new Thread(() -> {
            AudioTrack local = null;
            try {
                int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                if (min <= 0) return;
                local = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build())
                        .setBufferSizeInBytes(Math.max(min * 2, RATE / 5))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                if (local.getState() != AudioTrack.STATE_INITIALIZED) return;
                track = local;
                local.play();
                while (playing) {
                    byte[] pcm = received.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (pcm != null) local.write(pcm, 0, pcm.length);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Throwable ignored) {
            } finally {
                track = null;
                if (local != null) {
                    try { local.stop(); } catch (Throwable ignored) {}
                    try { local.release(); } catch (Throwable ignored) {}
                }
                playing = false;
            }
        }, "yuanxie-voice-play");
        playbackThread.setDaemon(true);
        playbackThread.start();
    }

    public static synchronized void stopPlayback() {
        playing = false;
        Thread t = playbackThread;
        playbackThread = null;
        if (t != null) t.interrupt();
        received.clear();
    }

    public synchronized boolean startMic() {
        if (recording) return true;
        if (Build.VERSION.SDK_INT >= 23 && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false;
        try {
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) return false;
            int chunk = RATE * CHUNK_MS / 1000 * 2;
            record = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build())
                    .setBufferSizeInBytes(Math.max(min * 2, chunk * 4))
                    .build();
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                releaseRecord();
                return false;
            }
            record.startRecording();
            recording = true;
            captureThread = new Thread(() -> capture(chunk), "yuanxie-voice-capture");
            captureThread.setDaemon(true);
            captureThread.start();
            return true;
        } catch (Throwable ignored) {
            stopMic();
            return false;
        }
    }

    private void capture(int chunk) {
        byte[] buf = new byte[chunk];
        try {
            while (recording) {
                AudioRecord r = record;
                if (r == null) break;
                int n = r.read(buf, 0, buf.length);
                if (n > 0 && sender != null) {
                    byte[] packet = new byte[n];
                    System.arraycopy(buf, 0, packet, 0, n);
                    sender.send(packet);
                } else if (n < 0) break;
            }
        } catch (Throwable ignored) {
        } finally {
            recording = false;
            releaseRecord();
        }
    }

    public synchronized void stopMic() {
        recording = false;
        Thread t = captureThread;
        captureThread = null;
        if (t != null) t.interrupt();
        releaseRecord();
    }

    public synchronized boolean isRecording() { return recording; }

    private synchronized void releaseRecord() {
        AudioRecord r = record;
        record = null;
        if (r != null) {
            try { if (r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) r.stop(); } catch (Throwable ignored) {}
            try { r.release(); } catch (Throwable ignored) {}
        }
    }
}
