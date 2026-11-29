package com.yuanxie;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** G2：视频分片协议与重组器的资源边界。 */
public class VideoChunkTest {

    private static byte[] bytes(int n, int fill) {
        byte[] b = new byte[n];
        java.util.Arrays.fill(b, (byte) fill);
        return b;
    }

    private static JSONObject header(byte[] pkt) throws Exception {
        int len = ((pkt[1] & 0xff) << 24) | ((pkt[2] & 0xff) << 16)
                | ((pkt[3] & 0xff) << 8) | (pkt[4] & 0xff);
        return new JSONObject(new String(pkt, 5, len, StandardCharsets.UTF_8));
    }

    private static VideoChunkAssembler.Chunk toChunk(byte[] pkt) throws Exception {
        JSONObject h = header(pkt);
        int len = ((pkt[1] & 0xff) << 24) | ((pkt[2] & 0xff) << 16)
                | ((pkt[3] & 0xff) << 8) | (pkt[4] & 0xff);
        byte[] payload = new byte[pkt.length - 5 - len];
        System.arraycopy(pkt, 5 + len, payload, 0, payload.length);
        return new VideoChunkAssembler.Chunk(
                h.optInt("ci"), h.optInt("cc"), h.optInt("TS"), h.optInt("off"),
                h.optLong("G"), h.optInt("F"), h.optInt("I") == 1, h.optInt("C") == 1,
                h.optInt("K0"), payload);
    }

    @Test public void chunkHeaderCarriesAllFields() throws Exception {
        byte[] pkt = Frames.chunk(Frames.KIND_H264, 7, 42, 1, 3, 8 * 1024, 8 * 1024 / 3,
                true, false, new byte[]{1, 2, 3});
        JSONObject h = header(pkt);
        assertEquals(Frames.KIND_CHUNK, h.getInt("K"));
        assertEquals(Frames.KIND_H264, h.getInt("K0"));
        assertEquals(7, h.getInt("G"));
        assertEquals(42, h.getInt("F"));
        assertEquals(1, h.getInt("ci"));
        assertEquals(3, h.getInt("cc"));
        assertEquals(8 * 1024, h.getInt("TS"));
        assertEquals(1, h.getInt("I"));
        assertEquals(0, h.getInt("C"));
    }

    @Test public void chunkifySplitsAndReassemblesExactly() throws Exception {
        byte[] original = new byte[20_000];
        for (int i = 0; i < original.length; i++) original[i] = (byte) (i * 31);
        List<byte[]> parts = Frames.chunkify(original, 8192, 3, 99,
                Frames.KIND_H264, true, false);
        assertEquals(3, parts.size());
        VideoChunkAssembler asm = new VideoChunkAssembler();
        VideoChunkAssembler.Frame done = null;
        for (byte[] p : parts) {
            VideoChunkAssembler.Frame f = asm.offer(toChunk(p));
            if (f != null) done = f;
        }
        assertNotNull("三片到齐应重组出整帧", done);
        assertArrayEquals("重组字节必须与原始完全一致", original, done.packet);
        assertEquals(3, done.streamGeneration);
        assertEquals(99, done.frameId);
        assertTrue(done.keyFrame);
        assertEquals(Frames.KIND_H264, done.originalKind);
    }

    /** G2：丢一片就放弃整帧，绝不把半帧交给解码器。 */
    @Test public void missingChunkAbortsWholeFrame() throws Exception {
        byte[] original = bytes(20_000, 9);
        List<byte[]> parts = Frames.chunkify(original, 8192, 1, 5,
                Frames.KIND_H264, true, false);
        VideoChunkAssembler asm = new VideoChunkAssembler();
        assertNull(asm.offer(toChunk(parts.get(0))));
        assertNull(asm.offer(toChunk(parts.get(2))));   // 跳过第 1 片
        assertNull("缺片时整帧不能完成", asm.offer(toChunk(parts.get(2))));
        assertEquals(1, asm.pendingFrames());
    }

    /** G2：超时后放弃在重组帧，不让它无限占内存。 */
    @Test public void stalePartialFrameIsDropped() throws Exception {
        byte[] original = bytes(20_000, 1);
        List<byte[]> parts = Frames.chunkify(original, 8192, 1, 7,
                Frames.KIND_H264, true, false);
        VideoChunkAssembler asm = new VideoChunkAssembler(1024 * 1024, 3, 150);
        asm.offer(toChunk(parts.get(0)));
        assertEquals(1, asm.pendingFrames());
        Thread.sleep(250);
        asm.offer(toChunk(parts.get(1)));   // 触发过期清理
        assertTrue(asm.droppedTimeoutFrames() > 0);
    }

    /** G2：字节上限与帧数上限都必须生效。 */
    @Test public void limitsAreEnforced() throws Exception {
        VideoChunkAssembler asm = new VideoChunkAssembler(64 * 1024, 2, 5000);
        // 每帧 40KB、2 片：第三帧时必然触发淘汰
        for (int fid = 0; fid < 5; fid++) {
            byte[] pkt = bytes(40 * 1024, fid + 1);
            List<byte[]> parts = Frames.chunkify(pkt, 20 * 1024, 1, fid,
                    Frames.KIND_H264, true, false);
            asm.offer(toChunk(parts.get(0)));
            assertTrue("在重组帧数必须受限", asm.pendingFrames() <= 2);
            assertTrue("在重组字节必须受限", asm.pendingBytes() <= 64 * 1024);
        }
        assertTrue("超限必须记账", asm.droppedOverflowFrames() > 0
                || asm.droppedIncompleteFrames() > 0);
    }

    /** G2：旧代次的迟到分片必须被拒绝。 */
    @Test public void staleGenerationChunksAreRejected() throws Exception {
        VideoChunkAssembler asm = new VideoChunkAssembler();
        byte[] pkt = bytes(16 * 1024, 1);
        List<byte[]> newer = Frames.chunkify(pkt, 8192, 5, 1, Frames.KIND_H264, true, false);
        asm.offer(toChunk(newer.get(0)));   // 建立代次 5
        List<byte[]> older = Frames.chunkify(pkt, 8192, 3, 2, Frames.KIND_H264, true, false);
        assertNull("旧代次分片必须被丢弃", asm.offer(toChunk(older.get(0))));
        assertEquals(1, asm.droppedStaleGenerationFrames());
    }

    /** 单片帧不需要重组，直接返回。 */
    @Test public void singleChunkFramePassesThrough() throws Exception {
        VideoChunkAssembler asm = new VideoChunkAssembler();
        byte[] original = bytes(4096, 3);
        List<byte[]> parts = Frames.chunkify(original, 8192, 1, 1,
                Frames.KIND_FRAME, false, false);
        assertEquals(1, parts.size());
        VideoChunkAssembler.Frame f = asm.offer(toChunk(parts.get(0)));
        assertNotNull(f);
        assertArrayEquals(original, f.packet);
        assertFalse(f.config);
    }

    /** 重复分片被忽略，但不会破坏整帧。 */
    @Test public void duplicateChunkIsIgnored() throws Exception {
        byte[] original = bytes(20_000, 5);
        List<byte[]> parts = Frames.chunkify(original, 8192, 1, 3,
                Frames.KIND_H264, true, false);
        VideoChunkAssembler asm = new VideoChunkAssembler();
        assertNull(asm.offer(toChunk(parts.get(0))));
        assertNull("重复片应被忽略", asm.offer(toChunk(parts.get(0))));
        assertNull(asm.offer(toChunk(parts.get(1))));
        VideoChunkAssembler.Frame f = asm.offer(toChunk(parts.get(2)));
        assertNotNull(f);
        assertArrayEquals(original, f.packet);
    }
}