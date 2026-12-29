# HachiNeo <img src="android/res/mipmap-xxxhdpi/ic_launcher.png" width="40" align="absmiddle" alt="HachiNeo icon" />

**简体中文** · [English](README.md) · [文档导航](docs/README.md) · [讨论区](https://github.com/chenshi723/hachineo/discussions) · [Issues](https://github.com/chenshi723/hachineo/issues) · [参与开发](CONTRIBUTING.zh-CN.md)

**把你的安卓手机和平板直接变成免 Root 的本地 AI 编程工作站：运行官方原版 Antigravity CLI（`agy`）与 Google OAuth / Gemini API Key / 自定义 Gemini 端点，内置全厂商通用的 Android 16+ 原生工作岛（灵动岛 / 实况通知），底层自带 19 个按需模块共 329 个真实 Linux 工具包（整包 273 包）——手机原地写代码、编译签名出 APK、跑无头 Chromium / Blender / Godot / Office、多会话并行干活，免云端沙箱、免 proot、零遥测。**

[![Release](https://img.shields.io/github/v/release/chenshi723/hachineo?color=4285f4&label=release)](https://github.com/chenshi723/hachineo/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/chenshi723/hachineo/total?color=4285f4)](https://github.com/chenshi723/hachineo/releases)
[![Stars](https://img.shields.io/github/stars/chenshi723/hachineo?color=4285f4)](https://github.com/chenshi723/hachineo/stargazers)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84)
![中英双语](https://img.shields.io/badge/%E8%AF%AD%E8%A8%80-%E4%B8%AD%E8%8B%B1%E5%8F%8C%E8%AF%AD_(%E5%8F%AF%E6%89%A9%E5%B1%95)-0ea5e9)
[![Lean 4 与现役 PBT](https://img.shields.io/badge/%E9%AA%8C%E8%AF%81-9_Lean_4_%E6%A8%A1%E5%9E%8B_%2B_7_%E7%8E%B0%E5%BD%B9_PBT-16a34a)](verify/README.md)
[![Obtainium](https://img.shields.io/badge/Obtainium-Track_Updates-7A6AF5)](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22ha.chi.neo%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fchenshi723%2Fhachineo%22%2C%22author%22%3A%22chenshi723%22%2C%22name%22%3A%22HachiNeo%22%7D)
[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-blue.svg)](LICENSE)

<p align="center">
  <a href="https://github.com/chenshi723/hachineo/releases/latest/download/hachineo.apk"><b>下载 APK</b></a>
  &nbsp;·&nbsp; <a href="#45-秒全卖点演示">观看 45 秒演示</a>
  &nbsp;·&nbsp; <a href="#拿一部手机现在就能直接干什么">能干什么</a>
  &nbsp;·&nbsp; <a href="#为什么选-hachineo">横向对比</a>
  &nbsp;·&nbsp; <a href="#安装">安装指南</a>
  &nbsp;·&nbsp; <a href="https://github.com/chenshi723/hachineo/discussions/1"><b>💬 机型打卡与反馈</b></a>
  &nbsp;·&nbsp; <a href="docs/assets/qq-group.jpg">QQ 群 1137344968</a>
</p>

> 💬 **刚装上或用过 HachiNeo？** 不需要写长篇大论，花 10 秒到 [**机型实测打卡 & 一句话反馈楼**](https://github.com/chenshi723/hachineo/discussions/1) 留一句你的机型/体验，去 [**功能许愿池**](https://github.com/chenshi723/hachineo/discussions/2) 点个 👍，或直接加 **QQ 交流群 `1137344968`**（[二维码](docs/assets/qq-group.jpg)）甩截图吐槽——每一条真实反馈都会直接影响下一版。觉得有意思也欢迎顺手点颗 **⭐ Star**！

<p align="center"><img src="docs/assets/hero.jpg" alt="HachiNeo 纯原生安卓本地 AI 编程工作站" width="100%" /></p>

## 45 秒全卖点演示

> **建议开启声音观看** — 本机原创轻电子配乐 + 中英双语字幕。*说明：本演示视频录制于早期版本，画面涵盖 10 国语言实切（含阿拉伯语 RTL 整屏镜像）、4 套莫奈皮肤与旧版定时任务；自 v0.4.3 精简后，当前版本内置中英双语（保留 `i18n/` 社区扩展）、3 套皮肤 6 套深浅主题，并退役了定时任务，核心的免 Root 手机直出 APK、平板三栏 Eruda、金融硬拦截设备操控、零遥测与 Lean 4 / 现役 PBT 均完整保留。*

https://github.com/user-attachments/assets/81e55efa-8032-4b1e-8182-8b3631fcdb4e

## 拿一部手机，现在就能直接干什么？

市面上多数手机 AI 工具只是把你的手机当成远程云端容器的显示屏。**HachiNeo 把执行权直接拿回你的手机芯片**——出门不带电脑、不 Root、不买中间商订阅，也能把整套开发流跑通：

| 核心卖点 | 你在手机 / 平板上直接获得的真实能力 |
|---|---|
| **📱 手机原地写代码，直接编译签名出 APK** | **免 Root、免 proot**，原生直跑 **19 个模块共 329 个官方 Termux 工具包**（整包 273 包：`clang 21`、Python 3.14 / `uv` / `ruff`、Node 26 / `bun` / `deno`、OpenJDK 21 / Kotlin / Scala / Maven、Go 1.27、Rust、PHP、Erlang / Elixir、Lisp / Scheme、Nim / Crystal / D、Haskell、`aapt2`/`d8`/`apksigner`、`git` / `git-lfs`、`tmux`）。终端里还可 `pkg install` 按需扩展，直接在手机上编出签名 APK 装回本机，甚至插根 OTG 线用 `usb-adb` 调试另一台手机。 |
| **🚀 离谱但真实的桌面级本地生态** | 应用内一键安装 `ed25519` 验签的可选大组件：**无头 Chromium**（AI 自动浏览网页、截屏、导出 PDF）、**Blender 3D**（GPU 渲染）、**Godot**（手机直接导出游戏 APK）、**LibreOffice / 中英 OCR / LaTeX / Typst**、**ffmpeg 9 硬件编码提速 3 倍以上**（`h264_mediacodec`）、本地 **`llama.cpp`** 以及重活防杀后台的 **`cc-mem` 内存管家**。 |
| **🔀 多账号与多接口并行 + 多子代理协作** | **官方原版 Google `agy`**（个人 Free / Pro / Ultra 与企业号）、**Gemini API Key** 与**自定义 Gemini 兼容端点**自由混搭，最多 **16 路对话同时运行**；支持任务清单、多子代理协同、运行中随时「立即发送」插话、「停止只会真停止」。 |
| **🤖 可选 AI“眼和手”（Shizuku + 设备工具）** | 可选 **Shizuku 免电脑无线调试一键激活**（重启自动重连）与 **设备工具 MCP + 无障碍读屏点按**，让 AI 帮你操作应用、发通知、分享文件——并在代码层对**银行、支付宝、密码管理器、2FA 动态口令与系统权限弹窗实施硬拦截**。 |
| **🏝️ 全厂商原生工作岛（Android 16+ 灵动岛）** | 基于标准 `POST_PROMOTED_NOTIFICATIONS` 与 `Notification.ProgressStyle`，**零悬浮窗权限、免伴侣 App、免厂商白名单**，直接接入**荣耀 MagicOS 灵动胶囊、ColorOS 流体云、小米 HyperOS 超级岛、Pixel / OneUI 实况通知**；内置 **10 套专属动作矢量图标**（思考/搜索/读写/跑命令/等你确认/出错/完成）与动态进度圆环，切后台也能在顶部胶囊实时盯进度、一键回会话确认（[详见 `docs/work-island.zh-CN.md`](docs/work-island.zh-CN.md)）。 |
| **🎨 144Hz 纯原生主力机手感 + 中英双语界面** | 拒绝 WebView 卡顿套壳，纯 Java 零 Gradle 原生界面实现**冷启动零 Chromium** 与 **VSYNC 丝滑字符流式渐显**，实测 **120Hz `p50 3.67 ms` / `0%` 掉帧**；平板与折叠屏解锁**三栏分屏工作台**（对话 + 终端 / Git Diff / 离线 PDF、Word、Excel 与实时 HTML 小游戏，配合 **离线 Eruda 点选元素直接发给 AI 改**）；**3 套皮肤 6 套深浅主题**（含莫奈动态壁纸取色与自定义字体导入）；内置**中英双语界面**（保留开源 `i18n/` 工具链，支持社区自行扩展语种）。 |
| **🛡️ 敢装主力机的信任底气：零遥测 + Lean 4 与现役 PBT 守门** | **无自建服务器、无 Google Play Services、零第一方遥测**；双回环防重放 HMAC 鉴权，按需工具容器运行在随机 `.tools.hachineo.invalid` 零 Cookie 隔离源；核心安全与协议状态机沉淀了 **9 个 Lean 4.36.0 形式化模型（396 条公开定理 / 共 421 条、0 `sorry`）** 作为规格基线档案（早期 7 模型封存于 `v0.2.16` + 2 套新增核心模型），日常每次提交由现役 Node/Java 回归套件与 **7 套严格模式随机状态机属性测试（PBT）** 持续守门。 |

## 为什么选 HachiNeo？

| 对比维度 | 云端 AI 沙箱 | 普通 Termux / SSH 套壳 | **HachiNeo** |
|---|---|---|---|
| **代码与命令在哪跑** | 远端临时云容器（会话结束即销毁） | 纯命令行手配，或依赖家里电脑 | **本机原生 Linux（19 模块 329 包，免 Root / 免 proot，持久保留）** |
| **手机编 APK / 跑 Chromium / Blender / 调设备** | 做不到 | 需要大量手动踩坑与编译 | **应用内一键装验签组件 · ffmpeg 硬件 3 倍速 · Shizuku & OTG adb** |
| **手机与平板操作体验** | 网页聊天框 | 小屏黑框纯命令行 | **144Hz 纯原生界面 · 平板三栏分屏 · Eruda 点选直改 · 3 套莫奈皮肤** |
| **模型自由度与隐私** | 绑定单家订阅，源码上传云端 | 自行拼装脚本 | **官方原版 `agy` + Google OAuth / Gemini API Key / 自定义 Gemini 端点并行 · 零遥测** |
| **语言与工程可靠度** | 多为单一英文 | 无图形界面 | **内置中英双语（支持社区扩展）· 9 个 Lean 4 模型（396 条公开定理）+ 现役 PBT 守门** |

<p align="center"><img src="docs/assets/gallery.jpg" alt="HachiNeo 原生对话与基准、莫奈皮肤、Lean 4、Git 与终端" width="100%" /></p>

<details>
<summary><b>硬核工程师技术速览</b> — 15 个无环 <code>ui/*</code> 子包、L3 零 GC 渲染、10 字符等长重定位、<code>seccomp-enosys</code> 与 9 个 Lean 4 模型</summary>

- **纯 Java 零 Gradle 144Hz 原生界面**：15 个无环 `ui/*` 子包（`model` → `shell`，含纯原生 `ui/pages/` 与 `ui/settings/`）+ 最小核验 `RecyclerView 1.4.0` 运行闭包（[`third_party/androidx/`](third_party/androidx/README.md)）；3 套皮肤 × 深浅 6 套主题（`shise`、`qiusuo`、`zhuyue`）与纯 JVM `OklchMonet` 动态壁纸取色；120/144Hz GPU `translationY` 软键盘动画（动画帧零 measure/layout）；120Hz 暖滚动实测 `p50 3.67 ms` / `p95 4.67 ms` / `0` 掉帧；L3 渲染缓存三刀（`ParagraphGeometryCache` + `CodeWidthCache` + `CodeEdgeMetricsCache`）、零 GC 行内代码胶囊（`onLayout` 预拍平 `float[]`，`onDraw` 零分配）、单块防爆舱（`BlockShellFrame` + `SafeBlockBinder`）与本地自定义字体导入（`u:<id>`）。
- **免 Root 原生 Linux 执行层**：依托 10 字符等长前缀重定位（`com.termux` → `ha.chi.neo`）、`seccomp-enosys.c` 垫片与 `targetSdk 36` `exec-shim.c` + 内置 glibc 加载器，零 Gradle 直出 `targetSdk 28` / `36` 双 APK。
- **按需 D 类隔离工具容器与原生 ACP 运行时**：全部核心工作台、中栏 5 个管理整页（`ui/pages/`）与全窗 9 分类设置（`ui/settings/`）均为 100% 纯 Java 原生实现，常驻 0 WebView；仅终端、PDF/Office 文档查看器、内置浏览器与数学公式预览等 D 类工具按需挂载 `ToolWebPane`，运行于实例级随机 `.tools.hachineo.invalid` 虚拟源，保持 0 网关 Cookie、严格 CSP、禁用 SSE、按需懒加固（`ToolWebPane.ensureWebViewHardened()`）且不挂载宿主 `CCApp`。直连官方原版 `agy` ACP（原生 `/teamwork` 与 `/boost` 100% 原样透传）。
- **形式化与现役自动化验证（[`formal/`](formal/README.md) · [`verify/`](verify/README.md)）**：9 个纯 `Init` Lean 4.36.0 模型（0 Mathlib，396 条公开 / 共 421 条定理，0 `sorry`；早期 7 模型封存于 `v0.2.16` 规格基线，另新增 Peer Bridge 与 Native Dialogs 2 套核心模型），配合现役 Node/Java 回归单测与 7 套严格模式 PBT 持续守卫当前生产代码。

</details>

## 为什么做这个

安卓本来就跑在 Linux 内核上。在手机上用 AI 时，模型一旦要真正动手（写代码、编译 C/C++、跑 Python / Node、打 APK、用 git 推送），活儿通常会被送到云端沙箱，手机只剩一块屏幕。HachiNeo 把执行拿回你自己的设备：云端只做模型推理，代码、文件和工具链都留在本地，环境跨会话保持，智能体还能直接触达设备本身。设计思路见 **[设计哲学](docs/design-philosophy.zh-CN.md)**。

> HachiNeo 是独立的第三方项目，与 Google 没有隶属关系。它运行的是**官方原版 Antigravity CLI（`agy`）**：
> 安装时从 Google 官方渠道下载，按官方 sha256 清单校验，从不改动。

## 功能

点击展开下方任一分组，查看全部功能细节：

<details>
<summary><b>原生工作台、对话、停靠查看器、Git 与终端</b> — 144Hz 对话、平板多栏布局、离线代码 / Office / PDF / HTML 查看器、Eruda 开发者工具、Git 面板、多标签终端、中英双语界面</summary>

- **官方 Antigravity CLI + 原生图形界面**：对话、流式输出、思考、工具调用、文件浏览、会话历史。
  - Antigravity 干活时你发的消息会在对话末尾排队，标着*已排队*；**立即发送**会把其中一条塞进正在跑的这一轮，不打断它。**停止只会停止**——排队的消息会被暂停，绝不会自动发出。
  - `/compact` 等内置命令的结果会立刻显示。
  - 每条回复下面有实时生成计时，结束时定格成总耗时。
  - **外观、皮肤与自定义字体**：3 套皮肤（深浅 6 套主题，含 OKLCH 莫奈动态取色皮肤 `shise`），浅色、深色或跟随系统（状态栏同步跟随）。字体随应用离线内置，手机系统字体不会破坏排版；设置里可以切换界面字体、回复字体（衬线 / 无衬线）、字号（小 / 中 / 大 / 特大），或直接导入本地 TTF/OTF/WOFF/WOFF2 自定义字体（`u:<id>`，仅存本机私有目录）。
  - 你的消息在右边，回复占满宽度，和桌面版一样。两段回复之间的工具调用会折成一行“N 步”，点开看每一步。有待确认或失败的分组会自动展开。每条回复下面有**复制**（原始 Markdown）和**分享**（系统分享面板）。回复渲染 Markdown，支持表格、任务列表、LaTeX 数学公式和语法高亮代码块。
  - **横屏平板与展开的折叠屏**：按窗口宽度变成两栏（对话 + 右侧工作区）或三栏（再加一个常驻侧栏）。文件、停靠查看器、终端和内置浏览器在右侧打开，不盖住对话，分隔条可以拖。竖屏手机和窄分屏保持简洁单栏。
  - **切后台也能接着干**：一轮跑完或 Antigravity 等你确认时会有系统通知，不弹横幅。通知里只有*拒绝*和*打开*；要允许某条命令，必须回到应用里看完整内容再点。系统杀掉应用后重开，未完成的那轮会标成*已中断*并带一个*继续*按钮，排队的消息还在。
  - **会话管理**：侧栏的对话页可以按消息内容搜索和筛选，常用的对话可以置顶。删掉的会话先进入回收站。可以一个一个或全部选中，把会话导出成 zip——用系统*保存到*存到任意位置，或直接分享——再在另一台设备上导入，接着聊。
  - **终端**（顶栏）：真正的终端，带标签页，跑的是和 Antigravity 同一套 bash 与工具链——hx（Helix）、less、top、git 等等。一排附加按键补上手机键盘没有的东西（Esc、Tab、粘住的 Ctrl / Alt、方向键、Home / End、PgUp / PgDn、粘贴、字号）；文本视图可以长按选中复制输出。收起面板后终端继续跑，回来时回放输出。
  - **停靠文件查看 / 编辑**（从文件浏览器进入）：编辑文本和代码并保存——如果你打开之后文件在磁盘上被改过（比如 Antigravity 改了），覆盖前会先问你。Markdown 渲染后可以切换编辑；图片打开时按屏幕适配，点一下看 1:1；PDF 用 [pdf.js](https://mozilla.github.io/pdf.js/) 离线渲染（支持 CJK 文字和加密文件），页面滚动到才画。Word 和 Excel 文件直接打开；PowerPoint 和旧版 `.doc` 文件装了 LibreOffice 组件后会先转成 PDF。`.html` 文件显示为实时页面——同文件夹或父文件夹里的 CSS、JS 和图片都会加载，文件一改页面就重载，所以 Antigravity 写的浏览器小游戏点一下就能玩。右上角**分享**按钮经统一安全分享管线交给系统分享面板。
  - **开发者工具**：HTML 预览和内置浏览器可以打开随应用内置的 [Eruda](https://github.com/liriliri/eruda)——元素、控制台、网络、存储——离线可用。打开后**点选元素**会把你点的东西的选择器和一小段 HTML 塞进输入框，告诉 Antigravity 改哪里。
  - **Git 面板**（从文件浏览器或编辑器进入）：看改动、历史和逐行 diff，勾文件、写提交信息提交，还可以丢弃改动、切换或新建分支、拉取和推送。
  - **输入框下面直接换**：模型、思考强度（`reasoning_effort`）和权限模式。新对话的起始页可以先选项目和模型再说话。
  - 在接口与型号页拖动压缩线，选从哪里开始压缩。
  - **任务清单与子代理**：Antigravity 干长活时，**任务清单**在输入框上方，子代理各有一张卡片：一行写状态和当前步骤，还有谁跟谁说了什么、为什么的联络记录，以及它们的简报和报告都存成项目里的文件。后台命令也在那里列着，多了就折成一行，点开逐个查看和停止。
  - **附件**：＋面板第一行是附加文件、拍照、截屏和浏览文件。拍照打开系统相机，照片会按长边缩到 2048 px 并摆正再附加。截屏走 Shizuku，长按截屏可以 5 秒后截，给你时间切到想截的应用。从别的应用分享到 HachiNeo 也会附加文件。
  - **回复里的路径就是链接**：点一下 `/storage/emulated/0/…/report.pdf` 这样的绝对路径（或 `file.js:12`）就会在查看器里打开，文件夹则在文件浏览器里打开。Antigravity 被要求写完整路径，所以这招一直管用。读写文件的工具卡上也有一个 ↗ 按钮。
  - **内置浏览器**（顶栏的地球图标）：回复里的网页链接在应用内打开——看 `http://127.0.0.1:<端口>/` 的开发服务器很方便。宽屏时在右侧工作区打开，挨着对话。用的是系统 WebView，不增加下载。登录页面还是会交给你的常用浏览器。
  - **界面支持中英双语**（简体中文源 + 英文译文，覆盖 Web 与原生双轨；仓库保留 `i18n/` 工具链，社区可按需自行扩展其他语种）。
- **项目**：
  - 项目就是一个工作目录，加上它的 `AGENTS.md` / `CLAUDE.md` 和默认接口、模型、思考强度与权限；会话按目录归到项目下面。
- **用量与限额**：顶栏副标题后半段显示当前接口还剩多少额度，快用完会提醒，顶部极细进度线同步展示上下文占比。用量页记录对话、活跃天数和用过的模型，附一张月度报告卡可以保存或分享；只计用量，不记内容。

</details>

<details>
<summary><b>多接口接入、模块化 Linux 工具链、可选组件与设备能力</b> — Google OAuth / Gemini 端点、19 模块 329 个 Termux 包、Chromium / Blender / Godot / LibreOffice、Shizuku、设备工具、内存管家</summary>

- **几种接法**：
  - 在应用里用 Google 账户登录（个人 Free / Pro / Ultra，或 Gemini Enterprise / Google Cloud 企业账号）；在浏览器里授权后会自动回来，或粘贴授权码。账户卡显示用量限额和重置时间。
  - Gemini API Key（Google AI Studio）。
  - 自己加任意 Gemini 兼容端点（`gemini-custom`），填地址和 Key 就能用。
  - **按对话切换**：设置里的接口、模型和思考强度只是默认值，在对话里换只影响这一个对话。多个对话可以同时跑——一个走 Google 账户，另一个走 Gemini API Key 或自定义 Gemini 端点——互不干扰。
- **工具链按模块安装**（扩展 → 工具包模块）：拆成 **19 个模块**（基础 + 18 个按需可选模块，含 4 个自动复用的共享运行库层）：基础、命令行增强、C/C++ 构建、Autotools 与 Perl、安卓打包、GPU 图形、音视频、文档与数据、Go 语言、Node.js 生态、Rust 语言、Python 现代工具（uv / ruff）、JVM 语言（Kotlin / Scala / Groovy / Maven）、PHP（含 Composer）、Erlang 与 Elixir、Lisp 与 Scheme、现代编译型语言（Nim / Crystal / D）、复古语言（Tcl / Gforth / GnuCOBOL / SWI-Prolog）与 Haskell（GHC / cabal）。首次安装时自选模块，以后可以随时加装或卸载。每个模块都列出用途、主要命令、大小、依赖和哪些组件用它；敲了没装的模块里的命令，会告诉你去哪里找。
- **可选组件**（扩展 → 可选组件）：不随应用安装的大工具，需要再下载。每个构建都对应某个工具链版本，安装前按 SHA-256 和逐文件清单核对，卸载干净。
  - **浏览器组件（无头 Chromium）**：让 Antigravity 无头打开页面——截屏、导出 PDF、读渲染后的 DOM、用 `puppeteer-core` 写脚本浏览。附带一个技能，告诉 Antigravity 怎么用它。
  - **社区组件**：开发：GitHub CLI（gh）、Godot（无头运行、导出 APK）、Graphviz / PlantUML 画图、Hugo、逆向（rizin、binwalk）。媒体：Blender（无头合成与渲染、GPU 上跑 3D）、LilyPond（乐谱雕版）、音乐制作工具链。办公：LibreOffice、Pandoc、PDF 工具箱、OCR（中英）、LaTeX（Tectonic，支持中文）。AI：llama.cpp。3D 与科学：OpenSCAD、GNU Octave、科学 Python（numpy / scipy / matplotlib）。EDA：ngspice / gnucap、Icarus Verilog / Yosys。GPU：骁龙驱动（Vulkan / OpenGL / OpenCL）、Mali 驱动、GPU 跑分。网络：Cloudflare（wrangler）、rclone、QQ 机器人（原生 NapCat / SnowLuma，OneBot v11）。索引经过 ed25519 签名，验不过就拒收；社区组件会标出来，没人真机验过的构建会先问你。
- **一套完整的开发工具链**（整包 273 包、19 模块共 329 个唯一包，取自官方 [Termux](https://termux.dev) 仓库，构建方式与锁文件格式见 [devkit/README.md](devkit/README.md)）：
  - C/C++：clang 21 / lld、binutils / nasm、make / cmake / ninja、gdb / strace，另有 Autotools、Perl、bison / flex / gperf / libtool / ccache 等构建工具。
  - 语言：Python 3.14（pip、venv、tzdata、uv / ruff）、Node 26（npm、npx、pnpm / yarn / bun / deno）；Go 1.27（含 Android `linker64` 参数修正与 EACCES 回退）、Rust（`rust-analyzer`）、JVM（Kotlin / Scala / Groovy / Maven）、PHP 8.5（Composer）、Erlang / Elixir、Lisp / Scheme、Nim / Crystal / D、Tcl / Forth / COBOL / Prolog、Haskell（GHC 9.12 / cabal）等按模块安装。
  - 安卓打包：OpenJDK 21、aapt2 / d8 / apksigner——在手机上打 APK。
  - 版本控制与网络：git / git-lfs、ssh、curl；tmux 可管理长时间运行的终端会话。
  - 音视频：ffmpeg 9（x264 / x265 / VP9 / AV1 / Opus…），手机硬件编码（`h264_mediacodec` / `hevc_mediacodec`），比软件编码快 3 倍以上。
  - 命令行工具：rg / fd / bat / jq / sqlite3 / typst / ImageMagick…交互式 bash 里 Tab 补全能用；`hx-grammar` 只装你需要的 Helix 语法；typst 开箱就能找到系统 CJK 字体。
  - 还缺什么：终端里 `pkg install` 从 Termux 仓库装，`pkg verified` 列出实测可用的包。
- **系统权限（可选）**：[Shizuku](https://shizuku.rikka.app) 集成。终端里 `priv '<命令>'` 可以用 shell 身份跑 pm / am / settings / logcat / screencap…。
  - 设置里一键安装激活：从 Shizuku 官方发布下载（验签名证书），用系统安装器装好，再通过无线调试激活——不需要电脑。配对码在一直悬在屏幕顶部的通知里填，配对对话框保持打开。
  - 重启手机后，HachiNeo 会自己重新打开无线调试并激活 Shizuku（需要连着 Wi‑Fi）。
- **设备工具（默认关）**：在设置 → 设备工具里打开，Antigravity 就能发通知、读写剪贴板、分享文件到别的应用、打开链接或应用、查看电池和网络；读屏和点按走无障碍，是另一个单独开关。底层是走 Priv 调系统的 MCP 服务器。日历、邮件这类只做预填，保存和发送由你自己来。
- **内存管家（默认关）**：跑构建、渲染这类重活之前，通过 Shizuku 停掉白名单之外的后台应用，活干一半它们跑回来还会再停。你正在看的应用、分屏应用和带前台通知的一律不动。终端里用 `cc-mem run -- <命令>`。内存数字怎么读、怎么找吃内存的元凶：[docs/memory-management.zh-CN.md](docs/memory-management.zh-CN.md)。
- **USB 调试另一台设备**：用 OTG 线连上，跑 `usb-adb`，然后 `adb devices / install / shell` 照常用。
- **自检**：随包带的自检会把 70 多项工具和用法逐项跑一遍（包括 ffmpeg 和硬件编码探测）；工具说明会注入 Antigravity 的系统提示，让它知道这台设备上什么能用。

</details>

<details>
<summary><b>自动更新、运行前校验、扩展生态与排障工具</b> — 原子热更新、校验/修复、插件/技能/MCP、基线与项目信任核验、安全模式、诊断打包</summary>

- **自动更新**（默认开，可以关掉或在设置里手动触发）：
  - Antigravity CLI：从官方渠道静默更新（stable / latest，或固定到某个版本）；正在跑的对话不受影响。
  - HachiNeo 本身：下载好、验过签名再提示安装；有 Shizuku 时空闲自动装。有 targetSdk 28 和 36 两个 APK，更新跟着你装的那个走，设置里可以切换（只接受 36 的系统换过去就换不回 28）。
  - 工具包：只在 Wi‑Fi 下预先下载，下次打开应用时装上；你用 pip / npm -g 装的东西会保留。
  - 更新互相不打断：工具包正在下载或替换时，应用更新会等着。替换前先按发布清单核对，万一中途被打断（应用重启、进程被杀），下次启动会接着完成或回滚。
  - 设置里的**校验 / 修复**会按记录的哈希逐项核对工具链文件；修复会重装同一版本，保留你自己的包。每次启动也会快速检查一次。
- **扩展**：启用、停用、卸载已安装的 Antigravity 插件，从 zip 安装技能，增删改 MCP 服务器（长按或双击条目直接改，令牌只显示名字不回显）——都在扩展页。你自己的技能以 `/user:名字` 调用。
- **跑之前先检查**：
  - Antigravity CLI 只有和它那一版记录的 sha256 清单对上才跑。网关用自己那份运行时，启动前按安装包核对，包升级和工具包更新都动不了它。
  - 用户级配置（`~/.gemini/antigravity-cli/*`、`~/.gemini/config/mcp_config.json`、`~/.claude/*`）会对照你确认过的基线核验：任何带外改动或上轮残留的后台进程都要先弹卡确认再开跑（无人值守轮次直接拦截）。自动记忆目录会检查软链与超长文件（`>1 MiB` 改名 `.ccapp-skip` 并提示）。
  - 工作区自带的会自动运行配置（`.claude/` 与 `.gemini/` 设置、hooks，以及工作区或上级目录里的 `.mcp.json`）会先要求显式项目信任再启动（无人值守任务直接拦截）。
- **排障**：
  - **安全模式**：某个 hook、插件、MCP 服务器或 `AGENTS.md` 搞坏了东西，就打开安全模式，Antigravity 以受限模式启动——不加载自定义内容，登录、Key、会话和模型照旧。什么都不挪、不改，关掉就恢复。
  - **我卡住了 · 打包诊断**（设置里，安装失败的页面上也有）：诊断、自检、应用日志、网关日志和修复账本打成 zip 交给系统分享。打包前先给你看清单。密钥、令牌、邮箱和你发给 Antigravity 的消息内容会先 scrub 掉，对话记录本身不在包里。
  - **大白话的首装报错**：下载前先检查剩余空间，告诉你还差多少。离线、限流、校验和对不上这类失败都会用人话解释。*重试*会从已下载的部分续传。
  - **修复账本**：每次工具链安装、校验、修复和启动恢复都记下来（发现了什么、做了什么、成没成），在设置里能看。
  - **已知问题**：还没完全解释或排除的问题和目前掌握的情况，列在 [docs/known-issues.zh-CN.md](docs/known-issues.zh-CN.md)。
  - **权限**：每个权限是干什么的、什么时候问、拒绝会怎样，见 [docs/permissions.zh-CN.md](docs/permissions.zh-CN.md)。发现安全问题？按 [SECURITY.md](SECURITY.md#中文) 里说的私下报告。

</details>

## 安装

1. 从 [Releases](https://github.com/chenshi723/hachineo/releases) 下载 `hachineo.apk` 并安装。如果安卓说不兼容装不上，就用同一个发布里的 `hachineo-36.apk`（targetSdk 36，功能一样；平台差异见 [docs/known-issues.zh-CN.md](docs/known-issues.zh-CN.md)）。
2. 打开应用。首次启动会自动：
   - 下载工具链：先选模块，基础必选，命令行工具和 C/C++ 编译器默认勾上，总共约 400 MB（整包约 680 MB，其余语言模块按需随装随卸，首装页会按勾选实时计算下载与占用大小）；可续传、验 sha256 再解开；
   - 从 Google 官方渠道下载 Antigravity CLI。
3. 在设置里选接法：用 Google 账户登录、填 Gemini API Key，或配置自定义 Gemini 兼容端点。
4. （可选）装好并启动 Shizuku，再在设置里授权，就能用 `priv` 和更强的保活。

要求：Android 8.0+、arm64、约 4 GB 空闲空间。

带后缀的版本（比如 `v0.2.0-rc1`）是预发布版。应用内更新只推稳定版；预发布版去 Releases 里手动下载。

**厂商 ROM 上允许后台运行**：有些厂商的省电策略不理会前台服务，会在后台把整个应用冻住，正在跑的任务就停了。HachiNeo 在任务进行中检测到被冻住时，会在设置里准确告诉你去哪里改。

**离线安装**：先把 `devkit-ha.chi.neo.tar.gz` 下到手机上，首次启动时选“从本地文件选择…”，其他什么都不用下载，文件会先按已发布的版本核对再安装。

**版本**：v0.1.0 是第一个可用版本。每次发布都能直接覆盖安装，数据和装好的工具都保留。

## 交流与参与

- **📱 10 秒机型打卡 & 一句话反馈（推荐）**：不用填复杂模板，直接到 [**GitHub 讨论区 · 机型打卡楼**](https://github.com/chenshi723/hachineo/discussions/1) 报一下你的机型、系统版本、28/36 安装包与工作岛/使用体验；想提新点子或给功能排期投票，欢迎到 [**功能许愿池**](https://github.com/chenshi723/hachineo/discussions/2) 点 👍。
- **💬 中文即时交流群**：加入 **QQ 交流群 `1137344968`**（[查看群二维码](docs/assets/qq-group.jpg)），直接发截图讨论更省事。
- **🐛 报 Bug**：在应用内点 **侧栏左下角 → 到 GitHub 反馈**（或设置 → 排障），机型、ROM 版本与本机自检结果会自动预填；也可直接前往 [GitHub Issues](https://github.com/chenshi723/hachineo/issues) 或查阅 [文档导航](docs/README.md)。

**日常维护基本还是一个人，另有几位社区成员帮忙测试、审代码和红队测试，非常需要帮手。** 机型报告、译文校对、组件配方、文档和代码都欢迎，不会写代码也能帮忙。参与方式见 [贡献指南](CONTRIBUTING.zh-CN.md)。

## 工作原理

```mermaid
flowchart LR
  subgraph APK["hachineo.apk (P4 单 APK · 纯 Java 零 Gradle)"]
    UI["100% 纯原生 Android UI (15 无环 ui/* 子包含 pages/settings, RecyclerView 1.4.0, OklchMonet, 144Hz IME)"]
    TOOLS_WEB["按需 D 类隔离 ToolWebPane (终端 / PDF & Office / 浏览器 / 公式 · 随机 .tools.hachineo.invalid, 0 Cookie, 严格 CSP)"]
    UI -.->|"按需挂载 (不挂 CCApp)"| TOOLS_WEB
  end

  subgraph GW["双回环 Node 网关 (files/gw/ 独立运行时)"]
    G2["127.0.0.2 界面专用 + /api/native/* + SSE 总线"]
    G1["127.0.0.1 本地工具与回环接口"]
    GUARD["AccessAuth + PathGuard + 预排版沙箱"]
    G2 --- GUARD
    G1 --- GUARD
  end

  subgraph EXEC["本机原生执行环境 (files/usr/ 等长重定位 Termux)"]
    AGY["官方原版 Antigravity CLI (agy, SHA-256 校验)"]
    TOOLS["bash / clang 21 / Python 3.14 / Node 26 / OpenJDK 21 / git / Shizuku priv"]
  end

  UI <-->|"HMAC X-CC-Sig + 原生 SSE"| G2
  GUARD <-->|"ACP JSON-RPC 2.0"| AGY
  AGY --> TOOLS
```

> 历史图解参考（`v0.2.10` 快照）：[`docs/diagrams/`](docs/diagrams/README.md)（[浅色 PNG](docs/diagrams/hachimia-architecture.zh-CN-light.png) · [深色 PNG](docs/diagrams/hachimia-architecture.zh-CN-dark.png)）归档了早期标注源码行的系统核心与工具链路架构示意图（可交互 HTML 快照留存于 git 历史，详见 [`docs/diagrams/README.md`](docs/diagrams/README.md)）。

- **等长前缀重定位**：Termux 二进制在编译时把 10 字符包名前缀 `com.termux` 烘进了安卓应用数据路径（`<应用数据根>/com.termux/`）。包名 `ha.chi.neo` 和 `com.termux` 恰好同为 10 个字符，逐字节等长替换就能修好所有 RUNPATH、shebang 和配置路径——不用 `LD_LIBRARY_PATH`、不用包装脚本、不用改写 ELF 结构。zip / jmod 压缩包里的条目也一起改写。见 [devkit/README.md](devkit/README.md)。
- **seccomp**：安卓给应用进程装了一份系统调用白名单，白名单外的调用会被 SIGSYS 打死。Android 14 不允许 `epoll_pwait2`，glibc 程序启动就会被打死。[`seccomp-enosys.c`](android/native/seccomp-enosys.c) 把这类调用改成返回 ENOSYS，让程序走自己的兜底路径；`enosys-run` 用 ptrace 从外面给静态二进制做同样的事。
- **targetSdk 36**：Android 10 起，targetSdk 29 及以上的应用不能执行自己数据目录里的文件。常规 APK 还是 target 28。36 的包把 glibc 加载器放进 APK 的 native 库目录（系统允许执行），bionic 程序经 `/system/bin/linker64` 启动，执行垫片（[`exec-shim.c`](android/native/exec-shim.c)）把每次程序启动改写成这两种形式之一。两个 APK 功能一样，每个组件都在 36 的包上真机跑过。
- **网关访问控制**：网关监听两个回环地址：`127.0.0.2` 专给界面，`127.0.0.1` 给本地工具。每个 `/api/*` 请求都必须带应用私有目录里的 256 位令牌，还要过 Host 和 Origin 检查。会话 cookie 只在 `127.0.0.2` 的请求上认，按需 D 类工具容器（`ToolWebPane`）运行在随机 `.tools.hachineo.invalid` 源下保持 0 网关 Cookie，内置浏览器也拦着 `127.0.0.2`，所以 cookie 到不了设备上的其他服务。应用本身从不直接发原始令牌：每个请求只签一次（时间戳、一次性 nonce、启动 ID、监听地址、方法和 body 哈希的 HMAC），截获的请求没法重放。交出任何凭据之前，应用还会让网关用令牌做 HMAC 应答，证明应答的确实是真的网关。设备上的其他应用和网页驱动不了它。
- **凭据**：账户登录由 Antigravity CLI 自己完成。网关把授权地址交给系统浏览器，从不读取或保存 Google 凭据；一次性授权码也不经手（见 [条款与合规](#条款与合规)）。第三方 API Key 存在应用私有目录里，经环境变量交给 `agy`。

项目一直守的几条规则：

- **只跑官方版本，绝不改动。** Antigravity CLI 只从官方渠道来。APK 里不捆它。
- **不 Root、不 proot。** 工具链原生跑。平台限制用前缀重定位、seccomp 垫片和加载器解决，特权操作只走 Shizuku。
- **网关拥有运行。** 原生界面只订阅事件，视图重建、切后台、多会话并行都不会打断正在跑的一轮。
- **先验再信。** 工具包、模块、组件索引、通知和发布清单都按 ed25519 或 sha256 签名核对，并绑定到具体发布，防重放。
- **每次改动都要验证。** 四关自动化测试门禁（及可选 Lean 4.36.0 证明与成品 APK 验尸）守护每次发版，组件要注明是否真机验过。

## 隐私与数据保护

完整说明见 **[隐私与数据保护说明（PRIVACY.zh-CN.md）](PRIVACY.zh-CN.md)**。HachiNeo **没有用户账号体系、没有后端业务服务器、没有对话云同步，也没有任何第一方遥测或闭源统计 SDK**；以下每一项控制与边界均可直接在仓库源码中逐行核查：

- **零第一方遥测、零外部 CDN 与上游 CLI 边界披露**：
  - HachiNeo 本身不生成持久化安装 ID（`iid`）、不上传崩溃或使用统计，未集成 Google Play Services、ML Kit、Firebase、Sentry 或任何广告 SDK；原生界面与 D 类离线工具容器所用的全部脚本与字体均随包离线内置于 [`gateway/web/vendor/`](gateway/web/vendor/)。
  - **关于上游 Antigravity CLI（`agy`）的如实说明**：HachiNeo 启动的是你首次运行时从 Google 官方渠道下载的原版闭源二进制 `agy`（按官方清单校验 SHA-256，绝不反编译或打补丁，见 [`android/assets/scripts/install-agy.mjs`](android/assets/scripts/install-agy.mjs)）。`agy` 直连 Google 服务完成认证与模型推理，其进程内部可能包含受 [Google 隐私政策](https://policies.google.com/privacy)约束的官方诊断/遥测逻辑，该流量不经过 HachiNeo 任何服务器。此外，网关在构建子进程环境（[`gateway/gw/claude.mjs`](gateway/gw/claude.mjs) `claudeEnv`）时统一注入 `CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC="1"` 抑制非必要流量。
- **凭据隔离、本地字体、本地统计与诊断脱敏**：
  - 清单声明 `android:allowBackup="false"`（[`android/AndroidManifest.xml`](android/AndroidManifest.xml)），会话、设置、凭据及本地导入的用户自定义字体（`u:<id>`，[`gateway/gw/fonts.mjs`](gateway/gw/fonts.mjs)、[`UserFontStore.java`](android/java/ha/chi/neo/ui/theme/UserFontStore.java)）仅存于应用私有目录（`files/home/`），不进系统云备份，自定义字体绝不上传。
  - Google 登录走 `agy` 自有 OAuth 流程；HachiNeo 仅在本地检查凭据 JSON 文件是否为非空对象，**不提取、不记录、不上传任何 OAuth 令牌字段**（[`gateway/gw/agy-creds.mjs`](gateway/gw/agy-creds.mjs) `hasAgySessionFiles`、[`gateway/gw/login.mjs`](gateway/gw/login.mjs)）。
  - 本机网关仅监听回环 `127.0.0.2`（界面专用）与 `127.0.0.1`，要求 256 位安装令牌、Host/Origin 核验与启动期派生的单次防重放 HMAC 签名（[`gateway/gw/access.mjs`](gateway/gw/access.mjs)、[`android/java/ha/chi/neo/Events.java`](android/java/ha/chi/neo/Events.java)）。
  - 「用量」页仅统计本地会话文件，零网络请求（[`gateway/gw/usage.mjs`](gateway/gw/usage.mjs)）；「打包诊断」在调用系统分享面板前本地抹除密钥、令牌、邮箱与你发出的消息正文且不含会话记录（[`android/java/ha/chi/neo/Share.java`](android/java/ha/chi/neo/Share.java) `bundleLogs`）；「到 GitHub 反馈」仅在你主动点击时拼出浏览器预填链接供你审阅（[`gateway/gw/feedback.mjs`](gateway/gw/feedback.mjs) `issueDraft`）。
- **出站网络请求全量清单与一键关闭开关**（除你在对话/终端主动让模型执行的命令外，应用自身仅存在以下联网路径）：

| 用途 | 默认状态与关闭方式 | 目标地址 | 校验锚点与对应源码 |
|---|---|---|---|
| 模型推理与账户登录 | 你发消息或登录时触发 | Google 官方接口（经 `agy` ACP），或你自行填写的自定义 Gemini 兼容端点（`gemini-custom`） | [`gateway/gw/acp.mjs`](gateway/gw/acp.mjs)、[`gateway/gw/providers.mjs`](gateway/gw/providers.mjs)、[`gateway/gw/login.mjs`](gateway/gw/login.mjs) |
| 自动检查更新与问题版本记录 | 默认开（更新每 6 小时、兼容记录每 3 小时）；**设置 → 更新 → 自动更新** 可一并关 | `api.github.com`（`chenshi723/hachineo`）、`raw.githubusercontent.com`、`antigravity.google` 及官方 `agy` manifest 服务 | APK 验签名证书 + SHA-256；工具包验钉死 SHA-256 / `ed25519`；`agy` 验官方 manifest SHA-256 与 `ed25519` `.sig`（[`android/java/ha/chi/neo/Updater.java`](android/java/ha/chi/neo/Updater.java) `AUTO_EVERY`、[`android/assets/scripts/install-agy.mjs`](android/assets/scripts/install-agy.mjs)、[`gateway/gw/ccverified.mjs`](gateway/gw/ccverified.mjs) `refreshVerified`） |
| 维护者签名公告（每 3 小时） | 默认开；**设置 → 更新 → 接收维护公告** 可彻底关闭 | `raw.githubusercontent.com/chenshi723/hachineo`（纯静态 `GET`，无设备参数） | 强制核验内置 `ed25519` 公钥分离签名 `.sig`（[`gateway/gw/notices.mjs`](gateway/gw/notices.mjs) `refreshNotices`） |
| GitHub 第三方代理兜底 | **默认关闭**；仅主动开启 **设置 → 更新 → GitHub 第三方代理兜底** 且官方源失败时启用 | `gh-proxy.com`（外部公共代理，开启后对方可见你的公网 IP 与目标 URL） | 下载字节仍强制核对钉死 SHA-256 与签名（[`android/java/ha/chi/neo/Installer.java`](android/java/ha/chi/neo/Installer.java) `ghProxyEnabled`、[`gateway/gw/pget.mjs`](gateway/gw/pget.mjs) `ghProxy`） |
| 工具包与组件下载 | 首装或你在「扩展」页点击安装时触发 | GitHub Releases、Termux 官方及高校镜像 | 钉死 SHA-256、Termux PGP 签名或 `ed25519` 索引签名（[`gateway/gw/components.mjs`](gateway/gw/components.mjs)、[`gateway/gw/modules.mjs`](gateway/gw/modules.mjs)、[`android/assets/bin/pkg.mjs`](android/assets/bin/pkg.mjs)） |

- **权限最小化与金融/口令界面硬隔离**：
  - 绝不申请相机（`CAMERA`）、麦克风（`RECORD_AUDIO`）、定位（`ACCESS_*_LOCATION`）、通讯录、短信、通话记录、日历（`READ_CALENDAR`）、应用使用统计（`PACKAGE_USAGE_STATS`）、通知监听（`NotificationListenerService`）或录屏投影（`MediaProjection`），详见 [docs/permissions.zh-CN.md](docs/permissions.zh-CN.md)。
  - 设备工具与无障碍默认全关；开启需经系统锁屏验证（[`android/java/ha/chi/neo/Consent.java`](android/java/ha/chi/neo/Consent.java)）与前台原生弹窗确认（[`android/java/ha/chi/neo/DeviceTools.java`](android/java/ha/chi/neo/DeviceTools.java)），默认「用时自动开」模式下闲置 10 分钟自动调用 `disableSelf()` 自关（[`android/java/ha/chi/neo/A11y.java`](android/java/ha/chi/neo/A11y.java) `scheduleIdle`）；自动抹除密码框文本（`isPassword()`），并在无障碍通道下对当前活动窗口为支付宝、云闪付、手机银行、2FA 动态口令应用、密码管理器及系统权限控制器实施**硬性拦截**（[`android/java/ha/chi/neo/A11y.java`](android/java/ha/chi/neo/A11y.java) `isProtectedPackage`），禁止读屏、截屏与模拟点击；内存态安全守卫（[`gateway/guard/cc-guard.mjs`](gateway/guard/cc-guard.mjs)）与 ACP 权限卡片（[`gateway/gw/acp.mjs`](gateway/gw/acp.mjs)）对敏感操作强制逐次确认。
  - **第三方调用提示**：发往模型接口的提示词、代码与工具输出受对应服务商隐私政策约束；来路不明的第三方调用运营者可见经过的密钥与内容，切勿在不可信的第三方调用上处理敏感私密数据。
  - **双引擎隐私边界（Codnexture）**：HachiNeo（`ENGINE=agy`）始终保持绝对零遥测；同源构建的姐妹应用 **Codnexture**（`ENGINE=codex`，[`chenshi723/codnexture`](https://github.com/chenshi723/codnexture)）仅内置可随时关闭的零隐私匿名日活计数（仅随机本地 UUID + 版本号 + Android API 等级，每天最多 1 次，可在「设置 → 通用」一键关停并清掉本地 ID，服务端不存 IP；详见 [`CodexAnonStats.java`](android/java/ha/chi/neo/CodexAnonStats.java)、[`server/codnexture-stats/server.py`](server/codnexture-stats/server.py) 与 [PRIVACY.zh-CN.md](PRIVACY.zh-CN.md)）。

## 条款与合规

HachiNeo 希望遵守 Google 对运行 Antigravity CLI 的产品的要求。下面是应用实际的做法，你可以自己判断：

- **二进制怎么跑。** Antigravity CLI 文件就是官方 Android 构建的原样：按官方 sha256 清单核对，从不打补丁。
- **用 Google 账户登录。** 登录走 Antigravity CLI 自己的 OAuth 流程。你在 Google 页面上授权，agy 把令牌写进自己的凭据存储（应用从不读那个文件），登录后 agy 直接和 Google 的服务说话，不经过我们的任何进程。实际效果和 SSH 到一台你自己的 Linux 机器上跑 agy 再登录是一样的：这里 Linux 机器就是手机，应用是屏幕和键盘。每一轮都由你发起：你发出的消息在你自己的手机上、用你自己的账户、跑同一个原版 agy；涉及需要确认的操作一律等你本人确认——应用从不替你点“允许”。
- **一次性授权码。** 正常情况下浏览器会自动把码交回 agy，全程在本设备上，不经过应用。如果失败了（比如你在别的设备上授权），应用会打开内置终端跑 `agy`，你把码贴进 agy 自己的提示。终端就是个通用字节通道，和 Termux、SSH 一样；应用没有接收授权码的字段，从不解析、保存或记录它。
- **权限确认。** 和官方 CLI 一样，Antigravity 改文件、跑命令或联网前会先问你，你在对话里回答。默认模式是“逐项确认”；“全部放行”也有，但要先确认。
- **不转售、不做中间商。** HachiNeo 免费无广告，没有服务器，不提供、不代付、不转售任何模型用量：你用自己的账户登录或自带 API Key，用量直接记在你账上。

### 这个项目不做的事

- **不共享、不转售账户。** 一个订阅分给多人用，或把订阅用量包装成 API 卖，不支持；不会为此做功能，也不接受加这类功能的 PR，组件市场也不收这类组件。
- **不越狱。** 绕过模型的安全限制、套取它本来会拒绝的有害内容，不支持。
- **不批量控号。** 用智能体批量注册、养号、跑号，冒充真人去刷评论区，不支持。

第三方端点是另一回事：应用允许你接任意讲兼容协议的第三方端点，地址和 Key 由你提供。反向代理是技术；我们反对的是分拆订阅、转售用量、偷 Key、换模型——不是因为支付、地区或网络原因用代理。

第三方端点有真实风险：运营方能看到经过的代码、Key 和对话；共享或转售的账户可能被封；模型可能被换。这些风险由用户自己承担。

我们不去管别人怎么选。但这个项目不提供共享 / 转售功能，也不帮着排查这类用法。

## 构建

```sh
# 1. 构建 APK（零 Gradle：aapt2 → javac --release 17 → d8 → 签名）
sh scripts/build.sh                                # HachiNeo：产出 dist/hachineo.apk（targetSdk 28）
TARGET_SDK=36 sh scripts/build.sh                  # HachiNeo：targetSdk 36 包
ENGINE=codex OUT_APK=dist/codnexture.apk sh scripts/build.sh             # Codnexture（targetSdk 28）
ENGINE=codex TARGET_SDK=36 OUT_APK=dist/codnexture-36.apk sh scripts/build.sh  # Codnexture（targetSdk 36）
node devkit/devkit.mjs build --target ha.chi.neo   # 构建工具链（CI 也能做）

# 2. 现役自动化测试与架构门禁（静态门禁 + 单测 + 严格 PBT）
node i18n/scan.mjs --all && node scripts/native-lint.mjs && node scripts/native-host-lint.mjs && node --experimental-vm-modules scripts/gw-lint.mjs && node scripts/test-native-tools-browser.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
sh verify/pbt/run.sh --strict
node scripts/verify-apk-no-devbridge.mjs dist/hachineo.apk
sh formal/verify.sh                                # 可选：Lean 4.36.0（9 个模型，396 条公开 / 共 421 条定理，零 sorry；早期 7 模型封存于 v0.2.16 基线）
```

**双引擎同源开源仓库（HachiNeo + Codnexture）**：本仓库同时作为 **HachiNeo**（`ha.chi.neo`，`ENGINE=agy`，运行 Antigravity CLI，正式发行在本仓库 `chenshi723/hachineo`）与 **Codnexture**（`ha.chi.codnexture`，`ENGINE=codex`，运行 OpenAI Codex CLI，文档站与正式发行在 [`chenshi723/codnexture`](https://github.com/chenshi723/codnexture)）的统一 AGPL-3.0 开源源码仓。

**不用配环境**：GitHub Actions 会给每个 pull request 和每次推送到 main 在通过测试后同时构建全部 4 枚 APK（HachiNeo 28/36 + Codnexture 28/36），从那次运行的 Artifacts 里下载（见 [.github/workflows/apk.yml](.github/workflows/apk.yml)）。main 上的构建用发布密钥签名，能直接覆盖安装已发布的版本。fork 的 PR 用一次性测试密钥签名，得先卸载已发布的应用再装，最好用备用机。

要在自己机器上构建，装好 JDK 17、Node.js、Android SDK（build-tools 和一个 platform）和 NDK，再按 `build.sh` 开头的说明设置环境变量。`apk.yml` 就是个能跑的例子。脚本默认的工具路径指向作者的安卓平板。

正式版的签名证书 SHA-256：
- **HachiNeo（`ha.chi.neo`）**：`54:17:D7:59:89:DB:D0:B0:56:37:51:EE:69:A8:8A:39:80:C0:AD:53:18:24:BD:DE:A4:1B:D7:CA:DE:F4:0A:90`
- **Codnexture（`ha.chi.codnexture`）**：`85:1C:B7:1C:65:97:5E:23:0B:31:5F:64:C3:F5:36:84:10:09:B7:81:FC:45:56:37:5A:3A:F2:5F:15:53:0F:E6`

工具链由 GitHub Actions 构建发布：推一个 `devkit-YYYY.MM.DD` 这样的 tag（见 [.github/workflows/devkit.yml](.github/workflows/devkit.yml)）。
应用下载哪个版本的工具链由 [devkit-sources.txt](devkit-sources.txt) 定。那个版本的大小和 SHA-256 在 [devkit-pin.json](devkit-pin.json) 里，随 APK 一起发：首次安装（从 GitHub 或本地文件）和本地文件核对都信它，不信下载来源。它还钉了锁文件 `devkit.lock.json` 本身的 SHA-256，`build.sh` 在解开 glibc 加载器之前会先核对它，而不是只信 HTTPS。换版本时改前者，跑 `node scripts/pin-devkit.mjs "$(head -1 devkit-sources.txt)" devkit-pin.json`，两个一起提交；`build.sh` 会检查它们是否一致。

### 目录结构

| 目录 | 内容 |
|---|---|
| `android/java/ha/chi/neo/ui/` | 纯 Java 原生 Android UI：15 个无环子包（`model`、`store`、`theme`、`net`、`widgets`、`chat/contract`、`chat/blocks`、`chat/core`、`composer`、`drawer`、`files`、`pages`、`settings`、`web`、`shell`），每包均带 `≤ 30` 行 `README.md` |
| `android/` | 宿主壳（`MainActivity`、`Share`、`Updater`、`NativeHostBridge`）、Manifest、资源、内置原生 `assets/i18n/java-en.json` 词典（支持社区扩展）、D 类工具资产（`assets/native-terminal/`、`assets/native-documents/`、`assets/native-fonts/`）、终端辅助脚本（`assets/bin/`）、原生 C 辅助（`native/`）、APK 内置原版 glibc 加载器（`prebuilt/glibc/`） |
| `gateway/` | 双回环 Node.js 网关（`server.mjs` + `gw/`：ACP、`native.mjs`、`ui-blocks.js`、会话、文件、Git、组件等）与无构建 D 类离线工具资源及多语言词典（`web/`） |
| `formal/` | Lean 4.36.0 纯 `Init` 形式化验证套件（9 个模型、396 条公开 / 共 421 条定理、零 `sorry`；早期 7 模型封存于 `v0.2.16` 基线 + 2 套新增核心模型）及 `verify.sh` |
| `third_party/androidx/` | 经核验的最小 18 枚 Apache-2.0 `RecyclerView 1.4.0` 运行闭包（零 Gradle）；`third_party/` 下亦含 `shizuku/`（MIT）、`glibc/`（LGPL）、`7zip/`（LGPL）、`node-forge/`（BSD-3-Clause） |
| `i18n/` | 网关 / D 类工具译文表（`lang-*.txt`）、生成器（`mkdict.mjs`）与检查脚本（`scan.mjs`），见 [i18n/README.md](i18n/README.md) |
| `devkit/` | 工具链构建脚本与清单（[devkit/README.md](devkit/README.md)） |
| `server/codnexture-stats/` | 面向 Codnexture（仅 `ENGINE=codex`）的开源零隐私匿名日活统计后端（[README](server/codnexture-stats/README.md)） |
| `scripts/` | 构建、发版、静态门禁、契约与回归测试、成品 APK 验尸、工具包哈希绑定 |
| `docs/engineering/` | 工程架构、性能优化与安全复盘经验沉淀（总索引见 [docs/README.md](docs/README.md)） |

## 工程文档与经验沉淀

- **[文档总导航（docs/README.md）](docs/README.md)** — 用户文档、工程深度沉淀、贡献规范与历史归档的统一入口。
- **工程实践与经验沉淀（`docs/engineering/`）**：
  - [纯原生架构全景（`native-architecture.md`）](docs/engineering/native-architecture.md) — 单 APK 纯 Java 工作台分层、15 子包无环依赖矩阵、状态流与渲染管线（历史专题快照）。
  - [Web → 原生 UI 迁移手册（`ui-porting-playbook.md`）](docs/engineering/ui-porting-playbook.md) — 视觉保真迁移、4 套皮肤 Token 体系、`OklchMonet`、双轨字体与组件契约（历史专题快照）。
  - [性能工程与 144Hz 调优（`performance-engineering.md`）](docs/engineering/performance-engineering.md) — 120/144Hz 软键盘动画、L3 几何/测宽/边缘缓存、零 GC 行内胶囊与内存剖面实测。
  - [正确性工程与红队攻防（`correctness-and-redteam.md`）](docs/engineering/correctness-and-redteam.md) — 多轮对抗审计、协议与状态机边界修复及形式化验证闭环。
  - [本地网关、ACP 运行时、多语言与零 Gradle 构建（`gateway-bridges-and-i18n.md`）](docs/engineering/gateway-bridges-and-i18n.md) — 双回环网关、ACP 连接池、10 语言双轨 i18n 与四关 CI 门禁（历史快照）。
  - [Vibe Coding 纯原生化工程实战手册（`vibe-coding-playbook.md`）](docs/engineering/vibe-coding-playbook.md) — 17 万行纯原生项目的全貌复盘、人机协作分波流水线与可复用工程模板。
- **[Lean 4.36.0 形式化验证指南（formal/README.md）](formal/README.md)** — 9 个纯 `Init` 模型、396 条公开机器核验定理（共 421 条）、零 `sorry`（注：早期 7 模型封存于 `v0.2.16` 规格基线，现役生产代码持续由单测与 [`verify/pbt/`](verify/README.md) 守卫）：[`AccessAuth.lean`](formal/AccessAuth.lean)、[`BusReplay.lean`](formal/BusReplay.lean)、[`PeerBridgeCore.lean`](formal/PeerBridgeCore.lean)、[`NativeDialogs.lean`](formal/NativeDialogs.lean)、[`PathGuard.lean`](formal/PathGuard.lean)、[`QueueReconcile.lean`](formal/QueueReconcile.lean)、[`Sched.lean`](formal/Sched.lean)、[`PageWindowReducer.lean`](formal/PageWindowReducer.lean)、[`PermModeScopeTracker.lean`](formal/PermModeScopeTracker.lean) 及 [`verify.sh`](formal/verify.sh)。
- **[仓库总工程宪法（RULES.md）](RULES.md)** — 全仓唯一权威工程宪法入口、分层规范索引、通用铁律与必过交付门禁。
- **[原生演进工程宪法（RULES-NATIVE.md）](RULES-NATIVE.md)** 与 **[原生网关层说明（docs/native-gateway.md）](docs/native-gateway.md)** — 15 子包无环依赖矩阵、144Hz 零 GC 渲染红线、`Tr.f` `{0}` 占位规范、`native-lint.mjs` 静态门禁与 `native.mjs` / `ui-blocks.js` 沙箱契约。
- **使用与专题参考**：[设计哲学](docs/design-philosophy.zh-CN.md) · [大屏与折叠屏布局](docs/large-screen.zh-CN.md) · [架构图解](docs/diagrams/README.md) · [下载链与信任锚](docs/download-sources.zh-CN.md) · [权限说明](docs/permissions.zh-CN.md) · [内存管理](docs/memory-management.zh-CN.md) · [已知问题](docs/known-issues.zh-CN.md) · [手机构建 Operit2 案例](docs/operit2-on-device-build.zh-CN.md) · [PDF 工具箱](docs/pdf-tools.zh-CN.md) · [v0.1.0 初始迁移历史归档](docs/archive/HACHIMIA-MIGRATION.md)。

## 特别感谢

- **[Eruda](https://github.com/liriliri/eruda)**（liriliri，MIT）：预览和浏览器面板里的开发者工具；许可证在 [ThirdPartyLicenses/eruda](ThirdPartyLicenses/eruda/LICENSE)。
- **[Termux](https://termux.dev)**：工具链取自它的官方包。
- **[Shizuku](https://shizuku.rikka.app)**（RikkaApps）：不用 Root 的系统权限。
- **[OpenCC](https://github.com/BYVoid/OpenCC)** / [opencc-js](https://github.com/nk2028/opencc-js)：繁体中文界面字符串由它转换，再人工校对。

### 社区贡献者

- **[YQXYWM](https://github.com/YQXYWM)**：排查并提交跨版本升级后预下载开发工具包误判降级、启动期确认弹窗死锁导致无限重试循环的完整根因定位报告（0.1.15 同步修复）。

## 许可

HachiNeo 与 Codnexture 以 **GNU Affero General Public License v3.0（GNU AGPL-3.0）** 开源发布（详见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)）。历史继承的开源基座（Apache-2.0）保留完整原始许可文本于 [LICENSE-APACHE-2.0](LICENSE-APACHE-2.0)。

- **Antigravity CLI（`agy`）**：Google LLC 的专有软件，**不随本项目分发**，使用时须遵守 Google 相关服务条款与隐私政策。
- **OpenAI Codex CLI（`codex`）**：Apache-2.0 开源命令行工具，Codnexture（`ENGINE=codex`）首次启动时从 `chenshi723/codex-android-16k` 按需下载并校验 SHA-256（不打入 APK），使用时须遵守 OpenAI 相关服务条款与隐私政策。
- **随包 AndroidX RecyclerView 运行闭包**：源自 Google Maven / Maven Central 的原版 Apache-2.0 构件，见 [third_party/androidx/README.md](third_party/androidx/README.md)。
- **开发工具包与随包 LGPL 组件**：工具包取自 Termux 官方仓库，各包许可证（`license`）载于每个 Release 附带的 `devkit.lock.json` / `SBOM.tsv`；随 APK 分发的 glibc 动态加载器（[third_party/glibc/README.md](third_party/glibc/README.md)）、7-Zip 26.06（[third_party/7zip/README.md](third_party/7zip/README.md)）及著佐权工具包组件的对应源码拉取归档工具见 [`devkit/archive-sources.mjs`](devkit/archive-sources.mjs)，自每次二进制分发之日起至少三年内按书面请求（可在仓库 Issues 中提出）提供完整对应源码副本。
