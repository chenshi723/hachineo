# HachiNeo 原生 UI 移植反模式手册与视觉工程指南（UI Porting Playbook）

> **历史专题复盘快照**：本文记录当时阶段的工程架构与指标快照；现行规范、子包边界与门禁命令以 [RULES.md](../../RULES.md) 与 [RULES-NATIVE.md](../../RULES-NATIVE.md) 为准。

> **适用范围**：Android 原生 UI（`android/java/ha/chi/neo/ui/**`、`android/res/**`）及原生网关预排版层（`gateway/gw/ui-blocks.js`、`native.mjs`、`acp-events.mjs`、`acp-store.mjs`、`transcript.mjs`），以 `gateway/web/`（`style.css`、`theme.js`、`index.html`、`app/*.js`）为单一视觉与交互事实源（Source of Truth）。  
> **配套文档**：[原生架构总览](native-architecture.md) · [原生工程宪法（RULES-NATIVE.md）](../../RULES-NATIVE.md) · [Web/Surface 前端宪法（RULES.md）](../../RULES.md)

---

## English Executive Summary

This playbook distills hard-won engineering lessons from multi-round side-by-side device audits porting HachiNeo's web UI 1:1 into pure Java Android views targeting 120/144Hz tablets and foldables:

1. **8 Root-Cause Web → Android Anti-Patterns**: Font-track leakage & `NotoSansCJK` vertical bloat (`setIncludeFontPadding(false)`), directional RenderNode shadows vs. diffuse CSS box-shadows, `--safe-tt` top-inset over-pushing (`-6dp`), double-rounded `LayerDrawable` left-bar "hooks", overlay hierarchy & focus leaks, icon/precision/status wording drift, gateway timeline & tool-summary serialization parity, and guardrail/multi-skin regressions.
2. **4 Skins (8 Light/Dark Themes) & Color Engineering**: All per-skin geometry, border, and shadow branches converge in pure-JVM `SkinRules.java` + `SkinVisuals.java` (zero skin-name hardcoding in business views), dynamic Material You color generation runs in pure-JVM `OklchMonet.java`, and WCAG AA contrast is gated on both sides by `ThemeContrastTest.java` and `scripts/contrast.mjs`.
3. **Dual-Track Typography & Custom User Fonts (`u:<id>`)**: Strict isolation of `uiTypeface` (sans) vs. `readTypeface` (serif default for AI prose), true-bold fallback chains (`hei-500` / `song-600` avoiding double faux-bold), build-time WOFF2/WOFF1 decoding into 13 `.otf`/`.ttf` assets, and zero-reupload local caching/direct disk streaming for user fonts across native views and Docked Web Surfaces.
4. **Zero-GC Inline Code Pills**: Precomputed during `onLayout` and flattened into primitive `float[]` arrays for zero-allocation `onDraw` (strictly banning API 34+ `PathIterator`; evolving from minSdk 26 `Layout.getSelectionPath` + `RegionIterator` to zero-rasterization pure-JVM `ParagraphGeometry` + bounded LRU `ParagraphGeometryCache`).
5. **120/144Hz IME Keyboard Animation Physics**: `SOFT_INPUT_ADJUST_NOTHING` on API 30+, per-frame GPU `translationY` with zero measure/layout during `WindowInsetsAnimation`, single final `paddingBottom` landing, nav-bar inset stripping, and a pure-JVM physics state machine verified by 23 deterministic cases plus a 5,000-trial fuzzer (`NativeKeyboardImeAnimTest.java`).

---

## 一、八大 Web → Android 移植反模式与对应规约

### 1. 字体双轨混用与 `NotoSansCJK` 行高膨胀

- **典型症状**：界面出现“半黑体半宋体”视觉割裂；单行胶囊、Badge、模型选择行比 Web 高出 30%–50%；单行输入光标相对左侧 `+` 图标偏下错位；同屏正文比 Web 少显示 4–5 行。
- **真实根因**：
  1. 未隔离界面无衬线与阅读衬线，导致顶栏、消息头、工具卡、`#run-strip`、输入框占位符误用阅读衬线体。
  2. 系统 CJK 字体（尤其是 `NotoSansCJK-Regular.ttc`）自带极高的 Ascent/Descent font metrics，而 Android `TextView` 默认 `includeFontPadding=true`，会把单行胶囊硬撑高（历史真机实测模型弹窗单行被撑至 `222px`，而 Web 仅 `148px`）。
  3. 对单行 `EditText` 调用 `setLineSpacing(0f, 1.45f)` 仅向行下方拉长行框而不对称均分半行距，导致光标向下拉长、文字相对图标上浮。
  4. 分段选择器选中态用 `700 Bold` 替代 Web `500 Medium`，或正文行距乘数叠加额外上下 `padding` 导致松散。
- **硬规约**：
  - **严格双轨隔离**：`theme.uiTypeface`（无衬线）用于一切 UI 控件、导航、元信息与按钮；`theme.readTypeface` 仅限 AI 回复正文与引用（统一经 `SkinRules.usesReadTypeface(isUser, variant)` 判定）。
  - **强制去字体内边距**：所有单行胶囊、Badge、Chip、标签、按钮、列表标题、工具/子代理头部文本及 `ParagraphTextView` 必须显式调用 **`setIncludeFontPadding(false)`**。
  - **单行居中**：单行输入框用对称 `paddingTop`/`paddingBottom` + `Gravity.CENTER_VERTICAL`，禁止用 `setLineSpacing` 拉偏单行光标准线。

### 2. 弥散阴影 vs Android 方向光投影与窗口裁切

- **典型症状**：白底输入胶囊“隐形”或上缘无轮廓；悬浮回底按钮 `↓` 四周发黑发硬；`PopupWindow` 浮卡无阴影或阴影被窗口边缘切死；分段滑块阴影被父容器裁断；Bottom Sheet 悬空于手势导航栏上方露出一截灰条。
- **真实根因**：
  1. Android RenderNode 物理光源从屏幕上方倾斜投射，仅靠 `elevation` 时控件**上缘几乎无阴影**（与 CSS 均匀弥散 `box-shadow` 截然不同）。
  2. API 28+ 若不显式调用 `setOutlineSpotShadowColor` / `setOutlineAmbientShadowColor`，系统默认使用纯黑 `#000000` 投影，在浅色白底（如 `qiusuo` 浅色）上形成生硬黑圈。
  3. 仅对 `PopupWindow` 内部 `card` 设 `elevation` 而不对 `PopupWindow` 本身调用 `pop.setElevation(...)`，窗口边界会直接裁死阴影；同理，父容器（如 `HorizontalScrollView`）默认 `clipChildren=true` 会裁断子控件阴影。
  4. 浮动风格弹窗若未开启 `setDecorFitsSystemWindows(false)` 并消费 `insetB`，贴底 Bottom Sheet 会被系统导航栏顶起悬空。
- **硬规约**：
  - **受控着色素影**：需要轻量柔和投影的静态悬浮组件（如 `qiusuo` 浅色 `ComposerPillBar`）统一经 `ThemeDialogHelper.applyLowElevation(v, elevationPx, shadowColor)` 在 API 28+ 显式设置半透明浅色 `Spot`/`AmbientShadowColor`（色值收口于 `SkinVisuals.cardShadowColor` / `jumpBottomShadowColor`），并辅以柔和描边补偿顶部无光；`PopupWindow` 如需系统阴影必须直接作用在 `pop.setElevation(...)`（当前项目多数轻量浮卡如 `QuotaPopoverHelper` 主动采用 `ThemeDialogHelper.preparePopupWindow` 0 投影 + 1dp 语义描边以保 144Hz 零裁切一致，含阴影子控件容器须配 `setClipChildren(false)` / `setClipToPadding(false)`）。
  - **Bottom Sheet 贴底穿透**：统一经 `ThemeDialogHelper.prepareBottomSheetDialog(dlg)` 穿透并消费系统底部导航栏安全区 `insetB`。

### 3. 安全区 `--safe-tt` 扣 6dp 对齐与响应式列宽

- **典型症状**：顶栏、抽屉头部与 `#ctxbar` 比 Web 整体被压低 8–17dp；自由窗口/分屏冷启动首帧白屏；宽屏仍按窄屏两行渲染；`layout_weight=1f` 强行等分把长文案截断成省略号。
- **真实根因**：
  1. Web CSS 显式定义了 `--safe-tt: max(calc(var(--safe-t) - 6px), 0px)`；原生若直接透传完整状态栏高度 `sysT` 并叠乘额外顶部 `padding` 与 `minHeight = safeT + 44dp`，就会造成双倍下推。
  2. 弹窗/分段控件量取整窗根视图宽度而非聊天内容列宽，或对长度悬殊的分段标签使用 `weight=1f` 硬均分；用户多图网格未乘 `min(85%, 680dp)` 上限导致列数错位。
- **硬规约**：
  - **顶栏对齐 `--safe-tt`**：顶栏与抽屉头部安全区必须扣减 `6dp`（如 `NativeChatChrome.java`：`int padT = Math.max(0, lastTopInset - theme.dp(6))`），杜绝额外顶部 padding 与 `minHeight` 叠乘。
  - **内容列宽驱动响应式**：宽/窄分支以聊天内容列宽为准；长文本分段条放入横向可滚容器按内容宽度自适应，严禁 `weight=1f` 硬截断；多图网格严格复刻 `min(85%, 680dp)`。

### 4. 双圆角 `LayerDrawable` 弯钩缺陷、双竖线与卡套卡

- **典型症状**：权限条/运行态提示条左端圆角处长出怪异的 `[` 型彩色弯钩；展开工具组左侧并排出现两条粗竖线；卡片里面套卡片；引用块多出灰底圆角框；消息间距过松把操作栏挤出屏幕。
- **真实根因**：
  1. 用两个圆角 `GradientDrawable` 水平错位 `3dp` 叠成 `LayerDrawable` 模拟左彩条时，底层彩条的圆角弧线会沿上下拐角包出来形成 `[` 弯钩（历史踩坑：`ComposerPermStripView`、`ComposerRunStripView`、`PermCardBinder`）。
  2. 工具组外层容器导轨与内部思考块竖线同用 `2dp` 同色实线并排，视觉上糊成双粗线。
  3. 违背皮肤规则给不需要顶边线的皮肤画横贯灰线，或给 `qiusuo` 的 `blockquote` 套灰底卡片、给 `NoteBinder` 套深灰胶囊、给工具卡叠加人为 `minHeight`（`34–36dp`）与过度消息上下边距。
- **硬规约**：
  - **严禁双圆角 `LayerDrawable` 错位画左彩条**：左彩条改用独立裁剪容器或单层直线条绘制（`qiusuo` 走 `SkinRules.useSingleLayerPermStrip()`）。
  - **去卡套卡与导轨分层**：`AgentsMiniStripView` 独立承载子代理条不硬塞进工具组内；外层导轨（`1dp` 浅线）与内部思考线（`2dp`）区分粗细并左对齐头像基线；顶边框、引用块外框、工具卡圆角（标准 `10dp` / 拾色 `16dp`）全部查 `SkinRules`。

### 5. 交互层级偏差、焦点泄漏与默认状态反转

- **典型症状**：Web 中主界直接可见或轻点原位弹出的控件，被改造成全屏黑罩居中 `AlertDialog`；空对话刚打开输入框就闪着 Android 默认青绿色长光标；子代理条或运行条默认展开/折叠态与 Web 相反。
- **真实根因**：
  1. 习惯性把 `+` 更多面板、模型切换、Quota 浮卡、左抽屉“更多”做成阻塞型 `AlertDialog`，打断用户对聊天上下文的扫视。
  2. `EditText` 未显式设置 `setTextCursorDrawable(theme.accent)` 且会话切换时未 `clearFocus()`。
  3. 忽略 Web 的默认展开约定（如子代理条默认展开、首次提示持久标记与最近使用模型持久化）。
- **硬规约**：
  - **1:1 复刻交互层级**：原位 Popover、贴底 Bottom Sheet、原地手风琴必须按 Web 形态落地；只读详情和外观浮层通过 `ThemeDialogHelper.softenDetailDialog()` 控制遮罩淡化（`qiusuo` 浅色 `dimAmount = 0.18f`），不黑屏遮盖工作台。
  - **焦点与光标**：初始化与切会话时 `clearFocus()`，光标颜色绑定 `theme.accent`；逐项核对默认展开/折叠状态。

### 6. 图标语义、数值精度与状态词漂移

- **典型症状**：运行态误用闪电图标代替沙漏；上下文进度条多出 `.1k` 小数；底部耗时丢小数或回合结束即消失；后台子代理错标绿色“完成”；Quota 进度条颜色和预警阈值与 Web 相反。
- **真实根因**：自由发挥文案或近似复用图标/格式化函数，未对齐 Web 的精确公式与颜色语义。
- **硬规约**：
  - **图标语义精确登记**：全部 76 枚矢量图标在 `android/res/drawable/ic_*.xml` ↔ `NativeHostBridge.drawableId()` 统一登记（如沙漏 `ic_hourglass`、实心停止 `■`、秒表定时、缺口拼图扩展）。
  - **数值公式与状态词查表对齐**：
    - 上下文 token 达 `>= 9950` 按整数 `k` 取整（`94k` 而非 `94.1k`）；
    - 耗时统一走 `fmtDur(ms, true)`（保留 1 位小数如 `45.4s`），思考字数走 `fmtChars`（如 `9.3k 字`），压缩数字带千分位与 `~`；
    - 区分 `运行中` / `后台运行`（`invoke_subagent` 与后台 shell 绝不提前标绿色 `完成`）/ `完成` / `失败` / `有失败` / `已中断`；
    - Quota 进度条沿用 `--ok` 绿与 `70%` / `90%` 两级预警色，静默等待状态行用暖橙警戒色，普通列表圆点按皮肤取 `SkinRules.listMarkerColor()`（`qiusuo` 保持正文色 `fg` 而非强染强调蓝）。

### 7. 网关时间线与代码块/工具序列化保真

- **典型症状**：刷新历史会话后思考块与工具卡全部堆到正文最顶，丢失中段交错时间线；空转被中断回合刷新后凭空消失；工具摘要折叠显示裸 `{`；2 步工具被误折叠；展开参数缺少 JSON 高亮或被提前截断；顶部 `#ctxbar` 长时间空白。
- **真实根因**：
  1. `acp-events.mjs` / `acp-store.mjs` 早期落盘按类型重排而非按事件到达顺序保留片段。
  2. `native.mjs` SSE 透传遗漏 `ag`、`quota`、`billing`、`run_tokens`；`transcript.mjs` 用 truthy 判断过滤了空文本被中断轮次。
  3. `ui-blocks.js` 工具摘要规则（`ask_question`、`send_message`、`cwd` 路径裁剪、`foldRuns` 仅 `members.length >= 3` 才折叠）与 Web 漂移。
- **硬规约**：
  - **时间线保真与双端同源**：`gateway/gw/ui-blocks.js` 与 `gateway/web/app/*.js` 保持工具摘要、折叠阈值（`>= 3`）、思考字数累加、中断/压缩块边界 100% 一致，并由 `gateway/tests/fixtures/native-blocks/` 13 份黄金快照与 `native-blocks-contract.test.mjs` / `NativeBlockCodecTest.java` 双向锁死。
  - **改网关内置模块须重打 APK**：P4 单 APK 启动期有 `FILES` 完整性校验，凡改动 `acp*.mjs`、`transcript.mjs`、`native.mjs` 或内置 `ui-blocks.js` 均须重新打包覆盖安装验证。

### 8. 工程红线、单测锁死与多皮肤回归

- **典型症状**：修好 `qiusuo` 浅色却破坏了 `zhuyue` 的锐利黑白灰或 `shise` 的无描边莫奈卡片；新增辅助逻辑撑爆单文件行数上限；改文案只改了中文漏了其余 9 语词典。
- **硬规约**：
  - 所有皮肤差异必须收口到 `SkinRules.java` / `SkinVisuals.java` / `ThemePalettes.java`，**严禁业务 View 写 `if ("qiusuo".equals(theme.skin))`**。
  - 修改视觉契约时同步校验并更新 `SkinRulesRegressionTest`、`QiusuoChatBlocksTest`、`QiusuoComposerDrawerTest`、`ThemeContrastTest`、`A3LayoutAndContextQuotaTest` 及 9 份 `android/assets/i18n/java-*.json`（确保 1,363 键强一致），严格守住 `RULES-NATIVE.md` 各子包行数天花板。

---

## 二、4 套皮肤（深浅 8 套主题）与色彩工程

### 1. 4 套 Web 同步皮肤矩阵

HachiNeo 原生层完整同步 Web 全部 **4 套皮肤 × 深浅 2 模式 = 8 套主题**（注册于 `ThemePalettes.WEB_SKINS`），并通过 `ThemePrefs.migrateLegacyPreset()` 平滑兼容旧版三档枚举（`PAPER → native`、`MONET → shise`、`MINIMAL → qiusuo`）：

| 皮肤 ID | 中文名 | 视觉语言 | 卡片圆角 | 气泡圆角 | 卡片描边 | 特色规则（收口于 `SkinRules.java`） |
|---|---|---|---:|---:|---:|---|
| `shise` | **拾色** | Material You 柔和色调层次 | `16dp` | `20dp`（尾角 `6dp`） | `0dp` | `OklchMonet` 动态取色；无描边、隐藏停靠抽屉分割线、抽屉右圆角 `16dp`、气泡文字用 `onPc`、胶囊圆角 `999dp` |
| `native` | **原生** | 暖米纸面与细微发丝线 | `12dp` | `18dp` | `0.5dp` | `hasHairline = true`；唯一显示输入区顶分割线（`showComposerTopBorder() == true`） |
| `qiusuo` | **求索** | 高清克制、呼吸感极简 | `12dp` | `20dp` | `0.5dp` | 纯净顶栏背景、`blockquoteHasCard() == false`、浅色输入胶囊 `2dp` 轻投影 + 极淡描边、普通列表圆点用正文色 `fg` |
| `zhuyue` | **逐月** | 锐利黑白灰 + 标志蓝点缀 | `12dp` | `22dp` | `0dp` | 顶栏 0 边框、上下文进度条渐变填充（`mixColors(accent, bg4, 0.30f)`）、有序/任务列表用 `zyBlue` |

### 2. `SkinRules` + `OklchMonet` + `AccentAdjuster` 纯 JVM 色彩管道

- **单一皮肤决策入口**：`ui/theme/SkinRules.java`（230 行）与 `ui/theme/SkinVisuals.java`（121 行）均为**纯 JVM 零 `android.*` 依赖**，集中输出 `ComposerPillStyle`、`DrawerStyle`、圆角、描边、阴影色、错误盒色与上下文进度条颜色，杜绝业务 View 中散落的皮肤名判断。
- **纯 JVM OKLCH 动态莫奈引擎（`ui/theme/OklchMonet.java`，159 行）**：精确移植 `gateway/web/theme.js` 的 sRGB ↔ 线性 RGB ↔ OKLab ↔ OKLCH 变换。给定系统壁纸或用户自定义种子色（默认 `#4285f4`），`fromOklch(L, C, H)` 以步长 `0.004` 沿恒定明度与色相向 sRGB 色域内回缩直至三通道合法；`shiseScheme()` 据此派生全部表面阶梯（`bg`/`bg2`/`bg3`/`bg4`）、文字层级（`fg`/`fgSub`/`fg3Decor`/`fgMuted`）、主/次容器（`pc`/`onPc`/`sc`/`onSc`）及固定色相语义色（绿 `145°`、橙 `80°`、红 `28°`）。
- **自定义强调色自适应护眼（`ui/theme/AccentAdjuster.java`）**：非 `shise` 皮肤应用自定义强调色时，经 `readableHex(accent, bg, 4.5)` 自动调整亮度确保与底色满足 WCAG AA ≥ 4.5，并自动在 `#FFFFFF` 与 `#141414` 间择优生成 `onAccent`；`shise` 则将自定义强调色直接作为 OKLCH 种子重算整套色板。

### 3. 双端 WCAG AA 对比度门禁

- **原生侧（`android/tests/ha/chi/neo/ThemeContrastTest.java`）**：在 `sh scripts/java-tests.sh` Tier-2 中纯 JVM 运行，遍历 4 套皮肤 × 深浅 2 模式（其中 `shise` 覆盖 7 个极端种子：`#4285f4`、`#e53935`、`#2e7d32`、`#808080`、`#fbc02d`、`#000000`、`#ffffff`），硬断言 `fg/bg`、`fg/surface`、`fgSub/bg`、`fgSub/bg2`、`fgMuted/bg`、`fgMuted/codeBg`、`codeLineNo/codeBg`、`hlComment/codeBg`、`onAccent/accentBtn`、`onPc/pc`、`onSc/sc`、`navActiveFg/navActiveBg`、上下文警戒色与自定义强调色全部 **≥ 4.5:1**，同时锁定 4 套皮肤几何不变量与旧偏好静默回退。
- **Web/Surface 侧（`scripts/contrast.mjs`）**：解析 `gateway/web/style.css` 选择器特异性并在 `vm` 中执行 `theme.js` 的 `shiseScheme` / `shiseCss`，逐对核验 4 皮肤 × 深浅对比度（正文/主按钮 ≥ 4.5，次要提示/图标/链接 ≥ 3.0），并拦截未标注 `/* 对比度：固定 */` 的硬编码纯黑/纯白颜色。

---

## 三、双轨字体架构与自定义用户字体（`u:<id>`）

### 1. 内置双轨 + 等宽字体链与构建期无损解码

Android 原生 `Typeface` / `Font.Builder` 不能直接加载 Web 的 `.woff2`/`.woff` 文件。构建期 `scripts/build.sh` 自动调用 `scripts/extract-native-fonts.mjs`（零外部依赖，仅用 Node `zlib` Brotli/Deflate），将 `gateway/web/fonts/` 下的内置字体无损解包为 **13 枚标准 SFNT（`.otf`/`.ttf`）** 存入 `android/assets/native-fonts/`，并在 `aapt2 link` 时加 `-0 otf -0 ttf` 保持不压缩以支持零拷贝 `mmap`：

| 轨道 | 默认加载链（API 29+ `Typeface.CustomFallbackBuilder`） | `size-adjust` 与行距对齐 |
|---|---|---|
| **界面无衬线（`uiTypeface`）** | `inter-400/500/700.otf` → `hei-400/500/700.otf` → 系统 `sans-serif`（`uifont="system"` 时直走系统无衬线） | 内置 `UI_SIZE_ADJUST = 0.93f`；系统字体或用户导入 `u:<id>` 保持 `1.0f`；行距 `1.48f` |
| **阅读衬线（`readTypeface`，AI 正文默认）** | `spectral-400/400i/500/600.otf` → `song-400/600.otf` → 系统 `serif`（`readfont="sans"` 时复用无衬线） | `SERIF_SIZE_ADJUST = 0.96f`；衬线行距 `1.54f`，字距 `0.01f`；基准字号 `s=13.5 / m=14.5 / l=16.0 / xl=18.0 sp` |
| **等宽代码（`monoTypeface`）** | `ccmono.ttf` → `hei-400/500/700.otf`（中文注释兜底）→ 系统 `monospace` | 启用 `MONO_FONT_FEATURE_SETTINGS = "tnum"`（等宽数字对齐表格与行号） |

### 2. 真粗体回退与防“双层假粗”

中文正文在加粗（Markdown `**bold**`、标题）时，若直接对字重已达 600 的黑体/宋体叠加 Android 合成 faux-bold，笔画会糊成一团。`NativeFontLoader` 与 `UserFontStore` 采用精确权重映射规避此问题：
- **内置字体粗体槽**：无衬线粗体通过 `buildBundledBoldSansFamilies` 直接挂载 `inter-500.otf` + `hei-500.otf`；衬线粗体通过 `buildBundledBoldSerifFamilies` 直接挂载 `spectral-600.otf` + `song-600.otf`，匹配目标字重 `600`，呈现真实字形粗细。
- **用户单字重字体粗体槽（`UserFontStore.buildChain`）**：将用户导入的单文件字体固定声明为 `weight=400`，目标风格设为 `700`（差值 `300` 触发系统对用户字体单层 faux-bold），同时给后备的内置中/西文回落族直接挂载 `song-600.otf` / `hei-500.otf` 并显式标为 `weight=700`——这样用户字体能正常变粗，而回落到内置字体补字时**零双层假粗**。

### 3. 自定义用户字体（`u:<12-hex-id>`）跨原生与 Surface 零上传同步

```mermaid
flowchart LR
    Pick["设置 Surface 导入字体 · POST /api/fonts (.ttf/.otf/.woff)"] --> Bridge["SurfaceBridgeRouter 经 SurfaceGatewayClient 写网关"]
    Bridge -->|"2xx 成功"| SyncMut["SurfaceLocalAssets.syncUserFontMutation() · WOFF1 解包 SFNT 并原子落盘"]
    SyncMut --> Store["UserFontStore · 16 槽 LRU Typeface 缓存 + GENERATION++"]
    Store --> NativeUI["原生主界面即时重绘 · uiTypeface / readTypeface"]
    Store --> Direct["Docked Web Surface 拦截 /api/fonts/file/<id> · FD 原子直出 (0 网关往返)"]
    Cold["冷启动 / 跨端已有字体未缓存"] --> FontSync["UserFontSync.ensureActiveCached() · 单飞拉取 + 1.5s 失败重试"]
    FontSync --> Store
```

关键细节：
1. **ID 强校验**：仅接受 `u:` + 12 位小写十六进制（`UserFontStore.isValidId`），杜绝路径穿越。
2. **WOFF 1.0 原生无损解包**：`UserFontStore.unpackWoffIfNeeded()` 纯 Java 实现 WOFF 1.0 表目录解析与 `Inflater` 解压重建 SFNT（上限 64 MiB），配合 `replaceFileAtomically` 原子落盘，避免半写入损坏。
3. **防启动复位**：`SurfaceAssetLoader.mergeActiveUserFontsJson()` 在生成 `/surface-boot.js` 前主动把当前生效的 `u:<id>` 写入初始 `ccapp.ufonts`，防止 `theme.js` 在异步 `/api/fonts` 返回前误将字体槽重置为默认 `"cc"`/`"serif"`。

---

## 四、0 GC 自绘行内代码底框与几何缓存

聊天流中充斥大量行内代码胶囊（`` `code` ``）、文件路径虚线下划线与鼠/笔跨块选区高亮。若在 `onDraw()` 中构造 `RectF`/`Path`/`Region` 或依赖昂贵的 `ReplacementSpan` 破坏系统折行，在 144Hz（`6.94 ms/帧`）高刷平板上会立刻引发 GC 抖动与 BiDi 折行错位。

### 1. 红线与设计演进

1. **铁律（由 `scripts/native-lint.mjs` 静态拦截）**：
   - 严禁使用 API 34+ `PathIterator`（必须兼容 `minSdk 26`）；
   - `onDraw()` 全程 **0 对象分配**，仅遍历预拍平的原始 `float[]` 调用 `canvas.drawRoundRect` / `drawRect` / `drawLine`，随后调用 `super.onDraw(canvas)`；
   - 严禁在列表项 `ParagraphTextView` 调用 `setTextIsSelectable(true)`（链接点击走轻量 `onTouchEvent` + `touchSlop` 坐标命中，绝不劫持 `RecyclerView` 快甩手势）。
2. **两代零 GC 几何提取演进**：
   - **P1 基线方案（API 1+ 通用 BiDi 拍平）**：在 `ParagraphTextView.onLayout()` 中调用 `Layout.getSelectionPath(start, end, tmpPath)`，再利用 API 1 起可用的 `android.graphics.Region` + `RegionIterator` 拆出同行所有 BiDi 分段矩形，纵向裁剪至 `getLineBaseline(line) + ascent/descent` 并叠加 padding/scroll 偏移后拍平存入 `float[]`。
   - **当前 L3 零栅格化演进（`ParagraphGeometry` + `ParagraphCanvasHelper` + `ParagraphGeometryCache`）**：为彻底消除 `onLayout` 阶段的 `Path`/`Region` 栅格化开销，现行代码在 `ui/widgets/ParagraphGeometry.java` 实现了**零 Android 依赖、零堆分配**的纯行几何算法 `emitRangeBoxes(LineLayoutAccess, textLen, start, end, BoxSink)`：
     - 纯 LTR 段落走单次快速扫描（`scanAllLtr` + `isLineUniformLtr`），混合 LTR/RTL 段落按字符方向拆 run 并以 `runMatchesPara` 精确切换 `getPrimaryHorizontal` / `getSecondaryHorizontal`，完整兼容代理对与行尾空白折叠；
     - 每次输出仅通过原始参数 `BoxSink.onBox(float left, float right, int line)` 写入复用的 `float[]` 缓冲（`pillRects` / `selRects` / `linkUnderlines`）；
     - 调用 `ParagraphTextView.resolvePillOverlaps(pillRects, pillFloatCount, pillMinGapPx)` 对同行垂直重叠的相邻胶囊按中点对分留出 `2dp` 间隙，杜绝视觉粘连；
     - 经 `ParagraphGeometry.sanitizeCombiningFlood()` 截断 Zalgo 组合音标洪水（每基字符最多保留 6 枚连续组合音标），防止恶意文本拖垮字形整形；
     - 引入跨 ViewHolder 有界 LRU 缓存 `ParagraphGeometryCache`（上限 **256 条 / 512 KiB**，单条上限 64 KiB，仅存原始 `float[]`/`byte[]`，绝不持有 `Layout`/`View`/`Context`，支持 `OFF`/`VERIFY`/`ON` 三态自动校验），在 `NativeWorkspaceShell.trimUiCaches()` 时彻底释放。
3. **`PrecomputedText` 安全守卫**：`ParagraphTextView.setRichContent()` 严格验证 `Build.VERSION.SDK_INT >= 28 && precomputed instanceof PrecomputedText pt && pt.getParams().equals(getTextMetricsParams())` 后才注入，彻底杜绝主线程 `IllegalArgumentException`。

---

## 五、120/144Hz IME 键盘动画物理

传统 `adjustResize` 在软键盘弹起/收起动画的每一帧都会改变窗口高度，迫使复杂的 `RecyclerView` + 输入区在 120/144Hz 下连续触发十余次全树 `measure` + `layout`，肉眼可见掉帧与列表跳动。HachiNeo 在 `ui/shell/NativeKeyboardHelper.java`（428 行）中落地了全 GPU 平移动画物理状态机：

### 1. API 分级与底部导航条剥离

- **API 26–29 兜底**：`AndroidManifest.xml` 保留 `adjustResize`，由 `attachLegacy()` 在 root 吸收系统栏与刘海屏 insets，并向业务 `InsetsListener` 传零避免重复撑高输入区。
- **API 30+ 零重排通道**：运行期动态设置 `window.setSoftInputMode(SOFT_INPUT_ADJUST_NOTHING)` + `window.setDecorFitsSystemWindows(false)`，并配置透明状态栏/导航栏（消除双色接缝）。
- **剥离系统手势条防二重抬升**：系统上报的 `ime.bottom` 包含底部导航栏高度；净键盘顶起高度严格经 `computeImeLiftBottom(sysBottom, imeBottom) = Math.max(0, imeBottom - Math.max(0, sysBottom))` 计算，系统安全区则由 `InsetsListener` 单独路由至顶栏、抽屉与输入区底部留白。

### 2. `ImeAnimController` 核心状态机（动画帧 0 Layout，结束帧 1 次落位）

```mermaid
stateDiagram-v2
    [*] --> Resting : paddingBottom = basePad, ty = 0
    Resting --> PreAnimPending : onApplyInsets(lift != pad) 且开动效，挂 80ms settleTask
    PreAnimPending --> Resting : 80ms 内未触发动画，settleTask 兜底落 padding
    PreAnimPending --> Animating : onPrepare(animToken) 取消 settleTask 并锁定 activeAnim
    Resting --> Animating : onPrepare(animToken)
    Animating --> Animating : onStart / onProgress 仅改 GPU translationY (0 layout / 0 GC)
    Animating --> Resting : onEnd(animToken, latestLift) 归零 translationY 后一次性落 paddingBottom
```

关键物理与真机兼容设计：
1. **精准列表跟随比例（`computeImeListLiftPx`）**：
   - **短对话**（消息底部位于键盘上方）：`listLift = 0`，键盘平滑上滑而上方短对话纹丝不动；
   - **部分重叠对话**：仅抬升 `lastBottomPx - (rvHeightPx - span)`，恰好把末条消息贴齐输入区上缘；
   - **长对话贴底**：`listLift = span`（1:1 跟随输入区平滑上推）；
   - **收起扣除贴底容差**：收起时从 `span` 扣除 `remainingBelowPx`，防止用户在 320dp 贴底容差内微上滑后收键盘发生倒跳；
   - **折叠屏桌面态换算**：通过 `scaleListLiftForProtectedSpace()` 按底部留白扣除后的有效压缩跨度反推等效比例，避免二次缩小时视觉失真。
2. **收起单次重排零坠落**：收到预动画关闭信号 `onApplyInsets(0)` 时不立刻缩减 `paddingBottom`，而是先挂 `PRE_ANIM_SETTLE_DELAY_MS = 80L` 防抖兜底；一旦进入关闭动画 `configurePhase(target < pad)`，立刻落位目标小 `paddingBottom` 并同帧施加 `-delta` 的 `translationY` 补偿，后续每帧平滑递减到 `0`，全程最多 1 次重排且视觉 0 闪烁。
3. **HyperOS 与异常事件流加固**：
   - 兼容部分 ROM 缺失 `onApplyWindowInsets` 或 `bounds=(0, 0)`：在 `onProgress` 中按 `curLift` 单调渐进重估；
   - 兼容弹簧过冲（如 `828 → 860 → 828`）：`emitTranslation` 实时跟踪 `curLift` 不截断回弹；
   - 兼容开↔关中途反向打断（未收到旧 `onEnd` 即触发新 `onPrepare`）：通过 `interruptedListRatio` 与 `activeAnim` token 隔离，保证打断瞬间列表平滑反滑、过期动画 `onEnd` 绝不踩坏新动画。
4. **纯 JVM 物理回归验证（`android/tests/ha/chi/neo/ui/shell/NativeKeyboardImeAnimTest.java`）**：在 `sh scripts/java-tests.sh` 中运行 **23 组确定性几何/时序用例**（含真实模拟 `RecyclerView` 缩高与 `scrollOffset` 反馈的 `PhysicsHost`）以及 **5,000 轮随机物理状态机 Fuzzer**（固定种子 `20261210L`，断言：零输入框瞬移、短对话零误抬、动画结束必归零）。

---

## 六、10 条横向视觉巡检清单（每次改版 / 新皮肤上线前必核）

对任何新建或改版的原生组件、弹窗、Block、皮肤令牌或网关排版路径，上线前逐项核对以下 10 条：

1. **双轨字体与去边距**：非 AI 正文全部使用 `theme.uiTypeface`；所有单行文本、胶囊、Badge、Chip、按钮、列表标题、工具/子代理头部是否均已调用 `setIncludeFontPadding(false)`？单行输入是否避开 `setLineSpacing` 拉偏光标？
2. **字号、字重与语义色**：对照 `gateway/web/style.css` 核对 `uiSp()`/`readSp()` 字号、`size-adjust`（`0.93f`/`0.96f` vs 系统/用户字体 `1.0f`）、字重（`500` vs `700`，无双层假粗）、透明度以及语义色（`accent`/`ok`/`warn`/`err`/`fgMuted`/`fg3Decor`）？
3. **圆角、描边、去弯钩与去卡套卡**：圆角与描边是否统一经 `SkinRules` 获取？是否消灭了双圆角 `LayerDrawable` 错位弯钩、重复左竖线、多余外框、人为 `minHeight` 膨胀与过度消息间距？
4. **阴影、裁切与贴底穿透**：需要阴影的浅色悬浮控件是否在 API 28+ 经 `ThemeDialogHelper.applyLowElevation` 设置浅色 `Spot`/`AmbientShadowColor`？阴影子控件父容器是否开启 `clipChildren=false` / `clipToPadding=false`？Bottom Sheet 是否经 `prepareBottomSheetDialog` 穿透消费 `insetB`？
5. **安全区与响应式列宽**：顶栏/抽屉头部顶部安全区是否扣减 `6dp`（对齐 `--safe-tt`）？宽/窄屏分支是否按聊天内容列宽判定？长文案分段按钮是否可横滚而非 `weight=1f` 硬截断？多图网格是否遵守 `min(85%, 680dp)`？
6. **交互层级、焦点与默认态**：是否还原了 Web 原位 Popover / 贴底 Sheet / 原地手风琴而非盲目升级居中黑罩模态框？`EditText` 光标是否绑 `theme.accent` 且初始 `clearFocus()`？默认展开/折叠态与持久标记是否与 Web 一致？
7. **空态、流式态与中断态**：无部分数据时是否误藏已有有效信息（如仅有 `compactLine` 时不应隐藏 `#ctxbar`）？空转被中断回合刷新后是否完整保留？后台运行中的工具/子代理是否保持进行态而不提前标“完成”？
8. **图标、数值与格式化**：矢量图标是否已在 `res/drawable/ic_*.xml` 与 `NativeHostBridge.drawableId()` 同步登记？数值取整（`>= 9950` 整数 `k`）、耗时小数（`fmtDur`）、思考字数缩写（`fmtChars`）、千分位与 `~` 是否与 Web 逐字一致？
9. **零 GC 排版与 144Hz IME 物理**：`onDraw` 是否 0 对象分配、禁用 `PathIterator` / `setTextIsSelectable` / `notifyDataSetChanged`？涉及输入区/列表高度变化时是否兼容 `NativeKeyboardHelper` GPU 平移且不破坏 `NativeKeyboardImeAnimTest`？
10. **4 皮肤 × 10 语言 × 红线门禁**：是否零皮肤名硬编码、验证过 `shise`/`native`/`qiusuo`/`zhuyue` 深浅 8 态无回退？新增文案是否同步 9 份 `android/assets/i18n/java-*.json`（+ 简体中文 = 10 语言）？是否全部通过 `native-lint.mjs`、`java-tests.sh`（含 `ThemeContrastTest` / `OklchMonetTest` / `NativeKeyboardImeAnimTest`）与 `scripts/contrast.mjs`？
