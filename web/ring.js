// 助手来电（2026-12-22）：助手用 call_user 给用户打电话时，网页上弹全屏来电界面（水獭头像、助手、接听 / 挂断）。
// - 怎么知道在响：页面开着时 3 秒问一次 GET /api/ring（切到后台 15 秒）；Service Worker 收到推送也会马上转告这里
// - 铃声：WebAudio 现场合成的柔和铃声（不用音频文件）+ navigator.vibrate；浏览器没被点过时可能不响，界面照样弹
// - 接听：告诉服务器 → 用 call.js 的 KittyCall.open 进入通话；挂断时 call.js 回调时长，这里上报 /api/ring/<id>/end
// - 挂断：/api/ring/<id>/decline；45 秒没接服务器自己算未接，这里到点收起
// - 网页没开时靠推送（web/sw.js）：这里负责「允许助手给你打电话」的小提示、侧栏铃铛、订阅推送
// - 从通知点「接听」打开的页面带 ?ring=<id>&act=answer，登录好就直接接通
// 插件侧边栏（?embed=1）里不启用：那里用的是插件 token，而且侧边栏里拿不到麦克风
(function () {
  'use strict';
  // 名字、开关等配置来自服务器 /config.js（server/brand.js，环境变量），没加载到时用中性默认值
  const BR = Object.assign({ assistantName: '助手', assistantPronoun: 'TA', userRef: '用户', userPronoun: 'TA', appName: 'Chat', extensionName: '助手侧边栏', voiceUrl: '', callToolName: 'call_user', attachedKey: 'attached_by_user', ringEnabled: false }, self.APP_CONFIG);
  // 服务器没开来电（RING_ENABLED=0 或没配 VOICE_URL）：铃铛和提示都不出现
  if (!BR.ringEnabled) { const bell = document.getElementById('ring-bell'); if (bell) bell.hidden = true; return; }
  const embed = document.documentElement.classList.contains('embed') || new URLSearchParams(location.search).get('embed') === '1';
  if (embed) return;
  const $ = (s) => document.querySelector(s);
  const scr = $('#ring-screen');
  if (!scr) return;
  const app = $('#app');
  let cur = null;            // 正在显示的来电 { id, expires_at }
  const done = new Set();    // 这边已经接过 / 挂过的
  let skew = 0;              // 服务器时间 - 本机时间
  let hideT = null;

  const post = (path, body) => fetch(path, {
    method: 'POST', credentials: 'same-origin', keepalive: true,
    headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body || {}),
  }).then((r) => r.json().catch(() => ({}))).catch(() => ({}));

  // ---------- 铃声：两个柔和的音（像木琴），每 2.6 秒一组；配合振动 ----------
  let actx = null, toneT = null;
  function chime(t0, f, len) {
    const g = actx.createGain();
    g.gain.setValueAtTime(0.0001, t0);
    g.gain.exponentialRampToValueAtTime(0.22, t0 + 0.02);
    g.gain.exponentialRampToValueAtTime(0.0001, t0 + len);
    g.connect(actx.destination);
    for (const [mul, vol] of [[1, 1], [2, 0.25], [3.01, 0.08]]) {
      const o = actx.createOscillator(); const og = actx.createGain();
      o.type = 'sine'; o.frequency.value = f * mul; og.gain.value = vol;
      o.connect(og); og.connect(g); o.start(t0); o.stop(t0 + len + 0.05);
    }
  }
  function ringOnce() {
    try {
      if (actx && actx.state === 'running') {
        const t = actx.currentTime + 0.03;
        chime(t, 659.25, 0.9); chime(t + 0.28, 783.99, 0.9); chime(t + 0.56, 987.77, 1.2);
        chime(t + 1.2, 659.25, 0.9); chime(t + 1.48, 783.99, 1.4);
      }
    } catch (e) { /* 忽略 */ }
    try { if (navigator.vibrate) navigator.vibrate([700, 300, 700]); } catch (e) { /* 忽略 */ }
  }
  function startTone() {
    stopTone();
    try {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (AC) { actx = new AC(); if (actx.state !== 'running') actx.resume().catch(() => {}); }
    } catch (e) { actx = null; }
    ringOnce();
    toneT = setInterval(ringOnce, 2600);
  }
  function stopTone() {
    clearInterval(toneT); toneT = null;
    try { if (navigator.vibrate) navigator.vibrate(0); } catch (e) { /* 忽略 */ }
    if (actx) { try { actx.close(); } catch (e) { /* 忽略 */ } actx = null; }
  }

  // ---------- 来电界面 ----------
  function show(ring) {
    if (!ring || done.has(ring.id)) return;
    if (cur && cur.id === ring.id) return;
    cur = { id: ring.id, expires_at: ring.expires_at };
    scr.hidden = false;
    document.body.classList.add('ringing');
    scr.querySelector('.ring-state').textContent = '邀请你语音通话…';
    startTone();
    clearTimeout(hideT);
    const left = (ring.expires_at || Date.now() + 45e3) - (Date.now() + skew);
    hideT = setTimeout(() => { if (cur && cur.id === ring.id) { done.add(ring.id); hide(); } }, Math.max(1000, left + 500));
    try { $('#ring-answer').focus({ preventScroll: true }); } catch (e) { /* 忽略 */ }
    if (window.Notification && Notification.permission === 'default') setTimeout(() => offerPerm(true), 1500);
  }
  function hide() {
    cur = null; clearTimeout(hideT);
    scr.hidden = true; document.body.classList.remove('ringing');
    stopTone();
  }
  function toast(text) {
    const t = $('#ring-toast'); if (!t) return;
    t.textContent = text; t.hidden = false;
    clearTimeout(toast.t); toast.t = setTimeout(() => { t.hidden = true; }, 3500);
  }
  async function answer(id) {
    done.add(id);
    if (cur && cur.id === id) hide();
    const r = await post('/api/ring/' + id + '/answer');
    if (!r.ok) { toast(r.status === 'answered' ? '已经在别的地方接了' : '电话已经挂断了'); return; }
    const end = ({ duration_s, tab }) => post('/api/ring/' + id + '/end', { duration_s: tab ? null : duration_s });
    if (window.KittyCall) window.KittyCall.open({ onEnd: end });
    else { window.open(String(BR.voiceUrl).replace(/\/+$/, '') + '/?autostart=1', '_blank'); end({ tab: true }); }
  }
  async function decline(id) {
    done.add(id);
    if (cur && cur.id === id) hide();
    await post('/api/ring/' + id + '/decline');
  }
  $('#ring-answer').addEventListener('click', () => { if (cur) answer(cur.id); });
  $('#ring-decline').addEventListener('click', () => { if (cur) decline(cur.id); });

  // ---------- 问服务器有没有在响 ----------
  let polling = false;
  async function poll() {
    if (polling || app.hidden) return;
    polling = true;
    try {
      const r = await fetch('/api/ring', { credentials: 'same-origin', cache: 'no-store', signal: AbortSignal.timeout(8000) });
      if (!r.ok) return;
      const d = await r.json();
      if (typeof d.now === 'number') skew = d.now - Date.now();
      const ring = d.ring;
      if (ring && ring.status === 'ringing') show(ring);
      else if (cur && (!ring || ring.id !== cur.id)) hide();
    } catch (e) { /* 断网就下次再问 */ } finally { polling = false; }
  }
  (function loop() { setTimeout(() => { poll().finally(loop); }, document.hidden ? 15000 : 3000); })();
  document.addEventListener('visibilitychange', () => { if (!document.hidden) poll(); });

  // Service Worker 转来的推送 / 通知点击
  if ('serviceWorker' in navigator) {
    navigator.serviceWorker.addEventListener('message', (e) => {
      const m = e.data || {};
      if (m.ns !== 'kitty-ring') return;
      if (m.type === 'ring' && m.id) { if (!app.hidden) show({ id: m.id, expires_at: m.expires_at }); else poll(); }
      else if (m.type === 'ring-end') { if (cur && cur.id === m.id) { done.add(m.id); hide(); } }
      else if (m.type === 'answer' && m.id) whenApp(() => answer(m.id));
    });
  }
  // 等聊天页出来（登录好）再做；max 次 × 200ms 还没出来就算了（接电话只等 20 秒，电话也早挂了）
  function whenApp(fn, max = 100, tries = 0) {
    if (!app.hidden) return fn();
    if (tries > max) return;
    setTimeout(() => whenApp(fn, max, tries + 1), 200);
  }
  // 从通知点「接听」打开的
  {
    const sp = new URLSearchParams(location.search);
    const id = sp.get('ring');
    if (id && /^[0-9a-f-]{36}$/.test(id)) {
      history.replaceState(null, '', location.pathname);
      if (sp.get('act') === 'answer') whenApp(() => answer(id));
    }
  }

  // ---------- 推送订阅（网页没开时也能响） ----------
  const canPush = 'serviceWorker' in navigator && 'PushManager' in window && 'Notification' in window && window.isSecureContext;
  const u8 = (b64) => { const s = atob(b64.replace(/-/g, '+').replace(/_/g, '/') + '==='.slice((b64.length + 3) % 4)); return Uint8Array.from(s, (c) => c.charCodeAt(0)); };
  async function subscribe(test) {
    const reg = await navigator.serviceWorker.register('/sw.js');
    await navigator.serviceWorker.ready;
    const { key } = await (await fetch('/api/push/key', { credentials: 'same-origin' })).json();
    let sub = await reg.pushManager.getSubscription();
    if (sub) {
      // 服务器换过密钥：旧订阅作废，重新订
      const k = sub.options && sub.options.applicationServerKey;
      const same = k && btoa(String.fromCharCode(...new Uint8Array(k))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '') === key;
      if (!same) { await sub.unsubscribe().catch(() => {}); sub = null; }
    }
    if (!sub) sub = await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: u8(key) });
    const r = await post('/api/push/subscribe', sub.toJSON());
    if (!r.ok) throw new Error(r.error || '服务器没收下');
    if (test) post('/api/push/test');
    paintBell();
  }
  async function enablePush() {
    if (!canPush) {
      toast(/iPhone|iPad|iPod/.test(navigator.userAgent) ? `要先把${BR.assistantName}「添加到主屏幕」，从主屏幕打开再开通知` : '这个浏览器不支持网页推送');
      return;
    }
    let perm = Notification.permission;
    if (perm === 'default') perm = await Notification.requestPermission();
    if (perm !== 'granted') { toast('浏览器没允许通知：到浏览器的网站设置里把通知打开'); paintBell(); return; }
    try { await subscribe(true); toast('来电通知开好了'); }
    catch (e) { toast('没开成：' + e.message); }
  }
  function paintBell() {
    const b = $('#ring-bell'); if (!b) return;
    const on = canPush && Notification.permission === 'granted';
    b.classList.toggle('on', on);
    b.title = on ? '来电通知已开（点一下发一条试试）' : `允许${BR.assistantName}给你打电话（来电通知）`;
  }
  // 不打扰的小提示：开过 / 点过「以后再说」（7 天内）就不再出现
  const DISMISS = 'kitty-ring-perm-later';
  function offerPerm(force) {
    const bar = $('#ring-perm');
    if (!bar || !canPush || Notification.permission !== 'default' || app.hidden) return;
    const later = Number(localStorage.getItem(DISMISS) || 0);
    if (!force && Date.now() - later < 7 * 86400e3) return;
    if (force && Date.now() - later < 86400e3) return;
    bar.hidden = false;
  }
  if ($('#ring-perm')) {
    $('#ring-perm-yes').addEventListener('click', () => { $('#ring-perm').hidden = true; enablePush(); });
    $('#ring-perm-no').addEventListener('click', () => { $('#ring-perm').hidden = true; try { localStorage.setItem(DISMISS, String(Date.now())); } catch (e) { /* 忽略 */ } });
  }
  if ($('#ring-bell')) {
    $('#ring-bell').addEventListener('click', () => {
      if (canPush && Notification.permission === 'granted') subscribe(true).then(() => toast('发了一条试试，看看手机有没有响')).catch((e) => toast('没开成：' + e.message));
      else enablePush();
    });
  }
  paintBell();
  // 已经允许过：每次打开悄悄同步一下订阅（换了浏览器数据、服务器换了密钥都能自己恢复）
  whenApp(() => {
    if (canPush && Notification.permission === 'granted') subscribe(false).catch(() => {});
    else setTimeout(() => offerPerm(false), 4000);
  }, 3000);
})();
