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
    const role = url.searchParams.get("role") === "host" ? "host" : "guest";

    // 普通 HTTP 探活
    if (req.headers.get("Upgrade") !== "websocket") {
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

    // 关键：用 acceptWebSocket 而不是 server.accept()
    this.ctx.acceptWebSocket(server);
    try { server.serializeAttachment({ role: role }); } catch (e) {}

    // 立刻回一条 ready：
    // 客户端连上后如果长时间收不到任何数据，会误判为假死而反复重连。
    // 房间只有自己一个人时也必须回，否则两边都会陷入「重连」。
    safeSend(server, { t: "ready", tag: "ready", who: role, peers: this.ctx.getWebSockets().length });

    // 双向告知在线状态
    const peer = findPeer(this.ctx, role, server);
    if (peer) {
      safeSend(peer, { t: "peer", tag: "peer", online: true, who: role });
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

    const room = url.pathname.replace(/^\/+/, "").split("/")[0].toLowerCase();
    if (room.length < ROOM_MIN || room.length > ROOM_MAX || !/^[a-z0-9]+$/.test(room)) {
      return new Response("bad room", { status: 400 });
    }

    const id = env.ROOM.idFromName(room);
    return env.ROOM.get(id).fetch(req);
  }
};
