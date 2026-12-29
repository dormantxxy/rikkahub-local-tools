<div align="center">
  <img src="docs/icon.png" alt="App 图标" width="100" />
  <h1>RikkaHub 本地工具增强版</h1>

基于上游 [RikkaHub](https://github.com/re-ovo/rikkahub) 的 Android 定制版，重点强化本地工具、工具链、扩展商店和工作区能力。

本仓库：`dormantxxy/rikkahub-local-tools`

</div>

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

## 📌 项目说明

保留上游的聊天、供应商、模型、MCP、Skills、记忆、翻译等能力，并在此基础上增加了面向 Android 设备本机的工具链与自动化能力。

- 上游项目：[re-ovo/rikkahub](https://github.com/re-ovo/rikkahub)
- 本项目定位：本地工具 / Termux 工具链 / 扩展商店 / Rootfs、SSH 工作区增强
- 包名保持一致：`me.rerere.rikkahub`

## ✨ 相比上游的主要增强

### 🛠️ 本地工具（AI 可直接调用）

- 文件：`manage_files` / `search_code` / `list_file_tree`
- 命令：`run_shell`（系统命令）/ `run_cli`（工具链命令）
- 网络：`web_fetch`
- 设备：截屏、`logcat`、应用管理、`tap` / `swipe` / `input_text` / `ui_dump`
- 其他：`eval_javascript`、时间、剪贴板、TTS、日历、屏幕使用时间、图表
- 权限：设备级工具需要 root 或 Shizuku；未授权时不会暴露给模型

### 🧰 工具链与扩展商店

- 统一 Termux-like prefix 环境，一套 PATH / LD_LIBRARY_PATH / HOME / TMP
- 支持安装 `git`、`python`、`node`、`apktool`、`kotlinc` 等扩展
- 扩展商店：Termux 官方仓库（约 3000+ 包），在线索引、依赖自动安装
- 下载走国内镜像，安装带实时进度，卸载会级联清理依赖
- 隔离平台 stub 库，避免和系统命令（如 `screencap`）的动态库冲突

### 📦 工作区

- 工具链工作区：文件与终端共用同一个 prefix 环境
- Rootfs：基于 proot 的 Linux 环境
- SSH：连接远程主机执行命令、编辑文件
- Rootfs / SSH 工作区下自动隐藏设备级工具，避免误操作本机

### 🔧 其他修复

- JVM 临时目录、`swipe` / `ui_dump` 重试、`run_shell` 自动分流
- 中文输入、文件写入越界校验、已安装扩展清单自愈
- 文本选中后恢复选区导致的闪退修复

## 🚀 下载

前往本仓库的 Releases 页面下载最新构建：

- `app-github-arm64-v8a-release.apk`（绝大多数手机）
- `app-github-universal-release.apk`（通用）
- `app-github-x86_64-release.apk`（模拟器 / x86 设备）
- `source-v3.1.1-build*.zip`（对应构建的完整源码）

每个 Release 都附带对应 commit 的源码压缩包和发行说明。

## 📖 使用提示

- 开启本地工具：设置 → 助手 → 选择助手 → 本地工具
- 安装扩展：左侧抽屉 → 扩展商店
- root / Shizuku 权限缺失时，相关工具不会出现在模型可用工具里
- 未绑定工作区时的默认目录：
  - 有高级权限：`/storage/emulated/0/RikkaHub/workspaces/default/files`
  - 无高级权限：`/storage/emulated/0/RikkaHub/tmp`
- 工具链工作区：`/storage/emulated/0/RikkaHub/workspaces/<id>/files`

## 🔨 构建

- 推荐使用 GitHub Actions：推送到 `main` 会自动构建并发布 Release
- 本地构建需要 Android Studio / Android SDK，并在 `app/` 下提供 `google-services.json`
- Release 使用仓库内固定签名（`app/keystore/release.keystore`），可覆盖安装旧版本

技术栈：Kotlin、Jetpack Compose、Material 3 Expressive、Koin、Room、DataStore、OkHttp、kotlinx.serialization、Navigation 3。

## 📄 许可证

本项目基于 [GNU Affero General Public License v3.0](LICENSE)（AGPL-3.0）开源，保留上游版权与许可声明。