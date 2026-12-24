# ui/web 接手须知

## 1. 职责
- P4 单 APK 下的无 Cookie 隔离 WebView 工具容器（单文件 ≤ 450 行）：仅承载 D 类按需孤立工具薄壳（`ToolWebPane` / `TerminalPane` / `DocumentToolPanel` / `BrowserToolPanel` / `PdfToolboxPanel` / `MathPreviewDialog`）。原 Docked Web Surface 栈已全量原生化并彻底退役。

## 2. 禁碰项
- 禁止依赖 `ui/chat/*`、`ui/composer/*`；`CookieManager` 保持 0 网关 Cookie，禁挂 `MainActivity` 的 `CCApp` 给任何工具 WebView。

## 3. 核心契约与注册入口
- `ToolWebPane` 运行受信任薄壳（独立 `.tools.hachineo.invalid` 源，关外链/子框架/SW；仅 `DOCUMENT` 策略允许同源验 MAC 解析 Worker）。
- `DocumentToolPanel` 单文件强绑定（仅读该文件或 Office 缓存键）；`PdfToolboxPanel` 原生表单触发网关 PDF 任务，关窗与取消解耦（不杀已启动任务）。
- `BrowserToolPanel`（`BrowserPaneChrome` / `BrowserWebViewHelper` / `BrowserPreviewController` / `BrowserPreviewProxy`）承载右栏停靠完整 Chromium 浏览器与本地 HTML 实时预览：无原生 JS 桥，封死 127.0.0.2/网关端口/`*.hachineo.invalid`/file/content 与危险 intent，支持 Eruda 与元素拾取回填草稿；本地 HTML 经随机 `*.preview.hachineo.invalid` 虚拟 Origin 反代 + 离线 CSP + WebRTC 冻结桩运行并支持按需确认放行「联网」。
- `TerminalPane` 后台读取签名 PTY SSE，按代次分片经定向端口交 xterm（静态页不发 HTTP API）；收起保 WebView 与本地滚屏、`hide(true)` 销毁 WebView（重开补网关回放），两者均不结束 PTY，仅确认「结束终端」才停进程；其余工具关闭须 `destroy()`。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test-native-tools-browser.mjs
node scripts/test.mjs
```
