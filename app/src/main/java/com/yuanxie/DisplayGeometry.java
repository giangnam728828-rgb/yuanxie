package com.yuanxie;

/**
 * 纯 Java 的显示几何计算，方便脱离 Android Runtime 做单元测试。
 *
 * 视频容器永远铺满可用区域；这里只计算内容等比居中后的矩形，
 * 以及View坐标到远端屏幕归一化坐标的映射。
 *
 * v8（B）：TextureView 的显示矩阵也在这类纯计算里完成。
 * TextureView.setTransform() 的语义（Android 官方文档 + Camera2 示例）：
 *   - 矩阵作用于 SurfaceTexture 内容，不改变 View 的尺寸和位置
 *   - 方向是「View 坐标 → Buffer 坐标」：Camera2Basic 示例里写的是
 *     setRectToRect(viewRect, bufferRect, FILL)
 *   - 之前 v7 写反成 setRectToRect(bufferRect, viewRect)，内容会缩在
 *     左上角一部分而且触控也对不上 —— 这就是本次全屏修复的根因。
 */
public final class DisplayGeometry {

    public static final class Rect {
        public final float left;
        public final float top;
        public final float right;
        public final float bottom;

        public Rect(float left, float top, float right, float bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public float width() { return right - left; }
        public float height() { return bottom - top; }
    }

    /**
     * 纯 float[9] 矩阵。布局与 android.graphics.Matrix.setValues(float[]) 完全一致：
     * [scaleX, skewX, transX, skewY, scaleY, transY, persp0, persp1, persp2]
     * 只用纯 float 计算，单元测试在 JVM 上就能验证方向正确。
     */
    public static final class Mat9 {
        public final float[] v;
        Mat9(float scale, float transX, float transY) {
            v = new float[]{ scale, 0f, transX, 0f, scale, transY, 0f, 0f, 1f };
        }
        @Override public String toString() { return java.util.Arrays.toString(v); }
    }

    private DisplayGeometry() {}

    /** FIT_CENTER：保持内容宽高比，完整显示，不裁切、不拉伸。 */
    public static Rect fitCenter(float viewWidth, float viewHeight,
                                 float contentWidth, float contentHeight) {
        if (viewWidth <= 0 || viewHeight <= 0 || contentWidth <= 0 || contentHeight <= 0) {
            return new Rect(0f, 0f, 0f, 0f);
        }
        float scale = Math.min(viewWidth / contentWidth, viewHeight / contentHeight);
        float width = contentWidth * scale;
        float height = contentHeight * scale;
        float left = (viewWidth - width) * 0.5f;
        float top = (viewHeight - height) * 0.5f;
        return new Rect(left, top, left + width, top + height);
    }

    /**
     * 计算 TextureView.setTransform() 要用的矩阵（view → buffer）。
     *
     * 内容在 View 中的显示区域就是 {@link #fitCenter} 结果：
     *   buffer(x, y) 在屏幕上显示于 (offX + x*scale, offY + y*scale)
     * 所以 view→buffer 是：
     *   b = (v - off) / scale
     * 其中 scale = min(viewW/contentW, viewH/contentH)，off 为居中偏移。
     *
     * 这与 Camera2Basic 的 configureTransform 一致：
     * 矩阵方向是 View→Buffer（viewRect → bufferRect，ScaleToFit.FILL）。
     */
    public static Mat9 displayMatrix(float viewWidth, float viewHeight,
                                     float contentWidth, float contentHeight) {
        if (viewWidth <= 0 || viewHeight <= 0 || contentWidth <= 0 || contentHeight <= 0) {
            return new Mat9(1f, 0f, 0f);
        }
        float scale = Math.min(viewWidth / contentWidth, viewHeight / contentHeight);
        if (scale <= 0) return new Mat9(1f, 0f, 0f);
        Rect r = fitCenter(viewWidth, viewHeight, contentWidth, contentHeight);
        // view = scale*buffer + off  →  buffer = (view - off)/scale
        float inv = 1f / scale;
        return new Mat9(inv, -r.left * inv, -r.top * inv);
    }

    /** 显示矩阵与内容矩形必须互逆：buffer 角点经逆变换应正好落在内容矩形上。 */
    public static Mat9 invert(Mat9 m) {
        if (m == null) return new Mat9(1f, 0f, 0f);
        float s = m.v[0];
        if (s == 0f) return new Mat9(1f, 0f, 0f);
        // 正向 b = (v - off)/s → 逆向 v = s*b + off
        return new Mat9(1f / s, -m.v[2] / s, -m.v[5] / s);
    }

    /** 用矩阵（view→buffer）映射一个 View 坐标。 */
    public static float[] mapViewToBuffer(Mat9 m, float vx, float vy) {
        if (m == null) return null;
        return new float[]{ m.v[0] * vx + m.v[2], m.v[4] * vy + m.v[5] };
    }

    /** 用逆矩阵（buffer→view）映射一个 buffer 坐标，得到屏幕上的位置。 */
    public static float[] mapBufferToView(Mat9 m, float bx, float by) {
        return mapViewToBuffer(invert(m), bx, by);
    }

    /**
     * View坐标 → 远端屏幕0~1坐标。
     * clamp=false时黑色留边返回null；clamp=true用于已经按下的手势滑出内容边缘，
     * 把坐标限制在边缘，避免ACTION_UP落在黑边后远端手势无法结束。
     */
    public static float[] normalize(float x, float y, Rect content, boolean clamp) {
        if (content == null || content.width() <= 0 || content.height() <= 0) return null;
        if (!clamp && (x < content.left || x > content.right
                || y < content.top || y > content.bottom)) return null;
        float nx = (x - content.left) / content.width();
        float ny = (y - content.top) / content.height();
        nx = Math.max(0f, Math.min(1f, nx));
        ny = Math.max(0f, Math.min(1f, ny));
        return new float[]{nx, ny};
    }

    /** 容器必须与父布局同尺寸，不能随编码分辨率缩小。 */
    public static boolean isFullContainer(int childWidth, int childHeight,
                                          int parentWidth, int parentHeight) {
        return parentWidth > 0 && parentHeight > 0
                && childWidth == parentWidth && childHeight == parentHeight;
    }
}
