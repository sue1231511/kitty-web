# 自己部署一份（给朋友用的通用版）

这是一个单用户的网页 AI 聊天 + Chrome 侧边栏插件。同一份代码，名字、头像、域名都在环境变量里：什么都不填时，AI 叫「助手」、你叫「我」，没有打电话、表情包、画图、搜索这些需要额外服务的功能；把对应的变量填上就有。

## 你需要准备

- 一台能跑 Docker 的机器，和一个指向它的 **https** 域名（登录 Cookie 和保险柜都只在 https 下工作；前面套 Caddy / Nginx / Cloudflare Tunnel 都行）。
- 一个模型接口：OpenAI 兼容（`/v1/chat/completions`）或 Anthropic 兼容（`/v1/messages`），以及它的 key 和模型名。

## 用 Docker 跑起来

```bash
git clone <这个仓库> chat && cd chat
cp docs/generic.env.example .env        # 按注释填，至少填「必填」那几项
cp docker-compose.example.yml docker-compose.yml
docker compose up -d --build
docker compose logs -f                   # 看到「监听 :3000」就好了
```

不用 compose 的话：

```bash
docker build -t my-chat .
docker run -d --name my-chat --env-file .env -p 127.0.0.1:3000:3000 -v my-chat-data:/data my-chat
```

聊天记录、保险柜、推送密钥都在 `/data`（上面的卷），升级时保留这个卷就不会丢。把 https 反代指到 `127.0.0.1:3000`，打开域名，输入 `APP_PASSWORD` 登录。

升级：`git pull && docker compose up -d --build`。

## 环境变量

完整模板见 `docs/generic.env.example`。

### 必填

| 变量 | 说明 |
|---|---|
| `APP_PASSWORD` | 网页登录密码 |
| `SESSION_SECRET` | 至少 32 位的随机串（`openssl rand -hex 32`） |
| `GATEWAY_URL` | 模型接口根地址（不带 `/v1`） |
| `GATEWAY_API_KEY` | 模型接口的 key（只在服务器上，不会发给浏览器） |
| `GATEWAY_MODEL` | 模型名（请求里的 `model` 字段），默认 `chat` |
| `GATEWAY_FORMAT` | `openai` 或 `anthropic`。默认 `auto` 只认原作者那套网关的报错来自动切换，接别的服务请直接写明 |
| `PUBLIC_URL` | 网页对外的 https 地址，比如 `https://chat.example.com` |

### 名字和样子（不填就是中性默认值）

| 变量 | 默认 | 说明 |
|---|---|---|
| `ASSISTANT_NAME` | 助手 | AI 的名字：网页标题、侧栏、通知、插件里的标签页组名、提示词 |
| `ASSISTANT_PRONOUN` | TA | 界面里称呼 AI（「点一下再打给 TA」） |
| `ASSISTANT_TAGLINE` | 你的 AI 助手 | 侧栏名字下面那行小字 |
| `USER_NAME` | 我 | 你的名字（界面里） |
| `USER_REF` | 填了 USER_NAME 就用它，否则「用户」 | 提示词 / 工具说明里怎么称呼你（第三人称） |
| `USER_PRONOUN` | TA | 提示词里你的代词 |
| `USER_SLUG` | user | 只用字母数字下划线，打电话工具叫 `call_<slug>` |
| `APP_TITLE` | = ASSISTANT_NAME | 网页标题、添加到主屏幕后的名字 |
| `APP_NAME` | Chat | 这个服务的叫法（「在 TA 的 Chat 网页上响」） |
| `PHONE_APP_NAME` | （空） | 配套手机 App 的名字，没有就不填 |
| `EXTENSION_NAME` | <AI 名字>侧边栏 | 插件名，权限提示里会提到 |
| `AVATAR` | default | 头像：`default`（中性的对话气泡）、`otter`（水獭），或容器里一张图片的路径（`/data/avatar.svg`、`/data/avatar.png`，png 同时用作主屏幕图标） |
| `INPUT_PLACEHOLDER` | 发消息… | 输入框里的灰字 |
| `LOGIN_PLACEHOLDER` / `LOGIN_BUTTON` / `LOGIN_SUBTITLE` | 密码 / 登录 / （空） | 登录页的灰字、按钮、名字下面一行小字 |

### 人设（系统提示词）

- `SYSTEM_PROMPT`：直接写一段；或者 `SYSTEM_PROMPT_FILE=/data/prompt.txt` 放在文件里（挂进 `/data`）。
- 可以用占位符：`{ASSISTANT_NAME}`、`{USER_REF}`、`{USER_NAME}`。
- 都不填：发一段中性的助手提示（「你是助手，用户的 AI 助手……」）。
- 填 `off`：不发 system（你的模型接口那边已经加了人设时用）。

### 可选功能（不填 = 没有）

| 变量 | 打开的功能 |
|---|---|
| `VOICE_URL` | 语音通话页地址：侧栏 / 顶栏的「打电话」、AI 主动来电（来电还要 `RING_ENABLED` 不是 0） |
| `STICKER_BASE_URL` | 表情包库（`<地址>/manifest.json` 列表 + 图片） |
| `CODEX_DRAW_BASE` + `CODEX_DRAW_KEY`（+ `CODEX_DRAW_MODEL`） | 画图 |
| `SEARCH_MCP_URL` | 联网搜索（一个提供 `web_search` / `web_extract` 的 MCP 地址） |
| `BROWSER_AGENTS` | 浏览器助手 `browser_task`（JSON，见 `server/browser-agent.js` 开头） |
| `BRIDGE_API_KEY` | 让外部网关经 `/mcp` 远程操作你的电脑（一般不用） |

其余调优项（`MAX_TOKENS`、`HISTORY_LIMIT`、`MSG_TZ`、`RING_SECONDS` 等）保持默认即可，含义见 `README.md`。

## 装 Chrome 插件

1. 把仓库里的 `chrome-extension/` 目录拷到电脑上。
2. Chrome 打开 `chrome://extensions` → 右上角打开「开发者模式」→「加载已解压的扩展程序」→ 选这个目录。
3. 点工具栏上的图标打开侧边栏，第一次会让你填服务器地址：填你的 https 域名（如 `https://chat.example.com`）→「连接」→ 输入密码登录。
4. 侧边栏底部「这台电脑」：给电脑起个名字、打开「允许远程操作」，之后在手机网页上聊天时 AI 也能用这台电脑的 Chrome 开网页。
5. 换服务器：侧边栏底部那行小字里的「换服务器」。

插件 ID 由 `manifest.json` 里的 `key` 固定（`bmojiohlpoiklgianccjpacjhmggkefc`），服务器默认就允许这个 ID 嵌入，不用改 `EXTENSION_IDS`。如果你删掉了 `key` 或换了自己的，把新 ID 填进 `EXTENSION_IDS`。

AI 名字、标签页组名、头像、插件里的提示文字连上服务器后会自动跟着服务器配置走。只有 Chrome 在连服务器前就要显示的东西（插件名、工具栏图标、描述）写死在 manifest 里，想换可以打包一份个人版：

```bash
EXT_NAME="小橙侧边栏" EXT_TITLE="打开小橙" EXT_ICONS=/path/to/my-icons EXT_DEFAULT_SERVER=https://chat.example.com \
  node scripts/brand-extension.js dist/my-extension
```

然后加载 `dist/my-extension`。`EXT_ICONS` 目录里放 `16.png 32.png 48.png 128.png`（可选 `avatar.svg`；放 `avatar.png` 会覆盖服务器头像显示在网页顶部）。

## 给前端 / App 的配置接口

`GET /api/config`（不用登录）只返回非敏感的品牌和开关信息，网页、插件、手机 App 都从这里读：

```json
{
  "assistantName": "助手",
  "userName": "我",
  "appTitle": "助手",
  "avatarUrl": "/avatar.svg",
  "voiceUrl": "",
  "stickersEnabled": false,
  "searchEnabled": false,
  "drawEnabled": false,
  "ringEnabled": false,
  "version": "0.2.0",
  "assistantPronoun": "TA",
  "assistantTagline": "你的 AI 助手",
  "userRef": "用户",
  "userPronoun": "TA",
  "appName": "Chat",
  "phoneAppName": "",
  "extensionName": "助手侧边栏",
  "inputPlaceholder": "发消息…",
  "loginPlaceholder": "密码",
  "loginButton": "登录",
  "loginSubtitle": "",
  "callToolName": "call_user",
  "attachedKey": "attached_by_user"
}
```

- 前 10 个字段是约定好的接口（App 按它对接），后面的是界面 / 提示里要用的补充字段。
- `avatarUrl` 是相对服务器根的路径（拼上服务器地址用）；`voiceUrl` 为空表示没有打电话功能，不要显示电话按钮；`ringEnabled` 为 false 时不会有来电。
- 网页另外从 `/config.js` 拿同一份（`self.APP_CONFIG`），`/manifest.json`、`/avatar.svg`、`/icon-180.png` 也按配置生成。

## 常见问题

- **登录后马上又要求登录**：多半是用 http 打开的（Cookie 带 Secure，只在 https 下保存）。本地 http 调试可以设 `COOKIE_SECURE=false`。
- **保险柜提示「仅可通过 HTTPS 使用」**：同上，换成 https 打开。
- **插件侧边栏一直「连不上」**：确认填的是 https 地址、服务器能从这台电脑打开，并且 `EXTENSION_IDS` 包含插件的 ID（用仓库自带插件就不用管）。
