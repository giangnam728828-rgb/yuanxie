package com.yuanxie;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;

/**
 * 独立触控通道（v13.1）：一条只承载触控与触控确认的 WebSocket。
 *
 * 设计边界（刻意做小）：
 * <ul>
 *   <li>只管 control 一条连接，不管理音视频，不做完整双通道状态机。</li>
 *   <li>视频、音频、原有协议全部继续走 legacy，本类完全不碰。</li>
 *   <li>不排队：只有「当前连接已就绪」时才发送；断线/重连期间直接返回 false，
 *       由调用方（Signal）继续走 legacy。绝不缓存旧手势、绝不在重连后补发。</li>
 *   <li>握手失败、无响应、触控确认超时都只影响本通道，不关闭 legacy。</li>
 * </ul>
 *
 * 线程模型：一个守护线程负责能力查询、建连、重连与超时检查；
 * okhttp 回调线程把文本交给 {@link Listener}（与 legacy 回调线程约定一致）。
 */
public final class ControlChannel {

    /** 连接就绪后多久收不到任何入站消息判定失效。 */
    public static final long LIVE_TIMEOUT_MS = 6000;
    /** touchDown 发出后多久收不到任何 touchAck 判定确认链路失效。 */
    public static final long ACK_TIMEOUT_MS = 3000;
    /** 控制通道自己的 ping 间隔（用来持续测 RTT 与保活）。 */
    public static final long PING_INTERVAL_MS = 2000;
    /** 能力查询失败后的重试间隔。 */
    static final long CAPS_RETRY_MS = 30000;
    private static final long BASE_BACKOFF_MS = 2000;
    private static final long MAX_BACKOFF_MS = 30000;
    private static final int MAX_SAMPLES = 60;

    /** Worker /capabilities 的结果。 */
    public static final class Caps {
        public final boolean dualChannel;
        public final int protocolVersion;
        public final String workerCommit;
        public final String error;

        public Caps(boolean dualChannel, int protocolVersion, String workerCommit, String error) {
            this.dualChannel = dualChannel;
            this.protocolVersion = protocolVersion;
            this.workerCommit = workerCommit == null ? "" : workerCommit;
            this.error = error == null ? "" : error;
        }
    }

    /** 单条物理连接。生产实现是 {@link RelayControlLink}，测试用假实现。 */
    public interface Link {
        /** 异步打开一条连接；结果通过 events 回调，generation 用于拒绝旧回调。 */
        void open(long generation, Events events);

        /** 只在 generation 仍是当前连接时发送；返回 false 表示没有真正交出去。 */
        boolean send(long generation, String text);

        /** 关闭当前连接（幂等）。 */
        void close();

        /** 底层待发字节；未知返回 -1。 */
        long queuedBytes();

        /** 同步查询 Worker 能力；失败返回带 error 的 Caps，绝不抛异常。 */
        Caps capabilities();
    }

    public interface Events {
        void onOpen(long generation);
        void onText(long generation, String text);
        void onClosed(long generation, String why);
    }

    /** 控制通道上收到的业务消息（触控、touchAck），交给统一分派入口。 */
    public interface Listener {
        void onMessage(JSONObject obj);

        /**
         * 控制通道从「就绪」变成不可用（断线 / 确认超时 / 无响应）。
         * 上层据此立即释放远端手势，避免断线后手指卡在屏幕上。
         * 只在确实就绪过之后回调，且不影响 legacy。
         */
        default void onUnavailable(String why) {}
    }

    private final String role;
    private final String room;
    private final Link link;
    private final Listener listener;
    private final ControlHandshake handshake;
    /** 时钟（毫秒）。生产用系统时间，测试可注入假时钟验证超时逻辑。 */
    private final java.util.function.LongSupplier clock;

    private final Object lock = new Object();
    private volatile boolean running;
    private Thread thread;

    private boolean supported;
    private boolean capsChecked;
    private Caps caps;
    private long capsRetryAt;

    private boolean open;
    private long generation;
    private long nextAttemptAt;
    private long backoffMs = BASE_BACKOFF_MS;

    private long lastInboundAt;
    private long lastPingAt;
    private long downSentAt = -1;
    private boolean downAcked;
    private String downGestureId = "";

    private String stateReason = "控制通道未启动";
    private String lastFallbackReason = "";
    private long fallbackCount;
    private long ackTimeoutCount;

    private long staleEvents;
    private long rejectedHello;
    private long sendCount;
    private long sendFailCount;
    private long unavailableCount;
    private long lastSendWaitMs = -1;
    private long maxSendWaitMs = -1;
    private final ArrayDeque<Long> sendWaits = new ArrayDeque<>();
    private final ArrayDeque<Long> rtts = new ArrayDeque<>();
    private long lastRttMs = -1;
    /** 待通知上层的「控制通道失效」原因；在锁外分发，避免回调重入死锁。 */
    private String pendingUnavailable = null;

    public ControlChannel(String role, String room, Link link, Listener listener) {
        this(role, room, link, listener, System::currentTimeMillis);
    }

    /** 测试专用：可注入时钟，验证握手/确认超时而不用真的等待。 */
    ControlChannel(String role, String room, Link link, Listener listener,
                   java.util.function.LongSupplier clock) {
        this.role = role == null ? "" : role;
        this.room = room == null ? "" : room;
        this.link = link;
        this.listener = listener;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.handshake = new ControlHandshake(this.role, this.room);
    }

    public void start() {
        synchronized (lock) {
            if (running) return;
            running = true;
            stateReason = "正在查询 Worker 能力";
            lock.notifyAll();
        }
        thread = new Thread(this::loop, "yx-control");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        synchronized (lock) {
            running = false;
            open = false;
            handshake.fail("已停止");
            lock.notifyAll();
        }
        try { link.close(); } catch (Throwable ignored) {}
    }

    /**
     * 尝试通过控制通道发送一条触控/确认消息。
     *
     * @return true 表示已经交给控制连接；false 表示当前不可用（含发送失败），
     *         调用方必须改走 legacy。绝不会两条通道同时发。
     */
    public boolean sendControlMessage(JSONObject o) {
        if (o == null) return false;
        long gen;
        long now = clock.getAsLong();
        synchronized (lock) {
            if (!usableLocked(now)) {
                unavailableCount++;
                return false;
            }
            gen = generation;
        }
        String s = o.toString();
        long t0 = System.nanoTime();
        boolean ok;
        try { ok = link.send(gen, s); } catch (Throwable t) { ok = false; }
        long waitMs = (System.nanoTime() - t0) / 1_000_000L;
        if (waitMs < 0) waitMs = 0;
        synchronized (lock) {
            noteSendWaitLocked(waitMs);
            if (!ok) {
                sendFailCount++;
                return false;
            }
            sendCount++;
            String type = o.optString("type", "");
            if ("touchDown".equals(type)) {
                downSentAt = now;
                downAcked = false;
                downGestureId = o.optString("gestureId", "");
            }
        }
        return true;
    }

    public boolean ready() {
        synchronized (lock) { return usableLocked(clock.getAsLong()); }
    }

    public boolean supportedByWorker() {
        synchronized (lock) { return supported; }
    }

    /** 诊断用的路径标签：CONTROL 或 LEGACY（附原因）。 */
    public String pathLabel() {
        synchronized (lock) {
            return usableLocked(clock.getAsLong()) ? "CONTROL" : "LEGACY";
        }
    }

    public String stateLabel() {
        synchronized (lock) {
            if (usableLocked(clock.getAsLong())) return "CONTROL";
            return "LEGACY（" + stateReason + "）";
        }
    }

    /** 一行诊断：RTT、底层待发、调度等待、回退次数、Worker 版本。 */
    public String detailLine() {
        synchronized (lock) {
            long qb = queuedBytesLocked();
            StringBuilder sb = new StringBuilder();
            sb.append(usableLocked(clock.getAsLong()) ? "CONTROL" : "LEGACY")
              .append(" · RTT ").append(fmt(lastRttMs))
              .append("（p50 ").append(fmt(percentileOf(rtts, 50)))
              .append("/p95 ").append(fmt(percentileOf(rtts, 95))).append("）")
              .append(" · 底层待发 ").append(qb >= 0 ? qb + "B" : "未知")
              .append(" · 调度等 ").append(fmt(percentileOf(sendWaits, 50)))
              .append("（p95 ").append(fmt(percentileOf(sendWaits, 95)))
              .append("/最大 ").append(fmt(maxSendWaitMs)).append("）")
              .append(" · 已发 ").append(sendCount)
              .append(" · 失败 ").append(sendFailCount)
              .append(" · 回退 ").append(fallbackCount)
              .append(" · 确认超时 ").append(ackTimeoutCount)
              .append(" · Worker ").append(shortCommit(caps == null ? "" : caps.workerCommit))
              .append(" · ").append(stateReason);
            return sb.toString();
        }
    }

    public long rttP50Ms() { synchronized (lock) { return percentileOf(rtts, 50); } }
    public long rttP95Ms() { synchronized (lock) { return percentileOf(rtts, 95); } }
    public long lastRttMs() { synchronized (lock) { return lastRttMs; } }
    public long fallbackCount() { synchronized (lock) { return fallbackCount; } }
    public long ackTimeoutCount() { synchronized (lock) { return ackTimeoutCount; } }
    public long staleEventCount() { synchronized (lock) { return staleEvents; } }
    public long sendCount() { synchronized (lock) { return sendCount; } }
    public long sendFailCount() { synchronized (lock) { return sendFailCount; } }
    public long unavailableCount() { synchronized (lock) { return unavailableCount; } }
    public long sendWaitP50Ms() { synchronized (lock) { return percentileOf(sendWaits, 50); } }
    public long sendWaitP95Ms() { synchronized (lock) { return percentileOf(sendWaits, 95); } }
    public long queuedBytes() { synchronized (lock) { return queuedBytesLocked(); } }
    public String workerCommit() { synchronized (lock) { return caps == null ? "" : caps.workerCommit; } }
    public String lastReason() { synchronized (lock) { return stateReason; } }
    public String lastFallbackReason() { synchronized (lock) { return lastFallbackReason; } }

    // ---------- 内部 ----------

    private boolean usableLocked(long now) {
        return running && supported && open && handshake.ready()
                && now - lastInboundAt <= LIVE_TIMEOUT_MS;
    }

    private long queuedBytesLocked() {
        try { return link.queuedBytes(); } catch (Throwable t) { return -1; }
    }

    private void loop() {
        while (true) {
            synchronized (lock) {
                if (!running) return;
            }

            long now = clock.getAsLong();
            boolean fetchCaps = false;
            synchronized (lock) {
                if (!capsChecked && now >= capsRetryAt) fetchCaps = true;
            }
            if (fetchCaps) {
                Caps c = null;
                try { c = link.capabilities(); } catch (Throwable ignored) {}
                synchronized (lock) {
                    if (!running) return;
                    caps = c;
                    capsChecked = true;
                    if (c != null && c.dualChannel
                            && c.protocolVersion == ControlHandshake.PROTOCOL_VERSION
                            && commitConfirmed(c.workerCommit)) {
                        supported = true;
                        stateReason = "等待控制连接";
                    } else {
                        supported = false;
                        stateReason = describeUnsupported(c);
                        // Worker 可能是旧版：保持纯 Legacy，30 秒后重新确认一次
                        capsChecked = false;
                        capsRetryAt = clock.getAsLong() + CAPS_RETRY_MS;
                    }
                }
            }

            JSONObject ping = null;
            long pingGen = -1;
            synchronized (lock) {
                if (!running) return;
                now = clock.getAsLong();
                if (supported) {
                    maybeOpenLocked(now);
                    ping = watchLocked(now);
                    if (ping != null) { pingGen = generation; lastPingAt = now; }
                }
                try { lock.wait(200); } catch (InterruptedException e) { return; }
            }
            if (ping != null) {
                try { link.send(pingGen, ping.toString()); } catch (Throwable ignored) {}
            }
            notifyUnavailableIfAny();
        }
    }

    /** 把「从就绪变成不可用」通知给上层；一次失效只通知一次。 */
    private void notifyUnavailableIfAny() {
        String why;
        synchronized (lock) {
            why = pendingUnavailable;
            pendingUnavailable = null;
        }
        if (why == null) return;
        Listener l = listener;
        if (l != null) {
            try { l.onUnavailable(why); } catch (Throwable ignored) {}
        }
    }

    private void maybeOpenLocked(long now) {
        if (open || now < nextAttemptAt) return;
        open = true;
        generation++;
        lastInboundAt = now;
        lastPingAt = now;
        downSentAt = -1;
        downAcked = false;
        downGestureId = "";
        handshake.begin(generation, now);
        long gen = generation;
        try {
            link.open(gen, new EventsImpl(gen));
            stateReason = "正在握手";
        } catch (Throwable t) {
            abortAttemptLocked(gen, "建立控制连接失败");
        }
    }

    /** 返回要发的 ping（若有）；超时则中止本轮。 */
    private JSONObject watchLocked(long now) {
        if (!open) return null;
        if (!handshake.ready()) {
            if (handshake.timedOut(now)) {
                abortAttemptLocked(generation, "控制握手超时");
            }
            return null;
        }
        if (now - lastInboundAt > LIVE_TIMEOUT_MS) {
            abortAttemptLocked(generation, "控制通道无响应");
            return null;
        }
        if (downSentAt > 0 && !downAcked && now - downSentAt > ACK_TIMEOUT_MS) {
            ackTimeoutCount++;
            abortAttemptLocked(generation, "触控确认超时");
            return null;
        }
        if (now - lastPingAt >= PING_INTERVAL_MS) {
            JSONObject p = new JSONObject();
            try {
                p.put("tag", "ping");
                p.put("t", "ping");
                p.put("channel", "control");
                p.put("ts", now);
            } catch (Throwable ignored) {}
            return p;
        }
        return null;
    }

    private void abortAttemptLocked(long gen, String why) {
        if (gen != generation) return;
        boolean wasReady = handshake.ready();
        if (wasReady) {
            fallbackCount++;
            lastFallbackReason = why;
            pendingUnavailable = why;
        }
        handshake.fail(why);
        open = false;
        stateReason = wasReady ? ("已回退 LEGACY：" + why) : why;
        nextAttemptAt = clock.getAsLong() + backoffMs;
        backoffMs = Math.min(MAX_BACKOFF_MS, backoffMs * 2);
        try { link.close(); } catch (Throwable ignored) {}
        lock.notifyAll();
    }

    private void onLinkOpen(long gen) {
        JSONObject hello;
        synchronized (lock) {
            if (!running || gen != generation || !open) { staleEvents++; return; }
            lastInboundAt = clock.getAsLong();
            hello = handshake.hello();
        }
        if (!link.send(gen, hello.toString())) {
            synchronized (lock) { abortAttemptLocked(gen, "握手消息发送失败"); }
        }
    }

    private void onLinkText(long gen, String text) {
        JSONObject o;
        try { o = new JSONObject(text); } catch (Throwable t) { return; }
        String tag = o.optString("tag", o.optString("t", ""));
        long now = clock.getAsLong();

        synchronized (lock) {
            if (!running || gen != generation || !open) { staleEvents++; return; }
            lastInboundAt = now;
        }

        if ("controlHello".equals(tag)) {
            String peerNonce = handshake.onHello(o, now);
            if (peerNonce == null) {
                synchronized (lock) { rejectedHello++; }
                return;
            }
            JSONObject ack = handshake.ackFor(peerNonce, o.optLong("gen", -1));
            if (!link.send(gen, ack.toString())) {
                synchronized (lock) { abortAttemptLocked(gen, "握手确认发送失败"); }
                return;
            }
            if (handshake.ready()) markReady();
            return;
        }
        if ("controlHelloAck".equals(tag)) {
            if (handshake.onAck(o) && handshake.ready()) markReady();
            return;
        }
        if ("controlReject".equals(tag)) {
            synchronized (lock) {
                abortAttemptLocked(gen, "对端拒绝控制通道：" + o.optString("reason", ""));
            }
            return;
        }
        if ("ping".equals(tag)) {
            JSONObject pong = new JSONObject();
            try {
                pong.put("tag", "pong");
                pong.put("t", "pong");
                pong.put("channel", "control");
                pong.put("ts", o.optLong("ts", 0));
            } catch (Throwable ignored) {}
            link.send(gen, pong.toString());
            return;
        }
        if ("pong".equals(tag)) {
            long ts = o.optLong("ts", 0);
            if (ts > 0) {
                long rtt = now - ts;
                if (rtt >= 0 && rtt < 60_000) {
                    synchronized (lock) {
                        lastRttMs = rtt;
                        addSample(rtts, rtt);
                    }
                }
            }
            return;
        }
        // Worker 的 ready / peer 只是「这条 socket 连上了」，不代表对端握手完成；
        // 控制通道的可用性以双向握手为唯一权威，不能据此切换路径，
        // 否则 control 断开会被界面误判成「对方离线」。
        if ("ready".equals(tag)) return;
        if ("peer".equals(tag)) {
            // 对端 control 刚上线时，本端之前发的 hello 会被 Worker 丢掉（没有对端）。
            // 这里补发一次 hello，让「先打开的一端」不用等握手超时重连，两端都能立即完成。
            boolean online = o.optBoolean("online", false);
            boolean controlChannel = !"legacy".equals(o.optString("channel", "control"));
            if (online && controlChannel) resendHello(gen);
            return;
        }

        if ("touchAck".equals(tag)) {
            synchronized (lock) {
                String gid = o.optString("gestureId", "");
                if (downGestureId.isEmpty() || downGestureId.equals(gid)) downAcked = true;
            }
        }

        Listener l = listener;
        if (l != null) {
            try { l.onMessage(o); } catch (Throwable ignored) {}
        }
    }

    private void onLinkClosed(long gen, String why) {
        synchronized (lock) {
            if (gen != generation || !open) { staleEvents++; return; }
            boolean wasReady = handshake.ready();
            if (wasReady) {
                fallbackCount++;
                lastFallbackReason = why == null ? "控制连接断开" : why;
                pendingUnavailable = lastFallbackReason;
            }
            handshake.fail(why == null ? "控制连接断开" : why);
            open = false;
            stateReason = wasReady
                    ? ("已回退 LEGACY：" + lastFallbackReason)
                    : ("控制连接断开：" + (why == null ? "" : why));
            nextAttemptAt = clock.getAsLong() + backoffMs;
            backoffMs = Math.min(MAX_BACKOFF_MS, backoffMs * 2);
            try { link.close(); } catch (Throwable ignored) {}
            lock.notifyAll();
        }
    }

    /** 对端 control 上线时补发 hello（只在尚未就绪时补，避免无谓流量）。 */
    private void resendHello(long gen) {
        JSONObject hello;
        synchronized (lock) {
            if (!running || gen != generation || !open || handshake.ready()) return;
            hello = handshake.hello();
        }
        link.send(gen, hello.toString());
    }

    private void markReady() {
        synchronized (lock) {
            if (!open || !handshake.ready()) return;
            backoffMs = BASE_BACKOFF_MS;
            stateReason = "控制通道就绪";
            lock.notifyAll();
        }
    }

    private void noteSendWaitLocked(long ms) {
        lastSendWaitMs = ms;
        if (ms > maxSendWaitMs) maxSendWaitMs = ms;
        addSample(sendWaits, ms);
    }

    private static void addSample(ArrayDeque<Long> q, long v) {
        q.addLast(v);
        while (q.size() > MAX_SAMPLES) q.pollFirst();
    }

    private static long percentileOf(ArrayDeque<Long> q, double p) {
        if (q.isEmpty()) return -1;
        ArrayList<Long> sorted = new ArrayList<>(q);
        Collections.sort(sorted);
        int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        if (idx < 0) idx = 0;
        if (idx >= sorted.size()) idx = sorted.size() - 1;
        return sorted.get(idx);
    }

    private static String fmt(long v) { return v >= 0 ? v + "ms" : "-"; }

    private static String shortCommit(String c) {
        if (c == null || c.isEmpty()) return "未知";
        return c.length() > 8 ? c.substring(0, 8) : c;
    }

    /** workerCommit 必须能确认实际部署版本（占位值不算）。 */
    static boolean commitConfirmed(String commit) {
        if (commit == null) return false;
        String c = commit.trim();
        if (c.isEmpty()) return false;
        if ("unknown".equalsIgnoreCase(c) || "dev".equalsIgnoreCase(c)) return false;
        return c.length() >= 7;
    }

    static String describeUnsupported(Caps c) {
        if (c == null) return "查不到 Worker 能力";
        if (!c.error.isEmpty()) return "Worker 能力查询失败：" + c.error;
        if (!c.dualChannel) return "Worker 未声明 dualChannel";
        if (c.protocolVersion != ControlHandshake.PROTOCOL_VERSION) {
            return "Worker 协议版本不支持：" + c.protocolVersion;
        }
        if (!commitConfirmed(c.workerCommit)) return "Worker 版本无法确认：" + c.workerCommit;
        return "Worker 不支持独立控制通道";
    }

    private final class EventsImpl implements Events {
        private final long gen;

        EventsImpl(long gen) { this.gen = gen; }

        @Override public void onOpen(long generation) {
            if (generation != gen) return;
            onLinkOpen(generation);
        }

        @Override public void onText(long generation, String text) {
            if (generation != gen) {
                synchronized (lock) { staleEvents++; }
                return;
            }
            onLinkText(generation, text);
        }

        @Override public void onClosed(long generation, String why) {
            if (generation != gen) {
                synchronized (lock) { staleEvents++; }
                return;
            }
            onLinkClosed(generation, why);
        }
    }
}
