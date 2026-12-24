# Architecture diagrams · 架构图

> **Historical snapshot notice (`v0.2.10` @ `6c56b7a`) · 历史快照说明**：The `hachimia-architecture.*` JSON specs and PNG exports in this directory are historical snapshots pinned to `v0.2.10` (`6c56b7a`, predating the P4 pure-native 15-subpackage migration). For the current architecture and rules, see [README.md](../../README.md), [RULES.md](../../RULES.md), and [RULES-NATIVE.md](../../RULES-NATIVE.md). The two ~15k-line generated HTML bundles were retired from the active tree to keep repository diffs clean and remain pinned in Git history below (and reproducible from the JSON specs).

Generated with **[Archify](https://github.com/tt-a1i/archify)** from small JSON specs: rendered to a self-contained interactive HTML, then exported as light and dark PNGs (`<picture>` + `prefers-color-scheme`).
Every component in the specs cites the source lines it describes (pinned to commit `6c56b7a`), so the historical diagram can be checked against that revision.

本目录的 `hachimia-architecture.*` 规格与 PNG 导出图用 **[Archify](https://github.com/tt-a1i/archify)** 生成，钉在 `v0.2.10`（`6c56b7a`）历史快照（早于 P4 纯原生 15 子包迁移）。现行架构与工程规范请以 [README.zh-CN.md](../../README.zh-CN.md)、[RULES.md](../../RULES.md) 与 [RULES-NATIVE.md](../../RULES-NATIVE.md) 为准。两份约 1.5 万行的生成产物 HTML 已从活动分支退役，保留在下方钉死版本的 GitHub 历史记录中（亦可随时由 JSON 规格重新生成）。

| Diagram · 图 | English | 中文 |
|---|---|---|
| Runtime architecture (`v0.2.10` snapshot) · 运行时架构（历史快照） | [light](hachimia-architecture.en-light.png) · [dark](hachimia-architecture.en-dark.png) · [HTML (Git history @ `9d07db5`)](https://github.com/Buddy-Further/hachimia/blob/9d07db5/docs/diagrams/hachimia-architecture.en.html) · [JSON](hachimia-architecture.en.json) | [浅色](hachimia-architecture.zh-CN-light.png) · [深色](hachimia-architecture.zh-CN-dark.png) · [HTML（Git 历史 @ `9d07db5`）](https://github.com/Buddy-Further/hachimia/blob/9d07db5/docs/diagrams/hachimia-architecture.zh-CN.html) · [JSON](hachimia-architecture.zh-CN.json) |

| Format · 格式 | Use · 用途 |
|---|---|
| **PNG** | Light / dark historical visual snapshots · 浅色 / 深色历史视觉参考快照 |
| **HTML** | Interactive historical exports pinned in Git history (`9d07db5`), or regenerated locally from JSON · 钉于 Git 历史（`9d07db5`）或由 JSON 本地重新生成的可交互版 |
| **JSON** | The historical spec itself (`6c56b7a`) — edit it and re-render · 历史规格本体（`6c56b7a`），改它再重新渲染 |

GitHub shows HTML files as source; download the pinned historical HTML from GitHub (or regenerate locally from JSON) and open it in a browser for the interactive version.
GitHub 上 HTML 只显示源码；从上述历史链接下载（或按下方步骤由 JSON 重新生成）后用浏览器打开即可交互。

## Regenerate · 重新生成

Install the Archify skill, then from this directory (replace `$A` with the skill root):

装好 Archify skill 后，在本目录执行（`$A` 换成 skill 根目录）：

```sh
node $A/bin/archify.mjs finalize architecture hachimia-architecture.en.json hachimia-architecture.en.html \
  --repo-root ../.. --quality showcase --json
# light / dark SVG as an intermediate step · 先抽出浅色 / 深色 SVG 作中间产物
node extract-svg.mjs hachimia-architecture.en.html en-light.svg light
node extract-svg.mjs hachimia-architecture.en.html en-dark.svg dark
node check-svg.mjs en-light.svg                 # well-formedness check · 标签配对自检
```

PNG: serve the directory with `node png-server.mjs .` (port 8799), open `http://127.0.0.1:8799/render-png.html` in any browser and run `go()` in the console;
it draws each SVG onto a 2× canvas and posts the PNG back to the server. Rename the results to `hachimia-architecture.<lang>-<theme>.png`.

PNG：`node png-server.mjs .`（端口 8799）起一个服务，任意浏览器打开 `http://127.0.0.1:8799/render-png.html`，在控制台执行 `go()`，
它把每张 SVG 画到 2 倍大小的画布上，再把 PNG 传回服务端落盘。最后改名为 `hachimia-architecture.<语言>-<主题>.png`。

PNG without a browser (what the current PNGs were made with): flatten the SVG for [resvg](https://github.com/linebender/resvg) — CSS variables, `color-mix()` and theme selectors resolved — then render at 2× with the system fonts.
`resvg-wasm` is fetched from npm (`@resvg/resvg-wasm`, MPL-2.0) and not vendored here:

不用浏览器出 PNG（现在这几张就是这么出的）：先把 SVG 化简成 [resvg](https://github.com/linebender/resvg) 能吃的（代入 CSS 变量、算出 `color-mix()`、按主题化简选择器），再用系统字体按 2 倍渲染。
`resvg-wasm` 从 npm 取（`@resvg/resvg-wasm`，MPL-2.0），不放进本仓库：

```sh
node flatten-svg.mjs en-light.svg f-en-light.svg
node resvg-png.mjs <resvg-wasm 解包目录> f-en-light.svg hachimia-architecture.en-light.png
```

### On Android · 在安卓上

Archify publishes files atomically with hard links and checks inode identity. Android's SELinux forbids regular apps from creating hard links in their private directories (`link` → `EACCES`), and the kernel exposes no real file birth time (Node reports ctime instead).
[`android-link-shim.mjs`](android-link-shim.mjs) emulates both inside Node without touching Archify itself. The output directory must not be on `/sdcard` (FUSE), and `TMPDIR` must point to a quiet private directory:

Archify 用硬链接做原子发布并核对 inode。安卓的 SELinux 不许普通应用在私有目录里建硬链接（`link` → `EACCES`），内核也没有真的文件创建时间（Node 拿 ctime 顶替）。
[`android-link-shim.mjs`](android-link-shim.mjs) 在 Node 里把这两点模拟出来，不改 Archify 本身。输出目录不能在 `/sdcard`（FUSE）上，`TMPDIR` 要指向一个没有别的进程在写的私有目录：

```sh
export TMPDIR=$PWD/tmp NODE_OPTIONS="--import=$PWD/android-link-shim.mjs"
node $A/bin/archify.mjs finalize architecture hachimia-architecture.en.json hachimia-architecture.en.html --repo-root <repo> --quality showcase --json
```

The `browser-check` gate needs desktop Chrome / Chromium and is skipped on the phone; the other gates (validate, deliver, check) run.
`browser-check` 这一关要桌面版 Chrome / Chromium，手机上会跳过；其余三关（validate、deliver、check）照常执行。
