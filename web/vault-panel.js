// ===== vault-panel.js：「MCP / 保险柜」管理页（2026-12-31 第三版，用户的极简无框规范） =====
// 网页（聊天里侧栏钥匙图标，弹窗）和獭獭（vault.html 独立页，App 用 WebView 内嵌）共用这一份，改一次两边一起变。
// KittyVault.open({ api, embedded, onClose, onChange, mount })
//   api(path, init) → Promise<JSON>：调用方负责登录态（网页走 Cookie，獭獭走桥接 Bearer）
//   embedded：独立页模式，没有遮罩，× 和 Esc 只调 onClose（由 App 关掉原生页面）
(function () {
  'use strict';
    const ICON_EYE = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M2.5 12S6 5.5 12 5.5 21.5 12 21.5 12 18 18.5 12 18.5 2.5 12 2.5 12z"/><circle cx="12" cy="12" r="3"/></svg>';
    const ICON_EYE_OFF = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M10.6 5.6A9.6 9.6 0 0 1 12 5.5c6 0 9.5 6.5 9.5 6.5a16 16 0 0 1-2.6 3.4M6.6 6.6C3.9 8.3 2.5 12 2.5 12S6 18.5 12 18.5c1.9 0 3.5-.6 4.9-1.5M9.9 9.9a3 3 0 0 0 4.2 4.2M3.5 3.5l17 17"/></svg>';
    const ICON_KEY = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="8" cy="15" r="4"/><path d="m10.8 12.2 8.7-8.7M16 7l3 3M14 9l2 2"/></svg>';
    const ICON_PLUG = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9 7V3M15 7V3M7 7h10v4a5 5 0 0 1-10 0V7zM12 16v5"/></svg>';
    const ICON_MORE = '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><circle cx="5.5" cy="12" r="1.6"/><circle cx="12" cy="12" r="1.6"/><circle cx="18.5" cy="12" r="1.6"/></svg>';
    const hostOf = (u) => { try { return new URL(u).host; } catch { return String(u || '').replace(/^https?:\/\//, ''); } };
    // ---------- 管理页（侧栏钥匙图标）：2026-12-31 第三版，严格照用户的规范 ----------
    // 全卡 0 内嵌框：只有右下角「添加 / 保存」是实心胶囊，其余输入、tab、图标、入口都无底无框。
    // 列表态：顶栏纯文字 tab「MCP n / 保险柜 n」+ 右侧「+」「×」；行 = 15px 线稿图标 / 名字 + 灰字域名 / ⋯（⋯ 弹浮层：试连 / 删除）。底部不再放重复的添加入口（用户 2026-12-31）。
    // 填写态：原卡原地切换，左上「‹ 添加 MCP / ‹ 存入密钥」返回，右上不放 ×（已有返回和取消）；三行无框（左 36px 标签 + 右输入），底部「取消」+ 胶囊按钮。
    const mcpTested = new Map(); // 服务器名 → { ok, text }：试连结果（这次打开页面期间记着）
    const ICON_X = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true"><path d="m7 7 10 10M17 7 7 17"/></svg>';
    const ICON_PLUS = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true"><path d="M12 5v14M5 12h14"/></svg>';
    const ICON_BACK = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m14.5 6-6 6 6 6"/></svg>';
    const ICON_DOWN = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m7 10 5 5 5-5"/></svg>';
    function open(opts) {
      opts = opts || {};
      const api = opts.api, embedded = !!opts.embedded;
      let vaultCache = null;
      let box = document.getElementById('vault-panel');
      if (box) { box.remove(); }
      box = document.createElement('div');
      box.id = 'vault-panel'; if (embedded) box.className = 'vp-embedded';
      const iconBtn = (cls, label, icon) => '<button type="button" class="vp-ib ' + cls + '" aria-label="' + label + '" title="' + label + '">' + icon + '</button>';
      const fRow = (label, inner) => '<label class="vp-fr"><span class="vp-fl">' + label + '</span>' + inner + '</label>';
      const fIn = (name, ph, extra) => '<input class="vp-fi" name="' + name + '" placeholder="' + ph + '" spellcheck="false" autocomplete="off" ' + (extra || '') + '>';
      const fActs = (go) => '<div class="vp-facts"><button type="button" class="vp-cancel">取消</button><button type="submit" class="vp-go" disabled>' + go + '</button></div>';
      box.innerHTML =
        '<div class="vp-card" role="dialog" aria-label="MCP 与保险柜">' +
          '<div class="vp-view" data-view="list">' +
            '<div class="vp-top">' +
              '<div class="vp-tabs" role="tablist">' +
                '<button type="button" role="tab" class="vp-tab" data-tab="mcp" aria-selected="true">MCP<span class="vp-n"></span></button>' +
                '<button type="button" role="tab" class="vp-tab" data-tab="vault" aria-selected="false">保险柜<span class="vp-n"></span></button>' +
              '</div>' + iconBtn('vp-plus', '添加', ICON_PLUS) + iconBtn('vp-x', '关闭', ICON_X) +
            '</div>' +
            '<section class="vp-pane" data-pane="mcp"><ul class="vp-list vp-srv"></ul></section>' +
            '<section class="vp-pane" data-pane="vault" hidden><ul class="vp-list vp-keys"></ul></section>' +
          '</div>' +
          '<div class="vp-view" data-view="form" hidden>' +
            '<div class="vp-top"><button type="button" class="vp-back">' + ICON_BACK + '<span class="vp-ftitle"></span></button></div>' +
            '<form class="vp-form vp-add-srv" data-for="mcp" autocomplete="off" hidden>' +
              fRow('名字', fIn('name', '例如 Notion', 'required')) +
              fRow('地址', fIn('url', 'https://.../mcp', 'required')) +
              '<div class="vp-fr"><span class="vp-fl">密钥</span><button type="button" class="vp-dd" aria-haspopup="listbox"><span class="vp-dd-t">不用密钥</span>' + ICON_DOWN + '</button>' +
                '<input class="vp-fi vp-newval" name="secret_value" type="password" autocomplete="new-password" placeholder="粘贴密钥值" hidden></div>' +
              fActs('添加') +
            '</form>' +
            '<form class="vp-form vp-add-key" data-for="vault" autocomplete="off" hidden>' +
              fRow('名字', fIn('name', '例如 notion-key', 'required')) +
              fRow('域名', fIn('domain', 'example.com', 'required')) +
              '<label class="vp-fr"><span class="vp-fl">密钥</span>' + fIn('value', '粘贴密钥值', 'type="password" autocomplete="new-password" required') +
                iconBtn('vp-eye', '显示', ICON_EYE_OFF) + '</label>' +
              fActs('保存') +
            '</form>' +
          '</div>' +
          '<p class="vp-msg" role="alert"></p>' +
        '</div>';
      (opts.mount || document.body).appendChild(box);
      const $ = (s) => box.querySelector(s);
      const msg = (t) => { $('.vp-msg').textContent = t || ''; };
      const close = () => { if (embedded) { if (opts.onClose) opts.onClose(); return; } box.remove(); if (opts.onClose) opts.onClose(); };
      let pop = null; // 当前浮层（下拉 / ⋯）
      const resized = () => box.dispatchEvent(new CustomEvent('vp-resize', { bubbles: true }));
      const popClose = () => { if (pop) { pop.remove(); pop = null; resized(); } };
      const popOpen = (anchor, items) => { // items: [{ text, on, cls }]
        popClose();
        const p = document.createElement('div'); p.className = 'vp-pop'; p.setAttribute('role', 'menu');
        for (const it of items) {
          const b = document.createElement('button'); b.type = 'button'; b.className = 'vp-pi' + (it.cls ? ' ' + it.cls : ''); b.textContent = it.text;
          if (it.disabled) b.disabled = true;
          b.addEventListener('click', (e) => { e.stopPropagation(); popClose(); it.on(); });
          p.appendChild(b);
        }
        const card = $('.vp-card'), r = anchor.getBoundingClientRect(), c = card.getBoundingClientRect();
        p.style.top = (r.bottom - c.top + 4) + 'px';
        if (anchor.classList.contains('vp-more')) p.style.right = (c.right - r.right) + 'px'; else p.style.left = (r.left - c.left) + 'px';
        card.appendChild(p); pop = p; resized();
      };
      box.addEventListener('click', (e) => { if (e.target === box && !embedded) close(); else if (pop && !pop.contains(e.target)) popClose(); });
      box.addEventListener('keydown', (e) => { if (e.key === 'Escape') { if (pop) popClose(); else close(); } });
      box.querySelectorAll('.vp-x').forEach((x) => x.addEventListener('click', close));

      // 列表态 / 填写态
      const tabs = box.querySelectorAll('.vp-tab');
      let cur = 'mcp';
      const show = (name) => {
        cur = name;
        for (const t of tabs) t.setAttribute('aria-selected', String(t.dataset.tab === name));
        for (const p of box.querySelectorAll('.vp-pane')) p.hidden = p.dataset.pane !== name;
        msg('');
      };
      for (const t of tabs) t.addEventListener('click', () => show(t.dataset.tab));
      const view = (v) => {
        popClose(); msg('');
        $('[data-view=list]').hidden = v !== 'list'; $('[data-view=form]').hidden = v !== 'form';
        if (v === 'form') {
          $('.vp-ftitle').textContent = cur === 'mcp' ? '添加 MCP' : '存入密钥';
          for (const f of box.querySelectorAll('.vp-form')) f.hidden = f.dataset.for !== cur;
          box.querySelector('.vp-form[data-for=' + cur + '] input').focus();
        } else for (const f of box.querySelectorAll('.vp-form')) { f.reset(); f.dispatchEvent(new Event('input')); }
        if (v === 'list') { pick(''); const eye = $('.vp-add-key .vp-eye'); eye.previousElementSibling.type = 'password'; eye.innerHTML = ICON_EYE_OFF; }
      };
      $('.vp-plus').addEventListener('click', () => view('form'));
      $('.vp-back').addEventListener('click', () => view('list'));
      box.querySelectorAll('.vp-cancel').forEach((b) => b.addEventListener('click', () => view('list')));

      // MCP 的「密钥」：自定义下拉（不用密钥 / 保险柜已有密钥 / 新填一个）
      let secretPick = '';
      const dd = $('.vp-dd'), newVal = $('.vp-newval'), srvForm = $('.vp-add-srv'), keyForm = $('.vp-add-key');
      const pick = (v) => {
        secretPick = v;
        dd.querySelector('.vp-dd-t').textContent = v === '' ? '不用密钥' : v === '__new' ? '新填一个' : v;
        newVal.hidden = v !== '__new'; newVal.required = v === '__new'; if (v !== '__new') newVal.value = '';
        srvForm.dispatchEvent(new Event('input'));
        if (v === '__new') newVal.focus();
      };
      dd.addEventListener('click', (e) => {
        e.stopPropagation();
        if (pop) return popClose();
        const vault = (vaultCache && vaultCache.data.vault || []).filter((v) => v.domain);
        popOpen(dd, [{ text: '不用密钥', on: () => pick('') }, ...vault.map((v) => ({ text: v.name, on: () => pick(v.name) })), { text: '新填一个', on: () => pick('__new') }]);
      });
      // 必填都填了，胶囊按钮才激活
      for (const f of [srvForm, keyForm]) f.addEventListener('input', () => { f.querySelector('.vp-go').disabled = [...f.querySelectorAll('input[required]')].some((i) => !i.value.trim()); });
      const eye = keyForm.querySelector('.vp-eye');
      eye.addEventListener('click', (e) => {
        e.preventDefault();
        const inp = keyForm.elements.value, show = inp.type === 'password'; inp.type = show ? 'text' : 'password';
        eye.innerHTML = show ? ICON_EYE : ICON_EYE_OFF; eye.title = show ? '隐藏' : '显示'; eye.setAttribute('aria-label', eye.title);
      });

      // 一行：图标 / 名字 + 灰字 / ⋯（⋯ 弹浮层）
      const row = (icon, name, sub, menu) => {
        const li = document.createElement('li'); li.className = 'vp-row';
        li.innerHTML = '<span class="vp-ic">' + icon + '</span><div class="vp-main"><b></b><small class="vp-sub"></small></div>' +
          '<button type="button" class="vp-ib vp-more" aria-label="更多" title="更多">' + ICON_MORE + '</button>';
        li.querySelector('b').textContent = name;
        li.querySelector('.vp-sub').textContent = sub;
        const more = li.querySelector('.vp-more');
        more.addEventListener('click', (e) => { e.stopPropagation(); if (pop) return popClose(); popOpen(more, menu()); });
        return li;
      };
      async function paint() {
        vaultCache = { data: await api('/api/mcp') };
        const d = vaultCache.data;
        if (opts.onChange) opts.onChange();
        tabs[0].querySelector('.vp-n').textContent = d.servers.length ? String(d.servers.length) : '';
        tabs[1].querySelector('.vp-n').textContent = d.vault.length ? String(d.vault.length) : '';
        const srv = $('.vp-srv'); srv.innerHTML = '';
        for (const s of d.servers) {
          let li;
          const test = async () => {
            mcpTested.set(s.name, { busy: true, text: '连接中…' }); li.title = '连接中…';
            let r;
            try { const x = await api('/api/mcp/servers/' + encodeURIComponent(s.name) + '/test', { method: 'POST', body: '{}' }); r = x.ok ? { ok: true, text: '通了，' + x.tools.length + ' 个工具' } : { ok: false, text: '失败：' + x.error }; }
            catch (e) { r = { ok: false, text: '失败：' + e.message }; }
            mcpTested.set(s.name, r); li.title = r.text; msg(s.name + ' ' + r.text);
          };
          const del = async () => {
            if (!confirm('删除 MCP 服务器「' + s.name + '」？')) return;
            try { await api('/api/mcp/servers/' + encodeURIComponent(s.name), { method: 'DELETE' }); mcpTested.delete(s.name); paint(); } catch (e) { msg(e.message); }
          };
          li = row(ICON_PLUG, s.name, hostOf(s.url) + (s.secret ? ' · 密钥 ' + s.secret : '') + (s.enabled ? '' : ' · 已停用'), () => {
            const t = mcpTested.get(s.name);
            return [{ text: t && t.busy ? '连接中…' : '试连', disabled: !!(t && t.busy), on: test }, { text: '删除', cls: 'bad', on: del }];
          });
          li.title = (s.enabled ? '' : '已停用，请核对后重新添加\n') + (mcpTested.get(s.name)?.text || s.url);
          srv.appendChild(li);
        }
        const keys = $('.vp-keys'); keys.innerHTML = '';
        for (const v of d.vault) {
          const del = async () => {
            if (!confirm('删除密钥「' + v.name + '」？')) return;
            try { await api('/api/vault/' + encodeURIComponent(v.name), { method: 'DELETE' }); paint(); } catch (e) { msg(e.message); }
          };
          const li = row(ICON_KEY, v.name, v.domain || '未绑定', () => [{ text: '删除', cls: 'bad', on: del }]);
          li.title = (v.domain ? '' : '未绑定域名，需重新录入并核对服务器\n') + '更新于 ' + new Date(v.updated_at).toLocaleString();
          keys.appendChild(li);
        }
        if (secretPick && secretPick !== '__new' && !d.vault.some((v) => v.name === secretPick && v.domain)) pick('');
      }
      srvForm.addEventListener('submit', async (e) => {
        e.preventDefault(); msg('');
        const el = srvForm.elements; const body = { name: el.name.value.trim(), url: el.url.value.trim() };
        if (secretPick === '__new') { if (!newVal.value) return; body.secret_value = newVal.value; }
        else if (secretPick) body.secret = secretPick;
        if (!e.isTrusted || !confirm('确认保存 MCP 服务器「' + body.name + '」？\n' + body.url + '\n' + (body.secret_value ? '新密钥将绑定到此地址的精确域名' : body.secret ? '使用密钥：' + body.secret : '不使用密钥'))) return;
        try { await api('/api/mcp/servers', { method: 'POST', body: JSON.stringify(body) }); mcpTested.delete(body.name); view('list'); await paint(); } catch (err) { msg(err.message); } finally { newVal.value = ''; srvForm.dispatchEvent(new Event('input')); }
      });
      keyForm.addEventListener('submit', async (e) => {
        e.preventDefault(); msg('');
        const name = keyForm.elements.name.value.trim(), domain = keyForm.elements.domain.value.trim();
        if (!e.isTrusted || !confirm('保存或更新「' + name + '」？仅允许 HTTPS 域名：' + domain)) return;
        try { await api('/api/vault', { method: 'POST', body: JSON.stringify({ name, domain, value: keyForm.elements.value.value }) }); show('vault'); view('list'); await paint(); } catch (err) { msg(err.message); } finally { keyForm.elements.value.value = ''; keyForm.dispatchEvent(new Event('input')); }
      });
      paint().catch((e) => msg('读不到：' + e.message));
    }
    window.KittyVault = { open, icons: { eye: ICON_EYE, eyeOff: ICON_EYE_OFF, key: ICON_KEY, plug: ICON_PLUG, more: ICON_MORE }, hostOf };
})();
