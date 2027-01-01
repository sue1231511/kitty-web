// 助手插件壳 - 侧边栏
// 侧边栏里用 iframe 打开服务器上的聊天界面（<服务器>/?embed=1），壳和网页之间只用 postMessage 说话：
//   - 壳只接受「已配置服务器的 origin」且来自这个 iframe 的消息；回消息也只发给这个 origin
//   - 网页那边只接受 chrome-extension:// 来源的父页面（见 web/embed.js）
// 网页能让壳做的事（白名单）：
//   hello            → 返回登录 token、插件版本、基础动作清单、头像
//   set_token        → 保存/清除登录 token（存在 chrome.storage.local，iframe 不依赖第三方 Cookie）
//   action           → 执行一个浏览器基础动作（转给 background.js）
//   permission_request → （0.2.2 起只查不申请）是否有「所有网站」权限——权限在 manifest 里，装的时候就给了
//   remote_status / remote_enable / remote_disable → 远程模式（设备 token 只在壳里，不交给网页）
//   open_settings    → 回到填服务器地址那一屏
//   tab_state        → 这个侧边栏所在窗口的当前标签页（标题、网址、网站图标）+ 助手组里的标签页
// 壳主动推给网页的事件（type: 'event'）：
//   tabs             → 用户切换标签页、页面跳转/改标题、开关标签页、切窗口时推一次最新的 tab_state（合并 150ms 内的多次变化）
'use strict';

const DEFAULT_SERVER = ''; // 不预填：第一次打开时填自己的服务器地址（个人版可用 scripts/brand-extension.js 打包时写进来）
const $ = (s) => document.querySelector(s);
const frame = $('#frame');
let server = '';        // 规范化后的 origin，如 https://chat.example.com
let token = null;       // 登录 token（Bearer）
let helloTimer = null;
let avatarData = null;  // 头像 data URL，交给网页显示在顶部

function show(id) {
  for (const s of ['#setup', '#offline']) $(s).hidden = s !== id;
  frame.hidden = id !== '#frame';
}
function normalizeServer(input) {
  let u;
  try { u = new URL(String(input || '').trim()); } catch { return { error: '服务器地址不对' }; }
  const local = ['localhost', '127.0.0.1'].includes(u.hostname);
  if (u.protocol !== 'https:' && !(local && u.protocol === 'http:')) return { error: '服务器地址必须是 https' };
  return { origin: u.origin };
}

// ---------- 名字、头像（2026-12-31 generic：从服务器 /api/config 来，存在 storage.local.brand，后台也用它当标签页组名） ----------
let brand = null;
function applyBrand(b) {
  if (!b) return;
  brand = b;
  const ai = b.assistantName || '助手';
  document.title = ai;
  frame.title = ai;
  for (const el of document.querySelectorAll('.brand-name')) el.textContent = ai;
  for (const el of document.querySelectorAll('.brand-app')) el.textContent = b.appName ? ' ' + b.appName + ' ' : '你自己的';
  // 插件里放了自定义的 icons/avatar.png 时以它为准；否则用服务器配置的头像
  if (!avatarData && b.avatarUrl && b.server) for (const img of document.querySelectorAll('img.otter')) img.src = b.server + b.avatarUrl;
}
async function refreshBrand(origin) {
  try {
    const r = await fetch(origin + '/api/config', { cache: 'no-store', credentials: 'omit' });
    if (!r.ok) return;
    const c = await r.json();
    const b = { assistantName: c.assistantName, userRef: c.userRef, appName: c.appName, extensionName: c.extensionName, avatarUrl: c.avatarUrl, server: origin };
    await chrome.storage.local.set({ brand: b });
    applyBrand(b);
  } catch { /* 连不上就先用上次存的 */ }
}
chrome.storage.local.get('brand').then((s) => applyBrand(s.brand)).catch(() => {});

// ---------- 自定义头像：插件 icons/avatar.png（有就交给网页显示在顶部，覆盖服务器头像）；没有就用服务器配置的 ----------
async function loadAvatar() {
  for (const f of ['icons/avatar.png']) {
    try {
      const r = await fetch(chrome.runtime.getURL(f));
      if (!r.ok) continue;
      const b = await r.blob();
      avatarData = await new Promise((res) => { const fr = new FileReader(); fr.onload = () => res(fr.result); fr.readAsDataURL(b); });
      for (const img of document.querySelectorAll('img.otter')) img.src = f;
      return;
    } catch { /* 文件不存在就试下一个 */ }
  }
}

// ---------- 首次打开 / 换服务器 ----------
async function openSetup(canCancel) {
  const s = await chrome.storage.local.get('server');
  $('#server').value = s.server || DEFAULT_SERVER;
  $('#setup-cancel').hidden = !canCancel;
  $('#setup-msg').textContent = '';
  show('#setup');
  $('#server').focus();
}
$('#setup-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  const r = normalizeServer($('#server').value);
  if (r.error) { $('#setup-msg').textContent = r.error; return; }
  const old = (await chrome.storage.local.get('server')).server;
  if (old && old !== r.origin) {
    // 换了服务器：旧服务器的登录和设备 token 不能带过去
    await chrome.storage.local.remove(['token', 'deviceToken']);
    await chrome.storage.local.set({ remoteEnabled: false });
    chrome.runtime.sendMessage({ type: 'kitty-remote-refresh' }).catch(() => {});
  }
  await chrome.storage.local.set({ server: r.origin, serverConfirmed: true });
  loadFrame();
});
$('#setup-cancel').addEventListener('click', () => loadFrame());
$('#retry').addEventListener('click', () => loadFrame());
$('#change-server').addEventListener('click', () => openSetup(true));

async function loadFrame() {
  const s = await chrome.storage.local.get(['server', 'token', 'serverConfirmed']);
  if (!s.server || !s.serverConfirmed) return openSetup(false);
  server = s.server;
  token = s.token || null;
  frame.hidden = false; $('#setup').hidden = true; $('#offline').hidden = true;
  frame.src = server + '/?embed=1';
  refreshBrand(server);
  // 15 秒内网页没打招呼：多半是连不上服务器，或服务器还是旧版本（不支持嵌入）
  clearTimeout(helloTimer);
  helloTimer = setTimeout(() => {
    $('#offline-msg').textContent = '连不上 ' + server + '，或者服务器还没更新到支持插件壳的版本。';
    show('#offline');
  }, 15e3);
}

// ---------- 网页权限 ----------
// 0.2.2 起「所有网站」写在 manifest 的 host_permissions 里，装插件/重新加载时一次给好，使用中不再调用 permissions.request
// （不再弹 Chrome 的「请求获得更多权限」框）。用户在 chrome://extensions 里收回了就只返回 false，由网页显示一句小字。
const hasAllSites = () => chrome.permissions.contains({ origins: ['<all_urls>'] }).catch(() => false);

// ---------- 远程模式（设备 token 只存在壳里） ----------
async function remoteStatus() {
  const s = await chrome.runtime.sendMessage({ type: 'kitty-remote-status' }).catch(() => null);
  const st = await chrome.storage.local.get(['remoteEnabled', 'deviceName']);
  return { enabled: !!st.remoteEnabled, device_name: st.deviceName || '', connected: !!(s && s.connected), name: (s && s.name) || '', error: (s && s.error) || '' };
}
async function remoteEnable(name) {
  name = String(name || '').trim();
  if (!name) return { ok: false, error: '先给这台电脑起个名字' };
  // 远程时没人能点「允许」，所以必须先有网页权限（0.2.2 起装插件时就有）
  if (!(await hasAllSites())) return { ok: false, error: `插件没有网页权限：在 chrome://extensions 里把「${(brand && brand.extensionName) || chrome.runtime.getManifest().name}」的「网站访问权限」改成「在所有网站上」` };
  if (!token) return { ok: false, error: '先登录' };
  const res = await fetch(server + '/api/devices', {
    method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + token },
    body: JSON.stringify({ name }),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) return { ok: false, error: data.error || ('HTTP ' + res.status) };
  await chrome.storage.local.set({ deviceName: data.name, deviceToken: data.token, remoteEnabled: true });
  await chrome.runtime.sendMessage({ type: 'kitty-remote-refresh' }).catch(() => {});
  return { ok: true, name: data.name };
}
async function remoteDisable() {
  await chrome.storage.local.set({ remoteEnabled: false });
  await chrome.storage.local.remove('deviceToken');
  await chrome.runtime.sendMessage({ type: 'kitty-remote-refresh' }).catch(() => {});
  return { ok: true };
}

// ---------- 当前标签页（给网页的「当前标签页」提示条和「助手正在 N 个标签页中运行」） ----------
let myWindowId = null;
chrome.windows.getCurrent().then((w) => { myWindowId = w.id; }).catch(() => {});
const favCache = new Map();
// 网站图标转成 data URL（Kitty 的 CSP 只许 data: 图片；用 Chrome 自带的 _favicon 缓存，不访问网站本身）
async function favicon(pageUrl) {
  if (!/^https?:/.test(pageUrl || '')) return '';
  let key; try { key = new URL(pageUrl).origin; } catch { return ''; }
  if (favCache.has(key)) return favCache.get(key);
  let data = '';
  try {
    const u = new URL(chrome.runtime.getURL('/_favicon/'));
    u.searchParams.set('pageUrl', pageUrl); u.searchParams.set('size', '32');
    const r = await fetch(u.toString());
    if (r.ok) { const b = await r.blob(); data = await new Promise((res) => { const fr = new FileReader(); fr.onload = () => res(fr.result); fr.readAsDataURL(b); }); }
  } catch { data = ''; }
  if (favCache.size > 200) favCache.clear();
  favCache.set(key, data);
  return data;
}
async function tabState() {
  const r = await chrome.runtime.sendMessage({ type: 'kitty-action', action: 'tab_state', args: myWindowId != null ? { window_id: myWindowId } : {} }).catch(() => null);
  if (!r || !r.ok) return { active: null, kitty_tab_ids: [] };
  if (r.active) r.active.favicon = await favicon(r.active.url);
  return r;
}
let pushTimer = null;
function pushTabs() {
  clearTimeout(pushTimer);
  pushTimer = setTimeout(async () => {
    if (!server || frame.hidden || !frame.contentWindow) return;
    const st = await tabState();
    frame.contentWindow.postMessage({ ns: 'kitty-shell', type: 'event', name: 'tabs', data: st }, server);
  }, 150);
}
chrome.tabs.onActivated.addListener(pushTabs);
chrome.tabs.onUpdated.addListener((id, info) => { if (info.url || info.title || info.favIconUrl || info.status === 'complete' || 'groupId' in info) pushTabs(); });
// 不把其他标签页的 id 发送到网页。组内页的关闭、移出也统一通过最新名单处理。
chrome.tabs.onRemoved.addListener(pushTabs);
chrome.tabs.onCreated.addListener(pushTabs);
chrome.tabs.onAttached.addListener(pushTabs);
chrome.tabs.onDetached.addListener(pushTabs);
chrome.windows.onFocusChanged.addListener(pushTabs);
if (chrome.tabGroups) { chrome.tabGroups.onRemoved.addListener(pushTabs); chrome.tabGroups.onUpdated.addListener(pushTabs); }

// ---------- 和网页的 postMessage ----------
async function handle(method, params) {
  switch (method) {
    case 'hello': {
      clearTimeout(helloTimer);
      show('#frame');
      const caps = await chrome.runtime.sendMessage({ type: 'kitty-capabilities' }).catch(() => ({ actions: [] }));
      return { token, version: chrome.runtime.getManifest().version, actions: caps.actions, server, avatar: avatarData,
        all_sites: await hasAllSites() };
    }
    case 'set_token': {
      token = params && typeof params.token === 'string' && params.token ? params.token : null;
      if (token) await chrome.storage.local.set({ token }); else await chrome.storage.local.remove('token');
      return { ok: true };
    }
    case 'action': {
      const action = params?.action;
      const caps = await chrome.runtime.sendMessage({ type: 'kitty-capabilities' });
      if (!caps?.actions?.includes(action)) return { ok: false, error: '不支持的浏览器动作' };
      const args = { ...params.args };
      // 侧边栏不能要求切前台、跳过分组或伪造授权。后台仍独立核验每个目标。
      for (const key of ['active', 'focused', 'group', 'window_id', 'remote', 'confirm_token', 'request_id']) delete args[key];
      if (action === 'inspect' && args.action !== 'click') { delete args.text; delete args.value; }
      if (action === 'close_tab' && !Number.isInteger(args.tab_id)) return { ok: false, error: '关标签页必须写明 tab_id' };
      const r = await chrome.runtime.sendMessage({ type: 'kitty-action', action, args });
      return r || { ok: false, error: '插件后台没有回应' };
    }
    case 'permission_request': return { granted: await hasAllSites() }; // 旧网页兼容：只查不弹
    case 'remote_status': return remoteStatus();
    case 'remote_enable': return remoteEnable(params && params.name);
    case 'remote_disable': return remoteDisable();
    case 'open_settings': setTimeout(() => openSetup(true), 0); return { ok: true };
    case 'tab_state': return tabState();
    default: throw new Error('壳不认识这个请求：' + method);
  }
}
window.addEventListener('message', async (ev) => {
  // 严格校验：只认已配置的服务器 origin，且必须来自我们的 iframe
  if (!server || ev.origin !== server || ev.source !== frame.contentWindow) return;
  const m = ev.data;
  if (!m || m.ns !== 'kitty-shell' || m.type !== 'call' || typeof m.id !== 'string') return;
  let reply;
  try { reply = { ns: 'kitty-shell', type: 'reply', id: m.id, ok: true, result: await handle(m.method, m.params) }; }
  catch (e) { reply = { ns: 'kitty-shell', type: 'reply', id: m.id, ok: false, error: String((e && e.message) || e) }; }
  if (frame.contentWindow) frame.contentWindow.postMessage(reply, server);
});

loadAvatar().finally(loadFrame);
