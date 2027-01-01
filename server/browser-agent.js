// 浏览器助手（2026-12-26，用户要求）：助手调 browser_task 把一整件网页上的事交出去，
// 这里用一个便宜的模型自己循环调用 browser_ 工具（打开、读页、点、输、拖滑块、截图……），做完只回一段结果。
// 截图和页面全文只进助手的上下文，不进助手的，省额度。
//
// 用哪个模型：环境变量 BROWSER_AGENTS（JSON 数组，按顺序试，前一个报错就换下一个）：
//   [{"name":"GPT识图","url":"https://.../v1","key":"...","model":"gpt-6.2-sol","vision":true},
//    {"name":"GLM","url":"https://.../v4","key":"...","model":"glm-5.3","vision":false}]
// vision=false 的模型不给截图工具，只靠 read_page 的文字干活（过不了要看图的验证，会如实说）。
// 走 OpenAI /chat/completions 格式。
'use strict';
const B = require('./brand').get(); // 名字、域名等个人化配置（环境变量，见 brand.js）

const AGENTS = (() => {
  try { const a = JSON.parse(process.env.BROWSER_AGENTS || '[]'); return Array.isArray(a) ? a.filter((x) => x && x.url && x.model) : []; }
  catch { console.error('[浏览器助手] BROWSER_AGENTS 不是合法 JSON'); return []; }
})();
const TOTAL_MS = 6 * 60e3;   // 一件事最多 6 分钟
const CALL_MS = 90e3;        // 单次模型请求最多 90 秒
const KEEP_IMAGES = 2;       // 上下文里只留最近 2 张截图

const SYSTEM = `你是浏览器助手，替${B.ai}在${B.userRef}电脑的 Chrome 里办事。${B.ai}给你一个目标，你自己用工具一步步做完。
规则：
- 先 browser_read_page 看页面再动手；点完、输完看返回或再读一次确认结果。
- 用 read_page 给的编号 ref 操作元素，编号过期了就重新 read_page。
- 滑块、拼图、转图、按轨迹画线这类验证码由你自己过，${B.userRef}不在电脑前，不许把它推给${B.she}。做法：read_page 找到验证框和滑块的编号，browser_screenshot 给 ref 只截验证框看清楚，用返回的 geometry 把图上像素换成网页坐标，再 browser_drag：
  · 拼图/滑块：按住滑块按钮，dx = 拼图块到缺口的横向距离；
  · 按轨迹画线：path 给一串点（相对验证框左上角），照图里的线依次描过去，点取密一点（拐弯处多取）；
  · 拖完再截图看结果，没过就按偏差调整，换了新图就重新量。至少认真试 5 次才可以说过不了，并写明每次试了什么。
- 只有短信验证码、密码、扫码这类只有${B.userRef}手里有的东西才停下来，在结果里说清楚需要${B.she}提供什么。
- 不要编造页面上没有的信息。做不到就说卡在哪一步、页面上看到什么。
- 同一件事只用一个标签页：第一次 browser_open_url 新开，之后再打开网址都传 new_tab=false 在这个标签页里跳转。做完你开过的其它标签页会被自动关掉，只留最后停的那一页。
- 做完就停止调用工具，用一段简短的中文写结果：做成了什么、带回的信息、当前停在哪个页面。`;

const strip = (t) => ({ type: 'function', function: { name: t.name, description: t.description, parameters: (() => { const s = JSON.parse(JSON.stringify(t.inputSchema)); delete s.properties.device; s.required = (s.required || []).filter((k) => k !== 'device'); return s; })() } });

function toolList(vision) {
  const { TOOLS } = require('./bridge');
  return TOOLS.filter((t) => t.name.startsWith('browser_') && t.name !== 'browser_task' && (vision || t.name !== 'browser_screenshot')).map(strip);
}

async function chat(agent, messages, tools, signal) {
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), CALL_MS);
  const onAbort = () => ctl.abort();
  signal.addEventListener('abort', onAbort);
  try {
    const r = await fetch(agent.url.replace(/\/+$/, '') + '/chat/completions', {
      method: 'POST', signal: ctl.signal, redirect: 'error',
      headers: { 'Content-Type': 'application/json', ...(agent.key ? { Authorization: 'Bearer ' + agent.key } : {}) },
      body: JSON.stringify({ model: agent.model, messages, tools, tool_choice: 'auto', max_tokens: 2000 }),
    });
    const text = await r.text();
    const { upstreamFailure } = require('./openai');
    if (!r.ok) throw new Error(upstreamFailure(`HTTP ${r.status}`, text, [agent.key]));
    const j = JSON.parse(text);
    if (j.error) throw new Error(upstreamFailure('助手模型出错', text, [agent.key]));
    const m = j.choices && j.choices[0] && j.choices[0].message;
    if (!m || (agent.key && JSON.stringify(m).includes(agent.key))) throw new Error('助手返回内容不可用');
    return { msg: m, usage: j.usage || null };
  } finally { clearTimeout(timer); signal.removeEventListener('abort', onAbort); }
}

// 旧截图换成一句话，只留最近 KEEP_IMAGES 张
function pruneImages(messages) {
  let seen = 0;
  for (let i = messages.length - 1; i >= 0; i--) {
    const m = messages[i];
    if (m.role !== 'user' || !Array.isArray(m.content)) continue;
    if (!m.content.some((c) => c.type === 'image_url')) continue;
    if (++seen > KEEP_IMAGES) m.content = m.content.filter((c) => c.type !== 'image_url').concat([{ type: 'text', text: '（较早的截图已省略）' }]);
  }
}

async function run(device, a, { callTool, onProgress }) {
  const txt = (o, err) => ({ content: [{ type: 'text', text: typeof o === 'string' ? o : JSON.stringify(o, null, 1) }], isError: !!err });
  if (!AGENTS.length) return txt('浏览器助手没配置（服务器缺 BROWSER_AGENTS），这次请你自己用 browser_ 工具做', true);
  const goal = String(a.goal || '').trim();
  if (!goal) return txt('goal 不能为空', true);
  const maxSteps = Math.min(Math.max(Number(a.max_steps) || 30, 1), 60);
  const ctl = new AbortController();
  const deadline = setTimeout(() => ctl.abort(), TOTAL_MS);
  const t0 = Date.now();
  let ai = 0;               // 当前用第几个模型
  let steps = 0, lastShot = '';
  const opened = []; let lastTab = null; // 助手自己新开的标签页；做完只留最后停的那一页（2026-12-29 用户：标签页开了不关）
  const log = [];
  const usage = { prompt: 0, completion: 0 };
  const startMessages = () => [
    { role: 'system', content: SYSTEM },
    { role: 'user', content: `目标：${goal}${a.start_url ? `\n从这个网址开始：${a.start_url}` : ''}\n（设备：${device}，工具里不用写 device）` },
  ];
  let messages = startMessages();
  try {
    while (steps < maxSteps) {
      const agent = AGENTS[ai];
      const tools = toolList(!!agent.vision);
      let res;
      try { res = await chat(agent, messages, tools, ctl.signal); }
      catch (e) {
        if (ctl.signal.aborted) throw new Error('超时（6 分钟）');
        const reason = /^(HTTP \d{3}|助手模型出错|助手返回内容不可用)/.test(e.message) ? e.message
          : require('./openai').connectionFailure('助手模型请求失败', e, [agent.key]);
        console.error('[浏览器助手]', reason);
        if (++ai >= AGENTS.length) throw new Error(reason);
        // 换模型：换成不能看图的就去掉历史里的图
        if (!AGENTS[ai].vision) messages = messages.map((m) => (Array.isArray(m.content) ? { ...m, content: m.content.filter((c) => c.type !== 'image_url') } : m));
        continue;
      }
      if (res.usage) { usage.prompt += res.usage.prompt_tokens || 0; usage.completion += res.usage.completion_tokens || 0; }
      const m = res.msg;
      const calls = m.tool_calls || [];
      messages.push({ role: 'assistant', content: m.content || '', ...(calls.length ? { tool_calls: calls } : {}) });
      if (!calls.length) {
        const out = { ok: true, result: String(m.content || '').trim() || '（助手没写结果）', steps, seconds: Math.round((Date.now() - t0) / 1000), model: agent.model, ...(lastShot ? { last_screenshot: lastShot } : {}) };
        return txt(out);
      }
      const images = [];
      for (const c of calls) {
        steps++;
        let input = {};
        try { input = JSON.parse(c.function.arguments || '{}'); } catch { input = {}; }
        const name = c.function.name;
        let out;
        if (!name.startsWith('browser_') || name === 'browser_task') out = txt('没有这个工具', true);
        else { try { out = await callTool(name, { ...input, device }); } catch (e) { out = txt('执行失败：' + e.message, true); } }
        const text = (out.content || []).filter((x) => x.type === 'text').map((x) => x.text).join('\n');
        if (name === 'browser_open_url' && !out.isError) { const t = text.match(/"tab_id":\s*(\d+)/); if (t) { const id = Number(t[1]); if (!opened.includes(id)) opened.push(id); lastTab = id; } }
        else if (Number.isInteger(input.tab_id)) lastTab = input.tab_id;
        const img = (out.content || []).find((x) => x.type === 'image');
        if (img) { images.push(`data:${img.mimeType || 'image/jpeg'};base64,${img.data}`); const u = text.match(/"image_url":\s*"([^"]+)"/); if (u) lastShot = u[1]; }
        messages.push({ role: 'tool', tool_call_id: c.id, content: text.slice(0, 12000) || (out.isError ? '失败' : 'ok') });
        log.push(`${name} ${out.isError ? '✗' : '✓'}`);
        if (typeof onProgress === 'function') { try { onProgress({ step: steps, tool: name, ok: !out.isError }); } catch { /* 进度只是给界面看的 */ } }
      }
      if (images.length) messages.push({ role: 'user', content: [{ type: 'text', text: '上面截图的图片：' }, ...images.map((u) => ({ type: 'image_url', image_url: { url: u } }))] });
      pruneImages(messages);
    }
    return txt({ ok: false, error: `${maxSteps} 步还没做完，先停下了`, done_steps: log.slice(-10), ...(lastShot ? { last_screenshot: lastShot } : {}) }, true);
  } catch (e) {
    return txt({ ok: false, error: '浏览器助手没做完：' + e.message, steps, done_steps: log.slice(-10), ...(lastShot ? { last_screenshot: lastShot } : {}) }, true);
  } finally {
    clearTimeout(deadline);
    for (const id of opened) {
      if (id === lastTab) continue;
      try { await callTool('browser_close_tab', { tab_id: id, device }); } catch { /* 关不掉就算了 */ }
    }
    console.log(`[浏览器助手] ${steps} 步 ${Math.round((Date.now() - t0) / 1000)}s tokens ${usage.prompt}/${usage.completion}`);
  }
}

module.exports = { run, configured: () => AGENTS.length > 0 };

