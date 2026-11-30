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
    /** v14：握手未就绪时，hello 的定时重试间隔（同一 generation / 同一 nonce）。 */
    public static final long HELLO_RETRY_INTERVAL_MS = 900;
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
    private long sendCount;
    private long sendFailCount;
    private long unavailableCount;

    // ---------- v14 握手诊断（全部来自真实代码路径，不含任何凭据） ----------
    /** hello 成功交给连接的次数（不含失败）。 */
    private long helloSent;
    /** hello 发送尝试失败的次数。 */
    private long helloSendFail;
    /** 收到但校验失败的 hello 次数。 */
    private long helloRejected;
    /** 收到并通过校验的对端 hello 次数。 */
    private long helloReceived;
    /** 未就绪时定时重试发送 hello 的次数。 */
    private long helloRetry;
    /** 对端上线 / 对端 hello 变化触发的 hello 重同步次数。 */
    private long helloResync;
    /** ACK 成功发送次数。 */
    private long ackSent;
    /** 收到并通过校验的 ACK 次数。 */
    private long ackReceived;
    /** ACK 校验失败次数。 */
    private long ackRejected;
    /** 对端 control 上线事件次数。 */
    private long peerOnline;
    /** 对端 control 离线事件次数。 */
    private long peerOffline;
    /** 单轮握手超时次数。 */
    private long handshakeTimeout;
    /** 最近一次对端 hello 是否带来新的 peerNonce / peerGeneration。 */
    private boolean peerChanged;
    /** 最后一次握手事件的可读描述。 */
    private String lastHandshakeEvent = "未开始";
    /** 最近一次 WebSocket 关闭原因。 */
    private String lastCloseReason = "";
    /** 上一次 hello 成功发送的时间；-1 表示本轮还没发过。 */
    private long lastHelloSentAt = -1;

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

    /** 一行诊断：RTT、底层待发、调度等待、回退次数、Worker 版本、v14 握手统计。 */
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
            // v14：握手链路可观测字段（哪个方向的哪条消息丢失一眼可见）。
            appendHandshakeStatsLocked(sb);
            return sb.toString();
        }
    }

    /** 供诊断面板/对端上报复用的握手统计（不含 RTT 等传输指标）。 */
    public String handshakeLine() {
        synchronized (lock) {
            StringBuilder sb = new StringBuilder();
            appendHandshakeStatsLocked(sb);
            return sb.toString();
        }
    }

    private void appendHandshakeStatsLocked(StringBuilder sb) {
        sb.append("\n  gen=").append(generation)
          .append(" · peerGen=").append(handshake.peerGeneration())
          .append(" · Hello ").append(helloSent).append("/").append(helloReceived)
          .append(" · Retry ").append(helloRetry)
          .append(" · 重同步 ").append(helloResync)
          .append(" · ACK ").append(ackSent).append("/").append(ackReceived)
          .append(" · 拒绝 ").append(helloRejected + ackRejected)
          .append(" · peer在线").append(peerOnline).append("/离线").append(peerOffline)
          .append(" · 旧事件 ").append(staleEvents)
          .append(" · 超时 ").append(handshakeTimeout)
          .append(" · 对端变化 ").append(peerChanged ? "是" : "否")
          .append(" · 握手状态=").append(handshakeStateNameLocked())
          .append(" · 最近事件=").append(lastHandshakeEvent);
        if (!handshake.lastError().isEmpty()) {
            sb.append(" · 握手错误=").append(handshake.lastError());
        }
        if (!lastCloseReason.isEmpty()) {
            sb.append(" · 关闭原因=").append(lastCloseReason);
        }
        sb.append(" · 回退原因=").append(lastFallbackReason.isEmpty() ? "-" : lastFallbackReason);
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

    // ---------- v14 握手诊断访问器 ----------
    public long helloCount() { synchronized (lock) { return helloSent; } }
    public long helloReceivedCount() { synchronized (lock) { return helloReceived; } }
    public long helloRetryCount() { synchronized (lock) { return helloRetry; } }
    public long helloResyncCount() { synchronized (lock) { return helloResync; } }
    public long ackSentCount() { synchronized (lock) { return ackSent; } }
    public long ackReceivedCount() { synchronized (lock) { return ackReceived; } }
    public long ackRejectedCount() { synchronized (lock) { return ackRejected; } }
    public long helloRejectedCount() { synchronized (lock) { return helloRejected; } }
    public long peerOnlineCount() { synchronized (lock) { return peerOnline; } }
    public long peerOfflineCount() { synchronized (lock) { return peerOffline; } }
    public long handshakeTimeoutCount() { synchronized (lock) { return handshakeTimeout; } }
    public long generation() { synchronized (lock) { return generation; } }
    public long peerGeneration() { synchronized (lock) { return handshake.peerGeneration(); } }
    public boolean peerNonceChanged() { synchronized (lock) { return peerChanged; } }
    public String lastHandshakeEvent() { synchronized (lock) { return lastHandshakeEvent; } }
    public String lastCloseReason() { synchronized (lock) { return lastCloseReason; } }
    public String handshakeError() { synchronized (lock) { return handshake.lastError(); } }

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
            boolean helloRetryDue = false;
            long retryGen = -1;
            synchronized (lock) {
                if (!running) return;
                now = clock.getAsLong();
                if (supported) {
                    maybeOpenLocked(now);
                    ping = watchLocked(now);
                    if (ping != null) { pingGen = generation; lastPingAt = now; }
                    // 超时中止后 open 已经为 false，不会再往旧连接重发。
                    if (open && !handshake.ready() && helloRetryDueLocked(now)) {
                        helloRetryDue = true;
                        retryGen = generation;
                    }
                }
                try { lock.wait(200); } catch (InterruptedException e) { return; }
            }
            if (helloRetryDue) {
                sendCurrentHello(retryGen, "重试发送Hello", true, false);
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
        // 本轮开始的时间也作为 hello 的基准，避免打开连接后立刻再补发一次。
        lastHelloSentAt = now;
        lastHandshakeEvent = "正在握手";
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
                handshakeTimeout++;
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

    /** 未就绪时是否到了 hello 重试时间（同一 generation、同一 localNonce）。 */
    private boolean helloRetryDueLocked(long now) {
        return lastHelloSentAt >= 0 && now - lastHelloSentAt >= HELLO_RETRY_INTERVAL_MS;
    }

    private void abortAttemptLocked(long gen, String why) {
        if (gen != generation) return;
        boolean wasReady = handshake.ready();
        lastHandshakeEvent = why;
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
        synchronized (lock) {
            if (!running || gen != generation || !open) { staleEvents++; return; }
            lastInboundAt = clock.getAsLong();
        }
        if (!sendCurrentHello(gen, "发送Hello", false, false)) {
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
            String prevNonce;
            long prevGen;
            synchronized (lock) {
                if (!running || gen != generation || !open) { staleEvents++; return; }
                prevNonce = handshake.peerNonce();
                prevGen = handshake.peerGeneration();
            }
            String peerNonce = handshake.onHello(o, now);
            if (peerNonce == null) {
                synchronized (lock) {
                    helloRejected++;
                    lastHandshakeEvent = "对端Hello校验失败";
                }
                return;
            }
            JSONObject ack = handshake.ackFor(peerNonce, o.optLong("gen", -1));
            boolean ackOk;
            try { ackOk = link.send(gen, ack.toString()); } catch (Throwable t) { ackOk = false; }
            synchronized (lock) {
                if (ackOk) {
                    ackSent++;
                    lastHandshakeEvent = "收到对端Hello，已回ACK";
                }
            }
            if (!ackOk) {
                synchronized (lock) { abortAttemptLocked(gen, "握手确认发送失败"); }
                return;
            }
            boolean changed;
            synchronized (lock) {
                helloReceived++;
                long newGen = handshake.peerGeneration();
                String newNonce = handshake.peerNonce();
                changed = !newNonce.equals(prevNonce) || newGen != prevGen;
                peerChanged = changed;
            }
            // 对端身份（nonce / generation）发生变化，说明它换了一条连接：
            // 本端必须用当前 generation / nonce 重新发一次 hello，否则新对端
            // 等不到本端的 hello，握手会一直卡到超时。重复的同一 hello 不会触发。
            if (changed) sendCurrentHello(gen, "对端Hello变化，重发Hello", false, true);
            if (handshake.ready()) markReady();
            return;
        }
        if ("controlHelloAck".equals(tag)) {
            boolean ok;
            synchronized (lock) {
                if (!running || gen != generation || !open) { staleEvents++; return; }
                ok = handshake.onAck(o);
                if (ok) {
                    ackReceived++;
                    lastHandshakeEvent = "收到有效ACK";
                } else {
                    ackRejected++;
                    lastHandshakeEvent = "ACK校验失败";
                }
            }
            if (ok && handshake.ready()) markReady();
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
            // 严格校验通道：控制通道只处理 channel==control 的事件，
            // 绝不能把 legacy 的上下线当成 control 的连接状态。
            if (!"control".equals(o.optString("channel", ""))) return;
            boolean online = o.optBoolean("online", false);
            if (online) {
                synchronized (lock) {
                    if (!running || gen != generation || !open) { staleEvents++; return; }
                    peerOnline++;
                    lastHandshakeEvent = "对端上线";
                }
                // 无论本端是否 READY 都要重发一次当前有效的 hello：
                // 本端 WebSocket 仍然有效，不能为了重同步而重建连接。
                sendCurrentHello(gen, "对端上线，重发Hello", false, true);
                return;
            }
            boolean wasReady;
            synchronized (lock) {
                if (!running || gen != generation || !open) { staleEvents++; return; }
                peerOffline++;
                lastHandshakeEvent = "对端离线";
                wasReady = handshake.ready();
            }
            if (wasReady) {
                // 对端 control 明确离线：立即回退，不能继续把触控发给没有对端的连接。
                synchronized (lock) { abortAttemptLocked(gen, "对端控制通道离线"); }
            }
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
            lastCloseReason = why == null ? "控制连接断开" : why;
            lastHandshakeEvent = "连接关闭";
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

    /**
     * 用当前 generation / localNonce 发送本轮的 hello。
     *
     * v14 关键修复：本端已经 READY 也允许重发（对端重新上线 / 对端 hello 变化时），
     * 但只要 generation 变了或连接关了就不再发，旧连接不会污染新连接。
     *
     * @param retry true 表示定时重试，计入 helloRetry；否则计入重同步统计
     */
    private boolean sendCurrentHello(long gen, String event, boolean retry, boolean resync) {
        JSONObject hello;
        synchronized (lock) {
            if (!running || gen != generation || !open) return false;
            hello = handshake.hello();
        }
        boolean ok;
        try { ok = link.send(gen, hello.toString()); } catch (Throwable t) { ok = false; }
        synchronized (lock) {
            if (gen == generation && open) {
                if (ok) {
                    helloSent++;
                    lastHelloSentAt = clock.getAsLong();
                    lastHandshakeEvent = event;
                    if (retry) helloRetry++;
                    else if (resync) helloResync++;
                } else {
                    helloSendFail++;
                    lastHandshakeEvent = "Hello发送失败";
                }
            }
        }
        return ok;
    }

    private void markReady() {
        synchronized (lock) {
            if (!open || !handshake.ready()) return;
            backoffMs = BASE_BACKOFF_MS;
            stateReason = "控制通道就绪";
            lastHandshakeEvent = "握手完成READY";
            lock.notifyAll();
        }
    }

    private String handshakeStateNameLocked() {
        switch (handshake.state()) {
            case ControlHandshake.STATE_READY: return "READY";
            case ControlHandshake.STATE_HELLO_SENT: return "HELLO_SENT";
            case ControlHandshake.STATE_FAILED: return "FAILED";
            default: return "IDLE";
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
