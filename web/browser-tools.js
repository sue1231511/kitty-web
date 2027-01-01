// 侧边栏浏览器工具的执行和默认目标选择（由服务器下发）。
// 工具定义（名称/描述/参数）由 /api/tools 下发（server/browser-tools.js）；这里用插件壳的通用基础动作把它们拼出来。
// 加新工具：在 server/browser-tools.js 加定义，在下面 RUNNERS 里用 shell.action(...) 组合基础动作，不用更新插件。
//
// 插件壳的基础动作（chrome-extension/background.js）：
//   标签页：open_url / navigate / list_tabs / switch_tab / close_tab / go_back / go_forward / reload / wait_for_load / wait
//   页面：  read_page / inspect / query / click / hover / type / press_key / select_option / scroll / wait_for
//   其他：  screenshot / thumbnail（0.2.1）/ tab_state（0.2.1）/ permission_status
//   所有目标都须属于插件创建的助手组。按指定编号、附着页、工作页的顺序选定目标，过期即失败。
// open_url：没附着时一律新开标签页（不动用户正在看的页面）；附着了就在附着的标签页里跳转，除非 new_tab=true。
(function () {
  'use strict';
  // 名字、开关等配置来自服务器 /config.js（server/brand.js，环境变量），没加载到时用中性默认值
  const BR = Object.assign({ assistantName: '助手', assistantPronoun: 'TA', userRef: '用户', userPronoun: 'TA', appName: 'Chat', extensionName: '助手侧边栏', voiceUrl: '', callToolName: 'call_user', attachedKey: 'attached_by_user', ringEnabled: false }, self.APP_CONFIG);

  const text = (obj, isError) => ({ content: [{ type: 'text', text: typeof obj === 'string' ? obj : JSON.stringify(obj, null, 1) }], is_error: !!isError });
  // 「助手」标签页组的颜色（插件 0.2.3 起认这个参数；旧插件忽略、仍是它自己写死的颜色）
  const GROUP_COLOR = 'green';
  const pick = (o, keys) => { const r = {}; for (const k of keys) if (o[k] !== undefined && o[k] !== null && o[k] !== '') r[k] = o[k]; return r; };
  const hostOf = (u) => { try { const x = new URL(u); return x.host + (x.pathname.length > 1 ? x.pathname : ''); } catch { return String(u || ''); } };
  const cut = (s, n) => { s = String(s || ''); return s.length > n ? s.slice(0, n) + '…' : s; };

  function create(shell) {
    const st = {
      attached: null,     // { tab_id, title, url, favicon }：用户交给助手的标签页
      workTab: null,      // 助手最近新开/切换到的标签页
      kittyTabs: new Set(),
    };

    // 默认目标标签页
    function target(i) {
      if (i && i.tab_id != null && i.tab_id !== '') return Number(i.tab_id);
      if (st.attached) return st.attached.tab_id;
      if (st.workTab != null) return st.workTab;
      return undefined; // 壳只允许使用已核验工作页，没有则失败
    }
    const withTab = (i, keys) => { const a = pick(i, keys); const t = target(i); if (t !== undefined) a.tab_id = t; else delete a.tab_id; return a; };

    // 执行一个基础动作。网页权限在插件 0.2.2 起装的时候就给了，使用中不再弹 Chrome 的权限框；
    // 缺权限时只说明原因：插件有权限 → 多半是 chrome:// 这类本来不许操作的页面；没有 → 让用户换新插件/在扩展设置里打开
    async function act(ui, action, args) {
      const r = await shell.action(action, args || {});
      if (r && r.needPermission) {
        const ps = await shell.action('permission_status', {}).catch(() => null);
        if (ps && ps.all_sites) return { ...r, needPermission: undefined, error: '这个页面不允许插件操作（chrome:// 设置页、应用商店之类本来就不行）' };
        return { ...r, needPermission: undefined, error: `插件没有网页权限：需要换成 0.2.2 插件，或在 chrome://extensions 里把${BR.extensionName}的「网站访问权限」改成「在所有网站上」` };
      }
      return r || { ok: false, error: '插件没有返回结果' };
    }

    async function inspectTarget(ui, kind, input) {
      const keys = kind === 'click' ? ['ref', 'selector', 'text'] : ['ref', 'selector', 'submit'];
      const pre = await act(ui, 'inspect', { ...withTab(input, keys), action: kind });
      if (!pre.ok) return pre;
      if (ui.current && !ui.current()) return { ok: false, error: '当前会话已切换' };
      if (kind === 'type' && (pre.input_type === 'password' || /^(?:cc-|one-time-code)/i.test(pre.autocomplete || ''))) {
        return { ok: false, sensitive: true, error: '此字段由本机填写' };
      }
      return { ok: true, ref: pre.ref, desc: pre.desc, tab_id: pre.tab_id };
    }

    const pageText = (r) => `标签页：${r.tab_id}\n网址：${r.url}\n标题：${r.title}\n\n【页面文字${r.text_truncated ? '（已截断）' : ''}】\n${r.text}\n\n【可交互元素】\n${r.elements}`;

    // 每个 runner 返回 { result, ui }：result 发给模型；ui 只给聊天里的卡片用（描述、tab_id、小截图）
    const RUNNERS = {
      async open_url(ui, i) {
        const a = { url: i.url, group_color: GROUP_COLOR };
        const explicit = i.tab_id != null && i.tab_id !== '' ? Number(i.tab_id) : null;
        if (i.new_tab === true) a.new_tab = true;
        else if (st.attached && (explicit == null || explicit === st.attached.tab_id)) { a.new_tab = false; a.tab_id = st.attached.tab_id; }
        else if (i.new_tab === false) { a.new_tab = false; a.tab_id = target(i); }
        else a.new_tab = true;
        const r = await act(ui, 'open_url', a);
        if (r.ok) {
          if (r.new_tab !== false && a.new_tab) { st.kittyTabs.add(r.tab_id); }
          if (!st.attached || r.tab_id !== st.attached.tab_id) st.workTab = r.tab_id;
          else Object.assign(st.attached, { url: r.url, title: r.title || st.attached.title });
          r.where = a.new_tab ? `新开的标签页（在「${BR.assistantName}」标签页组里）` : (st.attached && a.tab_id === st.attached.tab_id ? `${BR.userRef}交给你的标签页` : '你之前开的标签页');
        }
        return { result: r, ui: { desc: '打开 ' + hostOf(r.url || i.url), tab_id: r.tab_id } };
      },
      async read_page(ui, i) {
        const r = await act(ui, 'read_page', withTab(i, ['max_chars', 'only_viewport']));
        return { result: r.ok ? text(pageText(r)) : r, ui: { desc: r.ok ? '读取「' + cut(r.title || hostOf(r.url), 28) + '」' : '读取页面', tab_id: r.tab_id } };
      },
      async click(ui, i) {
        const c = await inspectTarget(ui, 'click', i);
        if (!c.ok) return { result: c, ui: { desc: '点击', tab_id: c.tab_id } };
        // 用预检找到的同一个元素编号去点，避免预检和点击之间对不上
        const r = await act(ui, 'click', withTab({ ref: c.ref, tab_id: c.tab_id }, ['ref']));
        // 省钱（2026-12-17 答 76 题，每题「点 + 读」两次调用，40 分钟 293 次）：点成功后顺带读一下屏幕上的内容，
        // 一起交回去，模型一般不用再单独 read_page。只读可见区域、字数少一点
        if (r.ok && i.read_after !== false) {
          await new Promise((ok) => setTimeout(ok, 350));
          const p = await act(ui, 'read_page', { tab_id: r.tab_id, only_viewport: true, max_chars: 2500, max_elements: 60 }).catch(() => null);
          if (p && p.ok) {
            return { result: text(JSON.stringify(r, null, 1) + '\n\n【点完以后屏幕上的内容（只读了可见区域，要看全页再 read_page）】\n' + pageText(p)),
              ui: { desc: '点击 ' + cut(r.clicked || c.desc || '', 40), tab_id: r.tab_id } };
          }
        }
        return { result: r, ui: { desc: '点击 ' + cut(r.clicked || c.desc || '', 40), tab_id: r.tab_id } };
      },
      async type(ui, i) {
        const c = await inspectTarget(ui, 'type', i);
        if (!c.ok) return { result: c, ui: { desc: '输入文字', tab_id: c.tab_id, sensitive: !!c.sensitive } };
        const r = await act(ui, 'type', { ...withTab({ ...i, tab_id: c.tab_id }, ['text', 'clear', 'submit']), ref: c.ref });
        return { result: r, ui: { desc: '输入文字' + (i.submit ? '并回车' : ''), tab_id: r.tab_id } };
      },
      async scroll(ui, i) {
        const r = await act(ui, 'scroll', withTab(i, ['direction', 'amount', 'ref']));
        const d = { up: '向上滚动', down: '向下滚动', top: '滚到顶部', bottom: '滚到底部' }[i.direction] || '滚动页面';
        return { result: r, ui: { desc: d, tab_id: r.tab_id } };
      },
      async screenshot(ui, i) {
        const r = await act(ui, 'screenshot', withTab(i, ['ref']));
        if (!r.ok) return { result: r, ui: { desc: '截图', tab_id: r.tab_id } };
        const img = 'data:' + r.media_type + ';base64,' + r.data;
        return {
          // 当前模型看不了图时，服务器会把图片换成文字提示（GATEWAY_IMAGES）
          result: { content: [{ type: 'text', text: '标签页 ' + r.tab_id + ' 的截图：' }, { type: 'image', source: { type: 'base64', media_type: r.media_type, data: r.data } }] },
          ui: { desc: '截图看看页面', tab_id: r.tab_id, thumb: img },
        };
      },
      async list_tabs(ui) {
        const r = await act(ui, 'list_tabs', {});
        if (r.ok && Array.isArray(r.tabs)) {
          for (const t of r.tabs) {
            if (t.kitty) st.kittyTabs.add(t.tab_id);
            if (st.attached && t.tab_id === st.attached.tab_id) t[BR.attachedKey] = true; // 字段名 attached_by_<USER_SLUG>
          }
          if (st.attached) r.attached_tab_id = st.attached.tab_id;
          if (st.workTab != null) r.your_tab_id = st.workTab;
        }
        return { result: r, ui: { desc: '看看开着哪些标签页' } };
      },
      async switch_tab(ui, i) {
        const r = await act(ui, 'switch_tab', pick(i, ['tab_id']));
        if (r.ok && (!st.attached || r.tab_id !== st.attached.tab_id)) st.workTab = r.tab_id;
        return { result: r, ui: { desc: '切到「' + cut(r.title || '标签页 ' + i.tab_id, 28) + '」', tab_id: r.tab_id } };
      },
      // 只关助手自己开的标签页（「助手」组里的）；用户的、交给他的一律拒绝（2026-12-25 用户定的）
      async close_tab(ui, i) {
        if (i.tab_id == null || i.tab_id === '') return { result: { ok: false, error: '关标签页必须写明 tab_id' }, ui: { desc: '关标签页' } };
        const id = Number(i.tab_id);
        const lt = await act(ui, 'list_tabs', {});
        const t = lt.ok && Array.isArray(lt.tabs) ? lt.tabs.find((x) => x.tab_id === id) : null;
        if (!t) return { result: { ok: false, error: '没有这个标签页（可能已经关了）' }, ui: { desc: '关标签页' } };
        if (st.attached && st.attached.tab_id === id) return { result: { ok: false, error: `这是${BR.userRef}交给你的标签页，不能关；不用了就调 release_tab 还给${BR.userPronoun}` }, ui: { desc: '关标签页' } };
        if (!t.kitty) return { result: { ok: false, error: `这是${BR.userRef}自己的标签页，你只能关自己开的（「${BR.assistantName}」组里的）` }, ui: { desc: '关标签页' } };
        const r = await act(ui, 'close_tab', { tab_id: id });
        if (r.ok) { st.kittyTabs.delete(id); if (st.workTab === id) st.workTab = null; }
        return { result: r, ui: { desc: '关掉「' + cut(t.title || hostOf(t.url), 28) + '」' } };
      },
      // 把用户交给他的标签页还给她（不关页面）；提示条跟着变回「当前标签页」
      async release_tab() {
        const a = st.attached;
        if (!a) return { result: { ok: true, note: `现在没有${BR.userRef}交给你的标签页，不用还` }, ui: { desc: '不再控制标签页' } };
        st.attached = null;
        if (st.workTab === a.tab_id) st.workTab = null;
        window.dispatchEvent(new CustomEvent('kitty-bt-changed'));
        return { result: { ok: true, released: a.tab_id, note: `已经还给${BR.userRef}了，之后不写 tab_id 的操作不会再落到这个标签页上` }, ui: { desc: '不再控制「' + cut(a.title || hostOf(a.url), 28) + '」' } };
      },
      async go_back(ui, i) {
        const r = await act(ui, 'go_back', withTab(i, []));
        return { result: r, ui: { desc: '返回上一页', tab_id: r.tab_id } };
      },
      async wait(ui, i) {
        let r;
        if (i.text || i.selector) {
          r = await act(ui, 'wait_for', { ...withTab(i, ['text', 'selector']), timeout_ms: Math.min(Number(i.timeout_seconds) || 10, 30) * 1000 });
        } else {
          const l = await act(ui, 'wait_for_load', { ...withTab(i, []), timeout_ms: 15000 });
          if (!l.ok) r = l;
          else { const w = await act(ui, 'wait', { ms: Math.min(Number(i.seconds) || 1, 30) * 1000 }); r = { ok: w.ok, loaded: l.loaded, waited_ms: w.waited_ms, tab_id: l.tab_id }; }
        }
        return { result: r, ui: { desc: i.text ? '等「' + cut(i.text, 20) + '」出现' : '等页面加载', tab_id: r.tab_id } };
      },
    };

    async function runTool(toolUse, ui) {
      const fn = RUNNERS[toolUse.name];
      if (!fn) return text('未知工具：' + toolUse.name, true);
      const { result: r, ui: card } = await fn(ui, toolUse.input || {});
      const out = r && Array.isArray(r.content) ? r : text(r, !(r && r.ok));
      if (card) out.ui = card; // 只给界面用，chat-core 不会发给模型
      return out;
    }

    // 壳缺哪些基础动作（插件太旧）
    function missingActions(required) {
      const have = new Set((shell.info && shell.info.actions) || []);
      return (required || []).filter((a) => !have.has(a));
    }

    return {
      runTool, missingActions, has: (name) => !!RUNNERS[name],
      // 附着 / 取消附着（app.js 的「当前标签页」提示条调用）
      attach(tab) { st.attached = tab && (tab.kitty || st.kittyTabs.has(tab.tab_id)) ? { tab_id: tab.tab_id, title: tab.title, url: tab.url, favicon: tab.favicon || '' } : null; },
      detach() { st.attached = null; },
      get attached() { return st.attached; },
      // 壳推来的标签页变化
      onTabs(data) {
        if (data && Array.isArray(data.kitty_tab_ids)) {
          st.kittyTabs = new Set(data.kitty_tab_ids);
          if (st.attached && !st.kittyTabs.has(st.attached.tab_id)) { st.attached = null; st.workTab = null; }
          if (st.workTab != null && !st.kittyTabs.has(st.workTab)) st.workTab = null;
        }
        const a = data && data.active;
        if (a && st.attached && a.tab_id === st.attached.tab_id) Object.assign(st.attached, { title: a.title, url: a.url, favicon: a.favicon || st.attached.favicon });
      },
      onTabRemoved(id) {
        if (st.workTab === id) st.workTab = null;
        st.kittyTabs.delete(id);
        if (st.attached && st.attached.tab_id === id) { st.attached = null; return true; }
        return false;
      },
      // 发给模型的一句话：当前附着的标签页
      context() {
        const a = st.attached;
        if (!a) return '';
        return `（${BR.userRef}把一个标签页交给你了：「${cut(a.title || '', 80)}」 ${cut(a.url || '', 300)}（tab_id ${a.tab_id}）。read_page / click / type / scroll / screenshot 不写 tab_id 时就作用在这个标签页上；open_url 默认也在它里面跳转，要另开就写 new_tab=true。）`;
      },
      // 点击卡片只放大截图，不把对话的工作页悄悄换掉。
      openTab: () => ({ ok: false }),
    };
  }

  window.KittyBrowserTools = { create };
})();

