# 分域兼容与退役冻结清单（Compatibility & Retirement Ledger · Q2=A）

> **治理决议（Q2=A）**：旧客户端与历史数据兼容窗口为 **自首次正式公告起至少保留 2 个稳定版（`>= N+2`）**，到期后再按逐项退出证据单独评审退役。
> - **未公告不计时**：任何 `unannounced` 条目均不开始倒计时。
> - **缺一留用**：若缺少 **负责人（owner）、替代路径、公告状态与到期稳定版、回滚/兼容校验样本** 中任一项，或存在「仓外消费者不明 / 旧数据无无损迁移 / 确认链缺替代」，一律默认续留。
> - **严禁批删**：本清单只负责冻结兼容台账与离线回归校验（配套机器校验见 [compat-retirement-ledger.json](compat-retirement-ledger.json) 与 [compat-retirement-ledger.test.mjs](../gateway/tests/compat-retirement-ledger.test.mjs)），**不构成自动删除许可**。

---

## 一、现役兼容保留项冻结总表

| ID | 类别 | 所属域 | 代码位置 | 负责人（Owner） | 替代路径 | 公告状态与到期稳定版（Q2=A） | 回滚 / 兼容校验样本 | 当前决定 |
|---|---|---|---|---|---|---|---|---|
| `compat-02-usage-meter` | `usage_meter` | Gateway Usage & Billing | [usage.mjs](../gateway/gw/usage.mjs)（`usageMeter`）、[usage-meter.test.mjs](../gateway/tests/usage-meter.test.mjs) | `gateway-usage-maintainers` | [usage-ledger.mjs](../gateway/gw/usage-ledger.mjs)（`usageAdd` 单写账本）+ [agy-usage.mjs](../gateway/gw/agy-usage.mjs) + [providers.mjs](../gateway/gw/providers.mjs)（`noteTokenDelta`） | 未公告（`unannounced`，不计时）；迁完中断/增量/子代理/去重用例且公告后 `>= N+2` 稳定版 | [usage-meter.test.mjs](../gateway/tests/usage-meter.test.mjs)、[compat-retirement-ledger.test.mjs](../gateway/tests/compat-retirement-ledger.test.mjs)（合成流回读） | **禁止自动删除**（`no_auto_delete`） |
| `compat-04b-usage-csv` | `plugin_install_and_csv` | Gateway Usage & Android Pages | [usage.mjs](../gateway/gw/usage.mjs)（`POST /api/usage/csv` 动态 `op === "csv"`）、[UsagePageView.java](../android/java/ha/chi/neo/ui/pages/UsagePageView.java) | `gateway-usage-maintainers` | Android 端 [UsagePageView.java](../android/java/ha/chi/neo/ui/pages/UsagePageView.java) 客户端本地生成与导出 CSV；网关保留 `card` 与原子写入 | 未公告（`unannounced`，不计时）；动态 `op` 消费者待核，公告后 `>= N+2` 稳定版 | [compat-retirement-ledger.test.mjs](../gateway/tests/compat-retirement-ledger.test.mjs)（隔离 `POST /api/usage/csv` 写入与 BOM 回读） | **待公告**（`pending_notice`，禁止自动删除） |
| `compat-05a-host-d08-edge-insets` | `host_d07_d16` | Android Host | [MainActivity.java](../android/java/ha/chi/neo/MainActivity.java)（`computeEdgeInsets`） | `android-host-maintainers` | R-92 已移除旧 `hasWeb`/`imeB` 网页第五槽；现役四边与 API 28–29 `DisplayCutout` 特例为唯一实现 | 未公告（`unannounced`）；面向 `minSdk 26` / API 28–29 长期留用 | [Wave5AndroidTest.java](../android/tests/ha/chi/neo/Wave5AndroidTest.java) | **留用**（`retain`） |
| `compat-08b-droidhand-tree-api` | `tree_api` | DroidHand Subtree | [droidhand.py](../tools/droidhand/droidhand.py)（`uia_tree`）、[tree.py](../tools/droidhand/droidhand_lib/tree.py)（`uia_tree`/`cmd_tree`）、[PROTOCOL-V3.md](../tools/droidhand/PROTOCOL-V3.md)（`GET /screen/tree`） | `droidhand-maintainers` | 常规无障碍紧凑树 `GET /screen/tree`（`TreeCapture` + `TreeWalker.walkCompact`）；`uia_tree` 为主屏 `<5` 或 0 节点页面显式 `--fallback-uia` 兜底 | 未公告（`unannounced`）；0 节点主屏场景无等价替代，按 Q2=A 长期留用 | [test_vscreen_state.py](../tools/droidhand/tests/test_vscreen_state.py)、[protocol-v3.json](../tools/droidhand/tests/contracts/protocol-v3.json) | **留用**（`retain`） |
| `compat-09-droidhand-legacy-entrypoints` | `droidhand_legacy` | DroidHand Subtree | [app_memory.py](../tools/droidhand/app_memory.py)（`save_memory`）、[droidhand.py](../tools/droidhand/droidhand.py)（兼容根门面与再导出）、[queries.py](../tools/droidhand/droidhand_lib/queries.py)（`not_found` 轮询回退）、[actions.py](../tools/droidhand/droidhand_lib/actions.py)（`blind_input` 旧端回退）、[BridgeRoutes.java](../tools/droidhand/app/src/main/java/com/local/droidhand/BridgeRoutes.java) / [CoreProtocol.java](../tools/droidhand/app/src/main/java/com/local/droidhand/CoreProtocol.java)（`/ime/status`、`/ime/restore`） | `droidhand-maintainers` | `app_memory.py` 原子合并接口（`merge_and_save`）、Protocol v3 `/screen/wait` 与 `/screen/blind_input`、MCP 四工具；版本分轨见 [droidhand-mirror.json](../scripts/droidhand-mirror.json)（APK `1.3.3/11` · 服务 `1.3.3` · 协议 `v3`） | 未公告（`unannounced`，不计时）；仓外独立脚本与旧版辅助 APK 消费者不明，须先公告版本支持矩阵且满 `>= N+2` 稳定版 | [protocol-v3.json](../tools/droidhand/tests/contracts/protocol-v3.json)、[test_protocol_v3.py](../tools/droidhand/tests/test_protocol_v3.py)、[test_vscreen_state.py](../tools/droidhand/tests/test_vscreen_state.py)、[droidhand-mirror.json](../scripts/droidhand-mirror.json) | **禁止自动删除**（`no_auto_delete`） |

---

## 二、关联路由非直调保留项（FINAL-ROADMAP §2.1 对照）

除上表 9 类外，以下 3 条网关路由经 [gateway-route-contract.test.mjs](../gateway/tests/gateway-route-contract.test.mjs) 锁定为现役/待补链保留，同样不得按静态差集自动删除：
- `GET /api/bus/ping`：供 `verify/diff/driver_bus.mjs`、`verify/pbt/node/queue-bus-sched.pbt.mjs` 与 `formal/BusReplay.lean` 验证契约使用（**留用**）。
- `GET /api/state`：供 `sse-stall-catchup.test.mjs` 与共享状态快照兼容回读使用（**留用**）。
- `POST /api/tamper/ack`：在原生端显示/去重/确认/重连完整责任链确认前禁止删除（**禁止自动删除**）。

---

## 三、已退役兼容项与前序收口对照（防重复追踪）

以下兼容项已完成退役或在前序 T2 阶段通过行为测试替代后完成收口；保留于此仅作审计追溯：

| 原编号 | 已收口符号 | 收口阶段 / 提交 | 现役行为回归 |
|---|---|---|---|
| `S3-07/D07` | `MainActivity.uiPageDecision`、`UI_LOAD`/`UI_WAIT`/`UI_SQUAT` | R-92 (`f754652`) | [Stab2LHostTest.java](../android/tests/ha/chi/neo/Stab2LHostTest.java) |
| `S3-07/D08`（网页槽） | `MainActivity.computeEdgeInsets` 的 `hasWeb`/`imeB` 第五槽 | R-92 (`f754652`) | [Wave5AndroidTest.java](../android/tests/ha/chi/neo/Wave5AndroidTest.java) |
| `S3-07/D09` | `NativeHostBridge.appPkg`/`resetGatewayBoot`、`Env.applyBridge` | R-100 (`52e948c`) | [P0BridgeEnvTest.java](../android/tests/ha/chi/neo/P0BridgeEnvTest.java)、[appconfig-parity.test.mjs](../scripts/appconfig-parity.test.mjs) |
| `S3-07/D15` | `ToolWebPane.registerPreviewWorker` 两参重载 | R-100 (`52e948c`) | [NativeGlueContractsTest.java](../android/tests/ha/chi/neo/NativeGlueContractsTest.java) |
| `S3-18/D16`（形参） | `DevBridgeClient.shouldAutoRetry` 未读 `bridgeOnly` 形参 | R-100 (`52e948c`) | [ReviewWave1RegressionTest.java](../android/tests/ha/chi/neo/ReviewWave1RegressionTest.java) |
| `S5-29`（强调色辅助） | `ThemePrefs.syncAccentPrefs` | R-127 (`267cfd1`) | [ThemeContrastTest.java](../android/tests/ha/chi/neo/ThemeContrastTest.java) |
| `S6-16`（空导入） | `tools/droidhand/droidhand.py` 未读取 `_app_memory` 导入块 | R-143（CLI 拆包） | [test_wave3_services.py](../tools/droidhand/tests/test_wave3_services.py) |
| `compat-01-legacy-fx` | `providers.mjs` `fetchJson` / `usdCny` / `FX_*` 与 `sched` `fx` 兼容字段 | Track D (M4/M5/M6) | [providers-domain-regression.test.mjs](../gateway/tests/providers-domain-regression.test.mjs) |
| `compat-03-appfiles-list` | `appGuard().list` 分段目录查询兼容口 | Track D (M4) | [appfiles.test.mjs](../gateway/tests/appfiles.test.mjs) |
| `compat-04a-ext-plugins-install` | `POST /api/ext/plugins/install` 与 `agyExtCmd` `"install"` 分支 | Track D (M4) | [gateway-route-contract.test.mjs](../gateway/tests/gateway-route-contract.test.mjs) |
| `compat-05b-host-d10-d14-d16` | `devToolRequiresAsk`、`Mark.once`/`finish`、`ImageTranscode.isOversized*`、`ToolPanel.initializeDevProcess`、`ShareDelegate.isBridgeOnly`、`UpdateSettings*` `bridgeOnly` | Track D (M4/M6) | [ShareFlowRegressionTest.java](../android/tests/ha/chi/neo/ShareFlowRegressionTest.java)、[LazyWebViewHardeningTest.java](../android/tests/ha/chi/neo/ui/web/LazyWebViewHardeningTest.java)、[Wave3SecurityTest.java](../android/tests/ha/chi/neo/Wave3SecurityTest.java) |
| `compat-06-theme-font` | `SettingsGeneralModels` 旧字体 DTO（`FONT_MAX_BYTES`/`UserFontItem`/`FontsList`/`parseFontsList`）与 `SKIN_NATIVE` | Track A/D (M1/M4/M6) | [SkinRulesRegressionTest.java](../android/tests/ha/chi/neo/SkinRulesRegressionTest.java)、[SettingsModelsWave4Test.java](../android/tests/ha/chi/neo/ui/model/SettingsModelsWave4Test.java) |
| `compat-07-hidden-filter` | `DrawerSearchFilterBar` 与 `DrawerChromeViews`/`SessionDrawerView` 隐藏搜索筛选条 | Track D (M4/M6) | [SkinRulesRegressionTest.java](../android/tests/ha/chi/neo/SkinRulesRegressionTest.java)、[QiusuoComposerDrawerTest.java](../android/tests/ha/chi/neo/QiusuoComposerDrawerTest.java) |
| `compat-08a-workspace-file-tree-api` | `WorkspaceFileTree.open` / `close` / `completed` / `isOpen` | Track D (M4) | [WorkspaceFileTreeTest.java](../android/tests/ha/chi/neo/ui/files/WorkspaceFileTreeTest.java) |

---

## 四、只读离线校验与退出门禁

单次退役任意保留项必须同时满足以下条件，缺一续留：
1. 已在发布说明与本清单更新 `noticeStatus` 为已公告并登记首公告版本号 `N`；
2. 已完整历经至少 2 个稳定版窗口（当前稳定版 `>= N+2`，严格遵循 **Q2=A**）；
3. 证明仓外消费者已清零或已给出无损替代与回滚方案；
4. 通过离线校验测试：`CCAPP_TEST_POOLS=1 node scripts/test.mjs compat-retirement-ledger gateway-route-contract shared-contract-manifest` 与 `node scripts/docs-link-check.mjs`。
