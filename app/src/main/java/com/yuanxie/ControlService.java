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

    /**
     * v9 F4：触控准入统一由 TouchGate 负责（生产逻辑本身，不是只测独立类）。
     * 原来的 seqGestureId/seqLast 校验散在 handleLive 里，且 CANCEL 分支
     * 没有 activeId 检查 —— 旧手势的迟到 CANCEL 能直接掐断新手势。
     * 现在同一套规则既跑生产路径，也跑 JVM 单测（TouchGateTest）。
     */
    private final TouchGate gate = new TouchGate();
    /** 当前待派发段的序号（pump 取走时记下，派发完成时用来发 COMPLETED）。 */
    private int pendingSeq = -1;
    private String segmentGestureId = "";
    private int segmentSeq = -1;
    /** v11 B1：最近一次被采样确认的 MOVE 序号（用于在派发前发 SUPERSEDED）。 */
    private int lastSampledMoveSeq = -1;
    /** MOVE 采样确认计数（无序号的旧客户端用它节流）。 */
    private int moveAckCounter = 0;

    /** v9 F：touchAck 发送口（ShareService 在启动时注入，走当前路径 P0 发回）。 */
    public interface TouchAckSender {
        void send(String gestureId, int seq, String stage, String reason);
    }

    private static volatile TouchAckSender ackSender;
    private static final java.util.concurrent.atomic.AtomicLong touchAccepted =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong touchRejected =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong touchCompleted =
            new java.util.concurrent.atomic.AtomicLong();
    private static volatile String lastAckGestureId = "";
    private static volatile int lastAckSeq = -1;
    /** v10 P3-2：Android 手势派发耗时与结果统计（诊断面板用）。 */
    private static final java.util.concurrent.atomic.AtomicLong dispatchAttempts =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong dispatchOk =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong dispatchFail =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong dispatchCompletedCb =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong dispatchCancelledCb =
            new java.util.concurrent.atomic.AtomicLong();
    /** v11 B：中间段派发成功（对应 APPLIED 确认）的计数。 */
    private static final java.util.concurrent.atomic.AtomicLong touchApplied =
            new java.util.concurrent.atomic.AtomicLong();
    /** v11 B1：MOVE 在派发前被更新的 MOVE 替换（SUPERSEDED）的计数。 */
    private static final java.util.concurrent.atomic.AtomicLong touchSuperseded =
            new java.util.concurrent.atomic.AtomicLong();
    /** v11 B2：段令牌 —— 防止旧段回调写新手势的 ACK。 */
    private long dispatchToken = 0;
    private static final java.util.ArrayDeque<Long> dispatchMsSamples = new java.util.ArrayDeque<>();
    private static volatile long lastDispatchMs = -1;
    private static volatile long maxDispatchMs = -1;
    /** 当前待派发段的派发开始时刻（单调时钟，纳秒；dispatcher 线程写，回调线程读）。 */
    private volatile long segmentStartNs = -1;

    public static void setTouchAckSender(TouchAckSender s) { ackSender = s; }
    public static long touchAcceptedCount() { return touchAccepted.get(); }
    public static long touchRejectedCount() { return touchRejected.get(); }
    public static long touchCompletedCount() { return touchCompleted.get(); }
    /** v11 B：中间段派发成功（对应 APPLIED 确认）的累计次数。 */
    public static long touchAppliedCount() { return touchApplied.get(); }
    /** v11 B：被更新的 MOVE 替换（SUPERSEDED）的累计次数。 */
    public static long touchSupersededCount() {
        return touchSuperseded.get();
    }
    public static String lastTouchGestureId() { return lastAckGestureId; }
    public static int lastTouchSeq() { return lastAckSeq; }
    public static long dispatchAttemptCount() { return dispatchAttempts.get(); }
    public static long dispatchOkCount() { return dispatchOk.get(); }
    public static long dispatchFailCount() { return dispatchFail.get(); }
    public static long dispatchCompletedCount() { return dispatchCompletedCb.get(); }
    public static long dispatchCancelledCount() { return dispatchCancelledCb.get(); }
    public static long lastDispatchMs() { return lastDispatchMs; }
    public static long maxDispatchMs() { return maxDispatchMs; }

    private static long dispatchPercentile(double p) {
        synchronized (dispatchMsSamples) {
            if (dispatchMsSamples.isEmpty()) return -1;
            java.util.ArrayList<Long> sorted = new java.util.ArrayList<>(dispatchMsSamples);
            java.util.Collections.sort(sorted);
            int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
            if (idx < 0) idx = 0;
            if (idx >= sorted.size()) idx = sorted.size() - 1;
            return sorted.get(idx);
        }
    }

    public static long p50DispatchMs() { return dispatchPercentile(50); }
    public static long p95DispatchMs() { return dispatchPercentile(95); }

    private static void noteDispatchResult(boolean ok, long ms) {
        if (ok) dispatchOk.incrementAndGet();
        else dispatchFail.incrementAndGet();
        if (ms < 0) ms = 0;
        lastDispatchMs = ms;
        if (ms > maxDispatchMs) maxDispatchMs = ms;
        synchronized (dispatchMsSamples) {
            dispatchMsSamples.addLast(ms);
            while (dispatchMsSamples.size() > 100) dispatchMsSamples.pollFirst();
        }
    }

    private static void sendAck(String id, int seq, String stage, String reason) {
        if (id != null) { lastAckGestureId = id; lastAckSeq = seq; }
        TouchAckSender sender = ackSender;
        if (sender == null) return;
        try { sender.send(id, seq, stage, reason); } catch (Throwable ignored) {}
    }

    /** 这条消息是否值得回确认：DOWN/UP/CANCEL 全回，MOVE 只回采样点（F2）。 */
    private boolean shouldAck(String type, int seq) {
        if ("touchDown".equals(type) || "touchUp".equals(type) || "touchCancel".equals(type)) return true;
        if (!"touchMove".equals(type)) return false;
        if (seq >= 0) return seq % 5 == 0;
        return (++moveAckCounter % 5) == 0;
    }
    /** G5：已有 pump 排队时不再重复提交（MOVE 风暴下这是主要开销）。 */
    private final java.util.concurrent.atomic.AtomicBoolean pumpScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 收到 touchDown/touchMove/touchUp/touchCancel。appSpace=true 表示整屏坐标。 */
    private void handleLive(JSONObject cmd, boolean appSpace) {
        refreshMetricsIfStale();
        String type = cmd.optString("type", "");
        String id = cmd.optString("gestureId", "");
        if (id.isEmpty()) return;
        int seq = cmd.optInt("sequence", -1);
        boolean ack = shouldAck(type, seq);
        // v9 F1：先回 RECEIVED（收到），再由 TouchGate 决定 ACCEPTED/REJECTED。
        if (ack) sendAck(id, seq, TouchAckTracker.STAGE_RECEIVED, "");
        // v9 F4：准入规则统一走 TouchGate（生产逻辑本身）。旧手势迟到
        // MOVE/CANCEL、重复序号一律拒绝；新 DOWN 重置；只有当前手势的
        // UP/CANCEL 能释放（TouchGate 内已清身份）。
        float nx = (float) cmd.optDouble("x", 0);
        float ny = (float) cmd.optDouble("y", 0);
        float x = clamp(areaLeft + nx * areaW, 1, areaW - 1);
        float y = clamp(areaTop + ny * areaH, 1, areaH - 1);
        long now = System.currentTimeMillis();

        main.removeCallbacks(safetyRelease);
        main.removeCallbacks(maxAgeRelease);

        boolean startDown = false;
        boolean cancelEndedNow = false;
        boolean handledCancel = false;
        // v10 P3-1：ACCEPTED 必须在真实状态校验通过、状态更新成功后才发。
        // 以前 gate 通过就发 ACCEPTED，但后面的 activeId/live 校验失败时
        // 仍会提前 return —— 对方以为已准入，实际上根本没进派发流程。
        boolean stateOk = false;
        synchronized (lock) {
            // v11 B3：TouchGate.accept 与 activeId/live 等状态更新在同一把
            // 锁里执行 —— 网络回调线程 A 接受 DOWN 与线程 B 接受旧 MOVE
            // 不可能交错，旧 CANCEL 也不可能覆盖新手势。
            if (!gate.accept(type, id, seq)) {
                touchRejected.incrementAndGet();
                if (ack) sendAck(id, seq, TouchAckTracker.STAGE_REJECTED,
                        "stale gesture or duplicate sequence");
                return;
            }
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
                pendingSeq = seq;
                stateOk = true;
            } else if ("touchMove".equals(type)) {
                if (live && (activeId == null || activeId.equals(id))) {
                    // v11 B1：被采样确认的 MOVE 若在派发前被更新的 MOVE 替换，
                    // 必须记 SUPERSEDED —— 不能让它一直等 COMPLETED。
                    if (ack && lastSampledMoveSeq >= 0 && seq > lastSampledMoveSeq) {
                        sendAck(id, lastSampledMoveSeq, TouchAckTracker.STAGE_SUPERSEDED,
                                "replaced by newer move before dispatch");
                    }
                    if (ack) lastSampledMoveSeq = seq;
                    pendingX = x;
                    pendingY = y;
                    hasPending = true;
                    pendingSeq = seq;
                    lastEventAt = now;
                    stateOk = true;
                }
            } else if ("touchUp".equals(type)) {
                lastSampledMoveSeq = -1;
                if (live && (activeId == null || activeId.equals(id))) {
                    pendingX = x;
                    pendingY = y;
                    hasPending = true;
                    pendingUp = true;
                    pendingSeq = seq;
                    lastEventAt = now;
                    stateOk = true;
                }
            } else if ("touchCancel".equals(type)) {
                // v9 F3：只有当前手势的 CANCEL 才能释放。gate 已保证 id 是当前手势，
                // 这里再按 activeId 复核一次；busy 时手势尚未真正结束，
                // COMPLETED 由派发回调发，不在这里抢发。
                if (live && (activeId == null || activeId.equals(id))) {
                    cancelEndedNow = !busy;
                    pendingDown = null;
                    endCurrentLocked("cancel");
                    handledCancel = true;
                    stateOk = true;
                }
            }
        }
        if (!stateOk) {
            // 状态校验没通过：这条消息没有进入派发流程，诚实地回 REJECTED，
            // 而不是之前那样已经发过 ACCEPTED 再悄悄丢掉。
            touchRejected.incrementAndGet();
            if (ack) sendAck(id, seq, TouchAckTracker.STAGE_REJECTED, "gesture not active");
            return;
        }
        touchAccepted.incrementAndGet();
        if (ack) sendAck(id, seq, TouchAckTracker.STAGE_ACCEPTED, "");
        if (handledCancel) {
            if (cancelEndedNow) {
                touchCompleted.incrementAndGet();
                sendAck(id, seq, TouchAckTracker.STAGE_COMPLETED, "");
            }
            return;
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
        lastSampledMoveSeq = -1;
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
        // 手势真正结束：TouchGate 也复位，重连/超时后旧 gestureId 不得恢复。
        gate.reset();
        activeId = null;
        stroke = null;
        live = false;
        busy = false;
        first = false;
        forceEnd = false;
        hasPending = false;
        pendingUp = false;
        pendingDown = null;
        lastSampledMoveSeq = -1;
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
            segmentGestureId = activeId == null ? "" : activeId;
            segmentSeq = pendingSeq;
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
        String id = segmentGestureId;
        int seq = segmentSeq;
        // v11 B2：段令牌 —— 派发开始、返回、回调完成三处共用同一个令牌；
        // 迟到的旧段回调（手势已换新）不能往新 gestureId 的状态上写 ACK。
        final long token = ++dispatchToken;
        final boolean lastSegment = up;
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
            segmentStartNs = System.nanoTime();
            dispatchAttempts.incrementAndGet();
            boolean ok = dispatchGesture(new GestureDescription.Builder().addStroke(seg).build(),
                    new GestureResultCallback() {
                        @Override public void onCompleted(GestureDescription d) {
                            if (token != dispatchToken) return; // 旧段的迟到回调
                            dispatchCompletedCb.incrementAndGet();
                            onSegmentDone(seg, fx, fy, willContinue, true, token, lastSegment, null);
                        }
                        @Override public void onCancelled(GestureDescription d) {
                            if (token != dispatchToken) return; // 旧段的迟到回调
                            dispatchCancelledCb.incrementAndGet();
                            // v11 B2：onCancelled 记录失败原因，与派发拒绝区分。
                            onSegmentDone(seg, fx, fy, willContinue, false, token, lastSegment,
                                    "dispatch cancelled by system");
                        }
                    }, null);
            if (!ok) {
                // v11 B2：dispatchGesture 返回 false = 系统拒绝派发，
                // 必须回 REJECTED，不能静默丢失让协助端永远等 COMPLETED。
                onSegmentDone(seg, fx, fy, willContinue, false, token, lastSegment,
                        "dispatch rejected by system");
            }
        } catch (Throwable t) {
            // v11 B2：同步异常（构造 StrokeDescription、派发提交等）也要
            // 回 REJECTED 并计数，不能只清本地状态让对端干等。
            noteDispatchResult(false, -1);
            touchRejected.incrementAndGet();
            sendAck(id, seq, TouchAckTracker.STAGE_REJECTED, "dispatch sync exception");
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
        onSegmentDone(next, x, y, willContinue, ok, -1, false, null);
    }

    private void onSegmentDone(GestureDescription.StrokeDescription next,
                               float x, float y, boolean willContinue, boolean ok,
                               long token, boolean lastSegment, String failReason) {
        // v11 B2：旧段的迟到回调不能清除新 gestureId 的状态 —— 令牌不匹配直接忽略。
        if (token > 0 && token != dispatchToken) return;
        // v10 P3-2：记录本次派发从提交到回调的耗时与结果（p50/p95 进诊断面板）。
        long startNs = segmentStartNs;
        if (startNs > 0) {
            noteDispatchResult(ok, (System.nanoTime() - startNs) / 1_000_000L);
            segmentStartNs = -1;
        } else {
            noteDispatchResult(ok, -1);
        }
        // v9 F：手势派发完成（最后一段）才发 COMPLETED；派发失败发 REJECTED；
        // 中间段派发成功 = 该位置更新已进 Android 手势派发回调，记 APPLIED。
        // 段的 gestureId/seq 是 pump 取段时记下的，不用事后猜。
        String doneId = segmentGestureId;
        int doneSeq = segmentSeq;
        if (doneId != null && !doneId.isEmpty()) {
            if (!ok) {
                touchRejected.incrementAndGet();
                sendAck(doneId, doneSeq, TouchAckTracker.STAGE_REJECTED,
                        failReason == null ? "dispatch failed" : failReason);
            } else if (lastSegment) {
                touchCompleted.incrementAndGet();
                sendAck(doneId, doneSeq, TouchAckTracker.STAGE_GESTURE_COMPLETED, "");
            } else {
                // 中间段派发成功：位置更新已进回调（等价于 APPLIED）。
                touchApplied.incrementAndGet();
                sendAck(doneId, doneSeq, TouchAckTracker.STAGE_APPLIED, "");
            }
        }
        boolean again = false;
        JSONObject queuedDown = null;
        boolean queuedDownApp = false;
        synchronized (lock) {
            busy = false;
            if (!ok || !live) {
                gate.reset();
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
