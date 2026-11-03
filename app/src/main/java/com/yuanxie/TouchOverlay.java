package com.yuanxie;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.FrameLayout;

/**
 * 被帮助方屏幕上的一层「指示器」：
 *  - 协助者点了哪里，这里就闪一个圈，让被帮助的人知道发生了什么
 *  - 这层不吃触摸（FLAG_NOT_TOUCHABLE），不影响正常使用
 */
public class TouchOverlay {

    private static WindowManager wm;
    private static FrameLayout view;
    private static final Handler H = new Handler(Looper.getMainLooper());
    private static float dx = -1, dy = -1;
    private static boolean failed = false;   // 加不上就不再加了

    private static void ensure(Context ctx) {
        if (view != null || failed) return;
        Context app = ctx.getApplicationContext();
        wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);

        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        if (Build.VERSION.SDK_INT >= 26) flags |= WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Build.VERSION.SDK_INT >= 26
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
                flags,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;

        view = new DotView(app);
        try {
            wm.addView(view, lp);
        } catch (Throwable t) {
            view = null;
            failed = true;   // 没给悬浮窗权限就放弃，不再反复尝试
        }
    }

    public static void dot(Context ctx, double rx, double ry) {
        ensure(ctx);
        if (view == null) return;
        H.post(() -> {
            dx = (float) rx;
            dy = (float) ry;
            view.invalidate();
            H.removeCallbacks(clear);
            H.postDelayed(clear, 650);
        });
    }

    private static final Runnable clear = () -> {
        dx = -1; dy = -1;
        if (view != null) view.invalidate();
    };

    static class DotView extends FrameLayout {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);

        DotView(Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(6f);
            ring.setColor(0xFF1F6FEB);
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(0x551F6FEB);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (dx < 0) return;
            float x = dx * getWidth();
            float y = dy * getHeight();
            canvas.drawCircle(x, y, 34f, fill);
            canvas.drawCircle(x, y, 34f, ring);
        }
    }
}
