# H.264 硬件编码实验分支（不设默认）

本分支对应方案 v4.0 阶段 F，是**独立实验**，不影响默认 JPEG 通道。

## 状态
- **默认视频通道仍是 JPEG**（与 fix/video-quality-latency-v4 完全相同）。
- 本分支不把 H.264 接入默认运行，不修改 ShareService 的 h264Mode 默认值。
- 历史 H.264 实验代码（VideoEncoder/VideoDecoder/VideoSender、K=4 协议）保留在 `video-merge` 分支，可作为实验起点，但**未验证前不得合并回默认分支**。

## 实验前提（方案 F4，全部满足才允许合并为默认）
在相同设备、相同网络、相近清晰度、相同显示区域下对比 JPEG 与 H.264：
1. 相同或更低带宽下文字清晰度明显提升；
2. 端到「显示确认」延迟不高于 JPEG；
3. 不出现持续增长的队列；
4. 快速滑动无长时间旧画面；
5. 断线重连可自动恢复关键帧；
6. 横竖屏切换画面不缩小；
7. 音频、触控、直连、中继均正常。

任何一项不达标 → 保持 JPEG 默认，不合并。

## 编码/解码要点（来自方案 F1-F3）
- MediaProjection → VirtualDisplay → MediaCodec(COLOR_FormatSurface) → H.264，按能力选硬件编码器，禁用 B 帧，低延迟配置，GOP≈1s。
- K=0 JPEG 保留；新增 K=4 配置帧/视频帧，元数据含序号/宽高/PTS/关键帧标记；音频 K=1/2/3 语义不变。
- 丢参考帧：needKeyFrame=true → 丢弃后续非关键 P 帧 → 等 IDR → 重发 SPS/PPS → 从关键帧恢复。
- 解码输出到 Surface，父容器始终 MATCH_PARENT，Surface 不决定全屏尺寸，触控按远端真实宽高映射到显示矩形。
