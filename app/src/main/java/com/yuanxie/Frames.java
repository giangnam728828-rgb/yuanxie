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
 *   K=4  画面（H.264 码流），比 K=0 多 N/T/I/C 四个字段
 *
 * K=0 和 K=4 都表示「画面」，区别只在编码格式：
 *   - K=0 是能独立解码的 JPEG，旧版本也能看，作为兼容和故障回退通道一直保留
 *   - K=4 是 H.264 码流，必须按顺序喂给解码器，且依赖关键帧才能恢复
 *
 * 以前打包逻辑散在 ShareService 里，现在收拢到这里：
 * 两边（被帮助方 / 协助方）都用同一个口打包，字段就不会写歪。
 */
public final class Frames {

    /** JPEG 画面 */
    public static final int KIND_FRAME = 0;
    /** 系统声音 */
    public static final int KIND_SYSTEM_AUDIO = 1;
    /** 被帮助方麦克风 */
    public static final int KIND_HOST_MIC = 2;
    /** 协助方麦克风 */
    public static final int KIND_GUEST_MIC = 3;
    /** H.264 画面 */
    public static final int KIND_H264 = 4;
    /** 视频分片（G2）：一个完整视频包被切成多片，接收端重组后再交给解码器 */
    public static final int KIND_CHUNK = 5;

    private Frames() {}

    /**
     * 一个视频分片。
     *
     * @param originalKind   被切分的原始 kind（0 JPEG / 4 H.264）
     * @param streamGeneration 编码流代次（旧代次的分片接收端直接丢弃）
     * @param frameId        帧标识（同一代次内唯一）
     * @param chunkIndex     本片序号（0 起）
     * @param chunkCount     总片数
     * @param totalFrameSize 整帧字节数
     * @param payloadOffset  本片在整帧中的偏移
     * @param keyFrame       原帧是否关键帧
     * @param config         原帧是否配置包
     */
    public static byte[] chunk(int originalKind, long streamGeneration, int frameId,
                               int chunkIndex, int chunkCount, int totalFrameSize,
                               int payloadOffset, boolean keyFrame, boolean config,
                               byte[] payload) {
        return frame("{\"K\":" + KIND_CHUNK
                + ",\"K0\":" + originalKind
                + ",\"G\":" + streamGeneration
                + ",\"F\":" + frameId
                + ",\"ci\":" + chunkIndex
                + ",\"cc\":" + chunkCount
                + ",\"TS\":" + totalFrameSize
                + ",\"off\":" + payloadOffset
                + ",\"I\":" + (keyFrame ? 1 : 0)
                + ",\"C\":" + (config ? 1 : 0) + "}", payload);
    }

    /** 把一条已打包的视频包按 chunkSize 切成分片包列表。 */
    public static java.util.List<byte[]> chunkify(byte[] packet, int chunkSize,
                                                  long streamGeneration, int frameId,
                                                  int originalKind,
                                                  boolean keyFrame, boolean config) {
        java.util.ArrayList<byte[]> out = new java.util.ArrayList<>();
        if (packet == null || packet.length == 0 || chunkSize <= 0) return out;
        int count = (packet.length + chunkSize - 1) / chunkSize;
        for (int i = 0; i < count; i++) {
            int off = i * chunkSize;
            int len = Math.min(chunkSize, packet.length - off);
            byte[] part = new byte[len];
            System.arraycopy(packet, off, part, 0, len);
            out.add(chunk(originalKind, streamGeneration, frameId, i, count,
                    packet.length, off, keyFrame, config, part));
        }
        return out;
    }

    /** 一帧 JPEG 画面（不带序号，兼容旧版本）。 */
    public static byte[] video(int realW, int realH, byte[] jpg) {
        return video(realW, realH, 0, 0, jpg);
    }

    /**
     * 一帧 JPEG 画面，带帧序号和发送时刻。
     *
     * N/T 是这一版新加的：接收端显示后会把 N 回传，发送端据此算「发出到显示」
     * 的真实耗时，用来判断是不是在持续积压。旧版本收到多出来的字段不受影响，
     * 只是不会回传，所以加字段是向后兼容的。
     */
    public static byte[] video(int realW, int realH, int seq, long tsMs, byte[] jpg) {
        return frame("{\"M\":[" + realW + "," + realH + "],\"A\":0,\"K\":" + KIND_FRAME
                + ",\"N\":" + seq + ",\"T\":" + tsMs + "}", jpg);
    }

    /**
     * 一帧 H.264 数据。
     *
     * @param realW   对方屏幕真实宽度（触摸坐标换算用，不是编码尺寸）
     * @param realH   对方屏幕真实高度
     * @param seq     帧序号，从 1 开始连续递增；解码端靠它发现丢包
     * @param tsMs    编码完成的时刻（发送端本地时钟，毫秒）
     * @param ptsUs   编码器实际输出的 presentationTimeUs；不能假定所有档位都是 30fps
     * @param keyFrame 是否关键帧（IDR）。恢复时必须从关键帧开始
     * @param config  是否是编码器配置数据（SPS/PPS）。必须是解码器启动前第一包
     * @param data    Annex-B 格式的 H.264 数据
     */
    public static byte[] h264(int realW, int realH, int seq, long tsMs, long ptsUs,
                              boolean keyFrame, boolean config, byte[] data) {
        return h264(realW, realH, 0, 0, 0, seq, tsMs, ptsUs, keyFrame, config, data);
    }

    /**
     * 带编码尺寸与流代次的 H.264 帧（D3）。
     *
     * 新增字段 w2/h2（实际解码缓冲区尺寸）与 streamGeneration（编码流代次）：
     * 分辨率/编码器变化后，接收端必须按代次拒绝旧帧并重建解码器。
     * 旧客户端解析 JSON 时忽略不认识的字段即可，向后兼容。
     */
    public static byte[] h264(int realW, int realH, int encW, int encH, long streamGeneration,
                              int seq, long tsMs, long ptsUs,
                              boolean keyFrame, boolean config, byte[] data) {
        return frame("{\"K\":" + KIND_H264
                + ",\"M\":[" + realW + "," + realH + "]"
                + ",\"w2\":" + encW
                + ",\"h2\":" + encH
                + ",\"G\":" + streamGeneration
                + ",\"N\":" + seq
                + ",\"T\":" + tsMs
                + ",\"P\":" + ptsUs
                + ",\"I\":" + (keyFrame ? 1 : 0)
                + ",\"C\":" + (config ? 1 : 0) + "}", data);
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
        return audio(kind, rate, channels, AudioCodec.FORMAT_PCM16, pcm);
    }

    /**
     * 一段声音，带编码格式（H3）。
     *
     * @param format pcm16（16kHz PCM16，旧格式）或 alaw8（8kHz A-law，省 3/4 带宽）。
     *               旧客户端忽略这个字段、继续按 PCM16 播，所以只有对端声明
     *               支持 alaw8 时发送端才会用它。
     */
    public static byte[] audio(int kind, int rate, int channels, String format, byte[] pcm) {
        return frame("{\"K\":" + kind + ",\"S\":" + rate + ",\"C\":" + channels
                + ",\"F\":\"" + (format == null ? AudioCodec.FORMAT_PCM16 : format) + "\"}", pcm);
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

    /** 这个 K 是不是画面（JPEG / H.264 / 视频分片）。 */
    public static boolean isVideo(int kind) {
        return kind == KIND_FRAME || kind == KIND_H264 || kind == KIND_CHUNK;
    }

    /** 这个 K 是不是分片（G2）。 */
    public static boolean isChunk(int kind) {
        return kind == KIND_CHUNK;
    }

    /** 这个 K 是不是声音。 */
    public static boolean isAudio(int kind) {
        return kind == KIND_SYSTEM_AUDIO || kind == KIND_HOST_MIC || kind == KIND_GUEST_MIC;
    }
}
