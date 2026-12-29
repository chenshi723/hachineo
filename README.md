# HachiNeo <img src="android/res/mipmap-xxxhdpi/ic_launcher.png" width="40" align="absmiddle" alt="HachiNeo icon" />

**English** · [简体中文](README.zh-CN.md) · [Docs](docs/README.md) · [Discussions](https://github.com/chenshi723/hachineo/discussions) · [Issues](https://github.com/chenshi723/hachineo/issues) · [Contributing](CONTRIBUTING.md)

**Turn your Android phone or tablet into a real local AI coding workstation: run the official unmodified Antigravity CLI (`agy`) with Google OAuth, Gemini API keys, or custom Gemini-compatible endpoints, a built-in Android 16+ Native Work Island (Live Updates), and 19 modular Linux toolkits (329 official Termux packages total, 273 in the full bundle) — build signed APKs on-device, run Chromium / Blender / Godot / Office, and orchestrate parallel AI sessions with no root, no proot, no cloud sandbox, and zero telemetry.**

[![Release](https://img.shields.io/github/v/release/chenshi723/hachineo?color=4285f4&label=release)](https://github.com/chenshi723/hachineo/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/chenshi723/hachineo/total?color=4285f4)](https://github.com/chenshi723/hachineo/releases)
[![Stars](https://img.shields.io/github/stars/chenshi723/hachineo?color=4285f4)](https://github.com/chenshi723/hachineo/stargazers)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84)
![Chinese & English](https://img.shields.io/badge/Languages-zh_%2B_en_(extensible)-0ea5e9)
[![Lean 4 & PBT](https://img.shields.io/badge/Verify-9_Lean_4_models_%2B_7_live_PBT-16a34a)](verify/README.md)
[![Obtainium](https://img.shields.io/badge/Obtainium-Track_Updates-7A6AF5)](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22ha.chi.neo%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fchenshi723%2Fhachineo%22%2C%22author%22%3A%22chenshi723%22%2C%22name%22%3A%22HachiNeo%22%7D)
[![License: AGPL v3](https://img.shields.io/badge/License-AGPL_v3-blue.svg)](LICENSE)

<p align="center">
  <a href="https://github.com/chenshi723/hachineo/releases/latest/download/hachineo.apk"><b>Download APK</b></a>
  &nbsp;·&nbsp; <a href="#45-second-product-showcase">Watch 45s demo</a>
  &nbsp;·&nbsp; <a href="#what-you-can-actually-do-on-your-phone">What you can do</a>
  &nbsp;·&nbsp; <a href="#how-hachineo-compares">Compare</a>
  &nbsp;·&nbsp; <a href="#install">Install guide</a>
  &nbsp;·&nbsp; <a href="https://github.com/chenshi723/hachineo/discussions/1"><b>💬 Device Check-in &amp; Feedback</b></a>
</p>

> 💬 **Tried HachiNeo on your device?** Take 10 seconds to drop your phone/ROM in our [**Device Check-in & Quick Feedback thread**](https://github.com/chenshi723/hachineo/discussions/1) (no formal template needed) or upvote ideas with 👍 in the [**Feature Wishlist**](https://github.com/chenshi723/hachineo/discussions/2) — Chinese users can also join **QQ group `1137344968`** ([QR](docs/assets/qq-group.jpg)). If it helped you code on the go, a **⭐ Star** means a lot!

<p align="center"><img src="docs/assets/hero.jpg" alt="HachiNeo native Android AI coding workstation" width="100%" /></p>

## 45-Second Product Showcase

> **Sound on recommended** — original synth soundtrack + bilingual EN/ZH captions. *Historical showcase recorded on an earlier release (featuring 10-language switching with Arabic RTL, 4 Monet skins, and legacy cron scheduling; since v0.4.3 the app has streamlined to built-in Chinese & English with extensible `i18n/`, 3 skins × 6 themes, and interactive/background-task workflows while keeping on-device APK builds, 3-pane Eruda studio, Bank/2FA-shielded device tools, zero telemetry, and Lean 4 + live PBT verification).*

https://github.com/user-attachments/assets/81e55efa-8032-4b1e-8182-8b3631fcdb4e

## What You Can Actually Do On Your Phone

Most mobile AI tools turn your phone into a dumb screen for someone else's cloud container. **HachiNeo keeps execution on your own silicon** — no laptop, no root, no monthly proxy tax:

| Capability | What happens right on your Android phone / tablet |
|---|---|
| **Build real software & signed APKs on-device** | Ship with **19 modular toolkits covering 329 native Termux packages** (273 in the full bundle: `clang 21`, Python 3.14 / `uv` / `ruff`, Node 26 / `bun` / `deno`, OpenJDK 21 / Kotlin / Scala / Maven, Go 1.27, Rust, PHP, Erlang / Elixir, Lisp / Scheme, Nim / Crystal / D, Haskell, `aapt2`/`d8`/`apksigner`, `git` / `git-lfs`, `tmux`) with **no root and no proot**. Extend on demand via `pkg install`, compile & sign APKs directly on your phone, or plug in an OTG cable to debug another phone with `usb-adb`. |
| **Desktop-class creative, web & AI modules** | One-tap `ed25519`-verified optional modules: **Headless Chromium** (AI browses web, screenshots & exports PDFs), **Blender 3D** (GPU rendering), **Godot** (export Android game APKs), **LibreOffice / OCR / LaTeX / Typst**, **ffmpeg 9 hardware encoding (>3× faster via `h264_mediacodec`)**, local **`llama.cpp`**, and **`cc-mem`** RAM guard for heavy builds. |
| **Multiple accounts & endpoints in parallel** | Mix & match **official unmodified Google `agy`** (Free / Pro / Ultra / Enterprise), **Gemini API keys**, or **custom Gemini-compatible endpoints** across up to **16 concurrent chats**, with subagent teamwork, mid-turn **Send now**, and **Stop that truly stops**. |
| **Optional AI eyes & hands (Shizuku + Device Tools)** | Optionally enable **1-tap wireless Shizuku** (no PC, auto-reconnects on reboot) & **Device Tools MCP** so AI can read screens, tap apps, notify, and pre-fill drafts — **hard-blocked in code** on banking apps, Alipay, password managers, 2FA authenticators, and system permission dialogs. |
| **Universal Android 16+ Work Island (Live Updates)** | Uses standard Android 16/17 `POST_PROMOTED_NOTIFICATIONS` + `Notification.ProgressStyle` with **zero overlay permission and no companion app** to drive Honor Magic Capsule, ColorOS Fluid Cloud, Xiaomi HyperOS Super Island, and Pixel / OneUI Live Updates — featuring **10 action-specific vector icons**, dynamic progress ring, strict payload redaction, and 1-tap return/review actions. |
| **144Hz pure-native studio & bilingual UI** | Not a sluggish WebView wrapper: **pure-Java zero-Gradle Android UI** with **zero-Chromium cold startup**, **VSYNC-paced smooth streaming reveal**, and **120Hz `p50 3.67 ms` / `0%` jank**. Landscape tablets & foldables unlock a **3-pane studio** (chat + terminal / Git diff / offline PDF, Word, Excel, and live HTML games with **offline Eruda click-to-edit**). Includes **3 skins × 6 themes** (`OklchMonet` wallpaper colors + custom fonts) and built-in **Chinese & English** UI (extensible via `i18n/`). |
| **Daily-driver trust: 0 telemetry + Lean 4 & live PBT gates** | **No backend server, no Play Services, zero first-party telemetry**, dual-loopback single-use HMAC auth, and `.tools.hachineo.invalid` 0-cookie isolated tool containers. Core security/protocol state machines have **9 Lean 4.36.0 models (396 public / 421 total theorems, 0 `sorry`)** as formal specification baselines (7 base models archived at `v0.2.16` + 2 newer cores), while every commit is continuously guarded by live Node/Java unit tests and **7 strict stateful PBT suites**. |

## How HachiNeo Compares

| | Cloud AI Sandboxes | Termux + SSH / CLI Wrappers | **HachiNeo** |
|---|---|---|---|
| **Where code executes** | Remote ephemeral container | Manual CLI setup or remote PC | **Native on-device Linux (19 modules / 329 pkgs, no root / no proot)** |
| **On-device APK, Chromium, Blender, Godot** | Impossible | Heavy manual patching | **One-tap signed modules, hardware ffmpeg >3×, OTG `usb-adb`** |
| **Mobile & tablet UX** | Basic web chat | Tiny black terminal | **144Hz pure-native UI, 3-pane studio, Eruda pick, 3 Monet skins** |
| **Models & privacy** | Single vendor, code leaves device | DIY scripts | **Official `agy` + Google OAuth / Gemini API key / custom Gemini endpoints · 0 telemetry** |
| **Language & verification** | Usually English-only | No GUI | **Chinese & English built-in (extensible) · 9 Lean 4 models (396 public theorems) + live PBT** |

<p align="center"><img src="docs/assets/gallery.jpg" alt="HachiNeo native chat, Monet skins, Lean 4, Git & terminal" width="100%" /></p>

<details>
<summary><b>Under the hood for systems engineers</b> — 15 acyclic <code>ui/*</code> packages, L3 zero-GC rendering, 10-char binary relocation, <code>seccomp-enosys</code> &amp; 9 Lean 4 models</summary>

- **Zero-Gradle Pure-Java Native UI**: 15 acyclic `ui/*` subpackages (`model` → `shell`, including native `ui/pages/` and `ui/settings/`) + minimal audited `RecyclerView 1.4.0` closure ([`third_party/androidx/`](third_party/androidx/README.md)); 3 skins × light/dark (`shise`, `qiusuo`, `zhuyue`) with pure-JVM `OklchMonet`; GPU `translationY` 120/144Hz IME animation (0 measure/layout per frame); warm scroll `p50 3.67 ms` / `p95 4.67 ms` / `0` jank frames at 120Hz; L3 rendering caches (`ParagraphGeometryCache` + `CodeWidthCache` + `CodeEdgeMetricsCache`), zero-GC inline code pills (`onLayout` flattened `float[]`), blast isolation (`BlockShellFrame` + `SafeBlockBinder`), and on-device custom font import (`u:<id>`).
- **No-Root Native Linux Execution**: 10-char same-length prefix relocation (`com.termux` → `ha.chi.neo`), `seccomp-enosys.c` shim, and `targetSdk 36` `exec-shim.c` + bundled glibc loader — dual APKs (`targetSdk 28` & `36`) built without Gradle.
- **On-Demand Isolated Tool Containers & Native ACP Runtime**: All core workspace UI, 5 center management pages (`ui/pages/`), and 9-category settings (`ui/settings/`) are 100% pure-Java native with zero persistent WebViews. Only D-class on-demand tools (terminal, PDF/Office viewer, in-app browser, math preview) mount `ToolWebPane` under per-instance random `.tools.hachineo.invalid` origins with 0 gateway cookies, strict CSP, disabled SSE, lazy hardening (`ToolWebPane.ensureWebViewHardened()`), and no host `CCApp` bridge. Connects directly to unmodified official `agy` ACP (native `/teamwork` and `/boost` pass through untouched).
- **Formal & Live Verification ([`formal/`](formal/README.md) · [`verify/`](verify/README.md))**: 9 pure-`Init` Lean 4.36.0 models (0 Mathlib, 396 public / 421 total theorems, 0 `sorry`; base 7 models frozen at the `v0.2.16` spec baseline, 2 newer cores added for Peer Bridge and Native Dialogs), paired with active Node/Java regression suites and 7 strict stateful PBT suites guarding current production code.

</details>

## Why

Android already runs on a Linux kernel. When you use AI on a phone and the model needs to actually do something (write code, compile C/C++, run Python / Node, build APKs and push with git), the work usually goes to a cloud sandbox and the phone is just a screen. HachiNeo brings execution back to your own device: the cloud does model inference, while your code, files and toolchain stay local, the environment persists across sessions, and the agent can reach the device itself. See **[Design philosophy](docs/design-philosophy.md)**.

> HachiNeo is an independent, third-party project and is not affiliated with Google. It runs the **official, unmodified Antigravity CLI (`agy`)**:
> downloaded from Google's official channel at install time, verified against the official sha256 manifest, never modified.

## Features

Expand any category below for the full feature breakdown:

<details>
<summary><b>Native Workspace, Chat, Viewers, Git &amp; Terminal</b> — 144Hz chat, multi-column tablet layout, docked offline viewers, Eruda DevTools, Git panel, tabbed terminal, bilingual Chinese/English UI</summary>

- **Official Antigravity CLI with a native GUI**: chat, streaming output, thinking, tool calls, file browser, session history.
  - Messages sent while Antigravity is working wait at the end of the chat marked *Queued*; **Send now** delivers one into the running turn without interrupting it. **Stop only stops** — queued messages are paused, never sent automatically.
  - `/compact` and other built-in commands show their results immediately.
  - Each reply shows a live generation timer that settles to the total time when it finishes.
  - **Appearance, skins, and custom fonts**: 3 skins (light/dark = 6 themes, including the OKLCH Monet color-picking skin `shise`), light, dark, or following the system (status bar included). Fonts ship offline with the app so the phone's system font never breaks layout; Settings lets you pick the interface font, response font (serif / sans), text size (small / medium / large / XL), or import your own local TTF/OTF/WOFF/WOFF2 font files (`u:<id>`, kept strictly on-device).
  - Your messages sit on the right and replies span the width, as in the desktop app. Tool calls between two pieces of reply text fold into one "N steps" line; tap to see each step. Groups with a pending approval or a failure open by themselves. Under each reply: **Copy** (raw Markdown) and **Share** (system share sheet). Replies render Markdown with tables, task lists, LaTeX math, and syntax-highlighted code blocks.
  - **Tablets in landscape and unfolded foldables**: depending on the window width, the layout becomes two columns (chat plus a workspace on the right) or three (plus a docked sidebar). Files, the docked viewer, the terminal, and the in-app browser open on the right without covering the chat, and you can drag the divider between them.
  - **Work survives the background**: you get a system notification when a turn finishes or Antigravity is waiting for your approval. It shows no heads-up banner. The notification only offers *Deny* and *Open*; to allow a command you have to return to the app and read it in full. If the system kills the app, reopening it marks the unfinished turn as *Interrupted* with a *Continue* button, and queued messages are still there.
  - **Session management**: the Chats page in the sidebar searches message content and filters, and you can pin the chats you use most. Deleted sessions go to a recycle bin first. Pick sessions one by one or all at once and export them as a zip — save it anywhere with the system *Save to* picker, or share it directly — then import the zip on another device and carry on where you left off.
  - **Terminal** (top bar): a real terminal with tabs, running the same bash and toolchain Antigravity uses — hx (Helix), less, top, git and the rest. A row of extra keys supplies what phone keyboards lack (Esc, Tab, sticky Ctrl / Alt, arrows, Home / End, PgUp / PgDn, paste, font size); a text view lets you long-press to select and copy output. Terminals keep running when you close the panel and replay their output when you come back.
  - **Docked file viewer / editor** (from the file browser): edit text and code and save — if the file changed on disk after you opened it (say Antigravity edited it), you are asked before anything is overwritten. Markdown renders with an edit toggle; images open fit-to-screen and tap to 1:1; PDFs render offline with [pdf.js](https://mozilla.github.io/pdf.js/) (CJK text and password-protected files included), pages drawn only as they scroll into view. Word and Excel files open directly; PowerPoint and legacy `.doc` files convert to PDF once the LibreOffice component is installed. `.html` files show as live pages — CSS, JS and images they reference (in the same folder or a parent folder) load, and the page reloads when the file changes, so a browser game Antigravity wrote is playable with one tap. The top-right **Share** button hands the file through the unified guarded share pipeline to the system share sheet.
  - **DevTools**: HTML previews and the in-app browser can open the bundled [Eruda](https://github.com/liriliri/eruda) — elements, console, network, storage — offline. With it on, **Pick element** puts the selector and a short HTML snippet of whatever you tap into the message box, so you can tell Antigravity what to change.
  - **Git panel** (from the file browser or the editor): see changes, history and line-by-line diffs, tick files and write a message to commit, and also discard changes, switch or create branches, pull and push.
  - **Switch right under the input box**: model, thinking effort (`reasoning_effort`), and permission mode. On a new chat's start screen you can pick the project and model before you say anything.
  - Drag the compaction line on the provider and model page to choose where compaction starts.
  - **Task list & subagents**: when Antigravity works through a long job, its **task list** sits above the input box, and subagents get a card of their own: one row each with status and current step, a log of who messaged whom and why, and their briefs and reports saved as files in the project. Background commands are listed there too; when there are several they fold into one line you can open to see and stop each one.
  - **Attachments**: the top row of the ＋ panel is Attach file, Take photo, Screenshot and Browse files. Take photo opens the system camera; the photo is scaled to 2048 px on the long side and turned upright before it's attached. Screenshots go through Shizuku; long-press Screenshot to take one in 5 seconds, giving you time to switch to the app you want. Sharing to HachiNeo from another app attaches the file too.
  - **Paths in replies are links**: tap an absolute path such as `/storage/emulated/0/…/report.pdf` (or `file.js:12`) and it opens in the viewer; a folder opens in the file browser. Antigravity is told to write full paths so this always works. Tool cards that read or write a file get a ↗ button too.
  - **In-app browser** (globe in the top bar): web links in replies open inside the app — handy for checking a dev server at `http://127.0.0.1:<port>/`. On wide screens it opens in the workspace on the right, next to the chat. It uses the system WebView, so it adds no download. Sign-in pages still go to your normal browser.
  - **UI in Chinese and English** (Simplified Chinese source + English translation across both Web and Native tracks; open-source i18n tooling in `i18n/` lets the community add more languages anytime).
- **Projects**:
  - A project is a working directory plus its `AGENTS.md` / `CLAUDE.md` and default provider, model, effort and permissions; sessions are grouped under projects by directory.
- **Usage and limits**: the second half of the top bar subtitle shows what is left on the current provider and warns you when it runs low, paired with a slim context progress bar along the top bar's bottom edge. The Usage page records conversations, active days and models used, with a monthly report card to save or share; it counts usage only, never content.

</details>

<details>
<summary><b>Providers, Modular Linux Toolchain, Optional Components &amp; Device Integration</b> — Google OAuth / Gemini endpoints, 19 modules / 329 Termux packages, Chromium / Blender / Godot / LibreOffice, Shizuku, Device tools, Memory manager</summary>

- **Several ways to connect**:
  - Sign in with a Google account inside the app (personal Free / Pro / Ultra, or a Gemini Enterprise / Google Cloud business account); after authorizing in the browser you are brought back, or you paste the authorization code. The account card shows your usage limits with their reset times.
  - Gemini API key (Google AI Studio).
  - Any custom Gemini-compatible endpoint (`gemini-custom`), with its own address and key.
  - **Per conversation**: the provider, model and effort in Settings are defaults; picking something inside a conversation changes only that one. Several conversations can run at once — one on a Google account, another on a Gemini API key or custom Gemini endpoint — without getting in each other's way.
- **The toolchain installs by module** (Extensions → Toolkit modules): split into **19 modules** (base + 18 on-demand optional modules, plus 4 automatically shared runtime layers): base, CLI extras, C/C++ build, Autotools & Perl, Android build, GPU graphics, audio/video, docs & data, Go, Node.js ecosystem, Rust, Python tools (`uv` / `ruff`), JVM languages (Kotlin / Scala / Groovy / Maven), PHP & Composer, Erlang & Elixir, Lisp & Scheme, native-compiled languages (Nim / Crystal / D), retro languages (Tcl / Gforth / GnuCOBOL / SWI-Prolog), and Haskell (GHC / cabal). You pick modules on first install and can add or remove them later. Each one lists its purpose, main commands, size, dependencies and which components use it; typing a command from a module you have not installed tells you where to find it.
- **Optional components** (Extensions → Optional components): large tools that don't ship with the app; download them only if you need them. Each build matches a specific toolchain release, is checked against its SHA-256 and a per-file manifest before anything is installed, and uninstalls cleanly.
  - **Browser component (headless Chromium)**: lets Antigravity open pages headlessly — screenshots, PDF export, the rendered DOM, and scripted browsing with `puppeteer-core`. It comes with a skill that tells Antigravity how to use it.
  - **Community components** from the components repository. Dev: GitHub CLI (gh), Godot (headless runs, APK export), Graphviz / PlantUML diagrams, Hugo, reverse engineering (rizin, binwalk). Media: Blender (headless compositing and rendering, 3D on the GPU), LilyPond (music engraving), a music production toolchain. Office: LibreOffice, Pandoc, a PDF toolbox, OCR (Chinese and English), LaTeX (Tectonic, with Chinese support). AI: llama.cpp. 3D and science: OpenSCAD, GNU Octave, scientific Python (numpy / scipy / matplotlib). EDA: ngspice / gnucap, Icarus Verilog / Yosys. GPU: Snapdragon driver (Vulkan / OpenGL / OpenCL), Mali driver, GPU benchmarks. Net: Cloudflare (wrangler), rclone, QQ bots (native NapCat / SnowLuma, OneBot v11). Indexes are ed25519-signed and rejected if they do not check out; community components are labelled as such, and builds nobody has verified on a real device ask first.
- **A complete development toolchain** (273 packages in the full bundle, 329 unique packages across 19 modules, taken from the official [Termux](https://termux.dev) repositories; see [devkit/README.md](devkit/README.md) for build & lockfile details):
  - C/C++: clang 21 / lld, binutils / nasm, make / cmake / ninja, gdb / strace, plus Autotools, Perl, bison / flex / gperf / libtool / ccache.
  - Languages: Python 3.14 (pip, venv, tzdata, uv / ruff), Node 26 (npm, npx, pnpm / yarn / bun / deno), plus modular Go 1.27 (rebuilt with Android `linker64` argv fix & EACCES fallback), Rust (`rust-analyzer`), JVM (Kotlin / Scala / Groovy / Maven), PHP 8.5 (Composer), Erlang / Elixir, Lisp / Scheme, Nim / Crystal / D, Tcl / Forth / COBOL / Prolog, and Haskell (GHC 9.12 / cabal).
  - Android builds: OpenJDK 21, aapt2 / d8 / apksigner — build APKs on the phone.
  - VCS and network: git / git-lfs, ssh, curl, plus tmux for long-running terminal sessions.
  - Audio and video: ffmpeg 9 (x264 / x265 / VP9 / AV1 / Opus…) with hardware encoding on the phone (`h264_mediacodec` / `hevc_mediacodec`), more than 3× faster than software encoding.
  - CLI tools: rg / fd / bat / jq / sqlite3 / typst / ImageMagick… Tab completion works in interactive bash; `hx-grammar` installs just the Helix syntax grammars you need; typst finds the system CJK fonts out of the box.
  - Anything missing: `pkg install` in the terminal installs it from the Termux repositories, and `pkg verified` lists the packages tested to work.
- **System privileges (optional)**: [Shizuku](https://shizuku.rikka.app) integration. In the terminal, `priv '<cmd>'` runs pm / am / settings / logcat / screencap… as the shell user.
  - One-tap install and activation from Settings: downloaded from Shizuku's official release (signing certificate verified), installed with the system installer, then activated over Wireless debugging — no computer needed. The pairing code is entered in a notification that stays at the top of the screen, so the pairing dialog stays open.
  - After a reboot, HachiNeo turns Wireless debugging back on and re-activates Shizuku by itself (Wi‑Fi required).
- **Device tools (off by default)**: turn them on in Settings → Device tools and Antigravity can post notifications, read and write the clipboard, share files to other apps, open links or apps, and check battery and network; reading and tapping the screen uses accessibility and is a separate switch. Under the hood this is an MCP server for Antigravity that calls the system through Priv. Calendar, mail and the like are only pre-filled; you save or send them yourself.
- **Memory manager (off by default)**: before heavy jobs such as builds or renders, it stops background apps outside an allowlist through Shizuku, and stops them again if they come back while the job runs. The app you're looking at, split-screen apps and anything with a foreground notification are left alone. In the terminal, use `cc-mem run -- <command>`. How to read memory numbers and find the culprit: [docs/memory-management.md](docs/memory-management.md).
- **USB debugging of another device**: connect it with an OTG cable and run `usb-adb`, then `adb devices / install / shell` as usual.
- **Self-test**: the bundled self-test exercises more than 70 tools and usages (including ffmpeg and a hardware-encoding probe); the tool notes are injected into Antigravity's system prompt so it knows what it has.

</details>

<details>
<summary><b>Updates, Integrity Checks, Extensions &amp; Troubleshooting</b> — silent/atomic updates, Verify/Repair, plugins/skills/MCP, pre-run integrity &amp; project trust, Safe mode, diagnostics</summary>

- **Automatic updates** (on by default; can be turned off or triggered manually in Settings):
  - Antigravity CLI: silent updates from the official channel (stable / latest, or pinned to a specific version); running conversations are not affected.
  - HachiNeo itself: downloaded, signature-checked, then offered for install; installed silently when idle if Shizuku is available. There are two APKs, targetSdk 28 and 36; updates follow the one you have installed, and you can switch in Settings (a system that only accepts 36 won't let you switch back to 28).
  - Toolchain: pre-downloaded on Wi‑Fi only and swapped in the next time the app opens; anything you installed with pip / npm -g is kept.
  - Updates never cut each other off: while the toolchain is downloading or being replaced, the app update waits. The replacement is checked against the release manifest before the old toolchain is touched, and if it is interrupted (app restart, process killed) the next launch finishes it or rolls back.
  - **Verify / Repair** in Settings checks every toolchain file against its recorded hash; Repair reinstalls the same version and keeps your own packages. A quick check also runs at each launch.
- **Extensions**: enable, disable and uninstall installed Antigravity plugins, install skills from a zip, and add, edit or remove MCP servers (long-press or double-tap an entry to edit it directly; tokens are never echoed, only their names) — all from the Extensions tab. Your own skills are invoked as `/user:name`.
- **Checked before anything runs**:
  - Antigravity CLI only runs if it matches the recorded sha256 manifest for its version. The gateway uses its own copy of its runtime, checked against the app package before every start, so package upgrades and toolkit updates can't touch it.
  - User-level configs (`~/.gemini/antigravity-cli/*`, `~/.gemini/config/mcp_config.json`, `~/.claude/*`) are tracked against your confirmed baseline: any out-of-band change or leftover background program from an earlier conversation requires confirmation before the next turn starts (and blocks unattended runs). Auto-memory directories are checked for symlinks and oversized files (`>1 MiB` are renamed to `.ccapp-skip`).
  - Project configs that could execute automatically (workspace `.claude/` and `.gemini/` settings, hooks, or `.mcp.json` in the project or ancestor directories) require explicit project trust before running (and are blocked on unattended runs).
- **Troubleshooting**:
  - **Safe mode**: if a hook, plugin, MCP server or `AGENTS.md` breaks things, turn on safe mode and Antigravity starts in a restricted mode — no customizations loaded, while sign-in, keys, sessions and model stay as they are. Nothing is moved or edited; turning it off restores everything.
  - **I'm stuck · bundle diagnostics** (in Settings, and on the install-failure screen): diagnostics, the app log, the gateway log and the repair ledger, packed into a zip and handed to the system share sheet. Before packing, you see a list of what goes in. Keys, tokens, email addresses and the content of your messages to Antigravity are scrubbed first, and conversation transcripts are not included.
  - **Plain-language first-install errors**: the app checks free space before downloading and tells you how much it needs. Failures such as being offline, rate limiting or a checksum mismatch are explained in plain words. *Retry* resumes from what was already downloaded.
  - **Repair ledger**: every toolchain install, verification, repair and startup recovery is recorded (what was found, what was done, the result) and can be read in Settings.
  - **Known issues**: problems not yet fully explained or ruled out, and what we know about each, are listed in [docs/known-issues.md](docs/known-issues.md).
  - **Permissions**: what each permission is for, when you're asked and what happens if you say no, in [docs/permissions.md](docs/permissions.md). Found a security problem? Report it privately as described in [SECURITY.md](SECURITY.md).

</details>

## Install

1. Download `hachineo.apk` from [Releases](https://github.com/chenshi723/hachineo/releases) and install it. If Android says it isn't compatible and won't install it, use `hachineo-36.apk` from the same release instead (targets SDK 36, same features; see [docs/known-issues.md](docs/known-issues.md) for platform notes).
2. Open the app. The first launch automatically:
   - downloads the toolchain: you pick modules first; the base is required, and CLI extras and C/C++ build are ticked by default (~400 MB total; ~680 MB for the full bundle; optional language modules install on demand with live download/install size calculation); resumable, sha256-verified, then unpacked;
   - downloads Antigravity CLI from Google's official channel.
3. Choose how to connect in Settings: sign in with a Google account, enter a Gemini API key, or configure a custom Gemini-compatible endpoint.
4. (Optional) Install and start Shizuku, then grant it in Settings to enable `priv` and stronger keep-alive.

Requirements: Android 8.0+, arm64, about 4 GB free space.

Versions with a suffix (such as `v0.2.0-rc1`) are pre-releases. In-app updates only offer stable releases; download pre-releases from Releases by hand.

**Allow background running on vendor ROMs**: some vendors' power savers ignore foreground services and freeze the whole app in the background, stopping any running task. When HachiNeo detects a freeze during a running task, Settings tells you exactly where to fix it.

**Offline install**: download `devkit-ha.chi.neo.tar.gz` to the phone first, then on first launch choose "Choose a local file…" and pick it. Nothing else is downloaded, and the file is checked against the published releases before installing.

**Versions**: v0.1.0 was the first usable release. Each release installs over the old one and keeps your data and installed tools.

## Community and contributing

- **📱 10-second device check-in & quick feedback (recommended)**: No formal form required—drop your device/ROM, APK variant (`28` vs `36`), and Work Island / model impressions in [**GitHub Discussions · Device Check-in**](https://github.com/chenshi723/hachineo/discussions/1), or vote with 👍 on upcoming features in the [**Feature Wishlist**](https://github.com/chenshi723/hachineo/discussions/2).
- **💬 Chinese-speaking user group**: Join **QQ group `1137344968`** ([QR code](docs/assets/qq-group.jpg)) for quick chat and screenshots.
- **🐛 Bug reports**: In the app, tap **Drawer bottom-left → Report on GitHub** (or Settings → Troubleshooting) to auto-fill your device, ROM version, and self-test summary, or open an issue on [GitHub Issues](https://github.com/chenshi723/hachineo/issues). Browse [the documentation hub](docs/README.md) anytime.

**Day-to-day maintenance is still mostly one person, with a few community members testing, reviewing and red-teaming, so help is very welcome.** Device reports, translation fixes, component recipes, docs and code are all welcome, and you can help without writing code. See the [contributing guide](CONTRIBUTING.md).

## How it works

```mermaid
flowchart LR
  subgraph APK["hachineo.apk (P4 Single APK · Pure Java, Zero Gradle)"]
    UI["100% Pure-Native Android UI (15 acyclic ui/* subpackages incl. pages & settings, RecyclerView 1.4.0, OklchMonet, 144Hz IME)"]
    TOOLS_WEB["On-Demand D-Class ToolWebPane (Terminal / PDF & Office / Browser / Math · random .tools.hachineo.invalid, 0 cookies, strict CSP)"]
    UI -.->|"On-demand mount (no CCApp)"| TOOLS_WEB
  end

  subgraph GW["Dual-Loopback Node Gateway (files/gw/ isolated runtime)"]
    G2["127.0.0.2 UI & /api/native/* + SSE Bus"]
    G1["127.0.0.1 Local Tools & Loopback API"]
    GUARD["AccessAuth + PathGuard + Pre-Layout Sandbox"]
    G2 --- GUARD
    G1 --- GUARD
  end

  subgraph EXEC["On-Device Native Execution (files/usr/ relocated Termux)"]
    AGY["Official Unmodified Antigravity CLI (agy, SHA-256 verified)"]
    TOOLS["bash / clang 21 / Python 3.14 / Node 26 / OpenJDK 21 / git / Shizuku priv"]
  end

  UI <-->|"HMAC X-CC-Sig + Native SSE"| G2
  GUARD <-->|"ACP JSON-RPC 2.0"| AGY
  AGY --> TOOLS
```

> Historical visual reference (`v0.2.10` snapshot): [`docs/diagrams/`](docs/diagrams/README.md) ([light PNG](docs/diagrams/hachimia-architecture.en-light.png) · [dark PNG](docs/diagrams/hachimia-architecture.en-dark.png)) archives earlier source-cited diagrams of the system and toolchain pipeline (interactive HTML snapshots live in git history; see [`docs/diagrams/README.md`](docs/diagrams/README.md)).

- **Same-length prefix relocation**: Termux binaries bake the 10-character package prefix `com.termux` into their Android app-data path at build time (`<app-data>/com.termux/`). Because `ha.chi.neo` has the exact same 10-character length as `com.termux`, a byte-for-byte prefix replacement fixes every RUNPATH, shebang and config path — no `LD_LIBRARY_PATH`, wrapper scripts or binary patching. Entries inside zip / jmod archives are rewritten too. See [devkit/README.md](devkit/README.md).
- **seccomp**: Android installs a syscall allow-list on app processes and kills anything outside it with SIGSYS. Android 14 does not allow `epoll_pwait2`, so a glibc program would be killed at startup. [`seccomp-enosys.c`](android/native/seccomp-enosys.c) turns such calls into ENOSYS so programs take their own fallback path; `enosys-run` does the same from outside (ptrace) for static binaries.
- **targetSdk 36**: since Android 10, apps targeting SDK 29 or later can't execute files in their own data directory. The regular APK still targets 28. The 36 build puts the glibc loader in the APK's native library directory, which the system does allow, starts bionic programs through `/system/bin/linker64`, and an exec shim ([`exec-shim.c`](android/native/exec-shim.c)) rewrites every program launch into one of those two forms. Both APKs have the same features; every component has been run on a real device with the 36 build.
- **Gateway access control**: the gateway listens on two loopback addresses: `127.0.0.2`, dedicated to the UI, and `127.0.0.1` for local tools. Every `/api/*` request must carry a 256-bit token from the app private directory, and Host and Origin are checked. The session cookie is honored only on requests that arrive at `127.0.0.2`, on-demand D-class tool containers (`ToolWebPane`) hold zero gateway cookies under random `.tools.hachineo.invalid` origins, and the built-in browser blocks `127.0.0.2`, so the cookie never reaches other services on the device. The app itself never sends the raw token: each request is signed once (an HMAC over a timestamp, a single-use nonce, the boot ID, the listening address, the method and the body hash), so a captured request cannot be replayed. Before handing over any credentials, the app also challenges the gateway to answer an HMAC keyed with the token, proving that whatever answers on the port is the real gateway. Other apps and web pages on the device cannot drive it.
- **Credentials**: account sign-in is done by Antigravity CLI itself. The gateway hands the authorization URL to the system browser and never reads or stores Google credentials; it does not handle the one-time authorization code either (see [Terms and compliance](#terms-and-compliance)). Third-party API keys live in the app's private directory and reach `agy` through environment variables.

Rules the project holds to:

- **Launch the official package, never modify it.** Antigravity CLI comes from official channels only. The APK never bundles it.
- **No root, no proot.** The toolchain runs natively. Platform limits are handled with prefix relocation, the seccomp shim and the loader, and privileged actions go only through Shizuku.
- **The gateway owns runs.** The native UI only subscribes to events, so a view rebuild, going to the background or parallel sessions never interrupt a turn in progress.
- **Verify before trusting.** Toolkits, modules, component indexes, notices and release lists are checked against ed25519 or sha256 signatures bound to a specific release.
- **Every change gets verified.** Four automated test gates (plus optional Lean 4.36.0 proofs and release APK autopsy) guard every release, and components state whether they have been verified on a real device.

## Privacy & data protection

See **[PRIVACY.md](PRIVACY.md)** for the full breakdown. HachiNeo has **no user accounts, no backend server, no cloud chat sync, and zero first-party telemetry or proprietary analytics SDKs** — every control and boundary below can be verified directly in the source tree:

- **Zero first-party telemetry, zero external CDNs & honest upstream CLI boundary**:
  - HachiNeo itself generates no persistent install ID (`iid`), uploads no usage or crash telemetry, and bundles no Google Play Services, ML Kit, Firebase, Sentry, or ad SDKs; all native UI assets and D-class offline tool scripts/fonts ship offline in [`gateway/web/vendor/`](gateway/web/vendor/).
  - **Upstream Antigravity CLI (`agy`) boundary**: HachiNeo launches Google's official, unmodified proprietary `agy` binary downloaded on first run (verified by SHA-256, never patched; see [`android/assets/scripts/install-agy.mjs`](android/assets/scripts/install-agy.mjs)). `agy` connects directly to Google's services for authentication and inference, and may carry Google's own internal diagnostics/telemetry governed by [Google's Privacy Policy](https://policies.google.com/privacy); none of that traffic goes through any HachiNeo server. Subprocess environments built by [`gateway/gw/claude.mjs`](gateway/gw/claude.mjs) (`claudeEnv`) also set `CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC="1"`.
- **Credential isolation, local fonts, local usage & scrubbed diagnostics**:
  - `android:allowBackup="false"` in [`android/AndroidManifest.xml`](android/AndroidManifest.xml) keeps chats, settings, credentials, and locally imported user fonts (`u:<id>`, [`gateway/gw/fonts.mjs`](gateway/gw/fonts.mjs), [`UserFontStore.java`](android/java/ha/chi/neo/ui/theme/UserFontStore.java)) strictly inside the app's private directory (`files/home/`) and out of Android cloud backups — custom fonts are never uploaded.
  - Google sign-in uses `agy`'s own OAuth flow; HachiNeo checks locally only whether session JSON files parse as non-empty objects and **never extracts, logs, or uploads OAuth token fields** ([`gateway/gw/agy-creds.mjs`](gateway/gw/agy-creds.mjs) `hasAgySessionFiles`, [`gateway/gw/login.mjs`](gateway/gw/login.mjs)).
  - The gateway binds loopback `127.0.0.2` (UI) and `127.0.0.1` only, requiring a 256-bit token, Host/Origin checks, and boot-scoped single-use HMAC request signatures ([`gateway/gw/access.mjs`](gateway/gw/access.mjs), [`android/java/ha/chi/neo/Events.java`](android/java/ha/chi/neo/Events.java)).
  - Usage stats read local session files only with zero network requests ([`gateway/gw/usage.mjs`](gateway/gw/usage.mjs)); diagnostic zips scrub keys, tokens, emails, and user prompts locally before invoking the system share sheet and exclude transcripts ([`android/java/ha/chi/neo/Share.java`](android/java/ha/chi/neo/Share.java) `bundleLogs`); GitHub feedback pre-fills a browser URL only when you tap the button ([`gateway/gw/feedback.mjs`](gateway/gw/feedback.mjs) `issueDraft`).
- **Complete outbound network inventory & switches** (aside from commands you explicitly run in chats/terminals):

| Purpose | Default & Switch | Destinations | Trust Anchor & Source |
|---|---|---|---|
| Model inference & sign-in | When you chat or sign in | Google's official endpoints (via `agy` ACP), or your custom Gemini-compatible endpoint (`gemini-custom`) | [`gateway/gw/acp.mjs`](gateway/gw/acp.mjs), [`gateway/gw/providers.mjs`](gateway/gw/providers.mjs), [`gateway/gw/login.mjs`](gateway/gw/login.mjs) |
| Automatic update checks & verified list | On (updates every 6h, verified list every 3h); turn off both in **Settings → Updates → Automatic updates** | `api.github.com` (`chenshi723/hachineo`), `raw.githubusercontent.com`, `antigravity.google`, official `agy` manifest service | APK signing cert + SHA-256; pinned SHA-256 / `ed25519` for devkit; official manifest SHA-256 + `ed25519` `.sig` for `agy` ([`android/java/ha/chi/neo/Updater.java`](android/java/ha/chi/neo/Updater.java) `AUTO_EVERY`, [`android/assets/scripts/install-agy.mjs`](android/assets/scripts/install-agy.mjs), [`gateway/gw/ccverified.mjs`](gateway/gw/ccverified.mjs) `refreshVerified`) |
| Signed maintainer notices (every 3h) | On; turn off in **Settings → Updates → Maintainer notices** | `raw.githubusercontent.com/chenshi723/hachineo` (static `GET`, no device parameters) | Pinned `ed25519` public key detached `.sig` ([`gateway/gw/notices.mjs`](gateway/gw/notices.mjs) `refreshNotices`) |
| Third-party GitHub proxy (`gh-proxy.com`) | **Off by default**; opt in via **Settings → Updates → GitHub third-party proxy fallback** | `gh-proxy.com` (external public proxy; sees your IP and target URL if enabled) | Pinned SHA-256 and signatures still enforced ([`android/java/ha/chi/neo/Installer.java`](android/java/ha/chi/neo/Installer.java) `ghProxyEnabled`, [`gateway/gw/pget.mjs`](gateway/gw/pget.mjs) `ghProxy`) |
| Toolkit & component downloads | First-run setup or tapping Install in Extensions | GitHub Releases, Termux & university mirrors | Pinned SHA-256, Termux PGP signature, or `ed25519` index signature ([`gateway/gw/components.mjs`](gateway/gw/components.mjs), [`gateway/gw/modules.mjs`](gateway/gw/modules.mjs), [`android/assets/bin/pkg.mjs`](android/assets/bin/pkg.mjs)) |

- **Permission minimization & protected-app screen blocking**:
  - Never requests `CAMERA`, `RECORD_AUDIO`, `ACCESS_*_LOCATION`, contacts, SMS, call logs, `READ_CALENDAR`, `PACKAGE_USAGE_STATS`, `NotificationListenerService`, or `MediaProjection`; see [docs/permissions.md](docs/permissions.md).
  - Device tools and accessibility are off by default, gated by lock-screen biometric check ([`android/java/ha/chi/neo/Consent.java`](android/java/ha/chi/neo/Consent.java)) and a foreground native dialog ([`android/java/ha/chi/neo/DeviceTools.java`](android/java/ha/chi/neo/DeviceTools.java)), auto-disable after 10 minutes of inactivity in the default "Auto (on demand)" mode ([`android/java/ha/chi/neo/A11y.java`](android/java/ha/chi/neo/A11y.java) `scheduleIdle`), strip `isPassword()` text, **hard-block active banking, Alipay/UnionPay/wallets, 2FA authenticators, password managers, and system permission controllers on the Accessibility channel** ([`android/java/ha/chi/neo/A11y.java`](android/java/ha/chi/neo/A11y.java) `isProtectedPackage`), and enforce an in-memory safety guard ([`gateway/guard/cc-guard.mjs`](gateway/guard/cc-guard.mjs)) plus ACP permission cards ([`gateway/gw/acp.mjs`](gateway/gw/acp.mjs)).
  - **Custom third-party endpoints**: Prompts, code, and tool outputs sent to any model endpoint are governed by that operator's privacy policy — never use untrusted third-party endpoints for sensitive secrets or personal data.
  - **Dual-engine boundary (Codnexture)**: While HachiNeo (`ENGINE=agy`) stays strictly zero-telemetry, its sibling build **Codnexture** (`ENGINE=codex`, [`chenshi723/codnexture`](https://github.com/chenshi723/codnexture)) includes an optional, opt-out zero-privacy anonymous daily active counter (random local UUID + app version + Android API level only, max once/day, toggleable off in Settings → General, zero IP logging; see [`CodexAnonStats.java`](android/java/ha/chi/neo/CodexAnonStats.java), [`server/codnexture-stats/server.py`](server/codnexture-stats/server.py), and [PRIVACY.md](PRIVACY.md)).

## Terms and compliance

HachiNeo aims to follow Google's terms for products that run Antigravity CLI. Below is exactly what the app does, so you can judge for yourself:

- **How the binary runs.** The Antigravity CLI file is byte-for-byte the official Android build: checked against the official sha256 manifest and never patched.
- **Signing in with a Google account.** Sign-in is Antigravity CLI's own OAuth flow. You authorize on Google's page in your browser, agy writes the token to its own credential store (the app never reads that file), and while signed in agy talks to Google's services directly, not through any process of ours. In practice this is the same as SSHing into a Linux machine you own, running agy there and signing in: here the Linux machine is the phone, and the app is the screen and keyboard. Every turn starts with you: the messages you send run on your own phone, under your own account, with the same unmodified agy; anything that needs approval waits for your explicit confirmation — the app never clicks "Allow" for you.
- **The one-time authorization code.** Normally the browser hands the code back to agy automatically, on this device, without passing through the app. If that fails (for example you authorized on another device), the app opens its built-in terminal and runs `agy` there; you paste the code into agy's own prompt. The terminal is a generic byte channel, like Termux or SSH; the app has no field that accepts the code and never parses, saves or logs it.
- **Permission prompts.** Like the official CLI, Antigravity asks before editing files, running commands or going online, and you answer in the chat. The default mode is "Ask each time"; "Allow everything" is available but asks for confirmation first.
- **No resale, no middleman.** HachiNeo is free to use (zero ads), has no server, and does not provide, pay for or resell any model usage: you sign in with your own account or bring your own API key, and usage is billed to you directly.

### What this project does not do

- **No shared or resold accounts.** Splitting one subscription among multiple people, or repackaging subscription usage as an API for sale, is not supported; we don't build features for it or accept PRs that add it, and the component market does not accept such components.
- **No jailbreaking.** Getting around a model's safety limits to extract harmful content it would otherwise refuse is not supported.
- **No mass-controlled accounts.** Using agents to register, farm or run accounts in bulk to flood comment sections while passing as real people is not supported.

Third-party endpoints are a separate matter: the app lets you connect to any third-party endpoint that speaks a compatible protocol, with an address and key you provide. A reverse proxy is a technology; what we oppose is splitting subscriptions, reselling usage, stealing keys or swapping models — not using a proxy because of payment, region or network constraints.

Third-party endpoints carry real risks: the operator can see the code, keys and conversations that pass through; shared or resold accounts can be banned; models can be swapped. Those risks are the user's to bear.

We don't police other people's choices. But this project does not provide shared/resale features, and does not help troubleshoot those uses.

## Build

```sh
# 1. Build APKs (zero Gradle: aapt2 → javac --release 17 → d8 → sign)
sh scripts/build.sh                                # HachiNeo: dist/hachineo.apk (targetSdk 28)
TARGET_SDK=36 sh scripts/build.sh                  # HachiNeo: targetSdk 36 build
ENGINE=codex OUT_APK=dist/codnexture.apk sh scripts/build.sh             # Codnexture (targetSdk 28)
ENGINE=codex TARGET_SDK=36 OUT_APK=dist/codnexture-36.apk sh scripts/build.sh  # Codnexture (targetSdk 36)
node devkit/devkit.mjs build --target ha.chi.neo   # build the toolchain (CI can do this too)

# 2. Active verification gates (unit tests + static lint + strict PBT)
node i18n/scan.mjs --all && node scripts/native-lint.mjs && node scripts/native-host-lint.mjs && node --experimental-vm-modules scripts/gw-lint.mjs && node scripts/test-native-tools-browser.mjs
sh scripts/java-tests.sh
node scripts/test.mjs
sh verify/pbt/run.sh --strict
node scripts/verify-apk-no-devbridge.mjs dist/hachineo.apk
sh formal/verify.sh                                # optional: Lean 4.36.0 (9 models, 396 public / 421 total theorems, 0 sorry; 7 base models frozen at v0.2.16)
```

**Dual-engine open-source monorepo (HachiNeo + Codnexture)**: This repository is the single open-source codebase for both **HachiNeo** (`ha.chi.neo`, `ENGINE=agy`, Antigravity CLI, Releases right here at `chenshi723/hachineo`) and **Codnexture** (`ha.chi.codnexture`, `ENGINE=codex`, OpenAI Codex CLI, Releases & docs hub at [`chenshi723/codnexture`](https://github.com/chenshi723/codnexture)).

**No setup needed**: GitHub Actions builds all 4 APKs (HachiNeo 28/36 + Codnexture 28/36) for every pull request and every push to main after running the test suite; download them from that run's Artifacts (see [.github/workflows/apk.yml](.github/workflows/apk.yml)). Builds from main are signed with the release key and install over the released app. Pull requests from forks are signed with a throwaway test key, so you have to uninstall the released app first; a spare device is best.

To build on your own machine, install JDK 17, Node.js, the Android SDK (build-tools and a platform) and the NDK, then set the environment variables described at the top of `build.sh`. `apk.yml` is a working example. The script's default tool paths point at the author's Android tablet.

Release signing certificate SHA-256:
- **HachiNeo (`ha.chi.neo`)**: `54:17:D7:59:89:DB:D0:B0:56:37:51:EE:69:A8:8A:39:80:C0:AD:53:18:24:BD:DE:A4:1B:D7:CA:DE:F4:0A:90`
- **Codnexture (`ha.chi.codnexture`)**: `85:1C:B7:1C:65:97:5E:23:0B:31:5F:64:C3:F5:36:84:10:09:B7:81:FC:45:56:37:5A:3A:F2:5F:15:53:0F:E6`

The toolchain is built and published by GitHub Actions: push a tag like `devkit-YYYY.MM.DD` (see [.github/workflows/devkit.yml](.github/workflows/devkit.yml)).
Which toolchain version the app downloads is set in [devkit-sources.txt](devkit-sources.txt). The size and SHA-256 of that version live in [devkit-pin.json](devkit-pin.json), which ships inside the APK: the first install (from GitHub, or a local file) and the check on local files both trust it rather than the download source. It also pins the SHA-256 of the lock file `devkit.lock.json` itself, which `build.sh` checks before extracting the glibc loader instead of relying on HTTPS alone. When you switch versions, edit the former, run `node scripts/pin-devkit.mjs "$(head -1 devkit-sources.txt)" devkit-pin.json`, and commit both; `build.sh` checks that they match.

### Project layout

| Directory | Contents |
|---|---|
| `android/java/ha/chi/neo/ui/` | Pure-Java native Android UI: 15 acyclic subpackages (`model`, `store`, `theme`, `net`, `widgets`, `chat/contract`, `chat/blocks`, `chat/core`, `composer`, `drawer`, `files`, `pages`, `settings`, `web`, `shell`), each with a `≤ 30`-line `README.md` |
| `android/` | Host shell (`MainActivity`, `Share`, `Updater`, `NativeHostBridge`), Manifest, resources, built-in native `assets/i18n/java-en.json` dictionary (community-extensible), D-class tool assets (`assets/native-terminal/`, `assets/native-documents/`, `assets/native-fonts/`), terminal helpers (`assets/bin/`), native C helpers (`native/`), bundled glibc loader (`prebuilt/glibc/`) |
| `gateway/` | Dual-loopback Node.js gateway (`server.mjs` + `gw/`: ACP, `native.mjs`, `ui-blocks.js`, sessions, files, git, components) and zero-bundler D-class offline tool assets and i18n dictionaries (`web/`) |
| `formal/` | Lean 4.36.0 pure-`Init` formal verification suite (9 models, 396 public / 421 total theorems, 0 `sorry`; 7 base models archived at `v0.2.16` + 2 newer cores) + `verify.sh` |
| `third_party/androidx/` | Minimal audited 18-artifact Apache-2.0 `RecyclerView 1.4.0` closure (zero Gradle); `third_party/` also holds `shizuku/` (MIT), `glibc/` (LGPL), `7zip/` (LGPL), `node-forge/` (BSD-3-Clause) |
| `i18n/` | Gateway / D-class web translation tables (`lang-*.txt`), generator (`mkdict.mjs`), and completeness scanner (`scan.mjs`), see [i18n/README.md](i18n/README.md) |
| `devkit/` | Toolchain build script and manifests ([devkit/README.md](devkit/README.md)) |
| `server/codnexture-stats/` | Audited open-source zero-privacy anonymous DAU counter backend for Codnexture (`ENGINE=codex` only; [README](server/codnexture-stats/README.md)) |
| `scripts/` | Build, release, static lint, contract & regression tests, release APK autopsy, toolchain pinning |
| `docs/engineering/` | Engineering deep-dives, architecture decisions, and native/formal postmortems (indexed from [docs/README.md](docs/README.md)) |

## Engineering documentation

- **[Documentation hub (`docs/README.md`)](docs/README.md)** — unified index of user guides, engineering deep-dives, contributor standards, and historical archives.
- **Engineering deep-dives (`docs/engineering/`)**:
  - [Pure-Native Architecture (`native-architecture.md`)](docs/engineering/native-architecture.md) — single-APK pure-Java layers, 15-subpackage dependency matrix, store flow, and rendering pipeline (historical snapshot).
  - [UI Porting Playbook (`ui-porting-playbook.md`)](docs/engineering/ui-porting-playbook.md) — visual fidelity porting, 4-skin token system, `OklchMonet`, typography, and component contracts (historical snapshot).
  - [Performance Engineering (`performance-engineering.md`)](docs/engineering/performance-engineering.md) — 120/144Hz IME animation, L3 geometry/width/edge caches, zero-GC inline pills, and memory profiling.
  - [Correctness & Red-Team Engineering (`correctness-and-redteam.md`)](docs/engineering/correctness-and-redteam.md) — adversarial audits, protocol/state-machine boundary fixes, and formal verification closure.
  - [Gateway, ACP Runtime, i18n & Zero-Gradle Build (`gateway-bridges-and-i18n.md`)](docs/engineering/gateway-bridges-and-i18n.md) — dual-loopback gateway, ACP pool, 10-language dual-track i18n, and 4-gate CI (historical snapshot).
  - [Vibe Coding Pure-Native Engineering Playbook (`vibe-coding-playbook.md`)](docs/engineering/vibe-coding-playbook.md) — architectural panorama, multi-wave human-AI workflow patterns, and reusable templates from this 176k-line pure-native build.
- **[Formal verification suite (`formal/README.md`)](formal/README.md)** — Lean 4.36.0 pure-`Init` suite (9 models, 396 public / 421 total theorems, zero `sorry`; base 7 models frozen at `v0.2.16` spec baseline, live production code guarded by unit tests & [`verify/pbt/`](verify/README.md)): [`AccessAuth.lean`](formal/AccessAuth.lean), [`BusReplay.lean`](formal/BusReplay.lean), [`PeerBridgeCore.lean`](formal/PeerBridgeCore.lean), [`NativeDialogs.lean`](formal/NativeDialogs.lean), [`PathGuard.lean`](formal/PathGuard.lean), [`QueueReconcile.lean`](formal/QueueReconcile.lean), [`Sched.lean`](formal/Sched.lean), [`PageWindowReducer.lean`](formal/PageWindowReducer.lean), [`PermModeScopeTracker.lean`](formal/PermModeScopeTracker.lean), and [`verify.sh`](formal/verify.sh).
- **[Root engineering constitution (`RULES.md`)](RULES.md)** — unified repository constitution entry, authority hierarchy, universal engineering laws, and required delivery gates.
- **[Native UI engineering constitution (`RULES-NATIVE.md`)](RULES-NATIVE.md)** & **[Native gateway guide (`docs/native-gateway.md`)](docs/native-gateway.md)** — 15-subpackage acyclic dependency matrix, 144Hz zero-GC rendering rules, `Tr.f` `{0}` i18n rules, `native-lint.mjs` guardrails, and `native.mjs` / `ui-blocks.js` sandbox contracts.
- **User & reference guides**: [Design philosophy](docs/design-philosophy.md) · [Large-screen layout](docs/large-screen.md) · [Architecture diagrams](docs/diagrams/README.md) · [Download sources](docs/download-sources.md) · [Permissions](docs/permissions.md) · [Memory management](docs/memory-management.md) · [Known issues](docs/known-issues.md) · [Operit2 on-device build case study](docs/operit2-on-device-build.md) · [PDF Toolbox](docs/pdf-tools.md) · [v0.1.0 initial migration archive](docs/archive/HACHIMIA-MIGRATION.md).

## Special thanks

- **[Eruda](https://github.com/liriliri/eruda)** (liriliri, MIT): the developer tools in previews and the browser pane; license in [ThirdPartyLicenses/eruda](ThirdPartyLicenses/eruda/LICENSE).
- **[Termux](https://termux.dev)**: the toolchain is assembled from its official packages.
- **[Shizuku](https://shizuku.rikka.app)** (RikkaApps): system privileges without root.
- **[OpenCC](https://github.com/BYVoid/OpenCC)** / [opencc-js](https://github.com/nk2028/opencc-js): the Traditional Chinese UI strings were converted with it, then reviewed by hand.

### Community contributors

- **[YQXYWM](https://github.com/YQXYWM)**: tracked down and submitted a full root-cause report for the infinite startup loop where a pre-downloaded toolchain was misclassified as a downgrade across an APK upgrade and deadlocked waiting on the startup confirmation dialog (fixed in 0.1.15).

## License

HachiNeo and Codnexture are open-source software licensed under the **GNU Affero General Public License v3.0 (GNU AGPL-3.0)** (see [LICENSE](LICENSE) and [NOTICE](NOTICE)). The inherited open-source baseline remains licensed under the Apache License 2.0 (full text preserved in [LICENSE-APACHE-2.0](LICENSE-APACHE-2.0)).

- **Antigravity CLI (`agy`)**: proprietary software by Google LLC, **not distributed with this project**; its use is subject to Google's applicable terms and privacy policy.
- **OpenAI Codex CLI (`codex`)**: Apache-2.0 open-source CLI downloaded on-device by Codnexture (`ENGINE=codex`) from `chenshi723/codex-android-16k` (not bundled inside the APK); its use is subject to OpenAI's applicable terms and privacy policy.
- **Bundled AndroidX RecyclerView closure**: unmodified upstream Apache-2.0 artifacts from Google Maven / Maven Central; see [third_party/androidx/README.md](third_party/androidx/README.md).
- **Toolchain & bundled LGPL libraries**: toolchain packages come from the official Termux repositories with per-package licenses (`license`) recorded in each release's `devkit.lock.json` / `SBOM.tsv`. Source-archiving tooling for the bundled glibc loader ([third_party/glibc/README.md](third_party/glibc/README.md)), 7-Zip 26.06 ([third_party/7zip/README.md](third_party/7zip/README.md)), and copyleft toolchain packages is provided in [`devkit/archive-sources.mjs`](devkit/archive-sources.mjs); complete Corresponding Source is provided upon written request (for example in Issues) for at least three years from each binary release.
