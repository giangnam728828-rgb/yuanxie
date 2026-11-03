package com.yuanxie;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Base64;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * 协助方：显示对方传来的画面，并把点击/滑动回传。
 */
public class RemoteSession extends android.app.Activity {

    private static RemoteSession current;
    public static RemoteSession get() { return current; }

    private ImageView screen;
    private TextView tip;
    private Signal signal;
    private String room;
    private Signal inflight;

    private float downX, downY;
    private long downT;

    public static void open(android.content.Context ctx, String room) {
        Intent i = new Intent(ctx, RemoteSession.class);
        i.putExtra("room", room);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        current = this;
        room = getIntent().getStringExtra("room");
        build();
    }

    private void build() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        screen = new ImageView(this);
        screen.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(screen, new FrameLayout.LayoutParams(-1, -1));

        screen.setOnTouchListener((v, e) -> {
            if (signal == null) return true;
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downX = e.getX(); downY = e.getY(); downT = System.currentTimeMillis();
                return true;
            }
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                long dt = System.currentTimeMillis() - downT;
                boolean swipe = Math.hypot(e.getX() - downX, e.getY() - downY) > 40;
                send(e.getX(), e.getY(), swipe, Math.min(dt, 400));
                return true;
            }
            return false;
        });

        tip = new TextView(this);
        tip.setText("等待画面…");
        tip.setTextColor(0xFFAAAAAA);
        tip.setTextSize(14);
        tip.setPadding(30, 40, 30, 30);
        root.addView(tip);

        Button stop = new Button(this);
        stop.setText("断开");
        stop.setAlpha(0.8f);
        root.addView(stop, new FrameLayout.LayoutParams(-2, -2));
        stop.setOnClickListener(v -> finish());

        setContentView(root);
    }

    public void attach(String r, String role, Signal s) {
        this.room = r;
        this.signal = s;
        runOnUiThread(() -> { if (tip != null) tip.setText("已连接 " + r + "，等待画面…"); });
    }

    /** 收到对方发来的画面帧 */
    public void showFrame(JSONObject obj) {
        try {
            byte[] data = Base64.decode(obj.optString("d"), Base64.NO_WRAP);
            Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length);
            if (bmp == null) return;
            runOnUiThread(() -> {
                if (screen == null) return;
                screen.setImageBitmap(bmp);
                if (tip != null) tip.setText("");
            });
        } catch (Exception ignored) {}
    }

    private void send(float x, float y, boolean swipe, long ms) {
        try {
            float[] n = norm(x, y);
            if (n == null) return;
            JSONObject o = new JSONObject();
            o.put("tag", "cmd");
            o.put("type", "tap");
            o.put("x", n[0]);
            o.put("y", n[1]);
            signal.send("cmd", o);
        } catch (Exception ignored) {}
    }

    /** 把视图坐标换算成画面内 0~1 的比例 */
    private float[] norm(float x, float y) {
        if (screen == null || screen.getDrawable() == null) return null;
        int dw = screen.getDrawable().getIntrinsicWidth();
        int dh = screen.getDrawable().getIntrinsicHeight();
        if (dw <= 0 || dh <= 0) return null;
        float vw = screen.getWidth(), vh = screen.getHeight();
        float s = Math.min(vw / dw, vh / dh);
        float sw = dw * s, sh = dh * s;
        float ox = (vw - sw) / 2f, oy = (vh - sh) / 2f;
        float nx = (x - ox) / sw, ny = (y - oy) / sh;
        if (nx < -0.05 || nx > 1.05 || ny < -0.05 || ny > 1.05) return null;
        return new float[]{Math.max(0, Math.min(1, nx)), Math.max(0, Math.min(1, ny))};
    }

    public void close() {
        runOnUiThread(() -> { if (!isFinishing()) finish(); });
    }

    @Override protected void onDestroy() {
        if (current == this) current = null;
        super.onDestroy();
    }
}
