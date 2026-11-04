package com.yuanxie;

import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import org.json.JSONObject;

public class RemoteSession extends android.app.Activity {

    private static RemoteSession current;
    public static RemoteSession get() { return current; }

    private FrameLayout root;
    private ImageView screen;
    private TextView tip;
    private Signal signal;
    private String room;

    private int frameW = 0, frameH = 0;
    private boolean lastIsAppFrame = false;
    private float downX, downY;
    private long downT;
    private boolean dragging;
    private static final float SWIPE_THRESHOLD = 24f;
    private long lastFrameAt = 0;
    private AudioPlay player;
    private boolean soundOn = true;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private VoiceChat voiceChat;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        current = this;
        room = getIntent().getStringExtra("room");
        if (room == null || room.trim().isEmpty()) {
            android.widget.Toast.makeText(this, "房间号是空的，请返回重新输入", android.widget.Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        room = room.trim().toLowerCase();
        created = System.currentTimeMillis();
        build();
        connect();

        player = new AudioPlay();
        player.start();
    }

    public void onAudio(byte[] pcm) {
        if (!soundOn || player == null) return;
        player.feed(pcm);
    }

    private void build() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        screen = new ImageView(this);
        screen.setScaleType(ImageView.ScaleType.FIT_CENTER);
        screen.setAdjustViewBounds(false);
        root.addView(screen, new FrameLayout.LayoutParams(-1, -1));
        screen.setOnTouchListener(this::onTouch);

        tip = new TextView(this);
        tip.setText("正在连接 " + room + " …");
        tip.setTextColor(0xFFAAAAAA);
        tip.setTextSize(14);
        tip.setPadding(40, 50, 40, 40);
        root.addView(tip);

        Button stop = new Button(this);
        stop.setText("断开");
        stop.setAlpha(0.75f);
        stop.setOnClickListener(v -> finish());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2);
        lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
        root.addView(stop, lp);

        Button soundBtn = new Button(this);
        soundBtn.setText("🔊 声音：开");
        soundBtn.setAlpha(0.75f);
        soundBtn.setOnClickListener(v -> {
            soundOn = !soundOn;
            soundBtn.setText(soundOn ? "🔊 声音：开" : "🔇 声音：关");
            if (!soundOn && player != null) player.stop();
            if (soundOn && player != null) player.start();
        });
        FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(-2, -2);
        sl.gravity = android.view.Gravity.TOP | android.view.Gravity.END;
        root.addView(soundBtn, sl);

        Button talk = new Button(this);
        talk.setText("🎙️ 按住说话");
        talk.setAlpha(0.75f);
        talk.setOnTouchListener((v, e) -> {
            if (signal == null) return true;
            if (!signal.connected()) {
                Toast(this, "还没连上对方，先等连接成功");
                return true;
            }
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startVoiceChat();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    stopVoiceChat();
                    return true;
                default:
                    return false;
            }
        });
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(-2, -2);
        tl.gravity = android.view.Gravity.BOTTOM | android.view.Gravity.END;
        tl.bottomMargin = 40;
        root.addView(talk, tl);

        Button backBtn = new Button(this);
        backBtn.setText("← 返回键");
        backBtn.setAlpha(0.75f);
        backBtn.setOnClickListener(v -> {
            try {
                JSONObject o = new JSONObject();
                signal.sendTag("back", o);
                Toast(this, "已按返回");
            } catch (Exception ignored) {}
        });
        FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(-2, -2);
        bl.gravity = android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL;
        bl.bottomMargin = 40;
        root.addView(backBtn, bl);

        setContentView(root);
    }

    private void startVoiceChat() {
        if (voiceChat == null) {
            voiceChat = new VoiceChat(this, pcm -> {
                if (signal != null && signal.connected()) {
                    signal.sendBytes(VoiceChat.frame(pcm));
                }
            });
        }
        if (!voiceChat.startMic()) {
            Toast(this, "没有麦克风权限或录音初始化失败");
            return;
        }
        Toast(this, "正在说话…");
    }

    private void stopVoiceChat() {
        if (voiceChat != null) {
            voiceChat.stopMic();
        }
    }

    private void connect() {
        signal = new Signal(room, "guest", RelayConfig.base(this), new Signal.Listener() {
            @Override public void onOpen() {
                signal.sendTag("hello", new JSONObject());
                runOnUiThread(() -> { if (tip != null) tip.setText("已连上房间，等待对方开始分享…"); });
            }
            @Override public void onMessage(JSONObject obj) {
                String t = obj.optString("tag", obj.optString("t"));
                if ("ready".equals(t)) {
                    int peers = obj.optInt("peers", 1);
                    runOnUiThread(() -> {
                        if (tip != null) tip.setText(peers > 1 ? "已连上，对方也在房间里…" : "已连上房间，等待对方开始分享…");
                    });
                } else if ("hello".equals(t)) {
                    runOnUiThread(() -> {
                        if (tip != null && tip.getText().length() > 0) tip.setText("对方已在线，等待画面…");
                    });
                } else if ("shareStop".equals(t)) {
                    runOnUiThread(() -> {
                        if (tip != null) tip.setText("对方暂停了屏幕分享，等他重新开始…");
                    });
                } else if ("peer".equals(t)) {
                    boolean online = obj.optBoolean("online", false);
                    String why = obj.optString("reason", "");
                    runOnUiThread(() -> {
                        if (tip == null) return;
                        if (online) tip.setText("对方已在线，等待画面…");
                        else if ("replaced".equals(why)) tip.setText("这个房间被另一台设备占用了");
                        else tip.setText("对方已离线");
                    });
                }
            }
            @Override public void onClosed(String why) {
                runOnUiThread(() -> { if (tip != null) tip.setText(why); });
            }
        });
        signal.start();
    }

    public void showFrame(byte[] jpg) {
        if (jpg == null || jpg.length == 0) return;
        decode(jpg);
    }

    private void decode(byte[] jpg) {
        if (jpg == null || jpg.length == 0) return;
        if (!decoding.compareAndSet(false, true)) return;
        final byte[] data = jpg;
        try {
            decoder.execute(() -> {
                Bitmap bmp = null;
                boolean handed = false;
                try {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inPreferredConfig = Bitmap.Config.RGB_565;
                    bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                    if (bmp != null) { render(bmp); handed = true; }
                } catch (Throwable ignored) {
                } finally {
                    if (!handed && bmp != null && !bmp.isRecycled()) bmp.recycle();
                    decoding.set(false);
                }
            });
        } catch (Throwable t) {
            decoding.set(false);
        }
    }

    public void setMeta(JSONObject meta) {
        try {
            org.json.JSONArray m = meta.optJSONArray("M");
            if (m != null && m.length() == 2) {
                frameW = m.getInt(0);
                frameH = m.getInt(1);
            }
            lastIsAppFrame = meta.optInt("A", 0) == 1;
        } catch (Exception ignored) {}
    }

    private void Toast(Context c, String s) {
        android.widget.Toast.makeText(c, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    private Bitmap showing;
    private final java.util.concurrent.ExecutorService decoder = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean decoding = new java.util.concurrent.atomic.AtomicBoolean(false);

    @Override protected void onStart() {
        super.onStart();
        ui.postDelayed(stallCheck, 5000);
    }

    private final Runnable stallCheck = new Runnable() {
        @Override public void run() {
            if (isFinishing() || isDestroyed()) return;
            long idle = System.currentTimeMillis() - Math.max(lastFrameAt, created);
            if (lastFrameAt > 0 && idle > 20000 && tip != null) {
                tip.setText("已经 20 秒没收到画面了。\n可能是对方锁屏、切走了，或者网络不好。");
            }
            ui.postDelayed(this, 3000);
        }
    };

    private long created = 0;

    private void render(Bitmap bmp) {
        lastFrameAt = System.currentTimeMillis();
        runOnUiThread(() -> {
            if (screen == null || isFinishing() || isDestroyed()) {
                if (!bmp.isRecycled()) bmp.recycle();
                return;
            }
            Bitmap old = showing;
            showing = bmp;
            screen.setImageBitmap(bmp);
            if (old != null && old != bmp && !old.isRecycled()) old.recycle();
            if (tip != null && tip.getText().length() > 0) tip.setText("");
        });
    }

    private boolean onTouch(android.view.View v, MotionEvent e) {
        if (signal == null) return true;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                downT = System.currentTimeMillis();
                dragging = false;
                return true;

            case MotionEvent.ACTION_MOVE: {
                if (Math.hypot(e.getX() - downX, e.getY() - downY) > SWIPE_THRESHOLD) dragging = true;
                lastX = e.getX();
                lastY = e.getY();
                return true;
            }

            case MotionEvent.ACTION_UP: {
                long held = System.currentTimeMillis() - downT;
                if (dragging) {
                    send("swipe", downX, downY, e.getX(), e.getY(), Math.min(held, 600));
                } else if (held > 550) {
                    send("long", e.getX(), e.getY(), 0, 0, Math.min(held, 1500));
                } else {
                    send("tap", e.getX(), e.getY(), 0, 0, 0);
                }
                dragging = false;
                return true;
            }
        }
        return false;
    }

    private void send(String type, float x1, float y1, float x2, float y2, long ms) {
        try {
            float[] a = norm(x1, y1);
            if (a == null) return;
            JSONObject o = new JSONObject();
            o.put("type", type);
            o.put("x", a[0]);
            o.put("y", a[1]);
            if ("swipe".equals(type)) {
                float[] b = norm(x2, y2);
                if (b == null) return;
                o.put("x2", b[0]);
                o.put("y2", b[1]);
                o.put("ms", Math.max(120, ms));
            } else if ("long".equals(type)) {
                o.put("ms", Math.max(600, ms));
            }
            signal.sendTag(lastIsAppFrame ? "tapScreen" : "cmd", o);
        } catch (Exception ignored) {}
    }

    private float[] norm(float x, float y) {
        if (screen == null) return null;
        int dw = frameW, dh = frameH;
        if (dw <= 0 || dh <= 0) return null;
        float vw = screen.getWidth(), vh = screen.getHeight();
        if (vw <= 0 || vh <= 0) return null;
        float s = Math.min(vw / dw, vh / dh);
        float sw = dw * s, sh = dh * s;
        float ox = (vw - sw) / 2f, oy = (vh - sh) / 2f;
        float nx = (x - ox) / sw, ny = (y - oy) / sh;
        if (nx < -0.02 || nx > 1.02 || ny < -0.02 || ny > 1.02) return null;
        return new float[]{Math.max(0f, Math.min(1f, nx)), Math.max(0f, Math.min(1f, ny))};
    }

    @Override public void onBackPressed() { finish(); }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
    }

    @Override protected void onDestroy() {
        if (current == this) current = null;
        ui.removeCallbacksAndMessages(null);
        if (signal != null) {
            try { signal.sendTag("bye", new JSONObject()); } catch (Throwable ignored) {}
            signal.stop();
        }
        if (voiceChat != null) {
            voiceChat.stopMic();
            voiceChat = null;
        }
        if (showing != null && !showing.isRecycled()) showing.recycle();
        showing = null;
        try { decoder.shutdownNow(); } catch (Throwable ignored) {}
        if (player != null) { player.stop(); player = null; }
        super.onDestroy();
    }
}
