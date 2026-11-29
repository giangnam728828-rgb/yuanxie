package com.yuanxie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

/**
 * v9 阶段 B/I：统一发送调度器。
 *
 * 核心断言：视频帧分片发送过程中插进来的触控消息，必须优先于
 * 尚未提交的视频分片；底层待发字节有上限，视频不能一次性把
 * 所有分片填进底层队列；同帧分片顺序不变。
 */
public class EgressSchedulerTest {

    /** 可注入的假底层：记录发送顺序与时刻，queueSize 可控，可卡住第一片。 */
    static final class FakeSink implements EgressScheduler.Sink {
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final List<Long> times = Collections.synchronizedList(new ArrayList<>());
        volatile long queuedBytes = 0;
        volatile boolean connected = true;
        /** 非 null 时，第一片 sendBytes 会卡在这里，直到放行。 */
        final CountDownLatch enteredFirst = new CountDownLatch(1);
        final CountDownLatch releaseFirst = new CountDownLatch(1);
        final AtomicBoolean firstBlocked = new AtomicBoolean(true);

        @Override public boolean sendText(String s) {
            events.add("T:" + s);
            times.add(System.nanoTime());
            return true;
        }

        @Override public boolean sendBytes(byte[] b) {
            if (firstBlocked.compareAndSet(true, false)) {
                enteredFirst.countDown();
                try { releaseFirst.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            events.add("B:" + (b.length > 0 ? b[0] : -1));
            times.add(System.nanoTime());
            return true;
        }

        @Override public long queuedBytes() { return queuedBytes; }
        @Override public boolean connected() { return connected; }
    }

    private static void awaitEvents(FakeSink sink, int n, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (sink.events.size() >= n) return;
            Thread.sleep(10);
        }
        throw new AssertionError("超时：只收到 " + sink.events + "，期望 " + n + " 条");
    }

    @Test public void controlPreemptsPendingVideoFragments() throws Exception {
        FakeSink sink = new FakeSink();
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.start();
            List<byte[]> frame = new ArrayList<>();
            frame.add(new byte[]{1});
            frame.add(new byte[]{2});
            frame.add(new byte[]{3});
            sch.enqueueFrame(frame);
            assertTrue("调度线程应在 5 秒内开始发第一片",
                    sink.enteredFirst.await(5, TimeUnit.SECONDS));
            // 第一片还在底层写的时候插进触控：它必须排在第二、三片之前。
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\"}");
            sink.releaseFirst.countDown();
            awaitEvents(sink, 4, 5000);
            assertEquals("B:1", sink.events.get(0));
            assertEquals("T:{\"tag\":\"cmd\",\"type\":\"touchDown\"}", sink.events.get(1));
            assertEquals("B:2", sink.events.get(2));
            assertEquals("B:3", sink.events.get(3));
        } finally {
            sch.stop();
        }
    }

    @Test public void highWatermarkPausesVideoFragments() throws Exception {
        FakeSink sink = new FakeSink();
        sink.queuedBytes = 100_000; // 底层一直堵着：高于 16KB 高水位
        // 本测试不需要卡第一片
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.start();
            List<byte[]> frame = new ArrayList<>();
            frame.add(new byte[]{1});
            frame.add(new byte[]{2});
            sch.enqueueFrame(frame);
            // v10 P2-2：底层持续高于高水位时，第二片必须停住不再硬塞（v9 是等 200ms 后继续发）。
            awaitEvents(sink, 1, 5000);
            Thread.sleep(400);
            assertEquals("底层一直堵着，第二片绝不能继续发", 1, sink.events.size());
            // 队列排空后恢复：第二片随后发出。
            sink.queuedBytes = 0;
            awaitEvents(sink, 2, 5000);
            assertEquals("B:1", sink.events.get(0));
            assertEquals("B:2", sink.events.get(1));
        } finally {
            sch.stop();
        }
    }

    /** v10 P1-1：同一手势的 MOVE 只保留最新一个，旧坐标被原地覆盖。 */
    @Test public void moveCoalescingKeepsOnlyLatest() throws Exception {
        FakeSink sink = new FakeSink();
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            // 先不启动：让 MOVE 在队列里攒着，验证合并发生在入队时。
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g1\",\"sequence\":0}");
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g1\",\"sequence\":1,\"x\":0.1}");
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g1\",\"sequence\":2,\"x\":0.2}");
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g1\",\"sequence\":3,\"x\":0.3}");
            assertEquals(2, sch.coalescedMoveCount());
            sch.start();
            awaitEvents(sink, 2, 5000);
            assertEquals(2, sink.events.size());
            assertTrue(sink.events.get(0).contains("touchDown"));
            assertTrue("发出的 MOVE 必须是最新坐标 x=0.3",
                    sink.events.get(1).contains("\"x\":0.3"));
            assertEquals(0, sch.droppedMoveCount());
        } finally {
            sch.stop();
        }
    }

    /** v10 P1-1：UP 到达时丢弃同手势尚未发出的 MOVE（UP 自带最终坐标）。 */
    @Test public void upDropsPendingMove() throws Exception {
        FakeSink sink = new FakeSink();
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g1\",\"sequence\":0}");
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g1\",\"sequence\":1,\"x\":0.1}");
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g1\",\"sequence\":2,\"x\":0.2}");
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchUp\",\"gestureId\":\"g1\",\"sequence\":3,\"x\":0.3}");
            assertEquals(1, sch.coalescedMoveCount());
            assertEquals(1, sch.droppedMoveCount());
            sch.start();
            awaitEvents(sink, 2, 5000);
            assertEquals(2, sink.events.size());
            assertTrue(sink.events.get(0).contains("touchDown"));
            assertTrue("UP 必须发出", sink.events.get(1).contains("touchUp"));
        } finally {
            sch.stop();
        }
    }

    /** v10 P1-1：不同手势的 MOVE 绝不能互相覆盖。 */
    @Test public void differentGesturesDoNotCoalesce() throws Exception {
        FakeSink sink = new FakeSink();
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g1\",\"sequence\":0}");
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g1\",\"sequence\":1,\"x\":0.1}");
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g2\",\"sequence\":0,\"x\":0.9}");
            assertEquals(0, sch.coalescedMoveCount());
            sch.start();
            awaitEvents(sink, 3, 5000);
            assertEquals(3, sink.events.size());
        } finally {
            sch.stop();
        }
    }

    /** v10 P1-3：未连接时触控直接丢弃（不缓存、不重放），非触控控制仍可排队。 */
    @Test public void touchDroppedWhenNotConnected() throws Exception {
        FakeSink sink = new FakeSink();
        sink.connected = false;
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.start();
            assertEquals(false, sch.enqueueText(
                    "{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g1\",\"sequence\":0}"));
            assertEquals(1, sch.droppedNotConnectedCount());
            assertEquals(true, sch.enqueueText("{\"tag\":\"ping\",\"ts\":1}"));
            // 连上后：之前丢掉的触控不会重放，只发排队的 ping。
            sink.connected = true;
            sch.onTransportReady();
            awaitEvents(sink, 1, 5000);
            assertEquals(1, sink.events.size());
            assertTrue(sink.events.get(0).contains("ping"));
        } finally {
            sch.stop();
        }
    }

    /** v10 P2-1：底层队列未知（-1）时只允许单片在途，持续未知则暂停视频，控制仍能走。 */
    @Test public void unknownQueuePausesVideoButNotControl() throws Exception {
        FakeSink sink = new FakeSink();
        sink.queuedBytes = -1; // 读不到底层队列
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.start();
            List<byte[]> frame = new ArrayList<>();
            frame.add(new byte[]{1});
            frame.add(new byte[]{2});
            frame.add(new byte[]{3});
            sch.enqueueFrame(frame);
            awaitEvents(sink, 1, 5000);
            Thread.sleep(400);
            assertEquals("队列未知时只能发单片在途，绝不能把未知当排空继续发",
                    1, sink.events.size());
            assertTrue(sch.unknownQueueEpisodeCount() > 0);
            // 控制消息仍能插队发出。
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g9\",\"sequence\":0}");
            awaitEvents(sink, 2, 5000);
            assertTrue(sink.events.get(1).contains("touchDown"));
            // 队列状态恢复已知且排空后，视频继续。
            sink.queuedBytes = 0;
            awaitEvents(sink, 4, 5000);
            assertEquals("B:2", sink.events.get(2));
            assertEquals("B:3", sink.events.get(3));
        } finally {
            sch.stop();
        }
    }

    /** v10 P1-2/P0-2：重复 ping 合并；P0 等待耗时有统计。 */
    @Test public void pingMergingAndControlWaitStats() throws Exception {
        FakeSink sink = new FakeSink();
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.enqueueText("{\"tag\":\"ping\",\"ts\":1}");
            sch.enqueueText("{\"tag\":\"ping\",\"ts\":2}");
            assertEquals(1, sch.mergedPingCount());
            sch.start();
            awaitEvents(sink, 1, 5000);
            assertEquals(1, sink.events.size());
            assertTrue(sch.lastControlWaitMs() >= 0);
            assertTrue(sch.p50ControlWaitMs() >= 0);
            assertTrue(sch.p95ControlWaitMs() >= 0);
        } finally {
            sch.stop();
        }
    }

    @Test public void controlKeepsFifoOrder() throws Exception {
        FakeSink sink = new FakeSink();
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.start();
            sch.enqueueText("a");
            sch.enqueueText("b");
            sch.enqueueText("c");
            awaitEvents(sink, 3, 5000);
            assertEquals("T:a", sink.events.get(0));
            assertEquals("T:b", sink.events.get(1));
            assertEquals("T:c", sink.events.get(2));
        } finally {
            sch.stop();
        }
    }

    @Test public void appQueueDropsOldestVideoNotControl() throws Exception {
        FakeSink sink = new FakeSink();
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.start();
            // 卡住第一片，让应用层队列先堆起来（每包 64KB，512KB 上限）。
            sch.enqueueBytes(new byte[64 * 1024], EgressScheduler.PRIO_VIDEO);
            assertTrue(sink.enteredFirst.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 9; i++) {
                sch.enqueueBytes(new byte[64 * 1024], EgressScheduler.PRIO_VIDEO);
            }
            assertTrue("应用层满了应丢最旧视频，不用无限缓冲",
                    sch.droppedVideoTaskCount() > 0);
            sch.enqueueText("control-must-survive");
            sink.releaseFirst.countDown();
            awaitEvents(sink, 2, 5000);
            assertTrue("控制消息必须发出", sink.events.contains("T:control-must-survive"));
        } finally {
            sch.stop();
        }
    }

    @Test public void audioOutranksVideo() throws Exception {
        FakeSink sink = new FakeSink();
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.start();
            sch.enqueueBytes(new byte[]{9}, EgressScheduler.PRIO_VIDEO);
            assertTrue(sink.enteredFirst.await(5, TimeUnit.SECONDS));
            // 视频第一包卡住时插进音频与控制：音频应先于后续视频。
            sch.enqueueBytes(new byte[]{7}, EgressScheduler.PRIO_VIDEO);
            sch.enqueueBytes(new byte[]{8}, EgressScheduler.PRIO_AUDIO);
            sink.releaseFirst.countDown();
            awaitEvents(sink, 3, 5000);
            assertEquals("B:9", sink.events.get(0));
            assertEquals("B:8", sink.events.get(1));
            assertEquals("B:7", sink.events.get(2));
        } finally {
            sch.stop();
        }
    }
}
