const REAL = globalThis.Response;
globalThis.Response = class extends REAL {
  constructor(b,i){ super(b, i&&i.status===101?{status:200}:i); this._ws=i&&i.webSocket; }
};
class WS {
  constructor(n){ this.name=n; this.sent=[]; this.att=null; this.closed=false; }
  send(d){ if(this.closed) throw new Error("closed"); this.sent.push(d); }
  close(c){ this.closed=true; }
  serializeAttachment(o){ this.att=o; }
  deserializeAttachment(){ return this.att; }
}
globalThis.WebSocketPair = class { constructor(){ const a=new WS('c'),b=new WS('s'); a.peer=b; b.peer=a; this[0]=a; this[1]=b; } };
const mod = await import('./src.js');

class Ctx {
  constructor(){ this.sockets=[]; }
  acceptWebSocket(ws){ this.sockets.push(ws); }
  getWebSockets(){ return this.sockets.filter(w=>!w.closed); }
}
const ctx=new Ctx(); const room=new mod.Room(ctx);
async function connect(role){
  const r=await room.fetch(new Request(`https://x/room1?role=${role}`,{headers:{Upgrade:"websocket"}}));
  return r._ws;
}

console.log("=== 只连一个人：必须收到 ready，否则客户端会以为假死 ===");
const g=await connect('guest');
const gSrv=ctx.sockets[0];
console.log("  guest 收到:", gSrv.sent);

console.log("\n=== host 连上，双方都应收到通知 ===");
const h=await connect('host');
const hSrv=ctx.sockets[1];
console.log("  guest 收到:", gSrv.sent);
console.log("  host  收到:", hSrv.sent);

console.log("\n=== 消息转发不串线（不能发回自己）===");
gSrv.sent=[];
await room.webSocketMessage(gSrv, 'FRAME-FROM-GUEST');
console.log("  guest 自己的收件箱:", gSrv.sent, "（必须为空，收到就是回环 bug）");
console.log("  host 收到:", hSrv.sent);

console.log("\n=== 断开通知 ===");
hSrv.closed=true; gSrv.sent=[];
await room.webSocketClose(hSrv,1000,"bye",true);
console.log("  guest 收到:", gSrv.sent);
