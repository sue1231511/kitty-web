// ===== chat/06-tools.js：工具调用：折叠成「已浏览网页」、每一步、截图、打字中三个点 =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
    // ---------- 工具调用：一段连续的工具折叠成一行灰字「已浏览网页 ⌄」（参考 Claude 侧边栏） ----------
    // 展开后是细边框圆角框，每步一行（灰字动作 + 深色关键词 + ›），点某一步看它的截图和原始参数。
    // 这一段里最新的一张网页截图在收起时也露在摘要下面（点它跳到那个标签页，跳不了就放大）
    function groupFor() {
      const host = state.cur ? state.cur.el : $('#messages');
      let last = host.lastElementChild;
      if (last && last.classList.contains('acts')) last = last.previousElementSibling;
      if (last && last.classList.contains('tgroup')) return last;
      const g = document.createElement('div');
      g.className = 'tgroup';
      g.innerHTML =
        '<button class="tg-head" type="button" aria-expanded="false">' +
          '<span class="tg-spin" hidden></span><span class="tg-txt"></span><span class="tg-chev">' + ICON.down + '</span>' +
        '</button>' +
        '<div class="tg-list" hidden></div>' +
        '<button class="tg-shot" type="button" hidden title="跳到这个标签页"><img alt="网页截图"></button>';
      const head = g.querySelector('.tg-head');
      head.addEventListener('click', () => {
        const open = !g.classList.contains('open');
        g.classList.toggle('open', open); head.setAttribute('aria-expanded', String(open));
        g.querySelector('.tg-list').hidden = !open;
      });
      g.querySelector('.tg-shot').addEventListener('click', () => openShot(g._shotStep));
      add(g);
      return g;
    }
    function step(name, input, status) {
      const info = toolInfo(name);
      const g = groupFor();
      const d = document.createElement('div');
      d.className = 'step ' + (status || 'running');
      d.dataset.tool = name || '';
      d.innerHTML =
        '<button class="step-head" type="button">' +
          '<span class="step-ic">' + ICON[info.icon] + '</span>' +
          '<span class="step-txt"><span class="step-verb"></span><span class="step-key"></span></span>' +
          '<span class="step-st"></span><span class="step-chev">' + ICON.chev + '</span>' +
        '</button>' +
        '<div class="step-more"><img class="bc-thumb" alt="" hidden><pre class="step-raw"></pre></div>';
      d.querySelector('.step-head').addEventListener('click', () => d.classList.toggle('open'));
      d.querySelector('.bc-thumb').addEventListener('click', () => openShot(d));
      g.querySelector('.tg-list').appendChild(d);
      setStepInput(d, input);
      setStep(d, status || 'running');
      scroll(); return d;
    }
    // 一步的说法：「动作」灰字 + 「关键词」深色
    function stepWords(d) {
      const info = toolInfo(d.dataset.tool || '');
      const desc = d._desc || '';
      if (desc) {
        const mm = desc.match(/^(打开|读取|点击|输入|滚动|截图|切换到|切换|返回|等待|关闭)\s*(.*)$/);
        if (mm) return { verb: mm[1], key: mm[2] };
        return { verb: '', key: desc };
      }
      return { verb: info.label, key: toolSummary(d._input) };
    }
    // 2026-12-29 用户要求：步骤卡片原样显示助手传的参数，不打码
    function setStepInput(d, input) {
      // 没有参数（{}）就不显示空框
      const empty = !input || (typeof input === 'object' && !Array.isArray(input) && !Object.keys(input).length);
      const raw = empty ? '' : JSON.stringify(input, null, 2);
      d._input = raw ? JSON.parse(raw) : null;
      d.querySelector('.step-raw').textContent = raw || '';
      paintStep(d);
    }
    function paintStep(d) {
      const w = stepWords(d);
      d.querySelector('.step-verb').textContent = w.verb;
      d.querySelector('.step-key').textContent = w.key;
      updateGroup(d.closest('.tgroup'));
    }
    // 浏览器步骤的界面信息：描述、小截图（只给用户看，不发给模型）、tab_id（点截图跳过去）
    function setStepUi(d, ui) {
      if (!d || !ui) return;
      if (ui.desc) d._desc = ui.desc;
      if (Number.isInteger(ui.tab_id)) d._tab = ui.tab_id;
      paintStep(d);
      if (ui.thumb) {
        shrink(ui.thumb).then((src) => {
          d._thumb = src;
          const img = d.querySelector('.bc-thumb'); img.src = src; img.hidden = false;
          updateGroup(d.closest('.tgroup')); scroll();
        }).catch(() => {});
      }
    }
    function updateGroup(g) {
      if (!g) return;
      const steps = [...g.querySelectorAll('.step')];
      const running = steps.find((x) => x.classList.contains('running'));
      const errs = steps.filter((x) => x.classList.contains('error')).length;
      const txt = g.querySelector('.tg-txt');
      g.querySelector('.tg-spin').hidden = !running;
      g.classList.toggle('running', !!running);
      if (running) {
        const w = stepWords(running);
        txt.textContent = '正在' + (w.verb || '') + (w.key ? (w.verb ? ' ' : '') + w.key : (w.verb ? '' : '处理')) + '…';
      } else {
        const allBrowser = steps.length && steps.every((x) => BROWSER_TOOL.test(x.dataset.tool || ''));
        txt.textContent = (allBrowser ? '已浏览网页' : '用了 ' + steps.length + ' 个工具') + (errs ? '（' + errs + ' 步没成功）' : '');
      }
      // 最新的一张截图露在外面
      const withShot = steps.filter((x) => x._thumb).pop();
      const shot = g.querySelector('.tg-shot');
      if (withShot) {
        g._shotStep = withShot;
        shot.querySelector('img').src = withShot._thumb; shot.hidden = false;
        shot.title = withShot._tab != null && o.openTab ? '跳到这个标签页' : '放大看';
      } else shot.hidden = true;
    }
    async function openShot(d) {
      if (!d || !d._thumb) return;
      if (d._tab != null && o.openTab) {
        const r = await Promise.resolve(o.openTab(d._tab)).catch((e) => ({ ok: false, error: e.message }));
        if (!r || r.ok !== false) return;
      }
      // 跳不了（普通网页里，或标签页已经关了）：放大看
      const lb = document.createElement('div'); lb.className = 'lightbox'; lb.tabIndex = -1;
      lb.innerHTML = '<img alt="网页截图">'; lb.querySelector('img').src = d._thumb;
      const close = () => lb.remove();
      lb.addEventListener('click', close); lb.addEventListener('keydown', (e) => { if (e.key === 'Escape') close(); });
      document.body.appendChild(lb); lb.focus();
    }
    // 缩略图缩小一点再放进页面（截图原图很大）
    function shrink(dataUrl) {
      return new Promise((resolve) => {
        const im = new Image();
        im.onload = () => {
          try {
            const w = Math.min(560, im.naturalWidth || 560);
            const h = Math.round((im.naturalHeight || 1) * w / (im.naturalWidth || 1));
            const c = document.createElement('canvas'); c.width = w; c.height = h;
            c.getContext('2d').drawImage(im, 0, 0, w, h);
            resolve(c.toDataURL('image/jpeg', 0.7));
          } catch { resolve(dataUrl); }
        };
        im.onerror = () => resolve(dataUrl);
        im.src = dataUrl;
      });
    }
    // 存下来的工具结果里找 tab_id（给历史里的步骤配跳转）
    function tabIdFromResult(b) {
      const t = typeof b.content === 'string' ? b.content : (b.content || []).map((x) => (x.type === 'text' ? x.text : '')).join('\n');
      const m = t.match(/"tab_id":\s*(\d+)/) || t.match(/^标签页[：:]\s*(\d+)/m) || t.match(/标签页 (\d+) 的截图/);
      return m ? Number(m[1]) : null;
    }
    function setStep(d, status) {
      if (!d) return;
      d.classList.remove('running', 'done', 'error');
      d.classList.add(status);
      d.querySelector('.step-st').innerHTML = status === 'done' ? ICON.check : status === 'error' ? ICON.cross : '';
      updateGroup(d.closest('.tgroup'));
    }
    function renderStored(m, steps) {
      for (const b of m.content) {
        if (b.type === 'text' && b.ctx) { if (b.call) callBubble(b.call); continue; } // 随消息发给模型的上下文（如交给助手的标签页），不显示；通话结果画成通话气泡
        if (b.type === 'text' && b.text) {
          // 助手的话按空行拆成几条；用户分开发的每一句本来就各是一段（一条消息里的几个 text 块）
          if (m.role === 'assistant') for (const c of splitChunks(b.text)) { const d = bubble('assistant'); d.innerHTML = asstHtml(c); }
          else {
            const fm = b.text.match(FILE_RE);
            if (fm) fileBubble(m.role, fm[1], null);
            else userTextBubble(m.role, b.text);
          }
        }
        else if (b.type === 'image' && b.source && b.source.data) imageBubble(m.role, 'data:' + (b.source.media_type || 'image/jpeg') + ';base64,' + b.source.data);
        else if (b.type === 'image' && b.ref) refImageBubble(m.role, b); // 网页拿到的是图片引用，原图按需取（2026-12-29）
        else if (b.type === 'image') { const d = bubble(m.role); d.classList.add('img'); d.textContent = '图片'; }
        else if (b.type === 'gen_image' || b.type === 'sticker' || b.type === 'secret_req') renderMediaBlock(b);
        else if (b.type === 'tool_use' && MEDIA_TOOL.test(b.name || '')) continue; // 画图 / 表情包不显示成步骤
        else if (b.type === 'tool_use') { const d = step(b.name, b.input, 'done'); steps[b.id] = d; }
        else if (b.type === 'tool_result') {
          const d = steps[b.tool_use_id];
          if (b.is_error) setStep(d, 'error');
          else if (d) {
            const id = tabIdFromResult(b); if (id != null) d._tab = id;
            // 历史标题、URL、描述也可能包含旧插件回显的内容，不拿来生成步骤文案。
          }
        }
      }
    }
    // 通话气泡（2026-12-22 改成像 QQ，替换原来居中的一行小字）：服务器把通话结果写成一条 ctx 备注（带 call），
    //   谁打的就画在谁那边——她打出去（dir=out）在右边、她的气泡样式；助手打来（没有 dir 的旧记录也算）在左边、助手的样式。
    //   电话图标 + 一行字：通话时长 mm:ss / 已取消 / 已拒绝（助手打来她挂了）/ 未接听 / 语音通话（时长不明）。点一下再打给助手
    function callBubble(c) {
      const out = c.dir === 'out';
      const d = bubble(out ? 'user' : 'assistant');
      d.classList.add('call');
      if (c.result) d.classList.add(c.result);
      const p2 = (n) => String(n).padStart(2, '0');
      const mmss = (s) => (s >= 3600 ? Math.floor(s / 3600) + ':' + p2(Math.floor(s % 3600 / 60)) : p2(Math.floor(s / 60))) + ':' + p2(s % 60);
      const what = c.result === 'missed' ? '未接听' : c.result === 'declined' ? '已拒绝' : c.result === 'cancelled' ? '已取消'
        : c.duration_s != null ? '通话时长 ' + mmss(c.duration_s) : '语音通话';
      d.innerHTML = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M7.2 4.2 9.4 6.9a1.3 1.3 0 0 1 0 1.7L8.2 10a10.6 10.6 0 0 0 5.8 5.8l1.4-1.2a1.3 1.3 0 0 1 1.7 0l2.7 2.2c.6.5.6 1.4.1 2l-1.1 1.2c-.8.8-2 1.1-3.1.7A16.3 16.3 0 0 1 4.3 10.4c-.4-1.1-.1-2.3.7-3.1l1.2-1.1c.6-.5 1.5-.5 2 .1z"/></svg><span></span>';
      d.querySelector('span').textContent = what;
      d.title = (out ? `你打给${BR.assistantName}` : `${BR.assistantName}打来的`) + (c.at ? ' · ' + fullTime(c.at) : '') + ` · 点一下再打给${BR.assistantPronoun}`;
      d.setAttribute('role', 'button'); d.tabIndex = 0;
      const again = () => { if (window.KittyCall && !window.KittyCall.inCall()) window.KittyCall.open(); };
      d.addEventListener('click', again);
      d.addEventListener('keydown', (e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); again(); } });
      return d;
    }
    function typing() {
      const d = document.createElement('div'); d.className = 'typing'; d.setAttribute('aria-label', `${BR.assistantName}在想`);
      d.innerHTML = '<i></i><i></i><i></i>';
      add(d); scroll(); return d;
    }








