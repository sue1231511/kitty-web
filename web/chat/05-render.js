// ===== chat/05-render.js：画消息：一轮一轮、气泡、小字提示 =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
    // ---------- 渲染 ----------
    // 消息按「轮」包起来：用户的一句话是一轮（.turn.user）；助手的回复（含中间的工具调用和工具结果）是一轮（.turn.assistant）。
    // 每轮最后有一行悬停操作（.acts）：相对时间 + 按钮；有多个版本时「‹ 2/3 ›」常显示
    // held：她刚发、还没交给助手的话（攒着的一批 / 回复中插的话）。这种轮没有消息编号，
    // 对账（reconcile）和重画（renderPath）时要留着，不然屏幕上就没了，之后只能用一个拼起来的气泡补画（2026-12-21 的 bug）。
    // 新开的正式轮插在这些「还没交出去的」前面，让它们一直待在最下面
    function newTurn(role, held) {
      const el = document.createElement('div');
      el.className = 'turn ' + role;
      const t = { el, role, ids: [], msgs: [], acts: null, held: !!held };
      el._turn = t;
      const box = $('#messages');
      const firstHeld = held ? null : state.turns.find((x) => x.held && x.el.parentNode === box);
      if (firstHeld) { box.insertBefore(el, firstHeld.el); state.turns.splice(state.turns.indexOf(firstHeld), 0, t); return t; }
      if (remoteDots && remoteDots.parentNode === box) box.insertBefore(el, remoteDots); else box.appendChild(el);
      state.turns.push(t);
      return t;
    }
    function add(el) {
      const t = state.cur;
      if (t) t.el.insertBefore(el, t.acts || null); else $('#messages').appendChild(el);
      return el;
    }
    function bubble(role) {
      const div = document.createElement('div');
      div.className = 'msg ' + role;
      return add(div);
    }
    // 跟着新内容滚到底：只有她本来就停在底部（或 force：她自己刚发话、刚打开会话、要她点头）才滚。
    // 她往上翻着看（或手指还按在屏幕上）时不动，免得跟她抢屏幕；她自己滑回底部，又会接着跟
    // 判断办法：记住上次自动滚到的位置；现在的位置比它靠上（她往上翻了），并且离底部还远，就不动
    let lastAuto = 0, touching = false;
    const msgBox = $('#messages');
    msgBox.addEventListener('touchstart', () => { touching = true; }, { passive: true });
    msgBox.addEventListener('touchend', () => { touching = false; }, { passive: true });
    msgBox.addEventListener('touchcancel', () => { touching = false; }, { passive: true });
    function scroll(force) {
      if (!force) {
        if (touching) return;
        const dist = msgBox.scrollHeight - msgBox.scrollTop - msgBox.clientHeight;
        if (msgBox.scrollTop < lastAuto - 4 && dist >= 80) return;
      }
      msgBox.scrollTop = msgBox.scrollHeight; lastAuto = msgBox.scrollTop;
    }
    // ---------- 回复（引用）某条消息 ----------
    // 引用写在她那句话的文字开头，发给模型的也就是这段文字（网关、数据库都不用改，刷新后照样能认出来）：
    //   > 引用：助手说「被引用的话（压成一行，最多 200 字）」
    //   （空一行）
    //   她的话
    const QUOTE_RE = /^> 引用：([^\n「]{1,12})说「([^\n]*)」(?:\n\n|\n|$)/;
    function splitQuote(text) {
      const m = typeof text === 'string' ? text.match(QUOTE_RE) : null;
      return m ? { who: m[1], quote: m[2], body: text.slice(m[0].length), prefix: m[0] } : null;
    }
    const stripQuote = (text) => { const q = splitQuote(text); return q ? q.body : text; };
    // 2026-12-30 用户要的：助手也能引用她的某一句话，格式和她的引用一样（一段开头「> 引用：用户说「……」」，下一行是他的话）
    // 助手的气泡都走这里：有引用就在顶上画同样的淡色小引用块，没有就和原来一样
    function asstHtml(text) {
      const q = splitQuote(text);
      if (!q) return md(text);
      const t = q.who + '：' + q.quote;
      return '<div class="quote" title="' + esc(t) + '">' + esc(t) + '</div>' + (q.body.trim() ? md(q.body) : '');
    }
    // 她的一段文字 → 一个气泡；带引用时气泡顶上一行淡色小引用块
    function userTextBubble(role, text) {
      const d = bubble(role);
      const q = splitQuote(text);
      if (!q) { d.innerHTML = md(text); return d; }
      const box = document.createElement('div'); box.className = 'quote';
      box.textContent = q.who + '：' + q.quote; box.title = box.textContent;
      d.appendChild(box);
      if (q.body.trim()) d.insertAdjacentHTML('beforeend', md(q.body)); else d.classList.add('quote-only');
      return d;
    }
    // 她发的一条消息（字符串，或 content 数组）画在当前这一轮：每个文字块一个气泡，每张图一个图片气泡，文件是文件卡片。
    // 刚发时和刷新后从服务器拉回来时走同一套，所以两边看起来一样
    function paintUser(content, role) {
      role = role || 'user';
      if (typeof content === 'string') { if (content.trim()) userTextBubble(role, content); return; }
      for (const b of content || []) {
        if (b.type === 'text' && b.ctx) continue;
        if (b.type === 'text' && b.text) {
          const fm = b.text.match(FILE_RE);
          if (fm) fileBubble(role, fm[1], null); else userTextBubble(role, b.text);
        } else if (b.type === 'image' && b.source && b.source.data) imageBubble(role, 'data:' + (b.source.media_type || 'image/jpeg') + ';base64,' + b.source.data);
        else if (b.type === 'image' && b.ref) refImageBubble(role, b); // 网页拿到的是图片引用，原图按需取（2026-12-29）
        else if (b.type === 'image') { const d = bubble(role); d.classList.add('img'); d.textContent = '图片'; }
      }
    }
    function note(text, cls) {
      const d = document.createElement('div'); d.className = 'note ' + (cls || ''); d.textContent = text;
      add(d); scroll(); return d;
    }



