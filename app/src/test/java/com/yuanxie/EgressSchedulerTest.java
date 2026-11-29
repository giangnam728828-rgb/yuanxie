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
            awaitEvents(sink, 2, 5000);
            long gapMs = (sink.times.get(1) - sink.times.get(0)) / 1_000_000L;
            assertTrue("底层堵住时两片之间应等排空（>=150ms），实际 " + gapMs + "ms",
                    gapMs >= 150);
            assertEquals("B:1", sink.events.get(0));
            assertEquals("B:2", sink.events.get(1));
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
