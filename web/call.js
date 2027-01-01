// 打电话（2026-12-22）：侧栏「打电话」（电脑宽屏）/ 顶栏右上角电话图标（手机窄屏）→ 用 iframe 打开 voice.example.com。
// 手机 / 窄屏：在聊天页上盖一层全屏通话面板（和原来一样）。
// 电脑宽屏（>= 900px）：不盖住聊天，改成浮在聊天区左上角的竖长小窗（通话页带 ?mini=1 换成小窗外观），可拖动、位置记住，聊天照常看照常打字。
// 通话页挂断时用 postMessage 通知这里，面板 / 小窗收起；小窗拖动也是通话页把指针的屏幕坐标发过来。
// 在插件壳里（侧边栏 iframe 里再套 iframe 拿不到麦克风）、麦克风被拦、通话页 10 秒没加载出来：改为新标签页打开。
// 通话本身（WebSocket、音频、打断、亮屏、重连）全在通话页里，这里只负责开关面板。
// 2026-12-22 助手来电（ring.js）：接听时调 window.KittyCall.open({ onEnd })，挂断（或面板关掉、改成新标签页）时回调
//   onEnd({ duration_s, tab })，由 ring.js 上报给服务器；页面被关掉时 pagehide 用 keepalive 补报。
// 2026-12-22 她自己打出去的电话（侧栏「打电话」/ 顶栏电话图标）也记：通话页 ready（带 autostart 一加载就自动接通）起计时到挂断，
//   没加载出来 / 拿不到麦克风就挂 = 已取消，改成新标签页 = 只记「语音通话」不带时长（那边的时长这里拿不到）；
//   经 KittyChat.call.report 报给 /api/call/out，服务器写进当前会话（聊天里画成她那一侧的通话气泡），只写备注、助手不回。
//   通话页以后若发 { type: 'connected' }，就从那一刻开始计时（更准）；没有就用 ready。
(function () {
  'use strict';
  // 名字、开关等配置来自服务器 /config.js（server/brand.js，环境变量），没加载到时用中性默认值
  const BR = Object.assign({ assistantName: '助手', assistantPronoun: 'TA', userRef: '用户', userPronoun: 'TA', appName: 'Chat', extensionName: '助手侧边栏', voiceUrl: '', callToolName: 'call_user', attachedKey: 'attached_by_user', ringEnabled: false }, self.APP_CONFIG);
  const VOICE = String(BR.voiceUrl || '').replace(/\/+$/, ''); // 语音通话页（VOICE_URL），没配就没有打电话
  const $ = (s) => document.querySelector(s);
  const openBtn = $('#call-open'), panel = $('#call-panel'), box = $('#call-frame-box'), fb = $('#call-fallback');
  const mini = $('#call-mini');
  if (!openBtn || !panel) return;
  if (!VOICE) { for (const b of [openBtn, $('#call-top')]) if (b) b.hidden = true; return; }
  let frame = null, ready = false, readyT = null, isMini = false;
  let session = null; // 这次通话：来电接听时 { t0, onEnd }；她自己打出去时 { out: true, t0, ready, live, failed }
  const POS_KEY = 'kitty-call-mini-pos';
  const WIDE = window.matchMedia('(min-width: 900px)');

  const inShell = () => document.documentElement.classList.contains('embed') || new URLSearchParams(location.search).get('embed') === '1';
  function openTab() {
    const w = window.open(VOICE + '/?autostart=1', '_blank'); // 2026-12-22 新标签页也带 autostart，打开就自动接通
    if (w) { try { w.opener = null; } catch (e) { /* 忽略 */ } }
    if (w) endSession(true);
    return !!w;
  }
  // 这通电话结束了（只报一次）：来电告诉 ring.js；她自己打出去的报给服务器记一条通话记录
  function endSession(tab) {
    const s = session; session = null;
    if (!s) return;
    if (s.out) return reportOut(s, tab);
    if (!s.onEnd) return;
    try { s.onEnd({ duration_s: tab ? null : Math.round((Date.now() - s.t0) / 1000), tab: !!tab }); } catch (e) { /* 忽略 */ }
  }
  // 2026-12-22 她打出去的电话：ended（带时长）/ cancelled（没接通就挂）/ tab（改成新标签页，时长不明）
  function reportOut(s, tab) {
    const from = s.live || s.ready;
    let body;
    if (tab) body = { result: 'tab' };
    else if (!from || s.failed) body = { result: 'cancelled' };
    else {
      const d = Math.round((Date.now() - from) / 1000);
      body = d < 2 ? { result: 'cancelled' } : { result: 'ended', duration_s: d }; // 一接通就挂（不到 2 秒）也算取消
    }
    body.cid = 'call-' + (window.crypto && crypto.randomUUID ? crypto.randomUUID() : Date.now().toString(36) + Math.random().toString(36).slice(2));
    const c = window.KittyChat && window.KittyChat.call;
    if (c) c.report(body);
  }
  function dropFrame() {
    clearTimeout(readyT);
    if (frame) { frame.src = 'about:blank'; frame.remove(); frame = null; } // 拿掉 iframe = 通话页关掉，麦克风和连接一起停
    ready = false;
    if (mini) { mini.hidden = true; mini.classList.remove('dragging'); }
    isMini = false;
  }
  function showFallback(why) {
    if (session && session.out) session.failed = true; // 没打通：之后回到聊天就记「已取消」
    dropFrame();
    // 小窗模式出错也用原来的全屏兜底页（新标签页打开 / 回到聊天）
    panel.hidden = false;
    document.body.classList.add('in-call');
    fb.querySelector('.why').textContent = why;
    fb.hidden = false;
    // 自动开新标签页（浏览器可能当成弹窗拦掉，拦掉了就留着按钮让她点）
    if (openTab()) fb.querySelector('.why').textContent = why + '，已在新标签页打开';
  }
  function close() {
    endSession(false);
    dropFrame();
    panel.hidden = true; fb.hidden = true;
    document.body.classList.remove('in-call');
  }

  // ---------- 小窗的位置：默认紧挨侧栏右边、顶栏下面；拖过就记住；窗口变小时收回到屏幕里 ----------
  function clamp(x, y) {
    const w = mini.offsetWidth || 220, h = mini.offsetHeight || 380, m = 8;
    return {
      x: Math.round(Math.min(Math.max(m, x), Math.max(m, window.innerWidth - w - m))),
      y: Math.round(Math.min(Math.max(m, y), Math.max(m, window.innerHeight - h - m))),
    };
  }
  function place(x, y) { const p = clamp(x, y); mini.style.left = p.x + 'px'; mini.style.top = p.y + 'px'; return p; }
  function defaultPos() {
    const main = $('main'), head = $('main > header');
    const r = main ? main.getBoundingClientRect() : { left: 0, top: 0 };
    const hb = head ? head.getBoundingClientRect().bottom : r.top;
    return { x: r.left + 16, y: hb + 12 };
  }
  function savedPos() {
    try { const p = JSON.parse(localStorage.getItem(POS_KEY) || 'null'); if (p && isFinite(p.x) && isFinite(p.y)) return p; } catch (e) { /* 忽略 */ }
    return null;
  }
  let drag = null;
  function onDrag(m) {
    if (!isMini) return;
    if (m.phase === 'start') {
      drag = { sx: m.x, sy: m.y, l: mini.offsetLeft, t: mini.offsetTop };
      mini.classList.add('dragging');
    } else if (m.phase === 'move' && drag) {
      place(drag.l + (m.x - drag.sx), drag.t + (m.y - drag.sy));
    } else if (m.phase === 'end' && drag) {
      const p = place(drag.l + (m.x - drag.sx), drag.t + (m.y - drag.sy));
      drag = null; mini.classList.remove('dragging');
      try { localStorage.setItem(POS_KEY, JSON.stringify(p)); } catch (e) { /* 忽略 */ }
    }
  }
  window.addEventListener('resize', () => { if (isMini && !mini.hidden) place(mini.offsetLeft, mini.offsetTop); });

  async function open(opts) {
    document.body.classList.remove('show-side');
    if (opts && opts.onEnd) session = { t0: Date.now(), onEnd: opts.onEnd };
    else if (!frame && !session) session = { out: true, t0: Date.now(), ready: 0, live: 0, failed: false }; // 她自己打出去的
    if (frame) return;
    // 直接开新标签页：被浏览器拦掉了就当没打（不记）
    const tabOnly = () => { if (!openTab() && session && session.out) session = null; };
    if (inShell() || !window.isSecureContext) { tabOnly(); return; }
    // 这个网站的麦克风已经被她拒绝过：iframe 里也拿不到，直接新标签页
    try {
      const st = await navigator.permissions.query({ name: 'microphone' });
      if (st.state === 'denied') { tabOnly(); return; }
    } catch (e) { /* Safari 等不支持查询，照常走 iframe */ }
    fb.hidden = true;
    frame = document.createElement('iframe');
    frame.title = `和${BR.assistantName}通话`;
    frame.allow = 'microphone; autoplay; screen-wake-lock';
    if (mini && WIDE.matches) {
      // 电脑宽屏：小窗
      isMini = true;
      mini.hidden = false;
      const p = savedPos() || defaultPos();
      place(p.x, p.y);
      frame.src = VOICE + '/?autostart=1&mini=1';
      mini.appendChild(frame);
    } else {
      // 手机 / 窄屏：全屏面板（和原来一样）
      panel.hidden = false;
      document.body.classList.add('in-call');
      frame.src = VOICE + '/?autostart=1';
      box.appendChild(frame);
    }
    readyT = setTimeout(() => { if (frame && !ready) showFallback('通话页面没加载出来'); }, 10000);
  }

  window.addEventListener('message', (ev) => {
    if (ev.origin !== VOICE || !frame || ev.source !== frame.contentWindow) return;
    const m = ev.data;
    if (!m || m.ns !== 'kitty-voice') return;
    if (m.type === 'ready') { ready = true; clearTimeout(readyT); if (session && session.out && !session.ready) session.ready = Date.now(); }
    else if (m.type === 'connected') { if (session && session.out && !session.live) session.live = Date.now(); }
    else if (m.type === 'hangup') close();
    else if (m.type === 'mic-blocked') showFallback('这里拿不到麦克风');
    else if (m.type === 'drag' && typeof m.x === 'number' && typeof m.y === 'number') onDrag(m);
  });

  openBtn.addEventListener('click', () => open());
  const topBtn = $('#call-top'); // 手机 / 窄屏顶栏右上角的电话图标（2026-12-22）
  if (topBtn) topBtn.addEventListener('click', () => open());
  // 页面被关掉 / 刷新时还在通话里：照样报时长（ring.js 的 onEnd、KittyChat.call.report 都用 fetch keepalive）
  window.addEventListener('pagehide', () => { if (session && frame) endSession(false); });
  window.KittyCall = { open: (o) => open(o || {}), inCall: () => !!frame };
  $('#call-close').addEventListener('click', close);
  $('#call-back').addEventListener('click', close);
  $('#call-tab').addEventListener('click', () => { if (openTab()) close(); });
  $('#call-tab2').addEventListener('click', () => { if (openTab()) close(); });
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape' && !panel.hidden && !fb.hidden) close(); });
})();



// 2026-12-22 输入框浮在消息上：把输入框实际高度写进 --ib-h，消息列按它留底部空白（style.css 末尾）
(() => {
  const box = document.getElementById('inputbox');
  const main = box && box.closest('main');
  if (!box || !main || !window.ResizeObserver) return;
  const msgs = document.getElementById('messages');
  let last = 0;
  new ResizeObserver(() => {
    const h = Math.round(box.getBoundingClientRect().height);
    if (h === last) return;
    const nearBottom = msgs && msgs.scrollHeight - msgs.scrollTop - msgs.clientHeight < 80;
    last = h;
    main.style.setProperty('--ib-h', h + 'px');
    if (nearBottom) requestAnimationFrame(() => { msgs.scrollTop = msgs.scrollHeight; });
  }).observe(box);
})();

