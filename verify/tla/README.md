# TLA+ Protocol Concurrency & Recovery Models (`verify/tla/`)

> **历史标志与保鲜期（Freshness Metadata）**
> - **规格基线版本**：`v0.2.16`（修复前并发协议与崩溃恢复模型快照，3 项 `PASS` + 12 项 `EXPECTED_VIOLATED`）
> - **资产状态**：**历史反例档案（Historical Pre-Fix Baseline）**（保留全部 3 份 `.tla` 与 15 份 `.cfg` 原路径及反例映射，禁止因老化误删，也禁止把 12 项历史违例伪装成「全部通过」）
> - **外部工具依赖**：JDK 17 + 仓外 `tla2tools.jar`（默认 `$HOME/.local/share/tla/tla2tools.jar`，可用 `TLA_JAR` 覆盖）
> - **CI 边界**：**不混入主 APK 发布流**（`apk.yml`）；由独立 [verify.yml](../../.github/workflows/verify.yml) 在 runner 显式具备 `tla2tools.jar` 时按路径/周期执行，否则报告 `TOOL_UNAVAILABLE`。现役生产修复由 Node/Java CI 回归套件与 PBT 持续守卫。

---

## 1. 复现命令与三类结果口径

```sh
# 快速核验 14 项配置（跳过约 2 分钟的 1.6M 状态活性检查 AcpPoolRace_NoBusyDeadlock），严格核对是否偏离 v0.2.16 预期表
bash verify/tla/run.sh --quick --strict

# 全量 15 项配置（含活性检查）
bash verify/tla/run.sh --strict

# 按子串定向筛选单个规格或配置
bash verify/tla/run.sh --strict GatewayHandoff

# 仅用于评估“修复后模型是否全部无违例”（注意：在当前 v0.2.16 修复前基线上必定 exit 1）
bash verify/tla/run.sh --strict-pass
```

### 三类结果严格分列（对应 [run.sh](./run.sh)）

| 类别 | `run.sh` 状态标记 | 退出码 | 解释 |
|---|---|---:|---|
| **工具失败** | `TOOL_ERROR` / 找不到 `tla2tools.jar` / 筛选命中 0 项 | `2` | 缺少 `tla2tools.jar`、TLC 语法/配置报错或 JVM 异常，**不与模型违例混为一谈** |
| **已知历史反例** | `HIST_VIOLATED`（原始 `VIOLATED` 且预期为 `EXPECTED_VIOLATED`）与 `MATCH_PASS`（原始 `PASS` 且预期为 `PASS`） | `0`（默认与 `--strict`） | 精准复现 `v0.2.16` 修复前并发缺陷的状态轨迹（12 项预期违例 + 3 项预期通过）；**严禁把 `HIST_VIOLATED` 改写为 `PASS`** |
| **新分叉 / 回归** | `UNEXPECTED_PASS`（预期违例的基线模型意外通过）或 `UNEXPECTED_FAIL`（预期通过的不变量意外违例） | `1`（`--strict`） | 模型或配置相对 `v0.2.16` 预期表发生未登记漂移 |

---

## 2. 全部 15 项配置预期与生产反例映射总表

### 2.1 [AcpPoolRace.tla](./AcpPoolRace.tla)（ACP 进程池、idleBurst、取消与权限切换竞态）

映射生产模块：[acp-pool.mjs](../../gateway/gw/acp-pool.mjs)、[acp-idle.mjs](../../gateway/gw/acp-idle.mjs)、[acp.mjs](../../gateway/gw/acp.mjs)、[acp-client.mjs](../../gateway/gw/acp-client.mjs)、[queue.mjs](../../gateway/gw/queue.mjs)、[run.mjs](../../gateway/gw/run.mjs)、[login.mjs](../../gateway/gw/login.mjs)、[sessionops.mjs](../../gateway/gw/sessionops.mjs)。

| 配置文件 | `v0.2.16` 预期 | `--quick` | 对应历史反例 / 性质 | 现役生产回归测试 |
|---|---|:---:|---|---|
| [AcpPoolRace_NoDualPrompt.cfg](./AcpPoolRace_NoDualPrompt.cfg) | `EXPECTED_VIOLATED` | 是 | 同会话前台回合与空闲归池/二次借池重叠发送双 prompt | [verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs)、[hachineo-acp.test.mjs](../../gateway/tests/hachineo-acp.test.mjs) |
| [AcpPoolRace_NoPermEscalation.cfg](./AcpPoolRace_NoPermEscalation.cfg) | `EXPECTED_VIOLATED` | 是 | `poolKey` / `safeMode` 切换期间受限回合权限越级 | [verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs)、[pure-agy-acp-invariants.test.mjs](../../gateway/tests/pure-agy-acp-invariants.test.mjs) |
| [AcpPoolRace_NoUseAfterClose.cfg](./AcpPoolRace_NoUseAfterClose.cfg) | `EXPECTED_VIOLATED` | 是 | 注销/驱逐/关停后仍对已关闭客户端继续派发或回调 | [verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs)、[r2-r3-r5-runtime.test.mjs](../../gateway/tests/r2-r3-r5-runtime.test.mjs) |
| [AcpPoolRace_NoBusyDeadlock.cfg](./AcpPoolRace_NoBusyDeadlock.cfg) | `PASS` | 否（`-lncheck final` ~2m） | 繁忙槽位最终可释放无死锁活性性质 | `verify/pbt/` + `node scripts/test.mjs acp queue` |

### 2.2 [CrashRecovery.tla](./CrashRecovery.tla)（双文件 `RUN_MARK`/`INTR_FILE` 与调度器崩溃恢复）

映射生产模块：[queue.mjs](../../gateway/gw/queue.mjs)、[sched.mjs](../../gateway/gw/sched.mjs)、[run.mjs](../../gateway/gw/run.mjs)、[server.mjs](../../gateway/server.mjs)。

| 配置文件 | `v0.2.16` 预期 | `--quick` | 对应历史反例 / 性质 | 现役生产回归测试 |
|---|---|:---:|---|---|
| [CrashRecovery_NoMessageLoss.cfg](./CrashRecovery_NoMessageLoss.cfg) | `EXPECTED_VIOLATED` | 是 | SIGKILL + 原子写失败交错下的用户消息丢失反例 | [queue-storage-recovery.test.mjs](../../gateway/tests/queue-storage-recovery.test.mjs)、[lean4-p0p1-queue-reconcile.test.mjs](../../gateway/tests/lean4-p0p1-queue-reconcile.test.mjs) |
| [CrashRecovery_NoMessageLossDurable.cfg](./CrashRecovery_NoMessageLossDurable.cfg) | `EXPECTED_VIOLATED` | 是 | 持久交接窗口内崩溃导致消息/卡片失同步 | [queue-storage-recovery.test.mjs](../../gateway/tests/queue-storage-recovery.test.mjs)、[verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs) |
| [CrashRecovery_NoResurrectedDismissal.cfg](./CrashRecovery_NoResurrectedDismissal.cfg) | `PASS` | 是 | 已 dismiss 的中断卡片在重启恢复后不得复活 | [queue-storage-recovery.test.mjs](../../gateway/tests/queue-storage-recovery.test.mjs) |
| [CrashRecovery_NoAutoDoubleSched.cfg](./CrashRecovery_NoAutoDoubleSched.cfg) | `PASS` | 是 | 自动调度恢复不出现同 occurrence 重复入队 | [lean4-p0p1-sched.test.mjs](../../gateway/tests/lean4-p0p1-sched.test.mjs) |
| [CrashRecovery_NoReplayAfterDone.cfg](./CrashRecovery_NoReplayAfterDone.cfg) | `EXPECTED_VIOLATED` | 是 | 已完成回合在异常重启后被重复回放 | [queue-storage-recovery.test.mjs](../../gateway/tests/queue-storage-recovery.test.mjs) |
| [CrashRecovery_NoDoubleSched.cfg](./CrashRecovery_NoDoubleSched.cfg) | `EXPECTED_VIOLATED` | 是 | 手动/重试/崩溃交错下的同调度任务双发反例 | [lean4-p0p1-sched.test.mjs](../../gateway/tests/lean4-p0p1-sched.test.mjs)、[verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs) |

### 2.3 [GatewayHandoff.tla](./GatewayHandoff.tla)（新旧网关热重启端口争夺与 Android `GatewayService` 交接）

映射生产模块：[server.mjs](../../gateway/server.mjs)、[runs.mjs](../../gateway/gw/runs.mjs)、[sched.mjs](../../gateway/gw/sched.mjs)、[queue.mjs](../../gateway/gw/queue.mjs)、[claude.mjs](../../gateway/gw/claude.mjs)、[GatewayService.java](../../android/java/ha/chi/neo/GatewayService.java)、[Updater.java](../../android/java/ha/chi/neo/Updater.java)。

| 配置文件 | `v0.2.16` 预期 | `--quick` | 对应历史反例 / 性质 | 现役生产回归测试 |
|---|---|:---:|---|---|
| [GatewayHandoff_NoRunMarkCorruption.cfg](./GatewayHandoff_NoRunMarkCorruption.cfg) | `EXPECTED_VIOLATED` | 是 | 新旧网关并发导入顶层写 `.run-active` / `RUN_MARK` 破坏现役标记 | [verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs) |
| [GatewayHandoff_NoPrematureServiceStop.cfg](./GatewayHandoff_NoPrematureServiceStop.cfg) | `EXPECTED_VIOLATED` | 是 | 交接窗口内 `GatewayService` 误判空闲提前停服 | [Stab2LHostTest.java](../../android/tests/ha/chi/neo/Stab2LHostTest.java) |
| [GatewayHandoff_NoLiveOrphanMisreap.cfg](./GatewayHandoff_NoLiveOrphanMisreap.cfg) | `EXPECTED_VIOLATED` | 是 | `reapOrphans` 误杀存活对端网关的子进程 | [verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs) |
| [GatewayHandoff_NoOwnChildOrphanMisreap.cfg](./GatewayHandoff_NoOwnChildOrphanMisreap.cfg) | `EXPECTED_VIOLATED` | 是 | 延迟孤儿清扫误伤本进程自身活跃子进程 | [verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs) |
| [GatewayHandoff_NoSquattedPidReuse.cfg](./GatewayHandoff_NoSquattedPidReuse.cfg) | `EXPECTED_VIOLATED` | 是 | PID 复用导致 `squatted()` / 信号误杀非目标进程 | [GatewaySquattedTest.java](../../android/tests/ha/chi/neo/GatewaySquattedTest.java)、[verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs) |

---

## 3. 查阅与演进约定

- TLC 状态临时目录与日志写入 `${TLA_METADIR:-$HOME/.cache/hachineo-verify/tla}`，不会污染仓库工作树。
- 若未来新增修复后 TLA+ 规格，请以新文件名或独立配置登记预期 `PASS`，切勿覆盖上述 15 份 `v0.2.16` 历史反例配置。
