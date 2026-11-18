// 远协中继：一个房间两个角色，把消息原样转发给对方
//
// 重要：这里用 Cloudflare 官方的 WebSocket Hibernation API。
// 原因：Durable Object 在没事件时会被从内存清除，内存里的 Map 会整个丢失，
// 但用户的 WebSocket 仍然挂在 Cloudflare 网络上。
// 如果用普通 ws.accept() + this.peers，一旦休眠，转发就找不到对端，画面静默停止。
//
// 解决办法：
// 1. 用 ctx.acceptWebSocket(ws) 接管连接（允许休眠）
// 2. 角色信息用 serializeAttachment 存在连接自己身上，休眠后还能读回来
// 3. 用 ctx.getWebSockets() 拿回所有连接，不依赖任何内存状态

const ROOM_MIN = 4;
const ROOM_MAX = 24;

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

function roleOf(ws) {
  try {
    const meta = ws.deserializeAttachment();
    return meta && meta.role === "host" ? "host" : "guest";
  } catch (e) {
    return "guest";
  }
}

function findPeer(ctx, myRole, self) {
  const want = other(myRole);
  for (const ws of ctx.getWebSockets()) {
    if (ws === null || ws === undefined) continue;
    if (self !== undefined && ws === self) continue;   // 绝不把自己当对端
    if (roleOf(ws) === want) return ws;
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

    // 普通 HTTP 探活
    const upgrade = (req.headers.get("Upgrade") || "").trim().toLowerCase();
    if (upgrade !== "websocket") {
      return new Response(JSON.stringify({
        ok: true,
        peers: this.ctx.getWebSockets().map((ws) => roleOf(ws))
      }), { headers: { "content-type": "application/json" } });
    }

    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];

    // 顶掉同角色的旧连接
    const existing = [];
    for (const ws of this.ctx.getWebSockets()) {
      if (roleOf(ws) === role) existing.push(ws);
    }
    for (const ws of existing) {
      try { ws.close(4001, "replaced"); } catch (e) {}
    }

    // 用 acceptWebSocket 而不是 server.accept()，这样 Durable Object 可以休眠
    this.ctx.acceptWebSocket(server);
    try { server.serializeAttachment({ role: role }); } catch (e) {}

    // 关键修正：
    // 1. acceptWebSocket 之后，连接已经被接受，此时发消息会被系统排队等待握手完成。
    // 2. 不能用 waitUntil（它不一定可用，且 DO 休眠时可能丢失）。
    // 3. 发消息是临时的同步操作，但 OKHttp 在等 101 响应，所以不会丢。
    const peerBefore = findPeer(this.ctx, role, server);
    try {
      safeSend(server, { t: "ready", tag: "ready", who: role, peers: 1 });
    } catch (e) {}
    if (peerBefore) {
      safeSend(peerBefore, { t: "peer", tag: "peer", online: true, who: role });
      safeSend(server, { t: "peer", tag: "peer", online: true, who: other(role) });
    }

    return new Response(null, { status: 101, webSocket: client });
  }

  // ----- 休眠后由运行时回调这些方法 -----

  async webSocketMessage(ws, message) {
    const myRole = roleOf(ws);
    const target = findPeer(this.ctx, myRole, ws);
    if (!target) return;
    try {
      target.send(message);
    } catch (e) {
      try { target.close(1011, "send-failed"); } catch (e2) {}
    }
  }

  async webSocketClose(ws, code, reason, wasClean) {
    const myRole = roleOf(ws);
    try { ws.close(code === 1005 || code === 1006 ? 1000 : code, reason || ""); } catch (e) {}
    const p = findPeer(this.ctx, myRole, ws);
    if (p) safeSend(p, { t: "peer", tag: "peer", online: false, who: myRole });
  }

  async webSocketError(ws, error) {
    const myRole = roleOf(ws);
    try { ws.close(1011, "error"); } catch (e) {}
    const p = findPeer(this.ctx, myRole, ws);
    if (p) safeSend(p, { t: "peer", tag: "peer", online: false, who: myRole });
  }
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);

    if (url.pathname === "/" || url.pathname === "/health") {
      return new Response("yuanxie relay ok", {
        headers: { "content-type": "text/plain", "cache-control": "no-store" }
      });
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
  }
};
