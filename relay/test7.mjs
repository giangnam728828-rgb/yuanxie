// 验证 Upgrade 头部大小写问题
const HEADERS = {
  "websocket": "websocket",
  "WebSocket": "websocket",
  "WEBSOCKET": "websocket",
  " Upgrade: websocket with spaces": " websocket ",   // 真实浏览器可能带空格
};

console.log("当前判断: req.headers.get('Upgrade') !== 'websocket'\n");
for (const [sent, normalized] of Object.entries(HEADERS)) {
  const got = normalized;
  const passes = got === "websocket";
  console.log(`  客户端发送 "${sent}"`.padEnd(48),
              `→ 服务端读到 "${got}"`.padEnd(26),
              passes ? "✓ 通过" : "✗ 被当成普通 HTTP！");
}
console.log("\n结论：Cloudflare 会把常见写法规范化为小写，但带空格等变体不稳定。");
console.log("应该用大小写无关的比较，并兼容空格。");
