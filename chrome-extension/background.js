// 助手插件壳 - 后台 service worker
// 插件只是“壳”：界面和工具说明在 Kitty 服务器上。这里只做两件事：
// 0.2.1：助手新开的标签页进「助手」蓝色标签页组；thumbnail（步骤卡片小图）、tab_state（当前标签页 + 助手组）；
//        侧边栏监听标签页切换/跳转，推给网页（见 sidepanel.js）
// 0.3.0（2026-12-27）：以 12-24 的 0.2.8（同窗口后台标签、助手组、不切不聚焦不单开窗口）为准，并入 12-26 的拖拽 drag（含 path 轨迹）和截图坐标换算 geometry；
//        12-26 那两版误建在 0.2.7 单开窗口的旧代码上，已作废
// 0.3.0（同批）：只操作已登记的助手组工作页，工作页失效直接失败，不退回用户当前的标签页；（0.3.3 起密码、卡号、验证码输入照常读写）
// 0.2.8（2026-12-24）：照 Claude in Chrome / nanobrowser 的做法改：不再单开窗口（0.2.7 的助手窗口去掉），新标签页在用户当前窗口
//        后台打开、进「助手」组；任何动作都不切用户的标签页、不拉窗口；截图走 chrome.debugger（后台也能截，开焦点模拟），
//        挂调试时 Chrome 顶上有「正在调试」提示，点取消=停；助手页里弹出的新标签/小窗收进组、变后台
// 0.2.3：「助手」标签页组改成绿色（和网页主题色一致），颜色可由网页在 open_url 里用 group_color 下发
// 1) 通用浏览器基础动作（本地侧边栏和远程模式共用）：标签页（列出/打开/跳转/切换/关闭/前进后退/刷新/等加载）、
//    页面动作（注入 content.js：读页面、预检、查元素、点击、输入、按键、选下拉、滚动、等出现、悬停）、截图、等待
//    只接受已登记组内的 tab_id；不指定时用对应的工作页，失效直接失败
// 2) 远程模式：用 WebSocket 连服务器 /ws/device，用设备 token 注册，执行工作页命令并返回结果。
//    保活：WebSocket 有收发就会延长 service worker 寿命，所以每 20 秒心跳一次；chrome.alarms 每分钟检查一次
'use strict';

const SHELL_VERSION = chrome.runtime.getManifest().version;

function setupPanel() { chrome.sidePanel.setPanelBehavior({ openPanelOnActionClick: true }).catch(() => {}); }
chrome.runtime.onInstalled.addListener(() => { setupPanel(); ensureRemote(); });
chrome.runtime.onStartup.addListener(() => { setupPanel(); ensureRemote(); });

// ---------- 目标标签页 ----------
const workTabs = { local: null, remote: null };
const channel = (remote) => remote ? 'remote' : 'local';
// 名字等配置（AI 名字 = 标签页组名）：侧边栏 / 远程连接时从服务器 /api/config 取，存在 storage.local.brand；没取到用中性默认值
const BRAND = { ai: '助手', user: '用户', app: 'Chat' };
function applyBrand(b) {
  if (!b) return;
  if (b.assistantName) BRAND.ai = String(b.assistantName).slice(0, 40);
  if (b.userRef) BRAND.user = String(b.userRef).slice(0, 40);
  if (b.appName) BRAND.app = String(b.appName).slice(0, 40);
}
const brandReady = chrome.storage.local.get('brand').then((s) => applyBrand(s.brand)).catch(() => {});
chrome.storage.onChanged.addListener((ch, area) => { if (area === 'local' && ch.brand) applyBrand(ch.brand.newValue); });
async function refreshBrand(server) {
  try {
    const r = await fetch(server + '/api/config', { cache: 'no-store', credentials: 'omit' });
    if (!r.ok) return;
    const c = await r.json();
    await chrome.storage.local.set({ brand: { assistantName: c.assistantName, userRef: c.userRef, appName: c.appName } });
  } catch { /* 拿不到就用上次存的 */ }
}
let noWorkTab = '';
const setNoWorkTab = () => { noWorkTab = `工作标签页不存在或不属于${BRAND.ai}组，请先用 open_url 后台新开页面`; };
setNoWorkTab(); brandReady.then(setNoWorkTab);
chrome.storage.onChanged.addListener((ch, area) => { if (area === 'local' && ch.brand) setNoWorkTab(); });

async function ownedTab(id) {
  await groupsReady;
  const gid = ownedTabs.get(id);
  if (!Number.isInteger(id) || !kittyGroups.has(gid)) throw new Error(noWorkTab);
  const group = await chrome.tabGroups.get(gid).catch(() => null);
  if (!group || group.title !== groupTitle()) throw new Error(noWorkTab);
  const tab = await chrome.tabs.get(id).catch(() => null);
  if (!tab || tab.groupId !== gid || tab.windowId !== group.windowId) throw new Error(noWorkTab);
  return tab;
}
async function resolveTab(args, remote) {
  const key = channel(remote);
  const explicit = args && args.tab_id != null;
  const id = explicit ? Number(args.tab_id) : workTabs[key];
  try { return await ownedTab(id); }
  catch {
    if (workTabs[key] === id) workTabs[key] = null;
    throw new Error(noWorkTab);
  }
}
function publicUrl(raw) {
  try { const u = new URL(raw); return /^https?:$/.test(u.protocol) ? u.href : ''; } catch { return ''; }
}
const tabInfo = (t) => ({ tab_id: t.id, window_id: t.windowId, active: t.active, title: t.title || '', url: publicUrl(t.url || t.pendingUrl), status: t.status, kitty: true });

// ---------- 助手的标签页组 ----------
// 助手新开的标签页都放进一个叫「助手」的标签页组（每个窗口一个，默认绿色，和网页主题色一致）；用户自己的标签页不拉进来。
// 颜色可以由网页在 open_url 参数里带 group_color 下发（以后换颜色只改服务器，不用重装插件）
// 组 id 存在 storage.session（浏览器关掉就清空），侧边栏用它数「助手正在 N 个标签页中运行」
const groupTitle = () => BRAND.ai; // 组名 = AI 名字（ASSISTANT_NAME）
let kittyGroups = new Set();
// 组名可以伪造，手动拖进同组的页也不算插件创建。两份登记都只在本次 Chrome 会话有效。
let ownedTabs = new Map();
const groupsReady = brandReady.then(() => chrome.storage.session.get(['kittyGroups', 'ownedTabs'])).then((s) => {
  kittyGroups = new Set(s.kittyGroups || []);
  ownedTabs = new Map(s.ownedTabs || []);
}).catch(() => {});
async function saveGroups() { await chrome.storage.session.set({ kittyGroups: [...kittyGroups], ownedTabs: [...ownedTabs] }); }
async function forgetTab(id) {
  await groupsReady;
  if (!ownedTabs.delete(id)) return;
  for (const key of Object.keys(workTabs)) if (workTabs[key] === id) workTabs[key] = null;
  await saveGroups().catch(() => {});
}
chrome.tabs.onRemoved.addListener(forgetTab);
chrome.tabs.onUpdated.addListener(async (id, change) => {
  if (change.groupId == null) return;
  await groupsReady;
  if (ownedTabs.has(id) && ownedTabs.get(id) !== change.groupId) await forgetTab(id);
});
const GROUP_COLORS = ['grey', 'blue', 'red', 'yellow', 'green', 'pink', 'purple', 'cyan', 'orange'];
async function addToKittyGroup(tab, color) {
  if (!chrome.tabGroups || !chrome.tabs.group) return null;
  await groupsReady;
  try {
    // 同一个窗口里已有的「助手」组（组不能跨窗口）
    let gid = null;
    for (const id of [...kittyGroups]) {
      const g = await chrome.tabGroups.get(id).catch(() => null);
      if (!g) { kittyGroups.delete(id); continue; }
      if (g.windowId === tab.windowId && g.title === groupTitle()) { gid = id; break; }
    }
    gid = await chrome.tabs.group(gid != null ? { tabIds: [tab.id], groupId: gid } : { tabIds: [tab.id], createProperties: { windowId: tab.windowId } });
    await chrome.tabGroups.update(gid, { title: groupTitle(), color: GROUP_COLORS.includes(color) ? color : 'green' });
    kittyGroups.add(gid);
    ownedTabs.set(tab.id, gid);
    await saveGroups();
    return gid;
  } catch { ownedTabs.delete(tab.id); return null; }
}
async function kittyTabs() {
  await groupsReady;
  const tabs = await Promise.all([...ownedTabs.keys()].map((id) => ownedTab(id).catch(() => null)));
  return tabs.filter(Boolean);
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ---------- 不打扰用户（0.2.8，照 Claude in Chrome / nanobrowser 的做法） ----------
// 1. 助手新开的标签页开在用户最后用的那个窗口里、进「助手」组，一律后台打开（active:false），不新建窗口
// 2. 任何动作都不切用户的标签页、不把窗口拉到前面
// 3. 截图走 Chrome 调试接口（chrome.debugger 的 Page.captureScreenshot），后台标签页也能截，不用切过去；
//    挂上调试时打开「焦点模拟」，后台页以为自己在前台，免得有些页面截出来是白的
//    挂着调试时 Chrome 顶上会有一条「正在调试此浏览器」，用户点里面的「取消」就是让助手停手；闲 30 秒自动摘掉
// 4. 助手的页里弹出的新标签页/新窗口：收进「助手」组，变成后台标签页，用户原来看的页不变
async function userWindow() {
  // 无痕窗口是用户的隐私窗口，不往里开
  const w = await chrome.windows.getLastFocused({ windowTypes: ['normal'] }).catch(() => null);
  if (w && w.id != null && !w.incognito) return w;
  const all = (await chrome.windows.getAll({ windowTypes: ['normal'] }).catch(() => [])).filter((x) => !x.incognito);
  if (all.length) return all[all.length - 1];
  return chrome.windows.create({ focused: false, type: 'normal' }); // 一个普通窗口都没有时才建
}
const isKittyTab = (t) => !!t && t.groupId != null && t.groupId !== -1 && kittyGroups.has(t.groupId);

// 调试接口：按标签页挂上，闲置 30 秒摘掉
const dbg = new Map(); // tabId -> { timer }
async function cdpAttach(tabId) {
  const cur = dbg.get(tabId);
  if (cur) { clearTimeout(cur.timer); cur.timer = setTimeout(() => cdpDetach(tabId), 30e3); return; }
  try { await chrome.debugger.attach({ tabId }, '1.3'); }
  catch (e) { if (!/already attached/i.test(String((e && e.message) || e))) throw e; }
  dbg.set(tabId, { timer: setTimeout(() => cdpDetach(tabId), 30e3) });
  await chrome.debugger.sendCommand({ tabId }, 'Emulation.setFocusEmulationEnabled', { enabled: true }).catch(() => {});
  await chrome.debugger.sendCommand({ tabId }, 'Page.enable').catch(() => {});
}
async function cdpDetach(tabId) {
  const cur = dbg.get(tabId);
  if (cur) clearTimeout(cur.timer);
  dbg.delete(tabId);
  await chrome.debugger.detach({ tabId }).catch(() => {});
}
const cdp = (tabId, method, params) => chrome.debugger.sendCommand({ tabId }, method, params || {});
if (chrome.debugger && chrome.debugger.onDetach) {
  chrome.debugger.onDetach.addListener((src) => { if (src.tabId != null) { const c = dbg.get(src.tabId); if (c) clearTimeout(c.timer); dbg.delete(src.tabId); } });
}

// 记住每个窗口里用户最近看的（非助手的）标签页，助手的页弹出新标签抢到前台时切回去
const lastUserTab = new Map(); // windowId -> tabId
const bornAt = new Map(); // 每个标签页的创建时间
chrome.tabs.onCreated.addListener((t) => { bornAt.set(t.id, Date.now()); setTimeout(() => bornAt.delete(t.id), 10e3); });
const popupTabs = new Set(); // 助手的页刚弹出来的标签页（5 秒内抢到前台就切回用户原来的页）
async function openedByKitty(t) {
  if (!t || t.openerTabId == null) return false;
  return isKittyTab(await chrome.tabs.get(t.openerTabId).catch(() => null));
}
async function giveBack(windowId, tabId) {
  const back = lastUserTab.get(windowId);
  if (back != null && back !== tabId) await chrome.tabs.update(back, { active: true }).catch(() => {});
}
const curActive = new Map(); // windowId -> 现在前台的 tabId（用来判断用户是不是正看着助手的页）
chrome.tabs.onActivated.addListener(async ({ tabId, windowId }) => {
  const prev = curActive.get(windowId); curActive.set(windowId, tabId);
  await groupsReady;
  const prevTab = prev != null ? await chrome.tabs.get(prev).catch(() => null) : null;
  if (prevTab && isKittyTab(prevTab)) { const t0 = await chrome.tabs.get(tabId).catch(() => null); if (t0 && !isKittyTab(t0) && !(await openedByKitty(t0))) lastUserTab.set(windowId, tabId); return; } // 用户自己正看着助手的页，她点出来的新页不拦
  if (popupTabs.has(tabId)) { await giveBack(windowId, tabId); return; }
  const t = await chrome.tabs.get(tabId).catch(() => null);
  if (!t) return;
  const fresh = Date.now() - (bornAt.get(tabId) || 0) < 3e3;
  if (isKittyTab(t)) { if (fresh) await giveBack(windowId, tabId); return; } // 助手组里刚冒出来就抢到前台的（网页弹出的），切回去；用户自己点进助手的页不管
  if (await openedByKitty(t)) { popupTabs.add(tabId); setTimeout(() => popupTabs.delete(tabId), 5e3); await giveBack(windowId, tabId); return; }
  lastUserTab.set(windowId, tabId);
});
async function seedUserTabs() {
  await groupsReady;
  const act = await chrome.tabs.query({ active: true, windowType: 'normal' }).catch(() => []);
  for (const t of act) { if (!curActive.has(t.windowId)) curActive.set(t.windowId, t.id); if (!isKittyTab(t) && !lastUserTab.has(t.windowId)) lastUserTab.set(t.windowId, t.id); }
}
seedUserTabs();
chrome.tabs.onCreated.addListener(async (tab) => {
  if (tab.openerTabId == null) return;
  await groupsReady;
  const opener = await chrome.tabs.get(tab.openerTabId).catch(() => null);
  if (!isKittyTab(opener)) return;
  popupTabs.add(tab.id); setTimeout(() => popupTabs.delete(tab.id), 5e3);
  try {
    let t = tab;
    if (t.windowId !== opener.windowId) t = (await chrome.tabs.move(t.id, { windowId: opener.windowId, index: -1 }))[0] || t; // 弹出的小窗收回来
    await chrome.tabs.group({ tabIds: [t.id], groupId: opener.groupId }).catch(() => {});
    const now = await chrome.tabs.get(t.id).catch(() => t);
    // 助手的页弹出来的页算助手开的：登记后才能被操作（手拖进同组的不算）
    if (now.groupId === opener.groupId) { ownedTabs.set(t.id, opener.groupId); await saveGroups().catch(() => {}); }
    if (now.active) await giveBack(opener.windowId, t.id);
  } catch { /* 标签页可能已经关了 */ }
});

// 等标签页加载完（status=complete），最多 timeout 毫秒
// 事件 + 轮询双保险：新开的标签页可能在我们挂上监听之前就加载完了，只靠 onUpdated 会漏掉
function waitLoad(tabId, timeout = 30e3) {
  return new Promise((resolve) => {
    let finished = false;
    const end = (v) => { if (finished) return; finished = true; clearTimeout(timer); clearInterval(poll); chrome.tabs.onUpdated.removeListener(fn); resolve(v); };
    const timer = setTimeout(() => end(false), timeout);
    function fn(id, info) { if (id === tabId && info.status === 'complete') end(true); }
    chrome.tabs.onUpdated.addListener(fn);
    const check = () => ownedTab(tabId).then((t) => { if (t.status === 'complete') end(true); }).catch(() => end(false));
    const poll = setInterval(check, 250);
    check();
  });
}
function checkUrl(url) {
  let u;
  try { u = new URL(url); } catch { return { error: '网址格式不对' }; }
  if (!/^https?:$/.test(u.protocol)) return { error: '只允许 http/https' };
  return { href: u.href };
}

// ---------- 页面动作（注入 content.js） ----------
const PAGE_OPS = ['read_page', 'inspect', 'query', 'click', 'hover', 'type', 'press_key', 'select_option', 'scroll', 'wait_for'];

async function runInPage(name, args, remote) {
  const tab = await resolveTab(args, remote);
  try {
    // 页面动作的代码直接从这里注入（kittyPageMain，见文件末尾），不再依赖插件目录里的 content.js 文件：
    // 2026-12-17 远程日志里读页面/点击/输入全部报「Could not load file: 'content.js'」，就是装的插件缺这个文件
    await chrome.scripting.executeScript({ target: { tabId: tab.id }, func: kittyPageMain });
    await ownedTab(tab.id);
    const [res] = await chrome.scripting.executeScript({
      target: { tabId: tab.id },
      func: (n, a) => window.__kitty.run(n, a),
      args: [name, args || {}],
    });
    const out = res && res.result ? res.result : { ok: false, error: '页面没有返回结果' };
    out.tab_id = tab.id;
    // 点击/回车之后页面可能在跳转：稍等一下，跳转中就等它加载完（最多 15 秒）
    if (out.ok && (name === 'click' || name === 'press_key' || (name === 'type' && args.submit)) && args.wait !== false) {
      await sleep(400);
      const t = await ownedTab(tab.id);
      if (t.status === 'loading') out.loaded = await waitLoad(tab.id, 15e3);
      out.url_after = publicUrl((await ownedTab(tab.id)).url);
    }
    await ownedTab(tab.id);
    return out;
  } catch (e) {
    const msg = String((e && e.message) || e);
    if (/Cannot access|permission|host|chrome:\/\/|cannot be scripted/i.test(msg)) {
      return { ok: false, needPermission: true, tab_id: tab.id, error: remote
        ? '这台电脑的插件没有网页权限（或者是 chrome:// 之类不允许操作的页面）。需要这台电脑装 0.2.2 插件，或在 chrome://extensions 里把「网站访问权限」改成「在所有网站上」'
        : '没有权限操作这个页面（插件缺网页权限，或是 chrome:// 和应用商店这类本来就不允许的页面）' };
    }
    return { ok: false, tab_id: tab.id, error: msg === noWorkTab ? msg : '页面操作失败' };
  }
}

// 截图、拖拽和缩略图发出前都先确认页面可以安全操作（见 kittyPageMain 的 safeSurface）
async function checkSurface(id) {
  await ownedTab(id);
  const [check] = await chrome.scripting.executeScript({ target: { tabId: id }, func: () => window.__kitty?.safeSurface() });
  if (check?.result !== true) throw new Error('已隐藏');
  await ownedTab(id);
}
async function screenshot(args, remote) {
  const tab = await resolveTab(args, remote);
  try {
    await chrome.scripting.executeScript({ target: { tabId: tab.id }, func: kittyPageMain });
    await checkSurface(tab.id);
    await cdpAttach(tab.id);
    // 给了 ref 就只截那个元素（先滚到屏幕中间，原分辨率 PNG）——小格子、图形题、验证码这类细节整屏缩下去会糊
    if (args.ref != null && args.ref !== '') {
      if (!/^\d+$/.test(args.ref)) return { ok: false, error: '元素编号不正确' };
      const [res] = await chrome.scripting.executeScript({
        target: { tabId: tab.id },
        func: async (r) => {
          const el = document.querySelector(`[data-kitty-ref="${String(r).replace(/["\\]/g, '')}"]`);
          if (!el) return null;
          el.scrollIntoView({ block: 'center', inline: 'center' });
          await new Promise((ok) => setTimeout(ok, 250));
          const b = el.getBoundingClientRect();
          return { x: b.left, y: b.top, w: b.width, h: b.height };
        },
        args: [String(args.ref)],
      });
      const box = res && res.result;
      if (!box) return { ok: false, tab_id: tab.id, error: '没找到这个元素，先 read_page 看看编号（截图的 ref 要用最新的编号）' };
      if (box.w < 2 || box.h < 2) return { ok: false, tab_id: tab.id, error: '这个元素不在屏幕里，截不到' };
      const pad = 8;
      const clip = { x: Math.max(0, box.x - pad), y: Math.max(0, box.y - pad), width: box.w + pad * 2, height: box.h + pad * 2, scale: 1 };
      await checkSurface(tab.id);
      const r = await cdp(tab.id, 'Page.captureScreenshot', { format: 'png', clip, captureBeyondViewport: false });
      const g = await imgGeometry('data:image/png;base64,' + r.data, clip.width);
      return { ok: true, tab_id: tab.id, media_type: 'image/png', data: r.data, cropped: true,
        geometry: g && { crop_css: { x: Math.round(clip.x), y: Math.round(clip.y), w: Math.round(clip.width), h: Math.round(clip.height) }, image_px: g.image_px, css_per_px: g.css_per_px } };
    }
    const q = Math.min(Math.max(Number(args.quality) || 60, 20), 90);
    await checkSurface(tab.id);
    const r = await cdp(tab.id, 'Page.captureScreenshot', { format: 'jpeg', quality: q });
    await checkSurface(tab.id);
    // 带上坐标换算：图上量到的像素 × css_per_px = 网页坐标（拖拽 from_x/to_x 用）
    let geometry;
    try {
      const [vr] = await chrome.scripting.executeScript({ target: { tabId: tab.id }, func: () => ({ vw: innerWidth, vh: innerHeight }) });
      const v = vr && vr.result;
      const g = v && await imgGeometry('data:image/jpeg;base64,' + r.data, v.vw);
      if (g) geometry = { viewport_css: { w: v.vw, h: v.vh }, image_px: g.image_px, css_per_px: g.css_per_px };
    } catch { geometry = undefined; }
    return { ok: true, tab_id: tab.id, media_type: 'image/jpeg', data: r.data, geometry };
  } catch (e) {
    const msg = String((e && e.message) || e);
    const hidden = { ok: false, tab_id: tab.id, error: `这页是 ${BRAND.app} 的保险柜面板，不截图` };
    // 只有保险柜面板/填密钥卡片不截图
    if (msg === '已隐藏') return hidden;
    // 调试接口用不了（比如用户刚点了「取消」、或者 chrome:// 页面）：只有这页本来就在前台时才退回普通截图，绝不切她的页
    if (tab.active) {
      try {
        await chrome.scripting.executeScript({ target: { tabId: tab.id }, func: kittyPageMain });
        await checkSurface(tab.id);
        const w = await chrome.windows.get(tab.windowId);
        if (w.state !== 'minimized') {
          const dataUrl = await chrome.tabs.captureVisibleTab(tab.windowId, { format: 'jpeg', quality: 60 });
          await checkSurface(tab.id);
          return { ok: true, tab_id: tab.id, media_type: 'image/jpeg', data: dataUrl.split(',')[1] };
        }
      } catch (again) { if (String((again && again.message) || again) === '已隐藏') return hidden; /* 落到下面报错 */ }
    }
    return { ok: false, needPermission: /Cannot access|cannot attach|chrome:\/\//i.test(msg), tab_id: tab.id, error: '截图失败（' + msg + '）。要看内容可以先用 read_page' };
  }
}

// 打开网址：在用户当前窗口里后台新开标签页、进「助手」组（0.2.8：不切过去、不建新窗口），等加载完（最多 30 秒）
// 先建空白页，成功分组并核验后才导航：助手开的页不会漏在组外
// new_tab=false 时在目标标签页（tab_id / 工作标签页）里跳转，也不切换；没有工作页就直接失败
async function openUrl(args, remote) {
  const c = checkUrl(args.url);
  if (c.error) return { ok: false, error: c.error };
  const newTab = args.new_tab !== false;
  let tab;
  if (newTab) {
    const win = await userWindow();
    await seedUserTabs();
    const blank = await chrome.tabs.create({ windowId: win.id, url: 'about:blank', active: false });
    if (await addToKittyGroup(blank, args.group_color) == null) {
      const t = await chrome.tabs.get(blank.id).catch(() => null);
      if (t && !t.active && t.windowId === win.id && t.url === 'about:blank' && !t.pendingUrl && t.groupId === -1) await chrome.tabs.remove(t.id).catch(() => {});
      return { ok: false, error: `未能加入${BRAND.ai}组，已停止` };
    }
    tab = await ownedTab(blank.id);
  } else tab = await resolveTab(args, remote);
  await chrome.tabs.update(tab.id, { url: c.href });
  workTabs[channel(remote)] = tab.id;
  const loaded = args.wait === false ? null : await waitLoad(tab.id, 30e3);
  const t = await ownedTab(tab.id);
  return { ok: true, tab_id: tab.id, new_tab: newTab, url: publicUrl(t.pendingUrl || t.url || c.href), title: t.title || '', loaded, note: (loaded === false ? '30 秒内没加载完，可以 read_page 看看' : '页面已加载') + (newTab ? `（在后台标签页里，${BRAND.user}的页面没动）` : '') };
}

async function historyNav(kind, args, remote) {
  const tab = await resolveTab(args, remote);
  try {
    // 后退/前进优先在页面里调 history.back()：脚本点出来的跳转没有“用户手势”，Chrome 会把前一页标成可跳过，
    // 用 chrome.tabs.goBack 会直接越过它（退到更早的页或报没有上一页）；没有网页权限时才退回用 tabs API
    let viaPage = false;
    if (kind !== 'reload') {
      try {
        await chrome.scripting.executeScript({ target: { tabId: tab.id }, func: (k) => { if (k === 'back') history.back(); else history.forward(); }, args: [kind] });
        viaPage = true;
      } catch { await ownedTab(tab.id); viaPage = false; }
    }
    if (viaPage) { /* 已在页面里发起 */ }
    else if (kind === 'back') await chrome.tabs.goBack(tab.id);
    else if (kind === 'forward') await chrome.tabs.goForward(tab.id);
    else await chrome.tabs.reload(tab.id);
  } catch (e) { return { ok: false, tab_id: tab.id, error: (kind === 'back' ? '没有上一页' : kind === 'forward' ? '没有下一页' : '刷新失败') + '：' + ((e && e.message) || e) }; }
  // 等网址变化（或开始加载），再等加载完；网址一直没变说明没有可退的页
  const before = tab.url;
  for (let i = 0; i < 20; i++) {
    await sleep(150);
    const t = await ownedTab(tab.id);
    if (t.url !== before || t.status === 'loading') break;
  }
  const loaded = await waitLoad(tab.id, 20e3);
  const t = await ownedTab(tab.id);
  if (kind !== 'reload' && t.url === before) return { ok: false, tab_id: t.id, error: kind === 'back' ? '没有退回去（可能没有上一页）' : '没有前进（可能没有下一页）' };
  return { ok: true, tab_id: t.id, url: publicUrl(t.url), title: t.title, loaded };
}

// ---------- 拖拽（12-26 加，0.3.0 改成不切页） ----------
// 用 chrome.debugger 发真实鼠标事件（isTrusted=true），滑块、拼图、拖动排序这类只认真实鼠标的控件才拖得动。
// 和截图共用调试连接（cdpAttach，开焦点模拟），后台标签页也能拖，不切用户的页。
// 起点：ref（元素中心，或 from_x/from_y 相对元素左上角偏移）或 from_x/from_y（网页坐标，CSS 像素）；
// 终点：to_x/to_y，或 dx/dy；或 path = [[x,y],...] 一串点按顺序画过去（轨迹验证），给了 ref 时点相对元素左上角
async function imgGeometry(dataUrl, cssWidth) {
  try {
    const bmp = await createImageBitmap(await (await fetch(dataUrl)).blob());
    return { image_px: { w: bmp.width, h: bmp.height }, css_per_px: Math.round(cssWidth / bmp.width * 1000) / 1000 };
  } catch { return null; }
}
async function elementBox(tabId, r) {
  await chrome.scripting.executeScript({ target: { tabId }, func: kittyPageMain });
  const [res] = await chrome.scripting.executeScript({
    target: { tabId },
    func: async (ref) => {
      const el = document.querySelector(`[data-kitty-ref="${String(ref).replace(/["\\]/g, '')}"]`);
      if (!el) return null;
      const b0 = el.getBoundingClientRect();
      if (b0.top < 0 || b0.bottom > innerHeight || b0.left < 0 || b0.right > innerWidth) { el.scrollIntoView({ block: 'center', inline: 'center' }); await new Promise((ok) => setTimeout(ok, 250)); }
      const b = el.getBoundingClientRect();
      return { x: b.left, y: b.top, w: b.width, h: b.height };
    },
    args: [String(r)],
  });
  return res && res.result;
}
async function drag(args, remote) {
  const tab = await resolveTab(args, remote);
  await chrome.scripting.executeScript({ target: { tabId: tab.id }, func: kittyPageMain });
  await checkSurface(tab.id);
  let fx = Number(args.from_x), fy = Number(args.from_y);
  let box = null;
  if (args.ref != null && args.ref !== '') {
    box = await elementBox(tab.id, args.ref);
    if (!box) return { ok: false, tab_id: tab.id, error: '没找到这个元素，先 read_page 看看编号' };
  }
  let path = Array.isArray(args.path) ? args.path.map((p) => (Array.isArray(p) ? [Number(p[0]), Number(p[1])] : [Number(p && p.x), Number(p && p.y)])).filter((p) => Number.isFinite(p[0]) && Number.isFinite(p[1])) : null;
  if (path && path.length >= 2) {
    if (box) path = path.map(([x, y]) => [box.x + x, box.y + y]);
    [fx, fy] = path[0];
  } else {
    path = null;
    if (box) { fx = box.x + (Number.isFinite(fx) ? fx : box.w / 2); fy = box.y + (Number.isFinite(fy) ? fy : box.h / 2); }
  }
  if (!Number.isFinite(fx) || !Number.isFinite(fy)) return { ok: false, tab_id: tab.id, error: '要给起点：ref，或 from_x/from_y，或 path' };
  let tx = Number(args.to_x), ty = Number(args.to_y);
  if (!Number.isFinite(tx)) tx = fx + (Number(args.dx) || 0);
  if (!Number.isFinite(ty)) ty = fy + (Number(args.dy) || 0);
  const steps = Math.min(Math.max(Number(args.steps) || (path ? 60 : 25), 2), 240);
  const dur = Math.min(Math.max(Number(args.duration_ms) || 900, 100), 8000);
  const jitter = args.jitter === false ? 0 : 1.5;
  try { await cdpAttach(tab.id); }
  catch (e) { return { ok: false, tab_id: tab.id, error: `拖拽要用调试权限，附加失败（可能开着开发者工具，或${BRAND.user}点了取消）：` + ((e && e.message) || e) }; }
  // 每个坐标事件发出前都确认页面仍可安全操作
  const send = async (type, x, y, extra) => {
    await checkSurface(tab.id);
    return cdp(tab.id, 'Input.dispatchMouseEvent', { type, x: Math.round(x * 10) / 10, y: Math.round(y * 10) / 10, button: 'left', buttons: type === 'mouseReleased' ? 0 : 1, clickCount: 1, ...(extra || {}) });
  };
  try {
    await checkSurface(tab.id);
    await cdp(tab.id, 'Input.dispatchMouseEvent', { type: 'mouseMoved', x: fx - 3, y: fy + 2, button: 'none', buttons: 0 });
    await sleep(80);
    await send('mousePressed', fx, fy);
    await sleep(120 + Math.random() * 80);
    if (path) {
      const total = path.slice(1).reduce((n, p, i) => n + Math.hypot(p[0] - path[i][0], p[1] - path[i][1]), 0) || 1;
      for (let k = 1; k < path.length; k++) {
        const [ax, ay] = path[k - 1], [bx, by] = path[k];
        const seg = Math.hypot(bx - ax, by - ay);
        const n = Math.max(2, Math.round(steps * seg / total) + 1);
        for (let i = 1; i <= n; i++) {
          const t = i / n, j = i < n ? (Math.random() - 0.5) * jitter : 0;
          await send('mouseMoved', ax + (bx - ax) * t + j, ay + (by - ay) * t + j);
          await sleep(dur * (seg / total) / n * (0.7 + Math.random() * 0.6));
        }
      }
      [tx, ty] = path[path.length - 1];
    } else {
      const ease = (t) => 1 - Math.pow(1 - t, 3); // 先快后慢
      for (let i = 1; i <= steps; i++) {
        const t = ease(i / steps);
        const jy = i < steps ? (Math.random() - 0.5) * 2 * jitter : 0;
        await send('mouseMoved', fx + (tx - fx) * t, fy + (ty - fy) * t + jy);
        await sleep(dur / steps * (0.7 + Math.random() * 0.6));
      }
      await send('mouseMoved', tx, ty);
    }
    await sleep(150 + Math.random() * 100);
    await send('mouseReleased', tx, ty);
  } catch (e) {
    return { ok: false, tab_id: tab.id, error: '拖拽中出错：' + ((e && e.message) || e) };
  }
  await sleep(500);
  const t = await ownedTab(tab.id);
  return { ok: true, tab_id: tab.id, from: [Math.round(fx), Math.round(fy)], to: [Math.round(tx), Math.round(ty)], url_after: publicUrl(t.url) };
}

// 通用入口：本地（侧边栏网页经壳转来）和远程（服务器经 WebSocket 转来）都走这里
async function runAction(action, args, remote) {
  try { return await dispatchAction(action, args || {}, remote); }
  catch (e) { return { ok: false, error: [noWorkTab, '已隐藏'].includes(e.message) ? e.message : '浏览器操作失败' }; }
}
async function dispatchAction(action, args, remote) {
  if (PAGE_OPS.includes(action)) return runInPage(action, args, remote);
  switch (action) {
    case 'open_url': return openUrl(args, remote);
    case 'navigate': return openUrl({ ...args, new_tab: false }, remote);
    case 'screenshot': return screenshot(args, remote);
    case 'drag': return drag(args, remote);
    case 'list_tabs': {
      const tabs = await kittyTabs();
      const cur = tabs.find((t) => t.id === workTabs[channel(remote)]);
      return { ok: true, current_tab_id: cur ? cur.id : null, tabs: tabs.map(tabInfo) };
    }
    case 'switch_tab': {
      // 0.2.8：不切用户的标签页、不拉窗口，只把它设成之后默认操作的标签页（后台也能读、点、截图）
      const t = await resolveTab(args, remote);
      workTabs[channel(remote)] = t.id;
      return { ok: true, ...tabInfo(t), note: `已设为默认操作的标签页（没有切换${BRAND.user}的屏幕）` };
    }
    case 'close_tab': {
      if (args.tab_id == null || args.tab_id === '') return { ok: false, error: '关标签页必须写明 tab_id' };
      const t = await resolveTab(args, remote);
      await cdpDetach(t.id);
      await ownedTab(t.id); // 等待调试器脱离时，标签页可能已被移出助手组。
      await chrome.tabs.remove(t.id);
      await forgetTab(t.id);
      return { ok: true, closed: t.id };
    }
    case 'go_back': return historyNav('back', args, remote);
    case 'go_forward': return historyNav('forward', args, remote);
    case 'reload': return historyNav('reload', args, remote);
    case 'wait_for_load': {
      const t = await resolveTab(args, remote);
      const loaded = await waitLoad(t.id, Math.min(Number(args.timeout_ms) || 15e3, 60e3));
      await ownedTab(t.id);
      return { ok: true, tab_id: t.id, loaded };
    }
    case 'wait': {
      const ms = Math.min(Math.max(Number(args.ms) || 1000, 0), 30e3);
      await sleep(ms);
      return { ok: true, waited_ms: ms };
    }
    case 'thumbnail': {
      // 步骤卡片的小图：调试接口已挂着就后台截；没挂着时只截已经在前台的页。截不了就算了，不切换
      try {
        const t = await resolveTab(args, remote);
        await chrome.scripting.executeScript({ target: { tabId: t.id }, func: kittyPageMain });
        await checkSurface(t.id);
        if (dbg.has(t.id)) {
          const r = await cdp(t.id, 'Page.captureScreenshot', { format: 'jpeg', quality: 45 });
          return { ok: true, tab_id: t.id, media_type: 'image/jpeg', data: r.data };
        }
        if (!t.active) return { ok: false, error: '标签页不在前台' };
        const w = await chrome.windows.get(t.windowId);
        if (w.state === 'minimized') return { ok: false, error: '窗口最小化了' };
        const dataUrl = await chrome.tabs.captureVisibleTab(t.windowId, { format: 'jpeg', quality: 45 });
        await checkSurface(t.id);
        return { ok: true, tab_id: t.id, media_type: 'image/jpeg', data: dataUrl.split(',')[1] };
      } catch (e) { return { ok: false, error: e.message === '已隐藏' ? '已隐藏' : String((e && e.message) || e) }; }
    }
    case 'tab_state': {
      const mine = await kittyTabs();
      const active = mine.find((t) => t.active && (args.window_id == null || t.windowId === args.window_id));
      return { ok: true, active: active ? tabInfo(active) : null, kitty_tab_ids: mine.map((t) => t.id) };
    }
    case 'permission_status': {
      const granted = await chrome.permissions.contains({ origins: ['<all_urls>'] });
      return { ok: true, all_sites: granted };
    }
    default: return { ok: false, error: '插件不认识这个动作：' + action };
  }
}
const ACTIONS = [...PAGE_OPS, 'open_url', 'navigate', 'screenshot', 'drag', 'thumbnail', 'tab_state', 'list_tabs', 'switch_tab', 'close_tab', 'go_back', 'go_forward', 'reload', 'wait_for_load', 'wait', 'permission_status'];

// ---------- 侧边栏壳发来的消息 ----------
chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
  if (sender.id !== chrome.runtime.id || !msg) return false;
  if (msg.type === 'kitty-action') {
    runAction(msg.action, msg.args, false)
      .then(sendResponse).catch((e) => sendResponse({ ok: false, error: String((e && e.message) || e) }));
    return true;
  }
  if (msg.type === 'kitty-capabilities') { sendResponse({ version: SHELL_VERSION, actions: ACTIONS }); return false; }
  if (msg.type === 'kitty-remote-refresh') { reconnectRemote(); sendResponse({ ok: true }); return false; }
  if (msg.type === 'kitty-remote-status') { sendResponse(remoteStatus()); return false; }
  return false;
});

// ---------- 远程模式 ----------
let ws = null;
let heartbeat = null;
let retryDelay = 2000;
let lastError = '';
let connectedName = '';

function remoteStatus() {
  return { connected: !!(ws && ws.readyState === WebSocket.OPEN && connectedName), name: connectedName, error: lastError };
}
function badge(on) {
  chrome.action.setBadgeText({ text: on ? '远' : '' }).catch(() => {});
  chrome.action.setBadgeBackgroundColor({ color: '#c0504d' }).catch(() => {});
}

async function ensureRemote() {
  const s = await chrome.storage.local.get(['server', 'remoteEnabled', 'deviceToken']);
  if (!s.remoteEnabled || !s.server || !s.deviceToken) { closeRemote(); return; }
  if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) return;
  refreshBrand(s.server); // 侧边栏没开过时也拿到 AI 名字（标签页组名）
  const wsUrl = s.server.replace(/^http/, 'ws') + '/ws/device';
  try { ws = new WebSocket(wsUrl); } catch (e) { lastError = String(e.message || e); scheduleRetry(); return; }
  const sock = ws;
  sock.onopen = () => {
    sock.send(JSON.stringify({ type: 'hello', token: s.deviceToken, version: SHELL_VERSION }));
    clearInterval(heartbeat);
    heartbeat = setInterval(() => { if (sock.readyState === WebSocket.OPEN) sock.send(JSON.stringify({ type: 'ping' })); }, 20e3);
  };
  sock.onmessage = async (ev) => {
    let msg; try { msg = JSON.parse(ev.data); } catch { return; }
    if (msg.type === 'welcome') { connectedName = msg.name; lastError = ''; retryDelay = 2000; badge(true); return; }
    if (msg.type !== 'cmd') return;
    let result;
    try { result = await runAction(msg.tool, msg.args || {}, true); }
    catch (e) { result = { ok: false, error: String((e && e.message) || e) }; }
    if (sock.readyState === WebSocket.OPEN) sock.send(JSON.stringify({ type: 'result', id: msg.id, result }));
  };
  sock.onclose = (ev) => {
    clearInterval(heartbeat); badge(false); connectedName = '';
    if (ws === sock) ws = null;
    lastError = ev.reason || ('连接断开 ' + ev.code);
    if (ev.code === 4003) { chrome.storage.local.set({ remoteEnabled: false }); return; } // token 被吊销：不再重连
    scheduleRetry();
  };
  sock.onerror = () => {};
}
function scheduleRetry() {
  setTimeout(ensureRemote, retryDelay);
  retryDelay = Math.min(retryDelay * 2, 60e3);
}
function closeRemote() {
  clearInterval(heartbeat); badge(false); connectedName = '';
  if (ws) { const s = ws; ws = null; s.onclose = null; s.close(); }
}
function reconnectRemote() { closeRemote(); retryDelay = 2000; ensureRemote(); }

chrome.alarms.create('kitty-keepalive', { periodInMinutes: 1 });
chrome.alarms.onAlarm.addListener((a) => { if (a.name === 'kitty-keepalive') ensureRemote(); });
ensureRemote();

// ---------- 页面里的通用基础动作（注入到目标标签页执行，函数必须自包含，不能引用外面的变量） ----------
// 动作：read_page / inspect / query / click / type / press_key / select_option / scroll / wait_for / hover
// 可交互元素会被标上 data-kitty-ref 编号，模型用编号来点击/输入，比选择器稳。
// 页面动作由 Kitty 下发的网页逻辑和远程桥接调用。
function kittyPageMain() {
  'use strict';
  const VERSION = 8; // 0.3.3：不再隐藏密码/卡号/验证码框，不再拒绝截图
  if (window.__kitty && window.__kitty.v === VERSION) return; // 同版本重复注入时直接复用

  let nextRef = (window.__kitty && window.__kitty.nextRef) || 1;
  const INTERACTIVE = 'a[href], button, input:not([type=hidden]), textarea, select, summary, [role=button], [role=link], [role=checkbox], [role=tab], [role=menuitem], [role=option], [contenteditable=""], [contenteditable=true], [onclick]';

  function visible(el) {
    const r = el.getBoundingClientRect();
    if (r.width < 2 || r.height < 2) return false;
    const st = getComputedStyle(el);
    return st.visibility !== 'hidden' && st.display !== 'none' && st.opacity !== '0';
  }
  function inViewport(el) {
    const r = el.getBoundingClientRect();
    return r.bottom > 0 && r.right > 0 && r.top < innerHeight && r.left < innerWidth;
  }
  const HIDDEN = '已隐藏';
  const PROTECTED = '.secret-card, #vault-panel, #vault-open';
  const FIELD = 'input, textarea, select, [contenteditable], [role=textbox], [role=combobox], [role=spinbutton]';
  // 0.3.3（2026-12-29 用户要求）：密码、卡号、验证码这类输入框照常读、填、截图，不再隐藏
  const protectedEl = (el) => !!el?.closest?.(PROTECTED);
  function fieldOf(el) {
    return el?.closest?.(FIELD) || (/^(INPUT|TEXTAREA|SELECT)$/.test(el?.tagName) || el?.isContentEditable ? el : null);
  }
  // 不碰 value、defaultValue、文本框内容或可编辑区 textContent。只看控件元信息和标签的静态文字。
  function privateField() { return false; }

  function staticLabel(el) {
    if (fieldOf(el) || protectedEl(el)) return '';
    return Array.from(el.childNodes || [], (n) => n.nodeType === 3 ? n.nodeValue : n.nodeType === 1 ? staticLabel(n) : '').join(' ');
  }
  function safeSurface() {
    // 只有 Kitty 自己的保险柜面板/填密钥卡片不截图；其它页面（含 iframe、密码框）照常截图和拖拽
    return !document.querySelector(PROTECTED);
  }
  function publicLink(raw) {
    try { const u = new URL(raw); return /^https?:$/.test(u.protocol) ? u.href : ''; } catch { return ''; }
  }
  // 不能先读祖先 innerText 再替换：textarea、选项、contenteditable 也可能在里面。
  function pageText(el) {
    if (!el) return '';
    if (protectedEl(el) || privateField(el)) return HIDDEN;
    if (fieldOf(el) || /^(SCRIPT|STYLE|TEMPLATE|NOSCRIPT)$/.test(el.tagName)) return '';
    if (!el.querySelector?.(FIELD + ', ' + PROTECTED)) return el.innerText || '';
    const parts = [];
    for (const n of el.childNodes || []) {
      if (n.nodeType === 3) parts.push(n.nodeValue);
      if (n.nodeType !== 1) continue;
      const st = getComputedStyle(n);
      if (st.visibility === 'hidden' || st.display === 'none') continue;
      const block = !st.display.startsWith('inline');
      if (block) parts.push('\n');
      parts.push(pageText(n));
      if (block) parts.push('\n');
    }
    return parts.join('');
  }
  function label(el) {
    if (privateField(el) || protectedEl(el)) return HIDDEN;
    const button = el.tagName === 'INPUT' && /^(submit|button|reset)$/.test(el.type);
    const t = (el.getAttribute('aria-label') || (button && el.getAttribute('value')) || pageText(el) || el.placeholder || el.title || el.alt || el.name || '').trim();
    return t.replace(/\s+/g, ' ').slice(0, 80);
  }
  function kind(el) {
    const tag = el.tagName.toLowerCase();
    if (tag === 'a') return '链接';
    if (tag === 'button' || el.getAttribute('role') === 'button') return '按钮';
    if (tag === 'input') return '输入框(' + (el.type || 'text') + ')';
    if (tag === 'textarea') return '文本框';
    if (tag === 'select') return '下拉框';
    if (el.isContentEditable) return '可编辑区';
    return el.getAttribute('role') || tag;
  }
  // 编号 → 当时的样子（种类 + 文字）。网页重画（React 之类换题、刷新列表）以后旧元素没了，编号跟着丢；
  // 这时按当时的种类和文字在现在的页面里找回来（2026-12-17 答题时「点击」偶尔报没找到这个元素，就是这个）
  const refInfo = new Map();
  function ref(el) {
    if (!/^\d+$/.test(el.dataset.kittyRef)) el.dataset.kittyRef = String(nextRef++);
    refInfo.set(el.dataset.kittyRef, { kind: kind(el), label: label(el) });
    return el.dataset.kittyRef;
  }
  // 看起来能点的元素：标准的按钮/链接，加上手势是小手的 div/span（很多网页用 div 做按钮）
  function clickables() {
    const std = [...document.querySelectorAll(INTERACTIVE + ', label, option')];
    const extra = [...document.querySelectorAll('div, span, li, p, img, svg')].filter((el) => {
      try { return getComputedStyle(el).cursor === 'pointer' && !(el.parentElement && getComputedStyle(el.parentElement).cursor === 'pointer'); } catch { return false; }
    });
    return [...new Set(std.concat(extra))].filter(visible);
  }
  function describe(el) {
    if (privateField(el) || protectedEl(el)) return `[${ref(el)}] ${kind(el)} 「${HIDDEN}」`;
    const extra = el.tagName === 'A' ? ' → ' + publicLink(el.href).slice(0, 150) : '';
    const state = [];
    if (el.disabled) state.push('不可用');
    if (el.type === 'checkbox' || el.type === 'radio') state.push(el.checked ? '已选' : '未选');
    if (el.tagName === 'SELECT') state.push('当前：' + label(el.options[el.selectedIndex] || el));
    return `[${ref(el)}] ${kind(el)} 「${label(el)}」${extra}${state.length ? '（' + state.join('，') + '）' : ''}${inViewport(el) ? '' : '（需滚动）'}`;
  }

  function readPage({ max_chars = 6000, only_viewport = false, max_elements = 200 } = {}) {
    const full = pageText(document.body);
    const text = full.replace(/\n{3,}/g, '\n\n').slice(0, Math.min(Number(max_chars) || 6000, 20000));
    const els = [...document.querySelectorAll(INTERACTIVE)]
      .filter(visible).filter((el) => !only_viewport || inViewport(el)).slice(0, Math.min(Number(max_elements) || 200, 500));
    return {
      ok: true,
      url: publicLink(location.href),
      title: document.title,
      text,
      text_truncated: full.length > text.length,
      elements: els.map(describe).join('\n'),
      scroll: { y: Math.round(scrollY), page_height: document.documentElement.scrollHeight, viewport: innerHeight },
    };
  }

  function byText(t, kindWanted) {
    t = String(t).trim().replace(/\s+/g, ' ');
    if (!t) return null;
    const cands = clickables().filter((el) => !kindWanted || kind(el) === kindWanted);
    const exact = cands.filter((el) => label(el) === t);
    if (exact.length) return exact[0];
    // 包含这段文字的，挑文字最短的（最贴近的那个，不要整块大容器）
    const part = cands.filter((el) => label(el).includes(t)).sort((a, b) => label(a).length - label(b).length);
    return part[0] || null;
  }
  function find({ ref: r, selector, text }) {
    if (r != null && r !== '') {
      const key = String(r);
      if (!/^\d+$/.test(key)) return null;
      const el = document.querySelector(`[data-kitty-ref="${key}"]`);
      if (el) return el;
      // 编号失效：按当时的种类和文字找回来，找回后沿用原编号
      const info = refInfo.get(key);
      if (info && info.label && info.label !== HIDDEN) {
        const again = byText(info.label, info.kind) || byText(info.label);
        if (again) { if (!again.dataset.kittyRef) again.dataset.kittyRef = key; return again; }
      }
      return text ? byText(text) : null;
    }
    if (selector) { try { return document.querySelector(selector); } catch { return null; } }
    if (text) return byText(text);
    return null;
  }

  const hiddenResult = () => ({ ok: false, sensitive: true, error: HIDDEN, label: HIDDEN, desc: HIDDEN });
  function blocked(el) {
    return protectedEl(el) || privateField(el) || protectedEl(el?.control) || protectedEl(el?.form) ||
      !!el?.querySelector?.(PROTECTED) || !!el?.form?.querySelector?.(PROTECTED);
  }
  // 预检只返回定位和元素类型，后续操作继续使用同一个 ref。
  function inspect(args) {
    const el = find(args);
    if (!el) return { ok: false, error: '没找到这个元素，先 read_page 看看编号' };
    if (blocked(el)) return hiddenResult();
    const lab = label(el);
    return { ok: true, ref: ref(el), desc: `${kind(el)}「${lab}」`, label: lab, input_type: el.tagName === 'INPUT' ? (el.type || 'text') : el.tagName.toLowerCase(),
      autocomplete: el.autocomplete || el.getAttribute('autocomplete') || '', url: publicLink(location.href) };
  }

  // 按 CSS 选择器批量取元素（取数据用）：返回编号、文字、指定属性
  function query({ selector, attrs = ['href'], limit = 50 } = {}) {
    if (!selector) return { ok: false, error: '缺少 selector' };
    let list;
    try { list = [...document.querySelectorAll(selector)]; } catch { return { ok: false, error: '选择器不对' }; }
    const items = list.slice(0, Math.min(Number(limit) || 50, 300)).map((el) => {
      const hidden = privateField(el) || protectedEl(el);
      const o = { ref: ref(el), tag: el.tagName.toLowerCase(), text: hidden ? HIDDEN : pageText(el).trim().replace(/\s+/g, ' ').slice(0, 300), visible: visible(el) };
      for (const a of [].concat(attrs || [])) {
        if (typeof a !== 'string' || !/^[a-z][\w:-]*$/i.test(a) || a in o) continue;
        if (hidden) { o[a] = HIDDEN; continue; }
        if (!/^(href|src|alt|title|name|id|class|role|aria-label|type)$/i.test(a)) continue;
        const v = /^(href|src)$/i.test(a) ? publicLink(el[a.toLowerCase()]) : el.getAttribute(a);
        if (v != null) o[a] = String(v).slice(0, 300);
      }
      return o;
    });
    return { ok: true, count: list.length, items };
  }

  function click(args) {
    const el = find(args);
    if (!el) return { ok: false, error: '没找到要点击的元素' };
    if (blocked(el)) return hiddenResult();
    el.scrollIntoView({ block: 'center' });
    const link = el.closest?.('a[href]');
    const target = link?.target || el.formTarget || el.form?.target || document.querySelector('base[target]')?.target;
    if (target && !/^_(self|top|parent)$/i.test(target)) return { ok: false, error: '链接可能另开前台页，请用 open_url 后台打开' };
    el.click();
    return { ok: true, clicked: `${kind(el)}「${label(el)}」`, url: publicLink(location.href) };
  }

  function hover(args) {
    const el = find(args);
    if (!el) return { ok: false, error: '没找到元素' };
    if (blocked(el)) return hiddenResult();
    el.scrollIntoView({ block: 'center' });
    for (const t of ['pointerover', 'pointerenter', 'mouseover', 'mouseenter', 'mousemove']) el.dispatchEvent(new MouseEvent(t, { bubbles: true }));
    return { ok: true, hovered: `${kind(el)}「${label(el)}」` };
  }

  function pressEnter(el) {
    const opts = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
    const go = el.dispatchEvent(new KeyboardEvent('keydown', opts));
    el.dispatchEvent(new KeyboardEvent('keypress', opts));
    el.dispatchEvent(new KeyboardEvent('keyup', opts));
    if (go && el.form && el.tagName !== 'TEXTAREA' && typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
  }

  function type(args) {
    const el = find({ ref: args.ref, selector: args.selector });
    if (!el) return { ok: false, error: '没找到输入框' };
    if (blocked(el)) return hiddenResult();
    el.scrollIntoView({ block: 'center' });
    el.focus();
    if (blocked(el) || protectedEl(document.activeElement)) return hiddenResult();
    const value = String(args.text ?? '');
    if (el.isContentEditable) {
      if (args.clear !== false) { const s = getSelection(); s.selectAllChildren(el); s.deleteFromDocument(); }
      document.execCommand('insertText', false, value);
    } else {
      // 用原生 setter，React/Vue 这类框架才能感知到值变化
      const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : el.tagName === 'SELECT' ? HTMLSelectElement.prototype : HTMLInputElement.prototype;
      const setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
      if (args.clear === false) {
        // 让浏览器把超出末尾的位置钳制到末尾；不为追加而读取旧值。
        if (typeof el.setRangeText !== 'function') return { ok: false, error: '该控件不支持安全追加' };
        el.setRangeText(value, 0x7fffffff, 0x7fffffff, 'end');
      } else setter.call(el, value);
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
    }
    if (blocked(el)) return hiddenResult();
    if (args.submit) pressEnter(el);
    return { ok: true, typed_into: kind(el), submitted: !!args.submit };
  }

  // 按键：发给指定元素，没指定就发给当前焦点元素
  function pressKey(args) {
    const key = String(args.key || '');
    if (!key) return { ok: false, error: '缺少 key，比如 Enter / Escape / Tab / ArrowDown' };
    const el = (args.ref != null || args.selector || args.text) ? find(args) : (document.activeElement || document.body);
    if (!el) return { ok: false, error: '没找到元素' };
    if (blocked(el) || protectedEl(document.activeElement)) return hiddenResult();
    if (el !== document.activeElement && el.focus) el.focus();
    if (blocked(el) || protectedEl(document.activeElement)) return hiddenResult();
    if (/^enter$/i.test(key)) pressEnter(el);
    else {
      const opts = { key, code: key.length === 1 ? 'Key' + key.toUpperCase() : key, bubbles: true, cancelable: true };
      el.dispatchEvent(new KeyboardEvent('keydown', opts));
      el.dispatchEvent(new KeyboardEvent('keyup', opts));
    }
    return { ok: true, key, target: kind(el) };
  }

  function selectOption(args) {
    const el = find(args);
    if (!el || el.tagName !== 'SELECT') return { ok: false, error: '没找到下拉框' };
    if (blocked(el)) return hiddenResult();
    const want = String(args.value ?? args.option ?? '');
    const opt = [...el.options].find((o) => o.value === want) || [...el.options].find((o) => o.text.trim() === want) || [...el.options].find((o) => o.text.includes(want));
    if (!opt) return { ok: false, error: '下拉框里没有这一项' };
    el.value = opt.value;
    el.dispatchEvent(new Event('input', { bubbles: true }));
    el.dispatchEvent(new Event('change', { bubbles: true }));
    return { ok: true, selected: blocked(el) ? HIDDEN : opt.text };
  }

  function scroll({ direction = 'down', amount, ref: r, selector } = {}) {
    if (r != null || selector) {
      const el = find({ ref: r, selector });
      if (!el) return { ok: false, error: '没找到元素' };
      if (blocked(el)) return hiddenResult();
      el.scrollIntoView({ block: 'center' });
    } else {
      const h = Number(amount) || Math.round(innerHeight * 0.8);
      if (direction === 'top') scrollTo(0, 0);
      else if (direction === 'bottom') scrollTo(0, document.documentElement.scrollHeight);
      else scrollBy(0, direction === 'up' ? -h : h);
    }
    return { ok: true, scrollY: Math.round(scrollY), page_height: document.documentElement.scrollHeight, viewport: innerHeight };
  }

  // 等某段文字或某个元素出现（或消失），最多 timeout_ms（默认 10 秒，最多 30 秒）
  async function waitFor({ text, selector, gone = false, timeout_ms = 10000 } = {}) {
    if (!text && !selector) return { ok: false, error: '要给 text 或 selector' };
    const limit = Math.min(Number(timeout_ms) || 10000, 30000);
    const t0 = Date.now();
    const hit = () => {
      if (selector) { try { const el = document.querySelector(selector); return !!(el && visible(el)); } catch { return false; } }
      return (pageText(document.body)).includes(String(text));
    };
    while (Date.now() - t0 < limit) {
      if (hit() !== !!gone) return { ok: true, waited_ms: Date.now() - t0, url: publicLink(location.href) };
      await new Promise((r) => setTimeout(r, 250));
    }
    return { ok: false, timeout: true, error: `${limit / 1000} 秒内没等到${gone ? '消失' : '出现'}` };
  }

  const ops = { read_page: readPage, inspect, query, click, hover, type, press_key: pressKey, select_option: selectOption, scroll, wait_for: waitFor };
  window.__kitty = {
    v: VERSION,
    refInfo, safeSurface,
    get nextRef() { return nextRef; },
    async run(name, args) {
      if (!Object.hasOwn(ops, name)) return { ok: false, error: '未知动作' };
      if ((name === 'type' || (name === 'inspect' && args?.action === 'type')) && !args?.ref && !args?.selector) return { ok: false, error: '请输入 ref 或 selector' };
      try { return await ops[name](args || {}); } catch { return { ok: false, error: '页面操作失败' }; }
    },
  };
}


