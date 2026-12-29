# ui/drawer 接手须知

## 1. 职责
- 左栏原生会话抽屉、时间分组、回收站、搜索与书签（≤ 450 行）。
- 子组件拆解：
  - `DrawerChromeViews`：顶部标题、新对话入口、回收站栏与状态提示行。
  - `DrawerNavViews`：顶部 5 项固定导航（对话 / 项目 / 书签 / 扩展 / 用量）与底部账户栏。
  - `DrawerMorePopover`：保留 `AvatarBadge` 供底部账户栏复用。
  - `DrawerRowStyleHelper`：行着色、胶囊描边、元数据格式化（侧栏 `今天 / 昨天 / 更早` 分组）与轻量视图构造。

## 2. 禁碰项
- 仅允许依赖 ui/model、ui/store、ui/theme；禁止依赖 ui/chat/*、ui/composer/*。

## 3. 新增积木注册入口
- 新增列表操作通过回调交由 ui/shell 转发 ui/net 执行。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
