#!/usr/bin/env node
// 部署后校验 Worker 能力声明。
//
// 用法：node relay/verify-capabilities.mjs <worker-url> <expected-commit>
//
// 校验项（任一不满足即退出码 1）：
//   1. GET <worker-url>/capabilities 返回 200 且是 JSON
//   2. dualChannel === true
//   3. protocolVersion >= 2（客户端支持的协议版本）
//   4. workerCommit 与本次部署的提交 SHA 完全一致
//
// 只有全部通过，才允许对外宣称这次部署支持独立触控通道。

const [rawUrl, expectedCommit] = process.argv.slice(2);

function fail(msg) {
  console.error("部署校验失败：" + msg);
  process.exit(1);
}

if (!rawUrl) fail("缺少 Worker URL（<worker-url> 参数）");
if (!expectedCommit) fail("缺少期望的提交 SHA（<expected-commit> 参数）");

const base = rawUrl.trim().replace(/\/+$/, "");
if (!/^https?:\/\//i.test(base)) fail("Worker URL 必须以 http(s):// 开头：" + base);

const url = base + "/capabilities";
let cap;
try {
  const res = await fetch(url, { headers: { "cache-control": "no-store" } });
  if (!res.ok) fail(url + " 返回 HTTP " + res.status);
  cap = await res.json();
} catch (e) {
  fail("访问 " + url + " 出错：" + (e && e.message ? e.message : e));
}

if (cap.dualChannel !== true) {
  fail("dualChannel 不是 true（实际 " + JSON.stringify(cap.dualChannel) + "）");
}
if (!(Number(cap.protocolVersion) >= 2)) {
  fail("protocolVersion < 2（实际 " + JSON.stringify(cap.protocolVersion) + "）");
}
if (String(cap.workerCommit || "") !== String(expectedCommit)) {
  fail("workerCommit 与部署 SHA 不一致：期望 " + expectedCommit
    + "，实际 " + JSON.stringify(cap.workerCommit));
}

console.log("部署校验通过：" + url);
console.log("  protocolVersion = " + cap.protocolVersion);
console.log("  dualChannel     = " + cap.dualChannel);
console.log("  channels        = " + JSON.stringify(cap.channels || []));
console.log("  workerCommit    = " + cap.workerCommit);
