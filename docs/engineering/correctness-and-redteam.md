# 正确性工程、红队复盘与形式化验证闭环

> **历史专题复盘快照**：本文记录当时阶段的工程架构与指标快照；现行规范、子包边界与门禁命令以 [RULES.md](../../RULES.md) 与 [RULES-NATIVE.md](../../RULES-NATIVE.md) 为准。

## English Executive Summary

Migrating a complex agentic workspace from a WebView-hosted frontend to a high-refresh-rate Android native shell while simultaneously hardening its Node.js gateway cannot rely on unit tests or manual smoke-checks alone. This document captures the correctness engineering methodology forged across HachiNeo's native migration and backend hardening:

1. **Three anti-drift lessons for AI-assisted large-scale product porting**: Engineering milestones are not product acceptance checklists; never hand-rebuild an inferior second UI when the original pages can run inside a zero-cookie, route-allowlisted isolated container; green lint and unit suites never prove real-device visual or behavioral parity.
2. **Closed-loop auditing & adversarial red-teaming**: Double-blind wiring audit (**38** deduplicated gaps: `#1–#36 + N01 + N02`) → zero-file-overlap **Wave 1–4** execution → independent **Red-Team R1** (**19** bugs, eliminating all **4 P0s**) → independent **Red-Team R2** (**23** bugs, **0 P0**, systematically hunting cross-commit secondary regressions) → **RT3** real-device diagnostics fixes → **Batch 06** UI semantics closure & **P4** single-APK cutover.
3. **Seven recurring cross-tier state-machine, race, and security defense patterns**: Concrete root causes and production implementations covering scoped permission tracking, epoch-tokenized upload accounting, interrupt/ACP contracts, docked `#viewer` drafts and lossless path routing, live/persisted bookmark reconciliation with float `mtimeMs` normalization, Android cold-start `setOnReceiveContentListener("*/*")` crash prevention, and unified share / `brain` artifact inode isolation.
4. **Four-step Lean 4.36.0 formal verification loop**: Pure-`Init` (zero Mathlib) 1-to-1 modeling of 8 critical gateway & Android modules (**15,254 lines**, **391 theorems**, **0 `sorry`**) yielding **68 machine-checked counterexamples** reproduced on live runtimes and **72 fixed-model safety/liveness proofs** backed by automated Node/Java regression suites. Full 8-model index: [formal/README.md](../../formal/README.md).

---

## 1. AI 协作做大型产品移植的 3 大防偏航教训

在 P3 阶段，原生端已经跑通了平板三栏、右侧文件树、停靠终端、PDF 与 Office 预览；但当用户将主力版与开发版并排放在同一块平板上对照时，项目被果断叫停并重排路线。这场弯路沉淀出 AI 协作做大型产品移植的 3 条铁律：

### 教训 1：工程分期清单 ≠ 产品验收清单

- **偏航根因**：开发侧把“先跑通三栏、终端、文档链路”的工程排期当成了产品完成标准，擅自改变了用户熟悉的入口和落位——例如在侧栏顶上自行加出放大镜搜索框（原版“更多”下直接是最近对话，全文搜索在「对话」整页内）、精简左下账户菜单并删掉反馈/讨论区入口、把本应落在**中栏整页**的更新日志塞进右侧工具槽、把项目详情的记忆/文件/关联任务联动简化成只显示数字或文件名。
- **工程铁律**：**按需加载是技术选择，开在中栏还是右栏是产品行为**。技术底层可以换，用户熟悉的入口、动作、位置与返回路径绝不能由实现者擅自替换；遇到规格与实现约束冲突，必须先停下来确认，不得用“差不多”的控件顶上。

### 教训 2：切勿靠量图自造劣质第二套 UI，而应以安全隔离容器复用原版页

- **偏航根因**：包内原版页面 HTML、完整样式表、前端渲染脚本与随包字体逐字节都在，但开发侧却为管理页和九类设置另起了一套手写卡片/表单 UI，导致用户反馈“不像”后陷入反复量圆角、调间距、补缺失按钮的泥潭。
- **架构纠偏（三层分工定型）**：
  1. **常驻高频工作台（纯原生）**：三栏壳体、120/144Hz 聊天流、输入与草稿、左侧最近会话、右侧文件树与只读预览，坚持纯原生实现；
  2. **低频整页与设置弹窗（安全隔离容器复用原版）**：通过 `NativeWebSurfacePane.java`、`SurfaceRoutePolicy.java` 与 `SurfaceCachePolicy.java`（均已于 P4 退役）构建**零 Cookie、路由白名单严格隔离、关闭即销毁（含内存压力受控热待机）**的隔离 Surface，直接装配原版模板、样式、随包字体与渲染逻辑，原生宿主只接管落位、返回顺序与主题同步；
  3. **取数与敏感写入（原生签名客户端）**：所有数据读写、敏感确认与跨栏跳转仍由受控原生桥接执行，绝不把通用桥、任意 URL 或 Cookie 放给页面。

### 教训 3：静态编译与单测全绿 ≠ 真机交互与视觉达标

- **偏航根因**：用不同维度的证据错误回答了“做完了吗”——`native-lint` 只证明未触犯依赖与行数红线，单测只证明给定输入下逻辑成立，单个普通 PDF 成功显示不代表多表 Excel、表单未保存离开、五皮肤窄窗与九个二级整页均已一致；同时，粗放的“并行数除工期”估算（曾估算 4–5 包 / 15–25 工程日并已撤回）严重误导了验收预期。
- **验收铁律**：
  - **以完整用户路径为交付单位**（入口 → 页面 → 详情/表单 → 写入与取消 → 重读 → 返回与跨栏），不按“开了几个代理”或“做了多少按钮”算进度；
  - **源码决定怎么做，平板决定像不像**：先逐条对照主力源码，再由开发侧在同主题/同字号/同缩放下先自检差异，不把找错成本转嫁给验收人；
  - **四句话如实汇报**：本包真的能做什么、真机具体点哪里、哪项仅是接线/只读/自动测试、还缺什么，杜绝“基本完成”模糊表述。

---

## 2. 端到端双盲复审 + 0 重叠分波 + 多轮独立红队闭环

在核心原生工作台与隔离 Surface 接线完成后，我们没有直接宣布完工，而是执行了一整套**“双盲清底 → 0 文件重叠分波修复 → 多轮完全独立红队对抗 → 真机联调与语义收口”**的高压闭环：

```mermaid
flowchart LR
    A["双盲接线复审<br/>36 + 2 = 38 项缺口"] --> B["0 重叠分波实施<br/>Wave 1–4"]
    B --> C["独立红队 R1<br/>19 项 (4 P0 / 9 P1 / 6 P2)"]
    C --> D["R1 两波清零<br/>4 P0 → 0"]
    D --> E["独立红队 R2<br/>23 项 (0 P0 / 14 P1 / 9 P2)"]
    E --> F["R2 双路清零<br/>消灭跨提交二次回归"]
    F --> G["RT3 真机修复 +<br/>Batch 06 + P4 转正"]
```

| 阶段 | 对应提交 | 审查/修复规模 | 核心成果与流程纪律 |
|---|---|---|---|
| **双盲端到端接线复审** | `befa6c4` ~ `287dac2` | **38 项**（首轮 36 项 + 独立盲查新增 `N01`/`N02`） | 首轮 8 项做隔离行为夹具实测、28 项追通两端源码；独立盲查交叉印证 8 项并补抓 `N01`（多页尾刷丢最新块）与 `N02`（批量放行权限静默吞失败）。明确「先冻砍双包冗余 → 修稳核心 → P4 单包转正」战略。 |
| **Wave 1–4 0 重叠分波实施** | `d571ce9`、`eccd0d7`、`ef04656`、`604563f` | 覆盖 Batch 01 / 02 / 03 / 04 / 05，并下线 `#31` 旧编辑器 | 并发上限严格 `≤ 2`、严禁子代理再派生、同波修改文件域实核 0 重叠、先写会失败的行为单测再改实现（禁靠源码 `contains(...)` 混绿灯），每波必过全套 5 关门禁。 |
| **独立对抗红队 R1** | `e62b62f`、`e693611` | **19 项**（**4 P0 / 9 P1 / 6 P2**；16 项 E2 复现 + 3 项 E1 闭环） | 全新只读 Alpha + Beta 红队专门攻击 Wave 1–4 修复产物，一举打掉 4 个致命 P0：`RT-A01`（排队回执覆写 `trackedRunId` 断流）、`RT-A02`（ACP 换号致上传计数永久锁死发送）、`RT-B01`（15 种 Office 文档死循环请求空路径）、`RT-B02`（SAF 导出失败无条件删用户非空文件）。两波修复后 **4 个 P0 彻底清零**。 |
| **独立对抗红队 R2** | `59bd68d` | **23 项**（**0 P0 / 14 P1 / 9 P2**） | 全新只读 R2-Alpha + R2-Beta 红队证实 **0 P0**，同时精准揭示了大型多人/多 Agent 并行修复中最隐蔽的规律——**跨提交二次回归与交叉回归**：如 `RT-A01+RT-A06` 交叉致非空白排队置等待态、`RT-A05+RT-A06` 换号多页断层卡旧会话、`RT-B08` 外部存储路径别名致草稿键失配、`RT-B07` 编码误伤 IPv6 `[` `]`、`RT-B06` 漏覆写 `onPageStarted` 致重载窗口旧 `port` 静默丢消息。经双路 0 重叠单波修复全部 23/23 转绿。 |
| **RT3 真机诊断修复** | `f670ef4` | 3 类真机联调缺陷 | 修复 `ToolAdminClient` 把合法诊断状态对象按 `hasErrorField` 误报错误、`admin-host.js` 切页或成功回包后不清理旧错误横幅、以及非聊天中心页切主题/刷状态时 [NativeChatChrome.java](../../android/java/ha/chi/neo/ui/shell/NativeChatChrome.java) 误覆写页面副标题与上下文条。 |
| **Batch 06 收口 & P4 转正** | `a3626dd`、`cebd259` | 6 项语义边界（`#10/#28/#29/#35/#36/N02`）+ 单包转正 | 收口用户消息删除范围文案对齐、清空杂项按 `done`/`busy` 逐项反馈不误退当前会话、多条欢迎公告逐条展示确认、账户登录态三态（已登录/未登录/`unknown`）、终端长文本复制防静默丢前缀、批量权限聚合非 409 失败回执；随后完成 `NativeWorkspaceShell` 单包转正并退役 `DevBridge`（双包问题 `#30` 自然消亡）。 |

> **关键方法论启示**：第一轮红队清零的是**单点硬伤（P0）**，第二轮独立红队清零的是**“修 A 破 B”的组合状态机回归（P1/P2）**。如果不做第二轮独立红队，第一轮修复引入的交叉回归几乎一定会流向真机用户。

---

## 3. 7 类高频跨端状态机、竞态与边界缺陷防御模式

以下 7 类缺陷在“Node.js 异步网关 + Android 原生 UI + 隔离 WebView”三端协作架构中反复出现，现已全部沉淀为可复用的纯 JVM / 网关防御组件与回归契约：

### 模式 1：`PermModeScopeTracker` 三级作用域（global / session / run）防跨会话污染与过期快照覆盖

- **根因**：网关区分全局广播、带 `sessionId` 的空闲会话变更与带 `runId` 的轮次变更；早期原生端无条件覆写 `globalPermMode`，导致后台会话 B 切 `plan` 会覆盖前台 A 的输入栏；初步隔离后又在多轮红队与形式化验证中暴露出“本地切全局期间旧 `StateSnapshot` 晚到把受限 `sched` 轮次错显为 `bypassPermissions`”、“重选已确认全局模式未清旧会话覆写”、“`fullReset` 漏清 `runIdToSid` 致旧 run 复活”等深层竞态。
- **落地方案**：[PermModeScopeTracker.java](../../android/java/ha/chi/neo/ui/model/PermModeScopeTracker.java)（经 [PermModeScopeTracker.lean](../../formal/PermModeScopeTracker.lean) 形式化验证，回归在 [P2NativeChatAndDrawerTest.java](../../android/tests/ha/chi/neo/P2NativeChatAndDrawerTest.java)）：
  - 维护有界 LRU（上限 128）的 `runModes`、`sessionModes`、`sessionModeRunIds`、`runIdToSid`、`lastSnapshotRunModes` 与 `suppressedRunSnapshot`；
  - 严格按 `activeRun.id` → `trackedRunId` → `curSid` → 未压制快照 `activeRun.permMode` → `globalMode` 优先级求值；
  - 本地全局切换时记录 `pendingGlobalSnapshotSync` 与 `pendingFromGlobalMode` 并快照压制集合：若在途旧快照与切换前基线一致则视作过期无操作（noop），一旦收到权威快照则立即解除压制，确保受限 `sched` 轮次精确回显 `"default"`；
  - 在 `onRunEnded`、`onSessionGone` 与 `onSnapshotHello(fullReset=true)` 中全量联动清理全部映射（含 `runIdToSid`）。

### 模式 2：`ComposerUploadTracker` 绑定 `ownerToken` 防切换会话 / ACP 换号永久锁死发送

- **根因**：附件上传（含系统分享、输入框选图与新建会话首轮认领）是跨秒级异步操作。旧实现以可变的 `currentSessionId` 或静态 `sid:` 桶记数，引发三类故障：① 上传途中切会话把附件塞进新打开的草稿（`#6`）；② 新会话认领真 SID 时计数迁移而回调仍减空键，致当前会话永久提示“正在上传”无法发送（`#13`）；③ ACP 在已有会话 A 回落换号到 B 时整桶搬移 `sid:A` 却只重定向当前 `draftEpoch`，导致历史代次回调扣减不到 `sid:B`，永久锁死会话 B（`RT-A02`）。
- **落地方案**：[ComposerUploadTracker.java](../../android/java/ha/chi/neo/ui/composer/ComposerUploadTracker.java)（回归在 [QiusuoComposerDrawerTest.java](../../android/tests/ha/chi/neo/QiusuoComposerDrawerTest.java)）：
  - 每次发起上传先捕获不可变 `ownerToken`：当前草稿代次使用 `ep:<draftEpoch>`，后台指定会话使用 `aw:<awaySeq>`，所有在途计数按原始令牌存入 `uploadingByToken`；
  - 认领新 SID（`adoptNewSessionId`）或 ACP 换号 A→B（`adoptSwitchedSession`）时，原地重定向所有属于 `oldSid` 且在途计数 `> 0` 的 `ep:`/`aw:` 映射，绝不跨桶盲目搬移静态 `sid:` 计数；
  - 当前会话在途数 `uploadingCountForCurrent()` 动态遍历 `uploadingByToken` 并以 `resolve(token).matchesCurrent()` 汇总，保证任意切换与换号路径完成后计数严格归零；
  - 别名表达到 `MAX_ALIASES = 64` 触发 LRU 淘汰时（`evictIdleAliases`），显式跳过计数 `> 0` 的活跃在途令牌（根治 `R2-A10`）。

### 模式 3：中断/拒批与 `why:"card"` 字段契约、ACP `ask` 降级与中断重发

- **根因**：① 网关中断记录用枚举字符串 `why:"card"` 标示确认卡超时，原生却误读布尔字段 `card`，导致本应“重发原文”的记录变成提交“请从断开的地方接着做完”并清掉原中断记录（`#1`）；② 中断恢复丢弃原请求 `req`（含 `projectId`、`pin` 空串钉选）与超长原文 `textCut` 截断提示（`#2` / `RT-A09`）；③ 「继续」按钮缺稳定 `idem` 致双击重发，加禁用后失败未释放又致按钮永久瘫痪（`R2-A06`）；④ ACP 协议权限通道不支持回传自由文本表单答案，前后端却把许可当“已回答”提交（`#14` / `RT-A04` / `R2-A11`）。
- **落地方案**：
  - 原生 `LiveStatusCodec` 精确按 `why` 区分确认卡超时、尚未开始与真正运行中断，完整保留 `req.projectId` / `req.pin`（含显式空串值）与 `textCut` 告警；
  - 「继续」请求生成基于 `run.id()` 的稳定 8–64 字符 `idem`，点击即禁点防双击，且在 `onSendMessage` 失败/被拒回调中通过 `releaseInterruptedClick(runId)` 恢复按钮可点；
  - 当权限卡标记 `answersUnsupported` 时，原生与 Web（`gateway/web/app/03-perm-status.js`）统一降级为只读说明卡，且完成态禁止显示 `✓ 已回答`。

### 模式 4：停靠 `#viewer` 草稿与尾空格 `.trim()` 破坏、文件链接 `#`/`?` 双重解码

- **根因**：① 隔离停靠查看器禁用了 IndexedDB 且 `localStorage` 为单面板内存态，宿主切工具直接销毁面板导致未保存编辑静默丢失（`#4`），而简单全量注入草稿又带来 30–48 MiB 膨胀与外部存储路径别名失配（`RT-B08` / `R2B-01`）；② 文件路径在桥接层被 `.trim()` 剥离尾空格，导致同目录存在 `report.txt` 与 `report.txt ` 时请求并覆盖错文件（`#5`）；③ 本地 `file:` 协议链接先后被 `LinkClassifier` 和 `NativeWorkspaceTools` 两次解析：首次将 `%23`/`%3F`/`%3A` 还原为 `#`/`?`/`:`，二次解析又把合法文件名当片段/查询/行号截断（`#23` / `RT-B04` / `R2B-03`）。
- **落地方案**：
  - 在 `SurfaceRoutePolicy.java`（P4 已退役）建立受控 `cc.draft:<absPath>` 偏好白名单（单项上限 `1.5 MiB`，非草稿偏好维持 `64 KiB` 上限，拒绝控制字符与相对路径），`SurfaceAssetLoader.java`（P4 已退役）按目标文件按需水合并依次对齐原路径、Android 外部存储共享别名与 `canonicalPath`，超限时主动驱逐旧草稿；[NativeWorkspaceTools.java](../../android/java/ha/chi/neo/ui/shell/NativeWorkspaceTools.java) 通过 `closeThen(Runnable)` 统一门控切工具/关树时的未保存确认；
  - 全链路禁止对系统提供的文件路径调用 `.trim()`，仅对全空白路径判非法；
  - 新增 `PathTarget.ofExactPath(exactPath, line)` 与扩展 `LinkAction(kind, target, exactPath, line)`，已分类的本地路径携带精确 `exactPath` 与 `line` 直达目标，彻底消除二次解码与二次剥离。

### 模式 5：书签实时与落盘双轨认领、跨端浮点 `mtimeMs` 归一与 `DrawerRefreshTracker` SSE 攒批防漏刷

- **根因**：① 实时消息 ID 形如 `live:...`，落盘后才具持久化 UUID；早期书签缓存仅按 UUID 查导致实时消息“能加不能取消”（`#8`），修复后又暴露出旧 `GET /api/bookmarks` 晚到抹除 `liveMsgToUuid` 绑定、以及同正文多轮对话 `nth` 偏移错算（`RT-A07` / `R2-A02`）；② Node.js `fs.statSync().mtimeMs` 返回带小数的浮点毫秒，跨端 JSON 严格整型解析易出现丢弃或精度不一致；③ 侧栏会话列表若对每条 SSE 重放事件逐条拉取 `/api/sessions` 会引发请求风暴，而盲目抑制重放又会在断线续传或网关重启时漏刷。
- **落地方案**：
  - 书签双轨认领引入单调 `bookmarksReadTicket`（本地增删递增票号作废更早的在途 `GET`），计算后续同正文偏移时对齐 Web 规则，**仅排除当前仍在运行中的 `activeRunId` 对应的未落盘 `live:<activeRunId>:u`**；
  - 跨端时间归一：网关 [sessions.mjs](../../gateway/gw/sessions.mjs) 与 [sessionops.mjs](../../gateway/gw/sessionops.mjs) 统一 `Math.floor(mtimeMs)` 输出整数毫秒，同时 Java 侧 [MiniJson.java](../../android/java/ha/chi/neo/ui/model/MiniJson.java) 兼容非负有限浮点毫秒向下取整（仍严格拒绝负数、NaN/Infinity 与超过 `2^53 - 1` 溢出）；
  - [DrawerRefreshTracker.java](../../android/java/ha/chi/neo/ui/model/DrawerRefreshTracker.java)（纯 JVM 状态机，回归在 [P2NativeChatAndDrawerTest.java](../../android/tests/ha/chi/neo/P2NativeChatAndDrawerTest.java)）严格区分 `hello(resume=false)` 与 `hello(resume=true)`：重放期不逐条请求，`resume=true` 攒批在 `sync` 收口单次 `IMMEDIATE` 刷新，`boot` 变化说明网关重启必在 `sync` 补刷；实时流中对非空会话 `run_start` 返回 `DELAYED` 并按 `runId` 去重，避免打在落盘前或与紧随的 `run_end` 重复请求。

### 模式 6：Android 冷启崩溃（`setOnReceiveContentListener` 非法 `"*/*"` MIME）

- **根因**：在 [ComposerPillBar.java](../../android/java/ha/chi/neo/ui/composer/ComposerPillBar.java) 中为支持富媒体粘贴/拖拽，曾向 `ViewCompat.setOnReceiveContentListener(inputEdit, new String[] { "image/*", "*/*" }, ...)` 传入通配符 `"*/*"`。AndroidX 与 Android 12+（API 31+）平台 `View.setOnReceiveContentListener` 明确禁止 `"*/*"`，在冷启构造输入栏时直接抛出 `IllegalArgumentException` 导致应用秒崩。
- **落地方案**：提交 `befa6c4` 将其替换为显式白名单常量 `RECEIVE_CONTENT_MIME_TYPES = { "image/*", "video/*", "audio/*", "application/*" }`，并在 [NativeGlueContractsTest.java](../../android/tests/ha/chi/neo/NativeGlueContractsTest.java) 中固化回归契约断言，永久拦截 `"*/*"` 重新混入。

### 模式 7：统一分享管线与 `brain` 产物安全边界（`Share.java` `sameInode` + `pathguard.mjs` + `ChatLightboxDialog.ShareDelegate` 解耦）

- **根因**：① Android 应用私有目录存在多用户绑定挂载别名，仅靠字符串前缀判断可能漏判别名路径，且工作区内的硬链接（`st_nlink > 1`）可以不改规范路径就指向凭据文件；② 聊天流中的 Antigravity `brain` 产物（如截图、Markdown 报告）需要支持用户只读分享，但绝不能波及 `.system_generated`、隐藏会话目录或放开写入/APK 安装；③ 图片灯箱位于 `ui/chat/core`，按模块依赖护栏禁止反向直接依赖根包 `ha.chi.neo.Share`。
- **落地方案**：
  - [Share.java](../../android/java/ha/chi/neo/Share.java) 的 `guard(ctx, f, allowBrain)` 建立四重纵深防线：① 规范路径下按不区分大小写的 `secret()` 拦截全套密钥/令牌/凭据；② `underDir` 同时比对规范路径前缀与 `Os.stat` 的 `(st_dev, st_ino)`，识别 Android 私有目录绑定挂载别名；③ 对私有目录内文件强制检查 `st_nlink > 1` 拦截硬链接逃逸；④ `isBrainArtifact` 与后端 [pathguard.mjs](../../gateway/gw/pathguard.mjs) 保持严格同口径——以 `sameInode` 对齐 `brain` 根目录，逐段 `NOFOLLOW_LINKS` 拒绝任意软链与目录、拒绝隐藏会话段及 `.system_generated`（仅允许 `.user_uploaded` 非叶段），且仅对 `shareable` 拷贝只读副本生效，绝不放行写入或安装。
  - [ChatLightboxDialog.java](../../android/java/ha/chi/neo/ui/chat/core/ChatLightboxDialog.java) 定义 `ShareDelegate` 接口由宿主注入统一分享管线，既消除重复实现又严守 `ui/chat/core` 零反向依赖根包的架构护栏；同时 `Share.send` 补齐 `ClipData`、`EXTRA_SUBJECT`、中文安全文件名清洗（`sanitizeShareName`）与文本 MIME 归一（`sendMime` 将冷门 `text/*` 归为 `text/plain` 兼容外部接收方），并由 [ShareFlowRegressionTest.java](../../android/tests/ha/chi/neo/ShareFlowRegressionTest.java) 锁定回归。

---

## 4. Lean 4.36.0 形式化验证四步工程闭环

在常规红队与单测已经几乎找不到明显 Bug 之后，最危险的缺陷往往潜伏在**多步状态交错、闰年/夏令时日历边界、文件系统软链+挂载别名组合、或满容驱逐与游标复合编码**中。为此我们为 8 个高危核心模块引入了 **Lean 4.36.0** 形式化验证套件（纯 `Init`、零 Mathlib、**15,254 行**、**391 条定理**、**0 `sorry`**、**243 条 `#print axioms` 审计**，完整 8 模型索引表见 [formal/README.md](../../formal/README.md)）。

### 4.1 四步工程闭环

1. **忠实 1-to-1 建模（零简化原代码缺陷）**：直接对照生产源码行号，用纯 Lean 4 `Init` 忠实刻画 Java `null`/`""` 区分、Node.js `TIMEOUT_MAX = 2^31 - 1` 32-bit 溢出、POSIX `lstat`/`stat`/`realpath`/`(st_dev, st_ino)` 绑定挂载与悬空软链，以及精确的 Hinnant 格里高利历与 `America/New_York` DST 时区模型。
2. **机器证明正向安全与活性不变量**：先证明现有生产代码中**确实成立**的防线（例如 `invalid_host_always_421`、`server_no_route_before_auth`、`ringInv_init`、`quota_bounds_preserved`、`api_denied_allowed_pairwise_disjoint`），界定防线的准确边界。
3. **机器构造反例定位真实隐藏 Bug**：在证明更强不变量失败的地方，顺着失败分支构造具体见证并让 Lean 内核证出 **68 条反例定理**，随后全部在真实 Node.js 网关或 Java 17 字节码上独立复现确认。
4. **修复版通用证明 + 自动化回归闭环**：对修复后的状态转移/策略模型证明 **72 条通用安全与活性定理**（对任意可达状态/文件系统/输入序列成立），并将真实复现场景沉淀进 `gateway/tests/lean4-*.test.mjs`（23 个测试用例，通过 `node scripts/test.mjs lean4` 运行）及 Android JVM 回归测试（[NativeBlockCodecTest.java](../../android/tests/ha/chi/neo/NativeBlockCodecTest.java)、[P2NativeChatAndDrawerTest.java](../../android/tests/ha/chi/neo/P2NativeChatAndDrawerTest.java)、`SurfaceRoutePolicyTest.java`（P4 已退役））。

### 4.2 8 大模型捕获的典型反例模式分类

| 缺陷类别 | 涉及形式化模型 | 捕获的典型机器反例（精选） | 工程根治模式 |
|---|---|---|---|
| **鉴权与协议方法混淆** | [AccessAuth.lean](../../formal/AccessAuth.lean) | `/api/app/*` 允许 `GET` 绕过请求体校验触发特权操作（`counterexample_1_devside_app_get_method_confusion`）；未鉴权非 API 请求篡改全局 `LAST_LANG`（`counterexample_3_unauth_non_api_mutates_last_lang`）；8000 容量 FIFO 满容驱逐致签名窗口内重放（`counterexample_4_production_cap_8000_replay`）；第 9 个同名 Cookie 遮蔽（`counterexample_5_cookie_shadowing_at_9th_match`） | 写操作严格限定 `POST` 并在错误方法返回 `405 + Allow`；仅在 `req.ccAuthed` 后更新 `LAST_LANG`；签名防重放采用未过期优先保留/拒收策略 |
| **文件系统软链与挂载别名逃逸** | [PathGuard.lean](../../formal/PathGuard.lean) | 软链工作区/运行时的真实物理父目录逃逸 `holdsPrivate` 保护（`counterexample_1a_holdsPrivate_misses_symlinked_workspace_parent`）；私有目录指向工作区软链与悬空软链越区（`counterexample_2_zoneOf_symlink_in_private_to_workspace`、`counterexample_3_zoneOf_dangling_symlink_to_private`）；`isBrainArtifact` 接受软链/硬链目录（`counterexample_4_isBrainArtifact_accepts_symlink_hardlink_dir_ghost`）、`isExportArtifact` 在 ENOENT 时 fail-open 及子挂载脑裂（`counterexample_5a_isExportArtifact_enoent_fail_open`、`counterexample_5b_isExportArtifact_submount_split_brain`） | 对真实物理路径与祖先链同步校验 `holdsPrivate`；逐段 `lstat`/`NOFOLLOW` 拒绝软链与硬链，所有异常与不存在路径一律 fail-closed |
| **事件总线背压、重放与命名空间冲突** | [BusReplay.lean](../../formal/BusReplay.lean) | `resume=true` 重放旧无作用域 `perm_mode` 覆写受限轮次（`counterexample_resume_perm_mode_time_travel`）；`!resume` 懒重放遇 `trimRunLogIfNeeded` `splice` 产生跳帧/重复/`data: undefined`（`counterexample_nonresume_generator_splice_corruption`）；`drain` 清零 `__qb` 致 2× 配额击穿（`counterexample_drain_zeroes_qb_bypass_2x_cap`）；**WebView 第 829 号与 Native 第 1 号 base-36 `cid` 冲突**（`counterexample_cid_base36_collision_829`）；>8 MiB 原生重放被 `LIVE_MAX` 误杀（`counterexample_native_replay_killed_by_live_max`） | `resume=true` 禁止重放无作用域全局 `perm_mode`；非续传重放改浅拷贝快照；Native 与 Web `cid` 命名空间彻底隔离；重放期统一采用 `REPLAY_MAX` 背压让步并计入在途字节 |
| **队列车道分裂、受限注入与修复竞态** | [QueueReconcile.lean](../../formal/QueueReconcile.lean) | `follow` 链拆车道破坏单会话互斥并绕过 `holdLane`（`ce1_follow_chain_lane_split_dual_runs_and_hold_bypass`）；普通非斜杠消息被注入受限 `sched/unattended` 轮次（`ce2_tryInject_allows_normal_msg_into_sched_run`）；`fixRun` 合并到修复前脏扫描（`ce3_reconcile_fixRun_coalesces_stale_scan`）；`phase` 阻断 `keepHead` 裁掉 `init`（`ce4_trimRunLog_destroys_init_after_phase`）；跨会话同 `idem` 静默吞消息（`ce7a_idem_cross_session_swallows_message`）；`runFlag` 反复翻转泄漏重试定时器（`ce9_runFlag_flips_leak_retry_timers`） | 在车道根绑定 `sessionId` 维持单会话互斥；无条件禁止向受限轮次注入任何消息；`fixRun` 与扫描互斥且强制读修复后磁盘；`trimRunLog` 按固定钉选集保留 `run_start`/`init`；`idem` 复合哈希纳入会话/项目/模式 |
| **日历、夏令时、32-bit 定时与调度状态机** | [Sched.lean](../../formal/Sched.lean) | 上一轮 `END_HOOKS` 吞掉已到点周期任务或误杀手动跑/改期中的 `once`（`counterexample_endHook_swallows_due_periodic_run`、`counterexample_endHook_kills_future_and_rescheduled_once`）；同任务未查活跃态致并发叠跑（`counterexample_tick_allows_concurrent_same_task_double_run`）；闰年+DST 回拨与 2 月 29 日 cron 返回 `null`、DST 重复小时双触发（`counterexample_cron_null_on_leap_year_dst_fallback`、`counterexample_cron_null_on_leap_day_feb29`、`counterexample_cron_double_fires_on_dst_fallback`）；漏报持久化重试取消系统闹钟、`>24.85` 天 32-bit `setTimeout` 溢出、NTP 回拨重排拉回今天、接收 `2026-99-99` 伪日期 | 收尾钩子仅推进早于当前轮次锚点的计划；发火前强判同任务互斥；扩大 cron 预算并按本地时刻去重；`pushNext` 合并持久化重试并分段定时防 32-bit 溢出；重排基准取 `max(now, lastFiredAt)` 并做真实格里高利历日期校验 |
| **多页滑窗守恒与复合游标语义** | [PageWindowReducer.lean](../../formal/PageWindowReducer.lean) | 非连续续页强行拼接并两步抹除 `droppedFromBottom` 缺口信号（`counterexample_1a_noncontiguous_append_splices_and_clobbers_cursor`、`counterexample_1b_two_step_silent_gap_erasure`）；复合游标 `4096:120` 续页错标 `4096:0` 致顶裁丢块（`counterexample_2_compound_cursor_append_mislabels_slice`）；`refreshTailPage` 断层泄漏 `live:*` 僵尸块破坏切片计数守恒（`counterexample_3_refreshTailPage_gap_leaks_live_and_breaks_conservation`） | 非连续续页严格 noop 不改游标；按字节偏移+跳过前缀精确推导切片游标；断层路径统一剥离僵尸 `live:*` 块、重算切片并递增 `blocksSeq` |
| **跨端作用域状态机与隔离容器解析器** | [PermModeScopeTracker.lean](../../formal/PermModeScopeTracker.lean)、`SurfacePolicies.lean`（P4 已退役） | 本地切全局期间旧快照误清同步压制（`counterexample_stale_snapshot_corrupts_pending_sync`）、`fullReset` 残留 `runIdToSid`（`counterexample_hello_full_reset_retains_runIdToSid`）；`resolveWebAsset("//index.html")` 双斜杠绕过（`counterexample_1_resolveWebAsset_double_slash_bypass`）、WHATWG 忽略 Tab 致 `.\t.` 穿越（`counterexample_2_tab_whatwg_traversal_bypass`）、`detectFontMimeFromHeader` 短数组越界与 `mimeForPath` `#fragment` 伪造（`counterexample_3_detectFontMime_short_buffer_oob`、`counterexample_6_mimeForPath_fragment_spoof_and_stripQuery_null`） | 作用域追踪器在收到权威快照前忽略旧基线快照并全清表；隔离 Surface 策略作为后续纵深加固的机器校验蓝图（拒绝双斜杠、控制字符/Tab、片段伪造并做全长边界检查） |

---

## 延伸阅读

- [Lean 4.36.0 形式化验证套件索引与运行指南](../../formal/README.md)
- [项目安全策略与信任边界](../../SECURITY.md)
- [Android 120/144Hz 原生性能工程与调优实录](./performance-engineering.md)
- [HachiNeo 原生架构与混合边界总览](./native-architecture.md)
