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
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;


/**
 * 协助方：显示对方画面，并把点击/滑动回传。
 *
 * 修过的坑：
 *  - 横屏时不会重建界面导致连接丢失
 *  - 画面按对方真实屏幕尺寸显示，触摸坐标换算准确
 *  - 长按会转成「按住」手势（比如长按图标）
 */
public class RemoteSession extends android.app.Activity {

    private static RemoteSession current;
    public static RemoteSession get() { return current; }

    private FrameLayout root;
    private ImageView screen;
    private TextView tip;
    private Signal signal;
    private String room;
    /** 直连模式：地址 + 端口 + 配对码；direct=false 时走中继，行为与原来完全一致 */
    private boolean direct;
    private String dAddr = "";
    private int dPort = DirectLink.DEFAULT_PORT;
    private String dCode = "";
    /** 申请录音权限（对方麦克风） */
    private static final int REQ_MIC = 2001;
    /** 这一页是全屏看对方画面的黑底页，文字固定用浅色，不跟主题的深色字走 */
    private static final int ON_DARK = 0xFFFFFFFF;
    /** 黑底上的红：比浅色页的深红亮一档，才看得清 */
    private static final int ON_DARK_RED = 0xFFFF6B5E;

    private int frameW = 0, frameH = 0;   // 对方屏幕真实尺寸
    private boolean lastIsAppFrame = false;

    private float downX, downY;
    private long downT;
    private boolean dragging;
    private float lastX, lastY;

    private static final float SWIPE_THRESHOLD = 24f;
    private long lastFrameAt = 0;
    /** E：接收端诊断 */
    private volatile long statRecvFrames = 0;   // 收到的 JPEG 帧
    private volatile long statDecodeFrames = 0; // 实际解码帧
    private volatile long statShowFrames = 0;   // 实际显示帧
    private volatile long statDecodeCost = 0;   // 最近一次解码耗时(ms)
    /** 播对方手机里播放的声音（视频/音乐） */
    private AudioPlay player;
    /** 播对方说话的声音，独立一路，两路互不干扰 */
    private AudioPlay voiceIn;
    /** 我这边的麦克风：让对方听到我说话 */
    private MicCapture mic;
    private boolean micOn = false;
    private TextView micBtn;
    /** 右上角声音开关（浮层按钮，不是系统 Button） */
    private TextView soundBtn;
    private boolean soundOn = true;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        current = this;
        // 直连优先：带了地址就不看房间号（两条路是并列的二选一）
        dAddr = getIntent().getStringExtra("direct_addr");
        dPort = getIntent().getIntExtra("direct_port", DirectLink.DEFAULT_PORT);
        dCode = getIntent().getStringExtra("direct_code");
        if (dCode == null) dCode = "";
        direct = dAddr != null && !dAddr.trim().isEmpty();
        room = getIntent().getStringExtra("room");
        if (!direct && (room == null || room.trim().isEmpty())) {
            android.widget.Toast.makeText(this, "房间号是空的，请返回重新输入", android.widget.Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        room = direct ? dAddr.trim() : room.trim().toLowerCase();
        created = System.currentTimeMillis();
        build();
        connect();

        // 两路播放器：一路放对方手机里的声音，一路放对方说话
        player = new AudioPlay();
        player.start();
        voiceIn = new AudioPlay(MicCapture.RATE, MicCapture.CHANNELS);
        voiceIn.start();
    }

    /** 收到一段对方传来的系统声音（视频、音乐、提示音）。 */
    public void onAudio(byte[] pcm) {
        if (!soundOn || player == null) return;
        player.feed(pcm);
    }

    /**
     * 收到一段声音，按种类分开处理。
     *
     * K=1 是对方手机里播放的声音，K=2 是对方说话的声音。
     * 两路必须分到不同的播放器：混在一个队列里，一边放视频一边说话就会互相顶掉。
     */
    public void onAudio(int kind, byte[] pcm, int rate, int channels) {
        if (kind == Frames.KIND_SYSTEM_AUDIO) {
            if (!soundOn || player == null) return;
            player.feed(pcm);
        } else if (kind == Frames.KIND_HOST_MIC) {
            if (!soundOn || voiceIn == null) return;
            voiceIn.feed(pcm);
        }
    }

    private void build() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        screen = new ImageView(this);
        // FIT_CENTER：等比缩放居中，两侧可能留黑边，和下面的坐标换算一致
        screen.setScaleType(ImageView.ScaleType.FIT_CENTER);
        screen.setAdjustViewBounds(false);
        root.addView(screen, new FrameLayout.LayoutParams(-1, -1));
        screen.setOnTouchListener(this::onTouch);

        // 连接中的提示：放在画面正中，带一层半透明底，读得清
        tip = Ui.label(this, "正在连接 " + room + " …", 14, ON_DARK, false);
        tip.setGravity(android.view.Gravity.CENTER);
        tip.setPadding(Ui.dp(this, 16), Ui.dp(this, 10),
                Ui.dp(this, 16), Ui.dp(this, 10));
        tip.setBackground(Ui.round(this, 0xD9101010, 12));
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(-2, -2);
        tlp.gravity = android.view.Gravity.CENTER;
        root.addView(tip, tlp);

        // ---- 顶部浮层条：左「断开」右「声音」 ----
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(android.view.Gravity.CENTER_VERTICAL);

        TextView stop = floatBtn(0, "断开", ON_DARK_RED);
        stop.setOnClickListener(v -> confirmExit());
        topBar.addView(stop);

        // 中间留空，把声音按钮推到右边
        topBar.addView(new android.view.View(this), new LinearLayout.LayoutParams(
                0, 1, 1f));

        soundBtn = floatBtn(R.drawable.ic_speaker, "声音：开", ON_DARK);
        soundBtn.setOnClickListener(v -> {
            soundOn = !soundOn;
            soundBtn.setText(soundOn ? "声音：开" : "声音：关");
            tintFloat(soundBtn, soundOn ? ON_DARK : 0xFFF5B04B);
            // 两路播放器一起开关：只关系统声音的话，
            // 用户以为静音了，结果对方说话还在响，会很难受。
            if (!soundOn) {
                if (player != null) player.stop();
                if (voiceIn != null) voiceIn.stop();
            } else {
                if (player != null) player.start();
                if (voiceIn != null) voiceIn.start();
            }
        });
        topBar.addView(soundBtn);

        FrameLayout.LayoutParams tpl = new FrameLayout.LayoutParams(-1, -2);
        tpl.gravity = android.view.Gravity.TOP;
        int m = Ui.dp(this, 12);
        tpl.setMargins(m, Ui.dp(this, 12), m, 0);
        root.addView(topBar, tpl);

        // ---- 底部操作条：说话 / 返回键 ----
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(android.view.Gravity.CENTER_VERTICAL);

        // 说话开关：按下去就开麦，让对方听见我说话（语音通话）
        micBtn = floatBtn(R.drawable.ic_mic, "说话：关", ON_DARK);
        micBtn.setOnClickListener(v -> toggleMic());
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        mlp.rightMargin = Ui.dp(this, 8);
        bottomBar.addView(micBtn, mlp);

        TextView backBtn = floatBtn(R.drawable.ic_back, "返回键", ON_DARK);
        backBtn.setOnClickListener(v -> {
            try {
                JSONObject o = new JSONObject();
                signal.sendTag("back", o);
                Toast(this, "已按返回");
            } catch (Exception ignored) {}
        });
        bottomBar.addView(backBtn);

        bottomBar.setGravity(android.view.Gravity.CENTER);
        FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(-1, -2);
        bl.gravity = android.view.Gravity.BOTTOM;
        bl.setMargins(m, 0, m, Ui.dp(this, 24));
        root.addView(bottomBar, bl);

        setContentView(root);
    }

    /** 浮在画面上的小按钮：半透明中性底 + 图标 + 文字，不挡内容。 */
    private TextView floatBtn(int iconRes, String text, int color) {
        TextView b = Ui.label(this, text, 13, color, true);
        b.setGravity(android.view.Gravity.CENTER);
        b.setMinimumHeight(Ui.dp(this, 36));
        b.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        b.setBackground(Ui.pressable(
                Ui.round(this, 0xB3101010, 18, 0x22FFFFFF, 1), 0x33FFFFFF));
        if (iconRes != 0) {
            try {
                android.graphics.drawable.Drawable d =
                        getResources().getDrawable(iconRes, getTheme());
                d.setBounds(0, 0, Ui.dp(this, 16), Ui.dp(this, 16));
                b.setCompoundDrawablesRelative(d, null, null, null);
                b.setCompoundDrawablePadding(Ui.dp(this, 6));
                b.setCompoundDrawableTintList(
                        android.content.res.ColorStateList.valueOf(color));
            } catch (Throwable ignored) {}
        }
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    /** 改浮层按钮的颜色：文字和图标一起改，不然会一块白一块绿。 */
    private void tintFloat(TextView b, int color) {
        if (b == null) return;
        b.setTextColor(color);
        try {
            b.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(color));
        } catch (Throwable ignored) {}
    }

    /** 退出前确认一次，免得手滑把正在进行的协助断掉。 */
    private void confirmExit() {
        new android.app.AlertDialog.Builder(this, R.style.Theme_YuanXie_Dialog)
                .setTitle("要断开吗？")
                .setMessage("断开后你就看不到对方的屏幕了。")
                .setNegativeButton("继续看着", null)
                .setPositiveButton("断开", (d, w) -> finish())
                .show();
    }

    /**
     * 打开/关闭我这边的麦克风。
     *
     * 默认是关的：开麦之前必须先得到录音权限，而且用户可能不想被听见，
     * 所以做成「按一下才开」，不是一进房间就偷偷录。
     */
    private void toggleMic() {
        if (!micOn) {
            if (!hasRecordPermission()) {
                requestRecordPermission();
                return;
            }
            startMic();
        } else {
            stopMic();
        }
    }

    private boolean hasRecordPermission() {
        return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void requestRecordPermission() {
        try {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQ_MIC);
        } catch (Throwable t) {
            Toast(this, "这台手机不给录音权限，无法用语音");
        }
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_MIC) {
            boolean ok = res != null && res.length > 0
                    && res[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (ok) {
                startMic();
            } else {
                Toast(this, "没给录音权限，对方听不到你说话");
                updateMicButton();
            }
        }
    }

    private void startMic() {
        try {
            if (mic != null) mic.stop();
            // 先把开关置真再启动采集：采集线程一开跑就会回调，
            // 顺序反了的话头几包声音会被当成"没开麦"丢掉。
            micOn = true;
            mic = new MicCapture(this, pcm -> {
                try {
                    if (signal != null && micOn) {
                        signal.sendBytes(Frames.audio(Frames.KIND_GUEST_MIC,
                                MicCapture.RATE, MicCapture.CHANNELS, pcm));
                    }
                } catch (Throwable ignored) {}
            });
            mic.start();
            updateMicButton();
            Toast(this, "已开麦，对方能听见你说话");
        } catch (Throwable t) {
            micOn = false;
            updateMicButton();
            Toast(this, "开麦失败：" + t.getClass().getSimpleName());
        }
    }

    private void stopMic() {
        micOn = false;
        try { if (mic != null) { mic.stop(); mic = null; } } catch (Throwable ignored) {}
        updateMicButton();
    }

    private void updateMicButton() {
        runOnUiThread(() -> {
            if (micBtn != null) {
                micBtn.setText(micOn ? "说话：开" : "说话：关");
                tintFloat(micBtn, micOn ? 0xFF3ED97C : ON_DARK);
            }
        });
    }

    private void connect() {
        signal = new Signal(this, room, "guest", RelayConfig.base(this), new Signal.Listener() {            @Override public void onOpen() {
                signal.sendTag("hello", new JSONObject());
                runOnUiThread(() -> { if (tip != null)
                        setTip(direct ? "已直连上对方，等待对方开始分享…"
                                : "已连上房间「" + room + "」，等待对方开始分享…"); });
            }
            @Override public void onMessage(JSONObject obj) {
                String t = obj.optString("tag", obj.optString("t"));
                if ("ping".equals(t)) {
                    // E：收到 ping 立即回 pong，带原时间戳；不进 UI 提示
                    try {
                        JSONObject pong = new JSONObject();
                        pong.put("tag", "pong");
                        pong.put("t", obj.optLong("t", 0));
                        signal.sendTagRaw(pong);
                    } catch (Throwable ignored) {}
                    return;
                }
                if ("ready".equals(t)) {
                    // 中继的 ready 里 peers 是写死的 1，指望不上。
                    // 真正判断「对方在不在」靠后面那条 peer 消息。
                    // 所以这里把房间号明明白白显示出来 —— 两边房间号对不上时，
                    // 用户一眼就能发现，不用猜为什么一直等不到画面。
                    runOnUiThread(() -> {
                        if (tip != null) setTip("已连上房间「" + room + "」\n房间里还没有对方，确认两台手机的房间号是否一致");
                    });
                } else if ("hello".equals(t)) {
                    runOnUiThread(() -> {
                        if (tip != null && tip.getText().length() > 0)
                            setTip("对方已在线，等待画面…\n房间「" + room + "」");
                    });
                } else if ("shareStop".equals(t)) {
                    runOnUiThread(() -> {
                        if (tip != null) setTip("对方暂停了屏幕分享，等他重新开始…");
                    });
                } else if ("peer".equals(t)) {
                    boolean online = obj.optBoolean("online", false);
                    String why = obj.optString("reason", "");
                    runOnUiThread(() -> {
                        if (tip == null) return;
                        if (online) setTip("对方已在线，等待画面…");
                        else if ("replaced".equals(why)) setTip("这个房间被另一台设备占用了");
                        else setTip("对方已离线（房间「" + room + "」还连着）");
                    });
                }
            }
            @Override public void onClosed(String why) {
                runOnUiThread(() -> { if (tip != null) setTip(why); });
            }
        });
        // 画面和声音统一在这里接：画面照旧显示，声音按种类分到两路播放器
        signal.setSink(new Signal.Sink() {
            @Override public void onVideo(JSONObject meta, byte[] jpg) {
                int fid = meta == null ? 0 : meta.optInt("N", 0);
                showFrame(jpg, fid);
            }

            @Override public void onAudio(int kind, byte[] pcm, int rate, int channels) {
                RemoteSession.this.onAudio(kind, pcm, rate, channels);
            }
        });
        if (direct) signal.useDirectConnect(dAddr, dPort, dCode);
        signal.start();
    }

    /** 一帧 JPEG 到达（D1：总是只保留最新帧） */
    public void showFrame(byte[] jpg) { showFrame(jpg, 0); }

    private void showFrame(byte[] jpg, int frameId) {
        if (jpg == null || jpg.length == 0) return;
        statRecvFrames++;
        // 新帧覆盖尚未开始解码的旧帧，不排队、不无限累积
        synchronized (frameLock) {
            pendingFrame = jpg;
            pendingFrameId = frameId;
        }
        startDecodeIfIdle();
    }

    private final Object frameLock = new Object();
    private byte[] pendingFrame;   // 最新待解码 JPEG
    private int pendingFrameId = 0;

    /** 只有一个解码任务在跑；跑完自动取最新缓存帧继续。 */
    private void startDecodeIfIdle() {
        if (!decoding.compareAndSet(false, true)) return;   // 已有任务在跑
        try {
            decoder.execute(this::decodeLoop);
        } catch (Throwable t) {
            decoding.set(false);
        }
    }

    private void decodeLoop() {
        try {
            while (running()) {
                byte[] data;
                int fid;
                synchronized (frameLock) {
                    data = pendingFrame;
                    fid = pendingFrameId;
                    pendingFrame = null;        // 取出，解码期间新帧会重新填进来
                    pendingFrameId = 0;
                }
                if (data == null) break;        // 没有待解码帧，退出（新帧会再唤醒）
                long t0 = System.currentTimeMillis();
                Bitmap bmp = null;
                boolean handed = false;
                try {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inPreferredConfig = Bitmap.Config.RGB_565;
                    o.inMutable = true;
                    Bitmap reuse = reusable;
                    reusable = null;
                    if (reuse != null && !reuse.isRecycled() && reuse.isMutable()) {
                        o.inBitmap = reuse;
                    }
                    try {
                        bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                    } catch (Throwable t) {
                        o.inBitmap = null;
                        bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                    }
                    if (bmp != null) {
                        statDecodeCost = System.currentTimeMillis() - t0;
                        statDecodeFrames++;
                        handToDisplay(bmp, fid);
                        handed = true;
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (!handed && bmp != null && !bmp.isRecycled()) {
                        if (reusable == null) reusable = bmp;
                        else bmp.recycle();
                    }
                }
            }
        } finally {
            decoding.set(false);
            // 解码任务结束这段时间若又来了新帧，再启动一次
            synchronized (frameLock) {
                if (pendingFrame != null && running()) {
                    // 交给主线程启动，避免在这里递归占用解码线程
                    ui.post(this::startDecodeIfIdle);
                }
            }
        }
    }

    private boolean running() {
        return !isFinishing() && !isDestroyed() && !destroyed;
    }

    private volatile boolean destroyed = false;
    /** 中继在每帧前带一个 JSON 头：{"M":[真实宽,真实高],"A":0/1} */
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
    /** 留给解码线程复用的上一帧位图 */
    private volatile Bitmap reusable;

    private final java.util.concurrent.ExecutorService decoder =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean decoding =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    @Override protected void onStart() {
        super.onStart();
        ui.postDelayed(stallCheck, 5000);
    }

    private final Runnable stallCheck = new Runnable() {
        @Override public void run() {
            if (isFinishing() || isDestroyed()) return;
            long idle = System.currentTimeMillis() - Math.max(lastFrameAt, created);
            // 只在「曾经收到过画面」之后才提示，避免刚进来等对方开始分享时乱报
            if (lastFrameAt > 0 && idle > 20000 && tip != null) {
                setTip("已经 20 秒没收到画面了。\n可能是对方锁屏、切走了，或者网络不好。");
            }
            // E：接收端每 2 秒一次诊断（用 3 秒巡检节流，不阻塞解码/显示）
            long now = System.currentTimeMillis();
            if (now - lastRecvDiagAt >= 2000) {
                lastRecvDiagAt = now;
                android.util.Log.i("yuanxie", String.format(java.util.Locale.US,
                        "接收 收=%d 解=%d 显=%d 解码=%dms 丢弃=%d",
                        statRecvFrames, statDecodeFrames, statShowFrames,
                        statDecodeCost, statRecvFrames - statShowFrames));
            }
            ui.postDelayed(this, 3000);
        }
    };

    private volatile int statLastShownFrameId = 0;
    private long lastAckSentAt = 0;
    private int lastAckFrameId = 0;

    /** E：每秒最多回传一次「真正显示的最新帧序号」，不逐帧刷 JSON。 */
    private void maybeSendFrameAck(int fid) {
        if (fid <= 0) return;
        long now = System.currentTimeMillis();
        if (fid == lastAckFrameId && now - lastAckSentAt < 1000) return;
        if (now - lastAckSentAt < 1000) return;
        lastAckSentAt = now;
        lastAckFrameId = fid;
        try {
            JSONObject o = new JSONObject();
            o.put("n", fid);
            signal.sendTagRaw(o, "vack");
        } catch (Throwable ignored) {}
    }

    private long created = 0;
    private long lastRecvDiagAt = 0;

    /**
     * 设置中间的提示文字。
     *
     * 文字清空时必须把控件本身隐藏 —— 以前只调 setText("")，
     * 控件的圆角背景和内外边距还留在屏幕正中央，看起来就是「中间一块矩形」。
     */
    private void setTip(String s) {
        if (tip == null) return;
        if (s == null || s.isEmpty()) {
            tip.setText("");
            tip.setVisibility(android.view.View.GONE);
        } else {
            tip.setText(s);
            tip.setVisibility(android.view.View.VISIBLE);
        }
    }

    /**
     * D2：解码线程把结果交给显示，绝不为每个过期帧都 post 一次。
     * 只有一个待显示槽；主线程取最新的一帧显示，其余及时回收。
     */
    private void handToDisplay(Bitmap bmp, int frameId) {
        synchronized (displayLock) {
            if (pendingShow != null && pendingShow != bmp && !pendingShow.isRecycled()) {
                pendingShow.recycle();   // 还没显示就被更新帧替换，直接回收
            }
            pendingShow = bmp;
            pendingShowFrameId = frameId;
        }
        if (!displayPosted.compareAndSet(false, true)) return;   // 已经排了显示任务
        runOnUiThread(this::drainDisplay);
    }

    private final Object displayLock = new Object();
    private Bitmap pendingShow;
    private int pendingShowFrameId = 0;
    private final java.util.concurrent.atomic.AtomicBoolean displayPosted =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private void drainDisplay() {
        Bitmap bmp;
        int fid;
        synchronized (displayLock) {
            bmp = pendingShow;
            fid = pendingShowFrameId;
            pendingShow = null;
            pendingShowFrameId = 0;
        }
        displayPosted.set(false);
        if (bmp == null) return;
        if (screen == null || isFinishing() || isDestroyed() || destroyed) {
            if (!bmp.isRecycled()) bmp.recycle();
            return;
        }
        Bitmap old = showing;
        showing = bmp;
        // FIT_CENTER 等比居中，LayoutParams 全程 MATCH_PARENT，绝不按分辨率改布局
        screen.setImageBitmap(bmp);
        if (old != null && old != bmp && !old.isRecycled()) {
            if (reusable == null) reusable = old;
            else old.recycle();
        }
        if (tip != null && tip.getText().length() > 0) setTip("");
        lastFrameAt = System.currentTimeMillis();
        statShowFrames++;
        statLastShownFrameId = fid;
        // E：真正 setImageBitmap 之后回传最新显示帧序号（节流：每秒最多一次）
        maybeSendFrameAck(fid);
        lastShownBmpW = bmp.getWidth();
        lastShownBmpH = bmp.getHeight();
        // A3：布局完成后打一次显示尺寸诊断，定位「缩小到左上角」是哪一层出错
        if (!diagShown) {
            diagShown = true;
            ui.post(this::logDisplayGeometry);
        }
        // 若期间又堆积了更新帧，再排一次（只取最新）
        synchronized (displayLock) {
            if (pendingShow != null && displayPosted.compareAndSet(false, true)) {
                ui.post(this::drainDisplay);
            }
        }
    }

    // ===== A3：显示尺寸诊断 =====
    private boolean diagShown = false;
    private volatile int lastShownBmpW = -1, lastShownBmpH = -1;

    /**
     * 在画面收到并完成布局后记录各层尺寸和实际显示矩形。
     * 出现缩小时按此判断：根布局错→窗口；ImageView 错→LayoutParams；
     * 图片比例错→采集/元数据；矩阵错→缩放居中计算。
     */
    private void logDisplayGeometry() {
        try {
            int rw = root == null ? -1 : root.getWidth();
            int rh = root == null ? -1 : root.getHeight();
            int iw = screen == null ? -1 : screen.getWidth();
            int ih = screen == null ? -1 : screen.getHeight();
            String scale = screen == null ? "?" : String.valueOf(screen.getScaleType());
            int bw = lastShownBmpW, bh = lastShownBmpH;
            // FIT_CENTER 的实际显示矩形和居中偏移
            int shownW = -1, shownH = -1, offX = -1, offY = -1;
            if (iw > 0 && ih > 0 && bw > 0 && bh > 0) {
                float s = Math.min((float) iw / bw, (float) ih / bh);
                shownW = Math.round(bw * s);
                shownH = Math.round(bh * s);
                offX = (iw - shownW) / 2;
                offY = (ih - shownH) / 2;
            }
            android.util.Log.i("yuanxie", String.format(java.util.Locale.US,
                    "显示几何 根=%dx%d ImageView=%dx%d 图片=%dx%d 元数据=%dx%d Scale=%s 显示矩形=%dx%d 偏移=(%d,%d)",
                    rw, rh, iw, ih, bw, bh, frameW, frameH, scale, shownW, shownH, offX, offY));
            // 缩小诊断：ImageView 没铺满根布局是最常见的「缩到左上角」根因
            if (rw > 0 && iw > 0 && (iw < rw * 0.9f)) {
                android.util.Log.w("yuanxie", "显示异常：ImageView 宽度 " + iw
                        + " 明显小于根布局 " + rw + "，检查 LayoutParams");
            }
        } catch (Throwable ignored) {}
    }

    // ---------- 触摸 ----------

    // ============ P0-1：实时触控 ============
    /** 每一个按下-抬起是一个手势，用唯一 id + 递增序号标识。 */
    private String gestureId = "";
    private int touchSeq = 0;
    /** MOVE 限频：约 30Hz，同一周期只发最新坐标 */
    private static final long MOVE_INTERVAL_MS = 33;
    private long lastMoveSentAt = 0;
    private float pendingMoveX = 0f, pendingMoveY = 0f;
    private boolean hasPendingMove = false;
    private final Runnable sendPendingMove = () -> {
        if (hasPendingMove && signal != null) {
            hasPendingMove = false;
            sendTouch("move", pendingMoveX, pendingMoveY);
            lastMoveSentAt = System.currentTimeMillis();
        }
    };

    private boolean onTouch(android.view.View v, MotionEvent e) {
        if (signal == null) return true;
        int act = e.getActionMasked();
        switch (act) {
            case MotionEvent.ACTION_DOWN:
                // 新会话：生成唯一 id，立即发 down，手指马上落到远端
                gestureId = java.util.UUID.randomUUID().toString();
                touchSeq = 0;
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                downT = System.currentTimeMillis();
                dragging = false;
                hasPendingMove = false;
                lastMoveSentAt = 0;
                sendTouch("down", e.getX(), e.getY());
                return true;

            case MotionEvent.ACTION_MOVE: {
                if (Math.hypot(e.getX() - downX, e.getY() - downY) > SWIPE_THRESHOLD) dragging = true;
                lastX = e.getX(); lastY = e.getY();
                // 只保留最新坐标，按 30Hz 限频发送，绝不每像素发一条
                pendingMoveX = e.getX();
                pendingMoveY = e.getY();
                hasPendingMove = true;
                long now = System.currentTimeMillis();
                if (now - lastMoveSentAt >= MOVE_INTERVAL_MS) {
                    ui.removeCallbacks(sendPendingMove);
                    sendPendingMove.run();
                } else if (!ui.hasCallbacks(sendPendingMove)) {
                    ui.postDelayed(sendPendingMove, MOVE_INTERVAL_MS - (now - lastMoveSentAt));
                }
                return true;
            }

            case MotionEvent.ACTION_UP: {
                ui.removeCallbacks(sendPendingMove);
                // UP 前确保最后一个有效位置已经发出（不被限频吞掉）
                if (hasPendingMove) {
                    hasPendingMove = false;
                    sendTouch("move", e.getX(), e.getY());
                }
                long held = System.currentTimeMillis() - downT;
                // 先结束连续手势，释放远端手指
                sendTouch("up", e.getX(), e.getY());
                // 兼容老协议：短点击/长按仍走原来的 tap/long，滑动不再重复发 swipe
                if (!dragging && held <= 550) {
                    send("tap", e.getX(), e.getY(), 0, 0, 0);
                } else if (!dragging && held > 550) {
                    send("long", e.getX(), e.getY(), 0, 0, Math.min(held, 1500));
                }
                gestureId = "";
                dragging = false;
                return true;
            }

            case MotionEvent.ACTION_CANCEL: {
                ui.removeCallbacks(sendPendingMove);
                hasPendingMove = false;
                sendTouch("cancel", lastX, lastY);
                gestureId = "";
                return true;
            }
        }
        return false;
    }

    /**
     * 发送一个实时触控事件。phase=down/move/up/cancel。
     * space 区分坐标空间：lastIsAppFrame 时沿用原 tapScreen 的应用内部整屏坐标，
     * 否则用真实屏幕坐标；被控端两种都支持。
     */
    private void sendTouch(String phase, float x, float y) {
        try {
            float[] a = norm(x, y);
            if (a == null) return;
            JSONObject o = new JSONObject();
            o.put("phase", phase);
            o.put("gestureId", gestureId);
            o.put("sequence", ++touchSeq);
            o.put("x", a[0]);
            o.put("y", a[1]);
            o.put("space", lastIsAppFrame ? "app" : "screen");
            o.put("t", System.currentTimeMillis());   // 诊断：触控事件发送时刻
            // 用独立 tag，不与原有 cmd/tapScreen 冲突；旧版本忽略未知 tag
            signal.sendTag("touch", o);
        } catch (Throwable ignored) {}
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

    /** 视图坐标 → 画面内 0~1 比例 */
    private float[] norm(float x, float y) {
        if (screen == null) return null;
        int dw = frameW, dh = frameH;
        if (dw <= 0 || dh <= 0) return null;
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

    // ---------- 生命周期 ----------

    @Override public void onBackPressed() {
        finish();
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        // 旋转时不重建界面，避免连接被断开
    }

    @Override protected void onDestroy() {
        destroyed = true;
        if (current == this) current = null;
        ui.removeCallbacksAndMessages(null);
        if (signal != null) {
            try { signal.sendTag("bye", new JSONObject()); } catch (Throwable ignored) {}
            signal.stop();
        }
        // P0-1：控制端退出/断连，通知被控端释放可能还按着的手指
        try {
            JSONObject cc = new JSONObject();
            cc.put("phase", "cancel");
            cc.put("gestureId", gestureId);
            cc.put("sequence", ++touchSeq);
            if (signal != null) signal.sendTag("touch", cc);
        } catch (Throwable ignored) {}
        synchronized (frameLock) { pendingFrame = null; }
        synchronized (displayLock) {
            if (pendingShow != null && !pendingShow.isRecycled()) pendingShow.recycle();
            pendingShow = null;
        }
        if (showing != null && !showing.isRecycled()) showing.recycle();
        showing = null;
        if (reusable != null && !reusable.isRecycled()) reusable.recycle();
        reusable = null;
        try { decoder.shutdownNow(); } catch (Throwable ignored) {}
        // 麦克风一定要停：否则退出后还在录，用户是完全不知道的
        micOn = false;
        try { if (mic != null) { mic.stop(); mic = null; } } catch (Throwable ignored) {}
        if (player != null) { player.stop(); player = null; }
        if (voiceIn != null) { voiceIn.stop(); voiceIn = null; }
        super.onDestroy();
    }
}
