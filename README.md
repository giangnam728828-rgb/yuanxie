# 远协

手机远程协助：让对方看到我的屏幕，并替我点。

## 架构

```
[被帮助的手机]  --WebSocket-->  [Cloudflare Worker 中继]  <--WebSocket--  [帮人的手机]
   屏幕采集 → JPEG                               转发                 显示 + 触摸回传
   无障碍注入 ←────────────────────────────────────────────────────────┘
```

中继用的是 Cloudflare Workers + Durable Object，跑在免费额度里：
每天 10 万次请求，一次协助聊一会儿完全够用。

## 部署中继（只做一次）

1. 打开 https://dash.cloudflare.com ，注册一个免费账号
2. 进入 **Workers & Pages** → **Create** → **Start with Hello World**
3. 名字填 `yuanxie-relay`，创建后用 **Edit code** 把 `relay/src.js` 的内容整个粘进去，部署
4. 记下给你的地址，形如 `yuanxie-relay.你的子域.workers.dev`
5. 把地址前面加 `wss://`，写进
   `app/src/main/res/values/strings.xml` 里的 `relay_base`

改完推送到 GitHub，Actions 会自动重新打 APK。

## 使用

- 被帮助方：`我要被帮助` → 打开无障碍（可选，但不开就只能看不能点）→ 点「分享屏幕」→ 把房间号念给对方
- 帮人的一方：`我要帮人` → 输入房间号 → 看到画面，直接点就是在对方手机上点

界面观感和色值规范见 `备忘录.md`，改 UI 只改 `Ui.java`。

## 已知限制

- 不是视频流，是一帧一帧的画面（约每秒 5–10 帧），看菜单、点按钮够用
- 画面会经过中继服务器，不要在上面输入密码
- 安卓系统的无障碍手势无法注入到部分带"安全标志"的界面（比如锁屏密码框）
