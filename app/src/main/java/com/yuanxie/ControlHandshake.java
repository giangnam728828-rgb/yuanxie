package com.yuanxie;

import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.function.Supplier;

/**
 * 独立控制通道的双向握手状态机（v13.1）。
 *
 * 为什么不用 sessionId 比较：两端各自生成自己的连接随机标识 localNonce，
 * 对端必须原样回显才算确认 —— 两端的 nonce 本来就不该相同，也不能拿
 * 两个手机的 System.nanoTime() 直接相减比较（时钟根本不同源）。
 *
 * 握手规则：
 * 1. 本端 control WebSocket onOpen 后调用 {@link #begin(long, long)} 生成本轮 nonce，
 *    并发送 {@link #hello()}。
 * 2. 对端验证角色、房间、协议版本、通道后，回 {@code controlHelloAck}，
 *    原样回显发送方的 nonce 与 generation。
 * 3. 本端只接受「nonce 等于本轮 localNonce 且 generation 等于本轮 generation」的 ACK。
 * 4. 两端各自独立完成：收到自己的 ACK + 收到并确认过对端的 hello，才算 READY。
 *    连接打开顺序不影响结果。
 * 5. 旧连接的迟到回调由 generation 拒绝（见 ControlChannel），这里再校验一次 gen。
 *
 * 纯逻辑，不依赖 Android / 网络，可直接 JVM 单测。
 */
public final class ControlHandshake {

    public static final int STATE_IDLE = 0;
    public static final int STATE_HELLO_SENT = 1;
    public static final int STATE_READY = 2;
    public static final int STATE_FAILED = 3;

    /** 打开连接后多久没完成握手就判定本轮失败（不影响 legacy 视频）。 */
    public static final long HELLO_TIMEOUT_MS = 5000;

    /** 客户端支持的协议版本；对端声明的版本必须完全一致。 */
    public static final int PROTOCOL_VERSION = 2;

    private final String role;
    private final String room;
    private final Supplier<String> nonceSource;
    private final SecureRandom random = new SecureRandom();

    private long generation;
    private String localNonce = "";
    private int state = STATE_IDLE;
    private long startedAtMs;
    private boolean peerHelloOk;
    private boolean ownNonceOk;
    private String lastError = "";
    private long peerGeneration = -1;
    private String peerNonce = "";

    public ControlHandshake(String role, String room) {
        this(role, room, null);
    }

    /** 测试可注入固定 nonce；生产传入 null，使用 SecureRandom。 */
    ControlHandshake(String role, String room, Supplier<String> nonceSource) {
        this.role = role == null ? "" : role;
        this.room = room == null ? "" : room;
        this.nonceSource = nonceSource;
    }

    /**
     * 开始新一轮握手：换 nonce、记下 generation 与开始时间。
     * @return 本轮 localNonce
     */
    public synchronized String begin(long generation, long nowMs) {
        this.generation = generation;
        this.localNonce = newNonce();
        this.state = STATE_HELLO_SENT;
        this.startedAtMs = nowMs;
        this.peerHelloOk = false;
        this.ownNonceOk = false;
        this.lastError = "";
        this.peerGeneration = -1;
        this.peerNonce = "";
        return localNonce;
    }

    /** 本轮 hello 消息（携带自己的 nonce / generation / 角色 / 房间）。 */
    public synchronized JSONObject hello() {
        JSONObject o = new JSONObject();
        try {
            o.put("tag", "controlHello");
            o.put("t", "controlHello");
            o.put("v", PROTOCOL_VERSION);
            o.put("channel", "control");
            o.put("role", role);
            o.put("room", room);
            o.put("nonce", localNonce);
            o.put("gen", generation);
        } catch (Throwable ignored) {}
        return o;
    }

    /**
     * 收到对端 hello。验证通过返回对端 nonce（调用方据此回 ack），
     * 任何一项不合法返回 null 且不改变状态。
     */
    public synchronized String onHello(JSONObject o, long nowMs) {
        if (o == null) return null;
        String err = validateCommon(o);
        if (err != null) {
            lastError = err;
            return null;
        }
        long gen = o.optLong("gen", -1);
        if (gen <= 0) {
            lastError = "对端 generation 非法";
            return null;
        }
        peerHelloOk = true;
        peerGeneration = gen;
        peerNonce = o.optString("nonce", "");
        maybeReady();
        return peerNonce;
    }

    /** 生成 helloAck：原样回显对端的 nonce 与 generation，绝不改成自己的。 */
    public synchronized JSONObject ackFor(String peerNonce, long peerGen) {
        JSONObject o = new JSONObject();
        try {
            o.put("tag", "controlHelloAck");
            o.put("t", "controlHelloAck");
            o.put("v", PROTOCOL_VERSION);
            o.put("channel", "control");
            o.put("role", role);
            o.put("room", room);
            o.put("nonce", peerNonce == null ? "" : peerNonce);
            o.put("gen", peerGen);
        } catch (Throwable ignored) {}
        return o;
    }

    /**
     * 收到对端 ack。只有 nonce 与本轮 localNonce 完全一致、且 generation
     * 与本轮一致时才接受；旧连接的迟到 ACK 在这里被拒绝。
     */
    public synchronized boolean onAck(JSONObject o) {
        if (o == null) return false;
        String err = validateCommon(o);
        if (err != null) {
            lastError = err;
            return false;
        }
        long gen = o.optLong("gen", -1);
        String nonce = o.optString("nonce", "");
        if (gen != generation) {
            lastError = "ACK generation 不匹配（旧连接迟到回调）";
            return false;
        }
        if (localNonce.isEmpty() || !localNonce.equals(nonce)) {
            lastError = "ACK nonce 不匹配";
            return false;
        }
        ownNonceOk = true;
        maybeReady();
        return true;
    }

    private String validateCommon(JSONObject o) {
        if (!"control".equals(o.optString("channel", ""))) return "通道不是 control";
        int v = o.optInt("v", 0);
        if (v != PROTOCOL_VERSION) return "协议版本不支持：" + v;
        String r = o.optString("role", "");
        String want = "host".equals(role) ? "guest" : "host";
        if (!want.equals(r)) return "对端角色不符：" + r;
        String rm = o.optString("room", "");
        if (!room.isEmpty() && !room.equals(rm)) return "房间号不符：" + rm;
        String nonce = o.optString("nonce", "");
        if (nonce.isEmpty()) return "缺少 nonce";
        return null;
    }

    private void maybeReady() {
        if (peerHelloOk && ownNonceOk) state = STATE_READY;
    }

    /** 握手超时：连接已建立但 5 秒内没完成双向确认。 */
    public synchronized boolean timedOut(long nowMs) {
        if (state == STATE_IDLE || state == STATE_READY || state == STATE_FAILED) return false;
        return nowMs - startedAtMs > HELLO_TIMEOUT_MS;
    }

    public synchronized void fail(String why) {
        // 任何失败都必须让 ready() 立刻变 false，否则上层还会把触控往死通道里发。
        state = STATE_FAILED;
        lastError = why == null ? "" : why;
    }

    public synchronized void reset() {
        state = STATE_IDLE;
        localNonce = "";
        peerHelloOk = false;
        ownNonceOk = false;
        peerGeneration = -1;
        peerNonce = "";
    }

    public synchronized boolean ready() { return state == STATE_READY; }

    public synchronized int state() { return state; }

    public synchronized long generation() { return generation; }

    public synchronized String localNonce() { return localNonce; }

    public synchronized long peerGeneration() { return peerGeneration; }

    public synchronized String peerNonce() { return peerNonce; }

    public synchronized String lastError() { return lastError; }

    private String newNonce() {
        if (nonceSource != null) {
            String s = nonceSource.get();
            return s == null ? "" : s;
        }
        byte[] b = new byte[8];
        random.nextBytes(b);
        StringBuilder sb = new StringBuilder(16);
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }
}
