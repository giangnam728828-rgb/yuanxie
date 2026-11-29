package com.yuanxie;

/**
 * 视频分片大小自适应（v9 阶段 C，重写）。
 *
 * v8 的规则是「8KB 起步，健康 5 拍后放大到 32KB」—— 稳定不代表速度够快。
 * 一条稳定但只有 100KB/s 的链路，32KB 分片仍会阻塞数百毫秒，触控照样被堵。
 *
 * 新规则围绕一个目标：单个视频分片占用传输写线程的时间尽量不超过 20ms。
 *
 *   targetChunkBytes = measuredBytesPerSec × 0.020
 *
 * 钳制：最小 1KB，初始 2KB，常规 2～8KB，快速链路上限 16KB；
 * 32KB 只有实测证明 20ms 内能发完（速率 ≥ 1.6MB/s 且已标记 proven）
 * 才允许。降速时立即缩小，恢复时缓慢增大（每次最多翻倍，且有冷却），
 * 不受「本地发送被接受的速度」误导 —— 只认实测交付吞吐。
 *
 * 中继 WebSocket 和直连 TCP 各持一个实例（见 ShareService），参数互不干扰。
 * 纯逻辑，可在 JVM 上直接单测。
 */
public final class ChunkSizePolicy {

    /** 分片大小上下限（字节）。 */
    public static final int MIN_CHUNK = 1 * 1024;
    public static final int START_CHUNK = 2 * 1024;
    public static final int MAX_CHUNK = 32 * 1024;
    /** 未证明能 20ms 发完 32KB 之前，常规上限。 */
    public static final int FAST_CAP_CHUNK = 16 * 1024;
    /** 单个分片的目标最长占用时间（毫秒）。 */
    public static final int TARGET_BLOCK_MS = 20;
    /** 32KB 分片 20ms 发完所需的最低实测速率（字节/秒）。 */
    public static final long RATE_FOR_32K = 32L * 1024 * 1000 / TARGET_BLOCK_MS;

    /** 恢复时两次放大之间的冷却（毫秒），测试可注入 0。 */
    static volatile long growCooldownMs = 2000;

    private int chunkSize = START_CHUNK;
    private int peerMax = MAX_CHUNK;
    private long measuredBytesPerSec;
    private boolean largeChunkProven;
    private long lastGrowAtMs;

    public void setPeerMax(int max) {
        this.peerMax = max <= 0 ? MAX_CHUNK : Math.max(MIN_CHUNK, Math.min(MAX_CHUNK, max));
        if (chunkSize > peerMax) chunkSize = peerMax;
    }

    public void setMeasuredBytesPerSec(long v) {
        measuredBytesPerSec = v > 0 ? v : 0;
    }

    public long measuredBytesPerSec() { return measuredBytesPerSec; }

    /**
     * 标记「实测证明 32KB 分片也能在 20ms 内发完」。
     * 只有调用方用持续的真实交付吞吐确认后才能置 true，绝不能只凭「没丢帧」就置位。
     */
    public void setLargeChunkProven(boolean v) { largeChunkProven = v; }
    public boolean largeChunkProven() { return largeChunkProven; }

    public int chunkSize() { return chunkSize; }

    /** 按实测速率算目标分片大小（钳制后）。 */
    public static int targetForRate(long bytesPerSec, boolean largeProven, int peerMax) {
        int cap = largeProven ? MAX_CHUNK : FAST_CAP_CHUNK;
        if (peerMax > 0) cap = Math.min(cap, peerMax);
        if (bytesPerSec <= 0) return Math.min(START_CHUNK, cap);
        long target = bytesPerSec * TARGET_BLOCK_MS / 1000;
        if (target < MIN_CHUNK) return MIN_CHUNK;
        if (target > cap) return cap;
        return (int) target;
    }

    public int targetForRate(long bytesPerSec) {
        return targetForRate(bytesPerSec, largeChunkProven, peerMax);
    }

    /**
     * 每个评估拍调用一次（生产约每秒一拍）。
     *
     * @param measuredBps   本拍实测交付吞吐（字节/秒），<=0 表示未知
     * @param networkTrouble 本拍是否出现真实网络问题（底层积压丢帧/发送失败）
     * @return 分片大小是否变化
     */
    public boolean evaluate(long measuredBps, boolean networkTrouble) {
        if (measuredBps > 0) measuredBytesPerSec = measuredBps;
        if (networkTrouble) {
            lastGrowAtMs = 0;
            int next = Math.max(MIN_CHUNK, chunkSize / 2);
            if (next == chunkSize) return false;
            chunkSize = next;
            return true;
        }
        int target = targetForRate(measuredBytesPerSec);
        if (chunkSize > target) {
            // 降速立即缩小：不等待冷却，触控不能等下一个评估拍。
            chunkSize = target;
            lastGrowAtMs = 0;
            return true;
        }
        if (chunkSize >= target) return false;
        long now = System.currentTimeMillis();
        if (lastGrowAtMs > 0 && now - lastGrowAtMs < growCooldownMs) return false;
        lastGrowAtMs = now;
        int next = Math.min(target, chunkSize * 2);
        if (next == chunkSize) return false;
        chunkSize = next;
        return true;
    }

    /** 旧入口：只有「是否拥塞」信息时，用上次实测速率评估。 */
    public boolean evaluate(boolean networkTrouble) {
        return evaluate(measuredBytesPerSec, networkTrouble);
    }
}
