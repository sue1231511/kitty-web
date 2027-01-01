// ===== chat/10c-quote.js：回复（引用）某一个气泡：气泡上的小菜单（回复 / 复制）、输入框上方的引用条 =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
// 像 QQ：电脑上右键某个气泡、手机上长按某个气泡（约 0.45 秒，手指一动/一滑就不算），弹出小菜单「回复 / 复制」。
// 点「回复」：输入框上方出现一条小引用，只有这一个气泡的话（图片是 [图片]，前 40 来字，右边 × 取消）。
// （2026-12-21 用户：原来操作行里的「回复」引用整轮，用不上，改成一个气泡一个气泡地回）
// 发送时把引用写在这句话开头（格式见 05-render.js 的 QUOTE_RE），模型看到的就是「> 引用：助手说「……」」+ 她的话。
// 屏幕上她的气泡顶上一行淡色小引用块；存的就是这段文字，刷新后照样认得出来（不改数据库、不改网关）
    const QUOTE_MAX = 200;  // 引用最多带这么多字给模型
    const QUOTE_SHOW = 40;  // 引用条上显示这么多字
    const LONG_PRESS = 450; // 长按多久算数（毫秒）
    let quoting = null;     // { who: '助手' | '用户', text: 压成一行的被引用内容 }
    const qbar = document.createElement('div');
    qbar.id = 'quote-bar'; qbar.hidden = true;
    qbar.innerHTML = '<span class="qb-ic">' + ICON.reply + '</span><img class="qb-th" alt="" hidden><span class="qb-t"></span>' +
      '<button type="button" class="qb-x" title="取消引用" aria-label="取消引用">' + ICON.cross + '</button>';
    (function placeBar() {
      const ib = $('#inputbox'); if (!ib) return;
      const before = $('#attach-strip') || $('#composer');
      if (before && before.parentNode === ib) ib.insertBefore(qbar, before); else ib.insertBefore(qbar, ib.firstChild);
    })();
    qbar.querySelector('.qb-x').addEventListener('click', () => { clearQuote(); $('#input').focus(); });
    $('#input').addEventListener('keydown', (e) => { if (e.key === 'Escape' && quoting) { e.preventDefault(); clearQuote(); } });

    const oneLine = (s) => String(s || '').replace(/\s+/g, ' ').trim();
    // 一个气泡里的字（不带她自己引用的那一小块）；段落、换行之间留个空，免得两段粘在一起
    function bubbleText(el) {
      const c = el.cloneNode(true);
      c.querySelectorAll('.quote').forEach((q) => q.remove());
      c.querySelectorAll('br').forEach((b) => b.replaceWith('\n'));
      c.querySelectorAll('p, li, pre, div, h1, h2, h3, h4, h5, h6, blockquote, tr').forEach((b) => b.append('\n'));
      return c.textContent.replace(/\n{3,}/g, '\n\n').trim();
    }
    // 这个气泡能引用的内容：图片 → [图片]，文件 → [文件：名字]，文字 → 压成一行
    // 助手画的图 / 发的表情包（06b-media.js 的 tagMedia 记的）：label 显示在引用条上，text 发给模型，desc 给「复制」
    function mediaQuote(el) {
      const k = el.dataset ? el.dataset.qkind : '';
      if (k !== 'gen' && k !== 'sticker') return null;
      const title = el.dataset.qtitle || '', desc = el.dataset.qdesc || '';
      if (k === 'sticker') return { label: '[表情包]', text: desc ? '[表情包：' + desc + ']' : '[表情包]', desc };
      const t = title ? '《' + title + '》' : '';
      return { label: '[图片' + t + ']', text: '[你画的图' + t + (desc ? '：' + desc : '') + ']', desc: (title ? '《' + title + '》' : '') + desc };
    }
    // 图片气泡里的小缩略图（已加载出来的才有）
    function bubbleThumb(el) { const im = el.querySelector('img'); return im && im.src ? im.src : ''; }
    function bubbleQuoteText(el) {
      const mq = mediaQuote(el); if (mq) return mq.text;
      if (el.classList.contains('pic') || el.classList.contains('img')) return '[图片]';
      if (el.classList.contains('file')) { const b = el.querySelector('.file-chip b'); return '[文件：' + (b ? b.textContent : '') + ']'; }
      return oneLine(bubbleText(el));
    }
    const bubbleWho = (el) => (el.classList.contains('user') ? `${BR.userRef}` : `${BR.assistantName}`);
    function setQuote(q) {
      quoting = q && q.text ? q : null;
      qbar.hidden = !quoting;
      if (!quoting) return;
      const shown = quoting.label || quoting.text;
      const s = shown.length > QUOTE_SHOW ? shown.slice(0, QUOTE_SHOW) + '…' : shown;
      qbar.querySelector('.qb-t').textContent = quoting.who + '：' + s;
      // 引用的是图 / 表情包：文字前面放一个小缩略图
      const th = qbar.querySelector('.qb-th');
      if (quoting.thumb) { th.src = quoting.thumb; th.hidden = false; } else { th.hidden = true; th.removeAttribute('src'); }
      qbar.title = quoting.who + '：' + quoting.text.slice(0, QUOTE_MAX);
    }
    function clearQuote() { setQuote(null); }
    // 回复某一个气泡
    function startReply(el) {
      const text = bubbleQuoteText(el);
      if (!text) return;
      const mq = mediaQuote(el), isPic = !!mq || el.classList.contains('pic');
      setQuote({ who: bubbleWho(el), text, label: mq ? mq.label : '', thumb: isPic ? bubbleThumb(el) : '' });
      $('#input').focus();
    }
    // 发送时取走引用，变成这句话开头的那一行
    function takeQuote() {
      if (!quoting) return '';
      const q = quoting; clearQuote();
      const s = q.text.length > QUOTE_MAX ? q.text.slice(0, QUOTE_MAX) + '…' : q.text;
      return '> 引用：' + q.who + '说「' + s + '」\n\n';
    }

    // ---------- 气泡上的小菜单：右键 / 长按 ----------
    // 只管消息区里的气泡（.turn 下的 .msg）；编辑框、工具步骤、空白处都照旧用浏览器自己的菜单
    function bubbleAt(target) {
      const el = target && target.closest ? target.closest('.msg') : null;
      if (!el || !el.parentNode || !el.parentNode.classList || !el.parentNode.classList.contains('turn')) return null;
      if (!(el.classList.contains('user') || el.classList.contains('assistant'))) return null;
      if (el.classList.contains('call')) return null; // 通话气泡：点一下是回拨，不出回复 / 复制菜单（2026-12-22）
      return el.closest('#messages') ? el : null;
    }
    const bmenu = document.createElement('div');
    bmenu.id = 'bubble-menu'; bmenu.setAttribute('role', 'menu'); bmenu.hidden = true;
    bmenu.innerHTML =
      '<button type="button" role="menuitem" class="bm-reply">' + ICON.reply + '<span>回复</span></button>' +
      '<button type="button" role="menuitem" class="bm-copy">' + ICON.copy + '<span>复制</span></button>';
    document.body.appendChild(bmenu);
    let menuFor = null, menuSel = '', menuAt = 0;
    function openMenu(el, x, y) {
      menuFor = el; menuAt = Date.now();
      // 电脑上先选了气泡里的一段字再右键：「复制」就复制选中的那段
      const sel = window.getSelection ? window.getSelection() : null;
      menuSel = sel && !sel.isCollapsed && el.contains(sel.anchorNode) && el.contains(sel.focusNode) ? sel.toString() : '';
      // 图片：没有字可复制，藏起「复制」；助手的图 / 表情包有描述，「复制」复制描述
      const mq = mediaQuote(el);
      bmenu.querySelector('.bm-copy').hidden = mq ? !mq.desc : (el.classList.contains('pic') || el.classList.contains('img'));
      bmenu.hidden = false;
      // 2026-12-22：跟着鼠标 / 手指——菜单左上角在右键（长按）的位置；右边放不下就往左翻，底下放不下就往上翻，不出屏幕。
      // 不自动聚焦，免得出橙圈。没给坐标时（兜底）用气泡左上角
      const vw = window.innerWidth, vh = window.innerHeight;
      const w = bmenu.offsetWidth || 140, h = bmenu.offsetHeight || 100;
      if (x == null || y == null) { const r = el.getBoundingClientRect(); x = r.left; y = r.top; }
      let left = x, top = y;
      if (left + w > vw - 6) left = x - w;
      if (top + h > vh - 6) top = y - h;
      bmenu.style.left = Math.max(6, Math.min(left, vw - w - 6)) + 'px';
      bmenu.style.top = Math.max(6, Math.min(top, vh - h - 6)) + 'px';
    }
    function closeMenu() { if (bmenu.hidden) return; bmenu.hidden = true; menuFor = null; menuSel = ''; }
    bmenu.addEventListener('contextmenu', (e) => e.preventDefault());
    bmenu.querySelector('.bm-reply').addEventListener('click', () => { const el = menuFor; closeMenu(); if (el) startReply(el); });
    bmenu.querySelector('.bm-copy').addEventListener('click', () => {
      const el = menuFor, s = menuSel; closeMenu();
      if (!el) return;
      const mq = mediaQuote(el);
      copyText(mq ? mq.desc : (s || (el.classList.contains('file') ? bubbleQuoteText(el) : bubbleText(el))));
    });
    // 点别处、按 Esc、滚动、窗口变化都收起
    document.addEventListener('pointerdown', (e) => { if (!bmenu.hidden && !bmenu.contains(e.target)) closeMenu(); }, true);
    document.addEventListener('keydown', (e) => { if (e.key === 'Escape' && !bmenu.hidden) { e.preventDefault(); closeMenu(); } });
    $('#messages').addEventListener('scroll', closeMenu, { passive: true });
    window.addEventListener('resize', closeMenu);
    window.addEventListener('blur', closeMenu);

    // 电脑：右键气泡 → 我们的菜单（只在气泡上不出浏览器自己的菜单）
    // 安卓长按也会发 contextmenu：长按计时器已经弹过菜单的就不再弹第二次
    $('#messages').addEventListener('contextmenu', (e) => {
      const el = bubbleAt(e.target); if (!el) return;
      e.preventDefault();
      if (lp) { dropSelection(); if (lp.fired) return; } // 手指按着的：长按那边负责弹
      if (!bmenu.hidden && menuFor === el && Date.now() - menuAt < 800) return;
      openMenu(el, e.clientX, e.clientY);
    });
    // 手机：长按约 0.45 秒；手指挪动超过 10px、页面滚动、松手早了都不算
    let lp = null; // { el, x, y, timer, fired }
    function dropSelection() { try { const s = window.getSelection(); if (s && !s.isCollapsed) s.removeAllRanges(); } catch { /* 没选区就算了 */ } }
    function cancelPress() { if (lp) { clearTimeout(lp.timer); if (!lp.fired) lp = null; } }
    $('#messages').addEventListener('touchstart', (e) => {
      if (lp) { clearTimeout(lp.timer); lp = null; }
      if (e.touches.length !== 1) return;
      const el = bubbleAt(e.target); if (!el) return;
      const p = e.touches[0];
      lp = { el, x: p.clientX, y: p.clientY, fired: false };
      lp.timer = setTimeout(() => {
        if (!lp || lp.el !== el) return;
        lp.fired = true;
        // 长按出来的字词选区会盖住菜单，收掉；要复制用菜单里的「复制」
        dropSelection();
        if (navigator.vibrate) { try { navigator.vibrate(10); } catch { /* 不支持就算了 */ } }
        openMenu(el, lp.x, lp.y);
      }, LONG_PRESS);
    }, { passive: true });
    $('#messages').addEventListener('touchmove', (e) => {
      if (!lp || lp.fired) return;
      const p = e.touches[0];
      if (!p || Math.abs(p.clientX - lp.x) > 10 || Math.abs(p.clientY - lp.y) > 10) cancelPress();
    }, { passive: true });
    $('#messages').addEventListener('scroll', () => { if (lp && !lp.fired) cancelPress(); }, { passive: true });
    $('#messages').addEventListener('touchcancel', () => { if (lp) { clearTimeout(lp.timer); lp = null; } }, { passive: true });
    $('#messages').addEventListener('touchend', (e) => {
      if (!lp) return;
      clearTimeout(lp.timer);
      // 长按弹了菜单：这次松手不算点击（不然图片会跟着放大、手机还会接着弹自己的菜单）
      if (lp.fired && e.cancelable) e.preventDefault();
      const fired = lp.fired; lp = null;
      if (fired) { suppressClick = Date.now(); dropSelection(); }
    });
    let suppressClick = 0;
    $('#messages').addEventListener('click', (e) => {
      if (suppressClick && Date.now() - suppressClick < 600) { e.stopPropagation(); e.preventDefault(); }
      suppressClick = 0;
    }, true);

