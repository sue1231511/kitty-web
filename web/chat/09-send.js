// ===== chat/09-send.js：发送和流式接收：插话、工具往返、停止 =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
    // ---------- 发送 / 流式接收 ----------
    // 读后端转发的 SSE（Anthropic 事件 + 后端自己的 kitty_meta / kitty_saved）
    // ids：{ user: 用户这句话那一轮（或 null）, reply: 助手这一轮 }，收到的消息编号记进去，发完跟服务器对账
    const visibleSend = (live) => activeSend === live && live.view === sendView && onScreen(live.target);
    function checkSend(live) {
      if (activeSend !== live || live.target.account !== currentLogin()) throw new DOMException('登录已变化', 'AbortError');
    }
    async function streamChat(body, live) {
      checkSend(live);
      const ctl = state.abort = new AbortController();
      const visible = () => visibleSend(live);
      let dots = visible() ? typing() : null;
      const clearDots = () => { if (dots) { dots.remove(); dots = null; } };
      const received = (ev) => {
        checkSend(live);
        resolveSession(live.target, ev.session_id);
        const id = ev.user_message_id;
        if (id == null && !ev.duplicate) return;
        if (id != null) {
          (live.user && !live.userDone ? live.user : live.reply)?.ids.push(id);
          live.lastId = id;
        }
        live.userDone = true;
        clearUnsent(live.queued);
      };
      let res;
      // 网络一时不通（手机刚解锁、切网络、VPN 重连）：带 client_msg_id 的请求自动重试几次。
      // 服务器按 client_msg_id 去重，就算上一次其实到了，也不会存两份
      for (let i = 0; ; i++) {
        try {
          checkSend(live);
          if (state.stopped) throw new DOMException('已停止', 'AbortError');
          res = await api('/api/chat', { method: 'POST', body: JSON.stringify(body), signal: ctl.signal });
          checkSend(live); break;
        }
        catch (err) {
          const net = err.name !== 'AbortError' && /network|fetch|load failed|connection|网络/i.test(err.message || '');
          if (!net || !body.client_msg_id || i >= 4 || state.stopped) { clearDots(); throw err; }
          await new Promise((r) => setTimeout(r, [1500, 3000, 5000, 8000][i]));
        }
      }
      if (!res.ok) {
        clearDots();
        const data = await res.json().catch(() => ({}));
        received(data);
        throw new Error(data.error || ('HTTP ' + res.status));
      }
      // 同一条消息重复到达（client_msg_id 已经存过）：服务器不再回复
      if ((res.headers.get('content-type') || '').includes('application/json')) {
        clearDots();
        const data = await res.json().catch(() => ({}));
        received(data);
        return { blocks: [], stopReason: null, savedId: null, duplicate: !!data.duplicate };
      }
      let blocks = []; let stopReason = null; let savedId = null;
      const toolEls = {}; // 服务器代跑的工具（手机网页）：tool_use id → 步骤
      let serverRan = false;
      const serverDone = new Set(); // 服务器已经执行过的工具（画图 / 表情包）：插件不用再执行
      const reader = res.body.getReader(); const dec = new TextDecoder(); let buf = ''; let evName = '';
      // 看门狗：手机切后台时浏览器会冻结网页，这根流可能悄悄断掉，reader.read() 永远不返回，网页就一直转圈、也不同步。
      // 服务器每 15 秒发一次心跳；40 秒一点数据都没有（或切回网页时已经 20 秒没数据）就当连接断了：
      // 掐掉这根流，走「连接断了一下」那条路，跟服务器对账，回复写完了会自动出现
      let lastData = Date.now(); let lost = false;
      const cutStream = () => { if (lost) return; lost = true; reader.cancel().catch(() => {}); };
      // 同步那边发现服务器早写完了、这根流却卡着：悄悄掐掉，直接对账出结果，不提示「连接断了」
      state.lastData = lastData; state.cutIdle = () => { state.silentCut = true; cutStream(); };
      const watchdog = setInterval(() => { if (Date.now() - lastData > 40000) cutStream(); }, 5000);
      const onVisible = () => { if (!document.hidden && Date.now() - lastData > 20000) cutStream(); };
      document.addEventListener('visibilitychange', onVisible);
      const onData = (name, data) => {
        let ev; try { ev = JSON.parse(data); } catch { return; }
        if (name === 'kitty_meta') { received(ev); return; }
        if (name === 'kitty_saved') { stopReason = ev.stop_reason || stopReason; savedId = ev.message_id; live.reply?.ids.push(ev.message_id); live.lastId = ev.message_id; if (ev.server_tools) serverRan = true; return; }
        if (name === 'kitty_tool_saved') { live.reply?.ids.push(ev.message_id); live.lastId = ev.message_id; return; }
        if (!visible()) return; // 后台会话只接收存库回执，不画气泡、不在新页面启动工具
        // 服务器让电脑上的插件执行了一步（手机网页）：更新步骤状态
        if (name === 'kitty_tool_result') {
          serverDone.add(ev.tool_use_id);
          const el = toolEls[ev.tool_use_id];
          if (el) { setStep(el, ev.is_error ? 'error' : 'done'); if (ev.ui) setStepUi(el, ev.ui.thumb_url ? Object.assign({}, ev.ui, { thumb: ev.ui.thumb_url }) : ev.ui); }
          return;
        }
        // 助手画图（先是「正在画…」占位，画好自己换成图）/ 发表情包
        if (name === 'kitty_media') { clearDots(); renderMediaBlock(ev.block); scroll(); return; }
        // 服务器发现刚流过来的是「模型不收图片」的报错：撤回这段，服务器去掉图片重来
        if (name === 'kitty_retract') {
          for (const cb of blocks) if (cb && cb.els) cb.els.forEach((el) => el.remove());
          blocks = []; stopReason = null; if (!dots) dots = typing(); return;
        }
        // 服务器接着请求下一轮：块编号从 0 重新开始
        if (name === 'kitty_round') { blocks = []; stopReason = null; if (!dots) dots = typing(); return; }
        if (ev.type === 'content_block_start') {
          const cb = Object.assign({}, ev.content_block); blocks[ev.index] = cb;
          if (cb.type === 'text') { clearDots(); cb.text = ''; cb.els = [bubble('assistant')]; cb.el = cb.els[0]; }
          if (cb.type === 'tool_use') { clearDots(); cb._json = ''; cb.el = MEDIA_TOOL.test(cb.name || '') ? null : step(cb.name, null, 'running'); if (cb.el) toolEls[cb.id] = cb.el; }
          if (cb.type === 'thinking' && !dots) dots = typing();
        } else if (ev.type === 'content_block_delta') {
          const cb = blocks[ev.index]; const d = ev.delta || {}; if (!cb) return;
          if (d.type === 'text_delta') {
            cb.text += d.text;
            const ch = splitChunks(cb.text);
            while (cb.els.length < ch.length) cb.els.push(bubble('assistant'));
            ch.forEach((c, k) => { cb.els[k].innerHTML = asstHtml(c); });
            scroll();
          }
          if (d.type === 'input_json_delta') cb._json += d.partial_json || '';
        } else if (ev.type === 'content_block_stop') {
          const cb = blocks[ev.index];
          if (cb && cb.type === 'tool_use') {
            try { cb.input = cb._json ? JSON.parse(cb._json) : {}; } catch { cb.input = {}; }
            if (cb.el) setStepInput(cb.el, cb.input);
          }
        } else if (ev.type === 'message_delta') {
          stopReason = (ev.delta && ev.delta.stop_reason) || stopReason;
        } else if (ev.type === 'error') {
          clearDots();
          live.lastNote = { text: '出错了：' + ((ev.error && ev.error.message) || '未知错误'), cls: 'err' };
          note(live.lastNote.text, 'err');
        }
      };
      try {
        for (;;) {
          const { value, done } = await reader.read();
          checkSend(live);
          if (lost) throw new Error('connection lost');
          if (done) break;
          lastData = Date.now(); state.lastData = lastData;
          buf += dec.decode(value, { stream: true });
          let i;
          while ((i = buf.indexOf('\n')) >= 0) {
            const line = buf.slice(0, i).replace(/\r$/, ''); buf = buf.slice(i + 1);
            if (line.startsWith('event:')) evName = line.slice(6).trim();
            else if (line.startsWith('data:')) onData(evName, line.slice(5).trim());
            else if (line === '') evName = '';
          }
        }
      } catch (err) {
        if (lost) throw new Error('connection lost');
        throw err;
      } finally { clearDots(); clearInterval(watchdog); document.removeEventListener('visibilitychange', onVisible); if (activeSend === live) state.cutIdle = null; }
      const list = blocks.filter(Boolean);
      // 不在本地执行的工具（网关那边执行的），回复结束就算完成
      if (!(stopReason === 'tool_use' && o.runTool) && !serverRan) for (const b of list) if (b.type === 'tool_use') setStep(b.el, 'done');
      return { blocks: list, stopReason, savedId, serverDone };
    }

    function localToolUi(live, mid) {
      const { sid, loginId } = live.target;
      const current = () => visibleSend(live) && !state.stopped && !!sid && live.target.sid === sid && live.lastId === mid && login?.id === loginId;
      return { current, note };
    }

    // 只把工具结果存下（不请助手回复），停止 / 暂停时用，免得留下没有结果的 tool_use
    async function saveResultsOnly(base, parentId, results, live) {
      if (!results.length || parentId == null || !live.target.sid) return;
      checkSend(live);
      const body = Object.assign({}, base, { session_id: live.target.sid, tool_results: results, no_reply: true });
      if (parentId != null) body.parent_id = parentId;
      try {
        const res = await api('/api/chat', { method: 'POST', body: JSON.stringify(body) });
        const d = await res.json().catch(() => ({}));
        if (d.user_message_id != null) live.reply.ids.push(d.user_message_id);
      } catch { /* 存不上就算了：服务器拼历史时会把落单的 tool_use 改成文字 */ }
    }
    function send(text) {
      if (!text.trim()) return;
      return converse({ content: text, display: text });
    }
    const newCid = () => (crypto.randomUUID ? crypto.randomUUID() : 'c' + Date.now().toString(36) + Math.random().toString(36).slice(2, 10));
    function interject(text, target = sendTarget()) {
      queueSend(text, [], target, 'pending');
    }
    // 只有挂在同一工具节点的插话才能和结果一起提交；其余的由队列按原目标独立发送。
    function takePending(req, live) {
      const q = findBatch('pending', { ...live.target, parentId: req.parent_id });
      if (!q || !visibleSend(live)) return;
      q.toolResults = req.tool_results; q.context = '';
      beginQueued(q);
      req.content = queuedContent(q); req.client_msg_id = q.cid;
      live.queued = q; live.user = q.turn; live.userDone = false;
      live.reply = newTurn('assistant'); state.cur = live.reply;
    }
    // 一次对话：普通发送 / 编辑后发送 / 重新生成。null 是明确的根，不能省略后让服务器改接当前叶子。
    // cutFrom：先把屏幕上这一轮及之后的收起来（服务器上不删，它们成了另一个分支）
    async function converse(req) {
      const target = req.target || sendTarget(req.parentId);
      if (!target || target.account !== currentLogin() || state.busy) return;
      const shown = onScreen(target);
      if (shown && remoteBusy) return;
      if (shown) { cancelEdit(); setBusy(true); }
      state.busy = true;
      if (shown && req.cutFrom != null && req.cutFrom >= 0) {
        const keep = state.turns.slice(0, req.cutFrom);
        const cutEl = state.turns[req.cutFrom] ? state.turns[req.cutFrom].el : null;
        if (cutEl) { while (cutEl.nextSibling) cutEl.nextSibling.remove(); cutEl.remove(); }
        state.turns = keep;
        const ids = new Set(keep.flatMap((t) => t.ids));
        state.path = (state.path || []).filter((m) => ids.has(m.id));
      }
      const live = activeSend = { target: { ...target }, queued: req.queued, view: shown ? sendView : null, user: null, reply: null, userDone: false, lastNote: null, lastId: null };
      let unsent = false;
      if (shown && req.preTurn?.el.isConnected) live.user = req.preTurn;
      else if (shown && !req.regenerate) {
        // 按要发的 content 画：几段文字就几个气泡，图片画成图片（以前只画 display 拼成的一段字，图片也丢了）
        live.user = newTurn('user');
        state.cur = live.user; paintUser(req.content != null ? req.content : req.display); state.cur = null;
      }
      state.stopped = false;
      if (shown) { live.reply = newTurn('assistant'); state.cur = live.reply; scroll(true); }
      const base = { client: o.client, login_id: target.loginId };
      try {
        const first = { session_id: target.sid, parent_id: target.parentId };
        if (req.regenerate) first.regenerate = true;
        else {
          if (!live.queued) {
            const blocks = typeof req.content === 'string' ? [{ type: 'text', text: req.content }] : req.content;
            live.queued = { target, cid: req.cid || newCid(), blocks, turn: live.user, kind: 'direct', ...(req.edit ? { edit: true } : {}) };
            outbox.set(live.queued.cid, live.queued); beginQueued(live.queued);
          }
          const q = live.queued;
          first.content = req.content; first.client_msg_id = q.cid;
          // 2026-12-30：只有编辑才故意分叉；普通发送由服务器接到当前最后一条（重发也带着编辑标记）
          if (q.edit) first.edit = true;
          if (q.toolResults) first.tool_results = q.toolResults;
          if (q.context === undefined && shown && o.getContext && !q.toolResults) { q.context = o.getContext() || ''; saveUnsent(q); }
          if (q.context) first.context = q.context;
        }
        if (o.tools && shown) {
          try { base.tools = typeof o.tools === 'function' ? await o.tools() : o.tools; }
          catch (err) { if (visibleSend(live)) note('没拿到浏览器工具（' + err.message + '），这次先不带工具', 'err'); }
          if (!base.tools?.length || !visibleSend(live)) delete base.tools;
        }
        let r = await streamChat(Object.assign({}, base, first), live);
        checkSend(live);
        // 模型要调工具：插件在本地执行，再把 tool_result 发回去继续（挂在刚存下的那条助手消息下面）
        // 不设轮数上限、不自动停：只有用户点停止才停
        while (r.stopReason === 'tool_use' && o.runTool && !state.stopped && visibleSend(live)) {
          const results = [];
          // 画图 / 表情包这类服务器已经执行过的跳过（结果服务器存着，跟这边的结果一起存）
          for (const b of r.blocks.filter((x) => x.type === 'tool_use' && !(r.serverDone && r.serverDone.has(x.id)))) {
            let out;
            if (state.stopped || !visibleSend(live)) out = { content: [{ type: 'text', text: `${BR.userRef}点了停止，这一步没有执行` }], is_error: true };
            else {
              // 点了停止就不再等这一步（插件那边已经发出去的动作可能还会做完）
              const stopped = new Promise((resolve) => { state.onStop = () => resolve({ content: [{ type: 'text', text: `${BR.userRef}点了停止，这一步没等它做完` }], is_error: true }); });
              try { out = await Promise.race([o.runTool(b, localToolUi(live, r.savedId)), stopped]); }
              catch (err) { out = { content: [{ type: 'text', text: '执行失败：' + err.message }], is_error: true }; }
              checkSend(live); state.onStop = null;
            }
            setStep(b.el, out.is_error ? 'error' : 'done');
            if (out.ui) setStepUi(b.el, out.ui);
            results.push({ tool_use_id: b.id, content: out.content, is_error: !!out.is_error });
          }
          // 这一条里的工具服务器全执行过了（只发了表情包）：服务器已经结束这一轮，不用再发回去
          if (!results.length && !state.stopped) break;
          // 停止：工具结果照样存下（tool_use 不能没有配对的 tool_result），但不再请助手接着回复
          if (state.stopped || !visibleSend(live)) { await saveResultsOnly(base, r.savedId, results, live); break; }
          if (!live.target.sid || r.savedId == null) throw new Error('缺少工具消息回执');
          const tr = { ...base, session_id: live.target.sid, parent_id: r.savedId, tool_results: results };
          takePending(tr, live);
          r = await streamChat(tr, live);
          checkSend(live);
        }
        if (state.stopped && visibleSend(live)) { live.lastNote = { text: '已停止', cls: 'muted' }; note('已停止', 'muted'); }
      } catch (err) {
        // 不是她点的停止、只是连接断了（手机切后台/锁屏/切应用）：服务器那边接着写完、存好，回到页面会自动同步出来
        // 她的话根本没到服务器（重试几次都没连上）：不能说「在服务器上接着写」，要说没发出去，等网络好了自动重发
        if (activeSend !== live || live.target.account !== currentLogin()) return;
        unsent = !!live.queued && !live.userDone && !state.stopped && err.name !== 'AbortError'
          && /network|fetch|load failed|connection|网络/i.test(err.message || '');
        const dropped = !unsent && !state.stopped && err.name !== 'AbortError' && !!live.target.sid
          && (document.hidden || /network|fetch|load failed|terminated|connection|网络/i.test(err.message || ''));
        live.lastNote = unsent ? { text: '网络没连上，这几句还没发出去，连上网会自动重发', cls: 'muted' }
          : err.name === 'AbortError' ? { text: '已停止', cls: 'muted' }
          : dropped ? { text: `刚才连接断了一下，${BR.assistantName}在服务器上接着写，写完会自动出现`, cls: 'muted transient' }
          : { text: '出错了：' + err.message, cls: 'err' };
        if (state.silentCut && dropped) live.lastNote = null; // 卡死的流被悄悄掐掉：结果马上对账出来，不用提示
        else if (visibleSend(live)) note(live.lastNote.text, live.lastNote.cls);
      } finally {
        if (activeSend === live) {
          state.silentCut = false;
          if (visibleSend(live)) {
            document.querySelectorAll('.step.running').forEach((d) => setStep(d, 'error'));
            state.cur = null;
          }
          if (live.target.account === currentLogin()) loadSessions().catch(() => {});
          if (live.target.sid && !unsent && visibleSend(live)) {
            try { const data = await fetchPath(); if (data && visibleSend(live)) reconcile(data, live.lastNote); } catch { /* 下次同步再说 */ }
          }
          if (activeSend === live) {
            state.busy = false; activeSend = null; state.abort = null; setBusy(false);
            const q = live.queued;
            if (q && outbox.get(q.cid) === q && q.target.account === currentLogin()) {
              if (unsent) { q.sending = false; schedule(q, 3000); }
              else if (state.stopped) clearUnsent(q);
            }
          }
        }
      }
    }






