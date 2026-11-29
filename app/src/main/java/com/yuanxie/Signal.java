package com.yuanxie;

import org.json.JSONObject;

/**
 * 房间通道：走 Cloudflare Worker 中继（WebSocket）。
 *
 * 连接：wss://<worker>/<房间号>?role=host|guest
 * 收文本 = 控制消息（JSON），收二进制 = 一帧画面。
 */
public class Signal {

    /**
     * v12 阶段 A：双通道总开关。
     *
     * v11 的双通道切换未经真实双机验证即随 APK 发布，导致连接状态
     * 不一致、半切换、失效通道继续发送等问题。v12 初始版本必须关闭
     * 双通道自动启用，恢复稳定的 Legacy-only 对照版本；待阶段 C/D/G
     * 全部通过后再开启。
     *
     * 关闭时：不创建 control/media WebSocket、不发 dualChannelReady、
     * 原有控制/音视频全部走 legacy 通道。
     */
    public static volatile boolean DUAL_CHANNEL_ENABLED = false;

    /** v12 G：仅测试使用 —— 双通道状态机测试需要临时开启总开关。 */
    static void setDualChannelEnabledForTest(boolean enabled) {
        DUAL_CHANNEL_ENABLED = enabled;
    }

    public interface Listener {
        void onOpen();
        void onMessage(JSONObject obj);
        void onClosed(String why);
    }

    /**
     * 二进制包的接收方。画面和三种声音都在这里分开。
     *
     * 以前是写死交给 RemoteSession，但被帮助方那边根本没有 RemoteSession，
     * 对方说话的声音就永远没人接。现在谁建的 Signal 谁注册接收方。
     */
    public interface Sink {
        /** 一帧画面。meta 里带 M=[真实宽,真实高]/A */
        void onVideo(JSONObject meta, byte[] jpg);

        /** 一段声音。kind 见 {@link Frames}：1 系统声音 / 2 被帮助方麦克风 / 3 协助方麦克风 */
        void onAudio(int kind, byte[] pcm, int rate, int channels);

        /**
         * 一段声音，带编码格式（H3）。
         * format 为 null 或未知时按 PCM16 处理（旧客户端默认行为）。
         */
        default void onAudio(int kind, byte[] pcm, int rate, int channels, String format) {
            onAudio(kind, pcm, rate, channels);
        }
    }

    private final String room;
    private final String myRole;
    private final String relayBase;
    private final Listener listener;
    private final okhttp3.OkHttpClient client;
    /** 二进制数据（画面/声音）的接收方，可以是 null（走老路径） */
    private volatile Sink sink;

    /** 只用来查网络状态（走没走 VPN），持 Application Context 不泄漏 */
    private final android.content.Context ctx;
    private volatile okhttp3.WebSocket ws;
    private volatile boolean running;
    /**
     * v11 阶段 E：双通道承载。为 null 或未就绪时全部走 legacy 单通道；
     * 就绪（State.DUAL）后控制消息走 control 通道，媒体走 media 通道，
     * 绝不互相串流，也绝不隐式回退。
     */
    private volatile DualChannels dual;
    /**
     * v9 阶段 B：中继统一发送调度器（P0 控制 / P1 音频 / P2 视频分片）。
     * 连上之前攒下的消息也在它的队列里（不再另设 pending 队列），
     * onOpen 时由调度器在传输就绪后自行发出。
     * 直连路径不经过它 —— DirectLink 自带同语义的优先级队列（见 B4）。
     */
    private final EgressScheduler egress;

    public Signal(android.content.Context ctx, String room, String role,
                  String relayBase, Listener listener) {
        this.ctx = ctx == null ? null : ctx.getApplicationContext();
        this.room = room == null ? "" : room.trim().toLowerCase();
        this.myRole = role;
        this.relayBase = relayBase == null ? "" : relayBase;
        this.listener = listener;
        this.client = new okhttp3.OkHttpClient.Builder()
                .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                .pingInterval(15, java.util.concurrent.TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
        // 调度器的出口只写当前这条中继 WebSocket；直连时 send() 根本不走调度器。
        this.egress = new EgressScheduler(new EgressScheduler.Sink() {
            @Override public boolean sendText(String s) {
                okhttp3.WebSocket w = ws;
                if (w == null) return false;
                try { return w.send(s); } catch (Exception e) { return false; }
            }

            @Override public boolean sendBytes(byte[] b) {
                okhttp3.WebSocket w = ws;
                if (w == null || b == null) return false;
                try { return w.send(okio.ByteString.of(b)); } catch (Exception e) { return false; }
            }

            @Override public long queuedBytes() {
                okhttp3.WebSocket w = ws;
                if (w == null || connectedAt <= 0) return -1L;
                try { return w.queueSize(); } catch (Throwable t) { return -1L; }
            }

            @Override public boolean connected() {
                return ws != null && connectedAt > 0;
            }
        });
        this.egress.start();
    }

    /** 注册二进制数据的接收方。 */
    public void setSink(Sink s) { this.sink = s; }

    /** v11 E：绑定双通道承载；null = 卸载，全部回到 legacy。 */
    public void setDualChannels(DualChannels d) { this.dual = d; }

    /** v11 E：当前是否走双通道（control/media 独立传输）。 */
    public boolean isDualChannel() {
        DualChannels d = dual;
        return d != null && d.state() == DualChannels.State.DUAL;
    }

    /**
     * v11 E：双通道的 control 通道收到文本时，复用 legacy 通路的完整处理
     * （ping/pong 计时、setMeta、listener.onMessage）。
     */
    public void relayText(JSONObject o) {
        try {
            detectEnd(o);
            if (listener != null) listener.onMessage(o);
        } catch (Throwable ignored) {}
    }

    /**
     * v11 E：双通道的 media 通道收到二进制时，复用 legacy 通路的完整解析
     * （JSON 头 + 画面/声音分派）。
     */
    public void relayBinary(byte[] buf) {
        try { handleBinary(buf); } catch (Throwable ignored) {}
    }

    private String url() {
        String base = relayBase.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + "/" + room + "?role=" + myRole;
    }

    public void start() {
        // 直连模式：完全不经过中继，两台手机点对点
        if (direct) {
            running = true;
            startDirect();
            startPingLoop();
            return;
        }
        if (relayBase.isEmpty() || !relayBase.startsWith("ws")) {
            if (listener != null) listener.onClosed("还没配置中继地址");
            return;
        }
        running = true;
        connect();
        startWatchdog();
        pingPeer();
        startPingLoop();
    }

    /** 定期 ping/pong 测 RTT；路径选择必须看实测值，不能只看"是否连上"。 */
    private void startPingLoop() {
        Thread t = new Thread(() -> {
            while (running) {
                try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
                if (!running || !connected()) continue;
                try {
                    JSONObject p = new JSONObject();
                    p.put("ts", System.currentTimeMillis());
                    sendTag("ping", p);
                } catch (Throwable ignored) {}
            }
        }, "yx-signal-ping");
        t.setDaemon(true);
        t.start();
    }

    // ---------- 直连模式 ----------

    /** 直连相关状态。direct=false 时全部忽略，行为与原来完全一致。 */
    private volatile boolean direct;
    private volatile boolean directHost;
    private volatile String directAddr = "";
    private volatile int directPort = DirectLink.DEFAULT_PORT;
    private volatile String directCode = "";
    private volatile DirectLink link;

    /** 本机作为被连接方，监听端口等对方连进来（被帮助方用）。 */
    public void useDirectListen(int port, String code) {
        direct = true;
        directHost = true;
        directPort = port <= 0 ? DirectLink.DEFAULT_PORT : port;
        directCode = code == null ? "" : code;
    }

    /** 主动连对方地址（协助方用）。 */
    public void useDirectConnect(String addr, int port, String code) {
        direct = true;
        directHost = false;
        directAddr = addr == null ? "" : addr.trim();
        directPort = port <= 0 ? DirectLink.DEFAULT_PORT : port;
        directCode = code == null ? "" : code;
    }

    public boolean isDirect() { return direct; }

    public long lastRttMs() { return lastRttMs; }

    public long failedSends() {
        DirectLink d = link;
        return failedSends.get() + (d == null ? 0 : d.failedSends());
    }

    public long rejectedBytes() {
        DirectLink d = link;
        return rejectedBytes.get() + (d == null ? 0 : d.rejectedBytes());
    }

    private static boolean isTouchEvent(JSONObject o) {
        String tag = o.optString("tag", o.optString("t", ""));
        if (!("cmd".equals(tag) || "tapScreen".equals(tag))) return false;
        return o.has("type") && o.optString("type", "").startsWith("touch");
    }

    /** 调度器里等待发出的应用层字节（控制 + 音频 + 视频）。 */
    private long egressWaitingBytes() {
        try { return egress.waitingBytes(); } catch (Throwable t) { return 0; }
    }

    /**
     * 直连的收发走 DirectLink，但对上层完全透明：
     * 收到的文本/二进制照样交给同一个回调，发送照样返回「是否堵住」。
     */
    private void startDirect() {
        attemptAt = System.currentTimeMillis();
        DirectLink l = new DirectLink(directHost, directAddr, directPort, directCode,
                new DirectLink.Callback() {
                    @Override public void onOpen() {
                        retry = 0;
                        connectedAt = System.currentTimeMillis();
                        lastRecvAt = connectedAt;
                        if (listener != null) listener.onOpen();
                    }

                    @Override public void onText(String s) {
                        lastRecvAt = System.currentTimeMillis();
                        try {
                            JSONObject o = new JSONObject(s);
                            detectEnd(o);
                            if (listener != null) listener.onMessage(o);
                        } catch (Throwable ignored) {}
                    }

                    @Override public void onBinary(byte[] b) {
                        lastRecvAt = System.currentTimeMillis();
                        try { handleBinary(b); } catch (Throwable ignored) {}
                    }

                    @Override public void onClosed(String why) {
                        connectedAt = 0;
                        if (!running) return;
                        if (listener != null) listener.onClosed(why);
                    }
                });
        link = l;
        l.start();
    }

    /**
     * 看门狗：长时间收不到任何数据就主动重连。
     * 中继休眠、网络抖动之后，连接可能"假活"——看着没断，其实收不到东西。
     */
    /** 连接建立后检测对端是否回应，避免「 handshake 成功但消息被_Durable Object_延误 」 */
    private void pingPeer() {
        okhttp3.WebSocket w = ws;
        if (w == null) return;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(10000);
                if (!running) return;
                if (lastRecvAt == 0 && connectedAt > 0
                        && System.currentTimeMillis() - connectedAt > 10000) {
                    // 10 秒了还没收到任何数据，主动发消息测试（走 P0 调度器）
                    sendTag("ping", new JSONObject());
                }
            } catch (Throwable ignored) {}
        });
        t.setDaemon(true);
        t.start();
    }

    private void startWatchdog() {
        Thread t = new Thread(() -> {
            while (running) {
                try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
                if (!running) return;
                okhttp3.WebSocket w = ws;
                if (w == null) continue;
                long now = System.currentTimeMillis();

                // 判据分三段，各自用正确的时间基准：
                //   1) 还没握手成功 → 从 attemptAt 算，给 20 秒
                //   2) 握上了但没数据 → 从 connectedAt 算，给 45 秒
                //   3) 平时 → 距上次收到数据超过 20 秒判假死
                // 历史坑：这三段以前共用了 connectedAt，而它在握手成功前恒为 0，
                // 于是 now-0 永远大于阈值，新连接还没握手就被自己杀掉，
                // 表现为一直显示「连不上中继，正在重试…」且永远好不了。
                // 情况一：还没握手成功。用「本次尝试」的起点来算超时。
                // 以前这里用 connectedAt，而它握手成功前一直是 0，导致
                // now - 0 恒大于 45 秒 —— 新连接刚建好就被自己杀掉。
                if (connectedAt == 0) {
                    // 给 30 秒：okhttp 的 connectTimeout 是 20 秒且带真实原因，
                    // 让它的错误先报出来；这里只是兜底，防止 onFailure 始终不回调。
                    if (now - attemptAt < 30000) continue;
                    reportFailure("连接中继超时" + (lastWhy.isEmpty() ? "" : "：" + lastWhy));
                    try { w.cancel(); } catch (Exception ignored) {}
                    ws = null;
                    reconnectLater();
                    continue;
                }

                if (lastRecvAt == 0) {
                    // 握手成功了但一条数据都没来：从握手成功时刻算，给 45 秒
                    if (now - connectedAt < 45000) continue;
                    if (listener != null) listener.onClosed("已连上中继，但一直没收到回应，正在重试…");
                    try { w.cancel(); } catch (Exception ignored) {}
                    ws = null;
                    reconnectLater();
                    continue;
                }

                // 情况三：连上了、也收到过数据，只是暂时没人说话。
                // 这里以前是「20 秒没收到东西就重连」——这是错的：
                // 房间里只有自己一个人时，本来就没有任何数据下行，
                // 于是一条完全健康的连接每 20 秒就被自己掐断一次；
                // 再叠加 connectedAt 不重置的旧问题，就会卡死在重连循环里。
                // 真正的假死检测交给 OkHttp 的 pingInterval(15s)：
                // 它靠 PING/PONG 帧判断，收不到 PONG 会自己触发 onFailure，
                // 比按「有没有业务数据」猜要可靠得多。所以这里不再主动掐。
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void connect() {
        if (!running) return;
        // 建新连接前先收掉旧的，否则会同时存在两条连接互相抢消息
        okhttp3.WebSocket old = ws;
        if (old != null) {
            ws = null;
            try { old.cancel(); } catch (Exception ignored) {}
        }
        lastRecvAt = 0;
        // 关键：必须把 connectedAt 清零、把 attemptAt 设成本次尝试的时刻。
        // 之前不清零，重连时看门狗拿旧的 connectedAt 一算就判定「超时」，
        // 新连接在握手完成前就被杀掉，形成永远连不上的死循环。
        connectedAt = 0;
        attemptAt = System.currentTimeMillis();
        lastWhy = "";
        okhttp3.Request req = new okhttp3.Request.Builder().url(url()).build();
        ws = client.newWebSocket(req, new okhttp3.WebSocketListener() {
            @Override public void onOpen(okhttp3.WebSocket w, okhttp3.Response r) {
                retry = 0;
                connectedAt = System.currentTimeMillis();
                // 传输就绪：调度器把连上之前攒下的控制消息发出去。
                egress.onTransportReady();
                if (listener != null) listener.onOpen();
            }

            @Override public void onMessage(okhttp3.WebSocket w, String text) {
                lastRecvAt = System.currentTimeMillis();
                try {
                    JSONObject o = new JSONObject(text);
                    detectEnd(o);
                    if (listener != null) listener.onMessage(o);
                } catch (Exception ignored) {}
            }

            @Override public void onMessage(okhttp3.WebSocket w, okio.ByteString bytes) {
                lastRecvAt = System.currentTimeMillis();
                try { handleBinary(bytes.toByteArray()); } catch (Exception ignored) {}
            }

            @Override public void onFailure(okhttp3.WebSocket w, Throwable t, okhttp3.Response r) {
                if (running && ws == w) {
                    // 把真实原因报出来，否则出问题只能看到一句笼统的"连接断开"
                    String why = describe(t, r);
                    lastWhy = why;
                    // 必须清空 ws：否则看门狗还会盯着这条已死的连接，
                    // 过一会儿用一句笼统的「连不上中继」把真实原因覆盖掉
                    ws = null;
                    reportFailure(why);
                    reconnectLater();
                }
            }

            /**
             * 对方主动关闭时要在这里把关闭握手走完。
             *
             * okhttp 收到对方的关闭帧只会回调 onClosing，不会自己完成握手：
             * 不在 onClosing 里调 close()，连接就永远卡在半死状态 ——
             * onClosed 不来、ws 也不清空，界面一直显示旧的「已连接」；
             * 等 15 秒心跳超时被动重连时，新连接又反过来把正在传画面的那条顶掉，
             * 如此反复，画面就是被这么打断的。
             */
            @Override public void onClosing(okhttp3.WebSocket w, int code, String reason) {
                if (running && ws == w) {
                    closingCode = code;
                    closingReason = reason == null ? "" : reason;
                }
                try { w.close(1000, null); } catch (Throwable ignored) {}
            }

            @Override public void onClosed(okhttp3.WebSocket w, int code, String reason) {
                if (!running || ws != w) return;
                ws = null;
                // 优先用 onClosing 记下的真实原因（例如 4001 replaced），
                // 因为完成握手后 okhttp 回调过来的是 1000
                int c = closingCode >= 0 ? closingCode : code;
                String rs = closingCode >= 0 ? closingReason : reason;
                closingCode = -1;
                closingReason = "";
                reportFailure("中继关闭了连接（" + c + (rs == null || rs.isEmpty() ? "" : " " + rs)
                        + "），正在重连…");
                reconnectLater();
            }
        });
    }

    /** 供外部（自检）复用的原因翻译。 */
    public static String describeThrowable(Throwable t) {
        String cls = t == null ? "" : t.getClass().getSimpleName();
        String msg = t == null ? "" : String.valueOf(t.getMessage());
        if (cls.contains("UnknownHost")) return "解析不了域名，检查手机网络或 DNS";
        if (cls.contains("SSL") || cls.contains("Handshake") || msg.contains("Certificate"))
            return "安全连接失败，网络可能被拦截";
        if (cls.contains("Timeout") || msg.contains("timed out")) return "连接超时，网络太慢或被拦";
        if (cls.contains("Connect") || cls.contains("Socket")) return "无法建立连接，检查网络";
        return cls + "：" + msg;
    }

    /** 去掉协议和路径，取出中继的域名。 */
    private String host() {
        try {
            String b = relayBase.trim();
            int i = b.indexOf("://");
            if (i > 0) b = b.substring(i + 3);
            int j = b.indexOf('/');
            if (j > 0) b = b.substring(0, j);
            int k = b.indexOf(':');
            if (k > 0) b = b.substring(0, k);
            return b;
        } catch (Throwable t) {
            return relayBase;
        }
    }

    /**
     * 连不上时补一句关键信息：网络走没走 VPN、域名解析到了什么 IP。
     *
     * 为什么需要：国内直连 workers.dev 是被拦的，如果 VPN 开了「分应用代理」
     * 却没把本应用勾上，本应用的流量就绕过了 VPN 直连出去，必然连不上；
     * 而浏览器往往是走 VPN 的，于是用户会觉得「我 VPN 明明是好的」。
     * 把这两项直接打出来，用户一眼就能看出问题在哪，不用猜。
     */
    private String netHint() {
        StringBuilder sb = new StringBuilder();
        if (ctx != null) {
            try {
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                        ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
                android.net.NetworkCapabilities nc = cm == null ? null
                        : cm.getNetworkCapabilities(cm.getActiveNetwork());
                boolean vpn = nc != null
                        && nc.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN);
                sb.append(vpn ? "已走 VPN" : "没有走 VPN");
            } catch (Throwable ignored) {}
        }
        try {
            java.net.InetAddress[] as = java.net.InetAddress.getAllByName(host());
            if (as != null && as.length > 0) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("解析到 ");
                for (int i = 0; i < as.length && i < 2; i++) {
                    if (i > 0) sb.append("/");
                    sb.append(as[i].getHostAddress());
                }
            }
        } catch (Throwable t) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("域名解析失败");
        }
        if (sb.length() > 0) {
            sb.append(" · 开了 VPN 的话，请确认它把「远协」也包含在代理范围内");
        }
        return sb.toString();
    }

    /**
     * 报告一次失败：先把原因显示出去，再在后台补上网络细节。
     * 放后台是为了不阻塞重连——DNS 查询在某些网络下可能卡好几秒。
     */
    private void reportFailure(String why) {
        if (listener != null) listener.onClosed(why);
        if (!running) return;
        long now = System.currentTimeMillis();
        if (now - lastHintAt < 20000) return;
        lastHintAt = now;
        final long attempt = attemptAt;
        Thread t = new Thread(() -> {
            String hint = netHint();
            // 期间若已经连上（或又开始新一次尝试），就别用旧信息覆盖当前状态
            if (!running || connectedAt != 0 || attempt != attemptAt) return;
            if (hint != null && !hint.isEmpty() && listener != null) {
                listener.onClosed(why + "\n（" + hint + "）");
            }
        }, "yx-netdiag");
        t.setDaemon(true);
        t.start();
    }

    /** 把连接失败的原因翻译成人能看懂的一句话。 */
    private String describe(Throwable t, okhttp3.Response r) {
        int code = r == null ? 0 : r.code();
        String msg = t == null ? "" : String.valueOf(t.getMessage());
        String cls = t == null ? "" : t.getClass().getSimpleName();

        if (code == 404 || code == 1011) {
            return "中继地址不对（" + code + "），请检查服务器地址";
        }
        if (code == 401 || code == 403) {
            return "中继拒绝了这个请求（" + code + "）";
        }
        if (code > 0) {
            return "中继返回错误 " + code + "，正在重试…";
        }
        if (cls.contains("UnknownHost")) {
            return "解析不了中继域名，检查手机的网络或 DNS";
        }
        if (cls.contains("SSL") || cls.contains("Handshake") || msg.contains("Certificate")) {
            return "安全连接失败，可能是网络拦截了 HTTPS";
        }
        if (cls.contains("Connect") || cls.contains("Socket") || cls.contains("Timeout")) {
            return "连不上中继服务器，检查网络是否正常";
        }
        return "连接失败（" + cls + "），正在重试…";
    }

    /** 二进制包开头可能是 JSON 头，格式：[0x00][4 字节长度][JSON]，之后才是图像数据。 */
    private void handleBinary(byte[] buf) {
        int jsonLen = 0;
        if (buf.length > 5 && buf[0] == 0) {
            jsonLen = ((buf[1] & 0xFF) << 24) | ((buf[2] & 0xFF) << 16) | ((buf[3] & 0xFF) << 8) | (buf[4] & 0xFF);
            if (jsonLen < 0 || jsonLen > buf.length - 5) jsonLen = 0;
        }

        int offset = 5 + jsonLen;
        int kind = Frames.KIND_FRAME;
        int rate = AudioShare.RATE;
        int channels = AudioShare.CHANNELS;
        String audioFormat = AudioCodec.FORMAT_PCM16;
        JSONObject meta = null;

        if (jsonLen > 0) {
            try {
                String json = new String(buf, 5, jsonLen, java.nio.charset.StandardCharsets.UTF_8);
                meta = new JSONObject(json);
                kind = meta.optInt("K", Frames.KIND_FRAME);
                rate = meta.optInt("S", AudioShare.RATE);
                channels = meta.optInt("C", AudioShare.CHANNELS);
                audioFormat = meta.optString("F", AudioCodec.FORMAT_PCM16);
                // K=0（JPEG）和 K=4（H.264）都带 M=[真实宽,真实高]，
                // 触控坐标换算两边都要用，所以两种画面都要把 meta 交过去。
                if (Frames.isVideo(kind)) {
                    RemoteSession rs = RemoteSession.get();
                    if (rs != null) rs.setMeta(meta);
                }
            } catch (Exception ignored) {}
        }

        if (offset >= buf.length) return;
        byte[] payload = new byte[buf.length - offset];
        System.arraycopy(buf, offset, payload, 0, payload.length);

        // 只走一条路：注册了接收方就全交给它，没注册才退回老路径。
        // 以前这里两条路都走，画面会被解码两次（白烧一份 CPU，还浪费内存）。
        //
        // 注意这里的分派：视频只有 K=0/K=4 两种，声音只有 K=1/2/3。
        // 以前只判断「是不是 K=0」，剩下的全当声音 —— 新加的 K=4 会被丢进音频通路，
        // 变成一堆噪音。现在按类别分，不认识的 K 直接忽略，绝不误判成声音。
        Sink sink = this.sink;
        if (sink != null) {
            try {
                if (Frames.isVideo(kind)) {
                    sink.onVideo(meta, payload);
                } else if (Frames.isAudio(kind)) {
                    sink.onAudio(kind, payload, rate, channels, audioFormat);
                }
            } catch (Throwable ignored) {}
            return;
        }

        // 老路径（没有注册接收方时兜底）
        RemoteSession rs = RemoteSession.get();
        if (rs == null) return;
        if (kind == Frames.KIND_H264) {
            rs.onH264(meta, payload);
        } else if (kind == Frames.KIND_FRAME) {
            rs.showFrame(payload);
        } else if (Frames.isAudio(kind) && kind != Frames.KIND_GUEST_MIC) {
            rs.onAudio(kind, payload, rate, channels);
        }
    }

    /** 某些环境会把头部当成独立消息发来，这里兜一下；同时处理 ping/pong。 */
    private void detectEnd(JSONObject o) {
        String tag = o.optString("tag", o.optString("t", ""));
        if ("ping".equals(tag)) {
            long ts = o.optLong("ts", 0);
            try {
                JSONObject p = new JSONObject();
                p.put("ts", ts);
                sendTag("pong", p);
            } catch (Throwable ignored) {}
            return;
        }
        if ("pong".equals(tag)) {
            long ts = o.optLong("ts", 0);
            if (ts > 0) {
                long rtt = System.currentTimeMillis() - ts;
                if (rtt >= 0 && rtt < 60_000) lastRttMs = rtt;
            }
            return;
        }
        RemoteSession rs = RemoteSession.get();
        if (rs != null && o.has("M")) rs.setMeta(o);
    }

    private volatile int retry = 0;
    private volatile long lastRecvAt = 0;
    /** 握手成功的时间；重连时会被清零，不能拿它去衡量「这次尝试」的耗时 */
    private volatile long connectedAt = 0;
    /** 本次连接尝试的开始时间。看门狗必须用它来算握手超时，否则会错杀新连接 */
    private volatile long attemptAt = 0;
    /** 上一次失败的原始原因，重试提示里带上，免得只剩一句笼统的话 */
    private volatile String lastWhy = "";
    /** 对方主动关闭时收到的码；-1 表示这次是被动断开 */
    private volatile int closingCode = -1;
    private volatile String closingReason = "";
    /** 上次补网络细节的时间，避免每次重连都做一遍 DNS */
    private volatile long lastHintAt = 0;
    /** 最近的发送统计：路径选择只看实测值，不看"理论连接类型"。 */
    private final java.util.concurrent.atomic.AtomicLong failedSends =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong rejectedBytes =
            new java.util.concurrent.atomic.AtomicLong();
    private volatile long lastRttMs = -1;
    private final java.util.concurrent.atomic.AtomicBoolean reconnecting =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    // ---- v11 A3：发送结果状态（区分「进了队列」与「根本没发出去」） ----
    /** 已成功进入控制发送队列。 */
    public static final int SEND_QUEUED = 0;
    /** 未连接。 */
    public static final int SEND_NOT_CONNECTED = 1;
    /** 控制队列已满，消息被拒绝。 */
    public static final int SEND_QUEUE_FULL = 2;
    /** 传输已断开。 */
    public static final int SEND_DISCONNECTED = 3;
    /** 底层发送失败。 */
    public static final int SEND_FAILED = 4;

    private volatile int lastSendStatus = SEND_FAILED;
    private volatile long lastSendStatusAtMs = 0;

    /** 最近一次控制消息的发送结果（枚举见 SEND_*）。 */
    public int lastSendStatus() { return lastSendStatus; }

    /** 最近一次控制消息的发送结果时刻（诊断用）。 */
    public long lastSendStatusAtMs() { return lastSendStatusAtMs; }

    private void reconnectLater() {
        if (!running) return;
        // 同一时间只允许一条重连线程，避免并发建出多条连接
        if (!reconnecting.compareAndSet(false, true)) return;

        // 指数退避：2s, 4s, 8s…最多 30s，避免断网时疯狂重连耗电
        retry = Math.min(retry + 1, 5);
        long delay = Math.min(30000L, 2000L * (1L << (retry - 1)));
        new Thread(() -> {
            try { Thread.sleep(delay); } catch (InterruptedException ignored) {}
            reconnecting.set(false);
            if (running) connect();
        }).start();
    }

    /**
     * 发一条控制消息（JSON 文本）。
     *
     * v9 阶段 B：中继路径不再直接调 WebSocket.send()，一律进 EgressScheduler
     * 的 P0 队列；直连路径走 DirectLink 自带的同语义优先级队列。
     *
     * v11 A3：返回值就是发送结果 —— true = 已成功进入控制发送队列；
     * false = 未连接 / 队列已满 / 传输已断开 / 底层发送失败。调用方
     * （RemoteSession.sendTouch）只有拿到 true 才能登记待确认记录，
     * 失败的触控必须立即计数，不能等一个永远不会到来的 TouchAck。
     */
    public boolean send(JSONObject o) {
        // v11 E：双通道就绪后控制消息只走 control 通道；未就绪走 legacy。
        DualChannels dc = dual;
        if (dc != null && dc.state() == DualChannels.State.DUAL) {
            boolean ok = dc.sendControl(o);
            if (!ok) {
                lastSendStatus = SEND_QUEUE_FULL;
                rejectedBytes.addAndGet(Math.max(0, o.toString().length()));
            } else {
                lastSendStatus = SEND_QUEUED;
            }
            return ok;
        }
        String s = o.toString();
        DirectLink d = link;
        if (d != null) {
            boolean ok = d.sendText(s);
            if (!ok) {
                noteSendFailure(s.length());
                lastSendStatus = SEND_FAILED;
            } else {
                lastSendStatus = SEND_QUEUED;
            }
            return ok;
        }
        boolean touch = isTouchEvent(o);
        // 触控事件只对当下有效：未连接时不排队重放，直接拒绝并计数。
        // 非触控控制消息保持原行为：连上之前攒在调度器里，连上后补发。
        if (touch && !connected()) {
            lastSendStatus = SEND_NOT_CONNECTED;
            rejectedBytes.addAndGet(Math.max(0, s.length()));
            return false;
        }
        boolean ok = egress.enqueueText(s, EgressScheduler.PRIO_CONTROL);
        if (!ok) {
            lastSendStatus = SEND_QUEUE_FULL;
            rejectedBytes.addAndGet(Math.max(0, s.length()));
        } else {
            lastSendStatus = SEND_QUEUED;
        }
        return ok;
    }

    private void noteSendFailure(long bytes) {
        failedSends.incrementAndGet();
        rejectedBytes.addAndGet(Math.max(0, bytes));
    }

    public boolean sendTag(String tag, JSONObject payload) {
        try {
            JSONObject o = new JSONObject(payload.toString());
            o.put("tag", tag);
            o.put("role", myRole);
            return send(o);
        } catch (Exception e) {
            lastSendStatus = SEND_FAILED;
            return false;
        }
    }

    /** G3：发送一段音频（直连时走音频优先级，中继时走调度器 P1）。 */
    public boolean sendAudioBytes(byte[] data) {
        if (data == null || data.length == 0) return false;
        DirectLink d = link;
        if (d != null) return d.sendAudio(data);
        DualChannels dc = dual;
        if (dc != null && dc.state() == DualChannels.State.DUAL) {
            return dc.sendMediaAudio(data);
        }
        return egress.enqueueBytes(data, EgressScheduler.PRIO_AUDIO);
    }

    /** 发送一帧画面；还没连上就丢弃（画面不需要排队，旧帧没意义）。 */
    /**
     * 发一帧二进制数据（视频，P2）。
     * @return false 表示发送队列已经满了（send 返回 false），调用方应当降速。
     *         以前这里把返回值丢了，等于把唯一的拥塞信号扔掉。
     *         注意：中继路径下 true 只代表进了调度器队列，不代表已进 OkHttp。
     */
    public boolean sendBytes(byte[] data) {
        if (data == null || data.length == 0) return false;
        DirectLink d = link;
        if (d != null) return d.sendBytes(data);
        DualChannels dc = dual;
        // v11 E：双通道就绪后视频绝不回到 control 通道。
        if (dc != null && dc.state() == DualChannels.State.DUAL) {
            return dc.sendMediaBytes(data);
        }
        return egress.enqueueBytes(data, EgressScheduler.PRIO_VIDEO);
    }

    /**
     * v9 B3：按帧任务发送一帧视频的分片。
     * 分片在调度器里逐个提交，分片之间可插队 P0 控制消息；同帧分片顺序不变，
     * 中途失败则剩余分片作废（接收端缺片即整帧丢弃）。
     * 直连路径仍逐片调 DirectLink（它的写线程每片之间同样重新挑优先级）。
     */
    public boolean sendFrameParts(java.util.List<byte[]> parts) {
        if (parts == null || parts.isEmpty()) return false;
        DirectLink d = link;
        if (d != null) {
            boolean all = true;
            for (byte[] p : parts) {
                if (p == null || p.length == 0) continue;
                if (!d.sendBytes(p)) all = false;
            }
            return all;
        }
        DualChannels dc = dual;
        if (dc != null && dc.state() == DualChannels.State.DUAL) {
            return dc.sendMediaFrame(parts);
        }
        return egress.enqueueFrame(parts);
    }

    /** 各优先级已发出条数：{控制, 音频, 视频分片}，供诊断面板核对优先级是否生效。 */
    public long[] prioritySentCounts() {
        DirectLink d = link;
        if (d != null) return d.prioritySentCounts();
        return new long[]{egress.sentControlCount(), egress.sentAudioCount(),
                egress.sentVideoFragmentCount()};
    }

    /** v11 F：触控链路诊断 —— 调度等待 / 合并 / 丢弃 / 控制队列（中继走调度器，直连走 DirectLink）。 */
    public long controlWaitP50Ms() {
        DirectLink d = link;
        if (d != null) return d.p50ControlWaitMs();
        DualChannels dc = dual;
        if (dc != null && dc.state() == DualChannels.State.DUAL) return dc.controlWaitP50Ms();
        return egress.p50ControlWaitMs();
    }

    public long controlWaitP95Ms() {
        DirectLink d = link;
        if (d != null) return d.p95ControlWaitMs();
        DualChannels dc = dual;
        if (dc != null && dc.state() == DualChannels.State.DUAL) return dc.controlWaitP95Ms();
        return egress.p95ControlWaitMs();
    }

    public long maxControlWaitMs() {
        DirectLink d = link;
        if (d != null) return d.maxControlWaitMs();
        DualChannels dc = dual;
        if (dc != null && dc.state() == DualChannels.State.DUAL) return dc.maxControlWaitMs();
        return egress.maxControlWaitMs();
    }

    public long coalescedMoveCount() {
        DirectLink d = link;
        if (d != null) return d.coalescedMoveCount();
        return egress.coalescedMoveCount();
    }

    public long droppedMoveCount() {
        DirectLink d = link;
        if (d != null) return d.droppedMoveCount();
        return egress.droppedMoveCount();
    }

    public long droppedControlCount() {
        DirectLink d = link;
        if (d != null) return d.droppedControlCount();
        DualChannels dc = dual;
        if (dc != null && dc.state() == DualChannels.State.DUAL) return dc.droppedControlCount();
        return egress.droppedControlCount();
    }

    /** v11 A2：因旧手势未结束 / 终止容量不足被拒的新手势 DOWN 计数。 */
    public long rejectedNewGestureDownCount() {
        DirectLink d = link;
        if (d != null) return d.rejectedNewGestureDownCount();
        DualChannels dc = dual;
        if (dc != null && dc.state() == DualChannels.State.DUAL) return dc.rejectedNewGestureDownCount();
        return egress.rejectedNewGestureDownCount();
    }

    public long controlQueueSize() {
        DirectLink d = link;
        if (d != null) return d.controlQueueItems();
        DualChannels dc = dual;
        if (dc != null && dc.state() == DualChannels.State.DUAL) return dc.controlQueueSize();
        return egress.p0Size();
    }

    public long controlQueueBytes() {
        DirectLink d = link;
        if (d != null) return d.controlQueueBytes();
        DualChannels dc = dual;
        if (dc != null && dc.state() == DualChannels.State.DUAL) return dc.controlQueueBytes();
        return egress.p0Bytes();
    }

    public long unknownQueueEpisodeCount() {
        DirectLink d = link;
        if (d != null) return 0;
        return egress.unknownQueueEpisodeCount();
    }

    /** 调度器应用层等待字节（阶段 H 诊断：区分应用层排队与底层排队）。 */
    public long egressWaitingBytesPublic() { return egressWaitingBytes(); }

    /** 判断当前是否真的连上了中继。必须确认握手完成过，光有 ws 不算。 */
    public boolean connected() {
        DirectLink d = link;
        if (d != null) return d.connected();
        return ws != null && connectedAt > 0;
    }

    /**
     * OkHttp 内部还没发出去的队列长度。
     *
     * 原来这里数的是 http 客户端的「请求数」，跟 WebSocket 待发消息毫无关系
     * （WebSocket 只有一条长连接，永远算 1），所以这个背压判断等于失效。
     */
    public int backlog() {
        try {
            return client.dispatcher().queuedCalls().size()
                 + client.dispatcher().runningCalls().size();
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 底层传输待发字节数。-1 表示未连接或状态未知；调用方不得把 -1 当 0。
     * 直连用 DirectLink 的有界队列，中继直接读 OkHttp 公开的 queueSize()，
     * 再加上调度器里等待发出的应用层字节（v9：应用层与底层分开统计，
     * 诊断时两者都要看）。
     */
    public long queuedBytes() {
        long waiting = egressWaitingBytes();
        DirectLink d = link;
        if (d != null) {
            if (!d.connected()) return -1L;
            return waiting + d.queuedBytes();
        }
        DualChannels dc = dual;
        if (dc != null && dc.state() == DualChannels.State.DUAL) {
            long cq = dc.controlQueuedBytes();
            return cq < 0 ? waiting : waiting + cq + dc.mediaWaitingBytes();
        }
        okhttp3.WebSocket w = ws;
        if (w == null || connectedAt <= 0) return -1L;
        try {
            return waiting + w.queueSize();
        } catch (Throwable t) {
            return -1L;
        }
    }

    /** 应用层等待字节（不含底层队列），供诊断面板单独显示。 */
    public long appWaitingBytes() {
        DirectLink d = link;
        if (d != null) return d.queuedBytes();
        return egressWaitingBytes();
    }

    public void stop() {
        running = false;
        reconnecting.set(false);
        // v10 P1-3：停掉时待发触控全部作废，绝不留到下次连接重放。
        try { egress.dropPendingTouch(); } catch (Throwable ignored) {}
        try { egress.stop(); } catch (Throwable ignored) {}
        DirectLink d = link;
        link = null;
        try { if (d != null) d.close("已断开"); } catch (Throwable ignored) {}
        okhttp3.WebSocket w = ws;
        ws = null;
        try { if (w != null) w.close(1000, "bye"); } catch (Exception ignored) {}
        try { client.dispatcher().executorService().shutdown(); } catch (Exception ignored) {}
        try { client.connectionPool().evictAll(); } catch (Exception ignored) {}
    }

    public static String randomRoom() {
        String chars = "23456789abcdefghjkmnpqrstuvwxyz";
        StringBuilder sb = new StringBuilder();
        java.util.Random r = new java.util.Random();
        for (int i = 0; i < 6; i++) sb.append(chars.charAt(r.nextInt(chars.length())));
        return sb.toString();
    }
}
