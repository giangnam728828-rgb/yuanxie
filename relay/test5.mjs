const REAL = globalThis.Response;
globalThis.Response = class extends REAL {
  constructor(b,i){ super(b, i&&i.status===101?{status:200}:i); this._ws=i&&i.webSocket; }
};
class WS {
  constructor(n){ this.name=n; this.sent=[]; this.att=null; this.closed=false; this.onclose=null; }
  send(d){ if(this.closed) throw new Error("closed"); this.sent.push(d); }
  close(c,r){ this.closed=true; }
  serializeAttachment(o){ this.att=o; }
  deserializeAttachment(){ return this.att; }
}
globalThis.WebSocketPair = class { constructor(){ const a=new WS('client'),b=new WS('server'); a.peer=b; b.peer=a; this[0]=a; this[1]=b; } };
const mod = await import('./src.js');

class Ctx {
  constructor(){ this.sockets=[]; }
  acceptWebSocket(ws){ this.sockets.push(ws); }
  getWebSockets(){ return this.sockets.filter(w=>!w.closed); }  // 真实实现会过滤已关闭
}

const ctx = new Ctx();
let room = new mod.Room(ctx);
async function connect(role){
  const r = await room.fetch(new Request(`https://x/room1?role=${role}`,{headers:{Upgrade:"websocket"}}));
  return r._ws;
}

// 场景：协助方先连上，对方还没开始分享
console.log("=== 场景1：guest 先连，host 后连 ===");
await connect('guest');
const guestSrv = ctx.sockets[0];
await connect('host');
const hostSrv = ctx.sockets[1];
console.log("  guest 收到:", guestSrv.sent);
console.log("  host 收到:", hostSrv.sent);

console.log("\n=== 场景2：host 断开 ===");
hostSrv.closed = true;
guestSrv.sent=[];
await room.webSocketClose(hostSrv, 1000, "bye", true);
console.log("  guest 收到:", guestSrv.sent);

console.log("\n=== 场景3：同角色重复连接 ===");
const g2 = await connect('guest');
console.log("  旧 guest 被关闭:", guestSrv.closed);
console.log("  sockets:", ctx.getWebSockets().map(w=>w.deserializeAttachment().role));

console.log("\n=== 场景4：消息转发不串线 ===");
const newGuest = ctx.getWebSockets().find(w=>w.deserializeAttachment().role==='guest');
const hostNow = ctx.getWebSockets().find(w=>w.deserializeAttachment().role==='host');
if (hostNow) {
  newGuest.sent=[];
  await room.webSocketMessage(hostNow, 'from-host');
  console.log("  guest 收到:", newGuest.sent);
} else {
  console.log("  （host 已断，跳过）");
}
