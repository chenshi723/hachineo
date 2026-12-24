# ui/chat/contract 接手须知

## 1. 职责
- 聊天区公共接口（BlockBinder/BlockBindContext(含 cwd)/BlockHostCallbacks/ImageFetcher/BlockActionSink，≤ 200 行）。

## 2. 禁碰项
- 仅允许依赖 ui/model；严禁依赖任何具体实现包。

## 3. 新增积木注册入口
- 新增跨层回调先在本目录声明最小接口，由 ui/shell 装配注入。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
