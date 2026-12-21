# Muse Launcher · Muse 多账号启动器

<p align="center">
  <a href="#简体中文">简体中文</a> · <a href="#english">English</a>
  <br>
  <strong>多端版本 / Platforms:</strong>
  Android（当前） · <a href="https://github.com/seekstars306/muse-launcher-windows">Windows 版</a> · <a href="https://github.com/seekstars306/muse-launcher-ios">iOS 原生版</a> · <a href="https://github.com/seekstars306/muse-launcher-plugins">插件市场</a>
</p>

<p align="center">
  <img src="docs/screenshots/main.png" width="270" alt="Muse Launcher 主界面 / Main Screen">
</p>

<p align="center">
  <a href="../../releases"><img src="https://img.shields.io/badge/Release-v1.7.1-blue" alt="Release v1.7.1"></a>
  <img src="https://img.shields.io/badge/Android-10%2B-green" alt="Android 10+">
  <img src="https://img.shields.io/badge/System%20WebView-115%2B-orange" alt="System WebView 115+">
  <img src="https://img.shields.io/badge/Language-%E4%B8%AD%E6%96%87%20%7C%20English-purple" alt="Bilingual">
</p>

---

<a id="简体中文"></a>
## 简体中文

**把 muse.ai 网页版变成一个真正的 Android 应用**：每个账号一个完全隔离的运行环境、每个账号可配独立代理、支持全屏沉浸浏览与中英双语切换。原生壳 + WebView，轻量无广告、无任何数据上报。

> 📱 **其他平台**：[Windows 桌面版](https://github.com/seekstars306/muse-launcher-windows) · [iOS 原生版（iPhone / iPad）](https://github.com/seekstars306/muse-launcher-ios) · [官方插件市场](https://github.com/seekstars306/muse-launcher-plugins)

### ✨ 为什么需要它

在桌面放一个 muse.ai 的「网页快捷方式」，点开是浏览器标签页：单账号、无隔离、切换登录要反复登出登入。

Muse Launcher 用 AndroidX WebView 的 **Multi-Profile** 能力，给每个账号一套**完全独立**的 Cookie / localStorage / 存储空间：

- 账号之间互不串数据，像一台手机开了 N 个互不相通的分身；
- 登录状态持久保留，切回来还是登录态；
- 每个账号可以走**不同的代理出口**，适配多账号运营场景。

### 📱 功能一览

| 功能 | 说明 |
|---|---|
| 🛠️ 代理中继与额度看板（v1.7.1） | 内置本地代理转发层（原生支持**带账密 SOCKS5 / HTTP / HTTPS**、断网/切 VPN 自动重连与 407 失效代理精准诊断/一键直连）、侧栏展开态**周额进度条 + 刷新日期 + 剩余词元（xxxB）**、**休眠组**（移入即离线并隐藏防误触，完整保留登录态，点「启用」一键恢复上线）、Muse 角色头像/名称手动一键同步、全屏返回键优先网页后退、鸿蒙 6 / 旧版 WebView 兼容模式 |
| 🧩 扩展插件市场（v1.7.0） | 主程序保持零内置游戏，支持接入官方 [muse-launcher-plugins](https://github.com/seekstars306/muse-launcher-plugins) 在线商店与本地 `.zip` 导入；16:9 实机封面图、PC / 手机平台兼容性徽标与筛选、本地离线缩略图缓存，以及隔离沙箱 Bridge v1（Muse 燃料桥接 + 本地存储 + 语音识别） |
| 🔗 合并会话 / 联合工作组（v1.6.0 · 初步测试） | 将多个隔离账号合并为一个统一工作组：**周额最优先自动无感切号**（全员周额耗尽前绝不偷偷扣余额，全耗尽后弹窗确认再切余额模式）、**跨号图文 / 250MB 视频流式无缝续聊**（双缓冲切换 + 原生风格上下文缝合 + 临时媒体阅后即焚）、**统一原生对话列表**（支持新旁聊/已有旁聊直接打开、成员变动导致失效会话可见并可一键恢复）、**与普通账号齐平的完整配置**（头像/名称/代理/标签/桌面快捷方式）与极简零滑动顶栏。*该功能经初步测试，使用中如有问题欢迎通过 Issue 反馈。* |
| 🔐 多账号完全隔离 | 每账号独立 WebView Profile，Cookie / 存储 / 登录态互不相通 |
| ↕️ 账号拖动排序（v1.6.0） | 抽屉长按拖动排序，同时支持菜单「调整位置」（上移 / 下移 / 置顶 / 置底），顺序持久保存（感谢 [@does00](https://github.com/does00)） |
| 🌍 多语言支持（v1.5.1） | 全局设置支持切换 **跟随系统 / 简体中文 / English**，原生界面与 WebView 语言同步生效 |
| 🌐 每账号独立代理 | 支持 `http` / `https` / `socks5`，支持**带账密**的代理（以 Android Keystore AES/GCM 加密落盘），切换账号即时生效 |
| 📡 代理测活与出口 IP | 一键测试代理连通性（10 秒超时，显示耗时、**协议与出口 IP / 国家**），**测活通过才允许保存** |
| 🔌 mihomo / Clash 探测 | 优先通过 mihomo `external-controller`（`9090` / `9097`，`/version` + `/configs`）读取真实 `mixed-port` / `port` / `socks-port`；读不到再退回扫描 `7890–7899` 并逐口判定 HTTP / SOCKS5，一键填入。代理地址同时接受 `socks5h://` / `socks4a://` 写法 |
| 🧩 内置 mihomo 内核 + 订阅 | APK 自带 mihomo（arm64）。在账号配置页勾选「使用内置 mihomo」、填订阅地址并「更新并加载节点」，可选自动（最低延迟）或固定节点；每个账号独占一个 `127.0.0.1` 本地端口并绑定自己的节点，账号间出口互不影响。支持**多个订阅同时使用**（每个订阅一个 provider，账号可选「全部订阅自动」「某订阅自动」或某订阅里的固定节点，同名节点按订阅区分）。订阅地址走 Keystore 加密保存 |
| 💾 账号备份导出 / 导入（v1.6.0） | 全局设置支持 JSON 备份与恢复（默认不含代理账密，显式勾选才包含；导入按 ID 原地更新避免重复建号） |
| 🟢 登录状态识别 | 基于 muse.ai 登录会话 cookie 判断，匿名访问不会误判为已登录 |
| 🔍 搜索过滤 | 抽屉顶部搜索框，按**名称 + 标签**实时过滤列表和侧栏头像 |
| 🖼️ 图片头像 | 头像除 1–2 字符 / Emoji（自适应单行不截断）外，支持上传**图片或 SVG**（PNG / JPG / WebP / SVG，自动居中裁方存储） |
| 📌 桌面快捷方式 | 每个账号可在桌面创建独立快捷方式，**按侧栏命名显示账号头像图标**，点击直达该账号并自动全屏 |
| 🌗 日夜模式联动 | 侧栏与抽屉一键切换日间 / 夜间模式，**原生界面与 muse.ai 网页实时同步**并持久化 |
| ↩️ 外部页一键回 Muse | 在聊天中点外链跳转到非 muse.ai 网页时，自动浮出可拖动「返回 Muse」按钮，一键回到原对话 |
| 🎙️ 语音通话权限直通 | 应用获得系统麦克风权限后直接放行 muse.ai 语音通话，不再受浏览器站点权限拦截 |
| ⛶ 全屏沉浸与视频全屏 | 隐藏侧栏全屏浏览（左缘右滑或返回键唤回），并支持网页视频真全屏播放 |
| ⬇️ 媒体下载与自定义目录 | 支持 `blob:` / `data:` / `http(s):` 流式分块下载；默认自动归档到相册（`Pictures/Muse`、`Movies/Muse`）或 `Download/Muse`，支持自定义下载目录、实时进度/取消悬浮卡及长按图片保存 |
| 🔄 应用内一键在线更新 | 直接对接 GitHub Releases（自动复用账号代理），24 小时静默检查或手动检查，支持应用内流式下载、`.sha256` 完整性校验与自动拉起安装 |
| ⚙️ 统一全局设置 | 集中管理外观主题、界面语言、自动审批分级、主任务面板、默认下载目录与版本更新，精简抽屉底部功能区布局 |
| 🤖 4 档自动审批助手 | 默认关闭，支持 L0–L3 分级控制（含切号同步与全后台保活），优先永久允许，兼容动作动词权限卡与历史记录隔离 |
| 📋 跨账号主任务面板 | 全局设置内可选开启（默认关闭），实时汇总各账号待审核 / 进行中 / 已完成对话，点击直达对应会话并自动移除 |
| ⚡ 低资源占用 | 按设备内存动态控制 WebView 上限（2–3 个）、后台延迟 3 分钟自动回收非当前账号、空闲暂停 JS 定时器（保护语音通话与下载）、任务探针闲置零轮询、R8 精简至 ~1.9 MB |
| 📎 附件上传与空间支持 | 附件上传支持多选与 `ClipData` 解析、拍照临时文件自动清理，完整支持空间 iframe |
| 🕵️ UA 伪装 | 去除 WebView 标识，避免 muse.ai 误判为移动端而跳转应用商店 |
| 🧰 adb 自动化接口 | 提供一组 `am start` 参数，方便脚本批量管理账号 / 配置代理 |

### 🖼️ 界面预览

| 多账号抽屉（搜索过滤中） | 账号配置（头像 / 名称 / 代理 / 标签） | 全屏模式 |
|:---:|:---:|:---:|
| <img src="docs/screenshots/drawer.png" width="240"> | <img src="docs/screenshots/config.png" width="240"> | <img src="docs/screenshots/fullscreen.png" width="240"> |

### 📦 安装

1. 前往 [**Releases**](../../releases) 页面下载最新 `MuseLauncher-v1.7.1.apk`；
2. 直接安装（需允许「安装未知来源应用」）；
3. 系统要求：
   - Android 10（API 29）及以上；
   - 系统 WebView ≥ 115（多账号隔离依赖；版本过旧时启动会提示先更新 WebView）。

### 🚀 快速上手

1. **添加账号**：点侧栏底部或抽屉里的 ➕，会新建一个独立无痕环境并自动打开 muse.ai；
2. **登录**：在页面里正常登录即可，登录态会持久保留在该账号的隔离环境中；
3. **配置账号**：抽屉里点某账号的 ⚙️ 进入配置页，可设置头像（文字或上传图片 / SVG）、名称、代理、标签；
4. **切换账号**：点侧栏头像或抽屉行即切，切换时会先应用该账号的代理；
5. **切换语言**：抽屉底部打开「全局设置」→「界面语言」，可选 `跟随系统` / `简体中文` / `English`；
6. **桌面快捷方式**：配置页底部「创建快捷方式」，系统弹窗确认后桌面出现该账号的图标，点击直达并全屏；
7. **删除账号**：抽屉里点 🗑️ 二次确认后删除，会同时清掉该账号的全部隔离数据，桌面快捷方式一并失效置灰。

#### 配置代理

在配置页的「代理」卡片中填入代理地址，支持以下格式：

```text
127.0.0.1:7890
http://127.0.0.1:7890
http://用户名:密码@1.2.3.4:3129
socks5://127.0.0.1:1080
```

- 点 **探测**：自动扫描本机 Clash 端口 `7890–7899` 并逐口判定 HTTP / SOCKS5 协议后填入；
- 点 **测活**：临时应用该代理访问探针地址，返回「连接成功（耗时）· 协议 · 出口 IP（国家）/ 失败原因 / 超时」；
- **留空**表示跟随系统网络（系统开了 VPN/TUN 时即走 TUN）；
- 保存前会自动测活，**测活不通过的代理不会被保存**。

### 🤖 adb 自动化接口（仅 Debug 构建生效）

```bash
adb shell am start -n com.seekstars.muselauncher/.MainActivity \
  --el open_config 3 \
  --es proxy_preset 'http://user:pass@1.2.3.4:3129' \
  --ez proxy_save true
```

常用参数：`--ez show_drawer true`、`--el start_account <id>`、`--ez fullscreen true/false`、`--ez dark_theme true/false`、`--el open_config <id>`、`--es proxy_preset '<url>'`、`--ez proxy_autotest true`、`--ez proxy_save true`、`--es search_query '<kw>'`、`--ez add_account true`、`--el del_account <id>`、`--ez dump_auth true`。

### 🛠️ 本地构建

```bash
# 要求：JDK 17，Android SDK（compileSdk 34）
./gradlew testDebugUnitTest
./gradlew assembleRelease   # 输出 app/build/outputs/apk/release/
./gradlew assembleDebug
```

### 🔒 隐私与免责声明

- 应用**不包含任何统计、上报或第三方 SDK**（仅 AndroidX WebKit / AppCompat 与 AndroidSVG）；
- 系统备份已禁用（`allowBackup=false`），卸载即彻底清除本机隔离数据；
- 本项目是面向 muse.ai 网页版的个人效率工具，与 Meta / muse.ai 官方无关。使用时请遵守目标站点的服务条款与当地法律法规。

---

<a id="english"></a>
## English

**Turn the muse.ai web app into a true multi-account Android app**: every account runs in a completely isolated WebView profile with its own proxy, custom avatar, fullscreen mode, and built-in Chinese/English UI switching. Lightweight native shell + AndroidX WebView, zero ads, zero telemetry.

> 📱 **Other Platforms**: [Windows Desktop Edition](https://github.com/seekstars306/muse-launcher-windows) · [iOS Native Edition (iPhone / iPad)](https://github.com/seekstars306/muse-launcher-ios) · [Official Plugins Registry](https://github.com/seekstars306/muse-launcher-plugins)

### ✨ Highlights

| Feature | Description |
|---|---|
| 🛠️ Proxy Relay & Quota Bars (v1.7.1) | Built-in local proxy relay (native **authenticated SOCKS5 / HTTP / HTTPS**, auto-recovery on network/VPN switch, 407 proxy diagnosis & one-tap clear-to-direct), expanded sidebar **weekly quota progress bars + refresh date + remaining tokens (`xxxB`)**, **Hibernated Group** (goes offline while keeping login state intact, restores on explicit Wake), manual Muse character avatar/name sync, smarter fullscreen Back key priority, and HarmonyOS / WebView <115 compatibility mode |
| 🧩 Plugin Market & Sandbox (v1.7.0) | Zero bundled games inside the APK — install on-demand from the official [muse-launcher-plugins](https://github.com/seekstars306/muse-launcher-plugins) catalog or local `.zip` packages, with 16:9 cover thumbnails, PC/Mobile compatibility badges & filters, offline thumbnail cache, and isolated Bridge v1 sandbox (Muse fuel + local storage + voice) |
| 🔗 Merged Sessions / Workgroup (v1.6.0 · Beta) | Merge multiple isolated accounts into one unified workspace: **weekly-quota-first silent auto-handoff** (never silently spends paid balance while any member has weekly quota; prompts once before using balance only when all weekly quotas are exhausted), **cross-account image & 250 MB streamed video continuation** with native-style context stitching and ephemeral media cleanup, **unified native conversation list** (works in new and existing side chats, surfaces unavailable threads after member changes with one-tap recovery), full config parity (avatar, name, proxy, tags, shortcuts), and a minimal zero-scroll top bar. *Preliminarily tested — please report any issues via GitHub Issues.* |
| 🔐 True Account Isolation | Dedicated AndroidX WebView `Profile` per account — cookies, storage, and login sessions never mix |
| ↕️ Account Drag-Reorder (v1.6.0) | Long-press to drag-reorder accounts in the drawer or use the overflow **Reorder** menu (Up / Down / Top / Bottom), persisted across restarts (thanks [@does00](https://github.com/does00)) |
| 🌍 Multi-Language Support (v1.5.1) | Switch between **System / 简体中文 / English** in Global Settings; syncs with both native UI and WebView |
| 🌐 Per-Account Proxy | Supports `http` / `https` / `socks5` (credentials encrypted at rest via Android Keystore AES/GCM), applied automatically on switch |
| 📡 Proxy Health Check & Clash Scan | Scans local Clash ports `7890–7899` with per-port HTTP/SOCKS5 protocol detection, and displays protocol + exit IP / country on test |
| 💾 Account Backup Export / Import (v1.6.0) | Export/import account metadata JSON in Global Settings (credentials excluded by default; idempotent upsert by ID) |
| 🟢 Session Status Indicator | Detects active `muse.ai` login sessions via `hatch_sess` cookie without false positives |
| 🖼️ Custom Avatars & Home Shortcuts | 1–2 chars / Emoji or PNG / JPG / WebP / SVG avatars; pin direct-to-fullscreen home screen shortcuts per account |
| 🌗 Dark / Light Theme Sync | One-tap toggle synced in real time with `muse.ai` web pages |
| ⚙️ Unified Global Settings | Centralized settings for theme, language, 4-level Auto-Approve Assistant (L0–L3), optional cross-account Task Board, download folder, and in-app GitHub Releases updater |
| ⬇️ Media Downloads & Floating Return | Streamed downloads (`blob:` / `data:` / `http(s):`) to Gallery or custom folder, long-press image save, and floating "Back to Muse" button on external links |
| ⚡ Low Resource Footprint | Memory-aware WebView LRU cap, 3-minute idle eviction, JS timer pause when idle (protecting voice calls & downloads), and R8-shrunk APK (~1.9 MB) |

### 📦 Installation

1. Download the latest `MuseLauncher-v1.7.1.apk` from [**Releases**](../../releases).
2. Install the APK (enable "Install unknown apps" if prompted).
3. Requirements:
   - Android 10 (API 29) or higher
   - Android System WebView 115 or higher (required for `Multi-Profile` isolation)

### 🚀 Quick Start

1. Tap **+** in the sidebar or drawer to create a new isolated account environment and open `muse.ai`.
2. Tap ⚙️ on any account row to configure its avatar, name, proxy (`127.0.0.1:7890`, `http://user:pass@host:port`, `socks5://...`), tags, or pin a home screen shortcut.
3. Open **Global Settings** at the bottom of the drawer to switch **Language** (`System` / `简体中文` / `English`), toggle theme, configure Auto-Approve (L0–L3), enable Task Board, pick a download folder, or check for updates.

### 🛠️ Build from Source

```bash
# Requires JDK 17 and Android SDK (compileSdk 34)
./gradlew testDebugUnitTest
./gradlew assembleRelease   # outputs app/build/outputs/apk/release/
./gradlew assembleDebug
```

### 🔒 Privacy & Disclaimer

- No analytics, tracking, or third-party ad SDKs.
- Cloud backup is disabled (`allowBackup=false`); uninstalling removes all local account profiles.
- Unofficial personal productivity tool for `muse.ai`, not affiliated with Meta / `muse.ai`. Please comply with the target service's Terms of Service and local laws.

---

## 📄 License

[MIT](LICENSE)

## 🔗 Links / 相关链接

- [Muse Launcher for Windows](https://github.com/seekstars306/muse-launcher-windows) — Windows WPF + WebView2 multi-account launcher / 对应的 Windows 版
- [Muse Launcher for iOS](https://github.com/seekstars306/muse-launcher-ios) — Native iOS 17+ / iPadOS SwiftUI + WKWebView launcher / 对应的 iOS 原生版
- [Muse Launcher Plugins Registry](https://github.com/seekstars306/muse-launcher-plugins) — Official audited plugin catalog / 官方扩展插件市场索引
- [LINUX DO](https://linux.do/) — Community & feedback / 交流与反馈社区


## 构建内置 mihomo 内核

内核二进制不入库，构建前执行一次（CI 已自动执行）：

```bash
./scripts/fetch-mihomo.sh   # 下载 MetaCubeX/mihomo 的 android-arm64 版并校验 SHA-256
```

没执行时照常能编译，只是配置页会提示"此版本未内置内核"。升级内核：改脚本里的 `VERSION` 与 `SHA256`。

内置内核的安全约定：每个账号的策略组都把 `REJECT` 放在第一位，订阅没加载或所选节点被订阅删除时流量会被拦截，**不会回落直连**（实测 mihomo 的空策略组默认走 COMPATIBLE=直连，会泄露真实 IP）。

## 固定签名

CI 用仓库 Secrets 里的固定密钥给 release APK 签名，同一密钥签出的版本可以直接覆盖安装升级：

| Secret | 内容 |
| --- | --- |
| `MUSE_KEYSTORE_BASE64` | 密钥库文件（PKCS12）的 base64 |
| `MUSE_KEYSTORE_PASSWORD` / `MUSE_KEY_PASSWORD` | 库密码 / 密钥密码（PKCS12 两者相同） |
| `MUSE_KEY_ALIAS` | 密钥别名 |

构建结束会用 `apksigner` 校验证书 SHA-256 指纹，和 `.github/workflows/build.yml` 里固定的指纹不一致就让构建失败，避免误用别的密钥。**务必另存一份密钥库**：GitHub Secrets 只能写入、无法读回，丢了就没法再发布可覆盖升级的版本。

本地签名构建：

```bash
export KEYSTORE_PATH=/path/to/muse-launcher-release.keystore
export KEYSTORE_PASSWORD=... KEY_ALIAS=muse KEY_PASSWORD=...
./scripts/fetch-mihomo.sh && ./gradlew assembleRelease
```

### 内核启动稳定性

- **单实例**：启动前扫描 `/proc` 清掉所有 `libmihomo.so` 进程（上次应用进程遗留的孤儿、被系统冻结而卡死的），等端口释放后再拉起；起不来（端口被占 / 缓存锁）时清理后自动重试一次。此前日志里的 `address already in use` + `can't open cache file` 就是旧内核没被识别、又拉起了第二个。
- **启动闸门**：走内置内核的账号，页面等内核就绪（监听口已开、固定节点已选中）再加载，不再和内核启动抢跑。
- **自愈**：页面遇到代理类错误（代理连接失败 / 隧道失败 / 连接被拒）时自动确保内核在跑并重载，每个账号每分钟最多 2 次。
