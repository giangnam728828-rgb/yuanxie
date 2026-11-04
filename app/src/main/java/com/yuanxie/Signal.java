package com.yuanxie;

import org.json.JSONObject;

/**
 * 房间通道：走 Cloudflare Worker 中继（WebSocket）。
 *
 * 连接：wss://<worker>/<房间号>?role=host|guest
 * 收文本 = 控制消息（JSON），收二进制 = 一帧画面 / 声音。
 */
public class Signal {

    public interface Listener {
        void onOpen();
        void onMessage(JSONObject obj);
        void onClosed(String why);
    }

    private final String room;
    private final String myRole;
    private final String relayBase;
    private final Listener listener;
    private final okhttp3.OkHttpClient client;

    private volatile okhttp3.WebSocket ws;
    private volatile boolean running;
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
    }

    private void startWatchdog() {
        Thread t = new Thread(() -> {
            while (running) {
                try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
                if (!running) return;
                okhttp3.WebSocket w = ws;
                if (w == null) continue;
                long now = System.currentTimeMillis();
                if (lastRecvAt == 0) {
                    if (now - connectedAt < 45000) continue;
                    if (listener != null) listener.onClosed("连不上中继，正在重试…");
                    try { w.cancel(); } catch (Exception ignored) {}
                    ws = null;
                    reconnectLater();
                    continue;
                }
                long idle = now - lastRecvAt;
                if (idle > 20000) {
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

    private String describe(Throwable t, okhttp3.Response r) {
        int code = r == null ? 0 : r.code();
        String msg = t == null ? "" : String.valueOf(t.getMessage());
        String cls = t == null ? "" : t.getClass().getSimpleName();

        if (code == 404 || code == 1011) return "中继地址不对（" + code + "），请检查服务器地址";
        if (code == 401 || code == 403) return "中继拒绝了这个请求（" + code + "）";
        if (code > 0) return "中继返回错误 " + code + "，正在重试…";
        if (cls.contains("UnknownHost")) return "解析不了中继域名，检查手机的网络或 DNS";
        if (cls.contains("SSL") || cls.contains("Handshake") || msg.contains("Certificate"))
            return "安全连接失败，可能是网络拦截了 HTTPS";
        if (cls.contains("Connect") || cls.contains("Socket") || cls.contains("Timeout"))
            return "连不上中继服务器，检查网络是否正常";
        return "连接失败（" + cls + "），正在重试…";
    }

    private void handleBinary(byte[] buf) {
        if (buf == null || buf.length == 0) return;
        int jsonLen = 0;
        if (buf.length > 5 && buf[0] == 0) {
            jsonLen = ((buf[1] & 0xFF) << 24) | ((buf[2] & 0xFF) << 16) | ((buf[3] & 0xFF) << 8) | (buf[4] & 0xFF);
            if (jsonLen < 0 || jsonLen > buf.length - 5) jsonLen = 0;
        }

        RemoteSession rs = RemoteSession.get();
        int offset = 5 + jsonLen;
        int kind = 0;

        if (jsonLen > 0) {
            try {
                String json = new String(buf, 5, jsonLen, java.nio.charset.StandardCharsets.UTF_8);
                JSONObject meta = new JSONObject(json);
                kind = meta.optInt("K", 0);
                if (kind == 0 && rs != null) rs.setMeta(meta);
            } catch (Exception ignored) {}
        }

        if (offset >= buf.length) return;
        byte[] payload = new byte[buf.length - offset];
        System.arraycopy(buf, offset, payload, 0, payload.length);

        if (kind == 1 || kind == 2) {
            if (rs != null) rs.onAudio(payload);
        } else {
            if (rs != null) rs.showFrame(payload);
        }
    }

    private void detectEnd(JSONObject o) {
        RemoteSession rs = RemoteSession.get();
        if (rs != null && o.has("M")) rs.setMeta(o);
    }

    private volatile int retry = 0;
    private volatile long lastRecvAt = 0;
    private volatile long connectedAt = 0;
    private final java.util.concurrent.atomic.AtomicBoolean reconnecting = new java.util.concurrent.atomic.AtomicBoolean(false);

    private void reconnectLater() {
        if (!running) return;
        if (!reconnecting.compareAndSet(false, true)) return;
        retry = Math.min(retry + 1, 5);
        long delay = Math.min(30000L, 2000L * (1L << (retry - 1)));
        new Thread(() -> {
            try { Thread.sleep(delay); } catch (InterruptedException ignored) {}
            reconnecting.set(false);
            if (running) connect();
        }, "yuanxie-reconnect").start();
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

    public void sendBytes(byte[] data) {
        okhttp3.WebSocket w = ws;
        if (w == null || data == null || data.length == 0) return;
        try {
            w.send(okio.ByteString.of(data));
        } catch (Exception ignored) {}
    }

    public boolean connected() { return ws != null && connectedAt > 0; }

    public int backlog() {
        try {
            return client.dispatcher().queuedCalls().size() + client.dispatcher().runningCalls().size();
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
        java.security.SecureRandom r = new java.security.SecureRandom();
        for (int i = 0; i < 6; i++) sb.append(chars.charAt(r.nextInt(chars.length())));
        return sb.toString();
    }
}
