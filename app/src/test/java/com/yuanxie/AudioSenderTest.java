package com.yuanxie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 有界音频队列：满了丢最旧、过期不补发、发送失败只计数。
 * 目标只有一个 —— 声音永远不能长期积压，更不能拖慢画面。
 */
public class AudioSenderTest {

    static final class Recorder implements AudioSender.Transport {
        final List<byte[]> sent = Collections.synchronizedList(new ArrayList<>());
        volatile boolean ok = true;

        @Override public boolean send(byte[] packet) {
            if (!ok) return false;
            sent.add(packet);
            return true;
        }
    }

    private static byte[] pcm(int n) {
        byte[] b = new byte[n];
        java.util.Arrays.fill(b, (byte) 1);
        return b;
    }

    @Test public void queueIsBoundedAndDropsOldest() {
        AudioSender s = new AudioSender(pkt -> true);
        try {
            for (int i = 0; i < 10; i++) {
                assertTrue(s.offer(pcm(320)));
            }
            assertEquals("队列不得超过上限", AudioSender.MAX_PACKETS, s.queuedPackets());
            assertEquals("超出的包应按最旧丢弃", 10 - AudioSender.MAX_PACKETS,
                    s.droppedFullPackets());
            assertEquals(0, s.sentPackets());
        } finally {
            s.stop();
        }
    }

    @Test public void emptyPacketIsIgnored() {
        AudioSender s = new AudioSender(pkt -> true);
        try {
            assertFalse(s.offer(null));
            assertFalse(s.offer(new byte[0]));
            assertEquals(0, s.queuedPackets());
        } finally {
            s.stop();
        }
    }

    @Test public void sendsQueuedPacketsInOrder() throws Exception {
        Recorder r = new Recorder();
        AudioSender s = new AudioSender(r::send);
        s.start();
        try {
            for (int i = 0; i < 3; i++) assertTrue(s.offer(pcm(100 + i)));
            long end = System.currentTimeMillis() + 2000;
            while (r.sent.size() < 3 && System.currentTimeMillis() < end) Thread.sleep(5);
            assertEquals(3, r.sent.size());
            assertEquals(100, r.sent.get(0).length);
            assertEquals(101, r.sent.get(1).length);
            assertEquals(102, r.sent.get(2).length);
            assertEquals(3, s.sentPackets());
        } finally {
            s.stop();
        }
    }

    /** 采集到的包如果已经过期，宁可不发，也不能让对方听到越来越延后的声音。 */
    @Test public void stalePacketIsDroppedNotSent() throws Exception {
        Recorder r = new Recorder();
        AudioSender s = new AudioSender(r::send);
        try {
            // 先入队、再超时、最后才启动发送线程：等价于「链路卡了 500ms」。
            assertTrue(s.offer(pcm(320)));
            Thread.sleep(AudioSender.MAX_AGE_MS + 150);
            s.start();
            long end = System.currentTimeMillis() + 1000;
            while (s.droppedStalePackets() == 0 && System.currentTimeMillis() < end) {
                Thread.sleep(10);
            }
            assertEquals("过期包不能发出去", 0, r.sent.size());
            assertTrue(s.droppedStalePackets() > 0);
        } finally {
            s.stop();
        }
    }

    @Test public void failedSendIsCountedNotRetried() throws Exception {
        Recorder r = new Recorder();
        r.ok = false;
        AudioSender s = new AudioSender(r::send);
        s.start();
        try {
            assertTrue(s.offer(pcm(320)));
            long end = System.currentTimeMillis() + 2000;
            while (s.failedPackets() == 0 && System.currentTimeMillis() < end) Thread.sleep(5);
            assertEquals(1, s.failedPackets());
            assertEquals("失败不重试，队列必须已清空", 0, s.queuedPackets());
        } finally {
            s.stop();
        }
    }

    @Test public void stopClearsQueue() {
        AudioSender s = new AudioSender(pkt -> true);
        s.start();
        s.offer(pcm(320));
        s.stop();
        assertEquals(0, s.queuedPackets());
    }
}
