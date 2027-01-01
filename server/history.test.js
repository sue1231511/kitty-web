'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { DatabaseSync } = require('node:sqlite');
const { historyReader, withImageRefs, imageAt, imageSize } = require('./history');

function fixture(t) {
  const db = new DatabaseSync(':memory:');
  t.after(() => db.close());
  db.exec(`CREATE TABLE messages(id INTEGER PRIMARY KEY,session_id TEXT,parent_id INTEGER,active_child INTEGER,role TEXT,content TEXT,created_at INTEGER);
    CREATE TABLE sessions(id TEXT PRIMARY KEY,active_root INTEGER);
    CREATE INDEX parents ON messages(session_id,parent_id);
    INSERT INTO sessions VALUES ('A',1),('B',105),('C',NULL);`);
  const insert = db.prepare("INSERT INTO messages VALUES (?,'A',?,?,'user',?,1)");
  for (let i = 1; i <= 103; ++i) insert.run(i, i === 1 ? null : i - 1, i + 1, '[]');
  insert.run(104, 80, null, '[]');
  db.exec("INSERT INTO messages VALUES(105,'B',NULL,NULL,'user','[]',1)");
  const h = historyReader(db);
  return { db, h, page: params => h.page('A', new URLSearchParams(params)) };
}

test('pages are consecutive on the selected branch with siblings, gaps and an exclusive cursor', t => {
  const { h, page } = fixture(t);
  const a = page('limit=40');
  assert.equal(a.sig, '104:103');
  assert.equal(a.messages[0].id, 64);
  assert.deepEqual(a.messages.find(x => x.id === 81).siblings, [81,104]);
  const b = page('before=64&limit=40');
  const c = page('before=24&limit=40');
  assert.equal(a.has_more && b.has_more, true);
  assert.equal(c.has_more, false);
  assert.deepEqual([...c.messages,...b.messages,...a.messages].map(x => x.id), Array.from({ length: 103 }, (_,i) => i+1));
  assert.equal(h.status('C').leaf, 0);
  assert.equal(page('before=105').reset, true);
  assert.equal(page('before=104').reset, true);
});

test('older bodies are never parsed, including during incremental sync', t => {
  const { db, page } = fixture(t);
  db.exec("UPDATE messages SET content='not JSON' WHERE id < 64 OR id=104");
  assert.equal(page('limit=40').messages.length, 40);
  assert.deepEqual(page('after=101&limit=40').messages.map(x => x.id), [102,103]);
  assert.equal(page('after=5&limit=40').reset, true);
  assert.deepEqual(page('after=103&limit=40').messages, []);
});

test('branch change invalidates old cursors and follows the new leaf', t => {
  const { db, h, page } = fixture(t);
  assert.equal(h.status('A').leaf, 103);
  h.activate('A', 104);
  assert.deepEqual(h.ancestors('A', 104).slice(-3), [79, 80, 104]);
  assert.equal(page('before=100').reset, true);
  assert.equal(page('after=103&limit=40').reset, true);
  assert.deepEqual(page('limit=2').messages.map(x => x.id), [80,104]);
});


test('image refs keep order across top-level and tool_result images, never mutate input, and read sizes', () => {
  const png = Buffer.alloc(33); png.writeUInt32BE(0x89504e47, 0); png.write('IHDR', 12, 'ascii'); png.writeUInt32BE(3, 16); png.writeUInt32BE(2, 20);
  const gif = Buffer.from('GIF89a\x05\x00\x07\x00', 'latin1');
  const jpg = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x04, 0, 0, 0xff, 0xc0, 0x00, 0x11, 0x08, 0x00, 0x09, 0x00, 0x0b, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
  const img = (b, t = 'image/png') => ({ type: 'image', source: { type: 'base64', media_type: t, data: b.toString('base64') } });
  const msgs = [{ id: 7, content: [img(png), { type: 'tool_result', content: [{ type: 'text', text: 'x' }, img(gif, 'image/gif')] }, img(jpg, 'image/jpeg'),
    { type: 'image', source: { type: 'url', url: 'https://x/y.png' } }] }, { id: 8, content: [{ type: 'text', text: 'hi' }] }];
  const before = JSON.stringify(msgs);
  const out = withImageRefs(msgs);
  assert.equal(JSON.stringify(msgs), before);
  assert.equal(out[1], msgs[1]);
  assert.deepEqual(out[0].content[0], { type: 'image', ref: { message_id: 7, index: 0 }, media_type: 'image/png', width: 3, height: 2 });
  assert.deepEqual(out[0].content[1].content[1], { type: 'image', ref: { message_id: 7, index: 1 }, media_type: 'image/gif', width: 5, height: 7 });
  assert.deepEqual(out[0].content[2], { type: 'image', ref: { message_id: 7, index: 2 }, media_type: 'image/jpeg', width: 11, height: 9 });
  assert.deepEqual(out[0].content[3], msgs[0].content[3]);
  assert.equal(imageAt(msgs[0].content, 1).data, gif.toString('base64'));
  assert.equal(imageAt(msgs[0].content, 3), null);
  assert.equal(imageAt('text', 0), null);
  assert.equal(imageSize('not an image'), null);
});
