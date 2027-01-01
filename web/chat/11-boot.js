// ===== chat/11-boot.js：启动：看看有没有登录；结束 start() 和整个文件 =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
    // ---------- 启动：试一下有没有登录 ----------
    // 只有服务器明确说 401（没登录/token 失效）才要密码；连不上、服务器重启中（5xx）就等一会儿自己重试，
    // 不把这种情况当成「要重新登录」
    (async () => {
      if (o.client !== 'web' && !o.getToken()) return showLogin();
      for (let i = 0; ; i++) {
        let res = null;
        try { res = await api('/api/me'); } catch (err) { if (err.message === '请先登录') return; res = null; }
        if (res && res.ok) {
          const data = await res.json().catch(() => ({}));
          if (!login) showApp(data);
          return;
        }
        if (res && res.status === 401) return showLogin();
        showLogin('连不上服务器，正在重试…（不用重新输密码）');
        await new Promise((r) => setTimeout(r, Math.min(15000, 2000 * (i + 1))));
        if (!$('#app').hidden) return; // 期间已经手动登录了
      }
    })();

    // 2026-12-22 她自己打出去的电话（call.js）挂断后从这里报给服务器（插件壳里用 token，所以走 api），写进她正看着的会话；
    // 报完马上同步一次，通话气泡快点出来。keepalive：页面被关掉时也能报出去
    window.KittyChat.call = {
      report: (body) => api('/api/call/out', { method: 'POST', keepalive: true, body: JSON.stringify(Object.assign({ session_id: state.sessionId }, body)) })
        .then(() => poll()).catch(() => {}),
    };

    return { send, note, api, apiJson };
  }

  window.KittyChat = { start };
})();
