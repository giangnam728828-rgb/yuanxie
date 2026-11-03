// 用假的 WebSocketPair 模拟 Cloudflare 运行时，验证房间转发逻辑
class WS {
  constructor(){ this.sent=[]; this.ls={}; }
  accept(){}
  send(d){ this.sent.push(d); const p=this.peer; if(p&&p.ls.message) p.ls.message({data:d}); }
  close(){ if(this.ls.close) this.ls.close(); }
  addEventListener(t,f){ this.ls[t]=f; }
}
globalThis.WebSocketPair = class { constructor(){ const a=new WS(),b=new WS(); a.peer=b; b.peer=a; return {0:a,1:b}; } };

const { Room } = await import('./src.js');
const room = new Room({});
function mkReq(role){
  return new Request(`https://x/abc123?role=${role}`,{headers:{Upgrade:"websocket"}});
}
const REAL = globalThis.Response;
globalThis.Response = class extends REAL { constructor(b,i){ super(b, i && i.status===101 ? {status:200} : i); } };
const r1 = await room.fetch(mkReq('host'));
const r2 = await room.fetch(mkReq('guest'));
console.log("host 握手状态:", r1.status, "guest 握手状态:", r2.status);
console.log("房间内在线角色:", [...room.peers.keys()]);

// host 发消息给 guest
const guestWs = room.peers.get('guest');
const hostWs = room.peers.get('host');
guestWs.sent.length = 0;
hostWs.ls.message({data:"hello-from-host"});
console.log("guest 收到:", guestWs.sent);

// guest 发二进制给 host
hostWs.sent.length = 0;
guestWs.ls.message({data:"frame-bytes"});
console.log("host 收到:", hostWs.sent);

// 非法房间号
const bad = await (await import('./src.js')).default.fetch(new Request("https://x/a!",{}),{});
console.log("非法房间:", bad.status);
