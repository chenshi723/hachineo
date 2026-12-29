# 已知问题与未排除的隐患

[English](known-issues.md) · **简体中文**

这里列出当前平台的真实边界、各家厂商 ROM 限制以及尚未彻底根除的问题。我们倾向把它们摆在明面上，而不是藏起来。如果遇到异常，请在 App 内点 **设置 → 排障 → 到 GitHub 反馈**（机型、系统版本与自检结果会自动填好），写清当时在做什么；需要日志时附带「我卡住了 · 打包诊断」生成的 zip。和机型、厂商系统有关的情况见第 7 节。

---

## 已由纯原生主界面解决的历史 WebView 问题

早期基于 WebView 的主界面曾反复受困于系统 Chromium/WebView 的若干底层顽疾。P4 纯原生工作台将左栏抽屉、主对话流、输入框与右栏文件树全部迁到原生 Android 视图后，以下历史问题已从主力对话路径消失：

- **输入法候选上不了屏（WebView 空输入连接 bug）**：已解决——主输入框现为原生 Android `EditText`（`ComposerView`），直接与系统输入法建立连接。
- **主对话区整屏触摸滚动冻住 / 冷启动消息区空白**：主界面已解决——消息列表现运行在原生 `RecyclerView` 与自定义原生块视图之上，不再受系统 WebView 手势状态卡死影响。系统 WebView 仅在打开停靠整页、设置或文档预览时按需创建，关闭重开（或 3 分钟待机自动回收）即可干净重置，不打断正在进行的对话。
- **顶栏偶发「界面脚本出错：Script error.」**：已从原生主壳消除；隔离的停靠 Web Surface 改用类型化 `WebMessagePort` 通信并带显式错误边界。

---

## 当前已知边界与未排除隐患

### 1. 首次冷滚 Skia 字形与 HWUI 图形缓冲预热

- **现象**：应用冷启动后首次快速滑动一段较长或富文本密集的会话时，最初几帧可能出现轻微预热波动，同时进程 Graphics `PSS` 出现一次性抬升，随后迅速稳定在 120/144 Hz 满帧。
- **原因**：Android 的 HWUI/Skia 渲染管线会在首次绘制时按需构建字形图集、文字排版缓存与 GPU 图形缓冲。首滚增加的 PSS 中 95% 以上来自 HWUI/Skia Graphics 缓冲而非 Java/Native 内存泄漏。
- **详解**：见 [memory-management.zh-CN.md](memory-management.zh-CN.md) 与 [engineering/performance-engineering.md](engineering/performance-engineering.md)。

### 2. 超大单组工具调用的内部步长分页（演进中）

- **现象**：连续同类已完成工具步骤已默认折叠为紧凑批量行（`ToolStepBatchHelper`），长会话也按块窗口分页加载；但若用户手动展开单个包含数百条工具步骤的超大工具组，目前会一次性绑定该组内全部展开行，在中端设备上可能带来短暂排版耗时。
- **方向**：超大工具组内部的按步长增量分页是当前持续推进的性能演进方向。

### 3. Google OAuth 触发 `Verification Required` 账号安全验证

- **现象**：部分 Google 账号在登录、拉取模型清单或调用模型时会触发 Google 额外安全校验（`Verification Required`）。
- **当前行为**：HachiNeo 现已在登录、模型探测、额度查询与运行期 ACP 报错全链路准确识别该待验证状态——不再因本地残留凭据文件而误报「已登录」——并在报错包含官方验证链接时直接给出入口。
- **处理**：在系统浏览器中打开验证链接完成 Google 账号安全验证，完成后返回 HachiNeo 重试即可。

### 4. 折叠屏（真机覆盖仍有限）

纯原生工作台已通过 `Fold.java` 与 `WorkspaceGeometry` 适配左右对折、三折叠与上下悬停姿态（见 [large-screen.zh-CN.md](large-screen.zh-CN.md)）。目前主要在 Android 模拟器上验证，真机铰链与多折行为可能存在差异，欢迎通过 [GitHub Issues](https://github.com/chenshi723/hachineo/issues) 反馈。不习惯可在 **设置 → 外观** 随时关闭折叠屏布局。

### 5. 非桌面方式启动时一闪而过的灰色蒙层

经 `adb`、通知或其他应用（非桌面图标）冷启动时，Android 12+ 会先绘制系统启动画面。虽然已统一底色且不放图标，但在红魔 9 Pro 上开窗瞬间仍有约半秒半透明灰色蒙层压在窗口上，推测为 ROM 自带开窗动画；从桌面图标正常启动不会出现。

### 6. 部分自定义 Gemini 兼容代理看不到附图

附图默认以 `@路径` 交给 Antigravity CLI（`agy`）用文件工具读回，落在「工具结果」里，Google 官方接口原生支持。

部分第三方 Gemini 兼容代理不映射工具结果中的图像：要么直接丢弃（模型回复「没收到图片」），要么把 base64 当纯文本塞进上下文，导致模型读乱码并凭空编造画面。排查时可看该轮输入 token 数：正常读一张图约几百到一千出头；仅两百左右说明图被丢了；暴涨到上万说明被当成了文本。

- **处理**：在自定义 Gemini 兼容端点（`gemini-custom`）设置卡勾选 **「图片随消息一起发（兼容）」**。开启后附图会额外直接放进用户消息（大图先缩至长边 1568 px），同时保留 `@路径` 路线。插话里的大图不缩，仍走文件工具。Google 官方接口无需开启。

### 7. 各家厂商系统、后台冻结与 GPU 芯片

维护者亲手长期实测过的两台机器是 **联想 TB320FC**（ZUXOS，Android 15，骁龙 8+ Gen 1）与 **红魔 NX769J**（中兴系 ROM，Android 14，骁龙）。下方其他品牌的设置路径来自公开资料与社区反馈，具体菜单名可能随系统版本变化；更详细的保活步骤可查阅 [dontkillmyapp.com](https://dontkillmyapp.com)。

碰到问题请用 App 内 **设置 → 排障 → 到 GitHub 反馈**（没有 GitHub 账号可用旁边的「打包诊断」）。使用顺畅也欢迎到 GitHub 提交 [机型报告](https://github.com/chenshi723/hachineo/issues/new?template=device.yml)（或在 QQ 交流群 1137344968 告知），实测机型越多这一节就越可靠。

#### 所有机型共性

- **系统版本**：最低要求 Android 8.0（API 26），已实测覆盖 Android 14、15、16 与 17。
- **后台保活**：App 常驻前台服务通知，足以应对原生 Android 后台限制，**但挡不住厂商自带的冻结与清理策略**。被冻结时网关与正在跑的任务会整体暂停，回到前台才继续；检测到曾被冻结时，设置页会给出对应品牌的调整指引。
- **GPU 组件差异**：高通 Adreno GPU 驱动、GPU 跑分与 `clvk` 依赖 `/dev/kgsl-3d0`（仅限骁龙）。联发科天玑等 Mali GPU 机型可安装 `gpu-driver-mali` 调用厂商自带 Vulkan 驱动，已在 **Redmi K70 Ultra** 与 **vivo V2502A** 实测通过（社区报告）。三星 Exynos 与华为麒麟机型上相关扩展会标示「只限骁龙」；Blender、`llama.cpp` 等组件无匹配驱动时仍可安装并回退 CPU 运行。

#### 联想（ZUI / ZUXOS）· 实测

主力开发设备，全功能实测通过，未见激进后台冻结。

#### 红魔 / 努比亚 / 中兴 · 实测

- **后台约 90 秒冻结整个应用**，前台服务与电池白名单都挡不住。处理：应用信息 → 应用的电池用量 → 电池优化 → **后台运行：允许**。
- 同一页将 **自启动** 设为 **允许**（「自动」会拦截更新后恢复与开机激活 Shizuku）。
- Android 12 起系统设置页隐藏第三方悬浮窗，Shizuku 无线配对码请在通知栏输入。
- 非桌面冷启动偶发半秒灰色蒙层，见第 5 节。

#### 小米 / 红米（HyperOS / MIUI）· 未实测

后台清理较激进：应用信息 → **省电策略：无限制**，打开 **自启动**，并在多任务视图锁定 HachiNeo 卡片防一键清理。

#### OPPO / 一加 / 真我（ColorOS / OxygenOS / realme UI）· 实测

- **一加 Ace 5**（ColorOS 16，Android 16）：首装工具包、对话、终端、可选组件与分屏横屏均正常（社区报告）。
- **一加 Ace 7 Pro**（PMS110，OPlus ROM 17，Android 17）：对话、终端、Shizuku、设备工具、短时后台均正常，23 个可选组件中 20 个可用（社区报告）；`gpu-driver-glibc` 与 `clvk-glibc` 暂不识别 Adreno 840，bionic 侧 `gpu-driver` 正常。
- **后台查杀**：ColorOS 调度仍可能在长时间后台后终止进程。建议设置 应用信息 → 耗电管理 → **允许后台行为**、**允许自启动**，并锁定多任务卡片。

#### vivo / iQOO（OriginOS / Funtouch OS）· 未实测

设置 → 电池 → 后台耗电管理 → HachiNeo **允许后台高耗电**，并在 i 管家开启 **自启动**。

#### 华为 / 荣耀（HarmonyOS / MagicOS）· 未实测

设置 → 应用启动管理 → 关闭 HachiNeo 的「自动管理」，手动开启 **自启动**、**关联启动** 与 **后台活动**。HarmonyOS NEXT 无法安装 Android APK。

#### 三星（One UI）· 未实测

应用信息 → 电池 → **不受限制**，并在 设置 → 电池 → 后台使用限制 中将 HachiNeo 加入「永不休眠的应用」。骁龙版支持 Adreno GPU 组件，Exynos 版回退 CPU。

#### 谷歌 Pixel 与类原生系统 · 未实测

遵循原生 Android 后台规则，前台服务即可满足需要。Tensor G1–G4 采用 Mali GPU（理论上兼容 `gpu-driver-mali`，欢迎社区实测反馈）。

### 8. 极少数断网场景下「等待网关…」偏慢（调查中）

曾有一例三星平板（One UI，Android 16）在离线状态下启动页停留在「等待网关…」约两三分钟后恢复正常，日志显示网关本身正常启动、无报错。

- **处理**：先更新到最新版；遇到停留时请多等一两分钟，不要反复划掉重开（每次重开都会重新计时）。进入界面后到 **设置 → 排障** 导出诊断包反馈给我们。

### 9. 部分 Android 13–16 厂商 ROM 应用内更新读取 APK 签名异常（已补回退）

部分 Android 13–16 厂商 ROM 对未安装的 v1+v2 签名 APK 仅传入 `GET_SIGNING_CERTIFICATES` 调用 `getPackageArchiveInfo` 时，会返回空的 `signingInfo` 或 `getSigningCertificateHistory()`，导致自更新误报「读不到签名」。

- **已修（[`Apk.java`](../android/java/ha/chi/neo/Apk.java)）**：签名校验现已同时传入 `GET_SIGNING_CERTIFICATES | GET_SIGNATURES`，并按 `getSigningCertificateHistory()` 末尾 → `getApkContentsSigners()[0]` → 旧接口 `signatures[0]` 逐级回退。
- **仍碰到时**：请在 [GitHub Issues](https://github.com/chenshi723/hachineo/issues) 反馈机型与系统版本，并从 [GitHub Releases](https://github.com/chenshi723/hachineo/releases) 下载对应安装包直接覆盖安装，数据不受影响。

### 10. 弱网或中途切换代理导致上游断流与会话恢复卡顿

- **现象**：在移动弱网、Wi-Fi/蜂窝切换或代理节点切换瞬间，底层 `agy` 连接上游 Google 接口可能中途断流或长时间无响应；部分场景下冷启恢复会话（`session/resume` / `session/load`）会遇到超时或重试停顿，属于离线单测较难完整复现的真机网络边缘情况。
- **已加固（[`acp-handshake.mjs`](../gateway/gw/acp-handshake.mjs)）**：当 `session/resume` 遭遇超时（`ETIMEDOUT`）、进程意外断开或用户主动停止时，网关不再在同一卡死的子进程上继续串联 90 秒 `session/load` 并长时间占住全局握手锁，而是立即快速失败并保留 `ETIMEDOUT` 超时标识与原会话号。
- **处理**：若一轮长时间停在等待状态，可点击停止中止当前卡住的回合后再重发；切换代理节点后建议先在稳定网络下重试，必要时导出诊断包反馈。

---

## 给开发者：自动化测试动作本身会制造假问题

排查自动化跑出来的滑动、焦点或输入法异常前，请先确认**不跑测试时也能稳定复现**：

- `input swipe` / `input tap` 注入的事件会被部分 ROM 的系统手势监听取消，有时还会凭空多出点击。
- 截屏、开模拟副屏、拉起其他窗口或用 `ime set` 切换输入法，都可能抢走窗口焦点或打断当前输入法连接。
- 涉及拖动、滚动和输入法的问题，一律以真手指与真输入法为准。
- 宿主满载运行全量 `node scripts/test.mjs` 时，`merge.test.mjs` 偶发一次时序抖动；若全量中仅有它失败，可单独运行 `node scripts/test.mjs merge` 复核确认。
