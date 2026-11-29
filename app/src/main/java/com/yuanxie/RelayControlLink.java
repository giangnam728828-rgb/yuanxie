package com.yuanxie;

import org.json.JSONObject;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * ControlChannel 的生产传输层（v13.1）：okhttp WebSocket + Worker 能力查询。
 *
 * 与 legacy 完全独立的一条连接：
 *   wss://<worker>/<房间>?role=host|guest&channel=control
 * 能力查询走同一域名的 /capabilities（ws→http / wss→https）。
 *
 * 只做「一条连接」的事：打开、发送、关闭、读底层待发字节。
 * 重连、握手、超时全部在 ControlChannel 里，测试可以换成假 Link。
 */
final class RelayControlLink implements ControlChannel.Link {

    private static final long CAPS_TIMEOUT_MS = 8000;

    private final OkHttpClient client;
    private final OkHttpClient capsClient;
    private final String wsUrl;
    private final String capsUrl;

    private volatile long currentGeneration = -1;
    private volatile WebSocket ws;

    RelayControlLink(OkHttpClient client, String relayBase, String room, String role) {
        this.client = client;
        // 单独一个客户端只用于能力查询：8 秒硬超时，避免查询卡住控制通道线程。
        this.capsClient = client.newBuilder()
                .callTimeout(CAPS_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build();
        this.wsUrl = wsUrl(relayBase, room, role);
        this.capsUrl = capsUrl(relayBase);
    }

    static String wsUrl(String relayBase, String room, String role) {
        String b = stripSlash(relayBase);
        return b + "/" + room + "?role=" + role + "&channel=control";
    }

    static String capsUrl(String relayBase) {
        String b = stripSlash(relayBase);
        if (b.startsWith("wss://")) b = "https://" + b.substring(6);
        else if (b.startsWith("ws://")) b = "http://" + b.substring(5);
        return b + "/capabilities";
    }

    private static String stripSlash(String base) {
        String b = base == null ? "" : base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b;
    }

    @Override public void open(long generation, ControlChannel.Events events) {
        currentGeneration = generation;
        Request req = new Request.Builder().url(wsUrl).build();
        WebSocket w = client.newWebSocket(req, new WebSocketListener() {
            @Override public void onOpen(WebSocket webSocket, Response response) {
                events.onOpen(generation);
            }

            @Override public void onMessage(WebSocket webSocket, String text) {
                events.onText(generation, text);
            }

            @Override public void onClosing(WebSocket webSocket, int code, String reason) {
                // 必须回一个 close 帧完成握手，否则连接会卡在半死状态
                try { webSocket.close(1000, null); } catch (Throwable ignored) {}
            }

            @Override public void onClosed(WebSocket webSocket, int code, String reason) {
                events.onClosed(generation, "中继关闭了控制连接（" + code
                        + (reason == null || reason.isEmpty() ? "" : " " + reason) + "）");
            }

            @Override public void onFailure(WebSocket webSocket, Throwable t, Response r) {
                events.onClosed(generation, "控制连接失败：" + Signal.describeThrowable(t));
            }
        });
        ws = w;
    }

    @Override public boolean send(long generation, String text) {
        if (text == null || generation != currentGeneration) return false;
        WebSocket w = ws;
        if (w == null) return false;
        try { return w.send(text); } catch (Throwable t) { return false; }
    }

    @Override public void close() {
        WebSocket w = ws;
        ws = null;
        currentGeneration = -1;
        if (w == null) return;
        try { w.close(1000, "bye"); } catch (Throwable ignored) {}
        try { w.cancel(); } catch (Throwable ignored) {}
    }

    @Override public long queuedBytes() {
        WebSocket w = ws;
        if (w == null) return -1;
        try { return w.queueSize(); } catch (Throwable t) { return -1; }
    }

    @Override public ControlChannel.Caps capabilities() {
        Request req = new Request.Builder()
                .url(capsUrl)
                .header("cache-control", "no-store")
                .build();
        try (Response resp = capsClient.newCall(req).execute()) {
            if (resp.body() == null) {
                return new ControlChannel.Caps(false, 0, "", "HTTP " + resp.code());
            }
            String body = resp.body().string();
            if (!resp.isSuccessful()) {
                return new ControlChannel.Caps(false, 0, "", "HTTP " + resp.code());
            }
            JSONObject o = new JSONObject(body);
            return new ControlChannel.Caps(
                    o.optBoolean("dualChannel", false),
                    o.optInt("protocolVersion", 0),
                    o.optString("workerCommit", ""),
                    "");
        } catch (Throwable t) {
            return new ControlChannel.Caps(false, 0, "", Signal.describeThrowable(t));
        }
    }
}
