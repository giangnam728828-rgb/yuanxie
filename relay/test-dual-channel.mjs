// v11 阶段 C：双通道中继协议测试。
// 用假的 WebSocketPair / DurableObject ctx 模拟 Cloudflare 运行时，
// 验证：通道隔离、同通道替换、禁止跨通道关闭、在线状态按通道计数。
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
    if (p && !p.closed) {
      // 真实投递：对方连接的收队列里也放一份，有监听器就触发
      p.sent.push(s);
      if (p.ls.message) p.ls.message({ data: s });
    }
  }
  close(code, reason) { this.closed = true; if (this.ls.close) this.ls.close(); }
  addEventListener(t, f) { this.ls[t] = f; }
  // 假运行时：模拟服务端连接断开
  fireClose(code = 1000, reason = "") {
    this.closed = true;
    if (this.ls.close) this.ls.close();
    return { code, reason };
  }
}

globalThis.WebSocketPair = class {
  constructor() {
    const a = new FakeWS(), b = new FakeWS();
    a.peer = b; b.peer = a;
    return { 0: a, 1: b };
  }
};

const { Room } = await import('./src.js');

const REAL = globalThis.Response;
globalThis.Response = class extends REAL {
  constructor(b, i) {
    let ws = null;
    if (i && i.status === 101) { ws = i.webSocket; i = { status: 200 }; }
    super(b, i);
    if (ws) this.webSocket = ws;
  }
};

/** 一个假 DurableObject ctx：管理被接受的连接。 */
function makeCtx() {
  const sockets = [];
  return {
    sockets,
    acceptWebSocket(ws) { sockets.push(ws); },
    getWebSockets() { return sockets.filter(w => !w.closed); },
  };
}

/** 建立一条连接，返回 {client, server}；server 已注册进 ctx。 */
async function connect(ctx, role, channel = "legacy") {
  const url = new URL(`https://x/abc123`);
  url.searchParams.set("role", role);
  if (channel !== "legacy") url.searchParams.set("channel", channel);
  const room = new Room(ctx);
  const resp = await room.fetch(new Request(url.toString(), { headers: { Upgrade: "websocket" } }));
  const client = resp.webSocket;
  const server = ctx.sockets[ctx.sockets.length - 1];
  return { client, server, room };
}

function peerEvents(ws) {
  return ws.sent.filter(s => {
    try { const o = JSON.parse(s); return o.t === "peer"; } catch (e) { return false; }
  });
}
function lastJson(ws) {
  const s = ws.sent[ws.sent.length - 1];
  return s ? JSON.parse(s) : null;
}
/** 在已发送的消息里找 ready。 */
function findReady(ws) {
  for (const s of ws.sent) {
    try { const o = JSON.parse(s); if (o.t === "ready") return o; } catch (e) {}
  }
  return null;
}

let failures = 0;
function check(name, cond, detail) {
  if (cond) { console.log("PASS", name); }
  else { failures++; console.log("FAIL", name, detail !== undefined ? JSON.stringify(detail) : ""); }
}

// ---------- C1/C3：双通道建立与隔离 ----------
{
  const ctx = makeCtx();
  const hc = await connect(ctx, "host", "control");
  const gc = await connect(ctx, "guest", "control");
  const hm = await connect(ctx, "host", "media");
  const gm = await connect(ctx, "guest", "media");
  check("host control ↔ guest control 转发", (() => {
    gc.client.sent.length = 0;
    hc.room.webSocketMessage(hc.server, "ctrl-msg");
    return gc.client.sent.includes("ctrl-msg");
  })());
  check("host media ↔ guest media 转发", (() => {
    gm.client.sent.length = 0;
    hm.room.webSocketMessage(hm.server, "media-msg");
    return gm.client.sent.includes("media-msg");
  })());
  check("控制消息绝不串进 media 通道", (() => {
    gm.client.sent.length = 0;
    hc.room.webSocketMessage(hc.server, "ctrl-msg");
    return !gm.client.sent.includes("ctrl-msg");
  })());
  check("媒体消息绝不串进 control 通道", (() => {
    gc.client.sent.length = 0;
    hm.room.webSocketMessage(hm.server, "media-msg");
    return !gc.client.sent.includes("media-msg");
  })());
  check("ready 带 dualChannel 能力字段", findReady(hc.server).dualChannel === true);
  check("ready 带 protocolVersion", findReady(hc.server).protocolVersion === 1);
  check("host control 未被建立 media 连接顶掉", !hc.server.closed);
  check("guest control 未被建立 media 连接顶掉", !gc.server.closed);

  // ---------- C2：同通道替换 ----------
  const hc2 = await connect(ctx, "host", "control");
  check("同角色新建 control 顶掉旧 host/control", hc.server.closed);
  check("media 连接不被 control 重连顶掉", !hm.server.closed);
  const ctrlDelivered = gc.client.sent.filter(s => s === "ctrl-msg-after-replace").length;
  hc2.room.webSocketMessage(hc2.server, "ctrl-msg-after-replace");
  check("替换后的 control 消息仍能到达 guest/control",
    gc.client.sent.includes("ctrl-msg-after-replace"));
}

// ---------- C4：在线状态按通道计数 ----------
{
  const ctx = makeCtx();
  const hc = await connect(ctx, "host", "control");
  const peerCount0 = peerEvents(hc.client).length;
  const gc = await connect(ctx, "guest", "control");
  check("对方第一条通道连入 → online", peerEvents(hc.client).length === peerCount0 + 1
    && lastJson(hc.client).online === true);
  const onlineCount1 = peerEvents(hc.client).length;
  const gm = await connect(ctx, "guest", "media");
  check("第二条通道连入不重复 online", peerEvents(hc.client).length === onlineCount1);

  // guest/control 断开：guest/media 还活着 → 不能整体 offline
  gc.room.webSocketClose(gc.server, 1000, "", true);
  await Promise.resolve();
  let offline = peerEvents(hc.client).some(e => e.online === false);
  check("一条通道断开、另一条仍在线 → 不整体 offline", !offline);
  check("仍在线的通道收到 channelDown 事件", (() => {
    const evs = peerEvents(hc.client).map(e => JSON.parse(e));
    return evs.length > 0 && evs[evs.length - 1].channelDown === "control";
  })());

  // guest/media 也断开 → 全部离线
  gm.room.webSocketClose(gm.server, 1000, "", true);
  offline = peerEvents(hc.client).some(e => { try { return JSON.parse(e).online === false; } catch (x) { return false; } });
  check("对方所有通道断开后 → offline", offline);
}

// ---------- D1：旧客户端默认 legacy，通道隔离 ----------
{
  const ctx = makeCtx();
  const hc = await connect(ctx, "host", "control");
  const gl = await connect(ctx, "guest"); // 旧客户端：无 channel 参数
  gl.client.sent.length = 0;
  hc.room.webSocketMessage(hc.server, "ctrl-msg");
  check("host/control 的消息不会发给 guest/legacy", !gl.client.sent.includes("ctrl-msg"));
  check("legacy 连接身份是 legacy", (() => {
    const meta = gl.server.deserializeAttachment();
    return meta.channel === "legacy";
  })());
  const gl2 = await connect(ctx, "guest", "legacy");
  {
    const hl = await connect(ctx, "host", "legacy");
    hl.room.webSocketMessage(hl.server, "legacy-msg");
    check("guest/legacy 收到 host/legacy 消息", gl2.client.sent.includes("legacy-msg"));
  }
}

// ---------- C：/capabilities 能力端点（v12） ----------
{
  const mod = await import('./src.js');
  const resp = await mod.default.fetch(new Request("https://x/capabilities"), {});
  const body = await resp.json();
  check("/capabilities 返回 service", body.service === "yuanxie-relay");
  check("/capabilities 协议版本", body.protocolVersion === 1);
  check("/capabilities 声明 dualChannel", body.dualChannel === true);
  check("/capabilities workerCommit 字段存在", typeof body.workerCommit === "string");
  // legacy ready 也必须带相同能力信息。
  const ctx = makeCtx();
  const hc = await connect(ctx, "host", "legacy");
  const ready = JSON.parse(hc.server.sent.find(s => s.includes('"ready"')));
  check("legacy ready 带 protocolVersion", ready.protocolVersion === 1);
  check("legacy ready 带 dualChannel", ready.dualChannel === true);
  check("legacy ready 带 workerCommit", typeof ready.workerCommit === "string");
}

console.log(failures === 0 ? "\n全部通过" : `\n${failures} 项失败`);
process.exit(failures === 0 ? 0 : 1);