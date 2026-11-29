package com.yuanxie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * v9 阶段 C/I：分片大小按实测速率定（单片占用写线程 ≤20ms）。
 *
 * 关键回归：稳定但慢的链路（100KB/s）绝不能因为「没丢帧」
 * 就一路放大到 32KB；32KB 只有实测证明 20ms 能发完才允许。
 */
public class ChunkSizePolicyTest {

    @Before public void fastCooldown() {
        ChunkSizePolicy.growCooldownMs = 0;
    }

    @After public void restoreCooldown() {
        ChunkSizePolicy.growCooldownMs = 2000;
    }

    @Test public void startsAt2k() {
        assertEquals(2048, new ChunkSizePolicy().chunkSize());
    }

    @Test public void slowStableLinkNeverReaches32k() {
        ChunkSizePolicy p = new ChunkSizePolicy();
        p.setMeasuredBytesPerSec(100 * 1024);
        for (int i = 0; i < 20; i++) p.evaluate(100 * 1024, false);
        assertTrue("100KB/s 下分片不应超过 4KB，实际 " + p.chunkSize(),
                p.chunkSize() <= 4 * 1024);
    }

    @Test public void fastLinkGrowsButCapsAt16kWithoutProof() {
        ChunkSizePolicy p = new ChunkSizePolicy();
        for (int i = 0; i < 10; i++) p.evaluate(2_000_000, false);
        assertEquals(16 * 1024, p.chunkSize());
    }

    @Test public void thirtyTwoKRequiresProof() {
        ChunkSizePolicy p = new ChunkSizePolicy();
        for (int i = 0; i < 10; i++) p.evaluate(10_000_000, false);
        assertEquals("未证明前即使 10MB/s 也不应到 32KB", 16 * 1024, p.chunkSize());
        p.setLargeChunkProven(true);
        for (int i = 0; i < 10; i++) p.evaluate(10_000_000, false);
        assertEquals(32 * 1024, p.chunkSize());
    }

    @Test public void slowdownShrinksImmediately() {
        ChunkSizePolicy p = new ChunkSizePolicy();
        for (int i = 0; i < 10; i++) p.evaluate(2_000_000, false);
        assertEquals(16 * 1024, p.chunkSize());
        // 速率掉到 50KB/s：目标约 1KB，下一拍就应立即缩小，不等冷却。
        p.evaluate(50 * 1024, false);
        assertEquals(1024, p.chunkSize());
    }

    @Test public void troubleHalvesImmediately() {
        ChunkSizePolicy p = new ChunkSizePolicy();
        for (int i = 0; i < 10; i++) p.evaluate(2_000_000, false);
        assertEquals(16 * 1024, p.chunkSize());
        p.evaluate(2_000_000, true);
        assertEquals(8 * 1024, p.chunkSize());
    }

    @Test public void targetForRate() {
        assertEquals(2048, ChunkSizePolicy.targetForRate(100 * 1024, false, 32 * 1024));
        assertEquals(2048, ChunkSizePolicy.targetForRate(0, false, 32 * 1024));
        assertEquals(16 * 1024, ChunkSizePolicy.targetForRate(2_000_000, false, 32 * 1024));
        assertEquals(32 * 1024,
                ChunkSizePolicy.targetForRate(ChunkSizePolicy.RATE_FOR_32K, true, 32 * 1024));
        assertEquals("对端上限更小时不得越界",
                4096, ChunkSizePolicy.targetForRate(10_000_000, true, 4096));
    }
}
