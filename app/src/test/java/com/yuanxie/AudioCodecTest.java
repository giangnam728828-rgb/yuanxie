package com.yuanxie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * H3：A-law 编解码与低带宽档位策略。
 *
 * 关键约束：
 *  - 编解码必须能还原出可听的声音（误差在 A-law 固有量化范围内）
 *  - 静音必须还是静音（不能有底噪台阶）
 *  - 对端不支持时绝不能降到 A-law（否则对方会听到噪音）
 */
public class AudioCodecTest {

    /**
     * A-law 在零点有一个固有台阶：0 编码后解码回来是 +8 LSB（标准 G.711 行为）。
     * 8/32768 ≈ -72dBFS，远低于任何可听阈值，也低于手机扬声器的本底噪声，
     * 所以这里断言「接近 0」而不是「等于 0」。
     */
    @Test public void silenceRoundTripsToNearZero() {
        for (int i = 0; i < 8; i++) {
            byte a = AudioCodec.encodeSample((short) 0);
            short back = AudioCodec.decodeSample(a);
            assertTrue("静音还原值必须在 A-law 固有台阶内，实际 " + back,
                    Math.abs(back) <= 8);
        }
    }

    @Test public void fullScaleRoundTripsNearEdge() {
        for (short s : new short[]{1000, -1000, 8000, -8000, 20000, -20000, 32767, -32768}) {
            short back = AudioCodec.decodeSample(AudioCodec.encodeSample(s));
            long err = Math.abs((long) back - s);
            // A-law 是 8bit 对数压缩，小信号相对误差大，大信号绝对误差大，
            // 用「相对 20% 或绝对 512」作为可听范围上限
            long tol = Math.max(512L, Math.abs((long) s) / 5L);
            assertTrue("样本 " + s + " 还原为 " + back + "（误差 " + err + "）", err <= tol);
        }
    }

    @Test public void signIsPreserved() {
        assertTrue(AudioCodec.decodeSample(AudioCodec.encodeSample((short) 5000)) > 0);
        assertTrue(AudioCodec.decodeSample(AudioCodec.encodeSample((short) -5000)) < 0);
    }

    @Test public void downsampledLengthIsHalfOf16k() {
        byte[] pcm16k = new byte[3200];   // 1600 样本 @16k = 100ms
        byte[] alaw = AudioCodec.pcm16ToAlaw8k(pcm16k);
        // 8k → 每 100ms 800 样本 = 800 字节，是原 3200 字节的 1/4
        assertEquals(800, alaw.length);
    }

    @Test public void upsampleReturns16kLength() {
        byte[] alaw = new byte[800];
        byte[] pcm = AudioCodec.alaw8kToPcm16k(alaw);
        assertEquals("上采样后必须回到 16k 的字节数", 3200, pcm.length);
    }

    @Test public void roundTripKeepsSignalShape() {
        // 生成一个 220Hz 的正弦波，压缩再解压，检查仍有相同零交叉数
        int n = 1600;
        byte[] pcm = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            short v = (short) (Math.sin(2 * Math.PI * 220 * i / 16000.0) * 12000);
            pcm[i * 2] = (byte) (v & 0xFF);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        byte[] alaw = AudioCodec.pcm16ToAlaw8k(pcm);
        byte[] back = AudioCodec.alaw8kToPcm16k(alaw);
        int crossingsIn = countCrossings(pcm);
        int crossingsOut = countCrossings(back);
        assertTrue("零交叉数应接近（压缩不该改变音高）：in=" + crossingsIn
                        + " out=" + crossingsOut,
                Math.abs(crossingsIn - crossingsOut) <= Math.max(4, crossingsIn / 4));
    }

    private static int countCrossings(byte[] pcm) {
        int c = 0;
        short prev = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            short v = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            if ((prev < 0 && v >= 0) || (prev >= 0 && v < 0)) c++;
            prev = v;
        }
        return c;
    }

    // ---------- 档位策略 ----------

    @Test public void oldPeerNeverGetsAlaw() {
        AudioTierPolicy p = new AudioTierPolicy();
        p.setAlawSupported(false);
        for (int i = 0; i < 20; i++) {
            assertFalse("对端不支持时不能降档", p.evaluate(true));
        }
        assertEquals(AudioTierPolicy.Tier.PCM16, p.tier());
        assertEquals(AudioCodec.FORMAT_PCM16, p.formatName());
    }

    @Test public void singleCongestionDoesNotDowngrade() {
        AudioTierPolicy p = new AudioTierPolicy();
        p.setAlawSupported(true);
        assertFalse("一拍拥塞不应立刻降档", p.evaluate(true));
        assertEquals(AudioTierPolicy.Tier.PCM16, p.tier());
    }

    @Test public void sustainedCongestionDowngradesThenRecoversSlowly() {
        AudioTierPolicy p = new AudioTierPolicy();
        p.setAlawSupported(true);
        assertFalse(p.evaluate(true));
        assertTrue("连续第二拍拥塞应降档", p.evaluate(true));
        assertEquals(AudioTierPolicy.Tier.ALAW8, p.tier());
        assertEquals(8000, p.frameRate());
        // 恢复要慢：8 拍健康才升回原音质
        for (int i = 0; i < 7; i++) {
            assertFalse("恢复不能太快（第 " + (i + 1) + " 拍）", p.evaluate(false));
        }
        assertTrue("第 8 拍健康才升回 PCM16", p.evaluate(false));
        assertEquals(AudioTierPolicy.Tier.PCM16, p.tier());
    }

    @Test public void nominalRateMatchesTier() {
        AudioTierPolicy p = new AudioTierPolicy();
        p.setAlawSupported(true);
        p.evaluate(true);
        p.evaluate(true);
        assertEquals(AudioTierPolicy.Tier.ALAW8, p.tier());
        assertTrue("A-law 名义码率应远低于 PCM16",
                p.nominalBytesPerSec() * 3 < 32 * 1024);
    }

    // ---------- 分片大小自适应 ----------

    @Test public void chunkStartsAt2kAndGrowsByRate() {
        // v9 C：初始 2KB；放大按实测速率定，不再是「健康 5 拍就翻倍到 32KB」。
        ChunkSizePolicy.growCooldownMs = 0;
        ChunkSizePolicy p = new ChunkSizePolicy();
        p.setPeerMax(32 * 1024);
        assertEquals(ChunkSizePolicy.START_CHUNK, p.chunkSize());
        assertEquals(2 * 1024, p.chunkSize());
        assertFalse("速率未知时不放大", p.evaluate(false));
        p.setMeasuredBytesPerSec(2 * 1024 * 1024);
        assertTrue("快速链路放大一档", p.evaluate(2 * 1024 * 1024, false));
        assertEquals(4 * 1024, p.chunkSize());
        assertTrue(p.evaluate(2 * 1024 * 1024, false));
        assertEquals(8 * 1024, p.chunkSize());
        ChunkSizePolicy.growCooldownMs = 2000;
    }

    @Test public void chunkShrinksImmediatelyOnTrouble() {
        ChunkSizePolicy.growCooldownMs = 0;
        ChunkSizePolicy p = new ChunkSizePolicy();
        p.setPeerMax(32 * 1024);
        p.setMeasuredBytesPerSec(2 * 1024 * 1024);
        p.evaluate(2 * 1024 * 1024, false);
        p.evaluate(2 * 1024 * 1024, false);
        assertEquals(8 * 1024, p.chunkSize());
        assertTrue("出现网络问题立刻回落", p.evaluate(true));
        assertEquals(4 * 1024, p.chunkSize());
        p.evaluate(true);
        assertEquals(2 * 1024, p.chunkSize());
        p.evaluate(true);
        assertEquals("不能低于下限", ChunkSizePolicy.MIN_CHUNK, p.chunkSize());
        ChunkSizePolicy.growCooldownMs = 2000;
    }

    @Test public void chunkNeverExceedsPeerMaximum() {
        ChunkSizePolicy p = new ChunkSizePolicy();
        p.setPeerMax(8 * 1024);
        for (int i = 0; i < 40; i++) {
            p.evaluate(false);
            assertTrue("不得越过对端上限", p.chunkSize() <= 8 * 1024);
        }
        // 对端上限调小后必须立刻收窄
        ChunkSizePolicy q = new ChunkSizePolicy();
        q.setPeerMax(32 * 1024);
        for (int i = 0; i < 10; i++) q.evaluate(false);
        q.setPeerMax(4 * 1024);
        assertTrue(q.chunkSize() <= 4 * 1024);
    }

    /** 端到端：发送端按 A-law 打包 → 接收端解析 F 字段 → 解码回 PCM16。 */
    @Test public void alawPacketCarriesFormatAndDecodesBack() throws Exception {
        // 100ms 的 16k PCM16（1600 样本）
        byte[] pcm = new byte[3200];
        for (int i = 0; i < 1600; i++) {
            short v = (short) (Math.sin(2 * Math.PI * 440 * i / 16000.0) * 9000);
            pcm[i * 2] = (byte) (v & 0xFF);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        byte[] alaw = AudioCodec.pcm16ToAlaw8k(pcm);
        byte[] pkt = Frames.audio(Frames.KIND_SYSTEM_AUDIO, AudioCodec.ALAW_RATE, 1,
                AudioCodec.FORMAT_ALAW8, alaw);

        // 模拟接收端解析
        int jsonLen = ((pkt[1] & 0xFF) << 24) | ((pkt[2] & 0xFF) << 16)
                | ((pkt[3] & 0xFF) << 8) | (pkt[4] & 0xFF);
        org.json.JSONObject meta = new org.json.JSONObject(
                new String(pkt, 5, jsonLen, java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(AudioCodec.FORMAT_ALAW8, meta.getString("F"));
        assertEquals(AudioCodec.ALAW_RATE, meta.getInt("S"));
        assertEquals(Frames.KIND_SYSTEM_AUDIO, meta.getInt("K"));

        byte[] payload = new byte[pkt.length - 5 - jsonLen];
        System.arraycopy(pkt, 5 + jsonLen, payload, 0, payload.length);
        byte[] decoded = AudioCodec.alaw8kToPcm16k(payload);
        assertEquals("解码后必须回到 16k 的字节数", 3200, decoded.length);
        // 声音必须有内容（不是一片静音）
        int peak = 0;
        for (int i = 0; i + 1 < decoded.length; i += 2) {
            short v = (short) ((decoded[i] & 0xFF) | (decoded[i + 1] << 8));
            peak = Math.max(peak, Math.abs(v));
        }
        assertTrue("解码后必须有实际波形，峰值 " + peak, peak > 3000);
    }

    @Test public void chunkNeverReachesLegacyBlockingSize() {
        ChunkSizePolicy p = new ChunkSizePolicy();
        p.setPeerMax(1024 * 1024);   // 即使对端说能收很大
        for (int i = 0; i < 100; i++) p.evaluate(false);
        assertTrue("分片绝不能回到 512KB 级别（会重新阻塞触控）",
                p.chunkSize() <= ChunkSizePolicy.MAX_CHUNK);
    }
}