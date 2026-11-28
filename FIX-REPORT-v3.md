# 远协 v3.0 修复记录（全屏恢复 + 低延迟）

## 分支与回退点
- **修复分支**：`fix/fullscreen-lowlatency`
- **基准**：`64769dc`（用户手机上正常显示的新 UI 2.6.4，versionCode 52，无 H.264）
- **回退内容**：仅回退上次 H.264 全链路（VideoEncoder/VideoDecoder/VideoSender/K=4/TextureView），
  未使用 reset --hard、未强推、未删除任何已有功能。
- 保留：房间号、Cloudflare 中继、直连配对码、远程触控、系统声音、麦克风、WakeLock/熄屏修复、新 UI。

## 改了什么
- **A 全屏**：RemoteSession 保持 FrameLayout + ImageView(MATCH_PARENT, FIT_CENTER)，
  按钮为独立浮层；新增显示几何诊断（根/ImageView/图片/元数据/ScaleType/显示矩形/偏移）。
- **B 采集**：onStartCommand 与 rebuildDisplay 统一尺寸算法（宽 16 对齐、高偶数、realW/H 保留真实值）；
  行填充时用可复用的裁剪 Bitmap + 像素数组，不再每帧 createBitmap；
  DisplayListener 只置重建标志，采集资源创建/更新/释放全部在采集线程串行。
- **C 发送**：删除伪预算(bytesPerSecond 等)与「sendBytes 成功就提速」；
  改为队列字节 + 估算排队时间双控(>250ms 停发旧帧)，队列未知按保守策略；
  起始 540p/约9FPS，恢复有迟滞；DirectLink 队列字节 CAS 原子预留，
  视频最新帧优先、控制/音频走优先队列。
- **D 接收**：最新帧缓存 + 单解码任务循环，主线程单一待显示 Bitmap 防积压；
  保留 FIT_CENTER 与触控坐标映射。
- **E 诊断**：采集/编码耗时/JPEG 大小/队列/等待时间/发送接受数/接收/解码/显示/丢弃/路径，
  每 2 秒 logcat，测不到标 `?`。
- 版本号基准抬到 56（>52、>55）， applicationId / 签名 / Worker 地址 / 中继协议均未改。

## 验证
- 本地 javac 全量编译通过。
- GitHub Actions assembleDebug：见本次构建结果。
- 真机验证（待用户执行）：同 Wi-Fi / 中继 / 直连、静止 / 快滑、横竖屏、声音开关、触控坐标。
