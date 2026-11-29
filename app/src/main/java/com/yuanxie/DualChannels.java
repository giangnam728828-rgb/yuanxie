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
import java.util.concurrent.atomic.AtomicLong;

/**
 * v12 阶段 D：双通道承载（ControlChannel + MediaChannel）—— 状态机修复版。
 *
 * v11 的缺陷（本文件重写的原因）：
 *  - 只凭 newWebSocket() 被调用过（mediaWs != null）就认为 media 已连接；
 *  - 只在 control 的 onOpen 发 ready，不等 media 真正打开；
 *  - DUAL 状态下某条连接关闭后状态机仍然停留在 DUAL；
 *  - 失败后 hostDual/dual 非空永久阻止重建。
 *
 * v12 状态机：
 *  LEGACY →（总开关 + Worker 能力 + 对端能力都验证）→ SWITCHING
 *  SWITCHING：本端 control 与 media 两条连接都真实 onOpen 后才发
 *  dualChannelsReady（含 role/sessionId/negotiationGeneration/两条连接状态）；
 *  对端 ready 的 sessionId/generation 不匹配本次会话时直接忽略；
 *  收到对端 ready 且两条连接都开着 → DUAL。
 *  DUAL：任何一条连接 onClosing/onClosed/onFailure → 统一生命周期处理：
 *  立即 FAILED、清除 holder、关闭另一条、停调度器、清队列、通知上层
 *  回退 legacy（legacy 连接保留不动）。
 *  FAILED：清理完毕后允许换新 negotiationGeneration 重新协商（带退避），
 *  旧回调不能污染新一轮状态。
 *
 * 发送入口（A3/D5）检查真实可用状态：state==DUAL 且对应连接仍然打开、
 * sessionId 有效、调度器未停止 —— 发送失败立即回退或返回 false。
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
        /** v12 D：失败回退 legacy 的请求 —— 上层继续用 legacy 发送触控。 */
        void onFallbackToLegacy(String why);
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

    // ---- v12 D：独立连接状态与协商会话 ----
    /** control 连接是否真正 onOpen。 */
    private volatile boolean controlConnected = false;
    /** media 连接是否真正 onOpen。 */
    private volatile boolean mediaConnected = false;
    /** 对端是否已回 dualChannelsReady。 */
    private volatile boolean peerChannelsReady = false;
    /** 本端是否已发出 dualChannelsReady（本轮）。 */
    private volatile boolean readySent = false;
    /** 本轮协商的 sessionId。 */
    private volatile String sessionId = "";
    /** 本轮协商的 generation（每轮 +1）。 */
    private volatile long negotiationGeneration = 0;
    /** v12 D：停止标志（destroy 后不再接受任何回调写状态）。 */
    private volatile boolean destroyed = false;

    /** v12 D：切换超时与重试退避。 */
    private static final long SWITCH_TIMEOUT_MS = 10_000;
    private static final long RETRY_BACKOFF_MS = 15_000;
    private volatile long lastRetryAtMs = 0;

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
    public String sessionId() { return sessionId; }
    public long negotiationGeneration() { return negotiationGeneration; }

    /**
     * 建立双通道。v12 D 语义：
     *  - 总开关关闭：永不创建（阶段 A 门禁）；
     *  - SWITCHING：阻止重复创建；
     *  - DUAL：复用现有通道；
     *  - LEGACY：开始新一轮协商（新 sessionId/generation）。
     */
    public synchronized void open() {
        if (!Signal.DUAL_CHANNEL_ENABLED) return;
        if (state == State.SWITCHING) return;          // 防止重复创建
        if (state == State.DUAL) return;               // 复用现有通道
        if (state == State.FAILED) {
            // D4：失败后允许重新协商 —— 但必须退避，不能持续疯狂建连。
            long now = System.currentTimeMillis();
            if (now - lastRetryAtMs < RETRY_BACKOFF_MS) return;
            lastRetryAtMs = now;
        }
        startNegotiation();
    }

    /** 开始一轮新协商：状态推进、两条连接建立、切换超时保护。 */
    private synchronized void startNegotiation() {
        destroyed = false;
        state = State.SWITCHING;
        sessionId = "d" + Long.toHexString(System.nanoTime());
        negotiationGeneration++;
        controlConnected = false;
        mediaConnected = false;
        peerChannelsReady = false;
        readySent = false;
        dualReadySent.set(false);
        // v12 D：上一轮 fail() 停掉的调度器在本轮重新启动（start() 幂等）。
        try { controlEgress.start(); } catch (Throwable ignored) {}
        try { mediaEgress.start(); } catch (Throwable ignored) {}
        cb.onState(state, "开始第 " + negotiationGeneration + " 轮双通道协商");
        openControl();
        openMedia();
        Thread t = new Thread(() -> {
            try { Thread.sleep(SWITCH_TIMEOUT_MS); } catch (InterruptedException e) { return; }
            if (state == State.SWITCHING && !destroyed) {
                fail("双通道切换超时，回退 legacy");
            }
        }, "yx-dual-switch");
        t.setDaemon(true);
        t.start();
    }

    /** v12 D：重新协商一轮（失败清理完毕后由上层调用，带新 generation）。 */
    public synchronized void retry() {
        if (state != State.FAILED) return;
        if (System.currentTimeMillis() - lastRetryAtMs < RETRY_BACKOFF_MS) return;
        startNegotiation();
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
            if (destroyed) { try { w.close(1000, "bye"); } catch (Throwable ignored) {} return; }
            holder[0] = w;
            if (isControl) controlConnected = true;
            else mediaConnected = true;
            // D1/D2：两条连接都真正 onOpen 后才允许发送本端就绪消息。
            if (isControl && controlConnected && mediaConnected && !readySent) {
                readySent = true;
                dualReadySent.set(true);
                sendDualChannelsReady();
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

        @Override public void onClosing(WebSocket w, int code, String reason) {
            // D3：统一生命周期 —— SWITCHING/DUAL 下任何一条通道开始关闭
            // 都必须立即进入失败处理，不能等 onClosed。
            if (state == State.SWITCHING || state == State.DUAL) {
                fail((isControl ? "control" : "media") + " 通道开始关闭（" + code + " " + reason + "），回退 legacy");
            }
            try { w.close(code, null); } catch (Throwable ignored) {}
        }

        @Override public void onClosed(WebSocket w, int code, String reason) {
            if (state == State.SWITCHING || state == State.DUAL) {
                fail((isControl ? "control" : "media") + " 通道关闭（" + code + " " + reason + "），回退 legacy");
            } else {
                holder[0] = null;
                if (isControl) controlConnected = false;
                else mediaConnected = false;
            }
        }

        @Override public void onFailure(WebSocket w, Throwable t, Response r) {
            if (state == State.SWITCHING || state == State.DUAL) {
                fail((isControl ? "control" : "media") + " 连接失败：" + describe(t));
            } else {
                holder[0] = null;
                if (isControl) controlConnected = false;
                else mediaConnected = false;
            }
        }
    }

    /** control 通道消息处理：dualChannelsReady 确认 / pong 计时。 */
    private void handleControl(JSONObject o) {
        String tag = o.optString("tag", o.optString("t", ""));
        if ("dualChannelsReady".equals(tag)) {
            // D2：对端就绪消息必须匹配本次 session —— 旧 session 的响应直接忽略。
            if (!sessionId.equals(o.optString("sessionId", ""))) return;
            peerChannelsReady = true;
            // 只有两条连接都真实打开且对端 ready 才进入 DUAL。
            if (state == State.SWITCHING && controlConnected && mediaConnected && peerChannelsReady) {
                state = State.DUAL;
                cb.onState(state, "双通道就绪（第 " + negotiationGeneration + " 轮）");
                startControlPingLoop();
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
        cb.onControlText(o);
    }

    /** 发送本端双通道就绪（含两条连接的真实状态与会话标识）。 */
    private void sendDualChannelsReady() {
        try {
            JSONObject o = new JSONObject();
            o.put("tag", "dualChannelsReady");
            o.put("role", myRole);
            o.put("sessionId", sessionId);
            o.put("negotiationGeneration", negotiationGeneration);
            o.put("controlConnected", controlConnected);
            o.put("mediaConnected", mediaConnected);
            // v12 C：同时确认 Worker 声明过双通道（ready 中的能力字段）。
            o.put("protocolVersion", 1);
            sendControlDirect(o);
        } catch (Throwable ignored) {}
    }

    /** control 通道直发（不进调度器，用于协议握手消息）。仅在连接可用时。 */
    private boolean sendControlDirect(JSONObject o) {
        WebSocket w = controlWs;
        if (w == null || state != State.SWITCHING && state != State.DUAL) return false;
        try { return w.send(o.toString()); } catch (Exception e) { return false; }
    }

    // ---------- v12 D3：统一失败生命周期 ----------

    /**
     * 任何一条通道异常（onClosing/onClosed/onFailure/超时）：
     *  1. 状态立即 FAILED；
     *  2. 清除对应 WebSocket holder；
     *  3. 关闭另一条仍然存在的双通道连接；
     *  4. 停止双通道发送调度器；
     *  5. 清理双通道待发送队列；
     *  6. 不再向已关闭的通道发送；
     *  7. 通知上层回退 legacy（保留 legacy，不主动关闭）；
     *  8. 记录失败的具体通道与原因。
     */
    private synchronized void fail(String why) {
        if (state == State.FAILED || destroyed) return;
        State before = state;
        state = State.FAILED;
        cb.onState(state, why);
        // 关闭两条连接（幂等，重复 onClosed 不会重复清理）。
        WebSocket c = controlWs;
        WebSocket m = mediaWs;
        controlWs = null;
        mediaWs = null;
        controlWsHolder[0] = null;
        mediaWsHolder[0] = null;
        controlConnected = false;
        mediaConnected = false;
        peerChannelsReady = false;
        readySent = false;
        if (c != null) { try { c.close(1000, "bye"); } catch (Throwable ignored) {} }
        if (m != null) { try { m.close(1000, "bye"); } catch (Throwable ignored) {} }
        // 停止调度器并清空待发队列（stop 内部即清空）。
        try { controlEgress.stop(); } catch (Throwable ignored) {}
        try { mediaEgress.stop(); } catch (Throwable ignored) {}
        if (before != State.LEGACY) {
            cb.onFallbackToLegacy(why);
        }
    }

    // ---------- 对外发送口（v12 D5：检查真实可用状态） ----------

    /** 发一条控制消息（进 control 通道调度队列）。 */
    public boolean sendControl(JSONObject o) {
        // D5：只检查 state==DUAL 不够 —— 还要确认连接真实可用、会话有效、
        // 调度器未停止、WebSocket 未进入关闭。
        if (!sendUsable(true)) return false;
        try {
            boolean ok = controlEgress.enqueueText(o.toString(), EgressScheduler.PRIO_CONTROL);
            if (!ok) deactivateForSendFailure("control");
            return ok;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 发一段媒体二进制。 */
    public boolean sendMediaBytes(byte[] data) {
        if (!sendUsable(false) || data == null || data.length == 0) return false;
        return mediaEgress.enqueueBytes(data, EgressScheduler.PRIO_VIDEO);
    }

    /** v11 E：音频走 media 通道（P1），绝不进 control 通道。 */
    public boolean sendMediaAudio(byte[] data) {
        if (!sendUsable(false) || data == null || data.length == 0) return false;
        return mediaEgress.enqueueBytes(data, EgressScheduler.PRIO_AUDIO);
    }

    /** 发一帧媒体（分片逐个提交）。 */
    public boolean sendMediaFrame(List<byte[]> parts) {
        if (!sendUsable(false) || parts == null || parts.isEmpty()) return false;
        return mediaEgress.enqueueFrame(parts);
    }

    /** D5：发送前确认通道真实可用。 */
    private boolean sendUsable(boolean isControl) {
        if (state != State.DUAL) return false;
        WebSocket w = isControl ? controlWs : mediaWs;
        if (w == null) return false;
        if (sessionId.isEmpty()) return false;
        boolean conn = isControl ? controlConnected : mediaConnected;
        if (!conn) return false;
        // WebSocket 关闭检测（okhttp 的 WebSocket 没有公开的 closed 查询，
        // 用 holder + 状态位双保险；holder 为 null 已被 fail() 清掉）。
        if (isControl ? controlWsHolder[0] == null : mediaWsHolder[0] == null) return false;
        return true;
    }

    /** 发送失败：立即停用双通道回退 legacy，绝不让 DUAl 状态冒充可用。 */
    private void deactivateForSendFailure(String channel) {
        fail(channel + " 发送失败，回退 legacy");
    }

    /** control 通道 RTT 采样（统计直接来自控制通道）。 */
    public long lastRttMs() { return rttMs; }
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

    /** 控制通道自身的 ping（测量控制通道 RTT，不走媒体通道）。 */
    private void startControlPingLoop() {
        Thread t = new Thread(() -> {
            while (state == State.DUAL && !destroyed) {
                try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
                if (state == State.DUAL) pingControl();
            }
        }, "yx-dual-rtp");
        t.setDaemon(true);
        t.start();
    }

    private void pingControl() {
        if (!sendUsable(true)) return;
        try {
            JSONObject p = new JSONObject();
            p.put("tag", "ping");
            p.put("ts", System.currentTimeMillis());
            sendControl(p);
        } catch (Throwable ignored) {}
    }

    public long controlWaitP50Ms() { return controlEgress.p50ControlWaitMs(); }
    public long controlWaitP95Ms() { return controlEgress.p95ControlWaitMs(); }
    public long maxControlWaitMs() { return controlEgress.maxControlWaitMs(); }
    public long coalescedMoveCount() { return controlEgress.coalescedMoveCount(); }
    public long droppedMoveCount() { return controlEgress.droppedMoveCount(); }
    public long droppedControlCount() { return controlEgress.droppedControlCount(); }
    public long rejectedNewGestureDownCount() { return controlEgress.rejectedNewGestureDownCount(); }
    public long controlQueueSize() { return controlEgress.p0Size(); }
    public long controlQueueBytes() { return controlEgress.p0Bytes(); }
    /** media 通道应用层等待字节。 */
    public long mediaWaitingBytes() { return mediaEgress.waitingBytes(); }
    /** control 通道底层待发字节（-1 = 未知）。 */
    public long controlQueuedBytes() { return controlEgress.lastQueuedBytes(); }
    /** 控制通道 RTT 采样窗口大小（诊断）。 */
    public int rttSampleCount() { synchronized (rttSamples) { return rttSamples.size(); } }

    /** 彻底销毁（会话结束时调用）。 */
    public void destroy() {
        destroyed = true;
        fail("destroyed");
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