// Worker 基础协议测试（旧版兼容路径）
//
// 验证目标：v13 改动之后，不带 channel 参数的旧客户端行为完全不变。
// 运行：node relay/test.mjs

import { installRuntime, makeWorld, check, assert, summary } from "./testkit.mjs";

installRuntime();
const mod = await import("./src.js");

const COMMIT = "abcdef1234567890";
const world = makeWorld(mod, { commit: COMMIT });
let n = 0;
const t = async (name, fn) => { await check(name, fn); n++; };

console.log("relay/test.mjs —— legacy 协议兼容");

await t("能力声明：dualChannel=true、协议版本 2、workerCommit 与部署一致", async () => {
  const res = await world.workerRequest("/capabilities");
  assert.equal(res.status, 200);
  const cap = await res.json();
  assert.equal(cap.ok, true);
  assert.equal(cap.dualChannel, true);
  assert.equal(cap.protocolVersion, 2);
  assert.equal(cap.workerCommit, COMMIT);
  assert.deepEqual(cap.channels, ["legacy", "control"]);
});

await t("不带 channel 参数 = legacy（旧客户端兼容）", async () => {
  const { server } = await world.connect("rooma", "host");
  assert.equal(server.attachment.role, "host");
  assert.equal(server.attachment.channel, "legacy");
});

await t("两端连上：各自收到 ready，并互相收到 peer online", async () => {
  const host = await world.connect("roomb", "host");
  const guest = await world.connect("roomb", "guest");

  const guestMsgs = guest.server.texts();
  const ready = guestMsgs.find((m) => m.tag === "ready");
  assert.ok(ready, "guest 必须收到 ready，否则会以为连接假死");
  assert.equal(ready.channel, "legacy");

  assert.equal(host.server.last().tag, "peer");
  assert.equal(host.server.last().online, true);
  assert.equal(host.server.last().channel, "legacy");
  assert.equal(guest.server.last().tag, "peer");
  assert.equal(guest.server.last().online, true);
});

await t("文本消息原样转发到对端，不回环给自己", async () => {
  const host = await world.connect("roomc", "host");
  const guest = await world.connect("roomc", "guest");
  host.server.clear();
  guest.server.clear();

  await world.message("roomc", host.server, '{"tag":"hello","from":"host"}');
  assert.equal(host.server.sent.length, 0, "发送方不能收到自己的消息");
  assert.equal(guest.server.sent.length, 1);
  assert.equal(guest.server.sent[0], '{"tag":"hello","from":"host"}');
});

await t("二进制（视频/音频）原样转发且保持二进制", async () => {
  const host = await world.connect("roomd", "host");
  const guest = await world.connect("roomd", "guest");
  host.server.clear();

  const frame = new Uint8Array([0, 0, 0, 1, 9, 8, 7]);
  await world.message("roomd", guest.server, frame);
  assert.equal(host.server.sent.length, 1);
  assert.ok(host.server.sent[0] instanceof Uint8Array);
  assert.deepEqual([...host.server.sent[0]], [...frame]);
});

await t("同角色重连只顶掉同角色 legacy，另一个角色不受影响", async () => {
  const host = await world.connect("roome", "host");
  const guest1 = await world.connect("roome", "guest");
  const guest2 = await world.connect("roome", "guest");

  assert.equal(guest1.server.closed, true);
  assert.equal(guest1.server.closeCode, 4001);
  assert.equal(host.server.closed, false);
  assert.equal(guest2.server.closed, false);

  host.server.clear();
  await world.message("roome", guest2.server, '{"tag":"vack"}');
  assert.equal(host.server.sent.length, 1, "新 guest 的消息必须能到 host");
});

await t("对端断开：另一侧收到 online=false（legacy）", async () => {
  const host = await world.connect("roomf", "host");
  const guest = await world.connect("roomf", "guest");
  host.server.clear();

  await world.close("roomf", guest.server);
  const msg = host.server.last();
  assert.equal(msg.tag, "peer");
  assert.equal(msg.online, false);
  assert.equal(msg.channel, "legacy");
});

await t("非法房间号返回 400，/health 正常", async () => {
  const bad = await mod.default.fetch(new Request("https://relay.test/a!"), world.env);
  assert.equal(bad.status, 400);
  const ok = await world.workerRequest("/health");
  assert.equal(ok.status, 200);
  assert.equal(await ok.text(), "yuanxie relay ok");
});

await t("无人可转发时消息被安全丢弃，不抛异常", async () => {
  const solo = await world.connect("roomg", "host");
  await world.message("roomg", solo.server, '{"tag":"hello"}');
  assert.equal(solo.server.sent.length, 1, "只应收到 ready 一条");
});

summary("relay/test.mjs", n);
