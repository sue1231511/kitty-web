// ===== chat/01-format.js：文字排版：转义、Markdown、按空行拆气泡、复制用纯文本、相对时间 =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
// 助手聊天界面核心（网页和 Chrome 侧边栏共用：侧边栏的插件壳用 iframe 直接打开这个网页，插件里没有拷贝）
//
// 用法：KittyChat.start({
//   apiBase: '',                // 同源留空
//   getToken: () => token|null, // 在插件壳里用 Bearer（token 存在壳的 chrome.storage + 本页 localStorage）；普通网页返回 null，走 Cookie
//   setToken: (t) => {},        // 登录成功/退出/401 时保存或清掉 token
//   client: 'web' | 'extension',
//   tools: [...] | async () => [...], // 可选：带给模型的工具定义（插件壳里从 /api/tools 拿）
//   runTool: async (toolUse, ui) => ({ content, is_error }), // 可选：执行工具
//   beforeLogin: async (o) => 错误文字|null, // 可选：登录前的准备
//   onLogin: () => {},          // 可选：登录成功、进入聊天页之后
//   getContext: () => string,   // 可选：随这条消息发给模型、但不显示的一句话（侧边栏：用户交给助手的标签页）
//   openTab: (tabId) => {},     // 可选：浏览器步骤卡片上的「打开标签页」
// })
// 同步：页面可见时每 3 秒问一次 /api/sync，另一端（侧边栏 / 普通网页）发的消息、助手的回复、会话列表变化会自动出现；
// 自己正在发送/流式接收时不拉，免得打断或重复。
// 消息是树：屏幕上只画当前路径；编辑 / 重新生成 / 重新发送都在旁边长出新的一支，「‹ 2/3 ›」切换（服务器记住选的哪支，另一端跟着换）。
// 返回 { send, note, api, apiJson }
(function () {
  'use strict';
  // 名字、开关等配置来自服务器 /config.js（server/brand.js，环境变量），没加载到时用中性默认值
  const BR = Object.assign({ assistantName: '助手', assistantPronoun: 'TA', userRef: '用户', userPronoun: 'TA', appName: 'Chat', extensionName: '助手侧边栏', voiceUrl: '', callToolName: 'call_user', attachedKey: 'attached_by_user', ringEnabled: false }, self.APP_CONFIG);
  const $ = (sel) => document.querySelector(sel);
  // 工具轮数不设上限、也不自动停：只有用户点停止键才停（她 2026-12-17 说「人家在忙不行吗」）
  const SYNC_MS = 3000;
  // 浏览器工具：步骤显示成「浏览器」卡片（动作描述 + 小截图 + 打开标签页）
  const BROWSER_TOOL = /^(open_url|read_page|click|type|scroll|screenshot|list_tabs|switch_tab|go_back|wait|navigate)$|^browser_/;

  function esc(s) {
    return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }
  // 轻量 Markdown（先转义，避免注入）：代码块、标题、有序/无序列表、段落；行内代码、粗体；全角括号里的动作描写单独上色。
  // 以前整段 \n→<br>，空行就成了两个 <br>（一个空行 = 一整行高的空白，看着很散）；现在空行只是分段，连续多个空行折成一个段距
  function inline(s) {
    return esc(s)
      .replace(/`([^`\n]+)`/g, '<code>$1</code>')
      .replace(/\*\*([^*\n]+)\*\*/g, '<b>$1</b>')
      // 2027-01-01 链接能点：Markdown 链接 [文字](网址) 和裸网址都变成 <a>，新标签页打开；代码里的不变
      .replace(/\[([^\]\n]{1,200})\]\((https?:\/\/[^\s)<>"]+)\)/g, (m, t, u) => '<a href="' + u + '" target="_blank" rel="noopener noreferrer">' + t + '</a>')
      .replace(/(?<![="'>\/\w])https?:\/\/[^\s<>"'（）()，。、；：！？【】「」《》]+/g, (u) => {
        const tail = (u.match(/[.,;:!?]+$/) || [''])[0]; const url = tail ? u.slice(0, -tail.length) : u;
        return '<a href="' + url + '" target="_blank" rel="noopener noreferrer">' + url + '</a>' + tail;
      })
      .replace(/（[^（）\n]{1,300}）/g, '<span class="act">$&</span>');
  }
  function mdBlocks(seg) {
    let html = ''; let para = []; let list = null;
    const flushPara = () => {
      if (!para.length) return;
      // 单独一行的粗体（「**它是什么**」）当小标题：上面空一点、紧贴下文
      const bh = para.length === 1 && /^\*\*[^*\n]{1,40}\*\*[:：]?$/.test(para[0]);
      html += (bh ? '<p class="bh">' : '<p>') + para.map(inline).join('<br>') + '</p>'; para = [];
    };
    const flushList = () => {
      if (!list) return;
      const items = list.items.map((it) => '<li>' + it.map(inline).join('<br>') + '</li>').join('');
      html += list.type === 'ol' ? '<ol' + (list.start > 1 ? ' start="' + list.start + '"' : '') + '>' + items + '</ol>' : '<ul>' + items + '</ul>';
      list = null;
    };
    // 表格：连续几行「| … |」；第二行是 |---|:---:| 这种分隔行时，第一行当表头
    let table = null;
    const cells = (t) => t.replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim());
    const isSep = (t) => /^\|?(\s*:?-{2,}:?\s*\|)+\s*:?-{0,}:?\s*\|?$/.test(t) && t.includes('-');
    const flushTable = () => {
      if (!table) return;
      const rows = table.rows; let head = null; let body = rows;
      if (rows.length > 1 && isSep(rows[1])) { head = cells(rows[0]); body = rows.slice(2); }
      const tr = (cs, tag) => '<tr>' + cs.map((c) => '<' + tag + '>' + inline(c) + '</' + tag + '>').join('') + '</tr>';
      html += '<div class="tbl"><table>' + (head ? '<thead>' + tr(head, 'th') + '</thead>' : '')
        + '<tbody>' + body.filter((r) => !isSep(r)).map((r) => tr(cells(r), 'td')).join('') + '</tbody></table></div>';
      table = null;
    };
    let blank = false;
    for (const line of seg.split('\n')) {
      const t = line.trim();
      if (/^\|.*\|$/.test(t) && t.length > 2) { flushPara(); flushList(); (table = table || { rows: [] }).rows.push(t); blank = false; continue; }
      flushTable();
      if (!t) { flushPara(); blank = true; continue; }
      let mm;
      if ((mm = t.match(/^(#{1,6})\s+(.+)$/))) {
        flushPara(); flushList();
        const lv = mm[1].length <= 2 ? 'h3' : 'h4';
        html += '<' + lv + '>' + inline(mm[2].replace(/\s*#+\s*$/, '')) + '</' + lv + '>';
      } else if (/^\*\*[^*\n]{1,40}\*\*[:：]?$/.test(t)) {
        flushPara(); flushList(); para = [t]; flushPara(); // 单独一行的粗体 = 小标题，自成一段
      } else if (/^(-{3,}|\*{3,}|_{3,})$/.test(t)) {
        flushPara(); flushList(); html += '<hr>';
      } else if ((mm = t.match(/^(\d{1,3})[.、)）]\s*(.+)$/)) && (/^\d{1,3}[.)]\s/.test(t) || /^\d{1,3}[、）]/.test(t))) {
        flushPara();
        if (list && list.type !== 'ol') flushList();
        if (!list) list = { type: 'ol', start: Number(mm[1]), items: [] };
        list.items.push([mm[2]]);
      } else if ((mm = t.match(/^[-*•·]\s+(.+)$/))) {
        flushPara();
        if (list && list.type !== 'ul') flushList();
        if (!list) list = { type: 'ul', items: [] };
        list.items.push([mm[1]]);
      } else if (list && !blank && /^\s{2,}/.test(line)) {
        list.items[list.items.length - 1].push(t); // 列表项的续行
      } else {
        flushList(); para.push(t);
      }
      blank = false;
    }
    flushTable(); flushPara(); flushList();
    return html;
  }
  function md(text) {
    const parts = String(text).replace(/\r\n?/g, '\n').split(/```/);
    return parts.map((seg, i) => {
      if (i % 2 === 1) return '<pre><code>' + esc(seg.replace(/^[^\n]*\n/, '').replace(/\n$/, '')) + '</code></pre>';
      return mdBlocks(seg);
    }).join('');
  }
  // 像 QQ 一样一句一句：助手的一段回复按空行拆成几条气泡。代码块里的空行不拆；
  // 连着的列表项、单独一行的小标题跟下面的内容并在同一条里
  function splitChunks(text) {
    const parts = []; let buf = ''; let inCode = false;
    for (const line of String(text).replace(/\r\n?/g, '\n').split('\n')) {
      if (/^\s*```/.test(line)) inCode = !inCode;
      if (!inCode && !line.trim()) { if (buf.trim()) parts.push(buf.trim()); buf = ''; continue; }
      buf += (buf ? '\n' : '') + line;
    }
    if (buf.trim()) parts.push(buf.trim());
    // 单独一段分隔线（---、***、___）：在 QQ 式气泡里本来就是分开的，不再单独画一个「空」气泡（2026-12-17 她问「咋空格也算一个」）
    for (let k = parts.length - 1; k >= 0; k--) if (/^(-{3,}|\*{3,}|_{3,})$/.test(parts[k])) parts.splice(k, 1);
    const isList = (s) => /^\s*([-*•·]\s|\d{1,3}[.)]\s|\d{1,3}[、）])/.test(s);
    const isHead = (s) => !s.includes('\n') && /^(#{1,6}\s+.+|\*\*[^*\n]{1,40}\*\*[:：]?)$/.test(s.trim());
    // 2026-12-31 用户要的：助手在「> 引用：用户说「……」」那行后面空了一行时，引用不单独成一个气泡，并到下一段顶上
    const isQuote = (s) => !s.includes('\n') && /^> 引用：[^\n「]{1,12}说「[^\n]*」$/.test(s);
    const out = [];
    for (const p of parts) {
      const prev = out[out.length - 1];
      if (prev != null && isQuote(prev)) out[out.length - 1] = prev + '\n' + p;
      else if (prev != null && (isHead(prev) || (isList(p) && isList(prev.split('\n').pop())))) out[out.length - 1] = prev + '\n\n' + p;
      else out.push(p);
    }
    return out.length ? out : [''];
  }
  // 复制用的纯文本
  function plainText(blocks) {
    return (blocks || []).filter((b) => b.type === 'text' && !b.ctx && b.text).map((b) => b.text).join('\n\n');
  }
  // 相对时间（「3 小时前」）和完整时间（悬停看）
  const pad = (n) => String(n).padStart(2, '0');
  function fullTime(ts) { const t = new Date(ts); return t.getFullYear() + '年' + (t.getMonth() + 1) + '月' + t.getDate() + '日 ' + pad(t.getHours()) + ':' + pad(t.getMinutes()); }
  function relTime(ts) {
    const d = (Date.now() - ts) / 1000;
    if (d < 60) return '刚刚';
    if (d < 3600) return Math.floor(d / 60) + ' 分钟前';
    if (d < 86400) return Math.floor(d / 3600) + ' 小时前';
    const days = Math.floor(d / 86400);
    if (days < 30) return days + ' 天前';
    const t = new Date(ts); return t.getFullYear() + '/' + (t.getMonth() + 1) + '/' + t.getDate();
  }
