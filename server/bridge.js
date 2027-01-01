// 远程模式桥接：插件（设备）←WebSocket→ 本后端 ←MCP→ 网关（助手私聊）
//
// - 设备：插件 service worker 主动连 wss://<域名>/ws/device，第一条消息 hello 带设备 token 和设备名
//   设备 token 由已登录的侧边栏调用 POST /api/devices 申请（一年有效，可在网页里吊销）
// - 网关：POST /mcp（MCP streamable HTTP，单次 JSON 响应），Authorization: Bearer <BRIDGE_API_KEY>
//   工具：list_devices / browser_open_url / browser_read_page / browser_click / browser_type /
//         browser_scroll / browser_screenshot / browser_hover / browser_press_key / browser_select_option /
//         browser_wait_for / browser_drag（插件 0.2.8）/ browser_task（交给浏览器助手，见 browser-agent.js）
// - 每个设备的命令串行执行；设备离线/断线/超时都会立刻返回明确的中文错误
'use strict';
const B = require('./brand').get(); // 名字、域名等个人化配置（环境变量，见 brand.js）

const crypto = require('node:crypto');
const { WebSocketServer } = require('ws');
const { issueToken, verifyToken, safeEqual, sha256 } = require('./auth');

const BRIDGE_API_KEY = process.env.BRIDGE_API_KEY || '';
const PUBLIC_URL = (process.env.PUBLIC_URL || '').replace(/\/+$/, ''); // 用来拼截图临时链接
const DEVICE_TOKEN_DAYS = parseInt(process.env.DEVICE_TOKEN_DAYS || '365', 10);

let db, q;
const online = new Map();     // 设备名 → { ws, did, since, lastSeen, pending: Map, chain: Promise }
const shots = new Map();      // 截图 id → { buf, exp }

function init(database) {
  db = database;
  db.exec(`
    CREATE TABLE IF NOT EXISTS devices (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      name TEXT NOT NULL,
      token_hash TEXT NOT NULL,
      created_at INTEGER NOT NULL,
      last_seen INTEGER,
      revoked INTEGER NOT NULL DEFAULT 0
    );
    CREATE TABLE IF NOT EXISTS device_actions (   -- 远程操作记录，方便事后查助手做了什么
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      device TEXT NOT NULL,
      tool TEXT NOT NULL,
      summary TEXT,
      ok INTEGER,
      created_at INTEGER NOT NULL
    );
  `);
  q = {
    insert: db.prepare('INSERT INTO devices (name, token_hash, created_at) VALUES (?, ?, ?)'),
    revokeByName: db.prepare('UPDATE devices SET revoked = 1 WHERE name = ? AND revoked = 0'),
    revoke: db.prepare('UPDATE devices SET revoked = 1 WHERE id = ?'),
    get: db.prepare('SELECT id, name, token_hash, revoked FROM devices WHERE id = ?'),
    list: db.prepare('SELECT id, name, created_at, last_seen FROM devices WHERE revoked = 0 ORDER BY id'),
    seen: db.prepare('UPDATE devices SET last_seen = ? WHERE id = ?'),
    log: db.prepare('INSERT INTO device_actions (device, tool, summary, ok, created_at) VALUES (?, ?, ?, ?, ?)'),
  };
  // 定时清理过期截图
  setInterval(() => {
    const t = Date.now();
    for (const [k, v] of shots) if (v.exp < t) shots.delete(k);
  }, 60e3).unref();
}

// ---------- 设备管理 ----------
function cleanName(name) {
  return String(name || '').trim().replace(/[\u0000-\u001f]/g, '').slice(0, 20);
}
function issueDevice(name) {
  const n = cleanName(name);
  if (!n) return { error: '设备名不能为空' };
  q.revokeByName.run(n); // 同名重新申请：旧 token 作废
  const placeholder = q.insert.run(n, 'pending', Date.now());
  const did = Number(placeholder.lastInsertRowid);
  const token = issueToken('device', DEVICE_TOKEN_DAYS, { did });
  db.prepare('UPDATE devices SET token_hash = ? WHERE id = ?').run(sha256(token), did);
  const cur = online.get(n);
  if (cur) cur.ws.close(4001, '设备 token 已更新');
  return { id: did, name: n, token };
}
function revokeDevice(id) {
  const row = q.get.get(id);
  q.revoke.run(id);
  if (row) { const cur = online.get(row.name); if (cur && cur.did === id) cur.ws.close(4003, '设备已吊销'); }
}
function listDevices() {
  return q.list.all().map((d) => {
    const o = online.get(d.name);
    return { id: d.id, name: d.name, online: !!(o && o.did === d.id), last_seen: o ? o.lastSeen : d.last_seen, version: o && o.did === d.id ? o.version : '' };
  });
}

// ---------- WebSocket ----------
// routes：其他 WebSocket 路径 → 处理函数（2026-12-29 加 /ws/phone，见 phone.js）
function attachWebSocket(server, routes = {}) {
  const wss = new WebSocketServer({ noServer: true, maxPayload: 16 * 1024 * 1024 });
  server.on('upgrade', (req, socket, head) => {
    const pathname = new URL(req.url, 'http://x').pathname;
    if (Object.hasOwn(routes, pathname)) return routes[pathname](req, socket, head);
    if (pathname !== '/ws/device') return socket.destroy();
    wss.handleUpgrade(req, socket, head, (ws) => onConnection(ws));
  });
  // 60 秒没收到任何消息（插件每 20 秒心跳一次）就判定掉线
  setInterval(() => {
    for (const [name, d] of online) if (Date.now() - d.lastSeen > 60e3) { d.ws.terminate(); dropDevice(name, d, '心跳超时'); }
  }, 15e3).unref();
}

function onConnection(ws) {
  let dev = null;
  const helloTimer = setTimeout(() => ws.close(4000, '没有及时发 hello'), 10e3);
  ws.on('message', (raw) => {
    let msg;
    try { msg = JSON.parse(raw.toString()); } catch { return; }
    if (!dev) {
      if (msg.type !== 'hello') return ws.close(4000, '先发 hello');
      clearTimeout(helloTimer);
      const p = verifyToken(msg.token, 'device');
      const row = p && q.get.get(p.did);
      if (!row || row.revoked || row.token_hash !== sha256(msg.token)) return ws.close(4003, '设备 token 无效或已吊销');
      const old = online.get(row.name);
      if (old) { old.ws.close(4002, '同名设备在别处上线'); dropDevice(row.name, old, '被新连接替换'); }
      dev = { name: row.name, ws, did: row.id, since: Date.now(), lastSeen: Date.now(), pending: new Map(), chain: Promise.resolve(), version: String(msg.version || '') };
      online.set(row.name, dev);
      q.seen.run(Date.now(), row.id);
      ws.send(JSON.stringify({ type: 'welcome', name: row.name }));
      console.log(`[远程] 设备「${row.name}」上线`);
      return;
    }
    dev.lastSeen = Date.now();
    if (msg.type === 'ping') { ws.send(JSON.stringify({ type: 'pong', t: Date.now() })); return; }
    if (msg.type === 'result' && dev.pending.has(msg.id)) {
      const p = dev.pending.get(msg.id);
      dev.pending.delete(msg.id); clearTimeout(p.timer); p.resolve(msg.result || { ok: false, error: '设备没有返回结果' });
    }
  });
  ws.on('close', () => { clearTimeout(helloTimer); if (dev) dropDevice(dev.name, dev, '连接断开'); });
  ws.on('error', () => {});
}
function dropDevice(name, d, reason) {
  if (online.get(name) === d) { online.delete(name); q.seen.run(d.lastSeen, d.did); console.log(`[远程] 设备「${name}」离线：${reason}`); }
  for (const [, p] of d.pending) { clearTimeout(p.timer); p.resolve({ ok: false, offline: true, error: `设备「${name}」在执行中断线了（${reason}），这一步不确定有没有做完，重新连上后先 read_page 看看现状` }); }
  d.pending.clear();
}

// 给设备发一条命令并等结果；同一设备的命令排队串行
const TIMEOUTS = { open_url: 45e3, screenshot: 20e3, read_page: 20e3, inspect: 15e3, click: 20e3, type: 20e3, scroll: 10e3, drag: 30e3, wait_for: 35e3, hover: 15e3, press_key: 20e3, select_option: 15e3 };
function sendCommand(deviceName, tool, args) {
  const d = online.get(deviceName);
  if (!d) {
    const row = q.list.all().find((x) => x.name === deviceName);
    if (!row) return Promise.resolve({ ok: false, error: `没有叫「${deviceName}」的设备，先用 list_devices 看看` });
    const ago = row.last_seen ? Math.round((Date.now() - row.last_seen) / 60e3) + ' 分钟前' : '从没';
    return Promise.resolve({ ok: false, offline: true, error: `设备「${deviceName}」现在离线（最后在线：${ago}）。可能电脑睡眠/关机或 Chrome 没开` });
  }
  const run = () => new Promise((resolve) => {
    if (online.get(deviceName) !== d) return resolve({ ok: false, offline: true, error: `设备「${deviceName}」已离线` });
    const id = crypto.randomUUID();
    const ms = TIMEOUTS[tool] || 20e3;
    const timer = setTimeout(() => {
      d.pending.delete(id);
      resolve({ ok: false, timeout: true, error: `设备「${deviceName}」${ms / 1000} 秒没有回应（${tool}），页面可能卡住了，可以先截图或 read_page 看看` });
    }, ms);
    d.pending.set(id, { resolve, timer });
    try { d.ws.send(JSON.stringify({ type: 'cmd', id, tool, args })); }
    catch (e) { clearTimeout(timer); d.pending.delete(id); resolve({ ok: false, error: '发送命令失败：' + e.message }); }
  });
  const p = d.chain.then(run, run);
  d.chain = p.catch(() => {});
  return p;
}

// ---------- 截图临时链接（1 小时，随机 id，不需要登录，方便网关发到 QQ/TG） ----------
function saveShot(b64) {
  const id = crypto.randomBytes(18).toString('base64url');
  shots.set(id, { buf: Buffer.from(b64, 'base64'), exp: Date.now() + 3600e3 });
  if (shots.size > 50) shots.delete(shots.keys().next().value);
  return id;
}
function serveShot(req, res, p) {
  const m = p.match(/^\/shots\/([A-Za-z0-9_-]{24})\.jpg$/);
  const s = m && shots.get(m[1]);
  if (!s || s.exp < Date.now()) { res.writeHead(404); return res.end(); }
  res.writeHead(200, { 'Content-Type': 'image/jpeg', 'Cache-Control': 'private, max-age=3600', 'X-Robots-Tag': 'noindex' });
  res.end(s.buf);
}

// ---------- MCP ----------
const dev = { type: 'string', description: '设备名，如「家里」，先用 list_devices 查' };
const TOOLS = [
  { name: 'list_devices', description: `列出${B.userRef}装了${B.ai}插件的电脑（设备名、是否在线、最后在线时间）。`, inputSchema: { type: 'object', properties: {} } },
  { name: 'browser_open_url', description: `在指定电脑的 Chrome 里打开网址（默认在后台新开一个标签页、放进「${B.ai}」组，不切${B.userRef}的屏幕，之后的操作都在这个标签页上），等页面加载完。之后只操作${B.ai}组里的工作页，工作页失效就重新打开。`, inputSchema: { type: 'object', properties: { device: dev, url: { type: 'string' }, new_tab: { type: 'boolean', description: '默认 true；false 则在当前工作标签页里跳转' } }, required: ['device', 'url'] } },
  { name: 'browser_read_page', description: '读取指定电脑当前工作标签页：网址、标题、可见文字、可交互元素列表（[数字] 是编号，点击/输入用它）。每次操作前后都可以调用它确认状态。', inputSchema: { type: 'object', properties: { device: dev, max_chars: { type: 'integer' }, only_viewport: { type: 'boolean' } }, required: ['device'] } },
  { name: 'browser_click', description: `点击元素（优先用 browser_read_page 的编号 ref，也可 selector 或 text）。${B.userRef}让你做的事直接点。`, inputSchema: { type: 'object', properties: { device: dev, ref: { type: 'string' }, selector: { type: 'string' }, text: { type: 'string' } }, required: ['device'] } },
  { name: 'browser_type', description: '在普通输入框里输入文字（ref 或 selector）。submit=true 输入后回车提交。clear=true 先清空原内容。', inputSchema: { type: 'object', properties: { device: dev, ref: { type: 'string' }, selector: { type: 'string' }, text: { type: 'string' }, clear: { type: 'boolean' }, submit: { type: 'boolean' } }, required: ['device', 'text'] } },
  { name: 'browser_scroll', description: '滚动页面，direction: up/down/top/bottom。', inputSchema: { type: 'object', properties: { device: dev, direction: { type: 'string', enum: ['up', 'down', 'top', 'bottom'] }, amount: { type: 'integer' } }, required: ['device', 'direction'] } },
  { name: 'browser_list_tabs', description: `列出指定电脑上「${B.ai}」标签页组里的所有标签页（tab_id、标题、网址、哪个是当前工作页）。要关掉多余的标签页时先调这个拿 tab_id，再用 browser_close_tab 一个个关。`, inputSchema: { type: 'object', properties: { device: dev }, required: ['device'] } },
  { name: 'browser_close_tab', description: `关掉指定电脑上一个你自己开的标签页（「${B.ai}」标签页组里的）。${B.userRef}自己的标签页关不了，会直接拒绝。tab_id 从 browser_list_tabs 或 browser_open_url 的返回里拿。`, inputSchema: { type: 'object', properties: { device: dev, tab_id: { type: 'integer' } }, required: ['device', 'tab_id'] } },
  { name: 'browser_hover', description: '把鼠标悬停在元素上（ref / selector / text），用来展开悬停菜单、显示提示。', inputSchema: { type: 'object', properties: { device: dev, ref: { type: 'string' }, selector: { type: 'string' }, text: { type: 'string' } }, required: ['device'] } },
  { name: 'browser_press_key', description: '按一个键，如 Enter / Escape / Tab / ArrowDown / Backspace。给 ref/selector 就发给那个元素，不给就发给当前焦点。', inputSchema: { type: 'object', properties: { device: dev, key: { type: 'string' }, ref: { type: 'string' }, selector: { type: 'string' } }, required: ['device', 'key'] } },
  { name: 'browser_select_option', description: '在原生下拉框（<select>）里选一项，value 填选项的值或文字。', inputSchema: { type: 'object', properties: { device: dev, ref: { type: 'string' }, selector: { type: 'string' }, value: { type: 'string' } }, required: ['device', 'value'] } },
  { name: 'browser_wait_for', description: '等某段文字或某个元素出现（gone=true 则等它消失），最多 timeout_ms（默认 10 秒，最多 30 秒）。页面加载慢、点了之后要等结果时用。', inputSchema: { type: 'object', properties: { device: dev, text: { type: 'string' }, selector: { type: 'string' }, gone: { type: 'boolean' }, timeout_ms: { type: 'integer' } }, required: ['device'] } },
  { name: 'browser_drag', description: '用真实鼠标拖拽（插件 0.2.8 起）：按住起点、分步移动、松开。滑块、拼图验证、拖动排序用。起点：ref（元素中心；同时给 from_x/from_y 则是相对元素左上角的偏移）或 from_x/from_y（网页坐标，CSS 像素）。终点：to_x/to_y，或 dx/dy（相对起点，右拖 dx 为正）。截图返回的 geometry.css_per_px 用来把图上量到的像素换成网页坐标（整屏图：网页坐标 = 图上像素 × css_per_px；元素截图再加 crop_css.x/y）。拼图滑块：截图看拼图块和缺口的横向距离，换成 CSS 像素当 dx 拖滑块按钮；拖完截图看有没有对上，差多少再调。轨迹/画线验证（插件 0.2.9 起）：给 path 一串点 [[x,y],...] 按顺序画过去，给了 ref 时点是相对该元素左上角的 CSS 坐标（元素截图里量到的像素 × css_per_px，再减去 8 像素留边），否则是网页坐标。', inputSchema: { type: 'object', properties: { device: dev, ref: { type: 'string' }, path: { type: 'array', items: { type: 'array', items: { type: 'number' } }, description: '轨迹点 [[x,y],...]，至少 2 个' }, from_x: { type: 'number' }, from_y: { type: 'number' }, to_x: { type: 'number' }, to_y: { type: 'number' }, dx: { type: 'number' }, dy: { type: 'number' }, steps: { type: 'integer', description: '分几步移动，默认 25' }, duration_ms: { type: 'integer', description: '拖动用时，默认 900' } }, required: ['device'] } },
  { name: 'browser_screenshot', description: `截取${B.ai}组工作页，不切换前台。返回 image_url（1 小时内有效，可以直接发给${B.userRef}看）和图片本身。整屏截图会缩小，小格子、图形题、小字看不清时，给 ref（browser_read_page 里的编号）只截那一个元素，按原分辨率截清楚。`, inputSchema: { type: 'object', properties: { device: dev, ref: { type: 'string', description: '只截这个编号的元素，看细节用' } }, required: ['device'] } },
  { name: 'browser_task', description: '把一整件网页上的事交给浏览器助手去做（推荐，省额度）：你只写清楚目标，助手自己打开网页、读页面、点击、输入、拖滑块、过验证，做完只回你一段结果。比你自己一步步调 browser_ 工具省很多（截图和页面内容不进你的上下文）。适合：登录、搜东西、填表、查订单、比价等多步操作。', inputSchema: { type: 'object', properties: { device: dev, goal: { type: 'string', description: '要做什么、做到哪一步算完、要带回什么信息，写具体（比如账号用哪个、搜什么关键词）' }, start_url: { type: 'string', description: '从哪个网址开始（可选）' }, max_steps: { type: 'integer', description: '最多多少步，默认 30，最多 60' } }, required: ['device', 'goal'] } },
];

const txt = (obj, isError) => ({ content: [{ type: 'text', text: typeof obj === 'string' ? obj : JSON.stringify(obj, null, 1) }], isError: !!isError });

async function callTool(name, a, ctx = {}) {
  a = a || {};
  if (name === 'list_devices') return txt({ devices: listDevices() });
  if (!TOOLS.some((t) => t.name === name)) return txt('未知工具 ' + name, true);
  const device = cleanName(a.device);
  if (!device) return txt('缺少 device 参数', true);
  if (name === 'browser_task') {
    q.log.run(device, name, '浏览器任务', 1, Date.now());
    return require('./browser-agent').run(device, a, { callTool: (tool, args) => callTool(tool, args, ctx), onProgress: a.__onProgress });
  }
  const tool = name.replace(/^browser_/, '');
  const args = { ...a }; delete args.device; delete args.confirm_token; delete args.request_id; delete args.__onProgress;

  if (tool === 'open_url') {
    let u; try { u = new URL(String(a.url)); } catch { return txt('网址不对', true); }
    if (!/^https?:$/.test(u.protocol)) return txt('只允许打开 http/https 网址', true);
  }

  // 普通操作由插件在执行时核对工作页归属，不再为每一步往返列页和预检。
  if (tool === 'list_tabs' || tool === 'close_tab') {
    if (tool === 'close_tab' && (a.tab_id == null || a.tab_id === '')) return txt('关标签页必须写明 tab_id', true);
    const lt = await sendCommand(device, 'list_tabs', {});
    if (!lt.ok) return finish(device, name, a, lt);
    const tabs = (lt.tabs || []).filter(t => t.kitty === true);
    if (tool === 'list_tabs') {
      return txt({ ok: true, current_tab_id: tabs.some(t => t.tab_id === lt.current_tab_id) ? lt.current_tab_id : null, tabs });
    }
    const id = Number(a.tab_id);
    if (!Number.isSafeInteger(id) || !tabs.some(t => t.tab_id === id)) return txt(`标签页不存在或不属于${B.ai}组`, true);
    args.tab_id = id;
  }

  const r = await sendCommand(device, tool, args);
  if (tool === 'screenshot' && r.ok) {
    const id = saveShot(r.data);
    q.log.run(device, name, '截图', 1, Date.now());
    const url = PUBLIC_URL ? `${PUBLIC_URL}/shots/${id}.jpg` : `/shots/${id}.jpg`;
    return { content: [
      { type: 'text', text: JSON.stringify({ ok: true, image_url: url, note: '链接 1 小时内有效', ...(r.geometry ? { geometry: r.geometry } : {}) }) },
      { type: 'image', data: r.data, mimeType: r.media_type || 'image/jpeg' },
    ] };
  }
  return finish(device, name, a, r);
}
function finish(device, name, a, r) {
  // 0.2.3 及以前的插件靠目录里的 content.js 做页面动作，装得不完整就全部报这个错
  if (r && !r.ok && /Could not load file/i.test(r.error || '')) {
    r.error = `电脑「${device}」上的${B.ai}插件装得不完整（缺 content.js），读页面、点击、输入都做不了。要在那台电脑上重新装最新版插件（0.2.4 起不再需要这个文件）。打开网页、截图不受影响。`;
  }
  const summary = JSON.stringify({ tab_id: Number.isSafeInteger(r.tab_id) ? r.tab_id : Number.isSafeInteger(a.tab_id) ? a.tab_id : undefined,
    ref: /^\d+$/.test(a.ref) ? a.ref : undefined, submit: a.submit === true || undefined,
    direction: ['up','down','top','bottom'].includes(a.direction) ? a.direction : undefined,
    amount: Number.isFinite(a.amount) ? a.amount : undefined });
  q.log.run(device, name, summary, r.ok ? 1 : 0, Date.now());
  if (name === 'browser_read_page' && r.ok) {
    return txt(`网址：${r.url}\n标题：${r.title}\n\n【页面文字${r.text_truncated ? '（已截断）' : ''}】\n${r.text}\n\n【可交互元素】\n${r.elements}`);
  }
  return txt(r, !r.ok);
}

async function handleMcp(req, res) {
  const send = (status, obj, headers = {}) => { res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', ...headers }); res.end(obj ? JSON.stringify(obj) : ''); };
  if (!BRIDGE_API_KEY) return send(503, { error: '没有配置 BRIDGE_API_KEY，远程模式未开启' });
  const auth = req.headers.authorization || '';
  if (!auth.startsWith('Bearer ') || !safeEqual(auth.slice(7).trim(), BRIDGE_API_KEY)) return send(401, { error: 'Unauthorized' });
  if (req.method !== 'POST') return send(405, { error: '只接受 POST' });

  const chunks = []; for await (const c of req) chunks.push(c);
  let msg; try { msg = JSON.parse(Buffer.concat(chunks).toString('utf8')); } catch { return send(400, { jsonrpc: '2.0', id: null, error: { code: -32700, message: 'parse error' } }); }
  const reply = (result) => send(200, { jsonrpc: '2.0', id: msg.id, result });
  const fail = (code, message) => send(200, { jsonrpc: '2.0', id: msg.id ?? null, error: { code, message } });

  if (msg.id === undefined) return send(202, null); // 通知（如 notifications/initialized）
  switch (msg.method) {
    case 'initialize':
      return send(200, { jsonrpc: '2.0', id: msg.id, result: {
        protocolVersion: (msg.params && msg.params.protocolVersion) || '2024-11-05',
        capabilities: { tools: {} }, serverInfo: { name: 'kitty-browser-bridge', version: '0.1.0' },
      } }, { 'Mcp-Session-Id': crypto.randomUUID() }); // 无状态：session id 只是为了兼容客户端
    case 'ping': return reply({});
    case 'tools/list': return reply({ tools: TOOLS });
    case 'tools/call': {
      const { name, arguments: args } = msg.params || {};
      try { return reply(await callTool(name, args)); }
      catch (e) { return reply(txt('执行出错：' + e.message, true)); }
    }
    default: return fail(-32601, 'method not found: ' + msg.method);
  }
}

module.exports = { init, attachWebSocket, handleMcp, serveShot, issueDevice, revokeDevice, listDevices, callTool, TOOLS }; // callTool/TOOLS 也给手机网页用（server.js 代跑工具）






