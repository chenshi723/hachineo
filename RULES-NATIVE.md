# HachiNeo 原生演进长期工程宪法（RULES-NATIVE）

> **上位根宪法**：全仓通用工程铁律、权威层级与必过交付门禁以 [RULES.md](RULES.md) 为总入口；本文件专管 Android 原生层细则。  
> **生效范围**：`android/java/ha/chi/neo/ui/**`、`android/java/ha/chi/neo/NativeHostBridge.java`、`android/java/ha/chi/neo/MainActivity.java`、`android/res/**`、`android/assets/native-*`、原生网关模块（`gateway/gw/native.mjs`、`gateway/gw/ui-blocks.js`）及 `scripts/native-lint.mjs`。  
> **Web/D 类工具边界**：`gateway/web/` 仅保留 D 类按需工具资源（`pdfjs/`、`office/`、`vendor/`、`xterm*`）、网关多语言词典（`langs.js`、`lang-*.js`）及构建期字体源（`fonts/`，不进 APK）；原生层使用 `Tr.f` `{0}` 占位，并强制执行 `scripts/native-lint.mjs` 静态红线扫描。  
> **技术总地图、宿主边界与视觉规范**：[docs/engineering/native-architecture.md](docs/engineering/native-architecture.md) · [android/java/ha/chi/neo/README.md](android/java/ha/chi/neo/README.md) · [docs/engineering/ui-porting-playbook.md](docs/engineering/ui-porting-playbook.md)。

---

## 一、积木隔离锁（严格无环单向依赖矩阵）

1. **根包门面唯一入口**：`ha.chi.neo.ui.*` 子包不得直接依赖根包遗留类（`Env`、`Fold`、`Tr`、`Share`、`Notify`、`Camera`、`BrowserPane`、`AppConfig`），仅允许通过根包 `public final class NativeHostBridge` 访问。
2. **严格无环单向依赖与单文件行数上限**（由 `scripts/native-lint.mjs` 机器拦截，禁 `import *`、扫 FQCN）：

| 目录（Java 子包） | 职责范围 | 允许依赖的 `ha.chi.neo.*` | 严禁依赖 | 单文件上限 |
|---|---|---|---|---|
| `ui/model/` | 不可变 `record` + 纯 Java `MiniJson` 解码器 + 纯 JVM 策略 | **无** | `android.*`、`androidx.*`、`org.json.*`、`ui/*` 其他包 | ≤ 300 行 |
| `ui/store/` | 单向 `Store<S>`、Selector、主线程派发器 | `ui/model` | 任何 `View`/`ViewHolder`/`Activity` | ≤ 250 行 |
| `ui/theme/` | 3 套皮肤（深浅 6 套主题：拾色/求索/逐月）token、`SkinRules`、`OklchMonet`、字体缓存 | `ui/model`、`NativeHostBridge` | `ui/chat/*`、`ui/net/*` | ≤ 300 行 |
| `ui/net/` | `NativeChatClient`、`NativeSseClient`、`NativePagesClient`、`SettingsCoreClient`、`SettingsOpsClient`、`SettingsProviderClient`、`WorkspaceViewerClient` 等签名网关客户端 | `ui/model`、`ui/store`、`NativeHostBridge` | 任何 `View`/`WebView`/`ui/chat/*` | ≤ 450 行 |
| `ui/widgets/` | 纯展示自绘基础控件（含 `BlockShellFrame`、`ParagraphTextView`、`CodeBlockView`） | `ui/model`、`ui/theme` | `ui/chat/*`、`ui/net/*`、`ui/store/*` | ≤ 550 行 |
| `ui/chat/contract/` | 公共接口（`BlockBinder`、`ImageFetcher`、`BlockActionSink` 等） | `ui/model` | 任何具体实现包 | ≤ 200 行 |
| `ui/chat/blocks/` | 每类 Block 一个独立绑定器 | `ui/model`、`ui/theme`、`ui/widgets`、`ui/chat/contract` | **同级 Block 互调（含同包直接类名与 FQCN）**、`ui/chat/core`、`ui/net` | ≤ 450 行 |
| `ui/chat/core/` | `ChatAdapter`、`SafeBlockBinder`、分页、展开锚点与选字 | `ui/model`、`ui/store`、`ui/theme`、`ui/widgets`、`ui/chat/contract`、`ui/chat/blocks` | `ui/composer/*`、`ui/drawer/*`、`ui/files/*`、`ui/net/*` | ≤ 450 行 |
| `ui/composer/` | 原生 `EditText` 输入区、附件、补全、额度与状态条 | `ui/model`、`ui/store`、`ui/theme`、`NativeHostBridge` | `ui/chat/*`、`ui/files/*` | ≤ 450 行 |
| `ui/drawer/` | 左栏会话抽屉、分组、回收站、搜索、书签 | `ui/model`、`ui/store`、`ui/theme` | `ui/chat/*`、`ui/composer/*` | ≤ 450 行 |
| `ui/files/` | 右栏文件树、Git、压缩包与查看编辑器 | `ui/model`、`ui/theme`、`ui/widgets`、`NativeHostBridge` | `ui/chat/*`、`ui/composer/*` | ≤ 450 行 |
| `ui/pages/` | 中栏 5 个原生管理整页（对话/项目/书签/扩展/用量） | `ui/model`、`ui/store`、`ui/theme`、`ui/net`、`ui/widgets`、`NativeHostBridge` | `ui/chat/*`、`ui/composer/*`、`ui/drawer/*`、`ui/files/*`、`ui/settings/*` | ≤ 450 行 |
| `ui/settings/` | 全窗 9 分类原生设置覆盖层 | `ui/model`、`ui/store`、`ui/theme`、`ui/net`、`ui/widgets`、`NativeHostBridge` | `ui/chat/*`、`ui/composer/*`、`ui/drawer/*`、`ui/files/*`、`ui/pages/*` | ≤ 450 行 |
| `ui/web/` | 无 Cookie `ToolWebPane` 与 D 类孤立工具面板（终端/文档/浏览器/PDF/公式） | `ui/model`、`ui/store`、`ui/theme`、`ui/net`、`NativeHostBridge` | `ui/chat/*`、`ui/composer/*` | ≤ 450 行 |
| `ui/shell/` | 响应式三栏宿主 `NativeWorkspaceShell` 与 `NativeSurfaceCoordinator` 总装配层 | 以上业务面板与 `NativeHostBridge` | — | ≤ 450 行 |

3. **`MainActivity.java` 止血天花板**：总行数 **`≤ 2,200 行`**（与 `scripts/native-lint.mjs` `MAIN_ACTIVITY_MAX_LINES = 2200` 一致）；禁止往 `MainActivity.java` 堆业务 UI，新界面一律放 `ui/*`。
4. **文档规范**：各 `ui/*` 子包放 ≤ 30 行 `README.md`（机器受检）；网关侧原生文档只放 [docs/native-gateway.md](docs/native-gateway.md)，**严禁在 `gateway/gw/` 下新建任何 `.md` 文件**（防 `APP.check()` 误判）。

---

## 二、144Hz 渲染与单块防爆红线

1. **禁止项**：严禁 `notifyDataSetChanged()`、严禁在列表项调用 `setTextIsSelectable(true)` 或 XML 写 `android:textIsSelectable="true"`、严禁使用 API 34+ `PathIterator`（行内代码底框在 `onLayout` 阶段拍平为原始 `float[]`，`onDraw` 0 对象分配且兼容 minSdk 26）。
2. **单块防爆舱**：所有 `UiBlock` 必须实现 `@NonNull String fallbackPlainText()`；所有 Block ViewHolder 外套固定 `BlockShellFrame`，每次 `bind` 强制调用 `resetForBind()` 复位并经 `SafeBlockBinder` 全生命周期熔断保护。
3. **状态订阅**：`Store<S>` 仅挂在 Adapter / 面板 Controller 层，严禁挂 ViewHolder `OnAttachStateChangeListener.onViewDetachedFromWindow` 退订。
4. **纯 JVM 契约**：`ui/model/` 仅使用纯 Java `MiniJson`，严禁引用 `android.*`、`androidx.*`、`org.json.*` 或 `android.util.JsonReader`（`android.jar` 纯 JVM 下均为 `Stub!`）。
5. **禁止空 `catch {}`**：`android/java/ha/chi/neo/ui/**` 内严禁无注释空 `catch {}`（清理型忽略须写明简短行内注释）。
6. **皮肤收口与图标/多语言一致**：皮肤几何/描边/阴影分支统一收口在 `ui/theme/SkinRules.java` 与 `SkinVisuals.java`，禁止业务 View 硬编码皮肤名；`android/res/drawable/ic_*.xml` 须与 `NativeHostBridge.drawableId()` 及 `ui/` 引用三向一致；内置 `android/assets/i18n/java-en.json` 及全部现存扩展词典键集必须强一致。

---

## 三、P4 单 APK 安全与编译红线

1. **P4 单 APK 与 `DevBridgeProvider` 永久退役**：P4 已彻底退役双 APK 开发架构与 `DevBridgeProvider`（严禁 `sharedUserId`）。
   - `scripts/native-lint.mjs` 硬拦截 `android/java-dev/` 下的任何残留文件以及 `android/java/` 中任何 `DevBridgeProvider` 类；
   - `scripts/build.sh` 硬拒绝 `--flavor!=main`、`FLAVOR!=main` 与 `--with-dev-bridge` / `WITH_DEV_BRIDGE` 参数；
   - 每次构建（含 CI `targetSdk 28/36` 双产物）必须通过 `node scripts/verify-apk-no-devbridge.mjs` 对成品 APK 的 `AndroidManifest.xml` 与全部 `classes*.dex` 做二次验尸，强断言不含 `DevBridgeProvider`、`ha.chi.neo.devbridge`、`DEV_BRIDGE` 与 `sharedUserId`。
2. **网关排版沙箱**：`gateway/gw/ui-blocks.js` 须为无 `export`/`import` 的经典脚本，在 `vm.runInNewContext(50ms)` 无权限沙箱运行（禁止代码生成与 Node 全局）；严禁在 `native.mjs` / `ui-blocks.js` 使用动态 `import()` 热加载。
3. **无 Cookie 隔离 WebView（仅剩 D 类按需工具容器，原 Docked Web Surface 已彻底退役）**：
   - `ToolWebPane`（终端 / PDF & Office 文档 / 浏览器 / 数学公式预览）分配独立随机 `.tools.hachineo.invalid` 虚拟源、强制严格 CSP、禁用 `EventSource` 与外部网络直连，进程 `CookieManager` 始终保持 **0 网关 Cookie**，绝不暴露 `MainActivity` 的 `CCApp`；
   - `BrowserToolPanel` / `BrowserPane` 封死本机网关端口且不挂 `CCApp`；WebView ServiceWorker 守卫与调试态加固采用**按需懒初始化**（首次创建任意工具 WebView 前由 `ToolPanel.ensureWebViewHardened()` 幂等执行，避免冷启动提前加载 Chromium）。
4. **编译顺序**：`aapt2 compile/link --auto-add-overlay --java --extra-packages`（含 `-0 otf -0 ttf`）必须在 `javac --release 17` 前执行，且 `$D8` 必须同步传入 `third_party/shizuku/*.jar` 与 `third_party/androidx/jars/*.jar`（18 枚带 SHA-256 校验的 Apache-2.0 JAR）。

---

## 四、每次交付必过完整机器门禁

| 门禁 | 执行命令 | 覆盖范围 |
|---|---|---|
| **1. 原生静态红线 + i18n 词典 + 图标** | `node scripts/native-lint.mjs` | 15 子包无环依赖、单文件上限、`MainActivity ≤ 2,200`、144Hz/安全禁令、禁 `java-dev/`、`README ≤ 30`、`java-en.json` 及扩展词典键一致、图标三向登记 |
| **2. 两档 Java 编译与契约单测** | `sh scripts/java-tests.sh` | 零 `aapt2`；Tier-1 纯 JVM（`ui/model` + `ui/store` + 黄金快照解码）+ Tier-2 `android.jar` 全量纯逻辑与 UI 回归（含对比度、OKLCH、IME 物理、防爆舱等） |
| **3. D 类工具与双轨 i18n 门禁** | `node scripts/test-native-tools-browser.mjs` · `node i18n/scan.mjs --all` | 隔离 `ToolWebPane` 浏览器安全契约 + 网关与原生 Java 全部已注册语种（默认中英双语）全覆盖校验 |
| **4. 网关契约与全量回归** | 快检：`node scripts/test.mjs native-blocks-contract`<br>合入全量：`node scripts/test.mjs` | 沙箱排版与 13 份黄金快照、原生 SSE 重放及原有 `/api/*` 全量零退化 |
| **5. 形式化模型内核验证（按改动）** | `sh formal/verify.sh` | 校验 `formal/` 下 9 个 Lean 4 模型（396 公开 / 共 421 定理、0 `sorry`；早期 7 模型封存于 `v0.2.16` 规格基线，日常防回归以现役 Java/Node 单测与 PBT 为准） |
| **6. 成品 APK 二次验尸（出包必跑）** | `node scripts/verify-apk-no-devbridge.mjs <apk> [aapt2]` | 扫描成品 Manifest 与 `classes*.dex`，强断言无 `DevBridgeProvider` / `DEV_BRIDGE` / `sharedUserId` |

向用户汇报阶段成果时，须用清晰直白的语言说明“设备上能看到什么、怎么验收”，并明确回报上述门禁的执行与通过结果。
