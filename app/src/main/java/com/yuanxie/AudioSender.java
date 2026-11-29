package com.yuanxie;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 有界音频发送器。
 *
 * 声音和画面的容忍度完全不同：画面慢一拍还能看，声音慢一拍就是「对不上口型」。
 * 所以这里的原则是「宁可丢一包，也不排队」：
 *
 *  - 队列最多只放 {@link #MAX_PACKETS} 包（100ms 一包，约 400ms）
 *  - 入队时先扔掉已经过期的包，再按「丢最旧」腾位置
 *  - 出队发送前再检查一次年龄，过期就直接丢，不补发
 *  - 底层发送失败只计数，不重试；下一包本来就会覆盖它
 *
 * 这样音频永远不会长期积压，也不会因为采集线程被阻塞而反过来拖慢画面。
 */
public final class AudioSender {

    public interface Transport {
        /** 返回 false 表示底层队列满或未连接。 */
        boolean send(byte[] packet);

        /** H1：音频走优先通道（直连时排到视频分片前面），默认退回普通发送。 */
        default boolean sendAudio(byte[] packet) { return send(packet); }
    }

    /** 最多保留约 400ms 的声音。 */
    static final int MAX_PACKETS = 4;
    /** 超过这个年龄的包已经没意义了。 */
    static final long MAX_AGE_MS = 350;

    private static final class Packet {
        final byte[] data;
        final long atMs;

        Packet(byte[] data, long atMs) {
            this.data = data;
            this.atMs = atMs;
        }
    }

    private final Transport transport;
    private final Object lock = new Object();
    private final ArrayDeque<Packet> queue = new ArrayDeque<>();
    private final AtomicLong sent = new AtomicLong();
    /** H6：最近一个窗口内实际发出的音频字节速率（含包头），用于扣减视频预算。 */
    private final AtomicLong sentBytes = new AtomicLong();
    private volatile long windowStartMs;
    private volatile long windowBytes;
    private volatile long actualBytesPerSec;
    private final AtomicLong droppedFull = new AtomicLong();
    private final AtomicLong droppedStale = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    private volatile boolean running;
    private Thread thread;

    public AudioSender(Transport transport) {
        this.transport = transport;
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "yx-audio-tx");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        synchronized (lock) {
            queue.clear();
            lock.notifyAll();
        }
        Thread t = thread;
        thread = null;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 非阻塞入队。返回 false 表示这包被丢弃（已计入统计）。
     * 永远不会阻塞采集线程，也永远不会让队列超过上限。
     */
    public boolean offer(byte[] packet) {
        if (packet == null || packet.length == 0) return false;
        synchronized (lock) {
            long now = System.currentTimeMillis();
            while (!queue.isEmpty() && now - queue.peekFirst().atMs > MAX_AGE_MS) {
                queue.pollFirst();
                droppedStale.incrementAndGet();
            }
            while (queue.size() >= MAX_PACKETS) {
                queue.pollFirst();
                droppedFull.incrementAndGet();
            }
            queue.addLast(new Packet(packet, now));
            lock.notifyAll();
            return true;
        }
    }

    private void loop() {
        while (running) {
            Packet p;
            synchronized (lock) {
                while (running && queue.isEmpty()) {
                    try {
                        lock.wait(200);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (!running) return;
                p = queue.pollFirst();
            }
            if (p == null) continue;
            if (System.currentTimeMillis() - p.atMs > MAX_AGE_MS) {
                droppedStale.incrementAndGet();
                continue;
            }
            try {
                if (transport.sendAudio(p.data)) {
                    sent.incrementAndGet();
                    sentBytes.addAndGet(p.data.length);
                    noteBytes(p.data.length);
                } else failed.incrementAndGet();
            } catch (Throwable t) {
                failed.incrementAndGet();
            }
        }
    }

    /** 记一次发送，按 1 秒窗口滚动计算真实音频码率。 */
    private void noteBytes(int n) {
        long now = System.currentTimeMillis();
        synchronized (lock) {
            if (windowStartMs == 0) windowStartMs = now;
            windowBytes += n;
            long dt = now - windowStartMs;
            if (dt >= 1000) {
                actualBytesPerSec = windowBytes * 1000L / dt;
                windowBytes = 0;
                windowStartMs = now;
            }
        }
    }

    /** H6：实际音频码率（字节/秒）；0 表示还没有足够样本。 */
    public long actualBytesPerSec() { return actualBytesPerSec; }

    public long sentPackets() { return sent.get(); }

    public long droppedFullPackets() { return droppedFull.get(); }

    public long droppedStalePackets() { return droppedStale.get(); }

    public long failedPackets() { return failed.get(); }

    /** 当前等待发送的包数；测试和诊断用。 */
    public int queuedPackets() {
        synchronized (lock) { return queue.size(); }
    }
}
