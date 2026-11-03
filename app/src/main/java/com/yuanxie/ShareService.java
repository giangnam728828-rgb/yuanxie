package com.yuanxie;

import android.Manifest;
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
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 被帮助方：抓屏幕 → 压成 JPEG → 塞进房间通道。
 * 为了让免费通道扛得住，做了三件事：
 *   1. 缩到 720p 以内
 *   2. 定时间隔 400ms（约 2.5 帧/秒），够用且省流量
 *   3. 画面几乎没变化就不发
 */
public class ShareService extends Service {

    public static final String ACTION_START = "com.yuanxie.START";
    public static final String EXTRA_RESULT_CODE = "rc";
    public static final String EXTRA_RESULT_DATA = "rd";
    public static final String EXTRA_ROOM = "room";
    public static final String EXTRA_MODE = "mode"; // "raw"=屏幕原画面，"ui"=App 内应用画面

    private MediaProjection projection;
    private VirtualDisplay vd;
    private ImageReader reader;
    private ScheduledExecutorService timer;
    private Signal out;
    private String room;
    private int w, h, dpi;
    private long lastSentAt;
    private int lastLen = -1;
    private volatile boolean running;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;

        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    "yuanxie", "远协屏幕分享", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(ch);
            Notification n = new Notification.Builder(this, "yuanxie")
                    .setContentTitle("远协正在分享屏幕")
                    .setContentText("对方可以看见你的屏幕，随时可停止")
                    .setSmallIcon(android.R.drawable.ic_menu_view)
                    .build();
            startForeground(9, n);
        }

        if (projection != null) return START_STICKY;

        int rc = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent rd = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        room = intent.getStringExtra(EXTRA_ROOM);
        if (rd == null) { stopSelf(); return START_NOT_STICKY; }

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(rc, rd);
        if (projection == null) { stopSelf(); return START_NOT_STICKY; }

        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);

        int scaleW = Math.min(720, dm.widthPixels);
        double ratio = (double) scaleW / dm.widthPixels;
        w = scaleW;
        h = Math.max(2, (int) (dm.heightPixels * ratio));
        if (h > 1600) { int k = 1600; h = 1600; w = (int) (scaleW * 1600.0 / (dm.heightPixels * ratio)); }
        dpi = dm.densityDpi;

        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopSelf(); }
        }, null);

        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        vd = projection.createVirtualDisplay("yuanxie", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, null);

        out = new Signal(room, "host", new Signal.Listener() {
            @Override public void onMessage(JSONObject obj) {
                if ("cmd".equals(obj.optString("tag"))) ControlService.run(ShareService.this, obj);
            }
            @Override public void onError(String msg) {}
        });
        out.start();

        running = true;
        timer = Executors.newSingleThreadScheduledExecutor();
        timer.scheduleAtFixedRate(this::tick, 300, 400, TimeUnit.MILLISECONDS);
        return START_STICKY;
    }

    private void tick() {
        if (!running || reader == null) return;
        Image img = null;
        try {
            img = reader.acquireLatestImage();
            if (img == null) return;

            Image.Plane plane = img.getPlanes()[0];
            java.nio.ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * w;

            Bitmap raw = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888);
            raw.copyPixelsFromBuffer(buf);
            Bitmap cropped = Bitmap.createBitmap(raw, 0, 0, w, h);
            raw.recycle();

            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            cropped.compress(Bitmap.CompressFormat.JPEG, 40, bos);
            cropped.recycle();
            byte[] data = bos.toByteArray();

            if (lastLen > 0 && Math.abs(data.length - lastLen) * 100 / lastLen < 5) return;
            lastLen = data.length;

            JSONObject o = new JSONObject();
            o.put("d", Base64.encodeToString(data, Base64.NO_WRAP));
            out.send("frame", o);
        } catch (Throwable ignored) {
        } finally {
            if (img != null) img.close();
        }
    }

    @Override public void onDestroy() {
        running = false;
        if (timer != null) timer.shutdownNow();
        if (vd != null) vd.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (out != null) out.stop();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
