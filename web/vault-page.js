// vault.html：獭獭内嵌的「MCP / 保险柜」管理页。界面代码和网页弹窗共用 vault-panel.js。
// 登录态：优先用 App 桥接 KittyApp.getToken()（请求带 Bearer），没有桥接就走 App 注入的 Cookie（kitty_token），绝不放在网址里。
// 关闭：点 × 或按 Esc → KittyApp.close()，由 App 关掉原生弹窗；卡片外的遮罩由 App 原生画，点遮罩也由 App 关。
// 高度：KittyApp.onHeight(CSS 像素) 随内容变化上报，App 把容器高度设成它（乘屏幕密度）。
(function () {
  'use strict';
  const app = window.KittyApp;
  const has = (fn) => { try { return !!app && typeof app[fn] === 'function'; } catch (e) { return false; } };
  function token() { try { return has('getToken') ? String(app.getToken() || '') : ''; } catch (e) { return ''; } }
  async function api(path, init) {
    init = init || {};
    const headers = Object.assign({}, init.headers || {});
    if (init.body && !headers['Content-Type']) headers['Content-Type'] = 'application/json';
    const tok = token();
    if (tok) headers.Authorization = 'Bearer ' + tok;
    const res = await fetch(path, Object.assign({}, init, { headers, credentials: tok ? 'omit' : 'same-origin', redirect: 'error', cache: 'no-store' }));
    if (res.status === 401) { if (has('onAuthExpired')) app.onAuthExpired(); throw new Error('登录已失效，请在獭獭里重新登录'); }
    if (!res.ok) { const d = await res.json().catch(() => ({})); throw new Error(d.error || ('HTTP ' + res.status)); }
    return res.json();
  }
  function close() { if (has('close')) app.close(); else history.back(); }
  window.KittyVault.open({ api, embedded: true, onClose: close });
  // 原生容器的高度跟着内容走：把卡片实际高度（含下拉浮层伸出的部分，CSS 像素）报给 App
  let lastH = 0;
  function reportHeight() {
    const card = document.querySelector('#vault-panel .vp-card'); if (!card) return;
    let h = card.getBoundingClientRect().height;
    const pop = card.querySelector('.vp-pop');
    if (pop) h = Math.max(h, pop.getBoundingClientRect().bottom - card.getBoundingClientRect().top + 16);
    h = Math.ceil(h);
    if (h !== lastH) { lastH = h; if (has('onHeight')) app.onHeight(h); }
  }
  const card = document.querySelector('#vault-panel .vp-card');
  if (card && window.ResizeObserver) new ResizeObserver(reportHeight).observe(card);
  document.addEventListener('vp-resize', () => requestAnimationFrame(reportHeight));
  const ready = () => { reportHeight(); document.documentElement.classList.add('ready'); if (has('onReady')) app.onReady(); };
  requestAnimationFrame(() => requestAnimationFrame(ready));
})();
