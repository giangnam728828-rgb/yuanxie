const REAL = globalThis.Response;
globalThis.Response = class extends REAL {
  constructor(b,i){ super(b, i && i.status===101 ? {status:200} : i); this._ws = i && i.webSocket; }
};
class WS {
  constructor(name){ this.name=name; this.sent=[]; this.ls={}; }
  accept(){}
  send(d){ this.sent.push(d); if(this.peer && this.peer.ls.message) this.peer.ls.message({data:d}); }
  close(){ if(this.ls.close) this.ls.close(); }
  addEventListener(t,f){ this.ls[t]=f; }
}
globalThis.WebSocketPair = class { constructor(){ const a=new WS('a'),b=new WS('b'); a.peer=b; b.peer=a; this[0]=a; this[1]=b; } };

const mod = await import('./src.js');
const worker = mod.default;
const rooms = {};
const env = { ROOM: {
  idFromName: (n)=>n,
  get: (id)=>({ fetch:(req)=> { if(!rooms[id]) rooms[id]=new mod.Room({}); return rooms[id].fetch(req); } })
}};

async function connect(room,role){
  const r = await worker.fetch(new Request(`https://x/${room}?role=${role}`,{headers:{Upgrade:"websocket"}}), env);
  return r._ws;  // 返回给客户端的那一端
}

await connect('room1','host');
const guestClientSide = await connect('room1','guest');
const room1 = rooms['room1'];
console.log("房间内角色:", [...room1.peers.keys()]);
const hostServerSide = room1.peers.get('host');
const guestServerSide = room1.peers.get('guest');

guestServerSide.sent.length = 0;
console.log("--- host 发一条文字 ---");
hostServerSide.ls.message({data:'{"tag":"hello","from":"host"}'});
console.log("guest 收到:", JSON.stringify(guestServerSide.sent));

hostServerSide.sent.length = 0;
console.log("--- guest 发一帧画面 ---");
guestServerSide.ls.message({data:new Uint8Array([1,2,3])});
console.log("host 收到:", JSON.stringify(hostServerSide.sent));
console.log("host 收到的是二进制吗:", hostServerSide.sent[0] instanceof Uint8Array);

hostServerSide.sent.length = 0;
console.log("--- guest 断开 ---");
guestServerSide.ls.close();
console.log("host 收到通知:", JSON.stringify(hostServerSide.sent));
console.log("房间剩余:", [...room1.peers.keys()]);
