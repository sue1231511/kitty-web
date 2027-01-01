// ===== chat/07-path.js：当前路径和屏幕对齐（消息树、补画、对账） =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
    // ---------- 当前路径 ↔ 屏幕 ----------
    const isUserText = (m) => m.role === 'user' && m.content.some((b) => (b.type === 'text' && !b.ctx && b.text) || b.type === 'image');
    // 通话记录（2026-12-22）：只有一个带 call 的 ctx 块的 user 消息。单独成一轮，画在打电话的那一方（她打出去在右边，助手打来在左边），没有操作行
    const callOf = (m) => (m.role === 'user' && !isUserText(m) && (m.content.find((b) => b.type === 'text' && b.ctx && b.call) || {}).call) || null;
    // 把消息接着画到屏幕末尾（用户的话开新的一轮；助手的回复、工具结果并进当前这轮助手回复）
    function appendMessages(msgs) {
      const touched = new Set();
      for (const m of msgs) {
        let t; const call = callOf(m);
        if (call) { t = newTurn(call.dir === 'out' ? 'user' : 'assistant'); t.call = true; }
        else if (isUserText(m)) t = newTurn('user');
        else { t = state.turns[state.turns.length - 1]; if (!t || t.role !== 'assistant' || t.call || !t.msgs.length) t = newTurn('assistant'); }
        t.ids.push(m.id); t.msgs.push(m); touched.add(t);
        state.cur = t; renderStored(m, state.steps); state.cur = null;
      }
      for (const t of touched) renderActs(t);
      // 「刚才连接断了一下…写完会自动出现」：助手的回复真的同步出来了，这句就没用了，收掉（2026-12-22 用户嫌回复出来了小字还挂着）
      if (msgs.some((m) => m.role === 'assistant')) clearTransientNotes();
    }
    function clearTransientNotes() { document.querySelectorAll('#messages .note.transient').forEach((e) => e.remove()); }
    // 这条路径上助手已经回完了：最后一条是助手的、而且没有等着执行的工具
    const replyDone = (msgs) => { const m = msgs[msgs.length - 1]; return !!m && m.role === 'assistant' && !m.content.some((b) => b.type === 'tool_use'); };
    // keepHeld：同一个会话里重画时，把还没交给助手的那几轮（held）原样接回最下面，不丢、不变形
    // 重画前先把 state.hasMore 设好：最上面那一轮是不是「只加载了一半」要靠它判断（08-actions.js 的 renderActs）
    function renderPath(msgs, keepHeld) {
      const held = keepHeld ? state.turns.filter((t) => t.held) : [];
      $('#messages').innerHTML = ''; remoteDots = null;
      state.turns = []; state.steps = {}; state.editing = null;
      state.path = msgs.slice();
      paintOlder();
      appendMessages(msgs);
      for (const t of held) { $('#messages').appendChild(t.el); state.turns.push(t); }
    }
    // 分页（2026-12-29）：state.path 可能只是当前路径的后半段（state.hasMore = 上面还有）。
    // 服务器给的完整路径 msgs 里，屏幕上这段从第几条开始（old 是 msgs 的一段连续后缀之前的部分时）；对不上返回 -1
    function suffixAt(msgs, ids) {
      if (!ids.length) return 0;
      const k = msgs.findIndex((m) => m.id === ids[0]);
      if (k < 0 || (k > 0 && !state.hasMore) || k + ids.length > msgs.length) return -1;
      return ids.every((id, i) => msgs[k + i].id === id) ? k : -1;
    }
    // 服务器的当前路径来了：开头一样就只补后面的（不重画，免得跳），否则整段重画
    // 只加载了后半段时（分页），屏幕上这段是服务器路径的连续一段就照样只补后面的，上面没加载的部分留给往上翻
    function applyPath(data) {
      const old = state.path || [];
      const msgs = data.messages || [];
      const k = state.turns.every((t) => t.held || t.msgs.length) ? suffixAt(msgs, old.map((m) => m.id)) : -1;
      if (k >= 0) {
        msgs.slice(k, k + old.length).forEach((m, i) => Object.assign(old[i], m)); // 兄弟信息可能变了（另一端编辑/重新生成）
        const extra = msgs.slice(k + old.length);
        state.hasMore = k > 0;
        state.path = old.concat(extra);
        appendMessages(extra);
        refreshActs(); paintOlder();
      } else { state.hasMore = false; renderPath(msgs, true); } // 全量结果整段重画：上面没有更早的了
      state.sig = data.sig;
    }
    // 自己这轮发完：屏幕上的消息是边收边画的，跟服务器对一下编号；对得上就只补上数据和操作行（不重画，截图小图保留）
    function reconcile(data, keepNote) {
      const msgs = data.messages || [];
      // 没有编号的轮：多是没写出东西的助手轮，清掉；她还没交出去的话（held）留着
      for (const t of state.turns.filter((x) => !x.ids.length && !x.held)) { if (!t.el.querySelector('.note')) t.el.remove(); }
      state.turns = state.turns.filter((x) => x.ids.length || x.held);
      const shown = state.turns.flatMap((t) => t.ids);
      // 屏幕上的必须正好是服务器路径的末尾一段（只加载了后半段时 k > 0，上面的留给往上翻）
      const k = msgs.length - shown.length;
      const ok = shown.length ? k >= 0 && (k === 0 || state.hasMore) && shown.every((id, i) => id === msgs[k + i].id) : !msgs.length;
      if (ok) {
        const byId = new Map(msgs.map((m) => [m.id, m]));
        for (const t of state.turns) t.msgs = t.ids.map((id) => byId.get(id));
        state.hasMore = k > 0;
        state.path = msgs.slice(k); state.sig = data.sig;
        refreshActs(); paintOlder();
      } else {
        state.hasMore = false; // 全量结果整段重画：上面没有更早的了
        renderPath(msgs, true); state.sig = data.sig;
        if (keepNote && !(/transient/.test(keepNote.cls || '') && replyDone(msgs))) note(keepNote.text, keepNote.cls);
      }
      if (replyDone(msgs)) clearTransientNotes();
      // 对完账会给最后一轮加操作行（或整段重画），内容变高；她本来在底部就跟着滚到底（她往上翻着时 scroll 自己会不动）
      scroll();
    }
    // 网页拉消息都带 images=ref：base64 图片换成引用，原图按需走 /api/messages/:id/images/:index（2026-12-29）
    const msgsUrl = (sid, qs) => '/api/sessions/' + sid + '/messages?images=ref' + (qs ? '&' + qs : '');
    // 同步 / 发完对账仍用完整路径（不分页），applyPath / reconcile 按上面的规则对齐
    async function fetchPath() {
      const sid = state.sessionId;
      // 15 秒超时：手机切网络时请求可能永远不回来，state.pulling 卡住就再也不同步了
      const data = await apiJson(msgsUrl(sid), { signal: AbortSignal.timeout(15000) });
      if (!data || !Array.isArray(data.messages)) throw new Error('服务器返回的消息格式不对');
      return state.sessionId === sid ? data : null;
    }

    // ---------- 加载中 / 加载失败占位（2026-12-29：切换会话时右边不再是一片空白） ----------
    function showViewStatus(kind, text, retry) {
      const box = $('#messages');
      box.innerHTML = ''; remoteDots = null;
      const d = document.createElement('div');
      d.className = 'view-status ' + kind;
      if (kind === 'loading') d.innerHTML = '<span class="vs-spin"></span><span>正在加载…</span>';
      else {
        d.innerHTML = '<span class="vs-t"></span><button type="button" class="vs-retry">重试</button>';
        d.querySelector('.vs-t').textContent = text || '没加载出来';
        d.querySelector('.vs-retry').addEventListener('click', () => retry && retry());
      }
      box.appendChild(d);
    }

    // ---------- 往上翻加载更早的消息（2026-12-29） ----------
    // 打开会话只拉最近 40 条；翻到顶部附近（或第一页不满一屏）自动用 before=最早一条 再拉 40 条，接在上面整段重画（这样跨页的一轮能正确并成一轮），
    // 重画后按原来看着的那一轮把滚动位置对回去，不跳。翻页返回的 sig 不写进 state.sig（尾部的变化交给同步）；reset:true（分支变了）就重新拉完整路径。
    // 正在发送、编辑时不翻（整段重画会打断），等结束后再翻
    let olderCtl = null;
    function cancelOlder() { if (olderCtl) { const c = olderCtl; olderCtl = null; c.abort(); } }
    function paintOlder() {
      const box = $('#messages');
      let el = box.querySelector(':scope > .older');
      if (!state.hasMore) { if (el) el.remove(); return; }
      if (!el) {
        el = document.createElement('button'); el.type = 'button'; el.className = 'older';
        el.addEventListener('click', () => { state.olderError = null; loadOlder(); });
      }
      if (box.firstChild !== el) box.insertBefore(el, box.firstChild);
      el.disabled = state.loadingOlder;
      el.classList.toggle('err', !!state.olderError);
      el.textContent = state.loadingOlder ? '正在加载更早的消息…' : state.olderError ? '更早的消息没加载出来，点这里重试' : '加载更早的消息';
    }
    function maybeLoadOlder() {
      if (!state.hasMore || state.loadingOlder || state.olderError) return;
      if (msgBox.scrollTop < 400) loadOlder();
    }
    msgBox.addEventListener('scroll', maybeLoadOlder, { passive: true });
    // 滚动锚点：屏幕上第一轮还看得见的（有编号的）那一轮，记它最后一条消息和它底边的位置；轮并起来后底边不动
    function scrollAnchor() {
      const top = msgBox.getBoundingClientRect().top;
      for (const t of state.turns) {
        if (!t.ids.length) continue;
        const r = t.el.getBoundingClientRect();
        if (r.bottom > top) return { id: t.ids[t.ids.length - 1], bottom: r.bottom - top };
      }
      return null;
    }
    function restoreAnchor(a, oldHeight, oldTop) {
      if (a) {
        const t = state.turns.find((x) => x.ids.includes(a.id));
        if (t) { msgBox.scrollTop += t.el.getBoundingClientRect().bottom - msgBox.getBoundingClientRect().top - a.bottom; return; }
      }
      msgBox.scrollTop = oldTop + (msgBox.scrollHeight - oldHeight);
    }
    async function loadOlder() {
      const view = sendView, sid = state.sessionId;
      const first = state.path[0];
      if (!state.hasMore || state.loadingOlder || !sid || !first || view.loading || view.failed || state.busy || state.editing) return;
      state.loadingOlder = true; state.olderError = null; paintOlder();
      const ctl = olderCtl = new AbortController();
      const timer = setTimeout(() => ctl.abort(new DOMException('timeout', 'TimeoutError')), 15000);
      let failed = null, done = false;
      try {
        const data = await apiJson(msgsUrl(sid, 'limit=40&before=' + first.id), { signal: ctl.signal });
        if (sendView !== view || state.sessionId !== sid) return;
        if (!data || !Array.isArray(data.messages)) throw new Error('服务器返回的消息格式不对');
        if (data.reset) { state.sig = null; setTimeout(() => pullPath().catch(() => {}), 0); return; } // 最早那条已经不在当前路径上：重新拉
        // 等的时候屏幕变了（同步重画、开始发送、在编辑）：这次的不要了，之后再翻
        if (state.path[0]?.id !== first.id || state.busy || state.editing) return;
        const older = data.messages.filter((m) => m.id < first.id);
        const oldHeight = msgBox.scrollHeight, oldTop = msgBox.scrollTop;
        const anchor = scrollAnchor();
        const dots = remoteDots, live = liveEl;
        state.hasMore = !!data.has_more && older.length > 0;
        state.loadingOlder = false;
        renderPath(older.concat(state.path), true);
        if (live) msgBox.appendChild(live);
        if (dots) { msgBox.appendChild(dots); remoteDots = dots; }
        restoreAnchor(anchor, oldHeight, oldTop);
        done = true;
      } catch (err) {
        if (sendView === view && ctl.signal.reason?.name !== 'AbortError') failed = err;
      } finally {
        clearTimeout(timer);
        if (olderCtl === ctl) olderCtl = null;
        if (sendView === view) {
          state.loadingOlder = false; state.olderError = failed;
          paintOlder();
          if (done) setTimeout(maybeLoadOlder, 0); // 还在顶部附近（或者还不满一屏）就接着翻
        }
      }
    }




