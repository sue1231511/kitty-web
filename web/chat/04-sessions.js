// ===== chat/04-sessions.js：左边的会话列表：加载、新建、打开、删除 =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
    // ---------- 会话列表 ----------
    async function loadSessions() {
      const auth = login;
      const { sessions } = await apiJson('/api/sessions');
      if (auth !== login || !currentLogin()) return;
      state.latestId = sessions.length ? sessions[0].id : null; // 最近有动静的会话（两端跟着它走，见 10-sync.js）
      sessionList = sessions;
      const ul = $('#sessions'); ul.innerHTML = '';
      for (const s of sessions) {
        const li = document.createElement('li');
        li.className = s.id === state.sessionId ? 'active' : '';
        li.dataset.id = s.id;
        li.innerHTML = '<span class="t"></span><button class="del" title="删除" aria-label="删除">' + ICON.cross + '</button>';
        li.querySelector('.t').textContent = s.title;
        li.querySelector('.t').addEventListener('click', () => openSession(s.id));
        li.querySelector('.del').addEventListener('click', async (ev) => {
          ev.stopPropagation();
          if (!confirm('删除这个会话？「' + s.title + '」')) return;
          await apiJson('/api/sessions/' + s.id, { method: 'DELETE' });
          if (state.sessionId === s.id) newSession();
          loadSessions();
        });
        ul.appendChild(li);
      }
      setHeadTitle(sessions);
      return sessions;
    }
    // 上次拉到的会话列表：点开会话时用它就地换高亮和顶栏标题，不用再拉一遍列表（2026-12-29）
    let sessionList = [];
    function markActive() {
      for (const li of $('#sessions').children) li.classList.toggle('active', !!state.sessionId && li.dataset.id === state.sessionId);
      setHeadTitle(sessionList);
    }
    // 顶栏小字标题 = 当前会话名（2026-12-21 用户：像窗口标题），新对话时写「新对话」
    function setHeadTitle(sessions) {
      const b = $('header .who b'); if (!b) return;
      const cur = (sessions || []).find(s => s.id === state.sessionId);
      b.textContent = cur ? cur.title : '新对话';
      b.title = b.textContent;
    }
    // 一打开就进最近有动静的会话（像 QQ），没有会话就是空白新对话
    async function openLatest() {
      const view = sendView;
      const list = await loadSessions().catch(() => null);
      if (view !== sendView || !currentLogin()) return;
      if (!state.sessionId && list && list[0] && canFollow()) await openSession(list[0].id).catch(() => {});
      else if (!state.sessionId) restoreUnsent();
    }
    function newSession() {
      changeSendView(null); restoreUnsent();
      loadSessions().catch(() => {}); document.body.classList.remove('show-side'); $('#input').focus();
    }
    // 打开会话（2026-12-29 切换慢）：立刻换高亮、顶栏标题，右边先显示「加载中」；只拉最近 40 条（往上翻再加载更早的，07-path.js），
    // 图片只带引用（images=ref，原图按需取）。会话加载有自己的 AbortController（不是发送用的 state.abort）：换会话就取消上一次；
    // 15 秒超时；失败显示原因和「重试」，不会一直卡在加载中。不再顺手刷新整个会话列表（列表变化交给 sessions_sig 同步、新建、删除）
    let openCtl = null;
    function cancelOpen() { if (openCtl) { const c = openCtl; openCtl = null; c.abort(); } }
    function openSession(id) {
      document.body.classList.remove('show-side');
      // 点的是已经打开（或正在打开）的这个会话：不重新加载；上次没加载出来的就再试一次
      if (id === state.sessionId && sendView.sid === id) {
        if (sendView.failed) return loadFirstPage(sendView);
        return Promise.resolve();
      }
      const view = changeSendView(id);
      markActive();
      return loadFirstPage(view);
    }
    async function loadFirstPage(view) {
      const id = view.sid;
      cancelOpen();
      const ctl = openCtl = new AbortController();
      view.loading = true; view.failed = false;
      showViewStatus('loading');
      const timer = setTimeout(() => ctl.abort(new DOMException('timeout', 'TimeoutError')), 15000);
      try {
        const data = await apiJson(msgsUrl(id, 'limit=40'), { signal: ctl.signal });
        if (sendView !== view || !currentLogin()) return;
        if (!data || !Array.isArray(data.messages)) throw new Error('服务器返回的消息格式不对');
        view.loading = false;
        state.hasMore = !!data.has_more; state.olderError = null;
        renderPath(data.messages); state.sig = data.sig; scroll(true);
        restoreUnsent();
        maybeLoadOlder();
      } catch (err) {
        if (sendView !== view) return; // 已经换到别的会话：旧请求什么都不动
        view.loading = false; view.failed = true;
        const timeout = err && err.name === 'TimeoutError';
        showViewStatus('error', timeout ? '加载超时了（15 秒没回应）' : '没加载出来：' + ((err && err.message) || '未知错误'), () => loadFirstPage(view));
      } finally {
        clearTimeout(timer);
        if (openCtl === ctl) openCtl = null;
      }
    }
    $('#new-chat').addEventListener('click', newSession);
    const toggle = $('#toggle-side');
    if (toggle) toggle.addEventListener('click', () => document.body.classList.toggle('show-side'));


