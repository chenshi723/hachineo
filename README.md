# HachiNeo <img src="docs/assets/icon.png" width="40" align="absmiddle" alt="HachiNeo icon" />

**English** · [简体中文](README.zh-CN.md) · [Docs](docs/README.md) · [Discussions](https://github.com/chenshi723/hachineo/discussions) · [Issues](https://github.com/chenshi723/hachineo/issues) · [Privacy](PRIVACY.md) · [Security](SECURITY.md)

**Turn your Android phone or tablet into a real local AI coding workstation: run the official unmodified Antigravity CLI (`agy`) with Google OAuth, Gemini API keys, or custom Gemini-compatible endpoints, a built-in Android 16+ Native Work Island (Live Updates), and 19 modular Linux toolkits (329 official Termux packages total, 273 in the full bundle) — build signed APKs on-device, run Chromium / Blender / Godot / Office, and schedule autonomous AI tasks with no root, no proot, no cloud sandbox, zero ads, and zero telemetry.**

[![Release](https://img.shields.io/github/v/release/chenshi723/hachineo?color=4285f4&label=release)](https://github.com/chenshi723/hachineo/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/chenshi723/hachineo/total?color=4285f4)](https://github.com/chenshi723/hachineo/releases)
[![Stars](https://img.shields.io/github/stars/chenshi723/hachineo?color=4285f4)](https://github.com/chenshi723/hachineo/stargazers)
![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84)
![10 Languages](https://img.shields.io/badge/Languages-10_(incl._RTL)-0ea5e9)
![Lean 4 Verified](https://img.shields.io/badge/Lean_4-7_models_%C2%B7_304_theorems_%C2%B7_0_sorry-16a34a)
[![Obtainium](https://img.shields.io/badge/Obtainium-Track_Updates-7A6AF5)](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22ha.chi.neo%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fchenshi723%2Fhachineo%22%2C%22author%22%3A%22chenshi723%22%2C%22name%22%3A%22HachiNeo%22%7D)
[![License](https://img.shields.io/badge/Freeware-Proprietary_%2B_Apache--2.0_%2F_LGPL-64748b)](LICENSE)

<p align="center">
  <a href="https://github.com/chenshi723/hachineo/releases/latest/download/hachineo.apk"><b>Download APK</b></a>
  &nbsp;·&nbsp; <a href="#45-second-product-showcase">Watch 45s demo</a>
  &nbsp;·&nbsp; <a href="#what-you-can-actually-do-on-your-phone">What you can do</a>
  &nbsp;·&nbsp; <a href="#how-hachineo-compares">Compare</a>
  &nbsp;·&nbsp; <a href="#install--verify">Install &amp; Verify</a>
  &nbsp;·&nbsp; <a href="https://github.com/chenshi723/hachineo/discussions/1"><b>💬 Device Check-in &amp; Feedback</b></a>
</p>

> 💬 **Tried HachiNeo on your device?** Take 10 seconds to drop your phone/ROM in our [**Device Check-in & Quick Feedback thread (#1)**](https://github.com/chenshi723/hachineo/discussions/1) (no formal template needed) or upvote ideas with 👍 in the [**Feature Wishlist (#2)**](https://github.com/chenshi723/hachineo/discussions/2) — Chinese-speaking users can also join **QQ group `1137344968`** ([QR](docs/assets/qq-group.jpg)). If HachiNeo helps you code on the go, a **⭐ Star** means a lot!
>
> ✦ **Prefer OpenAI Codex?** Check out our sister workstation [**Codnexture**](https://github.com/chenshi723/codnexture) — same 144Hz pure-native Android engine & 329+ non-root Linux toolchain, powered by official `codex-app-server` with 16KB arm64 support & side-by-side coexistence (free closed beta · QQ group `552933101`). Explore the [**Dual-Flagship Interactive Website**](https://chenshi723.github.io/codnexture/), [**Codnexture Docs Hub**](https://github.com/chenshi723/codnexture/blob/main/docs/README.md), and [**Dual-Flagship Comparison & Coexistence Guide**](https://github.com/chenshi723/codnexture/blob/main/docs/dual-flagship.md).

<p align="center"><img src="docs/assets/hero.jpg" alt="HachiNeo native Android AI coding workstation" width="100%" /></p>

## 45-Second Product Showcase

> **Sound on recommended** — original synth soundtrack + bilingual EN/ZH captions covering multi-session parallel runs & cron, on-device APK builds & desktop-class Linux ecosystem, 3-pane Eruda studio & Bank/2FA-shielded device tools, live 10-language switching (with full Arabic RTL mirroring), 4 Monet skins, zero telemetry, and Lean 4 formal proofs.

https://github.com/user-attachments/assets/81e55efa-8032-4b1e-8182-8b3631fcdb4e

## What You Can Actually Do On Your Phone

Most mobile AI tools turn your phone into a dumb screen for someone else's cloud container. **HachiNeo keeps execution on your own silicon** — no laptop, no root, no monthly proxy tax, completely free to use with zero ads:

| Capability | What happens right on your Android phone / tablet |
|---|---|
| **Build real software & signed APKs on-device** | Ship with **19 modular toolkits covering 329 native Termux packages** (273 in the full bundle: `clang 21`, Python 3.14 / `uv` / `ruff`, Node 26 / `bun` / `deno`, OpenJDK 21 / Kotlin / Scala / Maven, Go 1.27, Rust, PHP, Erlang / Elixir, Lisp / Scheme, Nim / Crystal / D, Haskell, `aapt2`/`d8`/`apksigner`, `git` / `git-lfs`, `tmux`) with **no root and no proot**. Extend on demand via `pkg install`, compile & sign APKs directly on your phone, or plug in an OTG cable to debug another phone with `usb-adb`. |
| **Desktop-class creative, web & AI modules** | One-tap `ed25519`-verified optional modules: **Headless Chromium** (AI browses web, screenshots & exports PDFs), **Blender 3D** (GPU rendering), **Godot** (export Android game APKs), **LibreOffice / OCR / LaTeX / Typst**, **ffmpeg 9 hardware encoding (>3× faster via `h264_mediacodec`)**, local **`llama.cpp`**, and **`cc-mem`** RAM guard for heavy builds. |
| **Multiple accounts & endpoints in parallel** | Mix & match **official unmodified Google `agy`** (personal Free / Pro / Ultra & Enterprise), **Gemini API keys**, or **custom Gemini-compatible endpoints** (`gemini-custom`) across up to **16 concurrent chats**, with native `/teamwork` & `/boost` pass-through, mid-turn **Send now**, and **Stop that truly stops**. |
| **Autonomous cron + optional AI eyes & hands** | Wake your phone on a **system-alarm Cron schedule** for overnight audits (risky approvals are auto-denied when unattended). Optionally enable **1-tap wireless Shizuku** (no PC, auto-reconnects on reboot) & **Device Tools MCP** so AI can read screens, tap apps, notify, and pre-fill drafts — **hard-blocked in code** on banking apps, Alipay, password managers, 2FA authenticators, and system permission dialogs. |
| **Universal Android 16+ Work Island (Live Updates)** | Uses standard Android 16/17 `POST_PROMOTED_NOTIFICATIONS` + `Notification.ProgressStyle` with **zero overlay permission and no companion app** to drive Honor Magic Capsule, ColorOS Fluid Cloud, Xiaomi HyperOS Super Island, and Pixel / OneUI Live Updates — featuring **10 action-specific vector icons**, smooth progress bar, strict payload redaction, and 1-tap return/review actions ([see `docs/work-island.md`](docs/work-island.md)). |
| **144Hz pure-native studio & 10 global languages** | Not a sluggish WebView wrapper: **pure-Java zero-Gradle Android UI** with **zero-Chromium cold startup**, **VSYNC-paced smooth streaming reveal**, and **120Hz `p50 3.67 ms` / `0%` jank**. Landscape tablets & foldables unlock a **3-pane studio** (chat + terminal / Git diff / offline PDF, Word, Excel, and live HTML games with **offline Eruda click-to-edit**). Includes **4 skins × 8 themes** (`OklchMonet` wallpaper colors + custom fonts) and **10 native languages with full Arabic RTL mirroring** & localized 10-language built-in help. |
| **Daily-driver trust: free, 0 telemetry & verifiable signatures** | **Free to use, zero ads, no backend server, no Play Services, zero first-party telemetry**, dual-loopback single-use HMAC auth, `.tools.hachineo.invalid` 0-cookie isolated tool containers, pinned APK & Ed25519 trust anchors, and **7 Lean 4.36.0 formally verified state-machine models (304 public theorems / 325 total, 0 `sorry`, catching 62 real bugs)**. |

## How HachiNeo Compares

| | Cloud AI Sandboxes | Termux + SSH / CLI Wrappers | **HachiNeo** |
|---|---|---|---|
| **Where code executes** | Remote ephemeral container | Manual CLI setup or remote PC | **Native on-device Linux (19 modules / 329 pkgs, no root / no proot)** |
| **On-device APK, Chromium, Blender, Godot** | Impossible | Heavy manual patching | **One-tap signed modules, hardware ffmpeg >3×, OTG `usb-adb`** |
| **Mobile & tablet UX** | Basic web chat | Tiny black terminal | **144Hz pure-native UI, 3-pane studio, Eruda pick, 4 Monet skins** |
| **Models & privacy** | Single vendor, code leaves device | DIY scripts | **Official `agy` + Google OAuth / Gemini API key / custom Gemini endpoints · 0 telemetry** |
| **Global reach & verification** | Usually English-only | No GUI | **10 languages (full Arabic RTL + 10-lang help) · 7 Lean 4 models (304 theorems)** |

<p align="center"><img src="docs/assets/gallery.jpg" alt="HachiNeo native chat, 4 skins, Lean 4, Git & terminal" width="100%" /></p>

## Why HachiNeo

Android already runs on a Linux kernel. When you use AI on a phone and the model needs to actually do something (write code, compile C/C++, run Python / Node, build APKs and push with git), the work usually goes to a cloud sandbox and the phone is just a screen. HachiNeo brings execution back to your own device: the cloud does model inference, while your code, files and toolchain stay local, the environment persists across sessions, and the agent can reach the device itself. See **[Design philosophy](docs/design-philosophy.md)**.

> **Independence & Official Binary Notice**: HachiNeo (`ha.chi.neo`) is an independent, third-party project maintained by **chenshi723** and is not affiliated with Google. It runs the **official, unmodified Antigravity CLI (`agy`)**, downloaded from Google's official channel at install time, verified against Google's official SHA-256 manifest, and never patched.

## Full Feature Highlights

<details>
<summary><b>Native Workspace, Chat, Viewers, Git &amp; Terminal</b> — 144Hz chat, multi-column tablet layout, docked offline viewers, Eruda DevTools, Git panel, tabbed terminal, 10 languages</summary>

- **Official Antigravity CLI with a native GUI**: chat, streaming output, thinking, tool calls, file browser, session history.
  - Messages sent while Antigravity is working queue cleanly; **Send now** injects one mid-turn without interrupting. **Stop only stops** — queued messages pause instead of auto-firing.
  - **Appearance, skins, and custom fonts**: 4 skins × light/dark = 8 themes (including OKLCH Monet wallpaper skin `shise`), bundled offline fonts, or import local TTF/OTF/WOFF/WOFF2 fonts (`u:<id>`, kept strictly on-device).
  - **Built-in 10-language help & searchable changelog** (sidebar → More → Help / Release notes).
  - **Tablets in landscape & unfolded foldables**: adaptive 2-column or 3-column workspace with draggable splitter ([Large-screen layout](docs/large-screen.md)).
  - **Background resilience**: Android 16+ Native Work Island (Live Updates) + silent approval notifications (*Deny* / *Open*; allowing a command always requires reading it in-app); crash/kill recovery marks turns *Interrupted* with a *Continue* button.
  - **Multi-tab native terminal**: runs the exact same bash & Linux toolchain with mobile extra keys (`Esc`, `Tab`, sticky `Ctrl`/`Alt`, arrows, `PgUp`/`PgDn`, font size) and output replay.
  - **Docked offline file viewer / editor & Eruda DevTools**: code editor with conflict detection, Markdown preview, offline PDF (`pdf.js`), Word/Excel viewer (PPT/DOC via LibreOffice module), live HTML preview with bundled offline Eruda **Pick element** straight into the composer.
  - **Git panel**: status, line-by-line diff, commit, branch switch/create, pull & push.
  - **Task list, subagents & cron schedules**: system-alarm Cron runs unattended with dangerous approvals auto-denied; session zip export/import across devices.
  - **10 languages**: 简体中文, 繁體中文, English, Français, Español, Русский, العربية (RTL), 日本語, 한국어, Bahasa Indonesia.

</details>

<details>
<summary><b>Providers, Modular Linux Toolchain, Optional Components &amp; Device Integration</b> — Google OAuth / Gemini endpoints, 19 modules / 329 Termux packages, Chromium / Blender / Godot / LibreOffice, Shizuku, Device tools, Memory manager</summary>

- **4 native provider connections** (per-conversation switching, up to 16 parallel chats):
  - Google personal account OAuth (Free / Pro / Ultra) & Gemini Enterprise / Google Cloud account;
  - Gemini API key (Google AI Studio);
  - Custom Gemini-compatible endpoint (`gemini-custom`).
- **19 modular toolkits (329 official Termux packages, 273 in full bundle)**: base, CLI extras, C/C++ (`clang 21`), Autotools & Perl, Android build (`OpenJDK 21`, `aapt2`, `d8`, `apksigner`), GPU graphics, audio/video (`ffmpeg 9` with `h264_mediacodec` >3× hardware encoding), docs & data, Go 1.27, Node 26 (`bun`/`deno`/`pnpm`), Rust, Python 3.14 (`uv`/`ruff`), JVM (Kotlin/Scala/Maven), PHP 8.5, Erlang/Elixir, Lisp/Scheme, Nim/Crystal/D, retro languages, and Haskell — all relocated via same-length 10-char prefix (`com.termux` → `ha.chi.neo`) with **no root and no proot**.
- **Ed25519-verified optional components**: Headless Chromium, GitHub CLI (`gh`), Godot, Blender, LibreOffice, Pandoc, PDF Toolbox ([docs/pdf-tools.md](docs/pdf-tools.md)), OCR, LaTeX (Tectonic), `llama.cpp`, OpenSCAD, Octave, scientific Python, EDA, GPU drivers, and more.
- **Optional Shizuku & Device Tools (off by default)**: 1-tap PC-free wireless Shizuku activation (auto-reconnects after reboot), biometric-gated Device Tools MCP with **hard-coded blocking on banking, Alipay/wallets, 2FA authenticators, password managers, and system permission dialogs**, plus `cc-mem` RAM guard ([docs/memory-management.md](docs/memory-management.md)) and OTG `usb-adb`.

</details>

<details>
<summary><b>Updates, Integrity Checks &amp; Troubleshooting</b> — silent/atomic updates, Verify/Repair, plugins/skills/MCP, Safe mode, scrubbed diagnostics</summary>

- **Atomic signed updates** (all toggleable in **Settings → Updates**): silent `agy` updates from Google's official channel, signature-checked HachiNeo APK updates (following your installed `28` or `36` track), Wi-Fi pre-downloaded toolchain swaps with rollback, and **Verify / Repair**.
- **Pre-run integrity & project trust**: `agy` SHA-256 verification before every launch, isolated gateway runtime check, baseline tracking for `~/.gemini/*` configs, and explicit project trust before loading workspace hooks or `.mcp.json`.
- **Safe mode & scrubbed diagnostics**: disable customizations without touching keys/chats, or share a locally scrubbed diagnostic zip (no keys, tokens, emails, or chat transcripts). See [Known issues](docs/known-issues.md).

</details>

## Install & Verify

1. Download **`hachineo.apk`** (`targetSdk 28`, recommended for Android 8.0+) from [**GitHub Releases**](https://github.com/chenshi723/hachineo/releases/latest).
   - If Android 14–16+ blocks installing a lower-targetSdk APK, install **`hachineo-36.apk`** (`targetSdk 36`, identical features) from the same release instead.
   - Both APKs share the same package ID (`ha.chi.neo`), version code, and release signing key, so you can switch between them anytime without losing data. HachiNeo is completely independent from legacy `ha.chi.mia` and `cc.codroid` and can coexist side by side on the same device.
2. Open **HachiNeo**. First launch automatically:
   - lets you pick modular Linux toolkits (base + CLI + C/C++ ~400 MB; full bundle ~680 MB; resumable & SHA-256 verified; offline `.tar.gz` import also supported);
   - downloads Google's official unmodified Antigravity CLI (`agy`) verified against the official SHA-256 manifest.
3. Connect in **Settings**: sign in with Google OAuth, enter a Gemini API key, or add a custom Gemini-compatible endpoint.
4. *(Optional)* Enable Shizuku in **Settings** for `priv` shell privileges and stronger background keep-alive.

**Requirements**: Android 8.0+, `arm64-v8a`, ~4 GB free storage. See [Download sources & verification](docs/download-sources.md).

### Official Trust Anchors & Signature Verification

Because HachiNeo post-fork builds are distributed as freeware closed-source binaries, every release channel and trust boundary is cryptographically pinned and publicly auditable:

- **Package ID**: `ha.chi.neo`
- **Release APK Certificate SHA-256**: `54:17:D7:59:89:DB:D0:B0:56:37:51:EE:69:A8:8A:39:80:C0:AD:53:18:24:BD:DE:A4:1B:D7:CA:DE:F4:0A:90`
- **Ed25519 Manifest & Notice Signing Public Key**: `8yAydjQPvXfodj6yjyW4YxE8l73H1aPocPN93x+GWvg=`
- **Zero First-Party Telemetry & Full Outbound Network Inventory**: See [PRIVACY.md](PRIVACY.md) and [docs/permissions.md](docs/permissions.md) — no backend server, no Play Services, `android:allowBackup="false"`, and every background check (updates / notices) can be switched off completely in Settings.
- **Security Policy**: See [SECURITY.md](SECURITY.md) (report vulnerabilities privately via [GitHub Security Advisories](https://github.com/chenshi723/hachineo/security/advisories/new)).

## Community & Feedback

- **📱 10-second device check-in & quick feedback (recommended)**: No formal form required — drop your device/ROM, APK variant (`28` vs `36`), and Work Island / model impressions in [**Discussions #1 · Device Check-in**](https://github.com/chenshi723/hachineo/discussions/1), or vote with 👍 on upcoming features in [**Discussions #2 · Feature Wishlist**](https://github.com/chenshi723/hachineo/discussions/2).
- **💬 Chinese-speaking user group**: Join **QQ group `1137344968`** ([QR code](docs/assets/qq-group.jpg)) for quick chat and screenshots.
- **🐛 Bug & device reports**: Inside HachiNeo, tap **Settings → Report on GitHub** to auto-fill your device, ROM, and self-test summary (no logs/keys/chats included), or open an issue on [GitHub Issues](https://github.com/chenshi723/hachineo/issues).

## License & Open-Source Attribution

- **Freeware / Closed-Source License ([LICENSE](LICENSE))**: HachiNeo is **free to download and use** (zero ads, zero telemetry). Starting from the `ha.chi.neo` standalone fork (`2026-12-14`), post-fork additions, assets, and compiled releases are **Proprietary Software (All Rights Reserved)** maintained privately by **chenshi723** and distributed solely via `chenshi723/hachineo` Releases.
- **Preserved Apache-2.0 Baseline ([LICENSE-APACHE-2.0](LICENSE-APACHE-2.0) & [NOTICE](NOTICE))**: All inherited open-source baseline attributions and license texts are preserved in full in [NOTICE](NOTICE) and [LICENSE-APACHE-2.0](LICENSE-APACHE-2.0).
- **Upstream & Copyleft Compliance**: Antigravity CLI (`agy`) is proprietary software of Google LLC and is never bundled with HachiNeo. Bundled LGPL-2.1 libraries (GNU C Library 2.44 dynamic loader, 7-Zip 26.06) and Termux toolkit packages remain under their respective licenses; complete Corresponding Source for copyleft binaries is provided upon written request via [GitHub Issues](https://github.com/chenshi723/hachineo/issues) for at least three (3) years from each binary release.
