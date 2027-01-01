// 名字、域名、头像这类「个人化」内容统一从环境变量读（2026-12-31 generic 分支）
// 同一份代码可以给别人部署：什么都不填时是中性的默认值（AI 叫「助手」、用户叫「我」、没有打电话、没有表情包库）；
// 原来的部署把这些环境变量设回原值，界面、提示词、通知和以前逐字一样（见 docs/DEPLOY-generic.md）。
// 只放非敏感信息：/api/config 和 /config.js 会把其中一部分原样发给浏览器 / 插件 / App。
'use strict';
const fs = require('node:fs');
const path = require('node:path');

const NEUTRAL_PROMPT = '你是{ASSISTANT_NAME}，{USER_REF}的 AI 助手。用简体中文自然、简洁地回答，像平时聊天一样；'
  + '不确定或可能过时的事先说明，能用工具查证就先查，不要编造。需要动手的事（开网页、画图、调工具）就真的调用工具，别只嘴上说。';

function fromEnv(env) {
  env = env || {};
  const s = (k, d = '') => { const v = env[k]; return v != null && String(v).trim() !== '' ? String(v).trim() : d; };
  const has = (k) => s(k) !== '';
  const ai = s('ASSISTANT_NAME', '助手');
  const user = s('USER_NAME', '我');
  const B = {
    ai,                                                     // AI 的名字（界面、通知、提示词）
    aiPronoun: s('ASSISTANT_PRONOUN', 'TA'),                // 界面里称呼 AI：「点一下再打给他」
    tagline: s('ASSISTANT_TAGLINE', '你的 AI 助手'),         // 侧栏名字下面那行小字
    user,                                                   // 界面里用户的名字（引用条「××说」）
    userRef: s('USER_REF', has('USER_NAME') ? user : '用户'), // 提示词 / 工具说明里怎么称呼用户（第三人称）
    she: s('USER_PRONOUN', 'TA'),                           // 提示词里用户的代词
    slug: s('USER_SLUG', 'user').replace(/[^A-Za-z0-9_]/g, '') || 'user', // 工具名 call_<slug>、字段 attached_by_<slug>
    appTitle: s('APP_TITLE', ai),                           // 网页标题、主屏幕图标名字
    appName: s('APP_NAME', 'Chat'),                         // 这个服务本身的叫法（「在她的 Kitty 网页上响」里的 Kitty）
    phoneAppName: s('PHONE_APP_NAME', ''),                  // 手机 App 的名字（空 = 没有专门的名字，提示词里说「手机」）
    extName: s('EXTENSION_NAME', ai + '侧边栏'),             // Chrome 插件名（权限提示里会提到）
    avatar: s('AVATAR', 'default'),                         // default | otter | /data 里的文件路径 | https 图片地址
    voiceUrl: s('VOICE_URL', '').replace(/\/+$/, ''),       // 语音通话页（空 = 没有打电话功能）
    inputPlaceholder: s('INPUT_PLACEHOLDER', '发消息…'),
    loginPlaceholder: s('LOGIN_PLACEHOLDER', '密码'),
    loginButton: s('LOGIN_BUTTON', '登录'),
    loginSubtitle: s('LOGIN_SUBTITLE', ''),
    model: s('GATEWAY_MODEL', 'chat'),                      // 发给网关的 model 字段（网关自己选模型时随便填）
    clientTag: s('CLIENT_TAG', 'Chat'),                     // X-Client 头前缀：<tag>Web / <tag>Ext
    mcpClientName: s('MCP_CLIENT_NAME', 'web-chat'),        // 连 MCP 服务器时报的 clientInfo.name
  };
  B.callTool = 'call_' + B.slug;
  B.attachedKey = 'attached_by_' + B.slug;
  // 手机 App：有名字时「獭獭 App」「獭獭（她手机）」，没名字时「手机 App」「她手机」
  B.phoneApp = B.phoneAppName || '手机';
  B.phoneAppLabel = B.phoneAppName || '手机 App';
  // 系统提示词：SYSTEM_PROMPT（文字）或 SYSTEM_PROMPT_FILE（文件）；off / none = 不发 system（网关自己加人设时用）
  let sp = s('SYSTEM_PROMPT', '');
  const spFile = s('SYSTEM_PROMPT_FILE', '');
  if (!sp && spFile) { try { sp = fs.readFileSync(path.resolve(spFile), 'utf8').trim(); } catch (e) { console.error('[brand] 读不到 SYSTEM_PROMPT_FILE：' + e.message); } }
  if (/^(off|none|0|false)$/i.test(sp)) sp = '';
  else if (!sp) sp = NEUTRAL_PROMPT;
  B.systemPrompt = sp.replace(/\{ASSISTANT_NAME\}/g, B.ai).replace(/\{USER_REF\}/g, B.userRef).replace(/\{USER_NAME\}/g, B.user);
  return B;
}

let cached = null;
function get() { if (!cached) cached = fromEnv(process.env); return cached; }

module.exports = { fromEnv, get, NEUTRAL_PROMPT };
