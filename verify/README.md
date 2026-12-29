# Verification Assets Freshness & Triage Index (`verify/`)

本目录保存 HachiNeo 五轨验证资产（PBT、Fuzz、Differential、TLA+、Z3），与 [formal/README.md](../formal/README.md) 的 Lean 4.36.0 形式化规格基线协同工作。**每项资产均明确标注规格基线、保鲜期等级、CI 触发边界与三类结果口径**：绝不把历史反例或缺失工具伪装成「通过」，也不因规格演进而误删有溯源价值的历史验证资产。

---

## 1. 三类结果口径（全轨统一，严禁混同）

| 结果类别 | 典型退出码 | 含义 | 正确处置 |
|---|---:|---|---|
| **① 工具失败 / 工具缺失（Tool Failure / Unavailable）** | `2`（或独立审计任务提示缺失工具） | 缺少外部重型工具（`z3`、`tla2tools.jar`、`lean` 版本不匹配）、脚本语法/导入错误、非断言崩溃 | 定位环境/工具链故障；**严禁伪装成通过**，且缺失可选外部工具**不得阻塞主 APK 发布流**（`apk.yml`） |
| **② 已知历史反例 / 规格基线漂移（Known Historical Counterexample / Baseline Drift）** | `0`（标注 `HISTORICAL_POC_BLOCKED`、`HIST_VIOLATED` 或 `BASELINE_DRIFT`） | 针对 **v0.2.16 修复前模型** 的既有漏洞见证，或生产代码在 v0.2.16 之后合法演进导致的已知基线差异 | **保留原路径与生产反例映射**作为可复现审计档案；真实生产防御由对应的现役 CI 回归测试与 PBT 持续守卫 |
| **③ 新分叉 / 回归（New Divergence / Regression）** | `1`（`UNEXPECTED_POC_PASS`、`MODEL_COUNT_DRIFT`、`UNEXPECTED_PASS/FAIL`、`NEW_DIVERGENCE`、`STATUS: FOUND`、Fuzz crash） | 现役生产代码退回已修复漏洞、出现超出已知基线的新分叉、PBT 违例或解析器/C 垫片崩溃 | **立即拦截并排查**，定位生产回归或模型/基线漂移根因，禁止通过放宽断言或改脚本静默吞掉 |

---

## 2. 全轨资产保鲜期与 CI 分层矩阵

| 轨道目录 | 定位与规格基线 | 保鲜期等级 | 所需工具 | 复现入口 | CI 触发策略 | 现役实现回归映射 |
|---|---|---|---|---|---|---|
| `verify/pbt/` | 零模型鸿沟随机状态机属性测试（7 套件：Java 3 套件 + Node 4 套件，直连现行 JS/Java 生产代码） | **现役（Live）** | JDK 17 + `android.jar` + Node 22 | `sh verify/pbt/run.sh --strict` | `apk.yml` 每次 PR/push 必跑 + `verify.yml` 路径/周跑 | [Verify5TrackFixesTest.java](../android/tests/ha/chi/neo/Verify5TrackFixesTest.java)、[verify-5track-fixes.test.mjs](../gateway/tests/verify-5track-fixes.test.mjs) |
| `verify/fuzz/` | C 垫片 libFuzzer+ASan+UBSan（5 靶 + 边界探针）+ Java/Node 解析器模糊测试 | **现役（Live）** | `clang` + JDK 17 + Node 22 | `FUZZ_C_RUNS=5000 FUZZ_JAVA_ITERS=2000 sh verify/fuzz/run.sh` | 仅在独立 [verify.yml](../.github/workflows/verify.yml) 按路径（`android/native/**`、`gateway/guard/**`、`ui/model/**`、`verify/fuzz/**`）及每周定时触发，**不混入主 APK 发布** | [verify-5track-fixes.test.mjs](../gateway/tests/verify-5track-fixes.test.mjs)、[Verify5TrackFixesTest.java](../android/tests/ha/chi/neo/Verify5TrackFixesTest.java) |
| `verify/diff/` | 4 对 Lean 4.36.0 可执行 Oracle vs 生产代码差分（基线 `v0.2.16`：`BusReplay` 对齐，另 3 对记入 `BASELINE_DRIFT`） | **半封存基线（Baseline v0.2.16）** | Lean 4.36.0 + JDK 17 + Node + Python 3 | `bash verify/diff/run.sh --strict` | 仅在独立 [verify.yml](../.github/workflows/verify.yml) 条件审计（缺匹配版本 `lean` 时显式标注 `TOOL_UNAVAILABLE`，不阻塞主发布）；本地有 Lean 4.36.0 时全量实跑 | [lean4-p0p1-security-bus.test.mjs](../gateway/tests/lean4-p0p1-security-bus.test.mjs)、[NativeBlockCodecTest.java](../android/tests/ha/chi/neo/NativeBlockCodecTest.java)、[P2NativeChatAndDrawerTest.java](../android/tests/ha/chi/neo/P2NativeChatAndDrawerTest.java) |
| [verify/tla/](./tla/README.md) | 3 套 `v0.2.16` 历史并发协议 TLA+ 模型 / 13 份 `.cfg`（2 `PASS` + 11 `EXPECTED_VIOLATED`，纳入 `run.sh`）+ 1 套 Codex 分片池独立模型 `CodexPoolRace.tla`（2 份 `.cfg`） | **历史反例档案（Historical v0.2.16）+ Codex 独立规格** | JDK 17 + 仓外 `tla2tools.jar` | `bash verify/tla/run.sh --quick --strict` | 不入主 APK 发布流；独立 [verify.yml](../.github/workflows/verify.yml) 仅在 runner 显式提供 `tla2tools.jar` 时执行，否则标注 `TOOL_UNAVAILABLE` | [verify-5track-fixes.test.mjs](../gateway/tests/verify-5track-fixes.test.mjs)、[lean4-p0p1-queue-reconcile.test.mjs](../gateway/tests/lean4-p0p1-queue-reconcile.test.mjs)、[Stab2LHostTest.java](../android/tests/ha/chi/neo/Stab2LHostTest.java)、[GatewaySquattedTest.java](../android/tests/ha/chi/neo/GatewaySquattedTest.java) |
| [verify/z3/](./z3/README.md) | 4 份 SMT-LIB2 安全策略模型 + 4 份 `v0.2.16` 修复前真实代码 PoC 验证脚本 | **历史反例档案（Historical v0.2.16）** | `z3` + Node 22 | `bash verify/z3/run.sh --strict` | 不入主 APK 发布流；独立 [verify.yml](../.github/workflows/verify.yml) 仅在 runner 安装 `z3` 时执行，否则标注 `TOOL_UNAVAILABLE` | [verify-5track-fixes.test.mjs](../gateway/tests/verify-5track-fixes.test.mjs)、[lean4-p0p1-security-bus.test.mjs](../gateway/tests/lean4-p0p1-security-bus.test.mjs)、[lean4-p2-fixes.test.mjs](../gateway/tests/lean4-p2-fixes.test.mjs) |
| [formal/](../formal/README.md) | 9 份纯 `Init` Lean 4.36.0 模型（396 公开 + 25 私有定理，0 `sorry`；早期 7 份封存于 `v0.2.16` 基线 + 2 份新增 Peer Bridge / Native Dialogs 核心），工具链由 [formal/lean-toolchain](../formal/lean-toolchain) 锁定 | **封存规格基线（Baseline v0.2.16）+ 2 套新核心** | Lean 4.36.0 | `sh formal/verify.sh` | 仅在独立 [verify.yml](../.github/workflows/verify.yml) 按路径/周期审计（缺 Lean 4.36.0 显式报 `TOOL_UNAVAILABLE`），与 `apk.yml` 解耦 | `node scripts/test.mjs lean4 verify-5track` + `sh scripts/java-tests.sh` |

---

## 3. 维护与留存红线

1. **保留原路径与反例溯源**：`verify/z3/` 与 `verify/tla/` 记录了生产安全与并发缺陷的机器构造见证，属于工程审计档案，**禁止因基线老化而删除**。
2. **禁止假绿掩盖**：`verify/diff/` 在生产演进后允许基线漂移（`BASELINE_DRIFT`），但任何新增分叉（`NEW_DIVERGENCE`）或 `--strict-all` 下漂移必须返回退出码 `1`；`verify/z3/` 与 `verify/tla/` 禁止把历史 `EXPECTED_VIOLATED` / `HISTORICAL_POC_BLOCKED` 篡改为普通 `PASS`。
3. **主发布流解耦**：`.github/workflows/apk.yml` 只运行零外部工具链脆性的现役门禁（静态 lint、网关单测、Java 双档单测与 `verify/pbt/run.sh --strict`），并通过 `paths-ignore` 跳过仅改 `formal/**`、`verify/{z3,tla,diff,fuzz}/**` 的冗余 APK 构建；重型/按路径/周期验证统一归口到独立的 [.github/workflows/verify.yml](../.github/workflows/verify.yml)。
