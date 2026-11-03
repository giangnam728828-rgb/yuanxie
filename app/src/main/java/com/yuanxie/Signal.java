package com.yuanxie;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * 房间通道：借助免费的公共消息通道（ntfy.sh）互相传消息。
 *
 * 房间号 => 频道名。双方输入同一个房间号即可对上。
 * 用 HTTP 头里的 Authorization 区分角色，这样收消息时能忽略自己发的。
 *
 * 注意：内容经过公共服务器是明文，所以只传屏幕画面和点击指令，
 * 不要在对方屏幕上输入密码这类内容。
 */
public class Signal {

    public interface Listener {
        void onMessage(JSONObject obj);
        void onError(String msg);
    }

    private static final String BASE = "https://ntfy.sh/";
    private static final String PREFIX = "yuanxie_";

    private final String room;
    private final String myRole;
    private final Listener listener;
    private final okhttp3.OkHttpClient client;
    private okhttp3.Call call;
    private volatile boolean running;

    public Signal(String room, String role, Listener listener) {
        this.room = room.trim().toLowerCase();
        this.myRole = role;
        this.listener = listener;
        this.client = new okhttp3.OkHttpClient.Builder()
                .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
    }

    private String channel() { return PREFIX + room; }

    private String auth() { return "Bearer tk_" + channel() + "_" + myRole; }

    /** 发一条消息，tag 用于区分类型（join / frame / cmd / bye）。 */
    public void send(String tag, JSONObject payload) {
        try {
            JSONObject o = new JSONObject(payload.toString());
            o.put("from", myRole);
            o.put("tag", tag);
            okhttp3.Request req = new okhttp3.Request.Builder()
                    .url(BASE + channel())
                    .post(okhttp3.RequestBody.create(
                            o.toString(), okhttp3.MediaType.parse("text/plain; charset=utf-8")))
                    .addHeader("Title", tag)
                    .addHeader("Authorization", auth())
                    .build();
            client.newCall(req).enqueue(new okhttp3.Callback() {
                @Override public void onFailure(okhttp3.Call c, java.io.IOException e) {
                    if (running) listener.onError("发送失败，检查网络");
                }
                @Override public void onResponse(okhttp3.Call c, okhttp3.Response r) { r.close(); }
            });
        } catch (JSONException e) {
            listener.onError("消息格式错误");
        }
    }

    /** 订阅房间（SSE 长连接，消息一到就推送）。断线自动重连。 */
    public void start() {
        running = true;
        connect();
    }

    private void connect() {
        if (!running) return;
        okhttp3.Request req = new okhttp3.Request.Builder()
                .url(BASE + channel() + "/sse?poll=1")
                .get()
                .addHeader("Authorization", auth())
                .build();
        call = client.newCall(req);
        call.enqueue(new okhttp3.Callback() {
            @Override public void onFailure(okhttp3.Call c, java.io.IOException e) {
                if (!running) return;
                listener.onError("房间暂时连不上，正在重试…");
                scheduleReconnect();
            }

            @Override public void onResponse(okhttp3.Call c, okhttp3.Response resp) throws java.io.IOException {
                if (!resp.isSuccessful()) {
                    listener.onError("房间不可用（" + resp.code() + "）");
                    scheduleReconnect();
                    return;
                }
                try (java.io.BufferedReader br = new java.io.BufferedReader(resp.body().charStream())) {
                    String line;
                    while (running && (line = br.readLine()) != null) {
                        if (!line.startsWith("data:")) continue;
                        String raw = line.substring(5).trim();
                        if (raw.isEmpty()) continue;
                        try {
                            JSONObject ev = new JSONObject(raw);
                            if (!"message".equals(ev.optString("event"))) continue;
                            String msg = ev.optString("message", "");
                            if (msg.isEmpty()) continue;
                            JSONObject p = new JSONObject(msg);
                            if (myRole.equals(p.optString("from"))) continue;
                            listener.onMessage(p);
                        } catch (JSONException ignored) {}
                    }
                } catch (java.io.IOException ignored) {}
                if (running) scheduleReconnect();
            }
        });
    }

    private void scheduleReconnect() {
        new Thread(() -> {
            try { Thread.sleep(2500); } catch (InterruptedException ignored) {}
            if (running) connect();
        }).start();
    }

    public void stop() {
        running = false;
        if (call != null) call.cancel();
        client.dispatcher().executorService().shutdown();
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
