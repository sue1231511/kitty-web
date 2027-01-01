// vault.html 的第一个脚本：在任何内容画出来之前定好深浅色和底色（獭獭内嵌时不闪白）。
// 来源优先级：App 桥接 KittyApp.getTheme() → 网址 ?theme=light|dark → 跟系统。
(function () {
  'use strict';
  let t = '';
  try { if (window.KittyApp && typeof window.KittyApp.getTheme === 'function') t = String(window.KittyApp.getTheme() || ''); } catch (e) { /* 没有桥接 */ }
  if (t !== 'light' && t !== 'dark') t = new URLSearchParams(location.search).get('theme') || '';
  if (t !== 'light' && t !== 'dark') t = matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
  const root = document.documentElement;
  root.dataset.theme = t;
  root.style.background = t === 'dark' ? '#151e1a' : '#ffffff';
  root.style.colorScheme = t;
  // App 切换深浅色时调 window.kittySetTheme('dark' | 'light')，不用重新加载页面
  window.kittySetTheme = function (n) {
    if (n !== 'light' && n !== 'dark') return;
    root.dataset.theme = n; root.style.background = n === 'dark' ? '#151e1a' : '#ffffff'; root.style.colorScheme = n;
  };
})();
