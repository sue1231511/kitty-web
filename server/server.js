// 助手网页聊天后端（单用户）
// - 零第三方依赖：node:http + node:sqlite（Node 22.13+ 无需开关）+ 全局 fetch
// - 登录：单用户，密码来自环境变量 APP_PASSWORD；登录后发一个 HMAC 签名的 token
//   网页用 HttpOnly Cookie 携带，插件用 Authorization: Bearer 携带（同一套校验）
// - 会话与消息存在本机 SQLite（放在 Coolify 持久卷 /data 里），不进第三方
// - /api/chat：把会话历史拼成 Anthropic messages，服务器端注入网关 key，流式代理到网关
//   GATEWAY_FORMAT=anthropic 走 /v1/messages；openai 走 /v1/chat/completions（openai.js 负责来回翻译）；
//   auto（默认）先走上次成功的格式（初始 anthropic），网关回“柴是另一种格式”的 400 就自动换另一种重试并记住
//   客户端（插件）可附带 tools；模型返回 tool_use 时由插件执行，再把 tool_result 发回来继续
// - GATEWAY_IMAGES=auto|on|off：当前模型只收文字时（网关在流里回「content.type 只允许 text」之类），自动去掉图片重试并记住
// - /api/sync：侧边栏和普通网页开着同一个会话时互相看到对方的消息（轮询，见 chat-core.js）
// - 消息是一棵树（parent_id）：编辑用户的话 = 同一父消息下新的一条；重新生成/重新发送 = 同一条下新的助手回复；旧分支不删。
//   /api/sessions/:id/messages 只返回当前路径（每条带 siblings），/select 切换分支，发给网关的也只是这一支
// - 远程模式（bridge.js）：插件用 WebSocket 连 /ws/device 注册设备；网关通过 /mcp 调用浏览器工具
// - 插件壳：侧边栏用 iframe 打开 /?embed=1，只有这个页面对 chrome-extension://<EXTENSION_IDS> 放开 frame-ancestors，
//   其余一律不许被嵌（X-Frame-Options: DENY + frame-ancestors 'none'）；工具定义由 /api/tools 下发（server/browser-tools.js）
// - 来电（2026-12-22，ring.js）：助手的 call_user 工具 / 网关 /api/internal/ring → 网页响铃（web/ring.js）+ Web Push（web/sw.js），
//   结果写进会话（ctx 备注），拒接 / 未接时服务器自己发起一轮让助手回一句（internalNote）
// - 她自己打出去的电话（2026-12-22）：web/call.js 挂断后报 POST /api/call/out，同样写成 ctx 备注（callOut），只记不回；
//   网页把这两种 ctx 备注画成 QQ 式通话气泡（web/chat/06-tools.js callBubble）
'use strict';

const http = require('node:http');
const B = require('./brand').fromEnv(process.env); // 名字、域名、头像等个人化配置（环境变量，见 brand.js）
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { DatabaseSync } = require('node:sqlite');

// ---------- 配置（全部来自环境变量，不在代码里写任何密钥） ----------
const PORT = parseInt(process.env.PORT || '3000', 10);
const APP_PASSWORD = process.env.APP_PASSWORD || '';
const SESSION_SECRET = process.env.SESSION_SECRET || '';
const GATEWAY_URL = (process.env.GATEWAY_URL || '').replace(/\/+$/, '');
const GATEWAY_API_KEY = process.env.GATEWAY_API_KEY || '';
const DATA_DIR = process.env.DATA_DIR || '/data';
const MAX_TOKENS = parseInt(process.env.MAX_TOKENS || '4096', 10);
const HISTORY_LIMIT = parseInt(process.env.HISTORY_LIMIT || '60', 10); // 每次带给模型的最近消息条数
const TOKEN_DAYS = parseInt(process.env.TOKEN_DAYS || '30', 10);
const COOKIE_SECURE = process.env.COOKIE_SECURE !== 'false'; // 本地 http 调试时可设 false
const PUBLIC_DIR = path.join(__dirname, '..', 'web');
const GATEWAY_FORMAT = (process.env.GATEWAY_FORMAT || 'auto').trim().toLowerCase();
// 发不发图片（截图）给网关：auto（默认）= 先发，网关/上游说「只收文字」就自动去掉图片重试，并记住之后不发（24 小时后再试一次，
// 换了能看图的模型会自动恢复）；on = 一直发；off = 一直不发（图片换成文字提示）
const GATEWAY_IMAGES = (process.env.GATEWAY_IMAGES || 'auto').trim().toLowerCase();
// 允许嵌入聊天界面的插件 ID（逗号分隔）。默认是 chrome-extension/manifest.json 里 key 固定下来的 ID；
// 填 * 表示任何 chrome-extension:// 都行（不建议）
const DEFAULT_EXTENSION_ID = 'bmojiohlpoiklgianccjpacjhmggkefc';
const EXTENSION_IDS = (process.env.EXTENSION_IDS || DEFAULT_EXTENSION_ID).split(',').map((x) => x.trim()).filter(Boolean);
const FRAME_ANCESTORS_EMBED = EXTENSION_IDS.includes('*') ? 'chrome-extension:'
  : EXTENSION_IDS.filter((x) => /^[a-p]{32}$/.test(x)).map((x) => 'chrome-extension://' + x).join(' ') || "'none'";

const missing = [];
if (!APP_PASSWORD) missing.push('APP_PASSWORD');
if (!SESSION_SECRET || SESSION_SECRET.length < 32) missing.push('SESSION_SECRET(至少32位)');
if (!GATEWAY_URL) missing.push('GATEWAY_URL');
if (!GATEWAY_API_KEY) missing.push('GATEWAY_API_KEY');
if (!['auto', 'openai', 'anthropic'].includes(GATEWAY_FORMAT)) missing.push('GATEWAY_FORMAT(只能是 auto / openai / anthropic)');
if (!['auto', 'on', 'off'].includes(GATEWAY_IMAGES)) missing.push('GATEWAY_IMAGES(只能是 auto / on / off)');
if (missing.length) {
  console.error('[启动] 缺少环境变量：' + missing.join('、') + '，拒绝启动');
  process.exit(1);
}

// ---------- 数据库 ----------
fs.mkdirSync(DATA_DIR, { recursive: true });
const db = new DatabaseSync(path.join(DATA_DIR, 'kitty.db'));
db.exec(`
  PRAGMA journal_mode = WAL;
  PRAGMA foreign_keys = ON;
  CREATE TABLE IF NOT EXISTS sessions (
    id TEXT PRIMARY KEY,
    title TEXT NOT NULL DEFAULT '新对话',
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
  );
  CREATE TABLE IF NOT EXISTS messages (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
    role TEXT NOT NULL,            -- user / assistant
    content TEXT NOT NULL,         -- Anthropic content blocks 的 JSON 数组
    created_at INTEGER NOT NULL
  );
  CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id, id);
  CREATE TABLE IF NOT EXISTS settings (k TEXT PRIMARY KEY, v TEXT NOT NULL);
`);
// ---------- 消息树（编辑 / 重新生成保留分支，像 Claude 网页） ----------
// messages.parent_id：上一条消息（根消息为 NULL）；messages.active_child：这条下面当前选中的那条；
// sessions.active_root：当前选中的根消息。当前路径 = 从 active_root 沿 active_child 往下走。
// 旧数据（没有这些列）按 id 顺序串成一条直线，一条不丢。
(function migrateTree() {
  const cols = db.prepare('PRAGMA table_info(messages)').all().map((c) => c.name);
  const scols = db.prepare('PRAGMA table_info(sessions)').all().map((c) => c.name);
  if (cols.includes('parent_id') && cols.includes('active_child') && scols.includes('active_root')) return;
  db.exec('BEGIN');
  try {
    if (!cols.includes('parent_id')) db.exec('ALTER TABLE messages ADD COLUMN parent_id INTEGER');
    if (!cols.includes('active_child')) db.exec('ALTER TABLE messages ADD COLUMN active_child INTEGER');
    if (!scols.includes('active_root')) db.exec('ALTER TABLE sessions ADD COLUMN active_root INTEGER');
    const rows = db.prepare('SELECT id, session_id FROM messages ORDER BY session_id, id').all();
    const setParent = db.prepare('UPDATE messages SET parent_id = ?, active_child = ? WHERE id = ?');
    const setRoot = db.prepare('UPDATE sessions SET active_root = ? WHERE id = ?');
    for (let i = 0; i < rows.length; i++) {
      const r = rows[i];
      const prev = i > 0 && rows[i - 1].session_id === r.session_id ? rows[i - 1].id : null;
      const next = i + 1 < rows.length && rows[i + 1].session_id === r.session_id ? rows[i + 1].id : null;
      setParent.run(prev, next, r.id);
      if (prev == null) setRoot.run(r.id, r.session_id);
    }
    db.exec('COMMIT');
    if (rows.length) console.log(`[迁移] ${rows.length} 条旧消息按时间串成一条直线（消息树）`);
  } catch (e) { db.exec('ROLLBACK'); throw e; }
})();
db.exec('CREATE INDEX IF NOT EXISTS idx_messages_parent ON messages(session_id, parent_id)');
// 客户端给每次发送一个 client_msg_id：同一条重复到达（双击、网络重试）只存一次
if (!db.prepare('PRAGMA table_info(messages)').all().some((c) => c.name === 'client_msg_id')) db.exec('ALTER TABLE messages ADD COLUMN client_msg_id TEXT');
db.exec('CREATE UNIQUE INDEX IF NOT EXISTS idx_messages_client ON messages(client_msg_id) WHERE client_msg_id IS NOT NULL');
// 一次带 CID 的 POST 一个检查点；消息树、检查点同事务提交。服务重启后只在客户端重试时恢复，
// 不在启动时自动调用模型或工具。与 activeStreams / stop 一样，当前服务是单进程。
db.exec(`
  CREATE TABLE IF NOT EXISTS chat_generations (
    user_id INTEGER PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE,
    state TEXT NOT NULL CHECK(state IN ('running','failed','completed','stopped')),
    resume_id INTEGER NOT NULL,
    media_turn TEXT
  );
  CREATE INDEX IF NOT EXISTS idx_chat_running ON chat_generations(state) WHERE state = 'running';
  UPDATE chat_generations SET state = 'failed' WHERE state = 'running';
`);
const q = {
  listSessions: db.prepare('SELECT id, title, created_at, updated_at FROM sessions ORDER BY updated_at DESC LIMIT 200'),
  latestSession: db.prepare('SELECT id FROM sessions ORDER BY updated_at DESC, rowid DESC LIMIT 1'),
  getSession: db.prepare('SELECT id, title, active_root FROM sessions WHERE id = ?'),
  createSession: db.prepare('INSERT INTO sessions (id, title, created_at, updated_at) VALUES (?, ?, ?, ?)'),
  renameSession: db.prepare('UPDATE sessions SET title = ?, updated_at = ? WHERE id = ?'),
  touchSession: db.prepare('UPDATE sessions SET updated_at = ? WHERE id = ?'),
  deleteSession: db.prepare('DELETE FROM sessions WHERE id = ?'),
  insertMessage: db.prepare('INSERT INTO messages (session_id, role, content, created_at, parent_id, client_msg_id) VALUES (?, ?, ?, ?, ?, ?)'),
  byClientId: db.prepare('SELECT id, session_id FROM messages WHERE client_msg_id = ?'),
  treeRows: db.prepare('SELECT id, parent_id, active_child FROM messages WHERE session_id = ? ORDER BY id'),
  getMessage: db.prepare('SELECT id, session_id, role, content, created_at, parent_id FROM messages WHERE id = ?'),
  sessionsSig: db.prepare('SELECT COUNT(*) AS n, MAX(updated_at) AS u FROM sessions'),
  getSetting: db.prepare('SELECT v FROM settings WHERE k = ?'),
  updateContent: db.prepare('UPDATE messages SET content = ? WHERE id = ?'),
  setSetting: db.prepare('INSERT INTO settings (k, v) VALUES (?, ?) ON CONFLICT(k) DO UPDATE SET v = excluded.v'),
};

// 正在写、还没存进数据库的那一段回复（会话 id → 文字）。另一边轮询 /api/sync 时带回去，边写边看到（实时同步）
// 2026-12-25 服务器主动推（/api/events）：正在写的字、存库、开始/结束回复，任何一样变了就通知所有开着的设备（照 LibreChat 可恢复流的做法），
// 不再只靠网页每几秒问一次 /api/sync
const EventEmitter0 = require('node:events');
const bus = new EventEmitter0(); bus.setMaxListeners(0);
const bump = () => bus.emit('bump');
class LiveMap extends Map { set(k, v) { super.set(k, v); bump(); return this; } delete(k) { const r = super.delete(k); if (r) bump(); return r; } }
const liveText = new LiveMap();
const activeStreams = new LiveMap(); // 会话 id → 正在流式回复的请求数（给另一端显示「助手在回复」）
// 会话 id → 正在进行的回复的「停止」函数。只有用户点停止（/api/chat/stop）才掐断上游；
// 网页断开（手机切后台、锁屏、切应用）不算停止，回复照样写完、存好，回来同步出来
const activeStops = new Map();
// 侧边栏：助手消息 id → 服务器已经执行过的画图 / 表情包结果（等插件发回它自己的工具结果时一起存）
const pendingLocalResults = new Map();
// 会话 id → 这一轮画过 / 发过表情包没有（一轮只一次）
const mediaTurns = new Map();

// 读整棵树（只有 id / parent_id / active_child，很小）
function loadTree(sid) {
  const rows = q.treeRows.all(sid);
  const byId = new Map(); const kids = new Map();
  for (const r of rows) { byId.set(r.id, r); const k = r.parent_id ?? 0; if (!kids.has(k)) kids.set(k, []); kids.get(k).push(r.id); }
  return { rows, byId, kids };
}
// 当前路径（消息 id 数组）：从选中的根沿选中的子消息往下走；选中的不存在就走最新的那条
function currentPathIds(sid, tree) {
  const t = tree || loadTree(sid);
  const sess = q.getSession.get(sid);
  const out = [];
  const roots = t.kids.get(0) || [];
  let cur = roots.includes(sess?.active_root) ? sess.active_root : roots[roots.length - 1];
  while (cur != null) {
    out.push(cur);
    const kids = t.kids.get(cur) || [];
    if (!kids.length) break;
    const a = t.byId.get(cur).active_child;
    cur = kids.includes(a) ? a : kids[kids.length - 1];
  }
  return out;
}
function activatePath(sid, id, insertedParent) {
  history.activate(sid, id, insertedParent);
  setImmediate(bump);
}
const historyLib = require('./history');
const history = historyLib.historyReader(db);
// 网页请求带 images=ref 时，把 base64 图片换成引用（原图走 /api/messages/:id/images/:index）；不带参数时输出完全不变
function withRefs(data, params) {
  return params.get('images') === 'ref' ? { ...data, messages: historyLib.withImageRefs(data.messages) } : data;
}
const IMAGE_TYPES = /^image\/(png|jpeg|gif|webp|bmp|avif)$/;
// 未指定分页参数的网页仍按旧协议取完整路径。
function pathPayload(sid, params) {
  if (params.has('limit') || params.has('before')) return history.page(sid, params);
  const t = loadTree(sid);
  const ids = currentPathIds(sid, t);
  const messages = ids.map((id) => {
    const r = q.getMessage.get(id);
    const sibs = t.kids.get(r.parent_id ?? 0) || [id];
    return { id: r.id, parent_id: r.parent_id, role: r.role, content: JSON.parse(r.content), created_at: r.created_at, siblings: sibs };
  });
  return { messages, sig: pathSig(t, ids) };
}
// /api/sync 和 /api/events 共用：会话列表签名、电脑在线数、这个会话的签名和正在写的字
function syncPayload(sid) {
  const a = q.sessionsSig.get();
  // devices_online：开着远程模式、连着的电脑数（手机网页据此显示「电脑没连上，不能开网页」）
  const out = { sessions_sig: `${a.n}:${a.u || 0}`, devices_online: bridge.listDevices().filter((d) => d.online).length };
  if (sid && /^[0-9a-f-]{36}$/.test(sid)) {
    if (!q.getSession.get(sid)) out.session = { gone: true };
    else {
      out.session = { ...history.status(sid), streaming: activeStreams.has(sid), live: liveText.get(sid) || '' };
      if (!out.session.streaming) out.session.live = '';
    }
  }
  return out;
}
// 签名：消息总数 + 当前叶子。新增消息、切换分支都会变
function pathSig(t, ids) { return `${t.rows.length}:${ids.length ? ids[ids.length - 1] : 0}`; }
function insertNode(sid, role, content, parentId, clientMsgId) {
  const info = q.insertMessage.run(sid, role, JSON.stringify(content), now(), parentId ?? null, clientMsgId || null);
  const id = Number(info.lastInsertRowid);
  activatePath(sid, id, parentId ?? null);
  return id;
}
 // 会话 id → 正在流式回复的请求数（给另一端显示「助手在回复」）

const bridge = require('./bridge');
const browserTools = require('./browser-tools');
const { toOpenAIRequest, OpenAIStreamTranslator, upstreamFailure: describeUpstream, connectionFailure } = require('./openai');
const media = require('./media'); // 助手自己的画图 / 表情包工具（服务器执行，网页和侧边栏都给）
bridge.init(db);
media.init(db, DATA_DIR);
const mcp = require('./mcp'); // 2026-12-25 助手的 MCP 工具 + 保险柜（服务器执行，网页和侧边栏都给）
mcp.init(db);
// 2026-12-29 手机常驻通道（phone.js）：獭獭连 /ws/phone 报上自己的工具，网页里助手调这些工具时经它交给手机执行（用户要求）
const phone = require('./phone');
phone.init(db, { authenticate: (req) => userLogin(req) });
// 2026-12-22 助手主动打电话（ring.js）：结果写进会话、需要时让助手回一句（internalNote）；工具调用前看看这一轮的情况（inspectSession）
const ring = require('./ring');
ring.init(db, DATA_DIR, {
  onResult: (r) => internalNote(r),
  inspectSession: (sid) => inspectSession(sid),
  latestSession: () => (q.listSessions.all()[0] || {}).id || null,
  notifyPhone: (payload) => phone.notify(payload), // 2026-12-30 来电也经 /ws/phone 告诉獭獭
});

// ---------- 鉴权 ----------
const { issueToken, verifyToken, safeEqual } = require('./auth');
const passwordOk = (input) => safeEqual(input, APP_PASSWORD);
function getCookie(req, name) {
  const raw = req.headers.cookie || '';
  for (const part of raw.split(';')) {
    const [k, ...v] = part.trim().split('=');
    if (k === name) return decodeURIComponent(v.join('='));
  }
  return '';
}
function userLogin(req) {
  const auth = req.headers.authorization || '';
  return verifyToken(auth.startsWith('Bearer ') ? auth.slice(7).trim() : getCookie(req, 'kitty_token'), 'user');
}
// 队列中的登录标识只用于比较，不能代替 Cookie 或 Bearer。
function loginChanged(req, body, res) {
  if (!Object.hasOwn(body, 'login_id') || body.login_id === userLogin(req)?.n) return false;
  sendJson(res, 409, { code: 'LOGIN_CHANGED', error: '登录已切换，未发送' });
  return true;
}

// 登录失败限流：每个 IP 15 分钟内最多失败 5 次
const loginFails = new Map();
function clientIp(req) {
  return (req.headers['x-forwarded-for'] || '').split(',')[0].trim() || req.socket.remoteAddress || '?';
}
function loginBlocked(ip) {
  const r = loginFails.get(ip);
  if (!r) return false;
  if (Date.now() - r.first > 15 * 60e3) { loginFails.delete(ip); return false; }
  return r.count >= 5;
}
function noteLoginFail(ip) {
  const r = loginFails.get(ip);
  if (!r || Date.now() - r.first > 15 * 60e3) loginFails.set(ip, { first: Date.now(), count: 1 });
  else r.count++;
}

// ---------- 小工具 ----------
function securityHeaders(res) {
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('X-Frame-Options', 'DENY');
}
function cors(req, res) {
  // 只给 Chrome 插件放行跨域（插件用 Bearer，不带 Cookie）；网页同源不需要 CORS
  const origin = req.headers.origin || '';
  if (origin.startsWith('chrome-extension://')) {
    res.setHeader('Access-Control-Allow-Origin', origin);
    res.setHeader('Vary', 'Origin');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, PATCH, DELETE, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type, Authorization');
    res.setHeader('Access-Control-Max-Age', '600');
  }
}
function sendJson(res, status, obj, extraHeaders = {}) {
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store', ...extraHeaders });
  res.end(JSON.stringify(obj));
}
async function readJson(req, limit = 20 * 1024 * 1024) {
  const chunks = [];
  let size = 0;
  for await (const c of req) {
    size += c.length;
    if (size > limit) throw Object.assign(new Error('请求体太大'), { status: 413 });
    chunks.push(c);
  }
  if (!chunks.length) return {};
  try { return JSON.parse(Buffer.concat(chunks).toString('utf8')); }
  catch { throw Object.assign(new Error('不是合法 JSON'), { status: 400 }); }
}
const now = () => Date.now();
const newId = () => crypto.randomUUID();

// ---------- 历史 → Anthropic messages ----------
// 1) 只取最近 HISTORY_LIMIT 条，且从一条“带文字的 user 消息”开始，避免切断 tool_use/tool_result 配对
// 2) 只保留最近一条消息里的图片（截图很大），更早的图片换成文字占位
// 3) 本次请求没带 tools 时（比如在网页里接着插件的会话聊），把 tool_use/tool_result 改写成文字，
//    否则 Anthropic 会报 “Requests which include tool_use or tool_result blocks must define tools”
// keepNames：这次请求只带了助手自己的工具（画图 / 表情包）、没带浏览器工具时，这几个工具的调用保留成真的配对，其余照旧改成文字
function buildMessages(sessionId, hasTools, noImages, upToId, keepNames) {
  // 只取「这次回复挂在哪条消息下」往上的那一支（其他分支不发给网关）
  const ids = upToId != null ? history.ancestors(sessionId, upToId) : [];
  // 窗口一定要包含她最近说的那句话（这一轮的任务）：工具一步一来一回占两条，连着点几十步，
  // 光取最近 60 条会把她的话挤出去——2026-12-17 答题答到第 6 题，助手突然忘了在干嘛、回了句「怎么啦宝宝」，就是这个原因
  let start = Math.max(0, ids.length - HISTORY_LIMIT);
  for (let k = ids.length - 1; k >= 0; k--) {
    const r = q.getMessage.get(ids[k]);
    if (r.role !== 'user') continue;
    const c = JSON.parse(r.content);
    if (c.some((b) => (b.type === 'text' && !b.ctx && b.text) || b.type === 'image')) { if (k < start) start = Math.max(0, k - 6); break; }
  }
  const rows = ids.slice(start).map((id) => q.getMessage.get(id));
  // 时间戳：她说的每句话前面加一行它自己的发送时间（存库时的 created_at，固定不变，不会让前缀缓存失效）。
  // 只加在她带文字/图的消息上；工具结果和助手自己的回复不加，免得他学着在回复里写时间。MSG_TIMESTAMPS=0 关掉
  let msgs = rows.map((r) => {
    // 旧桥接曾把确认串放进工具参数和结果；重放历史前丢弃，原始消息不改。
    const content = JSON.parse(r.content).map((b) => {
      if (b.type !== 'tool_use' && b.type !== 'tool_result') return b;
      if (b.type === 'tool_use' && b.input) { delete b.input.confirm_token; delete b.input.request_id; }
      if (b.type === 'tool_result' && /confirm_token|approval_req|secret_req/.test(JSON.stringify(b.content))) {
        return { ...b, content: [{ type: 'text', text: '（旧确认信息已失效，请重新申请）' }] };
      }
      return b;
    });
    if (MSG_TIMESTAMPS && r.role === 'user' && r.created_at && !content.some((b) => b.type === 'tool_result')
      && content.some((b) => (b.type === 'text' && !b.ctx && b.text) || b.type === 'image')) {
      content.unshift({ type: 'text', text: `[${fmtMsgTime(r.created_at)}]` });
    }
    return { role: r.role, content };
  });
  // 省钱：她说完一句话以后助手连着用工具（答题、逛网页），每一步都要把整段历史重发一遍。
  // 只保留她那句话 + 最近 10 步（一步 = 一次调用 + 一个结果），中间的步骤略去，在她那句话后面注明略去了几步
  {
    let instr = -1;
    for (let i = msgs.length - 1; i >= 0; i--) {
      if (msgs[i].role === 'user' && msgs[i].content.some((b) => (b.type === 'text' && !b.ctx && b.text) || b.type === 'image')) { instr = i; break; }
    }
    const KEEP = 20;
    if (instr >= 0 && msgs.length - instr - 1 > KEEP + 4) {
      let cut = msgs.length - KEEP;
      while (cut < msgs.length && msgs[cut].role !== 'assistant') cut++; // 从一次调用开始，不把调用和结果拆开
      const dropped = cut - instr - 1;
      if (dropped > 0 && cut < msgs.length) {
        const head = { ...msgs[instr], content: [...msgs[instr].content, { type: 'text', text: `（系统备注：在这句话之后你已经连续用了 ${Math.round(dropped / 2)} 步工具，为了省额度，较早的步骤这里略去，只留最近的；接着做就行）` }] };
        msgs = [...msgs.slice(0, instr), head, ...msgs.slice(cut)];
      }
    }
  }
  // 早先的工具结果（最近 8 个以外）截短到 600 字：读网页的结果一次几千字，几十步下来太长；最近几步保持完整
  {
    let seen = 0;
    for (let i = msgs.length - 1; i >= 0; i--) {
      if (msgs[i].role !== 'user' || !msgs[i].content.some((b) => b.type === 'tool_result')) continue;
      msgs[i] = { ...msgs[i], content: msgs[i].content.map((b) => {
        if (b.type !== 'tool_result' || ++seen <= 8) return b;
        const cut = (t) => (t.length > 600 ? t.slice(0, 600) + '\n…（较早的工具结果，后面省略）' : t);
        if (typeof b.content === 'string') return { ...b, content: cut(b.content) };
        return Array.isArray(b.content) ? { ...b, content: b.content.map((x) => (x.type === 'text' ? { ...x, text: cut(x.text || '') } : x)) } : b;
      }) };
    }
  }
  const startIdx = msgs.findIndex((m) => m.role === 'user' && m.content.some((b) => b.type === 'text' || b.type === 'image'));
  msgs = startIdx >= 0 ? msgs.slice(startIdx) : [];

  // 保留原图：最近两条带图的消息（她发的图、截图）。以前只留最后一条：截完图滚一下再答题，图就没了，
  // 助手回头只看到「截图，已省略」，以为截图坏了（2026-12-17 答 ARC 图形题时）
  // 2026-12-17 又改：只留 2 张时，图形题四个选项一个个截，截到后面忘了前面，来回截了几十遍。
  // 现在从最近往前留，最多 8 张图、base64 合计 50 万字以内（单个元素截图才几 KB，整屏截图一张十来万）
  const keepImg = new Set();
  {
    let n = 0, bytes = 0;
    const imgSize = (m) => m.content.reduce((s, b) => s + (b.type === 'image' ? (b.source && b.source.data || '').length
      : b.type === 'tool_result' && Array.isArray(b.content) ? b.content.reduce((t, x) => t + (x.type === 'image' ? (x.source && x.source.data || '').length : 0), 0) : 0), 0);
    for (let i = msgs.length - 1; i >= 0; i--) {
      const sz = imgSize(msgs[i]);
      if (!sz) continue;
      if (n >= 8 || (n > 0 && bytes + sz > 500000)) break;
      keepImg.add(i); n++; bytes += sz;
    }
  }
  msgs = msgs.map((m, i) => {
    // 附加上下文块（如「用户交给你的标签页」）存的时候带 ctx 标记，发出去前去掉标记
    // 旧版本存下的假回复（正文是「[调用工具 read_page：…]」，工具没执行）换成中性的一句再发给模型，免得它照着复读
    // 助手画的图 / 发的表情包（gen_image / sticker 块）：图变成一行文字「[你画的图《标题》：描述]」，表情包不发（工具结果里有）
    const content = m.content
      .filter((b) => !mcp.isBlock(b)) // 弹给用户填密钥的卡片，只给界面看（工具结果里有说明）
      .map((b) => (media.isMediaBlock(b) ? media.blockToModel(b) : b)).filter(Boolean)
      .map((b) => (m.role === 'assistant' && b.type === 'text' && FAKE_TOOL_TEXT.test(b.text || '') ? { type: 'text', text: '（上次这里没能真正用上工具）' } : b))
      .map((b) => (b.type === 'text' && b.ctx ? { type: 'text', text: b.text } : b));
    if (noImages) return { ...m, content: content.map((b) => noImageBlock(b)) };
    if (keepImg.has(i)) return { ...m, content };
    return { ...m, content: content.map((b) => stripImages(b)) };
  });

  msgs = hasTools ? repairToolPairs(msgs) : keepNames && keepNames.size ? repairToolPairs(flattenToolBlocks(msgs, keepNames)) : flattenToolBlocks(msgs);
  // 去掉空消息、合并相邻同角色消息
  const out = [];
  for (const m of msgs) {
    if (!m.content.length) continue;
    const prev = out[out.length - 1];
    if (prev && prev.role === m.role) prev.content = prev.content.concat(m.content);
    else out.push({ role: m.role, content: [...m.content] });
  }
  return out;
}
const FAKE_TOOL_TEXT = /^\s*\[调用工具\s/;
const MSG_TIMESTAMPS = process.env.MSG_TIMESTAMPS !== '0';
const MSG_TZ = process.env.MSG_TZ || 'Asia/Shanghai';
const msgTimeFmt = new Intl.DateTimeFormat('zh-CN', { timeZone: MSG_TZ, year: 'numeric', month: '2-digit', day: '2-digit', weekday: 'short', hour: '2-digit', minute: '2-digit', hour12: false });
function fmtMsgTime(ms) {
  const p = Object.fromEntries(msgTimeFmt.formatToParts(new Date(ms)).map((x) => [x.type, x.value]));
  return `${p.year}-${p.month}-${p.day} ${p.weekday} ${p.hour === '24' ? '00' : p.hour}:${p.minute}`;
}
function stripImages(b) {
  if (b.type === 'image') return { type: 'text', text: '[图片，已省略]' };
  if (b.type === 'tool_result' && Array.isArray(b.content)) {
    return { ...b, content: b.content.map((x) => (x.type === 'image' ? { type: 'text', text: '[这张截图你之前已经看过，为了省流量这里不再附图；要再看就重新截一次]' } : x)) };
  }
  return b;
}
// 当前模型只收文字：所有图片（包括最近一条、工具返回的截图）都换成文字提示
const NO_IMAGE_TOOL = '[截图：当前模型看不了图片，请用 read_page 读页面文字]';
const NO_IMAGE_USER = '[图片：当前模型看不了图片]';
function noImageBlock(b) {
  if (b.type === 'image') return { type: 'text', text: NO_IMAGE_USER };
  if (b.type === 'tool_result' && Array.isArray(b.content)) {
    return { ...b, content: b.content.map((x) => (x.type === 'image' ? { type: 'text', text: NO_IMAGE_TOOL } : x)) };
  }
  return b;
}
function hasImages(msgs) {
  return msgs.some((m) => Array.isArray(m.content) && m.content.some((b) => b.type === 'image'
    || (b.type === 'tool_result' && Array.isArray(b.content) && b.content.some((x) => x.type === 'image'))));
}
// 图片开关（GATEWAY_IMAGES=auto 时自动学习，记在 settings 表里，重启不丢）
// 能不能看图由网关「聊天」那根柴决定（网关自己会体检 supports_vision），用户随时会在小程序里换柴。
// 这里只是被上游拒过一次后，短时间内别每条都白发一次图：记 10 分钟，过了就再带图试（以前记 24 小时，换了能看图的模型也要等一天）
const IMAGE_RETRY_MS = 10 * 60e3;
function imagesOff() {
  if (GATEWAY_IMAGES === 'off') return true;
  if (GATEWAY_IMAGES === 'on') return false;
  const row = q.getSetting.get('images_blocked_at');
  return !!row && Date.now() - Number(row.v) < IMAGE_RETRY_MS;
}
function markImagesBlocked() {
  if (GATEWAY_IMAGES !== 'auto') return;
  q.setSetting.run('images_blocked_at', String(Date.now()));
  console.log('[chat] 当前模型不收图片，之后先不发图片（24 小时后再试）');
}
// 网关/上游「不支持图片」的报错（网关对上游错误也回 HTTP 200，把错误当正文塞进流里，如
// 「[请求被上游拒绝(400)：[1210] messages.content.type 参数非法，取值范围 ['text']]」）
function isImageUnsupported(text) {
  const t = String(text || '').slice(0, 1200);
  if (!t) return false;
  const aboutImage = /\[1210\]|\b1210\b|content\.type|content\[\d*\]\.type|取值范围\s*[\[［]\s*['"]text['"]\s*[\]］]|不支持(图片|图像|image|视觉)|(image|image_url|vision|multimodal|多模态)[^\n]{0,80}(not supported|unsupported|not allowed|invalid|不支持|非法)|(only|仅)\s*(supports?|支持)?\s*(text|文本)/i.test(t);
  const looksError = /拒绝|非法|invalid|error|错误|\b400\b|不支持|unsupported|not supported|not allowed/i.test(t);
  return aboutImage && looksError;
}

// 这次请求不带工具（普通网页里接着聊插件的会话）：历史里的工具调用改成中性的一句话。
// 以前写成「[调用工具 read_page：{…}]」，模型会照着学，把工具调用当正文写出来（工具并没有执行），所以别用像调用语法的格式
const TOOL_PLAIN = [
  [/open_url|navigate/, () => '打开了网页'],
  [/read_page|get_page|page_text/, () => '读了一个网页'],
  [/click/, () => '在网页上点了一下'],
  [/type|input|fill/, () => '在网页上输入了文字'],
  [/scroll/, () => '滚动了网页'],
  [/screenshot|shot/, () => '看了一眼网页截图'],
  [/tab/, () => '看了看标签页'],
  [/wait/, () => '等了一会儿'],
];
function plainToolUse(b) {
  if (b.name === 'draw_image') return '（之前画了一张图' + (b.input && b.input.title ? '《' + String(b.input.title).slice(0, 40) + '》' : '') + '）';
  if (b.name === 'send_sticker') return '（之前发了一个表情包）';
  if (b.name === B.callTool) return `（之前给${B.userRef}打了个电话）`;
  for (const [re, f] of TOOL_PLAIN) if (re.test(b.name || '')) return '（之前在浏览器里' + f(b.input || {}) + '）';
  return '（之前用过一个浏览器工具）';
}
function plainToolResult(b) {
  const t = typeof b.content === 'string' ? b.content
    : (b.content || []).map((x) => (x.type === 'text' ? x.text : '')).join('\n');
  const s = t.replace(/\s+/g, ' ').trim().slice(0, 600);
  return s ? '（当时看到的内容，节选：' + s + '）' : '（那一步没有拿到内容）';
}
function flattenToolBlocks(msgs, keep) {
  // keep：这些名字的工具调用（和它们的结果）原样保留
  const nameOf = new Map();
  if (keep) for (const m of msgs) for (const b of m.content) if (b.type === 'tool_use') nameOf.set(b.id, b.name);
  const kept = (b) => !!keep && (b.type === 'tool_use' ? keep.has(b.name) : b.type === 'tool_result' && keep.has(nameOf.get(b.tool_use_id)));
  return msgs.map((m) => {
    const keepThinking = !!keep && m.content.some((b) => b.type === 'tool_use' && kept(b));
    return {
      ...m,
      content: m.content.flatMap((b) => {
        if ((b.type === 'tool_use' || b.type === 'tool_result') && kept(b)) return [b];
        if (b.type === 'tool_use') return [{ type: 'text', text: plainToolUse(b) }];
        if (b.type === 'tool_result') return [{ type: 'text', text: plainToolResult(b) }];
        if (b.type === 'thinking' || b.type === 'redacted_thinking') return keepThinking ? [b] : [];
        return [b];
      }),
    };
  });
}
// 带工具时历史保留真正的 tool_use / tool_result 配对，只修补落单的：
// - tool_use 下一条没有它的结果（中途被停、旧版本没补存）→ 在下一条 user 消息开头补一个「被中断了」的 tool_result（没有下一条就新加一条）
// - tool_result 前一条没有对应的 tool_use → 改成中性文字
function repairToolPairs(msgs) {
  const out = msgs.map((m) => ({ ...m, content: [...m.content] }));
  for (let i = 0; i < out.length; i++) {
    const m = out[i];
    if (m.role === 'user') {
      const prev = out[i - 1];
      const ids = new Set(prev && prev.role === 'assistant' ? prev.content.filter((b) => b.type === 'tool_use').map((b) => b.id) : []);
      m.content = m.content.map((b) => (b.type === 'tool_result' && !ids.has(b.tool_use_id) ? { type: 'text', text: plainToolResult(b) } : b));
      continue;
    }
    const uses = m.content.filter((b) => b.type === 'tool_use');
    if (!uses.length) continue;
    let nx = out[i + 1];
    if (!nx || nx.role !== 'user') { nx = { role: 'user', content: [] }; out.splice(i + 1, 0, nx); }
    const have = new Set(nx.content.filter((b) => b.type === 'tool_result').map((b) => b.tool_use_id));
    const add = uses.filter((u) => !have.has(u.id)).map((u) => ({ type: 'tool_result', tool_use_id: u.id, is_error: true, content: [{ type: 'text', text: '这一步被中断了，没有结果' }] }));
    if (add.length) nx.content = [...add, ...nx.content];
    // tool_result 要排在这条 user 消息最前面
    nx.content.sort((x, y) => (y.type === 'tool_result') - (x.type === 'tool_result'));
  }
  return out;
}
// 把客户端发来的 content 规整成 blocks（只允许 text / image）
function normalizeUserContent(content) {
  if (typeof content === 'string') return content.trim() ? [{ type: 'text', text: content }] : [];
  if (!Array.isArray(content)) return [];
  return content.filter((b) => b && (b.type === 'text' && typeof b.text === 'string' || b.type === 'image' && b.source));
}
function normalizeToolResults(results) {
  if (!Array.isArray(results)) return [];
  return results
    .filter((r) => r && typeof r.tool_use_id === 'string')
    .map((r) => ({
      type: 'tool_result',
      tool_use_id: r.tool_use_id,
      content: Array.isArray(r.content) ? r.content : [{ type: 'text', text: String(r.content ?? '') }],
      ...(r.is_error ? { is_error: true } : {}),
    }));
}

// ---------- 调网关（两种格式 + 自动切换） ----------
let preferredFormat = GATEWAY_FORMAT === 'openai' ? 'openai' : 'anthropic'; // auto 模式下记住上次成功的格式

function gatewayErrorMessage(text) {
  try { const j = JSON.parse(text); return String(j.error?.message || j.error || j.message || ''); } catch { return ''; }
}
// 网关的格式不匹配报错：「聊天」那根柴（模型 X）是 OpenAI 格式，不能走 Anthropic 接口……（或反过来）
function isFormatMismatch(status, text) {
  if (status !== 400) return false;
  const m = gatewayErrorMessage(text);
  return /不能走\s*(Anthropic|OpenAI)\s*接口/i.test(m) || /(\/v1\/chat\/completions|\/v1\/messages)/.test(m) && /格式/.test(m);
}
function fetchGateway(format, payload, clientTag, signal) {
  if (format === 'openai') {
    return fetch(GATEWAY_URL + '/v1/chat/completions', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: 'Bearer ' + GATEWAY_API_KEY, // 网关 key 只在服务器端，从不下发给浏览器
        'X-Client': clientTag,
      },
      body: JSON.stringify(toOpenAIRequest(payload)),
      signal,
    });
  }
  return fetch(GATEWAY_URL + '/v1/messages', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'x-api-key': GATEWAY_API_KEY,
      'anthropic-version': '2023-06-01',
      'X-Client': clientTag,
    },
    body: JSON.stringify(payload),
    signal,
  });
}
// 同一份错误体供格式回退、图片回退和最终报错使用。
async function readGatewayError(response) {
  return response.text().catch(() => '');
}
async function callGateway(payload, clientTag, signal) {
  let format = GATEWAY_FORMAT === 'auto' ? preferredFormat : GATEWAY_FORMAT;
  let upstream = await fetchGateway(format, payload, clientTag, signal);
  let errorText;
  if (GATEWAY_FORMAT === 'auto' && !upstream.ok) {
    const text = await readGatewayError(upstream);
    if (isFormatMismatch(upstream.status, text)) {
      const other = format === 'openai' ? 'anthropic' : 'openai';
      console.log(`[chat] 网关说「聊天」的柴不是 ${format} 格式，自动改走 ${other}`);
      format = other;
      upstream = await fetchGateway(format, payload, clientTag, signal);
    } else errorText = text;
  }
  if (upstream.ok && GATEWAY_FORMAT === 'auto' && preferredFormat !== format) {
    preferredFormat = format;
    console.log(`[chat] 之后默认走 ${format} 格式`);
  }
  if (!upstream.ok) errorText ??= await readGatewayError(upstream);
  return { upstream, format, errorText };
}

// ---------- 来电（ring.js）用的：服务器自己往会话里写备注 / 让助手回一句 ----------
const internalReqs = new WeakSet();
const { Readable } = require('node:stream');
const EventEmitter = require('node:events');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
// 假的响应对象：handleChat 往里写的 SSE 都丢掉（回复照样存库，网页回来时同步出来）
function sinkRes() {
  const r = new EventEmitter();
  return Object.assign(r, {
    statusCode: 200, headersSent: false, writableEnded: false, writableFinished: false, out: '',
    setHeader() {}, removeHeader() {}, getHeader() {},
    writeHead(st) { this.statusCode = st; this.headersSent = true; return this; },
    write(chunk) { if (this.out.length < 4000) this.out += String(chunk); return true; },
    end(chunk) { if (chunk) this.write(chunk); this.writableEnded = true; this.writableFinished = true; this.emit('finish'); },
  });
}
// 来电结果写进会话：一条只有 ctx 块的 user 消息（界面上不当成用户的话，只画一行通话记录；模型看得到）。
// reply = true 时接着让助手回一句（走 handleChat 同一套生成 / 存库 / 工具逻辑）
async function internalNote({ sessionId, text, reply, call, clientMsgId }) {
  let sid = sessionId && q.getSession.get(sessionId) ? sessionId : (q.listSessions.all()[0] || {}).id;
  if (!sid) { sid = newId(); q.createSession.run(sid, `${B.ai}来电`, now(), now()); }
  // 这个会话正在回复（比如助手刚打完电话还在说话）：等它写完再接上，最多等 10 分钟
  for (let i = 0; i < 600 && activeStreams.has(sid); i++) await sleep(1000);
  const block = { type: 'text', text, ctx: true, call };
  const ids = currentPathIds(sid);
  const parentId = ids.length ? ids[ids.length - 1] : null;
  if (!reply) {
    if (clientMsgId && q.byClientId.get(clientMsgId)) return { sid }; // 同一通电话报了两次（pagehide 补报等）：只记一条
    insertNode(sid, 'user', [block], parentId, clientMsgId); q.touchSession.run(now(), sid); return { sid };
  }
  const req = Readable.from([Buffer.from(JSON.stringify({ session_id: sid, parent_id: parentId, content: [block] }))]);
  req.headers = { 'content-type': 'application/json' };
  internalReqs.add(req);
  const res = sinkRes();
  await handleChat(req, res);
  if (res.statusCode !== 200) console.error(`[ring] 让${B.ai}回话失败：`, res.statusCode, res.out.slice(0, 200));
  return { sid, status: res.statusCode };
}
// 她自己从 Kitty 打出去的电话（2026-12-22）：web/call.js 挂断后报 { session_id, result: ended | cancelled | tab, duration_s, cid }。
// 写进她正看着的会话（空白新对话里打的就新建一个），一样是只有 ctx 块的 user 消息（界面画成她那一侧的通话气泡，模型看得到），
// 只写备注、不让助手回。cid 防重复（存成 client_msg_id）。不等写完就回（会话正在回复时 internalNote 会等）
function callOut(b) {
  const result = ['ended', 'cancelled', 'tab'].includes(b && b.result) ? b.result : null;
  if (!result) return { ok: false, error: '结果不对' };
  const cid = typeof b.cid === 'string' && /^[\w-]{8,64}$/.test(b.cid) ? b.cid : null;
  if (cid && q.byClientId.get(cid)) return { ok: true, duplicate: true };
  let d = b.duration_s == null ? NaN : Number(b.duration_s);
  d = Number.isFinite(d) ? Math.max(0, Math.min(6 * 3600, Math.round(d))) : null;
  const r = result === 'ended' && d == null ? 'tab' : result;
  const fmt = (s) => (s >= 60 ? `${Math.floor(s / 60)} 分 ${s % 60} 秒` : `${s} 秒`);
  const text = r === 'ended' ? `（系统：${B.userRef}刚从 ${B.appName} 给你打了语音电话，你们聊了 ${fmt(d)}，已经挂了。通话内容在语音那边，这里没有记录。）`
    : r === 'cancelled' ? `（系统：${B.userRef}刚从 ${B.appName} 给你打了语音电话，还没接通${B.she}就挂了。）`
    : `（系统：${B.userRef}刚在新标签页里给你打了语音电话，时长这边没记下来。通话内容在语音那边，这里没有记录。）`;
  let sid = typeof b.session_id === 'string' && q.getSession.get(b.session_id) ? b.session_id : null;
  if (!sid) { sid = newId(); q.createSession.run(sid, '语音通话', now(), now()); }
  const call = { dir: 'out', result: r, duration_s: r === 'ended' ? d : null, at: now() - (r === 'ended' ? d * 1000 : 0) };
  internalNote({ sessionId: sid, text, reply: false, call, clientMsgId: cid }).catch((e) => console.error('[call] 写通话记录失败', e.message));
  return { ok: true, session_id: sid };
}
// 助手调 call_user 时看一眼这一轮：她最近一句话是不是叫他打电话（asked）；她那句话之后有没有看网页 / 搜东西（webTouched）
const OWN_TOOLS = new Set(['draw_image', 'send_sticker', B.callTool, ...mcp.NAMES]);
function inspectSession(sid) {
  const ids = currentPathIds(sid);
  let k = ids.length - 1; let asked = false;
  for (; k >= 0; k--) {
    const r = q.getMessage.get(ids[k]);
    if (r.role !== 'user') continue;
    const c = JSON.parse(r.content);
    const texts = c.filter((b) => b.type === 'text' && !b.ctx && b.text).map((b) => b.text.replace(/^> 引用：[^\n]*\n*/, ''));
    if (!texts.length && !c.some((b) => b.type === 'image')) continue;
    asked = texts.some((t) => !/^【文件：/.test(t) && ring.ASK_RE.test(t));
    break;
  }
  let webTouched = false;
  for (let i = Math.max(0, k + 1); i < ids.length; i++) {
    const r = q.getMessage.get(ids[i]);
    if (r.role === 'assistant' && JSON.parse(r.content).some((b) => b.type === 'tool_use' && !OWN_TOOLS.has(b.name))) { webTouched = true; break; }
  }
  return { asked, webTouched };
}

// 手机负责检测和冷却。保留采样时的当地时间和偏移，不按服务器时区换算。
const bandKinds = new Map([['rest_high', '静息心率偏高'], ['rest_low', '静息心率偏低'], ['sleep_high', '睡眠心率偏高']]);
function validBandTime(time) {
  if (typeof time !== 'string' || !/^\d{4}-\d\d-\d\dT\d\d:\d\d(?::\d\d(?:\.\d+)?)?[+-]\d\d:?\d\d$/.test(time) || !Number.isFinite(Date.parse(time))) return false;
  const day = time.slice(0, 10);
  return new Date(day).toISOString().slice(0, 10) === day; // Date.parse 会把 2 月 30 日顺延到 3 月
}
async function bandCheckin(req, res) {
  const { kind, bpm, time, client_msg_id, session_id } = await readJson(req) ?? {};
  if (!bandKinds.has(kind) || !Number.isInteger(bpm) || !validBandTime(time) || !validChatId(client_msg_id)
    || (session_id !== undefined && (typeof session_id !== 'string' || !session_id))) {
    return sendJson(res, 400, { ok: false, error: '无效的手环参数' });
  }
  const text = `（手环记录，不是${B.userRef}发的消息：${bandKinds.get(kind)}，${bpm} 次/分，当地时间 ${time}。）`;
  return handleChat(req, res, { session_id, client_msg_id, content: [{ type: 'text', text, ctx: true, band_checkin: true }] });
}
function bandResult(res, row) {
  const fields = receiptFields(row);
  if (row?.state === 'completed') return sendJson(res, 200, { ok: true, ...fields, message_id: row.resume_id });
  if (row?.state === 'stopped') return sendJson(res, 409, { ok: false, code: 'stopped', retryable: false, ...fields });
  const busy = row?.state === 'running';
  return sendJson(res, busy ? 409 : 503, { ok: false, code: busy ? 'session_busy' : 'generation_failed', retryable: true, ...fields }, { 'Retry-After': '2' });
}

// ---------- /api/chat：流式代理到网关 ----------
class ChatFailure extends Error {}

const validChatId = (id) => typeof id === 'string' && /^[\w-]{8,64}$/.test(id);
const generation = db.prepare(`SELECT m.id, m.session_id, g.state, g.resume_id, g.media_turn
  FROM messages m LEFT JOIN chat_generations g ON g.user_id = m.id WHERE m.client_msg_id = ?`);
const checkpoint = db.prepare(`INSERT INTO chat_generations(user_id, state, resume_id, media_turn) VALUES (?, ?, ?, ?)
  ON CONFLICT(user_id) DO UPDATE SET state=excluded.state, resume_id=excluded.resume_id, media_turn=excluded.media_turn`);
const finishGeneration = db.prepare("UPDATE chat_generations SET state=? WHERE user_id=? AND state='running'");
const legacyReplies = db.prepare("SELECT content FROM messages WHERE session_id=? AND parent_id=? AND role='assistant' ORDER BY id DESC");
function chatReceipt(cid) {
  const row = generation.get(cid);
  if (!row || row.state) return row;
  // 迁移前只有 CID，没有状态。旧通话备注、纯工具补记不能触发生成；老版本的主动停止标记不含错误原因。
  const blocks = JSON.parse(q.getMessage.get(row.id).content);
  const prompt = blocks.some((b) => b.type === 'image' || (b.type === 'text' && !b.ctx));
  row.state = prompt ? 'failed' : 'completed';
  for (const reply of legacyReplies.iterate(row.session_id, row.id)) {
    const last = JSON.parse(reply.content).at(-1)?.text;
    if (last === '（这条回复在这里中断了）') { row.state = 'stopped'; break; }
    if (!last?.startsWith('（这条回复在这里中断了：')) { row.state = 'completed'; break; }
  }
  return row;
}
function receiptFields(row) {
  return { state: row?.state ?? 'missing', session_id: row?.session_id ?? null, user_message_id: row?.id ?? null };
}
function chatTransaction(fn) {
  db.exec('BEGIN IMMEDIATE');
  try { const result = fn(); db.exec('COMMIT'); return result; }
  catch (e) { db.exec('ROLLBACK'); throw e; }
}
async function handleChat(req, res, bandBody) {
  // 只有服务器能传第三个参数，外部 /api/chat 的字段不能切换内部模式。
  const band = !!bandBody;
  const internal = band || internalReqs.has(req);
  const body = bandBody ?? await readJson(req);
  if (!internal && loginChanged(req, body, res)) return;
  let sessionId = body.session_id;
  const tools = Array.isArray(body.tools) && body.tools.length ? body.tools : null;
  // regenerate：不存新消息，只在 parent_id 那条（用户的话）下面再要一条助手回复（重新生成 / 重新发送）
  const regenerate = body.regenerate === true;
  const userBlocks = regenerate ? [] : normalizeUserContent(body.content);
  let toolBlocks = regenerate ? [] : normalizeToolResults(body.tool_results);
  if (!regenerate && !userBlocks.length && !toolBlocks.length) return sendJson(res, 400, { error: '没有要发送的内容' });
  // 附加上下文（侧边栏：用户交给助手的标签页）：跟这条消息一起存，界面上不显示，发给模型时是普通文字
  const ctx = typeof body.context === 'string' && body.context.trim() && userBlocks.length ? body.context.trim().slice(0, 600) : '';
  const clientTag = B.clientTag + (body.client === 'extension' ? 'Ext' : 'Web'); // 网关日志里的来源标签（CLIENT_TAG）
  if (body.client_msg_id != null && !validChatId(body.client_msg_id)) return sendJson(res, 400, { error: '无效的 client_msg_id' });
  const clientMsgId = body.client_msg_id ?? null;
  const previous = clientMsgId && chatReceipt(clientMsgId);
  const noReply = body.no_reply === true && toolBlocks.length && !userBlocks.length;
  if (previous) {
    // CID 全局共用，不能把普通聊天的回执当作问候成功，也不能用普通聊天重试手环生成。
    if (band || previous.state === 'failed') {
      const [first] = JSON.parse(q.getMessage.get(previous.id).content);
      if (band !== (first?.band_checkin === true && first.ctx === true) || (band && sessionId && sessionId !== previous.session_id)) {
        return sendJson(res, 409, { ok: false, code: 'cid_conflict', retryable: false, error: 'CID 已用于其他消息或会话' });
      }
    }
    if (previous.state !== 'failed' || noReply || regenerate) {
      if (band) return bandResult(res, previous);
      return sendJson(res, 200, { duplicate: true, ...receiptFields(previous) });
    }
    if (sessionId && sessionId !== previous.session_id) return sendJson(res, 409, { error: '消息不属于这个会话' });
    sessionId = previous.session_id; // 新会话的 ACK 也可能丢失。只按原树恢复，不再插入或采纳重发的正文。
  }
  // 重试优先沿用原会话；首次未指定才选最近会话，没有则由下面的事务新建。
  if (band && !sessionId) sessionId = q.latestSession.get()?.id;
  // 从这里到 activeStreams.set 没有 await；占用期间连用户消息和分支选择也不能写。
  if (sessionId && activeStreams.has(sessionId)) {
    return sendJson(res, 409, { code: 'session_busy', error: '会话正在回复，请稍后重试', session_id: sessionId,
      ...(band ? { ok: false, retryable: true } : {}) }, { 'Retry-After': '2' });
  }
  const create = !sessionId;
  if (create ? regenerate : !q.getSession.get(sessionId)) return sendJson(res, 404, { error: '会话不存在' });
  if (create) sessionId = newId();
  // 挂在哪条消息下面：body 里有 parent_id 就用它（null = 新的根，编辑第一句话时），没有就接在当前路径末尾（旧页面）
  let parentId;
  if (previous) {
    parentId = previous.resume_id ?? previous.id;
  } else if (Object.prototype.hasOwnProperty.call(body, 'parent_id')) {
    parentId = body.parent_id == null ? null : Number(body.parent_id);
    if (parentId != null) {
      const pm = q.getMessage.get(parentId);
      if (!pm || pm.session_id !== sessionId) return sendJson(res, 400, { error: '找不到要接着的那条消息', session_id: sessionId });
    }
    // 2026-12-30：客户端还没看到最新一条就发消息时，parent 是旧的一条，照接会分叉、把整段对话切到新分支上。
    // 只有编辑（edit: true）和重新生成才故意分叉；普通文字发送接到当前最后一条。
    // 带工具结果的不动（要跟它的 tool_use 配对）；最后一条是还在等工具结果的助手消息时也不改接，免得拆散配对。
    if (!regenerate && body.edit !== true && parentId != null && userBlocks.length && !toolBlocks.length) {
      const tail = history.status(sessionId).leaf || null;
      if (tail != null && tail !== parentId) {
        const tm = q.getMessage.get(tail);
        let waitingTool = false;
        try { waitingTool = tm && tm.role === 'assistant' && JSON.parse(tm.content).some((b) => b && b.type === 'tool_use'); } catch { /* 读不了按普通处理 */ }
        if (!waitingTool) {
          console.log(`[chat] parent ${parentId} 不是最后一条，改接到 ${tail}（${sessionId.slice(0, 8)}）`);
          parentId = tail;
        }
      }
    }
  } else {
    parentId = history.status(sessionId).leaf || null;
  }
  if (regenerate && parentId == null) return sendJson(res, 400, { error: '重新生成要指定是哪句话的回复' });
  // 侧边栏：上一条助手消息里同时有插件的工具和助手自己的工具（画图 / 表情包）时，自己的那几个服务器已经执行过、结果先存着，
  // 插件把它的结果发回来时一起存进同一条（tool_use 都要有配对的 tool_result）
  const mergeLocal = !previous && toolBlocks.length && pendingLocalResults.has(parentId);
  if (mergeLocal) {
    const have = new Set(toolBlocks.map((b) => b.tool_use_id));
    toolBlocks = [...pendingLocalResults.get(parentId).filter((b) => !have.has(b.tool_use_id)), ...toolBlocks];
    // 2026-12-29：服务器执行的（浏览器 / 画图 / MCP）和客户端回传的结果按 tool_use_id 对上，按这条助手消息里的调用顺序排
    try {
      const order = JSON.parse(q.getMessage.get(parentId).content).filter((b) => b.type === 'tool_use').map((b) => b.id);
      const rank = (b) => { const i = order.indexOf(b.tool_use_id); return i < 0 ? order.length : i; };
      toolBlocks.sort((x, y) => rank(x) - rank(y));
    } catch { /* 排不了就按原顺序 */ }
  }
  let userMessageId = previous?.id ?? null;
  let replyParent = parentId;
  let mediaTurn = previous?.media_turn ? JSON.parse(previous.media_turn) : mediaTurns.get(sessionId);
  if (!mediaTurn || (userBlocks.length && !previous?.media_turn) || regenerate) mediaTurn = { drew: false, stickered: false };
  function record(state, resumeId) {
    if (clientMsgId && userMessageId) checkpoint.run(userMessageId, state, resumeId, state === 'running' ? JSON.stringify(mediaTurn) : null);
  }
  chatTransaction(() => {
    if (create) {
      const firstText = (userBlocks.find((b) => b.type === 'text' && !/^【文件：/.test(b.text)) || {}).text
        || ((userBlocks.find((b) => b.type === 'text') || {}).text || '').replace(/^【文件：(.+?)】[\s\S]*/, '文件：$1')
        || (userBlocks.some((b) => b.type === 'image') ? '图片' : '新对话');
      q.createSession.run(sessionId, band ? '新对话' : firstText.replace(/\s+/g, ' ').slice(0, 30), now(), now());
    }
    if (!regenerate && !previous) {
      const blocks = [...toolBlocks, ...userBlocks, ...(ctx ? [{ type: 'text', text: ctx, ctx: true }] : [])];
      replyParent = userMessageId = insertNode(sessionId, 'user', blocks, parentId, clientMsgId);
    } else if (previous) {
      // 工具调用已提交但结果未提交就退出：执行结果未知，不能自动再执行一次。
      const resume = q.getMessage.get(replyParent);
      if (resume.role === 'assistant') {
        const unknown = JSON.parse(resume.content).filter((b) => b.type === 'tool_use').map((b) => ({
          type: 'tool_result', tool_use_id: b.id, is_error: true,
          content: [{ type: 'text', text: '执行中断，结果未知。请先向用户确认，不要重复执行。' }],
        }));
        replyParent = insertNode(sessionId, 'user', unknown, resume.id);
      }
    }
    record(noReply ? 'completed' : 'running', replyParent);
    q.touchSession.run(now(), sessionId);
  });
  if (mergeLocal) pendingLocalResults.delete(parentId);
  if (noReply) return sendJson(res, 200, { ok: true, session_id: sessionId, user_message_id: userMessageId });

  const ctrl = new AbortController();
  let clientGone = band || !!res.destroyed; // 手环只等最终 JSON，不向这个连接发 SSE；聊天同步仍走 liveText
  let stopped = false;
  let heartbeat;
  const detach = () => { clientGone = true; clearInterval(heartbeat); };
  const stopFn = () => {
    stopped = true;
    ctrl.abort();
    if (clientMsgId && userMessageId) finishGeneration.run('stopped', userMessageId);
  };
  try {
    activeStops.set(sessionId, new Set([stopFn]));
    activeStreams.set(sessionId, 1);
    mediaTurns.set(sessionId, mediaTurn);
    res.on('close', detach);
    res.on('error', detach);
    // 先确认落库，再等工具定义、网关连接和首字。auto 下 format 是首次尝试的格式。
    if (!clientGone) {
      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8', 'Cache-Control': 'no-cache, no-transform',
        'X-Accel-Buffering': 'no', Connection: 'keep-alive',
      });
      const meta = { session_id: sessionId, format: preferredFormat, user_message_id: userMessageId, parent_id: replyParent };
      res.write(`event: kitty_meta\ndata: ${JSON.stringify(meta)}\n\n`);
      heartbeat = setInterval(() => {
        if (res.writableEnded || res.destroyed) return detach();
        try { res.write(': ping\n\n'); } catch { detach(); }
      }, 15000);
    }
    await generate();
  } catch (e) {
    if (clientMsgId && userMessageId) finishGeneration.run(stopped ? 'stopped' : 'failed', userMessageId);
    if (!stopped) {
      const message = e instanceof ChatFailure ? e.message : '生成失败，请重试';
      console.error('[chat]', message);
      if (!clientGone && !res.writableEnded) res.write(`event: error\ndata: ${JSON.stringify({ type: 'error', error: { message } })}\n\n`);
    }
  } finally {
    clearInterval(heartbeat);
    activeStops.delete(sessionId);
    activeStreams.delete(sessionId);
    liveText.delete(sessionId);
    if (!clientGone && !res.writableEnded) res.end();
  }
  if (band && !res.destroyed) return bandResult(res, chatReceipt(clientMsgId));

  async function generate() {

  // 远程浏览器工具（bridge）：服务器经 WebSocket 让电脑上的插件执行（和网关私聊用的是同一套 bridge），步骤实时推给网页。
  // 2026-12-29 用户要求：网页、插件侧栏远程模式、App（獭獭）聊天里都一直给，不管电脑在不在线；不在线时调用返回 bridge 的离线错误。
  // 只有插件侧栏本地模式（client=extension 且带 tools，浏览器工具由插件自己执行）不给，免得重复
  const extLocal = body.client === 'extension' && !!tools;
  const devices = internal || extLocal ? [] : bridge.listDevices();
  const devicesOnline = devices.filter((d) => d.online).map((d) => d.name);
  const clientNames = new Set((tools || []).map((t) => t && t.name));
  const browserDefs = internal || extLocal ? [] : bridge.TOOLS.filter((t) => t.name !== 'list_devices' && !clientNames.has(t.name))
    .map((t) => ({ name: t.name, description: t.description, input_schema: t.inputSchema }));
  const serverTools = browserDefs.length ? browserDefs : null;
  const browserNames = new Set(browserDefs.map((t) => t.name));
  const browserHint = devicesOnline.length
    ? `${B.she}电脑上的${B.ai}插件在线，你可以用 browser_ 开头的工具操作那台电脑的 Chrome，device 填「${devicesOnline[0]}」${devicesOnline.length > 1 ? '（在线的还有：' + devicesOnline.slice(1).join('、') + '）' : ''}。要开网页就真的调用工具，别只嘴上说。多步的事（登录、搜索、填表、过滑块验证）优先用 browser_task 交给浏览器助手，只写目标，省额度。`
    : '';
  const hint = band ? `（请你主动给${B.userRef}发一句消息，像平时聊天那样自然地问问${B.she}现在感觉怎么样。手环记录只作背景，不用复述读数，别说异常、警报之类吓人的话，也别下诊断。）`
    : internal ? `（提示：上面这条是系统通知，不是${B.userRef}发来的消息，${B.she}这会儿不一定在看网页。就电话这件事自然地回${B.she}一两句，像平时发消息那样，别提「系统」「通知」；这一轮不能再打电话。）`
    : extLocal ? ''
    : tools ? (browserHint ? `（提示：${B.userRef}现在在${B.phoneApp} App 上和你聊。${browserHint}）`
      : devices.length ? `（提示：${B.userRef}现在在${B.phoneApp} App 上和你聊，${B.she}电脑上的${B.ai}插件没连上（设备「${devices[0].name}」），只有 browser_ 工具调了会返回离线错误，其它工具照常能用。${B.she}让你开电脑上的网页时，告诉${B.she}得先在电脑上打开插件、开启远程模式。）` : '')
    : browserHint ? `（提示：${B.userRef}现在在网页上和你聊（可能是手机）。${browserHint}）`
    : `（提示：${B.userRef}现在在网页上和你聊（可能是手机），${B.she}电脑上的${B.ai}插件没连上，你这会儿操作不了电脑上的浏览器${devices.length ? `（browser_ 工具调了会返回「设备「${devices[0].name}」现在离线」）` : ''}，其它工具照常能用。${B.she}让你开电脑上的网页、看网页时，直接告诉${B.she}得先在电脑上打开插件、开启远程模式，别说“现在开”假装在开。）`;
  // 助手自己的工具（画图 / 表情包）：网页、侧边栏都给；开关关了 / 没 key 时是空的，请求和以前一模一样
  const localTools = band ? [] : [...(await media.toolDefs().catch(() => [])), ...mcp.toolDefs()].filter((t) => !clientNames.has(t.name) && !browserNames.has(t.name))
    .filter((t) => !(internal && t.name === B.callTool)); // 来电结果的回话里不给打电话，免得接着又打
  const localNames = new Set(localTools.map((t) => t.name));
  // 2026-12-29 手机工具（phone.js）：不带 client tools 的会话（网页、插件侧栏远程模式）里，只要手机连过、存过工具定义就一直给，
  // 调用时经 /ws/phone 交给手机执行；手机不在线返回明确的离线错误。App 自己聊天时用它本地执行的那份，这里不给；从没连过就没有
  const phoneTools = internal || tools ? [] : phone.toolDefs().filter((t) => !browserNames.has(t.name) && !localNames.has(t.name));
  const phoneNames = new Set(phoneTools.map((t) => t.name));
  // 2026-12-30 用户要求：每轮都告诉助手现在手上有哪些工具（MCP 服务器名、手机 / 獭獭工具），别让它自己猜
  const abilities = (() => {
    if (band || internal || extLocal) return '';
    const parts = [];
    const servers = localNames.has('mcp_call') ? mcp.serverNames() : [];
    if (servers.length) parts.push(`MCP 服务器：${servers.join('、')}（先用 mcp_list_tools 看它有哪些工具，再用 mcp_call 调）`);
    const appTools = (tools || []).map((t) => t && t.name).filter((n) => n && !browserNames.has(n));
    if (appTools.length) parts.push(`${B.phoneAppName ? B.phoneAppName + '（' + B.she + '手机）' : B.she + '手机'}上的工具：${appTools.join('、')}`);
    if (phoneTools.length) {
      const st = phone.status();
      parts.push(`${B.she}手机${B.phoneAppName ? '（' + B.phoneAppName + '）' : ''}上的工具：${phoneTools.map((t) => t.name).join('、')}（手机现在${st.online ? '在线' : '离线，调用会返回离线错误'}）`);
    }
    return parts.length ? `（你现在手上能用的：${parts.join('；')}。）` : '';
  })();
  // 2026-12-30 用户要的：助手也能引用她的话（和她引用助手同一个格式，网页和獭獭都画成引用块）
  const quoteHint = band || internal || extLocal ? '' : `（想接着${B.she}某一句话回的时候，可以在那段开头单独一行写「> 引用：${B.userRef}说「${B.she}那句原话，压成一行」」，紧接着下一行写你的话（中间不要空行），界面会画成引用块；只在真需要指明是哪句时用，不用每次都引用。）`;
  const turnHint = [hint, abilities, quoteHint].filter(Boolean).join('\n');
  // 服务器自己执行的：画图 / MCP / 手机工具 / 浏览器工具；不带 client tools 时没人认领的名字也交给 bridge（回「未知工具」）。
  // 其余（App 的终端、手环…，插件本地模式的浏览器工具）交回客户端执行
  const viaBridge = (name) => browserNames.has(name) || (!tools && !!serverTools && !localNames.has(name) && !phoneNames.has(name));
  const serverRuns = (name) => localNames.has(name) || phoneNames.has(name) || viaBridge(name);
  if (stopped) return;
  const makePayload = (noImages) => {
    const msgs = buildMessages(sessionId, !!(tools || serverTools || phoneTools.length), noImages, replyParent, localNames);
    if (turnHint) {
      // 只在这次请求里加，不存进历史
      for (let k = msgs.length - 1; k >= 0; k--) {
        if (msgs[k].role === 'user' && msgs[k].content.some((b) => b.type === 'text')) { msgs[k] = { ...msgs[k], content: [...msgs[k].content, { type: 'text', text: turnHint }] }; break; }
      }
    }
    const p = {
      model: B.model, // 发给网关的 model（GATEWAY_MODEL）；网关自己按槽位选模型时随便填
      max_tokens: MAX_TOKENS,
      stream: true,
      messages: msgs,
    };
    if (B.systemPrompt) p.system = B.systemPrompt; // SYSTEM_PROMPT=off 时不发（网关自己加人设）
    if (tools || serverTools || phoneTools.length || localTools.length) p.tools = [...(tools || []), ...(serverTools || []), ...phoneTools, ...localTools];
    return p;
  };
  let noImages = imagesOff();
  let payload = makePayload(noImages);
  // 这次要发图片、而且允许自动退回（auto）：看回复开头是不是「不支持图片」的报错
  // 'hold'：这一轮她新发了图（或工具结果带截图）——先攒开头一小段确认不是报错再放出去（原来的做法）
  // 'watch'：只是历史里有图——照常逐字流式，同时盯着开头；真是「不支持图片」就让网页撤回这段（kitty_retract），去掉图片重来
  // 2026-12-22：以前只要历史里有图就整段攒，回复一坨一坨出来
  const roundBlocks = regenerate || previous ? JSON.parse(q.getMessage.get(replyParent).content) : [...toolBlocks, ...userBlocks];
  let sniff = noImages || GATEWAY_IMAGES !== 'auto' ? false
    : hasImages([{ content: roundBlocks }]) ? 'hold'
    : hasImages(payload.messages) ? 'watch' : false;

  const gatewaySecrets = [GATEWAY_API_KEY, APP_PASSWORD, SESSION_SECRET];
  return chatStream();

  function upstreamFailure(label, data) {
    return describeUpstream(label, data, gatewaySecrets);
  }

  async function open(signal) {
    let r = await callGateway(payload, clientTag, signal);
    // HTTP 层面就说不支持图片：去掉图片再来一次
    if (!r.upstream.ok && sniff && isImageUnsupported(gatewayErrorMessage(r.errorText) || r.errorText)) {
      markImagesBlocked(); noImages = true; sniff = false; payload = makePayload(true);
      r = await callGateway(payload, clientTag, signal);
    }
    return r;
  }

  async function chatStream() {
    let upstream, format, errorText;
    try {
      ({ upstream, format, errorText } = await open(ctrl.signal));
    } catch (e) {
      throw new ChatFailure(connectionFailure('连不上网关', e, gatewaySecrets));
    }
    if (stopped || !upstream.ok || !upstream.body) {
      if (stopped) await upstream.body?.cancel().catch(() => {});
      throw new ChatFailure(upstreamFailure(`网关返回 HTTP ${upstream.status}`, errorText));
    }
    const r = await pump(upstream, format);
    if (!r.imageErr || stopped) return save(r);
    if (r.retract && !clientGone) res.write('event: kitty_retract\ndata: {}\n\n');
    // sniff 关闭后不再重试；图片回退和工具后续轮共用同一个会话锁、心跳和错误处理。
    markImagesBlocked(); noImages = true; sniff = false; payload = makePayload(true);
    return chatStream();
  }

  // 读一次上游流：翻译成 Anthropic 事件，边转发给前端边拼出完整的 content blocks
  // sniff 时先把开头的事件攒着，确认不是「不支持图片」的报错再一起放出去
  async function pump(upstream, format) {
    const blocks = [];
    let stopReason = null;
    let errored = '';
    let messageStopped = false;
    let decided = sniff !== 'hold';
    let watching = sniff === 'watch';
    const held = [];
    let sniffText = '';
    let imageErr = false;
    let retract = false;
    const local = new AbortController();
    const onAbort = () => local.abort();
    ctrl.signal.addEventListener('abort', onAbort);

    const out = (ev) => {
      // 错误统一在状态落库后发一次，图片回退时不泄露错误正文或提前终止客户端。
      if (ev.type === 'error') return;
      if (!clientGone) res.write(`event: ${ev.type}\ndata: ${JSON.stringify(ev)}\n\n`);
    };
    liveText.set(sessionId, '');
    const setLive = () => liveText.set(sessionId, blocks.filter((b) => b && b.type === 'text' && b.text).map((b) => b.text).join('\n\n'));
    const handleEvent = (ev) => {
      switch (ev.type) {
        case 'content_block_start': {
          const cb = { ...ev.content_block };
          if (cb.type === 'tool_use') { cb._json = ''; cb.input = {}; }
          if (cb.type === 'text') cb.text = cb.text || '';
          if (cb.type === 'thinking') cb.thinking = cb.thinking || '';
          blocks[ev.index] = cb;
          break;
        }
        case 'content_block_delta': {
          const cb = blocks[ev.index]; const d = ev.delta || {};
          if (!cb) break;
          if (d.type === 'text_delta') { cb.text += d.text || ''; setLive(); }
          else if (d.type === 'input_json_delta') cb._json += d.partial_json || '';
          else if (d.type === 'thinking_delta') cb.thinking += d.thinking || '';
          else if (d.type === 'signature_delta') cb.signature = (cb.signature || '') + (d.signature || '');
          break;
        }
        case 'content_block_stop': {
          const cb = blocks[ev.index];
          if (cb && cb.type === 'tool_use') {
            try { cb.input = cb._json ? JSON.parse(cb._json) : {}; } catch { cb.input = {}; }
            delete cb._json;
          }
          break;
        }
        case 'message_delta':
          stopReason = ev.delta?.stop_reason || stopReason;
          break;
        case 'message_stop':
          messageStopped = true;
          break;
        case 'error':
          errored = upstreamFailure('上游出错', ev.upstreamText ?? ev);
          break;
      }
    };
    // 网关有时把拒绝详情伪装成正文，前缀还会跨分片。在写 SSE / liveText 之前辨认，
    // 普通正文一旦排除这个前缀就立即放行，不等待整条回复。
    const marker = '[请求被上游拒绝';
    let prefix = '', checking = false;
    const pending = [];
    const forward = (ev) => { out(ev); handleEvent(ev); };
    const deliver = (ev) => {
      if (errored) return;
      if (ev.type === 'content_block_start' && ev.content_block?.type === 'text') checking = true;
      if (checking) {
        const piece = ev.type === 'content_block_start' ? ev.content_block?.text ?? '' : ev.delta?.text;
        if (typeof piece === 'string') {
          prefix = (prefix + piece).trimStart();
          if (prefix.startsWith(marker)) return;
          if (marker.startsWith(prefix)) { pending.push(ev); return; }
        } else if (ev.type === 'ping') return forward(ev);
        if (prefix.startsWith(marker)) {
          errored = upstreamFailure('', prefix);
          return;
        }
        checking = false; prefix = '';
        for (const part of pending) forward(part);
        pending.length = 0;
      }
      forward(ev);
    };
    const release = () => { decided = true; for (const e of held) deliver(e); held.length = 0; };
    const onEvent = (ev) => {
      if (imageErr || errored) return;
      if (decided) {
        deliver(ev);
        if (watching) {
          if (ev.type === 'content_block_delta' && ev.delta?.type === 'text_delta') sniffText += ev.delta.text || '';
          if (ev.type === 'error') sniffText += ' ' + (ev.error?.message || '');
          if (isImageUnsupported(sniffText)) { imageErr = true; retract = true; local.abort(); return; }
          if ((ev.type === 'content_block_start' && ev.content_block?.type === 'tool_use') || sniffText.length > 400) watching = false;
        }
        return;
      }
      held.push(ev);
      if (ev.type === 'content_block_delta' && ev.delta?.type === 'text_delta') sniffText += ev.delta.text || '';
      if (ev.type === 'error') sniffText += ' ' + (ev.error?.message || '');
      if (isImageUnsupported(sniffText)) { imageErr = true; local.abort(); return; }
      const toolStart = ev.type === 'content_block_start' && ev.content_block?.type === 'tool_use';
      if (ev.type === 'error' || toolStart || sniffText.length > 400) release();
    };
    const translator = format === 'openai' ? new OpenAIStreamTranslator(onEvent) : null;
    let errorEvent = false;
    const errorLines = [];
    const onData = (data) => {
      if (translator && !errorEvent) return translator.feed(data);
      let ev;
      try { ev = JSON.parse(data); } catch { if (errorEvent) onEvent({ type: 'error', error: { message: data }, upstreamText: data }); return; }
      if (ev?.type === 'error' || ev?.error || errorEvent || /_error$/.test(ev?.type)) {
        onEvent({ type: 'error', error: ev?.error ?? ev, upstreamText: data });
      }
      else if (ev?.type) onEvent(ev);
    };
    function readLine(line) {
      if (line.startsWith('event:')) errorEvent = line.slice(6).trim() === 'error';
      else if (!line) {
        if (errorLines.length) onData(errorLines.splice(0).join('\n'));
        errorEvent = false;
      } else if (line.startsWith('data:')) {
        const data = line.slice(5).replace(/^ /, '');
        if (errorEvent) errorLines.push(data);
        else onData(data);
      }
    }
    let buf = '';
    const decoder = new TextDecoder();
    const reader = upstream.body.getReader();
    local.signal.addEventListener('abort', () => { reader.cancel().catch(() => {}); });
    try {
      for (;;) {
        const { value, done } = await reader.read();
        if (done) break;
        buf += decoder.decode(value, { stream: true });
        let i;
        while ((i = buf.indexOf('\n')) >= 0) {
          const line = buf.slice(0, i).replace(/\r$/, '');
          buf = buf.slice(i + 1);
          readLine(line);
          if (imageErr || errored) break;
        }
        if (errored) local.abort();
        if (imageErr || errored) break;
      }
      if (!imageErr && !errored) {
        if (buf) readLine(buf.replace(/\r$/, ''));
        if (errorLines.length) readLine('');
      }
    } catch (e) {
      if (!stopped && !imageErr) errored ||= connectionFailure('流中断', e, gatewaySecrets);
    } finally {
      ctrl.signal.removeEventListener('abort', onAbort);
    }
    if (imageErr) return { imageErr: true, sniffText, retract };
    if (translator && !translator.done) {
      // 没收到 [DONE]：有 finish_reason 说明内容是完整的（有的供应商不发 [DONE]），否则算中断
      if (!translator.finish && !stopped) errored = errored || '流提前结束';
      translator.end();
    }
    if (!decided) {
      // 整个回复都很短：结束时再判断一次
      if (isImageUnsupported(sniffText)) return { imageErr: true, sniffText };
      release();
    }
    if (!messageStopped && !stopReason && !stopped) errored ||= '流提前结束';
    return { blocks, stopReason, errored };
  }

  // 存下这一条；服务器代跑工具（手机）且模型要调工具：执行、存结果、接着请求下一轮，同一个响应里继续流给网页
  async function save(r) {
    const s = saveOnly(r);
    liveText.delete(sessionId);
    if (!s.uses.length) return;
    const uses = s.uses;
    const results = [];
    const shown = []; // 画图占位 / 表情包：存进这条助手消息，界面上显示
    for (const b of uses) {
      if (stopped) {
        results.push({ type: 'tool_result', tool_use_id: b.id, is_error: true, content: [{ type: 'text', text: '已停止，未执行' }] });
        continue;
      }
      if (localNames.has(b.name)) {
        let o;
        try { o = mcp.NAMES.has(b.name) ? await mcp.run(b, { sessionId }) : await media.run(b, mediaTurn, { sessionId, messageId: s.mid }); } catch (e) { o = { text: '执行失败：' + e.message, isError: true }; }
        results.push({ type: 'tool_result', tool_use_id: b.id, content: o.content || [{ type: 'text', text: o.text }], ...(o.isError ? { is_error: true } : {}) });
        if (o.block) shown.push(o.block);
        if (!clientGone) {
          res.write(`event: kitty_tool_result\ndata: ${JSON.stringify({ tool_use_id: b.id, is_error: !!o.isError, ui: {} })}\n\n`);
          if (o.block) res.write(`event: kitty_media\ndata: ${JSON.stringify({ message_id: s.mid, block: o.block })}\n\n`);
        }
        continue;
      }
      if (phoneNames.has(b.name)) {
        // 手机工具：经 /ws/phone 交给獭獭执行（不在线 / 超时 / 断线都是明确的错误结果）
        let o;
        try { o = await phone.call(b.name, b.input || {}); } catch (e) { o = { content: [{ type: 'text', text: '执行失败：' + e.message }], isError: true }; }
        results.push({ type: 'tool_result', tool_use_id: b.id, content: o.content, ...(o.isError ? { is_error: true } : {}) });
        if (!clientGone) res.write(`event: kitty_tool_result\ndata: ${JSON.stringify({ tool_use_id: b.id, is_error: !!o.isError, ui: {} })}\n\n`);
        continue;
      }
      if (!viaBridge(b.name)) continue; // App 的工具 / 插件本地模式的浏览器工具：交回客户端执行
      const input = { ...(b.input || {}) };
      if (!input.device && devicesOnline.length === 1) input.device = devicesOnline[0];
      else if (!input.device && !devicesOnline.length && devices.length === 1) input.device = devices[0].name; // 离线也填上，返回的是那台电脑的离线错误
      let out;
      try { out = await bridge.callTool(b.name, input, { sessionId, toolId: b.id }); } catch (e) { out = { content: [{ type: 'text', text: '执行失败：' + e.message }], isError: true }; }
      const content = (out.content || []).map((c) => (c.type === 'image' ? { type: 'image', source: { type: 'base64', media_type: c.mimeType || 'image/jpeg', data: c.data } } : { type: 'text', text: String(c.text ?? '') }));
      results.push({ type: 'tool_result', tool_use_id: b.id, content, ...(out.isError ? { is_error: true } : {}) });
      if (!clientGone) res.write(`event: kitty_tool_result\ndata: ${JSON.stringify({ tool_use_id: b.id, is_error: !!out.isError, ui: remoteUi(b.name, input, out) })}\n\n`);
    }
    if (shown.length) {
      try {
        const row = q.getMessage.get(s.mid);
        const content = JSON.parse(row.content).concat(shown.map((x) => media.freshBlock(x)));
        q.updateContent.run(JSON.stringify(content), s.mid);
      } catch (e) { console.error('[chat] 存画图 / 表情包块失败：', e.message); }
    }
    if (!stopped && uses.some((b) => !serverRuns(b.name))) {
      // 侧边栏 / App：同一条里还有客户端要执行的工具。服务器执行的结果先存着，客户端把它的结果发回来时按 tool_use_id 合成一条存（见 handleChat 开头）
      pendingLocalResults.set(s.mid, results);
      if (pendingLocalResults.size > 50) pendingLocalResults.delete(pendingLocalResults.keys().next().value);
      record('completed', s.mid);
      return;
    }
    // 只发了表情包、话也已经说完：这一轮到此结束，不再请助手接着回复。
    // 以前总会再请求一轮，他没话可说就编出「[已回复，等待用户的下一条消息]」这种旁白（2026-12-25）。
    // 表情包报错（比如一轮发了两张）时照旧接着请求，让他知道没发出去
    const stickerOnly = uses.every((b) => b.name === 'send_sticker') && !results.some((x) => x.is_error)
      && s.content.some((b) => b.type === 'text' && b.text && b.text.trim());
    chatTransaction(() => {
      replyParent = insertNode(sessionId, 'user', results, s.mid);
      record(stopped ? 'stopped' : stickerOnly ? 'completed' : 'running', replyParent);
    });
    if (!clientGone) res.write(`event: kitty_tool_saved\ndata: ${JSON.stringify({ message_id: replyParent })}\n\n`);
    if (stickerOnly || stopped) return;
    if (!clientGone) res.write(`event: kitty_round\ndata: {}\n\n`);
    sniff = false;
    payload = makePayload(noImages);
    return chatStream();
  }
  // 入库：只存 text / tool_use / thinking（带签名的思考块保留，工具往返时 Anthropic 需要）
  function saveOnly({ blocks, stopReason, errored }) {
    // 失败不写假回复，也不发 kitty_saved；重试沿最后已提交的 user / tool_result 继续。
    if (errored && !stopped) throw new ChatFailure(errored);
    const content = (blocks || []).filter((b) => b && !mcp.isBlock(b)).filter((b) => b.type !== 'thinking' || b.signature).map((b) => {
      const c = { ...b }; delete c._json; return c;
    }).filter((b) => !(b.type === 'text' && !b.text?.trim()) && !(stopped && b.type === 'tool_use'));
    if (stopped) {
      stopReason = null;
      content.push({ type: 'text', text: '（这条回复在这里中断了）' });
    }
    if (!content.length) throw new ChatFailure('上游没有返回内容');
    if (content.length === 1 && content[0].type === 'text' && /^\s*\[请求被上游拒绝/.test(content[0].text)) throw new ChatFailure('请求被上游拒绝');
    const calls = content.filter((b) => b.type === 'tool_use');
    if (band && !stopped && (calls.length || stopReason === 'tool_use' || stopReason === 'max_tokens' || !content.some((b) => b.type === 'text' && !b.ctx))) {
      throw new ChatFailure('没有生成完整的问候');
    }
    if (!calls.length && content.some((b) => b.type === 'text' && FAKE_TOOL_TEXT.test(b.text))) {
      throw new ChatFailure(`${B.ai}把工具调用写成了文字（工具没有真的执行），这条没保存，点重新生成再试一次`);
    }
    const uses = stopReason === 'tool_use' && calls.some((b) => serverRuns(b.name)) ? calls : [];
    // server_tools：这一轮的调用全由服务器执行（会有 kitty_tool_saved）；混着客户端工具时为 false，客户端照旧自己执行、回传结果
    const allServer = !!(serverTools || phoneTools.length) && calls.every((b) => serverRuns(b.name));
    const mid = chatTransaction(() => {
      const id = insertNode(sessionId, 'assistant', content, replyParent);
      q.touchSession.run(now(), sessionId);
      record(stopped ? 'stopped' : uses.length ? 'running' : 'completed', id);
      return id;
    });
    if (!clientGone) res.write(`event: kitty_saved\ndata: ${JSON.stringify({ message_id: mid, stop_reason: stopReason, images: !noImages, server_tools: allServer })}\n\n`);
    return { mid, content, uses };
  }
  }
}
// 服务器代跑的远程工具：给网页步骤用的一句描述（和插件本地步骤同样的说法）；截图给 1 小时的临时链接
function remoteUi(name, a, out) {
  const t = (out.content || []).filter((c) => c.type === 'text').map((c) => c.text).join('\n');
  const host = (u) => { try { return new URL(u).host; } catch { return ''; } };
  const tool = name.replace(/^browser_/, '');
  const ui = {};
  if (tool === 'open_url') ui.desc = '打开 ' + host(a.url);
  else if (tool === 'read_page') ui.desc = '读取页面';
  else if (tool === 'click') ui.desc = '点击页面元素';
  else if (tool === 'type') ui.desc = '输入文字' + (a.submit ? '并回车' : '');
  else if (tool === 'scroll') ui.desc = '滚动页面';
  else if (tool === 'drag') ui.desc = '拖动' + (a.dx ? ` ${Math.round(a.dx)}px` : '');
  else if (tool === 'hover') ui.desc = '悬停页面元素';
  else if (tool === 'press_key') ui.desc = '按键';
  else if (tool === 'select_option') ui.desc = '选择选项';
  else if (tool === 'wait_for') ui.desc = '等待页面';
  else if (tool === 'task') { ui.desc = '交给浏览器助手'; const m = t.match(/"last_screenshot":\s*"([^"]+)"/); if (m) ui.thumb_url = m[1]; }
  else if (tool === 'screenshot') { ui.desc = '截图'; const m = t.match(/"image_url":\s*"([^"]+)"/); if (m) ui.thumb_url = m[1]; }
  return ui;
}

// ---------- 静态文件 ----------
const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon', '.woff2': 'font/woff2', '.json': 'application/json; charset=utf-8' };
// 聊天界面的代码拆在 web/chat/*.js 里（按功能一个文件，方便改），这里按文件名顺序拼成一个 /chat-core.js 发给浏览器。
// 这些文件共用同一个作用域，单独一个文件不是完整的程序；加新文件时用两位数字开头排好顺序
const CHAT_DIR = path.join(PUBLIC_DIR, 'chat');
function serveChatCore(res) {
  const files = fs.readdirSync(CHAT_DIR).filter((f) => f.endsWith('.js')).sort();
  const body = files.map((f) => fs.readFileSync(path.join(CHAT_DIR, f), 'utf8')).join('');
  res.writeHead(200, { 'Content-Type': MIME['.js'], 'Cache-Control': 'no-cache', 'Content-Security-Policy': "default-src 'self'; frame-ancestors 'none'" });
  res.end(body);
}
// ---------- 品牌配置（2026-12-31 generic）：名字、头像、开关从环境变量来（brand.js），前端从这里读 ----------
// 头像 AVATAR：default / otter（web/avatars/ 里自带的）或一个本地图片文件路径（svg / png，比如挂进 /data 的 /data/avatar.png）
const AVATAR_DIR = path.join(PUBLIC_DIR, 'avatars');
const avatarFiles = (() => {
  const name = /^[a-z0-9_-]+$/i.test(B.avatar) ? B.avatar : '';
  if (name && fs.existsSync(path.join(AVATAR_DIR, name + '.svg'))) {
    const png = path.join(AVATAR_DIR, name + '-180.png');
    return { img: path.join(AVATAR_DIR, name + '.svg'), icon: fs.existsSync(png) ? png : path.join(AVATAR_DIR, 'default-180.png') };
  }
  if (!name && /\.(svg|png)$/i.test(B.avatar) && fs.existsSync(B.avatar)) {
    return { img: path.resolve(B.avatar), icon: /\.png$/i.test(B.avatar) ? path.resolve(B.avatar) : path.join(AVATAR_DIR, 'default-180.png') };
  }
  if (B.avatar !== 'default') console.error(`[启动] AVATAR=${B.avatar} 找不到，用默认头像`);
  return { img: path.join(AVATAR_DIR, 'default.svg'), icon: path.join(AVATAR_DIR, 'default-180.png') };
})();
const APP_VERSION = (() => { try { return require('../package.json').version || ''; } catch { return ''; } })();
// GET /api/config（不用登录）：只放非敏感的品牌 / 开关信息，网页、插件、App 都从这里读
function publicConfig() {
  const f = media.flags ? media.flags() : {};
  return {
    assistantName: B.ai,
    userName: B.user,
    appTitle: B.appTitle,
    avatarUrl: '/avatar.svg',
    voiceUrl: B.voiceUrl,
    stickersEnabled: !!f.stickers,
    searchEnabled: !!f.search,
    drawEnabled: !!f.draw,
    ringEnabled: !!(ring.enabled && ring.enabled()),
    version: APP_VERSION,
    // 以下是界面 / 提示里用到的其余字段（都可以不认，按需取）
    assistantPronoun: B.aiPronoun,
    assistantTagline: B.tagline,
    userRef: B.userRef,
    userPronoun: B.she,
    appName: B.appName,
    phoneAppName: B.phoneAppName,
    extensionName: B.extName,
    inputPlaceholder: B.inputPlaceholder,
    loginPlaceholder: B.loginPlaceholder,
    loginButton: B.loginButton,
    loginSubtitle: B.loginSubtitle,
    callToolName: B.callTool,
    attachedKey: B.attachedKey,
  };
}
const htmlEsc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
// index.html 里的 {{键}} 在发出去时换成配置（不闪：标题、名字、占位字一开始就是对的）
function renderIndex(html) {
  const c = publicConfig();
  const v = { ...c, avatarUrl: 'avatar.svg', loginSubHidden: c.loginSubtitle ? '' : ' hidden', voiceHidden: c.voiceUrl ? '' : ' hidden', ringHidden: c.ringEnabled ? '' : ' hidden' };
  return html.replace(/\{\{(\w+)\}\}/g, (m, k) => (Object.hasOwn(v, k) ? (k.endsWith('Hidden') ? v[k] : htmlEsc(v[k])) : m));
}
const voiceOrigin = (() => { try { return B.voiceUrl ? new URL(B.voiceUrl).origin : ''; } catch { return ''; } })();
const PAGE_CSP_BASE = "default-src 'self'; img-src 'self' data: blob:; style-src 'self'; script-src 'self'; connect-src 'self'; frame-src " + (voiceOrigin || "'none'") + '; frame-ancestors ';

function serveStatic(req, res, pathname, search) {
  if (pathname === '/chat-core.js' && fs.existsSync(CHAT_DIR)) return serveChatCore(res);
  // 前端配置：普通脚本（网页、Service Worker 都能直接加载），CSP 不许内联脚本所以单独一个文件
  if (pathname === '/config.js') {
    res.writeHead(200, { 'Content-Type': MIME['.js'], 'Cache-Control': 'no-cache' });
    return res.end('self.APP_CONFIG = ' + JSON.stringify(publicConfig()) + ';\n');
  }
  if (pathname === '/manifest.json') {
    const c = publicConfig();
    res.writeHead(200, { 'Content-Type': 'application/manifest+json; charset=utf-8', 'Cache-Control': 'no-cache' });
    return res.end(JSON.stringify({ name: c.appTitle, short_name: c.appTitle, start_url: '/', scope: '/', display: 'standalone', background_color: '#eef1ec', theme_color: '#eef1ec',
      icons: [{ src: 'icon-180.png', sizes: '180x180', type: 'image/png', purpose: 'any maskable' }] }, null, 2));
  }
  // 头像：/avatar.svg（/otter.svg 是旧地址，同一张）和主屏幕图标 /icon-180.png
  if (pathname === '/avatar.svg' || pathname === '/otter.svg' || pathname === '/icon-180.png') {
    const f = pathname === '/icon-180.png' ? avatarFiles.icon : avatarFiles.img;
    res.writeHead(200, { 'Content-Type': MIME[path.extname(f).toLowerCase()] || 'application/octet-stream', 'Cache-Control': 'no-cache', 'Content-Security-Policy': "default-src 'none'; style-src 'unsafe-inline'" });
    return fs.createReadStream(f).pipe(res);
  }
  // 只有首页带 ?embed=1 时允许被插件壳嵌入
  const embed = (pathname === '/' || pathname === '/index.html') && new URLSearchParams(search || '').get('embed') === '1';
  if (pathname === '/') pathname = '/index.html';
  const file = path.normalize(path.join(PUBLIC_DIR, pathname));
  if (!file.startsWith(PUBLIC_DIR) || !fs.existsSync(file) || fs.statSync(file).isDirectory()) {
    res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' }); return res.end('没有这个页面');
  }
  // 2026-12-22 打电话：侧栏「打电话」在页面里用 iframe 打开语音通话页（VOICE_URL，web/call.js），CSP 只放行这一个域名
  if (embed) res.removeHeader('X-Frame-Options'); // 有 frame-ancestors 时浏览器本来也以它为准，这里去掉免得冲突
  res.writeHead(200, {
    'Content-Type': MIME[path.extname(file)] || 'application/octet-stream',
    'Cache-Control': 'no-cache',
    'Content-Security-Policy': PAGE_CSP_BASE + (embed ? FRAME_ANCESTORS_EMBED : "'none'"),
  });
  if (file === path.join(PUBLIC_DIR, 'index.html')) return res.end(renderIndex(fs.readFileSync(file, 'utf8')));
  fs.createReadStream(file).pipe(res);
}

// ---------- 路由 ----------
const server = http.createServer(async (req, res) => {
  securityHeaders(res);
  cors(req, res);
  const url = new URL(req.url, 'http://x');
  const p = url.pathname;
  try {
    if (req.method === 'OPTIONS') { res.writeHead(204); return res.end(); }
    if (p === '/healthz') return sendJson(res, 200, { ok: true });
    if (p === '/api/config' && req.method === 'GET') return sendJson(res, 200, publicConfig());

    if (p === '/api/login' && req.method === 'POST') {
      const ip = clientIp(req);
      if (loginBlocked(ip)) return sendJson(res, 429, { error: '失败次数太多，15 分钟后再试' });
      const { password } = await readJson(req, 10 * 1024);
      if (!passwordOk(password)) { noteLoginFail(ip); return sendJson(res, 401, { error: '密码不对' }); }
      loginFails.delete(ip);
      const token = issueToken('user', TOKEN_DAYS);
      const cookie = `kitty_token=${token}; Path=/; HttpOnly; SameSite=Strict; Max-Age=${TOKEN_DAYS * 86400}${COOKIE_SECURE ? '; Secure' : ''}`;
      // 网页用 Cookie；插件读返回体里的 token 存进 chrome.storage
      return sendJson(res, 200, { ok: true, token, login_id: verifyToken(token, 'user').n }, { 'Set-Cookie': cookie });
    }
    if (p === '/api/logout' && req.method === 'POST') {
      return sendJson(res, 200, { ok: true }, { 'Set-Cookie': `kitty_token=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0${COOKIE_SECURE ? '; Secure' : ''}` });
    }

    // 远程模式：网关调用的 MCP（独立的 BRIDGE_API_KEY 鉴权）和截图临时链接
    if (p === '/mcp') return await bridge.handleMcp(req, res);
    if (p.startsWith('/shots/')) return bridge.serveShot(req, res, p);

    // 网关（自由活动）让助手打电话：Bearer KITTY_RING_SECRET，不走登录
    if (p === '/api/internal/ring') return await ring.handleInternal(req, res, readJson, safeEqual, clientIp(req));

    if (p.startsWith('/api/')) {
      const login = userLogin(req);
      if (!login) return sendJson(res, 401, { error: '请先登录' });
      // 修改类请求必须是 JSON，配合 SameSite=Strict 防 CSRF
      if (req.method !== 'GET' && req.method !== 'DELETE' && !(req.headers['content-type'] || '').includes('application/json')) {
        return sendJson(res, 415, { error: '只接受 JSON' });
      }
      if (p === '/api/me') return sendJson(res, 200, { ok: true, login_id: login.n });
      // 助手画的图、表情包（要登录；网页 fetch 成 blob 显示）
      if (await media.handleApi(req, res, p)) return;
      // MCP 服务器和保险柜（/api/mcp…、/api/vault…）
      if (await mcp.handleApi(req, res, p, readJson, sendJson)) return;
      // 来电（/api/ring…）和推送订阅（/api/push/…）
      if (await ring.handleApi(req, res, p, readJson)) return;
      // 她自己打出去的电话挂断了：记一条通话记录（2026-12-22）
      if (p === '/api/call/out' && req.method === 'POST') return sendJson(res, 200, callOut(await readJson(req, 10 * 1024)));
      // 侧边栏工具定义（插件壳里不写工具说明，网页登录后从这里拿）
      if (p === '/api/tools' && req.method === 'GET') {
        return sendJson(res, 200, { version: browserTools.VERSION, tools: browserTools.TOOLS, required_actions: browserTools.REQUIRED_ACTIONS });
      }
      if (p === '/api/sessions' && req.method === 'GET') {
        const { n, u } = q.sessionsSig.get();
        return sendJson(res, 200, { sessions: q.listSessions.all(), sessions_sig: `${n}:${u || 0}` });
      }
      // 两端（侧边栏 / 普通网页）同步：页面可见时每几秒问一次，变了再拉
      if (p === '/api/sync' && req.method === 'GET') {
        return sendJson(res, 200, syncPayload(url.searchParams.get('session')));
      }
      // 2026-12-25 推送版同步：一直连着，有变化服务器马上推一条 sync（内容和 /api/sync 一样）；断了网页自己重连，重连先拿一份最新的
      if (p === '/api/events' && req.method === 'GET') {
        const sid = url.searchParams.get('session');
        res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8', 'Cache-Control': 'no-cache, no-transform', 'X-Accel-Buffering': 'no', Connection: 'keep-alive' });
        let last = ''; let timer = null; let closed = false;
        const push = () => {
          timer = null; if (closed) return;
          let d; try { d = JSON.stringify(syncPayload(sid)); } catch { return; }
          if (d === last) return; last = d;
          res.write(`event: sync\ndata: ${d}\n\n`);
        };
        const onBump = () => { if (!timer) timer = setTimeout(push, 120); };
        bus.on('bump', onBump);
        const hb = setInterval(() => { if (!closed) res.write(': ping\n\n'); }, 15000);
        req.on('close', () => { closed = true; bus.off('bump', onBump); clearInterval(hb); if (timer) clearTimeout(timer); });
        push();
        return;
      }
      if (p === '/api/sessions' && req.method === 'POST') {
        const { title } = await readJson(req, 10 * 1024);
        const id = newId();
        q.createSession.run(id, String(title || '新对话').slice(0, 60), now(), now());
        return sendJson(res, 200, { id });
      }
      const m = p.match(/^\/api\/sessions\/([0-9a-f-]{36})(\/messages|\/select)?$/);
      if (m) {
        const id = m[1];
        if (!q.getSession.get(id)) return sendJson(res, 404, { error: '会话不存在' });
        // 当前路径上的消息（每条带 siblings：同一父消息下的所有版本 id，按时间）；after=N 只要 id>N 的（旧页面兼容）
        if (m[2] === '/messages' && req.method === 'GET') {
          const data = pathPayload(id, url.searchParams);
          const after = parseInt(url.searchParams.get('after') || '', 10);
          if (after > 0) data.messages = data.messages.filter((x) => x.id > after);
          return sendJson(res, 200, withRefs(data, url.searchParams));
        }
        // 切换分支：选中某条消息（它那一支往下走上次看的路径），返回新的当前路径
        if (m[2] === '/select' && req.method === 'POST') {
          const { message_id } = await readJson(req, 10 * 1024);
          const msg = q.getMessage.get(Number(message_id));
          if (!msg || msg.session_id !== id) return sendJson(res, 404, { error: '没有这条消息' });
          activatePath(id, msg.id);
          return sendJson(res, 200, withRefs(pathPayload(id, url.searchParams), url.searchParams));
        }
        if (!m[2] && req.method === 'PATCH') {
          const { title } = await readJson(req, 10 * 1024);
          q.renameSession.run(String(title || '新对话').slice(0, 60), now(), id);
          return sendJson(res, 200, { ok: true });
        }
        if (!m[2] && req.method === 'DELETE') { q.deleteSession.run(id); return sendJson(res, 200, { ok: true }); }
      }
      // 网页按需取消息里的原图（images=ref 时消息里只有引用）：要登录，消息必须属于还在的会话；同一张图不会变，浏览器可缓存
      const im = p.match(/^\/api\/messages\/(\d+)\/images\/(\d+)$/);
      if (im && req.method === 'GET') {
        const msg = q.getMessage.get(Number(im[1]));
        if (!msg || !q.getSession.get(msg.session_id)) return sendJson(res, 404, { error: '没有这张图' });
        let content = null;
        try { content = JSON.parse(msg.content); } catch { content = null; }
        const img = historyLib.imageAt(content, Number(im[2]));
        if (!img) return sendJson(res, 404, { error: '没有这张图' });
        const buf = Buffer.from(img.data, 'base64');
        res.writeHead(200, {
          'Content-Type': IMAGE_TYPES.test(img.media_type) ? img.media_type : 'application/octet-stream',
          'Content-Length': buf.length, 'Cache-Control': 'private, max-age=86400, immutable',
        });
        return res.end(buf);
      }
      if (p === '/api/band/checkin' && req.method === 'POST') return await bandCheckin(req, res);
      if (p === '/api/chat/status' && req.method === 'GET') {
        const cid = url.searchParams.get('client_msg_id');
        if (!validChatId(cid)) return sendJson(res, 400, { error: '无效的 client_msg_id' });
        return sendJson(res, 200, receiptFields(chatReceipt(cid)));
      }
      if (p === '/api/chat' && req.method === 'POST') return await handleChat(req, res);
      // 停止：掐断这个会话正在进行的回复（网页断开不会停，必须走这里）
      if (p === '/api/chat/stop' && req.method === 'POST') {
        const stop = await readJson(req, 10 * 1024);
        if (loginChanged(req, stop, res)) return;
        const { session_id } = stop;
        const set = activeStops.get(String(session_id || ''));
        let n = 0;
        if (set) for (const stop of [...set]) { stop(); n++; }
        return sendJson(res, 200, { ok: true, stopped: n });
      }
      // 设备管理（远程模式）：发设备 token、看在线状态、吊销
      if (p === '/api/devices' && req.method === 'GET') return sendJson(res, 200, { devices: bridge.listDevices() });
      if (p === '/api/devices' && req.method === 'POST') {
        const { name } = await readJson(req, 10 * 1024);
        const r = bridge.issueDevice(name);
        return r.error ? sendJson(res, 400, r) : sendJson(res, 200, r);
      }
      const dm = p.match(/^\/api\/devices\/(\d+)$/);
      if (dm && req.method === 'DELETE') { bridge.revokeDevice(Number(dm[1])); return sendJson(res, 200, { ok: true }); }
      return sendJson(res, 404, { error: '没有这个接口' });
    }

    if (req.method === 'GET') return serveStatic(req, res, p, url.search);
    res.writeHead(405); res.end();
  } catch (e) {
    if (p.startsWith('/api/approvals/')) console.error('[请求出错] 填密钥请求失败', e.status || 500);
    else console.error('[请求出错]', p, e.message);
    if (!res.headersSent) sendJson(res, e.status || 500, { error: e.status ? e.message : '服务器出错' });
    else res.end();
  }
});
bridge.attachWebSocket(server, { '/ws/phone': phone.handleUpgrade });
server.requestTimeout = 0; // 流式回复可能很长，不让 Node 主动断
server.listen(PORT, () => console.log(`[启动] ${B.ai}网页聊天后端监听 :${PORT}，数据目录 ${DATA_DIR}`));







