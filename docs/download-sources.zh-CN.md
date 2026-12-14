# 多源下载：维护手册

[English](download-sources.md) | 中文

> **说明（旧镜像体系已归档）：** HachiNeo 没有镜像站。历史上的 `cccodroid.net` / `dl.cccodroid.net` 镜像体系已归档且不再适用。HachiNeo 的所有下载都直接来自 GitHub Releases（`chenshi723/hachineo`）及下文列出的上游官方来源，仅提供默认关闭的 `gh-proxy.com` 可选兜底。

HachiNeo 从网络获取五类资源。这份文档写清楚每一类从哪下、凭什么信、代码在哪、怎么维护。

**一条总原则：先有信任锚，再下载。** 每一类资源都有不依赖下载线路的校验依据：钉在 APK 里的哈希，或钉在代码里的签名公钥。备用线路本身不需要被信任，只要下载下来的字节仍按信任锚核对，就不会降低安全性。反过来，**任何改动都不能让「从第三方线路拿到的内容」变成信任锚本身。**

---

## 一览

| # | 下载什么 | 来源（按尝试顺序） | 信任锚 | 代码 |
|---|---|---|---|---|
| 1 | 开发工具包（按模块：默认约 350 MB，全部约 740 MB；也支持本地文件） | GitHub Release（`chenshi723/hachineo`）→ 可选 `gh-proxy.com`（默认关） | APK 自带的 `devkit-pin.json`（整包、`devkit.lock.json` 与 `modules.json` 的 sha256，`modules.json` 里再钉每块的 sha256） | `Installer.java`、`Updater.java`、`gateway/gw/modules.mjs` |
| 2 | APK 更新 | 发布列表：GitHub API（`chenshi723/hachineo`）；APK：GitHub Release → 可选 `gh-proxy.com`（默认关） | Android APK 发布签名证书（同一把钥匙才能覆盖安装）+ 发布记录里的 sha256 | `Updater.java` |
| 3 | Antigravity CLI（`agy`） | Google 官方 Antigravity CLI 渠道（`antigravity.google` / 官方 Android manifest） | 官方 manifest 的 sha256（落盘在 `<版本>/manifest.json`，每次启动前由 `claudeseal.mjs` 复核） | `android/assets/scripts/install-agy.mjs`、`gateway/gw/claudeseal.mjs`、`gateway/gw/devside.mjs` |
| 4 | 可选组件索引与组件包 | GitHub Release → 可选 `gh-proxy.com`（默认关） | 钉在 `gateway/gw/components.mjs` 里的 `ed25519` 公钥（`components.json.sig`），签名索引里的逐包 sha256，以及解包后的包内 `MANIFEST` | `gateway/gw/components.mjs` |
| 5 | `pkg`（Termux 软件包） | Termux 官方 → `packages.termux.dev` → `grimler.se` → 高校镜像（清华/中科大/北外/南大，main 与 x11） | 钉在 `pkg.mjs` 里的 Termux 自动构建 PGP 公钥（验 `Release.gpg`），再核 `Release` 与 `Packages` 中的 sha256 | `android/assets/bin/pkg.mjs` |

**通用下载机制**：

- **分段并行**：文件不小于 16 MB 且服务器支持 `Range` 时，将剩余字节拆成最多 4 段并行写入同一个 `.part` 文件，每段进度记在 `.part.seg`。中断后可续传；`.seg` 与 `.part` 对不上时双双作废重来。不支持 `Range` 时回退单连接。代码：`Installer.java` 的 `fetchSegmented`、`gateway/gw/pget.mjs`。
- **低速检测**：APK 与工具包的 Java 下载每 30 秒检查一次窗口吞吐量（低于 600 KB 计为卡住），触发重试或切往下一个已配置来源。代码：`Installer.java` 的 `Slow`。
- **`gh-proxy.com` 可选兜底（默认关闭）**：仅当用户在「设置 → 更新 → GitHub 第三方代理兜底」主动打开后，GitHub 地址失败时才会尝试 `https://gh-proxy.com/github.com/…`。该站是外部公共代理（对方可见你的公网 IP 与请求地址），因此默认关闭；即使开启，下载字节仍须通过上表的 SHA-256 与签名核验。

部分可选组件在首次运行时还会自行拉取上游资产（例如 Blender 从 Debian 官方仓库取本体、从 GitHub 取补丁版 Mesa），由各自首启脚本按钉死的 SHA-256 校验。

---

## 分项说明

### 1. 开发工具包

- 首次安装时可选择从 GitHub 下载，或选择本地 `devkit-ha.chi.neo.tar.gz` 离线包。
- 校验值以 APK 里的 `assets/devkit-pin.json` 为准，由 `scripts/pin-devkit.mjs` 生成；`scripts/build.sh` 会核对它与 `devkit-sources.txt` 是否为同一版本。
- **更换工具包版本**：先发布 devkit Release，更新 `devkit-sources.txt`，运行 `node scripts/pin-devkit.mjs "$(head -1 devkit-sources.txt)" devkit-pin.json`，两者一并提交后再打 APK。
- `scripts/pin-devkit.mjs` 强制核验 `devkit.lock.json.sig` 与 `modules.json.sig` 的 `ed25519` 签名（拉取 `modules.json` 遇非 404 错误直接失败，不静默丢弃模块清单）。
- `scripts/publish-devkit.mjs` 无条件强制核验 `devkit.lock.json`、`modules.json` 和 `components.json` 的签名，缺签名或验签失败一律中止。

### 2. APK 更新

- 发布列表取自 `chenshi723/hachineo` 的 GitHub Releases API。
- 安装由 Android 按发布签名证书把关（`54:17:D7:59:89:DB:D0:B0:56:37:51:EE:69:A8:8A:39:80:C0:AD:53:18:24:BD:DE:A4:1B:D7:CA:DE:F4:0A:90`），`Updater.java` 在提示安装前还会核对 APK 的 SHA-256。
- 本地测试可通过 `home/.config/cccodroid/update-feed` 覆盖发布列表地址。

### 3. Antigravity CLI（`agy`）

- HachiNeo 运行的是**Google 官方原版 Android 构建的 Antigravity CLI（`agy`）**，首次运行时由 `android/assets/scripts/install-agy.mjs` 从官方渠道下载，APK 本身不内置 `agy`。
- 每个已安装版本都会在 `~/.local/share/hachineo/agy/<版本>/` 下保留对应的 `manifest.json`（含 `sha256` 与 `version`）。
- 每次启动 `agy` 前，`gateway/gw/claudeseal.mjs` 都会以 `O_NOFOLLOW` + `fstat` 核验二进制文件的 SHA-256；若文件被改动或清单缺失/损坏，直接拦截启动。

### 4. 组件索引与组件包

- 索引（`components.json` 与 `components.json.sig`）从 GitHub Releases 拉取，使用 `gateway/gw/components.mjs` 中钉死的 `ed25519` 公钥验签。
- 组件包在解包前核对签名索引里的 SHA-256，解包后再按包内 `MANIFEST` 逐文件核验。

### 5. `pkg`

- 仓库列表定义在 `android/assets/bin/pkg.mjs` 的 `REPOS` 中，包含主地址 `base` 与备用 `mirrors`。
- **验签**：先取 `Release` 与 `Release.gpg` 并用 `TERMUX_KEYS` 验签；`Packages.gz` 核对 `Release` 中的 SHA-256；每个 `.deb` 核对 `Packages` 中的 SHA-256。缺签名或签名无效的镜像一律拒用。
- **国内镜像**：清华、中科大、北外、南大同步了 `main` 与 `x11`（不含 `termux-glibc`）。国内镜像可能滞后官方 10–15 小时，遇 404 会自动切换下一个来源。
- Termux 签名钥：`CC72CF8BA7DBFA0182877D045A897D96E57CF20C`（RSA，`termux-autobuilds`）。若上游轮换密钥，须在 `termux-packages` 与多个公钥服务器交叉核实后再更新 `TERMUX_KEYS`。
- **源文件位置**：修改 `android/assets/bin/pkg.mjs`；`android/assets/app/` 是构建产物，每次运行 `scripts/build.sh` 都会清空重铺。

---

## 新增一个来源时的检查单

1. 它提供的文件是否与原始来源**逐字节一致**？抽检 SHA-256。
2. 信任锚是否仍然独立于该来源（钉死哈希或签名校验）？
3. 来源卡住或失败时是否能干净超时切换，不拖慢其他来源？
4. 能否与已有来源续传同一个 `.part` 文件？
5. 同步更新本文的「一览」表与对应分项小节。
