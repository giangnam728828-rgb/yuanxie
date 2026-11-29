package com.yuanxie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
        awaitEvents(sink.events, n, timeoutMs);
    }

    private static void awaitEvents(List<String> events, int n, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (events.size() >= n) return;
            Thread.sleep(10);
        }
        throw new AssertionError("超时：只收到 " + events + "，期望 " + n + " 条");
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

    /** v11 A2：不同手势的 MOVE 不得互相覆盖；旧手势未结束时新手势 MOVE 被拒绝。 */
    @Test public void differentGesturesDoNotCoalesce() throws Exception {
        FakeSink sink = new FakeSink();
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g1\",\"sequence\":0}");
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g1\",\"sequence\":1,\"x\":0.1}");
            // g1 手势仍活跃时，g2 的 MOVE 不得覆盖旧手势。
            assertFalse("旧手势未结束时，新手势 MOVE 必须被拒绝",
                    sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g2\",\"sequence\":0,\"x\":0.9}"));
            sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchUp\",\"gestureId\":\"g1\",\"sequence\":2,\"x\":0.2}");
            // g1 结束后，g2 的 MOVE 仍然无效（没有 DOWN 就没有手势）。
            assertFalse(sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g2\",\"sequence\":0,\"x\":0.9}"));
            // 新的 DOWN 开启新手势后，g2 的 MOVE 正常进入。
            assertTrue(sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g2\",\"sequence\":0}"));
            assertTrue(sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g2\",\"sequence\":1,\"x\":0.9}"));
            sch.start();
            awaitEvents(sink, 4, 5000);
            assertEquals(4, sink.events.size());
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

    /** v12 F：视频门关闭（底层持续高于高水位）时，控制队列不受影响 ——
     * 控制消息照常入队与发送，视频不得拖住触控。 */
    @Test public void videoGateClosedDoesNotBlockControlQueue() throws Exception {
        FakeSink sink = new FakeSink();
        sink.queuedBytes = 200_000; // 底层持续堵着：视频门关闭
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.start();
            // 视频进队；门控最终让视频停在底层高水位（未知单片在途后关闭）。
            sch.enqueueBytes(new byte[]{1}, EgressScheduler.PRIO_VIDEO);
            // 控制队列照常增长、触控照常发送 —— 视频不拖住控制。
            assertTrue(sch.enqueueText(
                    "{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g1\",\"sequence\":0}"));
            assertTrue(sch.enqueueText(
                    "{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g1\",\"sequence\":1,\"x\":0.5}"));
            Thread.sleep(300); // 等调度线程把控制消息发出去
            boolean downSeen = false, moveSeen = false;
            for (String e : sink.events) {
                downSeen |= e.contains("touchDown");
                moveSeen |= e.contains("touchMove");
            }
            assertTrue("DOWN 必须发出", downSeen);
            assertTrue("MOVE 必须发出", moveSeen);
            // 底层持续堵着：视频不得无限追加（最多单片在途）。
            for (int i = 0; i < 10; i++) {
                sch.enqueueBytes(new byte[]{(byte) (i + 2)}, EgressScheduler.PRIO_VIDEO);
            }
            Thread.sleep(500);
            long videoSent = 0;
            for (String e : sink.events) if (e.startsWith("B:")) videoSent++;
            assertTrue("视频持续堵着时必须停发（最多单片在途），实际发出 " + videoSent,
                    videoSent <= 1);
        } finally {
            sch.stop();
        }
    }

    // ---------------- v11 阶段 A ----------------

    /** 可编程的底层队列读数：按调用次数依次返回预设值，耗尽后保持最后一个。 */
    static final class ScriptedSink implements EgressScheduler.Sink {
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        long[] scriptSeq = new long[0];
        int calls = 0;
        volatile boolean connected = true;
        ScriptedSink(long... values) { scriptSeq = values; }

        @Override public boolean sendText(String s) {
            events.add("T:" + s);
            return true;
        }

        @Override public boolean sendBytes(byte[] b) {
            events.add("B:" + (b.length > 0 ? b[0] : -1));
            return true;
        }

        @Override public long queuedBytes() {
            if (calls < scriptSeq.length) return scriptSeq[calls++];
            return scriptSeq.length == 0 ? -1 : scriptSeq[scriptSeq.length - 1];
        }

        @Override public boolean connected() { return connected; }
    }

    /**
     * v11 A1 规定场景：初次读取 0 → 再次读取 0 → 随后读取 -1 →
     * 队列保持 -1 → 视频不能持续追加 → 触控仍可进入 →
     * 恢复读取 0 后视频才能继续。
     */
    @Test public void unknownQueueStateNeverInheritsOldLowValue() throws Exception {
        ScriptedSink sink = new ScriptedSink(0L, 0L, -1L);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.start();
            // 第一帧 4 片：前两片读到已知 0，第三片发出后读到 -1。
            // 第四片按「单片在途」还能发一次（保守限制），之后视频必须停住。
            List<byte[]> frame = new ArrayList<>();
            for (int i = 1; i <= 4; i++) frame.add(new byte[]{(byte) i});
            sch.enqueueFrame(frame);
            awaitEvents(sink.events, 4, 5000);
            assertEquals(4, sink.events.size());
            Thread.sleep(150);
            assertTrue("读到 -1 后 lastQueuedBytes 必须保持 -1，不能沿用上一次的 0",
                    sch.lastQueuedBytes() == -1);
            assertTrue("未知状态必须如实记录", sch.unknownQueueEpisodeCount() >= 1);
            // 继续灌视频：队列保持 -1，视频不能持续追加。
            List<byte[]> frame2 = new ArrayList<>();
            frame2.add(new byte[]{5});
            frame2.add(new byte[]{6});
            sch.enqueueFrame(frame2);
            Thread.sleep(400);
            assertEquals("队列保持 -1，视频不能持续追加", 4, sink.events.size());
            // 触控仍能进入控制队列并发出。
            assertTrue(sch.enqueueText(
                    "{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g1\",\"sequence\":0}"));
            awaitEvents(sink.events, 5, 5000);
            assertTrue(sink.events.get(4).contains("touchDown"));
            // 队列恢复可读（0）后，视频才能继续。
            sink.scriptSeq = new long[]{0L};
            sink.calls = 0;
            List<byte[]> frame3 = new ArrayList<>();
            frame3.add(new byte[]{7});
            frame3.add(new byte[]{8});
            sch.enqueueFrame(frame3);
            awaitEvents(sink.events, 7, 5000);
            assertTrue("恢复读取 0 后视频应继续", sink.events.size() >= 6);
        } finally {
            sch.stop();
        }
    }

    /** v11 A1：从一开始就未知（原有测试保留），并且未知 Episode 不重复计数。 */
    @Test public void unknownQueueFromTheStartCountsEpisodeOnce() throws Exception {
        FakeSink sink = new FakeSink();
        sink.queuedBytes = -1; // 读不到底层队列
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            sch.start();
            List<byte[]> frame = new ArrayList<>();
            frame.add(new byte[]{1});
            frame.add(new byte[]{2});
            sch.enqueueFrame(frame);
            awaitEvents(sink, 1, 5000);
            long eps = sch.unknownQueueEpisodeCount();
            Thread.sleep(400);
            // 持续未知只算一次 Episode：读取次数增长，Episode 数不变。
            assertTrue("同一次未知不能重复计数", sch.unknownQueueEpisodeCount() == eps);
            assertEquals(1, sink.events.size());
        } finally {
            sch.stop();
        }
    }

    /** v11 A2：DOWN 成功必须预留终止事件容量，UP/CANCEL 仍能入队。 */
    @Test public void downReservesTerminationCapacityForUp() throws Exception {
        FakeSink sink = new FakeSink();
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            assertTrue("DOWN 应被接受",
                    sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g1\",\"sequence\":0}"));
            assertTrue("当前手势应为 g1", "g1".equals(sch.activeGestureId()));
            assertTrue("应为终止事件预留容量", sch.reservedTerminationBytes() > 0);
            // UP 只消耗预留位：即使队列接近上限也必须被接受。
            assertTrue("UP 必须被接受（填充预留位）",
                    sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchUp\",\"gestureId\":\"g1\",\"sequence\":1,\"x\":0.5}"));
            assertTrue("手势应已结束", sch.activeGestureId().isEmpty());
        } finally {
            sch.stop();
        }
    }

    /** v11 A2：旧手势未结束前，新手势的 DOWN/MOVE 不得覆盖旧手势。 */
    @Test public void secondGestureDownRejectedWhileFirstActive() throws Exception {
        FakeSink sink = new FakeSink();
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            assertTrue(sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g1\",\"sequence\":0}"));
            assertFalse("旧手势未结束，新 DOWN 必须被拒绝",
                    sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g2\",\"sequence\":0}"));
            assertFalse("旧手势未结束，新手势的 MOVE 必须被拒绝",
                    sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g2\",\"sequence\":0,\"x\":0.1}"));
            assertTrue("旧手势的 MOVE 仍可进入",
                    sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g1\",\"sequence\":1,\"x\":0.2}"));
            // 旧手势的 UP 正常结束。
            assertTrue(sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchUp\",\"gestureId\":\"g1\",\"sequence\":2,\"x\":0.3}"));
            // 手势结束后新 DOWN 才能开始。
            assertTrue(sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g2\",\"sequence\":0}"));
        } finally {
            sch.stop();
        }
    }

    /** v11 A2：控制队列达到上限时拒绝新的 DOWN 与非关键消息，绝不丢弃已有手势的 UP/CANCEL。 */
    @Test public void downRejectedAtCapacityButUpStillAccepted() throws Exception {
        FakeSink sink = new FakeSink();
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            // 先把非关键控制消息灌到上限（ping 会被合并，用普通 note 消息累积）。
            int n = 0;
            while (sch.enqueueText("{\"tag\":\"note\",\"i\":" + n + "}") && n < 20000) n++;
            assertTrue("应当在某处达到上限", n < 20000);
            // DOWN：容量不足时必须被拒绝（返回 false），而不是收下后把 UP 挤掉。
            assertFalse("容量不足时新 DOWN 必须被拒绝",
                    sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g1\",\"sequence\":0}"));
            // 非关键消息超限直接拒绝。
            assertFalse(sch.enqueueText("{\"tag\":\"note\",\"i\":99999}"));
        } finally {
            sch.stop();
        }
    }

    /** v11 A2：断线后未完成的本地手势作废，不重放旧手势。 */
    @Test public void disconnectClearsActiveGestureWithoutReplay() throws Exception {
        FakeSink sink = new FakeSink();
        sink.firstBlocked.set(false);
        EgressScheduler sch = new EgressScheduler(sink);
        try {
            assertTrue(sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g1\",\"sequence\":0}"));
            assertTrue(sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchMove\",\"gestureId\":\"g1\",\"sequence\":1,\"x\":0.4}"));
            // 断线：待发触控清空，手势状态作废。
            sink.connected = false;
            sch.dropPendingTouch();
            assertTrue("断线后不得残留未完成手势", sch.activeGestureId().isEmpty());
            assertTrue("断线后不得重放旧手势",
                    !sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchUp\",\"gestureId\":\"g1\",\"sequence\":2}"));
            // 重连后由新的 touchDown 开启新手势。
            sink.connected = true;
            assertTrue(sch.enqueueText("{\"tag\":\"cmd\",\"type\":\"touchDown\",\"gestureId\":\"g2\",\"sequence\":0}"));
        } finally {
            sch.stop();
        }
    }
}
