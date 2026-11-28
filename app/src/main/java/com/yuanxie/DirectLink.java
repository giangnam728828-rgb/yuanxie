package com.yuanxie;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 点对点直连通道（纯 TCP）。
 *
 * 为什么要有它：中继再优化也是「手机 → 中转站 → 手机」，跨境一次往返就是
 * 100ms 起步。而两台手机之间如果能直连，延迟就只剩运营商那段，通常 20~50ms。
 *
 * 一端 listen（被帮助方），一端 connect（协助方），连上后用配对码确认身份。
 *
 * 报文封装：[1 字节类型][4 字节长度][负载]，类型 1 = 文本(JSON)，2 = 二进制(画面/声音)。
 * 上层（Signal）不需要关心这些，它只管「发一串文本」或「发一堆字节」。
 */
public class DirectLink {

    public interface Callback {
        /** 配对成功，可以开始传数据了 */
        void onOpen();

        /** 收到一条文本（控制消息） */
        void onText(String s);

        /** 收到一段二进制（画面/声音） */
        void onBinary(byte[] b);

        /** 断开或出错。同一次连接只会回调一次。 */
        void onClosed(String why);
    }

    public static final int DEFAULT_PORT = 21555;

    private static final int T_TEXT = 1;
    private static final int T_BIN = 2;
    /** 待发字节上限：超过就说明上行跟不上，让上层降速（和 WebSocket 的背压一个道理） */
    private static final long MAX_QUEUE_BYTES = 2L * 1024 * 1024;
    private static final int MAX_PACKET = 8 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 6000;
    private static final int HELLO_TIMEOUT_MS = 8000;

    private final boolean host;
    private final String addr;
    private final int port;
    private final String code;
    private final Callback cb;

    private volatile ServerSocket server;
    private volatile Socket sock;
    private volatile OutputStream out;
    private volatile InputStream in;
    private volatile boolean running;
    private volatile boolean opened;

    /** 控制消息 + 音频：优先队列，视频不能把它们长期堵住 */
    private final LinkedBlockingQueue<byte[]> priorityQueue = new LinkedBlockingQueue<>();
    /** 视频：只保留「最新一帧」，旧的待发帧直接被替换（JPEG 无参考依赖，可安全丢弃） */
    private final AtomicReference<byte[]> videoSlot = new AtomicReference<>();
    private final AtomicLong queued = new AtomicLong();
    private final AtomicBoolean notified = new AtomicBoolean(false);
    private final Object writeSignal = new Object();

    public DirectLink(boolean host, String addr, int port, String code, Callback cb) {
        this.host = host;
        this.addr = addr == null ? "" : addr.trim();
        this.port = port <= 0 ? DEFAULT_PORT : port;
        this.code = code == null ? "" : code.trim();
        this.cb = cb;
    }

    public void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(this::run, "yx-direct");
        t.setDaemon(true);
        t.start();
    }

    private void run() {
        try {
            if (host) {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(port));
                server = ss;
                // 一直守着：对方断了（切后台、WiFi 抖一下）还能再连回来，
                // 不用让被帮助方重新授权一次录屏。
                while (running) {
                    Socket s = ss.accept();
                    if (!running) {
                        try { s.close(); } catch (Throwable ignored) {}
                        break;
                    }
                    notified.set(false);
                    opened = false;
                    prepare(s);
                    startHelloTimer();
                    // 等这条连接结束（readLoop 出错时会把 sock 清空）
                    while (running && sock == s) {
                        try { Thread.sleep(200); } catch (InterruptedException ignored) { return; }
                    }
                }
                return;
            }
            Socket s = new Socket();
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(addr, port), CONNECT_TIMEOUT_MS);
            prepare(s);
            // 协助方先自报配对码
            JSONObject hello = new JSONObject();
            hello.put("tag", "hello");
            hello.put("code", code);
            enqueue(T_TEXT, hello.toString().getBytes(StandardCharsets.UTF_8), false);
        } catch (Throwable t) {
            finish(pack(t), false);
        }
    }

    /** 被帮助方这边：连上来的人迟迟不自报身份，就把他踢掉，继续等下一个。 */
    private void startHelloTimer() {
        Thread timer = new Thread(() -> {
            long deadline = System.currentTimeMillis() + HELLO_TIMEOUT_MS;
            while (running && !opened) {
                if (System.currentTimeMillis() > deadline) {
                    finish("对方迟迟没有接上（连接超时）", true);
                    return;
                }
                try { Thread.sleep(300); } catch (InterruptedException ignored) { return; }
            }
        }, "yx-direct-hello");
        timer.setDaemon(true);
        timer.start();
    }

    private void prepare(Socket s) throws IOException {
        s.setTcpNoDelay(true);
        sock = s;
        in = s.getInputStream();
        out = s.getOutputStream();
        Thread r = new Thread(this::readLoop, "yx-direct-r");
        r.setDaemon(true);
        r.start();
        Thread w = new Thread(this::writeLoop, "yx-direct-w");
        w.setDaemon(true);
        w.start();
    }

    private void readLoop() {
        byte[] head = new byte[5];
        try {
            while (running) {
                readFully(head, 5);
                int type = head[0] & 0xFF;
                int len = ((head[1] & 0xFF) << 24) | ((head[2] & 0xFF) << 16)
                        | ((head[3] & 0xFF) << 8) | (head[4] & 0xFF);
                if (len < 0 || len > MAX_PACKET) throw new IOException("包长度异常");
                byte[] payload = new byte[len];
                if (len > 0) readFully(payload, len);

                if (type == T_TEXT) {
                    String text = new String(payload, StandardCharsets.UTF_8);
                    if (!opened) {
                        JSONObject o;
                        try {
                            o = new JSONObject(text);
                        } catch (Throwable t) {
                            continue;
                        }
                        if (!"hello".equals(o.optString("tag"))) continue;
                        // 被帮助方校验配对码；不对就明确告诉对方，别让它一直等
                        if (host && !code.isEmpty() && !code.equals(o.optString("code"))) {
                            JSONObject deny = new JSONObject();
                            deny.put("tag", "deny");
                            deny.put("why", "配对码不对");
                            enqueue(T_TEXT, deny.toString().getBytes(StandardCharsets.UTF_8), false);
                            throw new IOException("配对码不对");
                        }
                        opened = true;
                        if (cb != null) cb.onOpen();
                        continue;
                    }
                    if (cb != null) cb.onText(text);
                } else if (type == T_BIN) {
                    if (opened && cb != null) cb.onBinary(payload);
                }
            }
        } catch (Throwable t) {
            if (running) finish(why(t), host);
        }
    }

    private void writeLoop() {
        try {
            while (running) {
                // 控制消息和音频优先，视频永远不能把它们长期堵住
                byte[] p = priorityQueue.poll();
                if (p == null) p = videoSlot.getAndSet(null);
                if (p == null) {
                    synchronized (writeSignal) {
                        try { writeSignal.wait(100); } catch (InterruptedException ignored) { return; }
                    }
                    continue;
                }
                OutputStream o = out;
                if (o == null) break;
                o.write(p);
                o.flush();
                queued.addAndGet(-p.length);
            }
        } catch (Throwable t) {
            if (running) finish("网络断开了", host);
        }
    }

    private void readFully(byte[] buf, int len) throws IOException {
        InputStream i = in;
        if (i == null) throw new IOException("连接已关闭");
        int off = 0;
        while (off < len) {
            int n = i.read(buf, off, len - off);
            if (n <= 0) throw new IOException("对方断开了连接");
            off += n;
        }
    }

    /** 发一条文本（控制消息）。返回 false 表示待发队列已满。 */
    public boolean sendText(String s) {
        if (s == null) return false;
        return enqueue(T_TEXT, s.getBytes(StandardCharsets.UTF_8), false);
    }

    /** 发一段音频数据。返回 false 表示队列已满。 */
    public boolean sendBytes(byte[] data) {
        if (data == null || data.length == 0) return false;
        return enqueue(T_BIN, data, false);
    }

    /**
     * 发一帧视频（C4：最新帧优先）。
     * 新帧直接替换尚未发出的旧帧，不排队补发过期画面。
     */
    public boolean sendVideoBytes(byte[] data) {
        if (data == null || data.length == 0) return false;
        return enqueue(T_BIN, data, true);
    }

    /** 原子预留队列字节：CAS 循环，避免「先读再无保护增加」被并发突破上限。 */
    private boolean reserve(int bytes) {
        while (true) {
            long cur = queued.get();
            long next = cur + bytes;
            if (next > MAX_QUEUE_BYTES) return false;
            if (queued.compareAndSet(cur, next)) return true;
        }
    }

    private boolean enqueue(int type, byte[] payload, boolean video) {
        if (!running || out == null) return false;
        int n = payload == null ? 0 : payload.length;
        byte[] pkt = new byte[5 + n];
        pkt[0] = (byte) type;
        pkt[1] = (byte) (n >>> 24);
        pkt[2] = (byte) (n >>> 16);
        pkt[3] = (byte) (n >>> 8);
        pkt[4] = (byte) n;
        if (n > 0) System.arraycopy(payload, 0, pkt, 5, n);

        if (!reserve(pkt.length)) return false;   // 原子预留，超限直接拒
        if (video) {
            // 替换旧帧：把旧帧占的字节还回去，让位给最新帧
            byte[] old = videoSlot.getAndSet(pkt);
            if (old != null) queued.addAndGet(-old.length);
        } else {
            priorityQueue.offer(pkt);
        }
        synchronized (writeSignal) { writeSignal.notifyAll(); }
        return true;
    }

    public long queuedBytes() {
        return queued.get();
    }

    public boolean connected() {
        Socket s = sock;
        return opened && s != null && !s.isClosed();
    }

    /**
     * 结束当前这条连接。
     *
     * @param keepListening 被帮助方传 true：连接断了继续守着端口，
     *                      对方再连回来就行，不用重新授权录屏。
     */
    private void finish(String why, boolean keepListening) {
        Socket s = sock;
        sock = null;
        out = null;
        in = null;
        opened = false;
        try { if (s != null) s.close(); } catch (Throwable ignored) {}
        priorityQueue.clear();
        videoSlot.set(null);
        queued.set(0);
        synchronized (writeSignal) { writeSignal.notifyAll(); }
        if (notified.compareAndSet(false, true) && cb != null) {
            cb.onClosed(why == null ? "已断开" : why);
        }
        if (!keepListening) {
            running = false;
            try { if (server != null) server.close(); } catch (Throwable ignored) {}
            server = null;
        }
    }

    /** 彻底关闭（上层主动断开时调用）。 */
    public void close(String why) {
        finish(why, false);
    }

    private String why(Throwable t) {
        String m = t == null ? "" : String.valueOf(t.getMessage());
        if (m.contains("配对码")) return "配对码不对，请核对对方屏幕上显示的 4 位数字";
        if (m.contains("断开了连接")) return "对方断开了连接";
        return "直连断开了，可以改用房间号连接";
    }

    private String pack(Throwable t) {
        String cls = t == null ? "" : t.getClass().getSimpleName();
        String m = t == null ? "" : String.valueOf(t.getMessage());
        if (cls.contains("Timeout") || m.contains("timed out")) {
            return "连接超时：对方可能不在同一网络，或防火墙拦了 " + port + " 端口";
        }
        if (cls.contains("Connect") || cls.contains("Network")) {
            return "连不上这个地址：检查地址有没有输错、两台手机是否在同一网络";
        }
        if (cls.contains("Bind")) {
            return "本机端口 " + port + " 被占用了，重启一下 App 再试";
        }
        return "直连失败（" + cls + "）";
    }

    // ---------- 地址工具 ----------

    /**
     * 本机所有可能被对方连到的地址，按「越近越靠前」排序：
     * 组网地址（ZeroTier/Tailscale 的 100.x）→ 局域网 192.168 → 其他 → IPv6。
     */
    public static List<String> localAddresses(int port) {
        List<String> v4Near = new ArrayList<>();
        List<String> v4Lan = new ArrayList<>();
        List<String> v4Other = new ArrayList<>();
        List<String> v6 = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase();
                if (name.startsWith("rmnet") || name.startsWith("dummy")) continue;
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (a == null || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip == null) continue;
                    int pct = ip.indexOf('%');
                    if (pct > 0) ip = ip.substring(0, pct);
                    if (a instanceof Inet4Address) {
                        String s = ip + ":" + port;
                        if (ip.startsWith("100.")) v4Near.add(s);
                        else if (ip.startsWith("192.168.") || ip.startsWith("10.")
                                || ip.startsWith("172.")) v4Lan.add(s);
                        else v4Other.add(s);
                    } else {
                        v6.add("[" + ip + "]:" + port);
                    }
                }
            }
        } catch (Throwable ignored) {}
        List<String> all = new ArrayList<>();
        all.addAll(v4Near);
        all.addAll(v4Lan);
        all.addAll(v4Other);
        all.addAll(v6);
        return Collections.unmodifiableList(all);
    }

    /** 解析「地址[:端口]」，支持 IPv6 的 [..]:port 写法。返回 {host, port}。 */
    public static String[] parseAddress(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        s = s.replace("tcp://", "").replace("wss://", "").replace("ws://", "");
        if (s.startsWith("[")) {
            int e = s.indexOf(']');
            if (e < 0) return null;
            String h = s.substring(1, e).trim();
            String rest = s.substring(e + 1).trim();
            String p = rest.startsWith(":") ? rest.substring(1).trim() : "";
            return new String[]{h, p.isEmpty() ? String.valueOf(DEFAULT_PORT) : p};
        }
        int first = s.indexOf(':');
        int last = s.lastIndexOf(':');
        if (first > 0 && first == last) {
            return new String[]{s.substring(0, first), s.substring(last + 1)};
        }
        // 多个冒号 = 裸 IPv6，用默认端口
        return new String[]{s, String.valueOf(DEFAULT_PORT)};
    }
}
