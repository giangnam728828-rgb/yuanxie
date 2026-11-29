package com.yuanxie;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 被帮助方：把协助者的点击/滑动注入到自己屏幕。
 *
 * 连续触控用一条可继续的 StrokeDescription，在单线程执行器里串行派发；
 * DOWN 开始手势、MOVE 只保留最新位置、UP 用最后一次 continueStroke 释放手指，
 * CANCEL/断线/超时都会安全释放。Tap/long/swipe 老协议保持原样。
 */
public class ControlService extends AccessibilityService {

    private static ControlService instance;

    private int screenW, screenH;
    private int areaLeft, areaTop, areaW, areaH;

    /** 所有手势分段派发都在这一条线程上排队，上一段没回调不会提交下一段。 */
    private final ExecutorService dispatcher = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "yx-gesture");
        t.setDaemon(true);
        return t;
    });
    private final Handler main = new Handler(Looper.getMainLooper());

    private static final long IDLE_RELEASE_MS = 1500L;
    private static final long MAX_GESTURE_MS = 30_000L;
    private static final long SEGMENT_MS = 20L;

    private final Object lock = new Object();
    private String activeId;
    private GestureDescription.StrokeDescription stroke;
    private float lastX, lastY;
    private float pendingX, pendingY;
    private boolean hasPending, pendingUp, busy, live, forceEnd, first;
    private long gestureStartAt, lastEventAt;
    /** 上一段还在派发时收到新的 DOWN：等旧手势释放后再开始，避免丢 DOWN。 */
    private JSONObject pendingDown;
    private boolean pendingDownApp;

    private final Runnable safetyRelease = () -> enqueueRelease("idle timeout");
    private final Runnable maxAgeRelease = () -> enqueueRelease("gesture timeout");

    /** G5：屏幕尺寸缓存——只在服务启动和屏幕旋转时重读，不再每次 MOVE 都查。 */
    private volatile long metricsAtMs = 0;
    private static final long METRICS_TTL_MS = 2000L;

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        refreshMetrics();
    }

    /** G5：屏幕尺寸可能变化（旋转/折叠）。只在必要时重读，避免每次 MOVE 都走一次系统查询。 */
    private void refreshMetricsIfStale() {
        long now = System.currentTimeMillis();
        if (now - metricsAtMs < METRICS_TTL_MS) return;
        refreshMetrics();
    }

    /** 屏幕旋转时由外部调用：立刻失效缓存。 */
    public static void invalidateMetrics() {
        ControlService s = instance;
        if (s != null) { s.metricsAtMs = 0; s.refreshMetrics(); }
    }

    private void refreshMetrics() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;
        try {
            android.view.WindowManager wm =
                    (android.view.WindowManager) getSystemService(Context.WINDOW_SERVICE);
            android.util.DisplayMetrics real = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(real);
            areaW = real.widthPixels;
            areaH = real.heightPixels;
            areaLeft = 0;
            areaTop = 0;
        } catch (Throwable t) {
            areaW = screenW;
            areaH = screenH;
            areaLeft = 0;
            areaTop = 0;
        }
        metricsAtMs = System.currentTimeMillis();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {}

    @Override public void onInterrupt() { releaseAll("service interrupted"); }

    @Override public void onDestroy() {
        releaseAll("service destroyed");
        instance = null;
        main.removeCallbacksAndMessages(null);
        dispatcher.shutdownNow();
        super.onDestroy();
    }

    public static boolean isReady() { return instance != null; }

    public static void runScreenSpace(Context ctx, JSONObject cmd, boolean swipe) {
        ControlService s = instance;
        if (s == null) return;
        String type = cmd.optString("type", "");
        if (type.startsWith("touch")) {
            s.handleLive(cmd, false);
            return;
        }
        s.refreshMetrics();
        try {
            int rw = s.areaW, rh = s.areaH;
            float x = (float) (cmd.optDouble("x", 0) * rw);
            float y = (float) (cmd.optDouble("y", 0) * rh);
            float x2 = (float) (cmd.optDouble("x2", 0) * rw);
            float y2 = (float) (cmd.optDouble("y2", 0) * rh);
            boolean isSwipe = swipe || cmd.has("x2") || cmd.has("y2");
            Path path = new Path();
            path.moveTo(x, y);
            long dur = isSwipe ? Math.max(120, (long) cmd.optDouble("ms", 250)) : 40;
            if (isSwipe) path.lineTo(x2, y2);
            GestureDescription.Builder b = new GestureDescription.Builder();
            b.addStroke(new GestureDescription.StrokeDescription(path, 0, dur));
            s.dispatchGesture(b.build(), null, null);
        } catch (Throwable ignored) {}
    }

    public static void pressBack() {
        ControlService s = instance;
        if (s != null) s.performGlobalAction(GLOBAL_ACTION_BACK);
    }

    /** 兼容老协议的 tap / long / swipe（整段执行，不参与连续手势）。 */
    public static void run(Context ctx, JSONObject cmd) {
        ControlService s = instance;
        if (s == null) return;
        String type = cmd.optString("type", "tap");
        if (type.startsWith("touch")) {
            s.handleLive(cmd, true);
            return;
        }
        s.refreshMetrics();
        try {
            float nx = (float) cmd.optDouble("x", 0);
            float ny = (float) cmd.optDouble("y", 0);
            float px = clamp(s.areaLeft + nx * s.areaW, 1, s.areaW - 1);
            float py = clamp(s.areaTop + ny * s.areaH, 1, s.areaH - 1);
            Path path = new Path();
            path.moveTo(px, py);
            long duration;
            if ("swipe".equals(type)) {
                float nx2 = (float) cmd.optDouble("x2", nx);
                float ny2 = (float) cmd.optDouble("y2", ny);
                float px2 = clamp(s.areaLeft + nx2 * s.areaW, 1, s.areaW - 1);
                float py2 = clamp(s.areaTop + ny2 * s.areaH, 1, s.areaH - 1);
                path.lineTo(px2, py2);
                duration = (long) Math.max(120, cmd.optDouble("ms", 300));
            } else if ("long".equals(type)) {
                duration = (long) Math.max(600, cmd.optDouble("ms", 800));
            } else {
                duration = 40;
            }
            GestureDescription.Builder b = new GestureDescription.Builder();
            b.addStroke(new GestureDescription.StrokeDescription(path, 0, duration));
            s.dispatchGesture(b.build(), null, null);
        } catch (Throwable ignored) {}
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** G5：每个手势已处理到的最大序号，用来拒绝重复/过期的 MOVE。 */
    private String seqGestureId = null;
    private int seqLast = -1;
    /** G5：已有 pump 排队时不再重复提交（MOVE 风暴下这是主要开销）。 */
    private final java.util.concurrent.atomic.AtomicBoolean pumpScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 收到 touchDown/touchMove/touchUp/touchCancel。appSpace=true 表示整屏坐标。 */
    private void handleLive(JSONObject cmd, boolean appSpace) {
        refreshMetricsIfStale();
        String type = cmd.optString("type", "");
        String id = cmd.optString("gestureId", "");
        if (id.isEmpty()) return;
        // G5：服务端真正校验 sequence —— 重复和过期的 MOVE 直接丢弃。
        // DOWN 永远处理（新手势重置序号）；UP/CANCEL 不因序号被拒，避免手指卡住。
        int seq = cmd.optInt("sequence", -1);
        if ("touchDown".equals(type)) {
            seqGestureId = id;
            seqLast = seq;
        } else if (seq >= 0) {
            if (!id.equals(seqGestureId)) {
                // 旧手势的迟到消息：整个忽略
                if (!"touchUp".equals(type) && !"touchCancel".equals(type)) return;
            } else if (seq <= seqLast
                    && !"touchUp".equals(type) && !"touchCancel".equals(type)) {
                return;   // 重复或过期 MOVE
            }
            if (id.equals(seqGestureId)) seqLast = Math.max(seqLast, seq);
        }
        float nx = (float) cmd.optDouble("x", 0);
        float ny = (float) cmd.optDouble("y", 0);
        float x = clamp(areaLeft + nx * areaW, 1, areaW - 1);
        float y = clamp(areaTop + ny * areaH, 1, areaH - 1);
        long now = System.currentTimeMillis();

        main.removeCallbacks(safetyRelease);
        main.removeCallbacks(maxAgeRelease);

        boolean startDown = false;
        synchronized (lock) {
            if ("touchDown".equals(type)) {
                // 上一段（含首段）还在派发时不要覆盖状态，先请求释放，回调后再开始，保证 DOWN 不丢。
                if (live && busy) {
                    pendingDown = cmd;
                    pendingDownApp = appSpace;
                    forceEnd = true;
                    hasPending = false;
                    pendingUp = false;
                } else {
                    startDownLocked(cmd, id, x, y, now);
                    startDown = true;
                }
            } else if ("touchMove".equals(type)) {
                if (!live || (activeId != null && !activeId.equals(id))) return;
                pendingX = x;
                pendingY = y;
                hasPending = true;
                lastEventAt = now;
            } else if ("touchUp".equals(type)) {
                if (!live || (activeId != null && !activeId.equals(id))) return;
                pendingX = x;
                pendingY = y;
                hasPending = true;
                pendingUp = true;
                lastEventAt = now;
            } else if ("touchCancel".equals(type)) {
                pendingDown = null;
                endCurrentLocked("cancel");
                return;
            } else {
                return;
            }
        }

        if ("touchDown".equals(type) || startDown) {
            main.postDelayed(maxAgeRelease, MAX_GESTURE_MS);
        }
        main.postDelayed(safetyRelease, IDLE_RELEASE_MS);
        schedulePump();
    }

    /** G5：pump 去重——已有排队的 pump 就让它顺带处理最新状态，不再无脑提交。 */
    private void schedulePump() {
        if (!pumpScheduled.compareAndSet(false, true)) return;
        try {
            dispatcher.execute(() -> {
                pumpScheduled.set(false);
                pump();
            });
        } catch (Throwable t) {
            pumpScheduled.set(false);
        }
    }

    private void startDownLocked(JSONObject cmd, String id, float x, float y, long now) {
        activeId = id;
        live = true;
        first = true;
        stroke = null;
        busy = false;
        forceEnd = false;
        hasPending = true;
        pendingUp = false;
        pendingX = lastX = x;
        pendingY = lastY = y;
        gestureStartAt = lastEventAt = now;
        pendingDown = null;
    }

    private void endCurrentLocked(String why) {
        if (live && busy) {
            forceEnd = true;
            hasPending = false;
            pendingUp = false;
            return;
        }
        if (live && stroke != null && !busy) {
            dispatchReleaseLocked(why);
        }
        activeId = null;
        stroke = null;
        live = false;
        busy = false;
        first = false;
        forceEnd = false;
        hasPending = false;
        pendingUp = false;
        pendingDown = null;
        main.removeCallbacks(safetyRelease);
        main.removeCallbacks(maxAgeRelease);
    }

    /** 单线程里检查是否可以派发下一段。MOVE 在等待期间只保留最新坐标。 */
    private void pump() {
        float sx = 0, sy = 0, ex = 0, ey = 0;
        boolean up = false, begin = false;
        GestureDescription.StrokeDescription prev = null;
        synchronized (lock) {
            if (!live || busy) return;
            if (forceEnd) {
                busy = true;
                forceEnd = false;
                up = true;
                sx = lastX;
                sy = lastY;
                ex = lastX;
                ey = lastY;
                prev = stroke;
            } else {
                if (!hasPending || (stroke == null && !first)) return;
                sx = first ? pendingX : lastX;
                sy = first ? pendingY : lastY;
                ex = pendingX;
                ey = pendingY;
                up = pendingUp;
                begin = first;
                prev = first ? null : stroke;
                hasPending = false;
                pendingUp = false;
                first = false;
                busy = true;
            }
        }
        dispatchSegment(prev, sx, sy, ex, ey, begin, up);
    }

    private void dispatchSegment(GestureDescription.StrokeDescription prev,
                                 float sx, float sy, float ex, float ey,
                                 boolean begin, boolean up) {
        try {
            // 零长度路径某些系统不接受，补一个极小位移
            if (Math.abs(ex - sx) < 0.1f && Math.abs(ey - sy) < 0.1f) {
                ey = sy + (up ? 0.6f : 0.3f);
            }
            Path path = new Path();
            path.moveTo(sx, sy);
            path.lineTo(ex, ey);
            GestureDescription.StrokeDescription next;
            if (begin) {
                next = new GestureDescription.StrokeDescription(path, 0, SEGMENT_MS, true);
            } else {
                next = prev.continueStroke(path, 0, SEGMENT_MS, !up);
            }
            final GestureDescription.StrokeDescription seg = next;
            final float fx = ex, fy = ey;
            final boolean willContinue = !up;
            boolean ok = dispatchGesture(new GestureDescription.Builder().addStroke(seg).build(),
                    new GestureResultCallback() {
                        @Override public void onCompleted(GestureDescription d) {
                            onSegmentDone(seg, fx, fy, willContinue, true);
                        }
                        @Override public void onCancelled(GestureDescription d) {
                            onSegmentDone(seg, fx, fy, willContinue, false);
                        }
                    }, null);
            if (!ok) onSegmentDone(seg, fx, fy, willContinue, false);
        } catch (Throwable t) {
            synchronized (lock) {
                busy = false;
                activeId = null;
                stroke = null;
                live = false;
            }
        }
    }

    private void onSegmentDone(GestureDescription.StrokeDescription next,
                               float x, float y, boolean willContinue, boolean ok) {
        boolean again = false;
        JSONObject queuedDown = null;
        boolean queuedDownApp = false;
        synchronized (lock) {
            busy = false;
            if (!ok || !live) {
                activeId = null;
                stroke = null;
                live = false;
                forceEnd = false;
                hasPending = false;
                pendingUp = false;
                queuedDown = pendingDown;
                queuedDownApp = pendingDownApp;
                pendingDown = null;
            } else {
                stroke = next;
                lastX = x;
                lastY = y;
                if (!willContinue) {
                    activeId = null;
                    stroke = null;
                    live = false;
                    forceEnd = false;
                    hasPending = false;
                    pendingUp = false;
                    queuedDown = pendingDown;
                    queuedDownApp = pendingDownApp;
                    pendingDown = null;
                } else if (forceEnd) {
                    forceEnd = false;
                    hasPending = true;
                    pendingX = x;
                    pendingY = y;
                    pendingUp = true;
                    again = true;
                } else {
                    again = hasPending;
                }
            }
        }
        if (queuedDown != null) {
            final JSONObject d = queuedDown;
            final boolean app = queuedDownApp;
            dispatcher.execute(() -> handleLive(d, app));
            return;
        }
        if (again) schedulePump();
    }

    private void dispatchReleaseLocked(String why) {
        try {
            if (stroke == null) return;
            Path path = new Path();
            path.moveTo(lastX, lastY);
            path.lineTo(lastX, lastY + 0.6f);
            GestureDescription.StrokeDescription end =
                    stroke.continueStroke(path, 0, SEGMENT_MS, false);
            dispatchGesture(new GestureDescription.Builder().addStroke(end).build(), null, null);
        } catch (Throwable ignored) {
            // 状态已清，系统超时也会释放
        }
    }

    /** 断线、服务停止、超时都走这里，保证远端手指释放。 */
    public static void releaseAll(String why) {
        ControlService s = instance;
        if (s == null) return;
        synchronized (s.lock) {
            s.endCurrentLocked(why);
        }
    }

    private void enqueueRelease(String why) {
        dispatcher.execute(() -> {
            synchronized (lock) { endCurrentLocked(why); }
        });
    }
}
