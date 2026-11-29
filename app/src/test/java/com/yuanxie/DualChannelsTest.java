package com.yuanxie;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/**
 * v11 阶段 D/H：双通道能力协商失败时必须回退 legacy。
 *
 * 真连不了中继（本机不部署 Worker）：open() 后连接失败 → 状态 FAILED →
 * sendControl/sendMediaBytes 全部拒绝 → 上层 Signal 仍走 legacy 单通道。
 */
public class DualChannelsTest {

    @Test public void disabledSwitchKeepsLegacy() throws Exception {
        // v12 A：总开关已关闭时 open() 完全不创建连接 —— Legacy-only 对照版本。
        DualChannels d = new DualChannels("wss://nonexistent-host-invalid.invalid",
                "testroom", "guest", new DualChannels.Callbacks() {
            @Override public void onControlText(JSONObject o) {}
            @Override public void onMediaBinary(byte[] b) {}
            @Override public void onState(DualChannels.State st, String why) {}
        });
        try {
            d.open();
            assertEquals("总开关关闭时不得创建任何连接，状态保持 LEGACY",
                    DualChannels.State.LEGACY, d.state());
            Thread.sleep(500);
            assertEquals(DualChannels.State.LEGACY, d.state());
            // 一切发送都被拒绝：上层必须走 legacy。
            assertFalse(d.sendControl(new JSONObject()));
            assertFalse(d.sendMediaBytes(new byte[]{1, 2, 3}));
            assertFalse(d.sendMediaFrame(java.util.Arrays.asList(new byte[]{1})));
        } finally {
            d.destroy();
        }
    }

    @Test public void disabledSwitchNeverCreatesConnections() throws Exception {
        assertFalse("v12 A：双通道总开关必须默认关闭", Signal.DUAL_CHANNEL_ENABLED);
        // 即使 open() 被误调用，也绝不能发出任何网络请求或改变状态。
        DualChannels d = new DualChannels("wss://nonexistent-host-invalid.invalid",
                "testroom", "guest", new DualChannels.Callbacks() {
                    @Override public void onControlText(JSONObject o) {}
                    @Override public void onMediaBinary(byte[] b) {}
                    @Override public void onState(DualChannels.State st, String why) {}
                });
        try {
            d.open();
            d.open(); // 重复调用同样安全
            assertEquals(DualChannels.State.LEGACY, d.state());
        } finally {
            d.destroy();
        }
    }

    @Test public void notReadyRejectsAllSends() throws Exception {
        // 未 open 的实例：状态 LEGACY，所有发送口拒绝（上层不会误用）。
        DualChannels d = new DualChannels("wss://x.invalid", "testroom", "guest",
                new DualChannels.Callbacks() {
                    @Override public void onControlText(JSONObject o) {}
                    @Override public void onMediaBinary(byte[] b) {}
                    @Override public void onState(DualChannels.State st, String why) {}
                });
        try {
            assertEquals(DualChannels.State.LEGACY, d.state());
            assertFalse(d.sendControl(new JSONObject()));
            assertFalse(d.sendMediaBytes(new byte[]{1}));
            assertTrue(d.rttP50Ms() < 0); // 没有样本
        } finally {
            d.destroy();
        }
    }
}