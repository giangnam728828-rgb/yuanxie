package com.yuanxie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

/**
 * 二进制包格式：头长度、JSON 字段、负载位置。
 * 解码端要靠这些字段判断「是不是关键帧」「PTS 是多少」，写歪一个字节就会花屏。
 */
public class FramesTest {

    private static JSONObject header(byte[] pkt) throws Exception {
        assertEquals("首字节必须是 0", 0, pkt[0] & 0xff);
        int len = ((pkt[1] & 0xff) << 24) | ((pkt[2] & 0xff) << 16)
                | ((pkt[3] & 0xff) << 8) | (pkt[4] & 0xff);
        assertTrue("头长度必须落在包内", len > 0 && 5 + len <= pkt.length);
        String json = new String(pkt, 5, len, StandardCharsets.UTF_8);
        return new JSONObject(json);
    }

    private static byte[] payload(byte[] pkt) {
        int len = ((pkt[1] & 0xff) << 24) | ((pkt[2] & 0xff) << 16)
                | ((pkt[3] & 0xff) << 8) | (pkt[4] & 0xff);
        byte[] out = new byte[pkt.length - 5 - len];
        System.arraycopy(pkt, 5 + len, out, 0, out.length);
        return out;
    }

    @Test public void h264CarriesPtsAndFlags() throws Exception {
        byte[] data = new byte[]{0, 0, 0, 1, 0x67, 0x42};
        byte[] pkt = Frames.h264(1080, 2400, 720, 1280, 3, 7, 123456L, 33_000L,
                true, false, data);
        JSONObject h = header(pkt);
        assertEquals(Frames.KIND_H264, h.getInt("K"));
        assertEquals(1080, h.getJSONArray("M").getInt(0));
        assertEquals(2400, h.getJSONArray("M").getInt(1));
        assertEquals(7, h.getInt("N"));
        assertEquals(123456L, h.getLong("T"));
        assertEquals("必须传编码器真实 PTS，不能假设 30fps", 33_000L, h.getLong("P"));
        assertEquals(1, h.getInt("I"));
        assertEquals(0, h.getInt("C"));
        assertArrayEquals(data, payload(pkt));
    }

    // ---------- D3：编码尺寸与流代次 ----------

    /** 带 w2/h2/G 的帧：编码尺寸与代次必须跟随帧头。 */
    @Test public void h264GenCarriesEncodedSizeAndGeneration() throws Exception {
        byte[] data = new byte[]{0, 0, 0, 1, 0x68};
        byte[] pkt = Frames.h264(1080, 2400, 576, 1280, 7, 42, 123456L, 66_000L,
                false, false, data);
        JSONObject h = header(pkt);
        assertEquals(576, h.getInt("w2"));
        assertEquals(1280, h.getInt("h2"));
        assertEquals(7, h.getInt("G"));
        assertEquals(42, h.getInt("N"));
        assertEquals(66_000L, h.getLong("P"));
        assertArrayEquals(data, payload(pkt));
    }

    /** 旧入口（不带尺寸与代次）必须仍然可解析，向后兼容。 */
    @Test public void h264LegacyEntryRemainsParseable() throws Exception {
        byte[] pkt = Frames.h264(1080, 2400, 7, 123456L, 33_000L, true, false,
                new byte[]{1, 2, 3});
        JSONObject h = header(pkt);
        // 旧入口委托新实现，字段齐全；接收端按缺省值退化处理
        assertEquals(7, h.getInt("N"));
        assertEquals(1, h.getInt("I"));
        assertEquals(0, h.getInt("C"));
        assertEquals(0, h.getInt("w2"));   // 未指定编码尺寸时为 0，接收端用 videoMode
        assertEquals(0, h.getInt("h2"));
        assertEquals(0, h.getInt("G"));   // 未指定代次时为 0，接收端沿用当前代次
    }

    /** 配置包同样携带代次（D2：新 CSD 必须属于新代次）。 */
    @Test public void configPacketCarriesGeneration() throws Exception {
        JSONObject h = header(Frames.h264(1080, 2400, 576, 1280, 9, 0, 1L, 0L,
                false, true, new byte[]{0x67}));
        assertEquals(1, h.getInt("C"));
        assertEquals(9, h.getInt("G"));
        assertEquals(576, h.getInt("w2"));
        assertEquals(1280, h.getInt("h2"));
    }

    @Test public void configPacketIsMarkedSeparately() throws Exception {
        byte[] sps = new byte[]{0, 0, 0, 1, 0x67};
        JSONObject h = header(Frames.h264(720, 1280, 720, 1280, 1, 0, 1L, 0L, false, true, sps));
        assertEquals("SPS/PPS 必须单独标记，不能混成普通关键帧", 1, h.getInt("C"));
        assertEquals(0, h.getInt("I"));
    }

    @Test public void jpegFrameKeepsSeqAndTimestamp() throws Exception {
        byte[] jpg = new byte[]{(byte) 0xff, (byte) 0xd8, 1, 2, 3};
        JSONObject h = header(Frames.video(1080, 2400, 9, 777L, jpg));
        assertEquals(Frames.KIND_FRAME, h.getInt("K"));
        assertEquals(9, h.getInt("N"));
        assertEquals(777L, h.getLong("T"));
        assertArrayEquals(jpg, payload(Frames.video(1080, 2400, 9, 777L, jpg)));
    }

    @Test public void audioCarriesRateAndChannels() throws Exception {
        byte[] pcm = new byte[320];
        JSONObject h = header(Frames.audio(Frames.KIND_SYSTEM_AUDIO, 16000, 1, pcm));
        assertEquals(Frames.KIND_SYSTEM_AUDIO, h.getInt("K"));
        assertEquals(16000, h.getInt("S"));
        assertEquals(1, h.getInt("C"));
        assertEquals(320, payload(Frames.audio(Frames.KIND_SYSTEM_AUDIO, 16000, 1, pcm)).length);
    }

    @Test public void nullPayloadStillProducesValidPacket() throws Exception {
        byte[] pkt = Frames.frame("{\"K\":1}", null);
        assertEquals("负载为空时头仍然要能解析", 1, header(pkt).getInt("K"));
        assertEquals(0, payload(pkt).length);
    }

    @Test public void kindPredicates() throws Exception {
        assertTrue(Frames.isVideo(Frames.KIND_FRAME));
        assertTrue(Frames.isVideo(Frames.KIND_H264));
        assertFalse(Frames.isVideo(Frames.KIND_HOST_MIC));
        assertTrue(Frames.isAudio(Frames.KIND_GUEST_MIC));
        assertFalse(Frames.isAudio(Frames.KIND_H264));
    }

    private static void assertArrayEquals(byte[] a, byte[] b) {
        assertEquals(a.length, b.length);
        for (int i = 0; i < a.length; i++) assertEquals(a[i], b[i]);
    }
}
