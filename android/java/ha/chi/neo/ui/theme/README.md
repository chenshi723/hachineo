# ui/theme 接手须知

## 1. 职责
- 4 套皮肤（深浅 8 套主题）token 读取与 .ttf/.otf 字体缓存（单文件 ≤ 300 行）。

## 2. 禁碰项
- 仅允许依赖 ui/model 与 NativeHostBridge；禁止依赖 ui/chat/*、ui/net/*。

## 3. 新增积木注册入口
- 新增主题 token 在 `ThemeTokens` 登记并覆盖 4 套皮肤（深浅 8 套主题）。
- 皮肤几何/表面/描边分支统一收口在 `SkinRules.java`（纯 JVM 零 Android 依赖）。
- 衬线排版行距/字距由 `NativeFontLoader` 提供，底部弹窗系统栏避让在 `ThemeDialogHelper` 处理，顶部轻提示胶囊由 `UiToast` 统一承载。
- 4 皮肤轻弹窗、输入控件与平板锚定浮窗统一收口在 `ThemeCompactDialog`、`ThemeDialogControls`、`ThemeAnchorMenu` 与 `ThemeAnchorBounds`。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
