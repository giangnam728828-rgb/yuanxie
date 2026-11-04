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
    public static final String ACTION_PEER = "com.yuanxie.PEER";
    public static final String EXTRA_AUDIO = "audio";

    private MediaProjection projection;
    private VirtualDisplay vd;
    private ImageReader reader;
    private ExecutorService worker;
    private Signal out;
    private String room;
    private int w, h, dpi;
    private int realW, realH;
    private android.hardware.display.DisplayManager displayMgr;
    private MediaProjection.Callback projectionCallback;
    private volatile long lastRebuildAt = 0;
    private volatile int failCount = 0;
    private android.hardware.display.DisplayManager.DisplayListener displayListener;
    private final AtomicBoolean alive = new AtomicBoolean(false);
    private long lastSentAt;
    /** 上一帧的画面指纹，用来判断有没有变化 */
    private long lastPrint = 0;
    /** 强制补帧间隔：就算画面看着没变，也定期补一帧，避免对方永久停在旧画面 */
    private static final long FORCE_FRAME_MS = 700;

    /**
     * 画质分档：从清楚到省流量。
     * 网络好的时候用高清，卡了就自动往下退，不用手动调。
     */
    private static final int[] QUALITY_LONG   = { 1080, 810, 720, 540, 432 };
    private static final int[] QUALITY_JPEG   = {   70,  60,  55,  45,  35 };

    /** 自适应帧率区间：网络好时快，差了自动降。 */
    private static final long MIN_INTERVAL_MS = 70;     // 最快约 14 帧/秒
    private static final long MAX_INTERVAL_MS = 1000;   // 最慢约 1 帧/秒

    /** 单帧字节上限，超过就降画质重压。中继对单条 WebSocket 消息有大小限制。 */
    private static final int MAX_FRAME_BYTES = 400 * 1024;

    /** 带宽上限：起始按 1.2MB/s 放开，扛不住会自动往下降档 */
    private int bytesPerSecond = 1200 * 1024;

    /** 声音开关与参数 */
    private static final int AUDIO_RATE = AudioShare.RATE;
    private static final int AUDIO_CHANNELS = AudioShare.CHANNELS;
    private boolean audioOn = true;
    private AudioShare audio;

    /** 当前画质档位，0 最清楚 */
    private volatile int qualityLevel = 0;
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

        startForegroundSelf();

        if (alive.get()) return START_STICKY;

        int rc = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent rd = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        room = intent.getStringExtra(EXTRA_ROOM);
        if (rd == null || room == null) { stopSelf(); return START_NOT_STICKY; }

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(rc, rd);
        if (projection == null) { stopSelf(); return START_NOT_STICKY; }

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
        projection.registerCallback(projectionCallback, null);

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

        out = new Signal(room, "host", RelayConfig.base(this), new Signal.Listener() {
            @Override public void onOpen() {}
            @Override public void onMessage(JSONObject obj) {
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
            @Override public void onClosed(String why) {
                // 连接出问题必须让用户知道，否则会以为在正常分享
                MainActivity ui = MainActivity.current;
                if (ui != null) ui.onRelayProblem(why);
                try {
                    sendBroadcast(new Intent(ACTION_PEER).putExtra("relayProblem", why));
                } catch (Throwable ignored) {}
            }
        });
        out.start();

        alive.set(true);
        RUNNING = true;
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

        return START_STICKY;
    }

    /**
     * 录制授权被系统收回时的处理：
     * 1. 先通知对方「暂停了」，让对方界面显示提示而不是干等
     * 2. 尝试重新申请授权（需要用户点一下允许）
     * 3. 如果恢复不了，才真正停止
     */
    private void onProjectionStopped() {
        alive.set(false);
        RUNNING = false;
        if (audio != null) { audio.stop(); audio = null; }
        if (out != null) {
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("reason", "projection_stopped");
                out.sendTag("shareStop", o);
            } catch (Throwable ignored) {}
        }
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

    /** 屏幕尺寸变了（横竖屏切换、分屏），按当前真实尺寸重建虚拟屏幕。 */
    private synchronized void rebuildDisplay() {
        if (!alive.get()) return;
        try {
            DisplayMetrics dm = new DisplayMetrics();
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            wm.getDefaultDisplay().getRealMetrics(dm);
            int longSide = Math.max(dm.widthPixels, dm.heightPixels);
            if (longSide <= 0) return;
            int nw = Math.max(2, (int) (dm.widthPixels * (double) qualityLong() / longSide) & ~1);
            int nh = Math.max(2, (int) (dm.heightPixels * (double) qualityLong() / longSide) & ~1);

            // 注意：不能因为「算出来的尺寸一样」就跳过。
            // 有些机型旋转时报告的尺寸会晚几百毫秒，拿到的还是旧值，
            // 一旦跳过就再也对不上了。所以这里始终重建，用防抖避免连续触发。
            long now = System.currentTimeMillis();
            if (now - lastRebuildAt < 400) return;
            lastRebuildAt = now;

            if (vd != null) { try { vd.release(); } catch (Throwable ignored) {} vd = null; }
            if (reader != null) { try { reader.close(); } catch (Throwable ignored) {} reader = null; }

            w = nw; h = nh;
            realW = dm.widthPixels;
            realH = dm.heightPixels;
            createDisplay();
        } catch (Throwable ignored) {}
    }

    private void startForegroundSelf() {
        try { startForegroundSelfInner(); } catch (Throwable ignored) {}
    }

    private void startForegroundSelfInner() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel ch = new NotificationChannel(
                "yuanxie", "远协屏幕分享", NotificationManager.IMPORTANCE_LOW);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(ch);
        Notification n = new Notification.Builder(this, "yuanxie")
                .setContentTitle("远协正在分享屏幕")
                .setContentText("对方可以看见并操作你的屏幕")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build();
        startForeground(9, n);
    }

    /** 声音包比画面小得多，优先发，避免被画面大包堵住导致声音断续。 */
    private void sendAudio(byte[] pcm) {
        try {
            if (!alive.get() || out == null) return;
            out.sendBytes(withAudio(pcm));
        } catch (Throwable ignored) {}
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
                // 背压：如果中继排队太多，这一轮直接跳过，别越堆越多
                if (out != null && out.backlog() > 4) {
                    slowDown();
                } else {
                    Bitmap bmp = captureBitmap();
                    if (bmp != null && shouldSend(bmp)) {
                        int q = qualityJpeg();
                        byte[] jpg = encode(bmp, q);
                        // 太大就降画质重压（最多退两级，避免反复压同一帧）
                        for (int i = 0; i < 2 && jpg != null && jpg.length > MAX_FRAME_BYTES && q > 25; i++) {
                            q = Math.max(25, q - 15);
                            jpg = encode(bmp, q);
                        }
                        if (jpg != null) {
                            byte[] framed = withMeta(jpg);
                            if (framed.length <= MAX_FRAME_BYTES && withinBudget(framed.length)) {
                                lastSentAt = System.currentTimeMillis();
                                out.sendBytes(framed);
                                speedUp();
                            } else {
                                slowDown();
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
            long cost = System.currentTimeMillis() - t0;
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
    private int qualityJpeg() { return QUALITY_JPEG[Math.min(qualityLevel, QUALITY_JPEG.length - 1)]; }

    /** 网络扛不住：先降帧率，还不行再降画质。 */
    private void degrade() {
        if (currentInterval < MAX_INTERVAL_MS) {
            currentInterval = Math.min(MAX_INTERVAL_MS, currentInterval + 90);
            return;
        }
        if (qualityLevel < QUALITY_LONG.length - 1) {
            qualityLevel++;
            bytesPerSecond = Math.max(150 * 1024, bytesPerSecond / 2);
            needRebuild = true;   // 交给抓帧循环重建，避免和当前抓帧抢 reader
        }
    }

    /** 网络变好：先恢复画质，再恢复帧率。 */
    private void upgrade() {
        if (qualityLevel > 0 && currentInterval <= MIN_INTERVAL_MS + 60) {
            qualityLevel--;
            bytesPerSecond = Math.min(2400 * 1024, bytesPerSecond * 2);
            needRebuild = true;
        } else if (currentInterval > MIN_INTERVAL_MS) {
            currentInterval = Math.max(MIN_INTERVAL_MS, currentInterval - 20);
        }
    }

    private int goodStreak = 0;

    private void speedUp() {
        currentInterval = Math.max(MIN_INTERVAL_MS, currentInterval - 14);
        // 连续顺畅一段时间再提画质，避免网络一抖就来回跳档
        if (++goodStreak >= 40) {
            goodStreak = 0;
            upgrade();
        }
    }

    private void slowDown() {
        goodStreak = 0;
        degrade();
    }

    /** 每秒发送字节数配额，超了就等下一轮。 */
    private boolean withinBudget(int bytes) {
        long now = System.currentTimeMillis();
        if (now - windowStart > 1000) {
            windowStart = now;
            windowBytes = 0;
        }
        if (windowBytes + bytes > bytesPerSecond) return false;
        windowBytes += bytes;
        return true;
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
        return frame("{\"M\":[" + realW + "," + realH + "],\"A\":0,\"K\":0}", jpg);
    }

    /**
     * 打包一段声音。
     * K=1 表示声音，S=采样率，C=声道数。这部分是纯 PCM 数据。
     */
    private byte[] withAudio(byte[] pcm) {
        return frame("{\"K\":1,\"S\":" + AUDIO_RATE + ",\"C\":" + AUDIO_CHANNELS + "}", pcm);
    }

    private byte[] frame(String json, byte[] payload) {
        try {
            byte[] jb = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] outBuf = new byte[5 + jb.length + payload.length];
            outBuf[0] = 0;
            outBuf[1] = (byte) (jb.length >>> 24);
            outBuf[2] = (byte) (jb.length >>> 16);
            outBuf[3] = (byte) (jb.length >>> 8);
            outBuf[4] = (byte) jb.length;
            System.arraycopy(jb, 0, outBuf, 5, jb.length);
            System.arraycopy(payload, 0, outBuf, 5 + jb.length, payload.length);
            return outBuf;
        } catch (Throwable t) {
            return payload;
        }
    }

    private Bitmap captureBitmap() {
        Image img = null;
        ImageReader r = reader;
        if (r == null) return null;
        try {
            // acquireLatestImage 本身就会丢弃队列里的旧帧、直接给最新的一帧。
            // 这里只是确保拿到的一定是最新的，拿不到就等下一轮。
            img = r.acquireLatestImage();
            if (img == null) return null;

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
        if (now - lastSentAt > FORCE_FRAME_MS) { lastPrint = print(bmp); return true; }

        long p = print(bmp);
        long prev = lastPrint;
        lastPrint = p;
        if (prev == 0) return true;

        // 指纹差异过小 => 几乎没变，跳过
        int diffBits = Long.bitCount(p ^ prev);
        return diffBits > 3;
    }

    /** 从位图抽样算出 64 位指纹，代表整屏的粗略内容。 */
    private long print(Bitmap bmp) {
        try {
            int bw = bmp.getWidth(), bh = bmp.getHeight();
            if (bw <= 0 || bh <= 0) return 0;
            long h = 1125899906842597L;
            // 固定网格抽样 8x8 = 64 个点，均匀覆盖整屏
            for (int gy = 0; gy < 8; gy++) {
                int y = (bh - 1) * gy / 7;
                for (int gx = 0; gx < 8; gx++) {
                    int x = (bw - 1) * gx / 7;
                    h = h * 31 + bmp.getPixel(x, y);
                }
            }
            return h;
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override public void onDestroy() {
        alive.set(false);
        RUNNING = false;
        if (audio != null) { audio.stop(); audio = null; }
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
        super.onDestroy();
    }

    /** 供界面查询：中继是否真的连上了 */
    public boolean relayConnected() { return out != null && out.connected(); }

    /** 供界面查询：分享是否还在跑 */
    public static volatile boolean RUNNING = false;

    public static boolean isRunning() { return RUNNING; }

    @Override public android.os.IBinder onBind(Intent i) { return null; }
}
