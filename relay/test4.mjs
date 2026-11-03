// 模拟 Hibernation API，验证「休眠后重建」场景
const REAL = globalThis.Response;
globalThis.Response = class extends REAL {
  constructor(b,i){ super(b, i&&i.status===101?{status:200}:i); this._ws=i&&i.webSocket; }
};
class WS {
  constructor(n){ this.name=n; this.sent=[]; this.att=null; this.closed=false; }
  send(d){ if(this.closed) throw new Error("closed"); this.sent.push(d); }
  close(c,r){ this.closed=true; this.closeCode=c; }
  serializeAttachment(o){ this.att=o; }
  deserializeAttachment(){ return this.att; }
}
globalThis.WebSocketPair = class { constructor(){ const a=new WS('client'),b=new WS('server'); a.peer=b; b.peer=a; this[0]=a; this[1]=b; } };

const mod = await import('./src.js');

// 假的 Durable Object state
class Ctx {
  constructor(){ this.sockets=[]; }
  acceptWebSocket(ws){ this.sockets.push(ws); }
  getWebSockets(){ return this.sockets; }
}

const ctx = new Ctx();
const room = new mod.Room(ctx);

async function connect(role){
  const r = await room.fetch(new Request(`https://x/room1?role=${role}`,{headers:{Upgrade:"websocket"}}));
  return r._ws;
}

await connect('host');
await connect('guest');
console.log("连接后 sockets:", ctx.getWebSockets().map(w=>w.deserializeAttachment().role));

const hostSrv = ctx.getWebSockets()[0];
const guestSrv = ctx.getWebSockets()[1];

hostSrv.sent=[]; guestSrv.sent=[];
await room.webSocketMessage(hostSrv, '{"tag":"hello"}');
console.log("host 发消息 → guest 收到:", guestSrv.sent);

console.log("\n=== 模拟休眠后重建：同样的 ctx，但 new 一个 Room（内存状态清空）===");
const room2 = new mod.Room(ctx);   // 新实例，没有任何内存 Map
hostSrv.sent=[]; guestSrv.sent=[];
await room2.webSocketMessage(guestSrv, '{"tag":"frame"}');
console.log("新实例仍能转发 → host 收到:", hostSrv.sent);

console.log("\n=== 断开清理 ===");
await room2.webSocketClose(guestSrv, 1000, "bye", true);
console.log("host 收到通知:", hostSrv.sent);
