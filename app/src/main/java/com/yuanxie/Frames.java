package com.yuanxie;

/**
 * 二进制包格式的统一打包口。
 *
 * 一个包的结构是：[0x00][4 字节 JSON 长度][JSON 头][负载]
 * JSON 头里的 K 字段说明这段负载是什么：
 *
 *   K=0  画面（JPEG），M=[真实宽,真实高]
 *   K=1  被帮助方手机里正在播放的声音（系统声音，如视频/音乐）
 *   K=2  被帮助方的麦克风（让对方听到你说话、听到周围的声音）
 *   K=3  协助方的麦克风（让你听到对方说话）
 *
 * 以前打包逻辑散在 ShareService 里，现在收拢到这里：
 * 两边（被帮助方 / 协助方）都用同一个口打包，字段就不会写歪。
 */
public final class Frames {

    public static final int KIND_FRAME = 0;
    public static final int KIND_SYSTEM_AUDIO = 1;
    public static final int KIND_HOST_MIC = 2;
    public static final int KIND_GUEST_MIC = 3;

    private Frames() {}

    /** 一帧画面（兼容旧版，不带序号）。 */
    public static byte[] video(int realW, int realH, byte[] jpg) {
        return frame("{\"M\":[" + realW + "," + realH + "],\"A\":0,\"K\":" + KIND_FRAME + "}", jpg);
    }

    /**
     * E：带帧序号的画面。旧版本收到多出的 N 字段不受影响；
     * 新版本接收端显示后回传 N，发送端据此算「发出→显示确认」RTT。
     */
    public static byte[] video(int realW, int realH, int seq, long tsMs, byte[] jpg) {
        return frame("{\"M\":[" + realW + "," + realH + "],\"A\":0,\"K\":" + KIND_FRAME
                + ",\"N\":" + seq + ",\"T\":" + tsMs + "}", jpg);
    }

    /**
     * 一段声音。
     *
     * @param kind     声音种类（1 系统声音 / 2 被帮助方麦克风 / 3 协助方麦克风）
     * @param rate     采样率
     * @param channels 声道数
     * @param pcm      纯 PCM 数据（16bit 小端）
     */
    public static byte[] audio(int kind, int rate, int channels, byte[] pcm) {
        return frame("{\"K\":" + kind + ",\"S\":" + rate + ",\"C\":" + channels + "}", pcm);
    }

    /** 底层打包。任何异常都退回裸负载，绝不把整条链路搞崩。 */
    public static byte[] frame(String json, byte[] payload) {
        if (payload == null) payload = new byte[0];
        try {
            byte[] jb = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] out = new byte[5 + jb.length + payload.length];
            out[0] = 0;
            out[1] = (byte) (jb.length >>> 24);
            out[2] = (byte) (jb.length >>> 16);
            out[3] = (byte) (jb.length >>> 8);
            out[4] = (byte) jb.length;
            System.arraycopy(jb, 0, out, 5, jb.length);
            System.arraycopy(payload, 0, out, 5 + jb.length, payload.length);
            return out;
        } catch (Throwable t) {
            return payload;
        }
    }
}
