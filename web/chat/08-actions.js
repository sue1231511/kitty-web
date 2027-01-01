// ===== chat/08-actions.js：悬停操作行：复制、编辑、重新生成、切换版本 =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
    // ---------- 悬停操作行 ----------
    function refreshActs() { for (const t of state.turns) renderActs(t); }
    function renderActs(t) {
      if (t.acts) { t.acts.remove(); t.acts = null; }
      if (!t.msgs.length || t.msgs.some((m) => !m)) return;
      if (t.call) return; // 通话气泡那一轮不要操作行（2026-12-22）
      // 只加载了后半段（分页）时，最上面那一轮助手回复可能缺了开头：先不给操作行（重新生成会从中间接），往上翻加载完整后再画（2026-12-29）
      if (t.role === 'assistant' && state.hasMore && state.turns.find((x) => !x.held) === t) return;
      const m0 = t.msgs[0];
      const sibs = m0.siblings || [m0.id];
      const row = document.createElement('div');
      row.className = 'acts';
      let html = '';
      if (sibs.length > 1) {
        const i = sibs.indexOf(m0.id);
        html += '<span class="sw">' +
          '<button type="button" class="ab prev" title="上一个版本" aria-label="上一个版本"' + (i <= 0 ? ' disabled' : '') + '>' + ICON.left + '</button>' +
          '<span class="sw-n">' + (i + 1) + '/' + sibs.length + '</span>' +
          '<button type="button" class="ab next" title="下一个版本" aria-label="下一个版本"' + (i >= sibs.length - 1 ? ' disabled' : '') + '>' + ICON.chev + '</button>' +
        '</span>';
      }
      const ts = t.role === 'user' ? m0.created_at : t.msgs[t.msgs.length - 1].created_at;
      // 回复不在这一行：右键/长按某个气泡回复那一个气泡（10c-quote.js）
      const btns = t.role === 'user'
        ? '<button type="button" class="ab resend" title="重新发送" aria-label="重新发送">' + ICON.retry + '</button>' +
          '<button type="button" class="ab edit" title="编辑" aria-label="编辑">' + ICON.edit + '</button>' +
          '<button type="button" class="ab copy" title="复制" aria-label="复制">' + ICON.copy + '</button>'
        : '<button type="button" class="ab copy" title="复制" aria-label="复制">' + ICON.copy + '</button>' +
          '<button type="button" class="ab regen" title="重新生成" aria-label="重新生成">' + ICON.retry + '</button>';
      // 她的消息靠右：时间在左、按钮挨着气泡下沿；助手的回复靠左：按钮在前、时间在后
      html += '<span class="hv">' + (t.role === 'user' ? '<time></time>' + btns : btns + '<time></time>') + '</span>';
      row.innerHTML = html;
      const time = row.querySelector('time');
      time.dateTime = new Date(ts).toISOString(); time.title = fullTime(ts); time.dataset.ts = ts; time.textContent = relTime(ts);
      const on = (cls, fn) => { const b = row.querySelector('.' + cls); if (b) b.addEventListener('click', () => { if (!state.busy && !remoteBusy) fn(b); }); };
      on('prev', () => switchTo(t, -1));
      on('next', () => switchTo(t, 1));
      on('copy', (b) => copyTurn(t, b));
      on('resend', () => resend(t));
      on('edit', () => startEdit(t));
      on('regen', () => regenerate(t));
      t.el.appendChild(row); t.acts = row;
    }
    setInterval(() => { document.querySelectorAll('.acts time').forEach((el) => { el.textContent = relTime(Number(el.dataset.ts)); }); }, 60e3);

    async function copyText(text) {
      try { await navigator.clipboard.writeText(text); return true; } catch { /* iframe 里可能不让用，退回老办法 */ }
      const ta = document.createElement('textarea'); ta.value = text; ta.setAttribute('readonly', ''); ta.style.cssText = 'position:fixed;left:-9999px;top:0;opacity:0';
      document.body.appendChild(ta); ta.select();
      let ok = false; try { ok = document.execCommand('copy'); } catch { ok = false; }
      ta.remove(); return ok;
    }
    async function copyTurn(t, btn) {
      // 复制只要她的话本身，不带开头的引用
      const text = t.msgs.filter((m) => m.role === t.role)
        .map((m) => plainText(m.content.map((b) => (b.type === 'text' && !b.ctx && b.text ? Object.assign({}, b, { text: stripQuote(b.text) }) : b))))
        .filter(Boolean).join('\n\n');
      const ok = await copyText(text);
      btn.innerHTML = ok ? ICON.check : ICON.cross; btn.classList.add(ok ? 'copied' : 'failed');
      btn.title = ok ? '已复制' : '没复制成功';
      setTimeout(() => { btn.innerHTML = ICON.copy; btn.classList.remove('copied', 'failed'); btn.title = '复制'; }, 1500);
    }
    // 切换版本：服务器记下选中的那一支（另一端也会跟着换），下面整段换成那一支上次看的路径
    async function switchTo(t, dir) {
      const m0 = t.msgs[0]; const sibs = m0.siblings || [];
      const target = sibs[sibs.indexOf(m0.id) + dir];
      if (target == null) return;
      const box = $('#messages');
      const before = t.el.getBoundingClientRect().top;
      const view = sendView;
      const data = await apiJson('/api/sessions/' + state.sessionId + '/select?images=ref', { method: 'POST', body: JSON.stringify({ message_id: target }) });
      if (sendView !== view || !currentLogin() || state.busy) return;
      if (!data || !Array.isArray(data.messages)) throw new Error('服务器返回的消息格式不对');
      // 返回的是完整路径（不分页）：整段重画，上面没有更早的了；屏幕上只加载过后半段时轮的序号会变，按消息编号找回切到的那一轮
      state.hasMore = false; cancelOlder();
      renderPath(data.messages); state.sig = data.sig;
      const nt = state.turns.find((x) => x.ids.includes(target));
      if (nt) { box.scrollTop += nt.el.getBoundingClientRect().top - before; const b = nt.acts && nt.acts.querySelector(dir < 0 ? '.prev' : '.next'); if (b && !b.disabled) b.focus({ preventScroll: true }); }
    }
    // 编辑用户的话：就地变成输入框；保存 = 同一父消息下新的一条（旧的那支留着，能用「‹ ›」切回去）
    function startEdit(t) {
      if (state.editing) cancelEdit();
      const m0 = t.msgs[0];
      state.editing = t;
      t.el.classList.add('editing');
      const box = document.createElement('div'); box.className = 'edit-box';
      box.innerHTML = '<textarea rows="2" aria-label="编辑这句话"></textarea>' +
        '<div class="edit-btns"><button type="button" class="cancel">取消</button><button type="button" class="save">发送</button></div>';
      const ta = box.querySelector('textarea');
      // 带引用的话：输入框里只放她自己的话，引用原样留着
      const raw = plainText(m0.content); const q = splitQuote(raw);
      ta.value = q ? q.body : raw;
      const save = () => { if (ta.value.trim()) saveEdit(t, (q ? q.prefix : '') + ta.value); };
      box.querySelector('.cancel').onclick = cancelEdit;
      box.querySelector('.save').onclick = save;
      ta.addEventListener('keydown', (e) => {
        if (e.key === 'Escape') { e.preventDefault(); cancelEdit(); }
        if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); save(); }
      });
      t.el.insertBefore(box, t.acts || null);
      ta.focus(); ta.setSelectionRange(ta.value.length, ta.value.length);
    }
    function cancelEdit() {
      const t = state.editing; if (!t) return;
      state.editing = null;
      t.el.classList.remove('editing');
      const box = t.el.querySelector('.edit-box'); if (box) box.remove();
    }
    async function saveEdit(t, text) {
      if (state.busy || remoteBusy || !text.trim()) return;
      const m0 = t.msgs[0];
      if (text === plainText(m0.content)) return cancelEdit();
      let images = m0.content.filter((b) => b.type === 'image');
      // 历史里的图只是引用（images=ref）：先把原图取回来转成 base64，跟原来一样带着发（2026-12-29）
      if (images.some((b) => b.ref)) {
        const save = t.el.querySelector('.edit-box .save'); if (save) save.disabled = true;
        try { images = await Promise.all(images.map(fullImage)); }
        catch (err) { if (save) save.disabled = false; note('图片没取回来，这次没发出去：' + err.message, 'err'); return; }
        if (save) save.disabled = false;
        if (state.editing !== t || state.busy || remoteBusy || !t.el.isConnected) return; // 等的时候取消了编辑或者屏幕变了
      }
      state.editing = null;
      converse({ content: images.length ? images.concat([{ type: 'text', text }]) : text, display: text, parentId: m0.parent_id ?? null, cutFrom: state.turns.indexOf(t), edit: true });
    }
    // 重新发送（用户的话）/ 重新生成（助手的回复）：都是在那句话下面再要一条助手回复，旧回复留着
    function resend(t) {
      converse({ regenerate: true, parentId: t.msgs[0].id, cutFrom: state.turns.indexOf(t) + 1 });
    }
    function regenerate(t) {
      const p = t.msgs[0].parent_id;
      if (p == null) return;
      converse({ regenerate: true, parentId: p, cutFrom: state.turns.indexOf(t) });
    }



