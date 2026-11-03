// 远协中继：一个房间放两个角色，负责把消息原样转发给对方
//
// 设计要点：
// 1. 每个角色只保留一条连接，新连接顶掉旧连接
// 2. 任何一端断开，立刻从房间移除并通知另一端，不留下"幽灵连接"
// 3. 转发出错（对端已断）时顺手清理，避免死连接堵住
// 4. 转发的二进制帧原样透传，客户端自己解析头部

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

export class Room {
  constructor(state) {
    this.state = state;
    this.peers = new Map(); // role -> WebSocket
  }

  async fetch(req) {
    const url = new URL(req.url);
    const role = url.searchParams.get("role") === "host" ? "host" : "guest";

    // 普通 HTTP 探活
    if (req.headers.get("Upgrade") !== "websocket") {
      return new Response(JSON.stringify({
        ok: true,
        peers: [...this.peers.keys()]
      }), { headers: { "content-type": "application/json" } });
    }

    const pair = new WebSocketPair();
    const server = pair[1];
    server.accept();

    // 顶掉同角色的旧连接
    const old = this.peers.get(role);
    if (old && old !== server) {
      try { old.close(4001, "replaced"); } catch (e) {}
      this.peers.delete(role);
    }

    this.peers.set(role, server);

    // 双向告知在线状态
    const peer = this.peers.get(other(role));
    if (peer) {
      safeSend(peer, { t: "peer", online: true, who: role });
      safeSend(server, { t: "peer", online: true, who: other(role) });
    }

    server.addEventListener("message", (ev) => {
      const target = this.peers.get(other(role));
      if (!target) return;
      if (!safeSend(target, ev.data)) {
        // 对方已经发不出去了，清掉，避免继续往死连接里塞
        this.peers.delete(other(role));
      }
    });

    // 关键：断开时必须清理，否则房间里会留下永远"在线"的幽灵连接
    const cleanup = (reason) => {
      if (this.peers.get(role) !== server) return; // 已被新连接替换，别误删
      this.peers.delete(role);
      const p = this.peers.get(other(role));
      if (p) safeSend(p, { t: "peer", online: false, who: role, reason: reason });
    };

    server.addEventListener("close", () => cleanup("close"));
    server.addEventListener("error", () => cleanup("error"));

    return new Response(null, { status: 101, webSocket: pair[0] });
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
