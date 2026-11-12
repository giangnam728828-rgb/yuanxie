package com.yuanxie;

import org.json.JSONObject;

/**
 * 房间通道：走 Cloudflare Worker 中继（WebSocket）。
 *
 * 连接：wss://<worker>/<房间号>?role=host|guest
 * 收文本 = 控制消息（JSON），收二进制 = 一帧画面。
 */
public class Signal {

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
    }

    private final String room;
    private final String myRole;
    private final String relayBase;
    private final Listener listener;
    private final okhttp3.OkHttpClient client;
    /** 二进制数据（画面/声音）的接收方，可以是 null（走老路径） */
    private volatile Sink sink;

    private volatile okhttp3.WebSocket ws;
    private volatile boolean running;
    /** 连上中继之前攒下的消息先存在这里，连上后补发 */
    private final java.util.Queue<String> pending = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final int PENDING_MAX = 20;

    public Signal(String room, String role, String relayBase, Listener listener) {
        this.room = room == null ? "" : room.trim().toLowerCase();
        this.myRole = role;
        this.relayBase = relayBase == null ? "" : relayBase;
        this.listener = listener;
        this.client = new okhttp3.OkHttpClient.Builder()
                .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                .pingInterval(15, java.util.concurrent.TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
    }

    /** 注册二进制数据的接收方。 */
    public void setSink(Sink s) { this.sink = s; }

    private String url() {
        String base = relayBase.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + "/" + room + "?role=" + myRole;
    }

    public void start() {
        if (relayBase.isEmpty() || !relayBase.startsWith("ws")) {
            if (listener != null) listener.onClosed("还没配置中继地址");
            return;
        }
        running = true;
        connect();
        startWatchdog();
        pingPeer();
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
                    // 10 秒了还没收到任何数据，主动发消息测试
                    try { w.send("{\"tag\":\"ping\"}"); } catch (Exception ignored) {}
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

                // 判据：距「上次收到数据」的间隔，而不是和连接建立时刻比。
                // 之前用 Math.max(lastRecvAt, connectedAt) 是错的：
                // 连接建立后一直没有数据时，idle 会等于连接时长，
                // 宽限期一过就必然触发重连，形成永远重连的死循环。
                if (lastRecvAt == 0) {
                    // 还没收到过任何数据：只要没超过 45 秒就不算异常
                    if (now - connectedAt < 45000) continue;
                    // 超过 45 秒仍无任何数据，才算真有问题
                    if (listener != null) listener.onClosed("连不上中继，正在重试…");
                    try { w.cancel(); } catch (Exception ignored) {}
                    ws = null;
                    reconnectLater();
                    continue;
                }

                long idle = now - lastRecvAt;
                if (idle > 20000) {
                    // 20 秒没收到任何东西，判定假死，主动断开重连
                    if (listener != null) listener.onClosed("连接似乎卡住了，正在重连…");
                    try { w.cancel(); } catch (Exception ignored) {}
                    ws = null;
                    reconnectLater();
                }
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
        okhttp3.Request req = new okhttp3.Request.Builder().url(url()).build();
        ws = client.newWebSocket(req, new okhttp3.WebSocketListener() {
            @Override public void onOpen(okhttp3.WebSocket w, okhttp3.Response r) {
                retry = 0;
                connectedAt = System.currentTimeMillis();
                String s;
                while ((s = pending.poll()) != null) {
                    try { w.send(s); } catch (Exception ignored) {}
                }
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
                    if (listener != null) listener.onClosed(why);
                    reconnectLater();
                }
            }

            @Override public void onClosed(okhttp3.WebSocket w, int code, String reason) {
                if (!running || ws != w) return;
                if (listener != null) listener.onClosed("中继关闭了连接（" + code + "），正在重连…");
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
        JSONObject meta = null;

        if (jsonLen > 0) {
            try {
                String json = new String(buf, 5, jsonLen, java.nio.charset.StandardCharsets.UTF_8);
                meta = new JSONObject(json);
                kind = meta.optInt("K", Frames.KIND_FRAME);
                rate = meta.optInt("S", AudioShare.RATE);
                channels = meta.optInt("C", AudioShare.CHANNELS);
                if (kind == Frames.KIND_FRAME) {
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
        Sink sink = this.sink;
        if (sink != null) {
            try {
                if (kind == Frames.KIND_FRAME) {
                    sink.onVideo(meta, payload);
                } else {
                    sink.onAudio(kind, payload, rate, channels);
                }
            } catch (Throwable ignored) {}
            return;
        }

        // 老路径（没有注册接收方时兜底）
        RemoteSession rs = RemoteSession.get();
        if (rs == null) return;
        if (kind == Frames.KIND_FRAME) {
            rs.showFrame(payload);
        } else if (kind != Frames.KIND_GUEST_MIC) {
            rs.onAudio(kind, payload, rate, channels);
        }
    }

    /** 某些环境会把头部当成独立消息发来，这里兜一下。 */
    private void detectEnd(JSONObject o) {
        RemoteSession rs = RemoteSession.get();
        if (rs != null && o.has("M")) rs.setMeta(o);
    }

    private volatile int retry = 0;
    private volatile long lastRecvAt = 0;
    private volatile long connectedAt = 0;
    private final java.util.concurrent.atomic.AtomicBoolean reconnecting =
            new java.util.concurrent.atomic.AtomicBoolean(false);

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

    public void send(JSONObject o) {
        String s = o.toString();
        okhttp3.WebSocket w = ws;
        if (w == null) {
            if (pending.size() < PENDING_MAX) pending.add(s);
            return;
        }
        try {
            if (!w.send(s) && pending.size() < PENDING_MAX) pending.add(s);
        } catch (Exception e) {
            if (pending.size() < PENDING_MAX) pending.add(s);
        }
    }

    public void sendTag(String tag, JSONObject payload) {
        try {
            JSONObject o = new JSONObject(payload.toString());
            o.put("tag", tag);
            o.put("role", myRole);
            send(o);
        } catch (Exception ignored) {}
    }

    /** 发送一帧画面；还没连上就丢弃（画面不需要排队，旧帧没意义）。 */
    public void sendBytes(byte[] data) {
        okhttp3.WebSocket w = ws;
        if (w == null || data == null || data.length == 0) return;
        try {
            // send 返回 false 表示发不出去（缓冲满），直接丢这一帧，不要排队
            w.send(okio.ByteString.of(data));
        } catch (Exception ignored) {}
    }

    /** 判断当前是否真的连上了中继。必须确认握手完成过，光有 ws 不算。 */
    public boolean connected() { return ws != null && connectedAt > 0; }

    /** OkHttp 内部还没发出去的队列长度，用来做背压判断。 */
    public int backlog() {
        try {
            return client.dispatcher().queuedCalls().size()
                 + client.dispatcher().runningCalls().size();
        } catch (Throwable t) {
            return 0;
        }
    }

    public void stop() {
        running = false;
        reconnecting.set(false);
        pending.clear();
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
