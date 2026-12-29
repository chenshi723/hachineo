# HachiNeo 后端演进长期工程宪法（RULES-GATEWAY）

> **上位根宪法**：全仓通用工程铁律、权威层级与必过交付门禁以 [RULES.md](RULES.md) 为总入口；本文件专管 HachiNeo 本地 Node.js ESM 网关与守卫层演进细则。  
> **生效范围**：`gateway/boot.mjs`、`gateway/server.mjs`、`gateway/guard/*.mjs`、`gateway/gw/*.mjs`、`gateway/gw/ui-blocks.js`、`gateway/tests/**`，以及门禁资产 `scripts/gw-lint.mjs`、`scripts/gw-lint-rules.mjs`、`scripts/gw-layers.json`、`scripts/gw-lint-baseline.json`。  
> **原生排版与关联文档**：[docs/native-gateway.md](docs/native-gateway.md) · [RULES-NATIVE.md](RULES-NATIVE.md) · [docs/compat-retirement-ledger.md](docs/compat-retirement-ledger.md) · [docs/engineering/gateway-bridges-and-i18n.md](docs/engineering/gateway-bridges-and-i18n.md)。

---

## 一、上位宪法与职责边界

1. **零构建链、零依赖与随包完整性**：
   - 网关严格保持纯 Node.js ESM（仅 `gateway/gw/ui-blocks.js` 为无 `export`/`import` 经典脚本），严禁引入 npm 运行时依赖或打包构建链；
   - `scripts/build.sh` 仅将 `gateway/{server.mjs,boot.mjs,gw/*.mjs,gw/*.js,guard/*}` 打包至 `android/assets/app/` 并生成 `FILES` SHA-256 清单；本文件与 `scripts/*` 不进入 APK；
   - 运行期由 `gateway/boot.mjs` 先核对 `FILES` 清单并注册 `module.registerHooks`（只加载清单内匹配字节、拒绝一切外部 `file:` 模块，同时为 `gw-lint-baseline.json` 中唯一豁免的非字面量动态 `import()` 入口），再导入 `gateway/server.mjs`；终端侧由 `gateway/guard/cc-seal.mjs` 执行发行版 `agy` 二进制 fail-closed 封口校验。
2. **双静态门禁职责分工**：
   - **`scripts/gw-lint.mjs` + `scripts/gw-lint-rules.mjs`**：后端主门禁，基于永久分层地图 `scripts/gw-layers.json` 与只缩不增债务基线 `scripts/gw-lint-baseline.json`，机器拦截外部依赖、路径逃逸、越层/成环、大文件膨胀、新增无注释空 `catch`、新增未受控顶层副作用及波次测试命名。
   - **`scripts/native-lint.mjs`（`L279–295`）与 [docs/native-gateway.md](docs/native-gateway.md)**：专管**严禁在 `gateway/gw/` 下新建 `.md` 文件**（防止启动完整性校验 `APP.check()` 与 `FILES` 清单误判），以及 `gateway/gw/native*.mjs` / `gateway/gw/ui-blocks.js` 禁用动态 `import()` 热加载与 `ui-blocks.js` 经典脚本无 `export` 沙箱红线。
3. **纯文档改动本地必检**：[.github/workflows/apk.yml](.github/workflows/apk.yml) 的 `paths-ignore` 会跳过纯 `.md` / `docs/**` PR；凡修改本文档、`RULES.md` 或 `docs/**`，合入前必须本地运行 `node scripts/docs-link-check.mjs`，确保断链、活跃脚本引用与 HachiNeo 品牌完整性（`HachiNeo`、`ha.chi.neo`、`chenshi723/hachineo`、`.tools.hachineo.invalid`）零错误。
4. **5 条后端机器红线总览**：
   - **红线 A（零外部依赖与路径围栏）**：全部生产 ESM 模块（清单以 `scripts/gw-layers.json` 为唯一真源）仅允许 `node:` 内置白名单（经 `module.isBuiltin` 核验，禁用 `node:test` / `node:test/*`、裸包名与 `file:`/`data:`/`http:` URL）；全形态禁止 `createRequire`（含命名/字符串别名导入及属性/下标访问）；相对路径严禁逃出 `gateway/`、严禁指向 `gateway/tests/` 或不存在文件。
   - **红线 B（永久单向分层与全局无环）**：全部生产 ESM 须 100% 登记在 `scripts/gw-layers.json`，静态与字面量动态边合并计算须满足全局无环、`L0` 零出边、`workers`/`entrypoints` 零入边与层级方向单调。
   - **红线 C（禁新增无注释空 `catch` 与无注释异步 `.catch(() => {})`）**：覆盖全部生产 ESM 与 `gateway/gw/ui-blocks.js`，语法级识别 `try { ... } catch` 空块（含仅含 `;`）以及无注释空回调 `.catch(() => {})` / `?.catch(...)`；业务异常须记日志、返回错误或上抛，仅清理/资源释放型降级允许留空并须带简短行内注释说明理由；存量上限在 `scripts/gw-lint-baseline.json`（`emptyCatchBaseline` 与 `emptyPromiseCatchBaseline`）只缩不增。
   - **红线 D（禁新增未受控顶层副作用）**：覆盖 `gateway/gw/*.mjs`（除 `zip-worker.mjs`），模块顶层求值区间（含顶层 IIFE、`class` 静态块与静态字段初始化）禁止新增 `setTimeout`/`setInterval`/`queueMicrotask`/`setImmediate`、`node:fs` 同步写操作与 `process.on/once/addListener` 信号监听（`onShutdown` 注册与只读加载放行）；存量上限在 `scripts/gw-lint-baseline.json`（`topLevelSideEffects`）只缩不增。
   - **红线 E（引擎隔离墙）**：除对应引擎适配器（`gateway/gw/engine-<family>-adapter.mjs`）与同族引擎内部模块外，**禁止任何非引擎业务模块、`gateway/gw/engine-port.mjs` 或 `gateway/server.mjs` 直接静态或动态导入引擎内部模块**（`agy` 族：`acp.mjs`/`acp-*.mjs`/`agy-*.mjs`/`openaicompat.mjs`/`openaicompat-*.mjs`/`teamwork-guard.mjs`；`codex` 族：`codex-*.mjs`），并禁止跨引擎族互引；全部业务调用必须经 `gateway/gw/engine-port.mjs` 的 7 组端口收口。

---

## 二、4 层 + `workers`/`entrypoints` 单向依赖矩阵

`scripts/gw-layers.json` 是独立于债务基线的**永久架构分层地图**（以 `scripts/gw-layers.json` 为唯一真源，覆盖全部生产 ESM 模块及实时计数）。对任意静态与字面量动态边 `from -> to`，强制 `maxOutRank(from) >= rank(to)` 且全局无环；两份配置文件严格分工——`scripts/gw-layers.json` 记录永久架构归属，`scripts/gw-lint-baseline.json` 仅记录只缩不增的历史债务（禁止残存已删文件、非正整数或全零条目）。

| 分层 | 层级定义 | 职责定位与典型模块 | 允许出向依赖 | 入向限制 |
|---|---|---|---|---|
| `L0` | 纯叶子基础层 | 纯叶子常量、引擎抽象端口注册表、编码解码、路径/安全校验与无状态算法（`config.mjs`、`edition.mjs`、`engine-port.mjs`、`saferead.mjs`、`model-codec.mjs`、`openaicompat-codec.mjs`、`work-island-core.mjs`、`zipcore.mjs`、`gateway/guard/cc-guard.mjs` 等） | **严格 0 出向内部依赖**（仅 `node:` 内置；连 `L0 -> L0` 亦禁止） | 可被 `L1`–`L3`、`workers`、`entrypoints` 依赖 |
| `L1` | 传输与状态所有者层 | 基础传输、鉴权、原子落盘、事件总线、崩溃兜底、ACP 底层通道与核心状态所有者（`access.mjs`、`http.mjs`、`pathguard.mjs`、`statefile.mjs`、`settings-store.mjs`、`session-meta.mjs`、`runs.mjs`、`bus.mjs`、`crashguard.mjs`、`acp-pool.mjs`、`usage-ledger.mjs` 等） | `L0`、`L1`（`maxOutRank = 1`，全局无环） | 可被 `L1`–`L3`、`workers`、`entrypoints` 依赖 |
| `L2` | 领域能力与适配器层 | 领域运行时、引擎适配器、ACP 编排、CLI/厂商/模型/登录/终端/文件/用量/工作岛/对账等能力域（`engine-agy-adapter.mjs`、`engine-codex-adapter.mjs`、`claude.mjs`、`providers.mjs`、`models.mjs`、`acp.mjs`、`login.mjs`、`files.mjs`、`terminal.mjs`、`usage.mjs`、`agy-usage.mjs`、`devside.mjs`、`reconcile.mjs`、`work-island.mjs`、`caps.mjs`、`run-prepare.mjs` 等） | `L0`、`L1`、`L2`（`maxOutRank = 2`，全局无环） | 可被 `L2`–`L3`、`entrypoints` 依赖 |
| `L3` | 顶层路由与编排层 | 顶层 HTTP 路由、业务聚合控制器与跨领域编排（`run.mjs`、`queue.mjs`、`sessions.mjs`、`sessionops.mjs`、`settings.mjs`、`native.mjs`、`git.mjs`、`storage.mjs`、`extensions.mjs`、`projects.mjs`、`bookmarks.mjs`、`uistore.mjs`、`pdf-tools.mjs` 等） | `L0`、`L1`、`L2`、`L3`（`maxOutRank = 3`，全局无环） | 仅可被 `L3`、`entrypoints` 依赖 |
| `workers` | 独立后台线程入口 | 独立 Worker 线程入口（`gateway/gw/zip-worker.mjs`） | `L0`、`L1`（`maxOutRank = 1`） | **`noIncoming`（严禁任何模块导入）** |
| `entrypoints` | 进程引导与装配根 | 进程引导、封口与总装配根（`gateway/boot.mjs`、`gateway/guard/cc-seal.mjs`、`gateway/server.mjs`） | `L0`–`L3`（`maxOutRank = 3`） | **`noIncoming`（严禁任何入边，含入口间互引）** |

**分层判定与新增模块入层流程**：
1. **最小层级原则**：无内部依赖的纯逻辑/正则/编解码优先沉入 `L0`；持久化状态所有者与安全原语放 `L1`；跨路由复用的能力域运行时放 `L2`；面向 HTTP 端点的聚合控制器放 `L3`；**严禁反向拉高底层模块迁就循环依赖**，低层回调高层必须走 `server.mjs` 启动端口注入。
2. **入层登记**：在 `scripts/gw-layers.json` 对应分层数组中按字母序登记模块相对路径（未登记即被 `gw-lint` 报错并给出所需最低层提示）。
3. **禁放文档**：严禁在 `gateway/gw/` 下新建 `.md` 说明文件；架构或接口说明统一写入本文或 `docs/`。
4. **门禁验证**：运行 `node --experimental-vm-modules scripts/gw-lint.mjs` 验证 0 error / 0 warning 后方可提交。

---

## 三、`server.mjs` 8 个启动同步装配端口与启动顺序

### 3.1 8 个同步装配端口与 Fail-Closed 断言（`gateway/server.mjs` L96–124）

为保持模块图严格无环、引擎解耦并彻底杜绝求值期 TDZ，以下 8 个跨层与引擎端口必须在路由表挂载前由 `gateway/server.mjs` 同步装配，并紧跟 fail-closed 断言（`assertRuntimePortsBound()` + 全部 `is*Bound()`）——任一未绑定立即抛出 `Error("gateway read/executor ports not bound")` 中止启动：

| # | 装配调用（`server.mjs`） | 就绪断言 | 消费方（声明端口） | 注入实现来源 |
|---:|---|---|---|---|
| 1 | `APP_ENGINE === "codex"` 时按需 `await import("./gw/engine-codex-adapter.mjs")` 并 `bindCodexEnginePorts()`；否则 `bindEnginePorts(AGY_ENGINE_PORTS)` | `assertRuntimePortsBound()` + `isEnginePortsBound()` | `engine-port.mjs`（`L0`，7 组引擎端口） | `engine-agy-adapter.mjs` / `engine-codex-adapter.mjs`（`L2`） |
| 2 | `bindBusQueuePort(queueBusPort)` | `isBusQueuePortBound()` | `bus.mjs`（`L1`） | `queue.mjs`（`L3`） |
| 3 | `bindCapsQueuePort(queueStatusSnapshot)` | `isCapsQueuePortBound()` | `caps.mjs`（`L2`） | `queue.mjs`（`L3`） |
| 4 | `bindQueueRunPort(runQueuePort)` | `isQueueRunPortBound()` | `queue.mjs`（`L3`） | `run.mjs`（`L3`） |
| 5 | `bindRetireIdlePort((live) => abortRun(live, { hold: false }))` | `isRetireIdlePortBound()` | `sessions.mjs`（`L3`） | `queue.mjs`（`L3`） |
| 6 | `bindPurgeCleanupPort({ forgetBookmarks, forgetSessModel })` | `isPurgeCleanupPortBound()` | `sessionops.mjs`（`L3`） | `bookmarks.mjs` / `sessmodel.mjs`（`L3`） |
| 7 | `usagePort().bindQuotaRefreshPort(...)`（`agy` 注入 `refreshAgyQuotaIfDue`；`codex` 注入 `authPort().refreshRateLimits` 并同步装配 `codexBillSink` 与 `onEpochInvalidated`） | `usagePort().isQuotaRefreshPortBound()` | `engine-port.mjs` → `agy-usage.mjs` / `codex-usage.mjs`（`L2`） | `login.mjs` / `codex-auth.mjs` / `providers.mjs`（`L2`） |
| 8 | `setLiveTerminalCheck(hasLiveTerminal)` | `isLiveTerminalCheckBound()` | `appfiles.mjs`（`L1`） | `terminal.mjs`（`L2`, `TERMS`） |

### 3.2 `listening` 回调启动顺序铁律（`gateway/server.mjs` L168–330）

1. **`listen()` 之前严禁修改运行态文件或启动后台任务**：仅安装 `installCrashGuard()`、创建目录（`CFG.workspace` / `CFG.home` / `UPLOAD_DIR`）、同步 `syncGitSafe(PROJECTS)` 及挂载连接槽位保护（`headersTimeout=20s`、`requestTimeout=600s`、`maxConnections=256`、超 200 挤掉未鉴权慢连接），防止重复拉起的网关在 `EADDRINUSE` 退出前破坏存活实例的恢复记录（`TLA-P0-2`）。
2. **仅在主地址 `127.0.0.1:${CFG.port}` `listening` 回调内按序启动**：
   1. `markGatewayReady()`：拿到端口后才开启 `.run-active` 与退出写盘门控；
   2. 严格三步恢复：`recoverTrash({ hooks: false })` → `recoverRunMark()` → `recoverTrash()`（先修复半搬移回收站文件，再恢复运行标记与队列，最后重放回收通知；严禁放回 `queue.mjs` 顶层求值）；
   3. 独立 `try/catch` 隔离启动全部后台子系统：`usagePort().startUsageSync()` → `if (APP_ENGINE === "codex") startCodexPoolMaintenance()` → `startAppFilesGuard()` → `startBusHeartbeat()` → `startTasksWatch()` → `startUsage()` → `if (LIVE) startEnergySampling()` → `startDevside()` → `startEnvFacts()` → `startNotices()` → `if (APP_ENGINE !== "codex") startCcVerified()` → `startReconcile()` → `if (PREFIX) { syncJavaHomeEnv(PREFIX); applyComponentCompatPatches(PREFIX); }` → `startWorkIsland()` → `compRecover()`；
   4. 监听界面专用地址 `UI_HOST`（默认 `127.0.0.2`，放到恢复之后确保首请求到达时队列已就绪）；
   5. 立即登记 24h `trashTimer`（`expireTrash` 定时句柄，零 I/O 且 `.unref()`、留在 `deferBoot` 之外，避免 `listening` 后 150ms 内收到 `SIGTERM` 导致竞态漏登），再通过模块级 `deferBoot`（`bootTimers` 统一托管，`.unref()`）将重 I/O 巡检错峰延后至 1.5s–8s（避开首屏加载窗口：1.5s `listSessions`/`reapOrphans`/`agy` 下 `syncAgyToolSummary` + `syncHachineoRuntimeSkill`/`publishToolSnapshot`/`housekeepPort().cleanupLegacyGuards()` → 1.8s `sweepTemps`/`expireTrash`/`codex` 下 `reconcileCodexStartup` + `reconcileAllPendingHistoryTxs` → 2.1s `startAutoClean` → 2.5s 第三方厂商模型清单校验 → 8s `if (PREFIX) compPrefetch()`）；
   6. 退出收尾：`SIGTERM` / `SIGINT` 统一按 `stopWorkIslandSync()` → 清理 `trashTimer` 与 `bootTimers` → `killTree`（运行轮次及 `SIGTERM` 下活跃终端）→ `runShutdown()` 顺序收敛。
3. **后台任务演进铁律**：全部 `gateway/gw/*.mjs` 模块求值期间严禁启动任何后台定时器或微任务；新增后台任务必须显式导出幂等 `start*` / `stop*` 接入 `server.mjs` `listening` 回调、受 `LIVE` 门控，且常驻句柄均须 `.unref()` 并在模块顶层挂 `onShutdown` 清理（严禁在 `start*` 内部重复调用 `onShutdown`）。

---

## 四、状态唯一写者台账与历史债冻结清单

### 4.1 持久化状态唯一写者台账（逐文件源码实核）

> 持久化文件必须由单一写所有者经 `statefile.mjs`（`saveState` / `writeAtomic`，默认 `0600`、`fsync` + 原子换名）写盘；跨模块写请求一律走所有者导出函数。下表中的 `ccapp-*`、`cccodroid`、`.claude` 等为真实历史磁盘路径，依 [RULES.md](RULES.md) 按源码原样记录，仅表示物理路径而非产品品牌。

| 领域 | 真实落盘路径（`~` 表示 `CFG.home`） | 唯一写所有者（`gateway/gw/`） | 备注 |
|---|---|---|---|
| **配置、厂商与鉴权** | `~/ccapp-settings.json`、`<runtime>/.gh-proxy`；`<runtime>/.exec-mode` | `settings-store.mjs`（设置、`.gh-proxy`）；`settings.mjs`（`.exec-mode`） | |
| | `~/ccapp-providers.json`、`~/ccapp-billing.json` | `providers.mjs` | |
| | `$CODEX_HOME/api-providers.json` | `codex-auth.mjs`（经 `syncCodexApiCredentials` 落盘） | `providers-sync.mjs` 为只读委托（已退役直写，不再直接写 `api-providers.json`，经 `authPort()` → `engine-port.mjs` 委托同步与列举凭据） |
| | `$CODEX_HOME/.ext-tombstones.json`、`$CODEX_HOME/config.toml` | `extension-store.mjs` | |
| | `~/.gateway-token`（或 `CCAPP_TOKEN_FILE`） | `access.mjs` | |
| | `~/ccapp-peer-bridge.json` | `peer-auth.mjs` | 默认关闭、`0600`；双端联动入站密钥/代次与出站配对表 |
| | `~/ccapp-peer-sessions.json` | `peer-sessions.mjs` | 不透明 `pc_*` 联动会话归属记录（主体/代次/模式/项目/真实会话 ID） |
| | `~/ccapp-ui.json`；`~/ccapp-projects.json`；`~/ccapp-project-trust.json` | `uistore.mjs`；`projects.mjs`；`projtrust.mjs` | |
| | `~/ccapp-userconf.json`、`~/.ccapp-userconf/`；`~/ccapp-ext-off.json` | `userconf.mjs`；`extoff.mjs` | |
| | `~/ccapp-session-seals.json`；`~/.ccapp-safe-mode`、`~/.cache/ccapp-key-term-*` | `integrity.mjs`；`claude.mjs` | |
| | `~/ccapp-update.json`、`<runtime>/.upd-auto-off` | `devside.mjs` | |
| **会话、队列与调度** | `~/ccapp-session-names.json`、`~/ccapp-session-pins.json`、`~/ccapp-session-misc.json` | `session-meta.mjs` | |
| | `~/ccapp-session-models.json`；`~/ccapp-managed-sessions.json` | `session-pins.mjs`；`sessmanaged.mjs` | |
| | `~/ccapp-bookmarks.json`；`~/ccapp-incomplete.json` | `bookmarks.mjs`；`incomplete.mjs` | |
| | `~/ccapp-session-orphans.json`、`~/.ccapp-trash/` | `sessionops.mjs`（辅以 `sessionops-trash-fs.mjs` / `sessionops-edits.mjs`） | |
| | `~/ccapp-history-tx.json` | `session-history-tx.mjs` | |
| | `~/ccapp-run-mark.json`、`~/ccapp-interrupted.json` | `queue.mjs` | |
| | `~/.run-active`（+ `.run-active.lock`）、`~/ccapp-last-session.json` | `runs.mjs` | |
| | `~/ccapp-leftover-kept.json`；`<cwd>/.cccodroid/agents/<sid8>/`（共享盘回落 `~/.cccodroid/agents/<hash12>/`） | `leftover.mjs`；`agents.mjs` | |
| **登录、模型与用量** | `~/.cache/hachineo-auth.json`、`~/.cache/hachineo-tier.json`、`~/.cache/hachineo-quota.json`、`~/.cache/hachineo-login-method.json`（及 `~/.cache/hachineo-login/`） | `login.mjs`、`login-quota.mjs`（`hachineo-quota.json`）、`login-oauth.mjs`（登录会话临时目录） | |
| | `~/.cache/hachineo-agy-models.json`、`~/ccapp-model-windows.json`；`~/.cache/hachineo-codex-models.json` | `models.mjs`；`codex-models.mjs` | |
| | `~/ccapp-usage.json`；`~/.cache/ccapp-energy.json`；`<shared\|home>/exports/`（月报 PNG/CSV） | `usage-ledger.mjs`；`energy.mjs`；`usage.mjs` | |
| | `~/.cache/ccapp-agy-usage-state.json`、`~/.cache/ccapp-agy-usage-shards/*`（含兼容只读 `~/.cache/ccapp-backfill-applied.json`）；`~/.cache/ccapp-agy-usage-journal.json` | `agy-usage-store.mjs`（门面 `agy-usage.mjs`）；`agy-journal.mjs` | `agy-journal.mjs` 由 `agy-usage.mjs` / `agy-usage-resolve.mjs` / `agy-usage-bootstrap.mjs` / `agy-usage-import.mjs` 驱动提交 |
| | `~/.cache/ccapp-codex-usage-state.json`；`~/ccapp-billing.json` | `codex-usage.mjs`；`codex-usage-rollout.mjs` | `codex-usage-rollout.mjs` 正式运行经 `bindCodexBillSink` 委托 `providers.mjs` 写 `~/ccapp-billing.json`，直接写盘仅限 `LIVE === false` 独立单测桩 |
| **自检、通知与系统** | `~/.cache/cccodroid/reconcile.json` | `reconcile.mjs` | |
| | `~/.cache/cccodroid/notices.json`（+ `.sig`）、`~/.config/cccodroid/notices-seen.json` | `notices.mjs` | |
| | `~/.cache/cccodroid/claude-verified.json`（+ `.sig`） | `ccverified.mjs` | |
| | `~/.cccodroid-env.json`；`~/ccapp-storage.json` | `envfacts.mjs`；`storage.mjs` | |
| | `~/fonts/fonts.json`（及字体文件）；`<components>/<id>.json`、`index.cache`；分段下载状态 `<file>.seg` | `fonts.mjs`；`comp-store.mjs`、`comp-index.mjs`、`comp-install.mjs`（辅以 `comp-manage.mjs`/`comp-recover.mjs` 清理与恢复，门面 `components.mjs`）；`pget.mjs` | |
| | `~/.gemini/config/skills/hachineo-runtime/`（含 `.hachineo-managed.json`）、`~/.gemini/config/skills/peer-bridge/`、`~/.agents/skills/peer-bridge/`（含 `.hachineo-managed-sha256`）、`~/.hachineo/tool-snapshot.json` / `~/.codnexture/tool-snapshot.json` | `runtime-assets.mjs` | |
| | `~/.gemini/config/hooks.json`（遗留托管防套娃守卫条目清理写回） | `teamwork-guard.mjs` | |
| | `~/.gitconfig`（受控 `safe.directory`）；`~/.claude/settings.json`；`~/gateway.log` | `gitsafe.mjs`；`agy-ext-ops.mjs`；`config.mjs`（仅 `LIVE`） | |
| | 临时缓存目录：`~/.cache/office-pdf/`、`~/.cache/ccapp-autotitle/` | `office.mjs`、`autotitle.mjs` | |
| **无持久化状态模块** | `work-island.mjs` / `work-island-core.mjs`：**纯内存、0 写盘**（仅经事件总线 `/api/events?notify=1` 推帧）<br>`pdf-tools.mjs`：无长期状态文件，仅在运行期使用内存 `JOBS` 表与临时目录 `~/.cache/pdf-tools/` | — | 非写者声明，不计入持久化写者台账 |

### 4.2 定性历史债冻结清单（严禁新增，只缩不增）

> **单一数值真源铁律**：本文档**严禁硬编码**易变债务数字（如大文件行数、空 `catch` 处数或顶层副作用点数）；全部逐文件精确上限以 `scripts/gw-lint-baseline.json` 为唯一真源，治理缩减后通过 `node --experimental-vm-modules scripts/gw-lint.mjs --dump-baseline` 收紧。

1. **外部直改导出对象冻结（新增共享状态严禁跨文件裸改，须走所有者 setter/注册函数）**：
   - 全部历史遗留跨文件裸改（`SETTINGS`、`NAMES`、`CFG.upstream`、`TRASH_HOOKS`、`SESSIONS`）已清零；新增或调整共享状态写操作一律经所有者导出函数落盘或修改。
2. **已收口的内存唯一写者**：
   - `SETTINGS`（所有者 `settings-store.mjs`，经 `setPermissionModeSetting` / `pruneDisallowedModelSettings` / `updateGlobalModelSettings` / `setAutoCompactWindowSetting` / `clearProviderReferencesInSettings` / `resetRetiredProviderSettings` / `commitSettingsMutation` 写改）；
   - `NAMES`（所有者 `session-meta.mjs`，经 `setSessionName` / `clearSessionName` 写改）；
   - `CFG.upstream`（所有者 `config.mjs`，经 `setUpstream` 写改）；
   - `TRASH_HOOKS`（所有者 `runs.mjs`，经 `registerTrashHook` 注册）；
   - `SESSIONS`（所有者 `runs.mjs`，经 `upsertSessionRecord` / `deleteSessionRecord` 写改）；导出对象仅保留供调用方只读访问。

---

## 五、新增 `/api/*` 路由 4 步检查清单

1. **鉴权边界与 HTTP 方法**：
   - 所有入口请求统一经 `access.mjs`（`decideIngress` / `applyIngressDecision`）强制令牌、签名、`Host`/`Origin` 校验，**严禁私自新增免鉴权路径**；
   - 写操作严禁使用 `GET`/`HEAD`；读取正文统一使用 `http.mjs`（`readJsonObj` / `readBody` / `readBodyBuf`）并限长限流；在 `server.mjs` `ROUTES` 注册时注意前缀顺序，不归本路由认领的请求必须返回 `NEXT`；输出走 `sendJson`，日志经 `noCred` 脱敏。
2. **路径与隔离守卫（`pathguard.mjs`）**：
   - 凡接收外部路径、文件名或会话 ID 的接口，必须通过 `SID_RE` 与 `pathguard.mjs`（`zoneOf`、`isPrivate`、`holdsPrivate`、`isProtectedRoot`、`isBrainArtifact`、`isExportArtifact`）做规范化、真实路径解析与软链逃逸拦截；
   - 严禁读写应用私有凭据目录或越出授权工作区/附加目录；所有状态落盘走 `statefile.mjs` 原子写（`0600`）。
3. **双轨国际化（`i18n`，默认中英双语）**：
   - 面向用户的提示与报错统一使用 `config.mjs` 的 `tz("中文原句", { key })` 包裹，由 `sendJson` 按 `X-CC-Lang` 自动翻译；
   - 同步补齐 `gateway/web/lang-en.js` 及仓库中全部已注册扩展语种词条并通过 `node i18n/scan.mjs --all`；面向用户文案严守 `HachiNeo` 品牌。
4. **行为单测与跨端双向契约（`R-147` / `R-148`）**：
   - 在 `gateway/tests/` 新增按能力域命名的行为/契约单测（严禁波次命名、严禁源码文本切片脆弱断言），经 `node scripts/test.mjs` 在隔离 `CCAPP_HOME`（`CCAPP_TEST=1`）下通过；
   - 若路由被 Android 原生端调用或涉及跨端 DTO/事件/设置/项目结构，须同步更新客户端并通过 `R-147` 路由双向对账（`gateway/tests/gateway-route-contract.test.mjs`）与 `R-148` 统一契约清单（`gateway/tests/fixtures/contract-manifest.json`、`gateway/tests/shared-contract-manifest.test.mjs`、`android/tests/ha/chi/neo/SharedContractManifestTest.java`）。

---

## 六、后端交付必过门禁命令表

与 [.github/workflows/apk.yml](.github/workflows/apk.yml) 及 [.github/workflows/verify.yml](.github/workflows/verify.yml) 保持完全对齐：

| 门禁 | 执行命令 | 覆盖范围 |
|---|---|---|
| **1. 文档链接与品牌门禁** | `node scripts/docs-link-check.mjs` | Markdown 断链、活跃脚本/Lean 引用与 HachiNeo 品牌/证书校验（纯 `.md` PR 被 `apk.yml` 跳过，改文档须本地必跑） |
| **2. 工具脚本与规则引擎单测** | `node --test scripts/docs-link-check.test.mjs scripts/java-tests-registry.test.mjs scripts/native-host-lint.test.mjs scripts/gw-lint-rules.test.mjs` | 离线校验文档检查器、Java 测试注册表、宿主 lint 与 `scripts/gw-lint-rules.mjs` 词法/规则单测（无需 `--experimental-vm-modules`） |
| **3. 后端静态架构红线** | `node --experimental-vm-modules scripts/gw-lint.mjs` | 全仓生产 ESM 模块分层单向无环（模块清单以 `scripts/gw-layers.json` 为唯一真源）、引擎隔离墙（规则 #5）、零外部依赖/禁 `createRequire`/路径围栏、大文件/空 `catch`（`emptyCatchBaseline` 与无注释异步 `.catch(() => {})` 的 `emptyPromiseCatchBaseline`）/顶层副作用收缩基线与测试卫生（排查用 `--explain-side-effects`，收紧用 `--dump-baseline`） |
| **4. 网关原生边界与双轨 i18n** | `node scripts/native-lint.mjs`<br>`node i18n/scan.mjs --all` | 禁 `gateway/gw/*.md`、`native.mjs`/`ui-blocks.js` 沙箱红线 + 全部已注册语种（默认中英双语）缺译与孤儿键 |
| **5. D 类工具安全契约** | `node scripts/test-native-tools-browser.mjs` | `.tools.hachineo.invalid` 虚拟源隔离、CSP、0 网关 Cookie 与无 `CCApp` 暴露 |
| **6. 网关单元与全量回归** | 快检：`node scripts/test.mjs gw-lint`<br>合入全量：`node scripts/test.mjs` | `gw-lint` 集成测试、安全/ACP/沙箱排版、`R-147`/`R-148` 跨端双向契约与全量 `/api/*` 零退化 |
| **7. 属性测试（PBT 严格模式）** | `sh verify/pbt/run.sh --strict` | 固定种子生产状态机属性测试（本地可用 `PBT_SCRATCH_DIR` 指定缓存目录，与 `apk.yml` / `verify.yml` 对齐） |
| **8. 形式化与多轨核验（按改动）** | `sh formal/verify.sh`（详见 [.github/workflows/verify.yml](.github/workflows/verify.yml)） | 涉及已建模核心安全/协议不变量时校验 Lean 4（9 模型、396 公开 / 共 421 定理、0 `sorry`；注：早期 7 模型封存于 `v0.2.16` 基线，与 `verify/` 历史反例档案区分，现役代码防回归以单测与 PBT 为准，详见 [formal/README.md](formal/README.md) 与 [verify/README.md](verify/README.md)） |
