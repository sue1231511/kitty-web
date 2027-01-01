// 手机常驻通道（2026-12-29 用户要求）：獭獭 App 用 WebSocket 连 /ws/phone，把自己能执行的工具报上来；
// 网页（以及插件侧栏远程模式等不带 client tools 的会话）里助手调用这些工具时，服务器经这条连接交给手机执行。
//
// 鉴权：和 App 调 /api 同一个登录凭据（Authorization: Bearer <token>，也接受 Cookie kitty_token），握手时校验，不通过回 401。
// 协议（App 端按这份写，字段名一个不差）：
//   手机→服务器 {"type":"hello","device":"机型","app_version":"版本","tools":[{name,description,input_schema}]}
//   服务器→手机 {"type":"call","id":"uuid","name":"工具名","input":{..}}
//   手机→服务器 {"type":"result","id":"同 id","content":[{type:'text',text}|{type:'image',source:{type:'base64',media_type,data}}],"is_error":bool}
//   双方每 20 秒 {"type":"ping"}，收到回 {"type":"pong"}；服务器 60 秒没收到任何消息就断开。
//   同一账号只保留最新一条连接（新的顶掉旧的）；可同时有多个 call，按 id 对应；单个 call 180 秒没结果算超时。
// hello 里的工具定义存进数据库（phone_tools 表），重启后还在；最后在线时间一起记着，手机不在线时报给助手。
'use strict';
const B = require('./brand').get(); // 名字、域名等个人化配置（环境变量，见 brand.js）

const crypto = require('node:crypto');
const { WebSocketServer } = require('ws');

const CALL_TIMEOUT_MS = 180e3;
const IDLE_MS = 60e3;
const PING_MS = 20e3;
const NAME_RE = /^[a-zA-Z0-9_-]{1,64}$/;

let q = null;
let authenticate = () => null;
let conn = null; // { ws, pending: Map<id, {resolve, timer, name}>, lastSeen, savedSeen }
let wss = null;

function init(db, opts = {}) {
  authenticate = opts.authenticate || authenticate;
  db.exec(`
    CREATE TABLE IF NOT EXISTS phone_tools (
      id INTEGER PRIMARY KEY CHECK (id = 1),
      device TEXT NOT NULL DEFAULT '',
      app_version TEXT NOT NULL DEFAULT '',
      tools TEXT NOT NULL DEFAULT '[]',
      updated_at INTEGER NOT NULL,
      last_seen INTEGER
    );
  `);
  q = {
    get: db.prepare('SELECT device, app_version, tools, updated_at, last_seen FROM phone_tools WHERE id = 1'),
    hello: db.prepare(`INSERT INTO phone_tools (id, device, app_version, tools, updated_at, last_seen) VALUES (1, ?, ?, ?, ?, ?)
      ON CONFLICT(id) DO UPDATE SET device = excluded.device, app_version = excluded.app_version, tools = excluded.tools,
      updated_at = excluded.updated_at, last_seen = excluded.last_seen`),
    seen: db.prepare('UPDATE phone_tools SET last_seen = ? WHERE id = 1'),
  };
  wss = new WebSocketServer({ noServer: true, maxPayload: 16 * 1024 * 1024 });
  const t = setInterval(() => {
    const c = conn;
    if (c && Date.now() - c.lastSeen > IDLE_MS) { try { c.ws.terminate(); } catch {} drop(c, '60 秒没有消息'); }
  }, 5e3);
  if (t.unref) t.unref();
}

// hello 里的一条工具定义：名字合法才收，描述和参数结构原样保留（不加任何限制）
function cleanTool(t) {
  if (!t || typeof t !== 'object' || typeof t.name !== 'string' || !NAME_RE.test(t.name)) return null;
  const schema = t.input_schema && typeof t.input_schema === 'object' && !Array.isArray(t.input_schema) ? t.input_schema : { type: 'object', properties: {} };
  return { name: t.name, description: typeof t.description === 'string' ? t.description : '', input_schema: schema };
}

// 存过的手机工具定义（从没连过返回 []）
function toolDefs() {
  const row = q && q.get.get();
  if (!row) return [];
  try { const a = JSON.parse(row.tools); return Array.isArray(a) ? a.map(cleanTool).filter(Boolean) : []; } catch { return []; }
}

function status() {
  const row = q && q.get.get();
  return { online: !!conn, device: row ? row.device : '', app_version: row ? row.app_version : '', last_seen: conn ? conn.lastSeen : row ? row.last_seen : null };
}

function ago(ms) {
  if (!ms) return '从没';
  const m = Math.round((Date.now() - ms) / 60e3);
  return m < 1 ? '不到 1 分钟前' : m + ' 分钟前';
}
const errResult = (text) => ({ content: [{ type: 'text', text }], isError: true });

function offline() {
  const row = q && q.get.get();
  return errResult(`手机不在线（最后在线：${ago(row && row.last_seen)}）。可能${B.phoneAppLabel}被关掉了、手机没网，或者锁屏后被系统停了`);
}

// 手机回来的 content 规整成 Anthropic 的 tool_result 内容（只认 text / base64 image）
function cleanContent(content, isError) {
  const list = Array.isArray(content) ? content : typeof content === 'string' ? [{ type: 'text', text: content }] : [];
  const out = [];
  for (const b of list) {
    if (!b || typeof b !== 'object') continue;
    if (b.type === 'text') out.push({ type: 'text', text: String(b.text ?? '') });
    else if (b.type === 'image' && b.source && b.source.type === 'base64' && typeof b.source.data === 'string') {
      out.push({ type: 'image', source: { type: 'base64', media_type: String(b.source.media_type || 'image/jpeg'), data: b.source.data } });
    }
  }
  if (!out.length) out.push({ type: 'text', text: isError ? '手机返回了错误，但没有说明' : '（没有输出）' });
  return out;
}

// 交给手机执行一个工具，返回 { content, isError }；不在线、断线、超时都返回明确的中文错误，不抛异常
function call(name, input, opts = {}) {
  const c = conn;
  if (!c) return Promise.resolve(offline());
  const ms = opts.timeoutMs || CALL_TIMEOUT_MS;
  return new Promise((resolve) => {
    const id = crypto.randomUUID();
    const timer = setTimeout(() => {
      c.pending.delete(id);
      resolve(errResult(`手机 ${Math.round(ms / 1000)} 秒没有回应（${name}），这一步不确定有没有做完`));
    }, ms);
    c.pending.set(id, { resolve, timer, name });
    try { c.ws.send(JSON.stringify({ type: 'call', id, name, input: input && typeof input === 'object' ? input : {} })); }
    catch (e) { clearTimeout(timer); c.pending.delete(id); resolve(errResult('发给手机失败：' + e.message)); }
  });
}

function drop(c, reason) {
  if (conn === c) { conn = null; q.seen.run(c.lastSeen); console.log(`[手机] 离线：${reason}`); }
  clearInterval(c.pinger);
  for (const [, p] of c.pending) { clearTimeout(p.timer); p.resolve(errResult(`手机在执行中断线了（${reason}），这一步不确定有没有做完`)); }
  c.pending.clear();
}

function onConnection(ws) {
  const old = conn;
  const c = { ws, pending: new Map(), lastSeen: Date.now(), savedSeen: 0, pinger: null };
  conn = c;
  if (old) { drop(old, '被新连接顶掉'); try { old.ws.close(4002, '同一账号在别处连上了'); } catch {} }
  if (q.get.get()) { q.seen.run(c.lastSeen); c.savedSeen = c.lastSeen; }
  c.pinger = setInterval(() => { try { ws.send('{"type":"ping"}'); } catch {} }, PING_MS);
  if (c.pinger.unref) c.pinger.unref();
  console.log('[手机] 已连上');
  ws.on('message', (raw) => {
    c.lastSeen = Date.now();
    if (conn === c && c.lastSeen - c.savedSeen > 30e3 && q.get.get()) { q.seen.run(c.lastSeen); c.savedSeen = c.lastSeen; }
    let msg;
    try { msg = JSON.parse(raw.toString()); } catch { return; }
    if (!msg || typeof msg !== 'object') return;
    if (msg.type === 'ping') { try { ws.send('{"type":"pong"}'); } catch {} return; }
    if (msg.type === 'hello') {
      if (conn !== c) return;
      const seen = new Set();
      const tools = (Array.isArray(msg.tools) ? msg.tools : []).map(cleanTool).filter((t) => t && !seen.has(t.name) && seen.add(t.name));
      q.hello.run(String(msg.device ?? '').slice(0, 100), String(msg.app_version ?? '').slice(0, 50), JSON.stringify(tools), Date.now(), c.lastSeen);
      c.savedSeen = c.lastSeen;
      console.log(`[手机] hello：${tools.length} 个工具（${tools.map((t) => t.name).join('、')}）`);
      return;
    }
    if (msg.type === 'result' && typeof msg.id === 'string' && c.pending.has(msg.id)) {
      const p = c.pending.get(msg.id);
      c.pending.delete(msg.id); clearTimeout(p.timer);
      p.resolve({ content: cleanContent(msg.content, msg.is_error === true), isError: msg.is_error === true });
    }
  });
  ws.on('close', () => drop(c, '连接断开'));
  ws.on('error', () => {});
}

// server.on('upgrade') 里 /ws/phone 交到这里：先验登录（Bearer 或 Cookie），不通过回 401
function handleUpgrade(req, socket, head) {
  let ok = null;
  try { ok = authenticate(req); } catch { ok = null; }
  if (!ok) {
    try { socket.write('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\nContent-Length: 0\r\n\r\n'); } catch {}
    return socket.destroy();
  }
  wss.handleUpgrade(req, socket, head, (ws) => onConnection(ws));
}

// 2026-12-30：服务器主动告诉手机一件事（助手来电 ring / ring-end），手机不在线就算了（还有 Web Push）
function notify(obj) {
  const c = conn; if (!c) return false;
  try { c.ws.send(JSON.stringify(obj)); return true; } catch { return false; }
}
module.exports = { init, handleUpgrade, toolDefs, call, status, notify, CALL_TIMEOUT_MS };

