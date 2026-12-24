# ui/chat/blocks 接手须知

## 1. 职责
- 每类聊天 Block 的独立绑定器（单文件 ≤ 450 行）：含 `MsgHeaderBinder`、`ParagraphBinder`、`UserBubbleClusterBinder`/`UserClusterHelper`、`UserImageGridBinder`、`ToolGroupBinder`、`AgMarkBinder` 等。

## 2. 禁碰项
- 仅允许依赖 ui/model、ui/theme、ui/widgets、ui/chat/contract；严禁同级 Block 互相引用或依赖 core/net。

## 3. 新增积木注册入口
- 新增 Block 类后在本目录建独立 *Binder，并在 ui/chat/core 的注册表登记。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
