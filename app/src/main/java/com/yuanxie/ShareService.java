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
    private static final long FORCE_FRAME_MS = 250;

    /**
     * 画质分档：从清楚到省流量。
     * 网络好的时候用高清，卡了就自动往下退，不用手动调。
     */
    private static final int[] QUALITY_LONG   = { 1080, 810, 720, 540, 432 };
    private static final int[] QUALITY_JPEG   = {   70,  60,  55,  45,  35 };
    /**
     * 画面在动的时候用的质量下限。
     * 快速滚动/放动画时人眼顾不上细节，把质量压下来换帧率，观感反而更顺。
     * 静止画面（看字、看文档）仍然用满质量，所以不会糊。
     */
    private static final int MOTION_JPEG_MIN  = 42;

    /** 自适应帧率区间：网络好时快，差了自动降。 */
    private static final long MIN_INTERVAL_MS = 42;     // 最快约 24 帧/秒，观感更顺
    /**
     * 最慢帧间隔。
     *
     * 原来这里是 1000ms（1 秒 1 帧）—— 这是个灾难性的下限：
     * 一旦因为网络抖动涨上去，画面就变成幻灯片，而且恢复极慢。
     * 150ms（约 7 帧/秒）是人还能接受的底线，再卡也不该比这更慢；
     * 真扛不住应该去降画质，而不是把画面冻住。
     */
    private static final long MAX_INTERVAL_MS = 150;

    /** 单帧字节上限，超过就降画质重压。中继对单条 WebSocket 消息有大小限制。 */
    /**
     * 单帧上限。原来 400KB 太大：手机上行往往只有几百 KB/s，
     * 一帧 400KB 要发一两秒，画面必然卡。再压到 128KB ——
     * 大陆上行走跨境链路时单帧越小，传完越快，画面越跟手；
     * 配合「默认从 720p 起步」，首帧不会一上来就把发送队列堵死。
     */
    private static final int MAX_FRAME_BYTES = 128 * 1024;

    /** 带宽上限：起始按 1.2MB/s 放开，扛不住会自动往下降档 */
    /**
     * 每秒字节配额（真正的「画质/帧率总闸」）。
     * 原来初始 1200KB/s、上限 2400KB/s，远超手机实际上行，
     * 超出的部分不会消失，而是堆进发送队列 —— 表现就是延迟越来越大、画面越来越卡。
     * 现在从保守值起步，靠实测反馈慢慢往上探。
     */
    private int bytesPerSecond = 1200 * 1024;

    /**
     * 发送队列里堆到这么多字节，就认定链路已经跟不上。
     * 大约相当于一两帧，超了就说明「我发得比网快」。
     */
    private static final long QUEUE_CONGESTED_BYTES = 320 * 1024;
    /**
     * 码率上限。不是「一定要用这么多」，而是「最多允许涨到这么多」：
     * 从 900KB/s 起步，链路好就慢慢往上探，一旦发现发不动立刻退回来。
     */
    private static final int MAX_BYTES_PER_SECOND = 4500 * 1024;
    private static final int MIN_BYTES_PER_SECOND = 400 * 1024;
    /** 连续几帧因为额度不够被丢，就认为链路撑不住，主动降码率 */
    private int budgetMiss = 0;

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
    public volatile long statDrop = 0;       // 因超单帧上限被丢弃
    public volatile long statSkip = 0;       // 画面没变化被跳过

    /** 一行可读的运行状态，直接画在界面上 */
    public String statLine() {
        return "抓帧 成功" + statCapOk + " 空" + statCapNull + " 异常" + statCapFail
                + " · 重建" + statRebuild
                + " · 发帧" + framesSent
                + " · 弃" + statDrop + " 跳" + statSkip
                + " · 间隔" + currentInterval + "ms"
                + " · 耗时" + statCostMs + "ms"
                + " · 队列" + statQueuedKb + "KB"
                + " · 预算" + (bytesPerSecond / 1024) + "KB/s"
                + " · 画质" + jpegBias;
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
    private static final int START_QUALITY_LEVEL = 2;
    private volatile int qualityLevel = START_QUALITY_LEVEL;
    /** 需要按新画质重建虚拟屏幕（由抓帧循环执行，避免并发抢资源） */
    private volatile boolean needRebuild = false;

    /** 复用的位图，避免每帧都分配/回收 8MB 的内存（这是卡顿的主因） */
    private Bitmap reuseRaw;
    private ByteArrayOutputStream reuseBos;
    /** 最近一帧的位图（可能是复用块本身，也可能是裁剪出来的新块） */
    private Bitmap lastCropped;
    private int reuseRawW = 0;

    private volatile long currentInterval = MIN_INTERVAL_MS;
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

        realW = dm.widthPixels;
        realH = dm.heightPixels;
        int longSide = Math.max(dm.widthPixels, dm.heightPixels);
        double scale = (double) qualityLong() / longSide;
        w = Math.max(2, (int) (dm.widthPixels * scale) & ~1);   // 偶数，编码器友好
        h = Math.max(2, (int) (dm.heightPixels * scale) & ~1);
        dpi = (int) (dm.densityDpi * scale);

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

        createDisplay();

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
                            new Thread(ShareService.this::rebuildDisplay).start();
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
        out.start();

        if (directPort > 0) {
            // relayBase 传空：Signal 走直连时根本不看它
            alt = new Signal(this, room, "host", "", hostListener(true));
            alt.setSink(hostSink());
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
            DisplayMetrics dm = new DisplayMetrics();
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            wm.getDefaultDisplay().getRealMetrics(dm);
            int longSide = Math.max(dm.widthPixels, dm.heightPixels);
            if (longSide <= 0) return;
            double scale = (double) qualityLong() / longSide;
            // 采集宽度对齐到 16 的倍数。
            //
            // 为什么：ImageReader 给的 RGBA 行跨度（rowStride）通常是 64 字节对齐的，
            // 所以宽度不是 16 的倍数时就有行填充（rowPadding != 0）。
            // 一旦有填充，每帧都要 Bitmap.createBitmap(原图, 0, 0, w, h) 裁一次 ——
            // 那是**每帧一次全图分配 + 全图拷贝**（约 2MB），十几帧/秒就是几十 MB 的内存抖动，
            // GC 一跑画面就顿。
            // 宽度对齐后 w*4 正好是 64 的倍数，rowPadding 变成 0，这条拷贝路径就消失了。
            // 代价只是画面边缘最多多/少几个像素，肉眼看不出来。
            int nw = Math.max(2, (int) (dm.widthPixels * scale)) & ~15;
            if (nw < 16) nw = 16;
            int nh = Math.max(2, (int) (dm.heightPixels * scale)) & ~1;
            int ndpi = Math.max(1, (int) (dm.densityDpi * scale));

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
            realW = dm.widthPixels;
            realH = dm.heightPixels;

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

    private void loop() {
        while (alive.get()) {
            long t0 = System.currentTimeMillis();
            try {
                // 上一帧如果是裁剪出来的临时块，这里回收掉
                recycleTemp();
                if (needRebuild) {
                    needRebuild = false;
                    rebuildDisplay();
                }
                // 背压：看 WebSocket 里到底还有多少字节没发出去。
                // 这是唯一真实的拥塞信号 —— 队列堆着就说明发得比网快，
                // 此时必须停下来等它排空，否则延迟只会越积越大。
                long queued = active() == null ? 0 : active().queuedBytes();
                statQueuedKb = queued / 1024;
                if (queued > QUEUE_CONGESTED_BYTES) {
                    // 不抓帧、不编码，直接等队列排空：宁可少几帧，也不要画面慢半拍
                    onCongestion(queued);
                } else {
                    Bitmap bmp = captureBitmap();
                    boolean sendable = bmp != null && shouldSend(bmp);
                    if (bmp != null && !sendable) statSkip++;
                    if (sendable) {
                        int q = qualityJpeg();
                        // 画面在快速移动时降一点质量：这时人眼来不及看细节，
                        // 把省下的字节换成帧率，观感明显更顺；静止看字时仍然是满质量。
                        int d = lastDiffBits;
                        if (d > 20)      q = Math.max(MOTION_JPEG_MIN, q - 20);
                        else if (d > 8)  q = Math.max(MOTION_JPEG_MIN + 6, q - 8);

                        byte[] jpg = encode(bmp, q);
                        // 太大就降画质重压（最多退两级，避免反复压同一帧）
                        for (int i = 0; i < 1 && jpg != null && jpg.length > MAX_FRAME_BYTES && q > 25; i++) {
                            q = Math.max(25, q - 15);
                            jpg = encode(bmp, q);
                        }
                        if (jpg != null) {
                            byte[] framed = withMeta(jpg);
                            // 这里以前还有一道 withinBudget() 闸门，已经删除。
                            //
                            // 原因（真机实测数据）：抓帧成功 35 次，却只发出 10 帧，
                            // 另外 25 帧全被这道闸门丢掉了；同时预算已经跌到最低 400KB/s、
                            // 画质降到 -24（降档的极限档）。
                            // 它形成的是死亡螺旋：
                            //   超预算丢帧 -> 触发降档 -> 预算跌到最低 -> 更不可能通过
                            //   -> 永远丢帧
                            // 而恢复需要「连续 25 次成功发送」，在一直丢帧的情况下永远不成立。
                            //
                            // 更要命的是：这道闸门用的是「我自己设的预算」，不是真实链路状况。
                            // 现在已经有 queuedBytes() 这个真实信号了，就该只信它。
                            if (framed.length <= MAX_FRAME_BYTES) {
                                // send() 返回 false 表示发送队列满了——这是真实的拥塞信号，
                                // 以前把返回值丢掉，等于对着拥塞装看不见
                                Signal link = active();
                                if (link == null) {
                                    slowDown();
                                } else if (link.sendBytes(framed)) {
                                    diag(framed.length, System.currentTimeMillis() - t0);
                                    framesSent++;
                                    if (framesSent % 30 == 0) updateNotification();
                                    lastSentAt = System.currentTimeMillis();
                                    budgetMiss = 0;
                                    speedUp();
                                } else {
                                    slowDown();
                                }
                            } else {
                                statDrop++;
                                slowDown();
                            }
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

    /** 回收上一帧临时创建的裁剪块（复用块要留着）。 */
    private void recycleTemp() {
        Bitmap c = lastCropped;
        lastCropped = null;
        if (c != null && c != reuseRaw && !c.isRecycled()) c.recycle();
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
    private int qualityJpeg() {
        int q = QUALITY_JPEG[Math.min(qualityLevel, QUALITY_JPEG.length - 1)] + jpegBias;
        return Math.max(28, Math.min(92, q));
    }

    /**
     * 网络扛不住时降档。
     *
     * 顺序很关键：**先降画质，最后才降帧率**。
     * 画质掉一点人眼很快就适应，帧率掉一半立刻就觉得卡。
     *
     * 以前这里是反的（先 +90ms 帧间隔），而且降的步子（90）远大于升的步子（14），
     * 形成「棘轮效应」：几次抖动就把帧间隔顶到 1 秒，之后要几十秒才能爬回来。
     * 这就是用户说的「越用越卡」。现在降和升都是 6 / 12 的小步，完全对称。
     */
    private void degrade() {
        // ① 最便宜的一档：只压 JPEG 质量
        if (jpegBias > -20) {
            jpegBias = Math.max(-20, jpegBias - 6);
            return;
        }
        // ② 再小幅放慢帧率（步长很小，且只到 150ms 为止）
        if (currentInterval < MAX_INTERVAL_MS) {
            currentInterval = Math.min(MAX_INTERVAL_MS, currentInterval + 12);
            return;
        }
        // ③ 实在撑不住，才降分辨率 —— 这个动作最重，所以放在最后
        if (qualityLevel < QUALITY_LONG.length - 1) {
            qualityLevel++;
            needRebuild = true;
        }
    }

    /**
     * 网络变好时往回升。顺序和 degrade 正好相反：先把帧率拉满，
     * 再恢复画质。和 degrade 对称，避免只能降不能升。
     */
    private void upgrade() {
        // 和 degrade 严格镜像对称，每一步都能原路退回，
        // 不会出现「降得下去、升不回来」。
        if (currentInterval > MIN_INTERVAL_MS) {
            currentInterval = Math.max(MIN_INTERVAL_MS, currentInterval - 12);
            return;
        }
        if (jpegBias < 0) {
            jpegBias = Math.min(0, jpegBias + 6);
            return;
        }
        if (qualityLevel > 0) {
            qualityLevel--;
            needRebuild = true;
            return;
        }
        bytesPerSecond = Math.min(MAX_BYTES_PER_SECOND, bytesPerSecond * 11 / 10);
    }

    private int goodStreak = 0;
    /** 上一帧的抽样差异位数（0~64），越大说明画面动得越厉害 */
    private int lastDiffBits = 0;

    private void speedUp() {
        currentInterval = Math.max(MIN_INTERVAL_MS, currentInterval - 10);
        // 连续顺畅 25 帧就往上探一档（原来要 40 帧，恢复太慢）
        if (++goodStreak >= 25) {
            goodStreak = 0;
            upgrade();
        }
    }

    private void slowDown() {
        goodStreak = 0;
        degrade();
    }

    /**
     * 发送队列堆积：真实带宽不够了。
     *
     * 注意这里动的是 bytesPerSecond（真实配额），而不是画质偏置 ——
     * 队列堆积说明「总量」超了，单纯降画质不解决问题。
     * 以前没有这个信号，只能靠自己的预算自说自话，
     * 结果上行跟不上时帧全堆在内存里，画面越来越滞后。
     */
    private void onCongestion(long queued) {
        // 真实队列堆积 = 真的发不出去，这时候降档才有意义。
        goodStreak = 0;
        jpegBias = Math.max(-20, jpegBias - 6);
    }

    /** 每 2 秒往 logcat 打一行真实数据，卡顿时直接看这个 */
    private void diag(long sentBytes, long costMs) {
        diagFrames++;
        diagBytes += sentBytes;
        diagCostSum += costMs;
        if (costMs > diagCostMax) diagCostMax = costMs;
        long now = System.currentTimeMillis();
        if (diagAt == 0) { diagAt = now; diagFrames = 0; diagBytes = 0; return; }
        if (now - diagAt < 2000) return;
        long dt = now - diagAt;
        if (diagFrames > 0) {
            android.util.Log.i("yuanxie", String.format(
                    java.util.Locale.US,
                    "画面 帧率=%.1f/s 间隔=%dms 耗时=均%d最大%dms 画质偏置=%d 预算=%dKB/s 队列=%dKB 帧均=%dKB",
                    diagFrames * 1000.0 / dt, currentInterval,
                    diagCostSum / diagFrames, diagCostMax, jpegBias,
                    bytesPerSecond / 1024,
                    active() == null ? -1 : active().queuedBytes() / 1024,
                    diagBytes / diagFrames / 1024));
        } else {
            android.util.Log.i("yuanxie", "画面 2 秒内一帧都没发出去（画面静止或被背压挡住）");
        }
        diagAt = now;
        diagFrames = 0;
        diagBytes = 0;
        diagCostSum = 0;
        diagCostMax = 0;
    }

    /** 每秒发送字节数配额，超了就等下一轮。 */
    /**
     * 每秒配额只用来观测，**不再用来丢帧**。
     *
     * 保留它是为了在诊断行里看到「这一秒发了多少」，方便判断实际吞吐。
     * 真正决定降不降档的是 queuedBytes()（WebSocket 待发队列），
     * 那才是链路的真实状况。
     */
    private void accountBytes(int bytes) {
        long now = System.currentTimeMillis();
        if (now - windowStart > 1000) {
            windowStart = now;
            windowBytes = 0;
        }
        windowBytes += bytes;
    }


    /**
     * 给画面加一个头：[0x00][4 字节长度][{"M":[真实宽,真实高],"A":0}][JPEG]
     * 协助方靠这个头把点击位置换算成真实屏幕坐标。
     */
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

            // 有行填充时需要裁掉多余像素
            if (rowPadding != 0) {
                Bitmap cropped = Bitmap.createBitmap(raw, 0, 0, w, h);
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
        return diffBits > 1;
    }

    /** 从位图抽样算出 64 位指纹，代表整屏的粗略内容。 */
    private long print(Bitmap bmp) {
        try {
            int bw = bmp.getWidth(), bh = bmp.getHeight();
            if (bw <= 0 || bh <= 0) return 0;
            long h = 1125899906842597L;
            // 固定网格抽样 16x16 = 256 个点，均匀覆盖整屏。
            // 原来是 8x8（64 点）—— 太稀了：屏幕上一个小按钮亮起、
            // 光标闪一下、弹个小提示，很可能一个采样点都没打中，
            // 于是这一帧被判成「没变化」直接丢掉，对方只能等定时补帧才看得到。
            // 这就是「点了半天没反应」的手感来源。
            for (int gy = 0; gy < 16; gy++) {
                int y = (bh - 1) * gy / 15;
                for (int gx = 0; gx < 16; gx++) {
                    int x = (bw - 1) * gx / 15;
                    h = h * 31 + bmp.getPixel(x, y);
                }
            }
            return h;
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
        releaseWakeLock();
        if (MainActivity.liveService == this) MainActivity.liveService = null;
        if (audio != null) { audio.stop(); audio = null; }
        // 麦克风必须停：服务退了还在录，用户不知道的时候最危险
        stopMic();
        if (voiceIn != null) { voiceIn.stop(); voiceIn = null; }
        if (reuseRaw != null && !reuseRaw.isRecycled()) reuseRaw.recycle();
        reuseRaw = null;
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
