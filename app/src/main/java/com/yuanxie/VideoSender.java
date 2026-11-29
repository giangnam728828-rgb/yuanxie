package com.yuanxie;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 视频发送调度器（JPEG 和 H.264 共用）。
 *
 * v6.0 队列所有权规则：
 *  - producer 只能操作 waiting；发送线程原子地把一帧移入 inFlight
 *  - inFlight 不再被 producer 淘汰，避免「peek 后被挤掉、却仍然发送」的竞态
 *  - 字节统计只在真实入队/出队/发送结束时变化一次，分别统计 waiting/inFlight
 *  - 排队时间按「应用层字节 + inFlight + 底层队列」和实测速率估算，超限直接丢弃
 *  - 拥塞时 H.264 立刻回到 WAIT_CONFIG，JPEG 保留最新帧
 *  - SPS/PPS 单独存放，不参与普通视频帧的淘汰
 */
public final class VideoSender {

    public interface Transport {
        /** 真正把数据写出去。true 只代表进了底层发送队列，不代表远端已收到。 */
        boolean send(byte[] packet);

        /** 底层待发字节；拿不到返回 -1（未连接/未知），不能当作 0。 */
        long queuedBytes();

        /** TCP socket 待发字节；拿不到返回 -1。 */
        default long socketQueuedBytes() { return -1L; }

        boolean connected();
    }

    public interface Listener {
        void onNeedKeyFrame();
        void onCongestion();
        /**
         * 关键帧过大且持续发不出去（E2）：上层应先降编码器码率/帧率，
         * 而不是反复请求同样大小的 IDR 再被丢掉。
         */
        default void onKeyFrameTooLarge() {}
    }

    public enum SyncState { WAIT_CONFIG, WAIT_IDR, STREAMING }

    /** waiting 队列最多帧数（JPEG：只保留最新帧，2 帧足够）；inFlight 另算。 */
    private static final int MAX_FRAMES = 2;
    /**
     * H.264 独立队列预算。
     *
     * H.264 帧有参考依赖，不能像 JPEG 那样任意替换；丢任意一帧都会让后续 P 帧
     * 无法解码。所以给 H.264 更大的抖动预算，正常抖动不触发重同步。
     * 只有真的溢出才重同步（请求一次 IDR），且不把它当作网络拥塞。
     */
    private static final int MAX_FRAMES_H264 = 4;
    /** 与 VideoEncoder.MAX_UNIT_BYTES 对齐；普通帧上限和队列上限一致。 */
    private static final int MAX_BYTES = 512 * 1024;
    /** 单帧最大字节（JPEG 实际会更小；H.264 关键帧允许接近 512KB）。 */
    private static final int MAX_FRAME_BYTES = 512 * 1024;
    /** 应用层排队目标：100ms 内；超过 180ms 抑制新帧；超过 400ms 硬退积压。 */
    private static final long TARGET_QUEUE_DELAY_MS = 100L;
    private static final long SUPPRESS_QUEUE_DELAY_MS = 180L;
    private static final long HARD_BACKOFF_DELAY_MS = 400L;
    /** 帧在应用层最多活 500ms，再旧就直接丢，不送给对方。 */
    static final long MAX_FRAME_AGE_MS = 500L;
    /** 年龄阈值运行时可调（单元测试注入小值验证过期路径；生产恒为 MAX_FRAME_AGE_MS）。 */
    static volatile long ageLimitMs = MAX_FRAME_AGE_MS;
    /** E2：IDR 前面积压超过这么多字节，才认为链路真的堵了（而非 IDR 自身太大） */
    private static final long IDR_PROTECT_BYTES_AHEAD = 128 * 1024;

    private static final int MIN_RATE = 64 * 1024;
    private static final int MAX_RATE = 8 * 1024 * 1024;

    private static final class Frame {
        final byte[] packet;
        final boolean key;
        final boolean config;
        final int seq;
        final long createdNs;
        Frame(byte[] packet, boolean key, boolean config, int seq) {
            this.packet = packet;
            this.key = key;
            this.config = config;
            this.seq = seq;
            this.createdNs = System.nanoTime();
        }
    }

    private final Transport transport;
    private final Listener listener;
    private final Object lock = new Object();
    private final ArrayDeque<Frame> waiting = new ArrayDeque<>();
    /** 发送线程独占的帧；producer 不得淘汰它。 */
    private Frame inFlight;

    private volatile boolean running;
    private Thread thread;

    /** waiting 字节数（含普通包与关键帧，不含配置包）。 */
    private long waitingBytes;
    /** inFlight 字节数。 */
    private long inFlightBytes;
    /** 待发配置包单独存放，不参与普通帧淘汰。 */
    private Frame pendingConfig;

    private volatile boolean h264;
    private volatile SyncState syncState = SyncState.WAIT_CONFIG;

    private volatile int targetBytesPerSec = 320 * 1024;
    private volatile long measuredBytesPerSec = 0;
    private volatile long feedbackRttMs = 0;

    private long refillNanos;
    private double tokens;
    private static final double MAX_BURST_MS = 100.0;

    private long windowStartMs;
    private long windowBytes;
    private volatile long instantBps;
    private volatile long lastSendAtMs;
    private volatile long lastDropAtMs;

    private volatile long sentFrames;
    private volatile long sentBytes;
    private volatile long droppedFrames;
    private volatile long droppedStale;
    private volatile long droppedConfig;
    /** F1：按原因分开统计，只有真实网络积压才允许触发降档。 */
    private volatile long dropEvicted;        // JPEG 旧帧被更新帧替换
    private volatile long dropStale;          // 过期（年龄超限）
    private volatile long dropKeyTooLarge;    // 关键帧过大且前面真积压
    private volatile long dropLocalQueue;     // 本地队列满，新帧进不来
    private volatile long dropTransport;      // 底层队列积压
    private volatile long dropSendFailed;     // 传输失败
    private volatile long dropSeqGap;         // H.264 参考链失效
    private volatile int lastOfferedSeq;
    private volatile int lastAcceptedSeq;
    private volatile int lastSentSeq;

    /** F2：接收端回报的采样状态（累计字节 + 时刻），用于算真实交付吞吐。 */
    private long lastReportBytes;
    private long lastReportAtMs;
    private volatile long deliveredBps;
    private volatile long lastDisplayedFrames;
    /** F1：真实拥塞判定只允许看这几项 —— 底层队列积压、持续失败、RTT 升高。 */
    private volatile long congestSamples;
    private volatile long lastRealCongestionAtMs;

    private final AtomicBoolean inSync = new AtomicBoolean(false);

    public VideoSender(Transport t, Listener l) {
        transport = t;
        listener = l;
        refillNanos = System.nanoTime();
    }

    public void start() {
        if (running) return;
        running = true;
        windowStartMs = System.currentTimeMillis();
        thread = new Thread(this::loop, "yx-video-send");
        thread.setDaemon(true);
        thread.start();
    }

    public void setH264(boolean v) {
        h264 = v;
        resetSync("mode change");
    }

    public boolean isH264() { return h264; }

    public void setTargetBytesPerSec(int v) {
        targetBytesPerSec = clampRate(v);
    }

    public int targetBytesPerSec() { return targetBytesPerSec; }

    /** 由上层用真实发送吞吐回填；<=0 表示未知，退回到目标码率。 */
    public void setMeasuredBytesPerSec(long v) {
        measuredBytesPerSec = v > 0 ? v : 0;
    }

    public long measuredBytesPerSec() { return measuredBytesPerSec; }

    /** F2：最近一次由接收端确认计算出的真实交付吞吐（字节/秒）。 */
    public long deliveredBytesPerSec() { return deliveredBps; }

    /**
     * F2：接收端回报的累计已接收视频字节与已显示帧数。
     * 用两次采样的增量算真实交付吞吐 —— 这是唯一能证明「对方真收到了」的依据，
     * 本地 send() 被接受只说明进了本地队列。
     */
    public void onReceiverReport(long totalReceivedBytes, long displayedFrames,
                                 long rttMs) {
        long now = System.currentTimeMillis();
        if (totalReceivedBytes < 0) return;
        long prevBytes;
        long prevAt;
        synchronized (lock) {
            prevBytes = lastReportBytes;
            prevAt = lastReportAtMs;
            lastReportBytes = totalReceivedBytes;
            lastReportAtMs = now;
            lastDisplayedFrames = displayedFrames;
        }
        if (rttMs >= 0) feedbackRttMs = rttMs;
        if (prevAt <= 0) return;
        long dt = now - prevAt;
        if (dt < 250) return;              // 采样窗口太短，噪声太大
        long delta = totalReceivedBytes - prevBytes;
        if (delta < 0) return;             // 对端重启/重连，重新积累
        deliveredBps = delta * 1000L / dt;
        if (deliveredBps > 0) setMeasuredBytesPerSec(deliveredBps);
    }

    public long displayedFrames() { return lastDisplayedFrames; }

    /** 显示确认往返耗时（毫秒）。RTT 明显变差时发送速率自动下调。 */
    public void setFeedbackRttMs(long v) {
        feedbackRttMs = v >= 0 ? v : 0;
    }

    private static int clampRate(long v) {
        if (v < MIN_RATE) return MIN_RATE;
        if (v > MAX_RATE) return MAX_RATE;
        return (int) v;
    }

    private int effectiveRate() {
        int rate = targetBytesPerSec;
        long measured = measuredBytesPerSec;
        if (measured > 0 && measured < rate) rate = clampRate(measured);
        if (feedbackRttMs > 250) rate = clampRate(rate * 3L / 4L);
        else if (feedbackRttMs > 150) rate = clampRate(rate * 9L / 10L);
        return clampRate(rate);
    }

    /** 投递一帧普通视频数据。 */
    public boolean offer(byte[] packet, boolean keyFrame, int seq) {
        if (packet == null || packet.length == 0) return false;
        if (packet.length > MAX_FRAME_BYTES) {
            droppedFrames++;
            if (keyFrame) dropKeyTooLarge++; else dropLocalQueue++;
            lastDropAtMs = System.currentTimeMillis();
            if (h264) needSync("oversized frame");
            notifyCongestion();
            return false;
        }
        lastOfferedSeq = seq;
        if (!transport.connected()) return false;

        boolean rejected = false;
        boolean evictedOld = false;
        boolean startStreaming = false;
        synchronized (lock) {
            if (h264) {
                if (syncState == SyncState.WAIT_CONFIG) return false;
                // 新 IDR 使此前所有 P 帧失去参考价值：直接作废，避免继续排队。
                if (keyFrame) clearWaitingLocked();
                if (syncState == SyncState.WAIT_IDR && !keyFrame) return false;
                if (syncState == SyncState.STREAMING && !keyFrame && lastAcceptedSeq > 0
                        && seq != lastAcceptedSeq + 1) {
                    droppedFrames++;
                    dropSeqGap++;
                    lastDropAtMs = System.currentTimeMillis();
                    clearWaitingLocked();
                    syncState = SyncState.WAIT_CONFIG;
                    rejected = true;
                }
                // E2/E5：H.264 不用「拥塞抑制」这条 JPEG 规则。
                // 关键帧是恢复画面的必要数据，普通帧有参考依赖；正常抖动靠
                // pace + 下面的独立队列预算吸收，只有真溢出才重同步。
                if (!rejected && !keyFrame
                        && (waiting.size() >= MAX_FRAMES_H264
                        || waitingBytes + packet.length > MAX_BYTES)) {
                    // 队列真的溢出：链已断，必须重同步（请求一次 IDR）。
                    // 这是「本地排队」而不是「网络拥塞」，所以不 notifyCongestion，
                    // 不允许它触发降画质。
                    droppedFrames++;
                    dropLocalQueue++;
                    lastDropAtMs = System.currentTimeMillis();
                    clearWaitingLocked();
                    rejected = true;
                }
            } else {
                // E4：JPEG 等待队列只保留最新有效帧。
                // 队列满时淘汰尚未发送的旧帧、给新帧让位，而不是拒绝新帧留旧帧。
                // 注意：淘汰旧帧不等于拒绝这一帧，两者必须分开记账。
                while (waiting.size() >= MAX_FRAMES || waitingBytes + packet.length > MAX_BYTES) {
                    Frame old = waiting.pollFirst();
                    if (old == null) break;
                    waitingBytes -= old.packet.length;
                    droppedFrames++;
                    dropEvicted++;     // 被更新帧替换：正常淘汰，不算拥塞
                    evictedOld = true;
                }
                if (waitingBytes + packet.length > MAX_BYTES) {
                    droppedFrames++;
                    dropLocalQueue++;
                    rejected = true;
                }
            }
            if (!rejected) {
                if (h264 && keyFrame && syncState == SyncState.WAIT_IDR) {
                    // 新 IDR 到达：清掉旧参考链残留（配置包保留在单独通道）。
                    clearWaitingLocked();
                    syncState = SyncState.STREAMING;
                    startStreaming = true;
                }
                waiting.addLast(new Frame(packet, keyFrame, false, seq));
                waitingBytes += packet.length;
                lastAcceptedSeq = seq;
                lock.notifyAll();
            }
            if (rejected && h264) {
                syncState = SyncState.WAIT_CONFIG;
            }
        }
        if (rejected) {
            lastDropAtMs = System.currentTimeMillis();
            if (h264) {
                // 参考链断了：请求一次新的 IDR（merge 后不会风暴），
                // 但不当作网络拥塞，不降画质。
                needSync("local queue overflow");
            } else {
                notifyCongestion();   // JPEG 队列满，交给上层降频
            }
            return false;
        }
        if (evictedOld) notifyCongestion();   // 淘汰过旧帧 = 队列在满，上层应降频
        if (startStreaming && h264) markConfigReady();
        return true;
    }

    /** 投递编码器配置（SPS/PPS）。单独存放，不能被普通帧淘汰。 */
    public boolean offerConfig(byte[] packet) {
        if (packet == null || packet.length == 0 || packet.length > MAX_FRAME_BYTES) return false;
        synchronized (lock) {
            if (pendingConfig != null) droppedConfig++;
            pendingConfig = new Frame(packet, false, true, 0);
            if (h264 && syncState == SyncState.WAIT_CONFIG) {
                syncState = SyncState.WAIT_IDR;
            }
            lock.notifyAll();
        }
        return true;
    }

    /** 配置已经准备好（编码回调拿到 SPS/PPS）：WAIT_CONFIG → WAIT_IDR。 */
    public void markConfigReady() {
        synchronized (lock) {
            if (h264 && syncState == SyncState.WAIT_CONFIG) syncState = SyncState.WAIT_IDR;
        }
    }

    public SyncState syncState() { return syncState; }

    /** 只清状态，不触发 onNeedKeyFrame；供 needSync 内部复用，避免递归。 */
    public void forceWaitConfig() {
        synchronized (lock) {
            syncState = SyncState.WAIT_CONFIG;
            clearWaitingLocked();
            lastAcceptedSeq = 0;
        }
    }

    public void resetSync(String why) {
        forceWaitConfig();
        needSync(why);
    }

    private void clearWaitingLocked() {
        int n = waiting.size();
        if (n > 0) {
            droppedFrames += n;
            waiting.clear();
            waitingBytes = 0;
        }
    }

    private void loop() {
        long lastSecond = System.currentTimeMillis();
        long secondBytes = 0;
        while (running) {
            Frame f;
            synchronized (lock) {
                while (running && pendingConfig == null && waiting.isEmpty()) {
                    try { lock.wait(150); } catch (InterruptedException e) { return; }
                }
                if (!running) return;
                if (pendingConfig != null) {
                    f = pendingConfig;
                    pendingConfig = null;
                } else {
                    f = waiting.pollFirst();
                    if (f != null) waitingBytes -= f.packet.length;
                }
                if (f != null) {
                    inFlight = f;
                    inFlightBytes = f.packet.length;
                }
            }
            if (f == null) continue;

            boolean ok = false;
            try {
                if (!transport.connected()) {
                    dropInFlight("disconnected", true);
                    continue;
                }

                long ageMs = (System.nanoTime() - f.createdNs) / 1_000_000L;
                if (!f.config && !f.key && ageMs > ageLimitMs) {
                    dropInFlight("stale", true);
                    continue;
                }

                // E1：排队时延只算「当前帧前面真正等待传输的字节」：
                // waiting + 底层队列 + socket 队列，不把当前帧自己算成积压。
                // 当前帧本身的预计传输时间单独算（bytes / rate），不混入排队时延。
                long rate = effectiveRate();
                if (rate <= 0) rate = MIN_RATE;
                long bytesAhead = bytesAheadOfCurrentFrame();
                long queueDelayMs = bytesAhead * 1000L / rate;
                if (!f.config && !f.key && queueDelayMs > HARD_BACKOFF_DELAY_MS) {
                    // 普通帧硬退积压
                    dropInFlight("queue backpressure", true);
                    synchronized (lock) { clearWaitingLocked(); }
                    continue;
                }
                if (!f.config && f.key && queueDelayMs > HARD_BACKOFF_DELAY_MS
                        && bytesAhead > IDR_PROTECT_BYTES_AHEAD) {
                    // E2：IDR 本身大不等于积压。只有前面真积压了字节才丢它；
                    // 否则它是恢复画面的必要数据，宁可放慢速也要发出去。
                    dropInFlight("queue backpressure", true);
                    synchronized (lock) { clearWaitingLocked(); }
                    notifyKeyFrameTooLarge();
                    continue;
                }

                if (h264 && !f.config && syncState == SyncState.WAIT_CONFIG) {
                    dropInFlight("waiting config", true);
                    continue;
                }

                pace(f.packet.length);

                // E3：pace 之后状态可能已变（断线、重置），再确认一次
                if (!transport.connected()) {
                    dropInFlight("disconnected after pace", true);
                    continue;
                }
                // E3：pace 结束后再次检查年龄，过期的普通帧不再进传输层。
                // 关键帧豁免：IDR 是恢复画面的必要数据，pace 本身可能超过年龄
                // （低速率下大 IDR 被令牌桶放慢），不能因此丢掉它（E2）。
                if (!f.config && !f.key) {
                    long ageAfterPaceMs = (System.nanoTime() - f.createdNs) / 1_000_000L;
                    if (ageAfterPaceMs > ageLimitMs) {
                        dropInFlight("stale after pace", true);
                        continue;
                    }
                }
                boolean maySend;
                synchronized (lock) {
                    // 状态在等待期间可能被重置：WAIT_CONFIG 下普通帧不能发
                    maySend = !(h264 && !f.config && syncState == SyncState.WAIT_CONFIG);
                }
                if (maySend) {
                    // 发送期间不持锁：慢链路不能把生产者（offer/统计）一起卡住，
                    // inFlight 由发送线程独占，producer 不会淘汰它。
                    ok = transport.send(f.packet);
                }
            } catch (Throwable t) {
                ok = false;
            } finally {
                synchronized (lock) {
                    if (inFlight == f) {
                        inFlight = null;
                        inFlightBytes = 0;
                    }
                }
            }

            long completedNs = System.nanoTime();
            if (ok) {
                sentFrames++;
                sentBytes += f.packet.length;
                secondBytes += f.packet.length;
                lastSendAtMs = System.currentTimeMillis();
                if (!f.config) {
                    lastSentSeq = f.seq;
                }
                synchronized (lock) {
                    if (h264) {
                        // 配置包发送只允许推进 WAIT_CONFIG → WAIT_IDR。
                        // 绝不能回退已经进入的 STREAMING：IDR 可能先于配置包发送完成，
                        // 那时把状态打回 WAIT_IDR 会误杀后续所有 P 帧（参考链本来是好的）。
                        if (f.config) {
                            if (syncState == SyncState.WAIT_CONFIG) syncState = SyncState.WAIT_IDR;
                        } else if (f.key) {
                            syncState = SyncState.STREAMING;
                        }
                    }
                }
            } else {
                droppedFrames++;
                dropSendFailed++;
                lastDropAtMs = System.currentTimeMillis();
                if (h264) needSync("send failed");
                notifyCongestion();
            }
            // 记录实际发送完成时刻，令牌桶按这个时刻补充
            refillNanos = completedNs;

            long now = System.currentTimeMillis();
            if (now - lastSecond >= 1000) {
                instantBps = secondBytes * 1000L / Math.max(1, now - lastSecond);
                lastSecond = now;
                secondBytes = 0;
            }
        }
    }

    private void dropInFlight(String why, boolean sync) {
        boolean key = false;
        synchronized (lock) {
            if (inFlight != null) {
                droppedFrames++;
                key = inFlight.key;
                if (why != null && why.startsWith("stale")) {
                    droppedStale++;
                    dropStale++;
                } else if ("queue backpressure".equals(why)) {
                    if (key) dropKeyTooLarge++; else dropTransport++;
                } else if ("disconnected".equals(why)
                        || "disconnected after pace".equals(why)) {
                    dropTransport++;
                } else {
                    dropLocalQueue++;
                }
                inFlight = null;
                inFlightBytes = 0;
            }
        }
        lastDropAtMs = System.currentTimeMillis();
        if (sync && h264) needSync(why);
        notifyCongestion();
    }

    /**
     * 单调时钟令牌桶。速率每次循环都重新读取，rate 变化立即生效。
     * 循环 sleep 直到令牌足够，绝不因为单次 sleep 上限而提前发送。
     */
    private void pace(int bytes) {
        int rate = effectiveRate();
        if (rate <= 0) return;
        // 桶容量必须至少装得下一帧：否则低速率下令牌永远攒不够，会死等。
        double maxTokens = Math.max(rate * MAX_BURST_MS / 1000.0, bytes);
        while (running) {
            long now = System.nanoTime();
            long dt = now - refillNanos;
            if (dt > 0) {
                tokens += dt * (double) rate / 1_000_000_000.0;
                if (tokens > maxTokens) tokens = maxTokens;
                refillNanos = now;
            }
            if (tokens >= bytes) {
                tokens -= bytes;
                return;
            }
            long needNs = (long) ((bytes - tokens) * 1_000_000_000.0 / rate);
            long sleepMs = needNs / 1_000_000L;
            try {
                Thread.sleep(Math.max(1, Math.min(sleepMs, 50)));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * E1：当前帧前面真正等待传输的字节（waiting + 底层队列 + socket 队列）。
     * 当前帧自己（inFlight）不计入——它不是它前面的积压。
     * 状态未知返回 -1。
     */
    private long bytesAheadOfCurrentFrame() {
        long waiting;
        synchronized (lock) { waiting = waitingBytes; }
        long lower = transport.queuedBytes();
        if (lower < 0) lower = 0;
        long socket = transport.socketQueuedBytes();
        if (socket < 0) socket = 0;
        return waiting + lower + socket;
    }

    /** 底层发送队列字节；未知返回 -1。 */
    private long transportQueuedBytes() { return transport.queuedBytes(); }

    /** estimatedQueueDelay = queuedBytes / measuredBytesPerSecond（不含当前在途帧）。 */
    public long estimatedQueueDelayMs() {
        long bytes = bytesAheadOfCurrentFrame();
        if (bytes < 0) return 0;
        long rate = effectiveRate();
        if (rate <= 0) rate = MIN_RATE;
        return bytes * 1000L / rate;
    }

    /** waiting + inFlight，底层队列未知时按 0 计（上层可单独读 transport）。 */
    public long queuedBytes() {
        synchronized (lock) { return waitingBytes + inFlightBytes; }
    }

    public long waitingBytes() {
        synchronized (lock) { return waitingBytes; }
    }

    public long inFlightBytes() {
        synchronized (lock) { return inFlightBytes; }
    }

    public int queuedFrames() {
        synchronized (lock) { return waiting.size() + (inFlight == null ? 0 : 1); }
    }

    public boolean congested() {
        long d = estimatedQueueDelayMs();
        return d >= SUPPRESS_QUEUE_DELAY_MS;
    }

    public boolean shouldSuppressNewFrames() {
        return queuedFrames() >= MAX_FRAMES || congested();
    }

    public long droppedFrames() { return droppedFrames; }
    public long droppedStaleFrames() { return droppedStale; }
    /** F1：各丢帧原因分开暴露，供自适应算法区分「正常淘汰」和「真拥塞」。 */
    public long dropEvictedCount() { return dropEvicted; }
    public long dropStaleCount() { return dropStale; }
    public long dropKeyTooLargeCount() { return dropKeyTooLarge; }
    public long dropLocalQueueCount() { return dropLocalQueue; }
    public long dropTransportCount() { return dropTransport; }
    public long dropSendFailedCount() { return dropSendFailed; }
    public long dropSeqGapCount() { return dropSeqGap; }
    /** F1：真正代表网络问题的丢帧总数（排除 JPEG 正常淘汰与本地过期）。 */
    public long networkDropFrames() {
        return dropTransport + dropSendFailed + dropKeyTooLarge;
    }
    public long sentFrames() { return sentFrames; }
    public long sentBytes() { return sentBytes; }
    public long instantBps() { return instantBps; }
    public long lastSendAtMs() { return lastSendAtMs; }
    public long lastDropAtMs() { return lastDropAtMs; }
    public int lastSentSeq() { return lastSentSeq; }
    public int lastOfferedSeq() { return lastOfferedSeq; }

    /** 队列有东西、但超过 1.5 秒没发出去 —— 链路卡住了。 */
    public boolean stalled() {
        return queuedFrames() > 0 && lastSendAtMs > 0
                && System.currentTimeMillis() - lastSendAtMs > 1500;
    }

    private void needSync(String why) {
        synchronized (lock) {
            if (h264) syncState = SyncState.WAIT_CONFIG;
        }
        Listener l = listener;
        if (l == null || !inSync.compareAndSet(false, true)) return;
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

    /** E2：关键帧因自身过大且链路真堵而被丢 —— 上层先降码率再要新 IDR。 */
    private void notifyKeyFrameTooLarge() {
        Listener l = listener;
        if (l != null) {
            try { l.onKeyFrameTooLarge(); } catch (Throwable ignored) {}
        }
    }

    public void stop() {
        running = false;
        synchronized (lock) {
            clearWaitingLocked();
            if (inFlight != null) {
                inFlight = null;
                inFlightBytes = 0;
            }
            pendingConfig = null;
            lock.notifyAll();
        }
        Thread t = thread;
        thread = null;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
    }
}
