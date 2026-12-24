# ui/files 接手须知

## 1. 职责
- 右栏原生文件树与只读代码/Diff 查看器（≤ 450 行）。

## 2. 禁碰项
- 仅允许依赖 ui/model、ui/theme、ui/widgets、NativeHostBridge；禁止依赖 ui/chat/*、ui/composer/*。

## 3. 新增积木注册入口
- `WorkspaceFilesController` 管理文件树、过滤、预览及新建/重命名/删除请求；由 shell 注入 Source 与 `HostActions`，不直接依赖 ui/net 或 ui/chat。
- 点击图片走原生灯箱、压缩包/PDF/Office/HTML 走工具面板、文本走 `CodeBlockView` 代码/Diff 预览；长按行可引用路径、编辑、开终端、重命名或删除（带确认）。
- 手机居中轻卡片与平板贴行浮窗分别由 `WorkspaceFileDialogs`（含 `DialogHolder` 生命周期托管）与 `WorkspaceFileMenuPopover` 统一装配。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
