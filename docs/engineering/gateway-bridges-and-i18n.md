# 本地网关、协议桥接、防套娃护栏、多语言与零 Gradle 构建体系

> **历史专题复盘快照**：本文记录当时阶段的工程架构与指标快照；现行规范、子包边界与门禁命令以 [RULES.md](../../RULES.md) 与 [RULES-NATIVE.md](../../RULES-NATIVE.md) 为准。  
> **现行状态变更说明**：正式发行版（`edition.mjs` `SEALED = true`）已下线 OpenAI 兼容协议入口（仅在 `!sealed()` 开发版供开发者交叉测试），并已彻底移除下文第三节所述 `hachineo-teamwork-compat` 提示词、`/teamwork` / `/boost` 改写与 `hachineo-recursion-guard` 钩子，改为网关启动时自动安全卸载旧设备残留。

> **English Executive Summary**
>
> This engineering deep dive documents the five backend, localization, and release-engineering pillars behind **HachiNeo (`ha.chi.neo`)**:
> 1. **Dual-Loopback Local Gateway & ACP Runtime** (`gateway/server.mjs`, `access.mjs`, `acp-pool.mjs`, `acp-idle.mjs`, `login.mjs`, `pathguard.mjs`, `Share.java`): isolates UI traffic on `127.0.0.2` from CLI/tool traffic on `127.0.0.1` (with automatic `Env.checkHost` fallback), enforces Host/Origin/Cookie/per-request HMAC authentication formally modeled in [`formal/AccessAuth.lean`](../../formal/AccessAuth.lean), pools persistent `agy acp` processes with activity-aware idle GC, detects Google OAuth `Verification Required` states (Issue #3), and enforces inode-based read-only guards for `brain/` artifacts and unified file sharing.
> 2. **In-Process Gemini → OpenAI Compatibility Bridge** (`gateway/gw/openaicompat.mjs`): connects arbitrary OpenAI Chat Completions endpoints with **zero modification to the `agy` binary** via an ephemeral loopback HTTP bridge, per-effort one-time memory keys (opt-in `reasoning_effort`), an in-place hot-updatable 1–16 concurrency scheduler with main-session priority and 429/503 cooldown, interleaved multi-agent `functionResponse` coalescing, role-aware recursion tool pruning, strict non-image `inlineData` degradation, `OpenAI ·` UI classification, and true-model usage accounting (`agy-usage.mjs`).
> 3. **Recursion Guardrails & Controlled Non-OAuth Teamwork Compatibility** (`gateway/gw/teamwork-guard.mjs`): atomically and non-destructively merges a global `PreToolUse` guard into `~/.gemini/config/hooks.json` to prevent subagent/workflow recursion loops across all modes, and provides sandboxed 2-layer leaf roles (`hachineo-team-researcher`, `hachineo-team-implementer`, `hachineo-team-reviewer`) for `/teamwork` and `/boost` on non-OAuth endpoints while leaving Google OAuth 100% untouched.
> 4. **Dual-Track 10-Language i18n Pipeline**: maintains 10 languages (Simplified Chinese source + 9 translated languages) across both the Web/Surface track (`gateway/web/lang-en.js` + 8 `i18n/lang-*.txt` → `mkdict.mjs` + `fnsafe.mjs` → 9 `gateway/web/lang-*.js`, currently **2,492** dictionary entries and **2,477/2,477** actively scanned UI keys) and the Android Native track (9 `android/assets/i18n/java-*.json` dictionaries, **1,363** keys each, `{0}` placeholders in `Tr.f`, parity-enforced by `native-lint.mjs` and `java-tests.sh`).
> 5. **Zero-Gradle CLI Build, Release-Key Isolation & 4-Gate CI** (`scripts/build.sh`, `.github/workflows/apk.yml`, `scripts/ship.mjs`): compiles dual-SDK APKs (`targetSdk=28` & `36`) directly with `aapt2` → `javac --release 17` → `d8` → `zipalign`/`apksigner` (or `apklib.mjs`), verifies zero `DevBridgeProvider` / `sharedUserId` artifacts (`verify-apk-no-devbridge.mjs`), isolates signing secrets via GitHub `apk-release` environment + SHA-256 certificate fingerprint pinning, and gates merges behind four automated CI stages.

---

## 一、本地双回环网关与 ACP 运行时

### 1.1 `127.0.0.2`（UI）与 `127.0.0.1`（工具）双回环隔离

在 Android 上，回环地址不是进程隔离边界：同机任意拥有 `INTERNET` 权限的应用都可以连接 `127.0.0.1`，而且浏览器中的 HTTP Cookie **按主机名而非端口隔离**。如果将网关会话 Cookie 种在 `127.0.0.1` 上，内置浏览器打开同机其他服务（如 `127.0.0.1:3000`）或消息正文内嵌指向 `127.0.0.1` 任意端口的 `<img>` 时，Cookie 会被一并带出。

为此，网关（[`gateway/server.mjs`](../../gateway/server.mjs) + [`gateway/gw/access.mjs`](../../gateway/gw/access.mjs)）在默认端口 `9893` 上同时监听两个回环地址：

| 监听地址 | 用途 | 凭据策略 | 故障兜底 |
|---|---|---|---|
| `127.0.0.1:9893` | 本机 CLI、终端工具与自检脚本 | 仅认 `X-CC-Token` 与 `/__proof?for=tool`，**拒绝种入或凭 Cookie 访问 `/api/*`** | 端口冲突时记日志退出，由 `GatewayService` 重拉 |
| `127.0.0.2:9893`（`UI_HOST`） | App 界面、停靠 Web Surface 与原生宿主桥 | 允许 `X-CC-Sig`、派生 `SESSION` Cookie 与 `staticMac` 资源签名 | 监听失败每 2 秒静默重试；`Env.checkHost` 在启动前 300 ms 探测 `127.0.0.2`，若个别内核/ROM 静默丢弃 SYN，则通过 `CCAPP_UI_HOST=127.0.0.1` 自动回退 |

两个 HTTP 服务实例共享同一套连接限流防 DoS 参数：`headersTimeout = 20s`、`requestTimeout = 600s`、`maxConnections = 256`；并通过 `guardSlots()` 在活跃连接数超过 **200** 时优先驱逐最早的未鉴权连接，避免同机恶意应用用慢连接占满槽位挤掉已通过鉴权（`req.ccAuthed === 1`）的宿主连接。

### 1.2 CSRF / Origin / Cookie / 签名认证边界与形式化验证

所有请求在进入业务路由前均先经过 `server.mjs` 的异常目标兜底与 `access.mjs` 的 `denyReason(req, u)` 统一裁决，构成纵深认证边界：

1. **防 DNS 重绑定（`Host` 精确白名单）**：仅接受 `127.0.0.1:<port>`、`localhost:<port>` 与 `${UI_HOST}:<port>`，其余一律返回 `421 Misdirected Request`。
2. **强同源 `Origin` 绑定**：凡携带 `Origin` 请求头者，必须精确等于 `http://${host}`（小写归一化），彻底阻断 `127.0.0.1`、`127.0.0.2` 与 `localhost` 之间的跨回环源请求（`403`）。
3. **三条 `/api/*` 凭据通道**：
   - **静态令牌（`X-CC-Token`）**：64 位随机十六进制串，原子写入应用私有目录 `.gateway-token`（权限 `0600`），使用按字节长度校验后的 `crypto.timingSafeEqual` 比对。
   - **按次防重放签名（`X-CC-Sig` + `X-CC-Body`）**：宿主原生请求不再直接传递令牌明文，而是发送 `ts.nonce.HMAC_SHA256(TOKEN, "sig2:BOOT:local:method:ts:nonce:bodySha256:rawUrl")`。网关校验 ±60 秒时间窗、单次随机 `nonce` 防重放表（`SIG_SEEN`，上限 8,000 条）与请求体 SHA-256（`http.mjs` 读体复核）；其中 `BOOT` 为本次启动生成的 32-hex 标识，`local` 为实际接收连接的 `socket.localAddress`（去除 `::ffff:` 映射前缀），即便伪造服务抢占 `127.0.0.2` 并转发到 `127.0.0.1` 也无法通过校验。
   - **启动隔离会话 Cookie（`cc_t_<port>`）**：仅在 `cookieHostOk(req)`（`Host === UI_HOST:port` 且 `socket.localAddress === UI_HOST`）且 `Sec-Fetch-Site` 为 `same-origin`、`none` 或缺失时放行；属性固定为 `HttpOnly; SameSite=Strict`，其值 `SESSION` 由本次启动 `BOOT` 派生，网关重启即作废。
4. **防同 UID 伪造网关（stdin 一次性 `SPAWN` 密钥与域分离）**：`GatewayService` 拉起网关进程前设置 `CCAPP_SPAWN_KEY=stdin`，通过匿名管道把一次性 64-hex 随机串喂给网关 stdin（`access.mjs` 以 `/proc/self/fd/0` 非阻塞模式 `O_NONBLOCK` 限时 5 秒读完即丢，不落盘、不进环境变量）。网关派生 `KEY = HMAC(TOKEN, "spawn:" + SPAWN)`，使 `/__proof` 身份证明、静态资源完整性签名 `X-CC-Mac`、`Priv.java` 特权会话见证 `witnessMac` 与 `SESSION` Cookie 全部绑定到「宿主亲手拉起的这一实例」；终端自检工具走独立域前缀 `tproof:`（`/__proof?for=tool`），做到严格 HMAC 域分离。
5. **形式化验证闭环（[`formal/AccessAuth.lean`](../../formal/AccessAuth.lean)）**：仓库使用纯 Lean 4 核心库（零 Mathlib/外部依赖）对 `access.mjs`、`server.mjs`、`http.mjs`、`devside.mjs` 做了 1:1 建模，机器证明了 **10 条安全正定理**（包括 `invalid_host_always_421`、`cross_origin_always_403`、`unauthenticated_api_always_denied`、`hachineo_cookie_isolated_to_ui_host_and_local_addr`、`session_cookie_isolated_across_boots`、`proof_binds_local_address`、`hmac_domain_separation`、`server_no_route_before_auth`）以及 **6 个反例与修复模型**。例如反例 CE-3 揭示未鉴权非 `/api/` 请求可借 `X-CC-Lang` 篡改全局 `LAST_LANG`，现已在 `server.mjs` 收口为 `if (req.ccAuthed) reqLang(req)`。

### 1.3 ACP 常驻进程池与空闲回收

Antigravity CLI（`agy`）通过 **ACP（Agent Client Protocol，JSON-RPC 2.0 over stdio）** 运行。若每轮对话都冷启动 `agy`，既浪费首字延迟也会打断会话内后台任务与子代理。

- **进程复用池（[`gateway/gw/acp-pool.mjs`](../../gateway/gw/acp-pool.mjs) + [`gateway/gw/acp-idle.mjs`](../../gateway/gw/acp-idle.mjs)）**：按 `sessionId` 将已就绪的 `agy acp` 客户端驻留在 `ACP_POOL` 中，最多同时保留 **6** 个空闲常驻会话；超限时优先淘汰最久未用且无后台任务、无运行中子代理、未处于 `idleBurst` 的条目。
- **活性感知空闲回收（[`gateway/gw/acp-proc.mjs`](../../gateway/gw/acp-proc.mjs)）**：
  - 默认空闲超时 `ACP_IDLE_TTL_MS = 30 分钟`（可用 `CCAPP_ACP_IDLE_MS` 覆盖）。
  - 子代理在 `agy` 内部执行期间不会向父会话发 `session/update`，容易被误判为空闲。回收定时器触发前必须调用 `acpChildActive()`：读取 `/proc/<pid>/stat` 核对 CPU 滴答增量（`>= 5` ticks），并检查 `~/.gemini/antigravity-cli/log/acp-server-*-<pid>.log` 近 **2 分钟**（`ACP_ACTIVE_LOG_WINDOW_MS`）是否有写入；任一活跃即刷新 `lastUsed` 顺延回收。
  - 若会话挂载了后台任务，静默保活上限延长至 `max(ACP_IDLE_TTL_MS * 3, ACP_BG_IDLE_TTL_MS)`（默认 **2 小时**）；持久 `daemon` 或未到期的 `monitor` 任务持续保活。
- **Android `hidepid=2` 子进程跟踪与安全降权**：
  - 探测后台 shell 存活优先读 `/proc/<parentPid>/task/<tid>/children`，结合 `pid:startTicks`（`/proc/<pid>/stat` 第 22 字段）防 PID 复用，不可读时回退 `kill(pid, 0)`；终止单个后台任务时通过 `killBgChildTree()` 精准发信号，**绝不向全会话广播 `session/cancel`**（避免把正在运行的主对话一并掐断）。
  - 全局权限模式从 `bypassPermissions` 降权时，`setAcpPoolPermMode()` 会立即销毁带 `--dangerously-skip-permissions` 启动的空闲常驻进程（忙碌中则打标 `forceCloseOnRelease = true` 在回合释放瞬间销毁），防止旧进程沿用高权限绕过降权。

### 1.4 Google `Verification Required` 待验证态识别（Issue #3）

部分 Google 账号在登录或调用模型时会触发 Google 额外安全校验（`Verification Required`）。早期若仅凭本地仍存在凭据文件（`hasAgySessionFiles()`）回落判断登录态，界面会误报「已登录」，用户发消息却反复失败。

[`gateway/gw/login.mjs`](../../gateway/gw/login.mjs) 建立了四路贯通的待验证态识别机制：
- `isVerificationRequiredText()` 统一识别 `verification required` / `verify your account|identity` / `additional verification required` 报错文本；`pickVerifyUrl()` 仅提取白名单 Google / Antigravity 域名验证链接（防止文档或无关链接混入）。
- `agy acp --login` 登录结束、模型清单探测、`agy` 额度查询与运行期 ACP 报错任一路径命中时，统一调用 `noteVerificationRequired()`，立即将 `AUTH_CACHE` / `AUTH_GOOD` 翻转为 `loggedIn: false, verificationRequired: true, verifyUrl`。
- 明确禁止在 `verificationRequired === true` 时借本地凭据文件回落洗白为已登录；`/api/status`（`caps.mjs`）与 `/api/login/status` 同步透传该状态与验证 URL，界面直接提示前往浏览器完成账号安全验证。

### 1.5 统一文件分享、导出与 `brain/` 产物只读防护

在 Android 上，应用数据目录存在多种绑定挂载别名，按字符串前缀判断私有路径极易被绕过。HachiNeo 在网关与原生层建立了同口径的双边文件防线：

- **网关侧按 `(dev, ino)` 判区（[`gateway/gw/pathguard.mjs`](../../gateway/gw/pathguard.mjs) + [`gateway/gw/files.mjs`](../../gateway/gw/files.mjs)）**：
  - `zoneOf()` 向上遍历目录树比较设备号与 inode（`statSync().dev + ":" + ino`），将路径划为 `workspace` / `private` / `public`，并同时核验软链目标与原始祖先身份；`isProtectedRoot()` 封禁系统顶层目录与共享存储标准一级目录的整目录删除；`SECRET_NAMES` 与大小写不敏感的 `SECRET_RE`（适配 FUSE 共享存储）拦截常见凭据目录与 `/proc/<pid>`。
  - **只读产物白名单**：仅在只读查看端点（`GET /api/file`、`GET /api/file/stat`）允许通过 `isBrainArtifact()` 访问 `~/.gemini/antigravity-cli/brain/<conv-id>/...` 内的普通非隐藏产物（特许 `.user_uploaded/` 下的上传图，严拒 `.system_generated`、任何中间目录软链以及硬链接 `st.nlink > 1`）；以及通过 `isExportArtifact()` 访问导出目录下的会话 ZIP / CSV / 月报（严拒 `exports/shared`、隐藏段、软链、硬链）。写入、删除与列目录一律拒绝。
- **Android 原生分享与入站防线（[`Share.java`](../../android/java/ha/chi/neo/Share.java) + [`MainBridgeShareHelper.java`](../../android/java/ha/chi/neo/MainBridgeShareHelper.java)）**：
  - 出站采用自研非导出 `ContentProvider`（`<pkg>.share`），仅开放 `logs`、`exports`、`sexports`、`camera` 四个授权根；`Share.guard()` 复用凭据黑名单 `secret()`、`(st_dev, st_ino)` 目录判定 `underDir()`、`isBrainArtifact()` 与 `st_nlink > 1` 硬链拦截。
  - 工作区或 `brain/` 产物外发前先经 `Share.shareable()` 复制到按次随机子目录 `exports/shared/<ts>-<rand>/`（单文件上限 **512 MB**、**24 小时**自动清理，防止同名并发分享互相覆盖），补齐 `ClipData` 与非标准文本 MIME 归一化（`text/plain` 兼容主流社交应用）。
  - 入站分享（`ACTION_SEND` / `ACTION_SEND_MULTIPLE`）在网关通过 `NativeHostBridge.proveGateway(true)` 核验前暂存 `pendingIntent`，单次上限 **32** 个文件，展示来源应用并弹出防点击劫持保护的确认框后流式上传到工作区 `uploads/`。
- **应用自身文件运行期完整性守护（[`gateway/gw/appfiles.mjs`](../../gateway/gw/appfiles.mjs)）**：网关启动时将安装包 `FILES` 清单与关键目录（`archive/`、`guard/`、`bin/`、`pre/`、`scripts/`、`lib/`、`gw/`、`TOOLS.md`）快照进内存，每 10 秒及每轮执行前巡检自愈被改写或多余的文件，并通过 Node `module.registerHooks` 强制动态模块仅从核验过的字节加载。

---

## 二、`openaicompat.mjs` 本机 Gemini → OpenAI 协议翻译桥

### 2.1 零修改 `agy` 二进制的进程内隔离拓扑

官方 `agy` 二进制只支持 Gemini 协议，并且只会将凭据发送给 `GOOGLE_GEMINI_BASE_URL` 指向的端点。为了让用户无缝使用任意 OpenAI Chat Completions 兼容接口（含本机中转桥或自建推理服务），[`gateway/gw/openaicompat.mjs`](../../gateway/gw/openaicompat.mjs) 在网关进程内部按需启动一个仅监听 `127.0.0.1:0`（系统分配随机空闲端口）的轻量 HTTP 翻译服务：

```text
agy (官方原版二进制)
  │  Gemini REST/SSE + x-goog-api-key: <per-effort 48-hex 随机内存密钥>
  ▼  http://127.0.0.1:<随机端口>/v1beta|v1/models/<id>:(stream)generateContent
gateway/gw/openaicompat.mjs（网关进程内）
  │  OpenAI Chat Completions + Authorization: Bearer <真实上游 API Key>
  ▼  用户配置的上游 https://.../chat/completions（直连、不跟重定向）
上游 OpenAI 兼容服务端
```

核心安全不变量：
- **零修改 `agy`**：无需补丁、无需重编译官方二进制，版本升级零维护成本。
- **密钥永不下发给 `agy`**：真实上游地址与真实 API Key 只存在网关进程内存，永不写入 `agy` 环境变量或磁盘；`agy` 仅拿到进程级一次性随机本地密钥，且网关侧 `claude.mjs` 会默认注入 `AGY_CLI_MODEL_API_MAX_RETRIES=3` 抑制 `agy` 原生 8 次退避重试风暴。
- **严格回环鉴权与脱敏**：入口强校验 `remoteAddress === "127.0.0.1"`、精确 `Host`、禁止携带 `Origin`、拒绝 `?key=` 查询参数；所有错误日志与返回给前端的报错片段均经 `redactKey()` 抹除原始 Key、URL 编码 Key、`Bearer ...` 与 `sk-...` 形态。

### 2.2 Per-Effort 本地密钥（Opt-in `reasoning_effort`）与 400 无损降级

`agy` 会为内置 Gemini 模型默认附带 `thinkingConfig`。如果桥层直接把它翻译成 OpenAI 的 `reasoning_effort`，大量非推理模型（如 `gpt-4o`、普通兼容网关或本地 Ollama）会直接返回 HTTP 400。

`openaicompat.mjs` 的解法是 **Per-Effort 本地随机密钥**：
- 启动桥时为 5 个槽位 `["", "low", "medium", "high", "xhigh"]` 各自生成独立的 48-hex 随机密钥（`crypto.randomBytes(24).toString("hex")`）。
- 当某会话未显式开启思考强度时，`agyEnv()` 下发空槽位密钥 `keys[""]`，桥层不写 `reasoning_effort`；当用户显式选择了某档思考强度时，下发对应槽位密钥 `keys[effort]`，桥层经 `crypto.timingSafeEqual` 识别槽位后才在 OpenAI 请求体中注入 `reasoning_effort`。不同并发会话使用不同思考强度互不串台。
- 上游若因常见参数差异返回 HTTP 400，`fallbackOpenAiBody()` 最多自动无损降级重试 **5** 次：`max_tokens` → `max_completion_tokens`、从报错文本提取允许上限收窄或省略超限输出 token、移除上游不支持的 `stream_options` / `temperature` / `top_p`——但**绝不静默丢弃用户显式请求的 `reasoning_effort`**，避免用户以为高思考在运行实际却已静默退化。

### 2.3 并发调度池、优先级防饥饿、冷却退避与热更新

多代理并行时，若不加节流很容易瞬时打爆上游 RPM/并发限制或撑爆手机内存。`createBridgeLimiter()` 实现了精细的 per-ingress 调度器：

| 参数 / 机制 | 默认值 / 范围 | 工程语义 |
|---|---|---|
| 并发上限 `maxConcurrency` | 默认 **6**，范围 **1–16** | 支持设置页与 `CCAPP_OPENAI_MAX_CONCURRENCY` 配置 |
| Pre-Read 准入闸门 | 并发读体 `maxActive + 4`，单请求 ≤ **32 MB** | 在读完整个大请求体前拦截队满/超预算，避免内存峰值叠加 |
| 排队上限与超时 | 最多 **24** 条、队列内存预算 **48 MB**、排队超时 **90 s** | 排队不消耗上游 10 分钟执行超时（`UPSTREAM_TIMEOUT_MS`） |
| 优先级防饥饿 | 主会话 `priority = 0`，子代理/workflow/swarm `priority = 1` | 两个队列同时非空时，高优最多连续出队 **2** 条即穿插 1 条普通，防止后台代理饿死 |
| 429 / 503 冷却退避 | 起始 **500 ms** 指数增长 + 随机抖动，封顶 **5,000 ms** | 上游返回 429/503 触发全桥短冷却；一旦收到 200 立即清零冷却并唤醒队列 |
| 原地热更新 | `sig = [baseUrl, apiKey, model]` | `maxConcurrency` 与 `allowWorkflow` **刻意不进 `sig`**；改并发或开关仅调用 `updateOpenAiConcurrency()` / `updateOpenAiAllowWorkflow()` 原地生效，**零重建桥、不断开在途连接、不冷重启 `ACP_POOL`** |

### 2.4 多代理交错 `functionResponse` 合帧与角色感知防套娃裁剪

- **交错工具结果合帧（`toMessages()`）**：
  - `agy` 真机常将工具结果记为 `role: "model"` 且仅含 `functionResponse`（偶发附带纯 `thoughtSignature` 占位块），桥层将其准确识别为工具回应而非 assistant 发言。
  - 当多个并行工具调用尚未收齐所有 `functionResponse` 时，多代理异步汇报（如 `<SYSTEM_MESSAGE>`）可能中途插队到达。桥层通过 `deferredToolParts` 将非工具结果部分顺延，待所有 `pending` 工具调用对应的 `role: "tool"` 消息全部发出后，再合并为一个规范的 `role: "user"` 消息，严格满足 OpenAI Chat Completions 协议顺序。
- **角色感知第二层防套娃零往返裁剪（`toOpenAI()`）**：
  - `classifyAgentRole()` 识别三类子节点：`isWorkflowChild`（声明了 `finish`）、`isSubagent`（系统提示含 `<subagent_reminder>`）、`isSwarmWorker`（含 `<swarm_worker>`）。
  - 裁剪策略：`swarm` worker 保留 `swarm`（由 Layer-1 钩子精准拦 `swarm.add`）并剥离 `run_workflow` / `invoke_subagent` / `define_subagent` / `manage_subagents`；其他子节点剥离全部 5 个派生工具；根会话按策略 A 默认剥离 `run_workflow`（可由 `allowWorkflow` 放行）。
  - 两条硬不变量：① 先基于完整工具声明校验 `allowedFunctionNames`，再执行策略裁剪；② 历史 `contents` 中已出现过的工具名一律保留，防止上游校验历史消息引用未知工具而返回 HTTP 400。

### 2.5 非图 `inlineData` 降级与 MIME / Base64 严格校验

OpenAI Chat Completions 仅支持标准图像 Data URI。`media()` 与 `cleanBase64()` 建立了严格多媒体边界：
- 仅对非 `model` 角色且基 MIME 严格匹配 `image/(png|jpeg|webp|gif)` 的内联数据执行标准 Base64 校验后转为 `image_url` Data URI。
- 其余所有非图 `inlineData`（PDF、音视频、二进制等）或 `model` 角色的内联数据，校验合法 URL-safe Base64 并按 `SAFE_MIME_RE` 消毒 MIME（非法回退 `application/octet-stream`），无损降级为带格式与估算大小的纯文本占位提示 `[Inline media omitted (...)]`，提示模型改读本地文件路径。

### 2.6 `OpenAI ·` 模型归类与真实用量记账

- **统一标识与目录**：模型清单（[`gateway/gw/models.mjs`](../../gateway/gw/models.mjs)）对 `protocol === "openai"` 直接使用用户配置模型名而不猜测远端 `/v1beta/models`；Web 端（`gateway/web/app/12-model-caps.js`）与原生 Composer（[`ComposerMetaPillHelper.java`](../../android/java/ha/chi/neo/ui/composer/ComposerMetaPillHelper.java)）均统一呈现 `OpenAI · <模型名>[ · <思考强度>]`。
- **真实用量记账**：
  - `usageOf()` 将 OpenAI 的 `prompt_tokens`、`completion_tokens`、`prompt_tokens_details.cached_tokens`、`completion_tokens_details.reasoning_tokens` 翻译为 Gemini `usageMetadata`，并在存在 `thoughtsTokenCount` 时从 `candidatesTokenCount` 中扣除，防止推理 token 被重复计入输出。
  - [`gateway/gw/agy-usage.mjs`](../../gateway/gw/agy-usage.mjs) 的 `resolveUsageModel()` 在 `protocol === "openai"` 时强制采用真实上游配置模型名，**不采信 `agy` 写入 brain 转录本的 `gemini-3.1-pro` 占位名**，确保用量统计与账本准确归属真实模型。

---

## 三、`teamwork-guard.mjs` 防套娃护栏与非 OAuth Teamwork 兼容

部分模型在非受控环境下容易在子代理与 `run_workflow` 之间形成嵌套深度归零的「双环套娃」，瞬间派生失控并耗尽额度与内存。[`gateway/gw/teamwork-guard.mjs`](../../gateway/gw/teamwork-guard.mjs) 在网关启动与每轮执行前幂等同步两套受管插件：

### 3.1 全局 `PreToolUse` 守卫与非破坏式 `hooks.json` 合并

`syncAgyRecursionGuard()` 生成零外部依赖的自包含守卫脚本 `~/.gemini/config/plugins/hachineo-recursion-guard/guard.mjs`（matcher：`run_workflow|invoke_subagent|define_subagent|swarm`），并原子合并进全局 `~/.gemini/config/hooks.json`（覆盖全部代理含 `/swarm` worker）：

- **非破坏式合并安全属性**：
  - 仅按 `_managedBy: "HachiNeo"` / `_managedId` 替换自身条目，**完整保留用户的其他钩子配置**。
  - 遇到软链自动跳过；遇到非自管同名插件目录绝不覆盖。
  - 若现有 `hooks.json` JSON 损坏或结构异常，自动备份为 `hooks.json.bad-<timestamp>`（最多保留 3 份），保留原文件绝不静默覆盖。
- **分层规则表**：

| 规则编号 | 生效范围 | 拦截条件与预算约束 |
|---|---|---|
| **R1** | 全模式（含 Google OAuth） | 子节点（`conversationId !== rootConversationId`）严禁 `run_workflow`（封死嵌套深度归零双环套娃） |
| **R2a** | 全模式（含 Google OAuth） | workflow 子节点严禁 `invoke_subagent` |
| **R3 (子节点)** | 全模式（含 Google OAuth） | 子节点严禁 `swarm(action="add")` 与 `define_subagent`（绝不误伤 OAuth 原生 `/teamwork` 与 `/boost`） |
| **R2b** | 非 OAuth（OpenAI / Gemini API Key） | 所有子节点一律禁止 `invoke_subagent`（严格扁平 1 层委派） |
| **R3 (根会话)** | 非 OAuth | 禁止 `define_subagent(EnableSubagentTools: true)` |
| **R4a (策略 A)** | 非 OAuth 根会话 | 默认拒绝 `run_workflow`，引导改用 `hachineo-team-*` 叶角色（可通过 `allowWorkflow` 或 `CCAPP_OPENAI_ALLOW_WORKFLOW=1` 放行） |
| **R4b / R4c** | 非 OAuth 根会话 | 单次 `swarm(action="add")` 批量 **≤ 4**；单会话派生总预算 **≤ 16**（基于 `~/.cache/hachineo-recursion-guard/` 目录互斥锁 + 原子写跨进程计数，7 天 TTL） |

### 3.2 非 OAuth 受控 2 层叶角色兼容编排（Google OAuth 100% 透传）

`syncAgyTeamworkCompat()` 同步插件 `~/.gemini/config/plugins/hachineo-teamwork-compat/`，内置 3 个工具白名单硬沙箱叶角色与极简规则（`rules/AGENTS.md`）：

- **`hachineo-team-researcher`**：只读调研/审计叶角色（`read_file`、`run_command`、`search_web`、`send_message`）。
- **`hachineo-team-implementer`**：非重叠文件切片实现与验证叶角色（`read_file`、`edit_file`、`write_file`、`run_command`、`manage_task`、`send_message`）。
- **`hachineo-team-reviewer`**：独立对抗审查与验证叶角色（`read_file`、`run_command`、`manage_task`、`send_message`）。

当用户在对话中输入 `/teamwork` 或 `/boost` 时，[`gateway/gw/run.mjs`](../../gateway/gw/run.mjs) 调用 `expandNonOAuthCompatCommand()`：
- **OpenAI 兼容接口 / Gemini API Key（非 OAuth）**：自动展开为受控 2 层兼容协议——`/teamwork` 拆分为 2–4 个不重叠切片，每波并发 ≤ 4 个 `hachineo-team-*` 叶角色，末段由 `hachineo-team-reviewer` 独立复核；`/boost` 展开为两阶段「`hachineo-team-researcher` 深度调研 → `hachineo-team-reviewer` 独立反驳复核 → 汇总输出」。
- **Google OAuth（`antigravity`）**：直接返回 `null`，**100% 原样透传**给 `agy` 原生 `/teamwork` 与 `/boost`，零干预。

---

## 四、双轨 10 语种 i18n 编译流水线

HachiNeo 支持 **10 种界面语言**：简体中文（`zh`，直接写在源码中的源语言）+ **9 份目标译文**（`zh-Hant`、`en`、`fr`、`es`、`ru`、`ar`（RTL）、`ja`、`ko`、`id`（兼容旧 Android 上报的 `in`））。由于 P4 架构同时包含纯原生 Android UI 与按需停靠 Web Surface/网关提示语，多语言采用严格解耦但受同一套 CI 门禁约束的**双轨流水线**：

| 维度 | Web / 停靠 Surface 侧 | Android 原生侧 |
|---|---|---|
| 源码标记 | `t("…")` / `tk("…")` / `data-i18n` | `Tr.t("…")` / `Tr.f("…", args)`（`ui/*` 通过 `NativeTheme.t/f` 委托） |
| 占位符风格 | 命名占位 `{n}`、`{name}`、`{mode}`（支持 `@` 复数表达式） | 位置占位 `{0}`、`{1}`…（译文可按语序重排） |
| 译文真源 | `gateway/web/lang-en.js`（英文 + 编号主表）+ 8 份 `i18n/lang-<code>.txt` | 9 份扁平 JSON：`android/assets/i18n/java-<code>.json` |
| 编译产物 | 9 份 `gateway/web/lang-<code>.js`（由 `mkdict.mjs` 生成） | 直接打包进 APK `assets/i18n/`，零额外编译步 |
| 当前实测键数 | 词典 **2,492** 条；`scan.mjs --all` 活跃扫描键 **2,477** 个（9 语种均 **2,477/2,477**，未接入 0 处） | 9 份词典每份精确 **1,363** 键，键集逐键强一致 |
| 运行期回退 | 目标语言 → `en` → 中文源句 | 目标语言 → `en` → 中文源句（`Tr.java`） |
| 自动化门禁 | `node i18n/scan.mjs --all` + `fnsafe.mjs` + `vm` 自检 | `node scripts/native-lint.mjs`（第 7 项）+ `sh scripts/java-tests.sh`（第一档） |

### 4.1 Web 侧编译与表达式安全沙箱

`i18n/lang-<code>.txt` 采用 `序号<TAB>译文` 格式，序号对应 `gateway/web/lang-en.js` 中的键位置。编译命令严格按以下参数顺序执行：

```sh
node i18n/mkdict.mjs <src> <tpl> <out> <lang>
# 示例：
node i18n/mkdict.mjs i18n/lang-ja.txt gateway/web/lang-en.js gateway/web/lang-ja.js ja
node --check gateway/web/lang-ja.js
node i18n/scan.mjs --all
```

关键安全设计（[`i18n/mkdict.mjs`](../../i18n/mkdict.mjs) + [`i18n/fnsafe.mjs`](../../i18n/fnsafe.mjs)）：
- 编译前硬检查 `1..N` 连续覆盖、无重复、无越界。
- 行首 `@` 用于俄语、阿拉伯语等需要复数函数的条目（译文本身以 `@` 开头时写 `@@` 转义）。由于生成的 JS 会在界面运行，`fnsafe.mjs` 对所有 `@` 表达式执行白名单语法校验：必须以 `(v) => ` 开头，仅允许有限标识符（`v`、`String`、`const`、`return`、`f`、`a`、`b`、`c`）与 `v.<单层属性>`，严禁方括号、反斜杠、注释、`constructor`/`__proto__`/`prototype` 等原型链访问，彻底阻断翻译 PR 注入脚本。
- 写入 `gateway/web/lang-<code>.js` 后立即在 `vm.runInNewContext` 中加载并自检条目数与值类型（字符串或函数）。

### 4.2 Android 原生侧词典强一致校验

[`Tr.java`](../../android/java/ha/chi/neo/Tr.java) 直接读取 `assets/i18n/java-<code>.json`，响应 `SharedPreferences("ui").lang`（支持 `"auto"` 跟随系统 Locale，精准识别 `zh-Hant-TW`/`zh-HK`/`zh-MO` 与旧版 `in` 印尼语）。[`scripts/native-lint.mjs`](../../scripts/native-lint.mjs) 与 [`scripts/java-tests.sh`](../../scripts/java-tests.sh) 在构建与测试阶段双保险校验 9 份 JSON 文件数量与排序键集合完全一致，任何漏译、多键或 JSON 语法错误都会直接拦断 CI。完整维护指南见 [`i18n/README.md`](../../i18n/README.md)。

---

## 五、零 Gradle 命令行构建、签名隔离与 CI 四关门禁

### 5.1 零 Gradle 命令行构建链（[`scripts/build.sh`](../../scripts/build.sh)）

HachiNeo 刻意不引入 Gradle / AGP，使整套 Android 构建既能在 GitHub Actions Ubuntu Runner 上跑，也能直接在搭载基础工具链的手机终端里自举构建。P4 单 APK 构建链严格执行以下步骤：

1. **P4 单包硬守卫**：拒绝 `--flavor != main` 与任何 `WITH_DEV_BRIDGE` 参数，锁定唯一包名 `ha.chi.neo` 与端口 `9893`。
2. **资产组装与完整性清单**：复制网关源码、28 段前端模块与脚本，调用 `scripts/extract-native-fonts.mjs` 解码随包原生字体（`hei-400.otf`、`song-400.otf`、`ccmono.ttf`），校验 `devkit-pin.json` 与 `devkit.lock.json` 的 SHA-256 绑定，计算总指纹 `TAG` 与逐文件 SHA-256 清单 `FILES`。
3. **原生小库交叉编译与 Fail-Closed RUNPATH 清理**：用 `CC_ANDROID`（CI 为 NDK `aarch64-linux-android26-clang`）编出 7 个 arm64 原生二进制/垫片（`libccenosys.so`、`libccenosysrun.so`、`libccptyhost.so`、`libccexecshim.so`、`libccexecshimb.so`、`libccrun.so`、`libccnodump.so`），经 `patchelf` / `readelf` 强校验零硬编码 `RPATH`/`RUNPATH`；校验预编译 `libcc7zz.so` 哈希，并打包 `gwpin.json` 与 glibc `libldlinux.so` 至 `lib/arm64-v8a/`。
4. **模板生成与 `aapt2` 资源链接**：生成 `AppConfig.java` 与按 `TARGET_SDK`（默认 `28`，另可设 `36`）覆写的 `AndroidManifest.xml`（硬禁 `sharedUserId`）；`aapt2 compile` 合并 `third_party/androidx/res/*` 与 `android/res` 后 `aapt2 link`（`-0 otf -0 ttf --auto-add-overlay --extra-packages ...`），随后扫 ZIP 中央目录确保 `FILES` 清单中无一文件被 `aapt2` 静默丢弃。
5. **`javac --release 17` → `d8`**：仅链接 `android.jar`、Shizuku-API 13.1.5 与 `third_party/androidx/jars/*.jar` 纯 Java 最小闭包编译全部源码，再由 `d8 --release --min-api 26` 生成 `classes.dex`。
6. **对齐与签名**：CI 与 `SIGN=apksigner` 路径将 `classes.dex` 与未压缩原生库（`-0`）打包后执行 `zipalign -p -f 4` 与 `apksigner sign`；本机默认走仓库零 JDK 依赖签名库 `scripts/apklib.mjs`。
7. **成品二次验尸（[`scripts/verify-apk-no-devbridge.mjs`](../../scripts/verify-apk-no-devbridge.mjs)）**：对产出 APK 扫描二进制 `AndroidManifest.xml`（UTF-8 + UTF-16LE）、`aapt2 dump xmlstrings` 及所有 `classes*.dex` 的 `string_ids` 表，强断言零 `DevBridgeProvider`、`ha.chi.neo.devbridge`、`DEV_BRIDGE` 与 `sharedUserId`。

### 5.2 签名钥匙隔离与证书指纹锁

[`.github/workflows/apk.yml`](../../.github/workflows/apk.yml) 通过 GitHub Deployment Environment 实现严格私钥隔离：
- **环境分流**：仅 `refs/heads/main` 且非 `pull_request` 触发的 `build` job 才进入受保护环境 `apk-release` 并获取 `secrets.HACHINEO_RELEASE_KEY`；所有 PR 与非主干运行一律落入 `apk-ci` 环境，临时生成测试 keystore 签名。外部 PR 即使修改工作流文件也无法接触正式密钥。
- **双 SDK 产物与指纹锁**：每次构建产出 `dist/hachineo.apk`（`targetSdk=28`，兼容性最佳）与 `dist/hachineo-36.apk`（`targetSdk=36`，适配拦截低 targetSdk 的新系统），两包同版本号同签名可互盖安装。签名完成后逐包运行 `verify-apk-no-devbridge.mjs` 与 `apksigner verify --print-certs`，正式包强校验证书 SHA-256 指纹为 `5417d75989dbd0b0563751ee69a88a3980c0ad531824bddea41bd7cadef40a90`，不符立即失败。

### 5.3 CI 四关门禁与 `scripts/ship.mjs` 发版门禁

`apk.yml` 将合并与发版约束为四关（`build` 依赖 `test` 全绿）：

| 关卡 | 执行命令 | 验证覆盖面 |
|---|---|---|
| **第 1 关：前端、视觉、i18n 与原生静态门禁** | `node scripts/appjs.mjs`<br>`node scripts/contrast.mjs`<br>`node i18n/scan.mjs --all`<br>`node scripts/native-lint.mjs`<br>`node scripts/test-native-surface.mjs` | 28 段 `app.js` 语法与重名函数；4 套皮肤×深浅 WCAG 对比度；10 语种零缺译；288 个原生 `ui/*` 单向依赖矩阵/行数天花板/144Hz 红线/9 份原生词典强一致/矢量图标登记一致；停靠 Surface 沙箱垫片契约 |
| **第 2 关：网关全量回归** | `node scripts/test.mjs` | 分池并行执行 **399** 个 `gateway/tests/*.test.mjs`（默认最多 4 池独立临时隔离环境，剥离宿主与代理变量；失败时自动保留并上传池日志 artifact） |
| **第 3 关：Java 双档单测与参考页 DOM 契约** | `sh scripts/java-tests.sh`<br>`node --test scripts/test-native-reference-dom.mjs` | 第一档零 `android.jar` 纯 JVM 测密码学/`ui/model`/`ui/store`/9 份 `java-*.json`；第二档含 `android.jar` + 固定桩 `AppConfig`/`R` 跑全量原生 UI/主题/性能/安全回归；真 Java 解码器与 `reference.js` 离线 DOM 契约 |
| **第 4 关：双 SDK 成品构建、验尸与指纹校验** | `TARGET_SDK=36 sh scripts/build.sh`<br>`sh scripts/build.sh`<br>`node scripts/verify-apk-no-devbridge.mjs` + `apksigner verify` | 产出 `hachineo.apk` + `hachineo-36.apk`，完成字节码/清单验尸与正式签名证书 SHA-256 指纹锁校验 |

本地发版由 [`scripts/ship.mjs`](../../scripts/ship.mjs) 统一收口为 11 步可断点续跑状态机（`preflight → bump → changelog → commit → build → verify ┃ push → release → check → site ┃ install`）：
- 默认仅执行至本地 `verify`，须显式传入 `--publish` 才推送与创建 GitHub Release；状态持久化在 `~/.work/ship/<ver>/state.json` 支持 `--from <步骤>` 续跑。
- `preflight` 强检 `main` 分支、拦阻含 `@local` 占位邮箱的未推送提交、核对双语 `whatsnew`、对齐运行全套测试门禁；`bump` 扫全量历史 `v*` tag 取最大 `versionCode + 1` 防覆盖降级；`verify` 复核 `aapt2 dump badging`、FUSE 文件大小一致性与工作树洁净；`check` 从 GitHub Release 回拉双 APK 逐字节对账 SHA-256。
