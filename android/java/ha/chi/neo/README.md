# Android 宿主根包说明与设备边界约定（`ha.chi.neo`）

> **上位规范**：[RULES.md](../../../../../RULES.md) · [RULES-NATIVE.md](../../../../../RULES-NATIVE.md) · [兼容与退役冻结清单](../../../../../docs/compat-retirement-ledger.md)
> **包定位**：本包承担 Android 宿主生命周期、系统权限/Provider、进程监督、工具包与 CLI 安装更新、原生库环境装配，以及向 `ui/**` 暴露唯一类型化门面 [NativeHostBridge.java](NativeHostBridge.java)。根包体量与边界由 [native-host-lint.mjs](../../../../../scripts/native-host-lint.mjs) 与只降不升基线 [native-host-lint-baseline.json](../../../../../scripts/native-host-lint-baseline.json) 守卫；`ui/**` 严禁绕过 `NativeHostBridge` 直引根包其他类。

---

## 核心工程结论：留住短小直观的设备边界，不为短方法多加代理层

下列三处设备边界在结构上已有清晰的单写者与机器回归护栏，**当前保持短小直观、直接落地在现有宿主类中，严禁为了“凑拆分数”或机械压缩行数而给短方法再加两层包装类或透传代理**。仅当某一边界未来发生**独立业务增长**并跨过下方明确门槛时，才另立单卡抽取包内类（package-private），且状态写权不得外泄。

---

## 三处有价值的设备边界与后续拆分门槛

### 1. `Updater.java` 的 `agy` 探测与旧 ID 兼容语义（S3-19）

- **现役职责与边界**：
  - [Updater.java](Updater.java) 负责应用、工具包（`devkit`，计划投影已抽至不可变 [DevkitPlan.java](DevkitPlan.java)）与官方 CLI 的版本检查与安装。
  - **兼容 ID 语义（严禁全仓批量改名）**：面向用户的展示名为 `"Antigravity CLI (agy)"`，但协议/持久化主 ID 仍保留 `"claude"`（`Updater.apply` 与 [Priv.java](Priv.java) 同时接受 `"claude"` 与 `"agy"` 别名），在线探测实际执行 [install-agy.mjs](../../../../assets/scripts/install-agy.mjs)（`--check`），磁盘状态沿用 `.agy-uninstalled` 与 `.cache/cccodroid/claude-verified.json`。
  - **三态区分与并发守卫**：严格区分「用户已卸载/缺失（`claudeOff`）」「探测失败」「已是最新/可升级」；`checkClaude()` 持串行锁并与渠道切换延后复查协同，避免在等待 `Priv.confirm` 期间被并发检查冲掉明确错误或状态。
- **当前为何不拆**：`checkClaude()` 与版本解析体量紧凑且紧密依赖 `Updater` 的串行锁与 `Item` 写权，拆成两层转发只会拉长调用路径并制造双写风险。
- **允许再拆包内类的门槛**：仅当 `agy` 探测独立增长（例如新增多渠道元数据协议、独立验签、或子进程调用与 JSON 解析逻辑独立超过 **150 行**）时，才另卡抽取包内 `AgyVersionProbe.java`，且只返回不可变结果（`current / missing / latest / error`），**`Updater` 继续独占 `Item` 写权与串行锁**。
- **回归锚点**：[UpdaterDevkitStagedTest.java](../../../../tests/ha/chi/neo/UpdaterDevkitStagedTest.java)（含 `claudeApplyVer` 卸载/渠道回退与 `DevkitPlan` 不可变快照）、[fix-runtime-wave4-ui-p2.test.mjs](../../../../../gateway/tests/fix-runtime-wave4-ui-p2.test.mjs)、`node --check android/assets/scripts/install-agy.mjs`。

### 2. `ShizukuSetup.java` 的通知与权限恢复职责（S3-20）

- **现役职责与边界**：
  - [ShizukuSetup.java](ShizukuSetup.java) 独占无线调试配对与 Shizuku 激活状态机：`busy` / `handedOff` / `activateQueued` / `activateAfterInstall` 的线程交接、`NsdManager` `_adb-tls-pairing._tcp` 发现句柄寿命（`startPairDiscovery` / `stopPairDiscovery`）、5 分钟单调冷却（`pairCheckCooldownActive`）、退出清理（`onExit`）及权限恢复时机。
  - **真机通知保命细节**：`pairNote` / `failNote` / `cancelNote`（约 60 行）承担 Android 12+ 无线调试页隐藏悬浮窗时的 `RemoteInput` 填码入口、API 34+ `USE_FULL_SCREEN_INTENT` 降级（`canUseFullScreen`）、禁 `CATEGORY_CALL` 防 ROM SystemUI 残影、`setTimeoutAfter` 兜底过期，以及针对联想 ZUI / Android 15 残影通知的 `flushStaleNote` 静默替换清理。
- **当前为何不拆**：通知组装当前仅数十行，且直接响应配对阶段与取消/恢复时序；强拆容易误把 `busy`、交接状态或发现句柄迁出状态机。
- **允许再拆包内类的门槛**：仅当通知渲染或 OEM 通知通道兼容逻辑独立增长（例如新增多阶段交互模板、ROM 特判超过 **150 行**，或出现第二个独立宿主调用方）时，才另卡抽取包内无状态 `ShizukuSetupNotice.java` 专责构造 `Notification`；**`ShizukuSetup` 继续独占 `busy`、交接、`pairDisc`、恢复与取消时机**。
- **回归锚点**：[Wave5AndroidTest.java](../../../../tests/ha/chi/neo/Wave5AndroidTest.java)（`pairCheckCooldownActive` 与 `canUseFullScreen` API 33/34/36 矩阵）、[Wave3SecurityTest.java](../../../../tests/ha/chi/neo/Wave3SecurityTest.java)（通知域分派）、`node i18n/scan.mjs --all`，以及隔离真机核验取消与回前台恢复。

### 3. 原生库入口与加载边界（`Env.java` / `build.sh` / 6 源 7 库 + 预置 `libcc7zz.so`，S3-21）

- **现役职责与边界**：
  - **六源七库（由 [build.sh](../../../../../scripts/build.sh) 编译，[native-outputs.json](../../../../../scripts/native-outputs.json) 强锁定）**：
    1. [seccomp-enosys.c](../../../../native/seccomp-enosys.c) → `libccenosys.so`（glibc preload，`CCAPP_GLIBC_PRELOAD`）
    2. [seccomp-enosys-run.c](../../../../native/seccomp-enosys-run.c) → `libccenosysrun.so`（可执行封装，`CCAPP_ENOSYS_RUN`）
    3. [ptyhost.c](../../../../native/ptyhost.c) → `libccptyhost.so`（终端 PTY 宿主，非阻塞有界缓冲与退出码传播，`CCAPP_PTYHOST`）
    4. [exec-shim.c](../../../../native/exec-shim.c) → **同源双变体** `libccexecshim.so`（glibc `-nostdlib`）与 `libccexecshimb.so`（bionic `-DBIONIC -ldl`）
    5. [loader-run.c](../../../../native/loader-run.c) → `libccrun.so`（W^X 独立加载启动器，`CCAPP_LOADER_RUN`）
    6. [nodump.c](../../../../native/nodump.c) → `libccnodump.so`（按 `CCAPP_NODUMP=1` 作用域设 `PR_SET_DUMPABLE=0`）
  - **独立预置库与辅助产物**：预编译 `libcc7zz.so`（[build-7zz.sh](../../../../../scripts/build-7zz.sh) 产出 + `.sha256` 校验，不经 `build.sh` 源码编译，`CCAPP_7ZZ`）、Node 辅助脚本 [execpath.cjs](../../../../native/execpath.cjs)（`NODE_OPTIONS`）及派生 glibc 加载器 `libldlinux.so`（`CCAPP_LD` / `CCAPP_LOADER`）。
  - **双目标执行边界（`targetSdk 28` vs `targetSdk 36`）**：[Env.java](Env.java) 通过 `nlib(...)` 暴露上述 APK 原生库目录路径，并按 `CCAPP_EXEC=direct`（`targetSdk 28`）与 `CCAPP_EXEC=loader`（`targetSdk 36` W^X 经 `libldlinux.so` + `libccrun.so` + `libccexecshim(b).so`）严格区分两套执行链路。
- **当前为何不拆/不合并**：6 份 C 源码分属不同进程上下文、重入锁约束与安全域（不可合并成通用 C 运行时）；`Env.java` 的 `nlib(...)` 装配直白可读且当前位于根包 600 行红线内，无需再套一层只做 `e.put(...)` 转发的代理类。
- **允许再拆包内类的门槛**：任意新增/改名/新增 ABI 变体必须同步更新 [native-outputs.json](../../../../../scripts/native-outputs.json)、[build.sh](../../../../../scripts/build.sh) 与 [Env.java](Env.java)；仅当 [Env.java](Env.java) 因独立 ABI/加载器策略增长逼近根包 `600` 行上限时，才另卡抽包内 `NativeLibEnv.java`。
- **回归锚点**：[native-outputs.test.mjs](../../../../../scripts/native-outputs.test.mjs)（`node --test scripts/native-outputs.test.mjs`）、`node scripts/test.mjs loader-run`，以及双 target（28 / 36）成品 APK 扫描与真机冒烟。

---

## 宿主包常用门禁

- 静态与根包边界：`node scripts/native-lint.mjs && node --test scripts/native-host-lint.test.mjs`
- 原生库清单离线联检：`node --test scripts/native-outputs.test.mjs`
- Java 两档回归：`sh scripts/java-tests.sh`
- 文档链接校验：`node scripts/docs-link-check.mjs`
