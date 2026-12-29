# ui/theme 接手须知

## 1. 职责
- 4 套皮肤（深浅 8 套主题：拾色/求索/逐月/素笺）token 读取与 .ttf/.otf 字体缓存（单文件 ≤ 300 行）。

## 2. 禁碰项
- 仅允许依赖 ui/model 与 NativeHostBridge；禁止依赖 ui/chat/*、ui/net/*。

## 3. 新增积木注册入口
- 新增皮肤主题 token 在 `ThemeTokens` / `ThemePalettes` 登记并覆盖 4 套皮肤（深浅 8 套主题，`UiPaletteCompat` 与 `SkinPageMetrics` 直接派生，零重复色表）。
- 跨页面非皮肤语义色（分类、图表、灯箱、遮罩、裁剪/取色器、工作岛、回收站与兜底色）统一收口在 `UiColorTokens.java`；高频公共按钮/状态/导航与额度文案统一收口在 `UiCopy.java`。
- 皮肤几何/表面/描边/强调分支统一收口在 `SkinRules.java`（纯 JVM 零 Android 依赖）。
- 衬线排版行距/字距由 `NativeFontLoader` 提供，底部弹窗系统栏避让在 `ThemeDialogHelper` 处理，顶部轻提示胶囊由 `UiToast` 统一承载。
- 3 皮肤轻弹窗、输入控件与平板锚定浮窗统一收口在 `ThemeCompactDialog`、`ThemeDialogControls`、`ThemeAnchorMenu` 与 `ThemeAnchorBounds`。
- 弹窗窗内全屏遮罩动效与边到边宿主统一收口在 `UiDialogDimAnim`、`UiDialogScrimHost` 与 `UiDialogScrimPolicy`（主路径 0 次逐帧 `setDimAmount`）。

## 4. 改完必跑命令
```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
```
