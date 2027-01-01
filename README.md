# kitty-web

一个可自行部署的单用户 AI 助手平台，提供网页聊天、Chrome 侧边栏插件和安卓客户端「獭獭」，支持浏览器操作、内置终端和蓝牙设备接入。

## 组成部分

| 组件 | 说明 |
|---|---|
| **服务器 + 网页** | 基于 Node.js 和 SQLite 的后端与网页聊天界面，负责登录认证、会话管理、模型调用、工具调用和数据存储。 |
| **Chrome 侧边栏插件** | 在浏览器侧边栏中使用同一套聊天界面，让助手读取和操作网页，也可按需启用远程模式。 |
| **安卓 App「獭獭」** | 基于 Jetpack Compose 的原生客户端，集成聊天、独立终端环境、蓝牙玩具设备控制和小米手环模块。 |
| ├ 聊天 | 与网页共用服务器和会话记录，支持流式回复、消息编辑、附件和工具调用。 |
| ├ 内置终端 | 基于 Termux 修改的独立 Linux 用户空间，提供交互式终端和命令执行工具。 |
| ├ 玩具设备控制 | 通过 Intiface 协议及相关蓝牙组件接入 Lovense 等兼容玩具设备，提供手动设备操作。 |
| └ 小米手环 9 Pro | 蓝牙连接与健康数据同步模块，目前为实验功能，仍有已知问题。 |

服务器可以独立部署，使用网页聊天不需要安装浏览器插件或安卓 App。

## 功能列表

### 聊天与会话管理

- 单用户密码登录，会话列表与历史记录持久化。
- SSE 流式回复，支持消息编辑、重新生成和版本选择。
- 网页、Chrome 侧边栏与安卓客户端共用服务端会话。
- 兼容 OpenAI 和 Anthropic 两种模型接口格式，后端负责协议转换。
- 支持图片、工具调用及工具结果回传。
- 可通过环境变量配置助手名称、头像、界面文字和系统提示词。
- 可选接入画图、表情包、联网搜索、语音通话和来电推送等服务。

### 浏览器操作

安装 Chrome 插件后，助手可以执行以下操作：

- 打开、读取、切换和浏览标签页。
- 点击网页元素、输入文字、滚动页面、后退和等待页面加载。
- 截取网页画面。
- 指定由助手操作的标签页，或让助手在独立的标签页组中工作。
- 在聊天中显示浏览器操作卡片、步骤缩略图和标签页入口。

付款、购买、转账、注销账号、修改密码以及向密码框或银行卡输入框填写内容等敏感操作需要额外确认。其他普通浏览器操作不会逐一请求确认。

可选的远程模式通过 WebSocket 连接服务器，允许经授权的外部网关调用浏览器工具。

### 安卓客户端

- **原生聊天**：支持 Markdown、代码与表格显示、图片和文件附件、消息引用、编辑、重发及工具卡片。
- **独立终端**：使用独立包名、文件目录和签名软件源，不依赖官方 Termux 应用。
- **命令执行**：助手可通过 `run_shell` 工具在内置终端里执行命令。
- **蓝牙玩具**：通过设备页面手动选择和操作 Lovense 等兼容设备。
- **小米手环**：面向小米手环 9 Pro 的连接与健康数据同步功能，涉及睡眠、心率、活动和运动摘要等数据。

> **注意**：内置终端与 App 处于同一应用权限环境，并非独立的安全沙箱。助手执行的命令可能访问应用私有文件，命令输出会回传至聊天服务器。请在执行前仔细检查命令内容。

## 目录结构

```text
kitty-web/
├── server/                     # Node.js 后端
│   ├── server.js               # 服务入口、登录、会话与流式聊天
│   ├── openai.js               # OpenAI 接口格式适配
│   ├── auth.js                 # 登录令牌签名
│   ├── bridge.js               # 远程浏览器连接与 MCP 接口
│   ├── browser-tools.js        # 浏览器工具定义
│   ├── browser-agent.js        # 浏览器助手
│   ├── media.js                # 画图与表情包
│   └── ring.js                 # 助手来电与推送
├── web/                        # 网页前端，网页与插件共用
│   ├── chat/                   # 聊天界面
│   ├── embed.js                # 与 Chrome 插件通信
│   ├── browser-tools.js        # 浏览器工具执行逻辑
│   └── sw.js                   # 推送通知 Service Worker
├── chrome-extension/           # Chrome Manifest V3 侧边栏插件
├── android/                    # 安卓客户端「獭獭」
│   ├── app/                    # 应用入口与原生聊天
│   ├── ui/                     # 界面组件
│   ├── terminal/               # 终端模块
│   ├── terminal-runtime/       # 终端运行环境
│   ├── device/                 # 设备控制模块
│   ├── droidplug/              # 蓝牙玩具相关组件
│   ├── band/                   # 小米手环模块
│   ├── native/                 # 原生代码
│   ├── upstream/               # 上游代码
│   ├── build-linux/            # 终端引导包与软件源构建
│   ├── artifacts/              # 构建产物与校验记录
│   └── docs/                   # 安卓端设计与开发文档
├── docs/
│   ├── DEPLOY-generic.md       # 通用部署指南
│   └── generic.env.example     # 环境变量模板
├── scripts/                    # 测试网关、插件定制等辅助脚本
├── Dockerfile
├── docker-compose.example.yml
├── package.json
└── LICENSE
```

## 部署服务器

后端使用 Node.js 22、内置的 `node:sqlite` 和 `ws`，不依赖额外的数据库服务。

详细部署说明见：

- [通用部署指南](docs/DEPLOY-generic.md)
- [环境变量模板](docs/generic.env.example)

### 1. 准备环境

需要准备：

- 一台能够运行 Docker 的服务器。
- 一个配置好 HTTPS 的域名，例如 `https://chat.example.com`。
- 一个 **OpenAI 兼容或 Anthropic 兼容的模型网关**，以及对应的 API Key 和模型名称。

支持的模型接口：

| 格式 | 接口路径 | `GATEWAY_FORMAT` |
|---|---|---|
| OpenAI 兼容 | `/v1/chat/completions` | `openai` |
| Anthropic 兼容 | `/v1/messages` | `anthropic` |

模型网关需要单独提供，本仓库不包含大语言模型推理服务。使用浏览器操作等工具时，所接入的模型及网关还需要支持工具调用。

### 2. 配置环境变量

获取仓库代码：

```bash
git clone https://github.com/your-name/kitty-web.git chat && cd chat
cp docs/generic.env.example .env
```

编辑 `.env`，至少配置以下项目：

| 变量 | 说明 |
|---|---|
| `APP_PASSWORD` | 网页及客户端登录密码。 |
| `SESSION_SECRET` | 用于签发登录令牌的随机字符串，至少 32 位。 |
| `GATEWAY_URL` | 模型网关根地址，例如 `https://api.example.com`，不带 `/v1`。 |
| `GATEWAY_API_KEY` | 模型网关 API Key，仅保存在服务器端。 |
| `GATEWAY_MODEL` | 网关支持的模型名称。 |
| `GATEWAY_FORMAT` | 接口格式，建议明确填写 `openai` 或 `anthropic`。 |
| `PUBLIC_URL` | 服务对外的 HTTPS 地址，例如 `https://chat.example.com`。 |

可使用以下命令生成 `SESSION_SECRET`：

```bash
openssl rand -hex 32
```

常用可选配置：

| 变量 | 用途 |
|---|---|
| `ASSISTANT_NAME` / `USER_NAME` | 助手与用户的显示名称。 |
| `APP_TITLE` / `AVATAR` | 网页标题与头像。 |
| `SYSTEM_PROMPT` / `SYSTEM_PROMPT_FILE` | 自定义系统提示词或提示词文件。 |
| `VOICE_URL` | 语音通话页面及来电功能。 |
| `STICKER_BASE_URL` | 表情包资源库地址。 |
| `CODEX_DRAW_BASE` / `CODEX_DRAW_KEY` / `CODEX_DRAW_MODEL` | 图片生成接口配置。 |
| `SEARCH_MCP_URL` | 提供联网搜索与网页提取工具的 MCP 服务。 |
| `BROWSER_AGENTS` | 浏览器助手配置。 |
| `BRIDGE_API_KEY` | 外部网关调用远程浏览器 MCP 接口的鉴权密钥。 |
| `EXTENSION_IDS` | 允许嵌入聊天网页的 Chrome 插件 ID。 |
| `VAULT_KEY` | 保险柜加密密钥，未设置时从 `SESSION_SECRET` 派生。 |
| `MAX_TOKENS` | 最大生成 token 数，默认 `4096`。 |
| `HISTORY_LIMIT` | 每次请求携带的最近消息条数，默认 `60`。 |
| `DATA_DIR` / `PORT` | 数据目录与监听端口，默认 `/data` 和 `3000`。 |

未配置相关外部服务时，基础聊天功能仍可使用。

> **密钥管理**：不要将 `.env`、API Key 或签名私钥提交到仓库。更换 `SESSION_SECRET` 会使现有登录和设备令牌失效。如果保险柜密钥由它派生，更换后还可能导致原有加密内容无法解密。

### 3. 使用 Docker Compose 部署

推荐使用仓库提供的 Compose 模板：

```bash
cp docker-compose.example.yml docker-compose.yml
docker compose up -d --build
docker compose logs -f
```

看到服务监听 `3000` 端口后，将 HTTPS 反向代理指向服务的 `3000` 端口。

打开 `https://chat.example.com`，输入 `APP_PASSWORD` 登录即可。

后续升级：

```bash
git pull && docker compose up -d --build
```

### 4. 使用 Coolify 部署

也可以使用 Coolify 直接从仓库构建：

1. 新建应用，选择仓库 `your-name/kitty-web`。
2. 选择需要部署的分支，构建方式选择 **Dockerfile**。
3. 将应用端口设置为 `3000`。
4. 配置 HTTPS 域名，例如 `https://chat.example.com`。
5. 添加持久存储卷，挂载到 `/data`。
6. 在应用环境变量中填写上述配置。
7. 部署应用，并通过 `/healthz` 检查服务状态。

启用远程浏览器功能时，还需确保反向代理支持 WebSocket 连接。

### 5. 数据持久化

**务必保留 `/data` 持久卷。** 容器重新构建或升级时，不应删除该卷。

主要数据包括：

| 路径 | 内容 |
|---|---|
| `/data/kitty.db` | SQLite 数据库，包括聊天记录、设备列表和远程操作记录。 |
| `/data/images/` | 生成的图片。 |
| `/data/stickers/` | 表情包缓存。 |
| `/data/push-vapid.json` | Web Push 密钥。 |
| `/data/ring-secret` | 自动生成的来电接口密钥。 |

保险柜数据也保存在持久卷中。建议定期备份 `/data` 和部署所需的密钥配置。

### 6. 本地开发

如需直接运行后端，使用 Node.js 22：

```bash
npm install
APP_PASSWORD=... SESSION_SECRET=... GATEWAY_URL=... GATEWAY_API_KEY=... DATA_DIR=./data COOKIE_SECURE=false node server/server.js
```

将命令中的 `...` 替换为实际配置，并按需设置模型名称和接口格式。

`COOKIE_SECURE=false` 仅适用于本地 HTTP 调试。正式部署应使用 HTTPS，否则登录 Cookie 和保险柜等功能可能无法正常工作。

## 安装 Chrome 侧边栏插件

插件采用 Manifest V3，通过 iframe 加载服务器上的 `/?embed=1` 页面。聊天界面、工具定义和操作确认逻辑主要由服务器提供，因此大部分功能更新不需要重新安装插件。

### 安装步骤

1. 获取仓库中的 [`chrome-extension/`](chrome-extension/) 目录。
2. 在 Chrome 地址栏打开 `chrome://extensions`。
3. 打开右上角的「开发者模式」。
4. 点击「加载已解压的扩展程序」，选择 `chrome-extension/` 目录。
5. 点击工具栏中的插件图标，打开侧边栏。
6. 首次使用时填写服务器地址，例如 `https://chat.example.com`，点击「连接」。
7. 输入服务器配置的登录密码。

仓库自带插件的 ID 由 `manifest.json` 中的 `key` 固定，服务器默认允许该插件嵌入。若更换或删除了该 `key`，需要将新的插件 ID 填入服务器的 `EXTENSION_IDS` 环境变量。

### 使用浏览器工具

在侧边栏中，可以点击「让助手控制此标签页」，将指定页面交给助手操作。未指定页面时，助手打开的网址会进入独立的标签页组，避免直接替换正在浏览的页面。

普通网页模式不提供插件本地浏览器工具。

### 可选：远程模式

远程模式允许已授权的浏览器通过 WebSocket 连接服务器，并由外部网关调用浏览器工具。

1. 在服务器配置 `BRIDGE_API_KEY` 和 `PUBLIC_URL`。
2. 打开插件侧边栏中的「这台电脑」。
3. 设置设备名称并启用远程操作。
4. 在外部网关侧配置对应的 `/mcp` 接口及鉴权。

使用期间需要保持电脑和 Chrome 运行。Chrome 最小化时可能无法截图。可通过插件开关或设备列表撤销远程访问授权。

> **权限提示**：插件需要读取和更改网站数据的权限。建议为远程模式建立独立的 Chrome 用户资料，不要与已登录银行、支付等敏感服务的日常浏览器环境混用。仅启用插件连接并不代表外部网关已经完成远程操作集成。

## 编译安卓 App「獭獭」

安卓工程位于 [`android/`](android/)，使用 Kotlin、Jetpack Compose 和 Gradle。

| 项目 | 说明 |
|---|---|
| 应用名称 | 獭獭 |
| 应用包名 | `app.kitty` |
| 目标架构 | `arm64-v8a`（`aarch64`） |
| 聊天界面 | 原生 Jetpack Compose |
| 终端环境 | 基于 Termux 修改的独立运行环境 |
| 蓝牙玩具 | Intiface 协议及相关蓝牙组件 |
| 手环模块 | 小米手环 9 Pro，实验性支持 |

### 构建流程概述

1. **准备安卓构建环境**  
   获取完整的 `android/` 工程，配置 Android SDK、Gradle 及工程所需的原生构建工具。

2. **准备终端引导包和软件源**  
   终端使用针对 `app.kitty` 独立构建的引导包及签名软件源。需要重新生成这些产物时，按照 Linux 构建文档配置宿主环境、上游源码、补丁和签名密钥。

3. **构建安卓应用**  
   使用工程内的 Gradle Wrapper 构建应用，调试版对应 `:app:assembleDebug`，本地单元测试对应 `:app:testDebugUnitTest`。

4. **真机验证**  
   在 ARM64 安卓设备上验证聊天连接、终端初始化、软件包安装、蓝牙设备连接及后台服务。

### 终端环境说明

内置终端与官方 Termux 分开安装、分开存储、分开签名，不使用官方 Termux 的应用目录、共享 UID 或软件源。

当前独立软件源只包含有限的软件包，并不是完整的 Termux 公共软件库。引导包包含基础终端、`apt`、`pkg` 和本地签名源，Python 等软件包需要另行安装。

构建过程中不得将软件源签名私钥打入 APK 或提交至仓库，也不应通过关闭签名验证来绕过软件包校验。

详细说明：

- [Linux 终端环境与软件源构建](android/build-linux/README.md)
- [引导包及构建产物说明](android/artifacts/README.md)
- [安卓端开发文档](android/docs/)
- [原生聊天模块说明](android/docs/chat-0.2.0.md)
- [小米手环模块设计说明](android/docs/Band-spec.md)

## 当前状态与已知问题

### 服务器与网页

- 支持单用户登录、流式聊天、会话管理和两种模型接口格式。
- 画图、表情包、联网搜索和语音通话等功能依赖额外的外部服务。
- `GATEWAY_FORMAT=auto` 的自动切换依赖特定的网关错误信息。接入其他模型服务时，建议明确指定 `openai` 或 `anthropic`。

### Chrome 插件

- 侧边栏与网页共用前端，服务器更新后通常刷新侧边栏即可。
- 本地浏览器操作依赖插件的网站访问权限。
- 远程操作需要额外的网关接入和鉴权配置，不能仅靠安装插件完成。

### 安卓 App

- 原生聊天仍处于测试阶段，协议与解析逻辑的本地单元测试不能替代完整的真机验证。
- 会话记录以服务器为准，在 App 中删除会话也会影响网页版。
- 内置终端目前为单交互会话，完整多会话功能尚未实现。
- 终端引导包与签名软件源已经过宿主环境校验及模拟安装，实际手机环境中的软件安装仍需验证。
- 蓝牙玩具以手动设备操作为主，实体 Lovense 设备连接、通知停止及实际物理停止效果仍需真机验证。

### 小米手环 9 Pro

**手环模块还没有完全修好，属于实验功能。** 当前已知问题如下：

| 问题 | 具体表现 |
|---|---|
| 夜间睡眠分期缺失 | 部分夜间睡眠记录没有深睡、浅睡分期。对应的手环文件里一直是「睡眠未结束」标记，原因仍在排查。 |
| 白天小睡识别异常 | 白天的小睡没有被识别成独立睡眠记录。 |
| 蓝牙连接不稳定 | 与手环的蓝牙连接大约每 35 秒断开一次，随后自动重连。 |
| 覆盖升级后后台服务未启动 | App 覆盖升级后，手环后台服务可能不会自动启动，需要手动打开一次 App。 |

现阶段不应依赖该模块获取完整、连续的健康记录。

## 第三方代码与许可证

本项目包含或使用了以下第三方开源代码：

| 项目 | 用途 | 许可证 |
|---|---|---|
| Termux | 安卓内置终端及独立运行环境，包含修改后的代码。 | GPLv3 |
| Gadgetbridge | 小米手环设备通信及相关功能，包含修改后的代码。 | AGPLv3 |
| buttplug | 玩具设备通信与控制相关组件。 | 见仓库内对应的 LICENSE 文件 |
| btleplug | 蓝牙低功耗设备通信相关组件。 | 见仓库内对应的 LICENSE 文件 |

各第三方组件保留其原有版权声明和许可证，具体许可条款以仓库内对应的 LICENSE 文件及源码声明为准。

**整个仓库按 GNU Affero General Public License v3.0（AGPL-3.0）发布。**

完整许可证文本见 [LICENSE](LICENSE)。