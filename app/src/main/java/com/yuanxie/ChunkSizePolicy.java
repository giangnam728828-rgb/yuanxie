package com.yuanxie;

/**
 * 视频分片大小自适应（G2）。
 *
 * 为什么需要：分片越小，控制消息越容易插进来（触控跟手）；分片越大，
 * 每片的固定开销越少、吞吐越高。链路状况会变，固定 8KB 只是折中。
 *
 * 规则：
 *  - 起始 8KB（兼顾跟手与开销）
 *  - 链路持续健康 → 逐步放大到 32KB，减少每包开销
 *  - 出现真实网络丢帧或发送失败 → 立即回落到 4KB，优先保住触控
 *  - 上下限受对端声明能力约束（chunkMax），绝不发对端不愿意收的大小
 *
 * 纯逻辑，可在 JVM 上直接单测。
 */
public final class ChunkSizePolicy {

    /** 分片大小上下限（字节）。 */
    public static final int MIN_CHUNK = 2 * 1024;
    public static final int START_CHUNK = 8 * 1024;
    public static final int MAX_CHUNK = 32 * 1024;

    /** 连续健康多少拍才放大一档。 */
    private static final int GROW_SAMPLES = 5;

    private int chunkSize = START_CHUNK;
    private int peerMax = MAX_CHUNK;
    private int healthyStreak;

    public void setPeerMax(int max) {
        this.peerMax = max <= 0 ? MAX_CHUNK : Math.max(MIN_CHUNK, Math.min(MAX_CHUNK, max));
        // 对端上限变小时立刻收窄，不能继续发超限分片
        if (chunkSize > peerMax) chunkSize = peerMax;
    }

    public int chunkSize() { return chunkSize; }

    /**
     * 每个评估拍调用一次。
     *
     * @param networkTrouble 本拍是否出现真实网络问题（底层积压丢帧/发送失败）
     * @return 分片大小是否变化
     */
    public boolean evaluate(boolean networkTrouble) {
        if (networkTrouble) {
            healthyStreak = 0;
            int next = Math.max(MIN_CHUNK, chunkSize / 2);
            if (next == chunkSize) return false;
            chunkSize = next;
            return true;
        }
        if (chunkSize >= peerMax) {
            healthyStreak = 0;
            return false;
        }
        if (++healthyStreak < GROW_SAMPLES) return false;
        healthyStreak = 0;
        int next = Math.min(peerMax, chunkSize * 2);
        if (next == chunkSize) return false;
        chunkSize = next;
        return true;
    }
}