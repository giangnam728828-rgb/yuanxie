package com.yuanxie;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 远协主界面。同一个 App，两种身份：
 *  - 分享屏幕的人（需要帮助的人）
 *  - 观看并操作的人（协助者）
 */
public class MainActivity extends android.app.Activity {

    private static final int REQ_PROJECTION = 1001;
    private static final int REQ_NOTIFY = 77;

    private Signal signal;
    private String role;
    private String room;
    private boolean sharing;
    private LinearLayout root;
    private TextView statusView;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildHome();
    }

    // ---------- 通用 UI 工具 ----------
    private int dp(float v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, dp(8), 0, dp(8));
        t.setLineSpacing(dp(4), 1f);
        return t;
    }

    private Button button(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(17);
        b.setAllCaps(false);
        return b;
    }

    private LinearLayout.LayoutParams wide() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(8);
        return p;
    }

    private void buildHome() {
        ScrollView sc = new ScrollView(this);
        sc.setBackgroundColor(0xFF0D1117);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(22), dp(30), dp(22), dp(30));
        sc.addView(root);
        setContentView(sc);

        TextView title = text("远协", 32, 0xFFFFFFFF);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        root.addView(text("远程协助 · 看得到 · 点得到", 14, 0xFF8B949E));

        root.addView(text(" ", 6, 0));

        Button share = button("我要被帮助（分享屏幕）");
        share.setOnClickListener(v -> asHost());
        root.addView(share, wide());

        Button watch = button("我要帮人（观看并操作）");
        watch.setOnClickListener(v -> asGuest());
        root.addView(watch, wide());

        root.addView(text("说明：被帮助的一方需要打开「无障碍」开关，对方才能替你点屏幕；"
                + "不打开也能被看到画面。全过程中可随时点「断开」。", 13, 0xFF6E7681));
    }

    private void setStatus(String s) {
        if (statusView != null) runOnUiThread(() -> statusView.setText(s));
    }

    // ---------- 被帮助方 ----------
    private void asHost() {
        role = "host";
        room = Signal.randomRoom();
        renderRoom(true);
        connectSignal();
    }

    private void renderRoom(boolean host) {
        root.removeAllViews();

        TextView h = text(host ? "把房间号告诉对方" : "房间 " + room, 22, 0xFFFFFFFF);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(h);

        if (host) {
            TextView code = text(room, 46, 0xFF2EA043);
            code.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            code.setTextIsSelectable(true);
            code.setOnClickListener(v -> {
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("room", room));
                Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show();
            });
            root.addView(code);
            root.addView(text("点一下号码即可复制。", 13, 0xFF6E7681));

            Button acc = button("① 打开无障碍权限（让对方能操作）");
            acc.setOnClickListener(v -> {
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    Toast.makeText(this, "在列表里找到「远协」，打开开关", Toast.LENGTH_LONG).show();
                } catch (Exception e) {
                    Toast.makeText(this, "请手动进入 设置 → 无障碍", Toast.LENGTH_LONG).show();
                }
            });
            root.addView(acc, wide());

            Button share = button("② 开始分享屏幕");
            share.setOnClickListener(v -> requestProjection());
            root.addView(share, wide());
        }

        statusView = text("正在连接房间…", 14, 0xFF8B949E);
        root.addView(statusView);

        Button back = button("断开并返回");
        back.setOnClickListener(v -> { disconnect(); buildHome(); });
        root.addView(back, wide());
    }

    private void requestProjection() {
        android.media.projection.MediaProjectionManager mpm =
                (android.media.projection.MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PROJECTION && res == RESULT_OK && data != null) {
            Intent i = new Intent(this, ShareService.class);
            i.setAction(ShareService.ACTION_START);
            i.putExtra(ShareService.EXTRA_RESULT_CODE, res);
            i.putExtra(ShareService.EXTRA_RESULT_DATA, data);
            i.putExtra(ShareService.EXTRA_ROOM, room);
            startForegroundService(i);
            sharing = true;
            setStatus("已开始分享，等待对方输入房间号…");
        } else if (req == REQ_PROJECTION) {
            setStatus("你取消了屏幕分享");
        }
    }

    // ---------- 协助方 ----------
    private void asGuest() {
        role = "guest";
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(10), dp(18), dp(10));

        EditText et = new EditText(this);
        et.setHint("6 位房间号");
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        box.addView(et);

        android.app.AlertDialog d = new android.app.AlertDialog.Builder(this)
                .setTitle("对方的房间号")
                .setView(box)
                .setPositiveButton("连接", null)
                .setNegativeButton("取消", (x, y) -> buildHome())
                .create();

        d.setOnShowListener(x -> d.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String r = et.getText().toString().trim().toLowerCase();
                    if (r.length() < 4) {
                        Toast.makeText(this, "房间号太短", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    d.dismiss();
                    room = r;
                    openGuestView();
                    connectSignal();
                }));
        d.show();
    }

    private void openGuestView() {
        Intent i = new Intent(this, RemoteSession.class);
        i.putExtra("room", room);
        startActivity(i);
        // 协助界面的 Signal 由它自己管理，这里不再重复连接
    }

    // ---------- 信令 ----------
    private void connectSignal() {
        if (signal != null) signal.stop();
        signal = new Signal(room, role, new Signal.Listener() {
            @Override public void onMessage(JSONObject obj) {
                String tag = obj.optString("tag");
                if ("join".equals(tag)) {
                    setStatus("对方已进来，等待画面…");
                    if (role.equals("host") && !sharing) setStatus("对方已进入，请点「开始分享屏幕」");
                } else if ("cmd".equals(tag)) {
                    ControlService.run(MainActivity.this, obj);
                } else if ("bye".equals(tag)) {
                    setStatus("对方已断开");
                }
            }
            @Override public void onError(String msg) { setStatus(msg); }
        });
        signal.start();
        signal.send("join", new JSONObject());
        if (role.equals("host")) setStatus("等待对方输入房间号…");
    }

    private void disconnect() {
        try { if (signal != null) signal.send("bye", new JSONObject()); } catch (Exception ignored) {}
        if (signal != null) signal.stop();
        signal = null;
        if (sharing) {
            stopService(new Intent(this, ShareService.class));
            sharing = false;
        }
        RemoteSession rs = RemoteSession.get();
        if (rs != null) rs.close();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        disconnect();
    }

}
