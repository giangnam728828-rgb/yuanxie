// 远协中继（v11 双通道）：一个房间两个角色 × 两个通道，把消息按
// 「对面角色 + 同通道」精确转发给对方。
//
// 重要：这里用 Cloudflare 官方的 WebSocket Hibernation API。
// 原因：Durable Object 在没事件时会被从内存清除，内存里的 Map 会整个丢失，
// 但用户的 WebSocket 仍然挂在 Cloudflare 网络上。
// 如果用普通 ws.accept() + this.peers，一旦休眠，转发就找不到对端，画面静默停止。
//
// 解决办法：
// 1. 用 ctx.acceptWebSocket(ws) 接管连接（允许休眠）
// 2. 连接身份用 serializeAttachment 存在连接自己身上，休眠后还能读回来
// 3. 用 ctx.getWebSockets() 拿回所有连接，不依赖任何内存状态
//
// v11 双通道（阶段 C）：
// - 连接身份 = role + channel（control / media / legacy）
// - 同角色新连接只替换「同角色同通道」的旧连接，绝不关闭另一条通道
// - findPeer 同时匹配 oppositeRole + sameChannel，控制与媒体绝不串流
// - 在线状态按角色当前有效通道数计算：只有一条通道断掉不报 offline，
//   对方所有通道断光才通知 offline；仅第一条通道连入才报 online

const ROOM_MIN = 4;
const ROOM_MAX = 24;

/** 本 Worker 支持的协议版本。 */
const PROTOCOL_VERSION = 1;
/**
 * 实际部署提交。优先取部署时注入的 env.WORKER_COMMIT（deploy-relay.yml
 * 写入），未注入时报告 unknown —— 绝不写死一个未经核实的提交。
 */
const moduleState = { workerCommit: "unknown" };

function workerCommitOf(env) {
  try {
    const v = env && env.WORKER_COMMIT;
    if (typeof v === "string" && v.length > 0) return v;
  } catch (e) {}
  return "unknown";
}
/** 双通道支持的通道名。 */
const CHANNEL_CONTROL = "control";
const CHANNEL_MEDIA = "media";
const CHANNEL_LEGACY = "legacy";

function other(role) {
  return role === "host" ? "guest" : "host";
}

function safeSend(ws, payload) {
  try {
    ws.send(typeof payload === "string" ? payload : JSON.stringify(payload));
    return true;
  } catch (e) {
    return false;
  }
}

/**
 * 连接身份：{role, channel, protocolVersion}。
 * channel 缺省 = "legacy"（旧客户端单 WebSocket 兼容）。
 */
function metaOf(ws) {
  try {
    const meta = ws.deserializeAttachment();
    if (!meta || typeof meta !== "object") return null;
    return meta;
  } catch (e) {
    return null;
  }
}

function roleOf(ws) {
  const meta = metaOf(ws);
  return meta && meta.role === "host" ? "host" : "guest";
}

function channelOf(ws) {
  const meta = metaOf(ws);
  if (!meta) return CHANNEL_LEGACY;
  const c = meta.channel;
  if (c === CHANNEL_CONTROL || c === CHANNEL_MEDIA) return c;
  return CHANNEL_LEGACY;
}

/** 该角色的全部有效连接（按通道分类）。 */
function socketsOf(ctx, role) {
  const out = [];
  for (const ws of ctx.getWebSockets()) {
    if (ws === null || ws === undefined) continue;
    if (roleOf(ws) === role) out.push(ws);
  }
  return out;
}

/**
 * C3：只找「对面角色 + 同通道」的连接。
 * host/control 的消息只能发送给 guest/control；host/media 只能发给 guest/media；
 * legacy 只发给 legacy。禁止控制消息和媒体消息互相串流。
 */
function findPeer(ctx, myRole, self, myChannel) {
  const want = other(myRole);
  for (const ws of ctx.getWebSockets()) {
    if (ws === null || ws === undefined) continue;
    if (self !== undefined && ws === self) continue;   // 绝不把自己当对端
    if (roleOf(ws) !== want) continue;
    if (channelOf(ws) !== (myChannel || CHANNEL_LEGACY)) continue;
    return ws;
  }
  return null;
}

export class Room {
  constructor(ctx) {
    this.ctx = ctx;
  }

  async fetch(req) {
    const url = new URL(req.url);

    // 诊断端点：返回本房间节点实际所在的数据中心（看 cf-ray 结尾，如 ...-HKG）
    if (url.pathname === "/diag") {
      const ray = req.headers.get("cf-ray") || "";
      const colo = (req.cf && req.cf.colo) || ray.split("-").pop() || "?";
      return new Response(JSON.stringify({
        colo: colo,
        country: (req.cf && req.cf.country) || "?",
        city: (req.cf && req.cf.city) || "?",
        ray: ray
      }), { headers: { "content-type": "application/json", "cache-control": "no-store" } });
    }

    const role = url.searchParams.get("role") === "host" ? "host" : "guest";
    // D1：未携带 channel 的客户端默认 legacy。
    const channelParam = url.searchParams.get("channel");
    const channel = channelParam === CHANNEL_CONTROL || channelParam === CHANNEL_MEDIA
      ? channelParam
      : CHANNEL_LEGACY;

    // 普通 HTTP 探活：列出当前在线的 角色/通道。
    const upgrade = (req.headers.get("Upgrade") || "").trim().toLowerCase();
    if (upgrade !== "websocket") {
      const online = [];
      for (const ws of this.ctx.getWebSockets()) {
        if (ws === null || ws === undefined) continue;
        const meta = metaOf(ws);
        online.push({
          role: roleOf(ws),
          channel: channelOf(ws),
          protocolVersion: meta && meta.protocolVersion
        });
      }
      return new Response(JSON.stringify({ ok: true, peers: online }),
        { headers: { "content-type": "application/json" } });
    }

    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];

    // C4 前置：必须在 acceptWebSocket 之前统计本角色已有通道数，
    // 否则刚接受的新连接会被算进「已有通道」，永远不触发 online 通知。
    const mineBefore = socketsOf(this.ctx, role);

    // C2：同角色的新连接只替换「同角色同通道」的旧连接。
    // 建立媒体连接绝不能关闭同一角色的控制连接。
    for (const ws of this.ctx.getWebSockets()) {
      if (ws === null || ws === undefined) continue;
      if (roleOf(ws) === role && channelOf(ws) === channel) {
        try { ws.close(4001, "replaced"); } catch (e) {}
      }
    }

    // 用 acceptWebSocket 而不是 server.accept()，这样 Durable Object 可以休眠
    this.ctx.acceptWebSocket(server);
    // C1：连接身份 = role + channel + protocolVersion
    try {
      server.serializeAttachment({ role: role, channel: channel, protocolVersion: PROTOCOL_VERSION });
    } catch (e) {}

    // 关键修正：
    // 1. acceptWebSocket 之后，连接已经被接受，此时发消息会被系统排队等待握手完成。
    // 2. 不能用 waitUntil（它不一定可用，且 DO 休眠时可能丢失）。
    // 3. 发消息是临时的同步操作，但 OKHttp 在等 101 响应，所以不会丢。
    const peerBefore = findPeer(this.ctx, role, server, channel);
    // D2：ready 带明确协议能力字段，旧 Worker 没有该字段时新客户端保持 legacy。
    try {
      safeSend(server, {
        t: "ready", tag: "ready", who: role, channel: channel,
        protocolVersion: PROTOCOL_VERSION, dualChannel: true,
        workerCommit: moduleState.workerCommit
      });
    } catch (e) {}

    // C4：在线状态按「角色当前有效通道数」判断。
    // 该角色第一次连入（之前没有任何通道）→ 通知对面的全部通道 online；
    // 已经在对方的视角里上线过（已有别的通道）→ 不重复产生 online。
    if (mineBefore.length === 0) {
      // 本角色第一条有效通道连入：通知对面所有通道「我上线了」。
      for (const ws of socketsOf(this.ctx, other(role))) {
        safeSend(ws, { t: "peer", tag: "peer", online: true, who: role, channel: channel });
      }
      // 同时让新连接知道对面已在（对面至少有一条通道才会走到这里之外的情况）。
      if (socketsOf(this.ctx, other(role)).length > 0) {
        safeSend(server, { t: "peer", tag: "peer", online: true, who: other(role), channel: channel });
      }
    }

    return new Response(null, { status: 101, webSocket: client });
  }

  // ----- 休眠后由运行时回调这些方法 -----

  async webSocketMessage(ws, message) {
    const myRole = roleOf(ws);
    const myChannel = channelOf(ws);
    const target = findPeer(this.ctx, myRole, ws, myChannel);
    if (!target) return;
    try {
      target.send(message);
    } catch (e) {
      try { target.close(1011, "send-failed"); } catch (e2) {}
    }
  }

  async webSocketClose(ws, code, reason, wasClean) {
    const myRole = roleOf(ws);
    const myChannel = channelOf(ws);
    try { ws.close(code === 1005 || code === 1006 ? 1000 : code, reason || ""); } catch (e) {}
    // C4：一条通道断开 ≠ 对方下线 —— 只有当该角色「所有有效通道」都断掉，
    // 才通知整体 offline；通知发给对面仍然在线的通道。
    const mineLeft = socketsOf(this.ctx, myRole);
    if (mineLeft.length === 0) {
      // 本角色所有通道已断：对面（若还连着）收到整体 offline。
      for (const w of socketsOf(this.ctx, other(myRole))) {
        safeSend(w, { t: "peer", tag: "peer", online: false, who: other(myRole) });
      }
    } else {
      // 还有别的通道活着：不产生整体 offline，但把断掉的通道信息告诉
      // 对面仍然在线的通道（它们可能关心对端某条通道的状态）。
      for (const w of socketsOf(this.ctx, other(myRole))) {
        if (w === ws) continue;
        safeSend(w, { t: "peer", tag: "peer", online: true, who: other(myRole),
          channelDown: myChannel });
      }
    }
  }

  async webSocketError(ws, error) {
    const myRole = roleOf(ws);
    const myChannel = channelOf(ws);
    try { ws.close(1011, "error"); } catch (e) {}
    // 与 webSocketClose 相同的通道计数语义。
    const mineLeft = socketsOf(this.ctx, myRole);
    if (mineLeft.length === 0) {
      for (const w of socketsOf(this.ctx, other(myRole))) {
        safeSend(w, { t: "peer", tag: "peer", online: false, who: other(myRole) });
      }
    } else {
      for (const w of socketsOf(this.ctx, other(myRole))) {
        safeSend(w, { t: "peer", tag: "peer", online: true, who: other(myRole),
          channelDown: myChannel });
      }
    }
  }
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    // 部署版本注入：env.WORKER_COMMIT → 模块状态，ready 消息与 /capabilities
    // 都如实报告实际部署提交。
    moduleState.workerCommit = workerCommitOf(env);

    if (url.pathname === "/" || url.pathname === "/health") {
      return new Response("yuanxie relay ok", {
        headers: { "content-type": "text/plain", "cache-control": "no-store" }
      });
    }

    // v12 C：公开能力端点 —— 客户端据此确认 Worker 真实协议版本，
    // 只有明确声明 dualChannel=true 才允许建立第二条连接。
    if (url.pathname === "/capabilities") {
      return new Response(JSON.stringify({
        service: "yuanxie-relay",
        protocolVersion: PROTOCOL_VERSION,
        dualChannel: true,
        workerCommit: workerCommitOf(env)
      }), { headers: { "content-type": "application/json", "cache-control": "no-store" } });
    }

    // 诊断：探测房间节点落在哪个数据中心
    if (url.pathname === "/diag") {
      const did = env.ROOM.idFromName("v2:diag");
      return env.ROOM.get(did, { locationHint: "apac" }).fetch(req);
    }

    const room = url.pathname.replace(/^\/+/, "").split("/")[0].toLowerCase();
    if (room.length < ROOM_MIN || room.length > ROOM_MAX || !/^[a-z0-9]+$/.test(room)) {
      return new Response("bad room", { status: 400 });
    }

    // 关键：locationHint 只在房间节点「首次创建」时生效，已存在的老节点不会迁移。
    // 所以房间名统一加 "v2:" 前缀，强制所有房间在亚太区重新创建一次。
    // 这一步让「大陆 → 海外节点 → 大陆」的往返，变成「大陆 → 亚太节点 → 大陆」。
    const id = env.ROOM.idFromName("v2:" + room);
    return env.ROOM.get(id, { locationHint: "apac" }).fetch(req);
  },

  // 供单元测试使用
  Room: Room
};