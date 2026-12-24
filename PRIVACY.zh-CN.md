# 隐私与数据保护说明

[English](PRIVACY.md) | 中文

HachiNeo 没有用户账号体系、没有后端业务服务器、没有对话云同步，也没有任何形式的第一方遥测统计。本页逐项说明哪些数据留在你的手机上、应用与网关在什么条件下会联网访问哪些外部地址、怎么逐项关掉它们、上游闭源二进制的边界在哪里，并给出对应的源码位置供核查。

## 1. 零第一方遥测与本地数据存储

- **零第一方遥测与闭源统计 SDK**：HachiNeo 本身不包含任何使用统计上报、持久化设备实例 ID（`iid`）、崩溃自动上传，也未集成 Google Play Services、ML Kit、Firebase、Sentry 等任何闭源统计或广告 SDK。原生界面与 D 类离线工具容器所用的全部脚本与字体（[`gateway/web/vendor/`](gateway/web/vendor/)）均随包离线内置，不请求任何外部 CDN。
- **关于上游 Antigravity CLI（`agy`）的边界披露**：HachiNeo 运行的是你首次启动时从 Google 官方渠道下载的原版闭源二进制 `agy`（校验记录的 SHA-256，绝不反编译或打补丁，见 [`android/assets/scripts/install-agy.mjs`](android/assets/scripts/install-agy.mjs)）。`agy` 进程直连 Google 服务进行认证与模型推理，其进程内部可能包含受 [Google 条款与隐私政策](https://policies.google.com/privacy)约束的官方诊断/遥测逻辑；该流量属于上游官方客户端自身行为，不经过 HachiNeo 任何服务器。此外，网关在构建子进程环境（[`gateway/gw/claude.mjs`](gateway/gw/claude.mjs) `claudeEnv`）时统一注入 `CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC="1"` 抑制非必要流量。
- **凭据、会话与自定义字体只留本机私有目录**：
  - 应用声明 `android:allowBackup="false"`（[`android/AndroidManifest.xml`](android/AndroidManifest.xml)），对话记录、API 密钥与登录凭据仅存放在应用私有目录（`files/home/`）下，不进系统云备份。
  - Google 账户登录走 `agy` 自己的 OAuth 流程；HachiNeo 仅在本地检查凭据 JSON 文件是否为非空对象，**不提取、不记录、不上传任何 OAuth 令牌字段**（[`gateway/gw/agy-creds.mjs`](gateway/gw/agy-creds.mjs) `hasAgySessionFiles`、[`gateway/gw/login.mjs`](gateway/gw/login.mjs)）。
  - **本地导入的用户自定义字体（`u:<id>`）**：用户自行导入的 TTF/OTF/WOFF/WOFF2 字体文件按文件头魔数本地校验后，仅存储于本机应用私有目录（`files/home/fonts/` 及本机缓存 `files/user-fonts/`）并仅在本机离线提供（[`gateway/gw/fonts.mjs`](gateway/gw/fonts.mjs)、[`android/java/ha/chi/neo/ui/theme/UserFontStore.java`](android/java/ha/chi/neo/ui/theme/UserFontStore.java)），**绝不上传或外发**。
- **本地用量与诊断脱敏**：
  - 「用量」页只读取本机私有目录下的会话文件统计次数与 Token，零网络请求（[`gateway/gw/usage.mjs`](gateway/gw/usage.mjs)）。
  - 「打包诊断」在本地生成压缩包并交给系统分享面板前，会先抹除密钥、令牌、邮箱以及你发给模型的消息正文，且不包含会话记录（[`android/java/ha/chi/neo/Share.java`](android/java/ha/chi/neo/Share.java) `bundleLogs`）。
  - 「到 GitHub 反馈」仅在你主动点击按钮时读取机型与自检摘要拼成浏览器预填链接，由你亲眼过目后自行决定是否提交，绝无后台自动发送（[`gateway/gw/feedback.mjs`](gateway/gw/feedback.mjs) `issueDraft`）。

## 2. 出站网络请求全量清单与控制开关

除你在终端或对话里主动让模型执行的联网命令外，应用与网关自身可能发起的网络请求只有以下几类：

| 用途 | 默认状态与控制开关 | 目标地址 | 发送了什么 | 校验与源码位置 |
|---|---|---|---|---|
| **模型推理与账户登录** | 你发消息或登录时触发 | Google 官方接口（经 `agy` ACP 协议），或你自行配置的 Gemini 兼容端点（`gemini-custom`） | 你的提示词、工具返回结果及该接口对应的认证凭据（直连 Google 或你填写的 Gemini 端点，不经任何 HachiNeo 服务器中转） | [`gateway/gw/acp.mjs`](gateway/gw/acp.mjs)、[`gateway/gw/providers.mjs`](gateway/gw/providers.mjs)、[`gateway/gw/login.mjs`](gateway/gw/login.mjs) |
| **自动检查更新与问题版本记录** | 默认开启（更新每 6 小时、签名兼容记录每 3 小时）；可在 **设置 → 更新 → 自动更新** 一并关闭 | `api.github.com`（`chenshi723/hachineo`）、`raw.githubusercontent.com`、`antigravity.google` 及 Google 官方 `agy` manifest 服务 | 标准 HTTPS `GET`（不含任何设备指纹或账号信息） | APK 验签名证书 + SHA-256；工具包验钉死 SHA-256 / `ed25519` 签名；`agy` 验官方 manifest SHA-256 及内置 `ed25519` `.sig`（[`android/java/ha/chi/neo/Updater.java`](android/java/ha/chi/neo/Updater.java)、[`android/assets/scripts/install-agy.mjs`](android/assets/scripts/install-agy.mjs)、[`gateway/gw/ccverified.mjs`](gateway/gw/ccverified.mjs) `refreshVerified`） |
| **维护者远程公告** | 默认开启（每 3 小时）；可在 **设置 → 更新 → 接收维护公告** 彻底关闭（不影响已知问题版本拦截） | `raw.githubusercontent.com/chenshi723/hachineo/main/notices/notices.json` | 纯静态 `GET`（不带任何本机参数；关闭后零请求） | 强制核验内置 `ed25519` 公钥分离签名 `.sig`（[`gateway/gw/notices.mjs`](gateway/gw/notices.mjs) `refreshNotices`） |
| **GitHub 第三方代理兜底** | **默认关闭**；仅在你主动开启 **设置 → 更新 → GitHub 第三方代理兜底** 且官方源失败时启用 | `gh-proxy.com`（外部第三方公共代理） | 下载请求的公网连接 IP 与目标 GitHub Release URL（开启前请知悉对方无隐私契约） | 下载产物仍强制核对钉死 SHA-256 与签名（[`android/java/ha/chi/neo/Installer.java`](android/java/ha/chi/neo/Installer.java) `ghProxyEnabled`、[`gateway/gw/pget.mjs`](gateway/gw/pget.mjs) `ghProxy`） |
| **工具包 / 组件 / 端侧模型按需下载** | 首次安装或你在「扩展」页点击安装时触发 | GitHub Releases、Termux 官方及高校镜像、魔搭 / HuggingFace | 标准文件下载请求 | 全部核对钉死 SHA-256、Termux PGP 签名或 `ed25519` 索引签名（[`gateway/gw/components.mjs`](gateway/gw/components.mjs)、[`android/assets/bin/pkg.mjs`](android/assets/bin/pkg.mjs)） |

如果你希望后台完全不向 GitHub 或 Google 更新源发起轮询，只需在 **设置 → 更新** 中同时关掉「自动更新」与「接收维护公告」。本地导入的用户自定义字体（`u:<id>`）仅存于本机应用私有目录，不会产生任何出站网络流量。

## 3. 手机权限边界与敏感界面硬隔离

- **绝不申请的权限**：不申请相机（`CAMERA`）、麦克风（`RECORD_AUDIO`）、粗略或后台定位（`ACCESS_*_LOCATION`）、通讯录、短信、通话记录、日历（`READ_CALENDAR`）、应用使用统计（`PACKAGE_USAGE_STATS`）、通知栏监听（`NotificationListenerService`）或实时录屏投影（`MediaProjection`）。
- **设备工具与无障碍多重护栏**：
  1. 默认全关；开启需通过系统锁屏生物识别签名（[`Consent.java`](android/java/ha/chi/neo/Consent.java)）及应用前台原生确认框（[`DeviceTools.java`](android/java/ha/chi/neo/DeviceTools.java)）；
  2. 默认「用时自动开」模式在空闲 10 分钟后自动调用 `disableSelf()` 关闭无障碍服务（[`A11y.java`](android/java/ha/chi/neo/A11y.java) `scheduleIdle`；若手动切为「常开」则保持开启直至你改回），绝不后台偷偷复活；
  3. 遇到密码框（`isPassword()`）自动剥离文本与描述；无障碍通道遇到当前活动窗口为支付宝、云闪付、手机银行、2FA 动态口令应用、密码管理器及系统权限控制器（`A11y.isProtectedPackage`）**硬性拒绝读屏、截屏与手势操作**；
  4. 内存态安全守卫（[`gateway/guard/cc-guard.mjs`](gateway/guard/cc-guard.mjs)）与 ACP 权限确认链（[`gateway/gw/acp.mjs`](gateway/gw/acp.mjs)）对触碰密钥文件、读屏点按、读剪贴板、向外分享文件强制逐次确认。

## 4. 第三方模型服务商与第三方调用风险提示

当你将消息、代码文件、截图或无障碍读取的界面文本发送给所配置的模型服务商（包括 Google 官方接口、Codnexture 中的 OpenAI / ChatGPT 官方接口，或你自行填写的任意兼容第三方接口）时，这些内容会直接发往该服务商处理并受其隐私政策约束。若使用来路不明的第三方调用端点，对方运营者完全可以看到经过的 API Key、代码与对话内容——请切勿在不可信的第三方调用上处理敏感私密数据。

## 5. 双引擎隐私边界：Codnexture（`ENGINE=codex`）

本仓库同源构建 **HachiNeo**（`ha.chi.neo`，`ENGINE=agy`）与 **Codnexture**（`ha.chi.codnexture`，`ENGINE=codex`）两款应用，两者遥测边界严格区分：

- **HachiNeo（`ENGINE=agy`）保持绝对零第一方遥测**：无任何日活上报、无统计开关，也不会向任何统计服务器发起请求。
- **Codnexture（`ENGINE=codex`）仅内置可随时关闭的零隐私匿名日活计数**（[`android/java/ha/chi/neo/CodexAnonStats.java`](android/java/ha/chi/neo/CodexAnonStats.java)），仅用于了解开源后的日活规模与版本/系统占比：
  - **目标地址与上报字段**：向 `POST https://117.72.43.36/cnx-stats/v1/ping`（走系统默认 CA 校验 TLS，请求体不超过 512 字节）发送且**仅发送**三项：`anon_id`（应用私有目录本地生成的随机 UUID v4，不读取也不关联 IMEI、Android ID、OAID 或任何账号信息）、`app_version`（应用版本号）与 `os_api`（Android API 等级数字）。
  - **频次与零阻塞**：按北京时间（UTC+8）每天首次启动最多发送 1 次（当日升级版本后再补记 1 次）；后台守护线程异步发出，超时 4 秒，失败静默忽略，绝不阻塞启动、对话或登录。
  - **随时一键关闭**：可在 **设置 → 通用 → 允许发送匿名日活统计** 关闭；关闭瞬间立即清除本地保存的随机 `anon_id` 及日期/版本记录，日后若重新开启会生成全新的随机 UUID。
  - **开源可审计服务端（[`server/codnexture-stats/server.py`](server/codnexture-stats/server.py)）**：服务端不记录也不落盘客户端 IP；仅使用当日临时随机盐对 `anon_id` 做 `HMAC-SHA256` 当日去重，过北京时间零点自动销毁旧盐值与去重表，只保留聚合计数（当日 DAU、版本分布、系统版本分布）。
- **Codex CLI（`codex`）**：Codnexture 在本机按需下载开源的 OpenAI Codex CLI（`codex`，Apache-2.0，来源 `chenshi723/codex-android-16k` 并核验 SHA-256），推理与登录直连 OpenAI / ChatGPT 或你自行配置的端点，不经过任何维护者中转服务器。
