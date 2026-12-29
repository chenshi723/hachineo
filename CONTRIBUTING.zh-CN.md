# 参与 HachiNeo

[English](CONTRIBUTING.md) | 中文

HachiNeo 日常维护基本还是一个人，另有几位社区成员帮忙。安卓机型千差万别，一个人测不过来，也写不过来，所以非常需要帮手。下面按门槛从低到高排，挑你顺手的就行。

先来打个招呼也好：欢迎在 [GitHub Issues](https://github.com/chenshi723/hachineo/issues)（中英文皆可）留言，或加入 **QQ 交流群 1137344968**（[群二维码](docs/assets/qq-group.jpg)）。

---

## 不写代码也能帮上忙

### 报告你的机型

最缺的就是这个。新开一个 Issue，选「机型报告」，说清楚你的手机或平板、系统版本，哪些功能能用、哪些不行。用起来一切正常也值得报一下：知道哪些机型没问题，和知道哪些有问题一样有用。

### 反馈问题

在应用里点 **设置 → 到 GitHub 反馈**，机型、系统版本、自检结果会自动填好，你只要写遇到了什么、怎么复现。不会附上日志和对话内容。

### 报告安全问题

请私下报告，见 [SECURITY.md](SECURITY.md#中文)，别发在公开的 Issue 或群里。

### 校对译文

自 v0.4.3 精简后，应用默认内置 **简体中文（源语言）+ English**（保留通过 `i18n/` 扩展其他语言的社区能力）。仓库采用**双轨国际化**：

- **网关 / D 类工具轨**：`gateway/web/lang-en.js`（英文词典兼键表）及可选社区扩展 `i18n/lang-*.txt`（生成 `gateway/web/lang-*.js`，改法见 [i18n/README.md](i18n/README.md)），使用 `{key}` 占位符。
- **Android 原生界面轨**：内置 `android/assets/i18n/java-en.json`（及未来扩展的 `java-*.json`，所有现存词典键集必须完全一致），使用 `Tr.f` `{0}` 位置占位符。

### 文档和教程

项目文档统一放在 `docs/`。写错的、没写清楚的、你踩过而文档没提的坑，都欢迎补上。

### 在 Issues 和群里帮人答疑

回答一个问题，就少一个人卡住放弃。

---

## 写配方：可选组件

可选组件（Python、Blender、各种语言环境……）沿用上游兼容的 [cccodroid-components](https://github.com/greyoak111/cccodroid-components) 社区配方仓库。每个组件就是一份配方，提交后由 CI 构建、测试、签名，不用在自己手机上折腾，是最适合上手写代码的地方。

---

## 改应用本身

### 目录地图

| 位置 | 是什么 |
|---|---|
| `android/java/ha/chi/neo/` | 安卓宿主壳（Java）：`MainActivity`、安装、更新、通知、Shizuku、`Share`、`NativeHostBridge` |
| `android/java/ha/chi/neo/ui/` | 纯 Java 原生 Android UI，拆为 **15 个无环单向依赖子包**（`model`、`store`、`theme`、`net`、`widgets`、`chat/contract`、`chat/blocks`、`chat/core`、`composer`、`drawer`、`files`、`pages`、`settings`、`web`、`shell`），每个子包均配有 `≤ 30` 行 `README.md`，并由 `scripts/native-lint.mjs` 强制核验依赖方向与单文件行数上限（见 [RULES-NATIVE.md](RULES-NATIVE.md)） |
| `android/assets/bin/`、`android/assets/scripts/`、`android/assets/i18n/`、`android/assets/native-*` | 终端辅助工具与脚本（`pkg`、`install-agy.mjs`）**源文件**、内置原生 `java-en.json` 词典（支持社区扩展）、构建期提取的原生字体（`native-fonts/`）与 D 类隔离工具资源（`native-terminal/`、`native-documents/`） |
| `android/native/` | 几个小原生 C 程序（伪终端、`seccomp-enosys.c`、`exec-shim.c`） |
| `gateway/server.mjs`、`gateway/gw/` | 网关，只用 Node 内置模块：ACP 客户端/连接池、原生预排版层（`native.mjs`、`ui-blocks.js`）、开发版专用调试桥（`openaicompat.mjs`，正式发行版 `SEALED=true` 下禁用）、旧版受管插件清理（`teamwork-guard.mjs`）、会话、文件、Git、组件等。**严禁在 `gateway/gw/` 下新建 `.md` 文件**（见 [docs/native-gateway.md](docs/native-gateway.md)） |
| `gateway/web/` | 无构建离线资源（**无构建步骤、无打包器**）：D 类按需工具资产（`pdfjs/`、`office/`、`vendor/`、`xterm*`）与网关词典（`langs.js`、`lang-en.js` 及可选社区 `lang-*.js`）（见 [RULES.md](RULES.md)） |
| `i18n/` | 网关 / D 类工具译文表（`lang-*.txt`）、词典生成器（`mkdict.mjs`）与完整度扫描脚本（`scan.mjs`） |
| `formal/` | Lean 4.36.0 纯 `Init` 形式化验证套件（9 个模型、396 条公开 / 共 421 条定理、零 `sorry`；早期 7 模型封存于 `v0.2.16` 基线 + 2 套新增核心模型）及 `verify.sh` |
| `third_party/androidx/` | 经核验的最小 18 枚 Apache-2.0 `RecyclerView 1.4.0` 运行闭包（零 Gradle）；`third_party/` 下亦含 `shizuku/`、`glibc/`、`7zip/`、`node-forge/` |
| `devkit/` | 开发工具包（Termux 官方仓库组装）的构建脚本与清单 |
| `server/codnexture-stats/` | 面向 Codnexture（仅 `ENGINE=codex`）的开源零隐私匿名日活统计后端（不存 IP、每日临时盐零点自动销毁） |
| `scripts/` | 构建、发版、静态门禁、契约/回归测试、成品 APK 验尸与工具包哈希钉死脚本（支持 `ENGINE=agy` HachiNeo 与 `ENGINE=codex` Codnexture 双引擎） |

`android/assets/app/` 是构建产物，每次 `build.sh` 都会清掉重来，**别在那里改**。

### 本地提交前四关验证清单

提交 PR 前建议在本地跑通以下四关（CI 在 [`.github/workflows/apk.yml`](.github/workflows/apk.yml) 中自动执行前 3 关及成品 APK 验尸）：

1. **第 1 关 — 多语言、静态架构红线与 D 类工具安全契约**：
   ```sh
   node i18n/scan.mjs --all
   node scripts/native-lint.mjs
   node scripts/native-host-lint.mjs
   node --experimental-vm-modules scripts/gw-lint.mjs
   node scripts/test-native-tools-browser.mjs
   ```
2. **第 2 关 — 两档 Java 编译与契约单测**：
   ```sh
   sh scripts/java-tests.sh
   ```
3. **第 3 关 — 网关全量回归与现役严格 PBT 状态机测试**：
   ```sh
   node scripts/test.mjs
   sh verify/pbt/run.sh --strict
   ```
4. **第 4 关 — 形式化规格核验与成品 APK 验尸（按需执行）**：
   ```sh
   sh formal/verify.sh                                      # 可选：需 Lean 4.36.0（9 模型、396 条公开 / 共 421 条定理、零 sorry；早期 7 模型封存于 v0.2.16 基线）
   node scripts/verify-apk-no-devbridge.mjs dist/hachineo.apk  # 本地出包后核验；CI 自动执行
   ```

### 怎么测 APK

**不用自己配 Android 构建环境。** 推到你 fork 里的分支并开 PR，GitHub Actions 通过测试后会自动构建双版本 APK，在那次运行的 Artifacts 里下载。

PR 的包是用临时测试钥匙签的，和正式版签名不同：要先卸载正式版才能装，**卸载会清掉应用数据**（工具包要重新下载，会话也会没有），最好用一台测试机。想在自己机器上构建，看 [README 的「构建」一节](README.zh-CN.md#构建)。

### 约定

- **先读工程宪法**：
  - **[RULES.md](RULES.md)** 是全仓唯一权威工程宪法根入口，明确分层规范权威、通用铁律与必过交付门禁。
  - **[RULES-NATIVE.md](RULES-NATIVE.md)** 管辖纯 Java 原生 UI（`android/java/ha/chi/neo/ui/**`）、15 子包无环依赖矩阵、144Hz 零 GC 渲染红线、`Tr.f` `{0}` 占位符与 `scripts/native-lint.mjs`。
- **先聊再大改。** 改动较大的，先开 Issue 说一下打算，免得白做。
- **零 Gradle、零前端打包器、最小依赖。** 网关只用 Node 内置模块，D 类 Web 资产离线零打包分发，Android 端直接用 `aapt2` + `javac --release 17` + `d8` 编译（仅在 `third_party/androidx/` 随仓固化经核验的最小 `RecyclerView 1.4.0` 运行闭包）。这是刻意的：手机上随时能改、能测、能出包。
- **界面上的字双轨都走翻译。** 网关 / D 类工具侧 `t("…")`（`gateway/web/lang-en.js` + 现存 `i18n/lang-*.txt`，`node i18n/scan.mjs --all` 核验）与原生侧 `Tr.t`/`Tr.f`（`android/assets/i18n/java-en.json` 及社区扩展 `java-*.json`，`node scripts/native-lint.mjs` 与 `sh scripts/java-tests.sh` 核验）须同步补齐。
- **下载相关的改动**，先读 [docs/download-sources.zh-CN.md](docs/download-sources.zh-CN.md)。原则是先有信任锚再下载，不要让镜像上下的东西变成校验依据。
- **AI 辅助写代码完全欢迎**，这个项目本身就是这么写出来的。但要在真机上测过再提交，PR 里写清楚你怎么测的、在什么机型上。
- 注释写「为什么」，不写「是什么」。
- **不提交二进制、压缩或混淆过的代码。** 第三方代码（`gateway/web/vendor/`、`third_party/` 等）要和上游发布逐字节一致，PR 里写明来源、版本和校验和。每个 PR 都会自动做一次安全初筛（`scripts/pr-guard.mjs`），把 CI 与发版脚本、依赖、第三方代码、看不见的字符、长编码串这些最容易被动手脚的地方标出来；被标「高」不代表有问题，只是合并前维护者会逐行看。

### 合规底线

这个项目能长期存在，靠的是遵守 Google 的条款（见 [README 的「条款与合规」](README.zh-CN.md#条款与合规)）。下面这些改动不会被接受：

- 修改 Antigravity CLI（`agy`）程序本身，或者读取它的凭据文件；
- 共享、中转、转售账户或用量；
- 绕过模型安全限制的越狱功能，或批量控号刷屏；
- 在名称、图标里使用 Google 或 Antigravity 的商标。

### 许可

HachiNeo 与 Codnexture 以 **GNU Affero General Public License v3.0（GNU AGPL-3.0）** 开源发布（见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)），并完整保留历史继承的 [Apache-2.0](LICENSE-APACHE-2.0) 基线。向本仓库提交贡献即表示你同意以 GNU AGPL-3.0 许可发布你的改动。
