package com.yuanxie;

import org.junit.Test;

import static org.junit.Assert.*;

public class DisplayGeometryTest {

    @Test public void fitCenterPortraitKeepsAspectAndCenters() {
        DisplayGeometry.Rect r = DisplayGeometry.fitCenter(1080f, 2400f, 720f, 1600f);
        assertEquals(0f, r.left, 0.001f);
        assertEquals(0f, r.top, 0.001f);
        assertEquals(1080f, r.right, 0.001f);
        assertEquals(2400f, r.bottom, 0.001f);
    }

    @Test public void fitCenterLandscapeAddsEqualBlackBars() {
        DisplayGeometry.Rect r = DisplayGeometry.fitCenter(2400f, 1080f, 1600f, 720f);
        assertEquals(0f, r.left, 0.001f);
        assertEquals(0f, r.top, 0.001f);
        assertEquals(2400f, r.right, 0.001f);
        assertEquals(1080f, r.bottom, 0.001f);
    }

    @Test public void fitCenterDoesNotStretchWhenContainerIsWide() {
        DisplayGeometry.Rect r = DisplayGeometry.fitCenter(2000f, 1000f, 1000f, 1000f);
        assertEquals(500f, r.left, 0.001f);
        assertEquals(0f, r.top, 0.001f);
        assertEquals(1500f, r.right, 0.001f);
        assertEquals(1000f, r.bottom, 0.001f);
    }

    @Test public void blackBorderRejectsTouchButActiveGestureCanClamp() {
        DisplayGeometry.Rect r = DisplayGeometry.fitCenter(2000f, 1000f, 1000f, 1000f);
        assertNull(DisplayGeometry.normalize(100f, 500f, r, false));
        assertArrayEquals(new float[]{0f, 0.5f},
                DisplayGeometry.normalize(100f, 500f, r, true), 0.001f);
    }

    @Test public void contentTouchMapsToRemoteScreen() {
        DisplayGeometry.Rect r = new DisplayGeometry.Rect(100f, 50f, 1100f, 2050f);
        assertArrayEquals(new float[]{0.5f, 0.5f},
                DisplayGeometry.normalize(600f, 1050f, r, false), 0.001f);
    }

    @Test public void containerMustMatchParentExactly() {
        assertTrue(DisplayGeometry.isFullContainer(1080, 2400, 1080, 2400));
        assertFalse(DisplayGeometry.isFullContainer(720, 1600, 1080, 2400));
    }

    // ---------- B4：TextureView 矩阵的真实映射验证 ----------

    /** 矩阵方向必须是 View→Buffer：内容中心映射到 buffer 中心。 */
    @Test public void matrixMapsViewCenterToBufferCenter() {
        DisplayGeometry.Mat9 m = DisplayGeometry.displayMatrix(1080f, 2400f, 720f, 1600f);
        DisplayGeometry.Rect r = DisplayGeometry.fitCenter(1080f, 2400f, 720f, 1600f);
        float[] center = DisplayGeometry.mapViewToBuffer(m,
                r.left + r.width() / 2f, r.top + r.height() / 2f);
        assertEquals(360f, center[0], 0.01f);
        assertEquals(800f, center[1], 0.01f);
    }

    /** 竖屏：buffer 的四个角经逆矩阵必须正好落在内容矩形上（画面铺满显示区）。 */
    @Test public void bufferCornersMapToContentRectPortrait() {
        float vw = 1080f, vh = 2400f, cw = 720f, ch = 1600f;
        DisplayGeometry.Mat9 m = DisplayGeometry.displayMatrix(vw, vh, cw, ch);
        DisplayGeometry.Rect r = DisplayGeometry.fitCenter(vw, vh, cw, ch);
        float[][] corners = {{0f, 0f}, {cw, 0f}, {0f, ch}, {cw, ch}};
        float[][] expect = {{r.left, r.top}, {r.right, r.top},
                            {r.left, r.bottom}, {r.right, r.bottom}};
        for (int i = 0; i < 4; i++) {
            float[] p = DisplayGeometry.mapBufferToView(m, corners[i][0], corners[i][1]);
            assertEquals("角点 " + i + " 的 x", expect[i][0], p[0], 0.01f);
            assertEquals("角点 " + i + " 的 y", expect[i][1], p[1], 0.01f);
        }
        // 竖屏 720x1600 内容铺满 1080x2400 容器
        assertEquals(0f, r.left, 0.01f);
        assertEquals(0f, r.top, 0.01f);
        assertEquals(vw, r.right, 0.01f);
        assertEquals(vh, r.bottom, 0.01f);
    }

    /** 横屏：内容居中，两侧黑边相等，触控坐标与显示区域一致。 */
    @Test public void bufferCornersMapToContentRectLandscape() {
        float vw = 2400f, vh = 1080f, cw = 320f, ch = 720f;
        DisplayGeometry.Mat9 m = DisplayGeometry.displayMatrix(vw, vh, cw, ch);
        DisplayGeometry.Rect r = DisplayGeometry.fitCenter(vw, vh, cw, ch);
        float[] tl = DisplayGeometry.mapBufferToView(m, 0f, 0f);
        float[] br = DisplayGeometry.mapBufferToView(m, cw, ch);
        assertEquals(r.left, tl[0], 0.01f);
        assertEquals(r.top, tl[1], 0.01f);
        assertEquals(r.right, br[0], 0.01f);
        assertEquals(r.bottom, br[1], 0.01f);
        // 320x720 内容在 2400x1080 里等比缩放到 480x1080，左右各留 960 黑边
        assertEquals(960f, r.left, 0.01f);
        assertEquals(1440f, r.right, 0.01f);
        assertEquals(0f, r.top, 0.01f);
        assertEquals(1080f, r.bottom, 0.01f);
        // 触控映射与显示矩形一致：内容中心 → 0.5/0.5
        assertArrayEquals(new float[]{0.5f, 0.5f},
                DisplayGeometry.normalize((r.left + r.right) / 2f, (r.top + r.bottom) / 2f,
                        r, false), 0.001f);
    }

    /** 宽窗容器：内容上下铺满、左右留黑边。 */
    @Test public void matrixCentersContentInWideContainer() {
        float vw = 2000f, vh = 1000f, cw = 1000f, ch = 1000f;
        DisplayGeometry.Mat9 m = DisplayGeometry.displayMatrix(vw, vh, cw, ch);
        DisplayGeometry.Rect r = DisplayGeometry.fitCenter(vw, vh, cw, ch);
        assertEquals(500f, r.left, 0.01f);
        assertEquals(0f, r.top, 0.01f);
        float[] tl = DisplayGeometry.mapBufferToView(m, 0f, 0f);
        float[] br = DisplayGeometry.mapBufferToView(m, cw, ch);
        assertEquals(500f, tl[0], 0.01f);
        assertEquals(1500f, br[0], 0.01f);
    }

    /** 高度不足的容器：内容左右铺满、上下留黑边。 */
    @Test public void matrixCentersContentInShortContainer() {
        float vw = 1000f, vh = 2000f, cw = 1000f, ch = 1000f;
        DisplayGeometry.Mat9 m = DisplayGeometry.displayMatrix(vw, vh, cw, ch);
        DisplayGeometry.Rect r = DisplayGeometry.fitCenter(vw, vh, cw, ch);
        assertEquals(0f, r.left, 0.01f);
        assertEquals(500f, r.top, 0.01f);
        float[] tl = DisplayGeometry.mapBufferToView(m, 0f, 0f);
        float[] br = DisplayGeometry.mapBufferToView(m, cw, ch);
        assertEquals(0f, tl[0], 0.01f);
        assertEquals(500f, tl[1], 0.01f);
        assertEquals(1000f, br[0], 0.01f);
        assertEquals(1500f, br[1], 0.01f);
    }

    /** 旧编码尺寸（320x720）在竖屏容器里也不会缩在左上角：角点在内容矩形内。 */
    @Test public void legacySmallContentFillsRectNotCorner() {
        float vw = 1080f, vh = 2400f, cw = 320f, ch = 720f;
        DisplayGeometry.Mat9 m = DisplayGeometry.displayMatrix(vw, vh, cw, ch);
        float[] tl = DisplayGeometry.mapBufferToView(m, 0f, 0f);
        float[] br = DisplayGeometry.mapBufferToView(m, cw, ch);
        assertEquals(6.67f, tl[0], 0.01f);
        assertEquals(0f, tl[1], 0.01f);
        assertEquals(1073.33f, br[0], 0.01f);
        assertEquals(2400f, br[1], 0.01f);
        // 内容占满显示区而不是缩在左上角
        assertTrue(br[0] - tl[0] > 1000f);
    }

    /** 反向回归：错误的 buffer→view 方向（v7 的写法）会把内容挤到左上角，这里固化正确方向。 */
    @Test public void viewCornerMapsInsideBufferNotCornerOnly() {
        float vw = 2000f, vh = 1000f, cw = 1000f, ch = 1000f;
        DisplayGeometry.Mat9 m = DisplayGeometry.displayMatrix(vw, vh, cw, ch);
        // 容器(10,10) 在内容矩形外，buffer 坐标应为负
        float[] p = DisplayGeometry.mapViewToBuffer(m, 10f, 10f);
        assertTrue(p[0] < 0f);
        // 内容左上角在容器(510,10)，所以容器(510,10) 应映射到 buffer(10,10)
        float[] q = DisplayGeometry.mapViewToBuffer(m, 510f, 10f);
        assertEquals(10f, q[0], 0.01f);
        assertEquals(10f, q[1], 0.01f);
        // 内容右上角在容器(1510,10)，映射到 buffer(1010,10)
        float[] r3 = DisplayGeometry.mapViewToBuffer(m, 1510f, 10f);
        assertEquals(1010f, r3[0], 0.01f);
        assertEquals(10f, r3[1], 0.01f);
    }
}
