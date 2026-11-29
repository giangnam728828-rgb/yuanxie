package com.yuanxie;

/**
 * G5：触控消息准入与「最新 MOVE 单槽位」的纯逻辑。
 *
 * 从 ControlService 里抽出来，原因有两个：
 *  1. 这些规则（序号校验、手势切换、最新位置合并）最容易写错，又最难在真机上复现
 *  2. 放成纯 Java 就能在 JVM 上直接单测，不必开无障碍服务
 *
 * 职责边界：只决定「这条消息要不要处理」和「待处理的最新坐标」，
 * 真正的 GestureDescription 派发仍然在 ControlService 里。
 */
public final class TouchGate {

    private String gestureId;
    private int lastSeq = -1;
    private float pendingX, pendingY;
    private boolean hasPending;

    /**
     * 这条触控消息是否应当被处理。
     *
     * @param type      touchDown / touchMove / touchUp / touchCancel
     * @param id        gestureId
     * @param sequence  序号；-1 表示旧客户端没带序号（按兼容处理，全部放行）
     */
    public boolean accept(String type, String id, int sequence) {
        if (type == null || id == null || id.isEmpty()) return false;
        boolean down = "touchDown".equals(type);
        boolean end = "touchUp".equals(type) || "touchCancel".equals(type);
        if (down) {
            // 新手势：重置序号，旧的迟到消息从此被忽略
            gestureId = id;
            lastSeq = sequence;
            return true;
        }
        if (end) {
            // v9 F3：只有当前手势的 UP/CANCEL 才能释放当前手势。
            // 迟到的旧手势 CANCEL 绝不能取消新手势 —— v8 这里无条件放行，
            // ControlService 的 CANCEL 分支也没有 activeId 检查，
            // 旧 CANCEL 晚到一步就会把正在滑动的新手势直接掐断。
            if (!id.equals(gestureId)) return false;
            if (sequence >= 0) lastSeq = Math.max(lastSeq, sequence);
            // 手势已结束：清掉身份，后续同 id 的迟到 MOVE/UP 不再被接受。
            gestureId = null;
            lastSeq = -1;
            return true;
        }
        // MOVE：旧手势直接忽略
        if (!id.equals(gestureId)) return false;
        if (sequence < 0) return true;          // 旧客户端兼容
        if (sequence <= lastSeq) return false;  // 重复/过期
        lastSeq = sequence;
        return true;
    }

    /** 记录最新待发送坐标（只保留最新，旧的自动丢弃）。 */
    public void pending(float x, float y) {
        pendingX = x;
        pendingY = y;
        hasPending = true;
    }

    /** 取出最新坐标并清空槽位；没有待处理时返回 null。 */
    public float[] takePending() {
        if (!hasPending) return null;
        hasPending = false;
        return new float[]{pendingX, pendingY};
    }

    public boolean hasPending() { return hasPending; }

    public String gestureId() { return gestureId; }

    public void reset() {
        gestureId = null;
        lastSeq = -1;
        hasPending = false;
    }
}