# ui/pages

原生中栏 9 个管理整页实现（`bookmarks` / `caps` / `help` / `changelog` / `sessions` / `projects` / `sched` / `usage` / `ext`）。

## 依赖边界（由 `scripts/native-lint.mjs` 强制守卫）
- **单文件上限**：≤ 450 行。
- **允许依赖**：`ui/model`、`ui/store`、`ui/theme`、`ui/net`、`ui/widgets`、`NativeHostBridge`。
- **严禁依赖**：`ui/chat/*`、`ui/composer/*`、`ui/drawer/*`、`ui/files/*`、`ui/settings/*`、`ui/web/*`、`ui/shell/*`。

## 协作契约
- 所有整页通过 `CenterPageView` 挂载，向 `ui/shell/` 发出跨页/打开会话/插草稿/打开设置等意图一律经 `CenterPageHost` 回调。
- 皮肤色板、圆角、描边与间距经 `ui/theme/SkinRules`、`SkinPageMetrics` 与 `ui/widgets/{PageShellKit,FormControlsKit}` 统一取用，严禁硬编码皮肤名。
