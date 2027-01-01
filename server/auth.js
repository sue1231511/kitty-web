// 鉴权工具：HMAC 签名 token（登录 token 与设备 token 共用一套签名，用 kind 区分）
'use strict';
const crypto = require('node:crypto');

const SESSION_SECRET = process.env.SESSION_SECRET || '';

function sign(data) {
  return crypto.createHmac('sha256', SESSION_SECRET).update(data).digest('base64url');
}
// kind: 'user'（网页/侧边栏登录）或 'device'（远程模式的设备，只能连 /ws/device）
function issueToken(kind, days, extra = {}) {
  const payload = Buffer.from(JSON.stringify({ k: kind, exp: Date.now() + days * 86400e3, n: crypto.randomBytes(8).toString('hex'), ...extra })).toString('base64url');
  return payload + '.' + sign(payload);
}
// 返回 payload 对象或 null
function verifyToken(tok, kind) {
  if (!tok || typeof tok !== 'string' || !tok.includes('.')) return null;
  const [payload, sig] = tok.split('.');
  const a = Buffer.from(sig || ''), b = Buffer.from(sign(payload));
  if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) return null;
  try {
    const p = JSON.parse(Buffer.from(payload, 'base64url').toString());
    if (typeof p.exp !== 'number' || p.exp <= Date.now()) return null;
    if (kind && p.k !== kind) return null;
    return p;
  } catch { return null; }
}
// 定长比较两个字符串（先 sha256，避免长度泄露）
function safeEqual(x, y) {
  const a = crypto.createHash('sha256').update(String(x || '')).digest();
  const b = crypto.createHash('sha256').update(String(y || '')).digest();
  return crypto.timingSafeEqual(a, b);
}
const sha256 = (s) => crypto.createHash('sha256').update(String(s)).digest('hex');

module.exports = { issueToken, verifyToken, safeEqual, sha256 };
