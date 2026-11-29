package com.yuanxie;

/**
 * 音频档位选择策略（H2/H3）。
 *
 * 目标：网络正常时保持原有音质（16kHz PCM16），带宽不足时才降到 A-law 8kHz，
 * 而且降下去要在稳定一段时间后才升回来，避免每两秒在音质之间来回跳
 * （那比一直用低音质更难受）。
 *
 * 纯逻辑，不碰 Android，可在 JVM 上直接单测。
 */
public final class AudioTierPolicy {

    public enum Tier {
        /** 16kHz 单声道 16bit PCM，约 32KB/s。 */
        PCM16,
        /** 8kHz 单声道 A-law，约 8KB/s，四分之一带宽。 */
        ALAW8
    }

    /** 连续多少拍拥塞才降档。 */
    private static final int DEGRADE_SAMPLES = 2;
    /** 连续多少拍健康才升档。 */
    private static final int UPGRADE_SAMPLES = 8;

    private Tier tier = Tier.PCM16;
    private int congestStreak;
    private int healthyStreak;
    /** 对端是否声明支持 A-law（老客户端为 false，永远保持 PCM16）。 */
    private boolean alawSupported;

    public void setAlawSupported(boolean supported) {
        this.alawSupported = supported;
        if (!supported) {
            // 对端不支持就只能用 PCM16，即使链路差也不能发它解不了的东西
            tier = Tier.PCM16;
            congestStreak = 0;
            healthyStreak = 0;
        }
    }

    public boolean alawSupported() { return alawSupported; }

    public Tier tier() { return tier; }

    /** 当前档位的名义码率（字节/秒），用于视频预算扣减的兜底值。 */
    public int nominalBytesPerSec() {
        return tier == Tier.ALAW8 ? 8 * 1024 : 32 * 1024;
    }

    public String formatName() {
        return tier == Tier.ALAW8 ? AudioCodec.FORMAT_ALAW8 : AudioCodec.FORMAT_PCM16;
    }

    /** 该档位下音频帧的采样率。 */
    public int frameRate() {
        return tier == Tier.ALAW8 ? AudioCodec.ALAW_RATE : AudioCodec.PCM16_RATE;
    }

    /**
     * 每个评估拍（约 1 秒）调用一次。
     *
     * @param congested 发送端观测到真实拥塞（真队列积压/发送失败/RTT 高）
     * @return 档位是否发生了变化（变化时应立即刷新诊断显示）
     */
    public boolean evaluate(boolean congested) {
        if (!alawSupported) return false;
        if (congested) {
            healthyStreak = 0;
            if (tier == Tier.ALAW8) return false;
            if (++congestStreak < DEGRADE_SAMPLES) return false;
            congestStreak = 0;
            tier = Tier.ALAW8;
            return true;
        }
        congestStreak = 0;
        if (tier == Tier.PCM16) return false;
        if (++healthyStreak < UPGRADE_SAMPLES) return false;
        healthyStreak = 0;
        tier = Tier.PCM16;
        return true;
    }

    /** 对端重连/能力变化时重置观察窗口，但不强行改变当前档位。 */
    public void resetObservation() {
        congestStreak = 0;
        healthyStreak = 0;
    }
}