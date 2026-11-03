package com.yuanxie;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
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
