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
import android.widget.ImageView;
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
    /** 申请录音权限（开麦克风让对方听见说话） */
    private TextView diagView;
    private final android.os.Handler diagHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable diagTick = new Runnable() {
        @Override public void run() {
            try {
                if (diagView != null) {
                    ShareService svc = liveService;
                    diagView.setText(svc == null
                            ? "运行状态：分享服务未运行"
                            : svc.statLine());
                }
            } catch (Throwable ignored) {}
            diagHandler.postDelayed(this, 1000);
        }
    };

    private void startDiagTick() {
        diagHandler.removeCallbacks(diagTick);
        diagHandler.postDelayed(diagTick, 1000);
    }

    private static final int REQ_MIC = 1002;
    /** 申请通知权限：分享中那条「正在分享屏幕」必须看得见 */
    private static final int REQ_NOTIFY = 1003;
    /** 崩溃日志只装一次 */
    private static boolean crashLoggerInstalled = false;
    public static final String EXTRA_RESUME_SHARE = "resume_share";
    public static final String EXTRA_ROOM = "resume_room";
    private boolean soundOn = true;
    /** 开始分享时想不想同时开麦 */
    private boolean micWant = false;
    /** 麦克风那一行的容器，用来改底色表示「正在开麦」 */
    private LinearLayout micRowView;
    /** 是否在房间页（决定返回键行为） */
    private boolean inRoom;
    private boolean inRoomHost;
    /** 房间页顶部的状态胶囊 */
    private TextView statusPill;

    private Signal signal;
    private String role;
    private String room;
    /** 直连配对码（每次开分享随机一个 4 位数，防止同网络里的陌生人连进来） */
    private String directCode = "";
    private boolean sharing;
    /** 开始分享的时刻。startForegroundService 是异步的，判定服务在不在要给一点宽限 */
    private long sharingSince = 0;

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

    /**
     * 装上崩溃日志。
     *
     * 为什么需要：品牌机上闪退经常在崩溃缓冲区里找不到记录，
     * 排查时只能靠猜。有了这一行，崩溃堆栈会稳定地写进 logcat，
     * 一看就知道是谁抛的什么异常。
     */
    private static void installCrashLogger() {
        if (crashLoggerInstalled) return;
        crashLoggerInstalled = true;
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                android.util.Log.e("yuanxie", "崩溃线程 " + t.getName(), e);
            } catch (Throwable ignored) {}
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    /** 麦克风开/关状态变化（服务那边通知过来） */
    public void onMicChanged(boolean on) {
        runOnUiThread(() -> {
            syncMicUi(on);
            if (on) setStatus("麦克风已开：对方能听见你说话");
        });
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        installCrashLogger();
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
    private int dp(float v) { return Ui.dp(this, v); }

    private void buildHome() {
        inRoom = false;
        joinPage = false;
        statusPill = null;
        micRowView = null;
        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        sc.setBackground(Ui.vGradient(this, Ui.BG_TOP, Ui.BG, 0));

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(28));
        sc.addView(root);
        setContentView(sc);

        // 顶部品牌区：图标 + 名字 + 一句话说明
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(android.view.Gravity.CENTER_VERTICAL);
        top.addView(Ui.iconBadge(this, R.drawable.ic_share_screen, 0xFFFFFFFF,
                Ui.PRIMARY, 52));
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        nlp.leftMargin = dp(14);
        top.addView(names, nlp);
        names.addView(Ui.label(this, "远协", 26, Ui.TEXT, true));
        TextView tag = Ui.label(this, "远程协助 · 看得到 · 点得到", 13, Ui.TEXT_2);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(3);
        names.addView(tag, tlp);
        root.addView(top);

        root.addView(Ui.gap(this, 26));

        // 两个身份入口：做成大卡片，比原来的灰按钮清楚
        LinearLayout helpMe = Ui.actionCard(this, R.drawable.ic_share_screen,
                "我要被帮助", "把屏幕分享给对方，让对方看着并替我操作",
                Ui.PRIMARY, this::asHost);
        root.addView(helpMe, Ui.wide(this, 0));

        root.addView(Ui.gap(this, 12));

        LinearLayout helpOther = Ui.actionCard(this, R.drawable.ic_control,
                "我要帮人", "输入对方的房间号，能看到画面并直接点击",
                Ui.GREEN, this::asGuest);
        root.addView(helpOther, Ui.wide(this, 0));

        root.addView(Ui.gap(this, 24));

        // 服务器状态
        LinearLayout srv = Ui.card(this);
        LinearLayout srvRow = new LinearLayout(this);
        srvRow.setOrientation(LinearLayout.HORIZONTAL);
        srvRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        boolean ok = RelayConfig.configured(this);
        srvRow.addView(Ui.iconBadge(this, R.drawable.ic_link,
                ok ? Ui.GREEN : Ui.AMBER, Ui.withAlpha(ok ? Ui.GREEN : Ui.AMBER, 0.14f), 36));
        LinearLayout srvCol = new LinearLayout(this);
        srvCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams sclp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        sclp.leftMargin = dp(12);
        srvRow.addView(srvCol, sclp);
        srvCol.addView(Ui.label(this, ok ? "服务器已就绪" : "还没配置服务器", 14, Ui.TEXT, true));
        TextView addr = Ui.label(this,
                ok ? RelayConfig.base(this) : "请先部署中继，详见 README", 11.5f, Ui.TEXT_3);
        addr.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        al.topMargin = dp(3);
        srvCol.addView(addr, al);
        srvRow.addView(Ui.pill(this, ok ? "在线" : "未配置", ok ? Ui.GREEN : Ui.AMBER));
        srv.addView(srvRow);

        srv.addView(Ui.gap(this, 12));

        TextView diag = Ui.outlineButton(this, "检查服务器连接", Ui.PRIMARY);
        diag.setOnClickListener(v -> runSelfCheck(diag));
        srv.addView(diag, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(srv);

        // 首页也需要一个能显示文字的地方：检查服务器连接的结果就显示在这
        statusView = Ui.label(this, "", 12, Ui.TEXT_2);
        statusView.setLineSpacing(dp(4), 1f);
        statusView.setVisibility(android.view.View.GONE);
        root.addView(statusView, Ui.wide(this, 14));

        root.addView(Ui.gap(this, 16));

        TextView hint = Ui.label(this,
                "被帮助的一方要打开「无障碍」，对方才能替你点屏幕；不开也能被看到画面。"
                        + "全程随时可以点「断开」。", 12, Ui.TEXT_3);
        hint.setLineSpacing(dp(4), 1f);
        root.addView(hint);
    }

    /** 一步一步测中继，失败在哪步就报哪步，不用猜。 */
    private void runSelfCheck(TextView btn) {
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

    private void setStatus(String s) {
        TextView v = statusView;
        if (v != null) runOnUiThread(() -> {
            v.setText(s);
            v.setVisibility(s == null || s.isEmpty()
                    ? android.view.View.GONE : android.view.View.VISIBLE);
        });
        // 顺手更新顶部胶囊，让用户在滚动上方也能看到当前状态
        if (statusPill != null) {
            String t = s;
            boolean bad = t.startsWith("⚠") || t.contains("失败") || t.contains("不允许")
                    || t.contains("断开") || t.contains("连不上");
            // 「已连上服务器…」这种最常见的正常状态以前匹配不上，
            // 于是明明一切正常，胶囊却一直显示「连接中…」
            boolean good = t.contains("已开") || t.contains("已进入") || t.contains("已开始")
                    || t.contains("已连上") || t.contains("在线") || t.contains("已就绪")
                    || t.contains("正常");
            runOnUiThread(() -> {
                if (statusPill == null) return;
                if (bad) setPill("需要注意", Ui.AMBER);
                else if (good) setPill("已连接", Ui.GREEN);
                else setPill("连接中…", Ui.AMBER);
            });
        }
    }

    // ---------- 被帮助方 ----------
    private void asHost() {
        if (!RelayConfig.configured(this)) {
            Toast.makeText(this, "还没配置中继服务器，先看 README", Toast.LENGTH_LONG).show();
            return;
        }
        role = "host";
        room = Signal.randomRoom();
        directCode = String.format(java.util.Locale.US, "%04d",
                new java.util.Random().nextInt(10000));
        renderRoom(true);
        connectSignal();
        // 通知权限：分享中那条「正在分享屏幕」的提示必须看得见，
        // 不然用户不知道自己的屏幕正在被共享 —— 这是隐私底线。
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIFY);
            } catch (Throwable ignored) {}
        }
    }

    private void renderRoom(boolean host) {
        inRoom = true;
        inRoomHost = host;

        // 房间页也换成可滚动的整页，和首页同一套底色
        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        sc.setBackground(Ui.vGradient(this, Ui.BG_TOP, Ui.BG, 0));
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(28));
        sc.addView(root);
        setContentView(sc);

        // ---- 顶栏：返回箭头 + 标题 + 状态 ----
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(android.view.Gravity.CENTER_VERTICAL);

        ImageView backIcon = new ImageView(this);
        backIcon.setImageResource(R.drawable.ic_back);
        backIcon.setColorFilter(Ui.TEXT);
        LinearLayout backWrap = new LinearLayout(this);
        backWrap.setGravity(android.view.Gravity.CENTER);
        backWrap.setBackground(Ui.pressable(Ui.round(this, Ui.SURFACE, 12, Ui.BORDER, 1),
                Ui.withAlpha(0xFFFFFFFF, 0.10f)));
        int bs = dp(40);
        backWrap.addView(backIcon, new LinearLayout.LayoutParams(dp(20), dp(20)));
        backWrap.setLayoutParams(new LinearLayout.LayoutParams(bs, bs));
        backWrap.setClickable(true);
        backWrap.setOnClickListener(v -> leaveRoom());
        bar.addView(backWrap);

        LinearLayout barCol = new LinearLayout(this);
        barCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams bclp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bclp.leftMargin = dp(12);
        bar.addView(barCol, bclp);
        barCol.addView(Ui.label(this, host ? "等待对方进入" : "房间 " + room, 18, Ui.TEXT, true));
        statusPill = Ui.pill(this, "连接中…", Ui.AMBER);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(4);
        barCol.addView(statusPill, plp);

        root.addView(bar);
        root.addView(Ui.gap(this, 18));

        if (host) {
            // ---- 房间号卡片：号码是主角，做成大号可点复制 ----
            LinearLayout codeCard = Ui.card(this);
            codeCard.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
            codeCard.setBackground(Ui.round(this, Ui.SURFACE, 20, Ui.withAlpha(Ui.PRIMARY, 0.5f), 1));
            codeCard.addView(Ui.label(this, "把下面这串号念给对方", 12.5f, Ui.TEXT_2));

            TextView code = Ui.label(this, room, 40,
                    Ui.PRIMARY, true);
            code.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            code.setLetterSpacing(0.12f);
            code.setTextIsSelectable(true);
            code.setGravity(android.view.Gravity.CENTER);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            clp.topMargin = dp(10);
            codeCard.addView(code, clp);

            LinearLayout copyRow = new LinearLayout(this);
            copyRow.setGravity(android.view.Gravity.CENTER);
            TextView copy = Ui.label(this, "  点击复制  ", 12, Ui.PRIMARY, true);
            copy.setBackground(Ui.pressable(Ui.round(this, Ui.withAlpha(Ui.PRIMARY, 0.14f), 999),
                    Ui.withAlpha(Ui.PRIMARY, 0.25f)));
            copy.setPadding(dp(14), dp(7), dp(14), dp(7));
            copy.setOnClickListener(v -> copyRoom());
            LinearLayout.LayoutParams cplp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            cplp.topMargin = dp(10);
            copyRow.addView(copy, cplp);
            codeCard.addView(copyRow);
            code.setOnClickListener(v -> copyRoom());

            root.addView(codeCard);
            root.addView(Ui.gap(this, 14));

            // ---- 直连卡片：同一 WiFi / 组网时用，画面不走中继，延迟低一个档 ----
            LinearLayout dc = Ui.card(this);
            dc.addView(Ui.label(this, "直连（更快，可选）", 14.5f, Ui.TEXT, true));
            TextView dsub = Ui.label(this,
                    "两台手机连同一个 WiFi，或都装了 ZeroTier 这类组网工具时，"
                            + "让对方输下面这个地址，画面就不绕中继了。",
                    12, Ui.TEXT_2);
            dsub.setLineSpacing(dp(3), 1f);
            dc.addView(dsub, Ui.wide(this, 6));

            java.util.List<String> addrs = DirectLink.localAddresses(DirectLink.DEFAULT_PORT);
            if (addrs.isEmpty()) {
                dc.addView(Ui.label(this, "现在没检测到可用地址：先连上 WiFi 或组网 App", 12, Ui.AMBER),
                        Ui.wide(this, 10));
            } else {
                int shown = Math.min(3, addrs.size());
                for (int i = 0; i < shown; i++) {
                    final String a = addrs.get(i);
                    TextView row = Ui.label(this, a, 15, Ui.PRIMARY, true);
                    row.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                    row.setTextIsSelectable(true);
                    row.setPadding(0, dp(9), 0, dp(9));
                    row.setOnClickListener(v -> copyText(a));
                    dc.addView(row);
                }
                dc.addView(Ui.label(this, "点一下地址就能复制，发给对方", 11.5f, Ui.TEXT_3),
                        Ui.wide(this, 2));
            }

            LinearLayout codeRow = new LinearLayout(this);
            codeRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
            codeRow.addView(Ui.label(this, "配对码  ", 13, Ui.TEXT_2));
            TextView coder = Ui.label(this, directCode, 20, Ui.TEXT, true);
            coder.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            coder.setLetterSpacing(0.18f);
            coder.setTextIsSelectable(true);
            coder.setOnClickListener(v -> copyText(directCode));
            codeRow.addView(coder);
            dc.addView(codeRow, Ui.wide(this, 8));

            root.addView(dc);
            root.addView(Ui.gap(this, 14));

            // ---- 三步设置卡片 ----
            LinearLayout cfg = Ui.card(this);

            // ① 无障碍
            cfg.addView(Ui.switchRow(this, R.drawable.ic_accessibility,
                    "让对方能操作屏幕", ControlService.isReady() ? "无障碍已开启" : "还没开，点了去系统设置里打开",
                    ControlService.isReady(), (btn, checked) -> {
                        if (!checked) {
                            btn.setChecked(true);   // 这里不是开关，点了只是跳过去
                        }
                        openAccessibility();
                    }));

            cfg.addView(divider());

            // ② 分享屏幕
            // 这个开关就是「正在分享 / 没在分享」的意思，所以必须分方向处理：
            // 打开时才去申请录屏授权；关掉时直接停止分享。
            // 以前两个方向都调 requestProjection()，用户想关掉时反而弹出授权界面，
            // 而且关掉其实并没有真的停 —— 体验很怪。
            LinearLayout shareRow = Ui.switchRow(this, R.drawable.ic_share_screen,
                    "分享屏幕", sharing ? "正在分享中，关掉就会立刻停止" : "点一下开始分享，随时可停",
                    sharing, (btn, checked) -> {
                        if (checked) {
                            requestProjection();
                        } else {
                            // 在开关回调里直接重画界面有风险，交给消息队列稍后执行
                            btn.post(MainActivity.this::stopSharing);
                        }
                    });
            cfg.addView(shareRow);

            cfg.addView(divider());

            // ③ 手机里的声音
            LinearLayout sndRow = Ui.switchRow(this, R.drawable.ic_speaker,
                    "同时分享手机里的声音", AudioShare.supported()
                            ? "对方能听到你手机上播放的声音" : "这台手机系统版本太低，不支持",
                    soundOn && AudioShare.supported(), (btn, checked) -> {
                        if (!AudioShare.supported()) {
                            btn.setChecked(false);
                            return;
                        }
                        soundOn = checked;
                        Toast.makeText(this, soundOn
                                ? "对方能听到你手机里播放的声音"
                                : "只分享画面，不分享声音", Toast.LENGTH_SHORT).show();
                    });
            if (!AudioShare.supported()) sndRow.setAlpha(0.5f);
            cfg.addView(sndRow);

            cfg.addView(divider());

            // ④ 麦克风
            LinearLayout micRow = Ui.switchRow(this, R.drawable.ic_mic,
                    "语音通话（我的麦克风）", micWant
                            ? "已开：对方能听见你说话" : "关着：对方完全听不到你说话",
                    micWant, (btn, checked) -> {
                        if (checked != micWant) toggleMic();
                        else btn.setChecked(micWant);
                    });
            micRowView = micRow;
            if (micWant) {
                micRow.setBackground(Ui.round(this, Ui.withAlpha(Ui.GREEN, 0.08f), 12));
            }
            cfg.addView(micRow);

            root.addView(cfg);

            root.addView(Ui.gap(this, 12));
            TextView note = Ui.label(this,
                    "开麦后手机通知栏会一直显示，随时能确认状态；关掉就彻底不再采集。",
                    11.5f, Ui.TEXT_3);
            note.setLineSpacing(dp(4), 1f);
            root.addView(note);

            // 运行状态：把抓帧/发送的真实计数直接显示出来。
            // 这台机的系统日志读不到，只能靠界面把数字摊开，
            // 否则判断卡在哪一环就全靠猜。
            diagView = Ui.label(this, "运行状态读取中…", 10.5f, Ui.TEXT_3);
            diagView.setLineSpacing(dp(3), 1f);
            diagView.setTypeface(android.graphics.Typeface.MONOSPACE);
            root.addView(diagView);
            startDiagTick();
        }

        root.addView(Ui.gap(this, 18));

        // ---- 状态说明（连接结果、错误原因都显示在这） ----
        LinearLayout st = Ui.card(this);
        statusView = Ui.label(this,
                "正在连接…", 13, Ui.TEXT_2);
        statusView.setLineSpacing(dp(4), 1f);
        st.addView(statusView);
        root.addView(st);

        root.addView(Ui.gap(this, 20));

        // ---- 断开按钮：单独一行，红色描边，不抢视觉但一眼能找到 ----
        TextView back = Ui.dangerButton(this, "断开并返回");
        back.setOnClickListener(v -> {
            String who = inRoomHost ? "停止分享" : "退出观看";
            String msg = inRoomHost
                    ? "断开后对方将看不到你的屏幕，麦克风也会关闭。"
                    : "断开后你就看不到对方的屏幕了。";
            new android.app.AlertDialog.Builder(this, R.style.Theme_YuanXie_Dialog)
                    .setTitle("要" + who + "吗？")
                    .setMessage(msg)
                    .setNegativeButton("继续连着", null)
                    .setPositiveButton("断开", (d, w) -> leaveRoom())
                    .show();
        });
        root.addView(back);
    }

    /** 统一的分隔线 */
    private android.view.View divider() {
        android.view.View v = new android.view.View(this);
        v.setBackgroundColor(Ui.BORDER);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.6f)));
        p.topMargin = dp(2);
        p.bottomMargin = dp(2);
        v.setLayoutParams(p);
        return v;
    }

    /** 复制任意文本（直连地址 / 配对码） */
    private void copyText(String text) {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null) throw new IllegalStateException();
            cm.setPrimaryClip(android.content.ClipData.newPlainText("yuanxie", text));
            Toast.makeText(this, "已复制：" + text, Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败，请手动记下：" + text, Toast.LENGTH_LONG).show();
        }
    }

    /** 复制房间号，失败也要让用户能看见号码 */
    private void copyRoom() {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null) throw new IllegalStateException();
            cm.setPrimaryClip(android.content.ClipData.newPlainText("room", room));
            Toast.makeText(this, "已复制房间号", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败，请手动记下：" + room, Toast.LENGTH_LONG).show();
        }
    }

    /**
     * 离开房间：先断开，再回首页。
     * 返回键和「断开并返回」按钮都走这里，保证行为一致。
     */
    private void leaveRoom() {
        disconnect();
        buildHome();
    }

    /**
     * 系统返回键。
     *
     * 以前在房间里按返回是直接退出 App（因为房间页不是独立 Activity，
     * 系统按默认逻辑就把整个界面关了）。现在改成：在房间里就回首页，
     * 在首页才真正退出。这样和用户对「返回上一级」的直觉一致。
     */
    @Override public void onBackPressed() {
        if (joinPage) {
            joinPage = false;
            buildHome();
            return;
        }
        if (inRoom) {
            // 房间里有正在进行的分享/连接，先确认一下，别手滑断开
            String msg = inRoomHost
                    ? "断开后对方将看不到你的屏幕，麦克风也会关闭。"
                    : "断开后你就看不到对方的屏幕了。";
            new android.app.AlertDialog.Builder(this, R.style.Theme_YuanXie_Dialog)
                    .setTitle("要返回吗？")
                    .setMessage(msg)
                    .setNegativeButton("继续连着", null)
                    .setPositiveButton("断开并返回", (d, w) -> leaveRoom())
                    .show();
            return;
        }
        super.onBackPressed();
    }

    /** 房间页顶部状态胶囊跟着连接状态变 */
    private void setPill(String text, int color) {
        TextView p = statusPill;
        if (p == null) return;
        runOnUiThread(() -> {
            p.setText(text);
            p.setTextColor(color);
            p.setBackground(Ui.round(this, Ui.withAlpha(color, 0.15f), 999));
        });
    }

    private static String micLabel(boolean on) {
        return on ? "麦克风：开" : "麦克风：关";
    }

    /**
     * 把麦克风开关的界面状态跟真实状态对齐。
     * 服务那边（通知栏、别的入口）改了状态，界面跟着变，不会显示错的。
     */
    private void syncMicUi(boolean on) {
        runOnUiThread(() -> {
            android.widget.Switch sw = Ui.switchIn(micRowView);
            if (sw != null) sw.setChecked(on);
            TextView sub = Ui.subIn(sw);
            if (sub != null) {
                sub.setText(on ? "已开：对方能听见你说话" : "关着：对方完全听不到你说话");
                sub.setTextColor(on ? Ui.GREEN : Ui.TEXT_2);
            }
            if (micRowView != null) {
                micRowView.setBackground(on
                        ? Ui.round(this, Ui.withAlpha(Ui.GREEN, 0.08f), 12)
                        : null);
            }
        });
    }

    /**
     * 麦克风开关。
     *
     * 规则：没给录音权限就先要权限，给了才真的开麦。
     * 开麦是把手机麦克风采集的声音发给对方——这是隐私敏感动作，
     * 所以从来不自动开，必须用户亲手点。
     */
    private void toggleMic() {
        if (micWant) {
            // 关麦
            micWant = false;
            syncMicUi(false);
            ShareService svc = liveService;
            if (svc != null) {
                try { svc.stopMic(); } catch (Throwable ignored) {}
            } else {
                ShareService.MIC_ON = false;
                micCommand(false);
            }
            setStatus("麦克风已关，对方听不到你这边");
            return;
        }

        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        micWant = true;
        syncMicUi(true);
        if (sharing) {
            ShareService svc = liveService;
            if (svc != null) {
                svc.startMic();
                setStatus("麦克风已开：对方能听见你说话");
            } else if (ShareService.isRunning()) {
                // 服务在跑但实例没拿到：用指令送达，别让用户以为开了其实没开
                micCommand(true);
                setStatus("麦克风已开：对方能听见你说话");
            } else {
                // 服务还没跑起来，等点了「开始分享屏幕」再一起带上
                setStatus("点了「开始分享屏幕」后麦克风就会打开");
            }
        } else {
            setStatus("点了「开始分享屏幕」后麦克风就会打开");
        }
    }

    /** 当前正在跑的服务实例（服务启动时登记，停了就清掉） */
    static volatile ShareService liveService;

    /**
     * 拿不到服务实例时，用 startService 把开关指令送进去。
     * 这样即使界面被系统重建、服务还在后台跑，麦克风也能正常切换。
     */
    private void micCommand(boolean on) {
        try {
            Intent i = new Intent(this, ShareService.class);
            i.setAction(ShareService.ACTION_MIC);
            i.putExtra(ShareService.EXTRA_MIC, on);
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) {}
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_NOTIFY) {
            // 给不给都能用，只是通知栏看不看得见的区别，不用打扰用户
            return;
        }
        if (req == REQ_MIC) {
            boolean ok = res != null && res.length > 0
                    && res[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (ok) {
                micWant = true;
                syncMicUi(true);
                ShareService svc = liveService;
                if (svc != null) svc.startMic();
                else if (ShareService.isRunning()) micCommand(true);
                setStatus("麦克风已开：对方能听见你说话");
            } else {
                micWant = false;
                syncMicUi(false);
                setStatus("没给录音权限，对方听不到你说话（画面不受影响）");
            }
        }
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
            i.putExtra(ShareService.EXTRA_DIRECT_PORT, DirectLink.DEFAULT_PORT);
            i.putExtra(ShareService.EXTRA_DIRECT_CODE, directCode);
            i.putExtra(ShareService.EXTRA_AUDIO, soundOn);
            // 麦克风默认不传 true：只有用户亲手点开过麦克风，这次分享才带麦
            i.putExtra(ShareService.EXTRA_MIC, micWant);
            boolean started = false;
            // 旧服务可能因为各种原因还在跑（换了房间、上次没停干净）。
            // 它不解掉，新的录制授权会被它的 onStartCommand 直接忽略掉。
            if (sharing || ShareService.isRunning()) {
                try { stopService(new Intent(this, ShareService.class)); } catch (Throwable ignored) {}
            }
            // 交棒：接下来由 ShareService 独占 host 这条连接
            releaseSignal();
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
            sharingSince = started ? System.currentTimeMillis() : 0;
            // 重画一次，让「分享屏幕」开关如实反映 sharing 的状态。
            // 之前授权成功后开关停在用户手点的那一下，取消授权也照样显示成开，
            // 看起来就像「明明开了却说没开」。
            renderRoom(true);
            if (started) {
                setStatus("已开始分享，等待对方连接…"
                        + (ControlService.isReady() ? "" : "（未开无障碍，只能看不能点）"));
            } else {
                connectSignal();   // 没起来就把连接收回来，别让房间变成没人在线
                setStatus("系统不允许启动屏幕分享。请把「远协」加入后台运行白名单后重试：\n"
                        + "设置 → 应用管理 → 远协 → 省电策略 → 无限制");
            }
        } else if (req == REQ_PROJECTION) {
            renderRoom(true);      // 取消授权，开关要跟着弹回去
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
        showJoinPage();
    }

    /**
     * 输入房间号的整页界面。
     * 用整页而不是弹窗：键盘弹出来不会把输入框挤没，
     * 而且能直接看到说明文字，比一个光秃秃的对话框友好。
     */
    private void showJoinPage() {
        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        sc.setBackground(Ui.vGradient(this, Ui.BG_TOP, Ui.BG, 0));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(18), dp(20), dp(28));
        sc.addView(box);
        setContentView(sc);
        root = box;

        // 顶栏：返回
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(android.view.Gravity.CENTER_VERTICAL);
        ImageView ic = new ImageView(this);
        ic.setImageResource(R.drawable.ic_back);
        ic.setColorFilter(Ui.TEXT);
        LinearLayout backWrap = new LinearLayout(this);
        backWrap.setGravity(android.view.Gravity.CENTER);
        backWrap.setBackground(Ui.pressable(Ui.round(this, Ui.SURFACE, 12, Ui.BORDER, 1),
                Ui.withAlpha(0xFFFFFFFF, 0.10f)));
        backWrap.addView(ic, new LinearLayout.LayoutParams(dp(20), dp(20)));
        int bs = dp(40);
        backWrap.setLayoutParams(new LinearLayout.LayoutParams(bs, bs));
        backWrap.setClickable(true);
        backWrap.setOnClickListener(v -> buildHome());
        bar.addView(backWrap);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = dp(12);
        bar.addView(Ui.label(this, "加入房间", 18, Ui.TEXT, true), blp);
        box.addView(bar);

        box.addView(Ui.gap(this, 26));

        box.addView(Ui.label(this, "输入对方的房间号", 24, Ui.TEXT, true));
        TextView sub = Ui.label(this, "对方点「我要被帮助」后，屏幕上会显示一串号码，照着输进来即可。",
                13, Ui.TEXT_2);
        sub.setLineSpacing(dp(4), 1f);
        box.addView(sub, Ui.wide(this, 8));

        box.addView(Ui.gap(this, 22));

        // 输入框：大号、居中、等宽，输号码时一眼看清
        EditText et = new EditText(this);
        et.setHint("例如 a3k9f2");
        et.setHintTextColor(Ui.TEXT_3);
        et.setTextSize(26);
        et.setTextColor(Ui.TEXT);
        et.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        et.setGravity(android.view.Gravity.CENTER);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        et.setBackground(Ui.round(this, Ui.SURFACE, 16, Ui.withAlpha(Ui.PRIMARY, 0.45f), 1));
        et.setPadding(dp(16), dp(18), dp(16), dp(18));
        et.setSingleLine(true);
        box.addView(et);

        box.addView(Ui.gap(this, 18));

        TextView go = Ui.primaryButton(this, "连接");
        go.setOnClickListener(v -> joinWith(et.getText().toString()));
        box.addView(go, Ui.wide(this, 0));

        box.addView(Ui.gap(this, 24));

        // ---- 直连入口：对方报了地址和配对码时走这条，延迟低一个档 ----
        LinearLayout dcard = Ui.card(this);
        dcard.addView(Ui.label(this, "用直连（更快）", 14.5f, Ui.TEXT, true));
        TextView dtip = Ui.label(this,
                "对方屏幕上有「直连」地址和 4 位配对码。两人连同一个 WiFi、或都装了组网工具时用这个，画面不绕中继。",
                11.5f, Ui.TEXT_2);
        dtip.setLineSpacing(dp(3), 1f);
        dcard.addView(dtip, Ui.wide(this, 6));

        EditText daddr = new EditText(this);
        daddr.setHint("对方地址，如 192.168.1.7:21555");
        daddr.setHintTextColor(Ui.TEXT_3);
        daddr.setTextSize(15);
        daddr.setTextColor(Ui.TEXT);
        daddr.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        daddr.setBackground(Ui.round(this, Ui.SURFACE, 12, Ui.withAlpha(Ui.PRIMARY, 0.35f), 1));
        daddr.setPadding(dp(14), dp(12), dp(14), dp(12));
        daddr.setSingleLine(true);
        dcard.addView(daddr, Ui.wide(this, 10));

        EditText dcode = new EditText(this);
        dcode.setHint("4 位配对码");
        dcode.setHintTextColor(Ui.TEXT_3);
        dcode.setTextSize(15);
        dcode.setTextColor(Ui.TEXT);
        dcode.setInputType(InputType.TYPE_CLASS_NUMBER);
        dcode.setBackground(Ui.round(this, Ui.SURFACE, 12, Ui.withAlpha(Ui.PRIMARY, 0.35f), 1));
        dcode.setPadding(dp(14), dp(12), dp(14), dp(12));
        dcode.setSingleLine(true);
        dcard.addView(dcode, Ui.wide(this, 8));

        TextView dgo = Ui.outlineButton(this, "直连", Ui.PRIMARY);
        dgo.setOnClickListener(v -> joinDirect(daddr.getText().toString(), dcode.getText().toString()));
        dcard.addView(dgo, Ui.wide(this, 10));

        box.addView(dcard);

        box.addView(Ui.gap(this, 14));

        statusView = Ui.label(this, "", 12, Ui.TEXT_2);
        statusView.setLineSpacing(dp(4), 1f);
        statusView.setVisibility(android.view.View.GONE);
        box.addView(statusView);

        // 回车直接连
        et.setOnEditorActionListener((v, actionId, ev) -> {
            joinWith(et.getText().toString());
            return true;
        });

        // 自动弹键盘并聚焦，少一次点击
        et.requestFocus();
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(et, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) {}

        // 输入页也支持返回键回首页
        joinPage = true;
    }

    /** 是否在「加入房间」输入页（决定返回键行为） */
    private boolean joinPage;

    /**
     * 直连：对方报了「地址 + 配对码」。
     *
     * 地址形如 192.168.1.7:21555、[2408:...]:21555；不写端口就按默认 21555。
     */
    private void joinDirect(String rawAddr, String rawCode) {
        String[] hp = DirectLink.parseAddress(rawAddr);
        if (hp == null || hp[0] == null || hp[0].isEmpty()) {
            setStatus("地址填错了，形如 192.168.1.7:21555");
            return;
        }
        String code = rawCode == null ? "" : rawCode.trim().replaceAll("[^0-9]", "");
        if (code.length() != 4) {
            setStatus("配对码是对方屏幕上那 4 位数字");
            return;
        }
        int port;
        try {
            port = Integer.parseInt(hp[1]);
        } catch (Throwable t) {
            port = DirectLink.DEFAULT_PORT;
        }
        if (port <= 0 || port > 65535) {
            setStatus("端口不对，21555 就行");
            return;
        }
        joinPage = false;
        Intent i = new Intent(this, RemoteSession.class);
        i.putExtra("direct_addr", hp[0]);
        i.putExtra("direct_port", port);
        i.putExtra("direct_code", code);
        try {
            startActivity(i);
        } catch (Throwable t) {
            joinPage = true;
            setStatus("打不开协助界面：" + t.getClass().getSimpleName());
        }
    }

    private void joinWith(String raw) {
        String r = raw == null ? "" : raw.trim().toLowerCase().replaceAll("[^a-z0-9]", "");
        if (r.length() < 4) {
            setStatus("房间号至少 4 位，请检查一下");
            return;
        }
        if (r.length() > 24) {
            setStatus("房间号太长了，请检查一下");
            return;
        }
        room = r;
        joinPage = false;
        Intent i = new Intent(this, RemoteSession.class);
        i.putExtra("room", r);
        try {
            startActivity(i);
        } catch (Throwable t) {
            joinPage = true;
            setStatus("打不开协助界面：" + t.getClass().getSimpleName());
        }
    }

    // ---------- 连接 ----------
    private void connectSignal() {
        if (signal != null) signal.stop();
        signal = new Signal(this, room, role, RelayConfig.base(this), new Signal.Listener() {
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

    /** 停止分享屏幕。开关关掉时走这里，和「断开」是两回事。 */
    private void stopSharing() {
        if (!sharing && !ShareService.isRunning()) {
            renderRoom(true);   // 状态本来就是停的，只要把界面刷对
            setStatus("已停止分享屏幕");
            return;
        }
        sharing = false;
        sharingSince = 0;
        try { stopService(new Intent(this, ShareService.class)); } catch (Throwable ignored) {}
        renderRoom(true);
        setStatus("已停止分享屏幕");
    }

    private void disconnect() {
        // 注意顺序：以前先把 sharing 置成 false 再判断 if (sharing)，
        // 条件永远不成立，结果点了「断开并返回」分享服务还在后台跑、还连着中继：
        // 对面会一直显示「已在线」，而且这条残留连接还会和之后的连接互相顶掉，
        // 画面就再也传不过去了。
        boolean wasSharing = sharing;
        sharing = false;
        releaseSignal();
        if (wasSharing || ShareService.isRunning()) {
            try { stopService(new Intent(this, ShareService.class)); } catch (Throwable ignored) {}
        }
    }

    /**
     * 主动让出中继连接。
     *
     * 中继规定同角色只能有一条连接：新连接会把同角色的旧连接顶掉。
     * 界面和分享服务都是以 host 身份连的，所以必须保证同一时刻只有一条活着 ——
     * 交给分享服务之前，界面这边要先让出去，否则两条 host 连接会互相顶来顶去，
     * 对面能看到「已在线」，但画面永远传不过去。
     */
    private void releaseSignal() {
        if (signal != null) {
            try { signal.sendTag("bye", new JSONObject()); } catch (Throwable ignored) {}
            try { signal.stop(); } catch (Throwable ignored) {}
            signal = null;
        }
    }

    @Override protected void onResume() {
        super.onResume();
        // 从设置页开完无障碍回来，刷新提示。
        // 给 3 秒宽限：startForegroundService 是异步的，从录屏授权界面回来时
        // 服务可能还没跑到 onStartCommand，此刻判定「已停止」会误报，
        // 还会把 sharing 置成 false，导致开关显示开着、文字却说已经停了。
        if (statusView != null && sharing && !ShareService.isRunning()
                && System.currentTimeMillis() - sharingSince > 3000) {
            sharing = false;
            sharingSince = 0;
            renderRoom(true);   // 让开关跟着回到「关」
            setStatus("屏幕分享已经停了，请重新点「分享屏幕」");
            return;
        }
        if (statusView != null && sharing) {
            setStatus(ControlService.isReady()
                    ? "无障碍已开启，对方现在可以操作你的屏幕"
                    : "无障碍没开，对方只能看不能点");
            return;
        }
        // 分享没在跑而界面还留在房间里，就把连接收回来。
        // 少了这一步，界面会一直显示「已连上服务器」但其实一条连接都没有。
        if (inRoom && inRoomHost && !sharing && signal == null && statusView != null) {
            connectSignal();
        }
    }

    @Override protected void onDestroy() {
        try { diagHandler.removeCallbacks(diagTick); } catch (Throwable ignored) {}
        if (current == this) current = null;
        try { if (peerReceiver != null) unregisterReceiver(peerReceiver); } catch (Throwable ignored) {}
        super.onDestroy();
        disconnect();
    }
}
