# 生成产物约定

2026-12-24 已生成 `app.kitty` / `aarch64` 独立引导包。143 个源码包构建出 267 个 DEB（含编译依赖与子包），实际内置源收录 99 个包，基础环境包含 84 个包。ZIP 为 75,316,977 字节，SHA-256 为 `e816ba4dc6b3c39d9c6ba0a251aefa33830941919db3746b8ec84d669181be5f`。

已用 Ubuntu APT 隔离读取 ZIP 内签名源并模拟安装 Python 3.14.11、Git 2.98.0、OpenSSH 10.6p2-2。三个包都未预装。未在手机运行或安装 APK。

- `bootstrap/bootstrap-aarch64.zip`：自有前缀的 Termux 引导包，内含已签名本地源，不能包含仓库签名私钥。
- `bootstrap/bootstrap-aarch64.zip.sha256`：对应 ZIP 的 SHA-256。
- `repository/`：本地源快照、包版本、来源和许可记录，供复现。

阶段一真机验收要求见 `../build-linux/README.md`。
