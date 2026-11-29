// 最小 WebSocket 服务器（仅测试用）：101 握手 + 文本帧 + 关闭帧。
// 行协议（stdin/stdout）供 JVM 测试驱动：
//   stdout: "OPEN <query>"   每次新连接（含 channel 参数）
//   stdin:  "SEND <json>"    向所有连接广播文本帧
//           "CLOSE"          主动关闭所有连接
import http from 'node:http';
import crypto from 'node:crypto';
import readline from 'node:readline';

const port = parseInt(process.argv[process.argv.indexOf('--port') + 1], 10);
const conns = [];

const server = http.createServer((req, res) => res.writeHead(404).end());
server.on('upgrade', (req, socket, head) => {
  const key = req.headers['sec-websocket-key'];
  const accept = crypto.createHash('sha1')
    .update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
  socket.write('HTTP/1.1 101 Switching Protocols\r\n'
    + 'Upgrade: websocket\r\nConnection: Upgrade\r\n'
    + 'Sec-WebSocket-Accept: ' + accept + '\r\n\r\n');
  const conn = { socket, closed: false, url: req.url };
  conns.push(conn);
  console.log('OPEN ' + req.url);
  socket.on('data', (buf) => {
    if (conn.closed) return;
    if ((buf[0] & 0x0f) !== 0x01) return;
    let len = buf[1] & 0x7f;
    let off = 2;
    if (len === 126) { len = buf.readUInt16BE(2); off = 4; }
    const payload = buf.slice(off + 4, off + 4 + len);
    try {
      const text = payload.toString('utf8');
      if (text.includes('"ping"')) {
        // 对 pong 请求回 pong（供 RTT 采样）
        const ts = (text.match(/"ts":(\d+)/) || [])[1];
        wsSend(conn, JSON.stringify({ tag: 'pong', ts: ts }));
      } else {
        console.log('MSG ' + text);
      }
    } catch (e) {}
  });
  socket.on('close', () => { conn.closed = true; });
  socket.on('error', () => { conn.closed = true; });
});

function wsSend(conn, text) {
  const payload = Buffer.from(text, 'utf8');
  let header;
  if (payload.length < 126) {
    header = Buffer.alloc(2);
    header[1] = payload.length;
  } else {
    header = Buffer.alloc(4);
    header[1] = 126;
    header.writeUInt16BE(payload.length, 2);
  }
  header[0] = 0x81;
  try { conn.socket.write(Buffer.concat([header, payload])); } catch (e) {}
}

const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  if (line.startsWith('SEND ')) {
    const text = line.slice(5);
    for (const c of conns) if (!c.closed) wsSend(c, text);
  } else if (line === 'CLOSE') {
    for (const c of conns) {
      if (c.closed) continue;
      c.closed = true;
      try { c.socket.write(Buffer.from([0x88, 0x00])); } catch (e) {}
      try { c.socket.end(); } catch (e) {}
    }
  } else if (line === 'CLOSE_CONTROL') {
    for (const c of conns) {
      if (c.closed || !c.url.includes('channel=control')) continue;
      c.closed = true;
      try { c.socket.write(Buffer.from([0x88, 0x00])); } catch (e) {}
      try { c.socket.end(); } catch (e) {}
    }
  } else if (line === 'CLOSE_MEDIA') {
    for (const c of conns) {
      if (c.closed || !c.url.includes('channel=media')) continue;
      c.closed = true;
      try { c.socket.write(Buffer.from([0x88, 0x00])); } catch (e) {}
      try { c.socket.end(); } catch (e) {}
    }
  } else if (line === 'QUIT') {
    process.exit(0);
  }
});

server.listen(port, '127.0.0.1');