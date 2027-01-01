'use strict';

// Page backwards from the active leaf. Don't load other branches or parse older attachments.
function historyReader(db) {
  const next = db.prepare(`SELECT id, active_child FROM messages
    WHERE session_id = ? AND parent_id IS ? ORDER BY id DESC LIMIT 1`);
  const selected = db.prepare(`SELECT id, active_child FROM messages
    WHERE id = ? AND session_id = ? AND parent_id IS ?`);
  const root = db.prepare('SELECT active_root FROM sessions WHERE id = ?');
  const row = db.prepare(`SELECT id, parent_id, role, content, created_at FROM messages WHERE session_id = ? AND id = ?`);
  const siblings = db.prepare('SELECT id FROM messages WHERE session_id = ? AND parent_id IS ? ORDER BY id');
  const stamp = db.prepare('SELECT COUNT(*) AS n, MAX(id) AS last_id FROM messages WHERE session_id = ?');
  // A branch stays selected until activatePath (including insertNode) changes it. Cache only ids.
  const leaves = new Map();
  function leaf(sid) {
    if (leaves.has(sid)) return leaves.get(sid);
    let parent = null;
    let choice = root.get(sid)?.active_root;
    for (;;) {
      const item = (choice && selected.get(choice, sid, parent)) || next.get(sid, parent);
      if (!item || item.id <= (parent ?? 0)) break;
      parent = item.id;
      choice = item.active_child;
    }
    if (leaves.size >= 512) leaves.delete(leaves.keys().next().value);
    leaves.set(sid, parent || 0);
    return parent || 0;
  }
  function status(sid) {
    const { n, last_id } = stamp.get(sid);
    const id = leaf(sid);
    return { count: n, last_id: last_id || 0, leaf: id, sig: `${n}:${id}` };
  }
  const ancestor = db.prepare(`WITH RECURSIVE chain(id,parent_id) AS (
    SELECT id,parent_id FROM messages WHERE session_id = ?1 AND id = ?2
    UNION ALL SELECT m.id,m.parent_id FROM messages m JOIN chain c ON m.id = c.parent_id
    WHERE m.session_id = ?1 AND m.id < c.id AND c.id > ?3
  ) SELECT parent_id FROM chain WHERE id = ?3`);
  function page(sid, params) {
    const limit = Math.max(1, Math.min(100, Number.parseInt(params.get('limit'), 10) || 40));
    const cursorId = key => {
      const value = Number(params.get(key));
      return Number.isSafeInteger(value) && value > 0 ? value : 0;
    };
    const before = cursorId('before');
    const after = cursorId('after');
    const { leaf, sig } = status(sid);
    let cursor = leaf;
    if (before > 0) {
      const anchor = ancestor.get({ 1: sid, 2: leaf, 3: before });
      if (!anchor) return { messages: [], sig, reset: true, has_more: false };
      cursor = anchor.parent_id;
    }
    const messages = [];
    let bytes = 0;
    while (cursor && cursor > after && messages.length < limit) {
      const r = row.get(sid, cursor);
      if (!r) break;
      bytes += Buffer.byteLength(r.content);
      if (messages.length && bytes > 16 * 1024 * 1024) break;
      r.content = JSON.parse(r.content);
      r.siblings = siblings.all(sid, r.parent_id).map(x => x.id);
      messages.push(r);
      if (r.parent_id >= cursor) break;
      cursor = r.parent_id;
    }
    return { messages: messages.reverse(), sig, has_more: !!cursor, ...(after > 0 && cursor !== after ? { reset: true } : {}) };
  }
  // Updating a branch only touches its ancestors. The common append case writes one edge.
  const lineage = db.prepare(`WITH RECURSIVE chain(id,parent_id) AS (
    SELECT id,parent_id FROM messages WHERE session_id = ?1 AND id = ?2
    UNION ALL SELECT m.id,m.parent_id FROM messages m JOIN chain c ON m.id = c.parent_id
    WHERE m.session_id = ?1 AND m.id < c.id
  ) SELECT id,parent_id FROM chain`);
  const selectChild = db.prepare('UPDATE messages SET active_child=? WHERE id=? AND active_child IS NOT ?');
  const selectRoot = db.prepare('UPDATE sessions SET active_root=? WHERE id=? AND active_root IS NOT ?');
  function activate(sid, id, insertedParent) {
    const append = insertedParent !== undefined && (insertedParent == null || leaves.get(sid) === insertedParent);
    leaves.delete(sid);
    const chain = append ? [{ id, parent_id: insertedParent }] : lineage.all({ 1: sid, 2: id });
    for (const node of chain) {
      if (node.parent_id == null) selectRoot.run(node.id, sid, node.id);
      else selectChild.run(node.id, node.parent_id, node.id);
    }
    // Don't cache uncommitted insertions: a rollback must not leave a phantom leaf.
  }
  return { page, status, activate, ancestors: (sid, id) => lineage.all({ 1: sid, 2: id }).map(r => r.id).reverse() };
}

// ---------- 网页用的图片引用（2026-12-29 用户要求：切换会话不再整段下载 base64 图片） ----------
// 只在网页请求带 images=ref 时用：把消息 content 里 base64 图片块换成 {type:'image', ref:{message_id,index}, media_type, width?, height?}，
// 原图由 GET /api/messages/:id/images/:index 单独取。不带参数的旧协议（安卓 App）和发给网关/模型的内容都不经过这里。
// index：这条消息里第几张 base64 图（从 0 起），按顺序数顶层的 image 块和 tool_result 里的 image 块。
const isB64Image = (x) => !!x && x.type === 'image' && !!x.source && typeof x.source.data === 'string' && x.source.type !== 'url';
function eachB64Image(content, fn) {
  if (!Array.isArray(content)) return;
  let n = 0;
  for (const b of content) {
    if (isB64Image(b)) fn(b, n++);
    else if (b && b.type === 'tool_result' && Array.isArray(b.content)) for (const x of b.content) if (isB64Image(x)) fn(x, n++);
  }
}
function imageAt(content, index) {
  let hit = null;
  eachB64Image(content, (b, i) => { if (i === index) hit = { media_type: b.source.media_type || 'image/jpeg', data: b.source.data }; });
  return hit;
}
// 从 base64 开头读出宽高（PNG / JPEG / GIF / WebP），读不出就不带，网页照样能显示
function imageSize(b64) {
  let buf;
  try { buf = Buffer.from(String(b64).slice(0, 131072), 'base64'); } catch { return null; }
  const ok = (w, h) => (w > 0 && h > 0 ? { width: w, height: h } : null);
  if (buf.length >= 24 && buf.readUInt32BE(0) === 0x89504e47 && buf.toString('ascii', 12, 16) === 'IHDR') return ok(buf.readUInt32BE(16), buf.readUInt32BE(20));
  if (buf.length >= 10 && buf.toString('ascii', 0, 3) === 'GIF') return ok(buf.readUInt16LE(6), buf.readUInt16LE(8));
  if (buf.length >= 30 && buf.toString('ascii', 0, 4) === 'RIFF' && buf.toString('ascii', 8, 12) === 'WEBP') {
    const kind = buf.toString('ascii', 12, 16);
    if (kind === 'VP8X') return ok(1 + buf.readUIntLE(24, 3), 1 + buf.readUIntLE(27, 3));
    if (kind === 'VP8L') { const b = buf.readUInt32LE(21); return ok(1 + (b & 0x3fff), 1 + ((b >> 14) & 0x3fff)); }
    if (kind === 'VP8 ') return ok(buf.readUInt16LE(26) & 0x3fff, buf.readUInt16LE(28) & 0x3fff);
    return null;
  }
  if (buf.length >= 4 && buf[0] === 0xff && buf[1] === 0xd8) {
    let i = 2;
    while (i + 9 < buf.length) {
      if (buf[i] !== 0xff) { i++; continue; }
      const mk = buf[i + 1];
      if (mk === 0xff) { i++; continue; }
      if (mk === 0xd8 || mk === 0x01 || (mk >= 0xd0 && mk <= 0xd7)) { i += 2; continue; }
      const len = buf.readUInt16BE(i + 2);
      if (mk >= 0xc0 && mk <= 0xcf && mk !== 0xc4 && mk !== 0xc8 && mk !== 0xcc) return ok(buf.readUInt16BE(i + 7), buf.readUInt16BE(i + 5));
      if (len < 2) return null;
      i += 2 + len;
    }
  }
  return null;
}
function refBlock(b, mid, index) {
  const out = { type: 'image', ref: { message_id: mid, index }, media_type: b.source.media_type || 'image/jpeg' };
  const size = imageSize(b.source.data);
  if (size) Object.assign(out, size);
  return out;
}
// 返回新的 messages 数组，不改原对象；没有 base64 图的消息原样返回
function withImageRefs(messages) {
  return (messages || []).map((m) => {
    if (!m || !Array.isArray(m.content)) return m;
    let any = false;
    eachB64Image(m.content, () => { any = true; });
    if (!any) return m;
    let n = 0;
    const swap = (x) => (isB64Image(x) ? refBlock(x, m.id, n++) : x);
    const content = m.content.map((b) => {
      if (isB64Image(b)) return swap(b);
      if (b && b.type === 'tool_result' && Array.isArray(b.content)) return { ...b, content: b.content.map(swap) };
      return b;
    });
    return { ...m, content };
  });
}

module.exports = { historyReader, withImageRefs, imageAt, imageSize };

