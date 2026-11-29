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
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * H.264 解码器：码流直接解到 TextureView 的 Surface 上，不经过 Bitmap。
 *
 * 低延迟约束：
 *  - pending + Codec 在途帧最多 2 帧，解码跟不上就不再往 Codec 塞旧帧
 *  - PTS 用编码器实际输出的 presentationTimeUs，不假定 30fps
 *  - 解码输出完成、提交渲染、TextureView 真正更新分开确认
 *  - 序号缺口进入 WAIT_IDR，只等关键帧恢复
 */
public final class VideoDecoder {

    /**
     * 解码器回调接口。
     *
     * v9 E 线程约定：所有回调都可能运行在 MediaCodec 的 HandlerThread
     * （或 TextureView 更新回调线程）上，绝不是 UI 主线程。
     * 实现方不得在回调里直接操作 View（TextView/TextureView 等），
     * 必须把 UI 工作 post 到主线程；计数、vack 等非 UI 逻辑可以直接做，
     * 且 UI 更新失败时不得阻断显示确认。
     */
    public interface Sink {
        /** 一帧真正渲染到 Surface 上了（seq 是发送端的帧序号）。 */
        void onShown(int seq);

        /** 需要发送端立刻补一个关键帧。 */
        void onNeedKeyFrame();

        /** 解码器出错。 */
        void onError(String why);

        /**
         * 解码器实际输出格式变了（D5）。
         * 上层拿它和声明的编码尺寸对比，不符就重建解码器并重新等 IDR，
         * 不允许旧宽高继续驱动新 Surface 显示。
         */
        default void onOutputFormat(int width, int height) {}
    }

    /** 待解码帧严格限到 1，加上 Codec 在途 1 帧，总上限 2。 */
    private static final int MAX_PENDING = 1;
    private static final int MAX_INFLIGHT = 1;
    /** I1：等待 Surface 显示确认的帧上限（超过就不再提交新帧）。 */
    private static final int MAX_AWAITING_SURFACE = 2;
    /** I3：已确认 PTS 的历史上限，避免长时间共享持续增长。 */
    private static final int MAX_ACK_HISTORY = 64;

    private static final class Entry {
        final byte[] data;
        final boolean key;
        final int seq;
        final long ptsUs;
        Entry(byte[] d, boolean k, int s, long p) { data = d; key = k; seq = s; ptsUs = p; }
    }

    private final MediaCodec codec;
    private final int width;
    private final int height;
    private final Sink sink;
    private final HandlerThread thread;
    private final Handler handler;
    private final String codecName;
    private final boolean hardwareAccelerated;

    private final Object lock = new Object();
    private final ArrayDeque<Entry> pending = new ArrayDeque<>();
    /** 已提交渲染、等待 OnFrameRenderedListener / TextureView 确认的 PTS。 */
    private final ArrayDeque<Long> renderedPts = new ArrayDeque<>();
    private final Map<Long, Integer> ptsSeq = new HashMap<>();
    private final Set<Long> acknowledgedPts = new HashSet<>();
    /** 解码器交给我们、还没被填数据的输入缓冲下标。 */
    private final ArrayDeque<Integer> freeInputs = new ArrayDeque<>();

    private volatile boolean running = true;
    private volatile boolean needKey = true;
    private volatile boolean frameRenderedListener = false;
    /** D5：解码器最近一次声明的实际输出尺寸（0 表示还没收到格式回调） */
    private volatile int outputW;
    private volatile int outputH;
    private int lastSeq = -1;
    /** 已提交给 Codec、尚未收到输出缓冲的帧数。 */
    private int inflight;
    /**
     * I1：已 releaseOutputBuffer(index, true)、但还没有 Surface 显示确认的帧数。
     * 旧实现一释放就减 inflight，等于把「已交给 Surface」当成「已显示」，
     * 结果解码器可以无限往前提，积压全藏在 Surface 后面。
     */
    private int awaitingSurface;
    private long ptsCounter;
    private long lastKeyRequestAt;
    private volatile long shownFrames;
    private volatile long droppedFrames;
    private volatile long decodeCostMs;

    private VideoDecoder(MediaCodec c, int w, int h, Sink s, HandlerThread t, Handler hd,
                         String name, boolean hardware) {
        codec = c;
        width = w;
        height = h;
        sink = s;
        thread = t;
        handler = hd;
        codecName = name == null ? "unknown" : name;
        hardwareAccelerated = hardware;
    }

    /** 创建解码器。起不来就返回 null，由上层回退 JPEG。 */
    public static VideoDecoder create(int w, int h, Surface surface, Sink sink) {
        return create(w, h, surface, null, sink);
    }

    /** 创建解码器，并把 SPS/PPS 作为 csd 带进去。 */
    public static VideoDecoder create(int w, int h, Surface surface, byte[] csd, Sink sink) {
        if (surface == null || sink == null) return null;
        if (w <= 0 || h <= 0) return null;
        int dw = w & ~1, dh = h & ~1;
        if (dw < 16 || dh < 16) return null;

        for (String name : candidateCodecs()) {
            MediaCodec codec = null;
            HandlerThread thread = null;
            try {
                codec = MediaCodec.createByCodecName(name);
                MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", dw, dh);
                if (csd != null && csd.length > 0) {
                    try {
                        fmt.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd));
                    } catch (Throwable ignored) {}
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    try { fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Throwable ignored) {}
                }
                if (Build.VERSION.SDK_INT >= 23) {
                    try { fmt.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Throwable ignored) {}
                }

                thread = new HandlerThread("yx-decoder");
                thread.start();
                Handler handler = new Handler(thread.getLooper());
                boolean hardware = isHardwareCodec(name);
                VideoDecoder dec = new VideoDecoder(codec, dw, dh, sink, thread, handler,
                        name, hardware);
                codec.setCallback(dec.callback, handler);
                codec.configure(fmt, surface, null, 0);
                codec.start();
                if (Build.VERSION.SDK_INT >= 31) {
                    try {
                        Bundle b = new Bundle();
                        b.putInt(MediaCodec.PARAMETER_KEY_LOW_LATENCY, 1);
                        codec.setParameters(b);
                    } catch (Throwable ignored) {}
                }
                if (Build.VERSION.SDK_INT >= 23) {
                    try {
                        codec.setOnFrameRenderedListener((c, ptsUs, nanoTime) ->
                                dec.onFrameRendered(ptsUs), handler);
                        dec.frameRenderedListener = true;
                    } catch (Throwable ignored) {}
                }
                android.util.Log.i("yuanxie", "H.264 解码器 " + name
                        + (hardware ? "（硬件）" : "（软件/未知，按真实实现记录）"));
                return dec;
            } catch (Throwable t) {
                android.util.Log.w("yuanxie", "解码器 " + name + " 启动失败：" + t);
                try { if (codec != null) codec.release(); } catch (Throwable ignored) {}
                try { if (thread != null) thread.quitSafely(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    /** 硬件优先，未知和软件仅作为兼容回退；实际实现会记录下来。 */
    private static java.util.List<String> candidateCodecs() {
        java.util.ArrayList<String> hardware = new java.util.ArrayList<>();
        java.util.ArrayList<String> unknown = new java.util.ArrayList<>();
        java.util.ArrayList<String> software = new java.util.ArrayList<>();
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info == null || info.isEncoder()) continue;
                boolean avc = false;
                for (String t : info.getSupportedTypes()) {
                    if ("video/avc".equalsIgnoreCase(t)) { avc = true; break; }
                }
                if (!avc) continue;
                String name = info.getName();
                if (Build.VERSION.SDK_INT >= 29) {
                    if (info.isHardwareAccelerated()) hardware.add(name);
                    else if (info.isSoftwareOnly()) software.add(name);
                    else unknown.add(name);
                } else {
                    String lower = name == null ? "" : name.toLowerCase();
                    boolean soft = lower.contains("sw.") || lower.contains("google")
                            || lower.contains("c2.android") || lower.contains("omx.google");
                    if (soft) software.add(name); else unknown.add(name);
                }
            }
        } catch (Throwable ignored) {}
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        out.addAll(hardware);
        out.addAll(unknown);
        out.addAll(software);
        return out;
    }

    /** 只有明确标记为硬件加速才返回 true，未知不冒充硬解。 */
    private static boolean isHardwareCodec(String name) {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info != null && name != null && name.equals(info.getName())) {
                    if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated();
                    String lower = name.toLowerCase();
                    return !(lower.contains("sw.") || lower.contains("google")
                            || lower.contains("c2.android") || lower.contains("omx.google"));
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private final MediaCodec.Callback callback = new MediaCodec.Callback() {
        @Override public void onInputBufferAvailable(MediaCodec mc, int index) {
            synchronized (lock) { freeInputs.addLast(index); }
            pumpInputs();
        }

        @Override public void onOutputBufferAvailable(MediaCodec mc, int index,
                                                      MediaCodec.BufferInfo info) {
            try {
                long t0 = System.currentTimeMillis();
                mc.releaseOutputBuffer(index, true);
                decodeCostMs = System.currentTimeMillis() - t0;
                long pts = info == null ? 0L : info.presentationTimeUs;
                synchronized (lock) {
                    if (pts > 0 && ptsSeq.containsKey(pts)) {
                        renderedPts.addLast(pts);
                        awaitingSurface++;   // I1：等 Surface 确认，不能提前还额度
                    }
                    if (inflight > 0) inflight--;
                }
                // OnFrameRenderedListener 没接上时，用 TextureView 更新回调兜底确认。
                if (!frameRenderedListener) noteTextureUpdated();
                pumpInputs();
            } catch (Throwable t) {
                synchronized (lock) { if (inflight > 0) inflight--; }
                notifyError("渲染失败：" + t.getClass().getSimpleName());
            }
        }

        @Override public void onError(MediaCodec mc, MediaCodec.CodecException e) {
            notifyError("解码器错误：" + (e == null ? "未知" : e.getDiagnosticInfo()));
        }

        @Override public void onOutputFormatChanged(MediaCodec mc, MediaFormat format) {
            // D5：解码器实际输出尺寸。声明的编码尺寸若与之不符，上层会重建并重新同步。
            try {
                int outW = format.getInteger(MediaFormat.KEY_WIDTH);
                int outH = format.getInteger(MediaFormat.KEY_HEIGHT);
                synchronized (lock) {
                    outputW = outW;
                    outputH = outH;
                }
                android.util.Log.i("yuanxie", "解码输出格式 " + outW + "x" + outH
                        + "（声明 " + width + "x" + height + "）");
                Sink s = sink;
                if (s != null) {
                    try { s.onOutputFormat(outW, outH); } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
        }
    };

    /** 兼容入口：没有真实 PTS 时按到达顺序补一个单调时间戳。 */
    public void feed(byte[] data, boolean keyFrame, int seq) {
        feed(data, keyFrame, seq, 0L);
    }

    /**
     * 喂一帧数据。网络线程直接调用，内部只做入队，不阻塞。
     *
     * @param ptsUs 编码器输出时的 presentationTimeUs；<=0 表示旧协议没带，
     *              此时只补一个单调时间戳用于排序，绝不假定 30fps。
     */
    public void feed(byte[] data, boolean keyFrame, int seq, long ptsUs) {
        if (!running || data == null || data.length == 0) return;
        synchronized (lock) {
            if (lastSeq >= 0 && seq != lastSeq + 1) {
                needKey = true;
                pending.clear();
                requestKeyThrottled();
            }
            lastSeq = seq;
            if (needKey && !keyFrame) {
                droppedFrames++;
                requestKeyThrottled();
                return;
            }
            while (!pending.isEmpty() && pending.size() >= MAX_PENDING) {
                pending.pollFirst();
                droppedFrames++;
                needKey = true;
            }
            long p = ptsUs > 0 ? ptsUs : syntheticPts();
            pending.addLast(new Entry(data, keyFrame, seq, p));
        }
        Handler h = handler;
        if (h != null) h.post(this::pumpInputs);
    }

    private long syntheticPts() {
        ptsCounter += 16_667L;
        return ptsCounter;
    }

    /** 只在解码线程执行：pending 与 Codec 在途合计不超过 2。 */
    private void pumpInputs() {
        while (running) {
            int index;
            Entry e;
            synchronized (lock) {
                int guard = 0;
                while (!pending.isEmpty() && needKey && !pending.peekFirst().key && guard++ < 64) {
                    pending.pollFirst();
                    droppedFrames++;
                }
                // I2：Codec 在途 + 等待 Surface 显示一起限流，
                // 解码跟不上时不再往 Codec 塞旧帧，而是让上层降目标帧率。
                if (freeInputs.isEmpty() || pending.isEmpty()
                        || inflight >= MAX_INFLIGHT
                        || awaitingSurface >= MAX_AWAITING_SURFACE) return;
                e = pending.pollFirst();
                index = freeInputs.pollFirst();
                if (e.key) needKey = false;
            }
            try {
                ByteBuffer b = codec.getInputBuffer(index);
                if (b == null) {
                    synchronized (lock) { freeInputs.addFirst(index); }
                    return;
                }
                b.clear();
                b.put(e.data);
                codec.queueInputBuffer(index, 0, e.data.length, e.ptsUs, 0);
                synchronized (lock) {
                    ptsSeq.put(e.ptsUs, e.seq);
                    if (ptsSeq.size() > MAX_ACK_HISTORY * 2) {
                        // 极端情况下（一直收不到确认）也要有硬上限
                        java.util.Iterator<Long> it = ptsSeq.keySet().iterator();
                        while (ptsSeq.size() > MAX_ACK_HISTORY && it.hasNext()) {
                            it.next();
                            it.remove();
                        }
                    }
                    inflight++;
                }
            } catch (Throwable t) {
                synchronized (lock) { freeInputs.addFirst(index); }
                notifyError("送入解码失败：" + t.getClass().getSimpleName());
                return;
            }
        }
    }

    private void onFrameRendered(long ptsUs) {
        Long matched = null;
        synchronized (lock) {
            if (ptsSeq.containsKey(ptsUs) && renderedPts.contains(ptsUs)) matched = ptsUs;
        }
        if (matched != null) acknowledge(matched);
    }

    /** TextureView 更新回调：确认一帧真正更新到画面上。 */
    public void noteTextureUpdated() {
        Long pts;
        synchronized (lock) { pts = renderedPts.peekFirst(); }
        if (pts != null) acknowledge(pts);
    }

    private void acknowledge(long ptsUs) {
        int seq = -1;
        synchronized (lock) {
            if (acknowledgedPts.contains(ptsUs)) return;
            Integer s = ptsSeq.get(ptsUs);
            if (s == null) return;
            seq = s;
            // I3：acknowledgedPts 有界，只保留最近一小段，避免长时间共享后无限增长
            acknowledgedPts.add(ptsUs);
            if (acknowledgedPts.size() > MAX_ACK_HISTORY) {
                java.util.Iterator<Long> it = acknowledgedPts.iterator();
                while (acknowledgedPts.size() > MAX_ACK_HISTORY && it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            renderedPts.remove(ptsUs);
            ptsSeq.remove(ptsUs);
            if (awaitingSurface > 0) awaitingSurface--;
        }
        if (seq >= 0) {
            shownFrames++;
            try { sink.onShown(seq); } catch (Throwable ignored) {}
            pumpInputs();
        }
    }

    /** 检测到断链时，节流地请求关键帧（最多 1 秒一次）。 */
    private void requestKeyThrottled() {
        long now = System.currentTimeMillis();
        if (now - lastKeyRequestAt < 1000) return;
        lastKeyRequestAt = now;
        Sink s = sink;
        if (s != null) {
            try { s.onNeedKeyFrame(); } catch (Throwable ignored) {}
        }
    }

    private void notifyError(String why) {
        running = false;
        Sink s = sink;
        if (s != null) {
            try { s.onError(why); } catch (Throwable ignored) {}
        }
    }

    public int width() { return width; }
    public int height() { return height; }
    public int outputWidth() { return outputW; }
    public int outputHeight() { return outputH; }
    public boolean isRunning() { return running; }
    public String codecName() { return codecName; }
    public boolean hardwareAccelerated() { return hardwareAccelerated; }
    public long shownFrames() { return shownFrames; }
    /** I1：等待 Surface 显示确认的帧数（诊断积压用）。 */
    public int awaitingSurface() { synchronized (lock) { return awaitingSurface; } }
    public long droppedFrames() { return droppedFrames; }
    public long decodeCostMs() { return decodeCostMs; }

    public void stop() {
        running = false;
        synchronized (lock) {
            pending.clear();
            renderedPts.clear();
            ptsSeq.clear();
            acknowledgedPts.clear();
        }
        try { codec.stop(); } catch (Throwable ignored) {}
        try { codec.release(); } catch (Throwable ignored) {}
        try { thread.quitSafely(); } catch (Throwable ignored) {}
    }
}
