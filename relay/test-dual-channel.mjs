// Worker 双通道（role + channel）测试
//
// 对应 v13 方案 T1：两端同时/先后连接、control 先于或后于 legacy 打开、
// control 单独断开/重连、旧连接迟到回调、同角色新 control 不关闭 legacy、
// 一个通道断开不能把整个房间判成离线、以及 legacy/control 绝不互相转发。
//
// 运行：node relay/test-dual-channel.mjs

import { installRuntime, makeWorld, check, assert, summary } from "./testkit.mjs";

installRuntime();
const mod = await import("./src.js");

const world = makeWorld(mod, { commit: "c0ffee1234567890" });
let n = 0;
const t = async (name, fn) => { await check(name, fn); n++; };

console.log("relay/test-dual-channel.mjs —— role + channel 身份");

await t("control 先于 legacy 打开：legacy 连接不会被 control 顶掉", async () => {
  const gc = await world.connect("room1", "guest", "control");
  assert.equal(gc.server.attachment.channel, "control");
  assert.equal(gc.server.last().tag, "ready");
  assert.equal(gc.server.last().channel, "control");

  const gl = await world.connect("room1", "guest", "legacy");
  const hl = await world.connect("room1", "host", "legacy");

  assert.equal(gc.server.closed, false, "control 不能被同角色 legacy 顶掉");
  assert.equal(gl.server.closed, false);
  assert.equal(hl.server.closed, false);

  const hc = await world.connect("room1", "host", "control");
  assert.equal(hc.server.closed, false);
  assert.equal(gl.server.closed, false, "新 control 不能关闭同角色 legacy");
  assert.equal(hl.server.closed, false, "新 control 不能关闭对端 legacy");
});

await t("legacy 先于 control 打开：先有的 legacy 一直存活", async () => {
  const hl = await world.connect("room2", "host", "legacy");
  const gl = await world.connect("room2", "guest", "legacy");
  hl.server.clear();

  const hc = await world.connect("room2", "host", "control");
  const gc = await world.connect("room2", "guest", "control");

  assert.equal(hl.server.closed, false);
  assert.equal(gl.server.closed, false);
  assert.equal(hc.server.closed, false);
  assert.equal(gc.server.closed, false);
});

await t("control 消息只在 control 之间转发，绝不串到 legacy", async () => {
  const hl = await world.connect("room3", "host", "legacy");
  const gl = await world.connect("room3", "guest", "legacy");
  const hc = await world.connect("room3", "host", "control");
  const gc = await world.connect("room3", "guest", "control");
  hl.server.clear();
  gl.server.clear();
  hc.server.clear();

  await world.message("room3", gc.server, '{"tag":"cmd","type":"touchMove"}');
  assert.equal(hc.server.sent.length, 1, "control 对端必须收到");
  assert.equal(hl.server.sent.length, 0, "legacy 绝不能收到 control 消息");
  assert.equal(gl.server.sent.length, 0);

  hc.server.clear();
  await world.message("room3", hl.server, '{"tag":"vack"}');
  assert.equal(gl.server.sent.length, 1, "legacy 对端必须收到");
  assert.equal(hc.server.sent.length, 0, "control 绝不能收到 legacy 消息");
});

await t("control 单独断开：只有 control 侧收到 offline，legacy 完全不受影响", async () => {
  const hl = await world.connect("room4", "host", "legacy");
  await world.connect("room4", "guest", "legacy");
  const hc = await world.connect("room4", "host", "control");
  const gc = await world.connect("room4", "guest", "control");
  hl.server.clear();
  hc.server.clear();

  await world.close("room4", gc.server);

  const off = hc.server.texts().filter((m) => m.tag === "peer");
  assert.equal(off.length, 1);
  assert.equal(off[0].online, false);
  assert.equal(off[0].channel, "control");

  assert.equal(hl.server.sent.length, 0, "legacy 不能因为 control 断开而收到下线通知");
});

await t("control 重连：旧连接被 4001 顶掉，legacy 与新 control 都正常", async () => {
  const gl = await world.connect("room5", "guest", "legacy");
  const hc = await world.connect("room5", "host", "control");
  const gc1 = await world.connect("room5", "guest", "control");

  const gc2 = await world.connect("room5", "guest", "control");
  assert.equal(gc1.server.closed, true);
  assert.equal(gc1.server.closeCode, 4001);
  assert.equal(gl.server.closed, false, "control 重连不能影响 legacy");
  assert.equal(hc.server.closed, false);

  hc.server.clear();
  await world.message("room5", gc2.server, '{"type":"touchDown"}');
  assert.equal(hc.server.sent.length, 1, "重连后的 control 必须能继续转发");
});

await t("旧 control 的迟到 close 回调不能把新 control 判成离线", async () => {
  const hc = await world.connect("room6", "host", "control");
  const gc1 = await world.connect("room6", "guest", "control");
  const gc2 = await world.connect("room6", "guest", "control");
  hc.server.clear();

  // 顶替之后，运行时还会为旧连接补一次 close 回调
  await world.close("room6", gc1.server);
  const off = hc.server.texts().filter((m) => m.tag === "peer" && m.online === false);
  assert.equal(off.length, 0, "已有新连接时，旧连接的关闭不能触发 offline");

  hc.server.clear();
  await world.message("room6", gc2.server, '{"type":"touchUp"}');
  assert.equal(hc.server.sent.length, 1);
});

await t("一个通道断开不能把整个房间判成下线：legacy 仍可转发", async () => {
  const hl = await world.connect("room7", "host", "legacy");
  const gl = await world.connect("room7", "guest", "legacy");
  await world.connect("room7", "host", "control");
  const gc = await world.connect("room7", "guest", "control");
  hl.server.clear();

  await world.close("room7", gc.server);
  assert.equal(hl.server.sent.length, 0, "legacy 不应收到任何下线通知");

  await world.message("room7", gl.server, '{"tag":"vack"}');
  assert.equal(hl.server.sent.length, 1, "legacy 转发必须继续工作");
});

await t("同角色新 control 连接不关闭 legacy（显式断言 attachment 身份）", async () => {
  const hl = await world.connect("room8", "host", "legacy");
  const hc1 = await world.connect("room8", "host", "control");
  const hc2 = await world.connect("room8", "host", "control");

  assert.equal(hl.server.attachment.channel, "legacy");
  assert.equal(hc1.server.attachment.channel, "control");
  assert.equal(hc2.server.attachment.channel, "control");
  assert.equal(hc1.server.closed, true, "同角色同通道才允许顶替");
  assert.equal(hl.server.closed, false);
});

await t("旧客户端（不带 channel）与双通道 Worker 完全互通", async () => {
  const oldHost = await world.connect("room9", "host");
  const newGuest = await world.connect("room9", "guest", "legacy");
  oldHost.server.clear();

  await world.message("room9", newGuest.server, '{"tag":"cmd","type":"tap"}');
  assert.equal(oldHost.server.sent.length, 1);

  // 旧客户端断开，照旧通知对端
  oldHost.server.clear();
  await world.close("room9", newGuest.server);
  const msg = oldHost.server.last();
  assert.equal(msg.tag, "peer");
  assert.equal(msg.online, false);
});

summary("relay/test-dual-channel.mjs", n);
