// 嵌在 Chrome 插件壳里时，网页和壳之间的通信（postMessage）
// 只有同时满足这几条才算「在插件壳里」：网址带 ?embed=1、自己是 iframe、父页面是 chrome-extension://<32 位 ID>。
// 普通打开网页时 KittyShell.connect() 直接返回 null，网页照常工作，只是没有浏览器工具。
// 安全：只接受来自父窗口、且 origin 正是那个 chrome-extension:// 的消息；发消息也只发给这个 origin。
// （哪些插件 ID 能嵌入，由服务器的 frame-ancestors 决定，见 server.js 的 EXTENSION_IDS）
(function () {
  'use strict';

  function parentOrigin() {
    if (window.parent === window) return null;
    if (new URLSearchParams(location.search).get('embed') !== '1') return null;
    const anc = location.ancestorOrigins;
    const o = anc && anc.length ? anc[0] : '';
    return /^chrome-extension:\/\/[a-p]{32}$/.test(o) ? o : null;
  }

  function connect(timeoutMs) {
    const origin = parentOrigin();
    if (!origin) return Promise.resolve(null);
    const pending = new Map();
    let seq = 0;
    window.addEventListener('message', (ev) => {
      if (ev.source !== window.parent || ev.origin !== origin) return;
      const m = ev.data;
      // 壳主动推来的事件（新插件 0.2.1：标签页切换/跳转等），转成页面事件 kitty-shell-event
      if (m && m.ns === 'kitty-shell' && m.type === 'event' && typeof m.name === 'string') {
        window.dispatchEvent(new CustomEvent('kitty-shell-event', { detail: { name: m.name, data: m.data } }));
        return;
      }
      if (!m || m.ns !== 'kitty-shell' || m.type !== 'reply' || !pending.has(m.id)) return;
      const p = pending.get(m.id); pending.delete(m.id);
      if (m.ok) p.resolve(m.result); else p.reject(new Error(m.error || '插件壳出错'));
    });
    function call(method, params, ms) {
      return new Promise((resolve, reject) => {
        const id = 'c' + (++seq) + '-' + Math.random().toString(36).slice(2);
        pending.set(id, { resolve, reject });
        window.parent.postMessage({ ns: 'kitty-shell', type: 'call', id, method, params: params || {} }, origin);
        // 动作本身有自己的超时（打开网页最多 30 秒等），这里兜底 120 秒；等用户点按钮的请求不设限
        if (ms !== 0) setTimeout(() => { if (pending.has(id)) { pending.delete(id); reject(new Error('插件壳没有回应（' + method + '）')); } }, ms || 120e3);
      });
    }
    return call('hello', {}, timeoutMs || 5000).then((info) => {
      document.documentElement.classList.add('embed');
      return {
        origin,
        info,                                     // { token, version, actions, server, avatar, all_sites }
        call,
        action: (action, args) => call('action', { action, args }),
        setToken: (token) => call('set_token', { token }),
        remoteStatus: () => call('remote_status'),
        remoteEnable: (name) => call('remote_enable', { name }, 0),
        remoteDisable: () => call('remote_disable'),
        openSettings: () => call('open_settings'),
        tabState: () => call('tab_state', {}, 10e3),  // 插件 0.2.1 起才有
      };
    }).catch(() => null);
  }

  window.KittyShell = { connect, inShell: () => !!parentOrigin() };
})();
