package com.yuanxie;

import org.json.JSONObject;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * v13.1 控制通道握手测试。
 *
 * 重点：两端 nonce 不同、ACK 必须原样回显、generation 拒绝旧回调、
 * 打开顺序不影响结果、角色/房间/版本不合法时不确认。
 */
public class ControlHandshakeTest {

    private static JSONObject msg(String tag, String role, String room, String nonce,
                                  long gen, int version) throws Exception {
        JSONObject o = new JSONObject();
        o.put("tag", tag);
        o.put("t", tag);
        o.put("channel", "control");
        o.put("role", role);
        o.put("room", room);
        o.put("nonce", nonce);
        o.put("gen", gen);
        o.put("v", version);
        return o;
    }

    private static ControlHandshake hs(String role, String room, String fixedNonce) {
        return new ControlHandshake(role, room, () -> fixedNonce);
    }

    @Test public void openedButNotAckedIsNotReady() {
        ControlHandshake h = hs("guest", "room1", "nonce-g");
        h.begin(1, 1000);
        assertFalse(h.ready());
        assertFalse(h.timedOut(1000 + ControlHandshake.HELLO_TIMEOUT_MS - 1));
        assertTrue(h.timedOut(1000 + ControlHandshake.HELLO_TIMEOUT_MS + 1));
    }

    @Test public void ackThenPeerHelloStillBecomesReady() throws Exception {
        ControlHandshake h = hs("guest", "room1", "nonce-g");
        h.begin(1, 1000);

        assertTrue(h.onAck(msg("controlHelloAck", "host", "room1", "nonce-g", 1, 2)));
        assertFalse("只收到自己的 ACK 还不能算两端都确认", h.ready());

        String peerNonce = h.onHello(msg("controlHello", "host", "room1", "nonce-h", 7, 2), 1200);
        assertEquals("nonce-h", peerNonce);
        assertTrue(h.ready());
    }

    @Test public void peerHelloThenAckStillBecomesReady() throws Exception {
        ControlHandshake h = hs("guest", "room1", "nonce-g");
        h.begin(1, 1000);

        assertNotNull(h.onHello(msg("controlHello", "host", "room1", "nonce-h", 7, 2), 1100));
        assertFalse(h.ready());
        assertTrue(h.onAck(msg("controlHelloAck", "host", "room1", "nonce-g", 1, 2)));
        assertTrue(h.ready());
    }

    @Test public void ackMustEchoOwnNonce() throws Exception {
        ControlHandshake h = hs("guest", "room1", "nonce-g");
        h.begin(1, 1000);
        h.onHello(msg("controlHello", "host", "room1", "nonce-h", 7, 2), 1100);

        assertFalse("对端 ACK 里的 nonce 不是本轮 localNonce，不能接受",
                h.onAck(msg("controlHelloAck", "host", "room1", "nonce-h", 1, 2)));
        assertFalse(h.ready());
    }

    @Test public void ackFromOldGenerationIsRejected() throws Exception {
        ControlHandshake h = hs("guest", "room1", "nonce-g2");
        h.begin(1, 1000);
        String oldNonce = h.localNonce();
        h.begin(2, 9000);

        assertFalse("旧连接的 ACK 不能污染新连接",
                h.onAck(msg("controlHelloAck", "host", "room1", oldNonce, 1, 2)));
        assertFalse(h.ready());
        assertTrue(h.onAck(msg("controlHelloAck", "host", "room1", "nonce-g2", 2, 2)));
    }

    @Test public void helloWithWrongIdentityIsRejected() throws Exception {
        ControlHandshake h = hs("guest", "room1", "nonce-g");
        h.begin(1, 1000);

        assertNull("同角色不能互认", h.onHello(msg("controlHello", "guest", "room1", "n", 1, 2), 1000));
        assertNull("房间号不符不能确认", h.onHello(msg("controlHello", "host", "room2", "n", 1, 2), 1000));
        assertNull("协议版本不符不能确认", h.onHello(msg("controlHello", "host", "room1", "n", 1, 1), 1000));

        JSONObject noChannel = msg("controlHello", "host", "room1", "n", 1, 2);
        noChannel.put("channel", "legacy");
        assertNull("legacy 通道的消息不能当控制握手", h.onHello(noChannel, 1000));

        assertFalse(h.ready());
        assertNotNull(h.onHello(msg("controlHello", "host", "room1", "n", 1, 2), 1000));
    }

    @Test public void ackEchoesPeerNonceAndGeneration() throws Exception {
        ControlHandshake h = hs("host", "room1", "nonce-host");
        h.begin(5, 1000);
        JSONObject ack = h.ackFor("peer-nonce", 42);
        assertEquals("controlHelloAck", ack.optString("tag"));
        assertEquals("peer-nonce", ack.optString("nonce"));
        assertEquals(42, ack.optLong("gen"));
        assertEquals("control", ack.optString("channel"));
        assertEquals("host", ack.optString("role"));
    }

    @Test public void bothSidesUseIndependentNoncesAndBothBecomeReady() throws Exception {
        ControlHandshake host = hs("host", "room1", "nonce-host");
        ControlHandshake guest = hs("guest", "room1", "nonce-guest");
        host.begin(1, 1000);
        guest.begin(1, 1000);

        assertNotEquals(host.localNonce(), guest.localNonce(), "两端 nonce 本来就不同");

        // 模拟两条连接互相交换 hello / ack
        String hostSees = host.onHello(guest.hello(), 1000);
        String guestSees = guest.onHello(host.hello(), 1000);
        assertEquals("nonce-guest", hostSees);
        assertEquals("nonce-host", guestSees);

        // 每端都必须收到「对端回显自己 nonce」的 ACK
        assertTrue(host.onAck(guest.ackFor(guestSees, host.generation())));
        assertTrue(guest.onAck(host.ackFor(hostSees, guest.generation())));

        assertTrue(host.ready());
        assertTrue(guest.ready());
    }

    @Test public void failResetsReadyImmediately() throws Exception {
        ControlHandshake h = hs("guest", "room1", "nonce-g");
        h.begin(1, 1000);
        String n = h.onHello(msg("controlHello", "host", "room1", "nonce-h", 1, 2), 1000);
        h.onAck(msg("controlHelloAck", "host", "room1", "nonce-g", 1, 2));
        assertNotNull(n);
        assertTrue(h.ready());

        h.fail("连接断开");
        assertFalse(h.ready());
        assertEquals("连接断开", h.lastError());
    }

    @Test public void beginRegeneratesNoncePerAttempt() {
        ControlHandshake h = new ControlHandshake("guest", "room1");
        String a = h.begin(1, 1000);
        String b = h.begin(2, 2000);
        assertFalse(a.isEmpty());
        assertFalse(b.isEmpty());
        assertNotEquals(a, b);
        assertEquals(2, h.generation());
    }
}
