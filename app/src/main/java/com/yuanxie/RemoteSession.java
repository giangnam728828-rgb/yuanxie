package com.yuanxie;

import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.util.Log;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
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
    /** H.264 直接解到这块 Surface 上显示，不经过 Bitmap */
    private TextureView texture;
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
    /** 对方编码尺寸（H.264 解码器按这个开） */
    private int encW = 0, encH = 0;
    /** D：当前视频流代次（来自 videoMode 或帧头 G 字段） */
    private volatile long videoGeneration = 1;
    /** 解码器所属代次；-1 表示还没有解码器 */
    private volatile long decoderGeneration = -1;
    /** 当前解码器是按什么尺寸创建的 */
    private volatile int decoderEncW = 0, decoderEncH = 0;
    /** 当前解码器用的 CSD（重建时对比，避免无谓重建） */
    private byte[] decoderCsd = null;
    /** 当前实际显示内容的像素尺寸：H.264 用编码尺寸，JPEG 用 Bitmap 尺寸。 */
    private int contentW = 0, contentH = 0;
    /** 内容在容器中的 FIT_CENTER 矩形；触控映射和诊断都使用这一份状态。 */
    private final RectF contentRect = new RectF();
    private final Matrix displayMatrix = new Matrix();
    private String lastGeometryLog = "";
    /**
     * v9 D2：几何更新合并。同一时刻 UI 队列里最多一个几何任务，
     * 多次尺寸变化合并为一次最终状态更新；逐帧重复的 setMeta/onH264
     * 不再各自 post 一个 applyDisplayGeometry。
     */
    private volatile boolean geometryDirty;
    private volatile boolean geometryUpdatePosted;
    private volatile String lastGeometryKey = "";
    /** v9 F：触控确认统计（协助端自己时钟算 RTT）。 */
    private final TouchAckTracker touchAckTracker = new TouchAckTracker();
    /** H.264 解码器；只在对方切到 H.264 时创建 */
    private volatile VideoDecoder h264;
    /** 当前画面是不是 H.264 */
    private volatile boolean usingH264 = false;
    /** 帧确认：最近回传的序号和时间，限制回传频率 */
    private int lastAckSeq = 0;
    private long lastAckAt = 0;
    /** F2：累计收到的视频字节与已显示帧数，随 vack 回传，发送端据此算真实交付吞吐 */
    private final java.util.concurrent.atomic.AtomicLong recvVideoBytes =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong shownFrameCount =
            new java.util.concurrent.atomic.AtomicLong();
    /** 解码器起不来时通知对方的节流标记 */
    private volatile long fallbackSentAt = 0;
    private boolean lastIsAppFrame = false;

    private float downX, downY;
    private long downT;
    private boolean dragging;
    private float lastX, lastY;

    /** G2：分片大小（字节）。对端只有在收到这个声明后才开始切片。 */
    private static final int CHUNK_SIZE = 8 * 1024;
    /** G2：本端愿意接收的最大分片（发送端自适应不得越界）。 */
    private static final int CHUNK_MAX = 32 * 1024;
    /** G2：分片重组器。字节/帧数/超时都在它内部限死，缺片整帧放弃。 */
    private final VideoChunkAssembler assembler = new VideoChunkAssembler();

    private static final float SWIPE_THRESHOLD = 24f;
    private static final long MOVE_INTERVAL_MS = 33L; // ~30Hz
    private String activeGestureId = "";
    private int gestureSeq = 0;
    /** v10 P0-2：手指事件到达时刻（纳秒单调时钟），sendTouch 时算入队耗时。 */
    private long lastInputEventAtNs = -1;
    /** v10 P0-2：手指事件 → 发送入队的耗时样本（最近 100 条）。 */
    private final java.util.ArrayDeque<Long> inputEnqueueSamples = new java.util.ArrayDeque<>();
    private volatile long lastInputEnqueueMs = -1;
    private volatile long maxInputEnqueueMs = -1;
    /** v11 A3：触控消息发送失败计数（队列满/未连接/底层失败 —— 不登记待确认）。 */
    private final java.util.concurrent.atomic.AtomicLong touchSendFailures =
            new java.util.concurrent.atomic.AtomicLong();
    /** v11 D/E：双通道承载（非 null = 已尝试建立）。 */
    private volatile DualChannels dual;
    // ---- v12 B：能力交换状态（sessionId + generation，旧 session 响应不得用于新 session）----
    /** 本端 legacy 会话的 sessionId。 */
    private volatile String capSessionId = "";
    /** 本端能力版本号（每次连接 +1）。 */
    private volatile int capVersion = 0;
    /** 对端最近一次声明的能力（带 sessionId 与 generation）。 */
    private volatile String peerCapSessionId = "";
    private volatile int peerCapVersion = -1;
    private volatile boolean peerDualSupported = false;
    /** Worker 是否声明支持双通道（由 ready/能力端点写入，阶段 C）。 */
    private volatile boolean workerDualSupported = false;
    /** v12 C：Worker 声明的协议版本。 */
    private volatile int workerProtocolVersion = 0;
    /** v12 C：Worker 能力是否已验证（ready 声明 dualChannel=true）。 */
    private volatile boolean workerCapVerified = false;
    /** v12 C：Worker 实际部署提交（来自 ready，诊断面板显示）。 */
    private volatile String workerCommit = "";
    /** v11 A3：最近一次触控发送失败的时刻与原因（诊断面板用）。 */
    private volatile long lastTouchSendFailureAtMs = 0;
    private volatile int lastTouchSendFailureKind = -1;

    /** v11 A3：触控发送失败计数（队列满/未连接/底层失败）。 */
    public long touchSendFailureCount() { return touchSendFailures.get(); }
    /** v11 A3：最近一次触控发送失败的原因码（Signal.SEND_*）。 */
    public int lastTouchSendFailureKind() { return lastTouchSendFailureKind; }
    private float pendingMoveX, pendingMoveY;
    private boolean pendingMove;
    private long lastMoveSentAt;
    private final Runnable moveFlush = this::flushPendingMove;
    private long lastFrameAt = 0;
    /** A3 基线：最近一秒显示帧数（由 stallCheck 每秒采样一次） */
    private int shownWindow;
    private long shownWindowStart = 0;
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
        try { android.util.Log.i("yuanxie", "协助端 " + BuildInfo.line()); } catch (Throwable ignored) {}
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
    public void onAudio(int kind, byte[] pcm, int rate, int channels, String format) {
        // H3：A-law 8k → 解码并上采样回播放器要求的 16k PCM16；
        // 其他（含旧客户端不带 F 字段）按原样当 PCM16 播。
        byte[] decoded = pcm;
        int playRate = rate;
        if (AudioCodec.FORMAT_ALAW8.equals(format)) {
            decoded = AudioCodec.alaw8kToPcm16k(pcm);
            playRate = MicCapture.RATE;
        }
        onAudio(kind, decoded, playRate, channels);
    }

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
        root.addView(screen, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        screen.setOnTouchListener(this::onTouch);

        // H.264 画面直接渲染到这块 TextureView 上，两种画面同一套坐标换算
        texture = new TextureView(this);
        // 变换没有覆盖的区域必须透出根布局的黑色背景，否则会露出系统默认底色
        texture.setOpaque(false);
        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                applyDecoderSurfaceSize(st);
                requestGeometryUpdate();
                ensureDecoderFor(videoGeneration, encW, encH);
            }

            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                applyDecoderSurfaceSize(st);
                requestGeometryUpdate();
            }

            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                releaseDecoder();
                return true;
            }

            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {
                VideoDecoder d = h264;
                if (d != null) d.noteTextureUpdated();
            }
        });
        texture.setVisibility(android.view.View.GONE);
        texture.setOnTouchListener(this::onTouch);
        root.addView(texture, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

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

        // 容器尺寸只由布局系统决定；每次真实布局完成后重算内容 Matrix。
        root.addOnLayoutChangeListener((v, left, top, right, bottom,
                                        oldLeft, oldTop, oldRight, oldBottom) ->
                requestGeometryUpdate());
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
                        // 麦克风是音频（P1），不能走视频的 sendBytes（P2）。
                        signal.sendAudioBytes(Frames.audio(Frames.KIND_GUEST_MIC,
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

    /** v12 B：发送完整 videoCap（h264/chunk/alaw/dualChannel + sessionId/version）。 */
    private void sendFullVideoCap() {
        try {
            JSONObject cap = new JSONObject();
            cap.put("h264", true);
            cap.put("chunk", CHUNK_SIZE);
            cap.put("chunkMax", CHUNK_MAX);
            cap.put("alaw", true);
            cap.put("dualChannel", true);
            cap.put("sessionId", capSessionId);
            cap.put("capabilityVersion", capVersion);
            signal.sendTag("videoCap", cap);
        } catch (Throwable ignored) {}
    }

    /**
     * v11 D/E：双向能力确认后建立双通道。
     * v12 A：双通道总开关关闭时不创建任何新连接，保持 legacy。
     */
    private void openDualChannels() {
        if (!Signal.DUAL_CHANNEL_ENABLED) return;
        // v12 C：Worker 能力验证是强制门槛 —— 只有 Worker 明确声明
        // dualChannel=true（对端 App 声明不算数）才允许建立第二条连接。
        if (!workerCapVerified) return;
        // v12 B：对端能力也必须在本次 session 中验证过。
        if (!peerDualSupported || !capSessionId.equals(peerCapSessionId)) return;
        if (dual != null) return;
        Signal s = signal;
        if (s == null) return;
        DualChannels d = new DualChannels(RelayConfig.base(this), room, "guest",
                new DualChannels.Callbacks() {
                    @Override public void onControlText(JSONObject o) {
                        s.relayText(o);
                    }
                    @Override public void onMediaBinary(byte[] b) {
                        // media 通道的二进制同样走 Signal 的完整解析（画面/声音）。
                        s.relayBinary(b);
                    }
                    @Override public void onState(DualChannels.State st, String why) {
                        runOnUiThread(() -> {
                            if (tip != null && st == DualChannels.State.DUAL) {
                                setTip("双通道已就绪：控制/媒体分离传输");
                            } else if (tip != null && st == DualChannels.State.FAILED) {
                                setTip("双通道建立失败（" + why + "），继续使用原连接");
                            }
                        });
                    }
                    @Override public void onFallbackToLegacy(String why) {
                        // v12 D：上层无需额外动作 —— Signal.send 检查
                        // State.DUAL，FAILED 后自动全部回退 legacy。
                        runOnUiThread(() -> {
                            if (tip != null) setTip("已回退普通通道（" + why + "），触控继续可用");
                        });
                    }
                });
        dual = d;
        s.setDualChannels(d);
        d.open();
    }

    private void connect() {
        // v12 B：每次 legacy 连接生成新 sessionId，能力交换只认本次会话。
        capSessionId = "s" + Long.toHexString(System.nanoTime());
        capVersion = 1;
        peerCapSessionId = "";
        peerCapVersion = -1;
        signal = new Signal(this, room, "guest", RelayConfig.base(this), new Signal.Listener() {            @Override public void onOpen() {
                signal.sendTag("hello", new JSONObject());
                // 告诉对方「我这边能解 H.264」。老版本不会发这条，
                // 于是对方就继续用 JPEG，不会把不认识的码流塞过来。
                try {
                    JSONObject cap = new JSONObject();
                    cap.put("h264", true);
                    cap.put("chunk", CHUNK_SIZE);      // G2：声明可分片接收
                    cap.put("chunkMax", CHUNK_MAX);    // G2：愿意接收的最大分片
                    cap.put("alaw", true);             // H3：能解 A-law 8k 低带宽音频
                    // v11 D2：能力协商 —— 声明双通道支持。
                    cap.put("dualChannel", true);
                    signal.sendTag("videoCap", cap);
                } catch (Throwable ignored) {}
                runOnUiThread(() -> { if (tip != null)
                        setTip(direct ? "已直连上对方，等待对方开始分享…"
                                : "已连上房间「" + room + "」，等待对方开始分享…"); });
            }
            @Override public void onMessage(JSONObject obj) {
                String t = obj.optString("tag", obj.optString("t"));
                if ("ready".equals(t)) {
                    // v12 C：Worker ready 带真实协议能力 —— 记录版本，
                    // 只有明确 dualChannel=true 才允许后续建立第二条连接。
                    workerProtocolVersion = obj.optInt("protocolVersion", 0);
                    workerDualSupported = obj.optBoolean("dualChannel", false);
                    workerCapVerified = workerDualSupported;
                    workerCommit = obj.optString("workerCommit", "");
                    runOnUiThread(() -> {
                        if (tip != null) setTip("已连上房间「" + room + "」（若一直没画面，确认两台手机房间号一致）"
                                + (workerDualSupported ? "\nWorker 支持双通道" : "\nWorker 保持单通道"));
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
                } else if ("videoHello".equals(t)) {
                    // 对方重新连上了，问一句我能不能解 H.264
                    // v12 B：回复带 sessionId + generation，旧 session 的响应直接忽略。
                    sendFullVideoCap();
                    // v11 D2：host 在 videoHello 里声明双通道能力 → 建立双通道。
                    if (obj.optBoolean("dualChannel", false)) openDualChannels();
                } else if ("videoCap".equals(t)) {
                    // v12 B：只接受本次 session 的能力声明；旧 session 的迟到响应作废。
                    String sid = obj.optString("sessionId", "");
                    if (!capSessionId.equals(sid)) {
                        // 旧 session 的能力响应不得用于新 session。
                        return;
                    }
                    peerCapSessionId = sid;
                    peerCapVersion = obj.optInt("capabilityVersion", -1);
                    peerDualSupported = obj.optBoolean("dualChannel", false);
                    // v12 B：host 声明双通道能力 → 协商入口（总开关关闭时保持 legacy）。
                    if (peerDualSupported) openDualChannels();
                } else if ("videoMode".equals(t)) {
                    boolean toH264 = "h264".equals(obj.optString("mode", ""));
                    int w = obj.optInt("w", 0), h = obj.optInt("h", 0);
                    int w2 = obj.optInt("w2", 0), h2 = obj.optInt("h2", 0);
                    if (w > 0 && h > 0) { frameW = w; frameH = h; }
                    if (w2 > 0 && h2 > 0) { encW = w2; encH = h2; }
                    if (toH264 && encW > 0 && encH > 0) {
                        contentW = encW;
                        contentH = encH;
                    }
                    // D2：代次变化 = 解码器必须重建（尺寸/编码器换了）
                    videoGeneration = obj.optLong("generation", videoGeneration);
                    runOnUiThread(() -> {
                        if (toH264) {
                            if (texture != null && texture.isAvailable()) {
                                applyDecoderSurfaceSize(texture.getSurfaceTexture());
                                ensureDecoderFor(videoGeneration, encW, encH);
                            }
                            if (tip != null) setTip("");
                        } else {
                            releaseDecoder();
                        }
                        requestGeometryUpdate();
                    });
                } else if ("touchAck".equals(t)) {
                    // v9 F：被控端回的触控确认。用自己时钟算往返耗时，
                    // 统计进 tracker，随下一次 vack 捎回发送端诊断行。
                    touchAckTracker.recordAck(obj.optString("gestureId", ""),
                            obj.optInt("sequence", -1), obj.optString("stage", ""));
                } else if ("peer".equals(t)) {
                    boolean online = obj.optBoolean("online", false);
                    String why = obj.optString("reason", "");
                    // v12 B：guest 先进入、host 后进入时，host 的 videoHello
                    // 在 guest 已连上后才到；无论哪种入房顺序，peer 上线即
                    // 重发一次完整 videoCap（带本次 sessionId），保证 host
                    // 拿到的是当前会话的能力。
                    if (online) sendFullVideoCap();
                    runOnUiThread(() -> {
                        if (tip == null) return;
                        if (online) setTip("对方已在线，等待画面…");
                        else if ("replaced".equals(why)) setTip("这个房间被另一台设备占用了");
                        else setTip("对方已离线（房间「" + room + "」还连着）");
                    });
                }
            }
            @Override public void onClosed(String why) {
                // 断线：丢弃通道上尚未发出的 MOVE 插槽；默认不重放旧手势，
                // 重连后由新的 touchDown 生成新的 gestureId。
                ui.removeCallbacks(moveFlush);
                pendingMove = false;
                activeGestureId = "";
                runOnUiThread(() -> { if (tip != null) setTip(why); });
            }
        });
        // 画面和声音统一在这里接：画面照旧显示，声音按种类分到两路播放器
        signal.setSink(new Signal.Sink() {
            @Override public void onVideo(JSONObject meta, byte[] payload) {
                // G2：分片先重组，重组出的整帧再走原来的 JPEG/H.264 通路。
                // 缺片/超时/旧代次都由 assembler 直接丢弃，不会把半帧交给解码器。
                if (meta != null && meta.optInt("K", Frames.KIND_FRAME) == Frames.KIND_CHUNK) {
                    VideoChunkAssembler.Frame whole = assembler.offer(new VideoChunkAssembler.Chunk(
                            meta.optInt("ci", 0), meta.optInt("cc", 1),
                            meta.optInt("TS", 0), meta.optInt("off", 0),
                            meta.optLong("G", 0), meta.optInt("F", 0),
                            meta.optInt("I", 0) == 1, meta.optInt("C", 0) == 1,
                            meta.optInt("K0", Frames.KIND_H264), payload));
                    if (whole == null) return;
                    recvVideoBytes.addAndGet(whole.packet.length);
                    deliverVideo(whole.packet);
                    return;
                }
                if (payload != null) recvVideoBytes.addAndGet(payload.length);
                if (meta != null && meta.optInt("K", Frames.KIND_FRAME) == Frames.KIND_H264) {
                    onH264(meta, payload);
                } else {
                    // JPEG 帧：对方可能刚从 H.264 回退，先把解码器收掉
                    if (usingH264 || h264 != null) releaseDecoder();
                    showFrame(payload);
                }
            }

            @Override public void onAudio(int kind, byte[] pcm, int rate, int channels) {
                RemoteSession.this.onAudio(kind, pcm, rate, channels);
            }

            @Override public void onAudio(int kind, byte[] pcm, int rate, int channels,
                                          String format) {
                RemoteSession.this.onAudio(kind, pcm, rate, channels, format);
            }
        });
        if (direct) signal.useDirectConnect(dAddr, dPort, dCode);
        signal.start();
    }

    /**
     * 一帧完整视频包（重组成整帧后）的派发：解析出 JSON 头，再走原通路。
     */
    private void deliverVideo(byte[] packet) {
        if (packet == null || packet.length < 5 || packet[0] != 0) {
            showFrame(packet);
            return;
        }
        int jsonLen = ((packet[1] & 0xFF) << 24) | ((packet[2] & 0xFF) << 16)
                | ((packet[3] & 0xFF) << 8) | (packet[4] & 0xFF);
        if (jsonLen <= 0 || 5 + jsonLen > packet.length) {
            showFrame(packet);
            return;
        }
        int off = 5 + jsonLen;
        byte[] payload = new byte[packet.length - off];
        System.arraycopy(packet, off, payload, 0, payload.length);
        JSONObject meta;
        try {
            meta = new JSONObject(new String(packet, 5, jsonLen,
                    java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return;
        }
        int kind = meta.optInt("K", Frames.KIND_FRAME);
        if (kind == Frames.KIND_H264) {
            onH264(meta, payload);
        } else if (kind == Frames.KIND_FRAME) {
            if (usingH264 || h264 != null) releaseDecoder();
            showFrame(payload);
        }
    }

    /** 一帧画面到达（可能来自大包，也可能来自消息里的 base64） */
    public void showFrame(byte[] jpg) {
        if (jpg == null || jpg.length == 0) return;
        decode(jpg);
    }

    /**
     * I4：JPEG 最新待解码槽位。
     *
     * 旧实现「解码忙就直接丢新帧」，结果解码器慢的时候画面停在一个旧帧上，
     * 新帧全被丢掉，看起来就是卡住。现在忙的时候只保留最新一帧，
     * 解码线程做完立刻取它，永远显示最新画面，也不会堆积 UI 任务。
     */
    private volatile byte[] pendingJpeg;

    private void decode(byte[] jpg) {
        if (jpg == null || jpg.length == 0) return;
        if (!decoding.compareAndSet(false, true)) {
            pendingJpeg = jpg;      // 只留最新，旧的自动被覆盖
            return;
        }
        final byte[] data = jpg;
        try {
            decoder.execute(() -> {
                Bitmap bmp = null;
                boolean handed = false;
                try {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inPreferredConfig = Bitmap.Config.RGB_565;   // 省一半内存
                    o.inMutable = true;
                    // 复用上一帧的位图：一帧 1080x810 的 RGB_565 约 1.7MB，
                    // 每秒十几帧就是几十 MB 的分配量，GC 一跑画面就顿一下。
                    // 复用之后基本不再分配大块内存。
                    Bitmap reuse = reusable;
                    reusable = null;
                    if (reuse != null && !reuse.isRecycled() && reuse.isMutable()) {
                        o.inBitmap = reuse;
                    }
                    try {
                        bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                    } catch (Throwable t) {
                        // 尺寸或配置对不上时 inBitmap 会抛异常，退回普通解码
                        o.inBitmap = null;
                        bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                    }
                    if (bmp != null) { render(bmp); handed = true; }
                } catch (Throwable ignored) {
                } finally {
                    if (!handed && bmp != null && !bmp.isRecycled()) {
                        if (reusable == null) reusable = bmp;
                        else bmp.recycle();
                    }
                    decoding.set(false);
                    // I4：解码完成立刻取最新待处理帧，不处理过期的一连串画面。
                    // 这里直接调用 decode：decoding 已经置回 false，由它自己重新占用。
                    byte[] next = pendingJpeg;
                    if (next != null) {
                        pendingJpeg = null;
                        decode(next);
                    }
                }
            });
        } catch (Throwable t) {
            decoding.set(false);
        }
    }

    /** 中继在每帧前带一个 JSON 头：{"M":[真实宽,真实高],"A":0/1} */
    public void setMeta(JSONObject meta) {
        try {
            // v9 D1：只有状态真的变了才请求几何更新。普通 P 帧的 meta
            // 与上一帧完全相同，以前每帧都要 post 一次 applyDisplayGeometry。
            boolean changed = false;
            org.json.JSONArray m = meta.optJSONArray("M");
            if (m != null && m.length() == 2) {
                int fw = m.optInt(0), fh = m.optInt(1);
                if (fw != frameW || fh != frameH) { frameW = fw; frameH = fh; changed = true; }
            }
            int w2 = meta.optInt("w2", 0), h2 = meta.optInt("h2", 0);
            if (w2 > 0 && h2 > 0) {
                if (w2 != encW || h2 != encH) { encW = w2; encH = h2; changed = true; }
                if (usingH264 && (w2 != contentW || h2 != contentH)) {
                    contentW = w2; contentH = h2; changed = true;
                }
            }
            long g = meta.optLong("G", 0);
            if (g > 0 && g != videoGeneration) { videoGeneration = g; changed = true; }
            lastIsAppFrame = meta.optInt("A", 0) == 1;
            if (changed) requestGeometryUpdate();
        } catch (Exception ignored) {}
    }

    // ---------- H.264 解码路径（D） ----------

    /** 收到一帧 H.264：配置包先存着，画面帧直接喂解码器。 */
    public void onH264(JSONObject meta, byte[] payload) {
        if (payload == null || payload.length == 0) return;
        long gen = videoGeneration;
        int w2 = encW, h2 = encH;
        if (meta != null) {
            org.json.JSONArray m = meta.optJSONArray("M");
            if (m != null && m.length() == 2) {
                frameW = m.optInt(0);
                frameH = m.optInt(1);
            }
            w2 = meta.optInt("w2", encW);
            h2 = meta.optInt("h2", encH);
            long g = meta.optLong("G", 0);
            if (g > 0) gen = g;
        }
        boolean config = meta != null && meta.optInt("C", 0) == 1;
        boolean key = meta != null && meta.optInt("I", 0) == 1;
        int seq = meta == null ? 0 : meta.optInt("N", 0);
        long ptsUs = meta == null ? 0L : meta.optLong("P", 0L);
        boolean sizeChanged = false;
        if (w2 > 0 && h2 > 0 && (w2 != encW || h2 != encH)) {
            encW = w2;
            encH = h2;
            if (usingH264) { contentW = w2; contentH = h2; }
            sizeChanged = true;
        }
        if (config) {
            // SPS/PPS 只用来初始化解码器：留着等创建时塞进 MediaFormat。
            // 不把它当普通帧喂进去 —— 有些解码器收到「只有参数集、没有图像」的包会报错。
            pendingCsd = payload;
            ensureDecoderFor(gen, w2 > 0 ? w2 : encW, h2 > 0 ? h2 : encH);
            if (sizeChanged) requestGeometryUpdate();
            return;
        }
        // D4：代次或编码尺寸不一致 = 迟到的旧代次帧，一律拒绝。
        // 解码器等 videoMode/CSD/IDR 齐全后由 ensureDecoderFor 重建。
        if (h264 == null || !h264.isRunning()
                || gen != decoderGeneration || w2 != decoderEncW || h2 != decoderEncH) {
            return;
        }
        ensureDecoderFor(gen, w2, h2);
        // v9 D1：普通 P 帧不触发几何重算，只有编码尺寸真的变了才请求。
        if (sizeChanged) requestGeometryUpdate();
        VideoDecoder d = h264;
        if (d != null && d.isRunning()) {
            d.feed(payload, key, seq, ptsUs);
        } else {
            notifyFallback();
        }
    }

    /** 把 TextureView 的缓冲尺寸设成码流尺寸，避免拉伸变形。 */
    private void applyDecoderSurfaceSize(SurfaceTexture st) {
        if (st == null) return;
        int w = encW > 0 ? encW : frameW;
        int h = encH > 0 ? encH : frameH;
        if (w <= 0 || h <= 0) return;
        try { st.setDefaultBufferSize(w, h); } catch (Throwable ignored) {}
    }

    /**
     * 需要时创建解码器（D4 重构）。
     *
     * 只有以下条件全部满足才复用现有解码器：
     *   - streamGeneration 一致
     *   - 编码宽度一致
     *   - 编码高度一致
     *   - CSD 配置一致
     *   - 解码器仍处于运行状态
     * 否则：停旧解码器 → 清旧待解码帧（VideoDecoder.stop 内完成）→
     * 更新 SurfaceTexture 默认缓冲尺寸 → 用最新 CSD 重建 → 等新 IDR。
     */
    private void ensureDecoderFor(long gen, int w, int h) {
        if (texture == null || !texture.isAvailable()) return;
        SurfaceTexture st = texture.getSurfaceTexture();
        if (st == null) return;
        int cw = w > 0 ? w : encW;
        int ch = h > 0 ? h : encH;
        if (cw <= 0 || ch <= 0) return;
        VideoDecoder existing = h264;
        if (existing != null && existing.isRunning()
                && gen == decoderGeneration && cw == decoderEncW && ch == decoderEncH
                && java.util.Arrays.equals(decoderCsd, pendingCsd)) {
            return;   // 完全兼容，复用
        }
        if (existing != null) {
            h264 = null;
            decoderGeneration = -1;
            try { existing.stop(); } catch (Throwable ignored) {}
        }
        applyDecoderSurfaceSize(st);
        VideoDecoder dec = VideoDecoder.create(cw, ch,
                new android.view.Surface(st), pendingCsd, new VideoDecoder.Sink() {
                    @Override public void onShown(int seq) {
                        onH264Shown(seq);
                    }

                    @Override public void onNeedKeyFrame() {
                        requestKeyframe();
                    }

                    @Override public void onError(String why) {
                        android.util.Log.w("yuanxie", "H.264 解码失败，回退 JPEG：" + why);
                        releaseDecoder();
                        notifyFallback();
                    }

                    @Override public void onOutputFormat(int outW, int outH) {
                        // D5：解码器实际输出尺寸与声明不符 → 重建并重新同步
                        if (outW > 0 && outH > 0
                                && (outW != decoderEncW || outH != decoderEncH)) {
                            android.util.Log.w("yuanxie", "解码输出尺寸 " + outW + "x" + outH
                                    + " 与声明 " + decoderEncW + "x" + decoderEncH
                                    + " 不符，重建解码器");
                            releaseDecoder();
                            requestKeyframe();
                        }
                    }
                });
        if (dec == null) {
            notifyFallback();
            return;
        }
        h264 = dec;
        decoderGeneration = gen;
        decoderEncW = cw;
        decoderEncH = ch;
        decoderCsd = pendingCsd == null ? null : pendingCsd.clone();
        android.util.Log.i("yuanxie", "H.264 解码器已启动 " + cw + "x" + ch + " 代次" + gen);
    }

    /**
     * 一帧 H.264 真正显示出来了。
     *
     * v9 E：这个回调运行在 MediaCodec 的 HandlerThread（见 VideoDecoder.Sink
     * 的线程约定），绝不能直接操作 View。以前这里每帧都调 setTip("")，
     * TextView 操作跑在解码线程上；现在：
     *  - 帧序号/计数只在线程安全的非 UI 逻辑里更新；
     *  - 首帧才用一次 runOnUiThread 切 TextureView，并在那里面清 tip；
     *  - vack 与 UI 完全分离：UI 更新抛异常也不能跳过显示确认。
     */
    private void onH264Shown(int seq) {
        lastFrameAt = System.currentTimeMillis();
        shownWindow++;
        shownFrameCount.incrementAndGet();
        if (!usingH264) {
            usingH264 = true;
            runOnUiThread(() -> {
                try {
                    if (texture != null) texture.setVisibility(android.view.View.VISIBLE);
                    if (screen != null) {
                        screen.setVisibility(android.view.View.GONE);
                        screen.setImageDrawable(null);
                    }
                    releaseShowingBitmap();
                    // 首帧显示后才清提示；之后每帧不再碰 tip。
                    if (tip != null && tip.getText().length() > 0) setTip("");
                    requestGeometryUpdate();
                } catch (Throwable ignored) {}
            });
        }
        // 帧确认：最多每 200ms 回传一次，绝不每帧都发，避免把控制通道刷爆。
        // F2：同时带回累计接收字节与显示帧数 —— 发送端只有靠这个增量才能知道
        // 「对方真的收到了多少」，本地 send() 被接受只代表进了本地队列。
        // v9 F：同时捎带 TouchAck RTT 统计，供发送端诊断行显示。
        long now = System.currentTimeMillis();
        if (seq > 0 && seq != lastAckSeq && now - lastAckAt > 200) {
            lastAckSeq = seq;
            lastAckAt = now;
            sendVack(seq);
        }
    }

    /** 发一次 vack（与 UI 更新分离：这里抛异常也不影响已记录的显示帧数）。 */
    private void sendVack(int seq) {
        try {
            JSONObject o = new JSONObject();
            o.put("n", seq);
            o.put("rx", recvVideoBytes.get());
            o.put("shown", shownFrameCount.get());
            addTouchAckStats(o);
            if (signal != null) signal.sendTag("vack", o);
        } catch (Throwable ignored) {}
    }

    /** 把 TouchAck RTT 统计（有样本时）塞进 vack，发送端据此显示触控往返耗时。 */
    private void addTouchAckStats(JSONObject o) {
        try {
            long rtt = touchAckTracker.lastRttMs();
            if (rtt >= 0) {
                o.put("tack", rtt);
                o.put("tack50", touchAckTracker.p50Ms());
                o.put("tack95", touchAckTracker.p95Ms());
            }
            // v10 B：分阶段 RTT（RECEIVED / ACCEPTED / COMPLETED 各自的最近与 p50/p95）。
            long rr = touchAckTracker.lastReceivedRttMs();
            if (rr >= 0) {
                o.put("tackRecv", rr);
                o.put("tackRecv50", touchAckTracker.p50ReceivedMs());
                o.put("tackRecv95", touchAckTracker.p95ReceivedMs());
            }
            long ra = touchAckTracker.lastAcceptedRttMs();
            if (ra >= 0) {
                o.put("tackAcc", ra);
                o.put("tackAcc50", touchAckTracker.p50AcceptedMs());
                o.put("tackAcc95", touchAckTracker.p95AcceptedMs());
            }
            // v11 B：APPLIED（位置更新已进 Android 手势派发回调）与 SUPERSEDED
            // （MOVE 在派发前被更新替换）的阶段统计。
            long rap = touchAckTracker.lastAppliedRttMs();
            if (rap >= 0) {
                o.put("tackApplied", rap);
                o.put("tackApplied50", touchAckTracker.p50AppliedMs());
                o.put("tackApplied95", touchAckTracker.p95AppliedMs());
            }
            long rsup = touchAckTracker.lastSupersededRttMs();
            if (rsup >= 0) {
                o.put("tackSuperseded", rsup);
                o.put("tackSup50", touchAckTracker.p50SupersededMs());
                o.put("tackSup95", touchAckTracker.p95SupersededMs());
            }
            o.put("tackAppliedN", touchAckTracker.appliedCount());
            o.put("tackSupersededN", touchAckTracker.supersededCount());
            o.put("tackGestureDoneN", touchAckTracker.completedCount());
            o.put("tackAppliedDispN", ControlService.touchAppliedCount());
            o.put("tackSupersededDispN", ControlService.touchSupersededCount());
            o.put("tackRejectedN", touchAckTracker.rejectedCount());
            long rc = touchAckTracker.lastCompletedRttMs();
            if (rc >= 0) {
                o.put("tackComp", rc);
                o.put("tackComp50", touchAckTracker.p50CompletedMs());
                o.put("tackComp95", touchAckTracker.p95CompletedMs());
            }
            o.put("tackTimeout", touchAckTracker.timeoutCount());
            o.put("tackPending", touchAckTracker.pendingCount());
            // v10 C/D：调度等待与合并/丢弃计数（发送端诊断行显示）。
            if (signal != null) {
                o.put("schedWait50", signal.controlWaitP50Ms());
                o.put("schedWait95", signal.controlWaitP95Ms());
                o.put("schedWaitMax", signal.maxControlWaitMs());
                o.put("coalMoves", signal.coalescedMoveCount());
                o.put("dropMoves", signal.droppedMoveCount());
                o.put("dropCtl", signal.droppedControlCount());
                // v11 A2：因旧手势未结束 / 容量不足被拒的新手势 DOWN。
                o.put("rejDown", signal.rejectedNewGestureDownCount());
                o.put("ctlQ", signal.controlQueueSize());
                o.put("ctlQB", signal.controlQueueBytes());
                o.put("unkQ", signal.unknownQueueEpisodeCount());
            }
            // v10 P0-2：手指事件 → 发送入队耗时。
            long ie50 = p50InputEnqueueMs();
            if (ie50 >= 0) {
                o.put("inEnq50", ie50);
                o.put("inEnq95", p95InputEnqueueMs());
                o.put("inEnqMax", maxInputEnqueueMs);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * v9 D：请求一次几何更新（合并机制）。
     * 多次调用只会在 UI 队列里留一个任务；任务执行时读最新的
     * root/content/代次状态，applyDisplayGeometry 里再用 key 去重。
     * 可在任意线程调用。
     */
    private void requestGeometryUpdate() {
        if (geometryUpdatePosted) {
            geometryDirty = true;
            return;
        }
        geometryDirty = true;
        geometryUpdatePosted = true;
        runOnUiThread(() -> {
            geometryUpdatePosted = false;
            if (!geometryDirty) return;
            geometryDirty = false;
            applyDisplayGeometry();
        });
    }

    /** 当前几何状态的 key：只有它变了才需要重算 Matrix / 诊断字符串。 */
    private String geometryKey(int vw, int vh) {
        return vw + "x" + vh + "|" + contentW + "x" + contentH
                + "|" + frameW + "x" + frameH + "|" + videoGeneration
                + "|" + (usingH264 ? 1 : 0);
    }

    /**
     * 容器始终 MATCH_PARENT；这里只计算内容 FIT_CENTER 矩形并设置 TextureView Matrix。
     * JPEG 由 ImageView 的 FIT_CENTER 显示，但触控和诊断共用同一个 contentRect。
     */
    private void applyDisplayGeometry() {
        if (root == null || texture == null || screen == null) return;
        int vw = root.getWidth(), vh = root.getHeight();
        if (vw <= 0 || vh <= 0) return;

        // v9 D1：同一状态不重复重算 Matrix、诊断字符串和 setTransform。
        String gkey = geometryKey(vw, vh);
        if (gkey.equals(lastGeometryKey)) return;
        lastGeometryKey = gkey;

        int dw = contentW > 0 && contentH > 0 ? contentW : frameW;
        int dh = contentW > 0 && contentH > 0 ? contentH : frameH;
        if (dw <= 0 || dh <= 0) {
            dw = encW > 0 ? encW : frameW;
            dh = encH > 0 ? encH : frameH;
        }
        if (dw <= 0 || dh <= 0) return;

        DisplayGeometry.Rect r = DisplayGeometry.fitCenter(vw, vh, dw, dh);
        contentRect.set(r.left, r.top, r.right, r.bottom);

        if (usingH264 && texture.isAvailable() && contentW > 0 && contentH > 0) {
            // B2：TextureView 的变换矩阵方向是 View→Buffer（Camera2 官方方式：
            // setRectToRect(viewRect, bufferRect, FILL)），不是 buffer→view。
            // 内容矩形与触控 norm() 用的是同一份 contentRect，显示与触控严格对应。
            DisplayGeometry.Mat9 m = DisplayGeometry.displayMatrix(
                    vw, vh, contentW, contentH);
            displayMatrix.setValues(m.v);
            texture.setTransform(displayMatrix);
        } else {
            displayMatrix.reset();
        }

        int[] location = new int[2];
        texture.getLocationOnScreen(location);
        boolean textureFull = DisplayGeometry.isFullContainer(
                texture.getWidth(), texture.getHeight(), vw, vh);
        boolean imageFull = DisplayGeometry.isFullContainer(
                screen.getWidth(), screen.getHeight(), vw, vh);
        float[] mv = new float[9];
        displayMatrix.getValues(mv);
        String geometry = "root=" + vw + "x" + vh
                + " image=" + screen.getWidth() + "x" + screen.getHeight()
                + " texture=" + texture.getWidth() + "x" + texture.getHeight()
                + " textureScreen=" + location[0] + "," + location[1]
                + " remote=" + frameW + "x" + frameH
                + " encoded=" + encW + "x" + encH
                + " content=" + contentW + "x" + contentH
                + " rect=" + contentRect.left + "," + contentRect.top
                + "," + contentRect.right + "," + contentRect.bottom
                + " matrix=" + java.util.Arrays.toString(mv)
                + " fullContainer=" + textureFull + "/" + imageFull;
        if (!geometry.equals(lastGeometryLog)) {
            lastGeometryLog = geometry;
            Log.i("yuanxie", "displayGeometry " + geometry);
            if (!textureFull || !imageFull) {
                Log.w("yuanxie", "displayGeometry container mismatch; video views must remain MATCH_PARENT");
            }
        }
    }

    /** 请对方立刻补一个关键帧（丢帧或解码器重建后必须）。 */
    private void requestKeyframe() {
        try {
            if (signal != null) signal.sendTag("keyframe", new JSONObject());
        } catch (Throwable ignored) {}
    }

    /** 通知对方「我这边 H.264 解不了」，让它回退 JPEG。5 秒最多一次。 */
    private void notifyFallback() {
        long now = System.currentTimeMillis();
        if (now - fallbackSentAt < 5000) return;
        fallbackSentAt = now;
        try {
            if (signal != null) signal.sendTag("videoFallback", new JSONObject());
        } catch (Throwable ignored) {}
    }

    private byte[] pendingCsd;

    /** 释放解码器并回到 JPEG 显示（JPEG 帧来了也能自动切回来）。 */
    private void releaseDecoder() {
        VideoDecoder d = h264;
        h264 = null;
        decoderGeneration = -1;
        decoderEncW = 0;
        decoderEncH = 0;
        decoderCsd = null;
        if (d != null) {
            try { d.stop(); } catch (Throwable ignored) {}
        }
        if (usingH264) {
            usingH264 = false;
            runOnUiThread(() -> {
                if (texture != null) texture.setVisibility(android.view.View.GONE);
                if (screen != null) screen.setVisibility(android.view.View.VISIBLE);
            });
        }
    }

    private void releaseShowingBitmap() {
        Bitmap b = showing;
        showing = null;
        if (b != null && !b.isRecycled()) {
            try { b.recycle(); } catch (Throwable ignored) {}
        }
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
            // A3 基线：每个检查窗口（3 秒）采样一次显示帧率，logcat 里直接看到实际显示 FPS
            long now = System.currentTimeMillis();
            if (shownWindowStart == 0) shownWindowStart = now;
            long winMs = now - shownWindowStart;
            if (winMs >= 1000) {
                int fps = (int) Math.round(shownWindow * 1000.0 / winMs);
                if (usingH264) {
                    android.util.Log.i("yuanxie", "显示FPS=" + fps
                            + " encWxencH=" + encW + "x" + encH
                            + " frameWxframeH=" + frameW + "x" + frameH
                            + " ackSeq=" + lastAckSeq);
                } else if (lastFrameAt > 0) {
                    android.util.Log.i("yuanxie", "显示FPS(JPEG)=" + fps);
                }
                shownWindow = 0;
                shownWindowStart = now;
            }
            ui.postDelayed(this, 3000);
        }
    };

    private long created = 0;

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

    private void render(Bitmap bmp) {
        lastFrameAt = System.currentTimeMillis();   // 收到过画面才置位
        shownFrameCount.incrementAndGet();
        // JPEG 也回传累计接收量，让发送端在 JPEG 模式下同样有真实交付吞吐
        long now = System.currentTimeMillis();
        if (now - lastAckAt > 200 && signal != null) {
            lastAckAt = now;
            try {
                JSONObject o = new JSONObject();
                o.put("n", 0);
                o.put("rx", recvVideoBytes.get());
                o.put("shown", shownFrameCount.get());
                addTouchAckStats(o);
                signal.sendTag("vack", o);
            } catch (Throwable ignored) {}
        }
        if (usingH264 || h264 != null) releaseDecoder();
        runOnUiThread(() -> {
            if (screen == null || isFinishing() || isDestroyed()) {
                if (!bmp.isRecycled()) bmp.recycle();
                return;
            }
            Bitmap old = showing;
            showing = bmp;
            contentW = bmp.getWidth();
            contentH = bmp.getHeight();
            screen.setImageBitmap(bmp);
            requestGeometryUpdate();
            // 旧帧不再被显示，留着给解码线程当 inBitmap 复用，而不是直接回收
            if (old != null && old != bmp && !old.isRecycled()) {
                if (reusable == null) reusable = old;
                else old.recycle();
            }
            if (tip != null && tip.getText().length() > 0) setTip("");
        });
    }

    // ---------- 触摸 ----------

    private boolean onTouch(android.view.View v, MotionEvent e) {
        if (signal == null) return true;
        lastInputEventAtNs = System.nanoTime();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                // 黑色留边不属于远端屏幕，按下时直接拒绝，不能创建手势。
                if (norm(e.getX(), e.getY()) == null) return true;
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                downT = System.currentTimeMillis();
                dragging = false;
                beginGesture(e.getX(), e.getY());
                return true;

            case MotionEvent.ACTION_MOVE: {
                if (Math.hypot(e.getX() - downX, e.getY() - downY) > SWIPE_THRESHOLD) dragging = true;
                lastX = e.getX();
                lastY = e.getY();
                queueMove(e.getX(), e.getY());
                return true;
            }

            case MotionEvent.ACTION_UP:
                // 保证最后一个坐标先处理，再结束手势，不能只靠 ACTION_UP
                ui.removeCallbacks(moveFlush);
                pendingMove = false;
                sendTouch("touchUp", e.getX(), e.getY());
                activeGestureId = "";
                dragging = false;
                return true;

            case MotionEvent.ACTION_CANCEL:
                ui.removeCallbacks(moveFlush);
                pendingMove = false;
                sendTouch("touchCancel", lastX, lastY);
                activeGestureId = "";
                dragging = false;
                return true;
        }
        return false;
    }

    private void beginGesture(float x, float y) {
        ui.removeCallbacks(moveFlush);
        pendingMove = false;
        activeGestureId = "g" + Long.toHexString(System.nanoTime());
        gestureSeq = 0;
        lastMoveSentAt = 0;
        sendTouch("touchDown", x, y);
    }

    /** MOVE 只保留一个待发槽位，30Hz 节流；DOWN/UP/CANCEL 走独立路径不合并。 */
    private void queueMove(float x, float y) {
        if (activeGestureId.isEmpty()) return;
        pendingMoveX = x;
        pendingMoveY = y;
        pendingMove = true;
        long now = System.currentTimeMillis();
        long wait = lastMoveSentAt == 0 ? 0 : MOVE_INTERVAL_MS - (now - lastMoveSentAt);
        if (wait <= 0) {
            flushPendingMove();
        } else {
            ui.removeCallbacks(moveFlush);
            ui.postDelayed(moveFlush, wait);
        }
    }

    private void flushPendingMove() {
        if (!pendingMove || activeGestureId.isEmpty()) return;
        pendingMove = false;
        lastMoveSentAt = System.currentTimeMillis();
        sendTouch("touchMove", pendingMoveX, pendingMoveY);
    }

    private void sendTouch(String type, float x, float y) {
        try {
            // DOWN 必须落在内容区；已经成立的手势滑出黑边时钳制到边缘，保证 UP 能到达。
            float[] a = "touchDown".equals(type) ? norm(x, y) : normClamped(x, y);
            if (a == null) return;
            int seq = gestureSeq++;
            JSONObject o = new JSONObject();
            o.put("type", type);
            o.put("gestureId", activeGestureId);
            o.put("sequence", seq);
            o.put("x", a[0]);
            o.put("y", a[1]);
            o.put("coordinateSpace", lastIsAppFrame ? "app" : "screen");
            // v11 A3：只有事件确实成功进入发送队列，才登记待确认记录；
            // 发送失败必须立即计数，不能等一个永远不会到来的 TouchAck。
            if (!signal.sendTag(lastIsAppFrame ? "tapScreen" : "cmd", o)) {
                touchSendFailures.incrementAndGet();
                lastTouchSendFailureAtMs = System.currentTimeMillis();
                lastTouchSendFailureKind = signal.lastSendStatus();
                return;
            }
            // v9 F：记下本地发送时刻，收到 touchAck 后用自己时钟算往返耗时。
            touchAckTracker.noteSent(activeGestureId, seq);
            // v10 P0-2：手指事件 → 发送入队的耗时（MotionEvent 到进调度器）。
            if (lastInputEventAtNs > 0) {
                long ms = (System.nanoTime() - lastInputEventAtNs) / 1_000_000L;
                if (ms < 0) ms = 0;
                lastInputEnqueueMs = ms;
                if (ms > maxInputEnqueueMs) maxInputEnqueueMs = ms;
                synchronized (inputEnqueueSamples) {
                    inputEnqueueSamples.addLast(ms);
                    while (inputEnqueueSamples.size() > 100) inputEnqueueSamples.pollFirst();
                }
            }
        } catch (Exception ignored) {}
    }

    private static long percentileOf(java.util.ArrayDeque<Long> q, double p) {
        synchronized (q) {
            if (q.isEmpty()) return -1;
            java.util.ArrayList<Long> sorted = new java.util.ArrayList<>(q);
            java.util.Collections.sort(sorted);
            int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
            if (idx < 0) idx = 0;
            if (idx >= sorted.size()) idx = sorted.size() - 1;
            return sorted.get(idx);
        }
    }

    private long p50InputEnqueueMs() { return percentileOf(inputEnqueueSamples, 50); }
    private long p95InputEnqueueMs() { return percentileOf(inputEnqueueSamples, 95); }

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

    /** 视图坐标 → 画面内 0~1 比例；黑色留边返回 null。 */
    private float[] norm(float x, float y) {
        if (frameW <= 0 || frameH <= 0 || contentRect.isEmpty()) return null;
        DisplayGeometry.Rect r = new DisplayGeometry.Rect(
                contentRect.left, contentRect.top, contentRect.right, contentRect.bottom);
        return DisplayGeometry.normalize(x, y, r, false);
    }

    /** 已按下的手势允许钳制到内容边缘，避免滑出黑边后无法结束远端手势。 */
    private float[] normClamped(float x, float y) {
        if (frameW <= 0 || frameH <= 0 || contentRect.isEmpty()) return null;
        DisplayGeometry.Rect r = new DisplayGeometry.Rect(
                contentRect.left, contentRect.top, contentRect.right, contentRect.bottom);
        return DisplayGeometry.normalize(x, y, r, true);
    }

    // ---------- 生命周期 ----------

    @Override public void onBackPressed() {
        finish();
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        // 旋转时不重建界面，避免连接被断开；真实布局完成后由 layout listener 重算。
        root.requestLayout();
        requestGeometryUpdate();
    }

    @Override protected void onDestroy() {
        if (current == this) current = null;
        ui.removeCallbacksAndMessages(null);
        pendingMove = false;
        activeGestureId = "";
        if (signal != null) {
            try { signal.sendTag("bye", new JSONObject()); } catch (Throwable ignored) {}
            signal.stop();
        }
        releaseDecoder();
        releaseShowingBitmap();
        try { decoder.shutdownNow(); } catch (Throwable ignored) {}
        // 麦克风一定要停：否则退出后还在录，用户是完全不知道的
        micOn = false;
        try { if (mic != null) { mic.stop(); mic = null; } } catch (Throwable ignored) {}
        if (player != null) { player.stop(); player = null; }
        if (voiceIn != null) { voiceIn.stop(); voiceIn = null; }
        super.onDestroy();
    }
}
