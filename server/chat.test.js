'use strict';
// node --test server/chat.test.js：真实 SQLite 临时库，路由、SSE、网关均在进程内，不监听端口。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const vm = require('node:vm');
const { EventEmitter } = require('node:events');
const { Readable } = require('node:stream');
const { setImmediate: tick } = require('node:timers/promises');
const source = fs.readFileSync(path.join(__dirname, 'server.js'), 'utf8');
const noop = () => {};
const wire = (...events) => new Response(events.map((e) => `data: ${JSON.stringify(e)}\n\n`).join(''));
const end = (stop_reason = 'end_turn') => [{ type: 'message_delta', delta: { stop_reason } }, { type: 'message_stop' }];
const text = (text) => [
  { type: 'content_block_start', index: 0, content_block: { type: 'text' } },
  { type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text } },
  { type: 'content_block_stop', index: 0 },
];
const answer = () => wire(...text('done'), ...end());
const tools = (...names) => wire(...names.flatMap((name, index) => [
  { type: 'content_block_start', index, content_block: { type: 'tool_use', name, id: `id${index}` } },
  { type: 'content_block_stop', index },
]), ...end('tool_use'));
const msg = (id, sid) => ({ content: 'hello', client_msg_id: `cid-${id}-test`, session_id: sid });

// 原部署（用户）的品牌环境变量：和 docs/kitty-env-mine.md 一致
const MINE_ENV = { ASSISTANT_NAME: '助手', ASSISTANT_PRONOUN: '他', USER_NAME: '用户', USER_PRONOUN: '她', USER_SLUG: 'user', APP_NAME: 'Kitty', PHONE_APP_NAME: '獭獭',
  GATEWAY_MODEL: 'kitty', CLIENT_TAG: 'Kitty', SYSTEM_PROMPT: 'off' };
function fixture(t) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'kitty-chat-test-'));
  const requests = [], timers = new Set();
  const media = { init: noop, handleApi: noop, isMediaBlock: () => false, toolDefs: async () => [] };
  const mcp = { init: noop, handleApi: noop, isBlock: () => false, NAMES: new Set(), toolDefs: () => [] };
  // 浏览器桥接、手机通道：默认没有工具（请求和以前一样），个别测试里换成真的定义
  const bridge = { init: noop, attachWebSocket: noop, listDevices: () => [], TOOLS: [], callTool: async () => ({ content: [] }) };
  const phone = { init: noop, handleUpgrade: noop, toolDefs: () => [], call: async () => ({ content: [] }) };
  const mocks = {
    'node:http': { createServer(fn) { f.route = fn; return { listen: noop }; } },
    './auth': { verifyToken: () => f.loggedOut ? null : { n: 'mock' } }, './openai': require('./openai'),
    './history': require('./history'),
    './ring': { init(db, dir, hooks) { f.ringResult = hooks.onResult; }, handleApi: noop }, './media': media, './mcp': mcp,
    './bridge': bridge, './browser-tools': {}, './phone': phone,
    './brand': require('./brand'), // 2026-12-31 名字等配置走环境变量；下面 env 用原部署的值，测试守住「设回原值后逐字一样」
  };
  const f = { media, mcp, bridge, phone, requests, timers, gateway: answer, errors: [] };
  f.restart = () => {
    f.db?.close(); timers.clear();
    const sandbox = {
      __dirname, URL, Response, Buffer, AbortController, TextDecoder, setImmediate, setTimeout,
      console: { log: noop, error: (...args) => f.errors.push(args.join(' ')) },
      process: { env: { DATA_DIR: dir, SESSION_SECRET: 'x'.repeat(32), APP_PASSWORD: 'mock', GATEWAY_API_KEY: 'mock', GATEWAY_URL: 'https://mock.invalid', ...MINE_ENV } },
      require(name) {
        if (Object.hasOwn(mocks, name)) return mocks[name];
        assert.match(name, /^node:(sqlite|fs|crypto|events|path|stream)$/);
        return require(name);
      },
      setInterval(fn, ms) { assert.equal(ms, 15000); timers.add(fn); return fn; },
      clearInterval(fn) { timers.delete(fn); },
      fetch(url, options) {
        requests.push(JSON.parse(options.body));
        return f.gateway(options.signal, url);
      },
    };
    f.db = vm.runInNewContext(`${source}\n;db`, sandbox, { filename: 'server.js' });
  };
  t.after(() => {
    f.db?.close(); fs.rmSync(dir, { recursive: true, force: true });
    assert.equal(timers.size, 0, '心跳必须释放');
  });
  f.restart();
  f.start = (body, url = '/api/chat') => {
    const req = Readable.from(body ? [Buffer.from(JSON.stringify(body))] : []);
    Object.assign(req, { url, method: body ? 'POST' : 'GET', headers: { 'content-type': 'application/json' } });
    const res = Object.assign(new EventEmitter(), {
      out: '', setHeader: noop,
      writeHead(status, headers) { assert.ok(!this.headersSent); this.headersSent = true; this.status = status; this.headers = headers || {}; },
      write(chunk) { assert.ok(!this.writableEnded); this.out += chunk; (this.raw ||= []).push(Buffer.from(chunk)); },
      end(chunk) { if (chunk) this.write(chunk); this.writableEnded = true; },
      json() { return JSON.parse(this.out); },
      event(name) { return JSON.parse(this.out.split(`event: ${name}\ndata: `)[1].split('\n')[0]); },
    });
    res.done = f.route(req, res).then(() => res);
    return res;
  };
  f.chat = (body) => f.start(body).done;
  f.band = (body) => f.start(body, '/api/band/checkin');
  f.status = async (b) => (await f.start(null, `/api/chat/status?client_msg_id=${b.client_msg_id}`).done).json();
  f.stop = async (session_id) => (await f.start({ session_id }, '/api/chat/stop').done).json().stopped;
  f.rows = () => f.db.prepare('SELECT * FROM messages ORDER BY id').all();
  return f;
}

test('落库先 ACK，准备/上游等待都有心跳；同会话互斥，跨会话并行，断开不停止', async (t) => {
  const f = fixture(t), b = msg('first');
  assert.deepEqual(await f.status(b), { state: 'missing', session_id: null, user_message_id: null });
  assert.equal((await f.start(null, '/api/chat/status?client_msg_id=x').done).status, 400);
  assert.equal((await f.chat({ ...b, client_msg_id: 'x' })).status, 400);
  const defs = Promise.withResolvers(), upstream = Promise.withResolvers();
  f.media.toolDefs = () => defs.promise;
  f.gateway = () => upstream.promise;
  const s = f.start(b);
  await tick();
  const { session_id: sid, user_message_id: uid } = s.event('kitty_meta');
  assert.equal(uid, f.rows()[0].id);
  assert.equal(f.requests.length, 0);
  assert.equal((await f.status(b)).state, 'running');
  for (const fn of f.timers) fn();
  assert.match(s.out, /: ping/);
  const next = msg('second', sid);
  for (const body of [next, { session_id: sid, regenerate: true, parent_id: uid }]) {
    const busy = await f.chat(body);
    assert.equal(busy.status, 409); assert.equal(busy.json().code, 'session_busy');
    assert.ok(!Object.hasOwn(busy.json(), 'user_message_id'));
  }
  assert.equal((await f.status(next)).state, 'missing');
  defs.resolve([]); await tick();
  for (const fn of f.timers) fn();
  assert.equal(s.out.match(/: ping/g).length, 2);
  s.emit('close');
  assert.equal(f.timers.size, 0);
  assert.deepEqual((await f.chat(b)).json(), { duplicate: true, state: 'running', session_id: sid, user_message_id: uid });
  assert.equal(f.requests.length, 1); assert.equal(f.rows().length, 1);
  f.gateway = answer;
  assert.match((await f.chat(msg('other'))).out, /kitty_saved/);
  upstream.resolve(answer()); await s.done;
  f.restart();
  assert.equal((await f.chat(b)).json().state, 'completed');
  assert.equal(f.requests.length, 2);
  assert.match((await f.chat(next)).out, /kitty_saved/);
  assert.match((await f.chat({ session_id: sid, regenerate: true, parent_id: uid })).out, /kitty_saved/);
});

test('失败、空流、截断、工具定义异常：同 CID 只重试一次，正文取自数据库', async (t) => {
  const f = fixture(t), b = msg('retry');
  f.mcp.toolDefs = () => { throw Error('private'); };
  assert.match((await f.chat(b)).out, /event: error/);
  f.mcp.toolDefs = () => [];
  for (const fail of [async () => { throw Error('private'); }, () => new Response('private', { status: 503 }),
    () => wire(), () => wire(...text('partial')), () => wire(...end()),
    () => wire(...text('partial'), { type: 'error', error: { message: 'private' } }),
    () => wire(...text('[请求被上游拒绝(400)]'), ...end()), () => wire(...text('[调用工具 read_page：…]'), ...end())]) {
    f.gateway = fail;
    const r = await f.chat(b);
    assert.equal(r.status, 200); assert.match(r.out, /^event: kitty_meta/);
    assert.match(r.out, /event: error/); assert.doesNotMatch(r.out, /kitty_saved/);
    assert.equal((await f.status(b)).state, 'failed'); assert.equal(f.timers.size, 0);
  }
  assert.equal(f.rows().length, 1);
  f.restart();
  const a = f.rows()[0], gate = Promise.withResolvers();
  f.gateway = () => gate.promise;
  const retry = f.start({ ...b, content: 'replacement' }); await tick();
  assert.equal(retry.event('kitty_meta').user_message_id, a.id);
  assert.equal((await f.chat(b)).json().state, 'running');
  assert.doesNotMatch(JSON.stringify(f.requests.at(-1)), /replacement/);
  gate.resolve(answer()); await retry.done;
  assert.equal(f.rows()[1].parent_id, a.id); assert.equal(f.rows().length, 2);
  assert.equal((await f.status(b)).state, 'completed');
});

test('HTTP、两种流、连接和断流错误：保留具体诊断，ACK 后只报错一次', async (t) => {
  const f = fixture(t), b = msg('diagnosis');
  const network = Object.assign(Error('private server address'), { cause: { code: 'ECONNRESET', message: 'private' } });
  const cases = [
    [() => Response.json({ error: { type: 'invalid_request_error', code: 'bad_field', reason: 'missing_required_field', message: 'Invalid params: field query is required at line 6' } }, { status: 400 }),
      ['HTTP 400', 'invalid_request_error', 'bad_field', 'missing_required_field', 'Invalid params: field query is required at line 6']],
    [() => new Response('Service temporarily unavailable', { status: 503 }), ['HTTP 503', 'Service temporarily unavailable']],
    [() => new Response('event: error\ndata: first {key}\ndata: second 987654 user@example.org\n\n'), ['first {key}\nsecond 987654 user@example.org']],
    [() => wire({ type: 'error', error: { type: 'overloaded_error', reason: 'capacity_exhausted', message: '模型繁忙，请稍后再试' } }), ['overloaded_error', 'capacity_exhausted', '模型繁忙，请稍后再试']],
    [() => new Response('event: error\ndata: {"type":"validation_error","message":"无此工具 get_note，缺少参数 page"}\n\n'), ['validation_error', '无此工具 get_note，缺少参数 page']],
    [() => { throw network; }, ['连不上网关', 'ECONNRESET']],
    [() => new Response(new ReadableStream({ start(c) { c.error(network); } })), ['流中断', 'ECONNRESET']],
    [(_, url) => url.endsWith('/messages') ? Response.json({ error: '不能走 Anthropic 接口' }, { status: 400 })
      : wire({ error: { type: 'validation_error', code: 'bad_tool', reason: 'unsupported_schema', message: 'model demo-xyz requires tools[2].name' } }),
      ['validation_error', 'bad_tool', 'unsupported_schema', 'model demo-xyz requires tools[2].name']],
  ];
  for (const [gateway, expected] of cases) {
    f.gateway = gateway;
    const r = await f.chat(b), message = r.event('error').error.message;
    assert.match(r.out, /^event: kitty_meta/);
    assert.equal(r.out.match(/event: kitty_meta/g).length, 1);
    assert.equal(r.out.match(/event: error/g).length, 1);
    assert.doesNotMatch(r.out, /kitty_saved/);
    for (const phrase of expected) assert.ok(message.includes(phrase), `${message} 缺少 ${phrase}`);
    assert.equal((await f.status(b)).state, 'failed');
  }
  assert.equal(f.rows().length, 1);
});

test('HTTP、两种流保留原文和嵌套字段，只替换实际配置值且保留后文', async t => {
  const f = fixture(t), b = { ...msg('details'), content: '桃子只在周三出现' };
  const message = `${b.content} https://example.invalid/?key=sample 123456 token user@example.invalid\n{key} mock 尾部`;
  const raw = JSON.stringify({ error: { code: 12345, message, detail: { pattern: 'key token', page: 2026 } }, trace: 'x'.repeat(32) });
  const expected = raw.replace('mock', '***').replace('x'.repeat(32), '***');
  for (const gateway of [() => new Response(raw, { status: 429 }), () => new Response(`event: error\ndata: ${raw}\n\n`),
    (_, url) => url.endsWith('/messages') ? Response.json({ error: '不能走 Anthropic 接口' }, { status: 400 }) : new Response(`data: ${raw}\n\n`)]) {
    f.gateway = gateway;
    const r = await f.chat(b);
    assert.ok(r.event('error').error.message.endsWith(expected));
    assert.doesNotMatch(r.out + f.errors.join(''), /mock|x{32}/);
  }
});

test('纯文本错误不需要关键词，超过 64 KiB 也保留前 4000 字，密钥先替换再截断', async t => {
  const f = fixture(t), b = msg('long-error');
  const body = 'abc {1234}\nsecond line ' + 'z'.repeat(70000);
  f.gateway = () => new Response(body, { status: 422 });
  const r = await f.chat(b);
  assert.equal(r.event('error').error.message, `网关返回 HTTP 422：${body}`.slice(0, 4000));
  const { upstreamFailure } = require('./openai');
  assert.equal(upstreamFailure('', 'a'.repeat(3998) + 'sample-value', ['sample-value']), 'a'.repeat(3998) + '**');
  assert.equal(upstreamFailure('', 'key=one+two&token=12345', ['one two']), 'key=***&token=12345');
});

test('跨分片正文拒绝在转发和同步前拦截，不吞正常方括号正文，不破坏图片回退', async (t) => {
  const f = fixture(t), b = msg('stream-rejection');
  const rejection = [text('')[0], text(' [请求被')[1], text('上游拒绝(429)：模型繁忙，追踪号 654321，mo')[1], text('ck，详情保留]')[1]];
  let stream;
  f.gateway = () => new Response(new ReadableStream({ start(c) { stream = c; c.enqueue(Buffer.from(rejection.map(e => `data: ${JSON.stringify(e)}\n\n`).join(''))); } }));
  const first = f.start(b); await tick();
  const sid = first.event('kitty_meta').session_id;
  assert.equal((await f.start(null, `/api/sync?session=${sid}`).done).json().session.live, '');
  stream.enqueue(Buffer.from(`data: ${JSON.stringify(text('')[2])}\n\n`));
  await first.done;
  assert.match(first.event('error').error.message, /请求被上游拒绝.*429.*模型繁忙/);
  assert.match(first.event('error').error.message, /追踪号 654321，\*\*\*，详情保留/);
  assert.doesNotMatch(first.out + f.errors.join(''), /mock|kitty_saved|text_delta/);
  assert.equal(f.rows().length, 1);
  f.gateway = () => wire(text('')[0], text('[')[1], text('正常]')[1], text('')[2], ...end());
  assert.match((await f.chat(b)).out, /kitty_saved/);
  assert.equal(JSON.parse(f.rows().at(-1).content)[0].text, '[正常]');
  f.gateway = () => f.requests.length === 3 ? wire(...text('[请求被上游拒绝(400)：不支持图片，验证码 654321]'), ...end()) : answer();
  const photo = await f.chat({ ...msg('photo-marker'), content: [{ type: 'image', source: { data: 'AA==' } }] });
  assert.match(photo.out, /kitty_saved/);
  assert.doesNotMatch(photo.out, /654321|验证码|event: error/);
  assert.equal(f.requests.length, 4);
});

test('重启恢复未完成请求；主动停止不重放，包括首字前和流中', async (t) => {
  const f = fixture(t), b = msg('restart');
  f.gateway = () => new Promise(noop);
  f.start(b); await tick();
  const { session_id: sid, user_message_id: id } = await f.status(b);
  f.restart(); assert.equal((await f.status(b)).state, 'failed');
  f.gateway = (signal) => new Promise((_, reject) => signal.addEventListener('abort', () => reject(Error('stop'))));
  const retry = f.start(b); await tick();
  assert.equal(retry.event('kitty_meta').user_message_id, id);
  assert.equal(await f.stop(sid), 1); await retry.done;
  f.restart(); assert.equal((await f.chat(b)).json().state, 'stopped');
  const next = msg('stream', sid);
  f.gateway = () => new Response(new ReadableStream({ start(c) { c.enqueue(Buffer.from(text('partial').map((e) => `data: ${JSON.stringify(e)}\n\n`).join(''))); } }));
  const stream = f.start(next); await tick();
  assert.equal(await f.stop(sid), 1); await stream.done;
  assert.match(f.rows().at(-1).content, /partial.*中断/);
  assert.equal((await f.chat(next)).json().state, 'stopped'); assert.equal(await f.stop(sid), 0);
  assert.equal(f.requests.length, 3);
});

test('服务端工具结果后网关失败：从已存结果继续，不重复工具；客户端工具和 no_reply 保持协议', async (t) => {
  const f = fixture(t), b = msg('tool'); let ran = 0;
  f.media.toolDefs = async () => [{ name: 'local' }];
  f.media.run = async () => { ++ran; return { text: 'local-result' }; };
  f.gateway = () => f.requests.length === 1 ? tools('local') : new Response('', { status: 502 });
  const r = await f.chat(b);
  assert.match(r.out, /kitty_saved.*kitty_tool_result.*kitty_tool_saved.*kitty_round.*event: error/s);
  assert.equal((await f.status(b)).state, 'failed');
  const parent = r.event('kitty_tool_saved').message_id;
  f.restart(); f.gateway = answer;
  const ok = await f.chat(b);
  assert.equal(ok.event('kitty_meta').parent_id, parent);
  assert.equal(f.rows().at(-1).parent_id, parent);
  assert.match(JSON.stringify(f.requests.at(-1)), /local-result/);
  assert.equal(ran, 1); assert.equal(f.rows().length, 4);
  f.gateway = () => tools('local', 'client');
  const { session_id } = await f.status(b);
  const mixed = await f.chat({ ...msg('mixed', session_id), tools: [{ name: 'client' }] });
  const record = { session_id, parent_id: mixed.event('kitty_saved').message_id, client_msg_id: 'result-test',
    no_reply: true, tool_results: [{ tool_use_id: 'id1', content: 'client-result' }] };
  assert.equal((await f.chat(record)).json().ok, true);
  assert.match(f.rows().at(-1).content, /local-result.*client-result/);
  assert.equal((await f.chat(record)).json().state, 'completed');
  assert.equal(f.requests.length, 4);
});

test('真实路由：生成、再生成、切换分支后，分页与同步签名一致', async (t) => {
  const f = fixture(t), b = msg('page');
  const r = await f.chat(b);
  const { session_id: sid, user_message_id: uid } = r.event('kitty_meta');
  const first = r.event('kitty_saved').message_id;
  const root = `/api/sessions/${sid}`;
  const sync = async () => (await f.start(null, `/api/sync?session=${sid}`).done).json().session;
  const page = async (query) => (await f.start(null, `${root}/messages${query}`).done).json();
  assert.equal((await sync()).sig, `2:${first}`);
  const gate = Promise.withResolvers(); f.gateway = () => gate.promise;
  const branch = f.start({ session_id: sid, regenerate: true, parent_id: uid }); await tick();
  assert.equal((await sync()).streaming, true);
  gate.resolve(answer()); await branch.done;
  const second = branch.event('kitty_saved').message_id;
  const latest = await page('?limit=1');
  assert.equal(latest.sig, `3:${second}`); assert.equal(latest.has_more, true);
  assert.deepEqual(latest.messages.map((m) => m.id), [second]);
  assert.deepEqual(latest.messages[0].siblings, [first, second]);
  assert.deepEqual((await page(`?limit=1&before=${second}`)).messages.map((m) => m.id), [uid]);
  assert.equal((await sync()).sig, latest.sig);
  const selected = (await f.start({ message_id: first }, `${root}/select?limit=1`).done).json();
  assert.equal(selected.sig, `3:${first}`); assert.equal((await sync()).sig, selected.sig);
  assert.deepEqual(selected.messages.map((m) => m.id), [first]);
  assert.deepEqual((await page('')).messages.map((m) => m.id), [uid, first]);
  assert.equal((await page(`?limit=1&before=${second}`)).reset, true);
  assert.equal((await sync()).streaming, false);
});

test('工具执行中停止或进程中断，不自动重放原工具', async (t) => {
  const f = fixture(t), b = msg('midtool');
  f.media.toolDefs = async () => [{ name: 'local' }];
  let ran = 0; const gate = Promise.withResolvers();
  f.media.run = () => { ++ran; return gate.promise; };
  f.gateway = () => tools('local', 'local');
  const active = f.start(b); await tick();
  const { session_id: sid } = active.event('kitty_meta');
  assert.equal((await f.chat(b)).json().state, 'running');
  assert.equal(await f.stop(sid), 1); gate.resolve({ text: 'first' }); await active.done;
  assert.equal(ran, 1); assert.equal((await f.status(b)).state, 'stopped');
  assert.equal(f.requests.length, 1);
  const b2 = msg('crash', sid);
  f.media.run = () => { ++ran; return new Promise(noop); };
  f.start(b2); await tick(); assert.equal(ran, 2);
  f.restart(); f.gateway = answer;
  assert.equal((await f.status(b2)).state, 'failed');
  const resumed = await f.chat(b2);
  assert.match(resumed.out, /kitty_saved/); assert.equal(ran, 2);
  assert.match(JSON.stringify(f.requests.at(-1)), /结果未知/);
  assert.equal((await f.status(b2)).state, 'completed');
});

test('图片拒绝回退、OpenAI 自动切换都只发一次 ACK', async (t) => {
  const f = fixture(t);
  f.gateway = () => f.requests.length === 1 ? wire({ type: 'error', error: { message: '不支持图片' } }) : answer();
  const photo = await f.chat({ ...msg('photo'), content: [{ type: 'image', source: { data: 'AA==' } }] });
  assert.equal(photo.out.match(/event: kitty_meta/g).length, 1);
  assert.doesNotMatch(photo.out, /event: error/); assert.match(photo.out, /kitty_saved/);
  assert.equal(f.requests.length, 2);
  f.gateway = (_, url) => url.endsWith('/messages') ? Response.json({ error: '不能走 Anthropic 接口' }, { status: 400 })
    : wire({ choices: [{ delta: { content: 'openai' }, finish_reason: 'stop' }] });
  const r = await f.chat(msg('format'));
  assert.equal(r.out.match(/event: kitty_meta/g).length, 1);
  assert.match(r.out, /kitty_saved/); assert.match(f.rows().at(-1).content, /openai/);
});

test('旧版已有回复去重、孤立消息可恢复、会话删除级联清理', async (t) => {
  const f = fixture(t), b = msg('old');
  const { session_id: sid } = (await f.chat(b)).event('kitty_meta');
  f.db.exec('DROP TABLE chat_generations'); f.restart();
  assert.equal((await f.chat(b)).json().state, 'completed');
  f.db.exec("DELETE FROM messages WHERE role='assistant'");
  assert.equal((await f.status(b)).state, 'failed');
  assert.match((await f.chat(b)).out, /kitty_saved/);
  assert.equal(f.rows().length, 2);
  f.db.prepare('DELETE FROM sessions WHERE id=?').run(sid);
  assert.equal((await f.status(b)).state, 'missing');
  assert.equal(f.db.prepare('SELECT count(*) n FROM chat_generations').get().n, 0);
});

const checkin = { kind: 'rest_high', bpm: 108, time: '2026-12-29T23:51:40+08:00', client_msg_id: 'band-test-001' };

test('手环：需登录，校验类型、整数、当地偏移、CID 和指定会话，错误不写库', async (t) => {
  const f = fixture(t);
  f.loggedOut = true;
  assert.equal((await f.band(checkin).done).status, 401);
  f.loggedOut = false;
  for (const bad of [{ kind: 'other' }, { bpm: 75.5 }, { bpm: '120' }, { time: '2026-12-29T12:00:00' },
    { time: '2026-02-30T12:00:00+08:00' }, { time: '2026-12-29T12:00:00+25:99' }, { session_id: 123 },
    { client_msg_id: undefined }, { client_msg_id: 'bad' }]) {
    assert.equal((await f.band({ ...checkin, ...bad }).done).status, 400);
  }
  assert.equal((await f.band({ ...checkin, session_id: 'missing' }).done).status, 404);
  assert.equal(f.db.prepare('SELECT count(*) n FROM sessions').get().n, 0);
  assert.equal(f.rows().length, 0); assert.equal(f.requests.length, 0);
});

test('手环：空库新建，提示只存 ctx 且到达网关，完整与分页历史只含一条可见问候', async (t) => {
  const f = fixture(t), greeting = '用户，今天感觉怎么样呀？';
  f.media.toolDefs = async () => [{ name: 'call_user' }];
  f.mcp.toolDefs = () => [{ name: 'vault_request' }];
  f.gateway = () => wire(...text(greeting), ...end());
  const r = await f.band({ ...checkin, content: '不应转发', tools: [{ name: 'client' }], no_reply: true }).done;
  const [note, reply] = f.rows(), sid = note.session_id;
  assert.equal(r.status, 200);
  assert.deepEqual(r.json(), { ok: true, state: 'completed', session_id: sid, user_message_id: note.id, message_id: reply.id });
  assert.equal(note.client_msg_id, checkin.client_msg_id); assert.equal(reply.parent_id, note.id);
  assert.equal(f.db.prepare('SELECT title FROM sessions').get().title, '新对话');
  const payload = f.requests[0], prompt = payload.messages.at(-1).content.map((b) => b.text).join('');
  assert.equal(payload.tools, undefined);
  assert.match(prompt, /静息心率偏高.*108.*2026-12-29T23:51:40\+08:00.*主动.*自然/);
  assert.doesNotMatch(prompt, /电话|你心率异常|不应转发/);
  for (const suffix of ['', '?limit=10']) {
    const { messages, sig } = (await f.start(null, `/api/sessions/${sid}/messages${suffix}`).done).json();
    assert.equal(sig, `2:${reply.id}`);
    assert.equal(messages[0].role, 'user'); assert.equal(messages[0].content.length, 1);
    assert.equal(messages[0].content[0].ctx, true); assert.equal(messages[0].content[0].call, undefined);
    assert.deepEqual(messages.flatMap((m) => m.content.filter((b) => !b.ctx).map((b) => [m.role, b.text])), [['assistant', greeting]]);
  }
  const sync = (await f.start(null, `/api/sync?session=${sid}`).done).json().session;
  assert.equal(sync.sig, `2:${reply.id}`); assert.equal(sync.streaming, false);
  f.restart();
  assert.deepEqual((await f.band(checkin).done).json(), r.json());
  assert.equal(f.requests.length, 1); assert.equal(f.rows().length, 2);
});

test('手环：接最近或指定会话的末尾，同类不同 CID 不在服务端冷却，来电仍用原提示', async (t) => {
  const f = fixture(t), a = await f.chat(msg('older')), b = await f.chat(msg('newer'));
  const older = a.event('kitty_meta').session_id, newer = b.event('kitty_meta').session_id;
  const low = { ...checkin, kind: 'rest_low', bpm: 49, time: '2026-12-28T03:20:15.123-05:30' };
  assert.equal((await f.band(low).done).json().session_id, newer);
  assert.equal(f.rows().at(-2).parent_id, b.event('kitty_saved').message_id);
  assert.match(JSON.stringify(f.requests.at(-1)), /静息心率偏低.*49.*03:20:15.123-05:30/);
  assert.equal((await f.band({ ...low, client_msg_id: 'band-again' }).done).json().ok, true);
  const sleep = { ...checkin, kind: 'sleep_high', client_msg_id: 'band-sleep', session_id: older };
  assert.equal((await f.band(sleep).done).json().session_id, older);
  assert.equal(f.rows().at(-2).parent_id, a.event('kitty_saved').message_id);
  assert.match(JSON.stringify(f.requests.at(-1)), /睡眠心率偏高.*108/);
  const call = { result: 'missed' };
  await f.ringResult({ sessionId: older, text: '未接来电', reply: true, call });
  assert.deepEqual(JSON.parse(f.rows().at(-2).content)[0].call, call);
  assert.match(JSON.stringify(f.requests.at(-1).messages.at(-1)), /未接来电.*就电话这件事/);
});

test('手环：同 CID 进行中和同会话忙均可重试，断开不停止，不提前返回成功', async (t) => {
  const f = fixture(t), gate = Promise.withResolvers();
  f.gateway = () => gate.promise;
  const first = f.band(checkin); await tick();
  const { session_id: sid, state } = await f.status(checkin);
  assert.equal(state, 'running'); assert.equal(first.out, ''); assert.ok(!first.headersSent);
  const next = { ...checkin, client_msg_id: 'band-next' };
  for (const body of [checkin, next]) {
    const busy = await f.band(body).done;
    assert.equal(busy.status, 409); assert.equal(busy.json().code, 'session_busy');
    assert.equal(busy.json().ok, false); assert.equal(busy.json().retryable, true);
  }
  assert.equal((await f.chat(msg('blocked', sid))).status, 409);
  assert.equal((await f.status(next)).state, 'missing'); assert.equal(f.rows().length, 1);
  first.destroyed = true; first.emit('close'); gate.resolve(answer()); await first.done;
  assert.equal((await f.band(checkin).done).json().ok, true); assert.equal(f.requests.length, 1);
  const blocked = Promise.withResolvers(); f.gateway = () => blocked.promise;
  const chat = f.start(msg('ordinary', sid)); await tick();
  assert.equal((await f.band(next).done).status, 409);
  blocked.resolve(answer()); await chat.done; f.gateway = answer;
  assert.equal((await f.band(next).done).json().ok, true);
});

test('手环：生成失败不误报成功，重启和切换最近会话后按原 CID、原记录恢复', async (t) => {
  const f = fixture(t);
  for (const fail of [() => new Response('private', { status: 502 }), () => wire(...text('截断')),
    () => wire(...text('未完'), ...end('max_tokens')), () => tools('call_user'), () => wire(...end())]) {
    f.gateway = fail;
    const r = await f.band(checkin).done;
    assert.equal(r.status, 503); assert.equal(r.json().code, 'generation_failed');
    assert.equal(r.json().ok, false); assert.equal(r.json().retryable, true);
    assert.equal((await f.status(checkin)).state, 'failed'); assert.equal(f.rows().length, 1);
    assert.doesNotMatch(r.out, /private|截断|kitty_meta/);
  }
  const [note] = f.rows(); f.restart(); f.gateway = answer;
  const ordinary = msg('another'); await f.chat(ordinary);
  const conflict = await f.band({ ...checkin, client_msg_id: ordinary.client_msg_id }).done;
  assert.equal(conflict.status, 409); assert.equal(conflict.json().code, 'cid_conflict');
  const r = await f.band({ ...checkin, bpm: 222 }).done;
  assert.equal(r.json().ok, true); assert.equal(r.json().session_id, note.session_id);
  assert.equal(f.rows().length, 4); assert.equal(f.rows().at(-1).parent_id, note.id);
  assert.match(JSON.stringify(f.requests.at(-1)), /108 次/); assert.doesNotMatch(JSON.stringify(f.requests.at(-1)), /222 次/);
});

test('手环：上游成功但回复未落库仍可重试，主动停止则不重放', async (t) => {
  const f = fixture(t);
  f.db.exec(`CREATE TEMP TRIGGER fail_reply BEFORE INSERT ON messages WHEN NEW.role='assistant'
    BEGIN SELECT RAISE(ABORT, 'mock save failure'); END`);
  const failed = await f.band(checkin).done;
  assert.equal(failed.status, 503); assert.equal(failed.json().retryable, true);
  assert.equal(f.rows().length, 1); assert.equal((await f.status(checkin)).state, 'failed');
  f.db.exec('DROP TRIGGER fail_reply');
  assert.equal((await f.band(checkin).done).json().ok, true); assert.equal(f.rows().length, 2);
  f.gateway = (signal) => new Promise((_, reject) => signal.addEventListener('abort', () => reject(Error('stop'))));
  const next = { ...checkin, client_msg_id: 'band-stopped' };
  const active = f.band(next); await tick();
  assert.equal(await f.stop(f.rows()[0].session_id), 1); await active.done;
  assert.equal(active.status, 409); assert.equal(active.json().code, 'stopped'); assert.equal(active.json().retryable, false);
  assert.deepEqual((await f.band(next).done).json(), active.json()); assert.equal(f.requests.length, 3);
});


// 2026-12-29 网页切换会话：分页 + 图片引用 + 原图接口；不带参数的旧协议输出不变
const PNG = (w, h) => {
  const b = Buffer.alloc(33); b.writeUInt32BE(0x89504e47, 0); b.writeUInt32BE(0x0d0a1a0a, 4);
  b.writeUInt32BE(13, 8); b.write('IHDR', 12, 'ascii'); b.writeUInt32BE(w, 16); b.writeUInt32BE(h, 20);
  return b.toString('base64');
};
test('网页分页与图片引用：旧协议不变，limit/before 连续，images=ref 换引用，原图接口要登录、校验归属', async (t) => {
  const f = fixture(t), img = PNG(640, 480), shot = PNG(1280, 720);
  const r = await f.chat({ ...msg('img'), content: [{ type: 'image', source: { type: 'base64', media_type: 'image/png', data: img } }, { type: 'text', text: '看图' }] });
  const { session_id: sid, user_message_id: uid } = r.event('kitty_meta');
  // 再接 220 条：中间一条带工具截图（tool_result 里的 base64 图），一条已经是 URL 的图不动
  const ins = f.db.prepare('INSERT INTO messages (session_id, role, content, created_at, parent_id) VALUES (?, ?, ?, ?, ?)');
  let parent = r.event('kitty_saved').message_id, toolMsg = 0, urlMsg = 0;
  for (let i = 0; i < 220; i++) {
    let role = i % 2 ? 'assistant' : 'user', content = [{ type: 'text', text: 'm' + i }];
    if (i === 200) { role = 'user'; content = [{ type: 'tool_result', tool_use_id: 'x', content: [{ type: 'text', text: '截图' }, { type: 'image', source: { type: 'base64', media_type: 'image/png', data: shot } }] }, { type: 'image', source: { type: 'base64', media_type: 'image/png', data: img } }]; }
    if (i === 210) { role = 'user'; content = [{ type: 'image', source: { type: 'url', url: 'https://example.invalid/a.png' } }]; }
    parent = Number(ins.run(sid, role, JSON.stringify(content), 1, parent).lastInsertRowid);
    if (i === 200) toolMsg = parent;
    if (i === 210) urlMsg = parent;
  }
  f.restart(); // 直接写库绕过了叶子缓存
  const get = async (u) => (await f.start(null, u).done);
  const json = async (u) => (await get(u)).json();
  const root = `/api/sessions/${sid}/messages`;
  const rows = f.rows().filter((x) => x.session_id === sid);
  const full = await json(root);
  assert.equal(full.messages.length, rows.length);
  assert.deepEqual(full.messages.map((m) => m.content), rows.map((x) => JSON.parse(x.content)));
  assert.equal(full.has_more, undefined);
  assert.ok(JSON.stringify(full).includes(img) && JSON.stringify(full).includes(shot));
  const p1 = await json(`${root}?limit=40`);
  assert.equal(p1.messages.length, 40); assert.equal(p1.has_more, true); assert.equal(p1.sig, full.sig);
  assert.deepEqual(p1.messages.map((m) => m.id), full.messages.slice(-40).map((m) => m.id));
  const p2 = await json(`${root}?limit=40&before=${p1.messages[0].id}`);
  assert.deepEqual(p2.messages.map((m) => m.id), full.messages.slice(-80, -40).map((m) => m.id));
  assert.deepEqual(p1.messages.map((m) => m.content), full.messages.slice(-40).map((m) => m.content)); // 不带 images=ref 也不变
  // images=ref：base64 不再出现在 JSON 里；引用带宽高；URL 图不动；其余字段不变
  const all = await json(`${root}?images=ref`);
  const text = JSON.stringify(all);
  assert.ok(!text.includes(img) && !text.includes(shot));
  assert.equal(all.sig, full.sig); assert.equal(all.messages.length, full.messages.length);
  const first = all.messages.find((m) => m.id === uid);
  assert.deepEqual(first.content[0], { type: 'image', ref: { message_id: uid, index: 0 }, media_type: 'image/png', width: 640, height: 480 });
  assert.deepEqual(first.content[1], { type: 'text', text: '看图' });
  const tm = all.messages.find((m) => m.id === toolMsg);
  assert.deepEqual(tm.content[0].content[1], { type: 'image', ref: { message_id: toolMsg, index: 0 }, media_type: 'image/png', width: 1280, height: 720 });
  assert.deepEqual(tm.content[1].ref, { message_id: toolMsg, index: 1 });
  assert.deepEqual(all.messages.find((m) => m.id === urlMsg).content, full.messages.find((m) => m.id === urlMsg).content);
  const refPage = await json(`${root}?limit=40&before=${toolMsg + 1}&images=ref`);
  assert.equal(refPage.messages.at(-1).id, toolMsg); assert.equal(refPage.messages.at(-1).content[1].ref.index, 1);
  // 原图接口
  const a = await get(`/api/messages/${uid}/images/0`);
  assert.equal(a.status, 200); assert.equal(a.headers['Content-Type'], 'image/png');
  assert.equal(a.headers['Cache-Control'], 'private, max-age=86400, immutable');
  assert.ok(Buffer.concat(a.raw).equals(Buffer.from(img, 'base64')));
  assert.ok(Buffer.concat((await get(`/api/messages/${toolMsg}/images/0`)).raw).equals(Buffer.from(shot, 'base64')));
  assert.ok(Buffer.concat((await get(`/api/messages/${toolMsg}/images/1`)).raw).equals(Buffer.from(img, 'base64')));
  for (const u of [`/api/messages/${uid}/images/1`, `/api/messages/${urlMsg}/images/0`, '/api/messages/999999/images/0']) assert.equal((await get(u)).status, 404);
  f.loggedOut = true;
  assert.equal((await get(`/api/messages/${uid}/images/0`)).status, 401);
  assert.equal((await get(`${root}?limit=40&images=ref`)).status, 401);
  f.loggedOut = false;
  // 切分支：带 images=ref 才换引用
  const sel = (await f.start({ message_id: uid }, `/api/sessions/${sid}/select?images=ref`).done).json();
  assert.deepEqual(sel.messages[0].content[0].ref, { message_id: uid, index: 0 });
  const selOld = (await f.start({ message_id: uid }, `/api/sessions/${sid}/select`).done).json();
  assert.equal(selOld.messages[0].content[0].source.data, img);
  // 会话删掉后，消息的图也拿不到
  f.db.prepare('DELETE FROM sessions WHERE id = ?').run(sid);
  assert.equal((await get(`/api/messages/${uid}/images/0`)).status, 404);
});

// ---------- 2026-12-29 工具互通：浏览器工具到处都给、手机工具进网页、App 一轮混合执行 ----------
const BROWSER = [
  { name: 'list_devices', description: 'd', inputSchema: { type: 'object', properties: {} } },
  { name: 'browser_read_page', description: '读页面', inputSchema: { type: 'object', properties: { device: { type: 'string' } } } },
  { name: 'browser_task', description: '交给助手', inputSchema: { type: 'object', properties: { device: { type: 'string' } } } },
];
const SHELL = { name: 'run_shell', description: '终端', input_schema: { type: 'object', properties: { command: { type: 'string' } } } };
const APP_TOOLS = [SHELL, { name: 'vibrate', description: '振动', input_schema: { type: 'object', properties: {} } }];
const lastUser = (req) => req.messages.filter((m) => m.role === 'user').at(-1);

test('网页会话：电脑离线也给浏览器工具并返回离线错误；存过手机工具就给，经手机通道执行，步骤照常推送', async (t) => {
  const f = fixture(t);
  f.bridge.TOOLS = BROWSER;
  f.bridge.listDevices = () => [{ id: 1, name: 'kitty', online: false }];
  const bridgeCalls = [], phoneCalls = [];
  f.bridge.callTool = async (name, input) => { bridgeCalls.push(JSON.parse(JSON.stringify([name, input]))); return { content: [{ type: 'text', text: '设备「kitty」现在离线（最后在线：5 分钟前）' }], isError: true }; };
  f.phone.toolDefs = () => [SHELL];
  f.phone.call = async (name, input) => { phoneCalls.push(JSON.parse(JSON.stringify([name, input]))); return { content: [{ type: 'text', text: '手机不在线（最后在线：3 分钟前）' }], isError: true }; };
  f.gateway = () => f.requests.length === 1 ? tools('browser_read_page', 'run_shell') : answer();
  const r = await f.chat(msg('webtools'));
  assert.deepEqual(f.requests[0].tools.map((x) => x.name), ['browser_read_page', 'browser_task', 'run_shell']);
  assert.match(JSON.stringify(lastUser(f.requests[0])), /插件没连上.*设备「kitty」现在离线/);
  assert.deepEqual(bridgeCalls, [['browser_read_page', { device: 'kitty' }]]);
  assert.deepEqual(phoneCalls, [['run_shell', {}]]);
  assert.equal(r.event('kitty_saved').server_tools, true);
  assert.match(r.out, /kitty_saved.*"tool_use_id":"id0","is_error":true.*"tool_use_id":"id1","is_error":true.*kitty_tool_saved.*kitty_round/s);
  const results = lastUser(f.requests[1]).content.filter((b) => b.type === 'tool_result');
  assert.deepEqual(results.map((b) => b.tool_use_id), ['id0', 'id1']);
  assert.match(JSON.stringify(results), /设备「kitty」现在离线.*手机不在线（最后在线：3 分钟前）/);
  // 从没连过手机：不给手机工具
  f.phone.toolDefs = () => [];
  await f.chat(msg('nophone'));
  assert.deepEqual(f.requests.at(-1).tools.map((x) => x.name), ['browser_read_page', 'browser_task']);
});

test('App 会话：给浏览器工具不给手机通道工具；一轮混合时服务器先执行自己的，App 工具交回，结果按 id 合成一条继续', async (t) => {
  const f = fixture(t);
  f.bridge.TOOLS = BROWSER;
  f.bridge.listDevices = () => [{ id: 1, name: 'kitty', online: true }];
  const bridgeCalls = [];
  f.bridge.callTool = async (name, input) => { bridgeCalls.push(JSON.parse(JSON.stringify([name, input]))); return { content: [{ type: 'text', text: 'page-text' }] }; };
  f.phone.toolDefs = () => [SHELL, { name: 'phone_only', description: 'x', input_schema: { type: 'object' } }];
  f.phone.call = async () => { throw Error('App 会话不该走手机通道'); };
  f.media.toolDefs = async () => [{ name: 'local' }];
  f.media.run = async () => ({ text: 'local-result' });
  f.gateway = () => f.requests.length === 1 ? tools('browser_read_page', 'run_shell', 'local') : answer();
  const r = await f.chat({ ...msg('app'), tools: APP_TOOLS });
  assert.deepEqual(f.requests[0].tools.map((x) => x.name), ['run_shell', 'vibrate', 'browser_read_page', 'browser_task', 'local']);
  assert.match(JSON.stringify(lastUser(f.requests[0])), /獭獭 App.*device 填「kitty」/);
  const saved = r.event('kitty_saved');
  assert.equal(saved.server_tools, false);
  assert.deepEqual(bridgeCalls, [['browser_read_page', { device: 'kitty' }]]);
  const done = [...r.out.matchAll(/event: kitty_tool_result\ndata: (.*)/g)].map((m) => JSON.parse(m[1]).tool_use_id);
  assert.deepEqual(done, ['id0', 'id2']);
  assert.doesNotMatch(r.out, /kitty_tool_saved|event: error/);
  assert.equal(f.requests.length, 1);
  const { session_id, user_message_id: uid } = r.event('kitty_meta');
  // App 照旧按 tool_use_id 回传它自己的结果
  const back = await f.chat({ session_id, parent_id: saved.message_id, client_msg_id: 'app-result-test', tools: APP_TOOLS,
    tool_results: [{ tool_use_id: 'id1', content: [{ type: 'text', text: 'shell-out' }] }] });
  assert.match(back.out, /kitty_saved/);
  const node = JSON.parse(f.rows().find((x) => x.id === back.event('kitty_meta').user_message_id).content);
  assert.deepEqual(node.map((b) => b.tool_use_id), ['id0', 'id1', 'id2']);
  assert.match(JSON.stringify(lastUser(f.requests[1])), /page-text.*shell-out.*local-result/);
  assert.equal((await f.status({ client_msg_id: 'app-result-test' })).state, 'completed');
  // 历史和重新生成照常：完整路径是 用户→助手(调用)→合成结果→助手
  const path = (await f.start(null, `/api/sessions/${session_id}/messages`).done).json().messages;
  assert.deepEqual(path.map((m) => m.role), ['user', 'assistant', 'user', 'assistant']);
  f.gateway = answer;
  const again = await f.chat({ session_id, regenerate: true, parent_id: uid, tools: APP_TOOLS });
  assert.match(again.out, /kitty_saved/);
  assert.equal(JSON.stringify(f.requests.at(-1).messages).includes('id1'), false);
});

test('App 会话：一轮全是服务器工具时自己执行完接着回；浏览器工具交给 bridge', async (t) => {
  const f = fixture(t);
  f.bridge.TOOLS = BROWSER;
  f.bridge.listDevices = () => [{ id: 1, name: 'kitty', online: true }];
  f.bridge.callTool = async () => ({ content: [{ type: 'text', text: 'task-done' }] });
  f.gateway = () => f.requests.length === 1 ? tools('browser_task') : answer();
  const r = await f.chat({ ...msg('appserver'), tools: APP_TOOLS });
  assert.equal(r.out.match(/event: kitty_saved\ndata: (.*)/g).length, 2);
  assert.equal(r.event('kitty_saved').server_tools, true);
  assert.match(r.out, /kitty_tool_result.*kitty_tool_saved.*kitty_round.*kitty_saved/s);
  assert.match(JSON.stringify(f.requests[1]), /task-done/);
});

test('插件侧栏本地模式：浏览器工具只用插件带来的那份，不给手机工具，也不由服务器执行', async (t) => {
  const f = fixture(t);
  f.bridge.TOOLS = BROWSER;
  f.bridge.listDevices = () => { throw Error('本地模式不该查设备'); };
  f.bridge.callTool = async () => { throw Error('本地模式不该由服务器执行'); };
  f.phone.toolDefs = () => [SHELL];
  f.gateway = () => tools('browser_read_page');
  const r = await f.chat({ ...msg('ext'), client: 'extension', tools: [{ name: 'browser_read_page', description: 'ext', input_schema: { type: 'object' } }] });
  assert.deepEqual(f.requests[0].tools.map((x) => x.name), ['browser_read_page']);
  assert.equal(f.requests[0].tools[0].description, 'ext');
  assert.equal(r.event('kitty_saved').server_tools, false);
  assert.doesNotMatch(r.out, /kitty_tool_result|event: error/);
});


test('2026-12-30 分叉修复：普通发送带旧 parent 接到最后一条；编辑（edit: true）才分叉', async (t) => {
  const f = fixture(t);
  await f.chat(msg('a'));
  const [u1, a1] = f.rows();
  const sid = u1.session_id;
  assert.equal(a1.parent_id, u1.id);
  await f.chat({ ...msg('b', sid), parent_id: u1.id });
  const u2 = f.rows().find((r) => r.client_msg_id === 'cid-b-test');
  assert.equal(u2.parent_id, a1.id, '旧 parent 改接到当前最后一条');
  const a2 = f.rows().at(-1);
  await f.chat({ ...msg('c', sid), parent_id: a1.id, edit: true });
  const u3 = f.rows().find((r) => r.client_msg_id === 'cid-c-test');
  assert.equal(u3.parent_id, a1.id, '编辑照原 parent 分叉');
  await f.chat({ ...msg('d', sid), parent_id: null, edit: true });
  const u4 = f.rows().find((r) => r.client_msg_id === 'cid-d-test');
  assert.equal(u4.parent_id, null, '编辑第一句话：新的根');
  await f.chat({ ...msg('e', sid) });
  const u5 = f.rows().find((r) => r.client_msg_id === 'cid-e-test');
  const leafBefore = f.rows().filter((r) => r.id < u5.id).at(-1);
  assert.equal(u5.parent_id, leafBefore.id, '不带 parent 照旧接最后一条');
  assert.ok(a2);
});
