package com.yuanxie;

import org.json.JSONObject;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * v11 阶段 D/E：双通道承载（ControlChannel + MediaChannel）。
 *
 * 两条完全独立的 WebSocket + 两条完全独立的 EgressScheduler：
 *  - ControlChannel：touchDown / touchMove / touchUp / touchCancel / touchAck /
 *    Ping / Pong 以及连接控制消息。绝不承载 JPEG / H.264 / 音频。
 *  - MediaChannel：H.264 / JPEG / 系统音频 / 麦克风音频。绝不承载触控。
 *
 * 启用流程（协商式升级，D3）：
 *  1. 两端先在 legacy 单通道上交换能力（hello caps）；
 *  2. Worker ready 带 dualChannel 能力字段（旧 Worker 没有 → 保持 legacy）；
 *  3. 双方都支持后各自建立 control + media 两条连接；
 *  4. 两边都就绪后发 dualChannelReady，对方确认后才切换；
 *  5. 控制走 control、媒体走 media，最后关闭 legacy；
 *  6. 任何一步失败：关闭新连接，回退 legacy，绝不允许只有一端切换。
 */
public final class DualChannels {

    public enum State { LEGACY, SWITCHING, DUAL, FAILED }

    public interface Callbacks {
        /** control 通道收到的文本（控制消息）。 */
        void onControlText(JSONObject o);
        /** media 通道收到的二进制（画面/声音），交由 Signal 统一解析。 */
        void onMediaBinary(byte[] b);
        /** 状态迁移（含失败原因）。 */
        void onState(State state, String why);
    }

    private final String room;
    private final String myRole;
    private final String relayBase;
    private final Callbacks cb;
    private final OkHttpClient client;

    private volatile State state = State.LEGACY;
    private volatile WebSocket controlWs;
    private volatile WebSocket mediaWs;
    private final EgressScheduler controlEgress;
    private final EgressScheduler mediaEgress;
    private volatile boolean opening;
    private final AtomicBoolean dualReadySent = new AtomicBoolean(false);
    private volatile long rttMs = -1;
    /** 切换超时：10 秒内没完成双通道确认就回退 legacy。 */
    private static final long SWITCH_TIMEOUT_MS = 10_000;

    /** 出口引用：WebSocket 建立后由字段读取（sink.connected() 会挡住未连接流量）。 */
    private final okhttp3.WebSocket[] controlWsHolder = new okhttp3.WebSocket[1];
    private final okhttp3.WebSocket[] mediaWsHolder = new okhttp3.WebSocket[1];

    public DualChannels(String relayBase, String room, String role, Callbacks cb) {
        this.relayBase = relayBase == null ? "" : relayBase;
        this.room = room == null ? "" : room.trim().toLowerCase();
        this.myRole = role;
        this.cb = cb;
        this.client = new OkHttpClient.Builder()
                .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                .pingInterval(15, java.util.concurrent.TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
        this.controlEgress = new EgressScheduler(new SinkFor(controlWsHolder));
        this.mediaEgress = new EgressScheduler(new SinkFor(mediaWsHolder));
        this.controlEgress.start();
        this.mediaEgress.start();
    }


    private final class SinkFor implements EgressScheduler.Sink {
        private final okhttp3.WebSocket[] holder;
        SinkFor(okhttp3.WebSocket[] holder) { this.holder = holder; }
        @Override public boolean sendText(String s) {
            WebSocket w = holder[0];
            if (w == null) return false;
            try { return w.send(s); } catch (Exception e) { return false; }
        }
        @Override public boolean sendBytes(byte[] b) {
            WebSocket w = holder[0];
            if (w == null || b == null) return false;
            try { return w.send(ByteString.of(b)); } catch (Exception e) { return false; }
        }
        @Override public long queuedBytes() {
            WebSocket w = holder[0];
            if (w == null) return -1L;
            try { return w.queueSize(); } catch (Throwable t) { return -1L; }
        }
        @Override public boolean connected() {
            WebSocket w = holder[0];
            return w != null;
        }
    }

    public State state() { return state; }

    /** 建立双通道（control + media）。失败自动回退 legacy。 */
    public synchronized void open() {
        // v12 A：总开关关闭时绝不创建任何新连接。
        if (!Signal.DUAL_CHANNEL_ENABLED) return;
        if (opening || state != State.LEGACY) return;
        opening = true;
        state = State.SWITCHING;
        cb.onState(state, "开始建立双通道");
        openControl();
        openMedia();
        // 切换超时保护：10 秒未完成确认就回退，绝不允许半切换状态。
        Thread t = new Thread(() -> {
            try { Thread.sleep(SWITCH_TIMEOUT_MS); } catch (InterruptedException e) { return; }
            if (state == State.SWITCHING) {
                closeAll("双通道切换超时，回退 legacy");
            }
        }, "yx-dual-switch");
        t.setDaemon(true);
        t.start();
        startControlPingLoop();
    }

    /** v11 G：控制通道 RTT 采样 —— 统计必须直接来自控制通道，不依赖媒体通道的 vack。 */
    private void startControlPingLoop() {
        Thread t = new Thread(() -> {
            while (state == State.DUAL || state == State.SWITCHING) {
                try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
                if (state == State.DUAL) pingControl();
            }
        }, "yx-dual-rtp");
        t.setDaemon(true);
        t.start();
    }

    private String url(String channel) {
        String base = relayBase.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + "/" + room + "?role=" + myRole + "&channel=" + channel;
    }

    private void openControl() {
        Request req = new Request.Builder().url(url("control")).build();
        controlWs = client.newWebSocket(req, new Listener(controlWsHolder, true));
    }

    private void openMedia() {
        Request req = new Request.Builder().url(url("media")).build();
        mediaWs = client.newWebSocket(req, new Listener(mediaWsHolder, false));
    }

    private final class Listener extends WebSocketListener {
        private final okhttp3.WebSocket[] holder;
        private final boolean isControl;

        Listener(okhttp3.WebSocket[] holder, boolean isControl) {
            this.holder = holder;
            this.isControl = isControl;
        }

        @Override public void onOpen(WebSocket w, Response r) {
            holder[0] = w;
            if (!isControl) return;
            // 两端 control 通道都建立后：发 dualChannelReady，等对方确认。
            if (dualReadySent.compareAndSet(false, true)) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("tag", "dualChannelReady");
                    o.put("role", myRole);
                    sendControlDirect(o);
                } catch (Throwable ignored) {}
            }
        }

        @Override public void onMessage(WebSocket w, String text) {
            if (!isControl) return; // media 通道只收二进制，文本防御性忽略
            try {
                JSONObject o = new JSONObject(text);
                handleControl(o);
            } catch (Throwable ignored) {}
        }

        @Override public void onMessage(WebSocket w, ByteString bytes) {
            if (isControl) return; // control 通道只发文本，二进制防御性忽略
            try { cb.onMediaBinary(bytes.toByteArray()); } catch (Throwable ignored) {}
        }

        @Override public void onFailure(WebSocket w, Throwable t, Response r) {
            if (state == State.SWITCHING || state == State.DUAL) {
                closeAll("双通道连接失败：" + describe(t), false);
            } else {
                holder[0] = null;
            }
        }

        @Override public void onClosed(WebSocket w, int code, String reason) {
            if (state == State.SWITCHING) {
                // 切换期间任何一条通道被关闭：不允许只切一半，回退。
                closeAll("双通道通道被关闭（" + code + " " + reason + "），回退 legacy", false);
            }
        }
    }

    /** control 通道消息处理：dualChannelReady 确认 / pong 计时。 */
    private void handleControl(JSONObject o) {
        String tag = o.optString("tag", o.optString("t", ""));
        if ("dualChannelReady".equals(tag)) {
            // 对方 control 通道就绪确认：两条通道都已就绪，切换完成。
            if (state == State.SWITCHING && mediaWs != null && controlWs != null) {
                state = State.DUAL;
                cb.onState(state, "双通道就绪");
            }
            return;
        }
        if ("pong".equals(tag)) {
            long ts = o.optLong("ts", 0);
            if (ts > 0) {
                long r = System.currentTimeMillis() - ts;
                if (r >= 0 && r < 60_000) noteRtt(r);
            }
            return;
        }
        // 其余控制消息交给上层（listener.onMessage 语义）。
        cb.onControlText(o);
    }

    /** control 通道直发（不进调度器，用于协议握手消息）。 */
    private boolean sendControlDirect(JSONObject o) {
        WebSocket w = controlWs;
        if (w == null) return false;
        try { return w.send(o.toString()); } catch (Exception e) { return false; }
    }

    // ---------- 对外发送口（E 阶段路由目标） ----------

    /** 发一条控制消息（进 control 通道调度队列）。 */
    public boolean sendControl(JSONObject o) {
        if (state != State.DUAL) return false;
        try {
            return controlEgress.enqueueText(o.toString(), EgressScheduler.PRIO_CONTROL);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 发一段媒体二进制（H.264/JPEG/音频，进 media 通道调度队列）。 */
    public boolean sendMediaBytes(byte[] data) {
        if (state != State.DUAL || data == null || data.length == 0) return false;
        return mediaEgress.enqueueBytes(data, EgressScheduler.PRIO_VIDEO);
    }

    /** v11 E：音频也走 media 通道（P1 优先级），绝不进 control 通道。 */
    public boolean sendMediaAudio(byte[] data) {
        if (state != State.DUAL || data == null || data.length == 0) return false;
        return mediaEgress.enqueueBytes(data, EgressScheduler.PRIO_AUDIO);
    }

    /** 发一帧媒体（分片逐个提交，进 media 通道调度队列）。 */
    public boolean sendMediaFrame(List<byte[]> parts) {
        if (state != State.DUAL || parts == null || parts.isEmpty()) return false;
        return mediaEgress.enqueueFrame(parts);
    }

    /** control 通道 RTT（p50/p95/last）。 */
    public long lastRttMs() { return rttMs; }

    /** v11 G：控制通道 RTT 最近样本（p50/p95/max）。 */
    private final java.util.ArrayDeque<Long> rttSamples = new java.util.ArrayDeque<>();

    private void noteRtt(long ms) {
        if (ms < 0) return;
        rttMs = ms;
        synchronized (rttSamples) {
            rttSamples.addLast(ms);
            while (rttSamples.size() > 100) rttSamples.pollFirst();
        }
    }

    public long rttP50Ms() { return percentile(rttSamples, 50); }
    public long rttP95Ms() { return percentile(rttSamples, 95); }
    public long rttMaxMs() {
        synchronized (rttSamples) {
            long m = -1;
            for (long v : rttSamples) if (m < 0 || v > m) m = v;
            return m;
        }
    }

    private static long percentile(java.util.ArrayDeque<Long> q, double p) {
        synchronized (q) {
            if (q.isEmpty()) return -1;
            java.util.ArrayList<Long> sorted = new java.util.ArrayList<>(q);
            java.util.Collections.sort(sorted);
            int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
            if (idx < 0) idx = 0;
            if (idx >= sorted.size()) idx = sorted.size() - 1;
            return sorted.get(idx);
        }
    }
    public long controlWaitP50Ms() { return controlEgress.p50ControlWaitMs(); }
    public long controlWaitP95Ms() { return controlEgress.p95ControlWaitMs(); }
    public long maxControlWaitMs() { return controlEgress.maxControlWaitMs(); }
    public long coalescedMoveCount() { return controlEgress.coalescedMoveCount(); }
    public long droppedMoveCount() { return controlEgress.droppedMoveCount(); }
    public long droppedControlCount() { return controlEgress.droppedControlCount(); }
    /** v11 A2：因旧手势未结束 / 终止容量不足被拒的新手势 DOWN。 */
    public long rejectedNewGestureDownCount() { return controlEgress.rejectedNewGestureDownCount(); }
    public long controlQueueSize() { return controlEgress.p0Size(); }
    public long controlQueueBytes() { return controlEgress.p0Bytes(); }
    /** media 通道应用层等待字节。 */
    public long mediaWaitingBytes() { return mediaEgress.waitingBytes(); }
    /** control 通道底层待发字节（-1 = 未知）。 */
    public long controlQueuedBytes() { return controlEgress.lastQueuedBytes(); }

    /** control 通道 ping（测量控制通道 RTT，不走媒体通道）。 */
    public void pingControl() {
        if (state != State.DUAL) return;
        try {
            JSONObject p = new JSONObject();
            p.put("tag", "ping");
            p.put("ts", System.currentTimeMillis());
            sendControl(p);
        } catch (Throwable ignored) {}
    }

    /**
     * 关闭双通道并回退 legacy。
     * @param notify true = 通知上层（首次失败）；false = 内部清理
     */
    private void closeAll(String why) { closeAll(why, true); }

    private void closeAll(String why, boolean notify) {
        if (state == State.FAILED) return;
        State before = state;
        state = State.FAILED;
        cb.onState(state, why);
        try { if (controlWs != null) controlWs.close(1000, "bye"); } catch (Throwable ignored) {}
        try { if (mediaWs != null) mediaWs.close(1000, "bye"); } catch (Throwable ignored) {}
        try { controlEgress.stop(); } catch (Throwable ignored) {}
        try { mediaEgress.stop(); } catch (Throwable ignored) {}
        if (notify && before != State.LEGACY) {
            // 上层据此保持 legacy 行为（Signal 路由检查 state 即可）。
        }
    }

    /** 彻底销毁（会话结束时调用）。 */
    public void destroy() {
        closeAll("destroyed", false);
        try { client.dispatcher().executorService().shutdown(); } catch (Throwable ignored) {}
        try { client.connectionPool().evictAll(); } catch (Throwable ignored) {}
    }

    private String describe(Throwable t) {
        String cls = t == null ? "" : t.getClass().getSimpleName();
        String msg = t == null ? "" : String.valueOf(t.getMessage());
        if (cls.contains("Timeout") || msg.contains("timed out")) return "连接超时";
        if (cls.contains("SSL") || cls.contains("Handshake")) return "安全连接失败";
        if (cls.contains("UnknownHost")) return "解析不了中继域名";
        return cls + "：" + msg;
    }
}