package com.yuanxie;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一发送调度器（v9 阶段 B；v10 阶段 C/D 重构触控队列与背压；v11 阶段 A 修复）。
 *
 * v9 解决的问题：中继 WebSocket 没有优先级，视频分片一旦全部提交给 OkHttp，
 * 后到的触控消息只能排在几十个分片后面，滑动严重迟滞。
 *
 * v10 修复的 v9 遗留缺陷：
 * <ul>
 *   <li>P0 内部是纯 FIFO：滑动积压。v10 给触控单独建队列语义：同一 gestureId
 *       只保留最新一个尚未发送的 MOVE（原地覆盖），DOWN/UP/CANCEL 永远保留
 *       且不可合并；UP/CANCEL 到达时丢弃同手势尚未发出的旧 MOVE。</li>
 *   <li>P0 没有硬上限。v10 给 P0 数量（64 条）与字节（64KB）双上限；超限时
 *       先丢最旧的 MOVE、再丢非关键消息（ping/pong），绝不丢 DOWN/UP/CANCEL。</li>
 *   <li>断线时触控仍进队列：v10 在未连接时直接丢弃触控消息，断线瞬间清空
 *       待发触控，绝不重连后重放旧手势。</li>
 *   <li>waitForDrain 把底层队列未知（-1）当成已排空。v10 保守处理 —— 未知
 *       状态下只允许单片在途，持续未知则暂停视频投递，只保留控制通道。</li>
 *   <li>200ms 超时后无条件继续发视频：v10 增加硬性在途上限。</li>
 * </ul>
 *
 * v11 阶段 A 的修复：
 * <ul>
 *   <li>A1：读取底层队列失败（-1）时必须把 lastQueuedBytes 置为 -1，绝不能
 *       保留上一次读到的低数值 —— 否则「上次是 0KB」会在读取失败期间继续
 *       被当成当前队列状态，视频就绕过门控继续灌。未知状态的 Episode 只
 *       计一次（同一次未知不重复计数），网络恢复可读后立刻重新评估。</li>
 *   <li>A2：DOWN/UP/CANCEL 的转换事件必须显式管理：同一协助端同一时间只
 *       允许一个有效本地手势；接受 DOWN 时必须预留对应 UP/CANCEL 的队列
 *       容量；MOVE 单槽位合并；UP/CANCEL 填充预留的终止位置；旧手势未
 *       结束前新手势不得覆盖；控制队列达到上限时拒绝新的 DOWN，而不是
 *       丢弃已有手势的 UP/CANCEL；非关键控制消息不得占用预留的终止容量；
 *       断线清空未完成的本地队列并重置手势状态。</li>
 *   <li>A3：入队结果必须返回给上层（enqueueText 返回 boolean），队列拒绝
 *       的触控消息绝不会被登记为「已发送」。</li>
 * </ul>
 *
 * 其余 v9 语义不变：三个优先级 P0 触控与控制、P1 音频、P2 视频分片；
 * 一个专用调度线程每次只提交一条消息或一个视频分片；一帧视频以帧任务投递，
 * 分片逐个发送，分片之间重新检查 P0；同帧分片顺序不变。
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
    /** v10：P0 控制队列硬上限（条数与字节）。 */
    public static final int MAX_P0_TASKS = 64;
    public static final long MAX_P0_BYTES = 64 * 1024;
    /** v10：底层队列持续未知时，允许的保守单片在途次数上限，超过则暂停视频。 */
    static final int UNKNOWN_FLIGHT_LIMIT = 1;

    /** v11 A2：同一协助端同一时间只允许一个有效本地手势。 */
    static final int MAX_ACTIVE_GESTURES = 1;
    /** v11 A2：DOWN 入队时为对应 UP/CANCEL 预留的终止事件容量（估算字节）。 */
    static final long TERMINATION_RESERVE_MIN_BYTES = 96;

    /** 真正写到底层的出口，由调用方（Signal）实现。 */
    public interface Sink {
        boolean sendText(String s);
        boolean sendBytes(byte[] b);
        /** 底层待发字节；拿不到返回 -1（未知），调用方不得把 -1 当 0。 */
        long queuedBytes();
        boolean connected();
    }

    /** 触控事件类型（从控制消息 JSON 里解析）。 */
    static final int TOUCH_NONE = 0;
    static final int TOUCH_DOWN = 1;
    static final int TOUCH_MOVE = 2;
    static final int TOUCH_UP = 3;
    static final int TOUCH_CANCEL = 4;

    private static final class Task {
        final int prio;
        String text;
        final byte[] data;
        final List<byte[]> frame;
        int framePos;
        int bytes;
        final long enqueuedAtNs;
        /** 触控任务才有：手势 id 与类型（合并/丢弃时用）。 */
        final int touchKind;
        final String gestureId;

        Task(int prio, String text, int touchKind, String gestureId) {
            this.prio = prio; this.text = text; this.data = null; this.frame = null;
            this.bytes = text == null ? 0 : text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            this.enqueuedAtNs = System.nanoTime();
            this.touchKind = touchKind;
            this.gestureId = gestureId;
        }

        Task(int prio, byte[] data) {
            this.prio = prio; this.text = null; this.data = data; this.frame = null;
            this.bytes = data == null ? 0 : data.length;
            this.enqueuedAtNs = System.nanoTime();
            this.touchKind = TOUCH_NONE;
            this.gestureId = null;
        }

        Task(List<byte[]> frame) {
            this.prio = PRIO_VIDEO; this.text = null; this.data = null; this.frame = frame;
            int n = 0;
            for (byte[] p : frame) n += p == null ? 0 : p.length;
            this.bytes = n;
            this.enqueuedAtNs = System.nanoTime();
            this.touchKind = TOUCH_NONE;
            this.gestureId = null;
        }
    }

    private final Sink sink;
    private final Object lock = new Object();
    private final ArrayDeque<Task> p0 = new ArrayDeque<>();
    private final ArrayDeque<Task> p1 = new ArrayDeque<>();
    private final ArrayDeque<Task> p2 = new ArrayDeque<>();
    /** 每个手势尚未发出的最新 MOVE（只保留一个；键为 gestureId）。 */
    private final Map<String, Task> pendingMoves = new HashMap<>();
    private long waitingBytes;
    private long p0Bytes;
    private volatile boolean running;
    private Thread thread;

    /** v11 A2：当前未完成的本地手势（同一时刻只允许一个有效手势）。 */
    private String activeGestureId = null;
    /** v11 A2：为当前手势预留的终止事件（UP/CANCEL）容量（字节）。 */
    private long reservedTerminationBytes = 0;

    private volatile long sentControl;
    private volatile long sentAudio;
    private volatile long sentVideoFragments;
    private volatile long sentVideoBytes;
    private volatile long droppedVideoTasks;
    private volatile long failedSends;
    /** v10 诊断计数。 */
    private volatile long coalescedMoves;
    private volatile long droppedMoves;
    private volatile long droppedControl;
    private volatile long mergedPings;
    private volatile long droppedNotConnected;
    private volatile long unknownQueueEpisodes;
    /** v11 A1：未知状态 Episode 去重 —— 同一轮持续未知只记一次。 */
    private boolean unknownEpisodeOpen = false;
    /** v11 A2：拒绝新手势 DOWN（旧手势未结束 / 容量不足）的计数。 */
    private volatile long rejectedNewGestureDown;
    /** 调度等待（入队 → 真正提交到底层）：只统计 P0 控制消息。 */
    private final ArrayDeque<Long> p0Waits = new ArrayDeque<>();
    private volatile long lastP0WaitMs = -1;
    private volatile long maxP0WaitMs = -1;
    /** v10：底层队列未知时已保守发出的视频分片数（单片在途限制）。 */
    private int unknownFlights;
    /** 最近一次读到的底层待发字节（-1 = 未知）。 */
    private volatile long lastQueuedBytes = -1;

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
            dropPendingTouchLocked();
            p0.clear();
            p1.clear();
            p2.clear();
            waitingBytes = 0;
            p0Bytes = 0;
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

    /**
     * 控制消息入队；永不因视频积压而丢弃触控。
     *
     * 返回值就是 A3 要求的发送结果：false = 未连接、队列已满、传输断开或
     * 底层发送失败，调用方不得把它登记为「已发出」。
     *
     * v11 A2 触控语义（只对 P0 触控消息生效）：
     * 同一协助端同一时间只允许一个有效本地手势；接受 DOWN 时预留对应
     * UP/CANCEL 的终止事件容量；MOVE 单槽位合并只保留最新坐标；UP/CANCEL
     * 填充之前预留的终止位置；旧手势未结束前不允许新手势覆盖；控制
     * 队列达到上限时拒绝新的 DOWN，而不是丢弃已有手势的 UP/CANCEL；
     * 非关键控制消息不得占用已预留的终止容量。未连接时触控直接丢弃。
     */
    public boolean enqueueText(String s, int prio) {
        if (s == null) return false;
        if (prio <= PRIO_CONTROL) {
            int kind = touchKindOf(s);
            if (kind != TOUCH_NONE) {
                if (!sink.connected()) {
                    droppedNotConnected++;
                    return false;
                }
                return enqueueTouchLocked(s, kind);
            }
            if (isPingOrPong(s)) {
                synchronized (lock) {
                    for (Task t : p0) {
                        if (t.text != null && isPingOrPong(t.text)) {
                            mergedPings++;
                            return true; // 队列里已有未发的 ping/pong，合并掉重复的
                        }
                    }
                    return enqueueControlLocked(new Task(prio, s, TOUCH_NONE, null), false);
                }
            }
        }
        synchronized (lock) {
            return enqueueControlLocked(new Task(prio, s, TOUCH_NONE, null), false);
        }
    }

    /** 触控入队（含预留、合并与硬上限），调用方必须已确认是触控消息且已连接。 */
    private boolean enqueueTouchLocked(String s, int kind) {
        String gid = gestureIdOf(s);
        synchronized (lock) {
            if (kind == TOUCH_MOVE) {
                // A2：MOVE 只在「当前未完成手势」的上下文里有效。没有 DOWN
                // 就没有手势；旧手势未结束时新手势的 MOVE 一律拒绝。
                if (activeGestureId == null || !activeGestureId.equals(gid)) {
                    droppedControl++;
                    return false;
                }
                Task old = gid == null ? null : pendingMoves.get(gid);
                if (old != null && p0.contains(old)) {
                    // 同一手势已有待发 MOVE：原地覆盖为最新坐标与序号，旧坐标作废。
                    int oldBytes = old.bytes;
                    old.text = s;
                    old.bytes = s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                    waitingBytes += old.bytes - oldBytes;
                    p0Bytes += old.bytes - oldBytes;
                    coalescedMoves++;
                    lock.notifyAll();
                    return true;
                }
                Task t = new Task(PRIO_CONTROL, s, kind, gid);
                pendingMoves.put(gid, t);
                return enqueueControlLocked(t, false);
            }
            if (kind == TOUCH_DOWN) {
                // A2：旧手势未结束前不允许新手势覆盖，也不允许覆盖旧手势。
                if (activeGestureId != null) {
                    droppedControl++;
                    rejectedNewGestureDown++;
                    return false;
                }
                Task t = new Task(PRIO_CONTROL, s, kind, gid);
                // 接受 DOWN 必须预留对应 UP/CANCEL 的队列容量：
                // DOWN + 终止事件必须放得下，否则现在收下、以后 UP 发不出去，
                // 远端手指就永远松不开了。
                long reserve = Math.max(TERMINATION_RESERVE_MIN_BYTES, t.bytes);
                if (!controlCapacityFitsLocked(t.bytes, reserve)) {
                    // 容量不足：拒绝新的 DOWN，而不是丢弃已有手势的 UP/CANCEL。
                    droppedControl++;
                    rejectedNewGestureDown++;
                    return false;
                }
                if (!enqueueControlLocked(t, true)) return false;
                activeGestureId = gid;
                reservedTerminationBytes = reserve;
                return true;
            }
            // TOUCH_UP / TOUCH_CANCEL：只能结束对应 gestureId。
            if (activeGestureId == null) {
                // 没有未完成的手势：迟到的终止事件直接丢弃计数，不占用容量。
                droppedControl++;
                return false;
            }
            if (!activeGestureId.equals(gid)) {
                // 旧手势的迟到终止事件不能结束新手势，也不允许占用容量。
                droppedControl++;
                return false;
            }
            // UP 自带最终坐标：CANCEL 结束手势 —— 同手势尚未发出的 MOVE 已无意义。
            dropPendingMoveLocked(gid, true);
            Task t = new Task(PRIO_CONTROL, s, kind, gid);
            // 终止事件总是被接受：填充之前预留的终止位置，绝不丢。
            boolean ok = enqueueControlLocked(t, true);
            if (ok) {
                activeGestureId = null;
                reservedTerminationBytes = 0;
            }
            return ok;
        }
    }

    /** 丢弃某手势尚未发出的 MOVE（DOWN/UP/CANCEL 到达时调用）。 */
    private void dropPendingMoveLocked(String gid, boolean count) {
        if (gid == null) return;
        Task old = pendingMoves.remove(gid);
        if (old != null && p0.remove(old)) {
            waitingBytes -= old.bytes;
            p0Bytes -= old.bytes;
            if (count) droppedMoves++;
        }
    }

    /**
     * P0 入队 + 硬上限，超限时先丢最旧的 MOVE，再丢非关键消息（ping/pong）；
     * DOWN/UP/CANCEL 绝不丢。新到的非关键消息超限则直接丢弃新消息；
     * 新到的 DOWN 在预留不到终止容量时由调用方拒绝（见 enqueueTouchLocked）。
     *
     * @param reserveTermination true = 这是一条终止事件，填充预留位（不再额外
     *                           预留）；false = 非关键消息 / MOVE，必须为仍在
     *                           预留中的终止事件留出容量。
     */
    private boolean enqueueControlLocked(Task t, boolean reserveTermination) {
        if (t.prio > PRIO_CONTROL) {
            queueFor(t.prio).addLast(t);
            waitingBytes += t.bytes;
            lock.notifyAll();
            return true;
        }
        long reservedForTermination = reserveTermination ? 0 : reservedTerminationBytes;
        while (p0.size() + 1 > MAX_P0_TASKS
                || p0Bytes + t.bytes + reservedForTermination > MAX_P0_BYTES) {
            Task victim = null;
            for (Task c : p0) {
                if (c.touchKind == TOUCH_MOVE) { victim = c; break; }
            }
            if (victim == null) {
                for (Task c : p0) {
                    if (c.touchKind == TOUCH_NONE && c.text != null && isPingOrPong(c.text)) {
                        victim = c;
                        break;
                    }
                }
            }
            if (victim == null) {
                // 队列里只剩不可丢的转换事件与非关键消息：没有可牺牲的了。
                // 非关键消息（含 MOVE）直接拒绝；终止事件由调用方保证容量。
                if (t.touchKind == TOUCH_NONE || t.touchKind == TOUCH_MOVE) {
                    droppedControl++;
                    return false;
                }
                break;
            }
            p0.remove(victim);
            if (victim.touchKind == TOUCH_MOVE && victim.gestureId != null) {
                pendingMoves.remove(victim.gestureId);
                droppedMoves++;
            } else {
                droppedControl++;
            }
            waitingBytes -= victim.bytes;
            p0Bytes -= victim.bytes;
        }
        p0.addLast(t);
        waitingBytes += t.bytes;
        p0Bytes += t.bytes;
        if (t.touchKind == TOUCH_MOVE && t.gestureId != null) {
            pendingMoves.put(t.gestureId, t);
        }
        lock.notifyAll();
        return true;
    }

    /**
     * A2 容量预检：放进 t 之后是否还留有终止事件容量。
     * reserveExtra 是这条消息自身需要预留的终止容量（DOWN 用）。
     * 调用方必须已持有 lock。
     */
    private boolean controlCapacityFitsLocked(int tBytes, long reserveExtra) {
        long reservedForTermination = reservedTerminationBytes;
        // 终止事件预留（新 DOWN 的）或既有预留：都不能被这条消息吃掉。
        long keep = Math.max(reservedForTermination, reserveExtra);
        int slots = 1 + (keep > 0 ? 1 : 0);
        long bytes = p0Bytes + tBytes + keep;
        if (p0.size() + slots <= MAX_P0_TASKS && bytes <= MAX_P0_BYTES) return true;
        // 试一遍「丢最旧 MOVE / ping」之后是否放得下 —— 预检不真的丢，
        // 只回答「收下之后会不会挤掉自己预留的位」。
        int moveCount = 0;
        long moveBytes = 0;
        for (Task c : p0) {
            if (c.touchKind == TOUCH_MOVE) {
                if (moveCount == 0) { moveBytes = c.bytes; }
                moveCount++;
            }
        }
        if (moveCount > 0 && p0.size() - 1 + slots <= MAX_P0_TASKS
                && bytes - moveBytes <= MAX_P0_BYTES) {
            // 最旧的 MOVE 会被牺牲掉，这没问题：它属于当前手势，发送端
            // 合并语义下最新的 MOVE 才是有效坐标。
            return true;
        }
        return false;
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

    /** 断线时清空所有待发触控（不重放）；供 Signal 在连接断开时调用。 */
    public void dropPendingTouch() {
        synchronized (lock) {
            dropPendingTouchLocked();
            lock.notifyAll();
        }
    }

    private void dropPendingTouchLocked() {
        ArrayList<Task> dead = new ArrayList<>();
        for (Task t : p0) {
            if (t.touchKind != TOUCH_NONE) dead.add(t);
        }
        for (Task t : dead) {
            p0.remove(t);
            waitingBytes -= t.bytes;
            p0Bytes -= t.bytes;
            droppedNotConnected++;
        }
        pendingMoves.clear();
        // A2：未完成的手势就地作废，重连后由新的 touchDown 生成新的手势。
        activeGestureId = null;
        reservedTerminationBytes = 0;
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
        boolean wasConnected = true;
        while (running) {
            Task t;
            synchronized (lock) {
                while (running && p0.isEmpty() && p1.isEmpty() && p2.isEmpty()) {
                    try { lock.wait(150); } catch (InterruptedException e) { return; }
                }
                if (!running) return;
                boolean connected = sink.connected();
                if (connected != wasConnected) {
                    wasConnected = connected;
                    if (!connected) {
                        // 刚断线：待发触控全部作废，绝不留到重连后重放。
                        dropPendingTouchLocked();
                    }
                }
                if (!connected) {
                    try { lock.wait(100); } catch (InterruptedException e) { return; }
                    continue;
                }
                t = takeLocked();
                if (t != null) {
                    waitingBytes -= t.bytes;
                    if (t.prio == PRIO_CONTROL) {
                        p0Bytes -= t.bytes;
                        if (t.touchKind == TOUCH_MOVE && t.gestureId != null) {
                            pendingMoves.remove(t.gestureId, t);
                        }
                    }
                }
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
            if (t.prio == PRIO_CONTROL) noteP0Wait(t);
            if (sink.sendText(t.text)) {
                if (t.prio == PRIO_CONTROL) sentControl++;
                else if (t.prio == PRIO_AUDIO) sentAudio++;
            } else {
                failedSends++;
            }
            return;
        }
        if (t.data != null) {
            if (t.prio == PRIO_VIDEO && !videoGateOpen()) {
                refreshQueueState();
                if (!videoGateOpen()) {
                    // 底层持续拥堵：这包视频先放回队首，不硬塞；控制消息仍可先走。
                    // 等 20ms 再看（期间 P0 一到就被 notifyAll 叫醒，不会拖慢触控）。
                    synchronized (lock) {
                        p2.addFirst(t);
                        waitingBytes += t.bytes;
                        lock.notifyAll();
                        try { lock.wait(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    return;
                }
            }
            if (sink.sendBytes(t.data)) {
                if (t.prio == PRIO_AUDIO) sentAudio++;
                else {
                    sentVideoFragments++;
                    sentVideoBytes += t.data.length;
                    if (lastQueuedBytes < 0) unknownFlights++;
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
                    // 注意：takeLocked 扣的是整帧字节，这里先把 t.bytes 改成
                    // 剩余字节，否则下次取出时会多扣已发分片的字节。
                    t.bytes = remainingFrameBytes(t);
                    p2.addFirst(t);
                    waitingBytes += t.bytes;
                    lock.notifyAll();
                    return;
                }
            }
            if (!videoGateOpen()) {
                refreshQueueState();
                if (!videoGateOpen()) {
                    // 底层持续拥堵：剩余分片放回队首，等队列恢复再发，绝不硬塞。
                    synchronized (lock) {
                        t.bytes = remainingFrameBytes(t);
                        p2.addFirst(t);
                        waitingBytes += t.bytes;
                        lock.notifyAll();
                        try { lock.wait(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    return;
                }
            }
            byte[] part = t.frame.get(t.framePos);
            t.framePos++;
            if (part == null || part.length == 0) continue;
            if (sink.sendBytes(part)) {
                sentVideoFragments++;
                sentVideoBytes += part.length;
                if (lastQueuedBytes < 0) unknownFlights++;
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

    /** 记录一条 P0 控制消息从入队到提交的等待耗时（诊断 P0-2 用）。 */
    private void noteP0Wait(Task t) {
        long waitMs = (System.nanoTime() - t.enqueuedAtNs) / 1_000_000L;
        if (waitMs < 0) waitMs = 0;
        lastP0WaitMs = waitMs;
        if (waitMs > maxP0WaitMs) maxP0WaitMs = waitMs;
        synchronized (lock) {
            p0Waits.addLast(waitMs);
            while (p0Waits.size() > 100) p0Waits.pollFirst();
        }
    }

    /**
     * 视频发片前的硬性门控：底层队列已知且持续高于高水位时不发；
     * 未知时只允许单片在途，超过则不发。控制/音频不受此门限制。
     */
    private boolean videoGateOpen() {
        long q = lastQueuedBytes;
        if (q >= 0) return q <= HIGH_WATERMARK_BYTES;
        return unknownFlights < UNKNOWN_FLIGHT_LIMIT;
    }

    /**
     * A1：门控关闭时重读一次底层队列。
     * 读到已知值就恢复单片在途计数并写回当前状态；仍未知则把 lastQueuedBytes
     * 置为 -1 —— 绝不能保留上一次读到的低数值，否则「上次是 0KB」会在读取
     * 失败期间继续被当成当前队列状态，视频绕过门控继续灌。
     * 同一次持续未知只计一个 Episode（网络恢复可读后重新计数）。
     */
    void refreshQueueState() {
        long q;
        try { q = sink.queuedBytes(); } catch (Throwable t) { q = -1; }
        if (q >= 0) {
            unknownFlights = 0;
            lastQueuedBytes = q;
            unknownEpisodeOpen = false;
        } else {
            lastQueuedBytes = -1;
            if (!unknownEpisodeOpen) {
                unknownQueueEpisodes++;
                unknownEpisodeOpen = true;
            }
        }
    }

    /**
     * 等底层队列降到低水位。等待期间 P0/P1 一到就立刻返回（外层先发控制消息）。
     * v10：底层状态未知（-1）不再视为已排空 —— 保守地只允许单片在途，
     * 持续未知则暂停视频投递；200ms 超时后若底层仍高于高水位，调用方
     * 必须把视频任务放回队列而不是继续硬塞（见 {@link #videoGateOpen()}）。
     * v11 A1：未知时同样把 lastQueuedBytes 置 -1，同一轮未知只计一次。
     */
    private void waitForDrain() {
        long deadline = System.currentTimeMillis() + DRAIN_WAIT_MAX_MS;
        boolean countedUnknown = false;
        while (running && System.currentTimeMillis() < deadline) {
            synchronized (lock) {
                if (hasControlOrAudioLocked()) return;
            }
            long q;
            try { q = sink.queuedBytes(); } catch (Throwable t) { q = -1; }
            if (q < 0) {
                // 未知不是排空：lastQueuedBytes 必须立刻置 -1，下一个
                // videoGateOpen() 才看得见「当前状态未知」。
                lastQueuedBytes = -1;
                if (!countedUnknown) {
                    if (!unknownEpisodeOpen) {
                        unknownQueueEpisodes++;
                        unknownEpisodeOpen = true;
                    }
                    countedUnknown = true;
                }
                try { Thread.sleep(10); } catch (InterruptedException e) { return; }
                continue;
            }
            unknownFlights = 0;
            lastQueuedBytes = q;
            unknownEpisodeOpen = false;
            if (q <= LOW_WATERMARK_BYTES) return;
            try { Thread.sleep(5); } catch (InterruptedException e) { return; }
        }
        // 超时：最后再读一次 —— 仍高于高水位就由 videoGateOpen 挡住下一片，
        // 而不是无条件继续发。
        try {
            long q = sink.queuedBytes();
            if (q >= 0) {
                unknownFlights = 0;
                lastQueuedBytes = q;
                unknownEpisodeOpen = false;
            } else {
                lastQueuedBytes = -1;
                if (!unknownEpisodeOpen) {
                    unknownQueueEpisodes++;
                    unknownEpisodeOpen = true;
                }
            }
        } catch (Throwable ignored) {}
    }

    public long waitingBytes() {
        synchronized (lock) { return waitingBytes; }
    }

    public long p0Bytes() {
        synchronized (lock) { return p0Bytes; }
    }

    public int p0Size() {
        synchronized (lock) { return p0.size(); }
    }

    /** v11 A1：当前底层队列状态（-1 = 未知），供诊断面板如实显示。 */
    public long lastQueuedBytes() {
        return lastQueuedBytes;
    }

    /** v11 A2：当前未完成的本地手势（空串 = 无）。 */
    public String activeGestureId() {
        synchronized (lock) { return activeGestureId == null ? "" : activeGestureId; }
    }

    /** v11 A2：为当前手势预留的终止事件容量（字节）。 */
    public long reservedTerminationBytes() {
        synchronized (lock) { return reservedTerminationBytes; }
    }

    public long sentControlCount() { return sentControl; }
    public long sentAudioCount() { return sentAudio; }
    public long sentVideoFragmentCount() { return sentVideoFragments; }
    public long sentVideoBytes() { return sentVideoBytes; }
    public long droppedVideoTaskCount() { return droppedVideoTasks; }
    public long failedSendCount() { return failedSends; }
    public long coalescedMoveCount() { return coalescedMoves; }
    public long droppedMoveCount() { return droppedMoves; }
    public long droppedControlCount() { return droppedControl; }
    public long mergedPingCount() { return mergedPings; }
    public long droppedNotConnectedCount() { return droppedNotConnected; }
    public long unknownQueueEpisodeCount() { return unknownQueueEpisodes; }
    public long rejectedNewGestureDownCount() { return rejectedNewGestureDown; }
    public long lastControlWaitMs() { return lastP0WaitMs; }
    public long maxControlWaitMs() { return maxP0WaitMs; }

    private static long percentileOf(ArrayDeque<Long> q, double p) {
        if (q.isEmpty()) return -1;
        ArrayList<Long> sorted = new ArrayList<>(q);
        java.util.Collections.sort(sorted);
        int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        if (idx < 0) idx = 0;
        if (idx >= sorted.size()) idx = sorted.size() - 1;
        return sorted.get(idx);
    }

    public long p50ControlWaitMs() {
        synchronized (lock) { return percentileOf(p0Waits, 50); }
    }

    public long p95ControlWaitMs() {
        synchronized (lock) { return percentileOf(p0Waits, 95); }
    }

    /** 从控制消息文本里解析触控类型（只做轻量子串匹配，不做完整 JSON 解析）。 */
    static int touchKindOf(String s) {
        if (s == null || !s.contains("touch")) return TOUCH_NONE;
        if (s.contains("touchDown")) return TOUCH_DOWN;
        if (s.contains("touchMove")) return TOUCH_MOVE;
        if (s.contains("touchUp")) return TOUCH_UP;
        if (s.contains("touchCancel")) return TOUCH_CANCEL;
        return TOUCH_NONE;
    }

    /** 从控制消息文本里解析 gestureId（找不到返回 null）。 */
    static String gestureIdOf(String s) {
        if (s == null) return null;
        int i = s.indexOf("\"gestureId\"");
        if (i < 0) return null;
        int colon = s.indexOf(':', i);
        if (colon < 0) return null;
        int q1 = s.indexOf('"', colon);
        if (q1 < 0) return null;
        int q2 = s.indexOf('"', q1 + 1);
        if (q2 < 0) return null;
        return s.substring(q1 + 1, q2);
    }

    static boolean isPingOrPong(String s) {
        return s != null && (s.contains("\"ping\"") || s.contains("\"pong\""));
    }
}