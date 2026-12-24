# ui/shell 接手须知

## 1. 职责
- P4 单 APK 原生工作台总装配层（`NativeWorkspaceShell` 直管三栏宿主、控制器与拆分子模块，单文件 ≤ 450 行）。
- `WorkspaceColumns` 按真实窗口宽度计算三栏并接收系统折痕；`WorkspaceGeometry` 是纯 Java 尺寸计算，`WorkspaceSplitter` 管理拖动（物理铰链不可拖）。
- `NativeWorkspaceDrawerHost` 托管左侧抽屉，文件栏 Source 在 shell 连接签名读取；`NativeBridgeEventsHelper` 负责 `UiPrefsStore` 偏好订阅与通知/分享接入。
- 右栏由 `NativeWorkspaceTools` + `NativeRightToolAdapters` 统一调度：纯原生 Git / 压缩包 / `#viewer` 编辑器（`ui/files/*`）与 D 类按需孤立工具（终端 / 文档 / 浏览器 / PDF 工具箱）。
- 其他拆分：`NativeWorkspaceComposerRouter`（输入与模型）、`NativeWorkspaceSessionOps`（会话操作）、`NativeChatStreamHelper`（SSE）、`NativeChatLayoutHelper`（分页/贴底）、`QuotaPopoverHelper`（额度轻浮卡）。
- 中栏 9 整页（`NativeCenterPageHost`）与全窗 9 分类设置覆盖层（`NativeSettingsOverlay`）由 `NativeSurfaceCoordinator` + `NativeUiSyncHelper` 协调，中栏页与右栏文件树/工具解耦并存。
- 本地流畅度/混沌压测台（`ChaosConsoleUi` / `NativePerfBench` / `Chaos*` / `NativePerfBenchFixtures`）为正式包内置手动诊断功能，唯一人工入口位于左下角账户菜单（`NativeSettingsEntry`，由 `NativeWorkspaceShell` 注入回调），业务不直连诊断实现；`ChaosConsoleUi` 内聚编排结果展示，冷启时 `NativeWorkspaceShell` 仅调用 `ChaosConsoleUi.checkCrashWalOnStart` 检查残留崩溃 WAL，绝不自动跑压测。

## 2. 禁碰项
- 仅做装配与回调接线，禁止把大段业务/排版逻辑堆进宿主或回写 MainActivity.java。

## 3. 新增积木注册入口
- 新增面板在此处装配，向 ChatAdapter 注入 ImageFetcher 与 BlockActionSink。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
