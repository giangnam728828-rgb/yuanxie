package com.yuanxie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** v9 阶段 F/I：TouchAck 往返耗时统计（协助端自己时钟算 RTT）。 */
public class TouchAckTrackerTest {

    @Test public void ackMatchesSentAndReportsRtt() throws Exception {
        TouchAckTracker t = new TouchAckTracker();
        t.noteSent("g1", 0);
        Thread.sleep(15);
        long rtt = t.recordAck("g1", 0, TouchAckTracker.STAGE_ACCEPTED);
        assertTrue("RTT 应 >=15ms，实际 " + rtt, rtt >= 15);
        assertEquals(rtt, t.lastRttMs());
        assertEquals(1, t.acceptedCount());
        assertEquals("g1", t.lastGestureId());
        assertEquals(0, t.lastSeq());
    }

    @Test public void unmatchedAckReturnsMinusOne() {
        TouchAckTracker t = new TouchAckTracker();
        assertEquals(-1, t.recordAck("gX", 9, TouchAckTracker.STAGE_ACCEPTED));
        assertEquals(-1, t.lastRttMs());
    }

    @Test public void rejectedAndCompletedAreCounted() {
        TouchAckTracker t = new TouchAckTracker();
        t.noteSent("g1", 0);
        t.recordAck("g1", 0, TouchAckTracker.STAGE_REJECTED);
        t.noteSent("g2", 0);
        t.recordAck("g2", 0, TouchAckTracker.STAGE_COMPLETED);
        assertEquals(1, t.rejectedCount());
        assertEquals(1, t.completedCount());
    }

    @Test public void percentilesAreOrdered() throws Exception {
        TouchAckTracker t = new TouchAckTracker();
        for (int i = 0; i < 5; i++) {
            t.noteSent("g" + i, i);
            Thread.sleep(5);
            t.recordAck("g" + i, i, TouchAckTracker.STAGE_ACCEPTED);
        }
        // 一个明显更慢的样本拉高 p95
        t.noteSent("slow", 0);
        Thread.sleep(60);
        t.recordAck("slow", 0, TouchAckTracker.STAGE_ACCEPTED);
        assertEquals(6, t.sampleCount());
        assertTrue(t.p50Ms() >= 0);
        assertTrue("p95 应 >= p50", t.p95Ms() >= t.p50Ms());
        assertTrue("p95 应捕捉到慢样本", t.p95Ms() >= 50);
    }

    /** v10 P0-1：RECEIVED 不能删记录，后面的 ACCEPTED/COMPLETED 必须还能算 RTT。 */
    @Test public void receivedDoesNotRemoveRecord() throws Exception {
        TouchAckTracker t = new TouchAckTracker();
        t.noteSent("g1", 0);
        Thread.sleep(10);
        long rRecv = t.recordAck("g1", 0, TouchAckTracker.STAGE_RECEIVED);
        assertTrue("RECEIVED 应算出 RTT", rRecv >= 10);
        Thread.sleep(10);
        long rAcc = t.recordAck("g1", 0, TouchAckTracker.STAGE_ACCEPTED);
        assertTrue("ACCEPTED 必须还能算 RTT（不能因 RECEIVED 已删记录而返回 -1），实际 " + rAcc,
                rAcc >= 20);
        Thread.sleep(10);
        long rComp = t.recordAck("g1", 0, TouchAckTracker.STAGE_COMPLETED);
        assertTrue("COMPLETED 必须还能算 RTT，实际 " + rComp, rComp >= 30);
        assertTrue("完成 RTT 应 >= 接收 RTT", rComp >= rRecv);
        assertEquals(1, t.completedCount());
        // 终态之后记录已删，再来的确认找不到记录。
        assertEquals(-1, t.recordAck("g1", 0, TouchAckTracker.STAGE_COMPLETED));
        assertEquals(0, t.pendingCount());
    }

    /** v10 P0-1：各阶段分别有 p50/p95，且完成 RTT 晚于接收 RTT。 */
    @Test public void perStagePercentilesAreSeparate() throws Exception {
        TouchAckTracker t = new TouchAckTracker();
        for (int i = 0; i < 3; i++) {
            t.noteSent("g" + i, i);
            Thread.sleep(5);
            t.recordAck("g" + i, i, TouchAckTracker.STAGE_RECEIVED);
            Thread.sleep(5);
            t.recordAck("g" + i, i, TouchAckTracker.STAGE_ACCEPTED);
            Thread.sleep(5);
            t.recordAck("g" + i, i, TouchAckTracker.STAGE_COMPLETED);
        }
        assertTrue(t.p50ReceivedMs() >= 0);
        assertTrue(t.p50AcceptedMs() >= 0);
        assertTrue(t.p50CompletedMs() >= 0);
        assertTrue("完成 p50 应 >= 接收 p50",
                t.p50CompletedMs() >= t.p50ReceivedMs());
        assertEquals(3, t.completedCount());
        assertEquals(3, t.acceptedCount());
    }

    /** v10 P0-1：REJECTED 是终态，带原因删除记录；超时/超限记录单独计数。 */
    @Test public void rejectedIsTerminalAndPendingCapEvictsOldest() {
        TouchAckTracker t = new TouchAckTracker();
        t.noteSent("g1", 0);
        long rtt = t.recordAck("g1", 0, TouchAckTracker.STAGE_REJECTED, "dispatch failed");
        assertTrue(rtt >= 0);
        assertEquals(1, t.rejectedCount());
        assertEquals(0, t.pendingCount());
        // 塞满 200 条未完成记录后再加一条：最旧的被清理，超时计数 +1。
        for (int i = 0; i < 200; i++) t.noteSent("fill" + i, i);
        assertEquals(200, t.pendingCount());
        t.noteSent("overflow", 0);
        assertEquals(200, t.pendingCount());
        assertEquals(1, t.timeoutCount());
    }

    // ---------------- v11 阶段 B ----------------

    /** v11 B1：MOVE 在派发前被替换记 SUPERSEDED 并终结记录。 */
    @Test public void supersededIsTerminalForMove() throws Exception {
        TouchAckTracker t = new TouchAckTracker();
        t.noteSent("g1", 5);
        Thread.sleep(10);
        long r = t.recordAck("g1", 5, TouchAckTracker.STAGE_SUPERSEDED, "replaced by newer move");
        assertTrue(r >= 10);
        assertEquals(1, t.supersededCount());
        assertEquals(0, t.pendingCount());
        assertEquals(-1, t.recordAck("g1", 5, TouchAckTracker.STAGE_SUPERSEDED));
        assertTrue(t.p50SupersededMs() >= 0);
    }

    /** v11 B1：APPLIED（已进派发回调）不是终态；GESTURE_COMPLETED 才是。 */
    @Test public void appliedIsNotTerminalUntilGestureCompleted() throws Exception {
        TouchAckTracker t = new TouchAckTracker();
        t.noteSent("g1", 3);
        Thread.sleep(10);
        assertTrue(t.recordAck("g1", 3, TouchAckTracker.STAGE_APPLIED) >= 10);
        assertEquals(1, t.appliedCount());
        assertEquals("APPLIED 不能删记录", 1, t.pendingCount());
        Thread.sleep(10);
        assertTrue(t.recordAck("g1", 3, TouchAckTracker.STAGE_GESTURE_COMPLETED) >= 20);
        assertEquals(1, t.completedCount());
        assertEquals(0, t.pendingCount());
    }

    /** v11 B2：同一个 segment 的终态确认重复到达只认一次。 */
    @Test public void duplicateTerminalAckIsIgnored() throws Exception {
        TouchAckTracker t = new TouchAckTracker();
        t.noteSent("g1", 2);
        Thread.sleep(10);
        t.recordAck("g1", 2, TouchAckTracker.STAGE_REJECTED, "dispatch failed");
        // 重复的 REJECTED：记录已删，直接返回 -1，不重复计数。
        assertEquals(-1, t.recordAck("g1", 2, TouchAckTracker.STAGE_REJECTED, "again"));
        assertEquals(1, t.rejectedCount());
        t.noteSent("g2", 1);
        Thread.sleep(10);
        t.recordAck("g2", 1, TouchAckTracker.STAGE_COMPLETED);
        assertEquals(-1, t.recordAck("g2", 1, TouchAckTracker.STAGE_GESTURE_COMPLETED));
        assertEquals(1, t.completedCount());
    }

    /** v11 B1：旧名 COMPLETED 按 GESTURE_COMPLETED 处理，兼容升级期混用。 */
    @Test public void legacyCompletedStageTreatedAsGestureCompleted() throws Exception {
        TouchAckTracker t = new TouchAckTracker();
        t.noteSent("g1", 0);
        Thread.sleep(10);
        t.recordAck("g1", 0, TouchAckTracker.STAGE_COMPLETED);
        assertEquals(1, t.completedCount());
        assertEquals(0, t.pendingCount());
    }
}
