package com.yuanxie;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.util.concurrent.LinkedBlockingQueue;

/**
 * 播放对方传来的声音。
 *
 * 用一个小的抖动缓冲：网络来的包不会完全均匀，直接播会断断续续，
 * 先攒一小段再连续播，听感会平稳很多。
 */
public class AudioPlay {

    /** 采样率：默认和对方保持一致 */
    private final int rate;
    /** 声道数：1 单声道 */
    private final int channels;

    /** 抖动缓冲：攒够这么多字节才开始播（约 120ms 的声音） */
    private final int jitterBytes;
    /** 队列上限：超过就丢最旧的，宁可丢也不要越拖越久 */
    private final int maxQueueBytes;

    private volatile boolean running;
    private AudioTrack track;
    private Thread thread;
    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
    private volatile int queuedBytes = 0;

    public AudioPlay() {
        this(AudioShare.RATE, AudioShare.CHANNELS);
    }

    public AudioPlay(int rate, int channels) {
        this.rate = rate > 0 ? rate : AudioShare.RATE;
        this.channels = channels > 0 ? channels : AudioShare.CHANNELS;
        this.jitterBytes = this.rate * 2 * this.channels / 1000 * 120;
        this.maxQueueBytes = this.rate * 2 * this.channels * 2;
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "yuanxie-play");
        thread.setDaemon(true);
        thread.start();
    }

    /** 收到一段声音，丢进缓冲队列。 */
    public void feed(byte[] pcm) {
        if (!running || pcm == null || pcm.length == 0) return;
        if (queuedBytes > maxQueueBytes) {
            // 积压太多说明网络跟不上，丢掉最旧的，保证听到的是最新的
            byte[] old = queue.poll();
            if (old != null) queuedBytes -= old.length;
        }
        if (queue.offer(pcm)) queuedBytes += pcm.length;
    }

    private void loop() {
        try {
            int minBuf = AudioTrack.getMinBufferSize(rate,
                    channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = rate;
            int bufSize = Math.max(minBuf * 2, jitterBytes * 2);

            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(channels == 1
                                    ? AudioFormat.CHANNEL_OUT_MONO
                                    : AudioFormat.CHANNEL_OUT_STEREO)
                            .build())
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();

            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                running = false;
                release();
                return;
            }

            track.play();

            boolean started = false;
            while (running) {
                byte[] data = queue.poll();
                if (data == null) {
                    Thread.sleep(8);
                    continue;
                }
                // 先攒够缓冲再开始播，避免开头就断
                if (!started) {
                    if (queuedBytes < jitterBytes) {
                        queue.offer(data);
                        Thread.sleep(8);
                        continue;
                    }
                    started = true;
                }
                queuedBytes -= data.length;
                if (queuedBytes < 0) queuedBytes = 0;
                track.write(data, 0, data.length);
            }
        } catch (InterruptedException ignored) {
        } catch (Throwable ignored) {
            // 播放失败只是没声音，不能影响画面
        } finally {
            running = false;
            release();
        }
    }

    private void release() {
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try { t.stop(); } catch (Throwable ignored) {}
            try { t.release(); } catch (Throwable ignored) {}
        }
    }

    public void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
        queue.clear();
        queuedBytes = 0;
        release();
    }

    public boolean isRunning() { return running; }
}
