package com.yuanxie;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * 端到端触控确认统计（v9 阶段 F，纯逻辑）。
 *
 * 方向：协助端（RemoteSession）发触控消息时记下自己本地的发送时刻，
 * 被控端（ControlService）回 touchAck 时按 gestureId + sequence 匹配，
 * 用协助端自己的时钟算往返耗时 —— 绝不用两台手机之间未经同步的
 * 绝对时间算 RTT。
 *
 * 只保留最近 100 个 RTT 样本算 p50/p95；发送记录表有硬上限，
 * 防止手势风暴下无限增长。
 */
public final class TouchAckTracker {

    public static final String STAGE_RECEIVED = "RECEIVED";
    public static final String STAGE_ACCEPTED = "ACCEPTED";
    public static final String STAGE_COMPLETED = "COMPLETED";
    public static final String STAGE_REJECTED = "REJECTED";

    private static final int MAX_RTT_SAMPLES = 100;
    private static final int MAX_PENDING = 200;

    private final Map<String, Long> pending = new HashMap<>();
    private final ArrayDeque<Long> rtts = new ArrayDeque<>();
    private long lastRttMs = -1;
    private long accepted;
    private long rejected;
    private long completed;
    private String lastGestureId = "";
    private int lastSeq = -1;

    /** 发出一条触控消息时记下本地时刻（纳秒单调时钟）。 */
    public synchronized void noteSent(String gestureId, int seq) {
        if (gestureId == null) return;
        if (pending.size() >= MAX_PENDING) pending.clear();
        pending.put(gestureId + "#" + seq, System.nanoTime());
    }

    /**
     * 收到一条 touchAck。返回本次往返耗时（毫秒），没有匹配的发送记录时返回 -1。
     * REJECTED/COMPLETED 同样计入统计，但只有带发送记录的确认才能算出 RTT。
     */
    public synchronized long recordAck(String gestureId, int seq, String stage) {
        if (STAGE_ACCEPTED.equals(stage)) accepted++;
        else if (STAGE_REJECTED.equals(stage)) rejected++;
        else if (STAGE_COMPLETED.equals(stage)) completed++;
        if (gestureId == null) return -1;
        Long t = pending.remove(gestureId + "#" + seq);
        if (t == null) return -1;
        long rtt = (System.nanoTime() - t) / 1_000_000L;
        if (rtt < 0) rtt = 0;
        lastRttMs = rtt;
        lastGestureId = gestureId;
        lastSeq = seq;
        rtts.addLast(rtt);
        while (rtts.size() > MAX_RTT_SAMPLES) rtts.pollFirst();
        return rtt;
    }

    public synchronized long lastRttMs() { return lastRttMs; }

    public synchronized long percentile(double p) {
        if (rtts.isEmpty()) return -1;
        ArrayList<Long> sorted = new ArrayList<>(rtts);
        Collections.sort(sorted);
        int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        if (idx < 0) idx = 0;
        if (idx >= sorted.size()) idx = sorted.size() - 1;
        return sorted.get(idx);
    }

    public synchronized long p50Ms() { return percentile(50); }
    public synchronized long p95Ms() { return percentile(95); }
    public synchronized long acceptedCount() { return accepted; }
    public synchronized long rejectedCount() { return rejected; }
    public synchronized long completedCount() { return completed; }
    public synchronized String lastGestureId() { return lastGestureId; }
    public synchronized int lastSeq() { return lastSeq; }
    public synchronized int sampleCount() { return rtts.size(); }
}
