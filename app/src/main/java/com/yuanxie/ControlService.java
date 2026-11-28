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
 *
 * 坐标约定：协助方传 0~1 的比例，这里乘上本机真实分辨率和显示区域，
 * 这样不管两边屏幕比例差多少，点到的位置都对得上。
 */
public class ControlService extends AccessibilityService {

    private static ControlService instance;

    private int screenW, screenH;
    private int areaLeft, areaTop, areaW, areaH;

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        refreshMetrics();
    }

    private void refreshMetrics() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;

        // 无障碍服务拿到的可用区域（去掉状态栏/导航栏）
        try {
            android.view.WindowManager wm = (android.view.WindowManager) getSystemService(Context.WINDOW_SERVICE);
            android.graphics.Rect r = new android.graphics.Rect();
            wm.getDefaultDisplay().getRectSize(r);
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

    @Override public void onInterrupt() {}

    @Override public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    public static boolean isReady() { return instance != null; }

    // ============ P0-1：实时连续触控 ============
    //
    // Android AccessibilityService 的限制：一次 dispatchGesture 里的 StrokeDescription
    // path 是不可变的，continueStroke() 只能延长同一条 path 的执行时间，不能改变轨迹；
    // 而且下一段必须在上一段派发完成后进行。因此实现「跟随手指」的做法是：
    // 每个 touchMove 派发一个很短的小笔画（从上一点到最新点），
    // 用「待执行 MOVE 槽」把同一周期内的多个 MOVE 合并成最新一个，
    // 并在上一段的回调完成后再派发下一段 —— 这样远端画面能跟着手指走，
    // 又不会堆积无限事件。长笔画启动失败时回退到原有整段 swipe。

    private static final Handler GH = new Handler(Looper.getMainLooper());
    /** 每个小笔画的派发时长：短到能跟手，长到系统能识别为有效拖拽 */
    private static final long STROKE_MS = 40;
    /** 活动手势超时：对方异常退出后避免手指一直按在屏幕上 */
    private static final long GESTURE_TIMEOUT_MS = 6000;

    private static String activeId = null;
    private static int activeSeq = -1;
    private static float lastPx = 0f, lastPy = 0f;
    /** 待执行 MOVE 槽（只保留最新点） */
    private static float pendingPx = 0f, pendingPy = 0f;
    private static boolean hasPending = false;
    private static boolean dispatching = false;
    /** 连续笔画是否启动成功；失败则整段路径在 up 时用旧 swipe 回退 */
    private static boolean continuousOk = false;
    private static Path fallbackPath = null;
    private static float fallbackStartX = 0f, fallbackStartY = 0f;

    private static final Runnable gestureTimeout = new Runnable() {
        @Override public void run() {
            // 超时：安全结束当前远程按下状态
            if (activeId != null) {
                endGesture(true);
            }
        }
    };

    /**
     * 处理一次实时触控事件。由 ShareService 收到 touchDown/Move/Up/Cancel 后调用。
     *
     * @param phase  down / move / up / cancel
     * @param seq    同一手势内递增序号，旧序号直接拒绝
     * @param gid    手势唯一 id
     * @param nx     归一化 x（0~1）
     * @param ny     归一化 y（0~1）
     * @param screenSpace true=应用内部整屏坐标（原 tapScreen 行为），false=真实屏幕坐标
     */
    public static void onTouchEvent(String phase, int seq, String gid,
                                    float nx, float ny, boolean screenSpace) {
        ControlService s = instance;
        if (s == null) return;
        s.refreshMetrics();
        int rw = s.areaW, rh = s.areaH;
        float px = Math.max(1, Math.min(rw - 1, s.areaLeft + nx * rw));
        float py = Math.max(1, Math.min(rh - 1, s.areaTop + ny * rh));

        if ("down".equals(phase)) {
            // 新会话：先清掉上一个（对方可能没发 up 就断了）
            if (activeId != null) endGesture(true);
            activeId = gid;
            activeSeq = seq;
            continuousOk = false;
            dispatching = false;
            hasPending = false;
            fallbackPath = new Path();
            fallbackStartX = px; fallbackStartY = py;
            fallbackPath.moveTo(px, py);
            lastPx = px; lastPy = py;
            // 立刻派发一个「按下」小笔画，手指马上落到远端
            continuousOk = dispatchStroke(px, py, px, py, STROKE_MS);
            GH.removeCallbacks(gestureTimeout);
            GH.postDelayed(gestureTimeout, GESTURE_TIMEOUT_MS);
            return;
        }

        // 下面三个阶段必须属于当前手势，且序号递增
        if (activeId == null || (gid != null && !activeId.equals(gid))) return;
        if (seq <= activeSeq) return;          // 拒绝旧事件
        activeSeq = seq;
        GH.removeCallbacks(gestureTimeout);
        GH.postDelayed(gestureTimeout, GESTURE_TIMEOUT_MS);

        if ("move".equals(phase)) {
            if (fallbackPath != null) fallbackPath.lineTo(px, py);
            if (!continuousOk) return;         // 连续笔画没起来，只在 up 时整段回退
            // MOVE 合并：只保留最新坐标，绝不排队
            pendingPx = px; pendingPy = py;
            hasPending = true;
            pumpPending();
            return;
        }

        if ("up".equals(phase)) {
            if (!continuousOk) {
                // 兼容回退：整段路径当成一次 swipe 执行，保证点击/滑动不失效
                if (fallbackPath != null) {
                    GestureDescription.Builder b = new GestureDescription.Builder();
                    b.addStroke(new GestureDescription.StrokeDescription(
                            fallbackPath, 0, Math.max(120, STROKE_MS * 3)));
                    s.dispatchGesture(b.build(), null, GH);
                }
            } else if (hasPending) {
                // UP 不能被普通 MOVE 丢弃：确保最后一个有效位置派发出去
                pendingPx = px; pendingPy = py;
                hasPending = true;
                pumpPending();
            }
            endGesture(false);
            return;
        }

        if ("cancel".equals(phase)) {
            endGesture(true);
        }
    }

    /** 在上一段完成后派发待执行 MOVE（合并后的最新点）。 */
    private static void pumpPending() {
        if (dispatching || !hasPending || !continuousOk) return;
        float tx = pendingPx, ty = pendingPy;
        hasPending = false;
        dispatching = true;
        boolean ok = dispatchStroke(lastPx, lastPy, tx, ty, STROKE_MS,
                new android.accessibilityservice.AccessibilityService.GestureResultCallback() {
                    @Override public void onCompleted(GestureDescription gd) {
                        dispatching = false;
                        lastPx = tx; lastPy = ty;
                        // 上一段完成，立即接续下一段最新 MOVE
                        pumpPending();
                    }
                    @Override public void onCancelled(GestureDescription gd) {
                        dispatching = false;
                        continuousOk = false;   // 失败：后续在 up 时整段回退
                    }
                });
        if (!ok) {
            dispatching = false;
            continuousOk = false;
        }
    }

    private static boolean dispatchStroke(float x1, float y1, float x2, float y2, long ms) {
        return dispatchStroke(x1, y1, x2, y2, ms, null);
    }

    private static boolean dispatchStroke(float x1, float y1, float x2, float y2, long ms,
                                          android.accessibilityservice.AccessibilityService.GestureResultCallback cb) {
        ControlService s = instance;
        if (s == null) return false;
        Path p = new Path();
        p.moveTo(x1, y1);
        if (x1 != x2 || y1 != y2) p.lineTo(x2, y2);
        GestureDescription.Builder b = new GestureDescription.Builder();
        b.addStroke(new GestureDescription.StrokeDescription(p, 0, ms, true));
        try {
            return s.dispatchGesture(b.build(), cb, GH);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 安全结束手势：清掉所有状态，避免手指卡住。 */
    private static void endGesture(boolean cancelled) {
        GH.removeCallbacks(gestureTimeout);
        activeId = null;
        activeSeq = -1;
        hasPending = false;
        dispatching = false;
        continuousOk = false;
        fallbackPath = null;
    }

    /** 连接断开时调用，释放远端按下状态。 */
    public static void releaseGesture() { endGesture(true); }

    /**
     * App 内部画面（用户自己作为被帮助方看协助者操作自己 App 时的场景）
     * 坐标已经是整屏比例，直接换算。
     */
    public static void runScreenSpace(Context ctx, JSONObject cmd, boolean swipe) {
        ControlService s = instance;
        if (s == null) return;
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

    /** 全局返回 */
    public static void pressBack() {
        ControlService s = instance;
        if (s != null) s.performGlobalAction(GLOBAL_ACTION_BACK);
    }

    /** 帮助方发来的动作：tap / swipe / long */
    public static void run(Context ctx, JSONObject cmd) {
        ControlService s = instance;
        if (s == null) return;
        s.refreshMetrics();

        try {
            String type = cmd.optString("type", "tap");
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
}
