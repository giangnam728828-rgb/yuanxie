package com.yuanxie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * G5：触控序号校验与位置合并的策略测试。
 *
 * 真实的 Android 手势派发需要设备，但「哪些消息该被丢弃」是纯逻辑，
 * 抽到这里用 {@link TouchGate} 验证，避免只靠真机试。
 */
public class TouchGateTest {

    @Test public void duplicateMoveIsRejected() {
        TouchGate g = new TouchGate();
        assertTrue(g.accept("touchDown", "g1", 0));
        assertTrue(g.accept("touchMove", "g1", 1));
        assertFalse("重复序号必须丢弃", g.accept("touchMove", "g1", 1));
        assertFalse("过期序号必须丢弃", g.accept("touchMove", "g1", 0));
        assertTrue(g.accept("touchMove", "g1", 2));
    }

    @Test public void upAndCancelAlwaysAccepted() {
        TouchGate g = new TouchGate();
        g.accept("touchDown", "g1", 0);
        g.accept("touchMove", "g1", 5);
        assertTrue("UP 不能被序号拒绝（否则远端手指卡住）",
                g.accept("touchUp", "g1", 5));
        g.accept("touchDown", "g2", 0);
        assertTrue("CANCEL 也不能被拒绝",
                g.accept("touchCancel", "g2", 0));
    }

    @Test public void staleGestureMovesAreIgnored() {
        TouchGate g = new TouchGate();
        g.accept("touchDown", "g1", 0);
        g.accept("touchDown", "g2", 0);   // 新手势
        assertFalse("旧手势的 MOVE 必须忽略", g.accept("touchMove", "g1", 7));
        assertTrue(g.accept("touchMove", "g2", 1));
    }

    @Test public void newDownResetsSequence() {
        TouchGate g = new TouchGate();
        g.accept("touchDown", "g1", 0);
        g.accept("touchMove", "g1", 9);
        g.accept("touchDown", "g2", 0);
        assertTrue("新手势序号从 0 重新开始也必须接受",
                g.accept("touchMove", "g2", 1));
    }

    @Test public void latestMoveWinsSnapslot() {
        TouchGate g = new TouchGate();
        g.accept("touchDown", "g1", 0);
        g.pending(0.1f, 0.1f);
        g.pending(0.5f, 0.5f);
        g.pending(0.9f, 0.9f);
        float[] p = g.takePending();
        assertEquals(0.9f, p[0], 0.001f);
        assertEquals(0.9f, p[1], 0.001f);
        assertNull("取出后槽位必须清空", g.takePending());
    }

    @Test public void missingSequenceTreatedAsLegacy() {
        TouchGate g = new TouchGate();
        assertTrue("没有 sequence 的旧客户端消息必须兼容",
                g.accept("touchDown", "g1", -1));
        assertTrue(g.accept("touchMove", "g1", -1));
    }

    // ---------- v9 F3：旧手势的 UP/CANCEL 不能结束新手势 ----------

    @Test public void staleCancelCannotEndNewGesture() {
        TouchGate g = new TouchGate();
        assertTrue(g.accept("touchDown", "g1", 0));
        assertTrue(g.accept("touchDown", "g2", 0));   // 新手势抢占
        assertFalse("旧手势的迟到 CANCEL 必须拒绝，不能掐断新手势",
                g.accept("touchCancel", "g1", 3));
        assertTrue("新手势的 MOVE 必须还能继续", g.accept("touchMove", "g2", 1));
        assertTrue(g.accept("touchCancel", "g2", 2));
    }

    @Test public void staleUpCannotEndNewGesture() {
        TouchGate g = new TouchGate();
        g.accept("touchDown", "g1", 0);
        g.accept("touchDown", "g2", 0);
        assertFalse("旧手势的迟到 UP 必须拒绝", g.accept("touchUp", "g1", 5));
        assertTrue(g.accept("touchMove", "g2", 1));
    }

    @Test public void upClearsGestureSoLateMovesAreIgnored() {
        TouchGate g = new TouchGate();
        g.accept("touchDown", "g1", 0);
        assertTrue(g.accept("touchUp", "g1", 1));
        assertFalse("手势结束后同 id 的迟到 MOVE 必须忽略",
                g.accept("touchMove", "g1", 2));
        assertFalse("手势结束后重复 UP 也不再接受",
                g.accept("touchUp", "g1", 1));
        assertTrue("新的 DOWN 可以重用同一 id", g.accept("touchDown", "g1", 0));
    }
}