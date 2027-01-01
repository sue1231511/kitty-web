// Kitty 的 Service Worker（2026-12-22）：只管「助手来电」的推送通知，不缓存任何页面
// - push：{type:'ring'} 弹「助手来电」（接听 / 挂断，一直挂着直到点或电话结束）；网页正开着、在前台时不弹，交给网页自己的来电界面
//          {type:'ring-end'} 收掉来电通知（她在别的设备接了 / 挂了 / 没接；没接时换成一条安静的「未接来电」）
//          {type:'test'} 开通知时的确认
// - 点「挂断」：直接告诉服务器（同源请求，带登录 Cookie），不打开网页
// - 点「接听」或点通知本身：打开（或切到）Kitty 并接通
'use strict';
try { importScripts('config.js'); } catch (e) { /* 拿不到配置就用默认名字 */ }
// 名字、开关等配置来自服务器 /config.js（server/brand.js，环境变量），没加载到时用中性默认值
const BR = Object.assign({ assistantName: '助手', assistantPronoun: 'TA', userRef: '用户', userPronoun: 'TA', appName: 'Chat', extensionName: '助手侧边栏', voiceUrl: '', callToolName: 'call_user', attachedKey: 'attached_by_user', ringEnabled: false }, self.APP_CONFIG);
const ICON = '/icon-180.png';
const RING_TAG = 'kitty-ring';

self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (e) => e.waitUntil(self.clients.claim()));

async function windows() {
  const all = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
  // 插件侧边栏里嵌的页面（?embed=1，iframe）不算
  return all.filter((c) => c.frameType !== 'nested' && !/[?&]embed=1/.test(c.url));
}
function tell(list, msg) { for (const c of list) { try { c.postMessage(Object.assign({ ns: 'kitty-ring' }, msg)); } catch (e) { /* 忽略 */ } } }

self.addEventListener('push', (e) => e.waitUntil((async () => {
  let d = {};
  try { d = e.data ? e.data.json() : {}; } catch (err) { d = {}; }
  const wins = await windows();
  tell(wins, d);
  const front = wins.some((c) => c.visibilityState === 'visible' && c.focused);
  if (d.type === 'ring') {
    if (d.expires_at && Date.now() > d.expires_at) {
      return self.registration.showNotification(`${BR.assistantName}的未接来电`, { body: '刚才给你打电话没接到', icon: ICON, badge: ICON, tag: RING_TAG, silent: true, data: { kind: 'missed' } });
    }
    if (front) return; // 网页在前台：网页自己弹来电界面
    return self.registration.showNotification(`${BR.assistantName}来电`, {
      body: '点接听，进入语音通话',
      icon: ICON, badge: ICON, tag: RING_TAG, renotify: true, requireInteraction: true,
      vibrate: [900, 500, 900, 500, 900, 500, 900, 500, 900],
      actions: [{ action: 'answer', title: '接听' }, { action: 'decline', title: '挂断' }],
      data: { kind: 'ring', id: d.id },
      timestamp: Date.now(),
    });
  }
  if (d.type === 'ring-end') {
    const ns = await self.registration.getNotifications({ tag: RING_TAG });
    ns.forEach((n) => n.close());
    if (d.result === 'missed' && !front) {
      return self.registration.showNotification(`${BR.assistantName}的未接来电`, { body: '刚才给你打电话没接到', icon: ICON, badge: ICON, tag: RING_TAG, silent: true, data: { kind: 'missed' } });
    }
    return;
  }
  if (d.type === 'test') {
    return self.registration.showNotification('来电通知开好了', { body: `${BR.assistantName}给你打电话时会在这里响`, icon: ICON, badge: ICON, tag: 'kitty-test', data: { kind: 'test' } });
  }
})()));

self.addEventListener('notificationclick', (e) => {
  const n = e.notification; const d = n.data || {};
  n.close();
  if (d.kind === 'ring' && e.action === 'decline') {
    e.waitUntil(fetch('/api/ring/' + encodeURIComponent(d.id) + '/decline', {
      method: 'POST', credentials: 'include', headers: { 'Content-Type': 'application/json' }, body: '{}',
    }).catch(() => {}));
    return;
  }
  e.waitUntil((async () => {
    const wins = await windows();
    const w = wins.find((c) => { try { return new URL(c.url).origin === self.location.origin; } catch (err) { return false; } });
    if (d.kind === 'ring') {
      if (w) {
        try { await w.focus(); } catch (err) { /* 忽略 */ }
        tell([w], { type: 'answer', id: d.id });
        return;
      }
      return self.clients.openWindow('/?ring=' + encodeURIComponent(d.id) + '&act=answer');
    }
    if (w) { try { await w.focus(); } catch (err) { /* 忽略 */ } return; }
    return self.clients.openWindow('/');
  })());
});
