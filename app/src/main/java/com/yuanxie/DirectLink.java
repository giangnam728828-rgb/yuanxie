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

    private static final class Item {
        final byte[] data;
        final long enqueuedAtMs;
        final boolean video;
        /** G3：控制消息最高优先级，视频分片最低。 */
        final int priority;
        /** v10：触控文本才有（合并 MOVE / 保护 DOWN/UP/CANCEL 时用）。 */
        final int touchKind;
        final String gestureId;
        Item(byte[] data, boolean video) {
            this(data, video, video ? PRIO_VIDEO : PRIO_CONTROL, EgressScheduler.TOUCH_NONE, null);
        }
        Item(byte[] data, boolean video, int priority) {
            this(data, video, priority, EgressScheduler.TOUCH_NONE, null);
        }
        Item(byte[] data, boolean video, int priority, int touchKind, String gestureId) {
            this.data = data;
            this.enqueuedAtMs = System.currentTimeMillis();
            this.video = video;
            this.priority = priority;
            this.touchKind = touchKind;
            this.gestureId = gestureId;
        }
    }

    /** 优先级：数字越小越先发。 */
    static final int PRIO_CONTROL = 0;   // 触控 / 控制消息
    static final int PRIO_AUDIO = 1;     // 音频（有界队列）
    static final int PRIO_VIDEO = 2;     // 视频分片

    /** 每条连接一份队列，换连接时整体替换，旧写线程不会拿到新连接的包。 */
    private volatile LinkedBlockingQueue<Item> queue = new LinkedBlockingQueue<>();
    /** 保护「连接身份 + 队列 + 预留字节」的一致性：检查容量和入队必须是原子的。 */
    private final Object gate = new Object();
    /** 已预留的字节（等待 + 在途），入队时 +，真正写完或丢弃时 -。 */
    private final AtomicLong queued = new AtomicLong();
    /** 写线程正在写 socket 的字节；仍计入 queued，不参与生产者淘汰。 */
    private final AtomicLong inFlightBytes = new AtomicLong();
    private final AtomicLong failedSends = new AtomicLong();
    private final AtomicLong rejectedBytes = new AtomicLong();
    /** v9 阶段 H：按优先级统计已写出条数（控制/音频/视频），供诊断核对优先级。 */
    private final AtomicLong sentControl = new AtomicLong();
    private final AtomicLong sentAudio = new AtomicLong();
    private final AtomicLong sentVideo = new AtomicLong();
    private final AtomicLong droppedBytes = new AtomicLong();
    private final AtomicLong droppedVideoBytes = new AtomicLong();
    private final AtomicLong queuedWaitTotalMs = new AtomicLong();
    private final AtomicLong queuedWaitSamples = new AtomicLong();
    private final AtomicBoolean notified = new AtomicBoolean(false);
    /** v10 P2-3：与中继调度器一致的触控语义 —— 每个手势只保留最新一个待发 MOVE。 */
    private final java.util.Map<String, Item> pendingMoves = new java.util.HashMap<>();
    private long controlItems;
    private long controlBytes;
    private final AtomicLong coalescedMoves = new AtomicLong();
    private final AtomicLong droppedMoves = new AtomicLong();
    private final AtomicLong droppedControl = new AtomicLong();
    private final AtomicLong droppedNotConnected = new AtomicLong();
    /** v11 A2：当前未完成的本地手势（断线/连接重置时清除，绝不重放）。 */
    private String activeGestureId = null;
    /** v11 A2：为当前手势预留的终止事件（UP/CANCEL）容量（字节）。 */
    private long reservedTerminationBytes = 0;
    /** v11 A2：因「旧手势未结束 / 预留不到终止容量」被拒的新手势 DOWN。 */
    private final AtomicLong rejectedNewGestureDown = new AtomicLong();
    /** v10：控制队列硬上限（与 EgressScheduler 的 P0 上限一致）。 */
    static final int MAX_CONTROL_ITEMS = 64;
    static final long MAX_CONTROL_BYTES = 64 * 1024;
    /** v11 A2：DOWN 入队时为对应 UP/CANCEL 预留的终止容量（与调度器一致）。 */
    static final long TERMINATION_RESERVE_MIN_BYTES = 96;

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
            writeRaw(T_TEXT, hello.toString().getBytes(StandardCharsets.UTF_8));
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
        LinkedBlockingQueue<Item> q = new LinkedBlockingQueue<>();
        OutputStream o = s.getOutputStream();
        synchronized (gate) {
            sock = s;
            in = s.getInputStream();
            out = o;
            queue = q;
        }
        Thread r = new Thread(() -> readLoop(s), "yx-direct-r");
        r.setDaemon(true);
        r.start();
        Thread w = new Thread(() -> writeLoop(s, q, o), "yx-direct-w");
        w.setDaemon(true);
        w.start();
    }

    private void readLoop(Socket s) {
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
                            writeRaw(T_TEXT, deny.toString().getBytes(StandardCharsets.UTF_8));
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
            if (running) finish(s, why(t), host);
        }
    }

    /**
     * G3：优先级出队。
     *
     * 保持单一 TCP Writer，但每一小段视频写完都回头看有没有控制消息 ——
     * 不能像以前那样「一个 512KB 视频包完整写完之后才处理触控」。
     * 由于上层已经把视频切成小块（8KB），这里天然就能在分片之间插队。
     */
    private Item takeNext(LinkedBlockingQueue<Item> q) throws InterruptedException {
        while (true) {
            Item first = q.peek();
            if (first == null) return q.take();   // 阻塞等新的
            Item best = null;
            // 只在队列里的元素间挑优先级最高的；控制消息数量有限，遍历有界
            for (Item it : q) {
                if (best == null || it.priority < best.priority) best = it;
                if (best != null && best.priority == PRIO_CONTROL) break;
            }
            if (best != null && q.remove(best)) return best;
            // 竞争失败（别的线程取走了），重试一次
            if (first != null && q.remove(first)) return first;
        }
    }

    private void writeLoop(Socket s, LinkedBlockingQueue<Item> q, OutputStream mine) {
        try {
            while (running) {
                // G3：每个分片之前都重新挑最高优先级
                Item item = takeNext(q);
                OutputStream o = out;
                // 连接已经换掉或关闭：这条队列里的包不再属于任何活连接，直接丢弃记账。
                if (o == null || o != mine) {
                    queued.addAndGet(-item.data.length);
                    if (item.data.length > 0) {
                        droppedBytes.addAndGet(item.data.length);
                        if (item.video) droppedVideoBytes.addAndGet(item.data.length);
                    }
                    break;
                }
                synchronized (gate) {
                    if (!item.video) {
                        controlItems--;
                        controlBytes -= item.data.length;
                        if (controlItems < 0) controlItems = 0;
                        if (controlBytes < 0) controlBytes = 0;
                    }
                    if (item.touchKind == EgressScheduler.TOUCH_MOVE && item.gestureId != null) {
                        pendingMoves.remove(item.gestureId, item);
                    }
                }
                long wait = System.currentTimeMillis() - item.enqueuedAtMs;
                if (wait > 0) {
                    queuedWaitTotalMs.addAndGet(wait);
                    queuedWaitSamples.incrementAndGet();
                    // v11 F：控制消息单独记录排队延迟样本（p50/p95/max），
                    // 不与视频/音频的平均等待混合。
                    if (item.priority == PRIO_CONTROL) noteControlWait(wait);
                }
                inFlightBytes.addAndGet(item.data.length);
                try {
                    o.write(item.data);
                    o.flush();
                    if (item.priority == PRIO_CONTROL) sentControl.incrementAndGet();
                    else if (item.priority == PRIO_AUDIO) sentAudio.incrementAndGet();
                    else sentVideo.incrementAndGet();
                } catch (Throwable t) {
                    failedSends.incrementAndGet();
                    throw t;
                } finally {
                    inFlightBytes.addAndGet(-item.data.length);
                    queued.addAndGet(-item.data.length);
                }
            }
        } catch (InterruptedException ignored) {
            // 正常退出
        } catch (Throwable t) {
            if (running) finish(s, "网络断开了", host);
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

    /** 发一条文本。返回 false 表示待发队列已满（应当降速）。 */
    public boolean sendText(String s) {
        if (s == null) return false;
        return writeRaw(T_TEXT, s.getBytes(StandardCharsets.UTF_8));
    }

    /** 发一段二进制（视频分片）。返回 false 表示队列已满。 */
    public boolean sendBytes(byte[] data) {
        if (data == null || data.length == 0) return false;
        return writeRaw(T_BIN, data, PRIO_VIDEO);
    }

    /** G3：发一段音频，优先级高于视频分片。 */
    public boolean sendAudio(byte[] data) {
        if (data == null || data.length == 0) return false;
        return writeRaw(T_BIN, data, PRIO_AUDIO);
    }

    private boolean writeRaw(int type, byte[] payload) {
        return writeRaw(type, payload, type == T_TEXT ? PRIO_CONTROL : PRIO_VIDEO);
    }

    private boolean writeRaw(int type, byte[] payload, int priority) {
        int n = payload == null ? 0 : payload.length;
        int total = 5 + n;
        // v10 P2-3：文本消息先解析触控类型（锁外做，不占 gate）。
        int touchKind = EgressScheduler.TOUCH_NONE;
        String gestureId = null;
        String text = null;
        if (type == T_TEXT && payload != null) {
            text = new String(payload, StandardCharsets.UTF_8);
            touchKind = EgressScheduler.touchKindOf(text);
            if (touchKind != EgressScheduler.TOUCH_NONE) {
                gestureId = EgressScheduler.gestureIdOf(text);
            }
        }
        byte[] pkt;
        synchronized (gate) {
            if (!running || out == null) {
                if (type == T_TEXT) droppedNotConnected.incrementAndGet();
                return false;
            }
            if (type == T_TEXT && touchKind != EgressScheduler.TOUCH_NONE) {
                if (touchKind == EgressScheduler.TOUCH_MOVE) {
                    // v11 A2：MOVE 只在当前未完成手势的上下文里有效。
                    if (activeGestureId == null || !activeGestureId.equals(gestureId)) {
                        droppedControl.incrementAndGet();
                        return false;
                    }
                    if (gestureId != null) {
                        // 同一手势已有待发 MOVE：原地替换为最新坐标，旧坐标作废。
                        Item old = pendingMoves.get(gestureId);
                        if (old != null && queue.remove(old)) {
                            queued.addAndGet(-old.data.length);
                            controlItems--;
                            controlBytes -= old.data.length;
                            coalescedMoves.incrementAndGet();
                        }
                    }
                } else if (touchKind == EgressScheduler.TOUCH_DOWN) {
                    // v11 A2：旧手势未结束前不允许新手势覆盖。
                    if (activeGestureId != null) {
                        droppedControl.incrementAndGet();
                        rejectedNewGestureDown.incrementAndGet();
                        return false;
                    }
                } else {
                    // v11 A2：UP/CANCEL 只能结束对应 gestureId。
                    if (activeGestureId == null || !activeGestureId.equals(gestureId)) {
                        droppedControl.incrementAndGet();
                        return false;
                    }
                    // UP 自带最终坐标 / CANCEL 结束手势：同手势尚未发出的
                    // MOVE 已无意义，先清掉（放在入队前，锁内保持一致）。
                    dropPendingMoveLocked(gestureId, true);
                }
            }
            if (type == T_TEXT && touchKind != EgressScheduler.TOUCH_NONE) {
                if (touchKind == EgressScheduler.TOUCH_DOWN) {
                    // v11 A2：接受 DOWN 必须预留对应 UP/CANCEL 的队列容量。
                    long reserve = Math.max(TERMINATION_RESERVE_MIN_BYTES, total);
                    if (!controlCapacityFitsLocked(total, reserve)) {
                        // 容量不足：拒绝新的 DOWN，而不是丢弃已有手势的 UP/CANCEL。
                        droppedControl.incrementAndGet();
                        rejectedNewGestureDown.incrementAndGet();
                        return false;
                    }
                }
                if (!ensureControlCapacityLocked(total, touchKind)) {
                    droppedControl.incrementAndGet();
                    return false;
                }
            } else if (type == T_TEXT && !ensureControlCapacityLocked(total, touchKind)) {
                droppedControl.incrementAndGet();
                return false;
            }
            // 容量检查和字节预留必须和入队在同一把锁里完成：
            // 否则两条线程同时通过检查，队列就会超出上限。
            if (!reserve(total)) {
                rejectedBytes.addAndGet(total);
                return false;
            }
            pkt = new byte[total];
            pkt[0] = (byte) type;
            pkt[1] = (byte) (n >>> 24);
            pkt[2] = (byte) (n >>> 16);
            pkt[3] = (byte) (n >>> 8);
            pkt[4] = (byte) n;
            if (n > 0) System.arraycopy(payload, 0, pkt, 5, n);
            Item item = new Item(pkt, type == T_BIN, priority, touchKind, gestureId);
            if (!queue.offer(item)) {
                queued.addAndGet(-total);
                rejectedBytes.addAndGet(total);
                return false;
            }
            if (type == T_TEXT) {
                controlItems++;
                controlBytes += total;
                if (touchKind == EgressScheduler.TOUCH_MOVE && gestureId != null) {
                    pendingMoves.put(gestureId, item);
                } else if (touchKind == EgressScheduler.TOUCH_DOWN) {
                    // v11 A2：DOWN 成功入队 = 新手势开始，预留的终止位生效。
                    activeGestureId = gestureId;
                    reservedTerminationBytes = Math.max(TERMINATION_RESERVE_MIN_BYTES, total);
                } else if (touchKind == EgressScheduler.TOUCH_UP
                        || touchKind == EgressScheduler.TOUCH_CANCEL) {
                    // v11 A2：终止事件入队 = 手势结束，释放预留。
                    activeGestureId = null;
                    reservedTerminationBytes = 0;
                }
            }
        }
        return true;
    }

    /**
     * v11 A2 容量预检（调用方必须持有 gate 锁）：放进 tBytes 之后，终止事件
     * 预留是否还有位置。与 EgressScheduler.controlCapacityFitsLocked 同语义。
     */
    private boolean controlCapacityFitsLocked(int tBytes, long reserveExtra) {
        long keep = Math.max(reservedTerminationBytes, reserveExtra);
        int slots = 1 + (keep > 0 ? 1 : 0);
        long bytes = controlBytes + tBytes + keep;
        if (controlItems + slots <= MAX_CONTROL_ITEMS && bytes <= MAX_CONTROL_BYTES) return true;
        // 丢最旧的 MOVE 后放得下也允许：MOVE 合并语义下最新的才是有效坐标。
        for (Item it : queue) {
            if (!it.video && it.touchKind == EgressScheduler.TOUCH_MOVE) {
                if (controlItems - 1 + slots <= MAX_CONTROL_ITEMS
                        && bytes - it.data.length <= MAX_CONTROL_BYTES) {
                    return true;
                }
                break;
            }
        }
        return false;
    }

    /** 丢弃某手势尚未发出的 MOVE（调用方必须持有 gate 锁）。 */
    private void dropPendingMoveLocked(String gid, boolean count) {
        if (gid == null) return;
        Item old = pendingMoves.remove(gid);
        if (old != null && queue.remove(old)) {
            queued.addAndGet(-old.data.length);
            controlItems--;
            controlBytes -= old.data.length;
            if (count) droppedMoves.incrementAndGet();
        }
    }

    /**
     * 控制队列硬上限（调用方必须持有 gate 锁）：超限时先丢最旧的 MOVE，
     * 再丢最旧的 ping/pong；DOWN/UP/CANCEL 绝不丢；新到的非关键消息
     * 超限则返回 false（由调用方丢弃新消息并计数）。
     * v11 A2：还在预留中的终止事件容量不得被非关键消息（ping/一般控制/
     * MOVE）占用 —— 它们按「MAX - 预留」受限；UP/CANCEL 只消耗已预留的部分。
     */
    private boolean ensureControlCapacityLocked(int incomingBytes, int touchKind) {
        boolean nonCritical = touchKind == EgressScheduler.TOUCH_NONE
                || touchKind == EgressScheduler.TOUCH_MOVE;
        long protectedBytes = nonCritical ? reservedTerminationBytes : 0;
        while (controlItems >= MAX_CONTROL_ITEMS
                || controlBytes + incomingBytes + protectedBytes > MAX_CONTROL_BYTES) {
            Item victim = null;
            for (Item it : queue) {
                if (!it.video && it.touchKind == EgressScheduler.TOUCH_MOVE) { victim = it; break; }
            }
            if (victim == null) {
                // 文本消息都带原始 JSON 文本吗？Item 只存了包体，这里用包体判断 ping。
                for (Item it : queue) {
                    if (!it.video && it.touchKind == EgressScheduler.TOUCH_NONE && isPingPacket(it.data)) {
                        victim = it;
                        break;
                    }
                }
            }
            if (victim == null) {
                if (nonCritical) return false;
                return true; // 只剩不可丢的转换事件：新到的转换事件直接收下
            }
            if (queue.remove(victim)) {
                queued.addAndGet(-victim.data.length);
                controlItems--;
                controlBytes -= victim.data.length;
                if (victim.touchKind == EgressScheduler.TOUCH_MOVE && victim.gestureId != null) {
                    pendingMoves.remove(victim.gestureId);
                    droppedMoves.incrementAndGet();
                } else {
                    droppedControl.incrementAndGet();
                }
            } else {
                return false;
            }
        }
        return true;
    }

    /** 文本包体是否 ping/pong（包体 = 5 字节头 + JSON 文本）。 */
    private static boolean isPingPacket(byte[] pkt) {
        if (pkt == null || pkt.length <= 5) return false;
        String s = new String(pkt, 5, pkt.length - 5, StandardCharsets.UTF_8);
        return EgressScheduler.isPingOrPong(s);
    }

    private boolean reserve(int total) {
        // 检查+预留必须一次成功：CAS 失败只说明别的线程刚好也在占字节，重试即可。
        while (true) {
            long cur = queued.get();
            if (cur + total > MAX_QUEUE_BYTES) return false;
            if (queued.compareAndSet(cur, cur + total)) return true;
        }
    }

    public long queuedBytes() {
        return queued.get();
    }

    /** 正在写 socket、尚未写完的字节。仍计入 {@link #queuedBytes()}。 */
    public long inFlightBytes() {
        return inFlightBytes.get();
    }

    public long failedSends() {
        return failedSends.get();
    }

    /** 各优先级已写出条数：{控制, 音频, 视频分片}。 */
    public long[] prioritySentCounts() {
        return new long[]{sentControl.get(), sentAudio.get(), sentVideo.get()};
    }

    public long rejectedBytes() {
        return rejectedBytes.get();
    }

    /** v10 P2-3：与中继调度器一致的触控合并/丢弃计数，供诊断核对直连语义。 */
    public long coalescedMoveCount() { return coalescedMoves.get(); }
    public long droppedMoveCount() { return droppedMoves.get(); }
    public long droppedControlCount() { return droppedControl.get(); }
    public long droppedNotConnectedCount() { return droppedNotConnected.get(); }
    public long controlQueueItems() {
        synchronized (gate) { return controlItems; }
    }
    public long controlQueueBytes() {
        synchronized (gate) { return controlBytes; }
    }
    /** v11 A2：因旧手势未结束 / 终止容量不足被拒的新手势 DOWN。 */
    public long rejectedNewGestureDownCount() { return rejectedNewGestureDown.get(); }
    /** v11 A2：当前未完成的本地手势（空串 = 无）。 */
    public String activeGestureId() {
        synchronized (gate) { return activeGestureId == null ? "" : activeGestureId; }
    }
    /** v11 A2：为当前手势预留的终止事件容量（字节）。 */
    public long reservedTerminationBytes() {
        synchronized (gate) { return reservedTerminationBytes; }
    }

    /** 断开/换连接时被清掉的字节，其中视频部分单独统计。 */
    public long droppedBytes() {
        return droppedBytes.get();
    }

    public long droppedVideoBytes() {
        return droppedVideoBytes.get();
    }

    /** 平均排队等待时间（毫秒）；没有样本返回 -1。 */
    public long averageQueuedWaitMs() {
        long n = queuedWaitSamples.get();
        return n <= 0 ? -1 : queuedWaitTotalMs.get() / n;
    }

    // ---------- v11 F：控制消息排队延迟的独立样本 ----------
    /** 只统计控制（非视频）消息的排队延迟：最近 100 条。 */
    private final java.util.ArrayDeque<Long> controlWaitSamples = new java.util.ArrayDeque<>();
    private volatile long lastControlWaitMs = -1;
    private volatile long maxControlWaitMsLocal = -1;

    private void noteControlWait(long waitMs) {
        if (waitMs < 0) waitMs = 0;
        lastControlWaitMs = waitMs;
        if (maxControlWaitMsLocal < 0 || waitMs > maxControlWaitMsLocal) maxControlWaitMsLocal = waitMs;
        synchronized (controlWaitSamples) {
            controlWaitSamples.addLast(waitMs);
            while (controlWaitSamples.size() > 100) controlWaitSamples.pollFirst();
        }
    }

    private static long percentileOf(java.util.ArrayDeque<Long> q, double p) {
        synchronized (q) {
            if (q.isEmpty()) return -1;
            java.util.ArrayList<Long> sorted = new java.util.ArrayList<>(q);
            java.util.Collections.sort(sorted);
            int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
            if (idx < 0) idx = 0;
            if (idx >= sorted.size()) idx = sorted.size() - 1;
            return sorted.get(idx);
        }
    }

    /** v11 F：控制消息排队延迟 p50（只统计控制消息，不与视频/音频混合）。 */
    public long p50ControlWaitMs() { return percentileOf(controlWaitSamples, 50); }

    /** v11 F：控制消息排队延迟 p95。 */
    public long p95ControlWaitMs() { return percentileOf(controlWaitSamples, 95); }

    /** v11 F：控制消息排队延迟最大值。 */
    public long maxControlWaitMs() { return maxControlWaitMsLocal; }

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
        finish(null, why, keepListening);
    }

    /**
     * @param from 出错的那条连接。传 null 表示「当前连接」；
     *             旧连接的线程晚到报错时不能关掉已经建立的新连接。
     */
    private void finish(Socket from, String why, boolean keepListening) {
        Socket s;
        LinkedBlockingQueue<Item> old;
        synchronized (gate) {
            if (from != null && sock != from && sock != null) return;
            s = sock;
            sock = null;
            out = null;
            in = null;
            opened = false;
            old = queue;
            queue = new LinkedBlockingQueue<>();
            // v10：连接已换，旧队列里的控制状态全部作废（待发触控不重放）。
            pendingMoves.clear();
            // v11 A2：未完成的手势就地作废，绝不跨连接重放。
            activeGestureId = null;
            reservedTerminationBytes = 0;
            controlItems = 0;
            controlBytes = 0;
        }
        try { if (s != null) s.close(); } catch (Throwable ignored) {}
        // 只清掉还在等待的包，并把它们的字节从 queued 里扣掉；
        // 已经交给写线程的包由它自己写完/失败后在 finally 里扣，避免重复扣成负数。
        List<Item> left = new ArrayList<>();
        old.drainTo(left);
        long dropped = 0;
        long droppedVideo = 0;
        for (Item it : left) {
            dropped += it.data.length;
            if (it.video) droppedVideo += it.data.length;
        }
        if (dropped > 0) {
            queued.addAndGet(-dropped);
            droppedBytes.addAndGet(dropped);
            droppedVideoBytes.addAndGet(droppedVideo);
        }
        // 叫醒还堵在 take() 上的写线程，让它看到 out 已经不是自己的后退出
        old.offer(new Item(new byte[0], false));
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
