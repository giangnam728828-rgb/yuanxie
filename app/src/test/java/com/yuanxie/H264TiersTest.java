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

    // ---------- v9 G：清晰度与流畅度模式分开 ----------

    @Test public void defaultModeIsFluent() {
        assertEquals(H264Tiers.Mode.FLUENT, H264Tiers.DEFAULT_MODE);
        assertEquals(1280, H264Tiers.DEFAULT_MODE.targetLongEdge);
        assertTrue("流畅优先目标帧率应 >=24", H264Tiers.DEFAULT_MODE.fps >= 24);
        assertEquals("默认档位仍是 1280 长边", 1280,
                H264Tiers.tier(H264Tiers.DEFAULT_INDEX).targetLongEdge);
        assertEquals("默认档位帧率已从 15 提到 24", 24,
                H264Tiers.tier(H264Tiers.DEFAULT_INDEX).fps);
    }

    @Test public void modesCoverFluentBalancedClear() {
        assertEquals(1600, H264Tiers.Mode.BALANCED.targetLongEdge);
        assertEquals(24, H264Tiers.Mode.BALANCED.fps);
        assertEquals(1920, H264Tiers.Mode.CLEAR.targetLongEdge);
        assertTrue(H264Tiers.Mode.CLEAR.fps >= 15);
    }

    @Test public void clampFpsUsesHardwareRange() {
        assertEquals(24, H264Tiers.clampFps(30, 1, 24));
        assertEquals(30, H264Tiers.clampFps(30, 1, 60));
        assertEquals(15, H264Tiers.clampFps(10, 15, 30));
        assertEquals(30, H264Tiers.clampFps(30, 0, 0));
    }
}