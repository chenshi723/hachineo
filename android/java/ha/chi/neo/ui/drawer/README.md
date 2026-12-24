# ui/drawer 接手须知

## 1. 职责
- 左栏原生会话抽屉、时间分组、回收站、搜索与书签（≤ 450 行）。
- 子组件拆解：
  - `DrawerSearchFilterBar`：搜索框与筛选标签条（`SkinRules` 样式与输入监听）。
  - `DrawerNavViews`：顶部导航与「更多」原地手风琴折叠（书签/能力/用量/帮助/更新日志/回收站/搜索/自定常驻项）与底部账户栏。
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
