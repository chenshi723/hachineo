# ui/net 接手须知

## 1. 职责
- P4 正式版原生本机网关 HTTP 传输层与 `/api/native/events` SSE（单文件 ≤ 450 行）。
- `DevBridgeClient`（历史类名沿用，非 dev-only）为全包共享的签名与 `/__proof` 凭证校验底座；`NativeChatClient` 负责聊天分页与本地图片拉取（无热重载逻辑）。

## 2. 禁碰项
- 仅允许依赖 ui/model、ui/store、NativeHostBridge；禁止依赖 View/WebView/ui/chat/*。

## 3. 新增积木注册入口
- 新增网关接口调用须统一走 `DevBridgeClient` 签名请求，带 `X-CC-Lang`，仅 GET/HEAD 遇 401/403 或非超时断连自动本地重证一次，严禁重放写请求。
- `WorkspaceFileClient` / `WorkspaceGitClient` / `WorkspaceViewerClient` / `ToolGatewayClient` / `WorkIslandClient` 负责文件树、Git、查看编辑器与工具扩展的签名 API 通信。
- `NativePagesClient` / `NativeUsageClient` / `NativeSchedClient` / `NativeExtClient` 支撑中栏 9 整页；`SettingsCoreClient` / `SettingsOpsClient` / `SettingsProviderClient` 支撑全窗 9 分类原生设置。
- `TerminalGatewayClient` 只访问现有签名 `/api/term/` 路由；`TerminalSseReader` 增量读取有界 SSE 帧，无 Cookie。写操作遇到不确定结果不自动重发。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
