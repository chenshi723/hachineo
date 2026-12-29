# Security policy / 安全问题

English | [中文](#中文)

## Maintainer

- Security maintainer: `chenshi723/hachineo` maintainers
- To report a security problem, use the private channel under [Reporting a vulnerability](#reporting-a-vulnerability) below.

## Reporting a vulnerability

**Please don't report security problems in public issues or the QQ group.** Report them privately instead:

- **[Report a vulnerability](https://github.com/chenshi723/hachineo/security/advisories/new)** (GitHub private vulnerability reporting). Only you and the maintainer can see it.

Include what you found, how to reproduce it, which version you tested, and what an attacker would need (for example, another app on the same phone, or the gateway token). A rough report is fine; you don't need a polished write-up.

What happens next:

- You'll get a reply within a few days. The project is maintained by one person, so please be patient.
- Once confirmed, the fix goes into the next patch release, usually within days.
- After the release, the advisory is published. You'll be credited in the advisory and the release notes, unless you'd rather not be.

## Supported versions

Only the latest release is supported. Fixes are not backported.

## What counts

HachiNeo runs Antigravity CLI (`agy`) on the phone and serves its UI from a local gateway on `127.0.0.2` (and `127.0.0.1` for local tools). Other apps on the same phone can reach loopback ports, so the gateway requires a per-install token alongside Host, Origin and per-request HMAC checks. Things we especially want to hear about:

- getting past the token, Host or Origin checks, or reaching the gateway from a web page or another app;
- code in an HTML preview, a downloaded file, a web page, or an isolated D-class tool container (`ToolWebPane` / `BrowserToolPanel`) escaping its `.tools.hachineo.invalid` CSP / `WebMessagePort` / loopback restrictions to reach disallowed gateway routes, gateway cookies, or the app's native bridge;
- path checks that can be escaped (deleting, reading, or sharing outside the intended folder, including `brain/` artifact checks);
- bypassing the release `sealed()` gate that disables the dev-only local `127.0.0.1` OpenAI-compat bridge;
- anything that undermines the download checks for Antigravity CLI, the toolkit or components (see [docs/download-sources.md](docs/download-sources.md));
- crashing the gateway or wiping data with crafted input.

What the app's permissions are for, and what Antigravity can reach because of them, is explained in [docs/permissions.md](docs/permissions.md).

Not in scope: anything that already requires running arbitrary code as the app (Antigravity itself can run commands; that's the point of the app), problems in Antigravity CLI itself (report those to [Google](https://bughunters.google.com/)), and issues that need a rooted or already-compromised phone.

## What protects you, and when it stops

HachiNeo has no server. It doesn't relay, store or see your conversations or keys; everything runs on your phone. So what can be protected depends on the state of the phone.

**Ordinary phone, Shizuku only granted to apps you trust.** All of the following hold:

- Other apps can't use the gateway: every request needs the per-install token, and the Host, Origin and signature checks keep web pages and squatters out.
- Antigravity CLI, the toolkit, modules and components are only installed after their hashes or signatures check out.
- App data (keys, sessions, settings) sits in the app's private storage and is excluded from Android backup.

**One thing to know even then: Antigravity is you.** Antigravity and every command it runs act as the app itself, so they can read anything the app can, including your API key file. That's what makes Antigravity useful here, and it means a prompt injection (instructions hidden in a web page or file that Antigravity reads) can in the worst case reach everything in the app's data. Some sensitive actions ask you again first even when everything is allowed: touching key and credential files, reading the screen or tapping for you, reading the clipboard, and sharing files out of the app. That check is a backstop, not a wall; a command written in a roundabout way can slip past it. Read what Antigravity is about to run when it touches things you care about.

**You've granted Shizuku to an app you don't trust.** Shizuku gives shell-level access. A malicious app with it can turn on accessibility to read your screen, read shared storage and install apps. HachiNeo's checks don't help against that; only grant Shizuku to apps you trust.

**The phone is rooted, or someone has root on it.** Assume anything on the phone can be read, including your keys. HachiNeo doesn't try to detect root or hide from it; that only gives a false sense of safety. What still protects you is outside the phone:

- In your provider's console, set a daily spending limit and a balance alert.
- If you think a key has leaked, revoke it there and create a new one.

**Things we considered and chose not to do.**

- *Encrypting keys with Android Keystore.* Antigravity CLI has to receive the key in plain text to call the API, and anything that can ask the app to decrypt it, Antigravity included, runs as the same app. It would only stop someone who copies files off a rooted phone without touching running processes, at the cost of re-entering keys after every reinstall. Backup is already off.
- *Confirming risky actions on a second device.* That needs a server to hold the trusted devices, which this app deliberately doesn't have; a code generator stored on the same phone gives no extra protection.
- *Root or tamper detection.* It can always be bypassed.

## Instructions and conversation history

HachiNeo aims to follow Google's terms: it doesn't modify Antigravity CLI, doesn't remove its login methods, and doesn't touch your Google credentials. It also doesn't give itself a way to quietly rewrite what Antigravity is told:

- **No hidden system prompt.** What the app adds to Antigravity's instructions is fixed inside the signed release binary (inherited from the Apache-2.0 baseline): the list of tools on this device, how to write file paths, and the safety rules below. There is no setting that appends free text to the system prompt.
- **User-level configs are tracked against your confirmed baseline.** Changes outside the app to `~/.gemini/antigravity-cli/*`, `~/.gemini/config/mcp_config.json`, and `~/.claude/*` require confirmation before the next turn starts (and block unattended runs). Auto-memory directories are checked for symlinks and oversized files (`>1 MiB` are renamed to `.ccapp-skip`).
- **Project configs require explicit trust.** Workspace `.claude/` and `.gemini/` settings, hooks, and `.mcp.json` in the project or ancestor directories require explicit project trust before running (and are blocked on unattended runs).
- **Leftover background programs are surfaced.** Background programs left running by an earlier conversation are listed before the next turn so you can decide whether to keep or stop them.
- **Asking before changing what controls Antigravity.** The in-memory safety guard (`cc-guard.mjs`) and ACP permission cards gate sensitive operations such as touching credential/config files, reading the screen or clipboard, and sharing files out of the app.
- **Skipping confirmation for privileged commands is time-limited.** It turns itself off after 24 hours.
- **Legacy managed plugin cleanup (`teamwork-guard.mjs`).** [`gateway/gw/teamwork-guard.mjs`](gateway/gw/teamwork-guard.mjs) no longer installs managed subagents or hooks; on startup it safely and idempotently removes legacy hachineo-managed plugins (`hachineo-teamwork-compat`, `hachineo-recursion-guard`) and only hachineo-owned `PreToolUse` entries from `~/.gemini/config/hooks.json` without touching user-owned entries or following symlinks.

What this can't do: the app ships a full terminal with Antigravity CLI in it, so someone determined can run it with whatever options they like. Any program running as the app, including commands Antigravity runs, can also rewrite the app's own records along with the files they cover. These checks are aimed at quiet changes and changes driven by prompt injection, not at an attacker who already runs code as the app or has root. The app doesn't filter what the model writes; that's the job of the model provider's safeguards.

## The code the gateway and Antigravity CLI run

The release build also checks the programs themselves, so that something running as the app can't quietly swap in a modified gateway or Antigravity CLI:

- **Antigravity CLI runs only if it matches its recorded official SHA-256 manifest.** The manifest is saved when `agy` is installed, and every launch verifies the binary against it before starting.
- **The gateway's code is checked as it loads.** The app passes the gateway a small bootstrap taken from the APK. It checks the bytes of every module the gateway loads against the file list in the APK, so swapping a file between the check and the load doesn't work.
- **The gateway runs from its own copy of its runtime.** Node, the libraries it needs and the glibc it starts runtime processes with are kept in a separate folder (`files/gw`), outside the toolkit, and checked against hashes pinned in the APK before each start. Package upgrades and toolkit updates don't touch it. If it doesn't match, the app copies the right files back or downloads them again; if that fails, the gateway doesn't start.
- **The app's own helper programs are inside the APK**, where the app itself can't change them.
- **The gateway and Antigravity CLI can't be debugged by other processes.** They're marked non-dumpable, so other programs running as the app can't attach to them or read and write their memory.
- **Release APK autopsy (`verify-apk-no-devbridge.mjs`).** CI ([`.github/workflows/apk.yml`](.github/workflows/apk.yml)) and release builds (`scripts/ship.mjs`) run [`scripts/verify-apk-no-devbridge.mjs`](scripts/verify-apk-no-devbridge.mjs) against every built APK to parse `AndroidManifest.xml` and all `classes*.dex` string tables, hard-asserting that release APKs contain no `DevBridgeProvider`, `ha.chi.neo.devbridge`, `DEV_BRIDGE`, or `sharedUserId`.

What's left: there are a few milliseconds between a check and the moment a program is mapped into memory. Developer builds fall back to the toolkit's runtime when the copy can't be restored.

## Isolation boundaries & local bridges

- **On-demand D-class tool container isolation** ([`ToolWebPane.java`](android/java/ha/chi/neo/ui/web/ToolWebPane.java), [`BrowserToolPanel.java`](android/java/ha/chi/neo/ui/web/BrowserToolPanel.java), [`BrowserPreviewProxy.java`](android/java/ha/chi/neo/ui/web/BrowserPreviewProxy.java), [`BrowserWebViewHelper.java`](android/java/ha/chi/neo/ui/web/BrowserWebViewHelper.java)): all core workspace UI, 5 center management pages (`ui/pages/`), and 9-category settings (`ui/settings/`) are 100% pure-Java native with zero persistent WebViews (the legacy Docked Web Surface was retired in P4). Only D-class on-demand tools (terminal, PDF/Office viewer, in-app browser/HTML preview, math preview) instantiate WebViews after lazy on-demand Chromium hardening (`ToolWebPane.ensureWebViewHardened()`). Each `ToolWebPane` runs under a per-instance random unresolvable virtual origin (`https://<uuid>.tools.hachineo.invalid`) with **zero gateway cookies**, strict CSP (`default-src 'none'; frame-ancestors 'none'; base-uri 'none'`), no `MainActivity` `CCApp` JS interface, disabled external network loads, and bounded `WebMessagePort` channels; `BrowserToolPanel` / `BrowserPreviewProxy` blocks the local gateway loopback host/port (`127.0.0.2` and gateway port) and never attaches `CCApp`.
- **Release-sealed provider surface** ([`gateway/gw/providers.mjs`](gateway/gw/providers.mjs), [`gateway/gw/openaicompat.mjs`](gateway/gw/openaicompat.mjs)): official release builds (`edition.mjs` `SEALED = true`) expose only Google OAuth and Gemini endpoints, refuse saving/activating/starting the OpenAI-compatible bridge, and automatically migrate & purge legacy `openai` provider configurations on upgrade. The loopback `127.0.0.1` bridge is strictly restricted to non-sealed development builds (`!sealed()`) for developer cross-testing.
- **Unified share pipeline & `brain/` artifact verification** ([`Share.java`](android/java/ha/chi/neo/Share.java)): `Share.guard()` blocks credential/key files (`secret()`), private data paths outside allowed roots, and multi-hardlink files (`st_nlink > 1`). For Antigravity `brain/` artifacts (`~/.gemini/antigravity-cli/brain/<conv-id>/...`), `Share.isBrainArtifact()` enforces `NOFOLLOW_LINKS` on parent directories and the target regular file, verifies ancestry by canonical path or `(st_dev, st_ino)` (`sameInode`) to handle Android bind-mount aliases safely, and rejects symlinks on every path segment as well as hidden segments (e.g., `.system_generated`, permitting only non-leaf `.user_uploaded`). Shared files are copied into per-share random directories under `exports/shared` with 24-hour expiry and never authorize APK installs, writes, or deletes.

## Formal verification models (Lean 4.36.0) & live regression gates

Security-critical policies and state machines have machine-checked specification models in Lean 4.36.0 (pure `Init`, zero external dependencies, **9 models, 396 public / 421 total theorems, zero `sorry`**; see [`formal/README.md`](formal/README.md) or run `sh formal/verify.sh` to re-verify locally). Note that the **7 foundational models are frozen on the `v0.2.16` specification baseline** (alongside 2 newer cores: `PeerBridgeCore.lean` and `NativeDialogs.lean`) — continuous protection of current production code comes from the active Node/Java unit regression suites and **7 strict stateful PBT suites** (`sh verify/pbt/run.sh --strict`, see [`verify/README.md`](verify/README.md)). The core security models are:

- **[`formal/AccessAuth.lean`](formal/AccessAuth.lean)** — gateway Host / Origin / `Sec-Fetch-Site` / Cookie / Token / `X-CC-Sig` HMAC authentication, request-body hash verification, and auth-before-route guarantees (`gateway/gw/access.mjs`, `gateway/server.mjs`, `gateway/gw/http.mjs`, `gateway/gw/devside.mjs`).
- **[`formal/PeerBridgeCore.lean`](formal/PeerBridgeCore.lean)** — dual-app peer bridge policy, ticket proof, and fail-closed authorization boundaries (`gateway/gw/peer-bridge-policy.mjs`, `gateway/gw/peer-auth.mjs`).
- **[`formal/PathGuard.lean`](formal/PathGuard.lean)** — POSIX path normalization, `(st_dev, st_ino)` bind-mount alias identity, symlink/traversal defense, and `brain/` confinement (`gateway/gw/pathguard.mjs`).
- **[`formal/PermModeScopeTracker.lean`](formal/PermModeScopeTracker.lean)** — three-tier (`global` / `session` / `run`) permission-mode scope isolation, stale snapshot suppression, and full-reset cleanup (`PermModeScopeTracker.java`).

Other models in [`formal/`](formal/) verify SSE event replay (`BusReplay.lean`), queue/crash reconciliation (`QueueReconcile.lean`), legacy unattended schedule triggers (`Sched.lean`, archived at `v0.2.16`), chat pagination (`PageWindowReducer.lean`), and native dialog lifecycles (`NativeDialogs.lean`). Formal proofs verify the modeled baseline logic, not the OS kernel, Node/JVM runtime, unmodeled I/O, or subsequent production code changes until covered by live unit/PBT tests.

Testing tip: use a spare install or a separate test gateway, never the data you actually use. Some of these bugs delete things.

---

## 中文

## 维护者

- 安全维护者：`chenshi723/hachineo` 仓库维护团队
- 报告安全问题：走下面[怎么报告](#怎么报告)里的私密渠道。

## 怎么报告

**安全问题请不要发在公开的 Issue 或 QQ 群里**，请私下报告：

- **[私密报告漏洞](https://github.com/chenshi723/hachineo/security/advisories/new)**（GitHub 的私密漏洞报告，只有你和维护者看得到）。

写清楚发现了什么、怎么复现、在哪个版本上测的，以及利用它需要什么前提，比如同一台手机上的另一个应用，或者要先拿到网关令牌。写得粗一点也没关系。

之后的流程：

- 几天内会回复。项目只有一个人维护，请多担待。
- 确认后修复会放进下一个补丁版本，一般几天内发。
- 发版后公开这条安全公告。公告和更新说明里会写上你的名字，不想署名可以说一声。

## 支持的版本

只修最新发布的版本，不往旧版本回补。

## 哪些算安全问题

HachiNeo 在手机上跑 Antigravity CLI（`agy`），界面由一个监听 `127.0.0.2`（本地工具监听 `127.0.0.1`）的本机网关提供。同一台手机上的其他应用也能连上回环端口，所以网关要求每次安装各自生成的令牌，并核验 Host、Origin 与按次 HMAC 签名。特别想知道的是：

- 绕过令牌、Host、Origin 校验，或者从网页、其他应用碰到网关；
- HTML 预览、下载来的文件、网页或按需 D 类隔离工具容器（`ToolWebPane` / `BrowserToolPanel`）里的代码，绕过 `.tools.hachineo.invalid` CSP / `WebMessagePort` / 回环封锁碰到未授权网关路由、网关 Cookie 或应用的原生桥；
- 路径检查能被绕过（删到、读到或分享到不该碰的目录，含 `brain/` 产物校验）；
- 绕过正式发行版 `sealed()` 封口门控以启用仅限开发版调试的 `127.0.0.1` OpenAI 翻译桥；
- 能让 Antigravity CLI、工具包或组件的下载校验失效（见 [docs/download-sources.zh-CN.md](docs/download-sources.zh-CN.md)）；
- 用构造的输入让网关崩溃或者删掉数据。

应用的各项权限拿来干什么、Antigravity 因此碰得到什么，见 [docs/permissions.zh-CN.md](docs/permissions.zh-CN.md)。

不算的：本来就要以应用身份执行任意代码才能做到的事（Antigravity 本身就能跑命令，这正是这个应用的用途）；Antigravity CLI 本身的问题（请报告给 [Google](https://bughunters.google.com/)）；需要 root 或者手机已经被攻破才能成立的问题。

## 什么情况下哪些防线还成立

HachiNeo 没有服务端，不中转、不保存，也看不到你的对话和密钥，所有东西都在你自己手机上。所以能保护到什么程度，取决于这台手机处在什么状态。

**手机没 root，Shizuku 只授权给了信得过的应用。** 下面这些都成立：

- 别的应用用不了网关：每个请求都要这次安装生成的令牌，Host、Origin 和按次签名的检查把网页和抢占端口的程序挡在外面。
- Antigravity CLI、工具包、模块和组件都要先对上哈希或签名才装。
- 密钥、会话、设置都在应用私有目录里，也不进安卓的备份。

**即便如此也要知道：Antigravity 就是你。** Antigravity 和它跑的每条命令都是以这个应用的身份在动，应用能读的它都能读，包括存 API 密钥的那个文件。Antigravity 在这里有用正是因为这一点，代价是：要是它读的网页或文件里藏了指令（提示注入），最坏能碰到应用里的所有数据。有几类操作即使开了全部放行也会再问你一次：碰密钥和凭据文件、读屏或替你点按、读剪贴板、把文件分享出去。这是兜底，不是城墙，命令写得绕一点就认不出来。它要动你在意的东西时，看一眼它准备跑什么。

**给来路不明的应用开了 Shizuku 授权。** Shizuku 给的是 shell 级别的权限，恶意应用拿到它能打开无障碍读你的屏幕、读共享存储、装应用。这时候 HachiNeo 自己的检查帮不上忙，Shizuku 只授权给信得过的应用。

**手机 root 了，或者别人拿到了 root。** 默认手机上的东西都可能被读走，密钥也一样。HachiNeo 不做 root 检测，也不躲着 root：那只会让人以为安全。这时还管用的都在手机外面：

- 去模型厂商的控制台设个单日消费上限和余额提醒。
- 怀疑密钥漏了，就在那里作废、重新建一个。

**考虑过、决定不做的：**

- **用安卓 Keystore 加密密钥。** Antigravity CLI 调接口必须拿到明文密钥，而能让应用解密的东西（包括 Antigravity 自己）都是同一个应用身份。它只拦得住「root 之后只拷文件、不碰正在跑的进程」的人，代价是每次重装都要重填密钥。备份本来就关了。
- **高风险操作要第二台设备确认。** 这需要一个服务端来记住哪些设备可信，而这个应用有意不设服务端；验证码生成器放在同一台手机上，等于没加。
- **root 检测、防篡改检测。** 总能被绕过。

## 提示词和会话记录

HachiNeo 希望遵守 Google 的条款：不改 Antigravity CLI，不删它的登录方式，不碰你的 Google 凭据。我们也不给自己留偷偷改写 Antigravity 所见指令的口子：

- **没有藏起来的系统提示。** 应用往 Antigravity 的指令里加的东西写死在签名发行版内（承自开源基线）：这台设备上有哪些工具、文件路径怎么写，以及安全约定。没有任何设置项能往系统提示里追加自由文本。
- **用户级配置按确认基线核验。** `~/.gemini/antigravity-cli/*`、`~/.gemini/config/mcp_config.json`、`~/.claude/*` 发生任何带外改动，下一轮开跑前都会弹卡要求确认（无人值守轮次直接拦截）。自动记忆目录会检查软链与超长文件（`>1 MiB` 改名 `.ccapp-skip` 并提示）。
- **项目级配置先要求显式信任。** 工作区自带的 `.claude/` 与 `.gemini/` 设置、hooks，以及工作区或上级目录里的 `.mcp.json` 都会先要求显式项目信任再运行（无人值守任务直接拦截）。
- **残留后台程序先列出来。** 上一轮对话留在后台没退的程序，下一轮开始前列出来让你决定保留还是停止。
- **敏感操作逐次把关。** 内存态安全守卫（`cc-guard.mjs`）与 ACP 权限卡片会对碰凭据/配置文件、读屏或剪贴板、外发分享等敏感操作二次确认。
- **特权命令免确认有时限。** 打开 24 小时后自动关掉。
- **旧版受管插件自动清理（`teamwork-guard.mjs`）。** [`gateway/gw/teamwork-guard.mjs`](gateway/gw/teamwork-guard.mjs) 已停止写入任何受管子代理提示词或全局钩子；网关启动时会按 `managedBy === "HachiNeo"` 且不跟随软链的安全原则，自动幂等卸载旧版 `hachineo-teamwork-compat`、`hachineo-recursion-guard` 目录并仅摘除 `~/.gemini/config/hooks.json` 中自管条目，绝不触碰用户自有配置。

做不到的：应用里有完整的终端，Antigravity CLI 就装在那里，铁了心的人可以自己带任何参数去跑它。以应用身份运行的程序（包括 Antigravity 跑的命令）也能把应用自己的记录连同文件一起改掉。所以这些检查防的是悄悄改、被注入的指令驱动着改，防不住已经能以应用身份跑代码的人，也防不住 root。模型写出什么内容，应用不做过滤，那归模型提供方的安全机制管。

## 网关和 Antigravity CLI 跑的代码

正式版连程序本身也核，免得以应用身份运行的东西悄悄把网关或 Antigravity CLI 换成改过的：

- **Antigravity CLI 要对得上官方 SHA-256 清单才运行。** 装 `agy` 时把官方清单存下来，每次启动都按清单核验二进制；对不上或清单损坏时直接拦截。
- **网关的代码边加载边核。** 应用从安装包里取出一小段引导交给网关，网关读进来的每个模块，都按安装包里的文件清单核字节。核完再换文件不管用。
- **网关用自己那份运行库。** Node、它要的库与运行库单独放在工具包外面的 `files/gw`，每次启动前按安装包里钉好的哈希核一遍。pkg 升级、工具包更新都碰不到它。对不上就把对的文件拷回来或重新下载；还不行，网关就不启动。
- **应用自己的小程序放在安装包里**，应用自己也改不了。
- **网关和 Antigravity CLI 不让别的进程调试。** 它们被设成不可转储，以应用身份运行的其他程序没法挂上去，也读写不了它们的内存。
- **成品 APK 二次验尸（`verify-apk-no-devbridge.mjs`）。** CI（[`.github/workflows/apk.yml`](.github/workflows/apk.yml)）与发版流程（`scripts/ship.mjs`）都会对每个成品 APK 运行 [`scripts/verify-apk-no-devbridge.mjs`](scripts/verify-apk-no-devbridge.mjs)，解析 `AndroidManifest.xml` 与全部 `classes*.dex` 字符串表，强断言正式包不含 `DevBridgeProvider`、`ha.chi.neo.devbridge`、`DEV_BRIDGE` 或 `sharedUserId`。

剩下的口子：从核完到程序真正映射进内存，中间有几毫秒。开发版那份运行库恢复不了时，会退回用工具包里的。

## 隔离边界与本机桥接安全设计

- **按需 D 类工具容器隔离边界**（[`ToolWebPane.java`](android/java/ha/chi/neo/ui/web/ToolWebPane.java)、[`BrowserToolPanel.java`](android/java/ha/chi/neo/ui/web/BrowserToolPanel.java)、[`BrowserPreviewProxy.java`](android/java/ha/chi/neo/ui/web/BrowserPreviewProxy.java)、[`BrowserWebViewHelper.java`](android/java/ha/chi/neo/ui/web/BrowserWebViewHelper.java)）：全部核心工作台、中栏 5 个管理整页（`ui/pages/`）与全窗 9 分类设置（`ui/settings/`）均已 100% 纯 Java 原生实现，常驻 0 WebView（旧 Docked Web Surface 已在 P4 彻底退役）。仅终端、PDF/Office 文档查看器、内置浏览器/HTML 预览与数学公式预览等 D 类工具按需创建 WebView，且创建前先通过 `ToolWebPane.ensureWebViewHardened()` 幂等执行 ServiceWorker 守卫与调试态懒加固。每个 `ToolWebPane` 运行于实例级随机不可解析虚拟源（`https://<uuid>.tools.hachineo.invalid`），保持 **0 网关 Cookie**、严格 CSP（`default-src 'none'; frame-ancestors 'none'; base-uri 'none'`）、不挂载 `MainActivity` 的 `CCApp` JS 桥、禁止外部网络直连并限制 `WebMessagePort` 消息上限；`BrowserToolPanel` / `BrowserPreviewProxy` 封死本机网关地址与端口（`127.0.0.2` 及网关端口）且绝不挂 `CCApp`。
- **发行版接口封口**（[`gateway/gw/providers.mjs`](gateway/gw/providers.mjs)、[`gateway/gw/openaicompat.mjs`](gateway/gw/openaicompat.mjs)）：正式发行版（`edition.mjs` `SEALED = true`）仅开放 Google OAuth 与 Gemini 接口，硬性拒绝保存、切换或启动 OpenAI 兼容转发桥，并在老用户升级启动时自动迁移并清除盘上残留的旧版 `openai` 配置与密钥。回环 `127.0.0.1` 转发桥仅在非封包开发版（`!sealed()`）下供开发者交叉测试代码使用。
- **统一分享管线与 `brain/` 产物校验**（[`Share.java`](android/java/ha/chi/neo/Share.java)）：`Share.guard()` 拦截密钥/凭据文件（`secret()`）、白名单之外的私有目录路径与多硬链接文件（`st_nlink > 1`）。面向 Antigravity 的 `brain/` 产物（`~/.gemini/antigravity-cli/brain/<conv-id>/...`），`Share.isBrainArtifact()` 对父级目录与目标普通文件强制执行 `NOFOLLOW_LINKS` 检查，结合规范路径与 `(st_dev, st_ino)`（`sameInode`）逐级核验祖先归属以兼容安卓绑定挂载路径别名，并拒绝任何路径段中的软链、隐藏会话 ID、隐藏目录/文件（如 `.system_generated`，仅放行非叶段 `.user_uploaded`）与 `.`/`..`；外发时拷入 `exports/shared` 下每次随机新建的子目录（24 小时自动清理），且绝不放行 APK 安装、写入或删除。

## Lean 4.36.0 形式化安全模型索引与现役回归门禁

安全关键策略与核心状态机已建立 Lean 4.36.0 形式化规格模型并通过内核机器核验（纯 `Init` 零外部依赖，共 **9 个模型、396 条公开定理 / 共 421 条、零 `sorry`**；索引见 [`formal/README.md`](formal/README.md)，本机可执行 `sh formal/verify.sh` 复验）。需明确边界：**早期 7 套基础模型封存于 `v0.2.16` 规格基线**（另有 2 套较新核心模型 `PeerBridgeCore.lean` 与 `NativeDialogs.lean`），持续守卫当前生产代码不回归的是每次提交必跑的 Node / Java 现役单测与 **7 套严格随机状态机测试**（`sh verify/pbt/run.sh --strict`，详见 [`verify/README.md`](verify/README.md)）。核心安全模型如下：

- **[`formal/AccessAuth.lean`](formal/AccessAuth.lean)** — 网关 Host / Origin / `Sec-Fetch-Site` / Cookie / Token / `X-CC-Sig` HMAC 认证、请求体 SHA-256 核验与“先鉴权后路由”不变量（`gateway/gw/access.mjs`、`gateway/server.mjs`、`gateway/gw/http.mjs`、`gateway/gw/devside.mjs`）。
- **[`formal/PeerBridgeCore.lean`](formal/PeerBridgeCore.lean)** — 双端联动桥策略、票据证明与 fail-closed 鉴权边界（`gateway/gw/peer-bridge-policy.mjs`、`gateway/gw/peer-auth.mjs`）。
- **[`formal/PathGuard.lean`](formal/PathGuard.lean)** — POSIX 路径规范化、`(st_dev, st_ino)` 绑定挂载别名身份、软链/路径穿越防御与 `brain/` 产物边界限制（`gateway/gw/pathguard.mjs`）。
- **[`formal/PermModeScopeTracker.lean`](formal/PermModeScopeTracker.lean)** — 全局 / 会话 / 轮次三级权限模式作用域隔离、过期快照压制与全量复位清理（`PermModeScopeTracker.java`）。

[`formal/`](formal/) 中其余模型分别覆盖 SSE 事件重放（`BusReplay.lean`）、队列与崩溃恢复对账（`QueueReconcile.lean`）、旧版定时调度（`Sched.lean`，归档于 `v0.2.16`）、对话分页窗口归约（`PageWindowReducer.lean`）与原生弹窗生命周期（`NativeDialogs.lean`）。形式化证明覆盖所建模的基线逻辑本身，不替代对操作系统内核、Node/JVM 运行时、未建模 I/O 以及后续演进代码的现役单测/PBT 回归校验。

测试时请用一台测试机或单独的测试网关，别用你真正在用的数据。有些问题一触发就会删东西。
