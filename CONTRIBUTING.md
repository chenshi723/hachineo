# Contributing to HachiNeo

English | [中文](CONTRIBUTING.zh-CN.md)

HachiNeo is maintained mostly by one person with help from a few community members. Android devices vary wildly, and one person can't test them all or write everything, so help is very welcome. The ways to help are listed roughly from easiest to most involved; pick whatever suits you.

Feel free to say hello first via [GitHub Issues](https://github.com/chenshi723/hachineo/issues) (English or Chinese), or in the Chinese-speaking QQ group **1137344968** ([QR code](docs/assets/qq-group.jpg)).

---

## Without writing code

### Report your device

This is what we need most. Open an issue with the "Device report" template and tell us your phone or tablet, your Android version, and what works and what doesn't. "Everything works" is worth reporting too: knowing which devices are fine is as useful as knowing which aren't.

### Report a bug

In the app, tap **Settings → Report on GitHub**. Your device, Android version and self-test results are filled in; you only describe what happened and how to reproduce it. No logs or conversations are attached.

### Report a security problem

Privately, please: see [SECURITY.md](SECURITY.md). Don't post it in a public issue or the group.

### Fix translations

Since v0.4.3, the app ships with **built-in Simplified Chinese (source) + English** (community-extensible to additional languages via `i18n/`). Translations follow a **dual-track** layout:

- **Gateway / D-class Web track**: `gateway/web/lang-en.js` (English dictionary & key table) and optional community `i18n/lang-*.txt` tables compiled into `gateway/web/lang-*.js` (see [i18n/README.md](i18n/README.md)); uses `{key}` placeholders.
- **Native Android UI track**: `android/assets/i18n/java-en.json` (plus any additional community `java-*.json` dictionaries, which must share identical key sets); uses `Tr.f` `{0}` positional placeholders.

### Docs and guides

Project documentation lives in `docs/`. Mistakes, unclear passages and pitfalls the docs don't mention are all fair game.

### Answer questions

Every answered question in Issues or the community group is one less person who gives up.

---

## Recipes: optional components

Optional components (Python, Blender, language runtimes…) use the upstream-compatible [cccodroid-components](https://github.com/greyoak111/cccodroid-components) community recipe repository. Each component is a recipe; CI builds, tests and signs it, so you don't need to fight with your own phone. It's the easiest place to start writing code.

---

## Changing the app

### Map

| Where | What |
|---|---|
| `android/java/ha/chi/neo/` | Android host shell (Java): `MainActivity`, installer, updater, notifications, Shizuku, `Share`, `NativeHostBridge` |
| `android/java/ha/chi/neo/ui/` | Pure-Java native Android UI split into **15 acyclic subpackages** (`model`, `store`, `theme`, `net`, `widgets`, `chat/contract`, `chat/blocks`, `chat/core`, `composer`, `drawer`, `files`, `pages`, `settings`, `web`, `shell`), each with a concise `≤ 30`-line `README.md` and strict dependency/line limits enforced by `scripts/native-lint.mjs` (see [RULES-NATIVE.md](RULES-NATIVE.md)) |
| `android/assets/bin/`, `android/assets/scripts/`, `android/assets/i18n/`, `android/assets/native-*` | **Sources** of terminal helpers and scripts (`pkg`, `install-agy.mjs`), built-in native `java-en.json` dictionary (community-extensible), build-extracted native fonts (`native-fonts/`), and isolated D-class tool assets (`native-terminal/`, `native-documents/`) |
| `android/native/` | Small native C helpers (PTY, `seccomp-enosys.c`, `exec-shim.c`) |
| `gateway/server.mjs`, `gateway/gw/` | Gateway using Node.js built-in modules only: ACP client/pool, native pre-layout (`native.mjs`, `ui-blocks.js`), dev-only debug bridge (`openaicompat.mjs`, disabled in sealed release builds), legacy managed plugin cleanup (`teamwork-guard.mjs`), sessions, files, git, components. Never place `.md` files inside `gateway/gw/` (see [docs/native-gateway.md](docs/native-gateway.md)) |
| `gateway/web/` | Zero-bundler offline assets (**no build step / no bundler**): D-class tool resources (`pdfjs/`, `office/`, `vendor/`, `xterm*`) and gateway i18n dictionaries (`langs.js`, `lang-en.js` + optional community `lang-*.js`) (see [RULES.md](RULES.md)) |
| `i18n/` | Gateway / D-class Web translation tables (`lang-*.txt`), generator (`mkdict.mjs`), and completeness scanner (`scan.mjs`) |
| `formal/` | Lean 4.36.0 pure-`Init` formal verification suite (9 models, 396 public / 421 total theorems, 0 `sorry`; 7 base models archived at `v0.2.16` + 2 newer cores) and `verify.sh` |
| `third_party/androidx/` | Audited minimal 18-artifact Apache-2.0 `RecyclerView 1.4.0` closure (zero Gradle), alongside `shizuku/`, `glibc/`, `7zip/`, `node-forge/` under `third_party/` |
| `devkit/` | Build script and manifests for the toolchain (assembled from the official Termux repositories) |
| `server/codnexture-stats/` | Audited open-source zero-privacy anonymous DAU counter backend for Codnexture (`ENGINE=codex` only; zero IP storage, daily ephemeral salt) |
| `scripts/` | Build, release, lint, contract/regression tests, APK autopsy, and toolchain pinning (supports both `ENGINE=agy` HachiNeo and `ENGINE=codex` Codnexture) |

`android/assets/app/` is build output, wiped and regenerated by every `build.sh` run. **Don't edit it.**

### Pre-submission verification checklist (4 gates)

Run these checks locally before opening a PR (CI runs Gates 1–3 automatically in [`.github/workflows/apk.yml`](.github/workflows/apk.yml)):

1. **Gate 1 — i18n, static architecture lints & D-class tool security contract**:
   ```sh
   node i18n/scan.mjs --all
   node scripts/native-lint.mjs
   node scripts/native-host-lint.mjs
   node --experimental-vm-modules scripts/gw-lint.mjs
   node scripts/test-native-tools-browser.mjs
   ```
2. **Gate 2 — Pure-JVM & `android.jar` Java unit/contract tests**:
   ```sh
   sh scripts/java-tests.sh
   ```
3. **Gate 3 — Gateway full regression suite & strict stateful PBT**:
   ```sh
   node scripts/test.mjs
   sh verify/pbt/run.sh --strict
   ```
4. **Gate 4 — Formal specification checks & APK autopsy (as applicable)**:
   ```sh
   sh formal/verify.sh                                      # optional: Lean 4.36.0 (9 models, 396 public / 421 total theorems, 0 sorry; 7 base models frozen at v0.2.16)
   node scripts/verify-apk-no-devbridge.mjs dist/hachineo.apk  # run after local APK build; CI runs it automatically
   ```

### Building & testing APKs

**You don't need a local Android SDK.** Push a branch to your fork and open a pull request; GitHub Actions builds both APKs after tests pass, downloadable from that run's Artifacts.

Pull-request builds are signed with a throwaway test key, not the release key. You have to uninstall the released app before installing one, and **uninstalling wipes the app's data** (the toolchain has to be downloaded again and sessions are gone), so a spare device is best. To build on your own machine, see [Build in the README](README.md#build).

### Conventions

- **Read the engineering constitutions first**:
  - **[RULES.md](RULES.md)** is the unified root engineering constitution entry defining authority hierarchy, universal repository iron laws, and required delivery gates.
  - **[RULES-NATIVE.md](RULES-NATIVE.md)** governs the pure-Java native UI (`android/java/ha/chi/neo/ui/**`), 15-subpackage acyclic dependency matrix, 144Hz zero-GC rendering rules, `Tr.f` `{0}` placeholders, and `scripts/native-lint.mjs`.
- **Talk before big changes.** For anything sizeable, open an issue first so nobody's work goes to waste.
- **Zero Gradle, zero JS bundler, minimal dependencies.** The gateway uses only Node built-ins; D-class web assets ship offline with no build step; the Android app compiles directly with `aapt2` + `javac --release 17` + `d8` (with only the audited minimal `RecyclerView 1.4.0` closure vendored in `third_party/androidx/`). That's deliberate: everything can be edited, tested, and built on the phone itself.
- **Every UI string is translatable.** Keep both tracks complete: Gateway / D-class Web `t("…")` (`gateway/web/lang-en.js` + any active `i18n/lang-*.txt`, checked by `node i18n/scan.mjs --all`) and Native `Tr.t`/`Tr.f` (`android/assets/i18n/java-en.json` and any community `java-*.json` dictionaries, checked by `node scripts/native-lint.mjs` and `sh scripts/java-tests.sh`).
- **Anything touching downloads**: read [docs/download-sources.md](docs/download-sources.md) first. The rule is trust first, download second; nothing fetched from a mirror may become the thing it is checked against.
- **AI-assisted contributions are welcome**; this project was built that way. Test on a real device before submitting, and say in the PR how and on which device you tested.
- Comments explain *why*, not *what*.
- **No binaries, minified or obfuscated code.** Third-party code (`gateway/web/vendor/`, `third_party/` and the like) must match the upstream release byte for byte; state its source, version and checksum in the PR. Every PR gets an automatic safety pre-check (`scripts/pr-guard.mjs`) that flags the places easiest to tamper with: CI and release scripts, dependencies, third-party code, invisible characters, long encoded strings. A "high" flag doesn't mean something is wrong, only that the maintainer will read those lines closely before merging.

### Compliance

The project can only last if it follows Google's terms (see [Terms and compliance in the README](README.md#terms-and-compliance)). These changes won't be accepted:

- modifying the Antigravity CLI (`agy`) binary or reading its credentials file;
- sharing, relaying or reselling accounts or usage;
- jailbreaking or mass-controlling accounts;
- using Google or Antigravity trademarks in names or icons.

### License

HachiNeo and Codnexture are open-source software licensed under the **GNU Affero General Public License v3.0 (GNU AGPL-3.0)** (see [LICENSE](LICENSE) and [NOTICE](NOTICE)), preserving the inherited [Apache-2.0](LICENSE-APACHE-2.0) baseline. By submitting a contribution to this repository, you agree to license your contribution under GNU AGPL-3.0.
