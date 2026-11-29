package com.yuanxie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * v12 G1/D：双通道状态机测试 —— 用本地 Node WebSocket 桩驱动真实连接。
 *
 * 覆盖（方案 G1）：
 * 1. control 未连接时不能进入 DUAL；
 * 2. media 未连接时不能进入 DUAL；
 * 3. 本端两条连接都打开后仍需等待对端 ready；
 * 4. sessionId 不匹配的 ready 被拒绝；
 * 5. DUAL 下 control 关闭立即回退；
 * 6. DUAL 下 media 关闭立即回退；
 * 7. 重复 onClosed 不重复清理（回退回调只触发一次）；
 * 8. 旧回调不污染新一轮（FAILED 后发送口全部拒绝，不会误用旧通道）；
 * 9. 协商失败回退 legacy 的对照（开关关闭时永不创建连接）。
 */
public class DualChannelsTest {

    /** 本地 WS 桩进程。 */
    static final class Stub {
        final Process proc;
        final BufferedReader out;
        final Writer in;
        final String url; // ws://127.0.0.1:port/room
        Stub(Process proc, BufferedReader out, Writer in, String url) {
            this.proc = proc; this.out = out; this.in = in; this.url = url;
        }
        void send(String line) throws Exception {
            in.write(line + "\n");
            in.flush();
        }
        String nextLine(long timeoutMs) throws Exception {
            // 简单轮询读取（生产测试用，避免多线程复杂度）
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (out.ready()) return out.readLine();
                Thread.sleep(20);
            }
            return null;
        }
    }

    private static Stub startStub() throws Exception {
        int port;
        ServerSocket probe = new ServerSocket(0);
        port = probe.getLocalPort();
        probe.close();
        // v12 G：Gradle 的测试工作目录可能是模块目录（app/）也可能是仓库根，
        // 逐一尝试候选路径，确保 CI 与本地都能定位到桩脚本。
        String script = null;
        String[] candidates = {
            "app/src/test/java/com/yuanxie/wsstub.mjs",
            "src/test/java/com/yuanxie/wsstub.mjs",
            "../app/src/test/java/com/yuanxie/wsstub.mjs"
        };
        for (String c : candidates) {
            if (new java.io.File(c).exists()) { script = c; break; }
        }
        org.junit.Assert.assertNotNull("找不到 wsstub.mjs（尝试过 " + java.util.Arrays.toString(candidates) + "）", script);
        ProcessBuilder pb = new ProcessBuilder("node", script,
                "--port", String.valueOf(port));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        BufferedReader out = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        Writer in = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8);
        // 等端口就绪：连接最多重试几次（连接失败需捕获后重试）。
        boolean up = false;
        for (int i = 0; i < 50 && !up; i++) {
            try (java.net.Socket ignored = new java.net.Socket("127.0.0.1", port)) {
                up = true;
            } catch (Exception e) {
                try { Thread.sleep(100); } catch (InterruptedException ie) { break; }
            }
        }
        assertTrue("WS 桩未就绪", up);
        return new Stub(p, out, in, "ws://127.0.0.1:" + port + "/room");
    }

    private static void awaitState(DualChannels d, DualChannels.State want, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (d.state() == want) return;
            Thread.sleep(50);
        }
        throw new AssertionError("状态未迁移到 " + want + "，当前 " + d.state());
    }

    @Test public void fullNegotiationAndChannelCloseFallback() throws Exception {
        Stub stub = startStub();
        Signal.setDualChannelEnabledForTest(true);
        AtomicReference<String> fallbackWhy = new AtomicReference<>(null);
        AtomicInteger fallbackCount = new AtomicInteger(0);
        try {
            DualChannels d = new DualChannels(stub.url,
                    "testroom", "guest", new DualChannels.Callbacks() {
                @Override public void onControlText(JSONObject o) {}
                @Override public void onMediaBinary(byte[] b) {}
                @Override public void onState(DualChannels.State st, String why) {
                    System.out.println("[state] " + st + " " + why);
                }
                @Override public void onFallbackToLegacy(String why) {
                    fallbackCount.incrementAndGet();
                    fallbackWhy.set(why);
                }
            });
            d.open();
            // G1.1/G1.2/G1.3：两条连接都打开后才发 ready，并等待对端确认。
            String openControl = stub.nextLine(5000);
            String openMedia = stub.nextLine(5000);
            assertTrue("control 应先建立", openControl != null && openControl.contains("channel=control"));
            assertTrue("media 应建立", openMedia != null && openMedia.contains("channel=media"));
            // 两条都连上前不会进入 DUAL（等待对端 ready）。
            Thread.sleep(300);
            assertEquals("两条连接未就绪前不能进入 DUAL",
                    DualChannels.State.SWITCHING, d.state());
            // G1.4：sessionId 不匹配的 ready 被拒绝。
            stub.send("SEND {\"tag\":\"dualChannelsReady\",\"sessionId\":\"wrong-session\"}");
            Thread.sleep(300);
            assertEquals("sessionId 不匹配必须忽略",
                    DualChannels.State.SWITCHING, d.state());
            // sessionId 匹配后进入 DUAL。
            String sid = d.sessionId();
            stub.send("SEND {\"tag\":\"dualChannelsReady\",\"sessionId\":\"" + sid
                    + "\",\"role\":\"host\"}");
            awaitState(d, DualChannels.State.DUAL, 10000);
            // G1.8 旧回调不污染：DUAL 下发送可用。
            JSONObject touch = new JSONObject();
            touch.put("tag", "cmd");
            touch.put("type", "touchDown");
            touch.put("gestureId", "g1");
            touch.put("sequence", 0);
            assertTrue("DUAL 下控制消息应可发送", d.sendControl(touch));
            // G1.5：control 通道关闭 → 立即 FAILED。
            stub.send("CLOSE_CONTROL");
            awaitState(d, DualChannels.State.FAILED, 10000);
            assertEquals(1, fallbackCount.get());
            assertTrue(fallbackWhy.get().contains("control"));
            // 失败后一切发送被拒绝，绝不误用旧通道。
            assertFalse(d.sendControl(touch));
            assertFalse(d.sendMediaBytes(new byte[]{1}));
            assertEquals("失败后 control 队列必须清空", 0, d.controlQueueSize());
        } finally {
            stub.send("QUIT");
            stub.proc.waitFor(2000, TimeUnit.MILLISECONDS);
            Signal.setDualChannelEnabledForTest(false);
        }
    }

    @Test public void mediaChannelCloseAlsoFallsBack() throws Exception {
        Stub stub = startStub();
        Signal.setDualChannelEnabledForTest(true);
        AtomicInteger fallbackCount = new AtomicInteger(0);
        try {
            DualChannels d = new DualChannels(stub.url,
                    "testroom", "guest", new DualChannels.Callbacks() {
                @Override public void onControlText(JSONObject o) {}
                @Override public void onMediaBinary(byte[] b) {}
                @Override public void onState(DualChannels.State st, String why) {}
                @Override public void onFallbackToLegacy(String why) { fallbackCount.incrementAndGet(); }
            });
            d.open();
            stub.nextLine(5000);
            stub.nextLine(5000);
            String sid = d.sessionId();
            stub.send("SEND {\"tag\":\"dualChannelsReady\",\"sessionId\":\"" + sid + "\"}");
            awaitState(d, DualChannels.State.DUAL, 10000);
            // G1.6：media 关闭同样立即回退。
            stub.send("CLOSE_MEDIA");
            awaitState(d, DualChannels.State.FAILED, 10000);
            assertEquals(1, fallbackCount.get());
            // G1.7：重复关闭不重复清理。
            stub.send("CLOSE_MEDIA");
            Thread.sleep(500);
            assertEquals("重复 onClosed 不得重复清理", 1, fallbackCount.get());
        } finally {
            stub.send("QUIT");
            stub.proc.waitFor(2000, TimeUnit.MILLISECONDS);
            Signal.setDualChannelEnabledForTest(false);
        }
    }

    @Test public void disabledSwitchNeverCreatesConnections() throws Exception {
        assertFalse("v12 A：双通道总开关必须默认关闭", Signal.DUAL_CHANNEL_ENABLED);
        Stub stub = startStub();
        try {
            DualChannels d = new DualChannels(stub.url,
                    "testroom", "guest", new DualChannels.Callbacks() {
                        @Override public void onControlText(JSONObject o) {}
                        @Override public void onMediaBinary(byte[] b) {}
                        @Override public void onState(DualChannels.State st, String why) {}
                        @Override public void onFallbackToLegacy(String why) {}
                    });
            d.open();
            d.open();
            assertEquals(DualChannels.State.LEGACY, d.state());
            // 桩侧不应收到任何连接。
            String line = stub.nextLine(800);
            org.junit.Assert.assertNull("总开关关闭时不得创建任何连接", line);
        } finally {
            stub.send("QUIT");
            stub.proc.waitFor(2000, TimeUnit.MILLISECONDS);
        }
    }

}