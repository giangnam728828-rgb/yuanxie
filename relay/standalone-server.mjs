// 远协 · 自建中继（Node.js，协议与 Cloudflare Worker 版完全一致）
//
// 用途：不想用 Cloudflare（大陆直连 workers.dev 不稳定/延迟高）时，
//       把这台中继部署到香港/日本/新加坡或大陆可达的 VPS 上，延迟能明显下降。
//
// 运行：
//   npm i ws
//   node standalone-server.mjs
// 监听端口：环境变量 PORT，默认 8080。
// 然后在 App 里把 relay_base 改成  wss://你的域名或IP/  （注意别漏最后的斜杠）。
//
// 协议要点（和 relay/src.js 对齐）：
//   连接  wss://host/<房间号>?role=host|guest
//   文本消息 = 控制（JSON），二进制消息 = 画面/声音，原样转发给对方。

import http from "node:http";
import { WebSocketServer, WebSocket } from "ws";

const PORT = Number(process.env.PORT || 8080);

/** 房间表：room -> { host: ws|null, guest: ws|null } */
const rooms = new Map();

const other = (role) => (role === "host" ? "guest" : "host");
const send = (ws, obj) => {
  try { ws.send(JSON.stringify(obj)); } catch (e) {}
};

const server = http.createServer((req, res) => {
  const path = new URL(req.url, "http://x").pathname;
  if (path === "/" || path === "/health") {
    res.writeHead(200, { "content-type": "text/plain", "cache-control": "no-store" });
    res.end("yuanxie relay ok");
    return;
  }
  res.writeHead(404);
  res.end();
});

const wss = new WebSocketServer({ server, maxPayload: 2 * 1024 * 1024 });

wss.on("connection", (ws, req) => {
  const u = new URL(req.url, "http://x");
  const room = u.pathname.replace(/^\/+/, "").split("/")[0].toLowerCase();
  const role = u.searchParams.get("role") === "host" ? "host" : "guest";

  if (room.length < 4 || room.length > 24 || !/^[a-z0-9]+$/.test(room)) {
    ws.close(4000, "bad room");
    return;
  }

  let entry = rooms.get(room);
  if (!entry) { entry = { host: null, guest: null }; rooms.set(room, entry); }

  // 顶掉同角色的旧连接（和 Worker 版一致，码 4001 "replaced"）
  const old = entry[role];
  if (old && old !== ws && old.readyState === WebSocket.OPEN) {
    try { old.close(4001, "replaced"); } catch (e) {}
  }

  entry[role] = ws;
  ws._yxRoom = room;
  ws._yxRole = role;

  const peer = entry[other(role)];

  // 先回 ready，再通知双方 peer 上线（顺序和字段与 Worker 版一致）
  send(ws, { t: "ready", tag: "ready", who: role, peers: 1 });
  if (peer && peer.readyState === WebSocket.OPEN) {
    send(peer, { t: "peer", tag: "peer", online: true, who: role });
    send(ws, { t: "peer", tag: "peer", online: true, who: other(role) });
  }

  ws.on("message", (data, isBinary) => {
    const e = rooms.get(ws._yxRoom);
    if (!e) return;
    const p = e[other(ws._yxRole)];
    if (p && p.readyState === WebSocket.OPEN) {
      try { p.send(data, { binary: isBinary }); } catch (err) {}
    }
  });

  ws.on("close", () => {
    const e = rooms.get(ws._yxRoom);
    if (!e) return;
    if (e[ws._yxRole] === ws) {
      e[ws._yxRole] = null;
      const p = e[other(ws._yxRole)];
      if (p && p.readyState === WebSocket.OPEN) {
        send(p, { t: "peer", tag: "peer", online: false, who: ws._yxRole });
      }
      if (!e.host && !e.guest) rooms.delete(ws._yxRoom);
    }
  });

  ws.on("error", () => {});
});

server.listen(PORT, () => {
  console.log("yuanxie relay listening on :" + PORT);
});
