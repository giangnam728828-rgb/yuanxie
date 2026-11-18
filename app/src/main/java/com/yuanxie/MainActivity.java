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
                            ? "分享服务未运行"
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
    /** 是否在「加入房间」输入页（决定返回键行为） */
    private boolean joinPage;
    private boolean inRoomHost;
    /** 房间页顶部的状态：一个圆点 + 一句话 */
    private TextView statusPill;
    private android.view.View statusDot;

    private Signal signal;
    private String role;
    private String room;
    /** 直连配对码（每次开分享随机一个 4 位数，防止同网络里的陌生人连进来） */
    private String directCode = "";
    /** 无障碍那一行的开关和副标题，用来在从系统设置回来时刷新状态 */
    private Ui.Toggle accToggle;
    private TextView accSub;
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
        runOnUiThread(() -> setStatus(why));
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
        keepScreenOn(false);
        role = "host";
        room = r;
        renderRoom(true);
        connectSignal();
        setStatus("屏幕分享被系统中断了，请再点一次「开始分享屏幕」");
    }

    // ---------- UI ----------
    private int dp(float v) { return Ui.dp(this, v); }

    /** 分享期间保持屏幕常亮（Activity 级）。Android 14 熄屏会强制停止 MediaProjection。 */
    private void keepScreenOn(boolean on) {
        try {
            if (on) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) {}
    }

    /**
     * 卡片内容的布局参数：宽度撑满（否则长句会按屏幕宽度换行，撑出卡片外被裁掉），
     * 左右留出和页面一致的内边距。
     */
    private LinearLayout.LayoutParams blockLp(float l, float t, float r, float b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.leftMargin = dp(l);
        p.topMargin = dp(t);
        p.rightMargin = dp(r);
        p.bottomMargin = dp(b);
        return p;
    }

    private void buildHome() {
        inRoom = false;
        joinPage = false;
        statusPill = null;
        statusDot = null;
        micRowView = null;
        diagView = null;

        boolean ok = RelayConfig.configured(this);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(Ui.PAPER);
        page.addView(Ui.appBar(this, "远协",
                Ui.statusChip(this, ok ? Ui.GREEN : Ui.AMBER, ok ? "已就绪" : "未配置")));

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        sc.setOverScrollMode(android.view.View.OVER_SCROLL_NEVER);
        page.addView(sc, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(4), dp(20), dp(28));
        sc.addView(content, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        // ---- 图：两块屏幕，中间连着，前面那块正被点 ----
        Ui.HandoffArt art = new Ui.HandoffArt(this);
        content.addView(art, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        content.addView(Ui.gap(this, 20));

        TextView head = Ui.display(this, "把屏幕递给对方\n他来替你看和点", 25);
        content.addView(head);

        TextView lead = Ui.body(this, "只有你点「分享屏幕」时，画面才会传出去。", 14);
        lead.setPadding(0, dp(10), 0, 0);
        content.addView(lead);

        content.addView(Ui.gap(this, 24));

        // ---- 主路径：一张浮起来的卡 ----
        LinearLayout helpMe = Ui.card(this);
        helpMe.setBackground(Ui.cardPressable(this, Ui.R_CARD, true));
        helpMe.setElevation(dp(3));
        helpMe.setClickable(true);
        helpMe.setFocusable(true);
        helpMe.setOnClickListener(v -> asHost());

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.HORIZONTAL);
        inner.setGravity(android.view.Gravity.CENTER_VERTICAL);
        inner.setPadding(dp(20), dp(22), dp(16), dp(22));
        inner.addView(Ui.iconTile(this, R.drawable.ic_share_screen, Ui.GREEN, Ui.GREEN_SOFT, 52));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        clp.leftMargin = dp(16);
        inner.addView(col, clp);
        col.addView(Ui.heading(this, "我要被帮助", 19));
        TextView s1 = Ui.label(this, "把屏幕交给对方，让他替我操作", 13, Ui.INK_2);
        s1.setPadding(0, dp(5), 0, 0);
        col.addView(s1);

        // 右边一颗绿的圆箭头：这一屏唯一的「叫你去点」的地方
        inner.addView(Ui.goDot(this));
        helpMe.addView(inner, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        content.addView(helpMe);

        content.addView(Ui.gap(this, 12));

        // ---- 次路径：一张安静的卡 ----
        LinearLayout helpOther = Ui.card(this);
        helpOther.setBackground(Ui.cardPressable(this, Ui.R_CARD, true));
        helpOther.setClickable(true);
        helpOther.setFocusable(true);
        helpOther.setOnClickListener(v -> asGuest());

        LinearLayout inner2 = new LinearLayout(this);
        inner2.setOrientation(LinearLayout.HORIZONTAL);
        inner2.setGravity(android.view.Gravity.CENTER_VERTICAL);
        inner2.setPadding(dp(20), dp(18), dp(16), dp(18));
        inner2.addView(Ui.iconTile(this, R.drawable.ic_control, Ui.INK_2, Ui.CARD_ALT, 42));

        LinearLayout col2 = new LinearLayout(this);
        col2.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams c2p = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        c2p.leftMargin = dp(14);
        inner2.addView(col2, c2p);
        col2.addView(Ui.heading(this, "我要帮人", 16));
        TextView s2 = Ui.label(this, "输入房间号，我来看和点", 12.5f, Ui.INK_2);
        s2.setPadding(0, dp(4), 0, 0);
        col2.addView(s2);

        ImageView chev = new ImageView(this);
        chev.setImageResource(R.drawable.ic_chevron);
        chev.setColorFilter(Ui.INK_3);
        inner2.addView(chev, new LinearLayout.LayoutParams(dp(18), dp(18)));
        helpOther.addView(inner2, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        content.addView(helpOther);

        // ---- 协助期间：一句必须说清的话 ----
        content.addView(Ui.sectionLabel(this, "协助期间"));

        LinearLayout warn = Ui.card(this);
        TextView warnText = Ui.body(this,
                "画面会经过中继服务器。协助时不要输入密码、验证码，也不要打开银行类 App。",
                13);
        warnText.setPadding(dp(20), dp(18), dp(20), dp(18));
        warn.addView(warnText);
        content.addView(warn);

        // ---- 服务器 ----
        content.addView(Ui.sectionLabel(this, "服务器"));

        LinearLayout srv = Ui.card(this);
        LinearLayout srvRow = new LinearLayout(this);
        srvRow.setOrientation(LinearLayout.HORIZONTAL);
        srvRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        srvRow.setPadding(dp(20), dp(16), dp(10), dp(16));

        LinearLayout srvCol = new LinearLayout(this);
        srvCol.setOrientation(LinearLayout.VERTICAL);
        srvRow.addView(srvCol, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        srvCol.addView(Ui.label(this, ok ? "中继已配置" : "还没配置中继", 14, Ui.INK));
        TextView addr = Ui.label(this,
                ok ? RelayConfig.base(this) : "见 README 的部署步骤", 11.5f, Ui.INK_3);
        addr.setPadding(0, dp(4), 0, 0);
        srvCol.addView(addr);

        TextView check = Ui.textButton(this, "测试", Ui.GREEN_DEEP);
        check.setOnClickListener(v -> runSelfCheck(check));
        srvRow.addView(check);
        srv.addView(srvRow);
        content.addView(srv);

        statusView = Ui.label(this, "", 12, Ui.TEXT_2);
        statusView.setLineSpacing(dp(4), 1f);
        statusView.setVisibility(android.view.View.GONE);
        statusView.setPadding(0, dp(10), 0, 0);
        content.addView(statusView);

        setContentView(page);
    }

    /** 一步一步测中继，失败在哪步就报哪步，不用猜。 */
    private void runSelfCheck(TextView btn) {
        btn.setEnabled(false);
        btn.setText("检查中");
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
                btn.setText("重测");
                setStatus(r);
            });
        }).start();
    }

    private void setStatus(String s) {
        // 房间页顶部的状态行：原话照写，只用圆点颜色区分好坏，
        // 这样「已连上服务器，等待对方输入房间号…」这种有用的细节不会被换成一句「已连接」。
        if (statusPill != null) {
            String t = s == null ? "" : s;
            runOnUiThread(() -> {
                if (statusPill == null) return;
                statusPill.setText(t);
                statusPill.setTextColor(Ui.TEXT_2);
                if (statusDot != null) statusDot.setBackground(Ui.round(this, stateColor(t), 999));
            });
        }
        TextView v = statusView;
        if (v != null) runOnUiThread(() -> {
            v.setText(s);
            v.setVisibility(s == null || s.isEmpty()
                    ? android.view.View.GONE : android.view.View.VISIBLE);
        });
    }

    /** 一句话 → 一个颜色：只有状态圆点变色，字不上色 */
    private int stateColor(String t) {
        if (t == null) return Ui.AMBER;
        if (t.contains("失败") || t.contains("不允许") || t.contains("断开")
                || t.contains("连不上") || t.contains("取消了")) return Ui.DANGER;
        if (t.contains("已开") || t.contains("已进入") || t.contains("已开始")
                || t.contains("已连上") || t.contains("在线") || t.contains("已就绪")
                || t.contains("正常") || t.contains("正在传")) return Ui.ACCENT;
        return Ui.AMBER;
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

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(Ui.PAPER);

        TextView quit = Ui.textButton(this, "断开", Ui.RED);
        quit.setOnClickListener(v -> confirmLeave());
        page.addView(Ui.appBarBack(this, host ? "协助房间" : "房间 " + room,
                Ui.backButton(this, this::leaveRoom), quit));

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        sc.setOverScrollMode(android.view.View.OVER_SCROLL_NEVER);
        sc.setBackgroundColor(Ui.PAPER);
        page.addView(sc, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(4), dp(20), dp(28));
        sc.addView(content, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        if (host) {
            // ---- 连接卡：号码是主角，下面是撕线，撕线底下是状态 ----
            LinearLayout pass = Ui.card(this);
            pass.setElevation(dp(3));

            LinearLayout topPart = new LinearLayout(this);
            topPart.setOrientation(LinearLayout.VERTICAL);
            topPart.setPadding(dp(20), dp(20), dp(20), dp(18));

            TextView cap = Ui.label(this, "房间号", 12.5f, Ui.INK_3);
            topPart.addView(cap);

            TextView code = Ui.label(this, room, 36, Ui.INK);
            code.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD));
            code.setLetterSpacing(0.10f);
            Ui.tabular(code);
            code.setTextIsSelectable(true);
            code.setPadding(0, dp(8), 0, dp(8));
            code.setOnClickListener(v -> copyRoom());
            topPart.addView(code);

            TextView hint = Ui.label(this, "把号码念给对方，或复制发过去", 12.5f, Ui.INK_2);
            topPart.addView(hint);
            pass.addView(topPart);

            pass.addView(Ui.dashed(this));

            LinearLayout bottomPart = new LinearLayout(this);
            bottomPart.setOrientation(LinearLayout.HORIZONTAL);
            bottomPart.setGravity(android.view.Gravity.CENTER_VERTICAL);
            bottomPart.setPadding(dp(20), dp(10), dp(10), dp(10));
            statusDot = Ui.dot(this, Ui.AMBER);
            bottomPart.addView(statusDot);
            statusPill = Ui.label(this, "连接中…", 12.5f, Ui.INK_2);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            plp.leftMargin = dp(8);
            bottomPart.addView(statusPill, plp);
            TextView copy = Ui.textButton(this, "复制", Ui.GREEN_DEEP);
            copy.setOnClickListener(v -> copyRoom());
            bottomPart.addView(copy);
            pass.addView(bottomPart);

            content.addView(pass);

            // ---- 直连卡片：同一 WiFi / 组网时用，画面不走中继，延迟低一个档 ----
            content.addView(Ui.sectionLabel(this, "直连（更快，可选）"));

            LinearLayout dc = Ui.card(this);
            TextView dsub = Ui.label(this,
                    "两台手机连同一个 WiFi，或都装了 ZeroTier 这类组网工具时，"
                            + "让对方输下面这个地址和配对码，画面就不绕中继了。",
                    12.5f, Ui.INK_2);
            dsub.setLineSpacing(dp(3), 1f);
            dc.addView(dsub, blockLp(20, 18, 20, 0));

            java.util.List<String> addrs = DirectLink.localAddresses(DirectLink.DEFAULT_PORT);
            if (addrs.isEmpty()) {
                dc.addView(Ui.label(this, "现在没检测到可用地址：先连上 WiFi 或组网 App", 12.5f, Ui.AMBER),
                        blockLp(20, 10, 20, 16));
            } else {
                dc.addView(Ui.label(this, "把这串地址发给对方（点一下复制）", 11.5f, Ui.INK_3),
                        blockLp(20, 14, 20, 0));
                int shown = Math.min(3, addrs.size());
                for (int i = 0; i < shown; i++) {
                    final String a = addrs.get(i);
                    TextView row = Ui.label(this, a, 15, Ui.GREEN_DEEP, true);
                    row.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
                    row.setTextIsSelectable(true);
                    row.setPadding(0, dp(9), 0, dp(9));
                    row.setOnClickListener(v -> copyText(a, "已复制地址"));
                    dc.addView(row, blockLp(20, 0, 20, 0));
                }
            }

            // 虚线自带 14dp 高度，只能改边距，不能套 blockLp（会把高度重置成 0，虚线就没了）
            android.view.View dashes = Ui.dashed(this);
            LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) dashes.getLayoutParams();
            dlp.leftMargin = dp(20);
            dlp.rightMargin = dp(20);
            dlp.topMargin = dp(10);
            dc.addView(dashes, dlp);

            LinearLayout codeRow = new LinearLayout(this);
            codeRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
            codeRow.setPadding(dp(20), dp(10), dp(20), dp(14));
            codeRow.addView(Ui.label(this, "配对码  ", 13, Ui.INK_2));
            TextView coder = Ui.label(this, directCode, 20, Ui.INK, true);
            coder.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
            coder.setLetterSpacing(0.18f);
            coder.setTextIsSelectable(true);
            coder.setOnClickListener(v -> copyText(directCode, "已复制配对码"));
            codeRow.addView(coder);
            dc.addView(codeRow, blockLp(0, 0, 0, 0));

            content.addView(dc);

            // ---- 设置 ----
            content.addView(Ui.sectionLabel(this, "分享设置"));

            LinearLayout cfg = Ui.card(this);
            LinearLayout accRow = Ui.switchRow(this, R.drawable.ic_accessibility,
                    "让对方能操作屏幕",
                    ControlService.isReady() ? "无障碍已开启" : "还没开，点了去系统设置里打开",
                    ControlService.isReady(), (t, checked) -> {
                        // 这个开关不是 App 能直接开/关的，点一下只是跳去系统设置；
                        // 点完后立即恢复成系统真实状态，避免它「一闪一弹」。
                        t.setChecked(ControlService.isReady());
                        openAccessibility();
                    });
            cfg.addView(accRow);
            accToggle = Ui.switchIn(accRow);
            accSub = Ui.subIn(accToggle);
            cfg.addView(Ui.divider(this, 68));

            LinearLayout sndRow = Ui.switchRow(this, R.drawable.ic_speaker,
                    "同时分享手机里的声音", AudioShare.supported()
                            ? "对方能听到你手机上播放的声音" : "这台手机系统版本太低，不支持",
                    soundOn && AudioShare.supported(), (t, checked) -> {
                        if (!AudioShare.supported()) {
                            t.setChecked(false);
                            return;
                        }
                        soundOn = checked;
                        Toast.makeText(this, soundOn
                                ? "对方能听到你手机里播放的声音"
                                : "只分享画面，不分享声音", Toast.LENGTH_SHORT).show();
                    });
            if (!AudioShare.supported()) sndRow.setAlpha(0.45f);
            cfg.addView(sndRow);
            cfg.addView(Ui.divider(this, 68));

            LinearLayout micRow = Ui.switchRow(this, R.drawable.ic_mic,
                    "语音通话（我的麦克风）", micWant
                            ? "已开：对方能听见你说话" : "关着：对方完全听不到你说话",
                    micWant, (t, checked) -> {
                        if (checked != micWant) toggleMic();
                        else t.setChecked(micWant);
                    });
            micRowView = micRow;
            cfg.addView(micRow);
            content.addView(cfg);

            TextView note = Ui.label(this,
                    "开麦后通知栏会一直显示，随时能确认状态；关掉就彻底不再采集。",
                    11.5f, Ui.INK_3);
            note.setLineSpacing(dp(4), 1f);
            note.setPadding(dp(4), dp(12), dp(4), 0);
            content.addView(note);

            // ---- 运行状态：只有真的在分享时才出现 ----
            if (sharing || ShareService.isRunning()) {
                content.addView(Ui.sectionLabel(this, "运行状态"));
                LinearLayout diagCard = Ui.card(this);
                diagView = Ui.label(this, "读取中…", 11, Ui.INK_3);
                diagView.setLineSpacing(dp(3), 1f);
                diagView.setTypeface(android.graphics.Typeface.MONOSPACE);
                diagView.setPadding(dp(18), dp(14), dp(18), dp(14));
                diagCard.addView(diagView);
                content.addView(diagCard);
                startDiagTick();
            }
        }

        // ---- 底部：这一屏唯一的主动作 ----
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(Ui.PAPER);
        bar.setPadding(dp(20), dp(8), dp(20), dp(20));
        bar.setElevation(dp(6));

        if (host) {
            TextView share = sharing
                    ? Ui.dangerButton(this, "停止分享屏幕")
                    : Ui.primaryButton(this, "分享屏幕");
            share.setOnClickListener(v -> {
                if (sharing) stopSharing();
                else requestProjection();
            });
            bar.addView(share, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        page.addView(bar);

        setContentView(page);
    }

    /** 离开房间前确认一次，别手滑把正在进行的协助断掉。 */
    private void confirmLeave() {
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
    }

    /** 复制任意文本（直连地址 / 配对码），失败也给用户看原文 */
    private void copyText(String text, String okTip) {
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null) throw new IllegalStateException();
            cm.setPrimaryClip(android.content.ClipData.newPlainText("yuanxie", text));
            Toast.makeText(this, okTip, Toast.LENGTH_SHORT).show();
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
            confirmLeave();
            return;
        }
        super.onBackPressed();
    }

    /** 房间页顶部的状态：一个小圆点 + 一句话，颜色跟着连接状态变 */
    private void setPill(String text, int color) {
        TextView p = statusPill;
        if (p == null) return;
        runOnUiThread(() -> {
            p.setText(text);
            p.setTextColor(color);
            if (statusDot != null) statusDot.setBackground(Ui.round(this, color, 999));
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
            Ui.Toggle sw = Ui.switchIn(micRowView);
            if (sw != null) sw.setChecked(on);
            TextView sub = Ui.subIn(sw);
            if (sub != null) {
                sub.setText(on ? "已开：对方能听见你说话" : "关着：对方完全听不到你说话");
                sub.setTextColor(on ? Ui.GREEN_DEEP : Ui.TEXT_2);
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
            // 直连通道和房间号同时开：谁先连上用谁，都连上时优先直连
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
            // 分享期间保持屏幕常亮：Android 14 熄屏会强制停止 MediaProjection，
            // 表现就是「点了分享后什么都不动，过一会自己断开」。
            keepScreenOn(started);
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
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(Ui.PAPER);
        page.addView(Ui.appBarBack(this, "加入房间",
                Ui.backButton(this, this::buildHome), null));

        ScrollView sc = new ScrollView(this);
        sc.setFillViewport(true);
        sc.setOverScrollMode(android.view.View.OVER_SCROLL_NEVER);
        page.addView(sc, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(16), dp(20), dp(28));
        sc.addView(box, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        root = box;

        box.addView(Ui.display(this, "输入房间号", 25));
        TextView sub = Ui.body(this, "对方点「我要被帮助」后，屏幕上会出现一串号码。", 14);
        sub.setPadding(0, dp(10), 0, dp(24));
        box.addView(sub);

        EditText et = new EditText(this);
        et.setHint("a3k9f2");
        et.setHintTextColor(Ui.TEXT_3);
        et.setTextSize(22);
        et.setTextColor(Ui.INK);
        et.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE,
                android.graphics.Typeface.BOLD));
        et.setGravity(android.view.Gravity.CENTER);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        et.setBackground(Ui.fieldBackground(this));
        et.setPadding(dp(16), dp(18), dp(16), dp(18));
        et.setSingleLine(true);
        et.setElevation(dp(1));
        box.addView(et, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView err = Ui.label(this, "", 12.5f, Ui.RED);
        err.setPadding(dp(4), dp(10), dp(4), 0);
        err.setVisibility(android.view.View.GONE);
        box.addView(err);
        statusView = err;

        box.addView(Ui.gap(this, 20));

        TextView go = Ui.primaryButton(this, "连接");
        go.setEnabled(false);
        go.setAlpha(0.4f);
        go.setOnClickListener(v -> joinWith(et.getText().toString()));
        box.addView(go);

        // ---- 直连入口：对方报了地址和配对码时走这条，延迟低一个档 ----
        box.addView(Ui.gap(this, 26));
        box.addView(Ui.sectionLabel(this, "用直连（更快）"));

        LinearLayout dcard = Ui.card(this);
        TextView dtip = Ui.label(this,
                "对方屏幕上有「直连」地址和 4 位配对码。两台手机连同一个 WiFi，"
                        + "或都装了组网工具时用这个，画面不绕中继。",
                12.5f, Ui.INK_2);
        dtip.setLineSpacing(dp(3), 1f);
        dcard.addView(dtip, blockLp(20, 18, 20, 0));

        EditText daddr = new EditText(this);
        daddr.setHint("对方地址，如 192.168.1.7:21555");
        daddr.setHintTextColor(Ui.TEXT_3);
        daddr.setTextSize(15);
        daddr.setTextColor(Ui.INK);
        daddr.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        daddr.setBackground(Ui.fieldBackground(this));
        daddr.setPadding(dp(14), dp(12), dp(14), dp(12));
        daddr.setSingleLine(true);
        dcard.addView(daddr, blockLp(20, 12, 20, 0));

        EditText dcode = new EditText(this);
        dcode.setHint("4 位配对码");
        dcode.setHintTextColor(Ui.TEXT_3);
        dcode.setTextSize(15);
        dcode.setTextColor(Ui.INK);
        dcode.setInputType(InputType.TYPE_CLASS_NUMBER);
        dcode.setBackground(Ui.fieldBackground(this));
        dcode.setPadding(dp(14), dp(12), dp(14), dp(12));
        dcode.setSingleLine(true);
        dcard.addView(dcode, blockLp(20, 8, 20, 0));

        TextView dgo = Ui.outlineButton(this, "直连", Ui.GREEN_DEEP);
        dgo.setOnClickListener(v -> joinDirect(daddr.getText().toString(), dcode.getText().toString()));
        dcard.addView(dgo, blockLp(20, 12, 20, 18));

        box.addView(dcard);

        et.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                boolean ready = norm(s).length() >= 4;
                go.setEnabled(ready);
                go.setAlpha(ready ? 1f : 0.4f);
                if (err.getVisibility() == android.view.View.VISIBLE) {
                    err.setVisibility(android.view.View.GONE);
                }
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });

        et.setOnEditorActionListener((v, actionId, ev) -> {
            if (norm(et.getText()).length() >= 4) joinWith(et.getText().toString());
            return true;
        });

        et.requestFocus();
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(et, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) {}

        setContentView(page);
        joinPage = true;
    }

    /** 房间号只留小写字母和数字 */
    private static String norm(CharSequence raw) {
        if (raw == null) return "";
        return raw.toString().trim().toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    /**
     * 直连：对方报了「地址 + 配对码」。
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
        String r = norm(raw);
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
                        setStatus(sharing ? "对方已进入，正在传画面…" : "对方已进入，请打开「分享屏幕」");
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
        keepScreenOn(false);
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
        keepScreenOn(false);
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
        // 从设置页开完无障碍回来，刷新开关和提示（不管是否在分享都要刷，
        // 因为用户可能在分享没跑时去系统设置里开了无障碍）。
        if (accToggle != null) accToggle.setChecked(ControlService.isReady());
        if (accSub != null) accSub.setText(ControlService.isReady()
                ? "无障碍已开启" : "还没开，点了去系统设置里打开");
        // 给 3 秒宽限：startForegroundService 是异步的，从录屏授权界面回来时
        // 服务可能还没跑到 onStartCommand，此刻判定「已停止」会误报，
        // 还会把 sharing 置成 false，导致开关显示开着、文字却说已经停了。
        if (statusView != null && sharing && !ShareService.isRunning()
                && System.currentTimeMillis() - sharingSince > 3000) {
            sharing = false;
            sharingSince = 0;
            keepScreenOn(false);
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
