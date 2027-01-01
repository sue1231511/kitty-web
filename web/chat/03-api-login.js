// ===== chat/03-api-login.js：start() 开头：状态、请求服务器、登录退出 =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
  function start(opts) {
    const o = Object.assign({ apiBase: '', getToken: () => null, setToken: () => {}, client: 'web', tools: null, runTool: null }, opts);
    const state = { stopped: false, sessionId: null, busy: false, abort: null, steps: {}, pulling: false, syncSig: null, sig: null, path: [], turns: [], cur: null, editing: null,
      hasMore: false, loadingOlder: false, olderError: null }; // hasMore：屏幕上的 path 只是当前路径的后半段，上面还有更早的（分页，2026-12-29）

    // /api/me 和 /api/login 返回本次登录的随机编号；它不是凭据。队列不保存 Cookie 或 Bearer。
    // 同源页面通过 storage 及时停发；HttpOnly Cookie 被直接替换的情况由服务器再校验一次。
    const loginKey = 'kitty-login-scope:' + o.client + ':' + o.apiBase;
    let login = null;
    function currentLogin() {
      if (!login || login.token !== o.getToken() || login.base !== o.apiBase) return null;
      if (login.shared && lsGet(loginKey) !== login.id) return null;
      return loginKey + ':' + login.id;
    }
    function bindLogin(id) {
      if (typeof id !== 'string' || !id) return false;
      if (login && login.id !== id) endLogin();
      lsPut(loginKey, id);
      login = { id, token: o.getToken(), base: o.apiBase, shared: lsGet(loginKey) === id };
      return true;
    }
    function endLogin() {
      if (!login) return;
      if (lsGet(loginKey) === login.id) lsPut(loginKey, null);
      login = null;
      resetSending();
    }
    window.addEventListener('storage', (e) => {
      if (login && (e.key === loginKey || e.key === null) && !currentLogin()) {
        endLogin(); showLogin('登录状态已变化，请刷新页面');
      }
    });

    async function api(path, init = {}) {
      const headers = Object.assign({}, init.headers || {});
      if (init.body && !headers['Content-Type']) headers['Content-Type'] = 'application/json';
      const auth = login;
      const tok = o.getToken();
      if (tok) headers.Authorization = 'Bearer ' + tok;
      const res = await fetch(o.apiBase + path, Object.assign({}, init, { headers, credentials: tok ? 'omit' : 'same-origin' }));
      if (auth !== login || tok !== o.getToken()) throw new Error('登录状态已变化');
      if (res.status === 409 && (path === '/api/chat' || path === '/api/chat/stop')) {
        const data = await res.clone().json().catch(() => ({}));
        if (data.code === 'LOGIN_CHANGED' && auth === login) {
          endLogin(); showLogin('登录状态已变化，请刷新页面'); throw new Error('登录状态已变化');
        }
      }
      if (res.status === 401 && path !== '/api/login') {
        endLogin();
        // token 过期/作废：插件壳里清掉保存的 token，再显示登录页（普通网页走 Cookie，不用清）
        if (tok && o.client !== 'web') { try { await o.setToken(null); } catch { /* 忽略 */ } }
        showLogin(); throw new Error('请先登录');
      }
      return res;
    }
    async function apiJson(path, init) {
      const res = await api(path, init);
      if (!res.ok) {
        const data = await res.json().catch(() => ({}));
        throw new Error(data.error || ('HTTP ' + res.status));
      }
      // 成功响应解析不了（截断、读到一半断了）要报错，不能当成空对象往下走（2026-12-29）
      try { return await res.json(); }
      catch (err) {
        if (err && (err.name === 'AbortError' || err.name === 'TimeoutError')) throw err;
        throw new Error('服务器返回的内容不完整');
      }
    }

    // ---------- 登录 ----------
    function showLogin(msg) {
      $('#login').hidden = false; $('#app').hidden = true;
      $('#login-msg').textContent = msg || '';
    }
    function showApp(data) {
      if (!bindLogin(data.login_id)) return showLogin('服务器未提供登录标识，请更新后刷新');
      $('#login').hidden = true; $('#app').hidden = false;
      setTimeout(() => poll().catch(() => {}), 0);
      openLatest();
      if (o.onLogin) o.onLogin();
    }
    $('#login-form').addEventListener('submit', async (e) => {
      e.preventDefault();
      if (o.beforeLogin) { const err = await o.beforeLogin(o); if (err) return showLogin(err); }
      try {
        const res = await fetch(o.apiBase + '/api/login', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          credentials: o.client === 'web' ? 'same-origin' : 'omit',
          body: JSON.stringify({ password: $('#password').value }),
        });
        const data = await res.json().catch(() => ({}));
        if (!res.ok) return showLogin(data.error || ((BR.loginPlaceholder || '密码') + '不对'));
        $('#password').value = '';
        if (o.client !== 'web') await o.setToken(data.token);
        showApp(data);
      } catch (err) { showLogin('连不上服务器：' + err.message); }
    });
    $('#logout').addEventListener('click', async () => {
      endLogin();
      try { await fetch(o.apiBase + '/api/logout', { method: 'POST', credentials: 'same-origin' }); } catch { /* 忽略 */ }
      await o.setToken(null);
      showLogin('已退出');
    });


