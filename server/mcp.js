'use strict';
const B = require('./brand').get(); // 名字、域名等个人化配置（环境变量，见 brand.js）
// 2026-12-25 助手的 MCP 工具 + 保险柜
// - 保险柜（vault 表）：密钥用 AES-256-GCM 加密存库，密钥由 VAULT_KEY（没设就用 SESSION_SECRET）派生。
//   接口和助手都只看得到名字，看不到值；调 MCP 时服务器自己把值填进请求头。
// - MCP 服务器（mcp_servers 表）：名字 + 地址（Streamable HTTP）+ 用保险柜里哪个密钥 + 填进哪个请求头。
// - 助手的三个工具：mcp_list_servers / mcp_list_tools / mcp_call，服务器执行。
//   另有 vault_request（弹卡片让她填密钥）和 mcp_add_server（接新服务器）。五个工具一直都给。
const crypto = require('node:crypto');
const { isIP } = require('node:net');

// 填密钥卡只保留名字、域名和短期申请，不存密钥值。
const secretRequests = new Map();
function fingerprint(value) {
  const json = JSON.stringify(value, (_, x) => x && typeof x === 'object' && !Array.isArray(x)
    ? Object.fromEntries(Object.keys(x).sort().map((k) => [k, x[k]])) : x);
  return crypto.createHash('sha256').update(json).digest('hex');
}
function statusOf(r) {
  return !r || (r.status === 'pending' && r.card.expires_at <= Date.now()) ? 'expired' : r.status;
}
function requestSecret(ctx, info) {
  if (!ctx.sessionId) throw new Error('请在已登录的聊天里申请填写密钥');
  const key = fingerprint([ctx.sessionId, info]);
  const at = Date.now();
  for (const [id, r] of secretRequests) {
    if (r.card.expires_at <= at) { secretRequests.delete(id); continue; }
    if (r.key !== key || r.status === 'approved') continue;
    if (r.status === 'denied') return { text: `${B.userRef}已取消填写。`, isError: true };
    return { text: `等待${B.userRef}填写密钥。`, block: { ...r.card, tool_use_id: ctx.toolId } };
  }
  if (secretRequests.size >= 512) secretRequests.delete(secretRequests.keys().next().value);
  const request_id = crypto.randomBytes(18).toString('base64url');
  const card = { type: 'secret_req', action: 'vault_request', ...info, request_id, tool_use_id: ctx.toolId, at, expires_at: at + 600000 };
  secretRequests.set(request_id, { key, card, status: 'pending' });
  return { text: `等待${B.userRef}填写密钥。`, block: { ...card } };
}

const NAMES = new Set(['mcp_list_servers', 'mcp_list_tools', 'mcp_call', 'mcp_add_server', 'vault_request']);
const TIMEOUT_MS = parseInt(process.env.MCP_TIMEOUT_MS || '60000', 10);
const MAX_RESULT = parseInt(process.env.MCP_MAX_RESULT || '20000', 10); // 工具结果给模型的最多字数
const NAME_RE = /^[A-Za-z0-9_.-]{1,64}$/;

let db = null; let q = null; let KEY = null;

function init(database) {
  db = database;
  db.exec(`
    CREATE TABLE IF NOT EXISTS vault (
      name TEXT PRIMARY KEY, iv TEXT NOT NULL, tag TEXT NOT NULL, data TEXT NOT NULL,
      created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
    );
    CREATE TABLE IF NOT EXISTS mcp_servers (
      name TEXT PRIMARY KEY, url TEXT NOT NULL, secret TEXT, header TEXT NOT NULL DEFAULT 'Authorization',
      enabled INTEGER NOT NULL DEFAULT 1, created_at INTEGER NOT NULL
    );
  `);
  // 加绑定域名列。旧密钥（没有域名）按引用它的 MCP 服务器地址自动绑上（用户 2026-12-29 定），不用重新录入。
  if (!db.prepare('PRAGMA table_info(vault)').all().some((c) => c.name === 'domain')) {
    db.exec('ALTER TABLE vault ADD COLUMN domain TEXT');
  }
  for (const name of sessions.keys()) forget(name);
  secretRequests.clear(); KEY = null;
  q = {
    vaultList: db.prepare('SELECT name, domain, created_at, updated_at FROM vault ORDER BY name'),
    vaultGet: db.prepare('SELECT * FROM vault WHERE name = ?'),
    vaultPut: db.prepare(`INSERT INTO vault (name, domain, iv, tag, data, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(name) DO UPDATE SET domain = excluded.domain, iv = excluded.iv, tag = excluded.tag, data = excluded.data, updated_at = excluded.updated_at`),
    vaultDel: db.prepare('DELETE FROM vault WHERE name = ?'),
    srvList: db.prepare('SELECT name, url, secret, header, enabled FROM mcp_servers ORDER BY name'),
    srvGet: db.prepare('SELECT * FROM mcp_servers WHERE name = ?'),
    srvPut: db.prepare(`INSERT INTO mcp_servers (name, url, secret, header, enabled, created_at) VALUES (?, ?, ?, ?, ?, ?)
      ON CONFLICT(name) DO UPDATE SET url = excluded.url, secret = excluded.secret, header = excluded.header, enabled = excluded.enabled`),
    srvDel: db.prepare('DELETE FROM mcp_servers WHERE name = ?'),
    srvCount: db.prepare('SELECT COUNT(*) AS n FROM mcp_servers WHERE enabled = 1'),
  };
  const base = process.env.VAULT_KEY || process.env.SESSION_SECRET || '';
  if (base) KEY = Buffer.from(crypto.hkdfSync('sha256', base, 'kitty-vault', 'vault-aes-256-gcm', 32));
  else console.error('[mcp] 没有 VAULT_KEY / SESSION_SECRET，保险柜不能用');
  if (KEY) bindLegacySecrets();
}

// 旧密钥（加密时没有 AAD、没有 domain）：只被一个域名的服务器引用时，解开后按 [name, domain] 重新加密并绑定。
function bindLegacySecrets() {
  const rows = db.prepare('SELECT * FROM vault WHERE domain IS NULL').all();
  for (const row of rows) {
    const hosts = new Set();
    for (const s of q.srvList.all()) if (s.secret === row.name) { try { hosts.add(new URL(s.url).hostname.toLowerCase()); } catch {} }
    if (hosts.size !== 1) continue;
    const domain = [...hosts][0];
    try {
      domainOf(domain);
      const d = crypto.createDecipheriv('aes-256-gcm', KEY, Buffer.from(row.iv, 'base64'), { authTagLength: 16 });
      d.setAuthTag(Buffer.from(row.tag, 'base64'));
      const value = Buffer.concat([d.update(Buffer.from(row.data, 'base64')), d.final()]).toString('utf8');
      const iv = crypto.randomBytes(12);
      const c = crypto.createCipheriv('aes-256-gcm', KEY, iv);
      c.setAAD(Buffer.from(JSON.stringify([row.name, domain])));
      const data = Buffer.concat([c.update(value, 'utf8'), c.final()]);
      db.prepare('UPDATE vault SET domain = ?, iv = ?, tag = ?, data = ?, updated_at = ? WHERE name = ? AND domain IS NULL')
        .run(domain, iv.toString('base64'), c.getAuthTag().toString('base64'), data.toString('base64'), Date.now(), row.name);
      db.prepare('UPDATE mcp_servers SET enabled = 1 WHERE secret = ?').run(row.name);
      console.log('[mcp] 旧密钥已自动绑定域名：' + row.name + ' → ' + domain);
    } catch (e) { console.error('[mcp] 旧密钥绑定失败：' + row.name + '：' + e.message); }
  }
}

// ---------- 保险柜 ----------
function domainOf(input) {
  let d = typeof input === 'string' ? input.trim().toLowerCase() : '';
  // 填了完整网址也认：只取域名（用户 2026-12-29）
  if (/^[a-z][a-z0-9+.-]*:\/\//.test(d)) { try { d = new URL(d).hostname; } catch { d = ''; } }
  else d = d.replace(/[\/?#].*$/, '');
  d = d.replace(/\.$/, '');
  if (d.length > 253 || !/^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]$/.test(d)
      || /\.(?:localhost|local|internal)$/.test(d) || isIP(d)) throw new Error('请填精确域名，例如 api.example.com（不含协议、端口或路径）');
  return d;
}
function target(raw, endpoint = false) {
  if (typeof raw !== 'string' || !/^https:\/\/[a-z0-9.-]+(?::443)?(?:\/|$)/i.test(raw) || /[\s\\#\x00-\x1f\x7f]/.test(raw) || (!endpoint && raw.includes('?')) || raw.length > 2048) throw new Error('仅支持 HTTPS 域名地址，请勿附带账号、查询参数或片段');
  let u; try { u = new URL(raw); } catch { throw new Error('地址不合法'); }
  if (u.protocol !== 'https:' || u.port || u.username || u.password || domainOf(u.hostname) !== u.hostname) throw new Error('仅支持 HTTPS 域名地址');
  return u;
}
function putSecret(name, value, domain) {
  domain = domainOf(domain);
  if (!NAME_RE.test(name) || typeof value !== 'string' || !/^[\x20-\x7e]{1,8192}$/.test(value) || value.trim() !== value) throw new Error('密钥需为有效的非空请求头值，不能含换行或首尾空格');
  if (!KEY) throw new Error('保险柜没有加密密钥');
  const old = q.vaultGet.get(name);
  if (old?.domain && old.domain !== domain) throw new Error('不能更改已有密钥的绑定域名，请使用新名字');
  const iv = crypto.randomBytes(12);
  const c = crypto.createCipheriv('aes-256-gcm', KEY, iv);
  c.setAAD(Buffer.from(JSON.stringify([name, domain])));
  const data = Buffer.concat([c.update(value, 'utf8'), c.final()]);
  const t = Date.now();
  q.vaultPut.run(name, domain, iv.toString('base64'), c.getAuthTag().toString('base64'), data.toString('base64'), t, t);
  for (const s of q.srvList.all()) if (s.secret === name) forget(s.name);
}
function getSecret(name, domain) {
  const row = q.vaultGet.get(name);
  if (!row?.domain || row.domain !== domainOf(domain)) throw new Error('密钥不存在、未绑定或与目标域名不符');
  const d = crypto.createDecipheriv('aes-256-gcm', KEY, Buffer.from(row.iv, 'base64'), { authTagLength: 16 });
  d.setAAD(Buffer.from(JSON.stringify([name, row.domain])));
  d.setAuthTag(Buffer.from(row.tag, 'base64'));
  return Buffer.concat([d.update(Buffer.from(row.data, 'base64')), d.final()]).toString('utf8');
}

// ---------- MCP 客户端 ----------
// 两种协议都认：
//  - Streamable HTTP（新）：POST 到地址，回 JSON 或 SSE
//  - HTTP+SSE（老，2024-11-05）：先 GET 地址拿一条 endpoint 事件（消息地址），之后 POST 到消息地址，结果从那条 SSE 流里回来
// 地址以 /sse 结尾（问号前）就直接用老协议；否则先试新协议，404/405 再退回老协议
// HTTP 握手、重试、SSE 订阅和消息投递共用逐跳域名核对。
const sessions = new Map();
let rpcId = 1;
function checkHeader(h) {
  if (typeof h === 'string' && /^\?[A-Za-z0-9_.-]{1,64}$/.test(h)) return; // 「?key」= 密钥放查询参数（老 HTTP+SSE 服务如 velvo relay 要用，用户 2026-12-29 恢复）
  if (typeof h !== 'string' || !/^(?:authorization|api-key|x-[a-z0-9_-]{1,62})$/i.test(h) || /^x-(?:forwarded|original|rewrite|http-method|real-ip)/i.test(h)) throw new Error('认证位置可用 Authorization、Api-Key、X- 开头的认证请求头或 ?key 查询参数');
}
function revision(srv) {
  return fingerprint([srv, srv?.secret ? q.vaultGet.get(srv.secret)?.iv : null]);
}
function checked(srv) {
  if (!srv?.enabled) throw new Error('服务器已停用');
  const u = target(srv.url);
  checkHeader(srv.header);
  if (srv.secret) getSecret(srv.secret, u.hostname);
  return { ...srv, rev: revision(srv) };
}
function assertCurrent(srv) {
  if (!srv.rev || srv.rev !== revision(q.srvGet.get(srv.name))) throw new Error('配置已变更，请重新操作');
}
// 每跳用未注入密钥的地址解析 Location；请求头和查询参数都重新构造。
async function request(srv, url, body, session, signal = AbortSignal.timeout(TIMEOUT_MS)) {
  let current = target(url, true);
  let payload = body && JSON.stringify(body);
  const param = srv.header.startsWith('?') ? srv.header.slice(1) : null;
  for (let redirects = 0; ; redirects++) {
    assertCurrent(srv);
    const dest = new URL(current);
    const headers = { Accept: body ? 'application/json, text/event-stream' : 'text/event-stream' };
    if (payload) headers['Content-Type'] = 'application/json';
    if (session?.sid && session.origin === dest.origin) headers['Mcp-Session-Id'] = session.sid;
    if (srv.secret) {
      const domain = target(srv.url).hostname; // checked 已验证与保险柜的精确域名相同。
      if (param) dest.searchParams.delete(param);
      if (domain === dest.hostname) {
        const value = getSecret(srv.secret, domain);
        if (param) dest.searchParams.set(param, value);
        else headers[srv.header] = srv.header.toLowerCase() === 'authorization' && !/^\w+\s/.test(value) ? `Bearer ${value}` : value;
      } else {
        // Location 可能照抄上一步的查询串，甚至换了参数名。
        const secret = getSecret(srv.secret, domain);
        for (const [name, value] of [...dest.searchParams]) {
          if (value.includes(secret) || name.includes(secret)) dest.searchParams.delete(name);
        }
      }
    }
    const res = await fetch(dest.href, { headers, redirect: 'manual', signal,
      ...(payload ? { method: 'POST', body: payload } : { method: 'GET' }) });
    const location = res.headers.get('location');
    if (!location || ![301, 302, 303, 307, 308].includes(res.status)) return { res, url: current };
    await res.body?.cancel();
    if (redirects >= 20) throw new Error('MCP 重定向次数过多');
    const next = new URL(location, current);
    next.hash = '';
    if (next.origin !== current.origin) {
      const transient = new Set(session?.post ? new URL(session.post).searchParams.values() : []);
      if (session?.sid) transient.add(session.sid);
      for (const [name, value] of [...next.searchParams]) if (transient.has(value)) next.searchParams.delete(name);
    }
    current = target(next.href, true);
    if (res.status !== 307 && res.status !== 308) payload = null;
  }
}
// 工具失败时保留错误原文，只替换实际凭据。正常结果仍按原逻辑检查 schema、图片等字段。
function safeResult(result, srv, session) {
  assertCurrent(srv);
  if (result?.isError) {
    const { upstreamFailure } = require('./openai');
    const secrets = errorSecrets(srv, session);
    const text = result.content?.map(part => part.type === 'text' ? part.text : JSON.stringify(part)).join('\n') || JSON.stringify(result);
    return { isError: true, content: [{ type: 'text', text: upstreamFailure('', text, secrets) }] };
  }
  const values = [session.sid];
  if (srv.secret) {
    const v = getSecret(srv.secret, target(srv.url).hostname);
    values.push(v, v.replace(/^\w+\s+/, ''));
  }
  if (session.post) values.push(...new URL(session.post).searchParams.values());
  const needles = new Set();
  for (const v of values.filter(Boolean)) {
    for (const x of [v, encodeURIComponent(v), encodeURIComponent(v).replace(/%20/g, '+'), Buffer.from(v).toString('base64'), Buffer.from(v).toString('base64url')]) needles.add(x);
  }
  function scan(x) {
    if (typeof x === 'string') {
      for (const n of needles) if (x.includes(n)) throw new Error('服务返回了凭据，已拦截');
    } else if (x && typeof x === 'object') {
      for (const [k, v] of Object.entries(x)) { scan(k); scan(v); }
    }
  }
  if (needles.size) scan(result);
  return result;
}
function showUrl(u) {
  try { return target(u).origin; } catch { return '旧地址不可用，请重新配置'; }
}
function parseSse(text, onEvent) {
  for (const chunk of text.split(/\r?\n\r?\n/)) {
    if (!chunk.trim()) continue;
    let ev = 'message'; const data = [];
    for (const l of chunk.split(/\r?\n/)) {
      if (l.startsWith('event:')) ev = l.slice(6).trim();
      else if (l.startsWith('data:')) data.push(l.slice(5).replace(/^ /, ''));
    }
    onEvent(ev, data.join('\n'));
  }
}
async function readRpc(res, id) {
  const ct = res.headers.get('content-type') || '';
  const text = await res.text();
  if (ct.includes('text/event-stream')) {
    let last = null;
    parseSse(text, (ev, data) => { if (last && last.id === id) return; try { const j = JSON.parse(data); if (j.id === id || (j.id == null && (j.result || j.error))) last = j; } catch {} });
    if (!last) throw new Error('MCP 回包里没有结果');
    return last;
  }
  if (!text) return null;
  return JSON.parse(text);
}
function post(srv, body, session) {
  return request(srv, srv.url, body, session);
}
function errorSecrets(srv, session = {}) {
  const secrets = [session.sid];
  if (srv.secret) {
    assertCurrent(srv);
    const value = getSecret(srv.secret, target(srv.url).hostname);
    secrets.push(value, value.replace(/^\w+\s+/, ''));
  }
  return secrets;
}
function rpcError(label, detail, srv, session) {
  return new Error(require('./openai').upstreamFailure(label, detail, errorSecrets(srv, session)));
}
async function httpError(res, srv, session) {
  return rpcError(`HTTP ${res.status}`, await res.text().catch(() => ''), srv, session);
}
function explain(e, srv) {
  const { upstreamFailure, connectionFailure } = require('./openai');
  if (srv?.rev && srv.rev !== revision(q.srvGet.get(srv.name))) return '配置已变更，请重新操作';
  const secrets = srv?.rev ? errorSecrets(srv, sessions.get(srv.name)) : [];
  if (e instanceof TypeError || e.name === 'TimeoutError') return connectionFailure('MCP 连接失败', e, secrets);
  return upstreamFailure('', e.message, secrets);
}
const INIT = { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: B.mcpClientName, version: '1.0' } };
const isSseUrl = (u) => { try { return /\/sse\/?$/.test(new URL(u).pathname); } catch { return false; } };

// --- 老协议：长连着一条 SSE 流 ---
async function connectSse(srv) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), 15000);
  let res, url;
  try {
    ({ res, url } = await request(srv, srv.url, null, null, ctrl.signal));
    if (!res.ok || !res.body) throw await httpError(res, srv);
  } catch (e) { clearTimeout(timer); ctrl.abort(); throw e; }
  const s = { mode: 'sse', rev: srv.rev, ctrl, pending: new Map(), post: null };
  let gotEndpoint, failEndpoint;
  const endpointP = new Promise((r, j) => { gotEndpoint = r; failEndpoint = j; });
  const reader = res.body.getReader(); const dec = new TextDecoder();
  (async () => {
    let buf = '';
    try {
      for (;;) {
        const { value, done } = await reader.read();
        if (done) break;
        buf += dec.decode(value, { stream: true }).replace(/\r\n?/g, '\n');
        const cut = buf.lastIndexOf('\n\n');
        if (cut < 0) continue;
        const head = buf.slice(0, cut + 2); buf = buf.slice(cut + 2);
        parseSse(head, (ev, data) => {
          if (ev === 'endpoint') {
            const u = target(new URL(data.trim(), url).href, true);
            if (s.post || u.origin !== url.origin) throw new Error('SSE 消息地址与订阅站点不一致');
            s.post = u.href; gotEndpoint(); return;
          }
          try { const j = JSON.parse(data); const p = j.id != null && s.pending.get(j.id); if (p) { s.pending.delete(j.id); p.resolve(j); } } catch {}
        });
      }
    } catch {}
    ctrl.abort(); failEndpoint(new Error('SSE 地址无效或连接中断'));
    // 流断了：等着的都报错，下次调用重连
    for (const p of s.pending.values()) p.reject(new Error('SSE 连接断了'));
    s.pending.clear();
    if (sessions.get(srv.name) === s) sessions.delete(srv.name);
  })();
  try {
    await endpointP; clearTimeout(timer);
    const r = await sseCall(srv, s, 'initialize', INIT);
    if (r.error) throw rpcError('初始化失败', r.error, srv, s);
    await ssePost(srv, s, { jsonrpc: '2.0', method: 'notifications/initialized' });
    assertCurrent(srv);
    sessions.set(srv.name, s);
    return s;
  } catch (e) { clearTimeout(timer); ctrl.abort(); throw e; }
}
async function ssePost(srv, s, body) {
  if (!s.post || s.ctrl.signal.aborted) throw new Error('SSE 会话已关闭');
  const { res } = await request(srv, s.post, body, s);
  if (!res.ok) throw await httpError(res, srv, s);
  await res.text();
}
async function sseCall(srv, s, method, params) {
  const id = rpcId++;
  const p = new Promise((resolve, reject) => {
    const t = setTimeout(() => { s.pending.delete(id); const e = new Error('超时'); e.name = 'TimeoutError'; reject(e); }, TIMEOUT_MS);
    s.pending.set(id, { resolve: (v) => { clearTimeout(t); resolve(v); }, reject: (e) => { clearTimeout(t); reject(e); } });
  });
  try { return (await Promise.all([p, ssePost(srv, s, { jsonrpc: '2.0', id, method, params })]))[0]; }
  finally { s.pending.get(id)?.resolve(null); s.pending.delete(id); }
}

// --- 新协议 ---
async function connectHttp(srv) {
  const id = rpcId++;
  const { res, url } = await post(srv, { jsonrpc: '2.0', id, method: 'initialize', params: INIT });
  if (res.status === 404 || res.status === 405) { await res.text().catch(() => {}); return null; } // 可能是老协议
  if (!res.ok) throw await httpError(res, srv);
  const sid = res.headers.get('mcp-session-id') || null;
  const s = { mode: 'http', sid, origin: url.origin, rev: srv.rev };
  const j = await readRpc(res, id);
  if (!j?.result || j.error) throw rpcError('初始化失败', j?.error, srv, s);
  const { res: ack } = await post(srv, { jsonrpc: '2.0', method: 'notifications/initialized' }, s);
  if (!ack.ok) throw await httpError(ack, srv, s);
  await ack.text();
  assertCurrent(srv);
  sessions.set(srv.name, s);
  return s;
}
async function connect(srv) {
  const old = sessions.get(srv.name);
  if (old && old.ctrl) old.ctrl.abort();
  sessions.delete(srv.name);
  if (isSseUrl(srv.url)) return connectSse(srv);
  const s = await connectHttp(srv);
  return s || connectSse(srv);
}
async function rpc(srv, method, params, retried) {
  let s = sessions.get(srv.name);
  if (!s || s.rev !== srv.rev) s = await connect(srv);
  if (s.mode === 'sse') {
    const j = await sseCall(srv, s, method, params);
    if (j.error) throw rpcError('工具请求失败', j.error, srv, s);
    return safeResult(j.result, srv, s);
  }
  const id = rpcId++;
  const { res } = await post(srv, { jsonrpc: '2.0', id, method, params }, s);
  if ([400, 401, 404].includes(res.status) && !retried && s.sid) {
    sessions.delete(srv.name);
    // 只读的工具目录允许重试；实际调用绝不自动重放。
    if (method === 'tools/list') return rpc(srv, method, params, true);
  }
  if (!res.ok) throw await httpError(res, srv, s);
  const j = await readRpc(res, id);
  if (!j || j.error) throw rpcError('工具请求失败', j?.error, srv, s);
  return safeResult(j.result, srv, s);
}
function forget(name) { const s = sessions.get(name); if (s && s.ctrl) s.ctrl.abort(); sessions.delete(name); }

// ---------- 给助手的工具 ----------
function hasServers() { return q && q.srvCount.get().n > 0; }
// 2026-12-30：每轮提示里告诉助手现在接了哪些 MCP（只给名字）
function serverNames() { return q ? q.srvList.all().filter((r) => r.enabled).map((r) => r.name) : []; }
function toolDefs() {
  if (!q) return [];
  const base = [
    {
      name: 'mcp_list_servers',
      description: '列出已接的 MCP 服务器（名字、地址、用哪个密钥）和保险柜里有哪些密钥（只有名字）。要用 MCP 先调这个看有哪些。',
      input_schema: { type: 'object', properties: {} },
    },
    {
      name: 'vault_request',
      description: '在聊天里显示填密钥卡。填写后加密存进保险柜，在 mcp_add_server 的 secret 中引用这个名字。',
      input_schema: {
        type: 'object',
        properties: {
          name: { type: 'string', description: '存进保险柜用的名字，字母数字和 _ . -，如 github-token' },
          domain: { type: 'string', description: '唯一允许使用密钥的 HTTPS 裸域名，例如 api.example.com，不能用通配符' },
          label: { type: 'string', description: `卡片上给${B.she}看的标题，如「GitHub 的 token」` },
          note: { type: 'string', description: '可选：一句话说明去哪拿、要什么权限' },
        },
        required: ['name', 'label', 'domain'],
      },
    },
    {
      name: 'mcp_add_server',
      description: '新增或更新 MCP 服务器。新增时填 name 和 url，更新已有服务器可仅填 name 和要改的字段。secret 填绑定目标域名的保险柜密钥名，空字符串表示移除引用。',
      input_schema: {
        type: 'object',
        properties: {
          name: { type: 'string', description: '服务器名，字母数字和 _ . -' },
          url: { type: 'string', description: 'HTTPS MCP 地址，不带账号、查询参数或片段' },
          secret: { type: 'string', description: '可选：保险柜里的密钥名，不是密钥值' },
          header: { type: 'string', description: '认证请求头，默认 Authorization，也可用 Api-Key、X-Api-Key 或 ?key 查询参数' },
        },
        required: ['name'],
      },
    },
  ];
  // 五个工具一直都给（同一轮里刚接上的服务器马上能用；工具列表固定也不破前缀缓存）
  return [
    ...base,
    {
      name: 'mcp_list_tools',
      description: '看某个 MCP 服务器有哪些工具和参数格式（服务器名用 mcp_list_servers 查）。调 mcp_call 之前先看一次，别猜参数。',
      input_schema: { type: 'object', properties: { server: { type: 'string', description: '服务器名' } }, required: ['server'] },
    },
    {
      name: 'mcp_call',
      description: '调用某个 MCP 服务器上的一个工具。arguments 照 mcp_list_tools 给的 inputSchema 填。密钥服务器会自己带上，你看不到也不用管。',
      input_schema: {
        type: 'object',
        properties: {
          server: { type: 'string', description: '服务器名' },
          tool: { type: 'string', description: '工具名' },
          arguments: { type: 'object', description: '工具参数（一个 JSON 对象，没有参数就给 {}）' },
        },
        required: ['server', 'tool'],
      },
    },
  ];
}
function cut(s) { s = String(s); return s.length > MAX_RESULT ? s.slice(0, MAX_RESULT) + `\n…（太长，后面略去 ${s.length - MAX_RESULT} 字）` : s; }

function config(input, inline = false) {
  const name = String(input.name || '').trim();
  const u = target(input.url);
  const secret = input.secret || (inline ? name : null);
  const header = input.header ?? 'Authorization';
  checkHeader(header);
  if (!NAME_RE.test(name) || (secret && (typeof secret !== 'string' || !NAME_RE.test(secret)))) throw new Error('名字只能是字母数字和 _ . -，最多64个');
  if (inline && q.vaultGet.get(secret)) throw new Error('同名密钥已存在，请选择已有密钥或另取名字');
  if (secret && !inline) {
    try { getSecret(secret, u.hostname); } catch { throw new Error('密钥不可用、未绑定或目标域名不符，请在保险柜核对'); }
  }
  return { name, url: u.href, secret, header, domain: u.hostname };
}
function saveConfig(c, enabled = true) {
  q.srvPut.run(c.name, c.url, c.secret, c.header, enabled ? 1 : 0, Date.now());
  forget(c.name);
}

// 返回 { text, isError, content?, block? }；block 只给已登录的界面。
async function run(b, context = {}) {
  const ctx = { ...context, toolId: b.id };
  const input = b.input || {};
  if (b.name === 'mcp_list_servers') {
    const rows = q.srvList.all();
    const keys = q.vaultList.all().map((v) => v.name);
    const a = rows.length ? rows.map((r) => `${r.name}  ${showUrl(r.url)}${r.secret ? `  密钥：${r.secret}` : ''}${r.enabled ? '' : '（已停用）'}`).join('\n') : '还没有接任何 MCP 服务器。';
    return { text: `${a}\n\n保险柜：${keys.length ? keys.join('、') : '空'}` };
  }
  if (b.name === 'vault_request') {
    const name = String(input.name || '').trim();
    const label = String(input.label || '').trim().slice(0, 60) || name;
    if (!NAME_RE.test(name)) return { text: 'name 只能是字母数字和 _ . -，最多 64 个。', isError: true };
    const note = String(input.note || '').trim().slice(0, 200);
    try {
      const domain = domainOf(input.domain);
      if (q.vaultGet.get(name)) return { text: `同名密钥已存在，请使用已有密钥或请${B.userRef}在保险柜中手动更新。`, isError: true };
      return requestSecret(ctx, { name, label, note, domain });
    } catch (e) { return { text: e.message, isError: true }; }
  }
  if (b.name === 'mcp_add_server') {
    try {
      const old = q.srvGet.get(String(input.name || '').trim());
      const c = config({ url: old?.url, header: old?.header, secret: old?.secret, ...input });
      saveConfig(c, !old || !!old.enabled);
      return { text: `已${old ? '更新' : '接入'} MCP 服务器「${c.name}」（${showUrl(c.url)}${c.secret ? `，密钥 ${c.secret}` : ''}）。可以用 mcp_list_tools 看工具。` };
    } catch (e) { return { text: e.message, isError: true }; }
  }
  let srv = q.srvGet.get(String(input.server || ''));
  if (!srv) return { text: `没有叫「${input.server || ''}」的 MCP 服务器。先调 mcp_list_servers 看看。`, isError: true };
  if (!srv.enabled) return { text: `「${srv.name}」已停用。`, isError: true };
  try {
    srv = checked(srv);
    if (b.name === 'mcp_list_tools') {
      const r = await rpc(srv, 'tools/list', {});
      const tools = (r && r.tools) || [];
      if (!tools.length) return { text: `「${srv.name}」没有工具。` };
      return { text: cut(tools.map((t) => `## ${t.name}\n${t.description || ''}\n参数：${JSON.stringify(t.inputSchema || {})}`).join('\n\n')) };
    }
    if (b.name === 'mcp_call') {
      const tool = String(input.tool || '');
      if (!tool) return { text: '没填 tool。', isError: true };
      let args = input.arguments;
      if (typeof args === 'string') { try { args = JSON.parse(args); } catch { return { text: 'arguments 要是 JSON 对象。', isError: true }; } }
      if (args == null) args = {};
      if (typeof args !== 'object' || Array.isArray(args)) return { text: 'arguments 要是 JSON 对象。', isError: true };
      const r = await rpc(srv, 'tools/call', { name: tool, arguments: args });
      const parts = (r && r.content) || [];
      const content = []; let total = 0;
      for (const c of parts) {
        if (c.type === 'image' && c.data) content.push({ type: 'image', source: { type: 'base64', media_type: c.mimeType || 'image/png', data: c.data } });
        else {
          const t = c.type === 'text' ? c.text : c.type === 'resource' ? (c.resource && (c.resource.text || c.resource.uri)) : JSON.stringify(c);
          const room = Math.max(0, MAX_RESULT - total);
          const s = String(t ?? ''); total += s.length;
          content.push({ type: 'text', text: s.length > room ? s.slice(0, room) + `\n…（太长，略去 ${s.length - room} 字）` : s });
        }
      }
      if (!content.length && r && r.structuredContent) content.push({ type: 'text', text: cut(JSON.stringify(r.structuredContent)) });
      if (!content.length) content.push({ type: 'text', text: '（工具没有返回内容）' });
      const text = content.filter((c) => c.type === 'text').map((c) => c.text).join('\n');
      return { text, content, isError: !!(r && r.isError) };
    }
  } catch (e) {
    return { text: `「${srv.name}」出错：${explain(e, srv)}`, isError: true };
  }
  return { text: '未知工具', isError: true };
}

// ---------- 管理接口（要登录；只返回名字，不返回密钥值） ----------
// GET    /api/mcp                    → { servers: [{name,url,secret,header,enabled}], vault: [{name,updated_at}] }
// POST   /api/mcp/servers            {name, url, secret?, header?, enabled?, secret_value?}  secret_value 给了就顺手存进保险柜（名字=secret 或服务器名）
// DELETE /api/mcp/servers/<name>
// POST   /api/mcp/servers/<name>/test → 握手 + tools/list，返回工具名
// POST   /api/vault                  {name, value, domain, request_id?}
// DELETE /api/vault/<name>           （有服务器在用时拒绝）
async function handleApi(req, res, p, readJson, sendJson) {
  // 原地址只用于查询或取消填密钥卡。实际填写仍由 /api/vault 处理。
  const match = /^\/api\/approvals\/([A-Za-z0-9_-]{24})$/.exec(p);
  if (match) {
    const body = req.method === 'POST' ? await readJson(req, 1024) : null;
    const r = secretRequests.get(match[1]);
    if (!r) sendJson(res, 410, { error: '填密钥请求已过期', status: 'expired' });
    else if (req.method === 'GET') sendJson(res, 200, { ...r.card, status: statusOf(r) });
    else if (statusOf(r) !== 'pending') sendJson(res, 409, { error: '申请已处理或过期' });
    else if (body?.approve === false) {
      r.status = 'denied';
      sendJson(res, 200, { ok: true, status: r.status });
    } else sendJson(res, 400, { error: '请在卡片里填写密钥' });
    return true;
  }
  if (!p.startsWith('/api/mcp') && !p.startsWith('/api/vault')) return false;
  if (p === '/api/mcp' && req.method === 'GET') {
    sendJson(res, 200, { servers: q.srvList.all().map((s) => ({ ...s, url: showUrl(s.url), enabled: !!s.enabled })), vault: q.vaultList.all() });
    return true;
  }
  if (p === '/api/mcp/servers' && req.method === 'POST') {
    const b = await readJson(req, 64 * 1024);
    try {
      const inline = b.secret_value != null;
      const c = config(b, inline);
      db.exec('BEGIN IMMEDIATE');
      try {
        if (inline) putSecret(c.secret, b.secret_value, c.domain);
        saveConfig(c, b.enabled !== false);
        db.exec('COMMIT');
      } catch (e) { db.exec('ROLLBACK'); throw e; }
    } catch (e) { sendJson(res, 400, { error: e.message }); return true; }
    sendJson(res, 200, { ok: true });
    return true;
  }
  if (p.startsWith('/api/mcp/servers/') && p.endsWith('/test') && req.method === 'POST') {
    const name = decodeURIComponent(p.slice('/api/mcp/servers/'.length, -'/test'.length));
    let srv = q.srvGet.get(name);
    if (!srv) { sendJson(res, 404, { error: '没有这个服务器' }); return true; }
    try { forget(name); srv = checked(srv); const r = await rpc(srv, 'tools/list', {}); sendJson(res, 200, { ok: true, tools: ((r && r.tools) || []).map((t) => t.name) }); }
    catch (e) { sendJson(res, 200, { ok: false, error: explain(e, srv) }); }
    return true;
  }
  if (p.startsWith('/api/mcp/servers/') && req.method === 'DELETE') {
    const seg = decodeURIComponent(p.slice('/api/mcp/servers/'.length));
    q.srvDel.run(seg); forget(seg);
    sendJson(res, 200, { ok: true });
    return true;
  }
  if (p === '/api/vault' && req.method === 'POST') {
    const b = await readJson(req, 64 * 1024);
    const name = String(b.name || '').trim();
    if (!NAME_RE.test(name)) { sendJson(res, 400, { error: '名字只能是字母数字和 _ . -，最多 64 个' }); return true; }
    if (typeof b.value !== 'string' || !b.value) { sendJson(res, 400, { error: '没有值' }); return true; }
    try {
      const r = b.request_id == null ? null : secretRequests.get(b.request_id);
      if (b.request_id != null && (statusOf(r) !== 'pending' || r.card.type !== 'secret_req' || r.card.name !== name || r.card.domain !== domainOf(b.domain) || q.vaultGet.get(name))) throw new Error('申请已失效、绑定不符或同名密钥已存在');
      putSecret(name, b.value, b.domain);
      if (r) r.status = 'approved';
    } catch (e) { sendJson(res, 400, { error: e.message }); return true; }
    sendJson(res, 200, { ok: true });
    return true;
  }
  if (p.startsWith('/api/vault/') && req.method === 'DELETE') {
    const seg = decodeURIComponent(p.slice('/api/vault/'.length));
    const users = q.srvList.all().filter((s) => s.secret === seg).map((s) => s.name);
    if (users.length) { sendJson(res, 409, { error: `还有服务器在用：${users.join('、')}` }); return true; }
    q.vaultDel.run(seg);
    sendJson(res, 200, { ok: true });
    return true;
  }
  return false;
}

// 老记录中的 approval_req 和填密钥卡一样不参与模型历史重放。
const isBlock = (b) => b && (b.type === 'secret_req' || b.type === 'approval_req');
module.exports = { init, NAMES, toolDefs, serverNames, run, handleApi, isBlock, _test: { putSecret, getSecret } };


