package com.yuanxie;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

/**
 * 远协主界面。同一个 App，两个身份。
 *
 * 修过的坑：
 *  - 断线重连后会重新宣布「我还在」，对方能看到在线状态
 *  - 屏幕分享被系统中断（比如锁屏）后状态能正确恢复
 *  - 连接中继之前先检查中继地址是否配置
 */
public class MainActivity extends android.app.Activity {

    private static final int REQ_PROJECTION = 1001;
    public static final String EXTRA_RESUME_SHARE = "resume_share";
    public static final String EXTRA_ROOM = "resume_room";
    private boolean soundOn = true;

    private Signal signal;
    private String role;
    private String room;
    private boolean sharing;

    private LinearLayout root;
    private TextView statusView;

    private android.content.BroadcastReceiver peerReceiver;
    /** 分享服务回头找界面用；品牌机后台广播不可靠时靠它 */
    static MainActivity current;
    public void onPeerChanged(boolean online) {
        runOnUiThread(() -> setStatus(online ? "对方已进入" : "对方已离开"));
    }

    /** 分享服务连不上中继时回调，让用户立刻知道，而不是以为在正常分享 */
    public void onRelayProblem(String why) {
        runOnUiThread(() -> setStatus("⚠ " + why));
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildHome();
        handleResumeShare(getIntent());

        current = this;
        peerReceiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, Intent i) {
                boolean online = i.getBooleanExtra("online", false);
                setStatus(online ? "对方已进入" : "对方已离开");
            }
        };
        try {
            IntentFilter f = new IntentFilter(ShareService.ACTION_PEER);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(peerReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(peerReceiver, f);
            }
        } catch (Throwable ignored) {
            // 注册失败不影响使用，服务会直接回调界面
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleResumeShare(intent);
    }

    /** 录制被系统打断后，界面被叫回来，提示用户重新点一次开始。 */
    private void handleResumeShare(Intent intent) {
        if (intent == null || !intent.getBooleanExtra(EXTRA_RESUME_SHARE, false)) return;
        intent.removeExtra(EXTRA_RESUME_SHARE);
        String r = intent.getStringExtra(EXTRA_ROOM);
        if (r == null) return;
        sharing = false;
        role = "host";
        room = r;
        renderRoom(true);
        connectSignal();
        setStatus("屏幕分享被系统中断了，请再点一次「开始分享屏幕」");
    }

    // ---------- UI ----------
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

        Button share = button("我要被帮助（分享屏幕）");
        share.setOnClickListener(v -> asHost());
        root.addView(share, wide());

        Button watch = button("我要帮人（观看并操作）");
        watch.setOnClickListener(v -> asGuest());
        root.addView(watch, wide());

        relayState();

        // 自检按钮：直接测一遍中继，把失败原因显示出来
        Button diag = button("检查服务器连接");
        diag.setOnClickListener(v -> runSelfCheck(diag));
        root.addView(diag, wide());
    }

    /** 一步一步测中继，失败在哪步就报哪步，不用猜。 */
    private void runSelfCheck(Button btn) {
        btn.setEnabled(false);
        btn.setText("正在检查…");
        setStatus("正在检查服务器连接…");

        new Thread(() -> {
            String base = RelayConfig.base(this);
            String result;
            try {
                String http = base.replaceFirst("^ws", "http");
                if (!http.endsWith("/")) http += "/";
                okhttp3.OkHttpClient c = new okhttp3.OkHttpClient.Builder()
                        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                        .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                        .build();
                okhttp3.Request req = new okhttp3.Request.Builder().url(http).build();
                String httpResult;
                try (okhttp3.Response resp = c.newCall(req).execute()) {
                    String body = resp.body() == null ? "" : resp.body().string();
                    if (resp.code() == 200 && body.contains("yuanxie relay ok")) {
                        httpResult = "第一步 普通连接：正常";
                    } else {
                        httpResult = "第一步 普通连接：异常 HTTP " + resp.code();
                    }
                }

                // 第二步：真正测 WebSocket（这才是实际用的协议）
                String wsResult;
                try {
                    String testUrl = base + "/test" + (System.currentTimeMillis() % 100000);
                    final java.util.concurrent.CountDownLatch latch =
                            new java.util.concurrent.CountDownLatch(1);
                    final StringBuilder note = new StringBuilder();
                    okhttp3.OkHttpClient wc = new okhttp3.OkHttpClient.Builder()
                            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                            .build();
                    okhttp3.Request wreq = new okhttp3.Request.Builder().url(testUrl + "?role=host").build();
                    okhttp3.WebSocket sock = wc.newWebSocket(wreq, new okhttp3.WebSocketListener() {
                        @Override public void onOpen(okhttp3.WebSocket w, okhttp3.Response r) {
                            note.append("第二步 长连接通道：连接成功（握手正常）");
                            try { w.close(1000, "test done"); } catch (Throwable ignored) {}
                            latch.countDown();
                        }
                        @Override public void onFailure(okhttp3.WebSocket w, Throwable t, okhttp3.Response r) {
                            note.append("第二步 长连接通道：失败 — ").append(Signal.describeThrowable(t));
                            if (r != null) note.append("（HTTP ").append(r.code()).append("）");
                            latch.countDown();
                        }
                        @Override public void onClosed(okhttp3.WebSocket w, int code, String reason) {
                            if (latch.getCount() > 0) {
                                note.append("第二步 长连接通道：被关闭 code=").append(code);
                                latch.countDown();
                            }
                        }
                    });
                    boolean done = latch.await(20, java.util.concurrent.TimeUnit.SECONDS);
                    if (!done) {
                        wsResult = "第二步 长连接通道：超时（20 秒没反应）";
                        try { sock.cancel(); } catch (Throwable ignored) {}
                    } else {
                        wsResult = note.toString();
                    }
                } catch (Throwable t) {
                    wsResult = "第二步 长连接通道：异常 — " + Signal.describeThrowable(t);
                }

                result = httpResult + "\n" + wsResult;
            } catch (Throwable t) {
                result = "连不上服务器：" + Signal.describeThrowable(t);
            }
            final String r = result;
            runOnUiThread(() -> {
                btn.setEnabled(true);
                btn.setText("再检查一次");
                setStatus(r);
            });
        }).start();
    }

    private void relayState() {
        boolean ok = RelayConfig.configured(this);
        root.addView(text(ok
                ? "服务器：" + RelayConfig.base(this)
                : "⚠ 还没配服务器地址，请先在设置里部署中继（见 README）", 12, ok ? 0xFF6E7681 : 0xFFFF7B72));

        root.addView(text("被帮助的一方需要打开「无障碍」开关，对方才能替你点屏幕；"
                + "不打开也能被看到画面。全过程随时可点「断开」。", 13, 0xFF6E7681));
    }

    private void setStatus(String s) {
        TextView v = statusView;
        if (v != null) runOnUiThread(() -> v.setText(s));
    }

    // ---------- 被帮助方 ----------
    private void asHost() {
        if (!RelayConfig.configured(this)) {
            Toast.makeText(this, "还没配置中继服务器，先看 README", Toast.LENGTH_LONG).show();
            return;
        }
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
                try {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm == null) throw new IllegalStateException();
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("room", room));
                    Toast.makeText(this, "已复制房间号", Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                    Toast.makeText(this, "复制失败，请手动记下：" + room, Toast.LENGTH_LONG).show();
                }
            });
            root.addView(code);
            root.addView(text("点一下号码即可复制。", 13, 0xFF6E7681));

            Button acc = button("① 打开无障碍权限（让对方能操作）");
            acc.setOnClickListener(v -> openAccessibility());
            root.addView(acc, wide());

            Button share = button(sharing ? "正在分享中…（点此重新开启）" : "② 开始分享屏幕");
            share.setOnClickListener(v -> requestProjection());
            root.addView(share, wide());

            // 声音开关：想省流量或不想被听到时可以关
            Button snd = button(soundOn ? "🔊 声音：一起分享" : "🔇 声音：不分享");
            snd.setOnClickListener(v -> {
                soundOn = !soundOn;
                snd.setText(soundOn ? "🔊 声音：一起分享" : "🔇 声音：不分享");
                Toast.makeText(this, soundOn
                        ? "对方能听到你手机里播放的声音（不含通话）"
                        : "只分享画面，不分享声音", Toast.LENGTH_SHORT).show();
            });
            root.addView(snd, wide());

            if (!AudioShare.supported()) {
                snd.setEnabled(false);
                snd.setText("🔇 这台手机系统版本太低，不支持分享声音");
            }
        }

        statusView = text("正在连接…", 14, 0xFF8B949E);
        root.addView(statusView);

        Button back = button("断开并返回");
        back.setOnClickListener(v -> { disconnect(); buildHome(); });
        root.addView(back, wide());
    }

    private void openAccessibility() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            Toast.makeText(this, "在列表里找到「远协」，打开开关", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "请手动进入 设置 → 无障碍", Toast.LENGTH_LONG).show();
        }
    }

    private void requestProjection() {
        try {
            android.media.projection.MediaProjectionManager mpm =
                    (android.media.projection.MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            if (mpm == null) {
                Toast.makeText(this, "这台手机不支持屏幕分享", Toast.LENGTH_LONG).show();
                return;
            }
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION);
        } catch (Throwable t) {
            Toast.makeText(this, "打不开授权弹窗，请重试", Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PROJECTION && res == RESULT_OK && data != null) {
            Intent i = new Intent(this, ShareService.class);
            i.setAction(ShareService.ACTION_START);
            i.putExtra(ShareService.EXTRA_RESULT_CODE, res);
            i.putExtra(ShareService.EXTRA_RESULT_DATA, data);
            i.putExtra(ShareService.EXTRA_ROOM, room);
            i.putExtra(ShareService.EXTRA_AUDIO, soundOn);
            boolean started = false;
            if (sharing) {
                try { stopService(new Intent(this, ShareService.class)); } catch (Throwable ignored) {}
            }
            // 品牌机（小米/华为/OPPO/vivo 等）在 Android 12+ 会限制后台启动前台服务。
            // 先按标准方式启动，被拒就退一步用普通 startService，再不行才提示用户。
            try {
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(i);
                } else {
                    startService(i);
                }
                started = true;
            } catch (Throwable t1) {
                try {
                    startService(i);
                    started = true;
                } catch (Throwable t2) {
                    started = false;
                }
            }
            sharing = started;
            if (started) {
                setStatus("已开始分享，等待对方连接…"
                        + (ControlService.isReady() ? "" : "（未开无障碍，只能看不能点）"));
            } else {
                setStatus("系统不允许启动屏幕分享。请把「远协」加入后台运行白名单后重试：\n"
                        + "设置 → 应用管理 → 远协 → 省电策略 → 无限制");
            }
        } else if (req == REQ_PROJECTION) {
            setStatus("你取消了屏幕分享");
        }
    }

    // ---------- 协助方 ----------
    private void asGuest() {
        if (!RelayConfig.configured(this)) {
            Toast.makeText(this, "还没配置中继服务器，先看 README", Toast.LENGTH_LONG).show();
            return;
        }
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
                    String r = et.getText().toString().trim().toLowerCase()
                            .replaceAll("[^a-z0-9]", "");
                    if (r.length() < 4) {
                        Toast.makeText(this, "房间号至少 4 位", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (r.length() > 24) {
                        Toast.makeText(this, "房间号太长了", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    room = r;
                    Intent i = new Intent(this, RemoteSession.class);
                    i.putExtra("room", r);
                    try {
                        startActivity(i);
                        d.dismiss();
                    } catch (Throwable t) {
                        // 打不开就明确说，绝不闪退
                        Toast.makeText(this,
                                "打不开协助界面：" + t.getClass().getSimpleName(),
                                Toast.LENGTH_LONG).show();
                    }
                }));
        d.show();
    }

    // ---------- 连接 ----------
    private void connectSignal() {
        if (signal != null) signal.stop();
        signal = new Signal(room, role, RelayConfig.base(this), new Signal.Listener() {
            @Override public void onOpen() {
                signal.sendTag("hello", new JSONObject());
                if ("host".equals(role)) setStatus("已连上服务器，等待对方输入房间号…");
            }
            @Override public void onMessage(JSONObject obj) {
                // 中继发的通知用 t 字段，端上发的用 tag，两种都认
                String tag = obj.optString("tag", obj.optString("t"));
                if ("ready".equals(tag)) {
                    int peers = obj.optInt("peers", 1);
                    setStatus(peers > 1 ? "已连上服务器，双方都在房间里"
                                        : "已连上服务器，等待对方输入房间号…");
                } else if ("hello".equals(tag)) {
                    String from = obj.optString("role", "");
                    if (from.equals(role)) return;   // 自己的回声，忽略
                    if ("guest".equals(from)) {
                        setStatus(sharing ? "对方已进入，正在传画面…" : "对方已进入，请点「② 开始分享屏幕」");
                    } else if ("host".equals(from)) {
                        setStatus("对方（被帮助方）已在线");
                    }
                } else if ("peer".equals(tag)) {
                    boolean online = obj.optBoolean("online", true);
                    setStatus(online ? "对方已进入" : "对方已离开");
                } else if ("bye".equals(tag)) {
                    setStatus("对方已断开");
                } else if ("cmd".equals(tag) || "tapScreen".equals(tag) || "swipeScreen".equals(tag)) {
                    if (!ControlService.isReady()) setStatus("对方在操作，但你没开无障碍，动作被忽略了");
                    ControlService.run(MainActivity.this, obj);
                } else if ("back".equals(tag)) {
                    if (!ControlService.isReady()) setStatus("对方按了返回键，但你没开无障碍");
                    ControlService.pressBack();
                }
            }
            @Override public void onClosed(String why) { setStatus(why); }
        });
        signal.start();
    }

    private void disconnect() {
        sharing = false;
        if (signal != null) {
            try { signal.sendTag("bye", new JSONObject()); } catch (Throwable ignored) {}
            signal.stop();
        }
        signal = null;
        if (sharing) {
            stopService(new Intent(this, ShareService.class));
            sharing = false;
        }
    }

    @Override protected void onResume() {
        super.onResume();
        // 从设置页开完无障碍回来，刷新提示
        if (statusView != null && sharing && !ShareService.isRunning()) {
            sharing = false;
            setStatus("屏幕分享已经停了，请重新点「开始分享屏幕」");
            return;
        }
        if (statusView != null && sharing) {
            setStatus(ControlService.isReady()
                    ? "无障碍已开启，对方现在可以操作你的屏幕"
                    : "无障碍没开，对方只能看不能点");
        }
    }

    @Override protected void onDestroy() {
        if (current == this) current = null;
        try { if (peerReceiver != null) unregisterReceiver(peerReceiver); } catch (Throwable ignored) {}
        super.onDestroy();
        disconnect();
    }
}
