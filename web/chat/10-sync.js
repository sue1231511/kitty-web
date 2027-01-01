// ===== chat/10-sync.js：两端同步、QQ 式攒一批再发、发送键和停止键 =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
    // ---------- 两端同步 ----------
    let remoteDots = null;
    let remoteBusy = false; // 另一端正在让助手回复：这边的操作按钮先藏起来
    function showRemoteTyping(on) {
      remoteBusy = !!on;
      document.body.classList.toggle('remote-busy', remoteBusy);
      if (on && !remoteDots) { remoteDots = typing(); remoteDots.classList.add('remote'); remoteDots.setAttribute('aria-label', `${BR.assistantName}在另一边回复`); }
      else if (on && remoteDots && remoteDots !== $('#messages').lastElementChild) { $('#messages').appendChild(remoteDots); scroll(); }
      else if (!on && remoteDots) { remoteDots.remove(); remoteDots = null; }
    }
    // 另一边正在收的回复：服务器把还没存的文字随 /api/sync 带过来，这边按空行拆成气泡边写边显示；存好后换成正式的
    let liveEl = null;
    function showRemoteLive(text) {
      if (!text) { if (liveEl) { liveEl.remove(); liveEl = null; } return; }
      if (remoteDots) { remoteDots.remove(); remoteDots = null; }
      const box = $('#messages');
      const atBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 80;
      if (!liveEl || !liveEl.isConnected) { liveEl = document.createElement('div'); liveEl.className = 'turn assistant live'; box.appendChild(liveEl); }
      else if (liveEl !== box.lastElementChild) box.appendChild(liveEl);
      const ch = splitChunks(text);
      while (liveEl.children.length < ch.length) { const d = document.createElement('div'); d.className = 'msg assistant'; liveEl.appendChild(d); }
      while (liveEl.children.length > ch.length) liveEl.lastElementChild.remove();
      ch.forEach((c, k) => { const d = liveEl.children[k]; const h = asstHtml(c); if (d.innerHTML !== h) d.innerHTML = h; });
      if (atBottom) scroll();
    }
    async function pullPath() {
      const sid = state.sessionId, view = sendView;
      if (state.pulling || !sid || view.loading || view.failed) return;
      state.pulling = true;
      try {
        const data = await fetchPath();
        if (!data || sendView !== view || state.sessionId !== sid || state.busy || state.editing) return;
        const el = $('#messages');
        const atBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 80;
        const top = el.scrollTop;
        if (remoteDots) { remoteDots.remove(); remoteDots = null; }
        if (liveEl) { liveEl.remove(); liveEl = null; }
        applyPath(data);
        if (atBottom) scroll(); else el.scrollTop = top;
      } finally { state.pulling = false; }
    }
    // 这边现在能不能被「带走」：没在回复、没在编辑、没攒着没发的话、输入框是空的、会话抽屉没开着
    function canFollow() {
      return !sendView.loading && !state.busy && !remoteBusy && !state.editing && !Array.from(outbox.values()).some((q) => onScreen(q.target))
        && !$('#input').value.trim() && !atts.length && !document.body.classList.contains('show-side');
    }
    let polling = false;
    async function poll() {
      if (polling || document.hidden || $('#app').hidden) return;
      polling = true;
      try { await pollOnce(); } finally { polling = false; }
    }
    async function pollOnce() {
      let d;
      const view = sendView, sid = state.sessionId;
      try { d = await apiJson('/api/sync' + (sid ? '?session=' + sid : ''), { signal: AbortSignal.timeout(10000) }); } catch { return; }
      if (sendView === view && state.sessionId === sid) await handleSync(d);
    }
    // 收到一份服务器状态（轮询 /api/sync 或推送 /api/events 来的都走这里）
    let syncing = false; let again = null;
    async function handleSync(d) {
      if (!currentLogin() || sendView.loading) return;
      if (syncing) { again = d; return; } // 正在处理上一份：只留最新的一份，处理完接着来
      syncing = true;
      try { await handleSync1(d); } finally { syncing = false; }
      if (again) { const n = again; again = null; handleSync(n); }
    }
    async function handleSync1(d) {
      const view = sendView;
      if (!o.tools) setDeviceStatus(d.devices_online || 0);
      // 2026-12-25 切回来还在转：服务器说这一轮早写完了（没在回复），这边那根流却好几秒没动静——它已经卡死（手机切后台被冻住），
      // 别再等它：直接掐掉，跟服务器对账把结果拿过来（参考 LibreChat #15906 的做法）。插件壳自己跑工具时两轮之间服务器本来就不在回复，不算
      if (activeSend && visibleSend(activeSend) && !o.runTool && state.cutIdle && d.session && !d.session.gone && !d.session.streaming
        && d.session.sig !== state.sig && Date.now() - state.lastData > 4000) state.cutIdle();
      if (d.sessions_sig !== state.syncSig) {
        const prevLatest = state.latestId;
        const list = await loadSessions().catch(() => null);
        // 列表真的拿到了才记下这个签名；没拿到就留着旧的，下次同步再试（2026-12-29）
        if (list) state.syncSig = d.sessions_sig;
        if (sendView !== view) return;
        const top = list && list[0];
        // 像 QQ 只有一个聊天窗口：另一边在别的会话（通常是新开的）里聊起来了，而这边原本就停在最新的会话上（或空着），就跟过去。
        // 这边特意点开了一个旧会话在看时不动它
        // 空白新对话里：只有出现了比之前更新的会话才跟（刚点「新对话」时不会被拉回去）
        const here = state.sessionId ? state.sessionId === prevLatest : top && top.id !== prevLatest;
        if (top && top.id !== state.sessionId && here && canFollow()) {
          showRemoteTyping(false);
          await openSession(top.id).catch(() => {});
          return;
        }
      }
      if (state.busy || !state.sessionId || !d.session) { if (!state.busy) showRemoteTyping(false); return; }
      if (d.session.gone) { showRemoteTyping(false); newSession(); note('这个会话在另一边被删掉了', 'muted'); return; }
      // sig = 消息总数 + 当前叶子：另一端发了消息、编辑、重新生成、切换分支都会变
      if (d.session.sig !== state.sig && !state.editing) await pullPath().catch(() => {});
      if (view !== sendView) return;
      const streaming = !!d.session.streaming && !state.busy;
      if (!streaming) for (const q of outbox.values()) if (onScreen(q.target)) q.remote = false;
      const live = streaming ? (d.session.live || '') : '';
      showRemoteLive(live);
      showRemoteTyping(streaming && !live);
      if (streaming) { remoteBusy = true; document.body.classList.add('remote-busy'); } // 有文字时点点不显示，但「另一边在回复」这个状态还在
    }
    // 普通网页 / 手机：顶部显示电脑上的插件连没连上（没连上时助手开不了网页）
    function setDeviceStatus(n) {
      const el = $('#who-status'); if (!el) return;
      el.textContent = n ? '在线 · 电脑已连上' : '电脑没连上，不能开网页';
      el.classList.toggle('offline', !n);
      el.title = n ? `${BR.assistantName}能用你电脑上的 Chrome 开网页` : `在电脑上打开${BR.assistantName}插件，并在「这台电脑」里开启远程模式`;
    }
    // 2026-12-25 推送：一直连着 /api/events，服务器一有变化（正在写的字、存库、开始/结束）马上推过来，所有设备同时看到。
    // 断了自己重连（重连先拿一份最新的）；换会话、切回前台都重连一次。轮询留着兜底，连着推送时 15 秒一次
    // 2026-12-29：只有 listen() 一个入口建连接；已经连着同一个会话就不再建；断线重连的定时器记下来，提前重连时先清掉，免得重复连两根
    let evCtl = null; let evSid; let evUp = false; let evRetry = 0; let evTimer = null;
    function stopListen() {
      clearTimeout(evTimer); evTimer = null;
      if (evCtl) { const c = evCtl; evCtl = null; evUp = false; c.abort(); }
    }
    async function listen() {
      clearTimeout(evTimer); evTimer = null;
      if ($('#app').hidden || document.hidden) return;
      const sid = state.sessionId || '';
      if (evCtl && evSid === sid) return; // 已经连着这个会话
      if (evCtl) { const c = evCtl; evCtl = null; evUp = false; c.abort(); }
      const ctl = new AbortController(); evCtl = ctl; evSid = sid;
      try {
        const res = await api('/api/events' + (sid ? '?session=' + sid : ''), { signal: ctl.signal });
        if (!res.ok || !res.body) throw new Error('HTTP ' + res.status);
        evUp = true; evRetry = 0;
        const reader = res.body.getReader(); const dec = new TextDecoder(); let buf = ''; let ev = ''; let data = '';
        for (;;) {
          const { value, done } = await reader.read();
          if (done) break;
          buf += dec.decode(value, { stream: true });
          let i;
          while ((i = buf.indexOf('\n')) >= 0) {
            const line = buf.slice(0, i).replace(/\r$/, ''); buf = buf.slice(i + 1);
            if (line.startsWith('event:')) ev = line.slice(6).trim();
            else if (line.startsWith('data:')) data += line.slice(5).trim();
            else if (line === '') {
              if (ev === 'sync' && data && evCtl === ctl && sid === (state.sessionId || '')) { try { const d = JSON.parse(data); handleSync(d).catch(() => {}); } catch { /* 坏的一条跳过 */ } }
              ev = ''; data = '';
            }
          }
        }
      } catch { /* 断了：下面重连 */ }
      if (evCtl === ctl) { evUp = false; evCtl = null; clearTimeout(evTimer); evTimer = setTimeout(listen, Math.min(5000, 500 * 2 ** evRetry++)); }
    }
    function relisten() { stopListen(); listen(); }
    // 换了会话就重连（推送是按会话的）；断线后等重连定时器，不抢在它前面再建一根（换了会话除外）
    setInterval(() => {
      if ($('#app').hidden || document.hidden) return;
      const sid = state.sessionId || '';
      if (evCtl ? evSid !== sid : (!evTimer || evSid !== sid)) listen();
    }, 1000);
    // 兜底轮询：推送连着时 15 秒一次，没连上时照旧（平时 3 秒，另一边在写时 0.8 秒）
    (function loop() { setTimeout(() => { poll().catch(() => {}).finally(loop); }, evUp ? 15000 : remoteBusy ? 800 : SYNC_MS); })();
    // 切回前台：推送重连（拿最新的一份），也立刻问一次
    document.addEventListener('visibilitychange', () => { if (!document.hidden) { relisten(); poll(); } });
    // 一条待发记录只属于一个登录、会话、父节点和 cid。新对话还没有 sid，
    // 用本地编号区分两个空白窗口；只有该请求的回执能把它解析成正式 sid。
    const ME = newCid(), outbox = new Map(), preparing = new Set();
    const batchMs = 5000;
    let sendView = { blank: newCid() }, activeSend = null;
    const lsGet = (k) => { try { return JSON.parse(localStorage.getItem(k) || 'null'); } catch { return null; } };
    const lsPut = (k, v) => { try { if (v == null) localStorage.removeItem(k); else localStorage.setItem(k, JSON.stringify(v)); return true; } catch { return false; } };
    const scope = (t) => JSON.stringify([t.account, t.sid]);
    const unsentKey = (q) => 'kitty-unsent:v2:' + scope(q.target) + ':' + q.cid;
    const draftKey = (t) => 'kitty-draft:v2:' + scope(t);
    const sameSession = (a, b) => a.account === b.account && a.sid === b.sid && a.blank === b.blank;
    const sameTarget = (a, b) => sameSession(a, b) && a.parentId === b.parentId;
    // 会话没加载出来（failed）时不知道该接在哪条消息后面：跟加载中一样不能发（2026-12-29）
    const onScreen = (t) => t.account === currentLogin() && !sendView.loading && !sendView.failed && t.sid === state.sessionId && t.blank === sendView.blank;
    function sendTarget(parentId) {
      const account = currentLogin();
      if (!account || sendView.loading || sendView.failed) return null;
      const sid = state.sessionId;
      const last = activeSend && onScreen(activeSend.target) ? activeSend.lastId ?? activeSend.target.parentId : state.path.at(-1)?.id;
      return { account, loginId: login.id, sid, blank: sendView.blank, parentId: parentId === undefined ? (sid ? last ?? null : null) : parentId };
    }
    function changeSendView(sid) {
      if (pendingDraft) pendingDraft();
      cancelOpen(); cancelOlder(); // 上一个会话还没加载完的请求直接取消
      sendView = { blank: sid ? null : newCid(), loading: !!sid, failed: false, sid: sid || null };
      state.sessionId = sid; state.sig = null; state.cur = null; again = null;
      state.hasMore = false; state.loadingOlder = false; state.olderError = null;
      showRemoteLive(''); showRemoteTyping(false); clearQuote(); renderPath([]);
      $('#input').value = ''; atts = []; paintAtts(); setBusy(false);
      return sendView;
    }
    function resetSending() {
      state.abort?.abort(); state.onStop?.();
      stopListen();
      heartbeat(0);
      for (const q of outbox.values()) clearTimeout(q.timer);
      outbox.clear(); preparing.clear(); activeSend = null; state.busy = false; state.cutIdle = state.onStop = state.abort = null;
      state.syncSig = state.latestId = null;
      changeSendView(null);
    }
    function resolveSession(target, sid) {
      if (!sid || target.sid === sid) return;
      if (target.sid != null) throw new Error('会话回执不匹配');
      if (onScreen(target)) {
        if (pendingDraft) pendingDraft();
        const draft = lsGet(draftKey(target));
        if (draft && lsPut(draftKey({ ...target, sid }), draft)) lsPut(draftKey(target), null);
        state.sessionId = sid; sendView.blank = null; sendView.sid = sid; again = null;
      }
      for (const q of outbox.values()) {
        if (!sameSession(q.target, target) || q.sending) continue;
        const oldKey = unsentKey(q);
        q.target = { ...q.target, sid, blank: null };
        saveUnsent(q); if (q.stored) lsPut(oldKey, null);
      }
      for (const t of preparing) if (sameSession(t, target)) { t.sid = sid; t.blank = null; }
      target.sid = sid; target.blank = null;
    }

    // 独立心跳和确认：发送中的 cid 不会被同会话的新话覆盖。旧格式没有登录/父节点，不猜目标。
    function saveUnsent(q) {
      const { target, cid, blocks, sent, kind, remote, toolResults, context, edit } = q;
      const key = unsentKey(q);
      q.stored = lsPut(key, { target, cid, blocks, sent, kind, remote, toolResults, context, edit, owner: ME, ts: Date.now() });
      if (!q.stored) lsPut(key, null); // 配额不足时不能留下半批，尤其不能无附件重发
    }
    function clearUnsent(q) {
      if (!q || outbox.get(q.cid) !== q) return;
      outbox.delete(q.cid); clearTimeout(q.timer);
      if (lsGet(unsentKey(q))?.owner === ME) lsPut(unsentKey(q), null);
    }
    function heartbeat(ts) {
      for (const q of outbox.values()) {
        if (!q.stored) continue;
        const key = unsentKey(q), v = lsGet(key);
        if (v?.owner === ME) { v.ts = ts; lsPut(key, v); }
        else { clearTimeout(q.timer); outbox.delete(q.cid); }
      }
    }
    setInterval(() => heartbeat(Date.now()), 3000);
    window.addEventListener('pagehide', () => { if (pendingDraft) pendingDraft(); heartbeat(0); });
    function restoreUnsent() {
      const here = sendTarget(); if (!here) return;
      const prefix = 'kitty-unsent:v2:' + scope(here) + ':';
      const keys = [];
      try { for (let i = 0; i < localStorage.length; i++) { const k = localStorage.key(i); if (k?.startsWith(prefix)) keys.push(k); } } catch { /* 仅用内存 */ }
      for (const key of keys) {
        const v = lsGet(key);
        if (!v?.target || v.owner === ME || (v.ts && Date.now() - v.ts <= 8000) || outbox.has(v.cid)
          || key !== unsentKey(v) || scope(v.target) !== scope(here) || v.target.loginId !== here.loginId || !('parentId' in v.target)
          || !Array.isArray(v.blocks) || !v.blocks.length || !v.cid) continue;
        // 刷新后恢复同一个尚无 sid 的窗口；不把两个不同的空白批次合并。
        if (!here.sid && !Array.from(outbox.values()).some((q) => !q.target.sid)) sendView.blank = v.target.blank;
        const q = { ...v, sending: false, timer: null, turn: null, last: Date.now() };
        outbox.set(q.cid, q); saveUnsent(q);
        schedule(q, q.sent ? 0 : batchMs);
      }
      for (const q of outbox.values()) if (onScreen(q.target) && !q.sending && !q.turn?.el.isConnected) paintQueued(q, q.blocks);
      const d = lsGet(draftKey(here)), inp = $('#input');
      if (typeof d === 'string' && d && !inp.value) { inp.value = d; inp.dispatchEvent(new Event('input')); }
    }
    let draftTimer, pendingDraft;
    $('#input').addEventListener('input', () => {
      const t = sendTarget(); if (!t) return;
      const text = $('#input').value;
      clearTimeout(draftTimer);
      pendingDraft = () => { clearTimeout(draftTimer); lsPut(draftKey(t), text.trim() ? text : null); pendingDraft = null; };
      draftTimer = setTimeout(pendingDraft, 300);
      const q = findBatch('batch', t); if (q) schedule(q, batchMs);
    });
    function paintQueued(q, blocks) {
      if (!q.turn?.el.isConnected) { q.turn = newTurn('user', true); blocks = q.blocks; }
      const keep = state.cur; state.cur = q.turn; paintUser(blocks); state.cur = keep;
      q.turn.el.classList.add('unsent'); scroll(true);
    }
    function findBatch(kind, target) {
      return Array.from(outbox.values()).find((q) => !q.sent && q.kind === kind && sameTarget(q.target, target));
    }
    function queueSend(text, a = [], target = sendTarget(), kind = 'batch') {
      if (!target || target.account !== currentLogin()) return;
      const q = findBatch(kind, target) || { cid: newCid(), target, kind, blocks: [], sent: false, context: o.getContext && onScreen(target) ? o.getContext() || '' : '' };
      const blocks = a.map((x) => x.block);
      if (text.trim()) blocks.push({ type: 'text', text });
      q.blocks.push(...blocks); q.last = Date.now(); q.remote = remoteBusy && onScreen(target);
      outbox.set(q.cid, q); saveUnsent(q);
      if (onScreen(target)) paintQueued(q, blocks);
      schedule(q, kind === 'batch' ? batchMs : 500);
    }
    function schedule(q, delay) {
      clearTimeout(q.timer); q.timer = setTimeout(() => flushBatch(q), delay);
    }
    function queuedContent(q) {
      return q.blocks.length === 1 && q.blocks[0].type === 'text' ? q.blocks[0].text : q.blocks;
    }
    function beginQueued(q) {
      clearTimeout(q.timer); q.sending = q.sent = true; saveUnsent(q);
      if (q.turn) { q.turn.el.classList.remove('unsent'); q.turn.held = false; }
    }
    async function flushBatch(q) {
      if (outbox.get(q.cid) !== q || q.sending || q.target.account !== currentLogin()) return;
      if (q.stored && lsGet(unsentKey(q))?.owner !== ME) { outbox.delete(q.cid); return; }
      if (state.busy || (onScreen(q.target) && remoteBusy) || (q.sent && navigator.onLine === false)) return schedule(q, 500);
      if (q.remote) {
        // 另一端仍在回复时换了窗口：只问原会话，不能用新窗口的空闲状态放行。
        const d = await apiJson('/api/sync?session=' + encodeURIComponent(q.target.sid), { signal: AbortSignal.timeout(10000) }).catch(() => null);
        if (outbox.get(q.cid) !== q || q.sending || q.target.account !== currentLogin()) return;
        if (!d?.session || d.session.streaming || d.session.gone) return schedule(q, 3000);
        q.remote = false; return schedule(q, 0);
      }
      if (!q.sent && q.kind === 'batch' && onScreen(q.target) && $('#input').value.trim() && Date.now() - q.last < 120e3) return schedule(q, 1000);
      beginQueued(q);
      converse({ target: q.target, cid: q.cid, content: queuedContent(q), preTurn: q.turn, queued: q });
    }
    // 发送键和停止键共用一个位置（2026-12-20 用户：两个并排太丑）：
    // 助手在回复、输入框是空的 → 停止；一开始打字或带了图片 → 立刻变回发送（回复中照样能插话）
    function setBusy(b) { document.body.classList.toggle('chat-busy', b); if (b) showRemoteTyping(false); syncButtons(); }
    function syncButtons() {
      let n = 0; try { n = atts.length; } catch { /* 附件模块还没加载 */ }
      const stop = document.body.classList.contains('chat-busy') && !$('#input').value.trim() && !n;
      $('#stop').hidden = !stop; $('#send').hidden = stop;
    }
    $('#input').addEventListener('input', syncButtons);
    // 停止：正在收回复就断开；正在执行工具就不再等它，后面的工具也不做了
    $('#stop').addEventListener('click', () => {
      if (!activeSend || !onScreen(activeSend.target)) return;
      state.stopped = true;
      // 停止只作用于当前可见的那一轮。
      const sid = activeSend.target.sid;
      if (sid) api('/api/chat/stop', { method: 'POST', body: JSON.stringify({ session_id: sid, login_id: activeSend.target.loginId }) }).catch(() => {});
      if (state.abort) state.abort.abort();
      if (state.onStop) state.onStop();
    });
    $('#composer').addEventListener('submit', (e) => {
      e.preventDefault();
      const target = sendTarget(); if (!target) return;
      const raw = $('#input').value; if (!raw.trim() && !atts.length && !attWorking) return;
      const t = takeQuote() + raw; // 点了「回复」：引用放在这句话开头
      $('#input').value = '';
      // 发完光标留在输入框里，接着打下一句不用再点（2026-12-20 用户：每发一条都要重新点输入框）
      $('#input').focus();
      clearTimeout(draftTimer); pendingDraft = null; lsPut(draftKey(target), null);
      syncButtons();
      if (attWorking || atts.length) {
        const files = atts; atts = []; paintAtts();
        preparing.add(target);
        const submit = () => { if (preparing.delete(target) && (files.length || t.trim())) queueSend(t, files, target); };
        return attWorking ? attWork.then(submit) : submit();
      }
      if (findBatch('batch', target)) return queueSend(t, [], target);
      if (activeSend && onScreen(activeSend.target)) return interject(t, target);
      queueSend(t, [], target, remoteBusy ? 'remote' : 'batch');
    });
    $('#input').addEventListener('keydown', (e) => {
      // Enter 发送，Shift+Enter 换行；输入法组字时不发送
      if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); $('#composer').requestSubmit(); }
    });





