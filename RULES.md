# HachiNeo 仓库总工程宪法（RULES）

> **唯一根入口与分层权威**：本文件为全仓通用总宪法；细分领域以各自下位规范为准，发生冲突时优先服从本文件通用铁律：
> - **Android 原生 UI（15 子包矩阵、144Hz 红线与行数上限）**：[RULES-NATIVE.md](RULES-NATIVE.md)
> - **后端网关与守卫层（4 层无环矩阵、启动装配端口、状态写者与 `gw-lint` 红线）**：[RULES-GATEWAY.md](RULES-GATEWAY.md)
> - **原生网关预排版与 `ui-blocks.js` 沙箱**：[docs/native-gateway.md](docs/native-gateway.md)
> - **DroidHand 设备自动化子树（Java 8 兼容与协议契约）**：[tools/droidhand/README.md](tools/droidhand/README.md)

---

## 一、全仓通用铁律（不可突破）

1. **纯 Java 17 零构建链与 P4 单 APK**：Android 端仅以 `aapt2` + `javac --release 17` + `d8` 直接编译，**严禁引入** Gradle、Kotlin 或 Jetpack Compose；P4 单 APK 永久退役 `DevBridgeProvider` 与 `sharedUserId`。
2. **零依赖 Node ESM 网关与零前端打包器**：`gateway/` 仅使用 Node.js 内置模块；`gateway/web/` 仅保留 D 类按需工具资源（`pdfjs/`、`office/`、`vendor/`、`xterm*`）与多语言词典，**严禁引入** npm 运行时依赖或 Webpack/Vite/TS 等打包构建链。
3. **D 类 Web 资产离线隔离红线**：`ToolWebPane` 等按需工具资源必须离线同源随包提供、运行于随机 `.tools.hachineo.invalid` 虚拟源，强制严格 CSP、禁用内联脚本与外链、不挂载宿主 `CCApp`，进程保持 **0 网关 Cookie**。
4. **DroidHand Java 8 兼容**：`tools/droidhand/` 子树面向设备端独立编译与低版本运行时，须保持 Java 8 源码兼容，不得引入 Java 9+ 专有语法或 API。
5. **双轨国际化（内置中英双语，支持扩展）**：网关/D 类 Web 侧使用 `t("...")` 命名占位 `{key}`（内置 `gateway/web/lang-en.js`，社区可按需扩展 `i18n/lang-*.txt`）；Android 原生侧使用 `Tr.t`/`Tr.f` 位置占位 `{0}`（内置 `android/assets/i18n/java-en.json`，若存在扩展词典 `java-*.json` 则须保持键集强一致）。
6. **禁止空 `catch {}` 吞错**：全仓严禁新增无内容、无注释的空 `catch {}`；仅清理型忽略允许留空，且须写明简短行内注释说明降级理由。
7. **单写者状态归属**：跨模块共享状态必须声明唯一写所有者（Owner），其他模块仅经明确接口或事件只读订阅或请求变更，禁止跨文件裸改共享状态。
8. **禁止脆弱测试与波次命名**：严禁新增源码文本/注释区间切片测试或按临时波次命名的测试；测试须面向公共契约、状态机或真实输出断言。
9. **严禁在 `gateway/gw/` 下新建 `.md` 文件**：防止启动完整性校验 `APP.check()` 与 `FILES` 清单误判（网关原生文档统一放 [docs/native-gateway.md](docs/native-gateway.md)）。
10. **绝不把“零字面引用”当死代码**：删除类、方法、键或脚本前，必须排查反射、`NativeHostBridge`、动态拼键、`i18n`、脚本入口、JNI/C 垫片与资产清单。
11. **改行为先列全入口矩阵**：涉及审批、状态、会话、模型、凭据与权限模式的行为改动，先盘点 RPC、HTTP 路由、`engine-port`、AGY/Codex 适配与 Android 端入口并补行为回归，严禁只修单一入口。
12. **严禁用扩豁免或敷衍注释换绿灯**：禁止扩大 `*-baseline.json` 额度或新增源码文本断言换绿；业务异常须记日志、返回错误或上抛，禁止以 `/* 忽略 */` 糊弄业务失败。
13. **文档只写稳定不变量，易变数字交给机器**：`RULES*.md` 与架构文档禁止硬编码模块数、分层计数、文件行数与测试数，统一指向 `scripts/gw-layers.json`、`scripts/gw-lint-baseline.json`、`scripts/native-host-lint-baseline.json` 等机器真源；历史阶段报告显式标注快照版本与归档定位。

---

## 二、必过交付门禁

| 门禁 | 执行命令 | 说明 |
|---|---|---|
| 文档链接与品牌完整性 | `node scripts/docs-link-check.mjs` | Markdown 断链、活跃脚本/Lean 引用与 HachiNeo 品牌证书校验（纯 `.md` PR 被 `apk.yml` 跳过，改文档须本地必跑） |
| 门禁脚本与规则引擎单测 | `node --test scripts/docs-link-check.test.mjs scripts/java-tests-registry.test.mjs scripts/native-host-lint.test.mjs scripts/gw-lint-rules.test.mjs` | 离线校验文档检查器、Java 测试注册表、宿主 lint 与 `gw-lint` 规则引擎 |
| 后端静态架构红线 | `node --experimental-vm-modules scripts/gw-lint.mjs` | 网关 4 层 + `workers`/`entrypoints` 单向无环、零外部依赖、大文件/空 `catch`/顶层副作用收缩基线与测试卫生 |
| 原生静态红线 | `node scripts/native-lint.mjs` | 15 子包无环依赖、单文件上限、`java-en.json` 及扩展词典键一致、图标与安全禁令 |
| Java 双档单测 | `sh scripts/java-tests.sh` | 纯 JVM + `android.jar` 契约、对比度、防爆舱与状态机回归 |
| 双轨 i18n 扫描 | `node i18n/scan.mjs --all` | 校验网关/Web 侧与原生侧全部已注册语种（默认中英双语）缺译、未接入中文与孤儿键 |
| D 类工具安全契约 | `node scripts/test-native-tools-browser.mjs` | 隔离 `ToolWebPane` / 浏览器面板安全与 CSP 契约 |
| 网关回归套件 | `node scripts/test.mjs` | 网关安全、ACP、沙箱排版与全量接口回归 |
| 属性测试（PBT 严格模式） | `sh verify/pbt/run.sh --strict` | 固定种子现役生产状态机属性测试（7 套件，与 `apk.yml` / `verify.yml` 对齐） |
| 形式化核验（改模型/逻辑时） | `sh formal/verify.sh` | Lean 4.36.0 校验 9 模型（396 公开定理 / 共 421 定理、0 `sorry`；注：早期 7 模型封存于 `v0.2.16` 规格基线，日常防回归以现役单测与 PBT 为准，详见 [formal/README.md](formal/README.md) 与 [verify/README.md](verify/README.md)） |
| 成品 APK 验尸（出包必跑） | `node scripts/verify-apk-no-devbridge.mjs <apk>` | 强断言 Manifest 与 DEX 无 `DevBridgeProvider`/`sharedUserId` |

- **CI 工作流索引**：主构建与发布门禁在 [.github/workflows/apk.yml](.github/workflows/apk.yml)；独立多轨验证（PBT / Fuzz / Diff / TLA+ / Z3 / Lean 4）在 [.github/workflows/verify.yml](.github/workflows/verify.yml)（总索引见 [verify/README.md](verify/README.md)）；DroidHand 独立门禁与单向镜像校验在 [.github/workflows/droidhand.yml](.github/workflows/droidhand.yml)。
- 面向用户的界面文案与内置提示词中，严禁新增旧品牌 `Claude` / `cccodroid` 字样（真实磁盘路径与协议标识除外）。
