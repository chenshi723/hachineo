# Documentation Index / 文档总导航

**中文** · [English](#english)

欢迎来到 **HachiNeo (`ha.chi.neo`)** 文档中心。以下按四类读者整理全部指南、工程深度沉淀、贡献规范与历史归档。

---

## 1. 用户与使用指南

| 文档（中文） | English | 内容简介 |
|---|---|---|
| [设计哲学](design-philosophy.zh-CN.md) | [Design philosophy](design-philosophy.md) | HachiNeo 的产品理念、本机执行定位与取舍边界 |
| [大屏与折叠屏布局](large-screen.zh-CN.md) | [Large-screen & foldable layout](large-screen.md) | P4 纯原生三栏响应式布局、可拖拽分栏条、折叠屏姿态与返回栈规则 |
| [已知问题与未排除的隐患](known-issues.zh-CN.md) | [Known issues & unresolved risks](known-issues.md) | 已由纯原生解决的历史 WebView 问题、当前已知边界与各厂商 ROM 后台实测 |
| [内存判读、排查与内存管家](memory-management.zh-CN.md) | [Memory reading & `cc-mem`](memory-management.md) | `MemAvailable` 判读、`lmkd` 排查、纯原生内存特性与 `cc-mem` 工作原理 |
| [权限说明](permissions.zh-CN.md) | [Permissions](permissions.md) | 应用声明的各项 Android 权限、用途与最小化边界 |
| [PDF 工具箱](pdf-tools.zh-CN.md) | [PDF Toolbox](pdf-tools.md) | 原生右栏离线 PDF 合并、提取、拆分、旋转、压缩与转图片指南 |
| [多源下载与镜像维护](download-sources.zh-CN.md) | [Multi-source downloads](download-sources.md) | 工具包多源下载校验机制与镜像源维护方式 |
| [端上实战：手机编译 Operit2](operit2-on-device-build.zh-CN.md) | [On-device build: Operit2](operit2-on-device-build.md) | 在手机端用 HachiNeo 从源码构建 Flutter + Rust APK 的完整案例 |

## 2. 工程经验与架构深度沉淀

| 文档 | 内容简介 |
|---|---|
| [Vibe Coding 大型工程原生化复盘与可复用实战手册](engineering/vibe-coding-playbook.md) | `chenshi723/hachineo` `v0.2.20` 终态全貌、7 日原生化实施全纪录、人机协作解剖、10 条铁律与 10 套即插即用模板 |
| [纯原生架构全景](engineering/native-architecture.md) | P4 单 APK 纯原生工作台分层、15 子包无环依赖矩阵、状态流与渲染管线（历史专题快照） |
| [Web → 原生 UI 迁移手册](engineering/ui-porting-playbook.md) | 视觉保真迁移、4 套皮肤 Token 体系、双轨字体与组件契约（历史专题快照） |
| [性能工程与 144 Hz 调优](engineering/performance-engineering.md) | 滚动帧率调优、排版/测量缓存、冷滚预热与内存剖面实测 |
| [正确性工程与红队攻防](engineering/correctness-and-redteam.md) | 多轮对抗审计、协议/状态机边界修复与形式化模型闭环 |
| [本地网关、ACP 运行时、多语言与零 Gradle 构建](engineering/gateway-bridges-and-i18n.md) | 双回环安全网关、ACP 进程池、10 语种双轨 i18n 与 CI 四关门禁（历史快照；发行版已下线 OpenAI 桥与团队兼容提示词） |
| [原生网关层接手须知](native-gateway.md) | `gateway/gw/native.mjs` 与 `ui-blocks.js` 沙箱块协议职责与红线 |
| [Android 宿主根包与设备边界说明](../android/java/ha/chi/neo/README.md) | `Updater` agy 探测旧 ID、`ShizukuSetup` 通知与恢复、`Env`/原生库六源七库与双 target 边界及拆类门槛 |
| [形式化验证模型总览（Lean 4）](../formal/README.md) | 零外部依赖 Lean 4.36.0 模型目录（9 模型、396 条公开定理 / 共 421 条定理、零 `sorry`）与 `formal/verify.sh` 复核入口 |
| [多轨验证资产与保鲜期索引（`verify/`）](../verify/README.md) | PBT / Fuzz / Diff / TLA+ / Z3 五轨保鲜期、三类结果分列（工具失败 / 历史反例 / 新回归）与独立 CI 触发边界 |
| [分域兼容与退役冻结清单（Q2=A）](compat-retirement-ledger.md) | 9 类旧客户端/数据兼容项冻结台账（公告后保留 ≥2 稳定版、缺一留用、严禁批删）与离线校验索引 |

## 3. 贡献、规范与国际化

| 文档 | 内容简介 |
|---|---|
| [参与贡献（中文）](../CONTRIBUTING.zh-CN.md) · [Contributing (EN)](../CONTRIBUTING.md) | 开发环境、四关测试矩阵与 PR 提交要求 |
| [仓库总工程宪法（RULES）](../RULES.md) | 全仓唯一权威工程宪法根入口、分层规范索引、通用铁律与必过交付门禁 |
| [原生演进长期工程宪法（RULES-NATIVE）](../RULES-NATIVE.md) | `android/java/ha/chi/neo/ui/**` 15 子包无环依赖矩阵、行数红线与 144 Hz 硬约束 |
| [后端演进长期工程宪法（RULES-GATEWAY）](../RULES-GATEWAY.md) | 网关 4 层 + `workers`/`entrypoints` 单向依赖矩阵、8 个启动装配端口、状态唯一写者台账与 `gw-lint` 门禁红线 |
| [界面多语言协作指南（i18n）](../i18n/README.md) | 网关 / D 类工具与 Android 原生双轨中英（及社区扩展多语言）词典编译与校对流程 |
| [安全策略（SECURITY）](../SECURITY.md) | 漏洞披露渠道、威胁模型与安全响应边界 |
| [隐私说明（中文）](../PRIVACY.zh-CN.md) · [Privacy (EN)](../PRIVACY.md) | 本地数据处理、网络访问清单与诊断包脱敏范围 |

## 4. 历史归档与架构图

| 文档 / 目录 | 内容简介 |
|---|---|
| [HachiNeo 迁移历史归档](archive/HACHIMIA-MIGRATION.md) | 从早期版本迁往官方原生 Android `agy`（ACP）的历史背景记录 |
| [架构图资源（`docs/diagrams/`）](diagrams/README.md) | 历史架构图（`v0.2.10` 快照）JSON 规格与深浅色双语 PNG 渲染脚本 |

---

<a id="english"></a>

## English

Welcome to the **HachiNeo (`ha.chi.neo`)** documentation hub, organized for four reader audiences.

### 1. User & Setup Guides

| Guide | 中文 | Summary |
|---|---|---|
| [Design philosophy](design-philosophy.md) | [设计哲学](design-philosophy.zh-CN.md) | On-device execution philosophy, trade-offs, and design principles |
| [Large-screen & foldable layout](large-screen.md) | [大屏与折叠屏布局](large-screen.zh-CN.md) | P4 pure-native 3-column responsive layout, draggable splitters, foldables, and back-stack rules |
| [Known issues & unresolved risks](known-issues.md) | [已知问题与未排除的隐患](known-issues.zh-CN.md) | Historical WebView issues resolved by native UI, current real boundaries, and per-OEM ROM behavior |
| [Memory reading & `cc-mem`](memory-management.md) | [内存判读、排查与内存管家](memory-management.zh-CN.md) | Reading `MemAvailable`, diagnosing `lmkd` kills, native UI memory profile, and `cc-mem` |
| [Permissions](permissions.md) | [权限说明](permissions.zh-CN.md) | Every Android permission requested and its minimal scope |
| [PDF Toolbox](pdf-tools.md) | [PDF 工具箱](pdf-tools.zh-CN.md) | Native right-pane offline PDF merge, extract, split, rotate, compress, and image export |
| [Multi-source downloads](download-sources.md) | [多源下载与镜像维护](download-sources.zh-CN.md) | Devkit multi-mirror verification and maintenance guide |
| [On-device build: Operit2](operit2-on-device-build.md) | [端上实战：手机编译 Operit2](operit2-on-device-build.zh-CN.md) | End-to-end case study compiling a Flutter + Rust APK directly on Android |

### 2. Engineering & Architecture Deep Dives

| Document | Summary |
|---|---|
| [Vibe Coding Native Migration Playbook](engineering/vibe-coding-playbook.md) | End-state `v0.2.20` repo panorama, 7-day execution chronicle, human-AI collaboration anatomy, 10 laws & 10 reusable templates |
| [Pure-Native Architecture](engineering/native-architecture.md) | P4 single-APK native workspace layers, 15-subpackage dependency matrix, store flow, and rendering pipeline (historical snapshot) |
| [UI Porting Playbook](engineering/ui-porting-playbook.md) | Visual fidelity porting, 4-skin token system, typography, and component contracts (historical snapshot) |
| [Performance Engineering](engineering/performance-engineering.md) | 120/144 Hz scrolling, geometry/layout caches, cold-scroll warm-up, and memory profiling |
| [Correctness & Red-Team Engineering](engineering/correctness-and-redteam.md) | Adversarial audits, protocol/state-machine fixes, and formal verification closure |
| [Gateway, ACP Runtime, i18n & Zero-Gradle CI](engineering/gateway-bridges-and-i18n.md) | Dual-loopback security gateway, ACP pool, 10-language dual-track i18n, and 4-gate CI (historical snapshot; OpenAI bridge is dev-only and teamwork-guard prompts retired) |
| [Native Gateway Handoff](native-gateway.md) | `gateway/gw/native.mjs` and sandboxed `ui-blocks.js` responsibilities and red lines |
| [Android Host Package & Device Boundaries](../android/java/ha/chi/neo/README.md) | `Updater` agy probe/legacy ID, `ShizukuSetup` notification & recovery, 6-source/7-lib + prebuilt `libcc7zz.so` boundaries and split thresholds |
| [Formal Verification Models (Lean 4)](../formal/README.md) | Zero-dependency Lean 4.36.0 model catalog (9 models, 396 public / 421 total theorems, 0 `sorry`) and `formal/verify.sh` entry point |
| [Verification Assets & Freshness Index (`verify/`)](../verify/README.md) | Shelf-life matrix for PBT / Fuzz / Diff / TLA+ / Z3, 3-way outcome triage (tool error / historical counterexample / regression), and decoupled CI triggers |
| [Compatibility & Retirement Ledger (Q2=A)](compat-retirement-ledger.md) | Frozen domain-by-domain ledger for 9 legacy compatibility classes (>=2 stable releases after notice, retain on missing evidence, no batch deletion) |

### 3. Contributing, Rules & Internationalization

| Document | Summary |
|---|---|
| [Contributing](../CONTRIBUTING.md) · [参与贡献](../CONTRIBUTING.zh-CN.md) | Development setup, 4-gate verification matrix, and PR expectations |
| [Root Engineering Constitution (`RULES.md`)](../RULES.md) | Unified root engineering constitution entry, authority hierarchy, universal laws, and required delivery gates |
| [Native Engineering Constitution (`RULES-NATIVE.md`)](../RULES-NATIVE.md) | 15-subpackage acyclic dependency matrix, file-size ceilings, and 144 Hz guardrails for native UI |
| [Gateway Engineering Constitution (`RULES-GATEWAY.md`)](../RULES-GATEWAY.md) | 4-layer + `workers`/`entrypoints` directional dependency matrix, 8 startup wiring ports, state-owner ledger, and `gw-lint` guardrails |
| [UI Translations Guide (`i18n/README.md`)](../i18n/README.md) | Dual-track Chinese/English (and community-extensible) translation workflow for Gateway/D-class Web tools and Android Native |
| [Security Policy (`SECURITY.md`)](../SECURITY.md) | Vulnerability reporting, threat model, and security boundaries |
| [Privacy Policy](../PRIVACY.md) · [隐私说明](../PRIVACY.zh-CN.md) | Local-only data boundaries, network endpoints, and diagnostic scrubbing |

### 4. Historical Archive & Diagrams

| Document / Directory | Summary |
|---|---|
| [HachiNeo Migration Archive](archive/HACHIMIA-MIGRATION.md) | Historical record of the initial migration to native Android `agy` (ACP) |
| [Architecture Diagrams (`docs/diagrams/`)](diagrams/README.md) | Historical (`v0.2.10` snapshot) diagram specs and bilingual light/dark PNG rendering toolchain |
