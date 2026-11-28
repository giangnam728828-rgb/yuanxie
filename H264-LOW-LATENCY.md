# H.264 极低延迟实验分支（不设默认）

对应方案 v5.0 P2。**默认视频通道仍是 JPEG**，本分支不把 H.264 设为默认、不合并回 JPEG 分支。

## 前提
P0-1 实时触控、P0-2 公开 queueSize、P0-3 直连优先、P0-4 最新帧、P1 端到端诊断均已在本轮完成并编译通过，
JPEG 版本稳定后才允许在此分支做 H.264 实验。

## 实验目标（保留当前清晰度，减少每帧完整 JPEG 传输量）
- MediaProjection → VirtualDisplay → MediaCodec Surface → H.264；硬件能力检测选编码器，
  支持时用 CBR/合适码率、禁 B 帧、低延迟配置（不假设所有设备支持），合理 GOP。
- 发送 SPS/PPS 配置；每帧含 FrameId/时间戳/关键帧标记；只允许极少量在途帧。
- 丢参考链：needKeyFrame=true → 丢弃后续非关键 P 帧 → 请求 IDR → 重发 SPS/PPS → 从关键帧恢复。
- 解码到 Surface，Surface 不决定全屏容器尺寸，FIT 等比 + 触控坐标对齐；旋转/重建正确恢复。
- 继续使用现有 Cloudflare Worker / Durable Object，只扩展客户端视频数据类型，不换服务器。

## 准入条件（全部满足才允许合并为默认）
1. 相同清晰度下带宽更低；2. 显示确认 RTT 不高于 JPEG；3. 队列不持续增长；
4. 快速滑动无长时间旧画面；5. 断线重连自动恢复关键帧；6. 横竖屏不缩小；7. 音频/触控/直连/中继正常。
若当前网络下 H.264 仍产生严重排队，不设为默认。

## 历史代码
早期 H.264 实现（VideoEncoder/VideoDecoder/VideoSender、K=4）在 `video-merge` 与 `experiment/h264-stream` 分支，
可作实验起点，但**未经上述量化验证不得合并**。
