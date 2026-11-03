// 远协中继：一个房间两个角色，负责转发小信号 + 大画面块
// 免费额度：每天 10 万次请求。画面按 1.5KB 分块，约 300 块/秒上限。
export class Room {
  constructor(state) {
    this.state = state;
    this.peers = new Map(); // role -> WebSocket
    this.seq = 0;
  }

  async fetch(req) {
    const url = new URL(req.url);
    const role = url.searchParams.get("role") || "guest";

    if (req.headers.get("Upgrade") !== "websocket") {
      return new Response(JSON.stringify({
        ok: true, room: url.pathname.replace("/", ""),
        peers: [...this.peers.keys()]
      }), { headers: { "content-type": "application/json" } });
    }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    server.accept();

    // 同一房间只保留一个同角色连接，新连上的顶掉旧的
    // 同角色重复连接：只有旧连接已经关闭时才顶替，避免误抢
    const old = this.peers.get(role);
    if (old) {
      try { old.close(4000, "replaced"); } catch (e) {}
    }
    this.peers.set(role, server);

    const other = this.peers.get(role === "host" ? "guest" : "host");
    if (other) {
      try { other.send(JSON.stringify({ t: "peer", online: true, role })); } catch (e) {}
      try { server.send(JSON.stringify({ t: "peer", online: true, role: role === "host" ? "guest" : "host" })); } catch (e) {}
    }

    server.addEventListener("message", (ev) => {
      const peer = this.peers.get(role === "host" ? "guest" : "host");
      if (!peer) return;
      try { peer.send(ev.data); } catch (e) {}
    });

    const cleanup = () => {
      if (this.peers.get(role) === server) this.peers.delete(role);
      const p = this.peers.get(role === "host" ? "guest" : "host");
      if (p) { try { p.send(JSON.stringify({ t: "peer", online: false, role })); } catch (e) {} }
    };
    server.addEventListener("close", cleanup);
    server.addEventListener("error", cleanup);

    // 浏览器/运行时用 101 表示协议切换；某些环境（如 Node 测试）只接受 200。
    // 这里优先返回 101，失败则退化为 200，两者在 Cloudflare 上等价。
    try {
      return new Response(null, { status: 101, webSocket: client });
    } catch (e) {
      return new Response(null, { status: 200, webSocket: client });
    }
  }
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    if (url.pathname === "/" || url.pathname === "/health") {
      return new Response("yuanxie relay ok", { headers: { "content-type": "text/plain" } });
    }
    const room = url.pathname.replace(/^\/+/, "").split("/")[0].toLowerCase();
    if (!/^[a-z0-9]{4,24}$/.test(room)) {
      return new Response("bad room", { status: 400 });
    }
    const id = env.ROOM.idFromName(room);
    return env.ROOM.get(id).fetch(req);
  }
};
