'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const { DatabaseSync } = require('node:sqlite');
const mcp = require('./mcp');

function fixture(t) {
  const db = new DatabaseSync(':memory:');
  const previous = process.env.VAULT_KEY;
  process.env.VAULT_KEY = 'isolated-test-fixture';
  try { mcp.init(db); } finally {
    if (previous === undefined) delete process.env.VAULT_KEY;
    else process.env.VAULT_KEY = previous;
  }
  t.after(() => db.close());
  const run = (name, input) => mcp.run({ name, id: 'tool-id', input }, { sessionId: 'test-session' });
  const setup = async (header = 'Authorization', url = 'https://a.example/mcp') => {
    mcp._test.putSecret('test', 'fixture-value', 'a.example');
    const result = await run('mcp_add_server', { name: 'demo', url, secret: 'test', header });
    assert.ok(!result.isError && !result.block, result.text);
  };
  async function api(method, path, data) {
    let result;
    await mcp.handleApi({ method }, {}, path, async () => data, (_, status, body) => { result = { status, body }; });
    return result;
  }
  return { db, run, setup, api, list: () => run('mcp_list_tools', { server: 'demo' }) };
}
const redirect = (location, status = 307) => new Response(null, { status, headers: { location } });
const reply = (obj, headers) => Response.json({ jsonrpc: '2.0', id: obj.id,
  result: obj.method === 'tools/list' ? { tools: [{ name: 'demo_tool' }] } : {} }, { headers });

for (const header of ['Authorization', 'X-Api-Key', '?key']) {
  test(`redirects: ${header} follows only its exact domain, sessions follow their issuing origin`, async t => {
    const f = fixture(t); await f.setup(header);
    const calls = [];
    t.mock.method(globalThis, 'fetch', async (url, init) => {
      const u = new URL(url); const headers = new Headers(init.headers);
      calls.push([u.hostname, u.pathname]);
      assert.equal(init.redirect, 'manual');
      const body = JSON.parse(init.body);
      const credential = header === '?key' ? u.searchParams.get('key') : headers.get(header);
      if (u.hostname === 'a.example') {
        assert.equal(credential, header === 'Authorization' ? 'Bearer fixture-value' : 'fixture-value');
        assert.equal(headers.get('mcp-session-id'), null);
        if (u.pathname === '/mcp') return redirect('/step', 308);
        return redirect('https://other.example/next?keep=1&key=fixture-value');
      }
      assert.equal(credential, null);
      assert.equal(u.searchParams.get('keep'), '1');
      assert.equal(headers.get('mcp-session-id'), body.method === 'initialize' ? null : 'fixture-session');
      return reply(body, { 'mcp-session-id': 'fixture-session' });
    });
    assert.match((await f.list()).text, /demo_tool/);
    assert.equal(calls.length, 9);
  });
}

test('POST to GET on 303; later redirect back to the bound domain gets its own credential', async t => {
  const f = fixture(t); await f.setup();
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    const path = new URL(url).pathname;
    if (path === '/mcp') return redirect('https://b.example/other', 303);
    assert.equal(options.method, 'GET'); assert.equal(options.body, undefined);
    if (path === '/other') { assert.ok(!options.headers.Authorization); return redirect('https://a.example/back'); }
    assert.equal(options.headers.Authorization, 'Bearer fixture-value');
    return Response.json({ result: { tools: [{ name: 'demo_tool' }] } });
  });
  assert.match((await f.list()).text, /demo_tool/);
});

test('SSE subscription resolves relative message endpoint at final origin without forwarding the key', async t => {
  const f = fixture(t); await f.setup('?key', 'https://a.example/sse');
  let stream;
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    const u = new URL(url);
    if (u.hostname === 'a.example') return redirect('https://b.example/service/events', 302);
    assert.equal(u.searchParams.has('key'), false);
    if (!init.body) return new Response(new ReadableStream({ start(ctrl) {
      stream = ctrl; ctrl.enqueue(Buffer.from('event: endpoint\ndata: messages?session=fixture-session\n\n'));
    } }));
    assert.equal(u.pathname, '/service/messages');
    const req = JSON.parse(init.body);
    if (req.id) stream.enqueue(Buffer.from(`data: ${JSON.stringify({ id: req.id, result: { tools: [{ name: 'demo_tool' }] } })}\n\n`));
    return new Response('', { status: 202 });
  });
  assert.match((await f.list()).text, /demo_tool/);
  stream.close();
});

test('vault card still submits and cancels, changing the referenced key preserves URL and header', async t => {
  const f = fixture(t); await f.setup('X-Api-Key');
  for (const name of ['second', 'cancel']) {
    const { block } = await f.run('vault_request', { name, label: 'test', domain: 'a.example' });
    assert.equal(block.type, 'secret_req');
    const path = `/api/approvals/${block.request_id}`;
    assert.equal((await f.api('GET', path)).body.status, 'pending');
    if (name === 'cancel') {
      assert.equal((await f.api('POST', path, { approve: false })).body.status, 'denied');
    } else {
      const data = { name, value: 'other-fixture', domain: 'a.example', request_id: block.request_id };
      assert.equal((await f.api('POST', '/api/vault', data)).status, 200);
      assert.equal((await f.api('GET', path)).body.status, 'approved');
    }
  }
  assert.equal(await f.api('POST', '/api/approvals/local', {}), undefined);
  const change = await f.run('mcp_add_server', { name: 'demo', secret: 'second' });
  assert.ok(!change.isError && !change.block);
  const server = f.db.prepare('SELECT * FROM mcp_servers').get();
  assert.equal(server.url, 'https://a.example/mcp'); assert.equal(server.header, 'X-Api-Key');
  assert.equal(server.secret, 'second');
  assert.equal((await f.run('mcp_add_server', { name: 'demo', url: 'https://b.example/' })).isError, true);
});

test('MCP tool errors keep ordinary parameters and the text after a vault value', async t => {
  const f = fixture(t); await f.setup();
  t.mock.method(globalThis, 'fetch', async (_, init) => {
    const req = JSON.parse(init.body);
    if (req.method !== 'tools/call') return reply(req);
    return Response.json({ result: { isError: true, content: [{ type: 'text', text: 'key=fixture-value\npage=2026 {token} https://a.example/' }] } });
  });
  const result = await f.run('mcp_call', { server: 'demo', tool: 'sample', arguments: {} });
  assert.equal(result.isError, true);
  assert.equal(result.text, 'key=***\npage=2026 {token} https://a.example/');
});

test('HTTP and JSON-RPC errors retain actionable details without exposing vault values', async t => {
  const f = fixture(t); await f.setup();
  let calls = 0;
  t.mock.method(globalThis, 'fetch', async (_, init) => {
    if (!calls++) return Response.json({ error: { message: 'model demo-xyz requires tools[2].name', debug: 'fixture-value' } }, { status: 422 });
    const req = JSON.parse(init.body);
    return req.method === 'tools/list' ? Response.json({ error: { code: -32602, message: 'Invalid params: field query is required at line 6' } }) : reply(req);
  });
  const failure = await f.list(); assert.match(failure.text, /422.*demo-xyz/); assert.doesNotMatch(failure.text, /fixture-value/);
  assert.match(failure.text, /"debug":"\*\*\*"/);
  const result = await f.list(); assert.match(result.text, /-32602.*field query is required at line 6/);
});
