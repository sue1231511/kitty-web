'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { DatabaseSync } = require('node:sqlite');

// 在内存里记录每次发往插件的指令，不连接浏览器或真实设备。
function fixture(t) {
  const db = new DatabaseSync(':memory:');
  t.after(() => db.close());
  const sandbox = { module: { exports: {} }, process: { env: {} }, URL, setTimeout, clearTimeout,
    setInterval: () => ({ unref() {} }), require: name => name === 'node:crypto' || name === './brand' ? require(name) : {} };
  const online = vm.runInNewContext(fs.readFileSync(path.join(__dirname, 'bridge.js'), 'utf8') + '\n;online', sandbox);
  const bridge = sandbox.module.exports;
  bridge.init(db);
  const sent = [];
  const device = { pending: new Map(), chain: Promise.resolve(), ws: { send(raw) {
    const { id, tool, args } = JSON.parse(raw);
    sent.push({ tool, args });
    const pending = device.pending.get(id);
    device.pending.delete(id);
    clearTimeout(pending.timer);
    pending.resolve(tool === 'list_tabs' ? { ok: true, current_tab_id: 3, tabs: [
      { tab_id: 3, kitty: false }, { tab_id: 7, kitty: true },
    ] } : { ok: true, tab_id: 7 });
  } } };
  online.set('fixture', device);
  return { sent, call: (name, args = {}) => bridge.callTool('browser_' + name, { device: 'fixture', ...args }) };
}

test('普通操作每步只发一次命令，省略 tab_id 时交给插件选择工作页', async t => {
  const { call, sent } = fixture(t);
  for (const [name, args] of [['click', { ref: '2' }], ['type', { selector: '#search', text: '天气' }],
    ['press_key', { key: 'Enter' }], ['select_option', { ref: '5', value: '上海' }], ['read_page', {}],
    ['scroll', { tab_id: 7, direction: 'up' }], ['open_url', { url: 'https://example.invalid/', new_tab: false }]]) {
    assert.equal((await call(name, args)).isError, false);
    assert.deepEqual(sent.splice(0), [{ tool: name, args }]);
  }
});

test('列表只返回组内标签，close_tab 先核实归属再关', async t => {
  const { call, sent } = fixture(t);
  const list = JSON.parse((await call('list_tabs')).content[0].text);
  assert.deepEqual(list.tabs, [{ tab_id: 7, kitty: true }]);
  assert.equal(list.current_tab_id, null);
  assert.equal((await call('close_tab')).isError, true);
  assert.equal((await call('close_tab', { tab_id: 3 })).isError, true);
  assert.equal((await call('close_tab', { tab_id: 7 })).isError, false);
  assert.deepEqual(sent.map(c => c.tool), ['list_tabs', 'list_tabs', 'list_tabs', 'close_tab']);
  assert.equal(sent.at(-1).args.tab_id, 7);
});

test('电脑离线时调用浏览器工具返回明确的中文离线错误（网页 / App 一直给工具，靠它说明）', async t => {
  const db = new DatabaseSync(':memory:');
  t.after(() => db.close());
  const sandbox = { module: { exports: {} }, process: { env: {} }, URL, setTimeout, clearTimeout,
    setInterval: () => ({ unref() {} }), require: name => name === 'node:crypto' || name === './brand' ? require(name) : {} };
  vm.runInNewContext(fs.readFileSync(path.join(__dirname, 'bridge.js'), 'utf8'), sandbox);
  const bridge = sandbox.module.exports;
  bridge.init(db);
  db.prepare('INSERT INTO devices (name, token_hash, created_at, last_seen) VALUES (?, ?, ?, ?)').run('kitty', 'x', Date.now(), Date.now() - 5 * 60e3);
  for (const name of ['browser_read_page', 'browser_list_tabs']) {
    const r = await bridge.callTool(name, { device: 'kitty' });
    assert.equal(r.isError, true);
    assert.match(r.content[0].text, /设备「kitty」现在离线（最后在线：5 分钟前）/);
  }
});
