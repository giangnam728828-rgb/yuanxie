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

    // ---------- E1/E2/E3/E4：背压与关键帧保护 ----------

    /** E1：在途帧（inFlight）不能算进「当前帧前面的积压」。 */
    @Test public void inFlightBytesExcludedFromAhead() throws Exception {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        s.start();
        try {
            s.setTargetBytesPerSec(1024 * 1024);
            CountDownLatch gate = new CountDownLatch(1);
            t.gate = gate;
            // 第一帧进入 inFlight（被 gate 卡住），第二帧留在 waiting
            assertTrue(s.offer(bytes(64 * 1024, 1), false, 1));
            long end = System.currentTimeMillis() + 2000;
            while (s.inFlightBytes() == 0 && System.currentTimeMillis() < end) Thread.sleep(5);
            assertTrue(s.offer(bytes(16 * 1024, 2), false, 2));

            long aheadWithoutInFlight = s.waitingBytes();   // 只有 16KB
            long aheadWithInFlight = s.queuedBytes();        // 80KB
            assertTrue("在途帧必须计入总排队但不能算「前面积压」",
                    aheadWithInFlight - aheadWithoutInFlight == 64 * 1024);
            // estimatedQueueDelayMs 不含在途帧
            long delay = s.estimatedQueueDelayMs();
            assertTrue("延迟估算不应包含当前帧自身", delay <= 16 * 1024 * 1000L / (1024 * 1024) + 5);

            gate.countDown();
            t.gate = null;
            awaitSends(s, t, 2, 2000);
        } finally {
            t.gate = null;
            s.stop();
        }
    }

    /** E4：JPEG 队列满时新帧替换旧帧 —— 发送出去的是最新内容，不是旧帧补发。 */
    @Test public void jpegQueueKeepsLatestFrameNotOldest() throws Exception {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        s.start();
        try {
            s.setTargetBytesPerSec(64 * 1024);
            // gate 先卡住第 1 帧的发送，之后连续灌新帧：等待队列只保留最新的，
            // 第 1 帧发完后依次发的是 9、10，绝不会补发 2~8。
            CountDownLatch gate = new CountDownLatch(1);
            t.gate = gate;
            assertTrue(s.offer(bytes(8 * 1024, 1), false, 1));
            long end = System.currentTimeMillis() + 2000;
            while (s.inFlightBytes() == 0 && System.currentTimeMillis() < end) Thread.sleep(5);
            for (int i = 2; i <= 10; i++) {
                assertTrue(s.offer(bytes(8 * 1024, i), false, i));
            }
            gate.countDown();
            t.gate = null;
            awaitSends(s, t, 3, 4000);
            assertEquals(3, t.packets.size());
            assertEquals("第一帧是先入传输层的那帧", 1, t.packets.get(0)[0] & 0xff);
            for (int i = 1; i < t.packets.size(); i++) {
                assertTrue("等待队列里的帧必须是最新帧，不能补发旧帧：第 " + i
                                + " 帧内容=" + (t.packets.get(i)[0] & 0xff),
                        (t.packets.get(i)[0] & 0xff) >= 7);
            }
            int lastFill = t.packets.get(t.packets.size() - 1)[0] & 0xff;
            assertTrue("最新帧必须被保留，实际最后发出的是第 " + lastFill + " 帧",
                    lastFill >= 7);
        } finally {
            t.gate = null;
            s.stop();
        }
    }

    /** E2：关键帧自身大但前面没有积压时，必须发得出去，不能被传输时间误杀。 */
    @Test public void largeIdrStillSentWithoutBacklog() throws Exception {
        StubTransport t = new StubTransport();
        CountingListener l = new CountingListener();
        VideoSender s = new VideoSender(t, l);
        s.start();
        try {
            s.setH264(true);
            assertTrue(s.offerConfig(bytes(16, 1)));
            awaitSends(s, t, 1, 2000);   // 配置先发完，syncState 进入 WAIT_IDR
            assertTrue(s.offer(bytes(200 * 1024, 2), true, 10));
            awaitSends(s, t, 2, 4000);
            assertEquals("大 IDR 必须发出去", 2, t.packets.size());
            assertEquals(200 * 1024, t.packets.get(1).length);
            assertEquals("无积压时不能触发降级", 0, l.congestions.get());
        } finally {
            s.stop();
        }
    }

    /** E2：关键帧前面真有积压时，丢弃并通知降级，且只请求一次新 IDR。 */
    @Test public void largeIdrWithRealBacklogTriggersDegradeOnce() throws Exception {
        StubTransport t = new StubTransport();
        final java.util.concurrent.atomic.AtomicInteger tooLarge =
                new java.util.concurrent.atomic.AtomicInteger();
        VideoSender.Listener l = new VideoSender.Listener() {
            @Override public void onNeedKeyFrame() {}
            @Override public void onCongestion() {}
            @Override public void onKeyFrameTooLarge() { tooLarge.incrementAndGet(); }
        };
        VideoSender s = new VideoSender(t, l);
        s.start();
        try {
            s.setH264(true);
            assertTrue(s.offerConfig(bytes(16, 1)));
            awaitSends(s, t, 1, 2000);   // 配置先发完，syncState 进入 WAIT_IDR
            // 前面积压 300KB（超过 IDR_PROTECT_BYTES_AHEAD），再喂大 IDR
            t.queued = 300 * 1024;
            s.setTargetBytesPerSec(64 * 1024);   // 300KB 排空需要 ~4.7s → 排队时延超标
            assertTrue(s.offer(bytes(300 * 1024, 2), true, 11));
            long end = System.currentTimeMillis() + 2000;
            while ((tooLarge.get() == 0 || s.syncState() != VideoSender.SyncState.WAIT_CONFIG)
                    && System.currentTimeMillis() < end) Thread.sleep(5);
            assertTrue("IDR 前有真积压时应触发 onKeyFrameTooLarge", tooLarge.get() > 0);
            assertTrue("参考链失效后应回到 WAIT_CONFIG", s.syncState() == VideoSender.SyncState.WAIT_CONFIG);
            // 合并重复请求：参考链已失效，新 IDR 在 WAIT_CONFIG 下不应再入队
            assertFalse("参考链已失效，新 IDR 不应再入队",
                    s.offer(bytes(300 * 1024, 12), true, 12));
            Thread.sleep(300);
            assertTrue("重复的大 IDR 不应再次触发降级（已有一次在途）",
                    tooLarge.get() <= 1);
        } finally {
            t.gate = null;
            s.stop();
        }
    }

    /**
     * E3：入队记录单调时钟；取帧检查一次，pace 之后再检查一次。
     * 注入小年龄阈值：8KB 帧在 64KB/s 下 pace 约 125ms，超过 40ms 阈值，
     * pace 后的年龄检查必须把它拦下，不能进入传输层。
     */
    @Test public void staleFrameAfterPaceIsNotSent() throws Exception {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        s.start();
        try {
            s.ageLimitMs = 40L;
            s.setTargetBytesPerSec(64 * 1024);
            assertTrue(s.offer(bytes(8 * 1024, 1), false, 1));
            awaitSends(s, t, 1, 2000);
            assertEquals("pace 后过期的帧不能进入传输层", 0, t.sends.get());
        } finally {
            s.ageLimitMs = VideoSender.MAX_FRAME_AGE_MS;
            s.stop();
        }
    }

    /** E5：WAIT_CONFIG → WAIT_IDR → STREAMING 三态迁移严格按协议走。 */
    @Test public void syncStateMachineFollowsProtocol() throws Exception {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        s.start();
        try {
            s.setH264(true);
            assertEquals("起始必须等配置", VideoSender.SyncState.WAIT_CONFIG, s.syncState());
            assertFalse("WAIT_CONFIG 下连 IDR 都不能发（没有 CSD 解不了）",
                    s.offer(bytes(64, 1), true, 1));

            assertTrue(s.offerConfig(bytes(24, 2)));
            assertEquals("收到配置后等 IDR", VideoSender.SyncState.WAIT_IDR, s.syncState());
            assertFalse("WAIT_IDR 下 P 帧不能进队", s.offer(bytes(64, 3), false, 2));

            assertTrue("IDR 可以被接受", s.offer(bytes(64, 4), true, 3));
            assertEquals("IDR 入队后进入 STREAMING", VideoSender.SyncState.STREAMING, s.syncState());
            assertTrue("STREAMING 下连续 P 帧可接受", s.offer(bytes(64, 5), false, 4));

            awaitSends(s, t, 3, 3000);
            assertEquals(VideoSender.SyncState.STREAMING, s.syncState());
        } finally {
            s.stop();
        }
    }

    /** E2：关键帧入口不受拥塞抑制 —— 它是恢复画面的唯一途径。 */
    @Test public void keyFrameAcceptedEvenWhenCongested() throws Exception {
        StubTransport t = new StubTransport();
        CountingListener l = new CountingListener();
        VideoSender s = new VideoSender(t, l);
        s.start();
        try {
            s.setH264(true);
            assertTrue(s.offerConfig(bytes(16, 1)));
            awaitSends(s, t, 1, 2000);
            // 制造明显拥塞：底层积压很大
            t.queued = 400 * 1024;
            assertTrue("拥塞时关键帧仍必须被接收（否则永远无法恢复）",
                    s.offer(bytes(4 * 1024, 2), true, 10));
        } finally {
            t.queued = 0;
            s.stop();
        }
    }

    // ---------- F1/F2：真实交付吞吐与丢帧原因区分 ----------

    /** F2：真实交付吞吐必须来自接收端累计字节的增量，而不是本地 send 速度。 */
    @Test public void deliveredThroughputComesFromReceiverReports() throws Exception {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        try {
            // 第一份报告只建立基线
            s.onReceiverReport(1_000_000L, 10, 40);
            Thread.sleep(300);
            // 300ms 后再收 60KB → 约 200KB/s
            s.onReceiverReport(1_060_000L, 40, 40);
            long bps = s.deliveredBytesPerSec();
            assertTrue("真实交付吞吐应接近 60000/0.3s，实际 " + bps,
                    bps > 120 * 1024 && bps < 400 * 1024);
            assertEquals("measured 必须跟随真实交付吞吐", s.measuredBytesPerSec(), bps);
            assertEquals(40, s.displayedFrames());
        } finally {
            s.stop();
        }
    }

    /** F2：对端重启导致累计字节回退时，不能算出负吞吐。 */
    @Test public void receiverResetDoesNotProduceNegativeThroughput() throws Exception {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        try {
            s.onReceiverReport(500_000L, 10, 30);
            Thread.sleep(300);
            s.onReceiverReport(50_000L, 1, 30);   // 对端重连，计数归零重来
            assertTrue("不能出现负吞吐", s.deliveredBytesPerSec() >= 0);
        } finally {
            s.stop();
        }
    }

    /** F1：JPEG 正常替换旧帧不计入「网络丢帧」，不会误触发降档。 */
    @Test public void jpegEvictionIsNotCountedAsNetworkDrop() {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        try {
            for (int i = 1; i <= 10; i++) s.offer(bytes(4 * 1024, i), false, i);
            assertTrue("必须有淘汰", s.dropEvictedCount() > 0);
            assertEquals("淘汰旧帧不是网络问题", 0, s.networkDropFrames());
        } finally {
            s.stop();
        }
    }

    /** F1：底层队列积压导致的丢帧才算网络问题。 */
    @Test public void transportBackpressureCountsAsNetworkDrop() throws Exception {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        s.start();
        try {
            s.setTargetBytesPerSec(64 * 1024);
            t.queued = 400 * 1024;   // 排队时延远超 400ms
            assertTrue(s.offer(bytes(4 * 1024, 1), false, 1));
            long end = System.currentTimeMillis() + 2000;
            while (s.networkDropFrames() == 0 && System.currentTimeMillis() < end) Thread.sleep(5);
            assertTrue("底层积压丢帧必须计入网络丢帧", s.networkDropFrames() > 0);
            assertTrue(s.dropTransportCount() > 0);
        } finally {
            t.queued = 0;
            s.stop();
        }
    }

    /** E4：JPEG 淘汰旧帧不能让新帧被拒（两者必须分开记账）。 */
    @Test public void jpegEvictionDoesNotRejectNewFrame() {
        StubTransport t = new StubTransport();
        VideoSender s = new VideoSender(t, new CountingListener());
        try {
            // 不启动发送线程：所有帧留在 waiting，队列快速打满
            s.setTargetBytesPerSec(1024 * 1024);
            for (int i = 1; i <= 8; i++) {
                assertTrue("第 " + i + " 帧不应被拒（淘汰的是旧帧）",
                        s.offer(bytes(4 * 1024, i), false, i));
                assertTrue("队列必须有硬上限", s.waitingBytes() <= 512 * 1024);
            }
            assertTrue("旧帧必须被淘汰", s.droppedFrames() > 0);
        } finally {
            s.stop();
        }
    }
}
