# ui/composer 接手须知

## 1. 职责
- 原生 EditText 输入区、草稿、附件、@// 补全与状态条（≤ 450 行）。
- 拆分辅助：`ComposerLayoutHelper`（排版与草稿同步）、`ComposerMetaPillHelper`（元信息胶囊与轮次耗时/token）、`ComposerRunStripCardHelper`（任务/排队条）、`ComposerAttachMenuHelper`（附件菜单与通用面板样式）、`ComposerModelSheetHelper`（模型默认摘要与行高预算）、`ComposerModelRowFactory`（模型行/标签工厂）。

## 2. 禁碰项
- 仅允许依赖 ui/model、ui/store、ui/theme、NativeHostBridge；禁止依赖 ui/chat/*、ui/files/*。

## 3. 新增积木注册入口
- 新增状态条或附件入口通过 Store/回调与宿主协作，桥接模式附件一律走 /api/upload。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
