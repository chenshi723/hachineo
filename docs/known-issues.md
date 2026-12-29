# Known issues and unresolved risks

**English** · [简体中文](known-issues.zh-CN.md)

This page documents real platform boundaries, OEM quirks, and issues whose root cause is not fully eliminated. We prefer to list them openly rather than hide them. If you hit something unexpected, tap **Settings → Troubleshooting → Report on GitHub** in the app (your device, Android version, and self-test summary are prefilled) and describe what you were doing; attach the zip from **I'm stuck · bundle diagnostics** if logs are needed. Per-brand ROM and GPU notes are in Section 7 below.

---

## Resolved by the pure-native main UI (historical WebView issues)

Earlier WebView-based builds suffered from several Chromium/WebView-specific bugs on the main chat screen. Since HachiNeo's P4 pure-native workspace moved the session drawer, chat timeline, composer, and file tree onto native Android Views, those issues no longer affect the primary workspace:

- **Keyboard stops typing into the message box (empty WebView input connection)**: resolved — the composer is now a native Android `EditText` (`ComposerView`) with direct IME input connections.
- **Touch scrolling freezes everywhere / blank chat area after cold start**: resolved on the main chat screen — the timeline now runs on native `RecyclerView` + custom `View` blocks rather than a system WebView scroller. System WebView is only created on demand for docked center pages, settings, or document viewers; closing and reopening a surface (or letting its 3-minute standby timer evict it) resets it cleanly without interrupting active chats.
- **Top-bar `"UI script error: Script error."` on shell callbacks**: eliminated from the native workspace shell; isolated docked Web Surfaces communicate over typed `WebMessagePort` channels with explicit error boundaries.

---

## Current known boundaries

### 1. First cold-scroll Skia glyph & HWUI buffer warm-up

- **Symptom**: On the very first scroll through a rich conversation immediately after a cold process start, you may notice a brief warm-up stutter and a one-time jump in Graphics memory (`PSS`) before frame pacing settles into steady 120/144 Hz.
- **Why**: Android's HWUI/Skia renderer builds glyph atlases, text layout caches, and GPU surface buffers lazily on first draw. Over 95% of that initial PSS jump belongs to HWUI/Skia Graphics buffers rather than leaked Java or Native heap.
- **Details**: See [memory-management.md](memory-management.md) and [engineering/performance-engineering.md](engineering/performance-engineering.md).

### 2. Extremely large single tool-call groups (internal pagination in progress)

- **Symptom**: Consecutive homogeneous tool calls are automatically folded into compact batch rows (`ToolStepBatchHelper`), and long sessions paginate cleanly across block windows. However, manually expanding a single turn containing hundreds of distinct tool steps binds all unfolded rows inside that group at once, which can take noticeably longer to lay out on mid-range devices.
- **Direction**: Internal step-level pagination inside huge expanded tool groups is an ongoing optimization item.

### 3. Google OAuth `Verification Required` security challenge

- **Symptom**: Some Google accounts trigger an extra Google security challenge (`Verification Required`) during OAuth login, model listing, or quota/model calls.
- **Current behavior**: HachiNeo detects `Verification Required` across login, model discovery, quota checks, and ACP errors—it no longer misreports the account as logged in due to leftover local credential files—and surfaces the official Google verification link when provided.
- **Workaround**: Open the verification link in a regular browser outside the app, complete Google's security verification, and then retry in HachiNeo.

### 4. Foldables (limited real-device coverage)

The pure-native workspace adapts automatically to vertical and horizontal folds via `Fold.java` and `WorkspaceGeometry` (see [large-screen.md](large-screen.md)). Because it has mostly been validated on Android emulators, real hinge or tri-fold hardware may behave differently. Please report your observations in [GitHub Issues](https://github.com/chenshi723/hachineo/issues). You can disable fold-aware layout at any time in **Settings → Appearance**.

### 5. Brief grey scrim when not launched from the home screen

When cold-started without the launcher icon animation (via `adb`, a notification, or another app), Android 12+ draws a system splash screen first. Even with a matched background color and no splash icon, a Red Magic 9 Pro still briefly shows a translucent grey scrim for roughly half a second as the window opens—likely a ROM window animation. Launching from the home-screen icon does not show it.

### 6. Custom Gemini-compatible proxies and attached images

Normally an attached image is passed via `@path` and read back by Antigravity CLI (`agy`) via its file tool, landing inside a *tool result*. Google's official endpoints handle this natively.

Some third-party Gemini-compatible proxies drop images inside tool results (the model claims no image was received) or stringify the base64 payload as plain text (causing the model to hallucinate an unrelated description). A quick check is the turn's input token count: one image is normally a few hundred to ~1,000 tokens; ~200 means it was dropped, while tens of thousands means it was treated as text.

- **Workaround**: Enable **"Send images inside the message (compatibility)"** on the custom Gemini-compatible endpoint (`gemini-custom`) card. Each attached image is then also placed directly inside the user message (long edge capped at 1568 px), while `@path` remains available alongside it. Large images sent in mid-turn follow-ups are not resized and continue using the file tool. Google's official endpoints do not need this option.

### 7. Phone makers, background freezers, and GPU chips

Only two devices have been hand-tested by the maintainers directly: a **Lenovo TB320FC** (ZUXOS, Android 15, Snapdragon 8+ Gen 1) and a **RedMagic NX769J** (ZTE-based ROM, Android 14, Snapdragon). Settings paths for untested brands below are compiled from public documentation and community reports; exact menu names vary across system updates. [dontkillmyapp.com](https://dontkillmyapp.com) maintains detailed per-OEM instructions.

If something breaks on your phone, use **Settings → Troubleshooting → Report on GitHub** (or **I'm stuck · bundle diagnostics** if you don't use GitHub). If everything works well, community reports via the [Device report](https://github.com/chenshi723/hachineo/issues/new?template=device.yml) issue template are just as valuable!

#### Across all devices

- **Android version**: minimum supported is Android 8.0 (API 26); Android 14, 15, 16, and 17 have been tested in practice.
- **Background survival**: HachiNeo keeps a foreground service notification running, which satisfies stock Android background limits, **but does not stop OEM-specific freezers or task killers**. While frozen, the local gateway and any active task pause completely until you return. When HachiNeo detects a freeze, Settings displays a notice with brand-specific steps.
- **GPU components**: Qualcomm Adreno GPU drivers, GPU benchmarks, and `clvk` require `/dev/kgsl-3d0` (Snapdragon only). Devices with Mali GPUs (such as MediaTek Dimensity) can install `gpu-driver-mali`, which uses the vendor Vulkan driver and has been verified on a **Redmi K70 Ultra** and a **vivo V2502A** (community reports). Exynos and Kirin devices mark Snapdragon-only packages accordingly; tools like Blender and `llama.cpp` still install and fall back to CPU execution.

#### Lenovo (ZUI / ZUXOS) · tested

Primary development device; all features tested with no aggressive vendor freezing observed.

#### RedMagic / Nubia / ZTE · tested

- **Freezes the entire app after ~90 seconds in the background**, even with a foreground service and battery whitelist. Fix: **App info → App battery usage → Battery optimization → Background running: Allow**.
- Also set **Auto-launch** on the same screen to **Allow** ("Automatic" blocks post-update recovery and boot-time Shizuku activation).
- On Android 12+, system Settings screens hide third-party overlays, so Shizuku wireless pairing codes are entered via the notification reply bar.
- Non-launcher cold starts may flash a half-second grey overlay (see Section 5).

#### Xiaomi / Redmi (HyperOS / MIUI) · not tested

Known for aggressive background killing: **App info → Battery saver: No restrictions**, enable **Autostart**, and lock the HachiNeo card in Recents so "Clear all" skips it.

#### OPPO / OnePlus / realme (ColorOS / OxygenOS / realme UI) · tested

- **OnePlus Ace 5** (ColorOS 16, Android 16): initial devkit install, chat, terminal, optional components, split screen, and landscape all work (community report).
- **OnePlus Ace 7 Pro** (PMS110, OPlus ROM 17, Android 17): chat, terminal, Shizuku, device tools, short background intervals, and 20 of 23 optional components work (community report). `gpu-driver-glibc` and `clvk-glibc` do not yet recognize Adreno 840, while bionic `gpu-driver` works.
- **Background killing**: ColorOS scheduling eventually terminates backgrounded apps despite the foreground service. Set **App info → Battery usage → Allow background activity** and **Allow auto launch**, and lock the Recents card.

#### vivo / iQOO (OriginOS / Funtouch OS) · not tested

**Settings → Battery → Background power consumption management → HachiNeo: Allow high background power consumption**, and enable **Autostart** in i Manager.

#### Huawei / Honor (HarmonyOS / MagicOS) · not tested

**Settings → App launch → HachiNeo**: turn off "Manage automatically" and manually allow **Auto-launch**, **Secondary launch**, and **Run in background**. HarmonyOS NEXT cannot install Android APKs.

#### Samsung (One UI) · not tested

**App info → Battery → Unrestricted**, and add HachiNeo to **Never sleeping apps** under **Settings → Battery → Background usage limits**. Snapdragon variants support Adreno GPU components; Exynos variants fall back to CPU.

#### Google Pixel & near-stock Android · not tested

Follows stock Android background rules, so the foreground service is sufficient. Tensor G1–G4 use Mali GPUs (`gpu-driver-mali` should work, awaiting community test confirmation).

### 8. Rare slow start on "Waiting for gateway…" (investigating)

One community report on a Samsung tablet (One UI, Android 16) observed the launch screen sitting on "Waiting for gateway…" for two to three minutes while offline before opening normally, with clean gateway logs.

- **Workaround**: Update to the latest release. If it pauses on that screen, wait a minute or two instead of swiping the app away repeatedly (each restart resets the wait). Once open, export a diagnostics bundle from **Settings → Troubleshooting**.

### 9. In-app update signature lookup on select Android 13–16 ROMs (fallback added)

On certain Android 13–16 vendor ROMs, `getPackageArchiveInfo` called with only `GET_SIGNING_CERTIFICATES` on an uninstalled v1+v2 APK returns an empty `signingInfo` or `getSigningCertificateHistory()`, causing the self-updater to report *"Couldn't read the signature"* on a valid APK.

- **Fix ([`Apk.java`](../android/java/ha/chi/neo/Apk.java))**: Signature lookup now requests `GET_SIGNING_CERTIFICATES | GET_SIGNATURES` and falls back through `getSigningCertificateHistory()` tail → `getApkContentsSigners()[0]` → legacy `signatures[0]`.
- **If you still hit it**: Report your device and Android version via [GitHub Issues](https://github.com/chenshi723/hachineo/issues) and install the matching APK directly over your existing installation from [GitHub Releases](https://github.com/chenshi723/hachineo/releases) (your data is preserved).

### 10. Upstream disconnects and session-resume stalls on weak networks or proxy switches

- **Symptom**: On unstable cellular networks, Wi-Fi/cellular handoffs, or mid-turn proxy/VPN node switches, the underlying `agy` connection to Google endpoints can drop mid-stream or hang; cold-start session recovery (`session/resume` / `session/load`) can also time out or stall during such transitions — a real-device network edge case that offline tests cannot fully replicate.
- **Mitigation ([`acp-handshake.mjs`](../gateway/gw/acp-handshake.mjs))**: When `session/resume` hits `ETIMEDOUT`, the subprocess exits, or the user aborts, the gateway now fails fast instead of chaining another 90-second `session/load` onto the same wedged subprocess while holding the global settings lock, and preserves `ETIMEDOUT` + the original `sessionId`.
- **Workaround**: If a turn appears stuck waiting after a network/proxy switch, tap Stop to terminate the stalled turn and resend once the network stabilizes; export a diagnostics bundle if the session stays stuck.

---

## For developers: test tooling can create fake bugs

Before investigating an input, scroll, or focus bug spotted during automation, verify it **also reproduces with no automation running**:

- Synthetic `input swipe` / `input tap` events are cancelled or duplicated by some OEM gesture listeners.
- Taking screenshots, creating virtual secondary displays, launching helper windows, or switching keyboards with `ime set` can steal window focus or invalidate the active IME connection.
- Always trust a real finger and a real keyboard for gesture, scroll, and IME issues.
- Under heavy host CPU load, a full `node scripts/test.mjs` run occasionally trips a timing flake in `merge.test.mjs`; if it is the sole failure, rerun `node scripts/test.mjs merge` on its own to confirm.
