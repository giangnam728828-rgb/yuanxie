package com.yuanxie;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 端到端触控确认统计（v11 阶段 B：真实执行状态）。
 *
 * v9/v10 的问题：所有阶段共用一个 pending 表，收到第一条 ACK 就摘记录，
 * 而且只区分 RECEIVED/ACCEPTED/COMPLETED/REJECTED —— 被控端「真的把
 * 手指派发到 Android 手势回调」没有单独状态，MOVE 被更新的 MOVE 替换
 * 后还在等永远不来的 COMPLETED。
 *
 * v11 状态含义（与方案 B1 一致）：
 * <ul>
 *   <li>RECEIVED —— 被控端收到触控消息</li>
 *   <li>ACCEPTED —— 被控端状态机接受该事件</li>
 *   <li>APPLIED —— 对应位置更新已经进入 Android 手势派发回调
 *       （派发回调 onCompleted/onCancelled 各自的确认）</li>
 *   <li>SUPERSEDED —— 该 MOVE 在派发前被更新的 MOVE / UP 替换</li>
 *   <li>REJECTED —— 事件被拒绝或派发失败</li>
 *   <li>GESTURE_COMPLETED —— 整个手势正常结束</li>
 * </ul>
 *
 * 每条被采样的 MOVE 都有合理终态：被替换记 SUPERSEDED，派发成功记
 * APPLIED（GESTURE_COMPLETED 同时到达时以它为准），派发失败记 REJECTED。
 * COMPLETED 作为 GESTURE_COMPLETED 的旧名接受，兼容升级期间两端混用。
 *
 * 方向不变：协助端发触控消息时记下本地发送时刻，被控端回 touchAck 时按
 * gestureId + sequence 匹配，用协助端自己的单调时钟算往返耗时 —— 绝不用
 * 两台手机之间未经同步的绝对时间算 RTT。
 *
 * 只保留最近 100 个 RTT 样本；发送记录表有硬上限，防止手势风暴下无限增长。
 */
public final class TouchAckTracker {

    public static final String STAGE_RECEIVED = "RECEIVED";
    public static final String STAGE_ACCEPTED = "ACCEPTED";
    public static final String STAGE_APPLIED = "APPLIED";
    public static final String STAGE_SUPERSEDED = "SUPERSEDED";
    public static final String STAGE_REJECTED = "REJECTED";
    public static final String STAGE_COMPLETED = "COMPLETED";
    public static final String STAGE_GESTURE_COMPLETED = "GESTURE_COMPLETED";
    /** 旧的终态名（v10 发送端可能还在用），按 GESTURE_COMPLETED 处理。 */
    public static final String STAGE_COMPLETED_ALIAS = "COMPLETED";

    private static final int MAX_RTT_SAMPLES = 100;
    private static final int MAX_PENDING = 200;
    /** 未收到终态确认的记录超过这个时间就按超时清理，并单独计数。 */
    static final long PENDING_TIMEOUT_MS = 10_000;

    /** 一条触控事件在各阶段的到达时刻（单调时钟，毫秒）。 */
    private static final class Record {
        final long sentAtNs;
        long receivedAtNs = -1;
        long acceptedAtNs = -1;
        long appliedAtNs = -1;
        long supersededAtNs = -1;
        long rejectedAtNs = -1;
        long completedAtNs = -1;
        String rejectedReason = "";
        Record(long sentAtNs) { this.sentAtNs = sentAtNs; }
    }

    private final Map<String, Record> pending = new HashMap<>();
    /** 合并样本（任意阶段各记一个，兼容 v9/v10 的 p50/p95 口径）。 */
    private final ArrayDeque<Long> rtts = new ArrayDeque<>();
    private final ArrayDeque<Long> rttsReceived = new ArrayDeque<>();
    private final ArrayDeque<Long> rttsAccepted = new ArrayDeque<>();
    private final ArrayDeque<Long> rttsApplied = new ArrayDeque<>();
    private final ArrayDeque<Long> rttsSuperseded = new ArrayDeque<>();
    private final ArrayDeque<Long> rttsCompleted = new ArrayDeque<>();
    private long lastRttMs = -1;
    private long lastReceivedRttMs = -1;
    private long lastAcceptedRttMs = -1;
    private long lastAppliedRttMs = -1;
    private long lastSupersededRttMs = -1;
    private long lastCompletedRttMs = -1;
    private long received;
    private long accepted;
    private long applied;
    private long superseded;
    private long rejected;
    private long completed;
    private long timeouts;
    private String lastGestureId = "";
    private int lastSeq = -1;

    /** 发出一条触控消息时记下本地时刻（纳秒单调时钟）。 */
    public synchronized void noteSent(String gestureId, int seq) {
        if (gestureId == null) return;
        pruneStaleLocked();
        if (pending.size() >= MAX_PENDING) {
            // 硬上限：宁可丢最旧的未完成记录，也不能无限增长。
            String oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<String, Record> e : pending.entrySet()) {
                if (e.getValue().sentAtNs < oldestAt) {
                    oldestAt = e.getValue().sentAtNs;
                    oldest = e.getKey();
                }
            }
            if (oldest != null) {
                pending.remove(oldest);
                timeouts++;
            }
        }
        pending.put(gestureId + "#" + seq, new Record(System.nanoTime()));
    }

    /**
     * 收到一条 touchAck。返回该阶段的往返耗时（毫秒），没有匹配的发送记录时返回 -1。
     * RECEIVED/ACCEPTED/APPLIED 只记阶段时刻，不删除记录；SUPERSEDED/REJECTED/
     * GESTURE_COMPLETED 是终态，记完后删除记录。REJECTED/COMPLETED 同样计入统计。
     * 同一个 segment 重复发来的终态只认第一次（重复确认直接忽略）。
     */
    public synchronized long recordAck(String gestureId, int seq, String stage) {
        return recordAck(gestureId, seq, stage, "");
    }

    public synchronized long recordAck(String gestureId, int seq, String stage, String reason) {
        if (gestureId == null) return -1;
        String key = gestureId + "#" + seq;
        Record r = pending.get(key);
        if (r == null) return -1;
        // 终态幂等：同一个 segment 不能重复发送终态确认，第二次直接忽略。
        if (isTerminal(stage) && isTerminalRecorded(r, stage)) return -1;

        long now = System.nanoTime();
        long rtt = (now - r.sentAtNs) / 1_000_000L;
        if (rtt < 0) rtt = 0;
        lastRttMs = rtt;
        lastGestureId = gestureId;
        lastSeq = seq;
        addSample(rtts, rtt);
        if (STAGE_RECEIVED.equals(stage)) {
            if (r.receivedAtNs < 0) {
                r.receivedAtNs = now;
                received++;
                lastReceivedRttMs = rtt;
                addSample(rttsReceived, rtt);
            }
        } else if (STAGE_ACCEPTED.equals(stage)) {
            if (r.acceptedAtNs < 0) {
                r.acceptedAtNs = now;
                accepted++;
                lastAcceptedRttMs = rtt;
                addSample(rttsAccepted, rtt);
            }
        } else if (STAGE_APPLIED.equals(stage)) {
            if (r.appliedAtNs < 0) {
                r.appliedAtNs = now;
                applied++;
                lastAppliedRttMs = rtt;
                addSample(rttsApplied, rtt);
            }
        } else if (STAGE_SUPERSEDED.equals(stage)) {
            if (r.supersededAtNs < 0) {
                r.supersededAtNs = now;
                superseded++;
                lastSupersededRttMs = rtt;
                addSample(rttsSuperseded, rtt);
            }
            pending.remove(key);
        } else if (STAGE_REJECTED.equals(stage)) {
            if (r.rejectedAtNs < 0) {
                r.rejectedAtNs = now;
                rejected++;
                if (reason != null) r.rejectedReason = reason;
            }
            pending.remove(key);
        } else if (STAGE_GESTURE_COMPLETED.equals(stage)
                || STAGE_COMPLETED.equals(stage)) {
            if (r.completedAtNs < 0) {
                r.completedAtNs = now;
                completed++;
                lastCompletedRttMs = rtt;
                addSample(rttsCompleted, rtt);
            }
            // 手势整体正常结束 = 该记录的终态（GESTURE_COMPLETED 同时
            // 表示此前每条被采样的 MOVE 都已派发或替换）。
            pending.remove(key);
        }
        return rtt;
    }

    /** 该阶段是否为终态（记录该阶段后不再等待）。 */
    private static boolean isTerminal(String stage) {
        return STAGE_SUPERSEDED.equals(stage) || STAGE_REJECTED.equals(stage)
                || STAGE_GESTURE_COMPLETED.equals(stage)
                || STAGE_COMPLETED.equals(stage);
    }

    /** 该记录是否已经记过终态（幂等去重）。 */
    private static boolean isTerminalRecorded(Record r, String stage) {
        if (STAGE_SUPERSEDED.equals(stage)) return r.supersededAtNs > 0;
        if (STAGE_REJECTED.equals(stage)) return r.rejectedAtNs > 0;
        return r.completedAtNs > 0;
    }

    private static void addSample(ArrayDeque<Long> q, long rtt) {
        q.addLast(rtt);
        while (q.size() > MAX_RTT_SAMPLES) q.pollFirst();
    }

    /** 清理超过 PENDING_TIMEOUT_MS 仍未收到终态确认的记录，超时数单独计数。 */
    private void pruneStaleLocked() {
        long now = System.nanoTime();
        ArrayList<String> stale = new ArrayList<>();
        for (Map.Entry<String, Record> e : pending.entrySet()) {
            if ((now - e.getValue().sentAtNs) / 1_000_000L > PENDING_TIMEOUT_MS) {
                stale.add(e.getKey());
            }
        }
        for (String k : stale) {
            pending.remove(k);
            timeouts++;
        }
    }

    /** 立即做一次超时清理（测试与诊断用）。 */
    public synchronized void pruneStale() { pruneStaleLocked(); }

    public synchronized long lastRttMs() { return lastRttMs; }
    public synchronized long lastReceivedRttMs() { return lastReceivedRttMs; }
    public synchronized long lastAcceptedRttMs() { return lastAcceptedRttMs; }
    public synchronized long lastAppliedRttMs() { return lastAppliedRttMs; }
    public synchronized long lastSupersededRttMs() { return lastSupersededRttMs; }
    public synchronized long lastCompletedRttMs() { return lastCompletedRttMs; }

    private static long percentileOf(ArrayDeque<Long> q, double p) {
        if (q.isEmpty()) return -1;
        ArrayList<Long> sorted = new ArrayList<>(q);
        Collections.sort(sorted);
        int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        if (idx < 0) idx = 0;
        if (idx >= sorted.size()) idx = sorted.size() - 1;
        return sorted.get(idx);
    }

    public synchronized long percentile(double p) { return percentileOf(rtts, p); }
    public synchronized long p50Ms() { return percentile(50); }
    public synchronized long p95Ms() { return percentile(95); }
    public synchronized long p50ReceivedMs() { return percentileOf(rttsReceived, 50); }
    public synchronized long p95ReceivedMs() { return percentileOf(rttsReceived, 95); }
    public synchronized long p50AcceptedMs() { return percentileOf(rttsAccepted, 50); }
    public synchronized long p95AcceptedMs() { return percentileOf(rttsAccepted, 95); }
    public synchronized long p50AppliedMs() { return percentileOf(rttsApplied, 50); }
    public synchronized long p95AppliedMs() { return percentileOf(rttsApplied, 95); }
    public synchronized long p50SupersededMs() { return percentileOf(rttsSuperseded, 50); }
    public synchronized long p95SupersededMs() { return percentileOf(rttsSuperseded, 95); }
    public synchronized long p50CompletedMs() { return percentileOf(rttsCompleted, 50); }
    public synchronized long p95CompletedMs() { return percentileOf(rttsCompleted, 95); }

    public synchronized long receivedCount() { return received; }
    public synchronized long acceptedCount() { return accepted; }
    public synchronized long appliedCount() { return applied; }
    public synchronized long supersededCount() { return superseded; }
    public synchronized long rejectedCount() { return rejected; }
    public synchronized long completedCount() { return completed; }
    public synchronized long timeoutCount() { return timeouts; }
    public synchronized int pendingCount() { return pending.size(); }
    public synchronized String lastGestureId() { return lastGestureId; }
    public synchronized int lastSeq() { return lastSeq; }
    public synchronized int sampleCount() { return rtts.size(); }
}