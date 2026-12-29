# ui/chat/core 接手须知

## 1. 职责
- `ChatAdapter`/`ChatAdapterDiffHelper`、`SafeBlockBinder`（透传会话 `cwd`）、`ChatViewTypes`（含 `VT_USER_BUBBLE_CLUSTER`、`VT_USER_IMAGE_GRID`、`VT_AG_MARK`）、`PrependAwareUpdateCallback`、`ChatPaginationController`、`ChatLiveFooterHelper`、`ChatSelectionOverlay`、`ChatLightboxDialog`/`LightboxZoomImageView`/`LightboxShareStaging`（≤ 450 行）。

## 2. 禁碰项
- 禁止依赖 `ui/composer/*`、`ui/drawer/*`、`ui/files/*`、`ui/net/*`；禁 `notifyDataSetChanged` 与 `setTextIsSelectable`。

## 3. 新增积木注册入口
- 新增 Block 绑定器在 Adapter 类型分发处注册，外层统一走 `BlockShellFrame` + `SafeBlockBinder`。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
