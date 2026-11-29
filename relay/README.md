# 远协中继（Cloudflare Worker）

`src.js` 是部署到 Cloudflare 的 Worker 入口，`protocol.js` 存放协议常量与连接身份解析。

## 协议版本

- `protocolVersion = 2`：支持 `role + channel` 双通道身份与 `/capabilities` 能力声明。
- 连接 URL：`wss://<worker>/<房间号>?role=host|guest[&channel=control]`
  - 不带 `channel` 参数 = `legacy`（视频、音频、原有控制协议），旧客户端行为完全不变。
  - `channel=control` = 独立触控通道，只转发触控与触控确认。
- 同角色的 `control` 连接只顶掉同角色的旧 `control`，绝不关闭 `legacy`；
  两个通道的消息也绝不互相转发。

## 能力声明

```bash
curl https://<worker>/capabilities
```

返回示例：

```json
{
  "ok": true,
  "service": "yuanxie-relay",
  "protocolVersion": 2,
  "dualChannel": true,
  "channels": ["legacy", "control"],
  "workerCommit": "<部署时的提交 SHA>",
  "serverTime": 1700000000000
}
```

客户端只有在 `dualChannel=true`、`protocolVersion>=2` 且 `workerCommit` 可读时，
才会建立独立控制连接；否则保持纯 Legacy 模式（旧 Worker 完全兼容）。

`workerCommit` 来自 Worker 环境变量 `WORKER_COMMIT`：
`wrangler.toml` 里默认是 `dev`，部署工作流会用本次实际部署的提交 SHA 覆盖。

## 测试

```bash
node relay/test.mjs
node relay/test-dual-channel.mjs
```

## 部署

由 `.github/workflows/deploy-relay.yml` 负责，需要仓库配置：

- Secrets：`CLOUDFLARE_API_TOKEN`、`CLOUDFLARE_ACCOUNT_ID`
- Variables：`RELAY_WORKER_URL`（例如 `https://yuanxie-relay.example.workers.dev`，不带末尾斜杠）

部署流程会先跑两个测试文件，部署后访问 `/capabilities` 校验
`workerCommit == 本次部署 SHA` 且 `dualChannel=true`；任何一步失败都不会继续。
