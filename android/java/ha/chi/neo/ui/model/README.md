# ui/model 接手须知

## 1. 职责
- 纯 JVM 不可变数据模型（record）与纯 Java MiniJson 解码器（单文件 ≤ 300 行）。

## 2. 禁碰项
- 禁止依赖任何 android.*、androidx.*、org.json.* 及其他 ui/* 包。

## 3. 新增积木注册入口
- 新增块/状态 record（如 `AgMarkBlock` / `UserBubbleClusterBlock` / `UserImageGridBlock`）并同步在黄金快照与 `NativeBlockCodecTest` 登记；Markdown 结构化解析统一由 `MarkdownParser.java` 承担。
- 草稿映射拆至 `ComposerDraftCodec.java`，额度配额拆至 `ComposerQuotaCodec.java`，实时状态查询拆至 `LiveStatusQueries.java`。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
