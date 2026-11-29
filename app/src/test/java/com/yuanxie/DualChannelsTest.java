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

    @Test public void failedNegotiationFallsBackToLegacy() throws Exception {
        // 指向一个不可能连上的地址：握手立刻失败。
        DualChannels d = new DualChannels("wss://nonexistent-host-invalid.invalid",
                "testroom", "guest", new DualChannels.Callbacks() {
            @Override public void onControlText(JSONObject o) {}
            @Override public void onMediaBinary(byte[] b) {}
            @Override public void onState(DualChannels.State st, String why) {}
        });
        try {
            d.open();
            // 连接失败应很快进入 FAILED（最多几秒）；一直等到状态离开 SWITCHING。
            long deadline = System.currentTimeMillis() + 15000;
            while (d.state() == DualChannels.State.SWITCHING
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(100);
            }
            assertEquals("协商失败必须回退 legacy（FAILED），不允许半切换",
                    DualChannels.State.FAILED, d.state());
            // 双通道未就绪：一切发送都被拒绝，绝不隐式回退到单通道路径。
            assertFalse(d.sendControl(new JSONObject()));
            assertFalse(d.sendMediaBytes(new byte[]{1, 2, 3}));
            assertFalse(d.sendMediaFrame(java.util.Arrays.asList(new byte[]{1})));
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