package com.yuanxie;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.os.Build;

/**
 * 抓取手机正在播放的声音，交给对方听。
 *
 * 只抓「系统播放的声音」——也就是对方手机里正在放的东西（视频、提示音等）。
 * 不录麦克风，不采集环境音，因此不需要录音权限，也不会和通话冲突。
 *
 * 注意几个系统层面的限制（不是代码问题）：
 *  - 需要安卓 10（API 29）以上，低版本系统没有这个接口
 *  - 部分应用会主动声明「不允许被录制」，这类应用的声音抓不到（会是静音）
 *  - 通话类声音（电话、语音通话）系统禁止录制
 */
public class AudioShare {

    /** 采样率：16000 足够听清人声和提示音，数据量又小 */
    public static final int RATE = 16000;
    /** 单声道，省一半带宽 */
    public static final int CHANNELS = 1;
    /** 每包时长（毫秒）。100ms 一包，抖动小又不会太碎 */
    private static final int CHUNK_MS = 100;

    public interface Sink {
        /** 收到一段 PCM 数据 */
        void onAudio(byte[] pcm);
    }

    private final MediaProjection projection;
    private final Sink sink;

    private volatile boolean running;
    private AudioRecord record;
    private Thread thread;

    public AudioShare(Context ctx, MediaProjection projection, Sink sink) {
        this.projection = projection;
        this.sink = sink;
    }

    /** 当前系统是否支持抓取播放声音。 */
    public static boolean supported() {
        return Build.VERSION.SDK_INT >= 29;
    }

    @SuppressLint("MissingPermission")
    public void start() {
        if (!supported() || running) return;
        running = true;
        thread = new Thread(this::loop, "yuanxie-audio");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        try {
            AudioPlaybackCaptureConfiguration cfg =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                            // 抓所有应用播放的声音；个别应用会拒绝，属正常
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build();

            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build();

            int minBuf = AudioRecord.getMinBufferSize(RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = RATE;   // 兜底

            // 缓冲取够大，避免采集被丢数据导致声音断断续续
            int bufSize = Math.max(minBuf * 2, RATE * 2);

            record = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufSize)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();

            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                // 这台手机不支持抓播放声音（或被系统禁止）
                running = false;
                release();
                return;
            }

            record.startRecording();

            int chunkBytes = RATE * CHUNK_MS / 1000 * 2;   // 16bit = 2 字节/样本
            byte[] buf = new byte[chunkBytes];
            int filled = 0;

            while (running) {
                int n = record.read(buf, filled, chunkBytes - filled);
                if (n > 0) {
                    filled += n;
                    if (filled >= chunkBytes) {
                        byte[] out = new byte[chunkBytes];
                        System.arraycopy(buf, 0, out, 0, chunkBytes);
                        if (sink != null) sink.onAudio(out);
                        filled = 0;
                    }
                } else if (n < 0) {
                    // 读取出错（通常是投影结束），退出
                    break;
                }
            }
        } catch (Throwable ignored) {
            // 任何异常都只是没有声音，不能影响画面传输
        } finally {
            running = false;
            release();
        }
    }

    private void release() {
        AudioRecord r = record;
        record = null;
        if (r != null) {
            try { if (r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) r.stop(); } catch (Throwable ignored) {}
            try { r.release(); } catch (Throwable ignored) {}
        }
    }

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
}
