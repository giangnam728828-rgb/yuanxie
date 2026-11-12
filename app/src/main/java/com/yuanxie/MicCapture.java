package com.yuanxie;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;

/**
 * 采集麦克风：把说话的声音、周围的声音传给对方。
 *
 * 这是「语音通话」的一半。另一半是 {@link AudioPlay}（把对方的声音播出来）。
 *
 * 几个关键取舍：
 *  - 采样率 16000 / 单声道：语音够清楚，码率只有 32KB/s，和画面的带宽比起来很小
 *  - 只要 VOICE_COMMUNICATION 麦克风源，它会顺带做回声消除和降噪，
 *    否则对方的声音从扬声器出来又会被自己的麦克风收回去，变成刺耳的回声
 *  - 采集失败就只是没有声音，绝不影响画面传输
 *  - 麦克风被别的应用占用（正在打电话、录音）时不硬抢，等一会儿再重试
 */
public class MicCapture {

    /** 采样率：语音通讯的标准值 */
    public static final int RATE = 16000;
    /** 单声道 */
    public static final int CHANNELS = 1;
    /** 每包 100ms，和系统声音的包长一致，两路声音节奏也一致 */
    private static final int CHUNK_MS = 100;

    public interface Sink {
        /** 收到一段 PCM（16bit 小端） */
        void onMic(byte[] pcm);
    }

    private final Context ctx;
    private final Sink sink;
    private final int source;

    private volatile boolean running;
    private AudioRecord record;
    private Thread thread;
    /** 回声消除：把「喇叭里放出来的对方声音」从麦克风里减掉，否则会来回回声 */
    private android.media.audiofx.AcousticEchoCanceler aec;
    /** 降噪：去掉风扇、马路等持续背景噪音 */
    private android.media.audiofx.NoiseSuppressor ns;
    /** 通话模式：采集是否真的在跑（给界面显示用） */
    private volatile boolean capturing;

    public MicCapture(Context ctx, Sink sink) {
        this.ctx = ctx == null ? null : ctx.getApplicationContext();
        this.sink = sink;
        this.source = MediaRecorder.AudioSource.VOICE_COMMUNICATION;
    }

    /** 现在这段代码有没有可能用上麦克风（权限另行检查）。 */
    public static boolean supported() {
        return Build.VERSION.SDK_INT >= 23;
    }

    @SuppressLint("MissingPermission")
    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "yuanxie-mic");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        byte[] buf = null;
        int chunkBytes = RATE * CHUNK_MS / 1000 * 2;   // 16bit = 每样本 2 字节

        while (running) {
            try {
                AudioFormat fmt = new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build();

                int minBuf = AudioRecord.getMinBufferSize(RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                if (minBuf <= 0) minBuf = RATE;

                // 缓冲留够，避免系统丢数据造成断续
                int bufSize = Math.max(minBuf * 2, RATE * 2);

                record = new AudioRecord.Builder()
                        .setAudioSource(source)
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(bufSize)
                        .build();

                if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                    // 麦克风被占用或被系统拒绝：等一会儿再试，别死循环空转
                    release();
                    sleepQuietly(1500);
                    continue;
                }

                record.startRecording();
                attachFx();
                capturing = true;
                if (buf == null) buf = new byte[chunkBytes];

                int filled = 0;
                while (running) {
                    int n = record.read(buf, filled, chunkBytes - filled);
                    if (!running) break;
                    if (n > 0) {
                        filled += n;
                        if (filled >= chunkBytes) {
                            byte[] out = new byte[chunkBytes];
                            System.arraycopy(buf, 0, out, 0, chunkBytes);
                            if (sink != null) sink.onMic(out);
                            filled = 0;
                        }
                    } else if (n < 0) {
                        // 读失败：通常是设备被抢走或权限被撤，重来一轮
                        break;
                    } else {
                        sleepQuietly(10);
                    }
                }
            } catch (Throwable ignored) {
                // 任何异常都只是没有麦克风声音，不能影响画面
            } finally {
                capturing = false;
                release();
            }

            if (!running) break;
            // 退出内层循环但仍在运行，说明需要重建，稍等再试
            sleepQuietly(800);
        }

        release();
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    /**
     * 给这次录音挂上系统自带的回声消除和降噪。
     *
     * 为什么用系统效果器、而不是把手机切到「通话模式」：
     * 切成通话模式会连带改变扬声器的输出（对方那边听音乐、看视频的声音会变小变闷），
     * 而效果器只作用于这一条录音通道，不影响手机的其他声音。
     * 机型不支持就默默跳过，只是回声稍多，不影响能不能通话。
     */
    private void attachFx() {
        AudioRecord r = record;
        if (r == null) return;
        int session = -1;
        try { session = r.getAudioSessionId(); } catch (Throwable ignored) {}
        if (session == -1 || session == 0) return;
        try {
            if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                aec = android.media.audiofx.AcousticEchoCanceler.create(session);
                if (aec != null) aec.setEnabled(true);
            }
        } catch (Throwable ignored) {}
        try {
            if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                ns = android.media.audiofx.NoiseSuppressor.create(session);
                if (ns != null) ns.setEnabled(true);
            }
        } catch (Throwable ignored) {}
    }

    private void detachFx() {
        android.media.audiofx.AcousticEchoCanceler a = aec;
        aec = null;
        if (a != null) {
            try { a.setEnabled(false); } catch (Throwable ignored) {}
            try { a.release(); } catch (Throwable ignored) {}
        }
        android.media.audiofx.NoiseSuppressor n = ns;
        ns = null;
        if (n != null) {
            try { n.setEnabled(false); } catch (Throwable ignored) {}
            try { n.release(); } catch (Throwable ignored) {}
        }
    }

    private void release() {
        detachFx();
        AudioRecord r = record;
        record = null;
        if (r != null) {
            try { if (r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) r.stop(); } catch (Throwable ignored) {}
            try { r.release(); } catch (Throwable ignored) {}
        }
    }

    /** 停止采集，释放麦克风。 */
    public void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
        release();
    }

    public boolean isRunning() { return running; }

    /** 采集线程是否真的在录（可能因为麦克风被占用暂时没在录）。 */
    public boolean isCapturing() { return capturing; }
}
