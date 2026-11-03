const REAL = globalThis.Response;
globalThis.Response = class extends REAL {
  constructor(b,i){ super(b, i&&i.status===101?{status:200}:i); this._ws=i&&i.webSocket; }
};
class WS { constructor(n){this.name=n;this.sent=[];this.ls={};this.closed=false;}
  accept(){} send(d){this.sent.push(d); if(this.peer&&this.peer.ls.message)this.peer.ls.message({data:d});}
  close(c){this.closed=true; if(this.ls.close)this.ls.close({code:c});} addEventListener(t,f){this.ls[t]=f;} }
globalThis.WebSocketPair = class { constructor(){const a=new WS('c'),b=new WS('s');a.peer=b;b.peer=a;this[0]=a;this[1]=b;} };

const mod = await import('./src.js');
const rooms={};
const env={ROOM:{idFromName:n=>n, get:id=>({fetch:async req=>{
  console.log("  DO.fetch 被调用, room=",id);
  if(!rooms[id]) { rooms[id]=new mod.Room({}); console.log("  创建 Room 实例"); }
  return rooms[id].fetch(req);
}})}
};
const r = await mod.default.fetch(new Request("https://x/room1?role=host",{headers:{Upgrade:"websocket"}}),env);
console.log("返回:", r.status, "rooms keys:", Object.keys(rooms));
