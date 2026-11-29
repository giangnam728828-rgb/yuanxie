package com.yuanxie;

/**
 * H.264 画质档位（C1）。
 *
 * 旧版第一项叫「720 长边」却标成 720p，实际只有 320×720，长边像素和标准
 * 视频分辨率混在一起。现在每一项都明确叫 targetLongEdge（长边目标像素），
 * 档位名、初始 FPS、目标码分列清楚，编码尺寸由屏幕真实宽高比等比计算。
 *
 * 档位（长边 → 目标）：
 *   高清   1920（1080×2400 屏约 864×1920）
 *   高质量 1600（约 720×1600）
 *   均衡   1280（约 576×1280）← 默认起步
 *   省流    960（约 432×960）
 *   保底    720（约 320×720）
 *
 * 以上计算保持原始屏幕宽高比，宽度对齐 16、高度对齐 2，硬件编码器友好；
 * 超出编码器支持范围时由 VideoEncoder.candidateCodecs 过滤（能力不足会跳过），
 * 最终实际尺寸以编码器接受为准。
 */
public final class H264Tiers {

    public static final class Tier {
        public final String name;
        /** 长边目标像素（不是标准视频分辨率名）。 */
        public final int targetLongEdge;
        public final int fps;
        /** 目标码率 kbps。 */
        public final int bitrateKbps;

        Tier(String name, int targetLongEdge, int fps, int bitrateKbps) {
            this.name = name;
            this.targetLongEdge = targetLongEdge;
            this.fps = fps;
            this.bitrateKbps = bitrateKbps;
        }

        @Override public String toString() {
            return name + " 长度" + targetLongEdge + " " + fps + "fps " + bitrateKbps + "kbps";
        }
    }

    public static final Tier[] TIERS = {
            new Tier("高清",   1920, 20, 3500),
            new Tier("高质量", 1600, 15, 2600),
            new Tier("均衡",   1280, 15, 1800),   // 默认起步
            new Tier("省流",    960, 12, 1200),
            new Tier("保底",    720,  8,  800),
    };

    /** 默认档位索引：均衡（1280 长边）。 */
    public static final int DEFAULT_INDEX = 2;

    private H264Tiers() {}

    /** 越界钳制。 */
    public static Tier tier(int index) {
        int i = Math.max(0, Math.min(TIERS.length - 1, index));
        return TIERS[i];
    }

    /**
     * 按屏幕真实尺寸和长边目标算出编码尺寸。
     * 保持原始宽高比；宽对齐 16，高对齐 2（编码器要求偶数）。
     */
    public static int[] encodeSize(int targetLongEdge, int realW, int realH) {
        if (realW <= 0 || realH <= 0) return new int[]{0, 0};
        int longSide = Math.max(realW, realH);
        if (longSide <= 0) return new int[]{0, 0};
        double scale = (double) Math.max(16, targetLongEdge) / longSide;
        int w = Math.max(16, (int) (realW * scale) & ~15);
        int h = Math.max(2, (int) (realH * scale) & ~1);
        return new int[]{w, h};
    }

    /**
     * JPEG 档位：独立画质策略（C3）。
     * 默认长边 1280、质量 75；动态画面最多一次降 8 个质量点；
     * 网络拥塞优先限制发送频率（提高间隔），不先把长边砍到 432/540。
     */
    public static final int JPEG_LONG_EDGE = 1280;
    public static final int JPEG_QUALITY = 75;
    /** 动态降质的单次上限：不允许一次掉 20 个质量点。 */
    public static final int JPEG_MOTION_DROP_MAX = 8;
    /** 质量下限：文字可辨认。 */
    public static final int JPEG_QUALITY_FLOOR = 45;
    /** 长边下限：再低就不该称清晰画面（需要显式告知用户）。 */
    public static final int JPEG_LONG_EDGE_FLOOR = 720;
}