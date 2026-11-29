// Worker 测试用的最小运行时：模拟 Cloudflare 的 WebSocketPair / Hibernation API / Response。
//
// 只实现被 src.js 用到的那几个方法：
//   ctx.acceptWebSocket(ws) / ctx.getWebSockets()
//   ws.send / ws.close / ws.serializeAttachment / ws.deserializeAttachment
// Response 的 status=101 在 Node 里不合法，这里换成 200 并把 webSocket 存下来，
// 测试通过这个字段拿到「交给客户端的那一端」。

import assert from "node:assert/strict";

export class FakeSocket {
  constructor(tag) {
    this.tag = tag;
    this.sent = [];
    this.attachment = null;
    this.closed = false;
    this.closeCode = 0;
    this.closeReason = "";
  }

  send(data) {
    if (this.closed) throw new Error("socket closed");
    this.sent.push(data);
  }

  close(code, reason) {
    this.closed = true;
    this.closeCode = code || 0;
    this.closeReason = reason || "";
  }

  serializeAttachment(obj) {
    this.attachment = obj;
  }

  deserializeAttachment() {
    return this.attachment;
  }

  /** 测试辅助：取出并解析收到的 JSON 文本。 */
  texts() {
    return this.sent
      .filter((d) => typeof d === "string")
      .map((d) => JSON.parse(d));
  }

  /** 测试辅助：清空收件箱。 */
  clear() {
    this.sent.length = 0;
    return this;
  }

  /** 测试辅助：最近一条 JSON 消息。 */
  last() {
    const all = this.texts();
    return all.length ? all[all.length - 1] : null;
  }
}

/** 安装全局 WebSocketPair / Response 替身。必须在 import('./src.js') 之前调用。 */
export function installRuntime() {
  globalThis.WebSocketPair = class {
    constructor() {
      const a = new FakeSocket("client");
      const b = new FakeSocket("server");
      a.peer = b;
      b.peer = a;
      this[0] = a;
      this[1] = b;
    }
  };

  const RealResponse = globalThis.Response;
  globalThis.Response = class extends RealResponse {
    constructor(body, init) {
      if (init && init.status === 101) {
        super(body, { status: 200 });
        this._ws = init.webSocket;
      } else {
        super(body, init);
      }
    }
  };
}

class FakeCtx {
  constructor() {
    this.sockets = [];
  }

  acceptWebSocket(ws) {
    this.sockets.push(ws);
  }

  getWebSockets() {
    // 真实实现会过滤掉已关闭的连接
    return this.sockets.filter((w) => !w.closed);
  }
}

/**
 * 建一个测试世界：worker 入口 + Durable Object 房间表。
 * @param {object} mod  import('./src.js') 的结果
 * @param {object} opts { commit, env } —— env 会合并进 Worker 环境变量
 */
export function makeWorld(mod, opts = {}) {
  const rooms = new Map();

  const env = Object.assign({
    WORKER_COMMIT: opts.commit === undefined ? "test-commit" : opts.commit
  }, opts.env || {});

  env.ROOM = {
    idFromName: (name) => name,
    get: (id) => ({
      fetch: (req) => {
        if (!rooms.has(id)) rooms.set(id, new mod.Room(new FakeCtx()));
        return rooms.get(id).fetch(req);
      }
    })
  };

  async function workerRequest(path) {
    return mod.default.fetch(new Request("https://relay.test" + path), env);
  }

  async function connect(room, role, channel) {
    const q = "role=" + role + (channel ? "&channel=" + channel : "");
    const res = await mod.default.fetch(
      new Request("https://relay.test/" + room + "?" + q, { headers: { Upgrade: "websocket" } }),
      env
    );
    const key = "v2:" + room;
    const roomObj = rooms.get(key);
    assert.ok(roomObj, "房间 " + room + " 没有创建");
    const server = roomObj.ctx.getWebSockets().filter((w) => w.attachment
      && w.attachment.role === role
      && (channel || "legacy") === (w.attachment.channel || "legacy"));
    return {
      client: res._ws,
      room: roomObj,
      ctx: roomObj.ctx,
      server: server[server.length - 1] || null
    };
  }

  async function message(room, serverSocket, data) {
    const roomObj = rooms.get("v2:" + room);
    await roomObj.webSocketMessage(serverSocket, data);
  }

  async function close(room, serverSocket, code = 1000, reason = "bye") {
    const roomObj = rooms.get("v2:" + room);
    await roomObj.webSocketClose(serverSocket, code, reason, true);
  }

  function sockets(room, channel) {
    const roomObj = rooms.get("v2:" + room);
    if (!roomObj) return [];
    return roomObj.ctx.getWebSockets().filter((w) =>
      (channel || "legacy") === ((w.attachment && w.attachment.channel) || "legacy"));
  }

  return { env, rooms, workerRequest, connect, message, close, sockets };
}

/** 逐条执行并打印结果；失败直接抛出（Node 进程以非 0 退出）。 */
export async function check(name, fn) {
  await fn();
  console.log("  ✓ " + name);
}

export function summary(file, count) {
  console.log("\n" + file + "：全部 " + count + " 项通过");
}

export { assert };
