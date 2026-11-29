package com.yuanxie;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Surface;
import android.view.WindowManager;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 被帮助方：抓屏幕 → 缩到 540p → JPEG → 走中继传给协助者。
 *
 * 关键点：
 *  - 中继一次一帧，不做小块拼接，延迟低
 *  - 画面没变化就不发，省流量和电量
 *  - 每次只在上一帧发完后再抓下一帧，避免堆积
 */
public class ShareService extends Service {

    public static final String ACTION_START = "com.yuanxie.START";
    public static final String EXTRA_RESULT_CODE = "rc";
    public static final String EXTRA_RESULT_DATA = "rd";
    public static final String EXTRA_ROOM = "room";
    /** 直连监听端口（>0 表示同时开一条点对点通道，对方可以不走中继直接连进来） */
    public static final String EXTRA_DIRECT_PORT = "dport";
    /** 直连配对码，防止同一网络里的陌生人连进来 */
    public static final String EXTRA_DIRECT_CODE = "dcode";
    public static final String ACTION_PEER = "com.yuanxie.PEER";
    public static final String EXTRA_AUDIO = "audio";
    public static final String EXTRA_MIC = "mic";
    public static final String ACTION_MIC = "com.yuanxie.MIC";
    public static final String ACTION_VOICE = "com.yuanxie.VOICE";

    private MediaProjection projection;
    private VirtualDisplay vd;
    private ImageReader reader;
    private ExecutorService worker;
    private Signal out;
    private String room;
    private int directPort;
    private String directCode = "";
    private volatile int w, h, dpi;
    private volatile int realW, realH;
    /** 当前 JPEG 采集的 Surface / H.264 编码器输入 Surface */
    private volatile Surface jpegSurface;
    private volatile Surface encoderSurface;
    /** 最近一次编码器给的 SPS/PPS，重连或重建后要重发 */
    private volatile byte[] lastCsd;
    private android.hardware.display.DisplayManager displayMgr;
    private MediaProjection.Callback projectionCallback;
    private volatile long lastRebuildAt = 0;
    private volatile int failCount = 0;
    private android.hardware.display.DisplayManager.DisplayListener displayListener;
    private final AtomicBoolean alive = new AtomicBoolean(false);
    /** 锁屏/熄屏后保持 CPU 运行，防止 Doze 掐断抓帧和网络导致「分享自己断开」 */
    private PowerManager.WakeLock wakeLock;
    /** 防止屏幕自动熄屏：Android 14 熄屏会强制停止 MediaProjection */
    private PowerManager.WakeLock screenLock;
    private long lastSentAt;
    /** 上一帧的画面指纹，用来判断有没有变化 */
    private long lastPrint = 0;
    /** 强制补帧间隔：就算画面看着没变，也定期补一帧，避免对方永久停在旧画面 */
    /**
     * 强制补帧间隔 —— 也就是「画面静止时，最多隔多久一定刷新一次」。
     *
     * 原来是 700ms，实测下来协助方看到的就是一秒多才动一下，手感非常卡。
     * 而且真正的问题在于：屏幕上有小改动时，下面的变化检测很可能放行不了，
     * 只能等这个定时器兜底，于是每一处小改动都要等最多 700ms。
     * 收到 250ms（最差 4 帧/秒），响应立刻跟手很多；
     * 静止画面像素完全不变，不会因为缩短它而多花流量。
     */
    private static final long FORCE_FRAME_MS = 250;

    /**
     * 画质分档：从清楚到省流量。
     * v8（C3）：JPEG 独立画质策略 —— 默认长边 1280、质量 75 起步；
     * 动态降质单次最多 8 点；网络拥塞优先限制发送频率，长边最后才动，
     * 且长边低于 720 时不再当作「清晰画面」。
     */
    private static final int[] QUALITY_LONG   = { 1280, 1080, 960, 810, 720 };
    private static final int[] QUALITY_JPEG   = {   75,   65,  58,  55,  52 };
    /** 动态画面降质下限：保文字可读。 */
    private static final int MOTION_JPEG_MIN  = H264Tiers.JPEG_QUALITY_FLOOR;

    /** 自适应帧率区间：网络好时快，差了自动降。 */
    private static final long MIN_INTERVAL_MS = 42;     // 最快约 24 帧/秒，观感更顺
    /**
     * 最慢帧间隔。
     *
     * 原来这里是 1000ms（1 秒 1 帧）—— 这是个灾难性的下限：
     * 一旦因为网络抖动涨上去，画面就变成幻灯片，而且恢复极慢。
     * 150ms（约 7 帧/秒）是人还能接受的底线，再卡也不该比这更慢；
     * 真扛不住应该去降画质，而不是把画面冻住。
     */
    private static final long MAX_INTERVAL_MS = 150;

    /** 单帧字节上限，超过就降画质重压。中继对单条 WebSocket 消息有大小限制。 */
    /**
     * 单帧上限。原来 400KB 太大：手机上行往往只有几百 KB/s，
     * 一帧 400KB 要发一两秒，画面必然卡。再压到 128KB ——
     * 大陆上行走跨境链路时单帧越小，传完越快，画面越跟手；
     * 配合「默认从 720p 起步」，首帧不会一上来就把发送队列堵死。
     */
    private static final int MAX_FRAME_BYTES = 128 * 1024;

    /** 带宽上限：起始按 1.2MB/s 放开，扛不住会自动往下降档 */
    /**
     * 每秒字节配额（真正的「画质/帧率总闸」）。
     * 原来初始 1200KB/s、上限 2400KB/s，远超手机实际上行，
     * 超出的部分不会消失，而是堆进发送队列 —— 表现就是延迟越来越大、画面越来越卡。
     * 现在从保守值起步，靠实测反馈慢慢往上探。
     */
    private int bytesPerSecond = 1200 * 1024;

    /**
     * 发送队列里堆到这么多字节，就认定链路已经跟不上。
     * 大约相当于一两帧，超了就说明「我发得比网快」。
     */
    private static final long QUEUE_CONGESTED_BYTES = 320 * 1024;
    /**
     * 码率上限。不是「一定要用这么多」，而是「最多允许涨到这么多」：
     * 从 900KB/s 起步，链路好就慢慢往上探，一旦发现发不动立刻退回来。
     */
    private static final int MAX_BYTES_PER_SECOND = 4500 * 1024;
    private static final int MIN_BYTES_PER_SECOND = 400 * 1024;
    /** 连续几帧因为额度不够被丢，就认为链路撑不住，主动降码率 */
    private int budgetMiss = 0;

    /**
     * JPEG 质量微调偏置（0 ~ -20）。
     * 这是调节画质/带宽最便宜的旋钮：只影响压缩质量，不用重建 VirtualDisplay，
     * 也不会像改分辨率那样让画面闪一下。拥塞时优先动它。
     */
    private volatile int jpegBias = 0;

    /** 声音开关与参数 */
    private static final int AUDIO_RATE = AudioShare.RATE;
    private static final int AUDIO_CHANNELS = AudioShare.CHANNELS;
    private boolean audioOn = true;
    private AudioShare audio;
    /**
     * 声音走有界队列：超时或太旧就丢，绝不补发。
     * 声音一旦积压就会越拖越久，还会把视频挤在后面，只能靠"丢掉"来止血。
     */
    private volatile AudioSender audioSender;

    /** H2/H3：音频档位策略（网络正常 PCM16，带宽不足降 A-law 8k）。 */
    private final AudioTierPolicy audioTier = new AudioTierPolicy();
    /** H3：对端是否声明支持 A-law（老客户端不发 → 永远保持 PCM16）。 */
    private volatile boolean guestAlawSupported = false;
    /** G2/v9 C：分片大小自适应（中继与直连各一份，参数互不干扰）。 */
    private final ChunkSizePolicy chunkPolicyRelay = new ChunkSizePolicy();
    private final ChunkSizePolicy chunkPolicyDirect = new ChunkSizePolicy();

    /** 当前实际路径对应的分片策略（直连用直连那份，其余用中继那份）。 */
    private ChunkSizePolicy currentChunkPolicy() {
        return active() == alt && alt != null ? chunkPolicyDirect : chunkPolicyRelay;
    }

    /** 麦克风：让对方听到我说话（语音通话的一半） */
    private MicCapture mic;
    /** 麦克风开关，默认关，要用户按一下才开 */
    private volatile boolean micOn = false;
    /** 播对方说话的声音（协助方的麦克风） */
    private AudioPlay voiceIn;

    // ---- 运行时统计：直接显示在界面上，方便定位卡在哪一环 ----
    public volatile long statCapOk = 0;      // 成功抓到图
    public volatile long statCapNull = 0;    // 队列里没有新图
    public volatile long statCapFail = 0;    // 抓图抛异常
    public volatile long statRebuild = 0;    // 重建虚拟屏次数
    public volatile long statCostMs = 0;     // 上一帧总耗时
    public volatile long statQueuedKb = 0;   // 待发队列
    public volatile long statDrop = 0;       // 因超单帧上限被丢弃
    public volatile long statSkip = 0;       // 画面没变化被跳过

    /** 一行可读的运行状态，直接画在界面上 */
    public String statLine() {
        StringBuilder sb = new StringBuilder();
        // 构建来源（A2）：确认当前 APK 来自哪个分支/commit/Run，防止装错旧包
        try { sb.append(BuildInfo.line()).append("\n"); } catch (Throwable ignored) {}
        // v9 H：必须明确当前实际路径，不能只写「已连接」。
        Signal link = active();
        String path = link == null ? "未连接" : (link == alt ? "直连" : "中继");
        long relayRtt = out == null ? -1 : out.lastRttMs();
        long directRtt = alt == null ? -1 : alt.lastRttMs();
        if (h264Mode) {
            VideoEncoder enc = encoder;
            VideoSender snd = sender;
            sb.append("模式 H.264");
            if (enc != null) sb.append("（").append(enc.codecName()).append("）");
            sb.append(" · ").append(encW).append("x").append(encH)
              .append(" 目标").append(encFps).append("fps")
              .append(" 实际编码").append(encActualFps).append("fps")
              .append(" 显示").append(displayFps).append("fps")
              .append(" 目标").append(encBitrate / 1000).append("kbps")
              .append(" 档").append(H264Tiers.tier(h264Tier).name)
              .append(" 长边").append(H264Tiers.tier(h264Tier).targetLongEdge)
              .append(" 代次").append(streamGeneration);
            if (snd != null) {
                sb.append(" · 实发").append(snd.instantBps() * 8 / 1024).append("kbps")
                  .append(" 交付").append(snd.deliveredBytesPerSec() * 8 / 1024).append("kbps")
                  .append(" · 队列").append(snd.queuedBytes() / 1024).append("KB")
                  .append(" · 弃").append(snd.droppedFrames())
                  .append("（传输").append(snd.dropTransportCount())
                  .append("/失败").append(snd.dropSendFailedCount())
                  .append("/断链").append(snd.dropSeqGapCount())
                  .append("/过期").append(snd.dropStaleCount()).append("）");
            }
            sb.append(" · 编码").append(statH264Frames)
              .append(" 配置").append(statConfigSent)
              .append(" 重建").append(statEncoderRebuild);
            if (waitingKeyframe) sb.append(" · 等关键帧");
            sb.append(" · seq").append(statLastSeq);
            if (ackRttMs >= 0) sb.append(" · 显示往返").append(ackRttMs).append("ms");
            sb.append("\n路径 ").append(path)
              .append(" · 直连RTT").append(directRtt >= 0 ? directRtt + "ms" : "-")
              .append(" · 中继RTT").append(relayRtt >= 0 ? relayRtt + "ms" : "-")
              .append(" · 底层待发").append(link == null ? "-" : (link.queuedBytes() / 1024) + "KB")
              .append(" · 应用层待发").append(link == null ? "-" : (link.appWaitingBytes() / 1024) + "KB")
              .append(" · 发送失败").append(link == null ? "-" : String.valueOf(link.failedSends()));
            if (link != null) {
                long[] pc = link.prioritySentCounts();
                sb.append(" · 优先级已发 控制").append(pc[0])
                  .append("/音频").append(pc[1]).append("/视频").append(pc[2]);
            }
            sb.append("\n分片 ").append(guestChunkSize > 0
                            ? Math.min(guestChunkSize, currentChunkPolicy().chunkSize()) + "B"
                            : "关")
              .append("（中继").append(chunkPolicyRelay.chunkSize()).append("B")
              .append("/直连").append(chunkPolicyDirect.chunkSize()).append("B）")
              .append(" · 音频档 ").append(audioTier.formatName());
            sb.append("\n触控 TouchAck最近").append(touchAckRttMs >= 0 ? touchAckRttMs + "ms" : "-")
              .append(" p50 ").append(touchAckP50Ms >= 0 ? touchAckP50Ms + "ms" : "-")
              .append(" p95 ").append(touchAckP95Ms >= 0 ? touchAckP95Ms + "ms" : "-")
              .append(" · 拒绝").append(ControlService.touchRejectedCount())
              .append(" · 派发完成").append(ControlService.touchCompletedCount())
              .append(" · 最后").append(ControlService.lastTouchGestureId())
              .append("/").append(ControlService.lastTouchSeq());
            sb.append(touchDiagLines());
            sb.append(channelDiagLines());
            sb.append("\n音频 ").append(micOn ? "麦开" : "麦关")
              .append(" · 通道 ").append(active() == null ? "未连接" : "已连接")
              .append(audioStatSuffix());
            return sb.toString();
        }
        sb.append("模式 JPEG")
          .append(" · 抓帧 成功").append(statCapOk)
          .append(" 空").append(statCapNull)
          .append(" 异常").append(statCapFail)
          .append(" · 重建").append(statRebuild)
          .append(" · 发帧").append(framesSent)
          .append(" · 弃").append(statDrop).append(" 跳").append(statSkip);
        if (statDownscale > 0) sb.append(" 缩图").append(statDownscale);
        sb.append(" · 间隔").append(currentInterval).append("ms")
          .append(" · 耗时").append(statCostMs).append("ms")
          .append(" · 队列").append(statQueuedKb).append("KB")
          .append(" · 预算").append(bytesPerSecond / 1024).append("KB/s")
          .append(" · 画质").append(jpegBias);
        if (ackRttMs >= 0) sb.append(" · 显示往返").append(ackRttMs).append("ms");
        sb.append("\n路径 ").append(path)
          .append(" · 直连RTT").append(directRtt >= 0 ? directRtt + "ms" : "-")
          .append(" · 中继RTT").append(relayRtt >= 0 ? relayRtt + "ms" : "-")
          .append(" · 底层待发").append(link == null ? "-" : (link.queuedBytes() / 1024) + "KB")
          .append(" · 分片").append(guestChunkSize > 0
                  ? Math.min(guestChunkSize, currentChunkPolicy().chunkSize()) + "B" : "关");
        sb.append("\n触控 TouchAck最近").append(touchAckRttMs >= 0 ? touchAckRttMs + "ms" : "-")
          .append(" p50 ").append(touchAckP50Ms >= 0 ? touchAckP50Ms + "ms" : "-")
          .append(" p95 ").append(touchAckP95Ms >= 0 ? touchAckP95Ms + "ms" : "-")
          .append(" · 拒绝").append(ControlService.touchRejectedCount())
          .append(" · 派发完成").append(ControlService.touchCompletedCount());
        sb.append(touchDiagLines());
            sb.append(channelDiagLines());
        sb.append(audioStatSuffix());
        return sb.toString();
    }

    /**
     * v10 第七阶段：触控链路分段诊断（H.264 与 JPEG 两路共用）。
     * 每一行都能直接定位卡在哪一环：手指→入队、调度等待、控制 RTT 分阶段、
     * MOVE 合并/丢弃、Android 派发耗时 —— 不再只看视频 FPS 猜触控。
     */
    private String touchDiagLines() {
        StringBuilder sb = new StringBuilder();
        // v11 G：Touch 全阶段 RTT（RECEIVED/ACCEPTED/APPLIED）+ 终态计数
        sb.append("\n触控分段 接收").append(fmtMs(touchRecvRttMs))
          .append("（p50 ").append(fmtMs(touchRecvP50Ms))
          .append("/p95 ").append(fmtMs(touchRecvP95Ms)).append("）")
          .append(" · 准入").append(fmtMs(touchAccRttMs))
          .append("（p50 ").append(fmtMs(touchAccP50Ms))
          .append("/p95 ").append(fmtMs(touchAccP95Ms)).append("）")
          .append(" · 已派发APPLIED").append(fmtMs(touchAppliedRttMs))
          .append("（p50 ").append(fmtMs(touchAppliedP50Ms))
          .append("/p95 ").append(fmtMs(touchAppliedP95Ms)).append("）")
          .append(" · 完成").append(fmtMs(touchCompRttMs))
          .append("（p50 ").append(fmtMs(touchCompP50Ms))
          .append("/p95 ").append(fmtMs(touchCompP95Ms)).append("）")
          .append(" · 超时").append(touchTimeouts)
          .append(" · 待确认").append(touchPending)
          .append(" · SUPERSEDED").append(touchSupersededN)
          .append("（").append(fmtMs(touchSupersededRttMs)).append("）")
          .append(" · APPLIED").append(touchAppliedN)
          .append(" · GESTURE_COMPLETED").append(touchGestureDoneN)
          .append(" · REJECTED").append(touchRejectedN);
        sb.append("\n触控队列 入队").append(fmtMs(inputEnqueueP50Ms))
          .append("（p95 ").append(fmtMs(inputEnqueueP95Ms))
          .append("/最大 ").append(fmtMs(inputEnqueueMaxMs)).append("）")
          .append(" · 调度等").append(fmtMs(schedWaitP50Ms))
          .append("（p95 ").append(fmtMs(schedWaitP95Ms))
          .append("/最大 ").append(fmtMs(schedWaitMaxMs)).append("）")
          .append(" · 控制队列").append(controlQueueSize)
          .append("条/").append(controlQueueBytes / 1024).append("KB")
          .append(" · MOVE合并").append(coalescedMoves)
          .append(" · MOVE丢弃").append(droppedMoves)
          .append(" · 控制拒绝").append(controlRejected)
          .append(" · 底层未知").append(unknownQueueEpisodes);
        sb.append("\n派发 尝试").append(ControlService.dispatchAttemptCount())
          .append(" · 成功").append(ControlService.dispatchOkCount())
          .append(" · 失败").append(ControlService.dispatchFailCount())
          .append(" · onCompleted").append(ControlService.dispatchCompletedCount())
          .append(" · onCancelled").append(ControlService.dispatchCancelledCount())
          .append(" · 耗时p50 ").append(fmtMs(ControlService.p50DispatchMs()))
          .append("/p95 ").append(fmtMs(ControlService.p95DispatchMs()))
          .append("/最大 ").append(fmtMs(ControlService.maxDispatchMs()))
          .append(" · 被替换").append(ControlService.touchSupersededCount())
          .append(" · 段成功APPLIED").append(ControlService.touchAppliedCount());
        return sb.toString();
    }

    /**
     * v11 G：通道诊断 —— 明确展示当前实际路径与通道（Legacy / DualChannel）、
     * ControlChannel 状态与 RTT、MediaChannel 视频队列。RTT 与统计直接来自
     * 控制通道，不依赖媒体通道的 vack。
     */
    private String channelDiagLines() {
        StringBuilder sb = new StringBuilder();
        Signal s = out == null ? alt : out;
        String path = s == null ? "未连接" : (s == alt ? "直连" : "中继");
        // v11 G：如实反映当前实际通道（双通道就绪即 DualChannel）。
        dualChannelActive = s != null && s.isDualChannel();
        sb.append("\n连接 ").append(path)
          .append(" · 通道 ").append(dualChannelActive ? "DualChannel" : "Legacy");
        DualChannels d = hostDual;
        if (d != null && d.state() == DualChannels.State.DUAL) {
            sb.append(" · ControlChannel ")
              .append("RTTp50 ").append(fmtMs(d.rttP50Ms()))
              .append("/p95 ").append(fmtMs(d.rttP95Ms()))
              .append("/最大 ").append(fmtMs(d.rttMaxMs()))
              .append(" · 队列 ").append(d.controlQueueSize())
              .append("条/").append(d.controlQueueBytes() / 1024).append("KB")
              .append(" · 等待p95 ").append(fmtMs(d.controlWaitP95Ms()))
              .append(" · MOVE合并 ").append(d.coalescedMoveCount())
              .append(" · MOVE丢弃 ").append(d.droppedMoveCount());
            VideoSender snd = sender;
            if (snd != null) {
                sb.append("\nMediaChannel 视频队列 ").append(snd.queuedBytes() / 1024).append("KB")
                  .append(" · 实发 ").append(snd.instantBps() * 8 / 1024).append("kbps")
                  .append(" · 丢帧 ").append(snd.droppedFrames());
            }
        }
        return sb.toString();
    }

    private static String fmtMs(long ms) {
        return ms >= 0 ? ms + "ms" : "-";
    }

    /**
     * 声音队列的状态。声音开/关的延迟对比就靠这几个数字：
     * 队列长期非空或丢包持续增加，说明声音正在拖住链路。
     */
    private String audioStatSuffix() {
        AudioSender s = audioSender;
        if (s == null) return audioOn ? " · 声音 未启动" : " · 声音 关";
        return " · 声音 队列" + s.queuedPackets()
                + " 丢" + s.droppedFullPackets() + "/" + s.droppedStalePackets()
                + " 败" + s.failedPackets();
    }

    /** 诊断：每 2 秒往 logcat 打一行真实运行数据，卡顿时凭这个定位 */
    private long diagAt = 0;
    private long diagFrames = 0;
    private long diagBytes = 0;
    private long diagCostSum = 0;
    private long diagCostMax = 0;

    /** 前台服务这次没起来时的原因，用来给用户一个明确提示而不是闪退 */
    private String foregroundError = null;

    /** 累计发出去的画面帧数，用来判断画面到底有没有在传 */
    private volatile long framesSent = 0;
    /**
     * 起步画质档位。0 = 1280 长边最清楚（C3：JPEG 默认长边 1280、质量 75）。
     */
    private static final int START_QUALITY_LEVEL = 0;
    private volatile int qualityLevel = START_QUALITY_LEVEL;
    /** 需要按新画质重建虚拟屏幕（由抓帧循环执行，避免并发抢资源） */
    private volatile boolean needRebuild = false;

    // ================= 视频编码模式（H.264 / JPEG） =================
    //
    // 两条路互斥：H.264 模式下不再跑 JPEG 抓帧循环，JPEG 模式下没有编码器。
    // 原因很简单：两条同时跑等于把省下来的 CPU 又烧回去，还多占一份带宽。

    /** 当前是否走硬件 H.264。false = 旧的 JPEG 通道（兼容/回退） */
    private volatile boolean h264Mode = false;
    /** H.264 编码器（只在 h264Mode=true 时非 null） */
    private volatile VideoEncoder encoder;
    /** 统一的视频发送调度器：JPEG 和 H.264 都经过它 */
    private volatile VideoSender sender;
    /** 对方是否声明了支持 H.264（旧版本 App 不会声明，就继续走 JPEG） */
    private volatile boolean guestH264 = false;
    /** 丢帧/换编码器之后，还没等到关键帧：这期间不往网络送 P 帧 */
    private volatile boolean waitingKeyframe = true;
    /** 关键帧请求节流：避免丢帧风暴时反复重建编码器/重复请求 */
    private volatile long lastKeyframeRequestAt = 0;
    /** 最近一次送进 sender 的 H.264 序号，用来发现编码回调的序号缺口 */
    private volatile int lastH264Seq = 0;

    /** 视频帧序号：JPEG 和 H.264 共用一个计数器，接收端靠它发现丢帧 */
    private final java.util.concurrent.atomic.AtomicInteger seqCounter =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 最近一次编码目标的参数（重建编码器时复用） */
    private volatile int encW, encH, encFps = 24, encBitrate = 1500 * 1000;
    /** v9 G：编码器实际输出 FPS（编码回调每秒采样，不是 KEY_FRAME_RATE 的请求值）。 */
    private volatile int encActualFps = 0;
    private volatile long encFpsWindowStart = 0;
    private volatile int encFpsWindowFrames = 0;
    /** v9 G：接收端实际显示 FPS（由 vack 的 shown 增量算出）。 */
    private volatile int displayFps = 0;
    private volatile long displayFpsAtMs = 0;
    private volatile long displayFpsShown = 0;
    /** v9 F/H：协助端回传的最近 TouchAck RTT 统计（随 vack 捎带回来）。 */
    private volatile long touchAckRttMs = -1;
    private volatile long touchAckP50Ms = -1;
    private volatile long touchAckP95Ms = -1;
    /** v10 B/C/D：分阶段 TouchAck RTT、调度等待、合并/丢弃计数（随 vack 捎带回来）。 */
    private volatile long touchRecvRttMs = -1;
    private volatile long touchRecvP50Ms = -1;
    private volatile long touchRecvP95Ms = -1;
    private volatile long touchAccRttMs = -1;
    private volatile long touchAccP50Ms = -1;
    private volatile long touchAccP95Ms = -1;
    private volatile long touchCompRttMs = -1;
    private volatile long touchCompP50Ms = -1;
    private volatile long touchCompP95Ms = -1;
    private volatile long touchTimeouts = 0;
    private volatile long touchPending = 0;
    private volatile long schedWaitP50Ms = -1;
    private volatile long schedWaitP95Ms = -1;
    private volatile long schedWaitMaxMs = -1;
    private volatile long coalescedMoves = 0;
    private volatile long droppedMoves = 0;
    private volatile long droppedControl = 0;
    /** v11 A2：因旧手势未结束/容量不足被拒的新手势 DOWN。 */
    private volatile long controlRejected = 0;
    private volatile long controlQueueSize = 0;
    private volatile long controlQueueBytes = 0;
    private volatile long unknownQueueEpisodes = 0;
    private volatile long inputEnqueueP50Ms = -1;
    private volatile long inputEnqueueP95Ms = -1;
    private volatile long inputEnqueueMaxMs = -1;
    /** v11 B/G：APPLIED/SUPERSEDED/GESTURE_COMPLETED/REJECTED 阶段统计（随 vack 捎回）。 */
    private volatile long touchAppliedRttMs = -1;
    private volatile long touchAppliedP50Ms = -1;
    private volatile long touchAppliedP95Ms = -1;
    private volatile long touchSupersededRttMs = -1;
    private volatile long touchAppliedN = 0;
    private volatile long touchSupersededN = 0;
    private volatile long touchGestureDoneN = 0;
    private volatile long touchRejectedN = 0;
    /** v11 E/G：双通道模式（Legacy / DualChannel）。 */
    private volatile boolean dualChannelActive = false;
    /** v10 P4-2：对端是否报过交付数据、最后一次报告时间（delivered 为 0 的判断用）。 */
    private volatile boolean seenReceiverReport = false;
    private volatile long lastReceiverReportAtMs = 0;

    /**
     * v9 G：按目标帧率建编码器，硬件不支持该帧率时逐档降帧率重试
     * （目标 → 24 → 20 → 15），而不是直接回 JPEG。
     * 返回成功建好的编码器，失败返回 null；实际帧率记在 encFpsActual。
     */
    private volatile int encFpsActual = 0;

    private VideoEncoder createEncoderWithFpsFallback(int w, int h, int fps, int bitrate,
                                                      VideoEncoder.Sink sink) {
        int[] tries = new int[]{fps, 24, 20, 15};
        int last = -1;
        for (int f : tries) {
            if (f == last || f <= 0) continue;
            last = f;
            VideoEncoder enc = VideoEncoder.create(w, h, f, bitrate, sink);
            if (enc != null) {
                encFpsActual = f;
                return enc;
            }
        }
        encFpsActual = 0;
        return null;
    }
    /** 编码器挂到 VirtualDisplay 时用的密度（由档位长边换算） */
    private volatile int encDpi = 0;
    /** H.264 自适应档位索引（H264Tiers.java，默认「均衡」1280 长边）。 */
    private volatile int h264Tier = H264Tiers.DEFAULT_INDEX;
    /** 同一档内的码率微调系数（1.0 → 0.6），先动它，不动帧率和分辨率 */
    private volatile double h264BitrateFactor = 1.0;
    private volatile long lastTierChangeAt = 0;

    // ================= D：编码流代次 =================
    // 每次真正的编码流重建（分辨率变化 / 编码器更换 / H.264 重新初始化）
    // 都递增 streamGeneration；双方靠它区分新旧码流，旧代次的迟到帧一律拒绝。
    // 顺序保证：sendVideoMode（新代次+尺寸）在前，CSD 与 IDR 随编码器输出到达，
    // 两者走同一条 Signal 通道，入队顺序即到达顺序。
    private volatile long streamGeneration = 1;

    /** 编码器重建次数、关键帧等待次数、H.264 帧数、缩图次数 */
    public volatile long statEncoderRebuild = 0;
    public volatile long statKeyframeWait = 0;
    public volatile long statH264Frames = 0;
    public volatile long statDownscale = 0;
    public volatile long statConfigSent = 0;

    /** 帧序号 → 发送时刻（只保留最近一小段，用来算「发出到显示」的往返耗时） */
    private final java.util.LinkedHashMap<Integer, Long> seqSentAt =
            new java.util.LinkedHashMap<Integer, Long>() {
                @Override protected boolean removeEldestEntry(
                        java.util.Map.Entry<Integer, Long> eldest) {
                    return size() > 240;
                }
            };
    /** 最近一次帧确认的往返耗时（毫秒）；-1 表示还没收到过 */
    public volatile long ackRttMs = -1;
    public volatile long statAckCount = 0;

    /** 所有 VirtualDisplay 的创建/变更都走主线程，避免跨线程抢 DisplayManager */
    private final Handler mainH = new Handler(Looper.getMainLooper());
    /** 当前挂在 VirtualDisplay 上的 Surface，用来判断是否真的变了 */
    private volatile Surface displaySurface;
    /** 创建 VirtualDisplay 的次数。正常情况一次授权只应该 +1 */
    public volatile long statDisplayCreate = 0;
    /** 发送端记录的最近一次已发送/已显示序号 */
    public volatile int statLastSeq = 0;
    public volatile int statLastShownSeq = 0;

    /** 复用的位图，避免每帧都分配/回收 8MB 的内存（这是卡顿的主因） */
    private Bitmap reuseRaw;
    private ByteArrayOutputStream reuseBos;
    /** 最近一帧的位图（可能是复用块本身，也可能是裁剪出来的新块） */
    private Bitmap lastCropped;
    private int reuseRawW = 0;

    private volatile long currentInterval = MIN_INTERVAL_MS;
    private long windowStart = 0;
    private int windowBytes = 0;

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            // 被系统回收后重启：MediaProjection 的授权已经失效，无法静默恢复
            stopSelf();
            return START_NOT_STICKY;
        }

        // 只切麦克风的轻量指令：不重建录屏，处理完直接返回。
        // 这条分支必须在 startForegroundSelf 之前判断以外的位置——它也要保证前台，
        // 所以仍然先走前台，再从 intent 里取动作。
        if (ACTION_MIC.equals(intent.getAction())) {
            startForegroundSelf();
            if (alive.get()) {
                if (intent.getBooleanExtra(EXTRA_MIC, false)) startMic(); else stopMic();
            }
            return START_STICKY;
        }

        boolean fgOk = startForegroundSelf();

        if (alive.get()) return START_STICKY;

        // 前台服务没起来就必须停在这里。再往下走 getMediaProjection() 一定会抛
        // SecurityException 把应用直接搞崩（就是那个「一授权就闪退」）。
        // 主动停下并说清原因，比闪退强得多。
        if (!fgOk) {
            reportProblem("系统不允许启动屏幕分享服务，分享没有开始，请重试"
                    + (foregroundError == null ? "" : "（" + foregroundError + "）"));
            stopSelf();
            return START_NOT_STICKY;
        }

        // 让界面能直接拿到这个服务实例，用来开/关麦克风
        MainActivity.liveService = this;

        int rc = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent rd = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        room = intent.getStringExtra(EXTRA_ROOM);
        directPort = intent.getIntExtra(EXTRA_DIRECT_PORT, 0);
        directCode = intent.getStringExtra(EXTRA_DIRECT_CODE);
        if (directCode == null) directCode = "";
        if (rd == null || room == null) { stopSelf(); return START_NOT_STICKY; }

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        try {
            projection = mpm.getMediaProjection(rc, rd);
        } catch (Throwable t) {
            reportProblem("系统拒绝了屏幕分享授权，请重新点一次「分享屏幕」"
                    + (t.getMessage() == null ? "" : "（" + t.getMessage() + "）"));
            stopSelf();
            return START_NOT_STICKY;
        }
        if (projection == null) {
            reportProblem("屏幕分享授权已失效，请重新点一次「分享屏幕」");
            stopSelf();
            return START_NOT_STICKY;
        }

        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);

        realW = dm.widthPixels;
        realH = dm.heightPixels;
        int longSide = Math.max(dm.widthPixels, dm.heightPixels);
        double scale = (double) qualityLong() / longSide;
        w = Math.max(2, (int) (dm.widthPixels * scale) & ~1);   // 偶数，编码器友好
        h = Math.max(2, (int) (dm.heightPixels * scale) & ~1);
        dpi = (int) (dm.densityDpi * scale);

        projectionCallback = new MediaProjection.Callback() {
            @Override public void onStop() {
                // 系统收回录制授权（旋转、锁屏、用户点了停止、切换设备等）
                // 这里不能直接停服务，否则对方那边会永久没画面。
                onProjectionStopped();
            }
        };
        try {
            projection.registerCallback(projectionCallback, null);
        } catch (Throwable ignored) {
            // 注册失败只是收不到系统收回授权的回调，画面本身还能用
        }

        // 统一的视频发送调度器：所有视频帧都经它，队列有硬上限，
        // 音频和控制消息不排队，所以永远不会被视频堵住。
        sender = new VideoSender(new VideoSender.Transport() {
            @Override public boolean send(byte[] packet) {
                Signal s = active();
                if (s == null) return false;
                // G2/v9 B3：协商过的对端走分片，让控制消息能插进分片之间；
                // 未协商时保持原来的整包发送，老客户端行为不变。
                int live = guestChunkSize > 0
                        ? Math.min(guestChunkSize, currentChunkPolicy().chunkSize())
                        : 0;
                if (live > 0) {
                    return sendFragmented(s, packet, live);
                }
                return s.sendBytes(packet);
            }

            @Override public long queuedBytes() {
                Signal s = active();
                return s == null ? -1 : s.queuedBytes();
            }

            @Override public boolean connected() { return active() != null; }
        }, new VideoSender.Listener() {
            @Override public void onNeedKeyFrame() {
                // H.264 丢帧后必须重新从关键帧开始，否则对方会一直花屏
                if (!h264Mode) return;
                waitingKeyframe = true;
                statKeyframeWait++;
                requestKeyFrameAndConfig();
            }

            @Override public void onCongestion() {
                // 真实拥塞：先记下来，让自适应线程在下一拍降档
                goodStreak = 0;
            }

            @Override public void onKeyFrameTooLarge() {
                // E2：IDR 太大且链路真堵：先降编码器码率（降档链的第一步），
                // 让下一个 IDR 小一些，不要反复请求同样大小的帧
                if (h264Mode) {
                    android.util.Log.w("yuanxie", "关键帧过大触发降码率");
                    degradeH264();
                }
            }
        });
        sender.setTargetBytesPerSec(bytesPerSecond);
        sender.start();

        // 初始是 JPEG：先把画面传起来，等对方声明支持 H.264 再切。
        // 这样老版本 App 也能正常看，不会收到它不认识的码流。
        createJpegDisplay();

        // 旋转/折叠屏变化：只调整现有 VirtualDisplay 的尺寸和 Surface，
        // 绝不重新 createVirtualDisplay —— Android 14 上重复创建同一个
        // MediaProjection 的 VirtualDisplay 会直接失败。
        try {
            android.hardware.display.DisplayManager dmg =
                    (android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE);
            if (dmg != null) {
                displayListener = new android.hardware.display.DisplayManager.DisplayListener() {
                    @Override public void onDisplayAdded(int id) {}
                    @Override public void onDisplayRemoved(int id) {}
                    @Override public void onDisplayChanged(int id) {
                        if (id == android.view.Display.DEFAULT_DISPLAY) {
                            mainH.post(ShareService.this::onDisplayChanged);
                        }
                    }
                };
                dmg.registerDisplayListener(displayListener, mainH);
                displayMgr = dmg;
            }
        } catch (Throwable ignored) {}

        // 两条通道同时开着：
        //   out = 中继（协助方输房间号进来，跨境延迟高但哪里都能连）
        //   alt = 直连（协助方输地址 + 配对码，延迟只剩运营商那一段）
        // 谁先连上用谁，都连上时优先直连。
        out = new Signal(this, room, "host", RelayConfig.base(this), hostListener(false));
        out.setSink(hostSink());
        out.start();

        if (directPort > 0) {
            // relayBase 传空：Signal 走直连时根本不看它
            alt = new Signal(this, room, "host", "", hostListener(true));
            alt.setSink(hostSink());
            alt.useDirectListen(directPort, directCode);
            alt.start();
        }

        alive.set(true);
        RUNNING = true;
        // v9 F：触控确认回路。ControlService 派发/拒绝触控后经这里把 touchAck
        // 发回协助端，走当前实际路径的 P0 队列（不走视频通道）。
        ControlService.setTouchAckSender((gid, seq, stage, reason) -> {
            Signal a = active();
            if (a == null) return;
            try {
                JSONObject o = new JSONObject();
                o.put("gestureId", gid == null ? "" : gid);
                o.put("sequence", seq);
                o.put("stage", stage);
                o.put("reason", reason == null ? "" : reason);
                a.sendTag("touchAck", o);
            } catch (Throwable ignored) {}
        });
        try { android.util.Log.i("yuanxie", "服务端 " + BuildInfo.line()); } catch (Throwable ignored) {}
        acquireWakeLock();
        // 抓帧+压缩是持续的重活，用带优先级的单独线程，
        // 避免系统把它当普通后台线程降频，导致画面忽快忽慢。
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "yuanxie-capture");
            t.setPriority(Thread.NORM_PRIORITY + 2);
            return t;
        });
        worker.execute(this::loop);

        // 自适应线程：每秒看一次真实链路状况（丢帧、队列、往返耗时），
        // 按「先码率 → 再帧率 → 最后分辨率」的顺序降，反过来升。
        Thread adapt = new Thread(this::adaptLoop, "yx-adapt");
        adapt.setDaemon(true);
        adapt.start();

        // 声音和麦克风共用一条有界队列：满了丢最旧的，过期的直接不发。
        // 先建队列再启动采集，否则开头几包会被丢掉。
        // H1：音频有界队列 + 优先通道（直连时排在视频分片之前）。
        // H6：视频码率预算从目标码率里扣掉实际音频流量（见 applyAssistantAudioBudget）。
        audioSender = new AudioSender(new AudioSender.Transport() {
            // v10 P4-3：音频两条发送口必须一致走 P1。以前 send() 调 sendBytes
            //（P2 视频优先级），虽然 AudioSender 实际调的是 sendAudio()，
            // 但只要有任何路径走 send()，音频就会和视频分片抢同一优先级。
            // 现在 send() 也改走 sendAudioBytes，直连/中继都一样。
            @Override public boolean send(byte[] packet) {
                Signal link = active();
                return link != null && link.sendAudioBytes(packet);
            }

            @Override public boolean sendAudio(byte[] packet) {
                Signal link = active();
                return link != null && link.sendAudioBytes(packet);
            }
        });
        audioSender.start();

        // 抓取系统正在播放的声音，交给对方听。
        // 不支持或失败都只是没声音，绝不影响画面。
        audioOn = intent.getBooleanExtra(EXTRA_AUDIO, true);
        if (audioOn && AudioShare.supported()) {
            audio = new AudioShare(this, projection, this::sendAudio);
            audio.start();
        }

        // 对方说话的声音：默认就准备着，对方一开麦这边就能听到。
        // 播放器本身不采集任何东西，开着也不涉及隐私。
        voiceIn = new AudioPlay(MicCapture.RATE, MicCapture.CHANNELS);
        voiceIn.start();

        // 麦克风默认关。只有用户自己按了「说话：开」才会真的开始采集。
        if (intent.getBooleanExtra(EXTRA_MIC, false)) startMic();

        return START_STICKY;
    }

    /** 打开麦克风，把这里的声音传给对方。 */
    public void startMic() {
        try {
            if (mic != null) mic.stop();
            // 录音权限这会儿应该已经到手了，把前台服务的麦克风类型补上，
            // 否则系统会在后台把麦克风静默掐断（听起来就是「对方听不到」）。
            if (hasMic()) startForegroundSelf();
            // 先置真再启动：采集线程一开跑就回调，顺序反了头几包会被丢掉
            micOn = true;
            mic = new MicCapture(this, pcm -> {
                try {
                    AudioSender s = audioSender;
                    if (alive.get() && micOn && s != null) {
                        // H3：麦克风同样按当前音频档位打包
                        byte[] payload = pcm;
                        int rate = MicCapture.RATE;
                        String format = AudioCodec.FORMAT_PCM16;
                        if (audioTier.tier() == AudioTierPolicy.Tier.ALAW8) {
                            payload = AudioCodec.pcm16ToAlaw8k(pcm);
                            if (payload.length == 0) return;
                            rate = AudioCodec.ALAW_RATE;
                            format = AudioCodec.FORMAT_ALAW8;
                        }
                        s.offer(Frames.audio(Frames.KIND_HOST_MIC, rate,
                                MicCapture.CHANNELS, format, payload));
                    }
                } catch (Throwable ignored) {}
            });
            mic.start();
            notifyMicState();
        } catch (Throwable t) {
            micOn = false;
            notifyMicState();
        }
    }

    /** 关掉麦克风。 */
    public void stopMic() {
        micOn = false;
        MicCapture m = mic;
        mic = null;
        if (m != null) {
            try { m.stop(); } catch (Throwable ignored) {}
        }
        notifyMicState();
    }

    public boolean isMicActive() { return micOn; }

    /** 把开麦/关麦状态告诉界面，让用户随时知道自己在不在被听见。 */
    private void notifyMicState() {
        MIC_ON = micOn;
        try {
            sendBroadcast(new Intent(ACTION_MIC).putExtra("mic", micOn));
        } catch (Throwable ignored) {}
        MainActivity ui = MainActivity.current;
        if (ui != null) ui.onMicChanged(micOn);
        updateNotification();
    }

    private boolean isAlive() { return alive.get(); }

    /**
     * 录制授权被系统收回时的处理：
     * 1. 先通知对方「暂停了」，让对方界面显示提示而不是干等
     * 2. 尝试重新申请授权（需要用户点一下允许）
     * 3. 如果恢复不了，才真正停止
     */
    private void onProjectionStopped() {
        alive.set(false);
        RUNNING = false;
        releaseWakeLock();
        teardownVideo();
        if (audio != null) { audio.stop(); audio = null; }
        AudioSender as = audioSender;
        audioSender = null;
        if (as != null) as.stop();
        stopMic();
        if (voiceIn != null) { voiceIn.stop(); voiceIn = null; }
        // 两条通道都通知一声，避免对方停在旧画面上等
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("reason", "projection_stopped");
            Signal a = out;
            Signal b = alt;
            if (a != null) a.sendTag("shareStop", o);
            if (b != null) b.sendTag("shareStop", o);
        } catch (Throwable ignored) {}
        // 把界面叫到前台，让用户重新点一次「开始分享」
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            i.putExtra(MainActivity.EXTRA_RESUME_SHARE, true);
            i.putExtra(MainActivity.EXTRA_ROOM, room);
            startActivity(i);
        } catch (Throwable ignored) {}
        stopSelf();
    }

    // ================= 虚拟屏幕生命周期（A1） =================

    /**
     * 创建 JPEG 采集用的虚拟屏幕。
     *
     * 只有在「这次录屏授权之后第一次需要画面」时才会真的 createVirtualDisplay；
     * 之后所有尺寸/画质变化都走 {@link #applyDisplay} 的 resize/setSurface。
     */
    private void createJpegDisplay() {
        int[] t = jpegTargetSize();
        w = t[0]; h = t[1]; dpi = t[2];
        ImageReader old = reader;
        ImageReader r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        reader = r;
        jpegSurface = r.getSurface();
        applyDisplay(w, h, dpi, jpegSurface);
        if (old != null && old != r) {
            try { old.close(); } catch (Throwable ignored) {}
        }
    }

    /** 按当前画质档位算出 JPEG 采集尺寸。宽度对齐 16，避免行填充导致每帧整图拷贝。 */
    private int[] jpegTargetSize() {
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        wm.getDefaultDisplay().getRealMetrics(dm);
        realW = dm.widthPixels;
        realH = dm.heightPixels;
        int longSide = Math.max(1, Math.max(dm.widthPixels, dm.heightPixels));
        int target = qualityLong();
        int nw = Math.max(16, (int) (dm.widthPixels * (double) target / longSide) & ~15);
        int nh = Math.max(2, (int) (dm.heightPixels * (double) target / longSide) & ~1);
        int ndpi = (int) (dm.densityDpi * (double) target / longSide);
        return new int[]{nw, nh, Math.max(1, ndpi)};
    }

    /**
     * 把虚拟屏幕对齐到指定尺寸和 Surface。
     *
     * 关键规则：
     *  - 已经存在 VirtualDisplay 时只 resize + setSurface，绝不重新创建
     *    （Android 14 上同一个 MediaProjection 重复 createVirtualDisplay 会失败）
     *  - API 30 以下没有 setSurface，只能退一步重建（系统限制，不是这里的设计选择）
     */
    private void applyDisplay(int nw, int nh, int ndpi, Surface surface) {
        if (!isMainThread()) {
            final int fw = nw, fh = nh, fd = ndpi;
            final Surface fs = surface;
            mainH.post(() -> applyDisplay(fw, fh, fd, fs));
            return;
        }
        try {
            VirtualDisplay d = vd;
            if (d == null) {
                if (projection == null) return;
                d = projection.createVirtualDisplay("yuanxie", nw, nh, ndpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        surface, null, null);
                if (d == null) { failCount++; return; }
                vd = d;
                displaySurface = surface;
                w = nw; h = nh; dpi = ndpi;
                statDisplayCreate++;
                return;
            }
            if (nw != w || nh != h || ndpi != dpi) {
                d.resize(nw, nh, ndpi);
                w = nw; h = nh; dpi = ndpi;
                statRebuild++;
            }
            if (surface != null && surface != displaySurface) {
                if (Build.VERSION.SDK_INT >= 30) {
                    d.setSurface(surface);
                    displaySurface = surface;
                } else {
                    // 10 及以下没有 setSurface：只能重建一次，属于系统能力限制
                    try { d.release(); } catch (Throwable ignored) {}
                    vd = null;
                    displaySurface = null;
                    VirtualDisplay nd = projection.createVirtualDisplay("yuanxie", nw, nh, ndpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            surface, null, null);
                    if (nd != null) {
                        vd = nd;
                        displaySurface = surface;
                        statDisplayCreate++;
                    }
                }
            }
        } catch (Throwable t) {
            failCount++;
        }
    }

    private boolean isMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    /**
     * 屏幕尺寸变了（横竖屏、折叠屏展开、分屏）。
     *
     * JPEG 模式：换一个尺寸匹配的 ImageReader，再用 setSurface 挂到同一个 VirtualDisplay。
     * H.264 模式：重建编码器（尺寸变了），同样只 resize + setSurface。
     */
    private void onDisplayChanged() {
        long now = System.currentTimeMillis();
        if (now - lastRebuildAt < 400) return;
        lastRebuildAt = now;
        if (h264Mode) {
            rebuildEncoderOnMain("屏幕尺寸变化");
            return;
        }
        int[] t = jpegTargetSize();
        if (t[0] == w && t[1] == h) return;
        w = t[0]; h = t[1]; dpi = t[2];
        ImageReader old = reader;
        ImageReader r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        reader = r;
        jpegSurface = r.getSurface();
        applyDisplay(w, h, dpi, jpegSurface);
        if (old != null && old != r) {
            try { old.close(); } catch (Throwable ignored) {}
        }
    }

    /** 画质档位变化：JPEG 只需要换一个尺寸匹配的 ImageReader，不重建 VirtualDisplay。 */
    private void rebuildJpegQuality() {
        if (h264Mode || reader == null) return;
        int[] t = jpegTargetSize();
        if (t[0] == w && t[1] == h) return;
        w = t[0]; h = t[1]; dpi = t[2];
        ImageReader old = reader;
        ImageReader r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        reader = r;
        jpegSurface = r.getSurface();
        applyDisplay(w, h, dpi, jpegSurface);
        if (old != null && old != r) {
            try { old.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 起前台服务。返回是否成功 —— 这个返回值很关键：
     * 前台服务没起来时如果还往下走，getMediaProjection() 会抛 SecurityException，
     * 用户看到的就是「一授权就闪退」。
     */
    private boolean startForegroundSelf() {
        try {
            startForegroundSelfInner();
            foregroundError = null;
            return true;
        } catch (Throwable t) {
            foregroundError = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : "：" + t.getMessage());
            return false;
        }
    }

    /** 录音权限是否已经授予 */
    private boolean hasMic() {
        try {
            return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 分享出问题时同时通知界面和广播，两种路都试一遍 */
    private void reportProblem(String why) {
        MainActivity ui = MainActivity.current;
        if (ui != null) ui.onRelayProblem(why);
        try {
            sendBroadcast(new Intent(ACTION_PEER).putExtra("relayProblem", why));
        } catch (Throwable ignored) {}
    }

    private void startForegroundSelfInner() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel ch = new NotificationChannel(
                "yuanxie", "远协屏幕分享", NotificationManager.IMPORTANCE_LOW);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(ch);
        Notification n = new Notification.Builder(this, "yuanxie")
                .setContentTitle(micOn ? "远协正在分享屏幕（麦克风开）" : "远协正在分享屏幕")
                .setContentText(micOn
                        ? "对方能看见屏幕，并且能听见你说话"
                        : "对方可以看见并操作你的屏幕")
                .setSmallIcon(R.drawable.ic_notify)
                .setOngoing(true)
                .build();
        // 带上类型再 startForeground：安卓 14+ 必须显式声明这次用到哪些前台类型。
        //
        // 这里的坑（就是「一授权就闪退」的原因）：
        // 麦克风这个前台类型要求「录音权限已经授予」，而录音权限是运行时权限，
        // 用户没给过。没给还带上麦克风类型，startForeground 必定抛 SecurityException；
        // 兜底那次如果仍然按清单声明（清单里同时写了 mediaProjection|microphone）
        // 也一样会失败，于是前台服务根本没起来，紧接着的 getMediaProjection()
        // 又抛 SecurityException —— 表现就是一点分享屏幕就闪退。
        // 所以：类型要按「实际拿到的权限」来给，缺哪个就不带哪个。
        int types = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        if (hasMic()) {
            types |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(9, n, types);
            } else {
                startForeground(9, n);
            }
        } catch (Throwable t) {
            // 组合类型不被系统接受就退回「只声明录屏」：能分享画面是第一位的
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(9, n,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                throw t;
            }
        }
    }

    /**
     * 开麦/关麦之后刷新通知。
     * 为什么必须刷新：安卓要求「正在采集麦克风」必须在前台通知里看得见，
     * 用户划下通知栏就能确认自己在不在被听见，这是隐私底线。
     */
    private void updateNotification() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 26) return;
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification n = new Notification.Builder(this, "yuanxie")
                    .setContentTitle(micOn ? "远协正在分享屏幕（麦克风开）" : "远协正在分享屏幕")
                    .setContentText(micOn
                            ? "对方能看见屏幕，并且能听见你说话"
                            : (framesSent > 0
                                    ? "对方可以看见并操作你的屏幕 · 已发送 " + framesSent + " 帧"
                                    : "正在准备画面…（还没发出任何画面）"))
                    .setSmallIcon(R.drawable.ic_notify)
                    .setOngoing(true)
                    .build();
            nm.notify(9, n);
        } catch (Throwable ignored) {}
    }

    /**
     * 声音包比画面小得多，走独立的有界队列；积压只会丢，不会补发。
     *
     * H3：按当前音频档位打包 —— 正常是 PCM16@16k，降档后是 A-law@8k。
     * 转换在这里做（采集侧不改），所以降档/升档都不需要重启采集，
     * 也不会打断正在播放的声音。
     */
    private void sendAudio(byte[] pcm) {
        try {
            AudioSender s = audioSender;
            if (!alive.get() || s == null || pcm == null || pcm.length == 0) return;
            byte[] payload = pcm;
            int rate = AUDIO_RATE;
            String format = AudioCodec.FORMAT_PCM16;
            if (audioTier.tier() == AudioTierPolicy.Tier.ALAW8) {
                payload = AudioCodec.pcm16ToAlaw8k(pcm);
                if (payload.length == 0) return;
                rate = AudioCodec.ALAW_RATE;
                format = AudioCodec.FORMAT_ALAW8;
            }
            s.offer(Frames.audio(Frames.KIND_SYSTEM_AUDIO, rate, AUDIO_CHANNELS, format, payload));
        } catch (Throwable ignored) {}
    }

    /** 直连通道（协助方直接连进来时用）；没开直连时为 null */
    private volatile Signal alt;

    // ================= G2：视频分片 =================
    // 对方在 videoCap 里声明 chunk（分片大小）后启用；未协商则保持整包发送。
    // 初始 8KB：一条 512KB 的消息要写 ~60ms（按 64Mbps），期间触控完全排不上；
    // 切成 8KB 后每片只占 ~1ms，触控可以插进分片之间。
    private volatile int guestChunkSize = 0;
    /** 分片用的帧标识（与视频 seq 分开，避免与帧序号语义混淆）。 */
    private final java.util.concurrent.atomic.AtomicInteger chunkFrameId =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /**
     * 把一整个视频包切成分片发出去（v9 B3：增量投递）。
     *
     * v8 这里用循环连续调 sendBytes 发全部分片 —— 中继路径下分片会
     * 一次性进 OkHttp 内部队列，触控再也插不进来。
     * 现在只做切分，把整帧分片列表交给 Signal.sendFrameParts，
     * 由 EgressScheduler 逐片提交：每片之间重新检查 P0 控制队列、
     * 检查底层 queueSize 水位；同帧分片顺序不变，缺片整帧丢弃。
     */
    private boolean sendFragmented(Signal link, byte[] packet, int size) {
        if (size <= 0 || packet == null || packet.length <= size) {
            return link.sendBytes(packet);
        }
        int kind = Frames.KIND_H264;
        boolean key = false;
        boolean config = false;
        try {
            int jsonLen = ((packet[1] & 0xFF) << 24) | ((packet[2] & 0xFF) << 16)
                    | ((packet[3] & 0xFF) << 8) | (packet[4] & 0xFF);
            if (packet[0] == 0 && jsonLen > 0 && 5 + jsonLen <= packet.length) {
                JSONObject meta = new JSONObject(new String(packet, 5, jsonLen,
                        java.nio.charset.StandardCharsets.UTF_8));
                kind = meta.optInt("K", Frames.KIND_H264);
                key = meta.optInt("I", 0) == 1;
                config = meta.optInt("C", 0) == 1;
            }
        } catch (Throwable ignored) {}
        int fid = chunkFrameId.incrementAndGet();
        java.util.List<byte[]> parts = Frames.chunkify(packet, size, streamGeneration,
                fid, kind, key, config);
        return link.sendFrameParts(parts);
    }

    // ---- 路径选择：默认偏向直连，但必须用实测证据纠正，不能"连上就永远用" ----
    private volatile boolean preferDirect = true;
    private long lastPathSwitchAt = 0;
    private long pathCandidateSince = 0;
    private boolean pathCandidateDirect = false;
    private long relayFailSeen = 0;
    private long directFailSeen = 0;

    /** 当前真正可用的通道：优先选中的路径；选中的断了才回落到另一条。 */
    private Signal active() {
        Signal d = alt;
        Signal r = out;
        boolean dUp = d != null && d.connected();
        boolean rUp = r != null && r.connected();
        if (preferDirect) {
            if (dUp) return d;
            if (rUp) return r;
            return null;
        }
        if (rUp) return r;
        if (dUp) return d;
        return null;
    }

    /**
     * 每秒给两条路径打分。只有备用路径连续 3 秒都明显更好、且距上次切换
     * 至少 5 秒，才允许切换 —— 避免网络抖一下就来回跳，画面反复花屏。
     */
    private void evaluatePath(Signal direct, Signal relay) {
        long now = System.currentTimeMillis();
        if (direct == null || relay == null || !direct.connected() || !relay.connected()) {
            pathCandidateSince = 0;
            return;
        }
        long df = direct.failedSends();
        long rf = relay.failedSends();
        long dDelta = Math.max(0, df - directFailSeen);
        long rDelta = Math.max(0, rf - relayFailSeen);
        directFailSeen = df;
        relayFailSeen = rf;

        long ds = pathScore(direct, dDelta);
        long rs = pathScore(relay, rDelta);
        boolean alternativeBetter = preferDirect ? rs + 150 < ds : ds + 150 < rs;
        boolean alternativeIsDirect = !preferDirect;
        if (!alternativeBetter) {
            pathCandidateSince = 0;
            return;
        }
        if (pathCandidateSince == 0 || pathCandidateDirect != alternativeIsDirect) {
            pathCandidateSince = now;
            pathCandidateDirect = alternativeIsDirect;
            return;
        }
        if (now - pathCandidateSince < 3000) return;
        if (now - lastPathSwitchAt < 5000) return;
        switchPath(alternativeIsDirect, "score direct=" + ds + " relay=" + rs);
    }

    /** RTT + 排队时延 + 最近发送失败，都是可观测值；数值越小越好。 */
    private long pathScore(Signal s, long failedDelta) {
        if (s == null || !s.connected()) return Long.MAX_VALUE;
        long rtt = s.lastRttMs();
        if (rtt <= 0) rtt = 200;          // 还没测到 RTT 时不当作最优路径
        long queued = s.queuedBytes();
        if (queued < 0) queued = 0;
        VideoSender snd = sender;
        long bps = snd == null ? 0 : snd.instantBps();
        if (bps < 16 * 1024) bps = 16 * 1024;
        long queueDelay = Math.min(4000, queued * 1000 / bps);
        long failPenalty = Math.min(900, failedDelta * 150);
        return rtt + queueDelay + failPenalty;
    }

    private void switchPath(boolean toDirect, String why) {
        if (preferDirect == toDirect) return;
        preferDirect = toDirect;
        lastPathSwitchAt = System.currentTimeMillis();
        pathCandidateSince = 0;
        // 旧路径上的手势和视频参考链都失效了，必须释放/重建。
        try { ControlService.releaseAll("path switch"); } catch (Throwable ignored) {}
        waitingKeyframe = true;
        lastKeyframeRequestAt = 0;
        VideoSender snd = sender;
        if (snd != null) snd.resetSync("path switch");
        sendVideoMode();
        android.util.Log.i("yuanxie", "传输路径切换：" + (toDirect ? "直连" : "中继")
                + "（" + why + "）");
    }

    /**
     * 被帮助方的消息处理。中继和直连共用同一套逻辑 ——
     * 对方点一下、按返回键、说话，走哪条路进来的都该长一样。
     */
    private Signal.Listener hostListener(final boolean directSide) {
        return new Signal.Listener() {
            @Override public void onOpen() {
                // v12 B：每次 host 连接生成新 sessionId，能力交换只认本次会话。
                hostCapSessionId = "s" + Long.toHexString(System.nanoTime());
                hostCapVersion++;
                guestH264 = false;
                // 新连接：对端能力未知，音频先回到原始音质、观察窗口清零
                guestAlawSupported = false;
                audioTier.setAlawSupported(false);
                audioTier.resetObservation();
                waitingKeyframe = true;
                if (sender != null) sender.resetSync("transport reopened");
                // 新直连刚建立时，如果中继已经在跑，先别立刻切过去：
                // 等 RTT/队列实测证据，由 evaluatePath() 决定，避免抖动切换。
                if (directSide) {
                    Signal relay = out;
                    if (relay != null && relay.connected()) preferDirect = false;
                }
                sendVideoMode();
                // 请对方重新声明解码能力：对面可能在我们之前就进房间了，
                // 它的 videoCap 只在它自己建连时发一次，不重新问就永远收不到。
                try {
                    JSONObject hello = new JSONObject();
                    hello.put("dualChannel", true); // v11 D2：本 host 支持双通道
                    hello.put("sessionId", hostCapSessionId); // v12 B：本次会话标识
                    hello.put("capabilityVersion", hostCapVersion);
                    Signal a = out;
                    Signal b = alt;
                    if (a != null) a.sendTag("videoHello", hello);
                    if (b != null) b.sendTag("videoHello", hello);
                } catch (Throwable ignored) {}
                // 中继一连上只是「连到了中转站」，不代表对方在线；
                // 直连连上就是对方真的连过来了，这时候得告诉界面。
                if (directSide) {
                    MainActivity ui = MainActivity.current;
                    if (ui != null) ui.onPeerChanged(true);
                    try {
                        sendBroadcast(new Intent(ACTION_PEER).putExtra("online", true));
                    } catch (Throwable ignored) {}
                    // 直连没有中继替我们广播「我在线」，自己发一条，
                    // 否则对方界面会一直停在「等待对方开始分享」
                    try {
                        org.json.JSONObject o = new org.json.JSONObject();
                        o.put("online", true);
                        Signal b = alt;
                        if (b != null) b.sendTag("peer", o);
                    } catch (Throwable ignored) {}
                }
            }

            @Override public void onMessage(JSONObject obj) { hostMessage(obj); }

            @Override public void onClosed(String why) {
                // 通道断开：释放远端正在进行的连续手势，避免手指卡在屏幕上。
                try { ControlService.releaseAll("transport closed"); } catch (Throwable ignored) {}
                // 一条断了但另一条还活着，就别报错打扰用户
                if (active() != null) return;
                MainActivity ui = MainActivity.current;
                if (ui != null) ui.onRelayProblem(why);
                try {
                    sendBroadcast(new Intent(ACTION_PEER).putExtra("relayProblem", why));
                } catch (Throwable ignored) {}
            }
        };
    }

    /** v12 A/D：guest 声明双通道能力 → host 建立 control/media 独立连接。
     * v12 A：总开关关闭时不创建任何新连接，保持 legacy。
     * v12 D：SWITCHING 阻止重复创建，FAILED 清理完毕后可换新 generation 重试。 */
    private volatile DualChannels hostDual;
    // ---- v12 B：host 能力交换状态 ----
    private volatile String hostCapSessionId = "";
    private volatile int hostCapVersion = 0;
    private volatile String guestCapSessionId = "";
    private volatile int guestCapVersion = -1;
    private volatile boolean guestDualSupported = false;
    // ---- v12 C：Worker 能力（host 侧，来自 ready 消息）----
    private volatile boolean hostWorkerCapVerified = false;
    private volatile int hostWorkerProtocolVersion = 0;
    private volatile String hostWorkerCommit = "";

    /** v12 B：重发完整 videoHello（dualChannel + sessionId + generation）。 */
    private void sendFullVideoHello() {
        try {
            JSONObject hello = new JSONObject();
            hello.put("dualChannel", true);
            hello.put("sessionId", hostCapSessionId);
            hello.put("capabilityVersion", hostCapVersion);
            Signal a = out;
            Signal b = alt;
            if (a != null) a.sendTag("videoHello", hello);
            if (b != null) b.sendTag("videoHello", hello);
        } catch (Throwable ignored) {}
    }

    private synchronized void openDualChannels() {
        if (!Signal.DUAL_CHANNEL_ENABLED) return;
        // v12 C：Worker 能力验证是强制门槛（对端 App 声明不算数）。
        if (!hostWorkerCapVerified) return;
        // v12 B：guest 能力必须在本次 session 中验证过。
        if (!guestDualSupported || !hostCapSessionId.equals(guestCapSessionId)) return;
        if (hostDual != null) return;
        Signal s = out == null ? alt : out;
        if (s == null) return;
        DualChannels d = new DualChannels(RelayConfig.base(this), room, "host",
                new DualChannels.Callbacks() {
                    @Override public void onControlText(JSONObject o) {
                        hostMessage(o);
                    }
                    @Override public void onMediaBinary(byte[] b) {
                        // media 通道的画面/声音复用 Signal 的完整解析（hostSink）。
                        s.relayBinary(b);
                    }
                    @Override public void onState(DualChannels.State st, String why) {
                        try {
                            android.util.Log.i("yuanxie", "双通道状态 " + st + "：" + why);
                        } catch (Throwable ignored) {}
                    }
                    @Override public void onFallbackToLegacy(String why) {
                        // v12 D：Signal.send 检查 State.DUAL，FAILED 后自动回退。
                        try {
                            android.util.Log.i("yuanxie", "回退 legacy：" + why);
                        } catch (Throwable ignored) {}
                    }
                });
        hostDual = d;
        try { s.setDualChannels(d); } catch (Throwable ignored) {}
        d.open();
    }

    private void hostMessage(JSONObject obj) {
        String tag = obj.optString("tag", obj.optString("t"));
        if ("ready".equals(tag)) {
            // v12 C：Worker ready 带真实协议能力 —— host 侧重记录，
            // 只有明确 dualChannel=true 才允许建立第二条连接。
            hostWorkerProtocolVersion = obj.optInt("protocolVersion", 0);
            hostWorkerCapVerified = obj.optBoolean("dualChannel", false);
            hostWorkerCommit = obj.optString("workerCommit", "");
        } else if ("peer".equals(tag)) {
            // 协助方上下线。品牌机可能限制后台广播，所以直接回调界面，
            // 广播只作为兜底（界面不在前台时靠它）。
            boolean online = obj.optBoolean("online", false);
            // v12 B：guest 后进入（或重连）时，host 重发完整 videoHello，
            // 保证任何入房顺序都能完成能力交换。
            if (online) sendFullVideoHello();
            MainActivity ui = MainActivity.current;
            if (ui != null) ui.onPeerChanged(online);
            try {
                sendBroadcast(new Intent(ACTION_PEER).putExtra("online", online));
            } catch (Throwable ignored) {}
        } else if ("cmd".equals(tag)) {
            ControlService.run(ShareService.this, obj);
            if (obj.optString("type", "").startsWith("touch")) return;
            TouchOverlay.dot(ShareService.this, obj.optDouble("x", 0), obj.optDouble("y", 0));
        } else if ("tapScreen".equals(tag) || "swipeScreen".equals(tag)) {
            ControlService.runScreenSpace(ShareService.this, obj, tag.startsWith("swipe"));
            if (obj.optString("type", "").startsWith("touch")) return;
            TouchOverlay.dot(ShareService.this, obj.optDouble("x", 0), obj.optDouble("y", 0));
        } else if ("back".equals(tag)) {
            ControlService.pressBack();
        } else if ("home".equals(tag)) {
            Intent h = new Intent(Intent.ACTION_MAIN);
            h.addCategory(Intent.CATEGORY_HOME);
            h.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(h);
        } else if ("videoCap".equals(tag)) {
            // v12 B：只接受本次 session 的能力声明；旧 session 的迟到响应作废。
            String sid = obj.optString("sessionId", "");
            if (!hostCapSessionId.equals(sid)) return;
            // 对方声明解码能力。只有它明确说支持 H.264，才敢把 K=4 发过去。
            guestH264 = obj.optBoolean("h264", false);
            guestCapSessionId = sid;
            guestCapVersion = obj.optInt("capabilityVersion", -1);
            guestDualSupported = obj.optBoolean("dualChannel", false);
            // v11 D2：对方声明双通道能力 → 协商入口（总开关关闭时保持 legacy）。
            if (guestDualSupported) openDualChannels();
            // G2：分片能力协商。旧客户端不发 chunk 字段 → 保持整包发送。
            int chunk = obj.optInt("chunk", 0);
            guestChunkSize = chunk >= 1024 && chunk <= 64 * 1024 ? chunk : 0;
            // G2：对端愿意接收的最大分片，自适应放大时不得越界（两条路径各一份）
            int chunkMax = obj.optInt("chunkMax", 0);
            int peerMax = chunkMax > 0 ? chunkMax : 32 * 1024;
            chunkPolicyRelay.setPeerMax(peerMax);
            chunkPolicyDirect.setPeerMax(peerMax);
            // H3：对端能不能解 A-law（老客户端不发 → 永远保持 PCM16）
            guestAlawSupported = obj.optBoolean("alaw", false);
            audioTier.setAlawSupported(guestAlawSupported);
            audioTier.resetObservation();
            if (guestH264) {
                if (h264Mode) requestKeyFrameAndConfig();
                else maybeEnableH264();
            }
        } else if ("videoFallback".equals(tag)) {
            // 对方解码器起不来：立刻回 JPEG，别让它一直黑屏
            guestH264 = false;
            if (h264Mode) disableH264("对方解码器不可用");
        } else if ("keyframe".equals(tag)) {
            if (h264Mode) {
                waitingKeyframe = true;
                requestKeyFrameAndConfig();
            }
        } else if ("vack".equals(tag)) {
            onFrameAck(obj.optInt("n", 0));
            // F2：接收端的真实交付证据（累计字节/显示帧数/RTT）
            if (obj.has("rx")) {
                onReceiverReport(obj.optLong("rx", 0), obj.optLong("shown", 0),
                        obj.has("rtt") ? obj.optLong("rtt", -1) : -1);
            }
            // v9 F/H：协助端随 vack 捎带的 TouchAck RTT 统计（它自己时钟算的往返耗时）。
            if (obj.has("tack")) {
                touchAckRttMs = obj.optLong("tack", -1);
                touchAckP50Ms = obj.optLong("tack50", -1);
                touchAckP95Ms = obj.optLong("tack95", -1);
            }
            // v10 B/C/D：分阶段 RTT、调度等待、合并/丢弃计数（老客户端没有这些字段就保持旧值）。
            if (obj.has("tackRecv")) {
                touchRecvRttMs = obj.optLong("tackRecv", -1);
                touchRecvP50Ms = obj.optLong("tackRecv50", -1);
                touchRecvP95Ms = obj.optLong("tackRecv95", -1);
            }
            if (obj.has("tackAcc")) {
                touchAccRttMs = obj.optLong("tackAcc", -1);
                touchAccP50Ms = obj.optLong("tackAcc50", -1);
                touchAccP95Ms = obj.optLong("tackAcc95", -1);
            }
            if (obj.has("tackComp")) {
                touchCompRttMs = obj.optLong("tackComp", -1);
                touchCompP50Ms = obj.optLong("tackComp50", -1);
                touchCompP95Ms = obj.optLong("tackComp95", -1);
            }
            if (obj.has("tackTimeout")) touchTimeouts = obj.optLong("tackTimeout", 0);
            if (obj.has("tackPending")) touchPending = obj.optLong("tackPending", 0);
            // v11 B/G：APPLIED（已进派发回调）/ SUPERSEDED（被更新替换）/
            // GESTURE_COMPLETED / REJECTED 的阶段统计。
            if (obj.has("tackApplied")) {
                touchAppliedRttMs = obj.optLong("tackApplied", -1);
                touchAppliedP50Ms = obj.optLong("tackApplied50", -1);
                touchAppliedP95Ms = obj.optLong("tackApplied95", -1);
            }
            if (obj.has("tackSuperseded")) touchSupersededRttMs = obj.optLong("tackSuperseded", -1);
            if (obj.has("tackAppliedN")) touchAppliedN = obj.optLong("tackAppliedN", 0);
            if (obj.has("tackSupersededN")) touchSupersededN = obj.optLong("tackSupersededN", 0);
            if (obj.has("tackGestureDoneN")) touchGestureDoneN = obj.optLong("tackGestureDoneN", 0);
            if (obj.has("tackRejectedN")) touchRejectedN = obj.optLong("tackRejectedN", 0);
            if (obj.has("schedWait50")) {
                schedWaitP50Ms = obj.optLong("schedWait50", -1);
                schedWaitP95Ms = obj.optLong("schedWait95", -1);
                schedWaitMaxMs = obj.optLong("schedWaitMax", -1);
            }
            if (obj.has("coalMoves")) {
                coalescedMoves = obj.optLong("coalMoves", 0);
                droppedMoves = obj.optLong("dropMoves", 0);
                droppedControl = obj.optLong("dropCtl", 0);
                // v11 A2：因旧手势未结束 / 容量不足被拒的新手势 DOWN。
                controlRejected = obj.optLong("rejDown", 0);
                controlQueueSize = obj.optLong("ctlQ", 0);
                controlQueueBytes = obj.optLong("ctlQB", 0);
                unknownQueueEpisodes = obj.optLong("unkQ", 0);
            }
            if (obj.has("inEnq50")) {
                inputEnqueueP50Ms = obj.optLong("inEnq50", -1);
                inputEnqueueP95Ms = obj.optLong("inEnq95", -1);
                inputEnqueueMaxMs = obj.optLong("inEnqMax", -1);
            }
        }
    }

    /**
     * 二进制包的接收方：被帮助方这边只关心「对方说话的声音」，
     * 自己发出去的系统声音和自己麦克风不需要回放（回放就是回声）。
     */
    private Signal.Sink hostSink() {
        return new Signal.Sink() {
            @Override public void onVideo(org.json.JSONObject meta, byte[] jpg) {
                // 被帮助方不接收画面
            }

            @Override public void onAudio(int kind, byte[] pcm, int rate, int channels) {
                if (kind != Frames.KIND_GUEST_MIC) return;
                AudioPlay p = voiceIn;
                if (p != null) p.feed(pcm);
            }

            @Override public void onAudio(int kind, byte[] pcm, int rate, int channels,
                                          String format) {
                if (kind != Frames.KIND_GUEST_MIC) return;
                // H3：协助方也可能降到 A-law，这里解码回 PCM16 再播
                byte[] decoded = pcm;
                if (AudioCodec.FORMAT_ALAW8.equals(format)) {
                    decoded = AudioCodec.alaw8kToPcm16k(pcm);
                }
                AudioPlay p = voiceIn;
                if (p != null) p.feed(decoded);
            }
        };
    }

    /**
     * JPEG 采集循环（H.264 模式下这个循环只做维护，不抓帧）。
     *
     * 变化点：
     *  - 帧不再直接塞给 WebSocket，而是交给 VideoSender：队列有上限，超出丢旧帧
     *  - 拥塞时先停下采集（不再编码过期画面），而不是把帧堆进网络
     *  - 超大帧走 encodeBounded 的多级降质/缩图，实在压不下来才丢，并记原因
     */
    private void loop() {
        while (alive.get()) {
            long t0 = System.currentTimeMillis();
            try {
                recycleTemp();
                if (h264Mode) {
                    // H.264 由编码器回调驱动，这里不抓帧、不压缩，只睡一小会儿
                    try { Thread.sleep(60); } catch (InterruptedException e) { return; }
                    continue;
                }
                if (needRebuild) {
                    needRebuild = false;
                    mainH.post(this::rebuildJpegQuality);
                }
                VideoSender snd = sender;
                Signal link = active();
                if (link == null) {
                    // 没人看的时候不抓帧、不编码：省电，也不会因为「丢帧」
                    // 把画质自适应误判成网络拥塞。
                    try { Thread.sleep(currentInterval); } catch (InterruptedException e) { return; }
                    continue;
                }
                long queued = snd == null ? 0 : snd.queuedBytes();
                long linkQueued = link.queuedBytes();
                statQueuedKb = Math.max(queued, linkQueued) / 1024;
                if (queued > QUEUE_CONGESTED_BYTES || linkQueued > QUEUE_CONGESTED_BYTES
                        || (snd != null && snd.stalled())) {
                    // 队列已经堆起来了：这一轮不抓帧、不编码，先让队列排空。
                    // 宁可少几帧，也不要让对方看到慢半拍的旧画面。
                    onCongestion(Math.max(queued, linkQueued));
                } else {
                    Bitmap bmp = captureBitmap();
                    boolean sendable = bmp != null && shouldSend(bmp);
                    if (bmp != null && !sendable) statSkip++;
                    if (sendable) {
                        int q = qualityJpeg();
                        // 画面快速移动时降一点质量换帧率，静止看字时仍然是满质量。
                        // C3：动态画面一次最多降 8 个质量点（旧版直接 -20，文字瞬间发虚）。
                        int d = lastDiffBits;
                        if (d > 20)      q = Math.max(MOTION_JPEG_MIN, q - H264Tiers.JPEG_MOTION_DROP_MAX);
                        else if (d > 8)  q = Math.max(MOTION_JPEG_MIN, q - 4);

                        byte[] jpg = encodeBounded(bmp, q);
                        if (jpg != null) {
                            int seq = seqCounter.incrementAndGet();
                            statLastSeq = seq;
                            byte[] framed = Frames.video(realW, realH, seq,
                                    System.currentTimeMillis(), jpg);
                            noteSeq(seq);
                            if (snd != null && snd.offer(framed, false, seq)) {
                                diag(framed.length, System.currentTimeMillis() - t0);
                                framesSent++;
                                if (framesSent % 30 == 0) updateNotification();
                                lastSentAt = System.currentTimeMillis();
                                budgetMiss = 0;
                                speedUp();
                            } else {
                                statDrop++;
                                slowDown();
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
            long cost = System.currentTimeMillis() - t0;
            statCostMs = cost;
            long sleep = Math.max(0, currentInterval - cost);
            if (sleep > 0) {
                try { Thread.sleep(sleep); } catch (InterruptedException e) { return; }
            }
        }
    }

    /**
     * 把一帧压到上限以内（A3）。
     *
     * 顺序：先按当前质量压 → 超限就逐级降质量 → 还超限才缩小图像尺寸
     * → 仍然超限就丢弃并记原因。每一步都有次数上限，绝不会对同一帧无限重压。
     */
    private byte[] encodeBounded(Bitmap bmp, int startQuality) {
        if (bmp == null) return null;
        int q = Math.max(20, Math.min(92, startQuality));
        byte[] jpg = encode(bmp, q);
        int tries = 0;
        while (jpg != null && jpg.length > MAX_FRAME_BYTES && q > 22 && tries++ < 5) {
            q = Math.max(22, q - 12);
            jpg = encode(bmp, q);
        }
        if (jpg != null && jpg.length > MAX_FRAME_BYTES) {
            // 质量已经到下限：缩图再压（最多两次），这比直接丢帧友好得多
            Bitmap cur = bmp;
            for (int i = 0; i < 2 && jpg != null && jpg.length > MAX_FRAME_BYTES; i++) {
                int nw = Math.max(16, (cur.getWidth() * 85 / 100) & ~1);
                int nh = Math.max(16, (cur.getHeight() * 85 / 100) & ~1);
                if (nw >= cur.getWidth() || nh >= cur.getHeight()) break;
                Bitmap scaled = null;
                try {
                    scaled = Bitmap.createScaledBitmap(cur, nw, nh, false);
                    jpg = encode(scaled, Math.max(22, q));
                } catch (Throwable ignored) {
                    jpg = null;
                } finally {
                    if (scaled != null && scaled != bmp && !scaled.isRecycled()) {
                        try { scaled.recycle(); } catch (Throwable ignored) {}
                    }
                }
            }
            if (jpg != null && jpg.length > MAX_FRAME_BYTES) {
                statDownscale++;
            }
        }
        if (jpg == null || jpg.length > MAX_FRAME_BYTES) {
            // 记录丢弃原因：真机排查时能一眼看出是「压不下来」还是「网络问题」
            statDrop++;
            android.util.Log.w("yuanxie", "JPEG 帧超上限被丢弃："
                    + (jpg == null ? "编码失败" : (jpg.length / 1024) + "KB > "
                    + (MAX_FRAME_BYTES / 1024) + "KB"));
            return null;
        }
        return jpg;
    }

    /** 回收上一帧临时创建的裁剪块（复用块要留着）。 */
    private void recycleTemp() {
        Bitmap c = lastCropped;
        lastCropped = null;
        if (c != null && c != reuseRaw && !c.isRecycled()) c.recycle();
    }

    /** 把当前帧压成 JPEG。 */
    private byte[] encode(Bitmap bmp, int quality) {
        if (bmp == null) return null;
        ByteArrayOutputStream b = bos();
        b.reset();
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, b);
        return b.toByteArray();
    }

    private ByteArrayOutputStream bos() {
        if (reuseBos == null) reuseBos = new ByteArrayOutputStream(256 * 1024);
        return reuseBos;
    }

    private int qualityLong() { return QUALITY_LONG[Math.min(qualityLevel, QUALITY_LONG.length - 1)]; }
    private int qualityJpeg() {
        int q = QUALITY_JPEG[Math.min(qualityLevel, QUALITY_JPEG.length - 1)] + jpegBias;
        return Math.max(28, Math.min(92, q));
    }

    /**
     * 网络扛不住时降档。
     *
     * 顺序很关键：**先降画质，最后才降帧率**。
     * 画质掉一点人眼很快就适应，帧率掉一半立刻就觉得卡。
     *
     * 以前这里是反的（先 +90ms 帧间隔），而且降的步子（90）远大于升的步子（14），
     * 形成「棘轮效应」：几次抖动就把帧间隔顶到 1 秒，之后要几十秒才能爬回来。
     * 这就是用户说的「越用越卡」。现在降和升都是 6 / 12 的小步，完全对称。
     */
    private void degrade() {
        // ① 最便宜的一档：只压 JPEG 质量
        if (jpegBias > -20) {
            jpegBias = Math.max(-20, jpegBias - 6);
            return;
        }
        // ② 再小幅放慢帧率（步长很小，且只到 150ms 为止）
        if (currentInterval < MAX_INTERVAL_MS) {
            currentInterval = Math.min(MAX_INTERVAL_MS, currentInterval + 12);
            return;
        }
        // ③ 码率配额（真正参与发送节流的那一个）
        if (bytesPerSecond > MIN_BYTES_PER_SECOND) {
            bytesPerSecond = Math.max(MIN_BYTES_PER_SECOND, bytesPerSecond * 4 / 5);
            applyJpegPacing();
            return;
        }
        // ④ 实在撑不住，才降分辨率 —— 这个动作最重，所以放在最后
        if (qualityLevel < QUALITY_LONG.length - 1) {
            qualityLevel++;
            needRebuild = true;
        }
    }

    /** 把当前的每秒字节配额真正交给发送调度器（它按这个速度节流）。 */
    private void applyJpegPacing() {
        VideoSender snd = sender;
        if (snd != null && !h264Mode) snd.setTargetBytesPerSec(videoBudgetBytes(bytesPerSecond));
    }

    /**
     * 网络变好时往回升。顺序和 degrade 正好相反：先把帧率拉满，
     * 再恢复画质。和 degrade 对称，避免只能降不能升。
     */
    private void upgrade() {
        // 和 degrade 严格镜像对称，每一步都能原路退回，
        // 不会出现「降得下去、升不回来」。
        if (currentInterval > MIN_INTERVAL_MS) {
            currentInterval = Math.max(MIN_INTERVAL_MS, currentInterval - 12);
            return;
        }
        if (jpegBias < 0) {
            jpegBias = Math.min(0, jpegBias + 6);
            return;
        }
        if (qualityLevel > 0) {
            qualityLevel--;
            needRebuild = true;
            return;
        }
        if (bytesPerSecond < MAX_BYTES_PER_SECOND) {
            bytesPerSecond = Math.min(MAX_BYTES_PER_SECOND, bytesPerSecond * 11 / 10);
            applyJpegPacing();
        }
    }

    private int goodStreak = 0;
    /** 上一帧的抽样差异位数（0~64），越大说明画面动得越厉害 */
    private int lastDiffBits = 0;

    private void speedUp() {
        currentInterval = Math.max(MIN_INTERVAL_MS, currentInterval - 10);
        // 连续顺畅 25 帧就往上探一档（原来要 40 帧，恢复太慢）
        if (++goodStreak >= 25) {
            goodStreak = 0;
            upgrade();
        }
    }

    private void slowDown() {
        goodStreak = 0;
        degrade();
    }

    /**
     * 发送队列堆积：真实带宽不够了。
     *
     * 注意这里动的是 bytesPerSecond（真实配额），而不是画质偏置 ——
     * 队列堆积说明「总量」超了，单纯降画质不解决问题。
     * 以前没有这个信号，只能靠自己的预算自说自话，
     * 结果上行跟不上时帧全堆在内存里，画面越来越滞后。
     */
    private void onCongestion(long queued) {
        // 真实队列堆积 = 真的发不出去，这时候降档才有意义。
        goodStreak = 0;
        jpegBias = Math.max(-20, jpegBias - 6);
    }

    /** 每 2 秒往 logcat 打一行真实数据，卡顿时直接看这个 */
    private void diag(long sentBytes, long costMs) {
        diagFrames++;
        diagBytes += sentBytes;
        diagCostSum += costMs;
        if (costMs > diagCostMax) diagCostMax = costMs;
        long now = System.currentTimeMillis();
        if (diagAt == 0) { diagAt = now; diagFrames = 0; diagBytes = 0; return; }
        if (now - diagAt < 2000) return;
        long dt = now - diagAt;
        if (diagFrames > 0) {
            android.util.Log.i("yuanxie", String.format(
                    java.util.Locale.US,
                    "画面 帧率=%.1f/s 间隔=%dms 耗时=均%d最大%dms 画质偏置=%d 预算=%dKB/s 队列=%dKB 帧均=%dKB",
                    diagFrames * 1000.0 / dt, currentInterval,
                    diagCostSum / diagFrames, diagCostMax, jpegBias,
                    bytesPerSecond / 1024,
                    active() == null ? -1 : active().queuedBytes() / 1024,
                    diagBytes / diagFrames / 1024));
        } else {
            android.util.Log.i("yuanxie", "画面 2 秒内一帧都没发出去（画面静止或被背压挡住）");
        }
        AudioSender as = audioSender;
        if (as != null) {
            android.util.Log.i("yuanxie", String.format(java.util.Locale.US,
                    "声音 队列=%d 已发=%d 丢满=%d 丢旧=%d 失败=%d",
                    as.queuedPackets(), as.sentPackets(),
                    as.droppedFullPackets(), as.droppedStalePackets(), as.failedPackets()));
        }
        diagAt = now;
        diagFrames = 0;
        diagBytes = 0;
        diagCostSum = 0;
        diagCostMax = 0;
    }

    /** 每秒发送字节数配额，超了就等下一轮。 */
    /**
     * 每秒配额只用来观测，**不再用来丢帧**。
     *
     * 保留它是为了在诊断行里看到「这一秒发了多少」，方便判断实际吞吐。
     * 真正决定降不降档的是 queuedBytes()（WebSocket 待发队列），
     * 那才是链路的真实状况。
     */
    private void accountBytes(int bytes) {
        long now = System.currentTimeMillis();
        if (now - windowStart > 1000) {
            windowStart = now;
            windowBytes = 0;
        }
        windowBytes += bytes;
    }


    /**
     * 给画面加一个头：[0x00][4 字节长度][{"M":[真实宽,真实高],"A":0}][JPEG]
     * 协助方靠这个头把点击位置换算成真实屏幕坐标。
     */
    /**
     * 打包一帧画面。
     * 包结构：[0x00][4 字节 JSON 长度][JSON 头][JPEG]
     * JSON 头里 K=0 表示画面。
     */
    private byte[] withMeta(byte[] jpg) {
        return Frames.video(realW, realH, jpg);
    }

    /**
     * 打包一段系统声音。
     * K=1 表示系统声音，S=采样率，C=声道数。这部分是纯 PCM 数据。
     */
    private byte[] withAudio(byte[] pcm) {
        return Frames.audio(Frames.KIND_SYSTEM_AUDIO, AUDIO_RATE, AUDIO_CHANNELS, pcm);
    }

    private byte[] frame(String json, byte[] payload) {
        return Frames.frame(json, payload);
    }

    private Bitmap captureBitmap() {
        Image img = null;
        ImageReader r = reader;
        if (r == null) return null;
        try {
            // acquireLatestImage 本身就会丢弃队列里的旧帧、直接给最新的一帧。
            // 这里只是确保拿到的一定是最新的，拿不到就等下一轮。
            img = r.acquireLatestImage();
            if (img == null) { statCapNull++; return null; }

            Image.Plane plane = img.getPlanes()[0];
            java.nio.ByteBuffer buf = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * w;
            if (rowPadding < 0) { img.close(); img = null; return null; }
            // 抓到的图和当前设定的宽高对不上，说明屏幕尺寸变了，重建后再等下一帧
            if (rowStride < pixelStride * w) {
                // 屏幕尺寸变了，重建采集（帧已确认，先关掉再重建）
                img.close();
                img = null;
                mainH.post(this::rebuildJpegQuality);
                return null;
            }

            int rawW = (w + rowPadding / pixelStride) & ~1;
            if (rawW < w) rawW = w;

            // 复用位图：尺寸没变就一直用同一块，不再每帧分配回收
            Bitmap raw = reuseRaw;
            if (raw == null || raw.isRecycled() || reuseRawW != rawW || raw.getHeight() != h) {
                if (raw != null && !raw.isRecycled()) raw.recycle();
                raw = Bitmap.createBitmap(rawW, h, Bitmap.Config.ARGB_8888);
                reuseRaw = raw;
                reuseRawW = rawW;
            }

            buf.rewind();
            raw.copyPixelsFromBuffer(buf);
            failCount = 0;
            statCapOk++;

            // 有行填充时需要裁掉多余像素
            if (rowPadding != 0) {
                Bitmap cropped = Bitmap.createBitmap(raw, 0, 0, w, h);
                lastCropped = cropped;
                return cropped;
            }
            lastCropped = raw;
            return raw;
        } catch (Throwable t) {
            failCount++;
            statCapFail++;
            // 连续抓不到图（典型就是旋转后尺寸失配），强制重建一次
            if (failCount >= 5) {
                failCount = 0;
                mainH.post(this::rebuildJpegQuality);
            }
            return null;
        } finally {
            if (img != null) img.close();
        }
    }

    /** 画面几乎没变就不发，省流量；但最多每 1.5 秒强发一次保证心跳。 */
    /**
     * 判断画面是否值得发。
     *
     * 以前是比较 JPEG 字节，但 JPEG 是有损压缩，同一个静止画面重压两次
     * 字节也可能完全不同，导致误判：没动却一直发（浪费带宽），
     * 或者动了却判成没变（画面卡住）。
     *
     * 改成在压缩前直接对像素抽样做指纹，又快又准。
     */
    private boolean shouldSend(Bitmap bmp) {
        long now = System.currentTimeMillis();

        // 每隔一段时间强制补一帧，确保对方画面不会永久停在旧帧
        if (now - lastSentAt > FORCE_FRAME_MS) {
            lastPrint = print(bmp);
            lastDiffBits = 0;          // 补帧不算「画面在动」
            return true;
        }

        long p = print(bmp);
        long prev = lastPrint;
        lastPrint = p;
        if (prev == 0) return true;

        // 判据从「至少 4 个采样点变化」放宽到「有 1 个点变化就发」。
        // 像素是精确值、不是有损压缩的结果，所以静止画面差异恒为 0，
        // 放宽判据不会让静止画面白跑流量，只会让真实的细微改动立刻发出去。
        int diffBits = Long.bitCount(p ^ prev);
        lastDiffBits = diffBits;
        return diffBits > 1;
    }

    /** 从位图抽样算出 64 位指纹，代表整屏的粗略内容。 */
    private long print(Bitmap bmp) {
        try {
            int bw = bmp.getWidth(), bh = bmp.getHeight();
            if (bw <= 0 || bh <= 0) return 0;
            long h = 1125899906842597L;
            // 固定网格抽样 16x16 = 256 个点，均匀覆盖整屏。
            // 原来是 8x8（64 点）—— 太稀了：屏幕上一个小按钮亮起、
            // 光标闪一下、弹个小提示，很可能一个采样点都没打中，
            // 于是这一帧被判成「没变化」直接丢掉，对方只能等定时补帧才看得到。
            // 这就是「点了半天没反应」的手感来源。
            for (int gy = 0; gy < 16; gy++) {
                int y = (bh - 1) * gy / 15;
                for (int gx = 0; gx < 16; gx++) {
                    int x = (bw - 1) * gx / 15;
                    h = h * 31 + bmp.getPixel(x, y);
                }
            }
            return h;
        } catch (Throwable t) {
            return 0;
        }
    }

    // ================= H.264 编码通道（B） =================

    /**
     * 尝试切到 H.264。条件不满足就保持 JPEG —— 这是正常回退，不是错误。
     *
     * 之所以要等对方声明 videoCap：
     * 旧版本 App 不认识 K=4，会把码流当成声音去播，等于把对方弄坏。
     */
    private void maybeEnableH264() {
        if (h264Mode || !guestH264) return;
        // API 30 以下没有 VirtualDisplay.setSurface，无法在 JPEG/编码器之间换 Surface。
        // 这类设备继续用 JPEG，功能和画质完全不受影响。
        if (Build.VERSION.SDK_INT < 30) return;
        mainH.post(this::enableH264OnMain);
    }

    private void enableH264OnMain() {
        if (h264Mode || vd == null || !alive.get() || projection == null) return;
        applyTierSize();
        // D2：新编码流 = 新代次。videoMode（含，代次）→ CSD → IDR 的顺序由下面的调用保证：
        // 先 sendVideoMode，再由编码器回调发配置和关键帧。
        streamGeneration++;
        VideoEncoder enc = createEncoderWithFpsFallback(encW, encH, encFps, encBitrate, encoderSink());
        if (enc == null) {
            // 没有可用的硬件编码器：继续走 JPEG，绝不把这种情况当启动失败
            android.util.Log.i("yuanxie", "没有可用的 H.264 硬件编码器，继续使用 JPEG");
            guestH264 = false;
            return;
        }
        encoder = enc;
        encoderSurface = enc.inputSurface();
        h264Mode = true;
        waitingKeyframe = true;
        lastCsd = null;
        if (sender != null) sender.resetSync("h264 enable");
        applyDisplay(encW, encH, encDpi, encoderSurface);
        // JPEG 的 ImageReader 这时已经不再被 VirtualDisplay 使用，可以关掉省内存
        ImageReader old = reader;
        reader = null;
        jpegSurface = null;
        if (old != null) { try { old.close(); } catch (Throwable ignored) {} }
        if (sender != null) {
            sender.setH264(true);
            sender.setTargetBytesPerSec(videoBudgetBytes(encBitrate / 8));
        }
        // 代次和模式先到，CSD/IDR 随编码器输出到达（顺序天然正确）
        sendVideoMode();
        android.util.Log.i("yuanxie", "切到 H.264：" + enc.codecName()
                + (enc.isHardwareAccelerated() ? "（硬件加速）" : "（非硬件，当前模式应回退 JPEG）")
                + " " + encW + "x" + encH
                + " " + encFps + "fps " + (encBitrate / 1000) + "kbps"
                + " 代次" + streamGeneration
                + (enc.acceptedParams().isEmpty() ? "" : " [" + enc.acceptedParams() + "]"));
    }

    /** 按当前 H.264 档位计算编码尺寸/帧率/码率/密度（保持原始宽高比，宽对齐 16）。 */
    private void applyTierSize() {
        H264Tiers.Tier t = H264Tiers.tier(h264Tier);
        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        wm.getDefaultDisplay().getRealMetrics(dm);
        realW = dm.widthPixels;
        realH = dm.heightPixels;
        int[] size = H264Tiers.encodeSize(t.targetLongEdge, realW, realH);
        encW = size[0];
        encH = size[1];
        encFps = t.fps;
        encBitrate = (int) (t.bitrateKbps * 1000 * h264BitrateFactor);
        encDpi = Math.max(1, (int) (dm.densityDpi * (double) t.targetLongEdge
                / Math.max(1, Math.max(dm.widthPixels, dm.heightPixels))));
    }

    /** 编码器输出回调：配置包 → 先发；关键帧 → 从它开始恢复；普通帧 → 排队。 */
    private VideoEncoder.Sink encoderSink() {
        return new VideoEncoder.Sink() {
            @Override public void onConfig(byte[] csd) {
                if (csd == null || csd.length == 0) return;
                lastCsd = csd;
                sendVideoConfig(csd);
            }

            @Override public void onFrame(byte[] data, boolean keyFrame, long ptsUs) {
                if (!h264Mode || data == null || data.length == 0) return;
                VideoSender snd = sender;
                if (snd == null || !snd.isH264()) return;
                if (data.length > VideoEncoder.MAX_UNIT_BYTES) {
                    // 单包太大，中继/直连都不适合发：请求降码率并等下一个关键帧
                    statDrop++;
                    waitingKeyframe = true;
                    snd.resetSync("oversized encoded frame");
                    degradeH264();
                    requestKeyFrameAndConfig("oversized encoded frame");
                    return;
                }
                VideoSender.SyncState state = snd.syncState();
                if (state == VideoSender.SyncState.WAIT_CONFIG) {
                    statKeyframeWait++;
                    return;
                }
                if (state == VideoSender.SyncState.WAIT_IDR && !keyFrame) {
                    statKeyframeWait++;
                    return;   // 旧参考链里的 P 帧不能独立解码
                }
                if (waitingKeyframe && !keyFrame) {
                    statKeyframeWait++;
                    return;
                }
                int seq = seqCounter.incrementAndGet();
                statLastSeq = seq;
                byte[] pkt = Frames.h264(realW, realH, encW, encH, streamGeneration,
                        seq, System.currentTimeMillis(), ptsUs,
                        keyFrame, false, data);
                if (snd.offer(pkt, keyFrame, seq)) {
                    lastH264Seq = seq;
                    if (keyFrame) waitingKeyframe = false;
                    noteSeq(seq);
                    statH264Frames++;
                    // v9 G：实际编码 FPS 按回调采样（1 秒窗口），不是目标值。
                    long nowMs = System.currentTimeMillis();
                    if (encFpsWindowStart == 0) encFpsWindowStart = nowMs;
                    encFpsWindowFrames++;
                    if (nowMs - encFpsWindowStart >= 1000) {
                        encActualFps = (int) (encFpsWindowFrames * 1000L
                                / Math.max(1, nowMs - encFpsWindowStart));
                        encFpsWindowStart = nowMs;
                        encFpsWindowFrames = 0;
                    }
                } else {
                    statDrop++;
                    waitingKeyframe = true;
                    if (h264Mode) requestKeyFrameAndConfig("offer rejected");
                }
            }

            @Override public void onError(String why) {
                android.util.Log.w("yuanxie", "编码器出错，回退 JPEG：" + why);
                mainH.post(() -> disableH264OnMain("编码器出错"));
            }
        };
    }

    /** 发编码器配置（SPS/PPS）。独立通道，不能被普通帧队列淘汰。 */
    private void sendVideoConfig(byte[] csd) {
        if (csd == null || csd.length == 0) return;
        // 配置包不占新的帧序号：它不是一个可显示帧，接收端按 C=1 单独处理
        int seq = seqCounter.get();
        byte[] pkt = Frames.h264(realW, realH, encW, encH, streamGeneration,
                seq, System.currentTimeMillis(), 0L, true, true, csd);
        VideoSender snd = sender;
        if (snd != null && snd.offerConfig(pkt)) statConfigSent++;
    }

    /** 请求立刻补关键帧，并把 SPS/PPS 再发一遍（丢帧/重连后必须）。 */
    private void requestKeyFrameAndConfig() {
        requestKeyFrameAndConfig("requested");
    }

    /**
     * 合并短时间内的重复请求：丢帧风暴里每个 P 帧都会触发一次，
     * 不去重就会不断重建编码器，反而永远拿不到稳定的新 IDR。
     */
    private void requestKeyFrameAndConfig(String why) {
        if (!h264Mode) return;
        long now = System.currentTimeMillis();
        if (now - lastKeyframeRequestAt < 500L) return;
        lastKeyframeRequestAt = now;
        waitingKeyframe = true;
        VideoSender snd = sender;
        if (snd != null) snd.resetSync(why);
        VideoEncoder enc = encoder;
        if (enc != null) {
            try { enc.requestKeyFrame(); } catch (Throwable ignored) {}
        }
        byte[] csd = lastCsd;
        if (csd != null) sendVideoConfig(csd);
    }

    /** 告诉对方当前的视频模式（H.264 或 JPEG）。 */
    private void sendVideoMode() {
        try {
            JSONObject o = new JSONObject();
            o.put("mode", h264Mode ? "h264" : "jpeg");
            o.put("w", realW);
            o.put("h", realH);
            o.put("w2", encW);
            o.put("h2", encH);
            // D2：模式包携带完整参数 + 代次。代次变化 = 解码器必须重建。
            o.put("fps", h264Mode ? encFps : 0);
            o.put("bitrate", h264Mode ? encBitrate : 0);
            o.put("generation", streamGeneration);
            Signal a = out;
            Signal b = alt;
            if (a != null) a.sendTag("videoMode", o);
            if (b != null) b.sendTag("videoMode", o);
        } catch (Throwable ignored) {}
    }

    private void disableH264(String why) {
        mainH.post(() -> disableH264OnMain(why));
    }

    /** 回到 JPEG 通道。必须保证：编码器停掉、ImageReader 重新挂回同一个 VirtualDisplay。 */
    private void disableH264OnMain(String why) {
        if (!h264Mode) return;
        h264Mode = false;
        waitingKeyframe = true;
        lastKeyframeRequestAt = 0;
        guestH264 = false;
        VideoEncoder enc = encoder;
        encoder = null;
        lastCsd = null;
        if (sender != null) {
            sender.setH264(false);
            sender.setTargetBytesPerSec(bytesPerSecond);
        }
        // 先把 VirtualDisplay 切回 ImageReader，再释放编码器 Surface
        createJpegDisplay();
        encoderSurface = null;
        if (enc != null) {
            try { enc.stop(); } catch (Throwable ignored) {}
        }
        sendVideoMode();
        android.util.Log.i("yuanxie", "回到 JPEG 通道：" + why);
    }

    /** 用当前档位重建编码器（分辨率/帧率变了）。VirtualDisplay 只 resize + setSurface。 */
    private void rebuildEncoderOnMain(String why) {
        if (!h264Mode || vd == null || !alive.get()) return;
        VideoEncoder old = encoder;
        encoder = null;

        applyTierSize();
        // D2：真正的编码流重建 = 新代次 videoMode 先发，CSD/IDR 随后
        streamGeneration++;
        VideoEncoder enc = createEncoderWithFpsFallback(encW, encH, encFps, encBitrate, encoderSink());
        if (enc == null) {
            disableH264OnMain(why + "：编码器重建失败");
            return;
        }
        encoder = enc;
        encoderSurface = enc.inputSurface();
        statEncoderRebuild++;
        waitingKeyframe = true;
        lastKeyframeRequestAt = 0;
        // 新 Surface 先挂上去，再停旧编码器，避免中间有一段时间没有画面源
        applyDisplay(encW, encH, encDpi, encoderSurface);
        if (old != null) { try { old.stop(); } catch (Throwable ignored) {} }
        if (sender != null) {
            sender.setH264(true);
            sender.setTargetBytesPerSec(videoBudgetBytes(encBitrate / 8));
        }
        // 顺序：videoMode（新代次+尺寸）→ CSD（编码器 onConfig）→ IDR（requestKeyFrame 触发）
        sendVideoMode();
        enc.requestKeyFrame();
        android.util.Log.i("yuanxie", "编码器重建（" + why + "）：" + encW + "x" + encH
                + " " + encFps + "fps " + (encBitrate / 1000) + "kbps 代次" + streamGeneration);
    }

    /** 停止视频链路（编码器 + 发送器）。可以重复调用。 */
    private void teardownVideo() {
        h264Mode = false;
        VideoSender snd = sender;
        sender = null;
        if (snd != null) {
            try { snd.stop(); } catch (Throwable ignored) {}
        }
        VideoEncoder enc = encoder;
        encoder = null;
        encoderSurface = null;
        if (enc != null) {
            try { enc.stop(); } catch (Throwable ignored) {}
        }
        lastCsd = null;
        waitingKeyframe = true;
        lastKeyframeRequestAt = 0;
    }

    // ================= 自适应码率与画质（F） =================

    private void adaptLoop() {
        while (alive.get()) {
            try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            if (!alive.get()) return;
            try { adaptTick(); } catch (Throwable ignored) {}
        }
    }

    private long adaptDroppedSeen = 0;
    private long adaptNetworkDropSeen = 0;
    private long lastCleanAt = 0;
    /** F3：连续多少拍出现真实拥塞才降档（迟滞）。 */
    private int congestStreak = 0;
    /** F3：升档前的连续干净采样数。 */
    private int cleanStreak = 0;

    /**
     * 每秒一次的链路评估（F1/F2/F3 重写）。
     *
     * 判据只用真实网络信号：
     *   - 底层发送队列积压 / 传输失败（networkDropFrames）
     *   - FrameAck RTT 持续升高
     *   - 实测交付吞吐明显低于目标码率
     * 不再用「delta > 0 就降档」——JPEG 正常替换旧帧、本地过期丢帧都会让
     * droppedFrames 增长，那不代表网络有问题，按旧逻辑会一路降到底。
     *
     * 迟滞：连续 3 拍真实拥塞才降；分辨率切换有 8 秒冷却；
     * 连续 12 秒干净才升一档，且一次只升一档。
     */
    private void adaptTick() {
        VideoSender snd = sender;
        if (snd == null) return;
        // F2：measuredBytesPerSec 由 onReceiverReport 回填真实交付吞吐，
        // 这里不再用 instantBps() 冒充（那只是本地被接受的速度）。
        long networkDrops = snd.networkDropFrames();
        long deltaNetwork = networkDrops - adaptNetworkDropSeen;
        adaptNetworkDropSeen = networkDrops;
        adaptDroppedSeen = snd.droppedFrames();

        evaluatePath(alt, out);
        Signal link = active();
        if (link == null) return;          // 没连接时不做任何档位调整
        long linkQueue = link.queuedBytes();
        long rtt = Math.max(ackRttMs, link.lastRttMs());
        long delivered = snd.deliveredBytesPerSec();
        long target = snd.targetBytesPerSec();

        // 真实拥塞：只认这三条
        boolean queueBackedUp = snd.queuedBytes() > 160 * 1024
                || (linkQueue > 200 * 1024) || snd.stalled();
        boolean transportFailing = deltaNetwork > 2;      // 持续发送失败/背压丢帧
        // v10 P4-2：前面算出的 rtt（FrameAck RTT 与链路 RTT 的较大者）必须真正
        // 参与判断 —— 以前这里只看 ackRttMs，rtt 白算了；触控往返耗时高时
        // 视频也要让路（触控优先于画面）。
        boolean rttTooHigh = (rtt > 0 && rtt > 450)
                || (touchAckRttMs > 0 && touchAckRttMs > 450);
        // 实测交付明显低于目标（低于 60%）且已有足够样本
        boolean underDelivering = delivered > 0 && target > 0 && delivered < target * 6 / 10;
        // v10 P4-2：delivered 为 0 不能默认链路健康。对端曾经报过交付数据、
        // 现在超过 5 秒没新报告、而本地还在持续发帧 —— 说明交付路径断了
        // （不是老客户端：老客户端从不报，就不会触发这一条）。
        boolean noDelivery = seenReceiverReport
                && (System.currentTimeMillis() - lastReceiverReportAtMs > 5000)
                && snd.sentFrames() > 0;

        boolean congested = queueBackedUp || transportFailing || rttTooHigh
                || underDelivering || noDelivery;
        long now = System.currentTimeMillis();

        // H2/H3：音频档位（网络正常保持原音质，持续拥塞才降 A-law）
        boolean audioTierChanged = audioTier.evaluate(congested);
        if (audioTierChanged) {
            android.util.Log.i("yuanxie", "音频档位切换 → " + audioTier.formatName()
                    + "（" + audioTier.frameRate() + "Hz）");
            applyVideoBudget();
        }
        // v9 C：分片大小按实测交付速率定（目标：单片占用写线程 ≤20ms）。
        // 32KB 只有持续实测速率 ≥1.6MB/s 才标记 proven，否则上限 16KB；
        // 绝不只凭「连续 5 拍没丢帧」就放大到 32KB。
        ChunkSizePolicy cp = currentChunkPolicy();
        cp.setMeasuredBytesPerSec(delivered);
        if (delivered >= ChunkSizePolicy.RATE_FOR_32K) cp.setLargeChunkProven(true);
        if (cp.evaluate(delivered, deltaNetwork > 0)) {
            android.util.Log.i("yuanxie", "分片大小 → " + cp.chunkSize() + " 字节"
                    + "（实测交付 " + delivered / 1024 + "KB/s）");
        }
        if (congested) {
            congestStreak++;
            cleanStreak = 0;
            lastCleanAt = 0;
            if (congestStreak < 3) return;                // F3 迟滞：先观察两拍
            if (now - lastTierChangeAt < 4000) return;    // 降档冷却
            congestStreak = 0;
            if (h264Mode) degradeH264(); else degrade();
            return;
        }
        congestStreak = 0;
        if (lastCleanAt == 0) { lastCleanAt = now; return; }
        if (now - lastCleanAt < 12000) return;            // F3：连续 12 秒干净才升
        if (now - lastTierChangeAt < 8000) return;        // 升档也要冷却
        lastCleanAt = now;
        if (h264Mode) upgradeH264(); else upgrade();
    }

    /** H.264 降档：先把码率往下压（小步），压到底才降帧率/分辨率（F3）。 */
    private void degradeH264() {
        if (!h264Mode) return;
        if (h264BitrateFactor > 0.6) {
            h264BitrateFactor = Math.max(0.6, h264BitrateFactor - 0.1);   // 小步调整
            applyH264Bitrate();
            return;
        }
        if (h264Tier < H264Tiers.TIERS.length - 1) {
            h264Tier++;
            h264BitrateFactor = 1.0;
            lastTierChangeAt = System.currentTimeMillis();
            rebuildEncoderOnMain("拥塞降档");
        }
    }

    /** H.264 升档：先帧率，再码率，最后分辨率（一次一档，冷却后）。 */
    private void upgradeH264() {
        if (!h264Mode) return;
        if (h264BitrateFactor < 1.0) {
            h264BitrateFactor = Math.min(1.0, h264BitrateFactor + 0.1);
            applyH264Bitrate();
            return;
        }
        if (h264Tier > 0) {
            h264Tier--;
            lastTierChangeAt = System.currentTimeMillis();
            rebuildEncoderOnMain("链路恢复升档");
        }
    }

    private void applyH264Bitrate() {
        H264Tiers.Tier t = H264Tiers.tier(h264Tier);
        encBitrate = (int) (t.bitrateKbps * 1000 * h264BitrateFactor);
        VideoEncoder enc = encoder;
        if (enc != null) {
            // 能动态改就动态改，不改 MediaProjection、也不重建编码器
            try { enc.setBitrate(encBitrate); } catch (Throwable ignored) {}
        }
        VideoSender snd = sender;
        if (snd != null) snd.setTargetBytesPerSec(videoBudgetBytes(encBitrate / 8));
    }

    /**
     * H6：视频可用预算 = 编码目标 − 实际音频占用 − 控制/抖动余量。
     *
     * 以前音频和视频共用一个待发队列，音频 32KB/s 的原始 PCM 会直接挤占视频带宽。
     * 这里按「音频实际在发就扣掉它的名义速率」处理，并保留 12% 余量给控制消息和抖动。
     * 只有真的在采集系统声音时才扣 —— 不能因为协助方「显示声音开」就以为发送端在采音。
     */
    private int videoBudgetBytes(int encBytesPerSec) {
        long audioBytes = 0;
        AudioShare share = audio;   // 局部名不要遮蔽字段，否则 audioOn 判断会指向 long
        AudioSender as = audioSender;
        long actual = as == null ? 0 : as.actualBytesPerSec();
        if (actual > 0) {
            // H6：优先用实际发出的音频码率（含包头），而不是名义值
            audioBytes = actual + 1024;
        } else if (audioOn && share != null && share.isRunning()) {
            // 还没有样本时退回当前档位的名义码率
            audioBytes = audioTier.nominalBytesPerSec() + 2 * 1024L;
        }
        long usable = Math.max(64L * 1024L, encBytesPerSec - audioBytes);
        usable = usable * 88L / 100L;   // 控制消息与抖动余量
        return (int) Math.min(Integer.MAX_VALUE, Math.max(64L * 1024L, usable));
    }

    /** 音频档位变化后立即按新占用重算视频预算（不用等下一次重建编码器）。 */
    private void applyVideoBudget() {
        VideoSender snd = sender;
        if (snd == null) return;
        if (h264Mode) {
            snd.setTargetBytesPerSec(videoBudgetBytes(encBitrate / 8));
        } else {
            applyJpegPacing();
        }
    }

    // ================= 帧确认（G） =================

    /** 记下这一帧的发送时刻，接收端回传序号时用来算往返耗时。 */
    private void noteSeq(int seq) {
        synchronized (seqSentAt) {
            seqSentAt.put(seq, System.currentTimeMillis());
        }
    }

    /** 对方显示完一帧后回传的序号。 */
    private void onFrameAck(int seq) {
        if (seq <= 0) return;
        statAckCount++;
        statLastShownSeq = seq;
        Long sentAt;
        synchronized (seqSentAt) { sentAt = seqSentAt.get(seq); }
        if (sentAt == null) return;
        long rtt = System.currentTimeMillis() - sentAt;
        if (rtt < 0 || rtt > 30000) return;
        ackRttMs = ackRttMs < 0 ? rtt : (ackRttMs * 3 + rtt) / 4;
        VideoSender snd = sender;
        if (snd != null) snd.setFeedbackRttMs(ackRttMs);
    }

    /**
     * F2：接收端周期性回报的累计接收字节 / 显示帧数。
     * 真实交付吞吐只从这里算 —— instantBps（本地 send 被接受的速度）不算。
     */
    private void onReceiverReport(long rxBytes, long shown, long rttMs) {
        VideoSender snd = sender;
        if (snd != null) snd.onReceiverReport(rxBytes, shown, rttMs);
        seenReceiverReport = true;
        lastReceiverReportAtMs = System.currentTimeMillis();
        // v9 G：接收端实际显示 FPS 由 shown 增量算（1 秒以上窗口才可信）。
        long now = System.currentTimeMillis();
        if (displayFpsAtMs == 0) {
            displayFpsAtMs = now;
            displayFpsShown = shown;
            return;
        }
        long dt = now - displayFpsAtMs;
        if (dt >= 1000 && shown >= displayFpsShown) {
            displayFps = (int) ((shown - displayFpsShown) * 1000L / dt);
            displayFpsAtMs = now;
            displayFpsShown = shown;
        }
    }

    /** 锁屏/熄屏后保持 CPU 运行，防止 Doze 把抓帧和网络掐断。 */
    @SuppressWarnings("deprecation")
    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            if (wakeLock == null || !wakeLock.isHeld()) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "yuanxie:share");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
            // 保持屏幕不自动熄灭：Android 14 起熄屏会强制停止 MediaProjection，
            // 用户「点了分享后什么都不动」就属于屏幕超时熄屏，结果分享自己断开。
            if (screenLock == null || !screenLock.isHeld()) {
                screenLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "yuanxie:screen");
                screenLock.setReferenceCounted(false);
                screenLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}
        wakeLock = null;
        try {
            if (screenLock != null && screenLock.isHeld()) screenLock.release();
        } catch (Throwable ignored) {}
        screenLock = null;
    }

    @Override public void onDestroy() {
        alive.set(false);
        RUNNING = false;
        ControlService.setTouchAckSender(null);
        releaseWakeLock();
        teardownVideo();
        if (MainActivity.liveService == this) MainActivity.liveService = null;
        if (audio != null) { audio.stop(); audio = null; }
        AudioSender as = audioSender;
        audioSender = null;
        if (as != null) as.stop();
        // 麦克风必须停：服务退了还在录，用户不知道的时候最危险
        stopMic();
        if (voiceIn != null) { voiceIn.stop(); voiceIn = null; }
        if (reuseRaw != null && !reuseRaw.isRecycled()) reuseRaw.recycle();
        reuseRaw = null;
        reuseBos = null;
        if (worker != null) worker.shutdownNow();
        try { if (worker != null) worker.awaitTermination(300, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (InterruptedException ignored) {}
        try {
            if (displayMgr != null && displayListener != null) {
                displayMgr.unregisterDisplayListener(displayListener);
            }
        } catch (Throwable ignored) {}
        if (vd != null) vd.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        if (out != null) out.stop();
        if (alt != null) alt.stop();
        super.onDestroy();
    }

    /** 供界面查询：一共发出去了多少帧画面 */
    public long framesSent() { return framesSent; }

    /** 供界面查询：是否已经有一条通道连上了对方（中继或直连） */
    public boolean relayConnected() { return active() != null; }

    /** 供界面查询：分享是否还在跑 */
    public static volatile boolean RUNNING = false;
    /** 麦克风是否开着：静态一份，界面和服务随时都能查，不用绑服务 */
    public static volatile boolean MIC_ON = false;

    public static boolean isRunning() { return RUNNING; }

    /** 当前麦克风是否开着（静态一份，界面随时可查） */
    public static boolean isMicOn() { return MIC_ON; }

    @Override public android.os.IBinder onBind(Intent i) { return null; }
}
