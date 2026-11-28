package com.yuanxie;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 被帮助方：抓屏幕 → 缩到 540p → JPEG → 走中继传给协助者。
 *
 * 关键点：
 *  - 中继一次一帧，不做小块拼接，延迟低
 *  - 画面没变化就不发，省流量和电量
 *  - 每次只在上一帧发完后再抓下一帧，避免堆积
 */
public class ShareService extends Service {

    public static final String ACTION_START = "com.yuanxie.START";
    public static final String EXTRA_RESULT_CODE = "rc";
    public static final String EXTRA_RESULT_DATA = "rd";
    public static final String EXTRA_ROOM = "room";
    /** 直连监听端口（>0 表示同时开一条点对点通道，对方可以不走中继直接连进来） */
    public static final String EXTRA_DIRECT_PORT = "dport";
    /** 直连配对码，防止同一网络里的陌生人连进来 */
    public static final String EXTRA_DIRECT_CODE = "dcode";
    public static final String ACTION_PEER = "com.yuanxie.PEER";
    public static final String EXTRA_AUDIO = "audio";
    public static final String EXTRA_MIC = "mic";
    public static final String ACTION_MIC = "com.yuanxie.MIC";
    public static final String ACTION_VOICE = "com.yuanxie.VOICE";

    private MediaProjection projection;
    private VirtualDisplay vd;
    private ImageReader reader;
    private ExecutorService worker;
    private Signal out;
    private String room;
    private int directPort;
    private String directCode = "";
    private int w, h, dpi;
    private int realW, realH;
    private android.hardware.display.DisplayManager displayMgr;
    private MediaProjection.Callback projectionCallback;
    private volatile long lastRebuildAt = 0;
    private volatile int failCount = 0;
    private android.hardware.display.DisplayManager.DisplayListener displayListener;
    private final AtomicBoolean alive = new AtomicBoolean(false);
    /** 锁屏/熄屏后保持 CPU 运行，防止 Doze 掐断抓帧和网络导致「分享自己断开」 */
    private PowerManager.WakeLock wakeLock;
    /** 防止屏幕自动熄屏：Android 14 熄屏会强制停止 MediaProjection */
    private PowerManager.WakeLock screenLock;
    private long lastSentAt;
    /** 上一帧的画面指纹，用来判断有没有变化 */
    private long lastPrint = 0;
    /** 强制补帧间隔：就算画面看着没变，也定期补一帧，避免对方永久停在旧画面 */
    /**
     * 强制补帧间隔 —— 也就是「画面静止时，最多隔多久一定刷新一次」。
     *
     * 原来是 700ms，实测下来协助方看到的就是一秒多才动一下，手感非常卡。
     * 而且真正的问题在于：屏幕上有小改动时，下面的变化检测很可能放行不了，
     * 只能等这个定时器兜底，于是每一处小改动都要等最多 700ms。
     * 收到 250ms（最差 4 帧/秒），响应立刻跟手很多；
     * 静止画面像素完全不变，不会因为缩短它而多花流量。
     */
    // A4：静止画面低频兜底刷新（2.5 秒一次），不再每 250ms 重复发相同 JPEG。
    // 真正的内容变化由 print() 指纹立即触发；重连/同步由外部请求立即补帧。
    private static final long FORCE_FRAME_MS = 2500;

    /**
     * 画质分档：从清楚到省流量。
     * 网络好的时候用高清，卡了就自动往下退，不用手动调。
     */
    // A1：四档画质（长边, JPEG 质量, 目标帧率上限 fps）
    //   0 清晰 1920/q82/8-10   1 均衡 1600/q78/10-12
    //   2 流畅 1280/q74/12-15  3 省流  960/q70/10-12
    // 默认「均衡」：文字清晰度优先，不再从 720 起步。
    private static final int[] QUALITY_LONG   = { 1920, 1600, 1280, 960 };
    private static final int[] QUALITY_JPEG   = {   82,   78,   74,  70 };
    private static final int[] TIER_FPS_MAX   = {   10,   12,   15,  12 };
    private static final int[] TIER_FPS_MIN   = {    8,   10,   12,  10 };

    /** 自适应帧率区间：网络好时快，差了自动降。 */
    private static final long MIN_INTERVAL_MS = 100;    // C2：最快约 10 帧/秒（上限，不是固定值）
    /**
     * 最慢帧间隔。
     *
     * 原来这里是 1000ms（1 秒 1 帧）—— 这是个灾难性的下限：
     * 一旦因为网络抖动涨上去，画面就变成幻灯片，而且恢复极慢。
     * 150ms（约 7 帧/秒）是人还能接受的底线，再卡也不该比这更慢；
     * 真扛不住应该去降画质，而不是把画面冻住。
     */
    private static final long MAX_INTERVAL_MS = 125;    // C2：拥塞时最低约 8 帧/秒

    // A3：不再用固定 128KB「画质陷阱」。
    // Cloudflare WebSocket 的实际单消息上限远大于 128KB，128KB 只是本项目自己设的。
    // 可接受帧大小按「最近真实发送速度 × 目标传输时长(约300ms)」动态计算，
    // 另设绝对安全上限防止异常大图占用过多内存。
    private static final int ABS_MAX_FRAME_BYTES = 900 * 1024;   // 绝对安全上限
    private static final long TARGET_TRANSFER_MS = 300;          // 单帧目标传输时长
    private volatile int statMaxFrameBytes = 220 * 1024;         // 当前动态上限（诊断）

    // ============ C 阶段：唯一的 JPEG 发送控制器 ============
    // 删掉了原来相互矛盾的 bytesPerSecond / MAX_BYTES_PER_SECOND /
    // MIN_BYTES_PER_SECOND / budgetMiss / speedUp 那套「本地接受就提速」的伪预算。
    // 现在只信一个真实信号：底层待发队列 + 估算排队时间。

    /** 队列字节硬上限：超过就不再塞新的旧帧（约 2 帧） */
    private static final long QUEUE_CONGESTED_BYTES = 160 * 1024;
    /** 排队时间阈值（C3）：预计等待超过 250ms 就停止发新帧 */
    private static final long QUEUE_DELAY_MS = 250;
    // ============ E：帧显示确认 + 独立 Ping RTT ============
    /** 递增帧序号（FrameId） */
    private final java.util.concurrent.atomic.AtomicInteger frameSeq =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** FrameId -> 发出时刻（只留最近少量） */
    private final java.util.LinkedHashMap<Integer, Long> sentAt = new java.util.LinkedHashMap<Integer, Long>() {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<Integer, Long> e) {
            return size() > 200;
        }
    };
    /** 最近一次「发出→显示确认」RTT，-1=未知 */
    public volatile long statAckRttMs = -1;
    public volatile long statAckCount = 0;
    public volatile int statLastAckSeq = 0;
    /** 独立 Ping RTT（中继层 PONG），-1=未知 */
    public volatile long statPingRttMs = -1;

    /** 估算网络速度用的采样窗口 */
    private long speedAt = 0;
    private long speedBytes = 0;
    private volatile long estBps = -1;   // -1 = 未知，不允许当作 0 或正常
    private volatile long statQueueDelayMs = -1;
    private volatile boolean linkHealthy = false;  // 连续稳定才置真

    /**
     * JPEG 质量微调偏置（0 ~ -20）。
     * 这是调节画质/带宽最便宜的旋钮：只影响压缩质量，不用重建 VirtualDisplay，
     * 也不会像改分辨率那样让画面闪一下。拥塞时优先动它。
     */
    private volatile int jpegBias = 0;

    /** 声音开关与参数 */
    private static final int AUDIO_RATE = AudioShare.RATE;
    private static final int AUDIO_CHANNELS = AudioShare.CHANNELS;
    private boolean audioOn = true;
    private AudioShare audio;

    /** 麦克风：让对方听到我说话（语音通话的一半） */
    private MicCapture mic;
    /** 麦克风开关，默认关，要用户按一下才开 */
    private volatile boolean micOn = false;
    /** 播对方说话的声音（协助方的麦克风） */
    private AudioPlay voiceIn;

    // ---- 运行时统计：直接显示在界面上，方便定位卡在哪一环 ----
    public volatile long statCapOk = 0;      // 成功抓到图
    public volatile long statCapNull = 0;    // 队列里没有新图
    public volatile long statCapFail = 0;    // 抓图抛异常
    public volatile long statRebuild = 0;    // 重建虚拟屏次数
    public volatile long statCostMs = 0;     // 上一帧总耗时
    public volatile long statQueuedKb = 0;   // 待发队列
    public volatile long statDrop = 0;       // 因超单帧上限/拥塞被丢弃
    public volatile long statSkip = 0;       // 画面没变化被跳过
    public volatile long statJpegFrames = 0; // JPEG 编码帧数
    public volatile long statJpegBytes = 0;  // JPEG 字节累计
    public volatile long statJpegCost = 0;   // JPEG 编码耗时累计

    /** E 阶段：多行可读的运行状态，直接画在界面上。测不到的指标标「?」不冒充 0。 */
    public String statLine() {
        String path = "?";
        Signal l = active();
        if (l != null) path = l.isDirect() ? "直连" : "中继";
        long qb = l == null ? -1 : l.queuedBytes();
        return "采集 " + statCapOk + "帧 跳" + statSkip
                + " · JPEG 均" + (statJpegFrames > 0 ? statJpegBytes / statJpegFrames / 1024 : "?") + "KB"
                + " 编码" + (statJpegFrames > 0 ? statJpegCost / statJpegFrames : "?") + "ms"
                + "\n队列 " + (qb < 0 ? "?" : qb / 1024 + "KB")
                + " 等待" + (statQueueDelayMs < 0 ? "?" : statQueueDelayMs + "ms")
                + " · 网速" + (estBps < 0 ? "?" : estBps * 8 / 1000 + "kbps")
                + " · 发送接受" + framesSent
                + " · 路径" + path
                + "\nPingRTT" + (statPingRttMs < 0 ? "?" : statPingRttMs + "ms")
                + " 显示确认RTT" + (statAckRttMs < 0 ? "?" : statAckRttMs + "ms")
                + " 已确认帧" + statLastAckSeq
                + "\n画质 " + QUALITY_LONG[Math.min(qualityLevel, QUALITY_LONG.length - 1)]
                + "/q" + qualityJpeg() + " · 间隔" + currentInterval + "ms"
                + " · 丢弃" + statDrop + " · 重建" + statRebuild
                + " · 链接" + (linkHealthy ? "稳" : "保守");
    }

    /** 诊断：每 2 秒往 logcat 打一行真实运行数据，卡顿时凭这个定位 */
    private long diagAt = 0;
    private long diagFrames = 0;
    private long diagBytes = 0;
    private long diagCostSum = 0;
    private long diagCostMax = 0;

    /** 前台服务这次没起来时的原因，用来给用户一个明确提示而不是闪退 */
    private String foregroundError = null;

    /** 累计发出去的画面帧数，用来判断画面到底有没有在传 */
    private volatile long framesSent = 0;
    /**
     * 起步画质档位。0 最清楚（1080p）。
     *
     * 为什么默认从 2（720p）起步：大陆手机上行 + 跨境中继链路带宽有限，
     * 一上来就 1080p/质量70，单帧动辄 150~200KB，头几帧就把发送队列堵死，
     * 用户看到的就是「刚连上时狂卡、要等好一会才顺」。从 720p 起步，
     * 单帧小得多、传得快，观感立刻跟手；链路好时 upgrade() 会再慢慢升回 1080p。
     */
    private static final int START_QUALITY_LEVEL = 1;   // A1/G：默认「均衡」1600/q78
    private volatile int qualityLevel = START_QUALITY_LEVEL;
    /** 需要按新画质重建虚拟屏幕（由抓帧循环执行，避免并发抢资源） */
    private volatile boolean needRebuild = false;

    /** 复用的位图，避免每帧都分配/回收 8MB 的内存（这是卡顿的主因） */
    private Bitmap reuseRaw;
    private ByteArrayOutputStream reuseBos;
    /** 最近一帧的位图（复用块，不再每帧新建） */
    private Bitmap lastCropped;
    private int reuseRawW = 0;
    /** 行填充时复用的裁剪目标位图 + 像素数组（B2：消除每帧 createBitmap） */
    private Bitmap reuseCropped;
    private int[] capturePixels;
    /** 实际 ImageReader 的行跨度诊断（B2） */
    private volatile int statRowStride = 0, statPixelStride = 0, statRowPadding = 0;

    private volatile long currentInterval = 90;    // A1/G：均衡档约 11 FPS 起步
    private long windowStart = 0;
    private int windowBytes = 0;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            // 被系统回收后重启：MediaProjection 的授权已经失效，无法静默恢复
            stopSelf();
            return START_NOT_STICKY;
        }

        // 只切麦克风的轻量指令：不重建录屏，处理完直接返回。
        // 这条分支必须在 startForegroundSelf 之前判断以外的位置——它也要保证前台，
        // 所以仍然先走前台，再从 intent 里取动作。
        if (ACTION_MIC.equals(intent.getAction())) {
            startForegroundSelf();
            if (alive.get()) {
                if (intent.getBooleanExtra(EXTRA_MIC, false)) startMic(); else stopMic();
            }
            return START_STICKY;
        }

        boolean fgOk = startForegroundSelf();

        if (alive.get()) return START_STICKY;

        // 前台服务没起来就必须停在这里。再往下走 getMediaProjection() 一定会抛
        // SecurityException 把应用直接搞崩（就是那个「一授权就闪退」）。
        // 主动停下并说清原因，比闪退强得多。
        if (!fgOk) {
            reportProblem("系统不允许启动屏幕分享服务，分享没有开始，请重试"
                    + (foregroundError == null ? "" : "（" + foregroundError + "）"));
            stopSelf();
            return START_NOT_STICKY;
        }

        // 让界面能直接拿到这个服务实例，用来开/关麦克风
        MainActivity.liveService = this;

        int rc = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent rd = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        room = intent.getStringExtra(EXTRA_ROOM);
        directPort = intent.getIntExtra(EXTRA_DIRECT_PORT, 0);
        directCode = intent.getStringExtra(EXTRA_DIRECT_CODE);
        if (directCode == null) directCode = "";
        if (rd == null || room == null) { stopSelf(); return START_NOT_STICKY; }

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        try {
            projection = mpm.getMediaProjection(rc, rd);
        } catch (Throwable t) {
            reportProblem("系统拒绝了屏幕分享授权，请重新点一次「分享屏幕」"
                    + (t.getMessage() == null ? "" : "（" + t.getMessage() + "）"));
            stopSelf();
            return START_NOT_STICKY;
        }
        if (projection == null) {
            reportProblem("屏幕分享授权已失效，请重新点一次「分享屏幕」");
            stopSelf();
            return START_NOT_STICKY;
        }

        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);

        // B1：用统一尺寸计算方法，采集宽 16 对齐、高偶数，realW/realH 保留真实尺寸
        int[] cap = computeCaptureSize(qualityLong());
        w = cap[0]; h = cap[1]; dpi = cap[2];
        realW = cap[3]; realH = cap[4];

        projectionCallback = new MediaProjection.Callback() {
            @Override public void onStop() {
                // 系统收回录制授权（旋转、锁屏、用户点了停止、切换设备等）
                // 这里不能直接停服务，否则对方那边会永久没画面。
                onProjectionStopped();
            }
        };
        try {
            projection.registerCallback(projectionCallback, null);
        } catch (Throwable ignored) {
            // 注册失败只是收不到系统收回授权的回调，画面本身还能用
        }

        // B4：VirtualDisplay/ImageReader 的创建全部交给采集线程，串行处理
        displayReady = false;

        // 旋转/折叠屏变化时重建，否则抓帧会一直失败
        try {
            android.hardware.display.DisplayManager dmg =
                    (android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE);
            if (dmg != null) {
                displayListener = new android.hardware.display.DisplayManager.DisplayListener() {
                    @Override public void onDisplayAdded(int id) {}
                    @Override public void onDisplayRemoved(int id) {}
                    @Override public void onDisplayChanged(int id) {
                        if (id == android.view.Display.DEFAULT_DISPLAY) {
                            // B4：只通知采集线程，绝不在显示回调线程里重建采集资源
                            needRebuild = true;
                        }
                    }
                };
                dmg.registerDisplayListener(displayListener, null);
                displayMgr = dmg;
            }
        } catch (Throwable ignored) {}

        // 两条通道同时开着：
        //   out = 中继（协助方输房间号进来，跨境延迟高但哪里都能连）
        //   alt = 直连（协助方输地址 + 配对码，延迟只剩运营商那一段）
        // 谁先连上用谁，都连上时优先直连。
        out = new Signal(this, room, "host", RelayConfig.base(this), hostListener(false));
        out.setSink(hostSink());
        out.setPingListener(rtt -> statPingRttMs = rtt);
        out.start();

        if (directPort > 0) {
            // relayBase 传空：Signal 走直连时根本不看它
            alt = new Signal(this, room, "host", "", hostListener(true));
            alt.setSink(hostSink());
            alt.setPingListener(rtt -> statPingRttMs = rtt);
            alt.useDirectListen(directPort, directCode);
            alt.start();
        }

        alive.set(true);
        RUNNING = true;
        acquireWakeLock();
        // 抓帧+压缩是持续的重活，用带优先级的单独线程，
        // 避免系统把它当普通后台线程降频，导致画面忽快忽慢。
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "yuanxie-capture");
            t.setPriority(Thread.NORM_PRIORITY + 2);
            return t;
        });
        worker.execute(this::loop);

        // 抓取系统正在播放的声音，交给对方听。
        // 不支持或失败都只是没声音，绝不影响画面。
        audioOn = intent.getBooleanExtra(EXTRA_AUDIO, true);
        if (audioOn && AudioShare.supported()) {
            audio = new AudioShare(this, projection, this::sendAudio);
            audio.start();
        }

        // 对方说话的声音：默认就准备着，对方一开麦这边就能听到。
        // 播放器本身不采集任何东西，开着也不涉及隐私。
        voiceIn = new AudioPlay(MicCapture.RATE, MicCapture.CHANNELS);
        voiceIn.start();

        // 麦克风默认关。只有用户自己按了「说话：开」才会真的开始采集。
        if (intent.getBooleanExtra(EXTRA_MIC, false)) startMic();

        return START_STICKY;
    }

    /** 打开麦克风，把这里的声音传给对方。 */
    public void startMic() {
        try {
            if (mic != null) mic.stop();
            // 录音权限这会儿应该已经到手了，把前台服务的麦克风类型补上，
            // 否则系统会在后台把麦克风静默掐断（听起来就是「对方听不到」）。
            if (hasMic()) startForegroundSelf();
            // 先置真再启动：采集线程一开跑就回调，顺序反了头几包会被丢掉
            micOn = true;
            mic = new MicCapture(this, pcm -> {
                try {
                    Signal link = active();
                    if (alive.get() && micOn && link != null) {
                        link.sendBytes(Frames.audio(Frames.KIND_HOST_MIC,
                                MicCapture.RATE, MicCapture.CHANNELS, pcm));
                    }
                } catch (Throwable ignored) {}
            });
            mic.start();
            notifyMicState();
        } catch (Throwable t) {
            micOn = false;
            notifyMicState();
        }
    }

    /** 关掉麦克风。 */
    public void stopMic() {
        micOn = false;
        MicCapture m = mic;
        mic = null;
        if (m != null) {
            try { m.stop(); } catch (Throwable ignored) {}
        }
        notifyMicState();
    }

    public boolean isMicActive() { return micOn; }

    /** 把开麦/关麦状态告诉界面，让用户随时知道自己在不在被听见。 */
    private void notifyMicState() {
        MIC_ON = micOn;
        try {
            sendBroadcast(new Intent(ACTION_MIC).putExtra("mic", micOn));
        } catch (Throwable ignored) {}
        MainActivity ui = MainActivity.current;
        if (ui != null) ui.onMicChanged(micOn);
        updateNotification();
    }

    private boolean isAlive() { return alive.get(); }

    /**
     * 录制授权被系统收回时的处理：
     * 1. 先通知对方「暂停了」，让对方界面显示提示而不是干等
     * 2. 尝试重新申请授权（需要用户点一下允许）
     * 3. 如果恢复不了，才真正停止
     */
    private void onProjectionStopped() {
        alive.set(false);
        RUNNING = false;
        ControlService.releaseGesture();
        releaseWakeLock();
        if (audio != null) { audio.stop(); audio = null; }
        stopMic();
        if (voiceIn != null) { voiceIn.stop(); voiceIn = null; }
        // 两条通道都通知一声，避免对方停在旧画面上等
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("reason", "projection_stopped");
            Signal a = out;
            Signal b = alt;
            if (a != null) a.sendTag("shareStop", o);
            if (b != null) b.sendTag("shareStop", o);
        } catch (Throwable ignored) {}
        // 把界面叫到前台，让用户重新点一次「开始分享」
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            i.putExtra(MainActivity.EXTRA_RESUME_SHARE, true);
            i.putExtra(MainActivity.EXTRA_ROOM, room);
            startActivity(i);
        } catch (Throwable ignored) {}
        stopSelf();
    }

    /** B4：采集资源是否已初始化（只由采集线程读写） */
    private volatile boolean displayReady = false;

    /**
     * B1：统一采集尺寸计算。
     * 采集宽度向下对齐 16（消除行填充），高度保持偶数，
     * realW/realH 始终保存真实屏幕尺寸，绝不覆盖成缩放尺寸。
     * 返回 {w, h, dpi, realW, realH}。
     */
    private int[] computeCaptureSize(int targetLong) {
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        int rw = dm.widthPixels, rh = dm.heightPixels;
        int longSide = Math.max(1, Math.max(rw, rh));
        double scale = (double) targetLong / longSide;
        int nw = Math.max(16, (int) (rw * scale) & ~15);   // 宽 16 对齐
        int nh = Math.max(2, (int) (rh * scale) & ~1);      // 高偶数
        int ndpi = Math.max(1, (int) (dm.densityDpi * scale));
        return new int[]{nw, nh, ndpi, rw, rh};
    }

    private void createDisplay() {
        try {
            // maxImages 用 2 而不是 3：
            // 缓冲越多，acquireLatestImage 越容易拿到积压的旧帧，画面就会滞后。
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            vd = projection.createVirtualDisplay("yuanxie", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);
            if (vd == null) {
                // 建不出来先记一次失败，让抓帧循环继续重试；真的没救了会由投影回调处理
                failCount++;
            }
        } catch (Throwable t) {
            failCount++;
        }
    }

    /** 屏幕尺寸变了（横竖屏切换、分屏），按当前真实尺寸调整虚拟屏幕。
     *
     * 绝不能像旧版那样「release 旧的再 createVirtualDisplay」——
     * Android 14 起，一次用户授权只允许调用一次 createVirtualDisplay，
     * 第二次调用直接抛 IllegalStateException；而且旧 VirtualDisplay 一旦 release，
     * 这个 MediaProjection 会话就被系统判死，随后触发 onStop → onProjectionStopped
     * → stopSelf，表现正是「分享着分享着自己就断了」。
     *
     * 正确做法：VirtualDisplay 从头到尾不释放、不再创建，尺寸用 resize() 改，
     * 采集面用 setSurface() 换。整个过程投影会话一直有效。 */
    private synchronized void rebuildDisplay() {
        if (!alive.get()) return;
        try {
            int[] cap = computeCaptureSize(qualityLong());
            int nw = cap[0], nh = cap[1], ndpi = cap[2];

            long now = System.currentTimeMillis();
            if (now - lastRebuildAt < 400) return;
            lastRebuildAt = now;

            // onDisplayChanged 会被刷新率切换、亮度变化、进出省电等无关事件触发，
            // 尺寸没变就一律跳过，绝不能因此去动虚拟屏。
            if (vd != null && nw == w && nh == h && ndpi == dpi) return;

            VirtualDisplay v = vd;
            if (v == null) return;   // 初始虚拟屏还没建好，等 createDisplay 那次

            statRebuild++;

            // 顺序很重要：先 resize 尺寸，成功后再换采集面。
            // 任一步失败就整体放弃、保持现状，绝不 release、绝不二次 createVirtualDisplay。
            v.resize(nw, nh, ndpi);
            ImageReader nr = ImageReader.newInstance(nw, nh, PixelFormat.RGBA_8888, 2);
            v.setSurface(nr.getSurface());
            ImageReader old = reader;
            reader = nr;
            w = nw; h = nh; dpi = ndpi;
            realW = cap[3]; realH = cap[4];

            if (old != null) { try { old.close(); } catch (Throwable ignored) {} }
        } catch (Throwable t) {
            // resize/setSurface 在个别 ROM 上可能不支持；失败就保持现状继续用，
            // 绝不能 release vd 或再次 createVirtualDisplay（那会把投影会话搞死）。
        }
    }

    /**
     * 起前台服务。返回是否成功 —— 这个返回值很关键：
     * 前台服务没起来时如果还往下走，getMediaProjection() 会抛 SecurityException，
     * 用户看到的就是「一授权就闪退」。
     */
    private boolean startForegroundSelf() {
        try {
            startForegroundSelfInner();
            foregroundError = null;
            return true;
        } catch (Throwable t) {
            foregroundError = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : "：" + t.getMessage());
            return false;
        }
    }

    /** 录音权限是否已经授予 */
    private boolean hasMic() {
        try {
            return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 分享出问题时同时通知界面和广播，两种路都试一遍 */
    private void reportProblem(String why) {
        MainActivity ui = MainActivity.current;
        if (ui != null) ui.onRelayProblem(why);
        try {
            sendBroadcast(new Intent(ACTION_PEER).putExtra("relayProblem", why));
        } catch (Throwable ignored) {}
    }

    private void startForegroundSelfInner() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel ch = new NotificationChannel(
                "yuanxie", "远协屏幕分享", NotificationManager.IMPORTANCE_LOW);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(ch);
        Notification n = new Notification.Builder(this, "yuanxie")
                .setContentTitle(micOn ? "远协正在分享屏幕（麦克风开）" : "远协正在分享屏幕")
                .setContentText(micOn
                        ? "对方能看见屏幕，并且能听见你说话"
                        : "对方可以看见并操作你的屏幕")
                .setSmallIcon(R.drawable.ic_notify)
                .setOngoing(true)
                .build();
        // 带上类型再 startForeground：安卓 14+ 必须显式声明这次用到哪些前台类型。
        //
        // 这里的坑（就是「一授权就闪退」的原因）：
        // 麦克风这个前台类型要求「录音权限已经授予」，而录音权限是运行时权限，
        // 用户没给过。没给还带上麦克风类型，startForeground 必定抛 SecurityException；
        // 兜底那次如果仍然按清单声明（清单里同时写了 mediaProjection|microphone）
        // 也一样会失败，于是前台服务根本没起来，紧接着的 getMediaProjection()
        // 又抛 SecurityException —— 表现就是一点分享屏幕就闪退。
        // 所以：类型要按「实际拿到的权限」来给，缺哪个就不带哪个。
        int types = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        if (hasMic()) {
            types |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(9, n, types);
            } else {
                startForeground(9, n);
            }
        } catch (Throwable t) {
            // 组合类型不被系统接受就退回「只声明录屏」：能分享画面是第一位的
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(9, n,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                throw t;
            }
        }
    }

    /**
     * 开麦/关麦之后刷新通知。
     * 为什么必须刷新：安卓要求「正在采集麦克风」必须在前台通知里看得见，
     * 用户划下通知栏就能确认自己在不在被听见，这是隐私底线。
     */
    private void updateNotification() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 26) return;
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification n = new Notification.Builder(this, "yuanxie")
                    .setContentTitle(micOn ? "远协正在分享屏幕（麦克风开）" : "远协正在分享屏幕")
                    .setContentText(micOn
                            ? "对方能看见屏幕，并且能听见你说话"
                            : (framesSent > 0
                                    ? "对方可以看见并操作你的屏幕 · 已发送 " + framesSent + " 帧"
                                    : "正在准备画面…（还没发出任何画面）"))
                    .setSmallIcon(R.drawable.ic_notify)
                    .setOngoing(true)
                    .build();
            nm.notify(9, n);
        } catch (Throwable ignored) {}
    }

    /** 声音包比画面小得多，优先发，避免被画面大包堵住导致声音断续。 */
    private void sendAudio(byte[] pcm) {
        try {
            Signal link = active();
            if (!alive.get() || link == null) return;
            link.sendBytes(withAudio(pcm));
        } catch (Throwable ignored) {}
    }

    /** 直连通道（协助方直接连进来时用）；没开直连时为 null */
    private volatile Signal alt;

    /** 当前真正可用的通道：优先直连（延迟只剩运营商那一段），其次中继。 */
    private Signal active() {
        Signal b = alt;
        if (b != null && b.connected()) return b;
        Signal a = out;
        if (a != null && a.connected()) return a;
        return null;
    }

    /**
     * 被帮助方的消息处理。中继和直连共用同一套逻辑 ——
     * 对方点一下、按返回键、说话，走哪条路进来的都该长一样。
     */
    private Signal.Listener hostListener(final boolean directSide) {
        return new Signal.Listener() {
            @Override public void onOpen() {
                // 中继一连上只是「连到了中转站」，不代表对方在线；
                // 直连连上就是对方真的连过来了，这时候得告诉界面。
                if (directSide) {
                    MainActivity ui = MainActivity.current;
                    if (ui != null) ui.onPeerChanged(true);
                    try {
                        sendBroadcast(new Intent(ACTION_PEER).putExtra("online", true));
                    } catch (Throwable ignored) {}
                    // 直连没有中继替我们广播「我在线」，自己发一条，
                    // 否则对方界面会一直停在「等待对方开始分享」
                    try {
                        org.json.JSONObject o = new org.json.JSONObject();
                        o.put("online", true);
                        Signal b = alt;
                        if (b != null) b.sendTag("peer", o);
                    } catch (Throwable ignored) {}
                }
            }

            @Override public void onMessage(JSONObject obj) { hostMessage(obj); }

            @Override public void onClosed(String why) {
                // 连接断开：释放远端可能还按着的手指，避免卡住
                ControlService.releaseGesture();
                // 一条断了但另一条还活着，就别报错打扰用户
                if (active() != null) return;
                MainActivity ui = MainActivity.current;
                if (ui != null) ui.onRelayProblem(why);
                try {
                    sendBroadcast(new Intent(ACTION_PEER).putExtra("relayProblem", why));
                } catch (Throwable ignored) {}
            }
        };
    }

    private void hostMessage(JSONObject obj) {
        String tag = obj.optString("tag", obj.optString("t"));
        if ("peer".equals(tag)) {
            // 协助方上下线。品牌机可能限制后台广播，所以直接回调界面，
            // 广播只作为兜底（界面不在前台时靠它）。
            boolean online = obj.optBoolean("online", false);
            MainActivity ui = MainActivity.current;
            if (ui != null) ui.onPeerChanged(online);
            try {
                sendBroadcast(new Intent(ACTION_PEER).putExtra("online", online));
            } catch (Throwable ignored) {}
        } else if ("touch".equals(tag)) {
            // P0-1：实时连续触控，优先处理（控制消息最高优先级）
            String phase = obj.optString("phase", "");
            int seq = obj.optInt("sequence", 0);
            String gid = obj.optString("gestureId", "");
            float x = (float) obj.optDouble("x", 0);
            float y = (float) obj.optDouble("y", 0);
            boolean appSpace = "app".equals(obj.optString("space", ""));
            ControlService.onTouchEvent(phase, seq, gid, x, y, appSpace);
            // 指示器只在 down/move 闪一下，up/cancel 不闪
            if ("down".equals(phase) || "move".equals(phase)) {
                TouchOverlay.dot(ShareService.this, x, y);
            }
        } else if ("cmd".equals(tag)) {
            ControlService.run(ShareService.this, obj);
            TouchOverlay.dot(ShareService.this, obj.optDouble("x", 0), obj.optDouble("y", 0));
        } else if ("tapScreen".equals(tag) || "swipeScreen".equals(tag)) {
            ControlService.runScreenSpace(ShareService.this, obj, tag.startsWith("swipe"));
            TouchOverlay.dot(ShareService.this, obj.optDouble("x", 0), obj.optDouble("y", 0));
        } else if ("back".equals(tag)) {
            ControlService.pressBack();
        } else if ("home".equals(tag)) {
            Intent h = new Intent(Intent.ACTION_MAIN);
            h.addCategory(Intent.CATEGORY_HOME);
            h.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(h);
        } else if ("resync".equals(tag)) {
            // A4：接收端重连/同步请求，立即补发最新完整帧（跳过静止低频等待）
            lastSentAt = 0;
        } else if ("vack".equals(tag)) {
            // E：接收端真正 setImageBitmap 后回传的最新显示帧序号
            onFrameAck(obj.optInt("n", 0));
        } else if ("pingRtt".equals(tag)) {
            statPingRttMs = obj.optLong("rtt", -1);
        }
    }

    /**
     * 二进制包的接收方：被帮助方这边只关心「对方说话的声音」，
     * 自己发出去的系统声音和自己麦克风不需要回放（回放就是回声）。
     */
    private Signal.Sink hostSink() {
        return new Signal.Sink() {
            @Override public void onVideo(org.json.JSONObject meta, byte[] jpg) {
                // 被帮助方不接收画面
            }

            @Override public void onAudio(int kind, byte[] pcm, int rate, int channels) {
                if (kind != Frames.KIND_GUEST_MIC) return;
                AudioPlay p = voiceIn;
                if (p != null) p.feed(pcm);
            }
        };
    }

    /**
     * JPEG 采集发送主循环（C 阶段重写）。
     *
     * 核心原则：
     *  - sendBytes() 返回 true 只代表本地传输层接受，绝不当作「网络顺了」去提速
     *  - 队列字节 + 估算排队时间双控，超过 250ms 就停发旧帧
     *  - 队列状态未知（反射失败）时按保守策略，绝不自动提速
     *  - 静止界面不持续发重复帧；有变化时优先及时发新画面
     */
    private void loop() {
        while (alive.get()) {
            long t0 = System.currentTimeMillis();
            try {
                if (!displayReady) {
                    createDisplay();
                    displayReady = true;
                    needRebuild = false;
                }
                if (needRebuild) {
                    needRebuild = false;
                    rebuildDisplay();
                }

                Signal link = active();
                if (link == null) {
                    // 没连上不抓帧，省电，也不会误判拥塞
                    try { Thread.sleep(currentInterval); } catch (InterruptedException e) { return; }
                    continue;
                }

                // C3：队列字节 + 估算排队时间双控
                long qb = link.queuedBytes();
                boolean known = qb >= 0 && link.queueStateReliable();
                statQueuedKb = known ? qb / 1024 : -1;
                long delayMs = -1;
                if (known) {
                    if (estBps > 0) delayMs = qb * 1000L / estBps;
                    else delayMs = qb > 0 ? QUEUE_DELAY_MS + 1 : 0;  // 有队列但没速度估算=保守
                }
                statQueueDelayMs = delayMs;
                boolean congested = !known || qb > QUEUE_CONGESTED_BYTES || delayMs > QUEUE_DELAY_MS;

                if (congested) {
                    // 停止抓帧/发新帧，等队列排空。宁可少几帧，不要旧画面越堆越多。
                    onCongestion();
                    try { Thread.sleep(Math.min(40, currentInterval)); } catch (InterruptedException e) { return; }
                    continue;
                }

                Bitmap bmp = captureBitmap();
                boolean sendable = bmp != null && shouldSend(bmp);
                if (bmp != null && !sendable) statSkip++;
                if (sendable) {
                    int q = qualityJpeg();
                    // A2：动态画面只允许极小幅、缓慢调整，绝不从 78 掉到 42。
                    // 拥塞优先降帧率，质量细节交给 degradeOnce() 的小步调整。
                    int d = lastDiffBits;
                    if (d > 28) q = Math.max(68, q - 2);
                    long encAt = System.currentTimeMillis();
                    byte[] jpg = encode(bmp, q);
                    long encCost = System.currentTimeMillis() - encAt;
                    // A3：按动态上限重压，最多 2 次小步降质（不再压到 25）
                    int limit = dynamicMaxFrameBytes();
                    int guard = 0;
                    while (jpg != null && jpg.length > limit && q > 68 && guard++ < 2) {
                        q = Math.max(68, q - 5);
                        jpg = encode(bmp, q);
                    }
                    if (jpg != null && jpg.length > ABS_MAX_FRAME_BYTES) {
                        // 只有超过绝对安全上限才丢弃，并交给自适应控制器降档
                        statDrop++;
                        degradeOnce();
                    } else if (jpg != null) {
                        int seq = frameSeq.incrementAndGet();
                        long sentMs = System.currentTimeMillis();
                        byte[] framed = Frames.video(realW, realH, seq, sentMs, jpg);
                        synchronized (sentAt) { sentAt.put(seq, sentMs); }
                        // C4：视频走 sendVideoBytes（直连为最新帧优先）
                        boolean accepted = link.sendVideoBytes(framed);
                        if (accepted) {
                            noteSent(framed.length, encCost);
                            framesSent++;
                            lastSentAt = System.currentTimeMillis();
                            if (framesSent % 30 == 0) updateNotification();
                            recoverIfStable();   // C1：只有连续稳定才恢复，且恢复很慢
                        } else {
                            // 本地接受失败 = 拥塞信号，降档
                            onCongestion();
                        }
                    }
                }
            } catch (Throwable ignored) {}
            long cost = System.currentTimeMillis() - t0;
            statCostMs = cost;
            long sleep = Math.max(0, currentInterval - cost);
            if (sleep > 0) {
                try { Thread.sleep(sleep); } catch (InterruptedException e) { return; }
            }
        }
    }

    /** E：处理显示确认，计算「发出→显示」RTT（含网络+解码+显示，不等于纯网络 RTT）。 */
    private void onFrameAck(int seq) {
        if (seq <= 0) return;
        statAckCount++;
        statLastAckSeq = seq;
        Long t0;
        synchronized (sentAt) { t0 = sentAt.get(seq); }
        if (t0 == null) return;
        long rtt = System.currentTimeMillis() - t0;
        if (rtt < 0 || rtt > 30000) return;
        statAckRttMs = statAckRttMs < 0 ? rtt : (statAckRttMs * 3 + rtt) / 4;
    }

    /** A3：按真实发送速度动态计算可接受帧大小（目标传输时长 300ms）。 */
    private int dynamicMaxFrameBytes() {
        int cap = 220 * 1024;                 // 未知网速时的保守起点
        if (estBps > 0) {
            long v = estBps * TARGET_TRANSFER_MS / 1000L;
            if (v < 60 * 1024) v = 60 * 1024;
            if (v > ABS_MAX_FRAME_BYTES) v = ABS_MAX_FRAME_BYTES;
            cap = (int) v;
        }
        statMaxFrameBytes = cap;
        return cap;
    }

    /** 记一次成功发送：只更新吞吐估算和编码统计，绝不因单次成功就提速。 */
    private void noteSent(int bytes, long encCost) {
        statJpegFrames++;
        statJpegBytes += bytes;
        statJpegCost += encCost;
        long now = System.currentTimeMillis();
        if (speedAt == 0) { speedAt = now; speedBytes = 0; return; }
        speedBytes += bytes;
        long dt = now - speedAt;
        if (dt >= 1000) {
            estBps = speedBytes * 1000L / dt;
            speedAt = now;
            speedBytes = 0;
        }
        diag(bytes, encCost);
    }

    /** B2：所有裁剪块都已复用，不再每帧回收；这里只清引用。 */
    private void recycleTemp() {
        lastCropped = null;
    }

    /** 把当前帧压成 JPEG。 */
    private byte[] encode(Bitmap bmp, int quality) {
        if (bmp == null) return null;
        ByteArrayOutputStream b = bos();
        b.reset();
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, b);
        return b.toByteArray();
    }

    private ByteArrayOutputStream bos() {
        if (reuseBos == null) reuseBos = new ByteArrayOutputStream(256 * 1024);
        return reuseBos;
    }

    private int qualityLong() { return QUALITY_LONG[Math.min(qualityLevel, QUALITY_LONG.length - 1)]; }

    /** G：当前档位允许的最小/最大帧间隔（毫秒）。档位 0 清晰=8-10fps，1 均衡=10-12fps，2 流畅=12-15fps */
    private long tierMinInterval() { return 1000L / TIER_FPS_MAX[Math.min(qualityLevel, TIER_FPS_MAX.length - 1)]; }
    private long tierMaxInterval() { return 1000L / TIER_FPS_MIN[Math.min(qualityLevel, TIER_FPS_MIN.length - 1)]; }
    private int qualityJpeg() {
        int q = QUALITY_JPEG[Math.min(qualityLevel, QUALITY_JPEG.length - 1)] + jpegBias;
        return Math.max(28, Math.min(92, q));
    }

    /**
     * C5：唯一的降档入口。顺序 = 先降帧率(不必重建) → 再降 JPEG 质量 → 最后才降分辨率。
     *  caller 拥塞时调用，一次只动一个旋钮。
     */
    private void degradeOnce() {
        long maxItv = tierMaxInterval();
        // ① 拥塞先降到本档位允许的较低 FPS（帧率是可恢复的第一旋钮）
        if (currentInterval < maxItv) {
            currentInterval = Math.min(maxItv, currentInterval + 12);
            linkHealthy = false;
            return;
        }
        // ② 再小幅降质量（下限 -12，不再把文字压糊）
        if (jpegBias > -12) {
            jpegBias = Math.max(-12, jpegBias - 4);
            linkHealthy = false;
            return;
        }
        // ③ 长时间无法恢复才降档位（1920→1600→1280→960，最低 960 不是极低档）
        if (qualityLevel < QUALITY_LONG.length - 1) {
            qualityLevel++;
            currentInterval = tierMinInterval();
            needRebuild = true;
            linkHealthy = false;
        }
    }

    /** 持续拥塞时连续降档（队列一直高）。 */
    private void onCongestion() {
        goodStreak = 0;
        linkHealthy = false;
        degradeOnce();
    }

    /**
     * C1/C3：只有在连续多次成功发送、且排队时间低、队列状态可读时，
     * 才非常缓慢地恢复一档；绝不因为一次 sendBytes 返回 true 就提速。
     */
    private void recoverIfStable() {
        if (!linkHealthy) {
            // 先要求一段稳定期才进入可恢复状态
            if (++goodStreak >= 20) { goodStreak = 0; linkHealthy = true; }
            return;
        }
        if (++goodStreak < 40) return;   // 恢复比降级慢得多（迟滞）
        goodStreak = 0;
        // 恢复顺序与降级相反：先质量、再帧率、最后分辨率
        // 恢复顺序：先质量、再帧率、最后档位（G：先恢复清晰度）
        if (jpegBias < 0) { jpegBias = Math.min(0, jpegBias + 4); return; }
        if (currentInterval > tierMinInterval()) {
            currentInterval = Math.max(tierMinInterval(), currentInterval - 10);
            return;
        }
        if (qualityLevel > 0) { qualityLevel--; needRebuild = true; }
    }

    private int goodStreak = 0;
    /** 上一帧的抽样差异位数（0~64），越大说明画面动得越厉害 */
    private int lastDiffBits = 0;

    /** E：每 2 秒一行 logcat，测不到的标 ? */
    private void diag(long sentBytes, long encCost) {
        diagFrames++;
        diagBytes += sentBytes;
        diagCostSum += encCost;
        if (encCost > diagCostMax) diagCostMax = encCost;
        long now = System.currentTimeMillis();
        if (diagAt == 0) { diagAt = now; diagFrames = 0; diagBytes = 0; diagCostSum = 0; diagCostMax = 0; return; }
        if (now - diagAt < 2000) return;
        long dt = now - diagAt;
        Signal l = active();
        String path = l == null ? "?" : (l.isDirect() ? "直连" : "中继");
        long qb = l == null ? -1 : l.queuedBytes();
        android.util.Log.i("yuanxie", String.format(java.util.Locale.US,
                "采集=%d帧 编码=均%d/max%dms JPEG=均%dKB 队列=%s 等待=%sms 发送接受=%d帧 丢弃=%d 路径=%s 画质=%d/q%d 间隔=%dms",
                diagFrames,
                diagFrames > 0 ? diagCostSum / diagFrames : -1, diagCostMax,
                diagFrames > 0 ? diagBytes / diagFrames / 1024 : -1,
                qb < 0 ? "?" : (qb / 1024) + "KB",
                statQueueDelayMs < 0 ? "?" : String.valueOf(statQueueDelayMs),
                framesSent, statDrop, path,
                qualityLong(), qualityJpeg(), currentInterval));
        diagAt = now;
        diagFrames = 0; diagBytes = 0; diagCostSum = 0; diagCostMax = 0;
    }

    /**
     * 打包一帧画面。
     * 包结构：[0x00][4 字节 JSON 长度][JSON 头][JPEG]
     * JSON 头里 K=0 表示画面。
     */
    private byte[] withMeta(byte[] jpg) {
        return Frames.video(realW, realH, jpg);
    }

    /**
     * 打包一段系统声音。
     * K=1 表示系统声音，S=采样率，C=声道数。这部分是纯 PCM 数据。
     */
    private byte[] withAudio(byte[] pcm) {
        return Frames.audio(Frames.KIND_SYSTEM_AUDIO, AUDIO_RATE, AUDIO_CHANNELS, pcm);
    }

    private byte[] frame(String json, byte[] payload) {
        return Frames.frame(json, payload);
    }

    private Bitmap captureBitmap() {
        Image img = null;
        ImageReader r = reader;
        if (r == null) return null;
        try {
            // acquireLatestImage 本身就会丢弃队列里的旧帧、直接给最新的一帧。
            // 这里只是确保拿到的一定是最新的，拿不到就等下一轮。
            img = r.acquireLatestImage();
            if (img == null) { statCapNull++; return null; }

            Image.Plane plane = img.getPlanes()[0];
            java.nio.ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * w;
            statRowStride = rowStride; statPixelStride = pixelStride; statRowPadding = rowPadding;
            if (rowPadding < 0) { img.close(); img = null; return null; }
            // 抓到的图和当前设定的宽高对不上，说明屏幕尺寸变了，重建后再等下一帧
            if (rowStride < pixelStride * w) {
                // 屏幕尺寸变了，重建采集（帧已确认，先关掉再重建）
                img.close();
                img = null;
                rebuildDisplay();
                return null;
            }

            int rawW = (w + rowPadding / pixelStride) & ~1;
            if (rawW < w) rawW = w;

            // 复用位图：尺寸没变就一直用同一块，不再每帧分配回收
            Bitmap raw = reuseRaw;
            if (raw == null || raw.isRecycled() || reuseRawW != rawW || raw.getHeight() != h) {
                if (raw != null && !raw.isRecycled()) raw.recycle();
                raw = Bitmap.createBitmap(rawW, h, Bitmap.Config.ARGB_8888);
                reuseRaw = raw;
                reuseRawW = rawW;
            }

            buf.rewind();
            raw.copyPixelsFromBuffer(buf);
            failCount = 0;
            statCapOk++;

            // B2：有行填充时复用裁剪目标，不再每帧 createBitmap。
            // 从已填充的 raw（rawW x h）逐行提取有效 w 像素到复用位图。
            if (rowPadding != 0) {
                Bitmap cropped = reuseCropped;
                if (cropped == null || cropped.isRecycled()
                        || cropped.getWidth() != w || cropped.getHeight() != h) {
                    if (cropped != null && !cropped.isRecycled()) cropped.recycle();
                    cropped = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    reuseCropped = cropped;
                }
                int need = rawW * h;
                if (capturePixels == null || capturePixels.length < need) {
                    capturePixels = new int[need];
                }
                int[] px = capturePixels;
                raw.getPixels(px, 0, rawW, 0, 0, rawW, h);
                // 原地压缩：把每行 [y*rawW, y*rawW+w) 挪到 [y*w, y*w+w)
                for (int y = 1; y < h; y++) {
                    System.arraycopy(px, y * rawW, px, y * w, w);
                }
                cropped.setPixels(px, 0, w, 0, 0, w, h);
                lastCropped = cropped;
                return cropped;
            }
            lastCropped = raw;
            return raw;
        } catch (Throwable t) {
            failCount++;
            statCapFail++;
            // 连续抓不到图（典型就是旋转后尺寸失配），强制重建一次
            if (failCount >= 5) {
                failCount = 0;
                rebuildDisplay();
            }
            return null;
        } finally {
            if (img != null) img.close();
        }
    }

    /** 画面几乎没变就不发，省流量；但最多每 1.5 秒强发一次保证心跳。 */
    /**
     * 判断画面是否值得发。
     *
     * 以前是比较 JPEG 字节，但 JPEG 是有损压缩，同一个静止画面重压两次
     * 字节也可能完全不同，导致误判：没动却一直发（浪费带宽），
     * 或者动了却判成没变（画面卡住）。
     *
     * 改成在压缩前直接对像素抽样做指纹，又快又准。
     */
    private boolean shouldSend(Bitmap bmp) {
        long now = System.currentTimeMillis();

        // 每隔一段时间强制补一帧，确保对方画面不会永久停在旧帧
        if (now - lastSentAt > FORCE_FRAME_MS) {
            lastPrint = print(bmp);
            lastDiffBits = 0;          // 补帧不算「画面在动」
            return true;
        }

        long p = print(bmp);
        long prev = lastPrint;
        lastPrint = p;
        if (prev == 0) return true;

        // 判据从「至少 4 个采样点变化」放宽到「有 1 个点变化就发」。
        // 像素是精确值、不是有损压缩的结果，所以静止画面差异恒为 0，
        // 放宽判据不会让静止画面白跑流量，只会让真实的细微改动立刻发出去。
        int diffBits = Long.bitCount(p ^ prev);
        lastDiffBits = diffBits;
        // 32x32 采样下，轻微抗锯齿噪声 bitCount 很小；>3 才认为真有内容变化
        return diffBits > 3;
    }

    /**
     * A4：32x32 轻量区域采样指纹（1024 点），能发现小按钮/文字/光标/菜单变化。
     * 用两个 long 分别累积，返回它们的异或混合；差异阈值在 shouldSend 用 bitCount 判断。
     * 只采像素、不做 JPEG 压缩，所以不受压缩噪声影响，不会因噪声反复重发。
     */
    private long print(Bitmap bmp) {
        try {
            int bw = bmp.getWidth(), bh = bmp.getHeight();
            if (bw <= 0 || bh <= 0) return 0;
            long a = 0x9E3779B97F4A7C15L, b = 0xC2B2AE3D27D4EB4FL;
            for (int gy = 0; gy < 32; gy++) {
                int y = (bh - 1) * gy / 31;
                for (int gx = 0; gx < 32; gx++) {
                    int x = (bw - 1) * gx / 31;
                    int rgb = bmp.getPixel(x, y);
                    a = (a << 5) - a + rgb;
                    b = (b << 7) + b ^ (rgb * 2654435761L);
                }
            }
            return a ^ Long.rotateLeft(b, 21);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 锁屏/熄屏后保持 CPU 运行，防止 Doze 把抓帧和网络掐断。 */
    @SuppressWarnings("deprecation")
    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            if (wakeLock == null || !wakeLock.isHeld()) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "yuanxie:share");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
            // 保持屏幕不自动熄灭：Android 14 起熄屏会强制停止 MediaProjection，
            // 用户「点了分享后什么都不动」就属于屏幕超时熄屏，结果分享自己断开。
            if (screenLock == null || !screenLock.isHeld()) {
                screenLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "yuanxie:screen");
                screenLock.setReferenceCounted(false);
                screenLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}
        wakeLock = null;
        try {
            if (screenLock != null && screenLock.isHeld()) screenLock.release();
        } catch (Throwable ignored) {}
        screenLock = null;
    }

    @Override public void onDestroy() {
        alive.set(false);
        RUNNING = false;
        ControlService.releaseGesture();
        releaseWakeLock();
        if (MainActivity.liveService == this) MainActivity.liveService = null;
        if (audio != null) { audio.stop(); audio = null; }
        // 麦克风必须停：服务退了还在录，用户不知道的时候最危险
        stopMic();
        if (voiceIn != null) { voiceIn.stop(); voiceIn = null; }
        if (reuseRaw != null && !reuseRaw.isRecycled()) reuseRaw.recycle();
        reuseRaw = null;
        if (reuseCropped != null && !reuseCropped.isRecycled()) reuseCropped.recycle();
        reuseCropped = null;
        capturePixels = null;
        reuseBos = null;
        if (worker != null) worker.shutdownNow();
        try { if (worker != null) worker.awaitTermination(300, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (InterruptedException ignored) {}
        try {
            if (displayMgr != null && displayListener != null) {
                displayMgr.unregisterDisplayListener(displayListener);
            }
        } catch (Throwable ignored) {}
        if (vd != null) vd.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (out != null) out.stop();
        if (alt != null) alt.stop();
        super.onDestroy();
    }

    /** 供界面查询：一共发出去了多少帧画面 */
    public long framesSent() { return framesSent; }

    /** 供界面查询：是否已经有一条通道连上了对方（中继或直连） */
    public boolean relayConnected() { return active() != null; }

    /** 供界面查询：分享是否还在跑 */
    public static volatile boolean RUNNING = false;
    /** 麦克风是否开着：静态一份，界面和服务随时都能查，不用绑服务 */
    public static volatile boolean MIC_ON = false;

    public static boolean isRunning() { return RUNNING; }

    /** 当前麦克风是否开着（静态一份，界面随时可查） */
    public static boolean isMicOn() { return MIC_ON; }

    @Override public android.os.IBinder onBind(Intent i) { return null; }
}
