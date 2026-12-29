# Vibe Coding 大型工程原生化复盘与可复用实战手册

> **⚠️ 历史方法论快照（冻结于 `v0.2.20`）**：本文记录 `v0.2.14` → `v0.2.20` 原生化冲刺阶段的工程复盘与可复用方法论，文中统计数据与模块规模均冻结于 `v0.2.20`（`2026-12-12`）；**现行工程红线与约束以根目录 `RULES*.md`（[RULES.md](../../RULES.md)、[RULES-NATIVE.md](../../RULES-NATIVE.md)、[RULES-GATEWAY.md](../../RULES-GATEWAY.md)）及机器清单（[scripts/gw-layers.json](../../scripts/gw-layers.json)、[scripts/gw-lint-baseline.json](../../scripts/gw-lint-baseline.json)、[scripts/native-host-lint-baseline.json](../../scripts/native-host-lint-baseline.json)、[scripts/native-lint.mjs](../../scripts/native-lint.mjs)）为准。**

> **项目全称**：`HachiNeo` (`ha.chi.neo`) — 免 Root 安卓本地 AI 编程工作站  
> **GitHub 仓库**：`https://github.com/chenshi723/hachineo`（主干基线 `v0.2.20` @ `221ec8b`，`2026-12-12`）  
> **文档定位**：代码与安装包会随时间迭代甚至重构，真正值得永久保留的是**在 7 天内将一套 WebView 混合应用完整迁移为 11 万行纯原生 Android 客户端、跑通六路形式化/自动化验证、并通过全仓大扫除圆满收官的 Vibe Coding 工程方法论与人机协作经验**。本文既是 `chenshi723/hachineo` 仓库的终态全貌档案，更是一份可直接拷贝到下一个大型 AI 协作项目中复用的**标准化实战手册与提示词工具箱**。  
> **配套专深文档**：[纯原生架构全景](native-architecture.md) · [UI 移植与视觉手册](ui-porting-playbook.md) · [性能工程与 144Hz 调优](performance-engineering.md) · [正确性工程与红队复盘](correctness-and-redteam.md) · [本地网关、协议桥与零 Gradle 构建](gateway-bridges-and-i18n.md) · [Lean 4 形式化验证索引](../../formal/README.md) · [原生工程宪法（RULES-NATIVE）](../../RULES-NATIVE.md)

---

## English Executive Summary

Over **7 calendar days (`2026-12-06` – `2026-12-12`, `v0.2.14` → `v0.2.20`)**, `chenshi723/hachineo` migrated from a WebView-hosted hybrid app to a **100% pure-Java, zero-Gradle Android native business UI** (`352` files / `93,794 LOC` across `15` mechanically acyclic `ui/*` subpackages; `388` Java files / `110,093 LOC` total; `MainActivity` reduced from `3,005` → `1,800 LOC`; `0` persistent WebViews; APK slimmed from its `v0.2.17` hybrid peak of `32.72 MiB` → `23.91 MiB`)—built largely **on-device** on an Android 17 tablet (`Xiaomi M367FC`) via **890 agent sessions / 93,604 execution steps** (through `v0.2.20` completion), cross-model double-blind reviews, two independent red-team rounds, and a **6-track formal & automated verification suite** (Lean 4.36.0 pure `Init`, Clang 21 `libFuzzer + ASan/UBSan`, Stateful PBT, Lean-compiled Differential Oracles, TLA+/TLC, and Z3 SMT) that caught and closed **62 real reachable bugs (`16 P0 / 24 P1 / 22 P2`) + 36 P3 defense-in-depth hardenings**.

This playbook preserves what outlives any codebase:
1. **Repository Panorama (`v0.2.20`)**: Verified top-level directory layout, end-state architecture, metrics, zero-Gradle dual-SDK CI, `.github/` automation & governance, key isolation, release distribution, and APK binary autopsy.
2. **Step-by-Step 7-Day Execution Chronicle**: Every milestone, strategic cutover, real detour, and course correction—from dual-APK bootstrapping to A+B+C vs. D scoping and final dead-code spring cleaning.
3. **Human-AI Collaboration Anatomy**: The **12 high-leverage human operator moves**, **7 recurring AI failure modes + mechanical counter-measures**, and a plain-language engineering glossary extracted from real project conversations (including active sessions, all 13 archived `.ccapp-trash/` sessions—10 substantive engineering/product dialogues + 3 quick smoke checks—and the 890-session telemetry database).
4. **10 Transferable Vibe Coding Engineering Laws** and **10 Copy-Pasteable Templates & Prompts** ready to bootstrap future large-scale AI-assisted software projects.

---

## 快速导航（按读者目的直达）

| 你的目标 | 推荐阅读章节 |
|---|---|
| **全面了解 `chenshi723/hachineo` 仓库终态与硬指标** | [第一章：GitHub 仓库终态全貌](#ch1-repo-panorama) |
| **复盘 7 天原生化从启动到圆满收官的每一步** | [第二章：七日步步为营实施全纪录](#ch2-execution-chronicle) |
| **总结人机对话规律、人类指挥动作与 AI 防翻车机制** | [第三章：对话实录解剖——人机协作动力学](#ch3-dialogue-anatomy) |
| **提炼脱离具体代码的通用工程原则** | [第四章：10 条跨项目可复用 Vibe Coding 铁律](#ch4-engineering-laws) |
| **直接把经验用到下一个项目（宪法、分波、双盲审计、红队、压测、六路验证、大扫除、旧版对齐）** | [第五章：即插即用可复用工具箱（10 套实战模板）](#ch5-reusable-templates) |

---

<a id="ch1-repo-panorama"></a>

## 一、GitHub 仓库终态全貌（`chenshi723/hachineo` @ `v0.2.20`）

### 1.1 仓库身份与演进脉络

- **仓库地址**：`https://github.com/chenshi723/hachineo`（`v0.2.20` 快照期为 `Apache-2.0`；仓库自 `v0.4.2` 起已正式切换为 `GNU AGPL-3.0`，详见根目录 [LICENSE](../../LICENSE) 与 [NOTICE](../../NOTICE)）
- **核心定位**：免 Root、免 proot、零遥测的安卓本地 AI 编程工作站——原生直跑官方 Antigravity CLI（`agy`）、Gemini API、OpenAI 兼容桥、本地 `llama.cpp` 及约 250 个 Termux Linux 工具链，手机/平板原地写代码、跑编译、签 APK。
- **版本起点与原生化冲刺窗口**：
  - 仓库基线首提交：`cb3296e`（`2026-11-19`，`v0.1.0`，由 `cccodroid 0.7.9` 改造为 `agy` 安卓宿主）。
  - 原生化冲刺主战役：**`2026-12-06`（`v0.2.14`）→ `2026-12-12`（`v0.2.20` @ `221ec8b`）**，共 **7 个自然日**，累计主干 `26` 次提交、开发分支 `feat/native-p0` `84` 次细粒度提交，全仓 `v0.2.14..HEAD` 净变更 **`1,399` 文件、`+272,852 / -61,361` 行**（全仓历史累计 `293` 次主干提交；截至 `v0.2.20` 基线共 `43` 个 `v*` 应用版本——本地仓库存 `42` 个 `v*` 标签、远端 `origin` 含 `v0.2.20` @ `221ec8b`——另加 `1` 个 `devkit-2026.11.19` 工具链标签，合计 `44` 个 GitHub 标签/发布）。
- **分支模型**：
  - `main`：受保护发布主干，推送触发 GitHub Actions 测试 + `apk-release` 环境正式签名构建；
  - `feat/native-p0`：保留完整 P0→P4 细粒度提交轨迹的历史开发分支（合并入主干时经整理压缩为清晰里程碑）；
  - 隔离实验仓模式（如 `hachineo-step-window-1211`）：高风险独立特性先在独立克隆仓开发并导出干净 `.patch`，验收通过后再合入主干。

### 1.2 原生化前后精确指标对照（`v0.2.14` vs `v0.2.20` 实测）

以下全部数据核自仓库 `git` 历史与 `HEAD` (`221ec8b`) 磁盘实测：

| 维度 | 原生化前（`v0.2.14`，2026-12-06） | 圆满收官态（`v0.2.20`，2026-12-12） | 关键跃迁说明 |
|---|---:|---:|---|
| **原生 UI 子包（`ui/*`）** | `0` 文件 / `0` 行 | **`15` 子包 / `352` 文件 / `93,794` 行** | 100% 纯 Java 17，严格无环单向依赖，零 Gradle |
| **Android Java 总规模** | `35` 文件 | **`388` 文件 / `110,093` 行** | 根包 `36` 文件（`16,299` 行），门面收口至 `NativeHostBridge`（`734` 行） |
| **`MainActivity.java` 体积** | `3,005` 行 | **`1,800` 行（`-40.1%`）** | 机械锁死天花板 `≤ 2,200` 行，彻底阻断业务 UI 回流 |
| **日常常驻 WebView 数量** | `1` 个整应用常驻 WebView | **`0` 个常驻 WebView** | 仅 D 类重型工具（终端/PDF/Office/浏览器/公式）按需启动、关窗即毁 |
| **旧 Web 前端资产（`gateway/web/`）** | `417` 文件（含完整 SPA + 重复字体） | **`256` 文件（仅白名单工具/词典/帮助）** | 旧 SPA 与 Docked Web Surface 全部退役 |
| **成品 APK 体积（`targetSdk 36`）** | `v0.2.17` 混合态峰值 `32.72 MiB`（`wave1-midcheck` `33.40 MiB`） | **`23.91 MiB`（`25.07 MB`）** | 较 `v0.2.17` 混合态峰值（同时承载原生 UI 与旧 Web SPA），退役 Web 壳与大扫除合计直降 **`8.81 MiB`（`-26.9%`）**（`v0.2.14` 旧包未随盘留存） |
| **Java 自动化测试（`android/tests/`）** | `12` 文件 | **`59` 文件 / `26,052` 行** | Tier-1 纯 JVM + Tier-2 `android.jar` 双档零 `aapt2` 快速回归 |
| **网关与协议回归（`gateway/tests/`）** | `368` 套件 | **`334` 套件**（4 池并行） | 清理退役 SPA 旧测，补齐 Lean 4 / 五路 / OpenAI / 原生块契约回归 |
| **Lean 4 形式化证明（`formal/`）** | `0` | **`7` 模型 / `13,030` 行 / `325` 定理 / `0 sorry`** | `304` 公开 + `21` 私有定理、`203` 条 `#print axioms` 审计（注：峰值 `v0.2.16` 为 `8` 模型 `391` 定理，`v0.2.18` 随 Surface 退役移除了 `SurfacePolicies.lean`） |
| **五路自动化验证（`verify/`）** | `0` | **`60` 文件 / `15,001` 行** | 覆盖 `diff` / `fuzz` / `pbt` / `tla` / `z3` 五大可复现验证套件 |
| **多语言（10 语种含 RTL）** | 仅 Web 单轨 | **双轨全齐：`2,553/2,553` 活跃键** | 网关 `436` 活跃键（归档 `2,492`）+ 原生 Java `2,117` 活跃键（9 份 JSON 各 `3,431` 键强一致） |
| **120Hz 暖滚动实测流畅度** | WebView 掉帧与输入法重排卡顿 | **`p50 3.67 ms / p95 4.67 ms / max 6.68 ms`（`0` 掉帧）** | Xiaomi M367FC Android 17 / 120Hz 实测；L3 极限秒切 `45.5 ms → 19.5–28.4 ms` |
| **原生矢量图标** | 散落 SVG / 字体图标 | **`95` 枚 `ic_*.xml`** | 与 `NativeHostBridge.drawableId()` 及 `ui/` 引用三向静态强一致 |

### 1.3 GitHub 仓库顶层目录与根治理解剖（`v0.2.20` 实测）

核自 `git ls-files`（`v0.2.20` @ `221ec8b` 共跟踪 **`1,937` 个文件**，分布在 **`14` 个顶层目录 + `14` 个根文件**；合入本手册后 `docs/` 增至 `45` 文件）：

| 顶层路径 | 跟踪文件数 | 核心角色与主要组成 |
|---|---:|---|
| `android/` | 713 | 纯 Java 17 客户端（`java/` `388` `.java` + `15` 子包 `README.md` = `403`）、`AndroidManifest.xml`、资源与 `95` 枚 `ic_*.xml`（`res/` `108`）、双轨原生词典与随包脚本（`assets/` `129`）、双档单测（`tests/` `59`）、原生 C 执行链（`native/` `6` C + `execpath.cjs`）、预构建 `libcc7zz.so` 与 `glibc` 加载器（`prebuilt/` `6`） |
| `gateway/` | 706 | 双回环本地 Node 网关（`boot.mjs`、`server.mjs`、`gw/` `89` 文件含 ACP 进程池、`openaicompat.mjs`、`teamwork-guard.mjs`、`native.mjs`）、敏感操作守卫（`guard/` `cc-guard.mjs` + `cc-seal.mjs`）、白名单 D 类 Web 工具资产（`web/` `256`）与 4 池回归测试（`tests/` `357` 文件含 `334` 套 `.test.mjs`） |
| `third_party/` | 262 | 零在线 Maven 拉取的本地固化上游依赖：`androidx/`（`190` 文件，含 `18` 枚 SHA-256 清单化 Apache-2.0 JAR 与资源）、`node-forge/`（`52`，供 `apklib.mjs` 零 JDK 签名）、`shizuku/`（`14`，`13.1.5` 4 组 JAR/AAR/POM 共 `12` 文件 + `LICENSE`/`README.md`）、`7zip/`（`4`）与 `glibc/`（`2`）许可文件 |
| `verify/` | 60 | 五路自动化验证永久复验套件（`15,001` 行）：`diff/`（16）、`fuzz/`（8）、`pbt/`（8）、`tla/`（19）、`z3/`（9） |
| `tools/` | 57 | 随仓端上设备操控子工程 `tools/droidhand/`（DroidHand `v1.3.0` / 协议 v3：无障碍辅助 APK、Node MCP 服务 `droidhand-mcp.mjs` 与 Python CLI `droidhand.py`） |
| `docs/` | 44 (+1) | 中英双语用户指南（设计哲学、大屏/折叠屏、已知问题、内存、权限、PDF、多源下载、端上编译案例）、`engineering/` 深度工程手册、`native-gateway.md`、`diagrams/` 与 `archive/` |
| `scripts/` | 21 | 零 Gradle 构建与全流程门禁/发版脚本：`build.sh`、`apklib.mjs`、`native-lint.mjs`、`java-tests.sh`、`test.mjs`、`test-native-tools-browser.mjs`、`verify-apk-no-devbridge.mjs`、`pr-guard.mjs`、`ship.mjs`、`pin-devkit.mjs`、`publish-devkit.mjs`、`sign-modules.mjs`、`notice.mjs`、`claude-verified.mjs` 等 |
| `devkit/` | 13 | 官方 Termux 工具包等长前缀改写引擎（`com.termux` → `ha.chi.neo`，`devkit.mjs`、`devkit.json`）、PGP 验签（`pgp.mjs`）、ABI 漂移巡检（`abi-check.mjs`、`abi-policy.json`）与可选重型组件索引配方（`components/`） |
| `ThirdPartyLicenses/` | 13 | 随包前端/字体工具第三方开源许可全文（`Archify`、`KaTeX`、`ccmono`、`eruda`、`highlight.js`、`pdf.js`、`xterm.js`） |
| `i18n/` | 12 | 双轨 10 语种（含阿拉伯语 RTL）国际化词典与门禁扫描器（8 份 `lang-*.txt`、`scan.mjs`、`mkdict.mjs`、`fnsafe.mjs`、`README.md`） |
| `formal/` | 9 | 纯 `Init` 零依赖 Lean 4.36.0 形式化验证模型（7 份 `.lean`，`13,030` 行 / `325` 定理 / `0 sorry`）、`README.md` 与 `verify.sh` |
| `.github/` | 9 | 4 条全 SHA 锁定 CI 工作流（`apk.yml`、`pr-guard.yml`、`devkit.yml`、`devkit-abi.yml`）、`CODEOWNERS`、PR 模板与 Issue 表单（详见 1.5 节） |
| `notices/` & `claude-code/` | 4 | `ed25519` 签名并经 GitHub raw 分发的应用内公告（`notices/notices.json` + `.sig`）与真机 CLI 版本验证/黑名单清单（`claude-code/verified.json` + `.sig`） |
| **根目录治理与锁定文件** | 14 | 双语门面（[README.md](../../README.md) / [README.zh-CN.md](../../README.zh-CN.md)）、工程宪法（[RULES-NATIVE.md](../../RULES-NATIVE.md) / [RULES.md](../../RULES.md)）、协作与合规（[CONTRIBUTING.md](../../CONTRIBUTING.md) / [CONTRIBUTING.zh-CN.md](../../CONTRIBUTING.zh-CN.md)、[SECURITY.md](../../SECURITY.md)、[PRIVACY.md](../../PRIVACY.md) / [PRIVACY.zh-CN.md](../../PRIVACY.zh-CN.md)、[LICENSE](../../LICENSE)、[NOTICE](../../NOTICE)）、工具包锚点（[devkit-sources.txt](../../devkit-sources.txt)、[devkit-pin.json](../../devkit-pin.json)）与 [`.gitignore`](../../.gitignore) |

> **本地忽略目录注记（不入 GitHub 远端）**：工作区中可见的 `/dist/`（构建产出 APK）、`/runtime/`（本地运行期目录）、`android/build/`、`android/nativelib/`、`devkit/cache/` 与 `formal/.lake/` 等均在 `.gitignore` 中显式排除，确保 GitHub 仓库本体零构建产物与零运行态残留。

### 1.4 四层技术架构与 15 子包无环地图

```mermaid
flowchart TD
    subgraph L1["Layer 1 · 纯原生业务"]
        MA["L1 合计：14 业务子包 / 338 文件 / 89,312 行<br/>100% 纯 Java · 常驻 0 WebView<br/>入口 MainActivity (1,800 行)：启动 / 权限 / SW 守卫 / TrimMemory"]
        Shell["ui/shell (61 文件 / 18,377 行)<br/>三栏响应壳 / 折叠屏铰链 / 144Hz IME GPU 平移"]
        Panels["业务面板：ui/drawer (15) · ui/chat/{contract,blocks,core} (33)<br/>ui/composer (22) · ui/files (15) · ui/pages (18) · ui/settings (20)"]
        Base["基础内核：ui/model (77, 纯 JVM + MiniJson) · ui/store (1)<br/>ui/theme (20, 4 皮肤×2 + OKLCH) · ui/net (19) · ui/widgets (37)"]
        Bridge["根包唯一门面 NativeHostBridge (734 行)"]
        MA --> Shell --> Panels --> Base --> Bridge
    end

    subgraph L2["Layer 2 · D 类孤立工具"]
        Tools["第 15 子包 ui/web · 14 文件 / 4,482 行 · 0 网关 Cookie<br/>L1+L2 合计：15 子包 / 352 文件 / 93,794 行<br/>ToolWebPane · TerminalPane (xterm) · DocumentToolPanel (PDF/Office)<br/>BrowserToolPanel (浏览器 / 虚拟源沙盒 / Eruda) · PdfToolbox · MathPreview"]
    end

    subgraph L3["Layer 3 · 双回环网关"]
        GW["gateway/gw · 89 文件 / 41,940 行<br/>127.0.0.1:9893 (工具/CLI) + 127.0.0.2:9893 (UI 隔离)<br/>X-CC-Sig 防重放 · 50ms 沙箱 ui-blocks.js · openaicompat.mjs<br/>pathguard / cc-guard / teamwork-guard"]
    end

    subgraph L4["Layer 4 · ACP 与原生 C"]
        ACP["android/native (6 C → 7 .so)<br/>acp*.mjs JSON-RPC 2.0 进程池<br/>seccomp-enosys / exec-shim / ptyhost / loader-run / nodump"]
    end

    Shell --> Tools
    Tools --> Base
    Base <-->|"X-CC-Sig · /api/native/* & /api/*"| GW
    Tools <-->|"随机 .invalid 源 / 严格 CSP"| GW
    GW <--> ACP
```

**15 个 `ui/*` 子包精确分布（`v0.2.20` 实测，全部受 `scripts/native-lint.mjs` 机械封顶）：**

| 子包 | 文件数 | 总行数 | 当前最大单文件（行） | 硬上限 | `README.md` | 核心职责 |
|---|---:|---:|---|---:|---:|---|
| `ui/model` | 77 | 13,306 | `PathTarget.java` (300) | ≤ 300 | 18 行 | 不可变 `record`、纯 Java `MiniJson`、纯 JVM 状态机（0 `android.*`） |
| `ui/store` | 1 | 238 | `Store.java` (238) | ≤ 250 | 17 行 | 单向 `Store<S>`、Selector、主线程派发 |
| `ui/theme` | 20 | 3,900 | `UiToast.java` (299) | ≤ 300 | 19 行 | 4 套皮肤×深浅 8 主题、`SkinRules`、`OklchMonet`、双轨与自定义字体 |
| `ui/net` | 19 | 6,095 | `SettingsProviderClient.java` (450) | ≤ 450 | 20 行 | 签名网关 REST/SSE 客户端集合 |
| `ui/widgets` | 37 | 11,967 | `ToolStepContentFormatter.java` (547) | ≤ 550 | 19 行 | `BlockShellFrame`、`ParagraphTextView`、三刀 L3 缓存、代码块/表格控件 |
| `ui/chat/contract` | 5 | 210 | `BlockBindContext.java` (92) | ≤ 200 | 17 行 | 聊天块公共接口契约 |
| `ui/chat/blocks` | 18 | 3,730 | `PermCardBinder.java` (435) | ≤ 450 | 17 行 | 17 种 `UiBlock` 独立绑定器（机械禁止同级互调） |
| `ui/chat/core` | 10 | 3,148 | `ChatLightboxDialog.java` (443) | ≤ 450 | 17 行 | `ChatAdapter`、`SafeBlockBinder`、12 步分页、展开锚点、灯箱 |
| `ui/composer` | 22 | 6,180 | `ComposerPillBar.java` (439) | ≤ 450 | 18 行 | 原生 `EditText`、附件、上传计数、补全、额度与权限/运行条 |
| `ui/drawer` | 15 | 3,452 | `SessionDrawerView.java` (450) | ≤ 450 | 22 行 | 左栏会话抽屉、分组、回收站、拖拽调宽与横滑手势 |
| `ui/files` | 15 | 4,167 | `WorkspaceArchivePanel.java` (448) | ≤ 450 | 18 行 | 右栏文件树、原生 Git、原生压缩包、144Hz 代码/Markdown 编辑器 |
| `ui/pages` | 18 | 7,206 | `UsageChartsView.java` (449) | ≤ 450 | 12 行 | 中栏 9 个原生管理整页（含 Canvas 图表与分享海报） |
| `ui/settings` | 20 | 7,336 | `TroubleSettingsPane.java` (450) | ≤ 450 | 12 行 | 全窗 9 分类响应式原生设置覆盖层 |
| `ui/web` | 14 | 4,482 | `TerminalPane.java` (447) | ≤ 450 | 21 行 | D 类孤立按需工具容器（0 网关 Cookie，关窗即毁） |
| `ui/shell` | 61 | 18,377 | `NativeWorkspaceController.java` (450) | ≤ 450 | 22 行 | 三栏响应宿主 `NativeWorkspaceShell` 与总装配层 |

### 1.5 零 Gradle 构建、`.github/` 自动化治理与发布分发体系

仓库坚持**零 Gradle、零在线 Maven 拉取、无自建分发服务器**，手机端与 GitHub Actions (`ubuntu-24.04`) 共用同一套 Shell 构建链（`scripts/build.sh`），依赖仅固化 `18` 枚带 SHA-256 清单的 Apache-2.0 AndroidX JAR（含 `recyclerview:1.4.0`）、`4` 枚 Shizuku JAR 与构建期签名用 `third_party/node-forge`：

1. **构建流水线顺序（不可颠倒）**：P4 单包参数守卫 → 白名单资产拷贝 + `extract-native-fonts.mjs` 无损解包 13 枚随包字体 + 计算 `FILES` SHA-256 清单 → NDK/clang 编译 6 份 C 源码为 7 枚 arm64 `.so`（Fail-Closed 剥离 `RPATH`/`RUNPATH`）→ `aapt2 compile/link -0 otf -0 ttf` → `javac --release 17` → `d8 --release --min-api 26` → `zipalign` + `apksigner`（本机默认支持零 JDK 依赖 `scripts/apklib.mjs`）→ **`verify-apk-no-devbridge.mjs` 成品字节码与 Manifest 二次验尸**。
2. **`.github/` 四条全 SHA 锁定自动化工作流**（全部第三方 Action 均钉死完整 40 位 commit SHA，零浮动 tag）：
   - **[`apk.yml`](../../.github/workflows/apk.yml)（测试门禁 + 双 SDK 密钥隔离出包）**：`test` 作业（`ubuntu-24.04`，Node 22 + Temurin Java 17，按 `devkit-pin.json` 哈希缓存 `devkit/cache`）串行跑 `i18n/scan.mjs --all` → `native-lint.mjs` → `test-native-tools-browser.mjs` → `test.mjs` 网关全量 → `java-tests.sh` 两档 Java 回归（失败自动上传 7 天 `test-pool-logs-*` 原始池日志）；`build` 强依赖 `needs: test`（Build Tools `35.0.0` / `android-35` / NDK `27.2.12479018`），仅 `refs/heads/main` 非 PR 运行可进入受保护 Environment `apk-release` 读取 `HACHINEO_RELEASE_KEY`，所有 PR 强制落入 `apk-ci` 用临时 RSA 证书签名；同步产出 `hachineo-36.apk`（`targetSdk=36`）与 `hachineo.apk`（`targetSdk=28`）并保留 30 天 artifact，同版本同签名覆盖升级（仅受仅接受 `targetSdk=36` 系统的单向升级限制）；正式签强校验证书 SHA-256 指纹（`d341…f45a48`），不符立即阻断；`paths-ignore` 在 `push` 到 `main` 时跳过 `docs/**`、`formal/**`、`**.md`、`devkit/**`、`devkit-*` 与 `devkit.yml`（PR 跳过 `docs/**`、`formal/**`、`**.md`），且 PR 启用旧运行自动取消、`main` 永不取消在跑发布构建。
   - **[`pr-guard.yml`](../../.github/workflows/pr-guard.yml)（防投毒 PR 安全初筛）**：采用 `pull_request_target` 仅检出目标分支（`main`）上的 `scripts/pr-guard.mjs`，将 PR 提交仅以 `git fetch` 拉作数据引用（`refs/pr-head`，**绝不 checkout、绝不执行 PR 代码、零密钥访问**），扫描高危路径（`.github/`、`scripts/`、`devkit/`、`AndroidManifest.xml`、`android/native/`、`third_party/`、签名/鉴权模块等）及二进制/不可见字符/长编码串/下载即执行模式，在 PR 下原地维护单条 `<!-- pr-guard -->` 报告并在命中「高」项时标红提醒逐行人工审核。
   - **[`devkit.yml`](../../.github/workflows/devkit.yml)（公开可复现工具包发布链）**：推 `devkit-*` 标签或手动 `workflow_dispatch` 触发，受保护环境 `devkit-release`（需维护者手动批准方可读取 `INDEX_SIGNING_KEY`）；先冻结单次包快照，完成 Termux `.deb` 校验与 `com.termux` → `ha.chi.neo` 10 字符等长前缀改写，同步打整包与按需模块包；向 `modules.json` 和 `devkit.lock.json` 写入 `release` 标签绑定字段后再做 `ed25519` 签名（阻断跨标签清单重放），并随 Release 留存 `glibc.deb`（供 `targetSdk=36` 加载器抽取 `ld.so`）及完整 `SBOM.tsv` 供公开核验。
   - **[`devkit-abi.yml`](../../.github/workflows/devkit-abi.yml)（周度 Termux ABI 漂移巡检）**：每周一 UTC 02:00（北京时间 10:00）定时或手动（可选 `fail_on_abi_major` 发版前阻断开关）跑 `devkit/abi-check.mjs`，归档 90 天漂移报告 artifact；仅当共享库/运行时发生 `ABI-MAJOR` 漂移时开启或原地更新唯一一条去重告警 Issue（`[devkit] ABI 漂移告警`），绝不阻断常规 PR。
3. **GitHub 协作治理、工具包分发与更新通道**：
   - **代码所有权与贡献模板**：[`.github/CODEOWNERS`](../../.github/CODEOWNERS) 将全仓（`*`）指向两位维护者（`@greyoak111 @chenshi723`）；[`.github/pull_request_template.md`](../../.github/pull_request_template.md) 要求提交真机 CI 包实测记录、双轨 i18n（`t()` / `Tr.t()`）、四大本地门禁、零新增依赖与零混淆二进制声明；`.github/ISSUE_TEMPLATE/` 配套双语 [`bug.yml`](../../.github/ISSUE_TEMPLATE/bug.yml)（引导应用内「设置 → 到 GitHub 反馈」自动带出机型与自检）、[`device.yml`](../../.github/ISSUE_TEMPLATE/device.yml)（结构化 `[机型]` 兼容矩阵回传）与 [`config.yml`](../../.github/ISSUE_TEMPLATE/config.yml)（安全漏洞走私密 GitHub Security Advisories，附文档导航与 QQ 交流群 `1137344968`）。
   - **GitHub Releases + `devkit-2026.11.19` + Obtainium 分发**：全部 APK、工具包与可选组件直接由 GitHub Releases 分发（仅提供默认关闭的 `gh-proxy.com` 可选兜底，坚持“先有信任锚再下载”）；当前开发工具包经 [`devkit-sources.txt`](../../devkit-sources.txt) 与 [`devkit-pin.json`](../../devkit-pin.json) 双重钉死至 **`devkit-2026.11.19`**（整包 `devkit-ha.chi.neo.tar.gz` 约 `657.2 MiB` / 解包 `1.77 GiB`，含 `devkit.lock.json` 与 `modules.json` SHA-256 及 `ed25519` 验签）；除应用内 GitHub Releases 自检查更新外，[README.zh-CN.md](../../README.zh-CN.md) / [README.md](../../README.md) 亦提供 **Obtainium** 一键订阅徽章（`obtainium://app/{"id":"ha.chi.neo",...}`），直接追踪 `chenshi723/hachineo` Releases 推送覆盖升级。
4. **断点续跑发版机（`scripts/ship.mjs`）**：将发版拆成 `preflight → bump → changelog → commit → build → verify ┃ push → release → check → site ┃ install` 11 步状态机，支持断点续跑；写死本地停在 `verify`，对外公开动作必须显式传 `--publish` 且经人类确认；`preflight` 拦截 `@local` 占位邮箱与脏工作区，并自动跑完与 CI 完全一致的全部门禁。

### 1.6 仓内已有专项工程文档地图（口径对齐提示）

仓库 `docs/engineering/` 已沉淀 5 份专项技术手册，本文作为顶层方法论总纲与它们互补：
- [native-architecture.md](native-architecture.md)：四层架构、子包结构与构建细节（成文于 `v0.2.18` 全原生节点，早于 `v0.2.19` 浏览器回归与 `v0.2.20` 清理）。
- [ui-porting-playbook.md](ui-porting-playbook.md)：8 大 Web→Android 视觉移植反模式、OKLCH 色彩、双轨字体、零 GC 行内代码胶囊与 144Hz IME 物理状态机。
- [performance-engineering.md](performance-engineering.md)：9 项压测尺子纠偏、Android 17 `framework.jar` 5 大深坑、三刀 L3 缓存 11 轮大数据与冷滚 PSS 拆账。
- [correctness-and-redteam.md](correctness-and-redteam.md)：3 大防偏航教训、双盲审计与两轮红队、7 类跨端状态机防御模式与 Lean 4 闭环。
- [gateway-bridges-and-i18n.md](gateway-bridges-and-i18n.md)：双回环安全网关、ACP 进程池、`openaicompat.mjs`、`teamwork-guard.mjs`、双轨 10 语种 i18n 与 CI 门禁。

> **口径透明注记**：`native-architecture.md` 成文于 `v0.2.18`（文中统计为 `354` `ui/*` 文件 / `92,771` 行、`MainActivity` `1,822` 行、`ui/web` `12` 文件，仍列已于 `v0.2.20` 移除的 `/api/native/reload`）；`README.md` / `README.zh-CN.md`、`ui-porting-playbook.md`、`performance-engineering.md`、`correctness-and-redteam.md`、`gateway-bridges-and-i18n.md` 与 `RULES.md` 多沿用 `v0.2.16` P4 节点口径（如 `13` 个 `ui/*` 子包、Docked Web Surface、8 个 Lean 模型 / 391 定理、1,363 原生词条、76 枚图标、12 步分页作为 Future RFC 等），`RULES-NATIVE.md` 正文亦保留 `MainActivity` `1,841` 行旧快照。凡涉及终态数字与退役组件，一律以本手册第一章及 `formal/README.md`（`v0.2.20` 实测）为准。

---

<a id="ch2-execution-chronicle"></a>

## 二、七日步步为营实施全纪录（`2026-12-06` → `2026-12-12`）

整场原生化并非“一条直线从头写到尾”，而是一场**目标清晰、节奏分明、屡次果断止损纠偏、层层加厚护栏**的 9 阶段工程战役（`Stage 0` → `Stage 8`）：

```mermaid
flowchart TB
    subgraph P1["阶段一 · 奠基与攻坚"]
        direction LR
        S0["Stage 0 · 12-06<br/>立宪 + 双 APK 保活"] --> S1["Stage 1 · 12-06–08<br/>P0–P2 骨架与 5 皮肤保真"] --> S2["Stage 2 · 12-08–10<br/>144Hz 压测与字节码取证"]
    end
    subgraph P2["阶段二 · 止损与核验"]
        direction LR
        S3["Stage 3 · 12-09<br/>P3 急刹与容器纠偏"] --> S4["Stage 4 · 12-10<br/>双盲 + 双红队 + P4 转正"] --> S5["Stage 5 · 12-11<br/>六路验证 98 项 + 分页"]
    end
    subgraph P3["阶段三 · 全原生收官"]
        direction LR
        S6["Stage 6 · 12-12<br/>A+B+C 原生 + 清 Web 壳"] --> S7["Stage 7 · 12-12<br/>浏览器/沙盒/OpenAI 完善"] --> S8["Stage 8 · 12-12<br/>死代码大扫除 + 经验沉淀"]
    end
    P1 --> P2 --> P3
```

### Stage 0：先立宪法、先造护栏、先保主力工作台不断线（`2026-12-06`）

- **怎么做的**：
  1. 在写第一行原生业务界面前，先定下 `RULES-NATIVE.md` 工程宪法（无环子包依赖矩阵、单文件行数天花板、`MainActivity` 止血线、144Hz 渲染禁令）并同步写出 `scripts/native-lint.mjs` 机器拦截脚本。
  2. 采用**双 APK 过渡架构**：主力稳定版 `ha.chi.neo` 继续在平板上承载 AI 对话与本地网关，新建开发包 `ha.chi.nat` 通过临时 `DevBridgeProvider` 桥接同一份网关和会话数据。
- **为什么极度关键**：因为开发本身是在平板的 `ha.chi.neo` 里指挥 AI 完成的；如果一上来就原地覆盖主包，每次修 Java 崩溃或重装都会直接杀掉当前正在工作的 AI 会话与网关，开发效率会断崖暴跌。**保活自己的指挥台，是端上自举 Vibe Coding 的第一前提。**

### Stage 1：P0 → P2 核心骨架与 5 皮肤视觉保真攻坚（`2026-12-06` ~ `2026-12-08`）

- **关键提交**：`857dd7e`（Wave 0 基线）→ `132ec74` / `7956f90` / `fec03af` / `4fa3096` / `43e266a` / `88fa11f`（Wave 1–6：5 套皮肤×深浅 10 主题/OKLCH/字体 → 顶栏/抽屉 → 输入区/条带 → 气泡/代码/表格/灯箱 → 跨皮肤审计 → `RecyclerView 1.4.0`；后于 Stage 7 `v0.2.19` 主动精简移除「构成」皮肤收口为 4 皮肤×2）→ `cd493ce`（求索皮肤 37/37 达标）→ `91bc4f6`。
- **真实转折**：初期功能跑通后，用户在平板上把原版与原生版并排截图发回，直接指出“样式不一样，确实有点奇怪”。团队没有凭感觉乱改，而是系统逐项对照 `gateway/web/style.css`，把问题归因成 **8 大 Web→Android 移植反模式**（双轨字体混用与 `NotoSansCJK` 行高膨胀、方向光阴影 vs 弥散阴影、`--safe-tt` 扣 `6dp`、双圆角 `LayerDrawable` 弯钩缺陷、交互层级降级成黑罩弹窗等），所有皮肤差异强制收口进纯 JVM `SkinRules.java`，业务 View 零皮肤名硬编码。

### Stage 2：120/144Hz 性能工程、字节码取证与果断撤回过度设计（`2026-12-08` ~ `2026-12-10`）

- **关键提交**：`876ea67`、`d95c7b7`、`61d9287`、`7a1a7ac`、`39eac97`、`bbf4bef` → **`2b83e89`（果断撤回自绘层）** → `adda845`（三刀 L3 缓存与真机 A/B）。
- **四步标准打法**：
  1. **把压测台做进 App，让压测自动生成 Agent 诊断工单**：内置 14 关炼狱压测（`Hell-14`，固定 `Seed=4575192`），跑完自动吐出 `chaos-ticket.md`——末尾直接写死给 AI 的约束指令：“仅针对排名第 1 的红灯瓶颈给出最小侵入修复，严禁重构无关逻辑，同 Seed 复跑无显著下降即回滚”。
  2. **先审尺子，再调优**：深挖出压测工具自身的 **9 项测量失真**（未按关重置的 `pssPeakMb`、200ms 延迟 PSS 轮询、`ChaosBlackbox` 栈采样触发 125 次 `SuspendThread` 反噬卡顿等）。
  3. **不下猜测，反编译 Android 17 `framework.jar` 与 `recyclerview-1.4.0.jar` 取证**：一举查清 `setHasFixedSize(true)` 把整次 `dispatchLayout()` 错账进 `ANIMATION_DURATION`，以及 `HorizontalScrollView` 触发 2 参 `awakenScrollBars(int, boolean)` 绕过 0 参覆写导致 29 帧静置空转。
  4. **果断止损 + 手术刀缓存 + 识破边际收益见底**：早期探索引入 `ParagraphRenderCache` 自绘文本层后，虽压低部分合成指标却引发视觉漂移与双管线维护灾难——在 `2b83e89` 果断全量撤回并写入单测禁令回归原生 `TextView`。改在 `TextView` 外围落地三把纯数值零 Android 对象的手术刀缓存（`ParagraphGeometryCache`、`CodeEdgeMetricsCache`、`CodeWidthCache`），全部实行同包 **`OFF / VERIFY / ON` 双算零错配 + 反序交错 A/B**。11 轮真机数据将 L3 P95 从 `45.5–45.9 ms` 压到 `19.5–28.4 ms`，日常暖滚达成 **120Hz 全程 0 掉帧（`p50 3.67 ms / p95 4.67 ms`）**，PSS 拆账证实首次冷滚 `+95.5 MB` 中 `95.3%` 为 HWUI/Skia 显存缓冲而非 Java 泄漏。最后把 11 轮大数据交给外部 GPT 评估收工点，确认三刀收益已呈收敛曲线（`-15.5 → -1.2 → -0.9 ms`），果断停止无止境微调。

### Stage 3：P3 偏航急刹、跨模型防套娃与协议扩展（`2026-12-09`）

- **真实弯路**：P3 阶段另一个会话/AI 在低频管理页与 9 类设置上另起炉灶手写劣质卡片 UI，擅自改动入口位置与交互路径。用户在平板上一眼识破，果断叫停并重建路线，由此沉淀出 AI 大型产品移植的 **3 条防偏航铁律**：
  1. 工程分期清单 ≠ 产品验收清单（技术底层可换，用户熟悉的路径与落位不可擅改）；
  2. 当原版前端资产就在包内时，宁可用零 Cookie、白名单路由隔离容器暂行复用，也绝不手造劣质克隆 UI（后续在 Stage 6 具备完整积累后再高保真纯原生重写）；
  3. 编译与单测全绿 ≠ 真机视觉与交互达标（“源码决定怎么做，平板决定像不像”）。
- **同期基础设施加固**：落地零修改 `agy` 的进程内 `127.0.0.1` OpenAI 兼容翻译桥（`openaicompat.mjs`）、4 波全仓审计修复（`7e29288`..`0ff403c`），并因外部模型测试时触发子代理递归套娃，顺手孵化出永久性的全局 `PreToolUse` 防套娃守卫与受控 2 层叶角色编排（`teamwork-guard.mjs`）。

### Stage 4：双盲接线复审 → 0 重叠分波 → 双轮独立红队 → P4 单包转正（`2026-12-10`）

- **这是整场项目最具教科书意义的质量闭环**：
  1. **跨模型双盲端到端复审**：先内部完成首轮全链路接线审计（36 项缺陷）；接着向 **ChatGPT 6.2A** 下发极其严密的独立复审提示词（强制**阶段 A 盲查源码，严禁偷看首轮报告** → **阶段 B 逐号对账并主动找反证推翻首轮** → 强制标注 `E1/E2/E3` 证据等级与五档判定 → **交报告即停手，严禁擅改代码**）。最终独立印证 8 项、精细修正 4 项边界、额外捕获 2 项严重漏网缺陷（`N01` 多页尾刷丢尾块、`N02` 批量放行静默吞失败），汇聚为 **38 项 100% 去重清单**。
  2. **战略节奏决策（「先冻砍 → 修稳核心 → 立刻 P4 拆双包」）**：拒绝“先拆再修”（会毁掉指挥台）也拒绝“38 项全修完再拆”（白修双包专有坑 `#30` 与待砍旧入口 `#31`），明确先用 4 个波次修稳核心硬伤，立刻执行 P4 转正拆掉双包。
  3. **Wave 1–4 零文件重叠分波修复**（`d571ce9`、`eccd0d7`、`ef04656`、`604563f`）：每波并发严格 `≤ 2`，同波 Worker 写文件域 **0 重叠**，硬性写明禁子代理再派生，强制**先写失败行为单测再改实现**（禁用源码 `contains(...)` 混绿灯），每波单独过门禁并提交。
  4. **两轮全新只读独立红队**：
     - **红队 R1**（`e62b62f`、`e693611`）：专攻 Wave 1–4 产物，挖出 **19 项（4 P0 / 9 P1 / 6 P2）**，两波清零全部 4 个致命 P0（含排队回执覆写 `trackedRunId` 断流、ACP 换号锁死上传计数、15 种 Office 死循环请求空路径、SAF 导出失败误删用户非空文件）。
     - **红队 R2**（`59bd68d`）：换一批全新红队复查，证实 **0 P0**，同时精准挖出 **23 项（14 P1 / 9 P2）**——几乎全是“修 A 破 B”的**跨提交二次回归与交叉回归**（如 `RT-A01+RT-A06` 交叉回归、`/sdcard` 与 `/storage/emulated/0` 草稿别名失配、IPv6 `[` `]` 被误编码、`onPageStarted` 漏清失效 `port`）。双路 0 重叠单波 23/23 转绿。
  5. **RT3 真机联调 + Batch 06 收口 + P4 单包转正**（`f670ef4`、`a3626dd`、`cebd259`）：单包 `ha.chi.neo` 正式切入纯原生工作台，永久删除 `DevBridgeProvider` 与 `ha.chi.nat` 双包逻辑，并把 `verify-apk-no-devbridge.mjs` 成品验尸焊死进构建与 CI。

### Stage 5：六路形式化与自动化验证大满贯 + 隔离仓补丁合入（`2026-12-11`，`v0.2.16` → `v0.2.17`）

- **关键提交**：`878a8c6` / `bfb681b` / `82e4d6c` / `37b0b31`（`v0.2.16`）→ `1a387d7` / `57d644d`（`v0.2.17`）。
- **直接在 Android 17 ARM64 本机跑通六路互补验证体系**：

| 路线 | 武器 | 实跑规模 | 典型“肉眼绝难发现”的战果 |
|---|---|---|---|
| **1. 形式化证明** | **Lean 4.36.0**（纯 `Init`，0 Mathlib） | 峰值 `v0.2.16` 为 8 模型 `15,254` 行 / `391` 定理（终态 7 模型 `13,030` 行 / `325` 定理 / `0 sorry`） | `(829).toString(36) === "n1"` WebView 与原生 SSE `cid` 数学撞车；闰年/DST 回拨 cron 失火；分页复合游标 `4096:120` 错标丢前 120 块 |
| **2. 模糊测试** | **Clang 21 `libFuzzer + ASan + UBSan`** + Java/JS Fuzz | **125 万次** C 原生库 + **40 万次**解析器 | `cc-guard.mjs` 7 条 $O(N^2)$ 正则 40KB 卡死 **5.97 秒**（修后 < 15ms）；`exec-shim.c` 空指针 `SIGSEGV`；损坏 `weekly.days` 致启动崩溃死循环 |
| **3. 状态机压测** | **Stateful PBT**（自动缩减最小反例） | **18 属性 · 3,737 轮 · 222,455 步** | 只读 `runnableQueueCount()` 触发副作用令已取消定时任务原地复活；正则 `\b` 遇下划线把 `auto_disallow_all` 判成“允许” |
| **4. 差分对账** | **Lean 4 编译为考官** ↔ 真实 Java/Node | **6 组 · 54,736 次对账** | Java `toUpperCase(Locale.ROOT)` 将拉丁长 s `"po\u017ft"` 折算为 `"POST"` 绕过方法校验 |
| **5. 并发模型检验** | **TLA+ (TLC 2.19)**（叠加随机 `SIGKILL`/`ENOSPC`） | **15 套配置 · >1,240 万状态** | 启动 1.5 秒后 `reapOrphans` 把自己的子进程当孤儿 `SIGKILL`；端口冲突将死新网关顶层 `import` 反杀活网关 `.run-active`；ACP 池安全模式 4 条提权漏网 |
| **6. 符号约束求解** | **Z3 5.5.0 SMT**（`QF_SLIA` 字符串正则求解） | **43 条方程**（11 UNSAT + 32 SAT 实跑命中） | `sym/..` 在 Node JS `realpathSync` 与 Linux 内核解析分叉穿透工作区；`CCAPP_TEST=1 HOME=<假目录>` 绕过正式封签 |

- **战果总账**：两轮合计实证复现并彻底清零 **62 个真实可达 Bug（16 P0 + 24 P1 + 22 P2）+ 36 项 P3 纵深加固 = 98 项**，同时所有 60 份五路验证套件沉淀进 `verify/` 目录供永久复验。
- **隔离仓开发范例**：`v0.2.17` 的 **12 步工具步骤分页** 先在独立克隆仓 `hachineo-step-window-1211` 完整实现并导出干净 `.patch` 验通，再合入主干，做到主仓开发与独立特性实验互不干扰。

### Stage 6：全业务 A+B+C 纯原生收官与旧 Web 壳彻底清仓（`2026-12-12`，`v0.2.18`）

- **关键提交**：`460954b`（手机浮层抽屉拖拽调宽与横滑手势）→ `a98b223`（主迁移：**514 文件，+54,858 / -57,540，净减 2,682 行**）→ `c66d117`（`v0.2.18` 发版，`v0.2.17..v0.2.18` 累计 `529` 文件、`+55,861 / -57,598`）。
- **清晰的范围边界（A+B+C vs D）**：
  - **全部纯原生重写**：**A 类**（中栏 9 个管理整页 → `ui/pages/*`）、**B 类**（全窗 9 分类响应式设置 → `ui/settings/*`）、**C 类**（右栏 Git / 压缩包 / 144Hz `#viewer` 编辑器 → `ui/files/*`）。
  - **果断不重写、保持孤立按需容器**：**D 类**（xterm 终端、PDF.js、Word/Excel Office、交互 Chromium 浏览器、HTML 沙盒预览与数学公式 → `ui/web/*`），零网关 Cookie、关窗即毁。
- **成果**：彻底删除 12 份 Docked Web Surface 壳层代码、整套旧 Web SPA 与 8.8 MB 重复字体，实现日常使用 **0 常驻 WebView**，APK 从 `32.72 MiB` 骤降至 `24.09 MiB`（瘦身约 26%）。

### Stage 7：体验补齐与安全沙盒加固（`2026-12-12`，`v0.2.19`）

- **关键提交**：`21cc8c9`..`29234f2`。
- **核心动作**：依据全原生后的真实日常使用反馈做定点打磨——恢复交互式内置 Chromium 浏览器与默认断网的虚拟源 HTML 沙盒（含 `iframe` 子帧 CSP + WebRTC 防泄密）、OpenAI 兼容接口多模型配置与一键拉取 `/v1/models`、HEIC/HEIF 传图转码、统一顶部 `UiToast`、软键盘展开时点弹窗先收键盘再贴底、果断移除维护收益低的「构成」皮肤做减法、清零 API 33 专属 `Charset` 字节码调用守住 Android 8.0+ 兼容底线。

### Stage 8：全仓死代码与运行期空转大扫除（`2026-12-12`，`v0.2.20`）

- **关键提交**：`7737e27`（清理主提交：**188 文件，+508 / -6,348，净删 5,840 行**）→ `221ec8b`（`v0.2.20` 发版提交，两提交合计 `193` 文件、`+546 / -6,352`，净删 `5,806` 行）。
- **为什么这一步极其值钱**：7 天高强度 Vibe Coding 必然在边角积累大量退役桥残骸、已被取代的原型类、只写不读的空桩与永不命中的运行期轮询。大扫除一举消除了：
  - 每轮执行前对 32 个纯 `agy` 模式永不加载的 `files/gw/glibc` 文件做无效哈希校验；
  - 聊天刷新必打正式版 `403` 的 `/api/native/reload` 空转与网关每秒空转的热重载定时器；
  - 定时任务页离线阻塞最多 1.5 秒的外网汇率请求；
  - 4 个旧设置原型类（659 行）、40 余处零调用方法、26 个双份打包资产，APK 进一步缩至 **`23.91 MiB`**；
  - 顺带修补 `i18n/scan.mjs` 漏扫根包 `Tr.t/f` 的隐藏盲区与 6 个已失效旧验证脚本。
- **深远价值**：清掉死代码不仅省内存和包体，更重要的是**显著降低了后续 AI 接手维护时的上下文噪音与误改概率**。

---

<a id="ch3-dialogue-anatomy"></a>

## 三、对话实录解剖——人机协作动力学

> 这场项目之所以能成功，不是因为“AI 一次性自动写对了 11 万行代码”，而是因为**人类扮演了极其清醒的产品验收官、风险止损官、多模型裁判长与方法论调度官，而 AI 承担了高密度并发实现、深度取证与机械化验证**。
>
> *注：本章分析已完整覆盖活跃会话（`.claude/projects/`）、回收站归档的全部 13 场对话（`.ccapp-trash/`，含 10 场工程/产品对话与 3 场快速连通性测试，均直接只读解析未打乱会话区整洁）以及 7 日全量代理索引（`conversation_summaries.db`）。*

### 3.1 真实协作规模画像（`2026-12-06` – `2026-12-12`，截至 `v0.2.20` 收官快照）

核自本机 `conversation_summaries.db` 7 日运行记录与 `.ccapp-trash/` 归档（统计口径冻结在 `v0.2.20` 收官节点，已排除本经验整理会话 `1570df1b` 及其复核子代理）：
- **总会话数**：`890` 个代理会话（含主会话与全部子代理），累计 **`93,604` 个执行步**。
- **层级分布**：
  - 顶层主会话（depth 0）：`233` 个（`27,589` 步）——剔除 `85` 个 `≤ 2` 步自动起标题/短探活会话后为 **`148` 场多轮主会话（`27,421` 步）**，其中 **`117` 场为超过 15 步的深度工程对话（`27,168` 步）**；
  - 回收站（`.ccapp-trash/`）归档：`13` 场（其中 `10` 场为实质性工程/产品对话：`3fc7f927`、`a574e33c`、`7d573d58`、`206b8cba`、`8ec36aeb`、`ed8b062f`、`34a64a56`、`674ffacb`、`9d3d7202`、`6e222a87`，另 `3` 场为 1–3 轮快速连通性测试 `661865ee`、`ad28fc6b`、`7290bca7`）；
  - 一级子代理（depth 1）：`228` 个（`19,797` 步）；
  - 二/三级嵌套子代理（depth 2 / 3）：`97 + 332 = 429` 个（`46,218` 步）——其中既包含多阶段 `/teamwork` 编排，也包含早期未加防套娃护栏时模型递归派生的真实教训，正是这一现象直接催生了 `teamwork-guard.mjs` 的全局 `PreToolUse` 深度拦截与叶角色沙箱。
- **代码与测试投资比例**：全仓除 11 万行 Java 与 4.2 万行网关核心业务外，配套沉淀了 2.6 万行 Java 单测、334 套网关回归、1.3 万行 Lean 4 证明与 1.5 万行五路验证代码。正如人类在 `8c86921b` 中感叹“大半篇幅都是测试和验证工具”——**这恰恰是大型 Vibe Coding 在高速迭代下绝不散架的压舱石**。

### 3.2 人类指挥官的 12 个高杠杆决定性动作

回看 7 天内全部关键转折对话（含回收站中的 `3fc7f927`、`206b8cba`、`a574e33c`、`7d573d58`、`8ec36aeb`、`ed8b062f`、`34a64a56`、`9d3d7202`），真正把项目从“差点烂尾的 Demo”推向“圆满成功”的，是人类的 12 个高杠杆动作——**没有任何一招要求人类手写一行 Java，却每一招都精准卡住了工程命门**：

| # | 人类高杠杆动作 | 项目真实对话节点（含回收站） | 产生的工程后果 |
|---:|---|---|---|
| **1** | **用真机并排截图、手画红圈（`-edit.jpg`）与直白审美否决当裁判** | `3e42f4e0`（`样式不一样确实有点奇怪`）、`1e1ab053`（红圈标注原版等待提示与折叠）、`45e93d41`（`点开有时往上展开太不方便`）、`ed8b062f`（回收站：`你这个也太丑了吧`） | 戳破“单测全绿即达标”的幻觉，催生 8 大视觉移植反模式、`SkinRules` 统一收口与 `ChatExpandAnchorHelper` 展开锚点状态机 |
| **2** | **追问性能真相 + 单设备测数前主动“清场”防抢核** | `3dbc313a`（`原生流畅性怎么样？读代码分析`）、`4ae14fcf`（`我把那个会话暂停了，防止影响`）、`206b8cba`（回收站：`无头摸底不影响人家吗？现在没车了该测你了`） | 催生 14 关炼狱压测台、抓出 9 项测尺失真、反编译 `framework.jar`，并杜绝同设备并发会话污染性能基准 |
| **3** | **发现 AI 跑偏立刻急刹止损，不被沉没成本绑架** | `dc80988a`（`另一个 AI 做得稀里糊涂……自己看 GitHub 记录`）、`2b83e89` 撤回自绘文本层 | 叫停劣质手写二级页确立 3 条防偏航铁律；果断砍掉造成视觉漂移的 `ParagraphRenderCache` 回归原生 `TextView` |
| **4** | **给强审查模型先立“防瞎搞约束书”，再做跨模型双盲对抗与乒乓辩论** | `a21e3bf8`（`让 ChatGPT 6.2A 审查，但你得约束好它，不然胡乱瞎搞`）、`6ce427b8`（双盲复审）、`4ae14fcf`（`把你的方法交给 6.2A 讨论，我复制粘贴过去 → 拍板选 A`） | 打破单模型自嗨与盲区：独立捕获 `N01`/`N02`；避免重测已测过的 Arm B；单变量实验精准压低 L3 尾延迟并理性判断收工点 |
| **5** | **看见工具失控马上追问根因，把踩坑固化为永久护栏** | `6ce427b8`（`这小子为啥会套娃呀`） | 直接催生全局 `PreToolUse` 防套娃钩子与 3 个受控叶角色（`teamwork-guard.mjs`），永久根治递归套娃与 429 风暴 |
| **6** | **关键节点拍板节奏、性能不退化底线与务实边界，既不冒进也不完美主义** | `d45b6431`（`先拆再修还是修完再拆？`）、`3fc7f927`（回收站：`我的意思也是 ABC，不做 D……这个改动不会影响我原生的流畅吧？`）、`9d3d7202`（回收站：坦诚自评，聚焦真实用户价值不搞无止境雕花） | 定下「先冻砍 → 修稳核心 → 立刻 P4 拆双包」与「A+B+C 全原生 + D 孤立容器」黄金边界，并在大重构后复跑 14 关 120Hz 守住流畅底线 |
| **7** | **向旧版做“吸星大法”经验对齐 + 追问“你确定？说话要客观”破除 AI 拍马屁** | `206b8cba`（回收站：`调研一下网页版打磨多年的限流、截断、分页、冻结优化，原生有没有吸收？……你确定？说话要客观`） | 防止新版重写丢掉旧版多年踩坑换来的防御机制，并用反问逼出客观事实而非顺从式回答 |
| **8** | **大战役前先 `/plan` 报工作量并选编排档位，善用 `/compact` 与中断续跑** | `d0c67971`（`先告诉我工作量，需要团队模式还是光开子代理`）、`3fc7f927`（回收站：`/plan 先出详细计划再召集子代理大军`） | 避免小活滥用重编排浪费额度、大活无计划乱改失控；系统中断后靠断点续跑稳健推进长战役 |
| **9** | **常规测试见顶时主动引入高维数学武器（六路验证）** | `8c86921b`（`前端和后端代码也能用 Lean 形式验证吗？`） | 点燃 Lean 4 + TLA+ + Z3 + Fuzz + PBT + 差分六路验证大满贯，清零 62 个肉眼极难发现的真实 Bug 与 36 项纵深加固 |
| **10** | **发版前核对“已做优化是否真进正式包” + 跨模型复审喂回核对 + 多端版本三态对账** | `7d573d58` / `34a64a56`（回收站：追查 12 步分页与压测台未入正式包，拍板合入 `v0.2.17`）、`8ec36aeb`（回收站：把 GPT 的“加一种聊天块 + 改一次切会话”走读评审直接喂回本地 AI 核对，并在新代码后追问复查）、`3fc7f927`（回收站：多端并行发版三态对账澄清 `v0.2.18/v0.2.19/v0.2.20`） | 堵住“隔离仓做完却忘合正式版”交付漏斗；用跨模型复审接力而非文件行数检验可维护性；沉淀多端多会话发版三态对齐纪律 |
| **11** | **不懂的工程术语当场要求“说大白话”学透，用生活直觉掌握判断力** | `04784614`（`P95 是 100 帧排名第 95 名，就是实际感受到的卡顿吧？`）、`7d573d58`（回收站：`啥意思？说大白话`）、`8c86921b`（`用大白话讲解测试工具干啥的`） | 指挥官不需要背 API 语法，但掌握 P95、门禁、回归、形式化验证的本质直觉后，就能在每个分叉口做出内行级决策 |
| **12** | **收官期做“死代码大扫除（区分垃圾 vs 上游钩子）”+ 配“眼和手”自治 + 门面与经验资产化** | `c8255bba`（`/boost 调研无意义代码……迁回上游的得留着，没用的删了以后 AI 维护方便吗？`）、`a574e33c`（回收站：打扫仓库 + README 卖点 + 45 秒视频 + `配了眼和手，你来干`）、`105665cc`（DroidHand）+ 本次任务 | 净删 5,840 行死代码与空转，保留上游复用接口，通过端上视觉/操控闭环完成产品级 GitHub 门面与可复用方法论沉淀 |

### 3.3 7 日核心战役对话全景档案（含回收站会话完整脉络）

下表将 7 天内分散在活跃区、`.ccapp-trash/` 回收站与历史索引中的核心对话按 **CST（UTC+8）真实起止日期跨度** 浓缩为可追溯的战役地图：

| 日期跨度（CST） | 会话 ID（来源） | 步数 | 战役主题 | 留下的永久工程资产 |
|---|---|---:|---|---|
| 12-06 ~ 12-07 | `3f539a3b` / `0b5bec09` / `875f815b`（历史索引） | 1,279 | 开工大吉 → 进入 P1 / P2 | `RULES-NATIVE.md`、双 APK 保活架构、P0–P2 基础底座 |
| 12-07 | `1cf8df50`（历史索引） | 830 | 大屏滑动与聊天历史翻页体感分析 | 贴合大屏人眼阈值的历史滑窗与渲染节奏 |
| 12-08 | `3e42f4e0` / `3dbc313a`（历史索引） | 3,527 | 视觉样式全面对齐 + 流畅性源码深挖 | 8 大视觉移植反模式、`SkinRules`、14 关炼狱压测台初版 |
| 12-09 ~ 12-10 | `dc80988a` / `a21e3bf8` / `3930e7ff`（历史索引） | 3,854 | P3 偏航急刹 + 跨模型审查约束设计 + 单变量缓存验证 | 3 条防偏航铁律、双盲约束机制、三刀 L3 缓存雏形 |
| 12-10 | `13d71dc2` / `6ce427b8` / `d45b6431`（历史索引） | 2,559 | 端到端接线清底 + ChatGPT 6.2A 盲审 + 0 重叠分波 + 双轮红队 + P4 转正 | 38 项清单、`teamwork-guard.mjs`、R1+R2 42 项修复、单包转正 |
| 12-10 ~ 12-11 | `45e93d41` / `1e1ab053` / `d0c67971`（历史索引） | 1,232 | 向下展开锚点 + 原版等待/12 步分页对照 + 统一安全分享 | `ChatExpandAnchorHelper`、12 步分页补丁、`Share.java` `sameInode` 防线 |
| 12-10 ~ 12-12 | `4ae14fcf`（活跃） / `206b8cba`（回收站） | 1,754 | 跨模型乒乓调优收官 + Web vs 原生性能赛跑与旧版优化“吸星大法” | 11 轮 A/B 收官数据、9 项测尺纠偏、旧版防御机制查漏补缺 |
| 12-10 ~ 12-11 | `8ec36aeb` / `a574e33c` / `ed8b062f`（回收站） | 1,288 | GPT 双需求可维护性评审喂回核对 + 仓库卫生/GitHub 门面/45 秒演示 + 视觉美学打磨 | `docs/engineering/` 5 份深潜文档、README 改版、跨模型复审接力闭环、视觉精修 |
| 12-11 ~ 12-12 | `8c86921b`（活跃） | 1,020 | Lean 4 + 五路自动化验证全量落地 | `formal/` 7 模型 325 定理 + `verify/` 60 套件，清零 98 项问题 |
| 12-11 ~ 12-12 | `7d573d58` / `34a64a56`（回收站） | 448 | ACP 冷启动切模防脏 + 压测台与 12 步分页合入正式版 `v0.2.17` | 正式版开放压测台、12 步分页、ACP 切模守卫 |
| 12-11 ~ 12-12 | `3fc7f927`（回收站） | 1,027 | 全业务 A+B+C 纯原生化（`/plan` → 子代理大军 → 清仓 Web 壳）+ 多端发版三态对账（`v0.2.18` / `v0.2.20`） | `v0.2.18`（0 常驻 WebView、APK 瘦身 ~9 MB）及 `v0.2.20` 正式发版上线 |
| 12-09 ~ 12-12 | `105665cc` / `c8255bba` / `04784614`（活跃） | 890 | DroidHand 端上操控集成（12-09~12）+ `/boost` 全仓死代码大扫除与术语科普（12-12） | `v0.2.20` 净删 5,840 行死代码与空转、`tools/droidhand/` 操控闭环 |

> *回收站全量覆盖注记：除上表 7 场核心战役回收站会话外，`.ccapp-trash/` 中另收纳了 3 场运维/诊断/自评对话（`674ffacb` 存储空间与旧包清理、`9d3d7202` 产品质量坦诚自评与务实止步边界、`6e222a87` OpenAI 中转桥模型排查）与 3 场 1–3 轮快速连通性测试（`661865ee`、`ad28fc6b`、`7290bca7`），13/13 均已只读核查完毕。历史索引类会话（`DB_ONLY`）仅留存末次修改时间，表中跨度结合上下文与关联提交日期标注。*

### 3.4 大型 Vibe Coding 中 AI 最易犯的 7 种失误与机械克星

| AI 典型失误 | 发生根因 | HachiNeo 真实踩坑案例 | 永久机械克星 |
|---|---|---|---|
| **1. 跨会话失忆、规矩越写越散** | 对话窗口有限，口头约定换个会话就失效 | 早期口头约定不要塞进 `MainActivity`，新会话仍习惯性往根类堆逻辑 | 规矩写进仓内宪法（`RULES-NATIVE.md`）+ 每个子包 ≤30 行 `README.md` 微地图 |
| **2. 单文件无限膨胀与循环依赖** | AI 倾向就近加函数而非拆模块，很快养成 2,000 行上帝类 | 若不封顶，`NativeWorkspaceController` 等核心类会迅速失控并出现环依赖 | `scripts/native-lint.mjs` 扫描 `import` + FQCN，硬拦截单文件上限与无环依赖矩阵 |
| **3. 多 Agent 并行改同文件互踩 & 递归套娃** | 并行子代理缺乏写锁，或子代理再次调用 `/teamwork` / `run_workflow` | 外部模型复审时触发子代理递归套娃与 429 限流 | 0 重叠文件独占排期表 + 每波并发 ≤ 2~4 + 全局 `PreToolUse` 防套娃守卫 + 叶角色白名单 |
| **4. 写脆弱的“源码字符串切片测试”混绿灯** | 用 `src.contains("foo")` 代替真实行为断言，代码重构即碎且测不出逻辑 Bug | 早期部分契约测试靠文本匹配，未能拦截真实状态机竞态 | 强制 TDD 行为单测（真实编译运行）、13 份双向黄金快照、`E1/E2/E3` 证据分级 |
| **5. “修 A 破 B”的跨提交二次回归** | 修复并发/状态机 Bug 时只盯单一路径，与其他修复交叉触发新状态错乱 | Red-Team R1 修完 4 个 P0 后，R2 抓出 23 项几乎全为交叉/二次回归 | **至少两轮全新只读独立红队**：R1 猎杀单点 P0，R2 专猎跨提交二次回归 |
| **6. 盲目“炫技优化”与错误归因** | 凭直觉自造复杂渲染层，或把压测脚本自身误差当真瓶颈 | 自造 `ParagraphRenderCache` 导致视觉漂移；误把 `setHasFixedSize(true)` 的 layout 当动画卡顿 | 先审压测尺子 → 字节码/底层取证 → `OFF / VERIFY / ON` 双算零错配 + 同进程清场反序 A/B |
| **7. 高速迭代遗留大量死代码与空转** | 路线切换（如淘汰双包、退役 Web Surface）后只删入口不删幽灵调用与打包资产 | 留下 32 个每轮空校验 glibc、403 刷新请求、26 份重复打包资产与旧原型类 | 里程碑收官后专设一轮**只读死代码审计（区分垃圾 vs 上游复用）→ 批量清扫 → 全门禁复验** |

### 3.5 Vibe Coding 指挥官高频工程术语大白话速查表

> 脱胎于真实科普对话（`04784614`、`8c86921b`）：指挥 AI 不需要背代码语法，但把这 13 个词彻底想通，就不会被 AI 的技术黑话牵着鼻子走。

| 工程术语 | 一句话大白话 | 指挥 AI 时该怎么用它 |
|---|---|---|
| **门禁（Gate / CI）** | 上岗前的安检门：自动跑静态检查与全套测试，有一项不过就绝对不让合并或出包 | “把这条规矩写进门禁脚本，以后每次改完都自动拦，别靠口头记” |
| **P50 / P95 / Max 帧耗时** | 连画 100 帧从快到慢排队：第 50 名是平时手感（P50），第 95 名是倒霉掉帧时的卡顿感（P95），120Hz 超过 `8.33ms` 就会掉帧 | “别只报平均数，给我看同一环境下的 P50 / P95 / Max 和 >8.33ms 帧数” |
| **PSS 内存** | 应用在手机里实际占掉的真实物理内存（把共享库按比例分摊后），比 Java 堆更能反映会不会被系统杀后台 | “连跑 3 遍看 GC 后 PSS 稳不稳，再拆账是 Java 泄漏还是系统显存图集” |
| **双盲复审** | 请第二个模型审查时，先不让它看第一份报告，独立盲查完再逐条对账找反证 | “先盲查再对账，要求标出 E1/E2/E3 证据等级，交报告即停手” |
| **红队（Red-Team）与二次回归** | 换一批全新只读 AI 专门挑刺攻击刚修好的代码；“二次回归”就是修好 Bug A 却顺手把 B 弄坏 | “第一轮红队清 P0，修完再派第二轮全新红队专门查修 A 破 B 的交叉回归” |
| **`OFF / VERIFY / ON` 双算** | 同一个包内置三档开关：先开 `VERIFY` 同时算新旧两套结果逐字段比对，确保 0 错配才敢开 `ON` | “不许凭感觉上缓存，必须先过双算零错配，再同进程清场反序 A/B” |
| **黄金快照（Golden Fixture）** | 提前录好的一批覆盖各种刁钻边界的“标准答案样本”，前后端各自解析它并对拍，防止口径漂移 | “新增块类型或协议字段，必须同步补黄金快照让两端双向锁死” |
| **Stateful PBT（属性压测）** | 让程序随机乱点几万步组合操作，每次都验证铁律没破；一旦踩雷，自动缩减成最短 5 步复现路径 | “给这个状态机加 PBT，随机跑几千轮看长序列操作会不会撕裂” |
| **Fuzzing + ASan / UBSan** | 拿百万条畸形怪数据往 C 代码和解析器里猛灌，配合内存探针专抓越界、空指针、溢出和正则卡死 | “C 底层垫片和所有安全解析器都上 Fuzz + ASan，测到百万次零崩溃” |
| **TLA+ 模型检验** | 把多进程并发、中途被杀（`SIGKILL`）、磁盘满（`ENOSPC`）的所有排列组合穷举几百万种状态，专抓并发竞态 | “进程池、崩溃恢复和锁文件这些并发雷区，用 TLA+ 穷举状态查死锁和误杀” |
| **Z3 SMT 求解** | 把安全拦截规则写成数学方程，让求解器自动反推“有没有一个刁钻字符串能钻空子绕过拦截” | “把路径守卫和命令拦截喂给 Z3，自动找能不能被软链/引号/特殊字符绕过” |
| **Lean 4 形式化验证** | 用数学证明器按源码 1:1 建模：要么机器证明对所有输入永远安全（0 `sorry`），要么直接给你吐出精确反例 | “挑鉴权、队列、调度、分页这些最致命的核心模块上纯 `Init` Lean 4 建模” |
| **死代码与运行期空转** | 已经没人调的旧类、早该下线的旧接口，以及每次刷新/每轮执行都在白费 CPU 甚至固定报 403 的无效操作 | “收官前开 `/boost` 扫一遍全仓死代码和空转，保留上游复用钩子，其余清光” |

---

<a id="ch4-engineering-laws"></a>

## 四、10 条跨项目可复用 Vibe Coding 工程铁律

> 无论下一个项目是 Android、iOS、Web、桌面端、后端服务还是编译器，以下 10 条铁律全部直接适用：

1. **先立宪法与静态 Linter，再写第一行业务代码**  
   不要相信“我在 Prompt 里嘱咐过 AI”。把目录分层、依赖方向、单文件行数上限、核心类止血线、多语言/资源一致性和安全禁令全部写成**可在 3 秒内返回非零退出码的脚本**，纳入每次提交前必跑门禁。
2. **用 `≤ 30 行` 子包微地图替代万字过时总文档**  
   AI 上下文最怕“为了改一个文件先读 5,000 行文档”。给每个模块目录配一份不超过 30 行、且由 Linter 机器检查行数的 `README.md`（只写职责、入口类、允许/禁止依赖、关键不变量），让任何新会话 5 秒精准定位。
3. **重型改造必须“保活双轨过渡”，且在“修稳核心”后立刻拆双轨**  
   绝不要在未修稳核心链路前原地毁掉稳定基线；也绝不要为了双轨专有的边缘问题拖延转正。遵循**「先冻砍双轨冗余 → 修稳核心 P0/P1 → 立刻切单轨 → 用二进制/产成品验尸锁死旧轨永不复活」**。
4. **范围切割遵守“高价值业务自研 + 极重底层能力隔离复用”**  
   像 HachiNeo 的 **A+B+C 全原生 vs D 类孤立容器** 一样，理性盘点哪些该彻底掌控、哪些（浏览器引擎、PDF/Office 渲染器、终端仿真器）应通过零特权隔离沙盒按需挂载——**克制边界本身就是按期成功的最大杠杆**。
5. **多 Agent 并行必须遵守“写文件域 0 重叠 + 并发有上限 + 禁递归套娃”**  
   并行不是开的代理越多越快。凡共享核心控制器的任务宁可单路串行，独立模块按严格无重叠文件表分波并行（并发 ≤ 2~4），并从底层 Hook/权限上禁止子代理递归派生，每波结束跑全套门禁并独立提交形成可回滚检查点。
6. **核心逻辑必须沉入“零平台依赖的纯模型层”，解锁秒级测试与形式化验证**  
   HachiNeo 的 `ui/model/`（77 文件、0 `android.*`）是整套工程能跑通秒级纯 JVM 回归、Stateful PBT、Lean 4 建模与差分对账的根基。**把状态机、编解码、策略、路由与数学算法从 UI 框架里彻底剥离出来，可测试性立刻提升一个数量级。**
7. **永远不要让“写代码的同一个模型/会话”单独做最终验收**  
   至少引入**一次跨模型双盲复审**（先盲查源码再对照原报告，强制要求找反证推翻首轮结论）与**两轮独立只读红队**（R1 杀 P0，R2 杀修 A 破 B 的二次回归），且所有审查报告强制分级标注证据（`E1 源码闭环 / E2 隔离复现 / E3 真机端到端`）并交报告即停手。
8. **性能优化的唯一正道：先校准尺子 → 底层取证 → 双算零错配开关 → 同进程反序 A/B**  
   任何未经同版本 `OFF / VERIFY / ON` 双算零错配验证的缓存都不得合入；任何收益已呈收敛曲线且逼近平台底层硬件/系统上限的调优，要敢于亮出数据果断收工，更要敢于把过度设计的自绘方案整块撤回。
9. **对安全边界、并发恢复与高危状态机，按 ROI 阶梯动用高维自动化验证**  
   单元测试证明“你想到的用例没挂”，而 Fuzz + PBT + TLA+ + Z3 + Lean 4 专杀“人类和 AI 根本想不到的组合边界”（如 36 进制编号撞车、Unicode 折算绕过、软链+`..` 内核分叉、端口冲突临死反杀）。选对 5% 最致命的模块上重武器，就能换来 95% 的发布底气。
10. **功能封板后必做“死代码与运行期空转大扫除”与“经验资产化”**  
    高速 Vibe Coding 结束后，专门安排一轮只读扫描清理僵尸类、失效轮询、重复打包资产和过时测试，并用本手册式的结构把仓库全貌、踩坑、决策与可复用模板落盘——**让项目结束时比开始时更轻、更干净、更利于下一代 AI 接手**。

---

<a id="ch5-reusable-templates"></a>

## 五、即插即用可复用工具箱（10 套实战模板与编排指南）

> 以下 10 套模板均直接脱胎于 HachiNeo 7 日实战中**经过真刀真枪检验有效**的真实文档、对话模式与提示词，已剥离 HachiNeo 专属细节。下次开启新项目或大重构时，直接复制填空即可使用。

---

### 模板 1：新项目“工程宪法（`RULES.md`）+ 机械红线 Linter”开局模板

将以下骨架写入新仓库根目录 `RULES.md`，并在第 1 天就配套写出 `scripts/lint-arch.mjs`（纳入 CI 与本地提交前必跑）：

```markdown
# <项目名> 长期工程宪法（RULES）

> 生效范围：<核心源码目录>；任何人工或 AI 提交均须严格遵守并经 `scripts/lint-arch.*` 机器拦截。

## 一、模块无环依赖矩阵与行数天花板
| 目录/子包 | 职责 | 允许依赖 | 严禁依赖 | 单文件上限 |
|---|---|---|---|---:|
| `core/model/` | 纯数据模型、编解码、状态机、策略 | 无（零框架/平台依赖） | 任何 UI/IO/平台 SDK | ≤ 300 行 |
| `core/store/` | 单向状态容器与派发器 | `core/model` | 任何视图/网络 | ≤ 250 行 |
| `core/net/` | 协议与 API 客户端 | `core/model`, `core/store` | 任何视图 | ≤ 450 行 |
| `ui/<feature>/` | 独立业务模块 | 基础层 + 公共契约 | 同级其他业务模块互调 | ≤ 450 行 |
| `app/shell/` | 总装配层 | 以上模块 | — | ≤ 450 行 |

- 入口巨石类止血线：`<MainEntry>` 总行数 `≤ <N>` 行，禁止继续堆业务代码。
- 每个子包放一份 `≤ 30 行` 的 `README.md`（职责 / 入口 / 依赖边界 / 关键不变量），机器检查行数。

## 二、质量与性能红线（Linter 必查 8 项）
1. 禁止通配导入（`import *`）并同步扫描全限定类名（FQCN），防止绕过依赖矩阵。
2. 禁止无注释空 `catch {}` 吞错；清理型忽略必须附简短行内注释。
3. 禁止热路径/绘制期对象分配、禁止全量刷新大列表（如 `notifyDataSetChanged`）。
4. 业务视图禁止硬编码主题/环境分支，统一收口到策略类。
5. 静态资源、图标表、多语言词典键集做双向/三向强一致机器校验。
6. 安全禁令：禁止已退役开发桥/测试后门/调试开关泄漏进正式产物（出包后二次验尸）。
7. 禁止编写脆弱的源码字符串切片测试，必须写真实行为单测或黄金快照。
8. 每次交付必过清单：<列出 3–6 条一键命令>。
```

---

### 模板 2：存量系统大重构“双轨保活 → 范围切割 → 拆轨验尸”决策模板

```markdown
# <项目名> 架构迁移路线决策卡

## 1. 模块四分法（先定边界再开工）
- **核心高频主干**（第一批优先重写）：<如主工作台、核心流、输入与高频导航>
- **A / B / C 业务管理与工具面**（第二批高保真迁完）：<如管理页、设置页、常用面板>
- **D 类极重底层能力**（不重写，采用零特权/零 Cookie 隔离容器按需挂载，关窗即毁）：<如浏览器引擎、PDF/Office 渲染、终端仿真>

## 2. 双轨保活与切单轨铁律（先冻砍 → 修稳核心 → 立刻拆双轨）
- **过渡期**：保留旧主力版本作为稳定指挥台，新版本以独立包名/端口并行验证。
- **冻砍池**：凡仅在双轨期出现的缺陷（不修，转正自动消亡）与计划下线的旧入口，一律先移出修复列表。
- **转正准入门槛**：仅当核心主干 P0/P1 清零 + 通过独立红队后，立即切换单轨并彻底删除双轨桥接代码。
- **成品验尸门禁**：写出二进制/产成品扫描脚本，强断言正式包中 0 处残留旧桥类名、旧权限与调试标志。
```

---

### 模板 3：`/teamwork` 零文件重叠分波排期单模板

```markdown
# <战役名> 无冲突分波执行排期

## 全局硬护栏（必须复制进每一个子代理 Prompt）
1. **严禁套娃**：严禁子代理再次调用 `invoke_subagent` / `run_workflow` / `swarm(add)`。
2. **文件写入绝对独占**：只能修改本批次「独占文件域」清单内的文件；发现需改清单外文件，立刻停止并回报主控，严禁越界修改。
3. **先写会失败的行为单测再改实现**：严禁删弱既有测试，严禁写源码 `contains(...)` 伪测试。
4. **严守工程宪法**：改动后不得突破单文件行数上限与无环依赖矩阵。

## 分波矩阵（同波并发上限 ≤ 2~4；共享核心控制器必须拆到不同波串行）
| 波次 | 并行路数 | 任务批次 | 独占修改文件域（实核 0 重叠） | 本波验收门禁 | 提交检查点 |
|---|---:|---|---|---|---|
| Wave 0 | 1 | 锁干净基线 | 既有未提交工作树 | 全量基础门禁 | `chore: checkpoint` |
| Wave 1 | 2 | Worker A: Batch 01<br>Worker B: Batch 04 | A: `<目录/文件集 A>`<br>B: `<目录/文件集 B>` | 基础门禁 + 专项回归 | `fix: wave 1` |
| Wave 2 | 1 | 独占共享核心控制器 | `<共享控制器与核心协议>` | 全量门禁 + 真机冒烟 | `fix: wave 2` |
```

---

### 模板 4：跨模型双盲独立复审提示词模板（直接喂给第二模型）

> 提炼自实战捕获 `N01`/`N02` 的 `原生接线独立复审提示词-ChatGPT6.2A.md`。

```markdown
你是第二位独立审查者，**不是第一份报告的润色者，也不是修复者**。
我要知道三件事：第一轮哪些说对了、哪些说错或夸大了、还漏了什么。
**本轮只核查，交报告后立即停手，严禁修改任何源码、测试或配置。**

## 一、先锁定你看到的精确快照
- 仓库路径：`<REPO_PATH>`；第一轮基线：`<BRANCH>@<COMMIT>`（说明是否有未提交改动）。
- 先记录 `git rev-parse HEAD`、`git status --short`。若版本不一致请写明差异，勿把版本差判作误报。
- 如果工具权限受限无法读源码，直接说明缺什么，绝不要装作审完。

## 二、强制两阶段：先盲查，再对账
### 阶段 A（盲查）
- **先严禁打开第一轮报告与其验证脚本**。
- 沿以下核心端到端链路，从真实用户入口追到后端/存储，再追回最终 UI 展示，独立写出初判清单（编号 `B01...`）：
  1. `<必查链路 1 + 重点怀疑场景>`
  2. `<必查链路 2 + 重点怀疑场景>`
  3. `<必查链路 3 + 重点怀疑场景>`
- 不要把“调到了接口”“返回 200”“弹了提示”当成闭环。

### 阶段 B（对账与反证）
- 打开第一轮报告 `<REPORT_PATH>`，把原编号 `1..N` 与你的盲查结果逐号对应。
- 对每一条**主动寻找能推翻它的机制**（备用刷新、服务端去重、作用域隔离、代次校验、门控开关或产品有意设计）；若机制确实挡住路径，拿代码或行为证据反驳第一轮。
- 仅在发现全新根因时用 `N01...` 新增条目，不凑数。

## 三、证据分级与最低要求
- 关键发现必须给出：`可达入口 → 请求/事件（含关键字段）→ 后端/状态机行为 → 最终存储/UI 表现`（附相对路径与行号）。
- 证据分级：**E1 源码链路闭合** / **E2 真实组件 + 隔离夹具复现（含正常对照组）** / **E3 真机/端到端实测**。
- 禁止把源码 `contains(...)` 或 lint 绿当行为证明；临时夹具放仓库外；禁止触碰真实用户数据与密钥。

## 四、统一交付格式（用于直接合并排期）
1. 先列最多 5 项「建议拦发布」问题及直接后果。
2. 对照表（原编号 `1..N` 每条恰好出现一次，判定仅限：**确认 / 部分成立 / 误报 / 当前版本已修 / 证据不足**）：
   `原编号 | 第二轮判定 | 触发条件 | 两端代码证据 | E1/E2/E3 与实测 | 与首轮分歧/反证 | 最小验收用例`
3. 新增表：
   `新增编号 | 为何非同一根因 | 证据与范围 | 严重度 | 最小验收用例`
4. 结尾给出：**共识 / 分歧 / 还缺的最小实验** 三栏，并另列至少 2 条“看起来像断线、实际接通”的对照路径。交报告即停手。
```

---

### 模板 5：双轮独立对抗红队提示词模板（R1 杀 P0 + R2 杀二次回归）

```markdown
你现在扮演**全新只读对抗红队（Red-Team Round <1 或 2>）**，唯一目标是**击穿刚合入的修复提交 `<COMMIT_RANGE>`**，而不是帮作者证明代码没问题。

## 约束
- 全程只读，严禁修改仓库源码；任何临时复现脚本放仓库外 `<SCRATCH_DIR>`。
- 严禁调用子代理递归派生。

## 重点攻击方向
- **如果是 Round 1（猎杀单点 P0）**：重点攻击空值/并发/异常回滚/状态永久锁死/数据覆盖误删/死循环请求/权限绕过，尽量构造 E2 真实组件复现夹具。
- **如果是 Round 2（猎杀跨提交二次回归与交叉回归）**：重点把 Round 1 的多个修复**组合到同一条用户路径里同时触发**（例如：修 A 引入的缓存/标记/别名/编码规则，是否打坏了 B 的路径、重载窗口、边界字符、撤销/重连或旧契约？）。

## 交付
按 `P0 / P1 / P2` 分级输出缺陷清单：每条含唯一编号、关联旧提交、精确文件与行号、最小可复现步骤与实测输出、以及不破坏既有契约的最小修复建议。
```

---

### 模板 6：性能工程“双算零错配 + 反序 A/B + 自动诊断工单”模板

**A. 同包 `OFF / VERIFY / ON` 优化验收铁律：**
1. 优化前先审计压测尺子：按关重置内存高水位、剔除首帧布局干扰、计时窗内不改 HUD、按 VSYNC 去重、正式跑数关闭重型栈采样器。
2. 任何缓存/快路径必须内置三态：`OFF`（原路径）、`VERIFY`（命中时双算原路径并逐字段断言零错配，错配即落日志并回退）、`ON`（正式启用）。**`VERIFY` 出现哪怕 1 次错配即禁止上线。**
3. 同进程、同设备、同随机种子、同窗口尺寸，以 `OFF → ON` / `ON → OFF` 反序交错跑 ≥ 3 对，剔除冷预热轮，以配对差值中位数 + 全对一致性判定真实收益。
4. 明确标注环境参数（设备型号、OS、刷新率、窗口像素、温度、冷/热连跑），连续复跑 2–3 遍验证 GC 后内存是否收敛于平台（证伪内存泄漏）。

**B. 压测台自动生成的 Agent 定点修复工单（直接内置进你的压测导出脚本）：**

```markdown
### 🚨 <项目名> 压测故障诊断工单
- **压测档位 & 固定种子**：<Preset> | Seed: `<SEED>`
- **环境参数**：<BuildType> | <OS/SDK> | <RefreshHz> | <WindowPx> | <Temp>
- **红/黄灯越界指标（按最严重排序）**：
  1. 🔴 `<stage_id>`：<超标指标> [p50=... p95=... max=... 阶段拆账...]
- **内存快照对比**：`<Base>` → `<Peak>` → `<AfterGC>`（净变 `<Delta>`）
- **黑匣子现场**：<触发样本/最近 5 条关键事件>

---
**给 Agent 的修复约束指令**：
请仅针对排名第 1 的红灯瓶颈给出**最小侵入式修复方案**（严禁顺手重构无关业务逻辑）。
修改完成后，用完全相同的 Seed `<SEED>` 与同环境重跑做前后配对对比；若指标未显著下降或出现视觉/正确性退化，立即回滚本轮改动。
```

---

### 模板 7：六路程序验证 ROI 分级选型矩阵

不要一上来给所有 CRUD 代码写形式化证明，也不要让最致命的 5% 核心裸奔。按模块风险直接对表选武器：

| 验证层级 | 推荐工具 | 投入成本 | 专杀哪类 Bug | 哪些模块值得上？ |
|---|---|---|---|---|
| **L1 静态红线** | 自写零依赖 Linter脚本 | 极低（半天） | 架构腐化、环依赖、行数失控、词典漏键、退役残留 | **100% 全仓必配** |
| **L2 行为单测 + 黄金快照** | 语言原生测试 + 双向 JSON 夹具 | 低 | 协议字段漂移、常规业务逻辑与已知回归 | **所有纯模型层与跨端编解码** |
| **L3 Stateful PBT** | 自研轻量随机序列 + 自动 Shrink | 中低 | 长操作序列撕裂、只读查询隐蔽副作用、多状态交错 | **分页窗口、权限作用域、队列、事件归约器** |
| **L4 Fuzzing (ASan/UBSan)** | `libFuzzer` + JS/Java 随机轰炸 | 中 | C/C++ 内存越界/空指针/溢出、正则 ReDoS、畸形输入崩溃 | **原生 C/Rust 垫片、JSON/Cron/URL/安全守卫解析器** |
| **L5 SMT / 模型检验** | **Z3 (`QF_SLIA`)** + **TLA+ (TLC)** | 中高 | 路径/命令/鉴权字符串绕过；多进程 `SIGKILL` / `ENOSPC` / 锁死与孤儿误杀 | **安全守卫、路径隔离、进程池、崩溃恢复、文件锁** |
| **L6 定理证明 + 差分考官** | **Lean 4（纯 `Init` 零依赖）** + 差分驱动 | 高（按模块精准投入） | 数学编号碰撞、日历/闰年/DST 边界、满容驱逐重放、证明与实现漂移 | **鉴权防线、核心调度器、事件总线重放、关键滑窗/权限不变量** |

> **Lean 4 落地四步铁律**：① 按生产行号 1-to-1 忠实建模（绝不在建模时悄悄修 Bug）；② 先证正向不变量界定真实防线；③ 沿证明失败点构造反例并在真实运行时复现；④ 证明修复版对任意可达状态成立通用定理 + 固化自动回归测试 + 强制 `0 sorry` 与 `#print axioms` 审计。

---

### 模板 8：项目收官“死代码大扫除 + 仓库卫生 + 发版门禁”检查清单

功能全部验收后，不要急着庆祝——开一个独立只读 `/boost` 调研会话，按以下 6 项扫清全仓再打收官包：

1. **运行期空转扫描**：是否存在每轮/定时/刷新触发但永远返回 403/noop、或哈希校验永远不加载的遗留文件、或阻塞离线体验的无效外网请求？
2. **退役架构残骸清扫**：旧原型类、已被替代的旧页面/旧桥接路由、僵尸测试、零调用方法、未用 `import` 与无用静态图标是否已清零？
3. **打包资产去重与瘦身**：检查最终产物（APK / Bundle / Image）内部清单——有无双份打入的资产、重复字体、过长历史日志或仅构建期需要的源文件？
4. **验证与扫描脚本盲区复查**：检查 Linter、i18n 扫描器、测试运行器是否因重构后路径变化产生漏扫盲区，清掉指向已删除模块的破损测试。
5. **跨平台与老版本兼容检查**：检查字节码/依赖是否无意引入高于 `minSdk` / 目标运行时的 API 重载；在干净 CI 环境（非本机缓存环境）跑通全量测试与构建。
6. **发版自举与多端三态对账验收**：先 `git fetch` 并显式汇报三态版本清单（`本会话上次发布` / `GitHub Releases Latest` / `本机未推送工作树与本地包`，防止手机/平板多会话并行时误发旧版本，源自 `3fc7f927` 真实经验）；随后执行成品二次验尸（无调试后门/旧桥残留）、证书指纹校验、更新日志（中英双语），并在真机执行**同签名覆盖升级**确认零数据丢失。

---

### 模板 9：人类总控“开局注入 Prompt”与“四句话诚实汇报协议”

把下面这段直接放进你下一个项目的 `AGENTS.md` 或首次开局消息，可立即避免 80% 的 Vibe Coding 常见翻车：

```markdown
## 项目协作与交付总协议（所有会话与子代理必须遵守）

1. **先读宪法再动手**：修改任何代码前，先读根目录 `RULES.md` 与目标目录 `README.md`；不突破依赖矩阵与单文件行数上限。
2. **禁止擅自改产品行为**：技术底层可重构，但用户熟悉的功能入口、落位、返回路径与默认态不得擅自简化或替换；遇规格与实现冲突先停下来问我。
3. **以完整用户路径为交付单位**：不按“写了几个文件/开了几个代理”报进度；测试必须测真实行为，禁用源码字符串匹配凑绿灯。
4. **并行与防套娃纪律**：多代理并行必须保证修改文件域 0 重叠；子代理严禁再次派生子代理或触发递归工作流。
5. **每轮阶段汇报必须如实回答四句话（严禁写“基本完成”等模糊词；涉及打包/发版时须先附「本会话上次发布 / 远端 Latest / 本机 HEAD」三态版本对账）**：
   - **① 本轮真正能做什么**（具体可运行能力，附关键提交/文件）；
   - **② 真机/实测具体点哪里验收**（明确操作路径与预期现象）；
   - **③ 哪些仅跑了单测/静态检查/只读接线、尚未真机实测**（诚实标明验证边界）；
   - **④ 还缺什么或存在哪些未解风险**（直言不讳，不报喜不报忧）。
```

---

### 模板 10：旧版优化“吸星大法”对齐、跨模型双需求可维护性走读与编排档位选型表

> 提炼自 `206b8cba`（回收站：Web vs 原生优化对齐）、`8ec36aeb`（回收站：将 GPT 的双需求走读评审直接喂回本地 AI 交叉核对与复查）与 `d0c67971` / `3fc7f927`（回收站：按工作量选编排资源）。

**A. 旧版优化“吸星大法”审计提示词（重写/迁移 v1 → v2 时必跑一次）：**
```markdown
请只读对比旧版实现 `<V1_PATH>` 与新版实现 `<V2_PATH>`，逐项清点旧版经过长期打磨沉淀下来的全部防御与优化机制（限流、节流、截断、分页、冻结/唤醒、缓存失效、退避重试、断线恢复、大输入保护）：
1. 列出「旧版有、新版已吸收且有测试」「旧版有、新版漏掉」「旧版有但新版架构下已不需要（说明理由）」三张表；
2. 对“漏掉”的每一项按真实风险排序，给出不破坏新版架构的最小吸收方案；
3. 严禁顺从迎合——如果某项新版其实没做好或比旧版退步，直接拿源码行号和数据指出，保持绝对客观。
```

**B. 跨模型“双需求走读”可维护性试金石（先交给外部模型盲读，再把报告原样喂回本地 AI 逐条核对与排期）：**
```markdown
请不要只看文件行数或目录结构评价这套代码的可维护性。请顺着两个最真实的日常开发需求，端到端走读当前源码：
1. 需求 A（横向扩展）：给系统新增一种业务内容/数据类型，需要改几个文件？边界清不清楚？容易漏哪一处？
2. 需求 B（纵向改状态机）：修改一次核心会话/状态切换行为，会不会触发旧异步回调串台、缓存污染或隐藏竞态？
只输出具体的跨文件耦合点、真实可达的竞态案例和最小结构改造建议（将已验证事实与代码可见的时序风险分开写）。
```
*接力用法（`8ec36aeb` 实证有效）：拿到外部模型输出后，直接粘贴给本地 AI 核对当前工作树——让它表态“赞同哪些、限定/反驳哪些、先修哪一条”，大改后再追问一次“又写了新代码，再核对一遍”。*

**C. 任务编排档位选型表（开工前让 AI 先报工作量再选工具，省额度又防失控）：**

| 任务类型 | 推荐编排档位 | 适用特征 | 必配动作 |
|---|---|---|---|
| **单点 Bug / 小改文案** | 单会话直做 | 涉及 1–3 个文件，边界清晰 | 补回归单测 + 跑定向门禁 |
| **深度调研 / 死代码扫描 / 架构评估** | **`/boost`**（调研 → 独立反驳复核） | 只读分析为主，怕漏看或单一视角偏见 | 要求区分“真问题 / 误报 / 需保留的复用钩子” |
| **中型跨模块改造（2–4 个独立切片）** | **`/plan` → 受控叶角色子代理** | 可拆成 0 重叠文件域，无需多层协作 | 严禁子代理再派生；每片单独验收 |
| **大型战役（10+ 缺陷 / 全模块迁移）** | **`/plan` → `/teamwork` 分波（并发 ≤ 2~4）** | 多模块耦合、需要主控串行调度共享控制器 | 严格写文件域 0 重叠表 + 每波独立提交 + 完成后上双轮红队 |
| **高风险独立新特性实验** | **独立隔离克隆仓 → 导出 `.patch`** | 可能影响核心热路径，需要自由试错且零污染主干 | 隔离仓跑通全套门禁 + 真机验收后再把干净补丁合回主仓 |

---

## 附录：仓库关键资产与历史证据索引

### A. GitHub 仓库内核心入口（`chenshi723/hachineo`）

| 类别 | 仓内路径 | 用途 |
|---|---|---|
| **工程宪法与门禁** | [RULES-NATIVE.md](../../RULES-NATIVE.md) · [scripts/native-lint.mjs](../../scripts/native-lint.mjs) · [scripts/verify-apk-no-devbridge.mjs](../../scripts/verify-apk-no-devbridge.mjs) | 15 子包依赖矩阵、行数红线、144Hz 禁令与成品二次验尸 |
| **测试、CI 与发布治理** | [scripts/build.sh](../../scripts/build.sh) · [scripts/java-tests.sh](../../scripts/java-tests.sh) · [scripts/test.mjs](../../scripts/test.mjs) · [scripts/test-native-tools-browser.mjs](../../scripts/test-native-tools-browser.mjs) · [scripts/ship.mjs](../../scripts/ship.mjs) · [.github/workflows/apk.yml](../../.github/workflows/apk.yml) · [.github/workflows/pr-guard.yml](../../.github/workflows/pr-guard.yml) · [.github/workflows/devkit.yml](../../.github/workflows/devkit.yml) · [.github/workflows/devkit-abi.yml](../../.github/workflows/devkit-abi.yml) · [.github/CODEOWNERS](../../.github/CODEOWNERS) | 零 Gradle 双 SDK 构建、双档 Java 回归、4 池网关测试、四条全 SHA 锁定 CI 工作流、断点续跑发版与仓内审查治理 |
| **形式化与五路验证** | [formal/README.md](../../formal/README.md) · [formal/verify.sh](../../formal/verify.sh) · `verify/{diff,fuzz,pbt,tla,z3}/` | Lean 4.36.0 7 模型 325 定理（0 `sorry`）与 60 份五路可复现验证套件 |
| **AI 协作与协议基础设施** | [gateway/gw/openaicompat.mjs](../../gateway/gw/openaicompat.mjs) · [gateway/gw/teamwork-guard.mjs](../../gateway/gw/teamwork-guard.mjs) | 零改二进制 OpenAI 翻译桥、并发调度池、全局防套娃钩子与叶角色沙箱 |
| **专项工程深潜文档** | [native-architecture.md](native-architecture.md) · [ui-porting-playbook.md](ui-porting-playbook.md) · [performance-engineering.md](performance-engineering.md) · [correctness-and-redteam.md](correctness-and-redteam.md) · [gateway-bridges-and-i18n.md](gateway-bridges-and-i18n.md) | 架构、视觉、性能、红队与网关构建的逐项细节沉淀 |

### B. 本机历史原始战报与对话归档

- `/sdcard/hachineo/HachiNeo-六路验证全部Bug修复总报告-20261211.md`：六路自动化验证 62 真 Bug + 36 加固完整明细与名场面 Top 8。
- `/sdcard/hachineo/原生接线独立复审提示词-ChatGPT6.2A.md`：跨模型双盲独立复审原版实战提示词。
- `/sdcard/hachineo/bug-split-20261210/`（`00-总览与路线决策.md`、`batch-00..06`、`redteam-r1-fix-plan.md`、`redteam-r2-fix-plan.md`）：38 项接线缺口无重叠分波与 R1/R2 双轮红队完整工单。
- `/sdcard/hachineo/parity/hell14-chatgpt-handoff.md`、`chaos-ticket.md`、`perf-report.json`：11 轮 14 关炼狱压测原始横评、自动生成 Agent 诊断工单与实测 JSON 档案。
- `/sdcard/hachineo/原生交互缺口对照-20261210.md`、`原生全量缺口对照报告-20261210.md`、`原生接线复审-20261210.md`、`原生步骤分页调研-20261211.txt`：各阶段完整对照调研原始档案。
- 活跃与回收站对话原始转录本：`~/.claude/projects/-data-data-ha-chi-mia-files-home-workspace/*.jsonl`、`~/.ccapp-trash/*/*.jsonl` 及 `~/.gemini/antigravity-cli/conversation_summaries.db`（本文第 3 章均直接只读核验自上述原始档案，未打乱用户会话区整洁）。
