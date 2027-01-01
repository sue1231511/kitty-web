// ===== chat/06c-vault.js：保险柜和 MCP（2026-12-25） =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
// - 助手调 vault_request：聊天里弹一张卡片让用户自己填密钥，填完直接 POST /api/vault 加密存好，值不进聊天、不给模型
// - 侧栏底部钥匙图标：一页看 / 删 MCP 服务器和保险柜里的密钥，也能自己加
    function esc(s) { return String(s == null ? '' : s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c])); }
    let vaultCache = null; // { at, names: Map(name → updated_at) }
    async function vaultNames(force) {
      if (!force && vaultCache && Date.now() - vaultCache.at < 5000) return vaultCache.names;
      const d = await vaultApi('/api/mcp');
      vaultCache = { at: Date.now(), names: new Map((d.vault || []).map((v) => [v.name, v.updated_at])), data: d };
      return vaultCache.names;
    }

    // 只向登录后端提交，凭据和密钥申请均不允许重定向。
    async function vaultApi(path, init) {
      const dest = new URL(o.apiBase + path, location.href);
      if (dest.protocol !== 'https:' || dest.username || dest.password) throw new Error('保险柜仅可通过 HTTPS 使用');
      return apiJson(path, { ...init, redirect: 'error', cache: 'no-store' });
    }
    // 2026-12-31 第三版：照用户给的图（和獭獭 SecretCard 同一套）。助手那句话是普通气泡，卡片本身只有胶囊：
    // 单字段一根「密钥」胶囊；没绑域名时上下两根等宽胶囊（域名 / 密钥）。地球图标只在域名行，眼睛和保存只在密钥行。
    // 没有拒绝按钮、没有标题和说明小字；存好后变成小徽章「X 密钥已保存」；拒绝 / 过期直接收起；出错胶囊抖一下，原因放悬停提示。
    function secretCard(b) {
      if (b.type !== 'secret_req') return null;
      const d = bubble('assistant'); d.className = 'msg assistant secret-card';
      const path = '/api/approvals/' + encodeURIComponent(b.request_id || '');
      const badgeText = (label) => label + (/(密钥|key|token)$/i.test(label) ? '' : '密钥') + '已保存';
      const badge = (text, muted) => {
        d.innerHTML = '';
        const s = document.createElement('span'); s.className = 'sc-badge' + (muted ? ' muted' : '');
        s.innerHTML = muted ? '' : '<span class="sc-check">' + ICON_CHECK + '</span>';
        s.appendChild(document.createTextNode(text)); s.title = text;
        d.appendChild(s);
      };
      const render = (r) => {
        if (r.type !== b.type || r.request_id !== b.request_id) throw new Error('申请信息不符');
        const label = r.label || r.name;
        const done = (status) => {
          if (status === 'approved') { d.classList.add('saved'); badge(badgeText(label)); }
          else d.remove();
        };
        if (r.status !== 'pending') return done(r.status);
        const form = document.createElement('form'); form.className = 'sc-form'; form.autocomplete = 'off';
        form.innerHTML = (!r.domain ? '<div class="sc-cap"><span class="sc-ic">' + ICON_GLOBE + '</span><input class="sc-in sc-domain" required placeholder="域名" spellcheck="false" aria-label="绑定域名"></div>' : '') +
          '<div class="sc-cap"><span class="sc-ic">' + ICON_KEY + '</span>' +
          '<input class="sc-in sc-value" required type="password" autocomplete="new-password" spellcheck="false" aria-label="密钥">' +
          '<button class="sc-eye" type="button" aria-label="显示密钥" title="显示">' + ICON_EYE_OFF + '</button>' +
          '<button class="sc-save" type="submit" disabled>保存</button></div>';
        d.appendChild(form);
        const inp = form.querySelector('.sc-value'), dom = form.querySelector('.sc-domain'), save = form.querySelector('.sc-save'), eye = form.querySelector('.sc-eye');
        inp.placeholder = label;
        let busy = false;
        const ready = () => { save.disabled = busy || !inp.value || (dom && !dom.value.trim()); };
        form.addEventListener('input', ready);
        eye.addEventListener('click', () => {
          const show = inp.type === 'password'; inp.type = show ? 'text' : 'password';
          eye.innerHTML = show ? ICON_EYE : ICON_EYE_OFF; eye.title = show ? '隐藏' : '显示'; eye.setAttribute('aria-label', show ? '隐藏密钥' : '显示密钥');
        });
        const shake = (msg) => {
          form.querySelectorAll('.sc-cap').forEach((c) => { c.title = msg; c.classList.remove('shake'); void c.offsetWidth; c.classList.add('shake'); });
          setTimeout(() => form.querySelectorAll('.sc-cap').forEach((c) => { c.title = ''; }), 6000);
        };
        form.addEventListener('submit', async (e) => {
          e.preventDefault();
          if (!e.isTrusted || busy) return;
          busy = true; ready();
          try {
            const body = { name: r.name, value: inp.value, domain: r.domain || dom.value.trim(), request_id: r.request_id };
            const res = await vaultApi('/api/vault', { method: 'POST', body: JSON.stringify(body) });
            if (!res.ok) throw new Error('服务器未确认');
            vaultCache = null; done('approved');
          } catch (err) { shake(err.message); }
          finally { inp.value = ''; inp.type = 'password'; eye.innerHTML = ICON_EYE_OFF; busy = false; ready(); }
        });
      };
      (async () => {
        if (/^[A-Za-z0-9_-]{24}$/.test(b.request_id || '')) return render(await vaultApi(path));
        if (b.request_id) throw new Error('无有效申请');
        await vaultNames();
        const saved = vaultCache.data.vault.find((v) => v.name === b.name);
        if (saved && !saved.domain) throw new Error('旧密钥未绑定域名，请到保险柜重新录入');
        render({ ...b, domain: saved?.domain || '', status: saved ? 'approved' : 'pending' }); // 老卡无绑定，必须手填域名
      })().catch((e) => { badge('申请不可用', true); d.firstChild.title = e.message; });
      return d;
    }
    const ICON_CHECK = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m7 12.5 3.2 3.2L17 9"/></svg>';
    const ICON_GLOBE = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="8.5"/><path d="M3.5 12h17M12 3.5c2.3 2.4 3.5 5.2 3.5 8.5s-1.2 6.1-3.5 8.5c-2.3-2.4-3.5-5.2-3.5-8.5S9.7 5.9 12 3.5z"/></svg>';
    const { eye: ICON_EYE, eyeOff: ICON_EYE_OFF, key: ICON_KEY } = window.KittyVault.icons;
    // 管理页的代码在 web/vault-panel.js（和獭獭内嵌的 vault.html 共用）
    function openVault() { window.KittyVault.open({ api: vaultApi, onChange: () => { vaultCache = null; } }); }
    { const b = document.getElementById('vault-open'); if (b) b.addEventListener('click', openVault); }
