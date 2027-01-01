#!/usr/bin/env node
// 打包一份「个人版」Chrome 插件：插件名、工具栏提示、描述、图标、默认服务器地址换成自己的（不改仓库里的 chrome-extension/）。
// 插件里能从服务器读的（AI 名字、标签页组名、头像、提示文字）不用在这里改，连上服务器后自动跟着 /api/config 走；
// 这里只处理 Chrome 在连服务器之前就要显示的东西（manifest 里的名字和图标）。
//
// 用法：
//   EXT_NAME=… EXT_TITLE=… node scripts/brand-extension.js [输出目录]        （默认输出到 dist/chrome-extension）
//   或者把这些变量写进一个文件：node scripts/brand-extension.js dist/my-ext --env docs/kitty-mine.env
// 变量（都可不填，不填就保持仓库里的中性默认值）：
//   EXT_NAME            插件名（chrome://extensions 里看到的），如「助手侧边栏」
//   EXT_TITLE           鼠标停在工具栏图标上的提示，如「打开助手」
//   EXT_DESCRIPTION     插件描述
//   EXT_ICONS           default | otter | 一个目录（里面放 16.png 32.png 48.png 128.png，可选 avatar.svg / avatar.png）
//   EXT_DEFAULT_SERVER  第一次打开时预填的服务器地址，如 https://chat.example.com
//   EXT_ASSISTANT_NAME  没连上服务器前侧边栏标题显示的名字（连上后以服务器为准）
// 插件 ID 由 manifest 里的 key 决定，这里不动它：同一个 key 打出来的插件 ID 不变，服务器的 EXTENSION_IDS 不用改。
'use strict';
const fs = require('node:fs');
const path = require('node:path');

const root = path.join(__dirname, '..');
const src = path.join(root, 'chrome-extension');
const args = process.argv.slice(2);
const envAt = args.indexOf('--env');
const env = { ...process.env };
if (envAt >= 0) {
  for (const line of fs.readFileSync(args[envAt + 1], 'utf8').split(/\r?\n/)) {
    const m = line.match(/^\s*([A-Z0-9_]+)\s*=\s*(.*?)\s*$/);
    if (m && !line.trim().startsWith('#')) env[m[1]] ??= m[2].replace(/^(['"])(.*)\1$/, '$2');
  }
  args.splice(envAt, 2);
}
const out = path.resolve(args[0] || path.join(root, 'dist', 'chrome-extension'));
if (out === src || out.startsWith(src + path.sep)) { console.error('输出目录不能是 chrome-extension 本身'); process.exit(1); }

fs.rmSync(out, { recursive: true, force: true });
fs.cpSync(src, out, { recursive: true, filter: (p) => !p.startsWith(path.join(src, 'icons', 'otter')) });

const manifestFile = path.join(out, 'manifest.json');
const m = JSON.parse(fs.readFileSync(manifestFile, 'utf8'));
if (env.EXT_NAME) m.name = env.EXT_NAME;
if (env.EXT_DESCRIPTION) m.description = env.EXT_DESCRIPTION;
if (env.EXT_TITLE) m.action.default_title = env.EXT_TITLE;
fs.writeFileSync(manifestFile, JSON.stringify(m, null, 2) + '\n');

// 图标：otter 用仓库里 chrome-extension/icons/otter/ 那套；也可以给一个自己的目录
const icons = env.EXT_ICONS || 'default';
const iconDir = icons === 'otter' ? path.join(src, 'icons', 'otter') : icons !== 'default' ? path.resolve(icons) : '';
if (iconDir) {
  for (const f of ['16.png', '32.png', '48.png', '128.png', 'avatar.svg']) {
    if (fs.existsSync(path.join(iconDir, f))) fs.copyFileSync(path.join(iconDir, f), path.join(out, 'icons', f));
  }
  // avatar.png（可选）：放了就会覆盖服务器头像显示在网页顶部
  if (fs.existsSync(path.join(iconDir, 'avatar.png'))) fs.copyFileSync(path.join(iconDir, 'avatar.png'), path.join(out, 'icons', 'avatar.png'));
}

// 默认服务器地址、连上前显示的名字
const sp = path.join(out, 'sidepanel.js');
if (env.EXT_DEFAULT_SERVER) {
  const s = fs.readFileSync(sp, 'utf8');
  fs.writeFileSync(sp, s.replace(/const DEFAULT_SERVER = '[^']*';/, `const DEFAULT_SERVER = ${JSON.stringify(env.EXT_DEFAULT_SERVER.replace(/\/+$/, ''))};`));
}
if (env.EXT_ASSISTANT_NAME) {
  const h = path.join(out, 'sidepanel.html');
  const esc = (x) => x.replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
  const n = esc(env.EXT_ASSISTANT_NAME);
  let s = fs.readFileSync(h, 'utf8');
  s = s.replace('<title>助手</title>', `<title>${n}</title>`).replace('<h1 class="brand-name">助手</h1>', `<h1 class="brand-name">${n}</h1>`).replace('title="助手"', `title="${n}"`);
  fs.writeFileSync(h, s);
}
console.log(`已生成：${out}\n  名字：${m.name}\n  图标：${icons}\n第一次装：chrome://extensions →「开发者模式」→「加载已解压的扩展程序」选这个目录。\n已经装过：把这里的文件覆盖到原来那个插件文件夹，再点「重新加载」（别移除，移除会清掉插件里的登录和远程设备）。`);
