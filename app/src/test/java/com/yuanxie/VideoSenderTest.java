package com.yuanxie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * VideoSender 的队列所有权 / 限速 / 丢帧恢复测试。
 *
 * 这三块全是纯 Java 逻辑，不需要 Android 运行时，所以能在 JVM 上跑。
 * 真机上最烦的「队列越积越多」「松手才补发」正是从这里兜住的。
 */
public class VideoSenderTest {

    /** 记录收到哪些包的传输桩；queuedBytes 模拟底层队列，可注入拥塞。 */
    static final class StubTransport implements VideoSender.Transport {
        final List<byte[]> packets = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger sends = new AtomicInteger();
        volatile long queued = 0;
        volatile CountDownLatch gate = null;
        volatile boolean connected = true;

        @Override public boolean send(byte[] packet) {
            CountDownLatch g = gate;
            if (g != null) {
                try { g.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            }
            packets.add(packet);
            sends.incrementAndGet();
            return true;
        }

        @Override public long queuedBytes() { return queued; }

        @Override public long socketQueuedBytes() { return -1; }

        @Override public boolean connected() { return connected; }
    }

    static final class CountingListener implements VideoSender.Listener {
        final AtomicInteger keyRequests = new AtomicInteger();
        final AtomicInteger congestions = new AtomicInteger();

        @Override public void onNeedKeyFrame() { keyRequests.incrementAndGet(); }

        @Override public void onCongestion() { congestions.incrementAndGet(); }
    }

    private static byte[] bytes(int n, int fill) {
        byte[] b = new byte[n];
        java.util.Arrays.fill(b, (byte) fill);
        return b;
    }

    /** 等第 n 帧真正发完（含 inFlight 清空），避免把「发送中」误判成队列积压。 */
    private static void awaitSends(VideoSender s, StubTransport t, int n, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while ((t.sends.get() < n || s.inFlightBytes() > 0) && System.currentTimeMillis() < end) {
            Thread.sleep(2);
        }
    }

    /** 配置先于 IDR；WAIT_CONFIG/WAIT_IDR 期间普通 P 帧不许进队。 */
    @Test public void configAndIdrOrderIsPreserved() throws Exception {
        StubTransport t = new StubTransport();
        CountingListener l = new CountingListener();
        VideoSender s = new VideoSender(t, l);
        s.start();
        try {
            s.setH264(true);
            assertEquals(VideoSender.SyncState.WAIT_CONFIG, s.syncState());

            assertFalse("WAIT_CONFIG 下不应接受普通帧", s.offer(bytes(64, 1), false, 1));

            assertTrue(s.offerConfig(bytes(32, 2)));
            assertEquals(VideoSender.SyncState.WAIT_IDR, s.syncState());
            assertFalse("WAIT_IDR 下不应接受 P 帧", s.offer(bytes(64, 3), false, 2));

            assertTrue("关键帧应被接受", s.offer(bytes(128, 4), true, 3));
            assertEquals(VideoSender.SyncState.STREAMING, s.syncState());

            awaitSends(s, t, 2, 2000);
            assertEquals("配置必须排在 IDR 前面", 2, t.packets.size());
            assertEquals(32, t.packets.get(0).length);
            assertEquals(128, t.packets.get(1).length);
        } finally {
            s.stop();
        }
    }

    /** 序号出现缺口：立刻回到等待配置，并要求新关键帧，旧排队帧被清掉。 */
    @Test public void sequenceGapFallsBackToWaitConfig() {
        StubTransport t = new StubTransport();
        CountingListener l = new CountingListener();
        VideoSender s = new VideoSender(t, l);
        try {
            s.setH264(true);
            s.offerConfig(bytes(16, 1));
            assertTrue(s.offer(bytes(64, 2), true, 10));
            assertEquals(VideoSender.SyncState.STREAMING, s.syncState());
            assertTrue(s.offer(bytes(64, 3), false, 11));

            int before = l.keyRequests.get();
            assertFalse("序号缺口应被拒绝", s.offer(bytes(64, 4), false, 13));
            assertEquals(VideoSender.SyncState.WAIT_CONFIG, s.syncState());
            assertTrue("必须请求新的关键帧", l.keyRequests.get() > before);
            assertEquals("旧参考链的排队帧应被清掉", 0, s.waitingBytes());
            assertTrue("统计不能为负", s.queuedBytes() >= 0);
        } finally {
            s.stop();
        }
    }

    /** 队列有硬上限：连续灌帧不会无限积压，字节统计也不会出现负数。 */
    @Test public void waitingQueueIsBounded() {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        try {
            for (int i = 0; i < 20; i++) {
                s.offer(bytes(4 * 1024, i), false, i + 1);
                assertTrue("waiting 帧数必须受限", s.queuedFrames() <= 3);
                assertTrue("waiting 字节必须受限", s.waitingBytes() <= 512 * 1024);
                assertTrue(s.queuedBytes() >= 0);
            }
            assertTrue("必然有帧被淘汰", s.droppedFrames() > 0);
        } finally {
            s.stop();
        }
    }

    /** 超过单帧上限的帧直接拒绝，不能把队列顶爆。 */
    @Test public void oversizedFrameIsRejected() {
        StubTransport t = new StubTransport();
        CountingListener l = new CountingListener();
        VideoSender s = new VideoSender(t, l);
        try {
            s.setH264(true);
            s.offerConfig(bytes(16, 1));
            assertFalse(s.offer(new byte[512 * 1024 + 1], true, 1));
            assertTrue(s.droppedFrames() > 0);
            assertTrue(l.congestions.get() > 0);
            assertEquals("被拒帧不能进队", 0, s.waitingBytes());
        } finally {
            s.stop();
        }
    }

    /**
     * 发送线程独占 inFlight：发送被卡住时，生产者无论怎么灌帧都不能
     * 把这帧淘汰掉（旧实现用 peekFirst，等待期间帧会被挤走但仍然发送）。
     */
    @Test public void inFlightFrameIsNotEvictedByProducer() throws Exception {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        s.start();
        try {
            s.setTargetBytesPerSec(1024 * 1024);
            CountDownLatch gate = new CountDownLatch(1);
            t.gate = gate;

            assertTrue(s.offer(bytes(4096, 7), false, 1));
            long end = System.currentTimeMillis() + 2000;
            while (s.inFlightBytes() == 0 && System.currentTimeMillis() < end) Thread.sleep(5);
            assertEquals("发送线程应已取走该帧", 4096, s.inFlightBytes());

            for (int i = 2; i < 10; i++) {
                s.offer(bytes(1024, i), false, i);
            }
            assertEquals("在途帧不允许被生产者淘汰", 4096, s.inFlightBytes());
            assertEquals("统计 = 在途 + 等待", s.queuedBytes(), s.inFlightBytes() + s.waitingBytes());

            gate.countDown();
            t.gate = null;
            awaitSends(s, t, 1, 2000);
            assertEquals(4096, t.packets.get(0).length);
            assertTrue(s.queuedBytes() >= 0);
            assertTrue(s.waitingBytes() >= 0);
        } finally {
            t.gate = null;
            s.stop();
        }
    }

    /**
     * 令牌桶按真实目标速率排队：低速档下连续发若干帧，总耗时不能明显短于
     * 字节数 / 速率（旧实现单次 sleep 上限 120ms 会提前放行）。
     */
    @Test public void pacingHonorsTargetRate() throws Exception {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        s.start();
        try {
            s.setTargetBytesPerSec(64 * 1024);
            int frame = 16 * 1024;
            int frames = 8;
            long t0 = System.nanoTime();
            for (int i = 0; i < frames; i++) {
                assertTrue("第 " + i + " 帧被误拒：waiting=" + s.waitingBytes()
                        + " inFlight=" + s.inFlightBytes(), s.offer(bytes(frame, i), false, i + 1));
                awaitSends(s, t, i + 1, 4000);
            }
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            // 8 帧 128KB，64KB/s 理论 ~1.9s；扣掉 100ms 突发约 1.8s。
            // 只断言「至少花掉了大半时间」，避免真机上抖动导致误报。
            assertTrue("发送过快，说明节流没生效：" + ms + "ms", ms >= 1200);
            assertEquals(frames, t.packets.size());
        } finally {
            s.stop();
        }
    }

    /** 实测吞吐低于目标码率时，估算排队时延要跟着变大。 */
    @Test public void estimatedDelayUsesMeasuredThroughput() {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        try {
            s.setTargetBytesPerSec(512 * 1024);
            t.queued = 64 * 1024;
            long fast = s.estimatedQueueDelayMs();
            s.setMeasuredBytesPerSec(64 * 1024);
            long slow = s.estimatedQueueDelayMs();
            assertTrue("吞吐变差后估算时延必须变大", slow > fast);
        } finally {
            s.stop();
        }
    }
}
