# ui/store 接手须知

## 1. 职责
- 单向状态容器 Store<S>、Selector 与主线程派发器（单文件 ≤ 250 行）。

## 2. 禁碰项
- 仅允许依赖 ui/model；禁止依赖任何 View、ViewHolder、Activity 或 RecyclerView。

## 3. 新增积木注册入口
- 新增状态切片须定义不可变 State record，由 Adapter/Controller 订阅。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
