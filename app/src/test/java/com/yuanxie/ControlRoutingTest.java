package com.yuanxie;

import org.json.JSONObject;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * v13.2 触控消息路由分类（Signal.isControlMessage）。
 *
 * 只有 touchDown / touchMove / touchUp / touchCancel / touchAck 允许走 control；
 * 视频、音频、vack、ping/pong、能力协商等一切原有协议继续走 legacy。
 */
public class ControlRoutingTest {

    private static JSONObject cmd(String type) throws Exception {
        JSONObject o = new JSONObject();
        o.put("tag", "cmd");
        o.put("type", type);
        return o;
    }

    private static JSONObject tag(String tag, String type) throws Exception {
        JSONObject o = new JSONObject();
        o.put("tag", tag);
        if (type != null) o.put("type", type);
        return o;
    }

    @Test public void touchDownMoveUpCancelAreControlMessages() throws Exception {
        assertTrue(Signal.isControlMessage(cmd("touchDown")));
        assertTrue(Signal.isControlMessage(cmd("touchMove")));
        assertTrue(Signal.isControlMessage(cmd("touchUp")));
        assertTrue(Signal.isControlMessage(cmd("touchCancel")));
        assertTrue("整屏坐标也走 control",
                Signal.isControlMessage(tag("tapScreen", "touchMove")));
    }

    @Test public void touchAckIsControlMessage() throws Exception {
        JSONObject o = tag("touchAck", null);
        o.put("gestureId", "g1");
        o.put("sequence", 3);
        o.put("stage", "RECEIVED");
        assertTrue(Signal.isControlMessage(o));
    }

    @Test public void legacyProtocolStaysOnLegacy() throws Exception {
        assertFalse("vack 是视频交付确认，不能占控制通道", Signal.isControlMessage(tag("vack", null)));
        assertFalse(Signal.isControlMessage(tag("ping", null)));
        assertFalse(Signal.isControlMessage(tag("pong", null)));
        assertFalse(Signal.isControlMessage(tag("hello", null)));
        assertFalse(Signal.isControlMessage(tag("videoCap", null)));
        assertFalse(Signal.isControlMessage(tag("videoMode", null)));
        assertFalse(Signal.isControlMessage(tag("keyframe", null)));
        assertFalse(Signal.isControlMessage(tag("peer", null)));
        assertFalse(Signal.isControlMessage(tag("ready", null)));
        assertFalse(Signal.isControlMessage(tag("shareStop", null)));
    }

    @Test public void oneShotCommandsStayOnLegacy() throws Exception {
        assertFalse("单击/长按/旧滑动不是连续触控协议", Signal.isControlMessage(cmd("tap")));
        assertFalse(Signal.isControlMessage(cmd("long")));
        assertFalse(Signal.isControlMessage(cmd("swipe")));
        assertFalse(Signal.isControlMessage(tag("swipeScreen", null)));
        assertFalse(Signal.isControlMessage(tag("back", null)));
        assertFalse(Signal.isControlMessage(tag("home", null)));
    }

    @Test public void nullAndEmptyAreLegacy() {
        assertFalse(Signal.isControlMessage(null));
        assertFalse(Signal.isControlMessage(new JSONObject()));
    }
}
