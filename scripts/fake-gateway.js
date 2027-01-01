// 本地测试用的假网关（不连任何真模型）：模仿助手网关 /v1/messages 和 /v1/chat/completions 的鉴权、
// 格式不匹配 400、流式格式（OpenAI 那边把思考写成正文里的 <think>…</think>，跟真网关一样）。
// 用法：FAKE_KEY=xxx FAKE_FORMAT=openai|anthropic PORT=4010 node scripts/fake-gateway.js
// 当前「柴」的格式可以运行中切换：POST /_format {"format":"anthropic"}；GET /_log 看收到的请求
// 测工具往返：用户消息里写「测试链:[["open_url",{"url":"…"}],["read_page",{}]]」，假模型就按顺序一次调一个工具，
// 每收到一个工具结果调下一个，全部调完回一句「链完成：<最后一个工具结果的前 300 字>」（两种格式都支持）
// 截图演示：用户消息以「演示：」开头时（openai 格式），原样流式回后面的话；或 POST /_reply 给某句话配固定回复
// 模拟「只收文字」的上游（如 glm-5.3）：FAKE_TEXT_ONLY=1 或 POST /_textonly {"on":true}。请求里带图片时，
// 跟真网关一样回 HTTP 200，把上游的 400 当正文塞进流里（FAKE_TEXT_ONLY_STYLE=error 则用 OpenAI 的 error 块）
'use strict';
const http = require('node:http');

const KEY = process.env.FAKE_KEY || 'test-key';
let format = process.env.FAKE_FORMAT || 'openai';
let textOnly = process.env.FAKE_TEXT_ONLY === '1';
const TEXT_ONLY_ERR = "[请求被上游拒绝(400)：[1210] messages.content.type 参数非法，取值范围 ['text']]";
let rejected = 0;
const hasImage = (messages) => (messages || []).some((m) => Array.isArray(m.content) && m.content.some((b) => b.type === 'image_url' || b.type === 'image'
  || (b.type === 'tool_result' && Array.isArray(b.content) && b.content.some((x) => x.type === 'image'))));
const log = [];
const replies = new Map(); // 用户原话 → 固定回复（POST /_reply {"trigger":"…","text":"…"}，带不带工具都行，截图用）
const scripted = new Map(); // 用户原话 → 工具链（POST /_chain {"trigger":"…","chain":[…]}，截图时用户消息可以写自然的话）

// Kitty 只在这次请求里附的一句「（提示：…）」（手机网页：电脑插件在不在线）：假模型当没看见，不影响触发词和回声
const stripHint = (t) => String(t).replace(/\n?（提示：[^\n]*）\s*$/, '');
// 找到最后一条带文字的用户消息，数它后面有几个工具结果
function chainState(messages) {
  let i = messages.length - 1;
  const userText = (m) => {
    if (m.role !== 'user') return null;
    if (typeof m.content === 'string') return stripHint(m.content);
    const t = (m.content || []).filter((b) => b.type === 'text' && !/^（提示：/.test(b.text)).map((b) => b.text).join('\n');
    return t || null;
  };
  for (; i >= 0; i--) if (userText(messages[i]) != null) break;
  if (i < 0) return null;
  const ut = userText(messages[i]);
  const mt = ut.match(/测试链:(\[.*\])/s);
  let chain = scripted.get(ut.trim()) || null;
  if (!chain && !mt) return null;
  if (!chain) { try { chain = JSON.parse(mt[1]); } catch { return null; } }
  const results = [];
  for (const m of messages.slice(i + 1)) {
    if (m.role === 'tool') results.push(String(m.content));
    if (m.role === 'user' && Array.isArray(m.content)) for (const b of m.content) if (b.type === 'tool_result') {
      results.push(typeof b.content === 'string' ? b.content : (b.content || []).map((x) => x.type === 'text' ? x.text : '[图片]').join('\n'));
    }
  }
  return { chain, done: results.length, last: results[results.length - 1] || '' };
}
function sse(res) { res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8' }); }
function lastUser(messages) { for (let i = messages.length - 1; i >= 0; i--) if (messages[i].role === 'user' || messages[i].role === 'tool') return messages[i]; return null; }

http.createServer(async (req, res) => {
  const chunks = []; for await (const c of req) chunks.push(c);
  const raw = Buffer.concat(chunks).toString('utf8');
  if (req.url === '/_format') { format = JSON.parse(raw).format; res.end('ok'); return; }
  if (req.url === '/_chain') { const j = JSON.parse(raw); scripted.set(j.trigger, j.chain); res.end('ok'); return; }
  if (req.url === '/_reply') { const j = JSON.parse(raw); replies.set(j.trigger, j.text); res.end('ok'); return; }
  if (req.url === '/_log') { res.end(JSON.stringify(log)); return; }
  if (req.url === '/_textonly') { textOnly = !!JSON.parse(raw || '{}').on; rejected = 0; res.end('ok'); return; }
  if (req.url === '/_rejected') { res.end(String(rejected)); return; }
  const body = raw ? JSON.parse(raw) : {};
  const auth = (req.headers.authorization || '').replace(/^Bearer\s+/, '');
  log.push({ path: req.url, headers: { auth: !!auth, xkey: !!req.headers['x-api-key'], client: req.headers['x-client'] }, body: raw ? JSON.parse(raw) : {} }); // 记原样（下面会去掉提示句）

  if (req.url === '/v1/chat/completions') {
    if (auth !== KEY) { res.writeHead(401); res.end(JSON.stringify({ error: { message: 'Unauthorized' } })); return; }
    if (format !== 'openai') {
      res.writeHead(400, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: { message: '「聊天」那根柴（模型 claude-x）是 Anthropic 格式，不能走 OpenAI 接口。请在客户端改用 Anthropic 接口（/v1/messages），或者在小程序烟囱→柴火里给「聊天」换一根 OpenAI 格式的柴。', code: 400, type: 'invalid_request_error' } }));
      return;
    }
    sse(res);
    const send = (o) => res.write('data: ' + JSON.stringify(o) + '\n\n');
    if (textOnly && hasImage(body.messages)) {
      rejected++;
      if (process.env.FAKE_TEXT_ONLY_STYLE === 'error') send({ error: { message: TEXT_ONLY_ERR, code: 400 } });
      else { for (const p of TEXT_ONLY_ERR.match(/[\s\S]{1,9}/g)) send({ choices: [{ index: 0, delta: { content: p } }] }); send({ choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] }); }
      res.end('data: [DONE]\n\n');
      return;
    }
    const last = body.messages[body.messages.length - 1];
    if (last && last.role === 'user' && typeof last.content === 'string') last.content = stripHint(last.content);
    const lastText = last && last.role === 'user' ? (typeof last.content === 'string' ? last.content : (last.content || []).filter((b) => b.type === 'text' && !/^（提示：/.test(b.text)).map((b) => b.text).join('\n')) : '';
    if (replies.has(lastText.trim())) {
      for (const p of replies.get(lastText.trim()).match(/[\s\S]{1,6}/g)) send({ choices: [{ index: 0, delta: { content: p } }] });
      send({ choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] });
      res.end('data: [DONE]\n\n');
      return;
    }
    const wantTool = body.tools && last.role === 'user' && typeof last.content === 'string' && last.content.includes('读页面');
    const cs = body.tools ? chainState(body.messages) : null;
    if (cs) {
      // ["__multi",[[工具,参数],…]]：一次回复里同时调几个工具（测侧边栏「插件的工具 + 服务器的工具」混在一条里）
      { let pos = 0, used = 0; while (pos < cs.chain.length && used < cs.done) { used += cs.chain[pos][0] === '__multi' ? cs.chain[pos][1].length : 1; pos++; } cs.done = pos; }
      if (cs.done < cs.chain.length && cs.chain[cs.done][0] === '__multi') {
        cs.chain[cs.done][1].forEach(([name, input], k) => {
          send({ choices: [{ index: 0, delta: { tool_calls: [{ index: k, id: 'call_m' + k + '_' + Date.now(), type: 'function', function: { name, arguments: JSON.stringify(input || {}) } }] } }] });
        });
        send({ choices: [{ index: 0, delta: {}, finish_reason: 'tool_calls' }] });
      } else if (cs.done < cs.chain.length && cs.chain[cs.done][0] === '__say') {
        // 工具链最后一步写 ["__say","话"]：调完工具后回这句话（截图用）
        for (const p of String(cs.chain[cs.done][1]).match(/[\s\S]{1,4}/g)) send({ choices: [{ index: 0, delta: { content: p } }] });
        send({ choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] });
      } else if (cs.done < cs.chain.length) {
        const [name, input] = cs.chain[cs.done];
        send({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: 'call_' + cs.done + '_' + Date.now(), type: 'function', function: { name, arguments: '' } }] } }] });
        send({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { arguments: JSON.stringify(input || {}) } }] }, finish_reason: 'tool_calls' }] });
      } else {
        send({ choices: [{ index: 0, delta: { content: '链完成：' + cs.last.slice(0, 300) } }] });
        send({ choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] });
      }
      res.end('data: [DONE]\n\n');
      return;
    }
    // 思考：故意把标签切碎，测拆包
    for (const piece of ['<th', 'ink>想', '一下</thi', 'nk>']) send({ choices: [{ index: 0, delta: { content: piece } }] });
    if (wantTool) {
      send({ choices: [{ index: 0, delta: { content: '我看看。' } }] });
      send({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: 'call_abc123', type: 'function', function: { name: 'read_page', arguments: '' } }] } }] });
      send({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { arguments: '{"max_c' } }] } }] });
      send({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { arguments: 'hars":100}' } }] }, finish_reason: 'tool_calls' }] });
    } else if (last.role === 'tool' || (last.role === 'user' && Array.isArray(last.content) && last.content.every((p) => p.type === 'image_url'))) {
      const tool = body.messages.filter((m) => m.role === 'tool').pop();
      send({ choices: [{ index: 0, delta: { content: '页面标题是：' + tool.content.slice(0, 40) } }] });
      send({ choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] });
    } else if (last.role === 'user' && typeof last.content === 'string' && last.content.startsWith('演示：')) {
      // 截图用：原样回「演示：」后面的话
      for (const p of last.content.slice(3).match(/[\s\S]{1,4}/g)) send({ choices: [{ index: 0, delta: { content: p } }] });
      send({ choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] });
    } else {
      for (const p of ['你', '好呀', '，用户']) send({ choices: [{ index: 0, delta: { content: p } }] });
      send({ choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] });
    }
    send({ choices: [], usage: { prompt_tokens: 10, completion_tokens: 5 } });
    res.end('data: [DONE]\n\n');
    return;
  }

  if (req.url === '/v1/messages') {
    if (auth !== KEY && req.headers['x-api-key'] !== KEY) { res.writeHead(401); res.end('{"type":"error","error":{"type":"authentication_error","message":"Unauthorized"}}'); return; }
    if (format !== 'anthropic') {
      res.writeHead(400, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ type: 'error', error: { type: 'invalid_request_error', message: '「聊天」那根柴（模型 glm-5.3）是 OpenAI 格式，不能走 Anthropic 接口。请在客户端改用 OpenAI 接口（/v1/chat/completions），或者在小程序烟囱→柴火里给「聊天」换一根 Anthropic 格式的柴。' } }));
      return;
    }
    sse(res);
    const ev = (o) => res.write(`event: ${o.type}\ndata: ${JSON.stringify(o)}\n\n`);
    ev({ type: 'message_start', message: { id: 'm1', role: 'assistant', content: [] } });
    const cs = body.tools ? chainState(body.messages) : null;
    if (cs) {
      if (cs.done < cs.chain.length) {
        const [name, input] = cs.chain[cs.done];
        ev({ type: 'content_block_start', index: 0, content_block: { type: 'tool_use', id: 'toolu_' + cs.done + '_' + Date.now(), name, input: {} } });
        ev({ type: 'content_block_delta', index: 0, delta: { type: 'input_json_delta', partial_json: JSON.stringify(input || {}) } });
        ev({ type: 'content_block_stop', index: 0 });
        ev({ type: 'message_delta', delta: { stop_reason: 'tool_use' } });
      } else {
        ev({ type: 'content_block_start', index: 0, content_block: { type: 'text', text: '' } });
        ev({ type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text: '(anthropic) 链完成：' + cs.last.slice(0, 300) } });
        ev({ type: 'content_block_stop', index: 0 });
        ev({ type: 'message_delta', delta: { stop_reason: 'end_turn' } });
      }
      ev({ type: 'message_stop' });
      res.end();
      return;
    }
    const lu = lastUser(body.messages);
    const hasResult = lu && Array.isArray(lu.content) && lu.content.some((b) => b.type === 'tool_result');
    const text = hasResult ? '(anthropic) 工具结果收到' : '(anthropic) 你好';
    ev({ type: 'content_block_start', index: 0, content_block: { type: 'text', text: '' } });
    ev({ type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text } });
    ev({ type: 'content_block_stop', index: 0 });
    ev({ type: 'message_delta', delta: { stop_reason: 'end_turn' } });
    ev({ type: 'message_stop' });
    res.end();
    return;
  }
  res.writeHead(404); res.end();
}).listen(parseInt(process.env.PORT || '4010', 10), () => console.log('fake gateway on', process.env.PORT || 4010, 'format', format));
