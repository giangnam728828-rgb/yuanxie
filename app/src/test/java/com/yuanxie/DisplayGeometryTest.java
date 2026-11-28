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
}
