// legacy 单通道冒烟测试：未携带 channel 的旧客户端仍能正常连接与转发。
class FakeWS {
  constructor() { this.sent = []; this.ls = {}; this.closed = false; this.attachment = null; }
  accept() {}
  serializeAttachment(a) { this.attachment = a; }
  deserializeAttachment() { return this.attachment; }
  send(d) {
    if (this.closed) throw new Error("closed");
    const s = typeof d === "string" ? d : JSON.stringify(d);
    this.sent.push(s);
    const p = this.peer;
    if (p && !p.closed) { p.sent.push(s); if (p.ls.message) p.ls.message({ data: s }); }
  }
  close(code, reason) { this.closed = true; if (this.ls.close) this.ls.close(); }
  addEventListener(t, f) { this.ls[t] = f; }
}
globalThis.WebSocketPair = class {
  constructor() { const a = new FakeWS(), b = new FakeWS(); a.peer = b; b.peer = a; return { 0: a, 1: b }; }
};

const { Room } = await import('./src.js');
const REAL = globalThis.Response;
globalThis.Response = class extends REAL {
  constructor(b, i) { let ws = null; if (i && i.status === 101) { ws = i.webSocket; i = { status: 200 }; } super(b, i); if (ws) this.webSocket = ws; }
};

function makeCtx() {
  const sockets = [];
  return {
    sockets,
    acceptWebSocket(ws) { sockets.push(ws); },
    getWebSockets() { return sockets.filter(w => !w.closed); },
  };
}

async function legacyConnect(ctx, role) {
  const url = new URL("https://x/abc123");
  url.searchParams.set("role", role);
  const room = new Room(ctx);
  const resp = await room.fetch(new Request(url.toString(), { headers: { Upgrade: "websocket" } }));
  return { client: resp.webSocket, server: ctx.sockets[ctx.sockets.length - 1], room };
}

let failures = 0;
function check(name, cond) {
  if (cond) console.log("PASS", name);
  else { failures++; console.log("FAIL", name); }
}

const ctx = makeCtx();
const host = await legacyConnect(ctx, "host");
const guest = await legacyConnect(ctx, "guest");
check("legacy 文本转发 host→guest", (() => {
  guest.client.sent.length = 0;
  host.room.webSocketMessage(host.server, "hello-from-host");
  return guest.client.sent.includes("hello-from-host");
})());
check("legacy 二进制转发 guest→host", (() => {
  host.client.sent.length = 0;
  guest.room.webSocketMessage(guest.server, "frame-bytes");
  return host.client.sent.includes("frame-bytes");
})());
check("legacy ready 带 who 字段", (() => {
  const ready = JSON.parse(host.server.sent.find(s => s.includes('"ready"')));
  return ready.who === "host" && ready.channel === "legacy";
})());

const bad = await (await import('./src.js')).default.fetch(new Request("https://x/a!", {}), {});
check("非法房间号返回 400", bad.status === 400);

console.log(failures === 0 ? "\nlegacy 冒烟全部通过" : `\n${failures} 项失败`);
process.exit(failures === 0 ? 0 : 1);