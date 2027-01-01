// OpenAI 格式适配（2026-12-16）
// 网关「聊天」那根柴是 OpenAI 格式时，/v1/messages 会 400，只能走 /v1/chat/completions。
// 本后端的会话存储和前端（网页 + 插件）都按 Anthropic content blocks 工作，所以只在“发给网关”和
// “读网关回来的流”这两处做翻译，其余一概不动：
//   - toOpenAIRequest：Anthropic messages / tools → OpenAI messages / tools（tool_use→tool_calls，tool_result→role=tool）
//   - OpenAIStreamTranslator：OpenAI SSE（chat.completion.chunk）→ Anthropic 流事件
//     （message_start / content_block_* / message_delta / message_stop），前端照旧解析
// 网关 /v1/chat/completions 会把上游的 reasoning_content 改写成正文里的 <think>…</think>，这里拆回 thinking 块
// （thinking 块没有签名，不入库，前端只显示“在想…”）。
'use strict';

const crypto = require('node:crypto');

// ---------- 请求：Anthropic → OpenAI ----------
function imageToPart(src) {
  if (!src) return null;
  if (src.type === 'base64' && src.data) {
    return { type: 'image_url', image_url: { url: `data:${src.media_type || 'image/png'};base64,${src.data}` } };
  }
  if (src.type === 'url' && src.url) return { type: 'image_url', image_url: { url: src.url } };
  return null;
}
function blocksToText(content) {
  if (typeof content === 'string') return content;
  return (content || []).map((x) => (x.type === 'text' ? x.text : x.type === 'image' ? '[截图见下一条]' : '')).filter(Boolean).join('\n');
}

function toOpenAIMessages(msgs) {
  const out = [];
  for (const m of msgs) {
    const blocks = Array.isArray(m.content) ? m.content : [{ type: 'text', text: String(m.content || '') }];
    if (m.role === 'assistant') {
      const text = blocks.filter((b) => b.type === 'text').map((b) => b.text).join('');
      const toolCalls = blocks.filter((b) => b.type === 'tool_use').map((b) => ({
        id: b.id,
        type: 'function',
        function: { name: b.name, arguments: JSON.stringify(b.input || {}) },
      }));
      if (!text && !toolCalls.length) continue;
      const msg = { role: 'assistant', content: text || null };
      if (toolCalls.length) msg.tool_calls = toolCalls;
      out.push(msg);
      continue;
    }
    // user：先把 tool_result 拆成 role=tool（必须紧跟在 assistant 的 tool_calls 后面），再放普通内容
    const toolImages = [];
    for (const b of blocks.filter((x) => x.type === 'tool_result')) {
      let text = blocksToText(b.content);
      if (b.is_error) text = '[出错] ' + text;
      out.push({ role: 'tool', tool_call_id: b.tool_use_id, content: text || '(空)' });
      if (Array.isArray(b.content)) for (const x of b.content) if (x.type === 'image') { const p = imageToPart(x.source); if (p) toolImages.push(p); }
    }
    // OpenAI 的 role=tool 不能放图片：截图单独作为一条只有图片的 user 消息跟在后面。
    // 故意不加文字说明——网关会把“最后一条 user 消息里的文字”当成用户说的话存进 chat_context。
    if (toolImages.length) out.push({ role: 'user', content: toolImages });
    const rest = blocks.filter((b) => b.type === 'text' || b.type === 'image');
    if (!rest.length) continue;
    if (rest.every((b) => b.type === 'text')) {
      out.push({ role: 'user', content: rest.map((b) => b.text).join('\n') });
    } else {
      out.push({
        role: 'user',
        content: rest.map((b) => (b.type === 'text' ? { type: 'text', text: b.text } : imageToPart(b.source))).filter(Boolean),
      });
    }
  }
  return out;
}

function toOpenAITools(tools) {
  return tools.map((t) => (t.type === 'function' && t.function ? t : {
    type: 'function',
    function: {
      name: t.name,
      description: t.description || '',
      parameters: t.input_schema && Object.keys(t.input_schema).length ? t.input_schema : { type: 'object', properties: {} },
    },
  }));
}

function toOpenAIRequest(payload) {
  const req = {
    model: payload.model,
    max_tokens: payload.max_tokens,
    stream: true,
    messages: toOpenAIMessages(payload.messages),
  };
  if (payload.system) req.messages.unshift({ role: 'system', content: typeof payload.system === 'string' ? payload.system : blocksToText(payload.system) });
  if (payload.tools && payload.tools.length) req.tools = toOpenAITools(payload.tools);
  return req;
}

// ---------- 响应：OpenAI SSE → Anthropic 事件 ----------
const OPEN = '<think>';
const CLOSE = '</think>';
const FINISH_MAP = { stop: 'end_turn', tool_calls: 'tool_use', function_call: 'tool_use', length: 'max_tokens', content_filter: 'end_turn' };

// 尾巴里可能是半个标签（如 "<thi"），先留着等下一块
function splitSafe(s, tag) {
  for (let k = Math.min(tag.length - 1, s.length); k > 0; k--) {
    if (tag.startsWith(s.slice(-k))) return [s.slice(0, -k), s.slice(-k)];
  }
  return [s, ''];
}

class OpenAIStreamTranslator {
  constructor(emit) {
    this.emit = emit;           // (anthropicEvent) => void
    this.started = false;
    this.nextIndex = 0;
    this.cur = null;            // 当前打开的 text/thinking 块 { kind, index }
    this.inThink = false;
    this.pending = '';
    this.tools = new Map();     // OpenAI tool_calls[].index → { index, id, name }
    this.finish = null;
    this.usage = null;
    this.done = false;
  }
  _start() {
    if (this.started) return;
    this.started = true;
    this.emit({ type: 'message_start', message: { id: 'msg_' + crypto.randomBytes(8).toString('hex'), type: 'message', role: 'assistant', content: [], model: '', stop_reason: null, usage: {} } });
  }
  _closeCur() {
    if (!this.cur) return;
    this.emit({ type: 'content_block_stop', index: this.cur.index });
    this.cur = null;
  }
  _emitPiece(kind, text) {
    if (!text) return;
    if (!this.cur || this.cur.kind !== kind) {
      this._closeCur();
      this.cur = { kind, index: this.nextIndex++ };
      this.emit({ type: 'content_block_start', index: this.cur.index, content_block: kind === 'text' ? { type: 'text', text: '' } : { type: 'thinking', thinking: '' } });
    }
    this.emit({ type: 'content_block_delta', index: this.cur.index, delta: kind === 'text' ? { type: 'text_delta', text } : { type: 'thinking_delta', thinking: text } });
  }
  _content(text, flush = false) {
    let s = this.pending + text;
    this.pending = '';
    while (s) {
      const tag = this.inThink ? CLOSE : OPEN;
      const i = s.indexOf(tag);
      if (i >= 0) {
        this._emitPiece(this.inThink ? 'thinking' : 'text', s.slice(0, i));
        this.inThink = !this.inThink;
        s = s.slice(i + tag.length);
        continue;
      }
      const [safe, rest] = flush ? [s, ''] : splitSafe(s, tag);
      this._emitPiece(this.inThink ? 'thinking' : 'text', safe);
      this.pending = rest;
      break;
    }
  }
  // 处理一行 data: 的内容（已去掉 "data:" 前缀）
  feed(data) {
    if (this.done) return;
    if (data === '[DONE]') return this.end();
    let chunk;
    try { chunk = JSON.parse(data); } catch { return; }
    this._start();
    if (chunk.error || chunk.type === 'error') {
      this.emit({ type: 'error', error: chunk.error ?? chunk, upstreamText: data });
      return;
    }
    if (chunk.usage && typeof chunk.usage === 'object') this.usage = chunk.usage;
    for (const choice of chunk.choices || []) {
      const d = choice.delta || choice.message || {};
      const reasoning = d.reasoning_content || d.reasoning || '';
      if (reasoning) { this._flushPending(); this._emitPiece('thinking', reasoning); }
      if (typeof d.content === 'string' && d.content) this._content(d.content);
      if (Array.isArray(d.tool_calls)) {
        for (const tc of d.tool_calls) {
          const key = tc.index ?? 0;
          let t = this.tools.get(key);
          if (!t) {
            this._flushPending();
            this._closeCur();
            t = { index: this.nextIndex++, id: tc.id || 'call_' + crypto.randomBytes(12).toString('hex'), name: tc.function?.name || '' };
            this.tools.set(key, t);
            this.emit({ type: 'content_block_start', index: t.index, content_block: { type: 'tool_use', id: t.id, name: t.name, input: {} } });
          }
          const args = tc.function?.arguments;
          if (args) this.emit({ type: 'content_block_delta', index: t.index, delta: { type: 'input_json_delta', partial_json: args } });
        }
      }
      if (choice.finish_reason) this.finish = choice.finish_reason;
    }
  }
  _flushPending() {
    if (this.pending) { const p = this.pending; this.pending = ''; this._content(p, true); }
  }
  end() {
    if (this.done) return;
    this.done = true;
    this._start();
    this._flushPending();
    this._closeCur();
    for (const t of this.tools.values()) this.emit({ type: 'content_block_stop', index: t.index });
    // 有的供应商带了 tool_calls 却报 finish_reason=stop，以实际有没有工具调用为准
    const stop = this.tools.size ? 'tool_use' : (FINISH_MAP[this.finish] || (this.finish ? 'end_turn' : null));
    const usage = this.usage ? { input_tokens: this.usage.prompt_tokens || 0, output_tokens: this.usage.completion_tokens || 0 } : {};
    this.emit({ type: 'message_delta', delta: { stop_reason: stop, stop_sequence: null }, usage });
    this.emit({ type: 'message_stop' });
  }
}

// 保留上游原文。先替换已知密钥（包括 JSON 和 URL 中的写法），再截取，避免在边界处漏出半个值。
function upstreamFailure(label, data, secrets = []) {
  let text = typeof data === 'string' ? data : JSON.stringify(data);
  if (data == null || !text) return label;
  const values = new Set();
  for (const key of secrets) {
    if (typeof key !== 'string' || !key) continue;
    values.add(key);
    values.add(JSON.stringify(key).slice(1, -1));
    values.add(encodeURIComponent(key));
    values.add(new URLSearchParams({ k: key }).toString().slice(2));
  }
  for (const value of [...values].sort((a, b) => b.length - a.length)) text = text.replaceAll(value, '***');
  return (label ? `${label}：${text}` : text).slice(0, 4000);
}
function connectionFailure(label, e, secrets = []) {
  const parts = [e?.message, e?.cause?.code ?? e?.code, e?.cause?.message].filter(Boolean);
  return upstreamFailure(label, [...new Set(parts)].join(' · ') || e?.name, secrets);
}

module.exports = { toOpenAIRequest, toOpenAIMessages, toOpenAITools, OpenAIStreamTranslator, upstreamFailure, connectionFailure };
