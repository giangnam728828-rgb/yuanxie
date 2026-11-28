package com.yuanxie;

/**
 * 纯 Java 的显示几何计算，方便脱离 Android Runtime 做单元测试。
 *
 * 视频容器永远铺满可用区域；这里只计算内容等比居中后的矩形，
 * 以及View坐标到远端屏幕归一化坐标的映射。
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
