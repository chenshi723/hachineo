# HachiNeo 原生架构总览与工程地图（Native Architecture）

> **历史专题复盘快照（冻结于 `v0.2.18` 原生化节点）**：本文记录 `v0.2.18` 原生化里程碑时的工程架构、目录规模与指标快照，**不再逐项代表当前仓库实时数字**。现行工程规范、子包边界与门禁命令以 [RULES.md](../../RULES.md) 与 [RULES-NATIVE.md](../../RULES-NATIVE.md) 为准；实时单文件行数上限与静态基线以 [scripts/native-host-lint-baseline.json](../../scripts/native-host-lint-baseline.json) 与 [scripts/native-lint.mjs](../../scripts/native-lint.mjs) 为唯一真源。

> **文档定位**：本文档替代历史规划文档（旧 `PROJECT_MAP.md` 与 `hachineo-native-spec.md`），记录 HachiNeo `v0.2.18` 单 APK 纯原生架构节点全貌。  
> **配套文档**：[原生工程宪法（RULES-NATIVE.md）](../../RULES-NATIVE.md) · [UI 移植与视觉工程手册](ui-porting-playbook.md) · [网关原生预排版层接手须知](../native-gateway.md)

---

## English Executive Summary

> **Historical snapshot (frozen at `v0.2.18`)**: The counts below (`9` center management pages, `4` skins, `9` i18n dictionaries, `gateway/web/{help,changelog}/`, `7` Lean 4 models / `304` theorems, file/LOC counts) capture the `v0.2.18` native-migration milestone. Subsequent releases (notably `v0.4.3`) streamlined the app to `5` center pages, `3` skins, built-in Chinese + English (`java-en.json` + `lang-en.js`, extensible via `i18n/`), removed `help/`/`changelog/` and scheduled tasks, and added active PBT suites; see [RULES.md](../../RULES.md), [RULES-NATIVE.md](../../RULES-NATIVE.md), and [verify/README.md](../../verify/README.md) for live invariants.

HachiNeo is a single-APK (`ha.chi.neo`), Gradle-free Android client and local AI agent workbench built on four strictly decoupled layers:

1. **100% Pure-Java Android Native Business UI (`android/java/ha/chi/neo/ui/*`, 15 subpackages, 354 files / 92,771 LOC)**: Renders 100% of core & management workflows natively—responsive three-column workspace, 144Hz block-granular `RecyclerView` chat stream, native `EditText` composer, session drawer, workspace file tree, Git repository panel, archive manager, file `#viewer` code/Markdown editor, all 9 full-bleed center management pages (`ui/pages/*`), and the responsive 9-category settings overlay (`ui/settings/*`)—across 4 skins × 2 modes with **zero persistent WebViews** and **zero Docked Web Surface residue**.
2. **On-Demand Isolated Tool Containers (`ui/web/*`, 12 files / 3,245 LOC)**: Strictly limited to isolated D-class document/terminal tools (`ToolWebPane`, `TerminalPane`, `DocumentToolPanel`, `BrowserToolPanel`, `PdfToolboxPanel`, `MathPreviewDialog`) running under randomized `.tools.hachineo.invalid` origins, **0 gateway cookies**, strict CSP, and on-demand teardown.
3. **Dual-Loopback Local Node Gateway (`gateway/gw/*`)**: Listens on `127.0.0.1:9893` (main) and `127.0.0.2:9893` (isolated UI host with fallback), exposing `/api/native/*` (`native.mjs` + classic-script `ui-blocks.js` inside a 50ms permissionless `vm.runInNewContext` sandbox) alongside existing `/api/*` endpoints.
4. **`agy` ACP Runtime (`gateway/gw/acp*.mjs`)**: Manages persistent JSON-RPC 2.0 stdio agent sessions, subagents, permission guards, and transcript persistence.

Architectural integrity across human and AI contributors is enforced mechanically by **5 guardrails**: an acyclic 15-subpackage dependency matrix with per-file LOC ceilings, per-block `BlockShellFrame` + `SafeBlockBinder` circuit breakers, a pure-JVM zero-Android `ui/model/` + `MiniJson` layer verified against 13 golden snapshots and 7 Lean 4 formal models (304 theorems, 0 `sorry`), ≤30-line machine-checked `README.md` maps per subpackage, and static/binary CI gates (`native-lint.mjs` + `verify-apk-no-devbridge.mjs`).

---

## 一、总体四层架构与仓内目录地图

### 1. 四层系统拓扑

```mermaid
flowchart TD
    subgraph L1["第 1 层：100% 纯 Java Android 原生主壳与业务界面（常驻 0 WebView，15 子包 / 354 文件）"]
        MA["MainActivity.java (1,822 行) · 启动引导 / 权限 / ServiceWorker 守卫 / onTrimMemory"]
        Shell["ui/shell/ NativeWorkspaceShell + NativeSurfaceCoordinator · 三栏响应布局 / Fold 铰链避让 / 120-144Hz IME 动画"]
        Drawer["ui/drawer/ · 左栏会话抽屉 / 分组 / 回收站 / 搜索 / 书签"]
        Chat["ui/chat/ + ui/widgets/ · 17 种 UiBlock / BlockShellFrame 防爆舱 / 零 GC 排版"]
        Comp["ui/composer/ · 原生 EditText / 附件 / 拍照 / @ 与 / 补全 / 额度与状态条"]
        Files["ui/files/ · 右栏文件树 / 原生 Git / 原生压缩包 / 原生 #viewer 编辑器与 Markdown 预览"]
        Pages["ui/pages/ · 中栏 9 个原生管理整页（书签 / 能力 / 帮助 / 日志 / 会话 / 项目 / 定时 / 用量 / 扩展）"]
        Settings["ui/settings/ · 全窗 9 分类原生设置覆盖层（通用 / 供应商 / 行为 / 运行 / 存储 / 设备 / 更新 / 用量 / 故障排查）"]
        Core["ui/model/ (纯 JVM + MiniJson) · ui/store/ · ui/theme/ · ui/net/"]
        Bridge["根包唯一门面 NativeHostBridge.java (773 行)"]
        MA --> Shell
        Shell --> Drawer
        Shell --> Chat
        Shell --> Comp
        Shell --> Files
        Shell --> Pages
        Shell --> Settings
        Core --> Bridge
    end

    subgraph L2["第 2 层：D 类按需孤立工具容器（ui/web/，12 文件，0 网关 Cookie）"]
        Tools["ToolWebPane 孤立工具槽 · TerminalPane / DocumentToolPanel / BrowserToolPanel / PdfToolboxPanel / MathPreviewDialog"]
    end

    subgraph L3["第 3 层：本地双回环 Node 网关（gateway/gw/）"]
        Dual["双回环监听：127.0.0.1:9893（主）+ 127.0.0.2:9893（UI 隔离）· X-CC-Sig + /__proof"]
        NativeGW["native.mjs + ui-blocks.js · /api/native/* · hljs 分档 · 50ms 沙箱"]
        RestGW["原 /api/* 业务路由 + D 类工具/多语言/帮助静态资源"]
        Dual --> NativeGW
        Dual --> RestGW
    end

    subgraph L4["第 4 层：agy ACP 运行时（gateway/gw/acp*.mjs）"]
        ACP["acp.mjs + 7 个子模块 · JSON-RPC 2.0 stdio 常驻进程池 / 子代理对账 / 权限守卫 / JSONL 落盘"]
    end

    Shell --> Tools
    Core <-->|"X-CC-Sig + /api/native/* 与 /api/*"| Dual
    Tools <-->|"定向端口 / 原生客户端"| RestGW
    RestGW <--> ACP
    NativeGW <--> ACP
```

### 2. 四层职责边界

| 层级 | 核心目录 | 关键职责与运行形态 |
|---|---|---|
| **第 1 层：纯原生主壳与全部业务 UI** | `android/java/ha/chi/neo/`（根包 35 文件）+ `ui/`（15 子包 / 354 文件 / 92,771 行） | 负责启动自举、前台服务保活、折叠屏/多窗三栏排版、144Hz 聊天流、原生输入区、会话抽屉、右栏文件树/Git/压缩包/`#viewer` 编辑器、中栏 9 整页与全窗 9 分类设置覆盖层。日常使用全程 **0 个常驻 WebView**。 |
| **第 2 层：D 类按需孤立工具容器** | `android/java/ha/chi/neo/ui/web/`（12 文件 / 3,245 行）+ `android/assets/native-{terminal,documents,admin,reference}/` | 仅承载按需打开的 D 类孤立工具槽：终端（xterm）、PDF/Office 渲染、停靠浏览器与虚拟 Origin HTML 预览、PDF 工具箱、数学公式弹窗。采用随机 `.tools.hachineo.invalid` / `.preview.hachineo.invalid` 虚拟源、0 网关 Cookie、严格 CSP、关窗即毁。 |
| **第 3 层：本地双回环 Node 网关** | `gateway/server.mjs` + `gateway/boot.mjs` + `gateway/gw/` | `server` 监听 `127.0.0.1:9893`，`uiServer` 监听 `127.0.0.2:9893`（2 秒自动重抢回；若 `Env.checkHost` 探测设备丢弃 `127.0.0.2` SYN，则经 `CCAPP_UI_HOST=127.0.0.1` 降级）。`native.mjs` 旁路提供 `/api/native/session/:id`、`/api/native/events`、`/api/native/reload`，调用无权限 50ms `vm.runInNewContext` 沙箱运行经典脚本 `ui-blocks.js`。 |
| **第 4 层：`agy` ACP 运行时** | `gateway/gw/acp.mjs` + `acp-proc`/`acp-store`/`acp-client`/`acp-events`/`acp-pool`/`acp-subagents`/`acp-idle.mjs` | 通过 JSON-RPC 2.0 over stdio 编排 Antigravity CLI (`agy acp`) 会话：常驻进程池复用、`/proc` 进程树活性观测、子代理转录本绑定与完工对账、敏感操作 `guard/cc-guard.mjs` 拦截、JSONL 会话落盘与完整性封签。 |

### 3. 仓内精确目录地图（实测统计）

#### A. 仓库顶层结构

| 路径 | 实测规模 | 说明 |
|---|---|---|
| `android/java/ha/chi/neo/` | 根包 35 文件 | `MainActivity.java` **1,822 行**（上限 ≤ 2,200）、`NativeHostBridge.java` **773 行**、底层服务（`GatewayService`、`Env`、`GwRuntime`、`Installer`、`Updater`、`Priv`、`Share`、`Fold`、`Tr`、`Consent` 等） |
| `android/java/ha/chi/neo/ui/` | 15 子包 / **354 Java 文件**（**92,771 行**） | 全部原生 UI 源码与 15 份受检 `README.md`（每份 ≤ 30 行） |
| `android/native/` | 8 文件（7 C 源码 + `execpath.cjs`） | 编译进 `lib/arm64-v8a/libcc*.so`：`seccomp-enosys`、`seccomp-enosys-run`、`ptyhost`、`exec-shim`（glibc/bionic 双变体）、`loader-run`、`nodump` |
| `android/res/drawable/` | **98** 枚 `ic_*.xml` 矢量图标 | 与 `NativeHostBridge.drawableId()` 及 `ui/` 引用做三向强一致静态校验 |
| `android/assets/` | `i18n/`（9 份 × **3,423 键**）、`native-fonts/`（**13** 枚）、`native-terminal/`、`native-documents/`、`native-admin/`、`native-reference/`、`app/` | `i18n/java-*.json` 覆盖 9 语（`ar`/`en`/`es`/`fr`/`id`/`ja`/`ko`/`ru`/`zh-Hant`）+ 源码默认简体中文 = 10 语言；`native-fonts/` 由 `extract-native-fonts.mjs` 构建期无损解码生成；原 `native-surface/` 与 `native-browser/` 已彻底清退 |
| `third_party/` | `androidx/`（**18** 枚 JAR）、`shizuku/`（13.1.5，4 枚 JAR）、`glibc/`、`7zip/`、`node-forge/` | 全量自带许可与 SHA-256 校验（`third_party/androidx/MANIFEST.json`） |
| `gateway/gw/` | 网关核心路由与原生预排版层 | 含 `native.mjs`、`ui-blocks.js`、`acp*.mjs` 等；**严禁在 `gateway/gw/` 下新建任何 `.md` 文件** |
| `gateway/web/` | 白名单精简资产：`pdfjs/`、`office/`、`vendor/`、`help/`、`changelog/`、`xterm*`、`langs.js`、`lang-*.js`、`qq-group.jpg` + 构建期字体源 `fonts/`（不进 APK） | 旧 Web SPA（`app/*`、`mdedit/*`、`index.html`、`style.css`、`theme.js`、`layout.js` 等）已全量清仓，APK 瘦身约 12+ MB |
| `android/tests/` | **60** 份 `.java` 测试文件 | `scripts/java-tests.sh` 驱动两档回归（零 `aapt2`） |
| `gateway/tests/` | **338** 份 `*.test.mjs` 测试套件 + **13** 份 `fixtures/native-blocks/*.json` | `node scripts/test.mjs` 分池并行执行 |
| `formal/` | **7** 份 `.lean` 模型 + `verify.sh` | Lean 4 内核验证，共 **304 条定理、0 `sorry`** |
| `scripts/` | **23** 份构建、校验与契约脚本 | `build.sh`、`native-lint.mjs`、`java-tests.sh`、`test.mjs`、`test-native-tools-browser.mjs`、`verify-apk-no-devbridge.mjs`、`extract-native-fonts.mjs` 等 |

#### B. `ui/*` 15 个子包实测规模与行数分布

| 子包路径 | Java 文件数 | 实测总行数 | 最大单文件（行数） | 单文件上限 | `README.md` |
|---|---:|---:|---|---:|---:|
| `ui/model/` | 80 | 13,746 | `LiveStatusCodec.java` (298) | ≤ 300 | 18 行 |
| `ui/store/` | 1 | 238 | `Store.java` (238) | ≤ 250 | 17 行 |
| `ui/theme/` | 19 | 3,756 | `UserFontStore.java` (299) | ≤ 300 | 19 行 |
| `ui/net/` | 21 | 6,451 | `SettingsOpsClient.java` (443) | ≤ 450 | 20 行 |
| `ui/widgets/` | 38 | 12,458 | `ToolStepContentFormatter.java` (546) | ≤ 550 | 19 行 |
| `ui/chat/contract/` | 5 | 210 | `BlockBindContext.java` (92) | ≤ 200 | 17 行 |
| `ui/chat/blocks/` | 18 | 3,737 | `PermCardBinder.java` (437) | ≤ 450 | 17 行 |
| `ui/chat/core/` | 10 | 3,137 | `ChatPaginationController.java` (441) | ≤ 450 | 17 行 |
| `ui/composer/` | 22 | 6,114 | `ComposerPillBar.java` (449) | ≤ 450 | 18 行 |
| `ui/drawer/` | 15 | 3,527 | `SessionDrawerView.java` (450) | ≤ 450 | 22 行 |
| `ui/files/` | 15 | 4,241 | `WorkspaceArchivePanel.java` (447) | ≤ 450 | 18 行 |
| `ui/pages/` | 18 | 7,225 | `ExtPageView.java` (450) | ≤ 450 | 12 行 |
| `ui/settings/` | 19 | 6,942 | `TroubleSettingsPane.java` (450) | ≤ 450 | 12 行 |
| `ui/web/` | 12 | 3,245 | `TerminalPane.java` (447) | ≤ 450 | 21 行 |
| `ui/shell/` | 61 | 17,744 | `NativeSessionMetaSync.java` (450) | ≤ 450 | 22 行 |
| **合计** | **354** | **92,771** | — | 机器拦截 | 15 份全 ≤ 30 行 |

---

## 二、零 Gradle 最小依赖构建闭环

HachiNeo 坚持**零 Gradle、零在线 Maven 拉取、设备上与 Ubuntu CI 同一套 Shell 流水线**（`scripts/build.sh`），同时产出 `targetSdk 28`（默认）与 `targetSdk 36`（`TARGET_SDK=36`，经加载器执行链）两款正式包：

### 1. 严格构建顺序（不可调换）

1. **P4 单包参数守卫**：`scripts/build.sh` 入口硬拒绝任何 `--flavor!=main`、`FLAVOR!=main`、`--with-dev-bridge`、`WITH_DEV_BRIDGE!=0/false` 标志，锁定单包 `ha.chi.neo`（端口 `9893`，`BRIDGE_ONLY=false`，`WITH_DEV_BRIDGE=false`）。
2. **白名单资源瘦身与原生字体制备**：
   - `scripts/build.sh` 仅按白名单拷贝 `gateway/web/` 运行期必要资产（`pdfjs`、`office`、`vendor`、`help`、`changelog`、`xterm.js`、`xterm.css`、`xterm-addon-fit.js`、`langs.js`、`qq-group.jpg`、`lang-*.js`）至 `android/assets/app/web/`，不再重复打入 8.8 MB `gateway/web/fonts/`，随后计算 `TAG` 与逐文件 SHA-256 `FILES` 清单（供启动期 `AppFiles` 防篡改校验）。
   - 执行 `node scripts/extract-native-fonts.mjs` 将仓库内 `gateway/web/fonts/` 的内置 WOFF2/WOFF1 无损解码为 **13 枚** `.otf`/`.ttf`（`inter-*`、`hei-*`、`spectral-*`、`song-*`、`ccmono.ttf`）落入 `android/assets/native-fonts/`。
   - 编译 7 枚原生 C 小库/跳板程序，经 Fail-Closed `patchelf` / `readelf` 强制检查并剥离硬编码 `RPATH`/`RUNPATH`；校验 `libcc7zz.so.sha256` 与 `devkit-pin.json` 钉死的 `devkit.lock.json` SHA-256 并打包 `libldlinux.so` 与 `gwpin.json`。
3. **`aapt2 compile` + `aapt2 link`（必须在 `javac` 前执行）**：
   - 逐个编译 `third_party/androidx/res/*` 与 `android/res/`。
   - 调用 `aapt2 link --auto-add-overlay --java "$A/build/gen" --extra-packages "$EXTRA_PKGS" -0 otf -0 ttf` 生成 `R.java` 与 `unsigned.apk`（`-0 otf -0 ttf` 保持字体不压缩以支持零拷贝 `mmap`；随后扫描 ZIP 中央目录确保 `FILES` 中所有条目均真实进包）。
4. **`javac --release 17`**：编译 `android/java/` 与 `android/build/gen/`（含生成的 `AppConfig.java` 与 `R.java`），`-cp` 包含 `android.jar`、`third_party/shizuku/*.jar` 与全部 `third_party/androidx/jars/*.jar`。应用自写源码保持 100% 纯 Java 17。
5. **`d8 --release --min-api 26`**：将全部 `.class` 与 `third_party/shizuku/*.jar`、`third_party/androidx/jars/*.jar` 同步脱糖并合入 `classes.dex`。
6. **签名与成品二次验尸**：支持本地 `SIGN=apklib`（仓库内 `scripts/apklib.mjs` + `node-forge`）或 CI `SIGN=apksigner`（配合 `zipalign`）；签完后强制调用 `node scripts/verify-apk-no-devbridge.mjs "$OUT_APK" "$AAPT2"` 对成品 APK 做字节码与 Manifest 二次验尸。

### 2. AndroidX 最小闭包（18 枚 Apache-2.0 JAR）

全部 18 枚构件均由 Google Maven / Maven Central 原样下载并在 [third_party/androidx/MANIFEST.json](../../third_party/androidx/MANIFEST.json) 记录精确 SHA-256（无 Gradle 传递依赖漂移）：

| 类别 | 构件列表（共 18 枚，全 Apache-2.0） |
|---|---|
| **列表与核心视图** | `androidx.recyclerview:1.4.0`、`androidx.core:1.13.0`、`androidx.core:core-ktx:1.13.0`、`androidx.customview:1.1.0`、`androidx.customview:customview-poolingcontainer:1.0.0`、`androidx.interpolator:1.0.0` |
| **生命周期与架构基础** | `androidx.lifecycle:lifecycle-runtime:2.6.2`、`androidx.lifecycle:lifecycle-common:2.6.2`、`androidx.arch.core:core-runtime:2.2.0`、`androidx.arch.core:core-common:2.2.0`、`androidx.versionedparcelable:1.1.1` |
| **集合、注解与并发** | `androidx.collection:collection-jvm:1.4.2`、`androidx.annotation:annotation-jvm:1.8.1`、`androidx.annotation:annotation-experimental:1.4.0`、`androidx.concurrent:concurrent-futures:1.1.0`、`com.google.guava:listenablefuture:1.0` |
| **AndroidX 上游运行时** | `org.jetbrains.kotlin:kotlin-stdlib:1.8.22`、`org.jetbrains:annotations:13.0`（仅满足 `core-1.13.0`/`collection-1.4.2` 上游字节码依赖，自研代码 0 Kotlin） |

---

## 三、防大型项目与 AI 协作改崩的 5 道机械护栏

### 护栏 1：15 子包无环单向依赖矩阵 + 天花板 + 唯一根包门面

- **唯一根包门面**：`ha.chi.neo.ui.*` 严禁直接依赖根包遗留类，所有宿主交互必须经 `public final class NativeHostBridge`（773 行）。
- **无环依赖与同级隔离**：`scripts/native-lint.mjs` 剥离注释与字符串字面量后，同时扫描 `import` 与代码中直接书写的 FQCN（禁用 `import *`），强制执行 15 子包有向无环矩阵（完整表见 [RULES-NATIVE.md](../../RULES-NATIVE.md)），并额外拦截 `ui/chat/blocks/` 内同级 Block Binder 互相引用。
- **止血与资源一致性**：
  - `MainActivity.java` 总行数硬上限 **`≤ 2,200 行`**（当前 1,822 行），防止业务 UI 回流。
  - 各子包单文件上限严格封顶（`ui/chat/contract` 200、`ui/store` 250、`ui/model`/`ui/theme` 300、`ui/widgets` 550，其余 450 行）。
  - `android/res/drawable/ic_*.xml`（98 枚）↔ `NativeHostBridge.drawableId()` ↔ `ui/` 字符串引用三向校验。

### 护栏 2：单块防爆舱（`UiBlock` + `BlockShellFrame` + `SafeBlockBinder`）

聊天流承载 17 种异构块类型，任意单块渲染异常都不得导致整条会话或应用崩溃：

1. **密封契约**：`ui/model/UiBlock` 为 Java 17 `sealed interface`，许可 17 种不可变 `record` 实现，每个实现强制提供永不返回 `null` 的 `fallbackPlainText()`。
2. **固定防爆外框**：`ui/widgets/BlockShellFrame` 包裹每个 ViewHolder，每次 `bind` 开头强制调用 `resetForBind()` 清除复用残态。
3. **全生命周期熔断**：`ui/chat/core/SafeBlockBinder` 覆盖 `createHolder`、`bindHolder`、`onRenderCrash` 与 `safeFallbackText` 四段路径。

### 护栏 3：纯 JVM `ui/model/` + 自研 `MiniJson` + 黄金快照与形式化契约

- **纯 JVM 模型层**：`ui/model/`（80 个文件）由 `native-lint.mjs` 静态锁定零 `android.*` / `androidx.*` / `org.json.*` 依赖，统一使用纯 Java RFC 8259 解析器 `ui/model/MiniJson.java`（内置嵌套深度、输入体积、节点与字符串预算防御）。
- **13 份双向黄金快照**：`gateway/tests/fixtures/native-blocks/` 存放 13 份全边界样本，Node 侧与 Java 纯 JVM Tier-1 读同一批样本对拍。
- **Lean 4 形式化证明闭环**：核心高危状态机（访问鉴权、总线重放、分页窗口规约、路径守卫、权限模式作用域、队列对账、定时任务）沉淀为 `formal/` 下 **7 个 Lean 4 模型（304 条定理，0 `sorry`）**，通过 `sh formal/verify.sh` 接受内核级数学校验。

### 护栏 4：规矩写进仓库而非聊天记忆

- **宪法与微地图**：[RULES-NATIVE.md](../../RULES-NATIVE.md) 管辖全部原生 Java/XML 与静态红线；15 个 `ui/*` 子包各自维护一份 **≤ 30 行**的 `README.md`（由 `native-lint.mjs` 强制行检）；网关原生层文档统一置于 [docs/native-gateway.md](../native-gateway.md)（严禁在 `gateway/gw/` 放 `.md`）。

### 护栏 5：静态红线拦截 + 成品 APK 二次验尸

| 检查层 | 执行命令 | 核心防线 |
|---|---|---|
| **静态红线与 9 词典门禁** | `node scripts/native-lint.mjs` | 15 子包无环依赖、行数上限、空 `catch {}`、`import *`、144Hz 禁令、安全禁令、15 份 `README.md` ≤ 30 行、9 份 `java-*.json` × 3,423 键强一致、98 枚矢量图标三向核对 |
| **Java 两档纯逻辑回归** | `sh scripts/java-tests.sh` | 零 `aapt2`；Tier-1 纯 JVM + Tier-2 `android.jar` 60 份全量单测（含对比度、OKLCH、IME 物理、防爆舱、皮肤回归、原生页面/设置/编辑器模型与客户端测试） |
| **D 类工具与 9 语 i18n 门禁** | `node scripts/test-native-tools-browser.mjs` · `node i18n/scan.mjs --all` | 隔离 `ToolWebPane`（PDF.js / Mammoth / SheetJS / 完整 Chromium 交互浏览器与虚拟 Origin 预览 / 终端复制）安全契约 + 网关与原生 Java 9 语全覆盖（2,054/2,054） |
| **网关全量回归** | `node scripts/test.mjs` | 分池并行运行 338 份网关测试套件（含 `native-blocks-contract`），守卫原有 `/api/*` 与 `/api/native/*` 协议零退化 |
| **形式化验证** | `sh formal/verify.sh` | 7 个 Lean 4 模型共 304 条定理零 `sorry` 通过内核验证 |
| **成品 APK 二次验尸** | `node scripts/verify-apk-no-devbridge.mjs <apk> <aapt2>` | 扫描成品 Manifest 与全部 `classes*.dex`，硬断言不含 `DevBridgeProvider`、`DEV_BRIDGE` 与 `sharedUserId` |

---

## 四、全原生化收官架构（彻底退役 Docked Web Surface）

继 P0–P4 单 APK 转正后，项目进一步完成了全部剩余业务界面的 100% 原生移植与旧栈清仓：

1. **Part A（中栏 9 管理整页，`ui/pages/*`，18 文件）**：`BookmarksPageView`、`CapsPageView`、`HelpPageView`、`ChangelogPageView`、`SessionsPageView`、`ProjectsPageView`、`SchedPageView`、`UsagePageView`（含 Canvas 图表与 1080px Bitmap 分享海报）与 `ExtPageView`（6 段扩展生态），由 `NativeCenterPageHost` 统一管理与按需驱逐。
2. **Part B（全窗 9 分类设置覆盖层，`ui/settings/*`，19 文件）**：`NativeSettingsOverlay`（680dp 响应式双栏/单栏壳层 + 4 皮肤适配）挂载 `general`、`provider`、`claude`、`run`、`storage`、`device`（含 `DeviceShizukuCard`）、`update`（含 `CliVersionsDialog`）、`usage` 与 `trouble` 九大分类；所有共享偏好读写统一收口至 `UiPrefsStore` + `UiPrefsCodec`，零升级数据损耗。
3. **Part C（右栏原生开发三件套，`ui/files/*`，15 文件）**：`WorkspaceGitPanel`（完整状态/提交/分支/历史/Diff）、`WorkspaceArchivePanel`（压缩包浏览/密码解锁/解压/打包/预览跳转）与 `WorkspaceViewerPanel` + `WorkspaceEditorPane`（视口裁剪 144Hz 行号/Diff 槽、Markdown 分块预览、HTML/APK/大文件/二进制信息卡、草稿保护与 409 冲突解决、压缩包「← 返回压缩包」闭环）。
4. **彻底退役 Docked Web Surface 与旧 Web SPA**：删除全部 12 份 Surface Java 类、`android/assets/native-surface/`、`formal/SurfacePolicies.lean`、退役前端脚本与旧 `gateway/web/` SPA 资产，APK 仅保留 D 类按需工具与网关运行期最小白名单资产。

---

## 五、新贡献者 / AI 协作者速查入口

1. **改原生 UI / 聊天流 / 主题 / 输入区 / 抽屉 / 文件树 / 管理页 / 设置**：先读 [RULES-NATIVE.md](../../RULES-NATIVE.md) → 目标 `ui/<子包>/README.md` → [UI 移植与视觉工程手册](ui-porting-playbook.md)。
2. **改网关预排版 `native.mjs` / `ui-blocks.js`**：先读 [docs/native-gateway.md](../native-gateway.md)，新增块类型须同步补齐 `gateway/tests/fixtures/native-blocks/` 黄金快照与 `ui/model/` 解码器。
3. **改 D 类孤立工具（终端 / 文档 / 浏览器 / PDF / 公式）**：先读 `android/java/ha/chi/neo/ui/web/README.md`，修改后必跑 `node scripts/test-native-tools-browser.mjs`。
4. **交付前必过全套门禁**：
   ```sh
   node scripts/native-lint.mjs
   sh scripts/java-tests.sh
   node scripts/test-native-tools-browser.mjs
   node i18n/scan.mjs --all
   node scripts/test.mjs
   sh formal/verify.sh
   ```
