package com.yuanxie;

import java.util.ArrayDeque;
import java.util.List;

/**
 * 统一发送调度器（v9 阶段 B）。
 *
 * 问题：v8 只有 DirectLink 有优先级，Signal 的 WebSocket 中继路径是
 * 谁先调 {@code WebSocket.send()} 谁先走。视频分片一旦全部提交给 OkHttp，
 * 后到的触控消息只能排在几十个分片后面，滑动严重迟滞。
 *
 * 做法：
 *  - 所有中继发送（控制 / 音频 / 视频分片）都经过这一个调度器，
 *    不再有任何调用线程直接调 {@code WebSocket.send()}。
 *  - 三个优先级：P0 触控与控制、P1 音频、P2 视频分片；同级保持 FIFO。
 *  - 一个专用调度线程每次只提交一条消息或一个视频分片。
 *  - 提交一个视频分片后检查底层待发字节（{@link Sink#queuedBytes()}）：
 *    超过高水位就暂停提交后续分片，等底层队列降到低水位、或 200ms 超时；
 *    等待期间一旦有 P0/P1 到来，立刻先发控制消息。
 *  - 初始只允许约一个分片处于底层待发状态（高水位 16KB、低水位 2KB，
 *    分片本身通常 2～8KB），底层队列永远不会被整帧视频一次性填满。
 *  - 一帧视频以「帧任务」投递：分片逐个发送，分片之间重新检查 P0，
 *    同帧分片顺序不变，不同帧也不插队（P2 队列本身是 FIFO）。
 *
 * 纯逻辑 + 一个可注入的 {@link Sink}，可在 JVM 上直接单测。
 */
public final class EgressScheduler {

    /** P0：触控、控制、必要协议消息。 */
    public static final int PRIO_CONTROL = 0;
    /** P1：音频。 */
    public static final int PRIO_AUDIO = 1;
    /** P2：视频分片。 */
    public static final int PRIO_VIDEO = 2;

    /** 底层待发字节高水位：超过就暂停提交视频分片。 */
    public static final long HIGH_WATERMARK_BYTES = 16 * 1024;
    /** 底层待发字节低水位：降到这里才恢复提交视频分片。 */
    public static final long LOW_WATERMARK_BYTES = 2 * 1024;
    /** 等底层队列排空的最长等待（毫秒）：超过就继续，避免底层状态卡死时视频永久停住。 */
    public static final long DRAIN_WAIT_MAX_MS = 200;
    /** 应用层等待字节上限：超过时丢最旧的视频任务，绝不用无限缓冲解决问题。 */
    public static final long MAX_WAITING_BYTES = 512 * 1024;

    /** 真正写到底层的出口，由调用方（Signal）实现。 */
    public interface Sink {
        boolean sendText(String s);
        boolean sendBytes(byte[] b);
        /** 底层待发字节；拿不到返回 -1（未知），调用方不得把 -1 当 0。 */
        long queuedBytes();
        boolean connected();
    }

    private static final class Task {
        final int prio;
        final String text;
        final byte[] data;
        final List<byte[]> frame;
        int framePos;
        final int bytes;

        Task(int prio, String text) {
            this.prio = prio; this.text = text; this.data = null; this.frame = null;
            this.bytes = text == null ? 0 : text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        }

        Task(int prio, byte[] data) {
            this.prio = prio; this.text = null; this.data = data; this.frame = null;
            this.bytes = data == null ? 0 : data.length;
        }

        Task(List<byte[]> frame) {
            this.prio = PRIO_VIDEO; this.text = null; this.data = null; this.frame = frame;
            int n = 0;
            for (byte[] p : frame) n += p == null ? 0 : p.length;
            this.bytes = n;
        }
    }

    private final Sink sink;
    private final Object lock = new Object();
    private final ArrayDeque<Task> p0 = new ArrayDeque<>();
    private final ArrayDeque<Task> p1 = new ArrayDeque<>();
    private final ArrayDeque<Task> p2 = new ArrayDeque<>();
    private long waitingBytes;
    private volatile boolean running;
    private Thread thread;

    private volatile long sentControl;
    private volatile long sentAudio;
    private volatile long sentVideoFragments;
    private volatile long sentVideoBytes;
    private volatile long droppedVideoTasks;
    private volatile long failedSends;

    public EgressScheduler(Sink sink) {
        if (sink == null) throw new IllegalArgumentException("sink == null");
        this.sink = sink;
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "yx-egress");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        synchronized (lock) {
            p0.clear();
            p1.clear();
            p2.clear();
            waitingBytes = 0;
            lock.notifyAll();
        }
        Thread t = thread;
        thread = null;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
    }

    /** 传输就绪（握手完成）时叫醒调度线程，把连上之前攒下的消息发出去。 */
    public void onTransportReady() {
        synchronized (lock) { lock.notifyAll(); }
    }

    /** 控制消息入队；永不因视频积压而丢弃。 */
    public boolean enqueueText(String s, int prio) {
        if (s == null) return false;
        synchronized (lock) {
            queueFor(prio).addLast(new Task(prio, s));
            waitingBytes += s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            lock.notifyAll();
        }
        return true;
    }

    public boolean enqueueText(String s) { return enqueueText(s, PRIO_CONTROL); }

    /** 单包数据入队（音频 P1 / 未分片视频 P2）。 */
    public boolean enqueueBytes(byte[] data, int prio) {
        if (data == null || data.length == 0) return false;
        synchronized (lock) {
            if (prio == PRIO_VIDEO) dropOldestVideoIfFullLocked(data.length);
            queueFor(prio).addLast(new Task(prio, data));
            waitingBytes += data.length;
            lock.notifyAll();
        }
        return true;
    }

    /** 一帧视频的分片列表，按帧任务入队；分片逐个提交，之间可插队控制消息。 */
    public boolean enqueueFrame(List<byte[]> parts) {
        if (parts == null || parts.isEmpty()) return false;
        synchronized (lock) {
            int n = 0;
            for (byte[] p : parts) n += p == null ? 0 : p.length;
            dropOldestVideoIfFullLocked(n);
            p2.addLast(new Task(parts));
            waitingBytes += n;
            lock.notifyAll();
        }
        return true;
    }

    private ArrayDeque<Task> queueFor(int prio) {
        if (prio <= PRIO_CONTROL) return p0;
        if (prio == PRIO_AUDIO) return p1;
        return p2;
    }

    /** 应用层已满时丢最旧的视频任务（先丢整帧，再丢单包），控制和音频绝不丢。 */
    private void dropOldestVideoIfFullLocked(int incomingBytes) {
        while (waitingBytes + incomingBytes > MAX_WAITING_BYTES) {
            Task old = p2.pollFirst();
            if (old == null) return;
            waitingBytes -= old.bytes;
            droppedVideoTasks++;
        }
    }

    private boolean hasControlOrAudioLocked() {
        return !p0.isEmpty() || !p1.isEmpty();
    }

    private Task takeLocked() {
        if (!p0.isEmpty()) return p0.pollFirst();
        if (!p1.isEmpty()) return p1.pollFirst();
        return p2.pollFirst();
    }

    private void loop() {
        while (running) {
            Task t;
            synchronized (lock) {
                while (running && p0.isEmpty() && p1.isEmpty() && p2.isEmpty()) {
                    try { lock.wait(150); } catch (InterruptedException e) { return; }
                }
                if (!running) return;
                // 未连接时不丢弃，只等传输就绪（Signal.onOpen 会叫醒）。
                if (!sink.connected()) {
                    try { lock.wait(100); } catch (InterruptedException e) { return; }
                    continue;
                }
                t = takeLocked();
                if (t != null) waitingBytes -= t.bytes;
            }
            if (t == null) continue;
            try {
                dispatch(t);
            } catch (Throwable ignored) {
                // 单条消息失败不能杀死调度线程；失败计数留给诊断。
            }
        }
    }

    private void dispatch(Task t) {
        if (t.text != null) {
            if (sink.sendText(t.text)) {
                if (t.prio == PRIO_CONTROL) sentControl++;
                else if (t.prio == PRIO_AUDIO) sentAudio++;
            } else {
                failedSends++;
            }
            return;
        }
        if (t.data != null) {
            if (sink.sendBytes(t.data)) {
                if (t.prio == PRIO_AUDIO) sentAudio++;
                else {
                    sentVideoFragments++;
                    sentVideoBytes += t.data.length;
                    waitForDrain();
                }
            } else {
                failedSends++;
            }
            return;
        }
        // 帧任务：逐片发送，每片之间重新检查 P0/P1，检查底层水位。
        while (t.framePos < t.frame.size() && running) {
            synchronized (lock) {
                if (hasControlOrAudioLocked()) {
                    // 有控制/音频在等：把未发完的帧任务放回 P2 队首，先处理它们。
                    p2.addFirst(t);
                    waitingBytes += remainingFrameBytes(t);
                    lock.notifyAll();
                    return;
                }
            }
            byte[] part = t.frame.get(t.framePos);
            t.framePos++;
            if (part == null || part.length == 0) continue;
            if (sink.sendBytes(part)) {
                sentVideoFragments++;
                sentVideoBytes += part.length;
            } else {
                failedSends++;
                return; // 本帧剩余分片作废：接收端缺片即整帧丢弃，不补发半帧。
            }
            if (t.framePos < t.frame.size()) waitForDrain();
        }
    }

    private int remainingFrameBytes(Task t) {
        int n = 0;
        for (int i = t.framePos; i < t.frame.size(); i++) {
            byte[] p = t.frame.get(i);
            if (p != null) n += p.length;
        }
        return n;
    }

    /**
     * 等底层队列降到低水位。等待期间 P0/P1 一到就立刻返回（外层先发控制消息）；
     * 底层状态未知（-1）视为已排空；最多等 {@link #DRAIN_WAIT_MAX_MS}。
     */
    private void waitForDrain() {
        long deadline = System.currentTimeMillis() + DRAIN_WAIT_MAX_MS;
        while (running && System.currentTimeMillis() < deadline) {
            synchronized (lock) {
                if (hasControlOrAudioLocked()) return;
            }
            long q;
            try { q = sink.queuedBytes(); } catch (Throwable t) { return; }
            if (q < 0 || q <= LOW_WATERMARK_BYTES) return;
            try { Thread.sleep(5); } catch (InterruptedException e) { return; }
        }
    }

    public long waitingBytes() {
        synchronized (lock) { return waitingBytes; }
    }

    public long sentControlCount() { return sentControl; }
    public long sentAudioCount() { return sentAudio; }
    public long sentVideoFragmentCount() { return sentVideoFragments; }
    public long sentVideoBytes() { return sentVideoBytes; }
    public long droppedVideoTaskCount() { return droppedVideoTasks; }
    public long failedSendCount() { return failedSends; }
}
