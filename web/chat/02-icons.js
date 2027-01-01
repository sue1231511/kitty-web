// ===== chat/02-icons.js：线条图标、工具名的中文说法 =====
// 这些文件由服务器按文件名顺序拼成一个 /chat-core.js（server.js 的 serveChatCore），共用同一个作用域；只是为了好改才拆开。
  // ---------- 图标（线条，跟随文字颜色） ----------
  const svg = (d) => '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' + d + '</svg>';
  const ICON = {
    globe: svg('<circle cx="12" cy="12" r="8.5"/><path d="M3.5 12h17M12 3.5c2.6 2.4 3.8 5.2 3.8 8.5s-1.2 6.1-3.8 8.5c-2.6-2.4-3.8-5.2-3.8-8.5S9.4 5.9 12 3.5z"/>'),
    read: svg('<path d="M5 4.5h10l4 4v11H5z"/><path d="M15 4.5v4h4M8.5 12.5h7M8.5 16h5"/>'),
    click: svg('<path d="M9 3.5v3M4.2 5.7l2 2M3.5 10.5h3"/><path d="M10 10l9.5 3.6-4 1.6-1.6 4z"/>'),
    type: svg('<rect x="3" y="6.5" width="18" height="11" rx="2.5"/><path d="M7 10.5h.01M10.5 10.5h.01M14 10.5h.01M17 10.5h.01M8 14h8"/>'),
    scroll: svg('<rect x="7" y="3.5" width="10" height="17" rx="5"/><path d="M12 7.5v3"/>'),
    shot: svg('<path d="M4 8.5a2 2 0 0 1 2-2h2l1.5-2h5L16 6.5h2a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2z"/><circle cx="12" cy="13" r="3.3"/>'),
    device: svg('<rect x="4" y="5" width="16" height="11" rx="2"/><path d="M2.5 19h19"/>'),
    tool: svg('<path d="M14.5 6.5a4 4 0 0 0 5 5L12 19a2.1 2.1 0 0 1-3-3l7.5-7.5"/><path d="M14.5 6.5 17 4a4 4 0 0 1 3 3l-2.5 2.5"/>'),
    check: svg('<path d="m5.5 12.5 4 4 9-9"/>'),
    cross: svg('<path d="m7 7 10 10M17 7 7 17"/>'),
    chev: svg('<path d="m9 6 6 6-6 6"/>'),
    tabs: svg('<rect x="3.5" y="6.5" width="17" height="13" rx="2"/><path d="M3.5 10.5h17M8 6.5V4.5h8v2"/>'),
    back: svg('<path d="M10 7 5 12l5 5"/><path d="M5 12h9a5 5 0 0 1 0 10h-1"/>'),
    wait: svg('<circle cx="12" cy="12" r="8.5"/><path d="M12 7.5V12l3 2"/>'),
    down: svg('<path d="m6 9 6 6 6-6"/>'),
    left: svg('<path d="m15 6-6 6 6 6"/>'),
    retry: svg('<path d="M4.5 12a7.5 7.5 0 1 0 2.3-5.4"/><path d="M4.5 4.8v4.4h4.4"/>'),
    edit: svg('<path d="M4.5 19.5h4L19 9a2.8 2.8 0 0 0-4-4L4.5 15.5z"/><path d="m13.5 6.5 4 4"/>'),
    reply: svg('<path d="M9.5 7 4.5 12l5 5"/><path d="M4.5 12h9a6 6 0 0 1 6 6v1"/>'),
    copy: svg('<rect x="8.5" y="8.5" width="11" height="11" rx="2.5"/><path d="M15.5 8.5v-2a2 2 0 0 0-2-2h-7a2 2 0 0 0-2 2v7a2 2 0 0 0 2 2h2"/>'),
  };
  // 工具名 → 给人看的说法和图标
  const TOOL_NAMES = [
    // 2026-12-29 獭獭手机上的工具（App 聊天里本地执行，网页里经 /ws/phone 交给手机执行）
    [/^run_shell$/, '终端', 'type'],
    [/^band_health$/, '手环', 'device'],
    [/^set_alarm$/, '闹钟', 'wait'],
    [/^vibrate$/, '振动', 'device'],
    [/^mcp_list_servers$/, '看看 MCP 服务器', 'tool'],
    [/^mcp_list_tools$/, '看 MCP 工具', 'tool'],
    [/^mcp_call$/, '调用 MCP', 'tool'],
    [/open_url|navigate/, '打开网页', 'globe'],
    [/read_page|get_page|page_text/, '读取页面', 'read'],
    [/click/, '点击', 'click'],
    [/type|input|fill/, '输入文字', 'type'],
    [/scroll/, '滚动页面', 'scroll'],
    [/screenshot|shot/, '截图', 'shot'],
    [/device/, '查看设备', 'device'],
    [/list_tabs/, '看看标签页', 'tabs'],
    [/switch_tab/, '切换标签页', 'tabs'],
    [/go_back/, '返回上一页', 'back'],
    [/^wait/, '等一下', 'wait'],
  ];
  function toolInfo(name) {
    for (const [re, label, icon] of TOOL_NAMES) if (re.test(name)) return { label, icon };
    return { label: name, icon: 'tool' };
  }
  function toolSummary(input) {
    if (!input || typeof input !== 'object') return '';
    if (input.server && input.tool) return input.server + ' · ' + input.tool; // MCP
    if (input.url) { try { const u = new URL(input.url); return u.host + (u.pathname.length > 1 ? u.pathname : ''); } catch { return String(input.url); } }
    for (const k of ['text', 'selector', 'query', 'target', 'device', 'direction']) if (input[k]) return String(input[k]);
    const first = Object.values(input).find((v) => typeof v === 'string' && v);
    return first || '';
  }


