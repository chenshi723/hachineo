# ui/widgets 接手须知

## 1. 职责
- 纯展示自绘基础控件与 Binder 视图辅助（≤ 550 行）：
  - 核心控件：`BlockShellFrame`、`ParagraphTextView`/`ParagraphCanvasHelper`/`ParagraphGeometry`、`CodeBlockView`/`CodeBlockSlicer`/`CodeGutterView`、`TableBlockView`、`ImageBlockView`、`AgentsMiniStripView`、`PermAskFormView`、`LivenessDotsView`、`IsolatedTextView`、`EdgeFadeOverlay`、`RichTextFormatter`、`UserBubbleDrawable`。
  - 辅助类：`UserBubbleHelper`、`UserImageGridHelper`、`ParagraphBindHelper`、`PermCardActionsHelper`、`ToolGroupHeadHelper`、`ToolStepViewHelper`、`ToolStepBatchHelper`、`ToolStepContentFormatter`、`AgentCardHelper`。

## 2. 禁碰项
- 仅允许依赖 `ui/model`、`ui/theme`；禁止依赖 `ui/chat/*`、`ui/net/*`、`ui/store/*`；禁 `PathIterator` 与 `onDraw` 分配。

## 3. 新增积木注册入口
- 新增纯展示控件放本目录并保持无业务状态、零 GC 绘制。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
