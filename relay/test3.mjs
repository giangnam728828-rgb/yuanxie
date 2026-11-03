const REAL = globalThis.Response;
globalThis.Response = class extends REAL {
  constructor(b,i){ super(b, i&&i.status===101?{status:200}:i); this._ws=i&&i.webSocket; }
};
class WS {
  constructor(n){ this.name=n; this.sent=[]; this.ls={}; this.closed=false; }
  accept(){}
  send(d){ if(this.closed) throw new Error("closed"); this.sent.push(d); if(this.peer&&this.peer.ls.message) this.peer.ls.message({data:d}); }
  close(code){ this.closed=true; if(this.ls.close) this.ls.close({code}); }
  addEventListener(t,f){ this.ls[t]=f; }
}
globalThis.WebSocketPair = class { constructor(){ const a=new WS('c'),b=new WS('s'); a.peer=b; b.peer=a; this[0]=a; this[1]=b; } };

const mod = await import('./src.js');
const rooms = {};
const env = { ROOM: {
  idFromName: n => n,
  get: id => ({
    fetch: async (req) => {
      if (!rooms[id]) rooms[id] = new mod.Room({});
      return rooms[id].fetch(req);
    }
  })
}};

async function connect(roomName, role){
  const r = await mod.default.fetch(
    new Request(`https://x/${roomName}?role=${role}`, {headers:{Upgrade:"websocket"}}), env);
  return r._ws;
}

const hostClient = await connect('room1','host');
const guestClient = await connect('room1','guest');
const room = rooms['room1'];
console.log("连上后房间内:", [...room.peers.keys()]);

console.log("\n--- 模拟客户端断开（用户在手机上退出） ---");
guestClient.ls.close && guestClient.ls.close({code:1000});
console.log("断开后房间内:", [...room.peers.keys()]);
console.log("=> 如果 guest 还在，说明幽灵连接没清理");

console.log("\n--- 模拟同角色重新连接 ---");
const guest2 = await connect('room1','guest');
console.log("重连后房间内:", [...room.peers.keys()]);
