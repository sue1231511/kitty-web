# 獭獭的本地软件仓库 · 阶段一

目标：`app.kitty`，仅 `arm64-v8a`（Termux 配方名 `aarch64`）。必须和官方 Termux 分开安装、分开存储、分开签名。不通过官方 `com.termux` 的目录、插件、共享 UID 或仓库运行。

专用环境详见 [本机构建环境与首包记录](HOST.md)。包名补丁改动上游 `scripts/properties.sh` 的主变量，不仅仅是 export。构建不依赖手机或 APK。

## 本机编译与续跑

从 Windows PowerShell 执行：

```powershell
wsl.exe -d kitty-build -u builder --cd /home/builder/termux-packages --exec /bin/bash /mnt/d/kitty-build/kitty-web/android/build-linux/scripts/build-bootstrap.sh
```

使用已校验的 `libandroid-support` 基础包做签名和篡改测试；随后按上游配方构建其余软件包，成功后才封装。工作树和已完成包留在 Ubuntu 的 `~/termux-packages`，运行记录在 `~/.termux-build/kitty-debian-aarch64/`。同一时间只跑一次；断网或重启后用同一命令恢复。已识别的网络异常最多尝试三次，源码校验、编译、签名或封装错误不会无限重试。

本机仓库的 GnuPG 目录为 `~/.config/kitty-repository/gnupg`，仅限 builder 访问。密钥用于无人值守本地签名，无口令，不要提交或复制到项目。公钥为相邻的 `kitty-archive-keyring.gpg`，必须是该密钥的 `gpg --export` 二进制导出。不要在续编时重建密钥。单独重做封装用同目录的 `assemble-bootstrap.sh`。

### 宿主依赖补充

在 HOST.md 的基础环境外，专用 Ubuntu 还需要 `tcl autoconf-archive xsltproc docbook-xsl docbook-xml gtk-doc-tools`（含依赖 `libtcl8.6 tcl8.6 libxslt1.1 sgml-data docbook libosp5 opensp docbook-to-man python3-lxml`）。这些是构建工具，不进手机端仓库。还需 `pandoc triehash scons gobject-introspection bash-static asciidoc-base xmlto libxml2-utils`，最后两项安装时 `libxml2-16` 同步更新到匹配的 Ubuntu 安全版本。翻译工具 `po4a` 在 `~/.termux-build/_cache/kitty-po4a` 独立解包，`~/.local/kitty-gnu/po4a*` 只对工具本身设置 PERL5LIB，不升级系统 Perl。固定补丁 0002 适配本地源，0003 修复 `am` 和 `termux-tools` 的运行路径，0004 保留并校验 ICU 源码自带的 LICENSE。使用 `builder` 的 `~/.termux-build/_cache` 缓存上游指定的 CMake 4.5.2、Node.js 24.24.0 及 Ninja 1.13.2。顶层脚本用 `taskset -c 0,1` 限制子进程，确保 `nproc` 也只返回 2。

可选的 Windows 加速脚本 `scripts/prefetch-windows.py` 使用本机临时代理，要求已有 `order.txt` 和运行中的 kitty-build，下载后先在 Windows 校验，复制至 Ubuntu 缓存后再校验。上游 Cairo 1.18.6 的 `.tar.bz2` 地址可能返回 gzip。仅当 gzip 解压后的原始 tar 流用 bzip2 级别 9 重压缩后完全匹配 `packages/libcairo/build.sh` 的 SHA-256 才能入缓存，不可修改配方校验值。

## 构建输入与输出

- 固定 `termux/termux-packages` 提交见 `config/kitty.env`。在 Linux 的私有工作树里分别配置 `TERMUX_APP__PACKAGE_NAME`、目录派生逻辑和 `TERMUX_REPO_*`。不能通过伪装仓库的目标包名来下载官方 `.deb` 充当新前缀的依赖。
- 根据 `scripts/generate-bootstraps.sh` 的 apt 默认种子构建运行环境，加入 `config/repository-packages.txt` 所列软件的运行和构建依赖。单独构建签名本地源；同时适配 apt、keyring、pkg 的镜像逻辑，不能在失败时切回官方源。
- APK 初次展开的 `usr` 含基础终端、pkg、apt 和已验证的本地源。Python 保留在仓库而不是预装，确保 `pkg install python` 真正安装。仓库公钥随引导包分发；私钥不放进 APK、源码、日志或仓库目录。不要使用 `trusted=yes` 或允许未签名源。
- 先验证 Release 签名、索引和每个包的摘要，再验证前缀、架构、解释器路径和引导包的符号链接、二阶段。完成后将 ZIP 和 SHA-256 写入 `../artifacts/bootstrap/`，软件源快照和清单放入 `../artifacts/repository/`。没有自产引导包不得回退官方包。

## 仅复验已发布的 ZIP（PowerShell）

```powershell
wsl.exe -d kitty-build -u builder --cd /home/builder/termux-packages --exec python3 -IB /mnt/d/kitty-build/kitty-web/android/build-linux/scripts/verify-published.py
```

此命令不重编、不重新签名，也不改写正式快照。脚本校验 SHA-256 和 ZIP CRC，在临时目录读取包内公钥、仓库与 dpkg 状态，用宿主 APT 验签并分别模拟安装 Python、Git、OpenSSH。成功时输出 `Local-only installation simulation passed.`。这一步不执行 Android 二进制文件。

2026-12-24 发布的 [引导包与校验记录](../artifacts/README.md) 已通过上述验证。84 个基础包已写入引导环境，签名源共 99 个包（含这 84 个），不是完整的 Termux 公共软件库。仅复验时不需要使用签名私钥。

## 必须真机验证

1. 两个应用均可单独启动。獭獭内的 `echo "$PREFIX"` 必须为 `/data/data/app.kitty/files/usr`，且 HOME 在獭獭自己的 files 下。
2. 在未装 Python 的干净环境运行 `apt update`、`pkg install python`，确认实际下载来源为本地签名源。验证 `python -c 'import sys, ssl, sqlite3; print(sys.executable, sys.version)'` 及 `dpkg -s python`，结果不得来自官方 Termux。
3. 验证损坏的索引或包会被拒绝。不能为测试卸载或清空用户已有的官方 Termux。
4. 同一 APK 上手动选定蓝牙设备，核实前台通知在锁屏可见、停止动作可用。GATT 提交成功不是物理停止的证明，需由用户核对。未完成真机验证不标通过。
