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

    private MediaProjection projection;
    private VirtualDisplay vd;
    private ImageReader reader;
    private ExecutorService worker;
    private Signal out;
    private String room;
    private int w, h, dpi;
    private int realW, realH;
    private final AtomicBoolean alive = new AtomicBoolean(false);
    private volatile byte[] lastJpg;
    private long lastSentAt;

    /** 目标长边像素。540 在手机上够看清文字，压缩后又小。 */
    private static final int TARGET_LONG = 540;
    /** 最小发送间隔 */
    private static final long MIN_INTERVAL_MS = 90;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;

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
        double scale = (double) TARGET_LONG / longSide;
        w = Math.max(2, (int) (dm.widthPixels * scale) & ~1);   // 偶数，编码器友好
        h = Math.max(2, (int) (dm.heightPixels * scale) & ~1);
        dpi = (int) (dm.densityDpi * scale);

        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopSelf(); }
        }, null);

        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        vd = projection.createVirtualDisplay("yuanxie", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);

        out = new Signal(room, "host", RelayConfig.base(this), new Signal.Listener() {
            @Override public void onOpen() {}
            @Override public void onMessage(JSONObject obj) {
                String tag = obj.optString("tag");
                if ("cmd".equals(tag)) {
                    ControlService.run(ShareService.this, obj);
                    TouchOverlay.dot(ShareService.this, obj.optDouble("x", 0), obj.optDouble("y", 0));
                } else if ("tapScreen".equals(tag) || "swipeScreen".equals(tag)) {
                    ControlService.runScreenSpace(ShareService.this, obj, tag.startsWith("swipe"));
                    TouchOverlay.dot(ShareService.this, obj.optDouble("x", 0), obj.optDouble("y", 0));
                } else if ("back".equals(tag)) {
                    TouchOverlay.pressBack(ShareService.this);
                } else if ("home".equals(tag)) {
                    Intent h = new Intent(Intent.ACTION_MAIN);
                    h.addCategory(Intent.CATEGORY_HOME);
                    h.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(h);
                }
            }
            @Override public void onClosed(String why) {}
        });
        out.start();

        alive.set(true);
        worker = Executors.newSingleThreadExecutor();
        worker.execute(this::loop);
        return START_STICKY;
    }

    private void startForegroundSelf() {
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

    private void loop() {
        while (alive.get()) {
            long t0 = System.currentTimeMillis();
            try {
                byte[] jpg = capture();
                if (jpg != null && shouldSend(jpg)) {
                    lastSentAt = System.currentTimeMillis();
                    out.sendBytes(withMeta(jpg));
                }
            } catch (Throwable ignored) {}
            long cost = System.currentTimeMillis() - t0;
            long sleep = Math.max(0, MIN_INTERVAL_MS - cost);
            if (sleep > 0) {
                try { Thread.sleep(sleep); } catch (InterruptedException e) { return; }
            }
        }
    }

    /**
     * 给画面加一个头：[0x00][4 字节长度][{"M":[真实宽,真实高],"A":0}][JPEG]
     * 协助方靠这个头把点击位置换算成真实屏幕坐标。
     */
    private byte[] withMeta(byte[] jpg) {
        try {
            String json = "{\"M\":[" + realW + "," + realH + "],\"A\":0}";
            byte[] jb = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] outBuf = new byte[5 + jb.length + jpg.length];
            outBuf[0] = 0;
            outBuf[1] = (byte) (jb.length >>> 24);
            outBuf[2] = (byte) (jb.length >>> 16);
            outBuf[3] = (byte) (jb.length >>> 8);
            outBuf[4] = (byte) jb.length;
            System.arraycopy(jb, 0, outBuf, 5, jb.length);
            System.arraycopy(jpg, 0, outBuf, 5 + jb.length, jpg.length);
            return outBuf;
        } catch (Throwable t) {
            return jpg;
        }
    }

    private byte[] capture() {
        Image img = null;
        try {
            img = reader.acquireLatestImage();
            if (img == null) return null;

            Image.Plane plane = img.getPlanes()[0];
            java.nio.ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * w;

            Bitmap raw = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888);
            raw.copyPixelsFromBuffer(buf);
            Bitmap cropped = (rowPadding == 0) ? raw : Bitmap.createBitmap(raw, 0, 0, w, h);
            if (cropped != raw) raw.recycle();

            ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
            cropped.compress(Bitmap.CompressFormat.JPEG, 55, bos);
            cropped.recycle();
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (img != null) img.close();
        }
    }

    /** 画面几乎没变就不发，省流量；但最多每 1.5 秒强发一次保证心跳。 */
    private boolean shouldSend(byte[] jpg) {
        byte[] prev = lastJpg;
        lastJpg = jpg;
        if (prev == null) return true;
        if (System.currentTimeMillis() - lastSentAt > 1500) return true;
        if (prev.length != jpg.length) return true;
        // 抽样比较，够快
        int diff = 0, step = Math.max(1, jpg.length / 400);
        for (int i = 0; i < jpg.length; i += step) {
            if (prev[i] != jpg[i]) diff++;
        }
        return diff > 3;
    }

    @Override public void onDestroy() {
        alive.set(false);
        if (worker != null) worker.shutdownNow();
        if (vd != null) vd.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (out != null) out.stop();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
