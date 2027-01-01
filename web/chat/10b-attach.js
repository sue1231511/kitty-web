// ===== chat/10b-attach.js：发图片和文件（回形针、粘贴、拖进来） =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
// 图片：缩到长边 1568px、转成 JPEG，作为 image 块发给助手；
// 文字类文件（txt、md、csv、代码……）：读成文字，作为「【文件：名字】」开头的 text 块发过去（界面上画成文件卡片）。
// zip：浏览器里解压，文字文件和目录合成一张卡片，图片当图发（2026-12-24）。
// PDF、Word 这类二进制文件暂时不支持，会提示先截图。
    let atts = []; // 输入框上方待发的附件：{ kind: 'image'|'file', block, url?, name, size? }
    const IMG_MAX = 1568;
    const TEXT_MAX = 200000; // 文字文件最多带这么多字，超出截断
    const TEXT_EXT = /\.(txt|md|markdown|csv|tsv|json|jsonl|log|ya?ml|toml|ini|conf|cfg|env|xml|html?|css|scss|less|js|mjs|cjs|jsx|ts|tsx|vue|svelte|py|rb|php|java|kt|swift|go|rs|c|h|cpp|hpp|cc|cs|m|sh|bash|zsh|ps1|bat|sql|srt|vtt|lrc|tex|rtf|gradle|properties|dockerfile|gitignore)$/i;
    const FILE_RE = /^【文件：(.+?)】\n/;
    const fmtSize = (n) => (n < 1024 ? n + ' B' : n < 1048576 ? (n / 1024).toFixed(n < 10240 ? 1 : 0) + ' KB' : (n / 1048576).toFixed(1) + ' MB');

    function imageToBlock(file) {
      return new Promise((resolve, reject) => {
        const url = URL.createObjectURL(file);
        const im = new Image();
        im.onload = () => {
          const k = Math.min(1, IMG_MAX / Math.max(im.naturalWidth, im.naturalHeight));
          const w = Math.max(1, Math.round(im.naturalWidth * k)), h = Math.max(1, Math.round(im.naturalHeight * k));
          const c = document.createElement('canvas'); c.width = w; c.height = h;
          const g = c.getContext('2d'); g.fillStyle = '#fff'; g.fillRect(0, 0, w, h); g.drawImage(im, 0, 0, w, h);
          URL.revokeObjectURL(url);
          const dataUrl = c.toDataURL('image/jpeg', 0.85);
          resolve({ url: dataUrl, block: { type: 'image', source: { type: 'base64', media_type: 'image/jpeg', data: dataUrl.split(',')[1] } } });
        };
        im.onerror = () => { URL.revokeObjectURL(url); reject(new Error('这张图打不开')); };
        im.src = url;
      });
    }
    // 2026-12-24 zip：在浏览器里直接解压（不用第三方库，解压用 Chrome 自带的 DecompressionStream）。
    // 里面的文字类文件连同目录结构合成一张文件卡片发过去；图片当图发（受 10 张上限）；其他二进制只列名字。
    // 跳过 __MACOSX、.git、node_modules；单个文件超过 2 MB 不读；文字合计最多 TEXT_MAX 字。
    const ZIP_SKIP = /(^|\/)(__MACOSX|\.git|node_modules|\.DS_Store)(\/|$)/;
    const IMG_EXT = /\.(png|jpe?g|gif|webp|bmp)$/i;
    function zipName(bytes, utf8) {
      if (utf8) return new TextDecoder('utf-8').decode(bytes);
      try { return new TextDecoder('utf-8', { fatal: true }).decode(bytes); } catch { /* Windows 自带压缩常是 GBK */ }
      try { return new TextDecoder('gbk').decode(bytes); } catch { return new TextDecoder('utf-8').decode(bytes); }
    }
    async function inflateRaw(u8) {
      const ds = new DecompressionStream('deflate-raw');
      const out = new Response(new Blob([u8]).stream().pipeThrough(ds));
      return new Uint8Array(await out.arrayBuffer());
    }
    async function readZip(file) {
      const buf = new Uint8Array(await file.arrayBuffer());
      const dv = new DataView(buf.buffer);
      let eocd = -1;
      for (let i = buf.length - 22; i >= Math.max(0, buf.length - 65557); i--) { if (dv.getUint32(i, true) === 0x06054b50) { eocd = i; break; } }
      if (eocd < 0) throw new Error('不是有效的 zip');
      const count = dv.getUint16(eocd + 10, true);
      let p = dv.getUint32(eocd + 16, true);
      const entries = [];
      for (let k = 0; k < count; k++) {
        if (dv.getUint32(p, true) !== 0x02014b50) break;
        const flags = dv.getUint16(p + 8, true), method = dv.getUint16(p + 10, true);
        const csize = dv.getUint32(p + 20, true), usize = dv.getUint32(p + 24, true);
        const nlen = dv.getUint16(p + 28, true), xlen = dv.getUint16(p + 30, true), clen = dv.getUint16(p + 32, true);
        const loff = dv.getUint32(p + 42, true);
        const name = zipName(buf.subarray(p + 46, p + 46 + nlen), !!(flags & 0x800));
        entries.push({ name, method, csize, usize, loff, enc: !!(flags & 1) });
        p += 46 + nlen + xlen + clen;
      }
      return { buf, dv, entries };
    }
    async function zipData(z, e) {
      const lo = e.loff;
      if (z.dv.getUint32(lo, true) !== 0x04034b50) throw new Error('坏的条目');
      const start = lo + 30 + z.dv.getUint16(lo + 26, true) + z.dv.getUint16(lo + 28, true);
      const raw = z.buf.subarray(start, start + e.csize);
      if (e.method === 0) return raw;
      if (e.method === 8) return inflateRaw(raw);
      throw new Error('不支持的压缩方式');
    }
    async function addZip(f, atts, note) {
      const z = await readZip(f);
      const files = z.entries.filter((e) => !e.name.endsWith('/') && !ZIP_SKIP.test(e.name));
      const tree = [], texts = [], skipped = [];
      let total = 0, cut = false, imgs = 0;
      for (const e of files) {
        tree.push(e.name);
        if (e.enc) { skipped.push(e.name + '（加密）'); continue; }
        if (e.usize > 2 * 1048576) { skipped.push(e.name + '（太大）'); continue; }
        const isImg = IMG_EXT.test(e.name);
        const isText = TEXT_EXT.test(e.name) || /\.svg$/i.test(e.name) || !/\.[^/]+$/.test(e.name.split('/').pop());
        if (!isImg && !isText) { skipped.push(e.name); continue; }
        let data;
        try { data = await zipData(z, e); } catch (err) { skipped.push(e.name + '（' + err.message + '）'); continue; }
        if (isImg) {
          if (atts.filter((a) => a.kind === 'image').length >= 10) { skipped.push(e.name + '（图片超过 10 张）'); continue; }
          const ext = e.name.split('.').pop().toLowerCase();
          const type = 'image/' + (ext === 'jpg' ? 'jpeg' : ext);
          try { const r = await imageToBlock(new File([data], e.name, { type })); atts.push({ kind: 'image', block: r.block, url: r.url, name: e.name }); imgs++; }
          catch { skipped.push(e.name + '（图打不开）'); }
          continue;
        }
        if (data.includes(0)) { skipped.push(e.name); continue; }
        let t = new TextDecoder('utf-8').decode(data);
        if (cut) { skipped.push(e.name + '（超出字数）'); continue; }
        if (total + t.length > TEXT_MAX) { t = t.slice(0, Math.max(0, TEXT_MAX - total)); cut = true; }
        total += t.length;
        texts.push('--- ' + e.name + ' ---\n```\n' + t + '\n```');
      }
      const name = f.name || '压缩包.zip';
      let body = '【文件：' + name + '】\n压缩包里的文件（' + tree.length + ' 个）：\n' + tree.join('\n') + '\n\n' + texts.join('\n\n');
      if (skipped.length) body += '\n\n（没带内容的：' + skipped.slice(0, 80).join('、') + (skipped.length > 80 ? ' 等' : '') + '）';
      if (cut) body += '\n（文字太多，只带了前 ' + TEXT_MAX + ' 个字）';
      atts.push({ kind: 'file', name, size: f.size, block: { type: 'text', text: body } });
      if (!texts.length && !imgs) note('「' + name + '」里没有能读的文字或图片，只发了文件列表', 'muted');
    }
    // 图片要先压缩，需要一点时间：这期间点发送，等处理完再发（不然附件会掉队）
    let attWork = Promise.resolve(); let attWorking = 0;
    function addFiles(list) {
      attWorking++;
      const files = atts, view = sendView;
      const notify = (text, cls) => { if (sendView === view) note(text, cls); };
      attWork = attWork.then(() => addFilesNow(list, files, notify)).finally(() => { attWorking--; });
      return attWork;
    }
    async function addFilesNow(list, atts, note) {
      for (const f of list) {
        try {
          if (/^image\//.test(f.type)) {
            if (atts.filter((a) => a.kind === 'image').length >= 10) { note('一次最多带 10 张图', 'muted'); continue; }
            const r = await imageToBlock(f);
            atts.push({ kind: 'image', block: r.block, url: r.url, name: f.name || '图片' });
          } else if (/\.zip$/i.test(f.name) || /zip/.test(f.type)) {
            await addZip(f, atts, note);
          } else if (/^text\//.test(f.type) || TEXT_EXT.test(f.name) || /json|xml|javascript|yaml|csv/.test(f.type)) {
            let t = await f.text();
            if (t.includes('\u0000')) throw new Error('看起来不是文字文件');
            const cut = t.length > TEXT_MAX; if (cut) t = t.slice(0, TEXT_MAX);
            const name = f.name || '文件';
            atts.push({ kind: 'file', name, size: f.size, block: { type: 'text', text: '【文件：' + name + '】\n```\n' + t + '\n```' + (cut ? '\n（文件太长，只带了前 ' + TEXT_MAX + ' 个字）' : '') } });
          } else {
            note('「' + (f.name || '这个文件') + '」现在还发不了：能发图片、文字类文件（txt、md、表格 csv、代码）和 zip。PDF、Word 先截图发给我', 'muted');
          }
        } catch (err) { note('「' + (f.name || '文件') + '」没加上：' + err.message, 'muted'); }
      }
      paintAtts();
    }
    function fileChip(name, size) {
      const d = document.createElement('div'); d.className = 'file-chip';
      d.innerHTML = '<span class="fc-ic">' + ICON.read + '</span><span class="fc-t"><b></b><small></small></span>';
      d.querySelector('b').textContent = name; d.querySelector('small').textContent = size != null ? fmtSize(size) : '文件';
      return d;
    }
    function paintAtts() {
      const strip = $('#attach-strip'); if (!strip) return;
      strip.innerHTML = ''; strip.hidden = !atts.length;
      atts.forEach((a, i) => {
        const it = document.createElement('div'); it.className = 'att ' + a.kind;
        if (a.kind === 'image') { const im = document.createElement('img'); im.src = a.url; im.alt = a.name; it.appendChild(im); }
        else it.appendChild(fileChip(a.name, a.size));
        const x = document.createElement('button'); x.type = 'button'; x.className = 'att-del'; x.setAttribute('aria-label', '去掉'); x.innerHTML = ICON.cross;
        x.addEventListener('click', () => { atts.splice(i, 1); paintAtts(); });
        it.appendChild(x); strip.appendChild(it);
      });
      syncButtons();
    }
    function takeAtts() { const a = atts.splice(0); paintAtts(); return a; }
    // 气泡：图片缩略图（点开放大）、文件卡片
    function imageBubble(role, src, size) {
      const d = bubble(role); d.classList.add('pic');
      const im = document.createElement('img'); im.alt = '图片'; im.loading = 'lazy';
      // 知道宽高就先占好位置，图慢慢出来时聊天不跳
      if (size && size.width > 0 && size.height > 0) { im.width = size.width; im.height = size.height; }
      if (src) im.src = src;
      d.appendChild(im);
      d.addEventListener('click', () => {
        const big = im.currentSrc || im.src || src; if (!big) return;
        const lb = document.createElement('div'); lb.className = 'lightbox'; lb.tabIndex = -1;
        lb.innerHTML = '<img alt="图片">'; lb.querySelector('img').src = big;
        const close = () => lb.remove();
        lb.addEventListener('click', close); lb.addEventListener('keydown', (e) => { if (e.key === 'Escape') close(); });
        document.body.appendChild(lb); lb.focus();
      });
      return d;
    }
    // 历史消息里的图片引用（服务器 images=ref 给的 {type:'image', ref:{message_id,index}, media_type, width?, height?}）：
    // 原图在要登录的 /api/messages/:id/images/:index。普通网页（Cookie）直接 <img loading="lazy" src>，走浏览器缓存；
    // 插件壳（Bearer）带不了 Cookie，快滚到这张图时再用 api() 拿成 blob 显示。点开大图就是原图（2026-12-29）
    const refImagePath = (ref) => '/api/messages/' + Number(ref.message_id) + '/images/' + Number(ref.index);
    const lazyImgs = typeof IntersectionObserver === 'function' ? new IntersectionObserver((ents) => {
      for (const e of ents) if (e.isIntersecting) { lazyImgs.unobserve(e.target); const f = e.target._load; e.target._load = null; if (f) f(); }
    }, { root: msgBox, rootMargin: '800px 0px' }) : null;
    function refImageBubble(role, b) {
      const p = refImagePath(b.ref);
      const d = imageBubble(role, o.getToken() ? '' : o.apiBase + p, b);
      const im = d.querySelector('img');
      im.addEventListener('error', () => { if (im.getAttribute('src')) { d.classList.remove('pic'); d.classList.add('img'); d.textContent = '图片没加载出来'; } }, { once: true });
      if (o.getToken()) {
        const load = () => authImg(p).then((u) => { im.src = u; }).catch(() => { d.classList.remove('pic'); d.classList.add('img'); d.textContent = '图片没加载出来'; });
        if (lazyImgs) { d._load = load; lazyImgs.observe(d); } else load();
      }
      return d;
    }
    // 编辑 / 重新发送带图的话时要原图：引用 → 取回原图 → 跟刚发时一样的 base64 图片块；本来就是 base64 的原样返回
    async function fullImage(b) {
      if (!b || b.type !== 'image' || !b.ref) return b;
      const res = await api(refImagePath(b.ref));
      if (!res.ok) throw new Error('HTTP ' + res.status);
      const blob = await res.blob();
      const data = await new Promise((resolve, reject) => {
        const r = new FileReader();
        r.onload = () => resolve(String(r.result).split(',')[1] || '');
        r.onerror = () => reject(r.error || new Error('图片读不出来'));
        r.readAsDataURL(blob);
      });
      if (!data) throw new Error('图片是空的');
      return { type: 'image', source: { type: 'base64', media_type: b.media_type || blob.type || 'image/jpeg', data } };
    }
    function fileBubble(role, name, size) { const d = bubble(role); d.classList.add('file'); d.appendChild(fileChip(name, size)); return d; }
    function paintAttBubble(role, a) {
      if (a.kind === 'image') imageBubble(role, a.url);
      else fileBubble(role, a.name, a.size);
    }
    // + 号：点开一排选项（相机 / 照片 / 文件），选一项打开对应的选择器；点别处或按 Esc 收起
    const fileBtn = $('#attach'), menu = $('#attach-menu');
    function setMenu(open) {
      if (!menu) return;
      menu.hidden = !open; fileBtn.setAttribute('aria-expanded', String(open)); fileBtn.classList.toggle('open', open);
    }
    if (fileBtn && menu) {
      fileBtn.addEventListener('click', (e) => { e.stopPropagation(); setMenu(menu.hidden); });
      menu.addEventListener('click', (e) => {
        const b = e.target.closest('[data-pick]'); if (!b) return;
        setMenu(false); const inp = document.getElementById(b.dataset.pick); if (inp) inp.click();
      });
      document.addEventListener('click', (e) => { if (!menu.hidden && !menu.contains(e.target)) setMenu(false); });
      document.addEventListener('keydown', (e) => { if (e.key === 'Escape' && !menu.hidden) setMenu(false); });
    }
    for (const id of ['file', 'file-img', 'file-cam']) {
      const inp = document.getElementById(id); if (!inp) continue;
      inp.addEventListener('change', () => { addFiles([...inp.files]); inp.value = ''; });
    }
    $('#input').addEventListener('paste', (e) => {
      const fs = [...(e.clipboardData && e.clipboardData.files || [])];
      if (fs.length) { e.preventDefault(); addFiles(fs); }
    });
    // 2026-12-24 拖文件：整个页面都能接（以前只有输入框能接，拖到消息区浏览器会直接打开或下载那个文件）
    const dropZone = $('#inputbox') || $('#composer');
    const hasFiles = (e) => !!(e.dataTransfer && [...e.dataTransfer.types].includes('Files'));
    let dragDepth = 0;
    const dropOff = () => { dragDepth = 0; dropZone.classList.remove('drop'); document.body.classList.remove('dragging-file'); };
    document.addEventListener('dragenter', (e) => { if (!hasFiles(e)) return; e.preventDefault(); dragDepth++; dropZone.classList.add('drop'); document.body.classList.add('dragging-file'); });
    document.addEventListener('dragover', (e) => { if (!hasFiles(e)) return; e.preventDefault(); e.dataTransfer.dropEffect = 'copy'; });
    document.addEventListener('dragleave', (e) => { if (!hasFiles(e)) return; dragDepth = Math.max(0, dragDepth - 1); if (!dragDepth) dropOff(); });
    document.addEventListener('drop', (e) => { if (!hasFiles(e)) return; e.preventDefault(); dropOff(); const fs = [...(e.dataTransfer.files || [])]; if (fs.length) addFiles(fs); });
    window.addEventListener('blur', dropOff);


