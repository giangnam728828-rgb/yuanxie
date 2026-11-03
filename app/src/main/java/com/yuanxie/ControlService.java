package com.yuanxie;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
import android.view.accessibility.AccessibilityEvent;

import org.json.JSONObject;

/**
 * 被协助方：用无障碍服务把协助者的点击/滑动注入到自己的屏幕。
 * 只有对方主动开启这个权限，协助者才能操作。
 */
public class ControlService extends AccessibilityService {

    private static ControlService instance;
    private float phoneW, phoneH;

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        phoneW = dm.widthPixels;
        phoneH = dm.heightPixels;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {}

    @Override public void onInterrupt() {}

    @Override public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    public static boolean isReady() { return instance != null; }

    /**
     * cmd 里包含：
     *   type: tap / swipe
     *   x,y: 在共享画面上的坐标（0~1 的比例）
     *   以及 w,h: 共享画面的宽高
     */
    public static void run(Context ctx, JSONObject cmd) {
        ControlService s = instance;
        if (s == null) return;
        try {
            String type = cmd.optString("type");
            float rx = (float) cmd.optDouble("x");
            float ry = (float) cmd.optDouble("y");
            // 归一化坐标 -> 手机真实坐标
            float px = Math.max(0, Math.min(s.phoneW - 1, rx * s.phoneW));
            float py = Math.max(0, Math.min(s.phoneH - 1, ry * s.phoneH));

            Path p = new Path();
            p.moveTo(px, py);

            long dur;
            if ("swipe".equals(type)) {
                float rx2 = (float) cmd.optDouble("x2", rx);
                float ry2 = (float) cmd.optDouble("y2", ry);
                p.lineTo(rx2 * s.phoneW, ry2 * s.phoneH);
                dur = (long) cmd.optDouble("ms", 250);
            } else {
                dur = 40;
            }

            GestureDescription g = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(p, 0, Math.max(20, dur)))
                    .build();
            s.dispatchGesture(g, null, null);
        } catch (Exception ignored) {
        }
    }
}
