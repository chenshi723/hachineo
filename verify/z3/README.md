# Track 5 — Z3 SMT Policy Models & Historical Pre-Fix PoCs (`verify/z3/`)

> **历史标志与保鲜期（Freshness Metadata）**
> - **规格基线版本**：`v0.2.16`（修复前策略模型与真实代码 PoC 见证快照）
> - **资产状态**：**历史反例档案 + 已修复生产代码防回退核验**（保留全部原路径与反例映射，禁止因老化误删，也禁止把 `HISTORICAL_POC_BLOCKED` 伪装成普通 PoC 通过）
> - **现役 CI 强回归替身**：每次 PR 必跑的 [verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs)、[lean4-p0p1-security-bus.test.mjs](../../gateway/tests/lean4-p0p1-security-bus.test.mjs) 与 [lean4-p2-fixes.test.mjs](../../gateway/tests/lean4-p2-fixes.test.mjs)
> - **CI 边界**：因依赖外部 `z3` 二进制，**不混入主 APK 发布流**（`apk.yml`）；由独立 [verify.yml](../../.github/workflows/verify.yml) 在 runner 具备 `z3` 时按路径/周期审计，缺工具时显式报告 `TOOL_UNAVAILABLE`。

---

## 1. 复现命令与退出码契约

```sh
# 报告模式：校验 4 份 SMT2 精确 sat/unsat 计数 + 分类报告 4 份历史 PoC 在现役代码上的阻断状态
bash verify/z3/run.sh

# 严格模式：除 SMT2 计数零漂移外，若任意历史修复前 PoC 意外在现役代码上“成功复现漏洞”（exit 0），立即以 exit 1 报警
bash verify/z3/run.sh --strict
```

### 三类结果严格分列（对应 [run.sh](./run.sh)）

| 类别 | `run.sh` 状态标记 | 退出码 | 解释 |
|---|---|---:|---|
| **工具失败** | `TOOL_ERROR(rc=...)` / 缺少 `z3` 或 `node` | `2` | 缺少 `z3`、SMT 语法报错、Node 运行时/模块导入异常（非 `AssertionError`） |
| **已知历史反例** | Phase 1 `MATCH_PASS`（精确复现基线 `sat`/`unsat` 数）+ Phase 2 `HISTORICAL_POC_BLOCKED` | `0` | 4 份 `verify_*.mjs` 断言的是 **v0.2.16 修复前漏洞成立**；在已修复的现役生产代码上触发 `AssertionError` 表明漏洞保持被阻断，**绝非脚本损坏，也绝不伪装成漏洞 PoC 通过** |
| **新分叉 / 回归** | `MODEL_COUNT_DRIFT`（SMT2 `sat`/`unsat`/`unknown` 漂移）或 `UNEXPECTED_POC_PASS`（历史漏洞 PoC 在现役代码上 `rc=0` 再次打穿） | `1` | 真实安全回归或模型漂移；`--strict` 下必以 `exit 1` 失败 |

---

## 2. 预期结果与生产反例映射总表

### Phase 1：SMT-LIB2 形式化策略模型（4 份，基线 `v0.2.16`）

| 模型文件 | 预期 `sat` | 预期 `unsat` | 预期 `unknown` | 核心查询与历史反例范围 | 对应生产源码 |
|---|---:|---:|---:|---|---|
| [01_cc_guard.smt2](./01_cc_guard.smt2) | `12` | `1` | `0` | `Q1/Q1B` 敏感路径规范化（`cache_key` / `agy_creds`）、`Q2` prompt 路径、`Q3A/Q3B` 引号与反斜杠规范化、`Q4/Q5` 通配符与花括号变量、`Q6A/Q6B` CLI flag/subcommand、`Q7` 控制端点点段、`Q8A/Q8B` `.env`/`.pem` 边界、`Q9` 设备工具覆盖 `unsat` | [cc-guard.mjs](../../gateway/guard/cc-guard.mjs) |
| [02_cc_seal.smt2](./02_cc_seal.smt2) | `4` | `1` | `0` | `Q1` `CCAPP_TEST=1` 绕过、`Q2` 封签与部署态 fail-open、`Q3` 缺二进制 fail-open、`Q4` `current` 软链逃逸 HOME、`Q5` 加固不变量 `unsat` | [cc-seal.mjs](../../gateway/guard/cc-seal.mjs)、[claudeseal.mjs](../../gateway/gw/claudeseal.mjs) |
| [03_access_devside.smt2](./03_access_devside.smt2) | `5` | `5` | `0` | `Q1..Q5` 未鉴权/跨源/`LAST_LANG`/方法矩阵/签名窗 `unsat`；`Q6` 缺失 `Sec-Fetch-Site` 同回环 Cookie、`Q7` 第 9 个同名 Cookie 遮蔽、`Q8` `SIG_SEEN` FIFO 驱逐重放、`Q9A` manifest base 查询/片段劫持、`Q10` 协议相对 URL `//host` 来源混淆 | [access.mjs](../../gateway/gw/access.mjs)、[devside.mjs](../../gateway/gw/devside.mjs)、[server.mjs](../../gateway/server.mjs) |
| [05_pathguard.smt2](./05_pathguard.smt2) | `5` | `1` | `0` | `Q1` `sym/..` 词法与内核顺序差异、`Q2` 悬空软链分区混淆、`Q3` 受保护根大小写缺口（`/storage`）、`Q4` `pathBlocked`/`hardBlocked` 归一化差异、`Q5` artifact 软链/硬链/ENOENT 缺口、`Q6` 规范私有路径别名 `unsat` | [pathguard.mjs](../../gateway/gw/pathguard.mjs)、[files.mjs](../../gateway/gw/files.mjs) |

### Phase 2：历史修复前真实代码 PoC 复现脚本（4 份，现役代码预期 `HISTORICAL_POC_BLOCKED`）

| PoC 脚本 | 目标生产模块 | 现役代码预期状态 | 若意外 `rc=0` 意味着什么 | 对应现役 CI 强回归测试 |
|---|---|---|---|---|
| [verify_cc_guard.mjs](./verify_cc_guard.mjs) | [cc-guard.mjs](../../gateway/guard/cc-guard.mjs) | `HISTORICAL_POC_BLOCKED`（`AssertionError`） | `cc-guard` 路径/命令拦截防线出现回归 | [verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs) |
| [verify_cc_seal.mjs](./verify_cc_seal.mjs) | [cc-seal.mjs](../../gateway/guard/cc-seal.mjs)、[claudeseal.mjs](../../gateway/gw/claudeseal.mjs) | `HISTORICAL_POC_BLOCKED`（`AssertionError`） | `CCAPP_TEST` 绕过或 fail-open 封签回归 | [verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs) |
| [verify_access_devside.mjs](./verify_access_devside.mjs) | [access.mjs](../../gateway/gw/access.mjs)、[devside.mjs](../../gateway/gw/devside.mjs)、[server.mjs](../../gateway/server.mjs) | `HISTORICAL_POC_BLOCKED`（`AssertionError`） | Cookie 遮蔽 / CSRF / 重放 / manifest base / `//host` 鉴权回归 | [verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs)、[lean4-p0p1-security-bus.test.mjs](../../gateway/tests/lean4-p0p1-security-bus.test.mjs)、[lean4-p2-fixes.test.mjs](../../gateway/tests/lean4-p2-fixes.test.mjs) |
| [verify_pathguard.mjs](./verify_pathguard.mjs) | [pathguard.mjs](../../gateway/gw/pathguard.mjs)、[files.mjs](../../gateway/gw/files.mjs) | `HISTORICAL_POC_BLOCKED`（`AssertionError`） | `sym/..`、悬空软链、大小写或 artifact 隔离防线回归 | [verify-5track-fixes.test.mjs](../../gateway/tests/verify-5track-fixes.test.mjs)、[lean4-p0p1-security-bus.test.mjs](../../gateway/tests/lean4-p0p1-security-bus.test.mjs) |

---

## 3. 查阅与演进约定

- 单个 SMT2 文件可直接用 `z3 verify/z3/01_cc_guard.smt2` 独立求解；日志写入 `${VERIFY_SCRATCH:-$HOME/.cache/hachineo-verify/z3}/logs`，不污染仓内目录。
- 本目录全部 4 组模型与 PoC 对应 `v0.2.16` 审计批次，**不要求随每次日常业务提交改写**；若需针对新安全边界补充 Z3 核验，请以新编号文件（如 `06_*.smt2`）追加并在本索引与 [run.sh](./run.sh) 登记预期计数。
