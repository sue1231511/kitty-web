'use strict';
// node --test server/brand.test.js：名字等个人化配置（brand.js）的默认值和「设回原值」
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { fromEnv, NEUTRAL_PROMPT } = require('./brand');

test('什么都不填：中性默认值，系统提示词是中性的那段', () => {
  const B = fromEnv({});
  assert.equal(B.ai, '助手'); assert.equal(B.user, '我'); assert.equal(B.userRef, '用户'); assert.equal(B.she, 'TA');
  assert.equal(B.callTool, 'call_user'); assert.equal(B.attachedKey, 'attached_by_user');
  assert.equal(B.appTitle, '助手'); assert.equal(B.extName, '助手侧边栏'); assert.equal(B.voiceUrl, '');
  assert.equal(B.phoneApp, '手机'); assert.equal(B.phoneAppLabel, '手机 App'); assert.equal(B.phoneAppName, '');
  assert.equal(B.model, 'chat'); assert.equal(B.clientTag, 'Chat');
  assert.equal(B.systemPrompt, NEUTRAL_PROMPT.replace('{ASSISTANT_NAME}', '助手').replace('{USER_REF}', '用户'));
});

test('原部署的环境变量：名字、工具名、标签和原来一样，不发 system', () => {
  const B = fromEnv({ ASSISTANT_NAME: '助手', USER_NAME: '用户', USER_PRONOUN: '她', USER_SLUG: 'user', APP_NAME: 'Kitty', PHONE_APP_NAME: '獭獭',
    VOICE_URL: 'https://voice.example.com/', GATEWAY_MODEL: 'kitty', CLIENT_TAG: 'Kitty', SYSTEM_PROMPT: 'off' });
  assert.equal(B.userRef, '用户'); // 设了 USER_NAME 又没设 USER_REF：提示词里也用这个名字
  assert.equal(B.callTool, 'call_user'); assert.equal(B.attachedKey, 'attached_by_user');
  assert.equal(B.extName, '助手侧边栏'); assert.equal(B.appTitle, '助手');
  assert.equal(B.phoneApp, '獭獭'); assert.equal(B.phoneAppLabel, '獭獭');
  assert.equal(B.voiceUrl, 'https://voice.example.com');
  assert.equal(B.systemPrompt, '');
});

test('系统提示词可以从文件读，占位符换成名字；USER_SLUG 只留字母数字下划线', () => {
  const f = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'brand-')), 'p.txt');
  fs.writeFileSync(f, '你是{ASSISTANT_NAME}，陪{USER_REF}（{USER_NAME}）聊天。\n');
  const B = fromEnv({ SYSTEM_PROMPT_FILE: f, ASSISTANT_NAME: '小橙', USER_NAME: '阿明', USER_REF: '明明', USER_SLUG: 'a-m!ing' });
  assert.equal(B.systemPrompt, '你是小橙，陪明明（阿明）聊天。');
  assert.equal(B.callTool, 'call_aming');
  assert.equal(fromEnv({ SYSTEM_PROMPT: '你好 {ASSISTANT_NAME}' }).systemPrompt, '你好 助手');
});
