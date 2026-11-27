package com.yuanxie;

import java.util.ArrayDeque;

/**
 * 视频发送调度器（JPEG 和 H.264 共用）。
 *
 * 为什么必须有它：
 * 以前抓帧线程直接往网络里塞帧，网络一慢帧就全堆在 OkHttp 的发送缓冲里，
 * 排队的帧越来越旧，对方看到的画面就越来越滞后 —— 「越用越卡、延迟越积越高」
 * 的根因就是这个。现在所有视频数据都先经过这里：
 *
 *  - 队列有硬上限（约 1~2 帧），超出就丢，绝不无限堆积
 *  - JPEG 丢的是旧帧，只保留最新的一帧，恢复后直接发新画面
 *  - H.264 不能随便丢：P 帧依赖前面的参考帧，丢一帧后面全花。
 *    所以一旦丢帧就清空队列、标记需要重新同步，由上层立刻补关键帧 + SPS/PPS，
 *    从新的关键帧重新开始
 *  - 发送按目标码率节流（pace），上行不会被塞满，音频和控制消息就不会被视频堵住
 *  - 音频/控制消息完全不经过这个队列，天然优先
 *
 * 队列满、发送失败、底层队列堆积都算拥塞信号，会回调给上层去降档。
 */
public final class VideoSender {

    /** 真正把数据发出去的通道（中继 WebSocket 或直连 TCP）。 */
    public interface Transport {
        boolean send(byte[] packet);

        /** 底层还有多少字节没发出去；拿不到返回 -1。 */
        long queuedBytes();

        boolean connected();
    }

    /** 发送过程中的事件回调，都在发送线程上调用。 */
    public interface Listener {
        /** H.264 丢帧后需要立刻要一个关键帧，并重发 SPS/PPS。 */
        void onNeedKeyFrame();

        /** 发生拥塞（队列满 / 发送失败 / 底层堆积），上层应当降档。 */
        void onCongestion();
    }

    /** 队列上限：最多 2 帧、最多 320KB。大约就是一两帧画面，再多就一定过期了。 */
    private static final int MAX_FRAMES = 2;
    private static final long MAX_BYTES = 320 * 1024;

    private static final class Frame {
        final byte[] packet;
        final boolean key;
        final int seq;
        Frame(byte[] p, boolean k, int s) { packet = p; key = k; seq = s; }
    }

    private final Transport transport;
    private final Listener listener;
    private final Object lock = new Object();
    private final ArrayDeque<Frame> queue = new ArrayDeque<>();

    private volatile boolean running;
    private Thread thread;
    private long queuedBytes;

    private volatile boolean h264;
    /** 目标码率（字节/秒），发送节流用；JPEG 模式下就是 bytesPerSecond */
    private volatile int targetBytesPerSec = 320 * 1024;

    private long lastSendNanos;
    private long windowStart;
    private long windowBytes;
    private volatile long instantBps;
    private volatile long lastSendAtMs;
    private volatile long lastDropAtMs;

    // 统计
    private long sentFrames;
    private long sentBytes;
    private long droppedFrames;
    private volatile int lastOfferedSeq;
    private volatile int lastSentSeq;

    public VideoSender(Transport t, Listener l) {
        this.transport = t;
        this.listener = l;
    }

    public void start() {
        if (running) return;
        running = true;
        windowStart = System.currentTimeMillis();
        thread = new Thread(this::loop, "yx-video-send");
        thread.setDaemon(true);
        thread.start();
    }

    public void setH264(boolean v) { h264 = v; }

    public void setTargetBytesPerSec(int v) {
        targetBytesPerSec = Math.max(64 * 1024, Math.min(8 * 1024 * 1024, v));
    }

    public int targetBytesPerSec() { return targetBytesPerSec; }

    /**
     * 投递一帧。
     *
     * @return true 表示进了队列等待发送；false 表示被丢弃（拥塞或没连上）
     */
    public boolean offer(byte[] packet, boolean keyFrame, int seq) {
        if (packet == null || packet.length == 0) return false;
        lastOfferedSeq = seq;
        if (!transport.connected()) {
            // 没连上就直接丢：攒着只会让对方连上后被一堆旧画面淹。
            // 这不是拥塞，所以不记丢帧数，否则「没人看」也会被当成网络差而降画质。
            return false;
        }
        boolean dropped = false;
        synchronized (lock) {
            while (queue.size() >= MAX_FRAMES || queuedBytes + packet.length > MAX_BYTES) {
                Frame old = queue.pollFirst();
                if (old == null) break;
                queuedBytes -= old.packet.length;
                droppedFrames++;
                dropped = true;
            }
            queue.addLast(new Frame(packet, keyFrame, seq));
            queuedBytes += packet.length;
            lock.notifyAll();
        }
        if (dropped) {
            // H.264 丢了任意一帧，后面的 P 帧就解不出来了：立刻要关键帧
            if (h264) needSync();
            notifyCongestion();
        }
        return true;
    }

    private void loop() {
        long lastSecond = System.currentTimeMillis();
        long secondBytes = 0;
        while (running) {
            Frame f;
            synchronized (lock) {
                while (running && queue.isEmpty()) {
                    try { lock.wait(150); } catch (InterruptedException e) { return; }
                }
                if (!running) return;
                f = queue.peekFirst();
            }
            if (f == null) continue;

            if (!transport.connected()) {
                // 连接没了：清空队列，H.264 标记需要重新同步
                dropAllAndSync();
                continue;
            }

            // 按目标码率节流，别把上行塞满
            pace(f.packet.length);

            boolean ok;
            try {
                ok = transport.send(f.packet);
            } catch (Throwable t) {
                ok = false;
            }

            synchronized (lock) {
                if (!queue.isEmpty() && queue.peekFirst() == f) queue.pollFirst();
                queuedBytes -= f.packet.length;
                if (queuedBytes < 0) queuedBytes = 0;
            }

            if (ok) {
                sentFrames++;
                sentBytes += f.packet.length;
                secondBytes += f.packet.length;
                lastSentSeq = f.seq;
                lastSendAtMs = System.currentTimeMillis();
            } else {
                droppedFrames++;
                lastDropAtMs = System.currentTimeMillis();
                if (h264) needSync();
                notifyCongestion();
            }

            long now = System.currentTimeMillis();
            if (now - lastSecond >= 1000) {
                instantBps = secondBytes * 1000L / Math.max(1, now - lastSecond);
                lastSecond = now;
                secondBytes = 0;
            }
        }
    }

    /** 简单匀速节流：发一帧就睡够这帧「理论传输时间」，避免瞬时把带宽打满。 */
    private void pace(int bytes) {
        int rate = targetBytesPerSec;
        if (rate <= 0) return;
        long now = System.nanoTime();
        long costNanos = (long) (bytes * 1_000_000_000.0 / rate);
        long due = lastSendNanos + costNanos;
        if (lastSendNanos > 0 && now < due) {
            long sleepMs = (due - now) / 1_000_000L;
            if (sleepMs > 0) {
                try { Thread.sleep(Math.min(sleepMs, 120)); } catch (InterruptedException ignored) {}
            }
        }
        lastSendNanos = Math.max(now, due);
    }

    private void dropAllAndSync() {
        synchronized (lock) {
            if (!queue.isEmpty()) {
                droppedFrames += queue.size();
                queue.clear();
                queuedBytes = 0;
            }
        }
        lastDropAtMs = System.currentTimeMillis();
        if (h264) needSync();
    }

    private final java.util.concurrent.atomic.AtomicBoolean inSync =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * 请求重新同步（关键帧 + 配置）。
     *
     * 带重入保护：监听者收到通知后可能会立刻补发 SPS/PPS、又触发一次丢帧，
     * 没有这个标记就会无限递归下去。
     */
    private void needSync() {
        Listener l = listener;
        if (l == null) return;
        if (!inSync.compareAndSet(false, true)) return;
        try {
            l.onNeedKeyFrame();
        } catch (Throwable ignored) {
        } finally {
            inSync.set(false);
        }
    }

    private void notifyCongestion() {
        Listener l = listener;
        if (l != null) {
            try { l.onCongestion(); } catch (Throwable ignored) {}
        }
    }

    public long queuedBytes() {
        synchronized (lock) { return queuedBytes; }
    }

    public int queuedFrames() {
        synchronized (lock) { return queue.size(); }
    }

    public long droppedFrames() { return droppedFrames; }

    public long sentFrames() { return sentFrames; }

    public long sentBytes() { return sentBytes; }

    public long instantBps() { return instantBps; }

    public long lastSendAtMs() { return lastSendAtMs; }

    public long lastDropAtMs() { return lastDropAtMs; }

    public int lastSentSeq() { return lastSentSeq; }

    public int lastOfferedSeq() { return lastOfferedSeq; }

    /** 队列里有东西、但已经 1.5 秒没发出去 —— 链路卡住了。 */
    public boolean stalled() {
        return queuedFrames() > 0 && lastSendAtMs > 0
                && System.currentTimeMillis() - lastSendAtMs > 1500;
    }

    public void stop() {
        running = false;
        synchronized (lock) {
            queue.clear();
            queuedBytes = 0;
            lock.notifyAll();
        }
        Thread t = thread;
        thread = null;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
    }
}
