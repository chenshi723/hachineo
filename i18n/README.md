# 界面译文 / UI translations

中文 | [English](#english)

HachiNeo 目前支持 **10 种语言**：简体中文（`zh`，直接写在代码里的源语言）+ **9 份目标译文**（`zh-Hant` 繁體中文、`en` English、`fr` Français、`es` Español、`ru` Русский、`ar` العربية [RTL]、`ja` 日本語、`ko` 한국어、`id` Bahasa Indonesia [兼容旧安卓 `in`]）。

因为界面同时包含 **网关 / D 类工具 Web 侧（含网关提示语与离线工具页）** 与 **Android 原生工作台 / 外壳** 两层，译文采用**双轨维护**，两侧的占位符与校验命令各自独立：

---

## 一、网关 / D 类 Web 侧（实时键数以 `node i18n/scan.mjs --all` 输出为准）

源语言是简体中文，直接写在代码里（`t("…")`、`tk("…")` 与 HTML 的 `data-i18n`），占位符使用**命名占位** `{n}`、`{name}` 等。

| 文件 | 内容 |
|---|---|
| `gateway/web/lang-en.js` | 英文词典，**同时是编号主键表**：第 n 个键对应各 txt 的序号 n（实时条目数由 `node i18n/scan.mjs --all` 核验） |
| `i18n/lang-<code>.txt` | 其余 **8** 种语言源码（`ar`/`es`/`fr`/`id`/`ja`/`ko`/`ru`/`zh-Hant`），每行 `序号<TAB>译文` |
| `gateway/web/lang-<code>.js` | 共 **9** 份 JS 词典；除 `lang-en.js` 外均由 txt 生成，**不要手改** |
| `gateway/web/langs.js` | 语言注册表（含系统语言前缀匹配与 `dir: "rtl"`），加新语言时加一行 |
| `i18n/fnsafe.mjs` | 行首 `@` 复数函数白名单安全校验（译文以字面 `@` 开头时写 `@@` 转义） |
| `android/assets/bin/cli-i18n.mjs` | `pkg` 等独立 CLI 复用同一词典；`L("…")` 即时翻译，机器输出不要经过它 |

**改译文**（不用会写代码，最欢迎的贡献之一）：

1. 在 `gateway/web/lang-en.js` 里找到那条中文原句，记下它是第几个键（也可用 `scan.mjs` 定位）；
2. 修改 `i18n/lang-<code>.txt` 对应序号那一行（英文直接改 `gateway/web/lang-en.js` 对应值）；
3. 按 `node i18n/mkdict.mjs <src> <tpl> <out> <lang>` 参数顺序重新生成并检查：

```sh
node i18n/mkdict.mjs i18n/lang-ja.txt gateway/web/lang-en.js gateway/web/lang-ja.js ja
node --check gateway/web/lang-ja.js
node i18n/scan.mjs --all      # 检查全部 10 语种缺译数、未接入中文与孤儿键
```

`{n}`、`{name}` 等占位符请原样保留，位置可按目标语言语序调整。

**加新文案**：代码里照常写中文 `t("…")`，在 `gateway/web/lang-en.js` 末尾加一条，在 8 份 `i18n/lang-*.txt` 末尾按新序号各追加一行，再对各语种运行 `mkdict.mjs` 与 `scan.mjs --all`。

---

## 二、Android 原生层（9 份 JSON 词典，实时键数与一致率以 `node scripts/native-lint.mjs` 为准）

原生主界面与 Android 外壳文案由 [`android/java/ha/chi/neo/Tr.java`](../android/java/ha/chi/neo/Tr.java) 加载（`ui/*` 通过 `NativeTheme.t` / `NativeTheme.f` 调用）。源语言同样是直接写在 Java 代码里的简体中文，但动态插值使用**位置占位** `{0}`、`{1}`…（译文可按语序调换位置），缺译依次回退 `en → 中文原文`。

| 文件 | 内容 |
|---|---|
| `android/assets/i18n/java-<code>.json` | **9** 份扁平 JSON 词典（`ar`/`en`/`es`/`fr`/`id`/`ja`/`ko`/`ru`/`zh-Hant`）；键为中文原句、值为目标译文，实时键数与 9 份强一致校验运行 `node scripts/native-lint.mjs` 查看 |
| `android/java/ha/chi/neo/Tr.java` | 原生词典加载器与系统语言匹配表（新增语言时同步登记 `LANGS`） |

**改译文 / 加新文案**：

- **改译文**：直接编辑对应 `android/assets/i18n/java-<code>.json` 的值，保留 `{0}`、`{1}` 占位符。
- **加新文案**：Java 代码里写 `Tr.t("…")` / `Tr.f("…", a, b)`（`ui/*` 写 `NativeTheme.t` / `NativeTheme.f`），并**同步向全部 9 份 `java-*.json` 添加同一个键**。
- **强一致门禁**：9 份 JSON 的键数与键集合必须逐键一致，修改后运行：

```sh
node scripts/native-lint.mjs   # 第 7 项：强制校验 9 份 java-*.json 键数与键集一致
sh scripts/java-tests.sh       # 第一档同步执行 java-i18n 一致性断言
```

更深入的编译安全与流水线设计可参阅 [docs/engineering/gateway-bridges-and-i18n.md](../docs/engineering/gateway-bridges-and-i18n.md)。

---

<a id="english"></a>

## English

HachiNeo currently supports **10 languages**: Simplified Chinese (`zh`, source written directly in code) + **9 translated languages** (`zh-Hant`, `en`, `fr`, `es`, `ru`, `ar` [RTL], `ja`, `ko`, and `id` [matching legacy Android `in`]).

Because the app spans both **Gateway / D-class Web tools (notices & isolated offline tool pages)** and the **Android Native workspace / shell**, translations are maintained on **two independent tracks** with distinct placeholder conventions and verification gates:

### 1. Gateway / D-class Web Track (run `node i18n/scan.mjs --all` for live key counts)

Source strings are Simplified Chinese in code (`t("…")`, `tk("…")`, and HTML `data-i18n`), using **named placeholders** such as `{n}` and `{name}`.

| File | What it is |
|---|---|
| `gateway/web/lang-en.js` | English dictionary **and master key list**: key #n is line #n in each txt (run `node i18n/scan.mjs --all` for live key totals) |
| `i18n/lang-<code>.txt` | **8** non-English translation sources (`ar`, `es`, `fr`, `id`, `ja`, `ko`, `ru`, `zh-Hant`), one `number<TAB>text` per line |
| `gateway/web/lang-<code>.js` | **9** JS dictionaries; all non-English files are generated from txt — **do not edit by hand** |
| `gateway/web/langs.js` | Language registry (locale prefixes and `dir: "rtl"`); add one line for a new language |
| `i18n/fnsafe.mjs` | Whitelist validator for `@` JS plural expressions (`@@` escapes a literal leading `@`) |
| `android/assets/bin/cli-i18n.mjs` | Lets standalone CLIs such as `pkg` reuse these dictionaries via `L("…")`; keep machine-readable output out of translation |

**Fixing a translation** (no coding required): find the Chinese source string in `gateway/web/lang-en.js` and note its 1-based position, edit that line in `i18n/lang-<code>.txt` (for English, edit `lang-en.js` directly), then regenerate using the exact argument order `node i18n/mkdict.mjs <src> <tpl> <out> <lang>` and verify:

```sh
node i18n/mkdict.mjs i18n/lang-ja.txt gateway/web/lang-en.js gateway/web/lang-ja.js ja
node --check gateway/web/lang-ja.js
node i18n/scan.mjs --all
```

Keep named placeholders such as `{n}` and `{name}` intact (reordering is fine).

**Adding a string**: write `t("…")` in code as usual, append the entry to `gateway/web/lang-en.js`, append the matching numbered line to all 8 `i18n/lang-*.txt` files, rebuild with `mkdict.mjs`, and verify with `node i18n/scan.mjs --all`.

### 2. Android Native Track (9 JSON dictionaries; run `node scripts/native-lint.mjs` for live key counts)

Native workspace UI and Android shell strings are served by [`android/java/ha/chi/neo/Tr.java`](../android/java/ha/chi/neo/Tr.java) (exposed in `ui/*` via `NativeTheme.t` / `NativeTheme.f`). Keys are Simplified Chinese source strings, dynamic interpolation uses **positional placeholders** `{0}`, `{1}`, … (freely reorderable), and missing keys fall back `target → en → zh`.

| File | What it is |
|---|---|
| `android/assets/i18n/java-<code>.json` | **9** flat JSON dictionaries (`ar`, `en`, `es`, `fr`, `id`, `ja`, `ko`, `ru`, `zh-Hant`); run `node scripts/native-lint.mjs` to check live key counts and strict 9-file parity |
| `android/java/ha/chi/neo/Tr.java` | Native dictionary loader and locale matcher (`LANGS`) |

**Fixing or adding native strings**:
- To fix a translation, edit the matching `android/assets/i18n/java-<code>.json` directly while preserving `{0}`, `{1}`, … placeholders.
- To add a new string, write `Tr.t("…")` / `Tr.f("…", args)` (or `NativeTheme.t/f`) in Java and **add the identical key to all 9 `java-*.json` files**.
- **Strict parity gate**: all 9 JSON files must share the exact same key set. Always run:

```sh
node scripts/native-lint.mjs
sh scripts/java-tests.sh
```

See [docs/engineering/gateway-bridges-and-i18n.md](../docs/engineering/gateway-bridges-and-i18n.md) for the full dual-track pipeline and security architecture.
