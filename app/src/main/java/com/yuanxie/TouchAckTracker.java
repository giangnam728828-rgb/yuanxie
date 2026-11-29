package com.yuanxie;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 端到端触控确认统计（v10 阶段 B：分阶段记录）。
 *
 * v9 的问题：ControlService 对同一条触控事件会发 RECEIVED、ACCEPTED、
 * COMPLETED/REJECTED 多个阶段，但 recordAck() 在收到第一条 ACK 时就
 * {@code pending.remove(...)}，RECEIVED 一到，后面的 ACCEPTED 和
 * COMPLETED 就找不到原始发送时间 —— 显示的 TouchAck RTT 根本不是
 * 完整的触控执行时间。
 *
 * v10 改成阶段独立记录：每条事件保留 sentAt 与各阶段到达时刻，
 * 每个阶段分别算 RTT；只有收到终态（COMPLETED/REJECTED）或超时清理时
 * 才删除记录。方向不变：协助端发触控消息时记下自己本地的发送时刻，
 * 被控端回 touchAck 时按 gestureId + sequence 匹配，用协助端自己的
 * 单调时钟算往返耗时 —— 绝不用两台手机之间未经同步的绝对时间算 RTT。
 *
 * 只保留最近 100 个 RTT 样本；发送记录表有硬上限，防止手势风暴下无限增长。
 */
public final class TouchAckTracker {

    public static final String STAGE_RECEIVED = "RECEIVED";
    public static final String STAGE_ACCEPTED = "ACCEPTED";
    /** v13.2：Android 已接受这次手势（首个分段派发成功）。 */
    public static final String STAGE_APPLIED = "APPLIED";
    public static final String STAGE_COMPLETED = "COMPLETED";
    public static final String STAGE_REJECTED = "REJECTED";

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
        long completedAtNs = -1;
        long rejectedAtNs = -1;
        String rejectedReason = "";
        Record(long sentAtNs) { this.sentAtNs = sentAtNs; }
    }

    private final Map<String, Record> pending = new HashMap<>();
    /** 合并样本（任意阶段各记一个，兼容 v9 的 p50/p95 口径）。 */
    private final ArrayDeque<Long> rtts = new ArrayDeque<>();
    private final ArrayDeque<Long> rttsReceived = new ArrayDeque<>();
    private final ArrayDeque<Long> rttsAccepted = new ArrayDeque<>();
    private final ArrayDeque<Long> rttsApplied = new ArrayDeque<>();
    private final ArrayDeque<Long> rttsCompleted = new ArrayDeque<>();
    private long lastRttMs = -1;
    private long lastReceivedRttMs = -1;
    private long lastAcceptedRttMs = -1;
    private long lastAppliedRttMs = -1;
    private long lastCompletedRttMs = -1;
    private long accepted;
    private long applied;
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
     * RECEIVED/ACCEPTED 只记阶段时刻，不删除记录；COMPLETED/REJECTED 是终态，
     * 记完后删除记录。REJECTED/COMPLETED 同样计入统计。
     */
    public synchronized long recordAck(String gestureId, int seq, String stage) {
        return recordAck(gestureId, seq, stage, "");
    }

    public synchronized long recordAck(String gestureId, int seq, String stage, String reason) {
        if (STAGE_ACCEPTED.equals(stage)) accepted++;
        else if (STAGE_APPLIED.equals(stage)) applied++;
        else if (STAGE_REJECTED.equals(stage)) rejected++;
        else if (STAGE_COMPLETED.equals(stage)) completed++;
        if (gestureId == null) return -1;
        Record r = pending.get(gestureId + "#" + seq);
        if (r == null) return -1;
        long now = System.nanoTime();
        long rtt = (now - r.sentAtNs) / 1_000_000L;
        if (rtt < 0) rtt = 0;
        lastRttMs = rtt;
        lastGestureId = gestureId;
        lastSeq = seq;
        addSample(rtts, rtt);
        if (STAGE_RECEIVED.equals(stage)) {
            if (r.receivedAtNs < 0) r.receivedAtNs = now;
            lastReceivedRttMs = rtt;
            addSample(rttsReceived, rtt);
        } else if (STAGE_ACCEPTED.equals(stage)) {
            if (r.acceptedAtNs < 0) r.acceptedAtNs = now;
            lastAcceptedRttMs = rtt;
            addSample(rttsAccepted, rtt);
        } else if (STAGE_APPLIED.equals(stage)) {
            if (r.appliedAtNs < 0) r.appliedAtNs = now;
            lastAppliedRttMs = rtt;
            addSample(rttsApplied, rtt);
        } else if (STAGE_COMPLETED.equals(stage)) {
            if (r.completedAtNs < 0) r.completedAtNs = now;
            lastCompletedRttMs = rtt;
            addSample(rttsCompleted, rtt);
            pending.remove(gestureId + "#" + seq);
        } else if (STAGE_REJECTED.equals(stage)) {
            if (r.rejectedAtNs < 0) r.rejectedAtNs = now;
            if (reason != null) r.rejectedReason = reason;
            pending.remove(gestureId + "#" + seq);
        }
        return rtt;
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
    public synchronized long p50CompletedMs() { return percentileOf(rttsCompleted, 50); }
    public synchronized long p95CompletedMs() { return percentileOf(rttsCompleted, 95); }

    public synchronized long acceptedCount() { return accepted; }
    public synchronized long appliedCount() { return applied; }
    public synchronized long rejectedCount() { return rejected; }
    public synchronized long completedCount() { return completed; }
    public synchronized long timeoutCount() { return timeouts; }
    public synchronized int pendingCount() { return pending.size(); }
    public synchronized String lastGestureId() { return lastGestureId; }
    public synchronized int lastSeq() { return lastSeq; }
    public synchronized int sampleCount() { return rtts.size(); }
}
