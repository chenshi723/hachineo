# ui/settings

全窗 9 分类原生设置覆盖层（`general` / `provider` / `claude` / `run` / `storage` / `device` / `update` / `usage` / `trouble`）。

## 依赖边界（由 `scripts/native-lint.mjs` 强制守卫）
- **单文件上限**：≤ 450 行。
- **允许依赖**：`ui/model`、`ui/store`、`ui/theme`、`ui/net`、`ui/widgets`、`NativeHostBridge`。
- **严禁依赖**：`ui/chat/*`、`ui/composer/*`、`ui/drawer/*`、`ui/files/*`、`ui/pages/*`、`ui/web/*`、`ui/shell/*`。

## 协作契约
- `NativeSettingsOverlay` 提供宽屏双栏（≥680dp）与窄屏两级推入响应式外壳，单调 `setVisit` 令牌负责切页取消过时异步响应。
- 本地偏好统一经 `ui/theme/UiPrefsStore` 与 `ThemePrefs` 读写，覆盖安装保留 `native_surface_ls_v1` 与 `"ui"` 既有键值。
