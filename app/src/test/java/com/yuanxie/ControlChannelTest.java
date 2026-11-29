package com.yuanxie;

import org.json.JSONObject;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * v13.1 独立控制通道测试（纯 JVM，Fake Link）。
 *
 * 覆盖：Worker 能力不满足时保持 Legacy、握手未完成不发触控、
 * 双向握手完成才切换、断线/确认超时/无响应回退、
 * 旧 generation 回调不污染新连接、重连后不补发旧消息。
 */
public class ControlChannelTest {

    // ---------- 测试替身 ----------

    private static final class FakeClock implements LongSupplier {
        long now = 1_000_000L;
        @Override public long getAsLong() { return now; }
        void advance(long ms) { now += ms; }
    }

    private static final class FakeLink implements ControlChannel.Link {
        final ControlChannel.Caps caps;
        final List<JSONObject> sent = new ArrayList<>();
        ControlChannel.Events events;
        long gen = -1;
        boolean open;
        boolean failSend;
        int openCalls;
        long queued;

        FakeLink(ControlChannel.Caps caps) { this.caps = caps; }

        @Override public synchronized void open(long generation, ControlChannel.Events e) {
            gen = generation;
            events = e;
            open = true;
            openCalls++;
        }

        @Override public synchronized boolean send(long generation, String text) {
            if (generation != gen || !open || failSend) return false;
            try {
                sent.add(new JSONObject(text));
            } catch (Throwable t) {
                return false;
            }
            return true;
        }

        @Override public synchronized void close() { open = false; }

        @Override public long queuedBytes() { return queued; }

        @Override public ControlChannel.Caps capabilities() { return caps; }

        synchronized void fireOpen() { events.onOpen(gen); }
        synchronized void fireText(JSONObject o) { events.onText(gen, o.toString()); }
        synchronized void fireClose(String why) { events.onClosed(gen, why); }

        synchronized JSONObject find(String tag) {
            for (JSONObject o : sent) {
                if (tag.equals(o.optString("tag", o.optString("t", "")))) return o;
            }
            return null;
        }

        synchronized List<JSONObject> snapshot() { return new ArrayList<>(sent); }

        synchronized int countTag(String tag) {
            int n = 0;
            for (JSONObject o : sent) {
                if (tag.equals(o.optString("tag", o.optString("t", "")))) n++;
            }
            return n;
        }

        synchronized int countType(String type) {
            int n = 0;
            for (JSONObject o : sent) {
                if (type.equals(o.optString("type", ""))) n++;
            }
            return n;
        }
    }

    private static ControlChannel.Caps supportedCaps() {
        return new ControlChannel.Caps(true, ControlHandshake.PROTOCOL_VERSION,
                "abcdef1234567890", "");
    }

    private static JSONObject hello(String role, String room, String nonce, long gen) throws Exception {
        JSONObject o = new JSONObject();
        o.put("tag", "controlHello");
        o.put("t", "controlHello");
        o.put("channel", "control");
        o.put("role", role);
        o.put("room", room);
        o.put("nonce", nonce);
        o.put("gen", gen);
        o.put("v", ControlHandshake.PROTOCOL_VERSION);
        return o;
    }

    private static JSONObject ack(String role, String room, String nonce, long gen) throws Exception {
        JSONObject o = hello(role, room, nonce, gen);
        o.put("tag", "controlHelloAck");
        o.put("t", "controlHelloAck");
        return o;
    }

    private static void await(String what, BooleanSupplier cond) {
        long deadline = System.currentTimeMillis() + 4000;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            try { Thread.sleep(10); } catch (InterruptedException e) { return; }
        }
        fail("等待超时：" + what);
    }

    /** 完成一次双向握手，返回 null。 */
    private static void becomeReady(FakeLink link, ControlChannel ch) throws Exception {
        await("建立连接", () -> link.openCalls == 1);
        link.fireOpen();
        await("发出 controlHello", () -> link.find("controlHello") != null);
        JSONObject own = link.find("controlHello");
        String ownNonce = own.optString("nonce");
        long ownGen = own.optLong("gen");

        link.fireText(hello("host", "room1", "peer-nonce", 1));
        link.fireText(ack("host", "room1", ownNonce, ownGen));
        assertTrue("双向握手完成后必须就绪", ch.ready());
    }

    // ---------- 能力校验 ----------

    @Test public void unsupportedWorkerKeepsLegacyAndNeverOpensSocket() throws Exception {
        FakeLink link = new FakeLink(new ControlChannel.Caps(false, 2, "abcdef1", ""));
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, new FakeClock());
        ch.start();
        await("能力查询结束", () -> ch.lastReason().contains("未声明"));
        assertEquals(0, link.openCalls);
        assertFalse(ch.ready());
        assertTrue(ch.stateLabel().startsWith("LEGACY"));
        ch.stop();
    }

    @Test public void oldProtocolVersionKeepsLegacy() throws Exception {
        FakeLink link = new FakeLink(new ControlChannel.Caps(true, 1, "abcdef1", ""));
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, new FakeClock());
        ch.start();
        await("能力查询结束", () -> ch.lastReason().contains("协议版本"));
        assertEquals(0, link.openCalls);
        ch.stop();
    }

    @Test public void unconfirmedWorkerCommitKeepsLegacy() throws Exception {
        for (String bad : new String[]{"", "unknown", "dev", "abc"}) {
            FakeLink link = new FakeLink(new ControlChannel.Caps(true, 2, bad, ""));
            ControlChannel ch = new ControlChannel("guest", "room1", link, null, new FakeClock());
            ch.start();
            await("能力查询结束", () -> ch.lastReason().contains("版本"));
            assertEquals("workerCommit=" + bad + " 不能被当成可确认版本", 0, link.openCalls);
            ch.stop();
        }
    }

    // ---------- 握手 ----------

    @Test public void noTouchIsSentBeforeHandshakeCompletes() throws Exception {
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, new FakeClock());
        ch.start();
        await("建立连接", () -> link.openCalls == 1);
        link.fireOpen();
        await("发出 controlHello", () -> link.find("controlHello") != null);

        assertFalse("只有自己发了 hello 还不能用", ch.ready());
        assertFalse(ch.sendControlMessage(down("g1")));
        assertTrue(ch.unavailableCount() >= 1);
        assertEquals("握手未完成时不能把触控塞进任何队列", 0, link.countType("touchDown"));
        ch.stop();
    }

    @Test public void mutualHandshakeEnablesControl() throws Exception {
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, new FakeClock());
        ch.start();
        becomeReady(link, ch);
        assertEquals("CONTROL", ch.pathLabel());
        assertTrue(ch.sendControlMessage(down("g1")));
        assertEquals(1, link.countType("touchDown"));
        assertTrue(ch.detailLine().contains("CONTROL"));
        ch.stop();
    }

    @Test public void onlyPeerHelloIsNotEnough() throws Exception {
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, new FakeClock());
        ch.start();
        await("建立连接", () -> link.openCalls == 1);
        link.fireOpen();
        await("发出 controlHello", () -> link.find("controlHello") != null);
        link.fireText(hello("host", "room1", "peer-nonce", 1));

        assertFalse("还没收到自己的 ACK，不能切换路径", ch.ready());
        assertFalse(ch.sendControlMessage(down("g1")));
        ch.stop();
    }

    @Test public void wrongNonceAckDoesNotEnableControl() throws Exception {
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, new FakeClock());
        ch.start();
        await("建立连接", () -> link.openCalls == 1);
        link.fireOpen();
        await("发出 controlHello", () -> link.find("controlHello") != null);
        link.fireText(hello("host", "room1", "peer-nonce", 1));
        link.fireText(ack("host", "room1", "wrong-nonce", 1));

        assertFalse(ch.ready());
        ch.stop();
    }

    // ---------- 断线与回退 ----------

    @Test public void controlDropFallsBackToLegacyImmediately() throws Exception {
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, new FakeClock());
        ch.start();
        becomeReady(link, ch);

        link.fireClose("连接断开");
        assertFalse(ch.ready());
        assertEquals("LEGACY", ch.pathLabel());
        assertEquals(1, ch.fallbackCount());
        assertTrue("诊断必须明确显示已经回退", ch.stateLabel().contains("已回退"));
        assertTrue(ch.detailLine().contains("回退 1"));
        assertFalse("回退后触控必须交给 legacy", ch.sendControlMessage(down("g2")));
        ch.stop();
    }

    @Test public void handshakeTimeoutAbortsAndRetriesWithoutAffectingLegacy() throws Exception {
        FakeClock clock = new FakeClock();
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, clock);
        ch.start();
        await("建立连接", () -> link.openCalls == 1);
        link.fireOpen();

        clock.advance(ControlHandshake.HELLO_TIMEOUT_MS + 500);
        await("握手超时中止", () -> !link.open && ch.lastReason().contains("握手超时"));
        assertEquals("握手没完成过，不算回退", 0, ch.fallbackCount());

        clock.advance(3000);
        await("自动重试", () -> link.openCalls == 2);
        ch.stop();
    }

    @Test public void ackTimeoutFallsBackToLegacy() throws Exception {
        FakeClock clock = new FakeClock();
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, clock);
        ch.start();
        becomeReady(link, ch);

        assertTrue(ch.sendControlMessage(down("g1")));
        clock.advance(ControlChannel.ACK_TIMEOUT_MS + 200);
        await("确认超时回退", () -> ch.fallbackCount() == 1);

        assertFalse(ch.ready());
        assertTrue(ch.lastFallbackReason().contains("确认超时"));
        assertEquals(1, ch.ackTimeoutCount());
        ch.stop();
    }

    @Test public void silentConnectionFallsBackOnLivenessTimeout() throws Exception {
        FakeClock clock = new FakeClock();
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, clock);
        ch.start();
        becomeReady(link, ch);

        clock.advance(ControlChannel.LIVE_TIMEOUT_MS + 500);
        await("无响应回退", () -> ch.fallbackCount() == 1);
        assertTrue(ch.lastFallbackReason().contains("无响应"));
        ch.stop();
    }

    @Test public void sendFailureFallsBackWithoutCountingAsSent() throws Exception {
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, new FakeClock());
        ch.start();
        becomeReady(link, ch);

        link.failSend = true;
        assertFalse(ch.sendControlMessage(down("g1")));
        assertEquals(0, ch.sendCount());
        assertEquals(1, ch.sendFailCount());
        ch.stop();
    }

    // ---------- generation 与重连 ----------

    @Test public void staleGenerationCallbacksCannotPolluteNewConnection() throws Exception {
        FakeClock clock = new FakeClock();
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, clock);
        ch.start();
        becomeReady(link, ch);

        ControlChannel.Events oldEvents = link.events;
        long oldGen = link.gen;
        JSONObject oldHello = link.find("controlHello");

        link.fireClose("连接断开");
        clock.advance(3000);
        await("重连", () -> link.openCalls == 2);
        link.fireOpen();

        long before = ch.staleEventCount();
        oldEvents.onText(oldGen, ack("host", "room1", oldHello.optString("nonce"),
                oldHello.optLong("gen")).toString());
        oldEvents.onClosed(oldGen, "迟到的关闭");
        assertTrue("旧 generation 的回调必须被拒绝", ch.staleEventCount() > before);

        assertFalse("旧 ACK 不能把新连接置为就绪", ch.ready());
        ch.stop();
    }

    @Test public void noOldTouchIsReplayedAfterReconnect() throws Exception {
        FakeClock clock = new FakeClock();
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, clock);
        ch.start();
        becomeReady(link, ch);

        link.fireClose("连接断开");
        for (int i = 0; i < 5; i++) {
            assertFalse("断线期间不能把触控登记为已发送", ch.sendControlMessage(down("g" + i)));
        }

        clock.advance(3000);
        await("重连", () -> link.openCalls == 2);
        link.fireOpen();
        await("新连接发出 hello", () -> link.countTag("controlHello") == 2);

        assertEquals("重连后绝不能补发旧手势", 0, link.countType("touchDown"));
        ch.stop();
    }

    @Test public void allTouchFramesAndAckUseControlWhenReady() throws Exception {
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, new FakeClock());
        ch.start();
        becomeReady(link, ch);

        assertTrue(ch.sendControlMessage(down("g1")));
        assertTrue(ch.sendControlMessage(touch("touchMove", "g1", 1)));
        assertTrue(ch.sendControlMessage(touch("touchUp", "g1", 2)));
        assertTrue(ch.sendControlMessage(touch("touchCancel", "g2", 0)));
        assertTrue(ch.sendControlMessage(touchAck("g1", 0)));

        assertEquals(1, link.countType("touchDown"));
        assertEquals(1, link.countType("touchMove"));
        assertEquals(1, link.countType("touchUp"));
        assertEquals(1, link.countType("touchCancel"));
        assertEquals(1, link.countTag("touchAck"));
        assertEquals(5, ch.sendCount());
        ch.stop();
    }

    @Test public void touchAckKeepsDownWatchdogHappy() throws Exception {
        FakeClock clock = new FakeClock();
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, clock);
        ch.start();
        becomeReady(link, ch);

        assertTrue(ch.sendControlMessage(down("g1")));
        link.fireText(touchAck("g1", 0));
        clock.advance(ControlChannel.ACK_TIMEOUT_MS + 500);

        // 给看门狗至少两个 tick 的时间，确认不会误判
        Thread.sleep(600);
        assertTrue("收到 touchAck 后不能因为 DOWN 超时而回退", ch.ready());
        assertEquals(0, ch.fallbackCount());
        ch.stop();
    }

    @Test public void downUpCancelFallBackToLegacyAfterControlDies() throws Exception {
        FakeClock clock = new FakeClock();
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, clock);
        ch.start();
        becomeReady(link, ch);

        assertTrue("DOWN 先走 control", ch.sendControlMessage(down("g1")));
        link.fireClose("连接断开");

        // 返回 false = 调用方必须改走 legacy，不能静默吞掉 UP/CANCEL
        assertFalse(ch.sendControlMessage(touch("touchUp", "g1", 1)));
        assertFalse(ch.sendControlMessage(touch("touchCancel", "g2", 0)));
        assertFalse(ch.sendControlMessage(touch("touchMove", "g1", 2)));

        clock.advance(3000);
        await("重连", () -> link.openCalls == 2);
        link.fireOpen();
        await("新 hello", () -> link.countTag("controlHello") == 2);
        assertEquals("重连后不能补发断线期间的事件", 1, link.countType("touchDown"));
        assertEquals(0, link.countType("touchUp"));
        assertEquals(0, link.countType("touchCancel"));
        ch.stop();
    }

    @Test public void readyChannelNotifiesUnavailableExactlyOnceOnDrop() throws Exception {
        final List<String> reasons = new ArrayList<>();
        ControlChannel.Listener listener = new ControlChannel.Listener() {
            @Override public void onMessage(JSONObject obj) {}
            @Override public void onUnavailable(String why) {
                synchronized (reasons) { reasons.add(why); }
            }
        };
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, listener, new FakeClock());
        ch.start();
        becomeReady(link, ch);

        link.fireClose("连接断开");
        await("通知上层控制通道失效", () -> {
            synchronized (reasons) { return reasons.size() == 1; }
        });
        // 之后再来的关闭回调不能重复通知
        link.fireClose("又断一次");
        Thread.sleep(450);
        synchronized (reasons) {
            assertEquals(1, reasons.size());
            assertTrue(reasons.get(0).contains("断开"));
        }
        ch.stop();
    }

    @Test public void peerComingOnlineTriggersHelloResend() throws Exception {
        FakeLink link = new FakeLink(supportedCaps());
        ControlChannel ch = new ControlChannel("guest", "room1", link, null, new FakeClock());
        ch.start();
        await("建立连接", () -> link.openCalls == 1);
        link.fireOpen();
        await("首次 hello", () -> link.countTag("controlHello") == 1);

        JSONObject offline = new JSONObject();
        offline.put("tag", "peer");
        offline.put("online", false);
        offline.put("channel", "control");
        link.fireText(offline);
        assertEquals("对端下线不能触发补发", 1, link.countTag("controlHello"));

        JSONObject online = new JSONObject();
        online.put("tag", "peer");
        online.put("online", true);
        online.put("channel", "control");
        link.fireText(online);
        assertEquals("对端 control 上线后必须补发 hello", 2, link.countTag("controlHello"));

        JSONObject own = link.find("controlHello");
        link.fireText(hello("host", "room1", "peer-nonce", 1));
        link.fireText(ack("host", "room1", own.optString("nonce"), own.optLong("gen")));
        assertTrue(ch.ready());
        ch.stop();
    }

    private static JSONObject touch(String type, String gid, int seq) throws Exception {
        JSONObject o = new JSONObject();
        o.put("tag", "cmd");
        o.put("type", type);
        o.put("gestureId", gid);
        o.put("sequence", seq);
        o.put("x", 0.5);
        o.put("y", 0.5);
        return o;
    }

    private static JSONObject touchAck(String gid, int seq) throws Exception {
        JSONObject o = new JSONObject();
        o.put("tag", "touchAck");
        o.put("gestureId", gid);
        o.put("sequence", seq);
        o.put("stage", "RECEIVED");
        return o;
    }

    private static JSONObject down(String gid) throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", "touchDown");
        o.put("gestureId", gid);
        o.put("sequence", 0);
        o.put("x", 0.5);
        o.put("y", 0.5);
        return o;
    }
}
