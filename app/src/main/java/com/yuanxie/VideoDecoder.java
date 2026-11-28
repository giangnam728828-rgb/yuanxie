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

/**
 * 硬件 H.264 解码器：码流直接解到 TextureView 的 Surface 上，不经过 Bitmap。
 *
 * 关键设计：
 *  - 不写死解码器名字，遍历系统里的 video/avc 解码器逐个尝试
 *  - 输出直接 releaseOutputBuffer(index, true) 渲染到 Surface，
 *    省掉 BitmapFactory 解码和 ImageView 上传这两步
 *  - 帧序号连续性是唯一的恢复依据：只要序号断了就停发非关键帧，
 *    等下一个关键帧再继续 —— 不显示「半条」H.264 链，避免花屏
 *  - 低延迟模式是「能开就开」：系统不认就照常解，绝不影响可用性
 *  - 解码器出错只回调上层，由上层决定回退 JPEG，不让整个界面崩掉
 */
public final class VideoDecoder {

    public interface Sink {
        /** 一帧真正显示出来了（seq 是发送端的帧序号）。 */
        void onShown(int seq);

        /** 需要发送端立刻补一个关键帧。 */
        void onNeedKeyFrame();

        /** 解码器出错。 */
        void onError(String why);
    }

    /** 待解码帧上限：解码器自己还有一组输入缓冲，这里只做很小的排队。 */
    private static final int MAX_PENDING = 2;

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

    private final Object lock = new Object();
    private final ArrayDeque<Entry> pending = new ArrayDeque<>();
    private final ArrayDeque<Integer> outputSeqs = new ArrayDeque<>();
    /** 解码器交给我们、还没被填数据的输入缓冲下标。 */
    private final ArrayDeque<Integer> freeInputs = new ArrayDeque<>();

    private volatile boolean running = true;
    private volatile boolean needKey = true;
    private int lastSeq = -1;
    private long ptsCounter;
    private long lastKeyRequestAt;
    private volatile long shownFrames;
    private volatile long droppedFrames;
    private volatile long decodeCostMs;

    private VideoDecoder(MediaCodec c, int w, int h, Sink s, HandlerThread t, Handler hd) {
        codec = c;
        width = w;
        height = h;
        sink = s;
        thread = t;
        handler = hd;
    }

    /**
     * 创建解码器。
     *
     * @return 成功返回实例；这台手机没有可用的 H.264 解码器时返回 null（上层回退 JPEG）
     */
    public static VideoDecoder create(int w, int h, Surface surface, Sink sink) {
        return create(w, h, surface, null, sink);
    }

    /**
     * 创建解码器，并把编码器的 SPS/PPS 作为 csd 带进去。
     *
     * 有的硬件解码器必须从 MediaFormat 里拿到 csd 才会按正确分辨率初始化；
     * 拿不到也能靠码流里内嵌的 SPS/PPS 恢复，所以 csd 允许为 null。
     */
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
                // 低延迟是可选能力：系统不认就跳过，绝不能因此起不来
                if (Build.VERSION.SDK_INT >= 30) {
                    try {
                        fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                    } catch (Throwable ignored) {}
                }
                if (Build.VERSION.SDK_INT >= 23) {
                    try {
                        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    } catch (Throwable ignored) {}
                }

                thread = new HandlerThread("yx-decoder");
                thread.start();
                Handler handler = new Handler(thread.getLooper());
                VideoDecoder dec = new VideoDecoder(codec, dw, dh, sink, thread, handler);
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
                return dec;
            } catch (Throwable t) {
                android.util.Log.w("yuanxie", "解码器 " + name + " 启动失败：" + t);
                try { if (codec != null) codec.release(); } catch (Throwable ignored) {}
                try { if (thread != null) thread.quitSafely(); } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    /** 优先硬件解码器，其次才是不确定的，软件解码器放最后。 */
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
                    if (soft) software.add(name); else hardware.add(name);
                }
            }
        } catch (Throwable ignored) {}
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        out.addAll(hardware);
        out.addAll(unknown);
        out.addAll(software);
        return out;
    }

    private final MediaCodec.Callback callback = new MediaCodec.Callback() {
        @Override public void onInputBufferAvailable(MediaCodec mc, int index) {
            synchronized (lock) {
                freeInputs.addLast(index);
            }
            pumpInputs();
        }

        @Override public void onOutputBufferAvailable(MediaCodec mc, int index,
                                                      MediaCodec.BufferInfo info) {
            try {
                long t0 = System.currentTimeMillis();
                mc.releaseOutputBuffer(index, true);
                decodeCostMs = System.currentTimeMillis() - t0;
                int seq = -1;
                synchronized (lock) {
                    Integer s = outputSeqs.pollFirst();
                    if (s != null) seq = s;
                }
                shownFrames++;
                if (seq >= 0) {
                    sink.onShown(seq);
                }
            } catch (Throwable t) {
                notifyError("渲染失败：" + t.getClass().getSimpleName());
            }
        }

        @Override public void onError(MediaCodec mc, MediaCodec.CodecException e) {
            notifyError("解码器错误：" + (e == null ? "未知" : e.getDiagnosticInfo()));
        }

        @Override public void onOutputFormatChanged(MediaCodec mc, MediaFormat format) {
            // 尺寸由 Surface 决定，这里不需要额外处理
        }
    };

    /**
     * 喂一帧数据。网络线程直接调用，内部只做入队，不阻塞。
     */
    public void feed(byte[] data, boolean keyFrame, int seq) {
        feed(data, keyFrame, seq, -1L);
    }

    public void feed(byte[] data, boolean keyFrame, int seq, long ptsUs) {
        if (!running || data == null || data.length == 0) return;
        synchronized (lock) {
            // 序号不连续 = 中间丢过帧，H.264 的参考链断了，必须等关键帧
            if (lastSeq >= 0 && seq != lastSeq + 1) {
                needKey = true;
                pending.clear();
            }
            lastSeq = seq;
            if (needKey && !keyFrame) {
                droppedFrames++;
                requestKeyThrottled();
                return;
            }
            if (pending.size() >= MAX_PENDING) {
                pending.pollFirst();
                droppedFrames++;
                needKey = true;
            }
            pending.addLast(new Entry(data, keyFrame, seq, ptsUs));
        }
        Handler h = handler;
        if (h != null) h.post(this::pumpInputs);
    }

    /**
     * 把待解码帧填进解码器输入缓冲。只在解码线程上执行。
     *
     * 这里必须自己管理「空闲输入缓冲」：异步模式下如果拿到了 buffer 却没填，
     * 解码器不会再把同一个下标给你，帧就永远送不进去了。
     */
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
                if (freeInputs.isEmpty() || pending.isEmpty()) return;
                e = pending.pollFirst();
                if (e == null) return;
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
                long pts = e.ptsUs >= 0 ? e.ptsUs : (ptsCounter++) * 66_666L;
                codec.queueInputBuffer(index, 0, e.data.length, pts, 0);
                synchronized (lock) {
                    outputSeqs.addLast(e.seq);
                }
            } catch (Throwable t) {
                synchronized (lock) { freeInputs.addFirst(index); }
                notifyError("送入解码失败：" + t.getClass().getSimpleName());
                return;
            }
        }
    }

    /** 检测到断链时，节流地请求关键帧（最多 1 秒一次），避免把控制通道刷爆。 */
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
    public boolean isRunning() { return running; }
    public long shownFrames() { return shownFrames; }
    public long droppedFrames() { return droppedFrames; }
    public long decodeCostMs() { return decodeCostMs; }

    public void stop() {
        running = false;
        synchronized (lock) {
            pending.clear();
            outputSeqs.clear();
        }
        try { codec.stop(); } catch (Throwable ignored) {}
        try { codec.release(); } catch (Throwable ignored) {}
        try { thread.quitSafely(); } catch (Throwable ignored) {}
    }
}
