# HachiNeo <img src="docs/assets/icon.png" width="40" align="absmiddle" alt="HachiNeo icon" />

**简体中文** · [English](README.md) · [文档导航](docs/README.md) · [讨论区](https://github.com/chenshi723/hachineo/discussions) · [Issues](https://github.com/chenshi723/hachineo/issues) · [隐私说明](PRIVACY.zh-CN.md) · [安全策略](SECURITY.md#中文)

**把你的安卓手机和平板直接变成免 Root 的本地 AI 编程工作站：运行官方原版 Antigravity CLI（`agy`）与 Google OAuth / Gemini API Key / 自定义 Gemini 端点，内置全厂商通用的 Android 16+ 原生工作岛（灵动岛 / 实况通知），底层自带 19 个按需模块共 329 个真实 Linux 工具包（整包 273 包）——手机原地写代码、编译签名出 APK、跑无头 Chromium / Blender / Godot / Office、定时后台干活，免云端沙箱、免 proot、免费无广告、零遥测。**

[![Release](https://img.shields.io/github/v/release/chenshi723/hachineo?color=4285f4&label=release)](https://github.com/chenshi723/hachineo/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/chenshi723/hachineo/total?color=4285f4)](https://github.com/chenshi723/hachineo/releases)
[![Stars](https://img.shields.io/github/stars/chenshi723/hachineo?color=4285f4)](https://github.com/chenshi723/hachineo/stargazers)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84)
![10 种语言](https://img.shields.io/badge/%E5%A4%9A%E8%AF%AD%E8%A8%80-10_%E5%9B%BD%E8%AF%AD%E8%A8%80_(%E5%90%AB_RTL)-0ea5e9)
![Lean 4 验证](https://img.shields.io/badge/Lean_4-7_%E6%A8%A1%E5%9E%8B_%C2%B7_304_%E6%9D%A1%E5%AE%9A%E7%90%86_%C2%B7_0_sorry-16a34a)
[![Obtainium](https://img.shields.io/badge/Obtainium-Track_Updates-7A6AF5)](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22ha.chi.neo%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fchenshi723%2Fhachineo%22%2C%22author%22%3A%22chenshi723%22%2C%22name%22%3A%22HachiNeo%22%7D)
[![License](https://img.shields.io/badge/%E5%85%8D%E8%B4%B9%E9%97%AD%E6%BA%90-Proprietary_%2B_Apache--2.0_%2F_LGPL-64748b)](LICENSE)

<p align="center">
  <a href="https://github.com/chenshi723/hachineo/releases/latest/download/hachineo.apk"><b>下载 APK</b></a>
  &nbsp;·&nbsp; <a href="#45-秒全卖点演示">观看 45 秒演示</a>
  &nbsp;·&nbsp; <a href="#拿一部手机现在就能直接干什么">能干什么</a>
  &nbsp;·&nbsp; <a href="#为什么选-hachineo">横向对比</a>
  &nbsp;·&nbsp; <a href="#安装与签名核验">安装与核验</a>
  &nbsp;·&nbsp; <a href="https://github.com/chenshi723/hachineo/discussions/1"><b>💬 机型打卡与反馈</b></a>
  &nbsp;·&nbsp; <a href="docs/assets/qq-group.jpg">QQ 群 1137344968</a>
</p>

> 💬 **刚装上或用过 HachiNeo？** 不需要写长篇大论，花 10 秒到 [**机型实测打卡 & 一句话反馈楼 (#1)**](https://github.com/chenshi723/hachineo/discussions/1) 留一句你的机型/体验，去 [**功能许愿池 (#2)**](https://github.com/chenshi723/hachineo/discussions/2) 点个 👍，或直接加 **QQ 交流群 `1137344968`**（[二维码](docs/assets/qq-group.jpg)）甩截图吐槽——每一条真实反馈都会直接影响下一版。觉得有意思也欢迎顺手点颗 **⭐ Star**！
>
> ✦ **偏爱 OpenAI Codex？** 欢迎顺路看看姐妹工作站 [**Codnexture**](https://github.com/chenshi723/codnexture)——同款 144Hz 纯原生安卓与 329+ 免 Root Linux 工具链，搭载官方 `codex-app-server` 与 16KB 页对齐安卓内核，独立包名可与 HachiNeo 同机共存（免费内测 · QQ 群 `552933101`）。可前往 [**双旗舰交互官网**](https://chenshi723.github.io/codnexture/)、[**Codnexture 文档导航**](https://github.com/chenshi723/codnexture/blob/main/docs/README.md) 或 [**双旗舰对比与共存指南**](https://github.com/chenshi723/codnexture/blob/main/docs/dual-flagship.zh-CN.md)。

<p align="center"><img src="docs/assets/hero.jpg" alt="HachiNeo 纯原生安卓本地 AI 编程工作站" width="100%" /></p>

## 45 秒全卖点演示

> **建议开启声音观看** — 本机原创轻电子配乐 + 中英双语字幕，45 秒看全：多会话并行与定时任务、免 Root 手机直出 APK 与 Chromium / Blender / Godot / Office 生态、平板三栏 Eruda 点选直改与金融硬拦截设备操控、**10 国语言实切（含阿拉伯语 RTL 整屏镜像）**、4 套莫奈皮肤、零遥测与 Lean 4 形式化数学证明。

https://github.com/user-attachments/assets/81e55efa-8032-4b1e-8182-8b3631fcdb4e

## 拿一部手机，现在就能直接干什么？

市面上多数手机 AI 工具只是把你的手机当成远程云端容器的显示屏。**HachiNeo 把执行权直接拿回你的手机芯片**——出门不带电脑、不 Root、不买中间商订阅、免费无广告，也能把整套开发流跑通：

| 核心卖点 | 你在手机 / 平板上直接获得的真实能力 |
|---|---|
| **📱 手机原地写代码，直接编译签名出 APK** | **免 Root、免 proot**，原生直跑 **19 个模块共 329 个官方 Termux 工具包**（整包 273 包：`clang 21`、Python 3.14 / `uv` / `ruff`、Node 26 / `bun` / `deno`、OpenJDK 21 / Kotlin / Scala / Maven、Go 1.27、Rust、PHP、Erlang / Elixir、Lisp / Scheme、Nim / Crystal / D、Haskell、`aapt2`/`d8`/`apksigner`、`git` / `git-lfs`、`tmux`）。终端里还可 `pkg install` 按需扩展，直接在手机上编出签名 APK 装回本机，甚至插根 OTG 线用 `usb-adb` 调试另一台手机。 |
| **🚀 离谱但真实的桌面级本地生态** | 应用内一键安装 `ed25519` 验签的可选大组件：**无头 Chromium**（AI 自动浏览网页、截屏、导出 PDF）、**Blender 3D**（GPU 渲染）、**Godot**（手机直接导出游戏 APK）、**LibreOffice / 中英 OCR / LaTeX / Typst**、**ffmpeg 9 硬件编码提速 3 倍以上**（`h264_mediacodec`）、本地 **`llama.cpp`** 以及重活防杀后台的 **`cc-mem` 内存管家**。 |
| **🔀 多账号与多接口并行 + 多子代理协作** | **官方原版 Google `agy`**（个人 Free / Pro / Ultra 与企业号）、**Gemini API Key** 与**自定义 Gemini 兼容端点**（`gemini-custom`）自由混搭，最多 **16 路对话同时运行**；原生 `/teamwork` 与 `/boost` 100% 直通，支持任务清单、运行中随时「立即发送」插话、「停止只会真停止」。 |
| **⏰ 定时闹钟自动干活 + 可选 AI“眼和手”** | **定时任务**由系统闹钟按 cron 唤醒，睡前定好计划半夜自动巡检（无人值守时涉及危险确认一律自动拒绝）；可选 **Shizuku 免电脑无线调试一键激活**（重启自动重连）与 **设备工具 MCP + 无障碍读屏点按**，让 AI 帮你操作应用、发通知、分享文件——并在代码层对**银行、支付宝、密码管理器、2FA 动态口令与系统权限弹窗实施硬拦截**。 |
| **🏝️ 全厂商原生工作岛（Android 16+ 灵动岛）** | 基于标准 `POST_PROMOTED_NOTIFICATIONS` 与 `Notification.ProgressStyle`，**零悬浮窗权限、免伴侣 App、免厂商白名单**，直接接入**荣耀 MagicOS 灵动胶囊、ColorOS 流体云、小米 HyperOS 超级岛、Pixel / OneUI 实况通知**；内置 **10 套专属动作矢量图标**（思考/搜索/读写/跑命令/等你确认/出错/完成）与单段平滑进度条，切后台也能在顶部胶囊实时盯进度、一键直达会话（[详见 `docs/work-island.zh-CN.md`](docs/work-island.zh-CN.md)）。 |
| **🎨 144Hz 纯原生主力机手感 + 全球 10 国语言** | 拒绝 WebView 卡顿套壳，纯 Java 零 Gradle 原生界面实现**冷启动零 Chromium** 与 **VSYNC 丝滑字符流式渐显**，实测 **120Hz `p50 3.67 ms` / `0%` 掉帧**；平板与折叠屏解锁**三栏分屏工作台**（对话 + 终端 / Git Diff / 离线 PDF、Word、Excel 与实时 HTML 小游戏，配合 **离线 Eruda 点选元素直接发给 AI 改**）；**4 套皮肤 8 套深浅主题**（含莫奈动态壁纸取色与自定义字体导入）；**10 国语言双轨界面与 10 语种内置帮助（含阿拉伯语 RTL 整屏镜像）**。 |
| **🛡️ 敢装主力机的信任底气：免费、零遥测与可核验签名链** | **免费使用、零广告、无自建服务器、无 Google Play Services、零第一方遥测**；双回环防重放 HMAC 鉴权、`.tools.hachineo.invalid` 零 Cookie 隔离工具容器、公开固定 APK 证书与 Ed25519 公钥，以及 **7 个 Lean 4.36.0 形式化验证状态机模型（304 条公开定理 / 共 325 条、0 `sorry`，发版前抓出并修掉 62 个真 Bug）**。 |

## 为什么选 HachiNeo？

| 对比维度 | 云端 AI 沙箱 | 普通 Termux / SSH 套壳 | **HachiNeo** |
|---|---|---|---|
| **代码与命令在哪跑** | 远端临时云容器（会话结束即销毁） | 纯命令行手配，或依赖家里电脑 | **本机原生 Linux（19 模块 329 包，免 Root / 免 proot，持久保留）** |
| **手机编 APK / 跑 Chromium / Blender / 调设备** | 做不到 | 需要大量手动踩坑与编译 | **应用内一键装验签组件 · ffmpeg 硬件 3 倍速 · Shizuku & OTG adb** |
| **手机与平板操作体验** | 网页聊天框 | 小屏黑框纯命令行 | **144Hz 纯原生界面 · 平板三栏分屏 · Eruda 点选直改 · 4 套莫奈皮肤** |
| **模型与隐私边界** | 绑定单家订阅，源码上传云端 | 自行拼装脚本 | **官方原版 `agy` + Google OAuth / Gemini API Key / 自定义 Gemini 端点并行 · 零遥测** |
| **全球化与工程可靠度** | 多为单一英文 | 无图形界面 | **10 国语言与 10 语种内置帮助（含阿拉伯语 RTL）· 7 个 Lean 4 模型（304 条定理）** |

<p align="center"><img src="docs/assets/gallery.jpg" alt="HachiNeo 原生对话与基准、4 套莫奈皮肤、Lean 4、Git 与终端" width="100%" /></p>

## 为什么做这个

安卓本来就跑在 Linux 内核上。在手机上用 AI 时，模型一旦要真正动手（写代码、编译 C/C++、跑 Python / Node、打 APK、用 git 推送），活儿通常会被送到云端沙箱，手机只剩一块屏幕。HachiNeo 把执行拿回你自己的设备：云端只做模型推理，代码、文件和工具链都留在本地，环境跨会话保持，智能体还能直接触达设备本身。设计思路见 **[设计哲学](docs/design-philosophy.zh-CN.md)**。

> **独立性与原版声明**：HachiNeo（`ha.chi.neo`）是由 **chenshi723** 独立维护的第三方项目，与 Google 没有隶属关系。它运行的是**官方原版 Antigravity CLI（`agy`）**：安装时从 Google 官方渠道下载，按官方 SHA-256 清单校验，从不改动。

## 功能总览

<details>
<summary><b>原生工作台、对话、停靠查看器、Git 与终端</b> — 144Hz 对话、平板多栏布局、离线代码 / Office / PDF / HTML 查看器、Eruda 开发者工具、Git 面板、多标签终端、10 语言界面</summary>

- **官方 Antigravity CLI + 纯原生图形界面**：对话、流式输出、思考过程、折叠工具步骤、文件浏览器、会话历史与回收站。
  - 运行中发的消息会自动排队，点**立即发送**可插话不打断；**停止只会停止**，绝不误发排队消息。
  - **外观、皮肤与自定义字体**：4 套皮肤 × 深浅 8 套主题（含莫奈动态取色 `shise`），内置离线字体并支持导入本地 TTF/OTF/WOFF/WOFF2 字体（仅存本机私有目录）。
  - **全量 10 语种内置帮助与可搜索更新日志**（侧栏 → 更多 → 帮助 / 更新日志）。
  - **横屏平板与折叠屏多栏布局**：自适应双栏 / 三栏，拖拽分隔条即可边聊边看终端、代码、Git Diff 与网页（[详见大屏布局说明](docs/large-screen.zh-CN.md)）。
  - **切后台稳跑**：Android 16+ 原生工作岛实况卡片 + 静默审批通知（仅提供*拒绝*与*打开*，批准高危操作必须回应用核对全文），被杀重开可一键续跑。
  - **多标签真实终端**：带手机端附加按键栏（Esc、Tab、粘性 Ctrl/Alt、方向键等），收起后后台持续运行并回放输出。
  - **离线停靠查看器与 Eruda**：编辑代码防覆盖冲突、离线 `pdf.js`、Word/Excel（装 LibreOffice 组件可看 PPT/DOC）、实时 HTML 预览 + 离线 Eruda **点选元素**直接回填输入框。
  - **Git 面板、定时任务与会话导入导出**：逐行 Diff/提交/切分支/推送；系统闹钟按 cron 无人值守巡检（审批一律拒）；会话可打包 zip 跨设备迁移。

</details>

<details>
<summary><b>多接口接入、模块化 Linux 工具链、可选组件与设备能力</b> — Google OAuth / Gemini 端点、19 模块 329 个 Termux 包、Chromium / Blender / Godot / LibreOffice、Shizuku、设备工具、内存管家</summary>

- **4 种原生连接方式**（按会话独立切换，最多 16 路并发）：Google 个人账号（Free / Pro / Ultra）与企业号 OAuth、Gemini API Key、自定义 Gemini 兼容端点（`gemini-custom`）。
- **19 个按需工具包模块（329 个官方 Termux 包，整包 273 包）**：含 `clang 21`、Python 3.14 (`uv`/`ruff`)、Node 26 (`bun`/`deno`/`pnpm`)、OpenJDK 21 + `aapt2`/`d8`/`apksigner`、Go 1.27、Rust、Kotlin/Scala/Maven、PHP 8.5、Erlang/Elixir、Lisp/Scheme、Nim/Crystal/D、Haskell、硬件编码提速 3× 的 `ffmpeg 9` 等，借助 10 字符等长重定位（`com.termux` → `ha.chi.neo`）实现**免 Root、免 proot** 原生运行。
- **Ed25519 验签可选大组件**：无头 Chromium、`gh`、Godot、Blender、LibreOffice、Pandoc、PDF 工具箱（[详见 `docs/pdf-tools.zh-CN.md`](docs/pdf-tools.zh-CN.md)）、中英 OCR、LaTeX、`llama.cpp`、OpenSCAD、Octave、科学计算 Python、EDA 与 GPU 驱动。
- **可选 Shizuku 与设备工具（默认全关）**：设置内一键无线调试激活 Shizuku（免电脑、重启自连）；设备工具 MCP 与无障碍需生物识别开启，代码层对**银行、支付宝/钱包、2FA、密码管理器与系统权限弹窗实施硬拦截**；内置 `cc-mem` 重活内存管家（[详见 `docs/memory-management.zh-CN.md`](docs/memory-management.zh-CN.md)）与 OTG `usb-adb`。

</details>

<details>
<summary><b>自动更新、完整度校验与排障</b> — 原子验签更新、校验/修复、插件/技能/MCP、安全模式与脱敏诊断</summary>

- **原子验签更新**（均可在 **设置 → 更新** 独立关闭）：静默更新官方 `agy`、证书校验的应用更新（自动跟随 `28` / `36` 轨道）、Wi-Fi 预下载可回滚工具链切换、一键**校验 / 修复**。
- **运行前防篡改与项目信任**：每次启动校验 `agy` SHA-256 与独立网关运行时，基线监控用户配置，工作区 hooks / `.mcp.json` 必须经你明确信任才放行。
- **安全模式与脱敏诊断包**：不删配置即可临时屏蔽扩展排障；诊断 zip 本地自动抹去密钥、邮箱与聊天正文，不含对话记录。常见问题见 [已知问题](docs/known-issues.zh-CN.md)。

</details>

## 安装与签名核验

1. 前往 [**GitHub Releases**](https://github.com/chenshi723/hachineo/releases/latest) 下载 **`hachineo.apk`**（`targetSdk 28`，默认推荐，兼容 Android 8.0+）。
   - 如果 Android 14–16+ 系统提示不兼容并拦截安装，改下同版本的 **`hachineo-36.apk`**（`targetSdk 36`，功能完全一致）。
   - 两版同包名（`ha.chi.neo`）、同版本号、同正式签名，可随时互相覆盖安装且不丢数据；并与旧版 `ha.chi.mia`、`cc.codroid` 完全独立、支持同机并存。
2. 首次打开 **HachiNeo** 会自动完成：
   - 按需勾选 Linux 工具包模块（默认基础+CLI+C/C++ 约 400 MB，整包约 680 MB，支持断点续传、SHA-256 校验及离线 `.tar.gz` 导入）；
   - 从 Google 官方渠道自动拉取并按 SHA-256 校验原版 Antigravity CLI（`agy`）。
3. 在 **设置** 中选择连接方式：Google 账户 OAuth 登录、填写 Gemini API Key，或配置自定义 Gemini 兼容端点。
4. *（可选）* 在 **设置** 中一键安装激活 Shizuku，解锁 `priv` 与更强后台保活。

**运行要求**：Android 8.0+、`arm64-v8a`、约 4 GB 可用存储空间。下载信任链详见 [下载源与校验说明](docs/download-sources.zh-CN.md)。

### 官方信任锚与签名核验

HachiNeo 独立分支采用**免费闭源**方式分发，为确保每位用户都能独立核验安装包真实性与隐私边界，以下信任锚全部公开固定：

- **应用包名**：`ha.chi.neo`
- **正式版 APK 签名证书 SHA-256**：`54:17:D7:59:89:DB:D0:B0:56:37:51:EE:69:A8:8A:39:80:C0:AD:53:18:24:BD:DE:A4:1B:D7:CA:DE:F4:0A:90`
- **Ed25519 清单与维护者公告签名公钥**：`8yAydjQPvXfodj6yjyW4YxE8l73H1aPocPN93x+GWvg=`
- **零第一方遥测与完整出站网络清单**：详见 [隐私说明](PRIVACY.zh-CN.md) 与 [权限说明](docs/permissions.zh-CN.md)——无自建后端、无 Play Services、`android:allowBackup="false"`，自动更新与维护者公告均可在设置中彻底关闭。
- **安全策略与漏洞私密上报**：详见 [SECURITY.md](SECURITY.md#中文)（安全问题请走 [GitHub 私密漏洞报告](https://github.com/chenshi723/hachineo/security/advisories/new)）。

## 社区与反馈

- **📱 10 秒机型打卡 & 一句话反馈（推荐）**：不用填复杂模板，欢迎到 [**GitHub 讨论区 #1 · 机型打卡楼**](https://github.com/chenshi723/hachineo/discussions/1) 报一下你的机型/系统、`28` 还是 `36` 包、工作岛亮没亮；有新想法欢迎去 [**讨论区 #2 · 功能许愿池**](https://github.com/chenshi723/hachineo/discussions/2) 点 👍 投票。
- **💬 中文用户 QQ 交流群**：欢迎加入 **QQ 群 `1137344968`**（[点击查看群二维码](docs/assets/qq-group.jpg)），随时甩截图聊体验。
- **🐛 Bug 与机型上报**：应用内点击 **设置 → 到 GitHub 反馈** 会自动带出机型、ROM 与自检摘要（不含日志与对话内容），或直接开 [GitHub Issue](https://github.com/chenshi723/hachineo/issues)。

## 许可与开源组件声明

- **免费闭源许可（[LICENSE](LICENSE)）**：HachiNeo **免费下载与使用**（无广告、零遥测）。自 `ha.chi.neo` 独立分支（`2026-12-14`）起，后续新增源码、资源与编译发行版采用 **专有许可（All Rights Reserved）**，源码在私有仓库独立维护，官方安装包仅通过 `chenshi723/hachineo` Releases 分发。
- **保留 Apache-2.0 历史基线（[LICENSE-APACHE-2.0](LICENSE-APACHE-2.0) 与 [NOTICE](NOTICE)）**：所有继承自历史开源基线的协议全文与版权归属声明均完整保留在 [NOTICE](NOTICE) 与 [LICENSE-APACHE-2.0](LICENSE-APACHE-2.0) 中。
- **上游专有程序与 LGPL 合规**：Antigravity CLI（`agy`）为 Google LLC 专有软件，绝不随 APK 打包分发。随包 LGPL-2.1 运行库（GNU C Library 2.44 动态加载器、7-Zip 26.06）与 Termux 工具链包均遵守各自原许可证；自每次二进制发布起至少三（3）年内，任何用户均可经由 [GitHub Issues](https://github.com/chenshi723/hachineo/issues) 书面索取完整的对应源码（Corresponding Source）。
