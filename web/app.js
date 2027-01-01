// 网页入口
// - 普通打开：同源 + Cookie 登录，不带工具
// - 在 Chrome 插件壳里（/?embed=1，父页面是 chrome-extension://）：Bearer token 登录（token 交给壳保存，
//   不依赖第三方 Cookie），带浏览器工具（定义从 /api/tools 拿，执行见 browser-tools.js），远程模式开关在侧栏「这台电脑」
(async function () {
  'use strict';
  // 名字、开关等配置来自服务器 /config.js（server/brand.js，环境变量），没加载到时用中性默认值
  const BR = Object.assign({ assistantName: '助手', assistantPronoun: 'TA', userRef: '用户', userPronoun: 'TA', appName: 'Chat', extensionName: '助手侧边栏', voiceUrl: '', callToolName: 'call_user', attachedKey: 'attached_by_user', ringEnabled: false }, self.APP_CONFIG);
  const $ = (s) => document.querySelector(s);

  // 手机上点遮罩收起侧栏
  $('#scrim').addEventListener('click', () => document.body.classList.remove('show-side'));

  // 在插件壳里：壳 5~8 秒内没回应（Service Worker 刚醒、电脑卡）也不退回 Cookie 模式——
  // 插件页里的 iframe 是第三方环境，SameSite=Strict 的 Cookie 存不住，退回去就会每次都要密码
  const inShell = KittyShell.inShell();
  const shell = inShell ? await KittyShell.connect(8000) : null;
  if (inShell) document.documentElement.classList.add('embed');
  let chat;
  let refreshRemote = () => {};

  if (!inShell) {
    chat = KittyChat.start({ apiBase: '', client: 'web' });
  } else {
    // 登录 token 存两份：壳的 chrome.storage.local + 本页 localStorage（iframe 的分区存储，壳没回应时兜底）；只有 embed 页会读写
    const LS_KEY = 'kitty-token';
    const lsGet = () => { try { return localStorage.getItem(LS_KEY); } catch { return null; } };
    const lsSet = (t) => { try { if (t) localStorage.setItem(LS_KEY, t); else localStorage.removeItem(LS_KEY); } catch { /* 忽略 */ } };
    // 两份不一样时以本页 localStorage 为准（它总是本页最后一次登录/退出写的）；本页那份没有（被清了站点数据）就用壳的
    let token = lsGet() || (shell && shell.info.token) || null;
    if (token) lsSet(token);
    if (shell && token && shell.info.token !== token) shell.setToken(token).catch(() => {}); // 壳那份丢了/旧了就补上
    const bt = shell ? KittyBrowserTools.create(shell) : null;
    let toolsCache = null;
    // 插件壳给的头像显示在顶部（换头像只要换插件里的 icons/avatar.*）
    if (shell && shell.info.avatar) for (const img of document.querySelectorAll('header .avatar, .side-me img, .login-otter')) img.src = shell.info.avatar;
    chat = KittyChat.start({
      apiBase: '',
      client: 'extension',
      getToken: () => token,
      setToken: async (t) => {
        token = t || null; toolsCache = null; lsSet(token);
        if (shell) await shell.setToken(token).catch(() => {});
      },
      tools: shell ? async () => {
        if (!toolsCache) {
          const d = await chat.apiJson('/api/tools');
          const miss = bt.missingActions(d.required_actions);
          if (miss.length) chat.note('插件版本有点旧（缺 ' + miss.join('、') + '），这些操作可能用不了，更新一下插件就好', 'err');
          toolsCache = d.tools.filter((t) => bt.has(t.name));
        }
        return toolsCache;
      } : null,
      runTool: shell ? (toolUse, ui) => bt.runTool(toolUse, ui) : null,
      onLogin: () => {
        refreshRemote();
        if (!shell) chat.note('插件壳没有回应，这次先不能操作网页（聊天照常）。关掉侧边栏再打开就好', 'muted');
      },
      getContext: shell ? () => bt.context() : null,
      openTab: shell ? (id) => bt.openTab(id) : null,
    });
    if (shell) { setupShellBox(); setupTabBar(bt); }
  }

  // ---------- 插件壳里的「当前标签页」提示条 + 「助手正在 N 个标签页中运行」 ----------
  // 新插件（0.2.1）会在用户切标签页/页面跳转时推 tabs 事件；旧插件没有 tab_state，这条就不显示
  function setupTabBar(bt) {
    if (!(shell.info.actions || []).includes('tab_state')) return;
    const bar = $('#tabbar');
    const cur = $('#tab-current');
    const att = $('#tab-attached');
    const status = $('#who-status');
    let active = null;
    const domain = (u) => { try { return new URL(u).hostname.replace(/^www\./, ''); } catch { return ''; } };
    const setFav = (root, src) => {
      const img = root.querySelector('.fav'); const ph = root.querySelector('.fav-ph');
      if (src) { img.src = src; img.hidden = false; ph.hidden = true; } else { img.hidden = true; ph.hidden = false; }
    };
    const KEY = 'kitty-attached-tab';
    function render() {
      bar.hidden = false;
      const a = bt.attached;
      if (a) {
        cur.hidden = true; att.hidden = false;
        att.querySelector('.tab-title').textContent = a.title || domain(a.url) || a.url || '';
        att.title = `${BR.assistantName}正在控制：` + (a.title || '') + (a.url ? '\n' + a.url : '');
        setFav(att, a.favicon);
        try { sessionStorage.setItem(KEY, JSON.stringify(a)); } catch { /* 忽略 */ }
      } else {
        att.hidden = true;
        try { sessionStorage.removeItem(KEY); } catch { /* 忽略 */ }
        if (!active) { cur.hidden = true; bar.hidden = true; return; }
        cur.hidden = false;
        cur.querySelector('.tab-title').textContent = active.title || active.url || '新标签页';
        cur.title = active.url || '';
        setFav(cur, active.favicon);
        const ok = /^https?:/.test(active.url || '');
        $('#tab-attach').disabled = !ok;
        $('#tab-attach').title = ok ? `把这个标签页交给${BR.assistantName}：之后读页面、点击、输入都默认在它上面` : '这个页面插件不能操作';
        $('#tab-attach').hidden = !ok;
      }
    }
    function update(data) {
      if (!data) return;
      active = data.active || null;
      bt.onTabs(data);
      const n = Array.isArray(data.kitty_tab_ids) ? data.kitty_tab_ids.length : 0;
      if (n > 0) { status.textContent = `${BR.assistantName}正在 ` + n + ' 个标签页中运行'; status.classList.add('busy'); }
      else { status.textContent = '在线'; status.classList.remove('busy'); }
      render();
    }
    $('#tab-attach').addEventListener('click', () => { if (active) { bt.attach(active); render(); $('#input').focus(); } });
    $('#tab-detach').addEventListener('click', () => { bt.detach(); render(); });
    window.addEventListener('kitty-bt-changed', () => render()); // 助手自己调 release_tab 还回标签页
    window.addEventListener('kitty-shell-event', (e) => {
      const { name, data } = e.detail || {};
      if (name === 'tabs') update(data);
      if (name === 'tab_removed' && data && bt.onTabRemoved(data.tab_id)) render();
    });
    // 侧边栏刷新后恢复附着（标签页还在才算）
    let saved = null;
    try { saved = JSON.parse(sessionStorage.getItem(KEY) || 'null'); } catch { saved = null; }
    shell.action('list_tabs', {}).then((r) => {
      if (saved && r && r.ok && (r.tabs || []).some((t) => t.tab_id === saved.tab_id)) { bt.attach(saved); render(); }
    }).catch(() => {});
    shell.tabState().then(update).catch(() => {});
  }

  // ---------- 插件壳里的「这台电脑」：远程模式开关、网页权限、换服务器 ----------
  // 2026-12-31 第二版：一行 = 图标（颜色即状态：绿已连 / 黄连接中 / 灰未开 / 红出错）+ 名字 + 开关；点名字出小菜单（改名、换服务器、版本、服务器、出错原因）
  function setupShellBox() {
    const box = $('#shell-box');
    box.hidden = false;
    const nameInput = $('#device-name');
    const nameText = $('#device-name-text');
    const nameBtn = box.querySelector('.dn-text');
    const menu = box.querySelector('.sh-menu');
    const onBox = $('#remote-on');
    const statusEl = $('#remote-status');
    const errEl = $('#remote-err');
    const permEl = $('#perm-hint');
    const host = (() => { try { return new URL(shell.info.server).host; } catch { return String(shell.info.server || '').replace(/^https?:\/\//, ''); } })();
    $('#shell-ver').textContent = '插件 ' + shell.info.version;
    $('#shell-host').textContent = host; $('#shell-host').title = shell.info.server || '';
    let stText = '', stCls = '';
    const paintIcon = () => {
      const bad = !errEl.hidden, warn = !permEl.hidden;
      statusEl.className = 'sh-ic' + (bad ? ' bad' : stCls ? ' ' + stCls : warn ? ' warn' : '');
      statusEl.title = [stText, bad ? errEl.textContent : '', warn ? permEl.textContent : ''].filter(Boolean).join('\n');
      statusEl.dataset.st = bad ? 'err' : stCls || 'off';
    };
    const showErr = (t) => { errEl.textContent = t || ''; errEl.hidden = !t; paintIcon(); };
    const setStatus = (text, cls) => { stText = text; stCls = cls || ''; paintIcon(); };
    // 小菜单：点名字开 / 关，点别处或 Esc 关
    const openMenu = (open) => { menu.hidden = !open; nameBtn.setAttribute('aria-expanded', String(open)); if (open) refreshRemote(); };
    nameBtn.addEventListener('click', (e) => { e.stopPropagation(); openMenu(menu.hidden); });
    document.addEventListener('click', (e) => { if (!menu.hidden && !box.contains(e.target)) openMenu(false); });
    box.addEventListener('keydown', (e) => { if (e.key === 'Escape' && !menu.hidden) { openMenu(false); nameBtn.focus(); } });
    // 名字：菜单里「改名」后就地变输入框，回车 / 点别处保存，Esc 取消
    const paintName = () => { const v = nameInput.value.trim(); nameText.textContent = v || '这台电脑'; nameBtn.classList.toggle('empty', !v); nameBtn.title = v; };
    const editName = () => { openMenu(false); nameBtn.hidden = true; nameInput.hidden = false; nameInput.focus(); nameInput.select(); };
    let nameBefore = '';
    const endEdit = (keep) => { if (nameInput.hidden) return; if (!keep) nameInput.value = nameBefore; nameInput.value = nameInput.value.trim(); nameInput.hidden = true; nameBtn.hidden = false; paintName(); };
    box.querySelector('.sh-rename').addEventListener('click', () => { nameBefore = nameInput.value; editName(); });
    nameInput.addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); endEdit(true); } else if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); endEdit(false); } });
    nameInput.addEventListener('blur', () => endEdit(true));
    paintName();

    refreshRemote = async () => {
      const s = await shell.remoteStatus().catch(() => null);
      if (!s) return;
      onBox.checked = s.enabled;
      if (!nameInput.value && s.device_name && nameInput.hidden) { nameInput.value = s.device_name; paintName(); }
      if (!s.enabled) setStatus('远程未开', '');
      else if (s.connected) setStatus('远程已连 · ' + s.name, 'on');
      else setStatus('远程连接中…', 'wait');
      showErr(s.enabled && !s.connected && s.error ? '连接：' + s.error : '');
    };
    onBox.addEventListener('change', async () => {
      showErr('');
      if (onBox.checked) {
        const name = nameInput.value.trim();
        // 没名字：直接把名字变成输入框让她填（不写提示句）
        if (!name) { onBox.checked = false; nameBefore = ''; editName(); return; }
        setStatus('开启中…', 'wait');
        const r = await shell.remoteEnable(name).catch((e) => ({ ok: false, error: e.message }));
        if (!r.ok) { showErr('开启失败：' + r.error); onBox.checked = false; }
      } else {
        await shell.remoteDisable().catch(() => {});
      }
      setTimeout(refreshRemote, 1500);
    });
    // 网页权限：只有确实没有（旧插件 / 被收回）时，图标变黄，原因在悬停提示和小菜单里
    if (!shell.info.all_sites) {
      permEl.hidden = false;
      permEl.textContent = (String(shell.info.version || '0').split('.').map(Number).reduce((a, n) => a * 1000 + (n || 0), 0) < 2002)
        ? '插件还是旧版，操作网页会缺权限：换成 0.2.2 插件就好'
        : `插件没有网页权限：在 chrome://extensions 的「${BR.extensionName}」详情里，把「网站访问权限」改成「在所有网站上」`;
      paintIcon();
    }
    $('#change-server').addEventListener('click', () => { openMenu(false); shell.openSettings(); });
    refreshRemote();
    setInterval(() => { if (!document.hidden) refreshRemote(); }, 5000);
  }

  // ---------- 远程设备列表（插件开了远程模式的电脑）：看在线状态、吊销 ----------
  (function () {
    const box = $('#devices-box');
    const ul = $('#devices');
    const x = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true"><path d="m7 7 10 10M17 7 7 17"/></svg>';
    async function load() {
      let devices;
      try { ({ devices } = await chat.apiJson('/api/devices')); } catch { return; }
      ul.innerHTML = devices.length ? '' : '<li class="empty">还没有。在电脑的 Chrome 插件里打开远程模式，这里就会出现。</li>';
      for (const d of devices) {
        const li = document.createElement('li');
        li.innerHTML = '<span class="dot"></span><span class="t"><span class="n"></span><small></small></span><button class="del" title="吊销" aria-label="吊销">' + x + '</button>';
        li.querySelector('.dot').classList.add(d.online ? 'on' : 'off');
        li.querySelector('.n').textContent = d.name;
        li.querySelector('small').textContent = d.online ? '在线' : (d.last_seen ? '上次 ' + new Date(d.last_seen).toLocaleString() : '离线');
        li.querySelector('.del').onclick = async () => {
          if (!confirm('吊销设备「' + d.name + '」？吊销后它不能再被远程操作，要重新在插件里开启。')) return;
          await chat.apiJson('/api/devices/' + d.id, { method: 'DELETE' }).catch(() => {});
          load();
        };
        ul.appendChild(li);
      }
    }
    box.addEventListener('toggle', () => { if (box.open) load(); });
  })();
})();

