# Android 120/144Hz 原生性能工程与调优实录

> **历史专题复盘快照**：本文记录当时阶段的工程架构与指标快照；现行规范、子包边界与门禁命令以 [RULES.md](../../RULES.md) 与 [RULES-NATIVE.md](../../RULES-NATIVE.md) 为准。

## English Executive Summary

This document preserves the methodology, Android 17 `framework.jar` bytecode forensics, real-device A/B benchmark data, and architectural boundaries established while tuning HachiNeo's pure-Android native chat UI (`RecyclerView` / `TextView` + custom widgets) for **120/144Hz (8.33 ms / 6.94 ms frame budgets)** on a high-resolution tablet (`Xiaomi M367FC`, Android 17 / SDK 37, `3408×2272`, `density=2.5`, 120Hz).

Key outcomes:
- **Measurement rigor first**: Audited and exposed **9 benchmark distortion bugs** (including unreset PSS high-water marks, 200 ms stale PSS polling, 14 ms stack-sampler `SuspendThread` bias, and `setHasFixedSize(true)` misattributing full layout cost to `ANIMATION_DURATION`), and standardized a same-APK **`OFF / VERIFY / ON`** dual-compute zero-mismatch + reversed interleaved A/B protocol.
- **Three surgical L3 rendering caches**: Landed [ParagraphGeometryCache.java](../../android/java/ha/chi/neo/ui/widgets/ParagraphGeometryCache.java) (`-15.49 ms` median L3 warm `→alt` P95, `245/245` zero mismatch), [CodeEdgeMetricsCache.java](../../android/java/ha/chi/neo/ui/widgets/CodeEdgeMetricsCache.java) (`6,037` zero-mismatch checks, `202→0` draw-time native `measureText`/switch), and [CodeWidthCache.java](../../android/java/ha/chi/neo/ui/widgets/CodeWidthCache.java) (`desired_width` sample share `35.2%→1.4%`, `-2.06 ms` median `codeMeasureMs`), reducing Hell-14 L3 P95 from **`45.5–45.9 ms` → `19.5–28.4 ms`** across 11 full runs with **0 fallbacks, 0 crashes, 0 memory leaks** (3 consecutive runs stabilize at `462.7 → 460.4 → 464.0 MB` post-GC PSS).
- **Cold-scroll & PSS accounting**: Warm scrolling achieves **0 dropped frames** (`p50 3.67 ms / p95 4.67 ms / max 6.68 ms`). Of the `+95.50 MB` first cold-scroll PSS jump, **`+90.96 MB` (95.3%)** is HWUI/Skia graphics buffers and glyph atlases—not a Java leak; `code` block measurement accounts for **55.2%** of total cold-scroll measurement time.
- **Production hygiene**: One-off development A/B analysis scripts and hot-path diagnostic counters were removed from production code during final release polish (`82e4d6c`); the three caches and the 2-argument `awakenScrollBars(int, boolean)` idle-redraw fix remain active in production, while the core stress-test harness is strictly gated behind [NativeTheme.isDevBuild()](../../android/java/ha/chi/neo/ui/theme/NativeTheme.java).

---

## 0. 生产代码留存与封板清理边界

在调优封板打扫阶段，项目对“调优期脚手架”与“长期生产资产”做了清晰切割：

| 类别 | 具体模块 / 资产 | 最终处置 |
|---|---|---|
| **长期留存的生产优化** | [ParagraphGeometryCache.java](../../android/java/ha/chi/neo/ui/widgets/ParagraphGeometryCache.java)、[CodeEdgeMetricsCache.java](../../android/java/ha/chi/neo/ui/widgets/CodeEdgeMetricsCache.java)、[CodeWidthCache.java](../../android/java/ha/chi/neo/ui/widgets/CodeWidthCache.java) | **完整留存并默认 `MODE_ON`**，保留 `OFF / VERIFY / ON` 三态与 `clearCache()` / `trimUiCaches` 释放接入 |
| **静置零重绘根治** | [CodeBlockView.java](../../android/java/ha/chi/neo/ui/widgets/CodeBlockView.java)（`TrackScrollView`）、[TableBlockView.java](../../android/java/ha/chi/neo/ui/widgets/TableBlockView.java) | **完整留存**：覆写 2 参 `awakenScrollBars(int, boolean)` + 用户真实手势门控 `userTouchScroll` |
| **展开向下锚点保护** | [ChatExpandAnchorHelper.java](../../android/java/ha/chi/neo/ui/chat/core/ChatExpandAnchorHelper.java) 及单测 [ChatExpandAnchorTest.java](../../android/tests/ha/chi/neo/ChatExpandAnchorTest.java) | **完整留存**：防止非输入按钮焦点劫持与展开上跳 |
| **核心压测与崩溃诊断骨架** | [NativePerfBench.java](../../android/java/ha/chi/neo/ui/shell/NativePerfBench.java)、[ChaosConsoleUi.java](../../android/java/ha/chi/neo/ui/shell/ChaosConsoleUi.java)、[NativeSettingsEntry.java](../../android/java/ha/chi/neo/ui/shell/NativeSettingsEntry.java) | **由 [NativeTheme.isDevBuild()](../../android/java/ha/chi/neo/ui/theme/NativeTheme.java) 严格门控隔离**：正式 Release 构建零入口、零自启 |
| **一次性 A/B 脚手架与热路径探针** | `CodeMeasureDiag`、`L3DiagCounters`、`IdleScrollTrace`、`L3SwitchDiagTest`、`L4WidthComparisonTest`、`scripts/analyze-*.mjs`、`scripts/compare-*.mjs`、`scripts/native-perf-probe.mjs` | **已从生产仓清理**（`82e4d6c`），避免热路径额外分支与维护负担 |

---

## 1. 严谨测量体系与 9 项压测工具失真纠偏

### 1.1 14 关炼狱压测基准（Hell-14）

所有真机流畅度验收固定在统一基准上运行：
- **真机环境**：Xiaomi M367FC，Android 17（SDK 37），`3408×2272`，`density=2.5`，**120Hz（单帧预算 8.33 ms）**，`qiusuo` 浅色 + 默认 serif，非 debuggable 构建，固定随机种子 `Seed=4575192`（另配对照组 `Seed=7989913`）。
- **14 关覆盖矩阵**：日常高密冷滚动（`cold_scroll_dense`）、密行内代码胶囊滚动（`dense_pills_scroll`）、工具组 50/200 步展开与折叠（`tool_group_expand_50/200`、`tool_group_collapse`）、L1 极速流式 + Abort 防串台、L2 5 万行 ANSI 瀑布、L3 1.2 万行 Diff + 密胶囊 36 ms 连续 60 次秒切、L4 宽度粉碎 + 4 套皮肤明暗连翻 40 次、L7 30 万字单行 + 50 层 Zalgo 毒丸、L8 多指 + 2 MB 输入核弹、L9 低内存三级 Trim 冷恢复、L10 冻结解冻 5000 事件雪崩、以及 1.5 s 静置重绘审计（`idle_zero_redraw`）。

### 1.2 压测工具自身的 9 项测量失真与纠偏

多路字节码审计（详档与原始数据均已提炼沉淀至本文各节）证明：**如果先不修测量尺子，性能优化极容易打偏靶心**。我们在 r9 复核中一次性清查出 9 项 bench 测量失真与 2 项关键事实证伪：

| # | 测量失真 / 误判 | 实证根因 | 纠偏结论与工程规范 |
|---:|---|---|---|
| 1 | `pssPeakMb` 虚高粘滞 | 全局高水位从未按关重置，L3 撞到 `555.62 MB` 后导致后续 6 关全部沿报 `555.62 MB` | 必须按关重置峰值并配合检查点快照拆账 |
| 2 | 200 ms 延迟轮询致 PSS 错账 | `guardLoop` 200 ms 异步轮询导致 `pssBefore/After` 读到过期值（L4 虚报 `+38.6 MB`，140 ms 后 L7 启动前自动回落 `-16.4 MB`） | 关键关口改为同步采样并单独扣除采样开销 |
| 3 | “冷滚动”混入首帧测量且已被预热 | `cold_scroll_dense` / `dense_pills_scroll` 在 `scrollToPosition(last)` 后零帧等待即 `begin()`，首帧混入全屏 measure（`11.68 / 15.52 ms`），且 `baseBlocks` 已被主线程预热 | `scrollToPosition` 后至少等待 1 帧落位，且区分真冷滚、暖滚与清缓存冷滚 |
| 4 | `begin()` 内横幅触发根布局 relayout | `banner.setText()` 修改 `WRAP_CONTENT` 根布局文本导致首帧附带多余 layout | 计时边界内禁止修改外层 HUD 文案布局尺寸 |
| 5 | 跨关残帧串扰 | `OnFrameMetricsAvailableListener` 未按 `VSYNC_TIMESTAMP` / `INTENDED_VSYNC_TIMESTAMP` 去重与边界过滤 | 引入 `VSYNC_TIMESTAMP` 去重并过滤跨关残帧 |
| 6 | 黑盒栈采样器偏置与反噬卡顿 | `ChaosBlackbox` 睡 10 ms 且门限 `>=14 ms`：盲区覆盖 `8.33–13.9 ms` 掉帧、系统性偏向帧尾 `onDraw`，且 `mainThread.getStackTrace()` 在 L3 引发 **125 次 ART `SuspendThread`** 反而加重卡顿 | 正式 A/B 与日常运行默认关闭栈采样，仅在定向诊断开关下启用 |
| 7 | `scrollBy` 不触发 `GapWorker` | 字节码证实 `scrollBy` 不触发 `GapWorker.postFromTraversal()`（仅 `fling()` 触发），与真实手指甩动存在预取差异 | 报告中显式区分合成步进与真实 `fling()` 语义 |
| 8 | L9 Trim 绕过渲染器与死代码 | L9 直接调用 `act.onTrimMemory()` 绕过 `WindowManagerGlobal` / `HardwareRenderer.trimMemory()`，且 `notifyTrimMemory()` 为死代码 | 解释 L9 仅测 Java 侧缓存释放，不代表系统级 GPU 内存回收 |
| 9 | 小样本百分位失真 + 伪 `Profileable` 标签 | `tool_group_collapse`(n=3)、L7(n=5)、L10(n=3) 样本过小导致 `p90=p95=p99=max`；且清单无 `<profileable>` 却硬编码打印 `"Release/Profileable"` | 对小样本关不以单次 P95 定性，需连跑复核并补齐 `<profileable android:shell="true"/>`（dev 包） |

> 同期证伪两项早期误判：① L7 的 30 万字毒丸构造严格在 `h.begin()` 之前执行，其 `26.61 ms` 峰值来自 3 个未预热毒丸块首帧同步 bind+measure；② L4（`l4_layout_theme_shred`）每轮同时切 4 皮肤、翻明暗、13/20 轮 `sans↔serif` 切字、20/20 轮改 80 行抽屉宽度并写 4 次 `SharedPreferences`，并非单纯换色开销。

### 1.3 同包 `OFF / VERIFY / ON` 与反序交错 A/B 验收规程

为了杜绝“靠肉眼感觉优化”与跨会话 CPU 频率漂移，三刀缓存全部执行同一套铁律：

1. **三态开关内置同一 APK**：每个缓存同时提供 `MODE_OFF`（纯原路径）、`MODE_VERIFY`（命中时双算原路径并逐字段比对，发现 1 次错配即记录详情并回退原路径）、`MODE_ON`（真实启用缓存）。
2. **双算零错配准入门槛**：任何缓存必须先在 `VERIFY` 模式下取得 **0 错配**（涵盖像素坐标、整数宽度、样式边界与双全新 ViewHolder 合成场景），否则严禁切 `MODE_ON`。
3. **同进程、同 Seed、反序交错 A/B**：在同一会话内以 `OFF/ON`、`ON/OFF` 对称交错跑多对样本，剔除冷预热轮，确保探针开销在两臂完全一致，只以配对差值中位数与全对一致性（如 `3/3` 全降）判定真实收益。

---

## 2. Android 17 `framework.jar` 字节码级 5 大深坑实录

在排查 Android 17（SDK 37）与 `recyclerview-1.4.0` 的异常指标时，仅靠上层日志和直觉多次产生误判；最终全部通过反编译比对设备 `framework.jar` 与 `RecyclerView` 字节码一锤定音。

### 深坑 1：纯原生冷启误调 `guardServiceWorkers()` 提前拉起 Chromium 进程

- **现象**：纯原生聊天冷启动后，Java 堆仅 `10–17 MB`，但进程基线 PSS 却高达 `320–420+ MB`。
- **字节码与源码根因**：[MainActivity.java](../../android/java/ha/chi/neo/MainActivity.java) 在 `onCreate()` 中无条件调用了 `guardServiceWorkers()`，后者直接执行 `ServiceWorkerController.getInstance()`。该方法会立即初始化整套系统 Chromium WebView 运行时并映射其动态库，即使当前会话全程仅使用纯原生聊天、从未打开任何隔离 WebView 面板。
- **架构权衡与现状**：在 P4 单包转正后，`MainActivity` 统一承载原生工作台与隔离 WebView Surface（设置、文档查看器、终端等），当前仍保留在 `onCreate()` 中提前挂好 Service Worker 安全拦截以坚持安全默认（fail-closed）；若后续追求极致纯聊天冷启内存，可将 `guardServiceWorkers()` 改为在首个 WebView 创建前通过一次性幂等门控懒注册（同时保证在任何 `new WebView(...)` 之前必先执行）。

### 深坑 2：`RecyclerView.setHasFixedSize(true)` 导致 Layout 耗时全部归账进 `ANIMATION_DURATION`

- **现象**：在 `l3_huge_diff_switch`、`tool_group_expand_50`、`l7` 等关卡的 `FrameMetrics` 中，出现极反直觉的分布——`peakAnimMs` 高达 `16–18+ ms`，而 `peakMeasureMs` 却只有 `1–2 ms`，一度让人误以为存在隐形属性动画。
- **字节码真相**：`NativeChatView` 与 `NativePerfBench` 均设置了 `rv.setHasFixedSize(true)`。反编译 `recyclerview-1.4.0.jar` 证实：`setHasFixedSize(true)` 会让 `RecyclerViewDataObserver.triggerUpdateProcessor()` 走 `ViewCompat.postOnAnimation(mUpdateChildViewsRunnable)`，挂在 Choreographer 的 **`CALLBACK_ANIMATION`** 阶段执行！于是整个 `dispatchLayout()`（包含 `createViewHolder`、`onBindViewHolder`、`measureChild`、`layout`）的耗时全部被 Android `FrameMetrics` 记账到了 **`ANIMATION_DURATION`** 中，而正常 traversal 的 `LAYOUT_MEASURE_DURATION` 几乎为空。
- **经验教训**：分析 `RecyclerView` 帧拆账时，绝不能凭 `ANIMATION_DURATION` 望文生义去排查动画，必须核实 `setHasFixedSize(true)` 是否将布局工作搬进了动画回调槽。

### 深坑 3：`HorizontalScrollView` 的 2 参 `awakenScrollBars(int, boolean)` 绕过 0 参覆写引发 29 帧静置空转

- **现象**：`idle_zero_redraw` 静置 1.5 秒审计持续出现 **29 帧空转重绘**，即便已在 `CodeBlockView.TrackScrollView` 中给 `onAttachedToWindow()` 加了 `suppressInitialAwaken` 并覆写了 0 参 `awakenScrollBars()`。
- **Android 17 `framework.jar` 字节码取证**：
  1. `View.dispatchAttachedToWindow()` 在 `@00e2` 调用 `onAttachedToWindow()`（此时**并不会**唤醒滚动条，导致原有的 `suppressInitialAwaken` 全程空转）；
  2. 随后在 `@0117` 调用 `onWindowVisibilityChanged(VISIBLE)`、在 `@0125` 调用 `onVisibilityAggregated(true)`，两者触发 `initialAwakenScrollBars()`，而该方法**直接调用 2 参重载 `awakenScrollBars(scrollBarDefaultDelayBeforeFade * 4, true)`**，完全绕过了 0 参 `awakenScrollBars()`！
  3. 更隐蔽的是：`View.awakenScrollBars(int, boolean)` **根本不检查内容是否超出视口**；1200 ms 延迟到期后进入 250 ms `FADING` 阶段（120Hz 下正好约 29–30 帧），`View.onDrawScrollBars` 即使 `extent >= range` 画出 0 像素，仍每帧无条件调用 `invalidate(bounds)`！
  4. 同款 Bug 同时潜伏在继承 `HorizontalScrollView` 的 [TableBlockView.java](../../android/java/ha/chi/neo/ui/widgets/TableBlockView.java) 中。
- **最终根治方案**：
  - 在 [CodeBlockView.java](../../android/java/ha/chi/neo/ui/widgets/CodeBlockView.java)（`TrackScrollView` 同时覆写 0 参与 2 参 `awakenScrollBars`）与 [TableBlockView.java](../../android/java/ha/chi/neo/ui/widgets/TableBlockView.java)（覆写 2 参 `awakenScrollBars(int, boolean)`）中统一收口；
  - 仅在用户真实横向手势/滚轮交互（`onInterceptTouchEvent` 横滑超 `touchSlop` 且 `canScrollHorizontally`、`onTouchEvent(MOVE)`、`onGenericMotionEvent`）将 `userTouchScroll = true` 后才允许唤醒，在 `onAttachedToWindow()`、复用 `releaseForRecycle()` 与换块 `bind()` 时立即复位为 `false`，彻底消除静置空转，且避免固定 600 ms 定时器在长代码 fling（1–2.5 s）时中途截断滚动条。

### 深坑 4：`FontFamily.Builder` 不能按文件名复用 `Font` 的真相与共享 `FontFamily` 修复

- **误区**：在内存审查中曾有人提议在 [NativeFontLoader.java](../../android/java/ha/chi/neo/ui/theme/NativeFontLoader.java) 里“按字体文件名缓存并复用 `android.graphics.fonts.Font` 实例”以减少 CJK 字体占用。
- **AOSP 约束真相**：`Font` 对象在 `Font.Builder.build()` 时已将 `FontStyle(weight, slant)` 不可变固化。若对同一文件（如 `hei-500.otf` 映射到 500 和 600，或 `song-600.otf` 映射到 600 和 700）复用同一个 `Font` 实例传入 `FontFamily.Builder.addFont()`，框架会因重复 `FontStyle` 直接抛出 **`IllegalArgumentException`** 崩溃！
- **正确做法**：
  - 禁止跨不同 `FontStyle` 复用 `Font` 对象；
  - 正确的低内存共享粒度是 **`FontFamily` 级**：在 `sans` 与 `mono` 字体回落链之间共享同一个不可变 `FontFamily hei` 实例（避免重复加载多份约 2 MB 的 CJK `SkTypeface` 并让 HWUI 共享字形图集），同时借助 Minikin 最近字重匹配机制省略多余的 weight-700 重复声明（当前 `NativeFontLoader` 中 `loadBundledMono` 仍独立构建 `hei`，共享该 `FontFamily` 为零风险的后续内存速赢项）。

### 深坑 5：为何主动撤回 `ParagraphRenderCache` 自绘文本层、回归系统 `TextView` 管线

- **弯路复盘**：早期探索阶段曾引入 `ParagraphRenderCache` / `fastDisplayMode`（缓存共享 `StaticLayout` 与 `RenderNode` 绕过 `TextView` 直接在 `Canvas` 上自绘正文）。短期虽压低了部分合成指标，但很快暴露出三类难以接受的工程代价：
  1. **视觉与几何漂移**：行内代码胶囊边距、字体行高与多语言混排细节与原生 `TextView` 产生肉眼可见偏差；
  2. **双管线维护爆炸**：文本选择、链接点击、无障碍、深浅主题换肤与 Android 新版本文本引擎特性（如 Android 17 的测量缓存标志）必须在自绘层重复实现一遍；
  3. **长尾风险不可控**：跨 ViewHolder 共享 `StaticLayout`/`RenderNode` 极易引入生命周期与硬件渲染上下文耦合风险。
- **架构定型**：我们在提交 `2b83e89` **果断彻底撤回 `ParagraphRenderCache` 与 `fastDisplayMode`**，并在 [SmoothnessPerfRegressionTest.java](../../android/tests/ha/chi/neo/SmoothnessPerfRegressionTest.java) 中写入硬性红线断言（严禁重新引入 `ParagraphRenderCache` / `fastDisplayMode` / `RenderNode` 自绘层），转而坚定回归 Android 原生 `TextView` 管线，在其外围以**零 Android 对象持有、纯几何/数值型、双算 0 错配**的精准缓存解决真实热点。

> 附注：字节码复核还确认了两项重要辅助事实——① `HorizontalScrollView.measureChildWithMargins()` 会强制向子 View 传递 `MeasureSpec.UNSPECIFIED` 并彻底忽略 `lp.width`，因此代码块定宽优化必须在 `CodeTextView.onMeasure()` 内部改写 `MeasureSpec.EXACTLY`（这正是下文第三刀 `CodeWidthCache` 的落地支点）；② `ParagraphTextView.onDraw` 热点栈中的 `MeasuredText$Builder` 在 Android 17 `classes4.dex` 中仅由 `MeasuredParagraph` 触发，印证该路径本质是 `mLayout == null` 拖到绘制期才补建布局。

---

## 3. L3 渲染缓存“三刀”设计与真机实测数据

围绕高密切换（L3：1.2 万行 Diff + 密集行内代码胶囊 36 ms 连续 60 次秒切）与高频复用场景，我们在原生 `TextView` 管线之上落地了三把精准“手术刀”，全部由纯 JVM 单元测试与真机 `VERIFY` 双算把关。

### 3.1 三刀设计总览

| 优化刀次 | 生产类与单测 | 核心原理 | 缓存键与预算 / 失效策略 | VERIFY 双算校验 | 真机配对 A/B 收益 |
|---|---|---|---|---|---|
| **第一刀** | [ParagraphGeometryCache.java](../../android/java/ha/chi/neo/ui/widgets/ParagraphGeometryCache.java)<br>[ParagraphGeometryCacheTest.java](../../android/tests/ha/chi/neo/ui/widgets/ParagraphGeometryCacheTest.java) | 缓存纯布局空间下的行内代码胶囊矩形（`float[] rawPills` + `byte[] pillFlags`）与链接下划线坐标（`float[] rawLinks`）；绝不持有 `Layout`/`View`/`TextPaint`/`Context`，使用端仅叠加 `padL/padT/viewHeight` 钳位回填 | 键涵盖精确文本/Span、`codeRanges`、`linkSpans`、宽高/行数/对齐/间距/断行/字体/字号/字距/locale 等全套排版指纹；**256 条 + 512 KB** 双预算 LRU（单条上限 64 KB、文本上限 8,192 字）；接入 `trimUiCaches` 全清 | `245 / 245` 真实命中 **0 错配**（容差 `0.005 px`） | L3 暖 `→alt` 首帧 P95 **3/3 全降**，配对中位 **`-15.49 ms`**；每切 `getPrimaryHorizontal` **`216 → 0`**、几何内边宽测量 **`978 → 0`** |
| **第二刀 A** | [CodeEdgeMetricsCache.java](../../android/java/ha/chi/neo/ui/widgets/CodeEdgeMetricsCache.java)<br>[CodeEdgeMetricsCacheTest.java](../../android/tests/ha/chi/neo/ui/widgets/CodeEdgeMetricsCacheTest.java) | `ThreadLocal<ThreadState>` 线程局部零锁缓存行内代码边缘单字测宽与绘制 `Paint`；`ExactMetricTable` 用全字段精确比对（含归一化 `-0.0f` 的非零 `letterSpacing`）取代 32 位哈希杜绝碰撞，底层 256 槽无装箱扁平 `CharAdvanceTable`；异构 `Paint`（shader/shadow/variation 等）自动走副本回退 | 单线程 256 槽 O(1) 复位表，任意度量态字段变更即递增代号清表；精确保留 `max(0, Math.round(leadPx + w + trailPx))` 与 `fakeBold` 继承语义 | `6,037` 次 VERIFY **0 错配** | L3 暖 `→alt` 绘制期原生 `measureText` **`202 → 0`/切**；暖 `→alt` 首帧 P95 **3/3 全降** **`-1.23 / -1.48 / -0.74 ms`** |
| **第二刀 B1** | [CodeWidthCache.java](../../android/java/ha/chi/neo/ui/widgets/CodeWidthCache.java) + [CodeBlockView.java](../../android/java/ha/chi/neo/ui/widgets/CodeBlockView.java)<br>[CodeWidthCacheTest.java](../../android/tests/ha/chi/neo/ui/widgets/CodeWidthCacheTest.java) | 保守缓存 `TextView.onMeasure(UNSPECIFIED, hSpec)` 产出的最终 `getMeasuredWidth()`；命中后在 `CodeTextView.onMeasure` 中以 `MeasureSpec.EXACTLY` 传入缓存宽度，跳过 `Layout.getDesiredWidthWithLimit()` 逐行求宽 | 键包含精确 `String.equals` 切片文本 + 25 项完整排版、compound padding 与 `min/max/ems` 宽度约束（绝不靠长度+hash 近似）；**128 条 + 512 KB** 双预算 LRU（单条上限 32,768 字）；接入 `CodeBlockView.clearCache()` | `10 / 10` 双全新 holder 合成校验 + `38 / 38` 真实 L3 校验 **0 错配** | `desired_width` 采样占比 **`35.2% → 1.4%`**；暖 `→diff` `codeMeasureMs` 中位 **`-2.06 ms`**，首帧 P50/P95 **3/3 全降**（中位 **`-0.98 / -0.84 ms`**），暖 `→base` 首帧 P95 中位 **`-1.07 ms`**（扣除绘制净回升后的净收益） |

### 3.2 11 轮 14 关炼狱真机横评趋势（Xiaomi M367FC / Android 17 / 120Hz）

全部 11 轮实测记录均保持 **`fallbacks=0`、崩溃=0、乱码=0、串台=0**（表中各关数值均为 P95 ms）：

| 轮次 / 版本与冷热 | Seed | 温度 | 红/黄 | `cold` | `pills` | `tg50` | `tg200` | `tgCol` | `L1` | `L2` | **`L3 (P95 / >8ms)`** | `L4` | `L7` | `L8` | `L9` | `L10` | PSS (基→峰→末 MB) |
|---|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---|---:|---:|---:|---:|---:|---|
| 1. 基线前 | 4575192 | 33.6°C | 10R/1Y | 14.5 | 7.3 | 14.8 | 9.9 | 18.0 | 8.0 | 7.5 | **45.9** (76/102) | 35.0 | 34.1 | 26.7 | 9.8 | 20.8 | `337.5→491.3→467.4` |
| 2. **冻结基线** | 4575192 | 32.0°C | 9R/2Y | 16.3 | 6.9 | 16.8 | 12.6 | 20.1 | 7.7 | 6.4 | **45.5** (78/102) | 40.2 | 25.6 | 26.7 | 10.4 | 11.9 | `326.9→484.0→459.8` |
| 3. 仅刀 1 ON | 4575192 | 28.6°C | 6R/5Y | 8.5 | 6.4 | 11.9 | 8.6 | 15.3 | 5.9 | 8.0 | **21.2** (65/102) | 36.9 | 32.5 | 20.8 | 12.2 | 12.0 | `333.0→475.3→451.3` |
| 4. 刀 1+2A 连跑 #1（冷） | 4575192 | 26.4°C | 11R/2Y | 14.6 | 11.8 | 17.7 | 12.5 | 16.5 | 10.2 | 11.1 | **25.4** (91/102) | 37.5 | 22.9 | 28.0 | 8.0 | 19.2 | `339.4→486.4→462.7` |
| 5. 刀 1+2A 连跑 #2（热） | 4575192 | 26.4°C | 10R/3Y | 8.7 | 12.7 | 14.0 | 12.3 | 17.6 | 9.9 | 10.8 | **26.1** (90/102) | 26.5 | 25.4 | 26.8 | 5.1 | 11.4 | `351.2→484.4→460.4` |
| 6. 刀 1+2A 连跑 #3（热） | 4575192 | 26.4°C | 8R/2Y | 12.4 | 8.0 | 15.5 | 11.4 | 15.7 | 9.5 | 8.0 | **25.4** (94/102) | 25.7 | 22.5 | 28.1 | 6.7 | 4.8 | `374.7→488.4→464.0` |
| 7. 刀 1+2A 换种子对照 | **7989913** | 26.4°C | 6R/5Y | 9.7 | 7.5 | 11.4 | 10.3 | 12.8 | 7.6 | 6.8 | **19.5** (65/102) | 20.0 | 26.3 | 15.0 | 9.8 | 15.9 | `339.0→479.0→452.1` |
| 8. 刀 1+2A 正式版 | 4575192 | 29.1°C | 9R/2Y | 14.3 | 8.2 | 15.2 | 9.4 | 18.6 | 8.7 | 7.5 | **26.9** (93/102) | 28.6 | 25.2 | 20.3 | 6.2 | 14.4 | `366.4→494.6→470.8` |
| 9. 刀 1+2A ON / B1 OFF | 4575192 | 29.5°C | 10R/2Y | 13.5 | 8.2 | 15.7 | 10.9 | 16.8 | 8.5 | 8.5 | **26.3** (89/102) | 42.5 | 22.1 | 25.4 | 8.0 | 18.6 | `334.0→484.1→460.0` |
| 10. **三刀全 ON #1（冷）** | 4575192 | 29.8°C | 9R/2Y | 15.9 | 6.8 | 11.3 | 9.8 | 11.4 | 7.7 | 7.3 | **28.4** (98/102) | 41.5 | 39.2 | 30.8 | 8.3 | 21.4 | `323.5→480.3→456.3` |
| 11. **三刀全 ON #2（热）** | 4575192 | 29.8°C | 8R/4Y | 14.0 | 10.0 | 16.2 | 10.7 | 11.7 | 9.0 | 7.5 | **26.8** (95/102) | 27.9 | 21.7 | 26.1 | 5.3 | 14.9 | `358.5→488.9→464.7` |

### 3.3 11 轮大数据揭示的 4 条关键工程结论

1. **L3 尾延迟收益稳固，缓存边际收益已清晰见底**：基线 2 轮稳定在 **`45.5–45.9 ms`**，落地三刀后 9 轮全部压进 **`19.5–28.4 ms`**（稳定削去 **17–25 ms**）；同时单刀中位收益呈典型收敛曲线（`-15.5 → -1.2 → -0.9 ms`），剩余耗时主体已是 Android 底层 `Canvas.drawTextRun` 与 `StaticLayout` 原生整形/断行，继续在应用层叠复杂缓存投入产出比极低。
2. **连续复跑直接证伪内存泄漏**：同进程 3 连跑（轮次 4→5→6）GC 后末态 PSS 为 **`462.7 → 460.4 → 464.0 MB`**，三刀全开 2 连跑（轮次 10→11）为 **`456.3 → 464.7 MB`**，严格收敛在 ~460 MB 稳态平台，零线性增长趋势。
3. **L4 / L7 / L10 的飙高属于冷启载入与小样本方差**：L4 首遍冷载 4 套皮肤与字体管线耗时 `36.9–42.5 ms`，同进程第 2/3 遍即稳定回落 `25.7–28.6 ms`；L7（n=5）与 L10（n=6–8）在复跑中立即回落（L10 在热态跑出 `4.8 ms` 全绿）。
4. **跨会话系统时钟/调度漂移决定必须采用同会话交错 A/B**：完全相同的代码与调用计数在不同时间窗口下（如轮次 3/7 vs 轮次 4/10），连未改动的 GPU 耗时都会从 `~2.1 ms` 漂移到 `~3.3 ms`，直接影响 `8.33 ms` 阈值线附近的超预算帧数。

---

## 4. 冷滚动诊断与内存 PSS 拆账

为彻底回答“日常滑动究竟卡不卡”以及“首次冷滚 `+96 MB` PSS 到底涨在了哪里”，我们在同一台 Xiaomi M367FC（Android 17 / 120Hz / `Seed=4575192`）上运行了 5 阶段专项冷滚排账基准。

### 4.1 5 阶段冷/暖滚动实测对比

| 阶段 | 帧数 | P50 (ms) | P90 (ms) | P95 (ms) | P99 (ms) | Max (ms) | >8.33ms 帧 | Jank % | PSS 前→后 (MB) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| 1. 真实首滚（探针 ON） | 120 | 5.63 | 8.69 | 10.12 | 16.31 | 17.80 | 13 | 10.83% | `362.83 → 457.45` |
| 2. 紧接暖滚（探针 ON） | 120 | 4.62 | 7.12 | 8.26 | 13.98 | 17.25 | 5 | 4.17% | `457.50 → 458.65` |
| 3. **暖滚对照（探针 OFF）** | 120 | **3.67** | **4.40** | **4.67** | **6.51** | **6.68** | **0** | **0.00%** | `459.02 → 460.00` |
| 4. 清缓存冷滚（探针 OFF） | 120 | 3.71 | 6.29 | 7.12 | 11.36 | 14.04 | 2 | 1.67% | `435.16 → 438.63` |
| 5. 清缓存冷滚（探针 ON） | 120 | 3.74 | 5.61 | 6.16 | 12.29 | 12.84 | 3 | 2.50% | `439.01 → 441.56` |

核心结论：**关闭诊断探针后的日常暖滚动达到 120Hz 全程 0 掉帧**（`p50 3.67 ms`、`p95 4.67 ms`、`max 6.68 ms`，连 `>7 ms` 与 `>8.33 ms` 帧数均为 0，全部落在 8.33 ms 预算内）；清应用级缓存后的二次滚动 P95 仍稳定绿灯（`7.12 ms`）。

### 4.2 首次冷滚 `+95.5 MB` 内存 PSS 精确拆账

比对 `pre_cold` 与 `post_cold` 以及后续 `post_gc` / `post_trim_gc` 的系统 `Debug.MemoryInfo` 分类统计：

| 内存分类 | `pre_cold` (KB) | `post_cold` (KB) | 首滚净增 | 占总净增比例 | `post_trim_gc` (KB) |
|---|---:|---:|---:|---:|---:|
| **Total PSS** | **370,991** | **468,779** | **+97,788 KB (+95.50 MB)** | **100.0%** | **445,299** |
| **Graphics（HWUI/Skia 缓冲与字形图集）** | **241,440** | **334,584** | **+93,144 KB (+90.96 MB)** | **95.25% (≈95.3%)** | **334,584** |
| Native Heap | 53,860 | 56,672 | +2,812 KB (+2.75 MB) | 2.88% | 49,304 |
| Java Heap | 22,824 | 24,568 | +1,744 KB (+1.70 MB) | 1.78% | 8,736 |
| System | 23,155 | 23,207 | +52 KB (+0.05 MB) | 0.05% | 23,259 |
| Private Other | 17,972 | 18,008 | +36 KB (+0.04 MB) | 0.04% | 17,664 |
| Code / Stack | 8,812 / 2,928 | 8,812 / 2,928 | 0 KB | 0.00% | 8,824 / 2,928 |

- **一锤定音**：首次冷滚净增的 `+95.50 MB` 中，**`+90.96 MB`（95.3%）全部来自 Android HWUI/Skia Graphics 显存缓冲、RenderNode 离屏层与首次铺开的字形图集**，而整个应用 Java Heap 仅微增 `+1.70 MB`（经 `trimUiCaches` + GC 后回落至仅 **`8.53 MB` / `8,736 KB`**，三刀几何与代码宽度缓存合计占用仅约 `30 KB`）。这彻底排除了 Java 层对象泄漏嫌疑。

### 4.3 真冷滚 120 帧耗时拆解（create / bind / measure）

在 `cold_diag_true_cold` 120 帧全量主线程分项统计中：
- **阶段汇总**：`create` 32 次 / **`17.772 ms`**、`bind` 83 次 / **`15.142 ms`**、`measure` 89 次 / **`12.109 ms`**（其中滚动期 `measScroll` 75 次 `10.680 ms` + traversal 期 `measTrav` 14 次 `1.429 ms`）、`layout` **`1.717 ms`**。
- **按块类型热力拆解**：

| 块类型 | `create` (次 / ms) | `bind` (次 / ms) | `measure` (滚动 + traversal ms) | 合计 (ms) | 说明 |
|---|---:|---:|---:|---:|---|
| **`code`（代码块）** | 2 / 2.928 | 4 / 0.852 | **5.921 + 0.760 = 6.681** | **10.461** | **独占全部测量耗时的 55.2%（占滚动测量的 55.4%）**，单块冷测峰值 `2.428 ms`（`cc-10`） |
| `para_user` | 3 / 1.794 | 8 / 2.027 | 1.707 + 0.108 = 1.815 | 5.636 | 气泡段落创建与测量 |
| `msg_footer` | 7 / 3.113 | 18 / 2.023 | 0.155 + 0.010 = 0.165 | 5.301 | 高频轻量底栏首次 inflate 累积 |
| `para_heading` | 3 / 2.158 | 8 / 1.693 | 0.471 + 0.088 = 0.559 | 4.410 | 标题段落 |
| `para_quote` | 3 / 2.426 | 8 / 1.279 | 0.453 + 0.131 = 0.584 | 4.289 | 引用段落 |
| `tool_group` | 2 / 0.473 | 7 / 2.771 | 0.191 + 0.124 = 0.315 | 3.559 | 工具组头 |
| `paragraph` | 2 / 0.777 | 5 / 2.384 | 0.196 + 0.088 = 0.284 | 3.445 | 正文段落 |
| 其余（`msg_header`/`para_list`/`table`/`divider`） | 10 / 4.103 | 25 / 2.111 | 1.586 + 0.120 = 1.706 | 7.920 | 分散在首滚池冷建期 |

结论极为清晰：暖态滑动已无瓶颈；冷态首滚若未来还要继续削峰，最高 ROI 靶点是**首次未命中 `CodeWidthCache` 时的冷代码块测量（占比 55.2%）**与冷池 `ViewHolder` 的展开前空闲预建。

---

## 5. 展开锚点保护与长工具组内部步长分页设计边界（Future RFC）

### 5.1 展开锚点保护：`ChatExpandAnchorHelper`

展开折叠块（虚拟化工具组、代码块、思考过程、子代理条）时最破坏手感的体验问题不是慢，而是**“向下展开却向上跳屏”**或**“刚点开就被流式输出猛拉回底部”**。[ChatExpandAnchorHelper.java](../../android/java/ha/chi/neo/ui/chat/core/ChatExpandAnchorHelper.java)（含 53 项行为单测 [ChatExpandAnchorTest.java](../../android/tests/ha/chi/neo/ChatExpandAnchorTest.java)）通过三层协同机制彻底解决：

1. **焦点锚点与自动滚屏防劫持（`ChatLinearLayoutManager`）**：
   - 在 `onLayoutChildren` 期间重写 `getFocusedChild()`，仅认可 `EditText`（如权限卡自定义输入框）作为合法焦点锚点；普通按钮（底栏操作键、代码块底部展开键）一律返回 `null`，避免下方按钮接管锚点导致列表向上顶出。
   - 重写 `onRequestChildFocus()` 与 `requestChildRectangleOnScreen()`，同样仅对可编辑输入框放行焦点滚动。
   - 提供 `scheduleAfterNextLayout()`，在 `onLayoutCompleted` 真实落位后再回调重算贴底状态，消除异步测量前误判。
2. **精确像素顶边锚定与底部折叠钳位（`ToggleAnchorState`）**：
   - 按下瞬间按 `blockId`（对虚拟化步骤优先匹配 `ToolStepRowBlock`，再回退 `ToolGroupBlock`）采样 `decoratedTop - paddingTop`；
   - 对底部触发收起的大块（如展开后的长代码块），若顶边已滑出屏幕上方（`topOffset < 0`），通过 `adjustAnchorOffsetPx` 钳位回 `0` 防止收起后视野落空；
   - 通过 `decideToggleCommit()` 保持明确优先级：**首屏滚底与翻旧页前插优先于展开锚点**。
3. **流式自动贴底让权（`userExpandHold`）**：
   - 用户主动展开后置 `userExpandHold = true`，只要下方仍有内容、仍在流式输出或布局尚在途，就暂停 320 dp 自动贴底；
   - 仅当用户主动下滚（`dy > 0`）并贴近真实底部时（`shouldReleaseExpandHoldOnScroll`）才释放恢复贴底。

### 5.2 超长工具组（760 步）内部步长分页设计边界（Future RFC）

在超长会话与 760 步大型工具组调研中，一个常见直觉误区是“原生列表页窗上限 32 页，而 Web 显示窗口只有 8 页，是不是原生整段列表多占了 4 倍内存”。实证源码对照澄清了这一误解：
- Web 的历史“记录”与原生的 `UiBlock` 粒度不同，原生已有后台按游标翻页（每页预算 120 块）、32 页滑窗裁剪（由 [PageWindowReducer.java](../../android/java/ha/chi/neo/ui/model/PageWindowReducer.java) 负责并经 Lean 4 形式化验证）与近期尾页缓存，**不应重写外层原生长列表**。
- 真正缺的是**单个工具组内部的步长分页**：当前原生在展开一个 760 步工具组且缓存未命中时，会对全组 760 条原始记录先执行 `foldRuns` 并生成全部行模型；更甚者，若展开一个「读取 760 个文件」的同类批次，`ToolStepBatchHelper` 会在单个列表项的 `LinearLayout` 内遍历并逐条创建/绑定全部 760 个子行，外层 `RecyclerView` 无法替其回收离屏子行。
- 离线编译对照当前 `ToolStepBatchHelper` 验证（先切最近 40 条原始记录再 `foldRuns`）：

| 760 条输入形态 | 现有全组输入 | 先切最近 40 条再 `foldRuns` |
|---|---|---|
| 760 条连续成功读取 | 1 个摘要行，内含 **760** 个子项 | 1 个摘要行，内含 **40** 个子项 |
| 760 条读取与命令交替 | **760** 个行模型 | **40** 个行模型 |

因此未来落地推荐明确边界：**保留原生长列表、暂不动网关协议、不动虚拟化（`61d9287`）与三刀缓存，只在工具组内部“先按原始时间线记录切页，再执行 `foldRuns`”**（同时注意区分组头「工具成员计数」与翻页「含思考条目的时间线记录计数」两种口径，不可用简单减法拼接文案）。

### 5.3 未来落地必须死守的 5 条不变量

任何后续实现“组内步长分页”的 PR，在合并前必须在单测与真机 A/B 中全部证明以下 5 条不变量：

1. **页起点 / 记录锚点必须进入投影缓存键**：`ChatAdapterDiffHelper` 当前按工具组对象实例（`IdentityHashMap`）缓存投影行列表；若不把当前页起点或锚定记录 ID 纳入缓存键，用户点「更早步骤」后仍会命中同一工具组的旧行列表，出现按钮文案变了、步骤内容纹丝不动的隐蔽故障。
2. **缺失工具 ID 时必须使用全组绝对索引作为兜底键**：步骤缺少稳定 `toolId` 时，备用行键必须基于该记录在**全组原始数组中的绝对下标**，严禁使用页内相对下标 `0..39`，否则翻页后不同记录会复用同一个 key，导致 `DiffUtil` 错位复用与展开态串行。
3. **页外待批权限卡（及失败/预览/定向跳转例外项）不可裁剪**：待确认权限卡、错误态与用户主动跳转的目标步骤绝不能被埋在历史页中不可见；同时，特殊例外项在确认或处理完成后必须退出例外置顶区，防止可见窗口在长任务中悄悄膨胀回全量。
4. **与 `ChatExpandAnchorHelper` 统一协同，绝不另起第二套自动滚动逻辑**：组内初开跟随最新页，用户上翻旧页后即锁定所看记录，流式新步骤到达不得将视野强拉回组底；翻页锚定、按下像素偏移、流式暂停贴底与异步 diff 提交必须复用现有 `ChatExpandAnchorHelper` 状态机。
5. **分页边界严格防越界与并发一致**：先按原始记录做边界钳位再调用 `foldRuns`（确保 `0 / 1 / 39 / 40 / 41 / 760` 全部无越界、首尾页全 ID 可达、零重复与零错序），并在验收测试中强制覆盖三类并发竞态：① 连续翻页时到达新步骤；② 切会话时旧分页提交晚到；③ 组内翻页与外层会话历史向上翻页同时触发。

---

## 延伸阅读

- [正确性工程、红队复盘与形式化验证闭环](./correctness-and-redteam.md)
- [Lean 4.36.0 形式化验证套件索引](../../formal/README.md)
- [内存管理与 `cc-mem` 指南](../memory-management.zh-CN.md)
