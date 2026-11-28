package com.yuanxie;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * 硬件 H.264 编码器。
 *
 * 屏幕内容直接写进编码器的输入 Surface，中间不再经过
 * 「ImageReader → Bitmap → JPEG」这条每帧都要全图拷贝 + 软件压缩的路，
 * 所以 CPU 占用和延迟都低一个档。
 *
 * 设计要点：
 *  - 不写死某个编码器名字：遍历系统里的 video/avc 编码器，优先硬件，
 *    逐个尝试配置，谁先成功用谁；全都不行就返回 null，由上层回退 JPEG
 *  - 输入用 createInputSurface()，VirtualDisplay 直接画在这上面
 *  - 输出走异步回调 + 专用 HandlerThread，不阻塞拍摄线程
 *  - 关键帧、码率都能在运行时调，不用重建 MediaProjection
 *  - 参数按「设备支持才设」的原则处理：不支持就跳过，绝不因此初始化失败
 */
public class VideoEncoder {

    /** 编码输出回调。都在编码线程上调用，实现里不要做重活。 */
    public interface Sink {
        /** 编码器配置数据（SPS/PPS，Annex-B）。解码器启动前必须先收到它。 */
        void onConfig(byte[] csd);

        /** 一帧编码数据（Annex-B）。 */
        void onFrame(byte[] data, boolean keyFrame, long ptsUs);

        /** 编码器出错，上层应当回退或重建。 */
        void onError(String why);
    }

    private static final String MIME = "video/avc";
    /** 单帧上限：中继和直连都不适合发超大包，超过就由上层降码率。 */
    public static final int MAX_UNIT_BYTES = 512 * 1024;

    private final String codecName;
    private final int width;
    private final int height;
    private final int frameRate;
    private final int bitrate;
    private final boolean lowLatency;

    private MediaCodec codec;
    private Surface inputSurface;
    private HandlerThread thread;
    private Handler handler;
    private Sink sink;
    private volatile boolean running;
    /** 编码器实际接受的参数（用于诊断：哪些低延迟开关真的生效了） */
    private volatile String acceptedParams = "";
    private volatile boolean bitrateAdjustSupported = true;

    private VideoEncoder(String codecName, int w, int h, int fps, int bitrate, boolean lowLatency) {
        this.codecName = codecName;
        this.width = w;
        this.height = h;
        this.frameRate = fps;
        this.bitrate = bitrate;
        this.lowLatency = lowLatency;
    }

    public static boolean supported() {
        return Build.VERSION.SDK_INT >= 26;
    }

    /**
     * 创建并启动一个编码器。
     *
     * @return 成功返回实例；这台手机没有可用的硬件 H.264 编码器时返回 null
     */
    public static VideoEncoder create(int w, int h, int fps, int bitrate, Sink sink) {
        if (w <= 0 || h <= 0 || sink == null) return null;
        // 编码尺寸必须是偶数，否则部分硬件编码器会直接拒绝
        int cw = w & ~1, ch = h & ~1;
        if (cw < 16 || ch < 16) return null;

        for (String name : candidateCodecs(cw, ch, Math.max(1, fps),
                Math.max(64 * 1024, bitrate))) {
            VideoEncoder enc = new VideoEncoder(name, cw, ch, Math.max(1, fps),
                    Math.max(64 * 1024, bitrate), true);
            try {
                if (enc.start(sink)) return enc;
            } catch (Throwable t) {
                android.util.Log.w("yuanxie", "编码器 " + name + " 启动失败：" + t);
                enc.releaseQuietly();
            }
        }
        return null;
    }

    /**
     * 低延迟模式只接受明确标记为硬件加速的 H.264 编码器。
     *
     * 老版本没有 isHardwareAccelerated()，只能靠名字排除已知的软编；
     * "unknown" 一律不静默接受，宁可回 JPEG，也不能偷偷用高负载软件 H.264。
     */
    private static java.util.List<String> candidateCodecs(int w, int h, int fps, int bitrate) {
        java.util.ArrayList<String> hardware = new java.util.ArrayList<>();
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info == null || !info.isEncoder()) continue;
                boolean avc = false;
                for (String t : info.getSupportedTypes()) {
                    if (MIME.equalsIgnoreCase(t)) { avc = true; break; }
                }
                if (!avc) continue;
                String name = info.getName();
                if (Build.VERSION.SDK_INT >= 29) {
                    if (!info.isHardwareAccelerated()) continue;
                } else {
                    String lower = name == null ? "" : name.toLowerCase();
                    if (lower.contains("sw.") || lower.contains("google")
                            || lower.contains("c2.android") || lower.contains("omx.google")) {
                        continue;
                    }
                }
                if (!supportsParams(info, cwOrZero(w), cwOrZero(h), fps, bitrate)) continue;
                hardware.add(name);
            }
        } catch (Throwable ignored) {}
        return hardware;
    }

    private static int cwOrZero(int v) { return v > 0 ? (v & ~1) : 0; }

    /** 只接受明确支持当前分辨率、帧率和码率的硬件编码器。 */
    private static boolean supportsParams(MediaCodecInfo info, int w, int h,
                                          int fps, int bitrate) {
        try {
            MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(MIME);
            if (caps == null) return false;
            MediaCodecInfo.VideoCapabilities vc = caps.getVideoCapabilities();
            if (vc == null) return false;
            if (!vc.isSizeSupported(w, h)) return false;
            android.util.Range<Double> rates = vc.getSupportedFrameRatesFor(w, h);
            if (rates == null || !rates.contains((double) Math.max(1, fps))) return false;
            android.util.Range<Integer> br = vc.getBitrateRange();
            if (br == null || !br.contains(Math.max(64 * 1024, bitrate))) return false;
            return true;
        } catch (Throwable ignored) {
            // 能力查询失败时不敢静默当硬件可用。
            return false;
        }
    }

    /** 实际编码器是否硬件加速；只有明确标记为硬件才返回 true。 */
    public boolean isHardwareAccelerated() {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info != null && info.getName().equals(codecName)) {
                    return Build.VERSION.SDK_INT < 29 || info.isHardwareAccelerated();
                }
            }
        } catch (Throwable ignored) {}
        return Build.VERSION.SDK_INT < 29;
    }

    private boolean start(Sink s) throws Exception {
        this.sink = s;
        MediaCodec c = MediaCodec.createByCodecName(codecName);
        MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
        // I 帧间隔约 1 秒：既保证丢包后最多 1 秒就能重新同步，又不会太浪费码率
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        StringBuilder accepted = new StringBuilder();

        // 码率模式：屏幕共享用 VBR 更省，静止画面不会白占带宽
        try {
            MediaCodecInfo.CodecCapabilities caps = c.getCodecInfo().getCapabilitiesForType(MIME);
            if (caps != null && caps.getEncoderCapabilities() != null
                    && caps.getEncoderCapabilities().isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                accepted.append("VBR ");
            }
        } catch (Throwable ignored) {}

        // 不产生 B 帧：B 帧要等后面的帧，天然增加延迟
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                accepted.append("无B帧 ");
            } catch (Throwable ignored) {}
        }
        // 低延迟编码：只有系统/编码器认这个键时才有意义，认不认都得能跑
        if (lowLatency && Build.VERSION.SDK_INT >= 30) {
            try {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                accepted.append("低延迟 ");
            } catch (Throwable ignored) {}
        }

        thread = new HandlerThread("yx-encoder");
        thread.start();
        handler = new Handler(thread.getLooper());

        c.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec mc, int index) {
                // 用输入 Surface 时编码器不暴露输入 buffer，这个回调不会来；
                // 万一某些机型来了也不能自己 queueInputBuffer（会和 Surface 打架），
                // 所以这里什么都不做。
            }

            @Override public void onOutputBufferAvailable(MediaCodec mc, int index,
                                                          MediaCodec.BufferInfo info) {
                try {
                    handleOutput(mc, index, info);
                } catch (Throwable t) {
                    notifyError("编码输出异常：" + t.getClass().getSimpleName());
                }
            }

            @Override public void onError(MediaCodec mc, MediaCodec.CodecException e) {
                notifyError("编码器错误：" + (e == null ? "未知" : e.getDiagnosticInfo()));
            }

            @Override public void onOutputFormatChanged(MediaCodec mc, MediaFormat fmt) {
                try {
                    byte[] csd = extractCsd(fmt);
                    if (csd != null && csd.length > 0 && sink != null) sink.onConfig(csd);
                } catch (Throwable ignored) {}
            }
        }, handler);

        try {
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = c.createInputSurface();
            c.start();
        } catch (Throwable t) {
            try { c.release(); } catch (Throwable ignored) {}
            throw t;
        }
        codec = c;
        running = true;
        acceptedParams = accepted.toString().trim();

        // 有的编码器在 start 之后才接受低延迟参数
        if (lowLatency && Build.VERSION.SDK_INT >= 31) {
            try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_LOW_LATENCY, 1);
                c.setParameters(b);
            } catch (Throwable ignored) {}
        }
        return true;
    }

    private void handleOutput(MediaCodec mc, int index, MediaCodec.BufferInfo info) {
        ByteBuffer buf = null;
        try {
            if (info == null || info.size <= 0) {
                mc.releaseOutputBuffer(index, false);
                return;
            }
            buf = mc.getOutputBuffer(index);
            if (buf == null) {
                mc.releaseOutputBuffer(index, false);
                return;
            }
            int off = Math.max(0, info.offset);
            int len = Math.min(info.size, buf.capacity() - off);
            if (len <= 0) {
                mc.releaseOutputBuffer(index, false);
                return;
            }
            buf.position(off);
            buf.limit(off + len);
            byte[] data = new byte[len];
            buf.get(data);
            mc.releaseOutputBuffer(index, false);

            boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            if (config) {
                if (sink != null) sink.onConfig(annexB(data));
                return;
            }
            if (sink != null) sink.onFrame(annexB(data), key, info.presentationTimeUs);
        } catch (Throwable t) {
            try { if (buf != null) mc.releaseOutputBuffer(index, false); } catch (Throwable ignored) {}
            throw t;
        }
    }

    /** 保证是 Annex-B（00 00 00 01 开头）。部分编码器输出 AVCC，解码端会认不出来。 */
    static byte[] annexB(byte[] data) {
        if (data == null || data.length == 0) return data;
        boolean hasStart = data.length >= 4 && data[0] == 0 && data[1] == 0
                && ((data[2] == 1) || (data[2] == 0 && data[3] == 1));
        if (hasStart) return data;
        byte[] out = new byte[data.length + 4];
        out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 1;
        System.arraycopy(data, 0, out, 4, data.length);
        return out;
    }

    private static byte[] extractCsd(MediaFormat fmt) {
        if (fmt == null) return null;
        try {
            ByteBuffer a = fmt.getByteBuffer("csd-0");
            ByteBuffer b = fmt.getByteBuffer("csd-1");
            int la = a == null ? 0 : a.remaining();
            int lb = b == null ? 0 : b.remaining();
            if (la + lb == 0) return null;
            byte[] out = new byte[la + lb];
            if (a != null) a.get(out, 0, la);
            if (b != null) b.get(out, la, lb);
            return annexB(out);
        } catch (Throwable t) {
            return null;
        }
    }

    private void notifyError(String why) {
        Sink s = sink;
        if (s != null) {
            try { s.onError(why); } catch (Throwable ignored) {}
        }
    }

    public Surface inputSurface() { return inputSurface; }
    public int width() { return width; }
    public int height() { return height; }
    public int frameRate() { return frameRate; }
    public int bitrate() { return bitrate; }
    public String acceptedParams() { return acceptedParams; }
    public String codecName() { return codecName; }
    public boolean isRunning() { return running; }

    /** 运行时改码率。返回 false 表示这台手机不支持动态改，需要上层用重建来实现。 */
    public boolean setBitrate(int bps) {
        if (!running || bps <= 0) return false;
        if (!bitrateAdjustSupported) return false;
        MediaCodec c = codec;
        if (c == null) return false;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps);
            c.setParameters(b);
            return true;
        } catch (Throwable t) {
            bitrateAdjustSupported = false;
            return false;
        }
    }

    /** 立刻要一个关键帧（链路恢复、丢帧、新连接时都要）。 */
    public boolean requestKeyFrame() {
        MediaCodec c = codec;
        if (c == null || !running) return false;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(b);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public void stop() {
        running = false;
        MediaCodec c = codec;
        codec = null;
        if (c != null) {
            try { c.stop(); } catch (Throwable ignored) {}
            try { c.release(); } catch (Throwable ignored) {}
        }
        Surface s = inputSurface;
        inputSurface = null;
        if (s != null) {
            try { s.release(); } catch (Throwable ignored) {}
        }
        HandlerThread t = thread;
        thread = null;
        handler = null;
        if (t != null) {
            try { t.quitSafely(); } catch (Throwable ignored) {}
        }
    }

    private void releaseQuietly() {
        try { stop(); } catch (Throwable ignored) {}
    }
}
