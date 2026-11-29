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
}
