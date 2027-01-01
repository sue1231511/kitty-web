// ===== chat/06b-media.js：助手画的图（gen_image）和发的表情包（sticker） =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
    // 这两个工具在服务器上执行，界面上不画成「用了 1 个工具」的步骤，只显示图本身
    const MEDIA_TOOL = new RegExp('^(draw_image|send_sticker|' + String(BR.callToolName).replace(/[^\w]/g, '') + '|vault_request)$'); // 打电话也不显示成步骤（来电界面就是它的样子）
    // 图都在要登录的 /api/ 下：用 api()（带 Cookie 或 Bearer）拿成 blob 再显示，CSP 不用放开别的域名
    const mediaUrls = new Map();
    function authImg(p) {
      if (!mediaUrls.has(p)) {
        const pr = api(p).then((r) => { if (!r.ok) throw new Error('HTTP ' + r.status); return r.blob(); }).then((b) => URL.createObjectURL(b));
        pr.catch(() => mediaUrls.delete(p)); // 失败了下次重新拿
        mediaUrls.set(p, pr);
      }
      return mediaUrls.get(p);
    }
    function mediaLightbox(src, alt) {
      if (!src) return;
      const lb = document.createElement('div'); lb.className = 'lightbox'; lb.tabIndex = -1;
      const im = document.createElement('img'); im.alt = alt || '图片'; im.src = src; lb.appendChild(im);
      const close = () => lb.remove();
      lb.addEventListener('click', close); lb.addEventListener('keydown', (e) => { if (e.key === 'Escape') close(); });
      document.body.appendChild(lb); lb.focus();
    }
    // 画图：pending 显示「正在画…」占位并轮询状态，done 换成图（点开大图），failed 显示原因
    // 2026-12-22：给图 / 表情包气泡记下「回复 / 复制」用的内容（10c-quote.js 的 mediaQuote 读）：
    //   kind 'gen' → 引用条显示「[图片《标题》]」，发给模型「[你画的图《标题》：描述]」；kind 'sticker' → 「[表情包]」/「[表情包：描述]」
    function tagMedia(d, kind, title, desc) {
      d.dataset.qkind = kind; d.dataset.qtitle = title || ''; d.dataset.qdesc = String(desc || '').replace(/\s+/g, ' ').trim();
    }
    function paintGen(d, b) {
      d.onclick = null; d.innerHTML = '';
      tagMedia(d, 'gen', b.title, b.prompt);
      if (b.status === 'done') {
        d.className = 'msg assistant pic gen';
        const im = document.createElement('img'); im.alt = b.title || `${BR.assistantName}画的图`; d.appendChild(im);
        authImg('/api/media/' + b.id + '.jpg').then((u) => { im.src = u; scroll(); })
          .catch(() => { d.className = 'msg assistant gen gen-failed'; d.textContent = '图没加载出来，刷新再看看'; });
        d.onclick = () => mediaLightbox(im.src, im.alt);
      } else if (b.status === 'failed') {
        d.className = 'msg assistant gen gen-failed';
        d.textContent = '这张没画成' + (b.title ? '《' + b.title + '》' : '') + (b.error ? '：' + b.error : '');
      } else {
        d.className = 'msg assistant gen gen-pending';
        d.innerHTML = '<span class="gen-spin"></span><span class="gen-txt"></span>';
        d.querySelector('.gen-txt').textContent = '正在画' + (b.title ? '《' + b.title + '》' : '') + '…';
        pollGen(d, b);
      }
    }
    function pollGen(d, b) {
      let n = 0;
      const tick = async () => {
        if (!d.isConnected) return; // 被重画掉了：新画的那个自己会接着问
        n++;
        try {
          const r = await apiJson('/api/images/' + b.id);
          if (r && r.status && r.status !== 'pending') { paintGen(d, Object.assign({}, b, r)); return; }
        } catch { /* 网络不好：下次再问 */ }
        if (n > 80) { const t = d.querySelector('.gen-txt'); if (t) t.textContent = '还没画好…（等太久了，过会儿刷新看看）'; return; }
        setTimeout(tick, document.hidden ? 8000 : 3000);
      };
      setTimeout(tick, 3000);
    }
    // 2026-12-22 表情包出图卡顿：先占好 132×132 的位置（表情库都是 240×240 方图），加载中显示淡色占位，聊天不再跳；
    //   网页版（Cookie 登录）直接 <img src> 走浏览器缓存、边下边显示，不用等整张 fetch 成 blob；插件壳（Bearer）还走 authImg
    function stickerBubble(b) {
      const d = bubble('assistant'); d.className = 'msg assistant sticker loading';
      tagMedia(d, 'sticker', '', b.desc);
      const im = document.createElement('img'); im.alt = b.desc || '表情包'; im.title = b.desc || '';
      im.width = 132; im.height = 132; im.loading = 'eager'; im.decoding = 'async';
      let failed = false;
      const fail = () => { if (failed) return; failed = true; d.classList.remove('loading'); d.classList.add('sticker-err'); d.textContent = '[表情包：' + (b.desc || b.id) + ']'; };
      im.addEventListener('load', () => d.classList.remove('loading'), { once: true });
      d.appendChild(im);
      const p = '/api/sticker/' + encodeURIComponent(b.id);
      if (!o.getToken()) { im.addEventListener('error', fail, { once: true }); im.src = o.apiBase + p; }
      else authImg(p).then((u) => { im.addEventListener('error', fail, { once: true }); im.src = u; }).catch(fail);
      d.onclick = () => { if (!failed) mediaLightbox(im.src, im.alt); };
      return d;
    }
    function renderMediaBlock(b) {
      if (!b) return null;
      if (b.type === 'gen_image') { const d = bubble('assistant'); paintGen(d, b); return d; }
      if (b.type === 'sticker') return stickerBubble(b);
      if (b.type === 'secret_req') return secretCard(b); // 保险柜（06c-vault.js）
      return null;
    }




