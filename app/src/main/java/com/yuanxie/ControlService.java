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

/**
 * 被帮助方：把协助者的点击/滑动注入到自己屏幕。
 * 实时触控用 continueStroke 串成一条手势；tap/long/swipe 仍走旧协议。
 */
public class ControlService extends AccessibilityService {

    private static ControlService instance;

    private int screenW, screenH;
    private int areaLeft, areaTop, areaW, areaH;

    private final Object gestureLock = new Object();
    private GestureDescription.StrokeDescription stroke;
    private boolean strokeBusy;
    private boolean strokeLive;
    private float lastX, lastY;
    private float pendingX, pendingY;
    private boolean hasPendingMove;
    private boolean pendingUp;
    private String activeGesture;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable safetyRelease = () -> finishStroke(true);

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        refreshMetrics();
    }

    private void refreshMetrics() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;
        try {
            android.view.WindowManager wm = (android.view.WindowManager) getSystemService(Context.WINDOW_SERVICE);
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
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {}

    @Override public void onInterrupt() { finishStroke(true); }

    @Override public void onDestroy() {
        finishStroke(true);
        instance = null;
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
            float px = s.areaLeft + nx * s.areaW;
            float py = s.areaTop + ny * s.areaH;
            px = Math.max(1, Math.min(s.areaW - 1, px));
            py = Math.max(1, Math.min(s.areaH - 1, py));
            Path path = new Path();
            path.moveTo(px, py);
            long duration;
            if ("swipe".equals(type)) {
                float nx2 = (float) cmd.optDouble("x2", nx);
                float ny2 = (float) cmd.optDouble("y2", ny);
                float px2 = Math.max(1, Math.min(s.areaW - 1, s.areaLeft + nx2 * s.areaW));
                float py2 = Math.max(1, Math.min(s.areaH - 1, s.areaTop + ny2 * s.areaH));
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

    private void handleLive(JSONObject cmd, boolean fullScreen) {
        refreshMetrics();
        String type = cmd.optString("type", "");
        String gid = cmd.optString("gestureId", "");
        float nx = (float) cmd.optDouble("x", 0);
        float ny = (float) cmd.optDouble("y", 0);
        int rw = fullScreen ? areaW : areaW;
        int rh = fullScreen ? areaH : areaH;
        float x = clamp(areaLeft + nx * rw, 1, areaW - 1);
        float y = clamp(areaTop + ny * rh, 1, areaH - 1);
        main.removeCallbacks(safetyRelease);
        if ("touchDown".equals(type)) {
            finishStroke(true);
            activeGesture = gid;
            beginStroke(x, y);
        } else if ("touchMove".equals(type)) {
            if (activeGesture != null && gid.length() > 0 && !activeGesture.equals(gid)) return;
            queueMove(x, y);
        } else if ("touchUp".equals(type)) {
            if (activeGesture != null && gid.length() > 0 && !activeGesture.equals(gid)) return;
            queueUp(x, y);
        } else if ("touchCancel".equals(type)) {
            finishStroke(true);
        }
        main.postDelayed(safetyRelease, 800);
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private void beginStroke(float x, float y) {
        synchronized (gestureLock) {
            lastX = x;
            lastY = y;
            strokeLive = true;
            pendingUp = false;
            hasPendingMove = false;
        }
        dispatchSegment(null, x, y, true);
    }

    private void queueMove(float x, float y) {
        boolean start;
        synchronized (gestureLock) {
            if (!strokeLive) return;
            pendingX = x;
            pendingY = y;
            hasPendingMove = true;
            start = !strokeBusy && stroke != null;
        }
        if (start) pump();
    }

    private void queueUp(float x, float y) {
        boolean start;
        synchronized (gestureLock) {
            pendingX = x;
            pendingY = y;
            pendingUp = true;
            hasPendingMove = true;
            start = strokeLive && !strokeBusy && stroke != null;
            if (!strokeLive) return;
        }
        if (start) pump();
    }

    private void pump() {
        float x, y;
        boolean cont;
        GestureDescription.StrokeDescription prev;
        synchronized (gestureLock) {
            if (!strokeLive || strokeBusy || stroke == null || !hasPendingMove) return;
            x = pendingX;
            y = pendingY;
            hasPendingMove = false;
            cont = !pendingUp;
            if (pendingUp) pendingUp = false;
            prev = stroke;
            strokeBusy = true;
        }
        if (Math.hypot(x - lastX, y - lastY) < 1f) {
            x = lastX;
            y = lastY + (cont ? 0f : 0.5f);
        }
        dispatchSegment(prev, x, y, cont);
    }

    private void dispatchSegment(GestureDescription.StrokeDescription prev, float x, float y, boolean willContinue) {
        try {
            Path path = new Path();
            float sx = prev == null ? x : lastX;
            float sy = prev == null ? y : lastY;
            path.moveTo(sx, sy);
            if (prev != null) path.lineTo(x, y);
            GestureDescription.StrokeDescription next = prev == null
                    ? new GestureDescription.StrokeDescription(path, 0, 20, willContinue)
                    : prev.continueStroke(path, 0, 20, willContinue);
            GestureDescription.Builder b = new GestureDescription.Builder();
            b.addStroke(next);
            boolean ok = dispatchGesture(b.build(), new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription gestureDescription) {
                    onSegmentDone(next, x, y, willContinue, true);
                }
                @Override public void onCancelled(GestureDescription gestureDescription) {
                    onSegmentDone(next, x, y, willContinue, false);
                }
            }, null);
            if (!ok) onSegmentDone(next, x, y, willContinue, false);
        } catch (Throwable t) {
            finishStroke(true);
        }
    }

    private void onSegmentDone(GestureDescription.StrokeDescription next, float x, float y,
                               boolean willContinue, boolean ok) {
        boolean again = false;
        synchronized (gestureLock) {
            strokeBusy = false;
            if (!ok || !strokeLive) {
                stroke = null;
                strokeLive = false;
                activeGesture = null;
                return;
            }
            stroke = next;
            lastX = x;
            lastY = y;
            if (!willContinue) {
                stroke = null;
                strokeLive = false;
                activeGesture = null;
                return;
            }
            again = hasPendingMove;
        }
        if (again) pump();
    }

    private void finishStroke(boolean force) {
        main.removeCallbacks(safetyRelease);
        synchronized (gestureLock) {
            if (!strokeLive && stroke == null) return;
            if (strokeBusy && !force) return;
            stroke = null;
            strokeLive = false;
            strokeBusy = false;
            hasPendingMove = false;
            pendingUp = false;
            activeGesture = null;
        }
    }
}
