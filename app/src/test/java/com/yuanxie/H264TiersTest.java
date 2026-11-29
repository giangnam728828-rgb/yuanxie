package com.yuanxie;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** H.264 档位与编码尺寸计算（C1）。 */
public class H264TiersTest {

    @Test public void portrait1080x2400LongEdge1280GivesAbout576x1280() {
        int[] s = H264Tiers.encodeSize(1280, 1080, 2400);
        assertEquals(576, s[0]);
        assertEquals(1280, s[1]);
    }

    @Test public void portrait1080x2400LongEdge1600GivesAbout720x1600() {
        int[] s = H264Tiers.encodeSize(1600, 1080, 2400);
        assertEquals(720, s[0]);
        assertEquals(1600, s[1]);
    }

    @Test public void portrait1080x2400LongEdge1920GivesAbout864x1920() {
        int[] s = H264Tiers.encodeSize(1920, 1080, 2400);
        assertEquals(864, s[0]);
        assertEquals(1920, s[1]);
    }

    @Test public void portrait1080x2400LongEdge720GivesAbout320x720() {
        int[] s = H264Tiers.encodeSize(720, 1080, 2400);
        assertEquals(320, s[0]);
        assertEquals(720, s[1]);
    }

    @Test public void landscapeKeepsAspectAndAlignment() {
        int[] s = H264Tiers.encodeSize(1280, 2400, 1080);
        assertEquals(1280, s[0]);
        assertEquals(576, s[1]);
        // 宽 16 对齐、高偶数
        assertTrue(s[0] % 16 == 0);
        assertTrue(s[1] % 2 == 0);
    }

    @Test public void smallScreensAreClampedToMinimum() {
        int[] s = H264Tiers.encodeSize(1920, 100, 200);
        assertTrue(s[0] >= 16);
        assertTrue(s[1] >= 2);
    }

    @Test public void invalidInputReturnsZero() {
        assertEquals(0, H264Tiers.encodeSize(1280, 0, 2400)[0]);
        assertEquals(0, H264Tiers.encodeSize(1280, 1080, -5)[0]);
    }

    @Test public void tierIndexIsClamped() {
        assertEquals("保底", H264Tiers.tier(99).name);
        assertEquals("高清", H264Tiers.tier(-3).name);
        assertEquals(1280, H264Tiers.tier(H264Tiers.DEFAULT_INDEX).targetLongEdge);
    }

    @Test public void tiersAreOrderedHighToLow() {
        assertTrue(H264Tiers.TIERS[0].targetLongEdge > H264Tiers.TIERS[1].targetLongEdge);
        assertTrue(H264Tiers.TIERS[1].targetLongEdge > H264Tiers.TIERS[2].targetLongEdge);
        assertTrue(H264Tiers.TIERS[2].targetLongEdge > H264Tiers.TIERS[3].targetLongEdge);
        assertTrue(H264Tiers.TIERS[3].targetLongEdge > H264Tiers.TIERS[4].targetLongEdge);
        // 默认是均衡档
        assertEquals("均衡", H264Tiers.tier(H264Tiers.DEFAULT_INDEX).name);
    }

    @Test public void aspectRatioPreservedAcrossTiers() {
        // 宽对齐 16 会有最多 16px 的量化误差（保底档 324→320 即 ~1.2%），
        // 属编码器友好的有意取舍：比例保持在 5% 以内，且长边精确命中目标。
        for (H264Tiers.Tier t : H264Tiers.TIERS) {
            int[] s = H264Tiers.encodeSize(t.targetLongEdge, 1080, 2400);
            double actual = (double) s[1] / s[0];
            double expected = 2400.0 / 1080.0;
            assertTrue("档 " + t.name + " 比例 " + actual + " != " + expected,
                    Math.abs(actual - expected) < 0.05);
            int longEdge = Math.max(s[0], s[1]);
            assertTrue("档 " + t.name + " 长边应接近 " + t.targetLongEdge,
                    Math.abs(longEdge - t.targetLongEdge) <= 16);
        }
    }
}