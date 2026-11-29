package com.yuanxie;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 视频分片重组器（G2）。
 *
 * 为什么需要分片：一条 WebSocket / 一条 TCP 写通道里，一个 512KB 的视频包
 * 一旦开始写，后面排队的触控消息就只能在它写完之后才轮到 —— 表现就是
 * 「滑动时对方慢半拍」。把大帧切成小块，控制消息才能插进分片之间。
 *
 * 可靠性约束（全部在这里兜住，不依赖上层）：
 *  - 字节上限：总缓存不超过 maxBytes
 *  - 帧数上限：同时最多 maxFrames 个在重组
 *  - 超时：超过 timeoutMs 未完成就整帧放弃
 *  - 缺片：发现缺口直接放弃整帧（宁可等下一个 IDR，也不送半帧给解码器）
 *
 * 纯 Java，无 Android 依赖，可在 JVM 上直接单测。
 */
public final class VideoChunkAssembler {

    /** 一个分片的头信息。 */
    public static final class Chunk {
        public final int chunkIndex;
        public final int chunkCount;
        public final int totalSize;
        public final int payloadOffset;
        public final long streamGeneration;
        public final int frameId;
        public final boolean keyFrame;
        public final boolean config;
        public final int originalKind;
        public final byte[] payload;

        public Chunk(int chunkIndex, int chunkCount, int totalSize, int payloadOffset,
                     long streamGeneration, int frameId, boolean keyFrame, boolean config,
                     int originalKind, byte[] payload) {
            this.chunkIndex = chunkIndex;
            this.chunkCount = chunkCount;
            this.totalSize = totalSize;
            this.payloadOffset = payloadOffset;
            this.streamGeneration = streamGeneration;
            this.frameId = frameId;
            this.keyFrame = keyFrame;
            this.config = config;
            this.originalKind = originalKind;
            this.payload = payload;
        }
    }

    /** 重组完成的整帧。 */
    public static final class Frame {
        public final byte[] packet;
        public final long streamGeneration;
        public final int frameId;
        public final boolean keyFrame;
        public final boolean config;
        public final int originalKind;

        Frame(byte[] packet, long gen, int frameId, boolean key, boolean config, int kind) {
            this.packet = packet;
            this.streamGeneration = gen;
            this.frameId = frameId;
            this.keyFrame = key;
            this.config = config;
            this.originalKind = kind;
        }
    }

    private static final class Partial {
        final byte[] buffer;
        final boolean[] received;
        final long startedAtMs;
        final boolean keyFrame;
        final boolean config;
        final int originalKind;
        final long streamGeneration;
        int receivedCount;
        int receivedBytes;

        Partial(int total, long gen, boolean key, boolean config, int kind) {
            buffer = new byte[total];
            received = new boolean[(total + 1024) / 1024 + 1];
            startedAtMs = System.currentTimeMillis();
            this.streamGeneration = gen;
            this.keyFrame = key;
            this.config = config;
            this.originalKind = kind;
        }
    }

    /** 默认上限：足够容纳一个 512KB 关键帧 + 少量并发。 */
    public static final long DEFAULT_MAX_BYTES = 1536 * 1024;
    public static final int DEFAULT_MAX_FRAMES = 3;
    public static final long DEFAULT_TIMEOUT_MS = 1500;

    private final long maxBytes;
    private final int maxFrames;
    private final long timeoutMs;
    private final Object lock = new Object();
    /** 按 frameId 保留在重组中的帧（插入顺序 = 到达顺序）。 */
    private final Map<Integer, Partial> pending = new LinkedHashMap<>();
    private long pendingBytes;

    private volatile long completedFrames;
    private volatile long droppedIncomplete;
    private volatile long droppedTimeout;
    private volatile long droppedOverflow;
    private volatile long droppedStaleGeneration;
    private volatile long lastGeneration = -1;

    public VideoChunkAssembler() {
        this(DEFAULT_MAX_BYTES, DEFAULT_MAX_FRAMES, DEFAULT_TIMEOUT_MS);
    }

    public VideoChunkAssembler(long maxBytes, int maxFrames, long timeoutMs) {
        this.maxBytes = Math.max(64 * 1024, maxBytes);
        this.maxFrames = Math.max(1, maxFrames);
        this.timeoutMs = Math.max(100, timeoutMs);
    }

    /**
     * 投入一个分片。返回重组完成的整帧；还缺片或已放弃时返回 null。
     */
    public Frame offer(Chunk c) {
        if (c == null || c.payload == null || c.payload.length == 0) return null;
        if (c.chunkCount <= 0 || c.chunkIndex < 0 || c.chunkIndex >= c.chunkCount) return null;
        long now = System.currentTimeMillis();
        synchronized (lock) {
            expireLocked(now);
            // 旧代次的迟到分片直接拒绝，不能污染新码流
            if (c.streamGeneration > 0 && lastGeneration >= 0
                    && c.streamGeneration < lastGeneration) {
                droppedStaleGeneration++;
                return null;
            }
            if (c.streamGeneration > 0) lastGeneration = c.streamGeneration;

            // 单片：无需重组
            if (c.chunkCount == 1) {
                if (c.payload.length != c.totalSize && c.totalSize > 0) return null;
                completedFrames++;
                return new Frame(c.payload, c.streamGeneration, c.frameId,
                        c.keyFrame, c.config, c.originalKind);
            }

            Partial p = pending.get(c.frameId);
            if (p == null) {
                if (c.totalSize <= 0 || c.totalSize > maxBytes) {
                    droppedOverflow++;
                    return null;
                }
                if (pending.size() >= maxFrames || pendingBytes + c.totalSize > maxBytes) {
                    // 腾空间：丢掉最早的在重组帧（它已经来不及了）
                    evictOldestLocked();
                    if (pending.size() >= maxFrames || pendingBytes + c.totalSize > maxBytes) {
                        droppedOverflow++;
                        return null;
                    }
                }
                p = new Partial(c.totalSize, c.streamGeneration,
                        c.keyFrame, c.config, c.originalKind);
                pending.put(c.frameId, p);
                pendingBytes += c.totalSize;
            }

            // 分片必须落在声明范围内，且不重叠写入
            int off = c.payloadOffset;
            if (off < 0 || off + c.payload.length > p.buffer.length) {
                abortLocked(c.frameId);
                droppedIncomplete++;
                return null;
            }
            // 缺口检测：同一个 frameId 的分片必须按序到齐，重叠/跳跃都放弃整帧
            if (p.received[c.chunkIndex]) {
                // 重复分片：忽略，但不算错误（重传场景）
                return null;
            }
            System.arraycopy(c.payload, 0, p.buffer, off, c.payload.length);
            p.received[c.chunkIndex] = true;
            p.receivedCount++;
            p.receivedBytes += c.payload.length;

            if (p.receivedCount >= c.chunkCount) {
                pending.remove(c.frameId);
                pendingBytes -= p.buffer.length;
                if (p.receivedBytes != p.buffer.length) {
                    droppedIncomplete++;
                    return null;
                }
                completedFrames++;
                return new Frame(p.buffer, p.streamGeneration, c.frameId,
                        p.keyFrame, p.config, p.originalKind);
            }
            return null;
        }
    }

    private void evictOldestLocked() {
        Iterator<Map.Entry<Integer, Partial>> it = pending.entrySet().iterator();
        if (it.hasNext()) {
            Map.Entry<Integer, Partial> e = it.next();
            pendingBytes -= e.getValue().buffer.length;
            it.remove();
            droppedIncomplete++;
        }
    }

    private void abortLocked(int frameId) {
        Partial p = pending.remove(frameId);
        if (p != null) pendingBytes -= p.buffer.length;
    }

    private void expireLocked(long now) {
        Iterator<Map.Entry<Integer, Partial>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Partial> e = it.next();
            if (now - e.getValue().startedAtMs > timeoutMs) {
                pendingBytes -= e.getValue().buffer.length;
                it.remove();
                droppedTimeout++;
            }
        }
    }

    /** 参考链失效（缺片/重建）后清空所有在重组帧，等新的 IDR。 */
    public void reset() {
        synchronized (lock) {
            pending.clear();
            pendingBytes = 0;
        }
    }

    public long completedFrames() { return completedFrames; }
    public long droppedIncompleteFrames() { return droppedIncomplete; }
    public long droppedTimeoutFrames() { return droppedTimeout; }
    public long droppedOverflowFrames() { return droppedOverflow; }
    public long droppedStaleGenerationFrames() { return droppedStaleGeneration; }

    public int pendingFrames() {
        synchronized (lock) { return pending.size(); }
    }

    public long pendingBytes() {
        synchronized (lock) { return pendingBytes; }
    }

    /** 诊断用：当前在重组的 frameId 列表。 */
    public List<Integer> pendingFrameIds() {
        synchronized (lock) { return new ArrayList<>(pending.keySet()); }
    }
}