# 原生网关层接手须知（gateway/gw/native.mjs 与 ui-blocks.js）

> **存放位置铁律**：本文档故意放在 `docs/` 而非 `gateway/gw/`，**严禁在 `gateway/gw/` 下新建任何 `.md` 文件**，防止测试 `cpSync("gateway/gw")` 或启动完整性校验 `APP.check()` 触发误判（由 `scripts/native-lint.mjs` 静态拦截）。  
> **关联文档**：[仓库总工程宪法（RULES.md）](../RULES.md) · [原生工程宪法（RULES-NATIVE.md）](../RULES-NATIVE.md) · [原生架构总览](engineering/native-architecture.md)

## 1. 职责边界
- `gateway/gw/native.mjs`：提供 `/api/native/session/:id` 与 `/api/native/events` 旁路路由；接入 `bus.mjs` 完整重放链与独立原生连接配额；执行块预算分页、复合游标切片、跨页 `tool_result` 关联与本地图片头尺寸窥探；在无权限沙箱中复用 `vendor/hljs/highlight.min.js` 做分档高亮（流式活跃尾块 `≤ 40 行 / 2 KB`，定稿闭合块 `≤ 600 行 / 48 KB`，`HL_CACHE` 上限 `400 KB`）。
- `gateway/gw/ui-blocks.js`：无 `export`/`import` 的经典脚本（Classic Script），在 `vm.runInNewContext`（50ms 超时、`contextCodeGeneration: { strings: false, wasm: false }`）无权限沙箱内将历史消息与流式事件规约为确定性 `blockId` 增量块（`parseMarkdownBlocks`、`itemsToBlocks`、`createLiveTurnState`、`reduceLiveEvent`、`applyNativePatch` 等）。

## 2. 禁碰项与安全红线
- **严禁在 `gateway/gw/` 下新建 `.md` 文件**（防 `APP.check()` 与 `FILES` 完整性校验误判）。
- 严禁破坏既有 `/api/session/:id` 与 `/api/events` 协议结构，确保既有原生/工具客户端与历史回归测试零退化。
- 严禁在 `ui-blocks.js` 中使用 ESM `export`/`import`，严禁在 `native.mjs` / `ui-blocks.js` 中使用动态 `import()` 热加载。
- 沙箱仅注入 `{ exports, highlightCode }`，绝不注入 `fs` / `process` / `require` / `import`：
  - **正式封包版（`sealed() === true`）**：始终从经 `APP` / `FILES` 完整性校验的内置 `gw/ui-blocks.js` 加载，绝不凭外部环境变量读取工作区脚本（P4 单 APK 已永久退役 `DevBridge` / `WITH_DEV_BRIDGE`）；
  - **本地非封包调试或单测（`!sealed()`）**：仅允许通过 `canHotReloadWorkspace()` / `loadUiBlocksSandbox()` 读取本地工作区单个 `ui-blocks.js`（带节流与 `2 MiB` 上限校验），仍强制跑在同款无权限 `vm` 沙箱内。
- 改动内置 `native.mjs`、`ui-blocks.js`、`acp*.mjs` 或 `transcript.mjs` 后，真机验收须重新构建单 APK 覆盖安装。

## 3. 新增积木注册入口
1. 在 `gateway/gw/ui-blocks.js` 新增块构造与增量更新逻辑，并同步在 `gateway/tests/fixtures/native-blocks/`（当前 13 份黄金快照）补全契约样本。
2. 同步更新 `android/java/ha/chi/neo/ui/model/`（在 `UiBlock` 密封接口登记 `record` 并实现非空 `fallbackPlainText()`）、`ui/chat/blocks/` 独立绑定器与 `android/tests/ha/chi/neo/NativeBlockCodecTest.java`。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs native-blocks-contract   # 开发快检
node scripts/test.mjs                          # 合入前全量回归
sh formal/verify.sh                            # 若涉及总线重放 / 分页窗口状态机
```
