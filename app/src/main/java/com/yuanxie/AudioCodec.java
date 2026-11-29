package com.yuanxie;

/**
 * 低带宽音频编码（H3）。
 *
 * 问题：系统声音原来是 16kHz 单声道 16bit PCM，约 32KB/s。上行带宽紧张时，
 * 它会直接挤占视频预算，画面先掉清晰度 —— 而声音本身其实还能压很多。
 *
 * 方案：G.711 A-law（8kHz 单声道 8bit），约 8KB/s，是 PCM16@16k 的四分之一。
 * 选择它的理由：
 *  - 纯算法，零依赖、零第三方库，不会有体积/许可问题
 *  - 电话网用了几十年的语音编码，人声和提示音都听得清
 *  - 编解码都是几行查表，CPU 开销可以忽略，不会和视频抢算力
 *
 * 重要的兼容性约束：
 *  只有对端在 audioCap 里声明支持 alaw8 才会启用；老客户端继续收 pcm16，
 *  否则会把 A-law 当 PCM 播成噪音。
 */
public final class AudioCodec {

    /** 档位标识：直接写进音频包的 F 字段。 */
    public static final String FORMAT_PCM16 = "pcm16";
    public static final String FORMAT_ALAW8 = "alaw8";

    /** A-law 的目标采样率（解码后仍需上采样回播放器要求的 16k）。 */
    public static final int ALAW_RATE = 8000;
    /** 原始 PCM16 档位的采样率。与 AudioShare.RATE 保持一致，
     *  但这里写成常量，让档位策略保持纯 Java（不依赖 Android 类），可以在 JVM 上单测。 */
    public static final int PCM16_RATE = 16000;
    /** A-law 每样本字节数。 */
    public static final int ALAW_BYTES_PER_SAMPLE = 1;

    private static final int[] SEG_END = {
            0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF, 0x1FFF, 0x3FFF, 0xFFFF
    };

    private AudioCodec() {}

    /** 单个 PCM16 样本编码成 A-law 字节。 */
    public static byte encodeSample(short pcm) {
        int v = pcm;
        int mask;
        if (v >= 0) {
            mask = 0xD5;                 // 正值
        } else {
            mask = 0x55;                 // 负值：取反再减一，避免 -32768 溢出
            v = -v - 1;
        }
        int seg = search(v);
        if (seg >= 8) return (byte) (0x7F ^ mask);
        int aval = seg << 4;
        if (seg < 2) aval |= (v >> 4) & 0x0F;
        else aval |= (v >> (seg + 3)) & 0x0F;
        return (byte) (aval ^ mask);
    }

    private static int search(int v) {
        for (int i = 0; i < SEG_END.length; i++) {
            if (v <= SEG_END[i]) return i;
        }
        return SEG_END.length;
    }

    /** A-law 字节解码成 PCM16 样本。 */
    public static short decodeSample(byte a) {
        int aval = (a ^ 0x55) & 0xFF;
        int t = (aval & 0x0F) << 4;
        int seg = (aval & 0x70) >> 4;
        switch (seg) {
            case 0:
                t += 8;
                break;
            case 1:
                t += 0x108;
                break;
            default:
                t += 0x108;
                t <<= (seg - 1);
                break;
        }
        return (short) ((aval & 0x80) != 0 ? t : -t);
    }

    /**
     * 16kHz PCM16 → 8kHz A-law。
     *
     * 抽取前先做两点平均（简易抗混叠）：直接每两点取一个会在人声高频上产生
     * 明显的金属感，平均一下听感自然得多，代价只有一次加法。
     */
    public static byte[] pcm16ToAlaw8k(byte[] pcm16) {
        if (pcm16 == null || pcm16.length < 4) return new byte[0];
        int samples = pcm16.length / 2;
        int outSamples = samples / 2;
        byte[] out = new byte[outSamples];
        for (int i = 0; i < outSamples; i++) {
            int i0 = i * 2 * 2;                 // 第 i 个输出对应输入样本 2i、2i+1
            short a = readShort(pcm16, i0);
            short b = readShort(pcm16, i0 + 2);
            int avg = (a + b) / 2;
            out[i] = encodeSample((short) avg);
        }
        return out;
    }

    /**
     * 8kHz A-law → 16kHz PCM16（播放器固定按 16k 建 AudioTrack）。
     * 用线性插值上采样，比直接复制样本少一点阶梯噪声。
     */
    public static byte[] alaw8kToPcm16k(byte[] alaw) {
        if (alaw == null || alaw.length == 0) return new byte[0];
        int n = alaw.length;
        byte[] out = new byte[n * 4];          // 每个 8k 样本 → 两个 16k 样本
        short prev = decodeSample(alaw[0]);
        for (int i = 0; i < n; i++) {
            short cur = decodeSample(alaw[i]);
            short next = i + 1 < n ? decodeSample(alaw[i + 1]) : cur;
            // 两个插值点：中点为 (cur+next)/2，以及 cur 本身
            short mid = (short) ((cur + next) / 2);
            writeShort(out, i * 4, cur);
            writeShort(out, i * 4 + 2, mid);
            prev = cur;
        }
        return out;
    }

    private static short readShort(byte[] b, int off) {
        if (off + 1 >= b.length) return 0;
        return (short) ((b[off] & 0xFF) | (b[off + 1] << 8));
    }

    private static void writeShort(byte[] b, int off, short v) {
        if (off + 1 >= b.length) return;
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }
}