# 獭獭 0.2.0 · 聊天测试版

这是原生 Compose 调试版。保留 `app.kitty`、ARM64、独立终端环境和手动设备页。桌面入口默认聊天，底栏按聊天、终端、设备排序。服务器地址默认 `https://kitty.example.com`，可在登录页改为其他 HTTPS 地址。登录凭据以 Android Keystore 保护，密码不持久化。服务端仍是会话和分支路径的唯一来源，删除会话会影响网页版。

## 本轮工程文件

以下按相对工程根目录列出；不含 Gradle 输出、生成的中间文件和本文档本身。

| 文件 | 变化 |
|---|---|
| `app/build.gradle.kts` | 版本号 2 / 0.2.0；接入终端运行时；本地测试使用 JUnit 4 与 org.json |
| `app/src/main/AndroidManifest.xml` | 不导出的相机文件提供器，仅按 URI 临时授权 |
| `app/src/main/res/xml/chat_paths.xml` | 只共享相机缓存子目录 |
| `app/src/main/res/drawable/chat.xml` | 底栏聊天矢量图标 |
| `app/src/main/kotlin/app/kitty/MainActivity.kt` | 默认聊天、三页导航、日夜配色、通知指定页面 |
| `terminal-runtime/src/main/java/app/kitty/terminal/runtime/AuthorizedShell.kt` | 调用内置环境的 Bash，限制运行时长和回传大小，不复用交互式会话的当前目录与变量 |
| `terminal-runtime/src/main/java/app/kitty/terminal/runtime/TerminalService.kt` | 点击终端通知返回终端，而不是默认聊天 |

以下 18 个新文件均在 `app/src/main/kotlin/app/kitty/chat/`：

| 文件 | 范围 |
|---|---|
| `ChatScreen.kt` | 登录、侧栏、顶栏、宽屏常驻会话列表、输入框与确认弹窗 |
| `ChatModel.kt` | 会话增删改查、历史、编辑、版本、插话、5 秒合批、停止、同步与工具往返 |
| `ChatProtocol.kt` | 服务器校验、消息编号、分支父节点、工具结果和重试规则 |
| `ChatVault.kt` | 加密登录凭据、文字草稿和待发文字；不把原图或文件持久化为草稿 |
| `KittyApi.kt` | HTTPS、认证、请求体限制、取消；不向重定向目标发送凭据 |
| `Stream.kt` | SSE、增量内容、工具、媒体、撤回、跨轮与重复发送回执 |
| `ShellApproval.kt` | run_shell 参数、权限弹窗、一次性授权和输出封装 |
| `AttachmentContent.kt`、`AttachmentMedia.kt` | 附件类型与排序，图片朝向、白底、JPEG 85%、长边不超过 1568 像素 |
| `AttachmentZip.kt`、`Attachments.kt` | 本地 ZIP 解析、UTF-8 / GBK、相机与照片和文件多选、附件条 |
| `MessageModel.kt`、`MessageThread.kt` | 消息与工具结果分组、拆泡、引用、时间、长按、复制、编辑、重发、重新生成和版本选择 |
| `MarkdownParser.kt`、`MarkdownMessage.kt` | 轻量 Markdown、代码与表格渲染 |
| `MessageIcons.kt`、`MessageTools.kt` | 手绘图标和可展开工具卡片 |
| `MediaBubble.kt` | 带认证的图片、表情包、画图结果轮询、缩略图与大图 |

`app/src/test/java/app/kitty/chat/` 下的 5 个新测试文件：`AttachmentTest.kt`（9）、`ChatProtocolTest.kt`（7）、`KittyApiTest.kt`（3）、`MessageRenderTest.kt`（9）、`StreamTest.kt`（7）。测试使用合成消息、样本 ZIP 和内存模拟连接，不需要真实账号。局部复建命令：

```powershell
python D:\kitty-build\.tata-toolchain\run.py gradle --offline :app:testDebugUnitTest :app:assembleDebug
python D:\kitty-build\.tata-toolchain\run.py gradle --offline --stop
```

## 行为边界和待验收项

- 本轮不安装到手机、不用真实聊天发送消息。35 个本地测试覆盖协议与解析逻辑，不等于 Android 画面、真实 SSE 或设备已验收。还需真机核对登录恢复、网页与 App 同步、附件选择、相机、媒体、后台切换、键盘、暗色和宽屏布局。
- 参考包中的表情包是服务器下发的 `sticker`，支持接收显示和查看大图。没有新增独立的用户选表情库。文件按原网页转为文字、图片和 ZIP 内容块，不是任意二进制文件上传服务。
- 断网时按原消息编号有限重试。无法确认是否送达或进程被系统回收后，可由用户手动重试。附件不自动从磁盘重新读取。当前发送或等待合批时限制切换会话，避免跨会话串发。
- App 只在开关打开时声明 `run_shell`。每条命令须核对命令、工作目录和超时再批准；拒绝或在待确认时离开聊天页则不执行。默认 30 秒，上限 120 秒；标准输出和错误输出各最多 32 KiB，超出标记截断。首次终端安装不计入时限。同 UID 不是安全沙箱，命令可以访问应用私有文件，输出会发给现有服务器；主动脱离进程组的后台任务不能保证回收。未实跑手机 Bash 或实际工具回传。
- 本次没有实现电话、来电、推送、浏览器控制或远程电脑；未注册蓝牙控制工具，设备页保持手动操作。未修改服务器；现有后端可能按插件在线状态与配置自行追加浏览器或来电工具，客户端未提供执行入口不能等同于服务器全局关闭。
- 终端仍为第一阶段单交互会话，真机 `pkg install python`、实体 Lovense 连接与通知停止尚待验证。完整多会话与设备强度、节奏、自动重连等后续功能不在本次聊天交付中。
