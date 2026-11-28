package com.yuanxie;

import java.util.ArrayDeque;

/**
 * 视频发送调度器（JPEG 和 H.264 共用）。
 *
 * 发送线程对取出的帧拥有所有权（inFlight），生产者不能再淘汰它。
 * H.264 按 WAIT_CONFIG → WAIT_IDR → STREAMING 恢复，配置包不参与普通淘汰。
 */
public final class VideoSender {

    public interface Transport {
        boolean send(byte[] packet);
        long queuedBytes();
        boolean connected();
    }

    public interface Listener {
        void onNeedKeyFrame();
        void onCongestion();
    }

    private static final int MAX_FRAMES = 2;
    /** 与单帧上限对齐：普通帧不超过队列预算，关键帧/配置可以单独放行到 512KB。 */
    private static final long MAX_BYTES = 512 * 1024;
    private static final long KEY_MAX_BYTES = 512 * 1024;
    private static final int STATE_WAIT_CONFIG = 0;
    private static final int STATE_WAIT_IDR = 1;
    private static final int STATE_STREAMING = 2;

    static final class Frame {
        final byte[] packet;
        final boolean key;
        final boolean config;
        final int seq;
        final long enqueuedAtMs;
        Frame(byte[] p, boolean k, boolean c, int s) {
            packet = p; key = k; config = c; seq = s;
            enqueuedAtMs = System.currentTimeMillis();
        }
    }

    private final Transport transport;
    private final Listener listener;
    private final Object lock = new Object();
    private final ArrayDeque<Frame> queue = new ArrayDeque<>();

    private volatile boolean running;
    private Thread thread;
    private long queuedBytes;
    private long inFlightBytes;
    private Frame inFlight;

    private volatile boolean h264;
    private volatile int targetBytesPerSec = 320 * 1024;
    private volatile long measuredBps = 320 * 1024;

    private long nextSendAtNanos;
    private volatile long instantBps;
    private volatile long lastSendAtMs;
    private volatile long lastDropAtMs;

    private long sentFrames;
    private long sentBytes;
    private long droppedFrames;
    private volatile int lastOfferedSeq;
    private volatile int lastSentSeq = -1;
    private int streamState = STATE_STREAMING;
    private Frame heldConfig;

    public VideoSender(Transport t, Listener l) {
        this.transport = t;
        this.listener = l;
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "yx-video-send");
        thread.setDaemon(true);
        thread.start();
    }

    public void setH264(boolean v) {
        h264 = v;
        if (v) enterWaitConfig();
    }

    public void setTargetBytesPerSec(int v) {
        targetBytesPerSec = Math.max(64 * 1024, Math.min(8 * 1024 * 1024, v));
    }

    public int targetBytesPerSec() { return targetBytesPerSec; }

    public boolean offer(byte[] packet, boolean keyFrame, int seq) {
        return offer(packet, keyFrame, false, seq);
    }

    public boolean offer(byte[] packet, boolean keyFrame, boolean config, int seq) {
        if (packet == null || packet.length == 0) return false;
        lastOfferedSeq = seq;
        if (!transport.connected()) return false;
        long limit = (keyFrame || config) ? KEY_MAX_BYTES : MAX_BYTES;
        if (packet.length > limit) {
            droppedFrames++;
            if (h264) enterWaitConfig();
            notifyCongestion();
            return false;
        }
        boolean dropped = false;
        synchronized (lock) {
            if (h264 && config) {
                heldConfig = new Frame(packet, true, true, seq);
                lock.notifyAll();
                return true;
            }
            if (h264) {
                if (streamState == STATE_WAIT_CONFIG) {
                    droppedFrames++;
                    return false;
                }
                if (streamState == STATE_WAIT_IDR && !keyFrame) {
                    droppedFrames++;
                    return false;
                }
                if (streamState == STATE_STREAMING && lastSentSeq >= 0 && seq > lastSentSeq + 1) {
                    dropped = true;
                    enterWaitConfigLocked();
                }
                long delay = estimatedQueueDelayMsLocked();
                if (!keyFrame && delay > 200) {
                    droppedFrames++;
                    dropped = true;
                    enterWaitConfigLocked();
                    notifyCongestion();
                    return false;
                }
                if (!keyFrame && delay > 150) {
                    droppedFrames++;
                    notifyCongestion();
                    return false;
                }
            }
            while (queue.size() >= MAX_FRAMES || queuedBytes + packet.length > MAX_BYTES) {
                Frame old = queue.pollFirst();
                if (old == null) break;
                queuedBytes -= old.packet.length;
                droppedFrames++;
                dropped = true;
                if (h264) enterWaitConfigLocked();
            }
            if (!h264 && queuedBytes + packet.length > MAX_BYTES) {
                droppedFrames++;
                return false;
            }
            queue.addLast(new Frame(packet, keyFrame, false, seq));
            queuedBytes += packet.length;
            if (h264 && keyFrame && streamState == STATE_WAIT_IDR) {
                streamState = STATE_STREAMING;
            }
            lock.notifyAll();
        }
        if (dropped) {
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
                while (running && queue.isEmpty() && heldConfig == null && inFlight == null) {
                    try { lock.wait(150); } catch (InterruptedException e) { return; }
                }
                if (!running) return;
                if (inFlight != null) {
                    f = inFlight;
                } else if (heldConfig != null && (streamState == STATE_WAIT_CONFIG || streamState == STATE_WAIT_IDR)) {
                    f = heldConfig;
                    heldConfig = null;
                    inFlight = f;
                    inFlightBytes = f.packet.length;
                } else {
                    f = queue.pollFirst();
                    if (f == null) continue;
                    queuedBytes -= f.packet.length;
                    if (queuedBytes < 0) queuedBytes = 0;
                    inFlight = f;
                    inFlightBytes = f.packet.length;
                }
            }
            if (!transport.connected()) {
                dropAllAndSync();
                continue;
            }
            pace(f.packet.length);
            boolean ok;
            try {
                ok = transport.send(f.packet);
            } catch (Throwable t) {
                ok = false;
            }
            synchronized (lock) {
                if (inFlight == f) {
                    inFlight = null;
                    inFlightBytes = 0;
                }
                if (h264 && f.config && ok && streamState == STATE_WAIT_CONFIG) {
                    streamState = STATE_WAIT_IDR;
                }
            }
            if (ok) {
                sentFrames++;
                sentBytes += f.packet.length;
                secondBytes += f.packet.length;
                if (!f.config) lastSentSeq = f.seq;
                lastSendAtMs = System.currentTimeMillis();
            } else {
                droppedFrames++;
                lastDropAtMs = System.currentTimeMillis();
                if (h264) enterWaitConfig();
                needSync();
                notifyCongestion();
            }
            long now = System.currentTimeMillis();
            if (now - lastSecond >= 1000) {
                instantBps = secondBytes * 1000L / Math.max(1, now - lastSecond);
                if (instantBps > 0) measuredBps = instantBps;
                lastSecond = now;
                secondBytes = 0;
            }
        }
    }

    /** 单调时钟令牌：睡满这一帧的预算，不设 120ms 上限提前放行。 */
    private void pace(int bytes) {
        int rate = targetBytesPerSec;
        if (rate <= 0) return;
        long now = System.nanoTime();
        long cost = (long) (bytes * 1_000_000_000.0 / rate);
        if (nextSendAtNanos <= 0) nextSendAtNanos = now;
        if (now < nextSendAtNanos) {
            long sleepMs = (nextSendAtNanos - now) / 1_000_000L;
            if (sleepMs > 0) {
                try { Thread.sleep(sleepMs); } catch (InterruptedException ignored) {}
            }
            now = System.nanoTime();
        }
        nextSendAtNanos = Math.max(now, nextSendAtNanos) + cost;
    }

    private long estimatedQueueDelayMsLocked() {
        long q = queuedBytes + inFlightBytes;
        long net = 0;
        try { net = Math.max(0, transport.queuedBytes()); } catch (Throwable ignored) {}
        long bps = measuredBps > 0 ? measuredBps : Math.max(1, targetBytesPerSec);
        return (q + net) * 1000L / bps;
    }

    private void enterWaitConfig() {
        synchronized (lock) { enterWaitConfigLocked(); }
        needSync();
    }

    private void enterWaitConfigLocked() {
        if (!h264) return;
        streamState = STATE_WAIT_CONFIG;
        queue.clear();
        queuedBytes = 0;
    }

    private void dropAllAndSync() {
        synchronized (lock) {
            droppedFrames += queue.size();
            queue.clear();
            queuedBytes = 0;
            inFlight = null;
            inFlightBytes = 0;
            if (h264) streamState = STATE_WAIT_CONFIG;
        }
        lastDropAtMs = System.currentTimeMillis();
        if (h264) needSync();
    }

    private final java.util.concurrent.atomic.AtomicBoolean inSync =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private void needSync() {
        Listener l = listener;
        if (l == null) return;
        if (!inSync.compareAndSet(false, true)) return;
        try { l.onNeedKeyFrame(); } catch (Throwable ignored) {
        } finally { inSync.set(false); }
    }

    private void notifyCongestion() {
        Listener l = listener;
        if (l != null) {
            try { l.onCongestion(); } catch (Throwable ignored) {}
        }
    }

    public long queuedBytes() {
        synchronized (lock) { return queuedBytes + inFlightBytes; }
    }

    public int queuedFrames() {
        synchronized (lock) { return queue.size() + (inFlight == null ? 0 : 1); }
    }

    public long droppedFrames() { return droppedFrames; }
    public long sentFrames() { return sentFrames; }
    public long sentBytes() { return sentBytes; }
    public long instantBps() { return instantBps; }
    public long lastSendAtMs() { return lastSendAtMs; }
    public long lastDropAtMs() { return lastDropAtMs; }
    public int lastSentSeq() { return lastSentSeq; }
    public int lastOfferedSeq() { return lastOfferedSeq; }

    public boolean stalled() {
        return queuedFrames() > 0 && lastSendAtMs > 0
                && System.currentTimeMillis() - lastSendAtMs > 1500;
    }

    public void stop() {
        running = false;
        synchronized (lock) {
            queue.clear();
            queuedBytes = 0;
            inFlight = null;
            inFlightBytes = 0;
            heldConfig = null;
            lock.notifyAll();
        }
        Thread t = thread;
        thread = null;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
    }
}
