'use strict';
// node --test server/phone.test.js：真的起一个本地 HTTP 服务 + /ws/phone，用 ws 客户端扮演獭獭
const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { DatabaseSync } = require('node:sqlite');
const WebSocket = require('ws');
console.log = () => {}; // phone.js 的上线/离线日志不进测试输出（中文字节会干扰 node --test 的子进程协议）

const TOKEN = 'good-token';
const auth = (req) => {
  const a = req.headers.authorization || '';
  const cookie = /(?:^|;\s*)kitty_token=([^;]+)/.exec(req.headers.cookie || '');
  const tok = a.startsWith('Bearer ') ? a.slice(7) : cookie ? cookie[1] : '';
  return tok === TOKEN ? { n: 'login' } : null;
};
function load() {
  delete require.cache[require.resolve('./phone')];
  return require('./phone');
}
async function fixture(t, db = new DatabaseSync(':memory:')) {
  const phone = load();
  phone.init(db, { authenticate: auth });
  const server = http.createServer((req, res) => { res.writeHead(404); res.end(); });
  server.on('upgrade', (req, socket, head) => {
    if (new URL(req.url, 'http://x').pathname === '/ws/phone') return phone.handleUpgrade(req, socket, head);
    socket.destroy();
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const url = `ws://127.0.0.1:${server.address().port}/ws/phone`;
  const sockets = [];
  t.after(async () => { for (const s of sockets) s.terminate(); await new Promise((r) => server.close(r)); });
  const connect = (headers = { Authorization: 'Bearer ' + TOKEN }) => new Promise((resolve, reject) => {
    const ws = new WebSocket(url, { headers });
    sockets.push(ws);
    ws.inbox = [];
    ws.on('message', (raw) => { const m = JSON.parse(raw.toString()); ws.inbox.push(m); ws.emit('json', m); });
    ws.next = (type) => new Promise((r) => {
      const i = ws.inbox.findIndex((m) => m.type === type);
      if (i >= 0) return r(ws.inbox.splice(i, 1)[0]);
      const on = (m) => { if (m.type === type) { ws.off('json', on); ws.inbox.splice(ws.inbox.indexOf(m), 1); r(m); } };
      ws.on('json', on);
    });
    ws.once('open', () => resolve(ws));
    ws.once('error', reject);
  });
  return { phone, db, connect };
}
const until = async (fn) => { for (let i = 0; i < 200; i++) { if (fn()) return; await new Promise((r) => setTimeout(r, 10)); } throw Error('timeout'); };
const TOOLS = [
  { name: 'run_shell', description: '终端', input_schema: { type: 'object', properties: { command: { type: 'string' } }, required: ['command'] } },
  { name: 'vibrate', description: '振动', input_schema: { type: 'object', properties: {} } },
];

test('握手鉴权：没凭据或错凭据 401，Bearer 和 Cookie 都行', async (t) => {
  const f = await fixture(t);
  await assert.rejects(f.connect({}), /401/);
  await assert.rejects(f.connect({ Authorization: 'Bearer bad' }), /401/);
  const a = await f.connect();
  const b = await f.connect({ Cookie: 'x=1; kitty_token=' + TOKEN });
  assert.equal(b.readyState, WebSocket.OPEN);
  await new Promise((r) => a.once('close', r)); // 新连接顶掉旧的
  assert.equal(f.phone.status().online, true);
});

test('hello 存库（重启后还在）、ping 回 pong、从没连过不给工具', async (t) => {
  const db = new DatabaseSync(':memory:');
  const f = await fixture(t, db);
  assert.deepEqual(f.phone.toolDefs(), []);
  const ws = await f.connect();
  ws.send(JSON.stringify({ type: 'hello', device: 'Android Phone', app_version: '1.2.3', tools: [...TOOLS, { name: 'bad name' }, TOOLS[0]] }));
  await until(() => f.phone.toolDefs().length);
  assert.deepEqual(f.phone.toolDefs(), TOOLS);
  assert.equal(f.phone.status().device, 'Android Phone');
  ws.send('{"type":"ping"}');
  assert.deepEqual(await ws.next('pong'), { type: 'pong' });
  ws.close(); await until(() => !f.phone.status().online);
  const again = load(); again.init(db, { authenticate: auth });
  assert.deepEqual(again.toolDefs(), TOOLS);
  assert.ok(again.status().last_seen > 0);
});

test('call/result 按 id 往返，可并发、乱序回；图片原样；不在线、超时、断线、被顶掉都是明确错误', async (t) => {
  const f = await fixture(t);
  const off = await f.phone.call('run_shell', { command: 'ls' });
  assert.equal(off.isError, true); assert.match(off.content[0].text, /^手机不在线（最后在线：从没）/);
  const ws = await f.connect();
  ws.send(JSON.stringify({ type: 'hello', device: 'p', app_version: '1', tools: TOOLS }));
  await until(() => f.phone.toolDefs().length);
  const p1 = f.phone.call('run_shell', { command: 'echo 1' });
  const p2 = f.phone.call('vibrate', {});
  const c1 = await ws.next('call'), c2 = await ws.next('call');
  assert.deepEqual([c1.name, c1.input], ['run_shell', { command: 'echo 1' }]);
  assert.match(c1.id, /^[0-9a-f-]{36}$/); assert.notEqual(c1.id, c2.id);
  ws.send(JSON.stringify({ type: 'result', id: c2.id, content: [{ type: 'image', source: { type: 'base64', media_type: 'image/png', data: 'AA==' } }], is_error: false }));
  ws.send(JSON.stringify({ type: 'result', id: c1.id, content: [{ type: 'text', text: 'exit 1' }], is_error: true }));
  assert.deepEqual(await p1, { content: [{ type: 'text', text: 'exit 1' }], isError: true });
  assert.deepEqual(await p2, { content: [{ type: 'image', source: { type: 'base64', media_type: 'image/png', data: 'AA==' } }], isError: false });
  const slow = await f.phone.call('vibrate', {}, { timeoutMs: 50 });
  assert.match(slow.content[0].text, /^手机 0 秒没有回应（vibrate），这一步不确定有没有做完$/); assert.equal(slow.isError, true);
  const replaced = f.phone.call('run_shell', { command: 'sleep 9' });
  await ws.next('call'); await ws.next('call');
  const ws2 = await f.connect();
  assert.match((await replaced).content[0].text, /被新连接顶掉.*不确定有没有做完/);
  const cut = f.phone.call('run_shell', { command: 'x' });
  await ws2.next('call');
  ws2.close();
  assert.match((await cut).content[0].text, /^手机在执行中断线了（连接断开）/);
  const gone = await f.phone.call('vibrate', {});
  assert.match(gone.content[0].text, /^手机不在线（最后在线：不到 1 分钟前）/);
});
