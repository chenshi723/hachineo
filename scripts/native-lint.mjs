#!/usr/bin/env node
// native-lint.mjs —— 原生演进第 1 关静态红线门禁（零外部依赖，≤ 350 行）
// 规则依据：RULES-NATIVE.md & hachineo-native-spec.md v2.3 第五节护栏 5
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { runNativeHostLint } from "./native-host-lint.mjs";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const JAVA_ROOT = path.join(ROOT, "android", "java", "ha", "chi", "neo");
const UI_ROOT = path.join(JAVA_ROOT, "ui");
const DEV_ROOT = path.join(ROOT, "android", "java-dev");
const RES_ROOT = path.join(ROOT, "android", "res");
const I18N_DIR = path.join(ROOT, "android", "assets", "i18n");
const GW_DIR = path.join(ROOT, "gateway", "gw");

const MAIN_ACTIVITY_MAX_LINES = 2200;
const README_MAX_LINES = 30;
const PKG_PREFIX = "ha.chi.neo.";

// 无环单向依赖矩阵：key = ui 子包相对路径（如 "ui/chat/blocks"）
const MATRIX = {
  "ui/model":         { max: 300, allow: [] },
  "ui/store":         { max: 250, allow: ["ui/model"] },
  "ui/theme":         { max: 300, allow: ["ui/model", "NativeHostBridge"] },
  "ui/net":           { max: 450, allow: ["ui/model", "ui/store", "NativeHostBridge"] },
  "ui/widgets":       { max: 550, allow: ["ui/model", "ui/theme"] },
  "ui/chat/contract": { max: 200, allow: ["ui/model"] },
  "ui/chat/blocks":   { max: 450, allow: ["ui/model", "ui/theme", "ui/widgets", "ui/chat/contract"] },
  "ui/chat/core":     { max: 450, allow: ["ui/model", "ui/store", "ui/theme", "ui/widgets", "ui/chat/contract", "ui/chat/blocks"] },
  "ui/composer":      { max: 450, allow: ["ui/model", "ui/store", "ui/theme", "NativeHostBridge"] },
  "ui/drawer":        { max: 450, allow: ["ui/model", "ui/store", "ui/theme"] },
  "ui/files":         { max: 450, allow: ["ui/model", "ui/theme", "ui/widgets", "NativeHostBridge"] },
  "ui/pages":         { max: 450, allow: ["ui/model", "ui/store", "ui/theme", "ui/net", "ui/widgets", "NativeHostBridge"] },
  "ui/settings":      { max: 450, allow: ["ui/model", "ui/store", "ui/theme", "ui/net", "ui/widgets", "NativeHostBridge"] },
  "ui/web":           { max: 450, allow: ["ui/model", "ui/store", "ui/theme", "ui/net", "NativeHostBridge"] },
  "ui/shell":         { max: 450, allow: [
    "ui/model", "ui/store", "ui/theme", "ui/net", "ui/widgets",
    "ui/chat/contract", "ui/chat/blocks", "ui/chat/core",
    "ui/composer", "ui/drawer", "ui/files", "ui/pages", "ui/settings", "ui/web", "NativeHostBridge",
  ] },
};

const errors = [];
const fail = (where, msg) => errors.push(`${where}: ${msg}`);
const rel = (p) => path.relative(ROOT, p).replace(/\\/g, "/");

function walk(dir, pred, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, e.name);
    if (e.isDirectory()) walk(full, pred, out);
    else if (pred(full, e.name)) out.push(full);
  }
  return out;
}

/** 剥离 Java 注释与字符串/字符字面量（保留换行），防止注释误报与字符串干扰依赖分析 */
function stripJava(src) {
  let out = "", i = 0;
  const n = src.length;
  while (i < n) {
    const c = src[i], d = src[i + 1];
    if (c === "/" && d === "/") {
      while (i < n && src[i] !== "\n") { out += " "; i++; }
      continue;
    }
    if (c === "/" && d === "*") {
      out += "  "; i += 2;
      while (i < n && !(src[i] === "*" && src[i + 1] === "/")) {
        out += src[i] === "\n" ? "\n" : " "; i++;
      }
      if (i < n) { out += "  "; i += 2; }
      continue;
    }
    if (c === '"' || c === "'") {
      const q = c; out += " "; i++;
      while (i < n && src[i] !== q) {
        if (src[i] === "\\") { out += "  "; i += 2; continue; }
        out += src[i] === "\n" ? "\n" : " "; i++;
      }
      if (i < n) { out += " "; i++; }
      continue;
    }
    out += c; i++;
  }
  return out;
}

const stripXmlComments = (src) => src.replace(/<!--[\s\S]*?-->/g, (m) => m.replace(/[^\n]/g, " "));

function lineCount(src) {
  if (!src) return 0;
  const lines = src.split("\n");
  return lines[lines.length - 1] === "" ? lines.length - 1 : lines.length;
}

const subpkgOf = (file) => path.relative(JAVA_ROOT, path.dirname(file)).replace(/\\/g, "/");

function resolveDepKey(fqcn) {
  if (!fqcn.startsWith(PKG_PREFIX)) return null;
  const rest = fqcn.slice(PKG_PREFIX.length);
  if (!rest.startsWith("ui.")) {
    // 根包类名（如 ha.chi.neo.NativeHostBridge 或 ha.chi.neo.Env）
    return rest.split(".")[0];
  }
  const parts = rest.split(".");
  // 去掉末尾大写类名/常量，还原 ui/... 子包路径
  while (parts.length > 1 && /^[A-Z]/.test(parts[parts.length - 1])) parts.pop();
  return parts.join("/");
}

function checkScopedJava(file, pkgKey, maxLines, allowSet, siblingNames) {
  const raw = fs.readFileSync(file, "utf8");
  const lc = lineCount(raw);
  const w = rel(file);
  if (lc > maxLines) fail(w, `单文件行数 ${lc} 超过上限 ${maxLines}`);

  // 1. 严格分区：空 catch {}（允许含行内注释说明的 catch）
  const emptyCatchRe = /\bcatch\s*\([^)]*\)\s*\{\s*\}/g;
  for (const m of raw.matchAll(emptyCatchRe)) {
    const ln = raw.slice(0, m.index).split("\n").length;
    fail(`${w}:${ln}`, "禁止无注释空 catch {}（请处理异常或写明忽略理由）");
  }

  const code = stripJava(raw);

  // 2. 禁 import *
  for (const m of code.matchAll(/^\s*import\s+(?:static\s+)?([\w.]+)\.\*\s*;/gm)) {
    const ln = code.slice(0, m.index).split("\n").length;
    fail(`${w}:${ln}`, `禁止通配符导入 import ${m[1]}.*`);
  }

  // 3. 144Hz 与安全通用禁令
  const bannedCalls = [
    [/\bnotifyDataSetChanged\s*\(/g, "禁止调用 notifyDataSetChanged()（请用 DiffUtil/AsyncListDiffer 或局部更新）"],
    [/\bsetTextIsSelectable\s*\(/g, "禁止在列表项调用 setTextIsSelectable()（破坏 144Hz 优化）"],
    [/\bPathIterator\b/g, "禁止使用 API 34+ PathIterator（请用 Region + RegionIterator）"],
    [/\bsharedUserId\b/g, "安全红线：禁止使用 sharedUserId"],
  ];
  for (const [re, msg] of bannedCalls) {
    for (const m of code.matchAll(re)) {
      const ln = code.slice(0, m.index).split("\n").length;
      fail(`${w}:${ln}`, msg);
    }
  }

  // 4. ViewHolder OnAttachStateChangeListener 退订拦截
  if (pkgKey && pkgKey.startsWith("ui/chat") && /\bOnAttachStateChangeListener\b/.test(code) && /\bonViewDetachedFromWindow\b/.test(code)) {
    fail(w, "禁止在 ViewHolder OnAttachStateChangeListener.onViewDetachedFromWindow 中退订 Store（请挂 Adapter/Controller 层）");
  }

  if (!pkgKey) return;

  // 5. 依赖矩阵校验：import + 代码内 FQCN
  const refs = new Set();
  for (const m of code.matchAll(/^\s*import\s+(?:static\s+)?([\w.]+)\s*;/gm)) refs.add(m[1]);
  for (const m of code.matchAll(/\bha\.chi\.neo(?:\.[A-Za-z_]\w*)+/g)) refs.add(m[0]);
  // 去掉本文件 package 声明
  const pkgDecl = code.match(/^\s*package\s+([\w.]+)\s*;/m)?.[1];
  if (pkgDecl) refs.delete(pkgDecl);

  for (const ref of refs) {
    // 校验各层禁用的 Android / org.json 包
    if (pkgKey === "ui/model") {
      if (ref.startsWith("android.") || ref.startsWith("androidx.") || ref.startsWith("org.json.")) {
        fail(w, `ui/model/ 必须纯 JVM 零 Android/org.json 依赖，禁止引用 ${ref}`);
      }
    } else if (pkgKey === "ui/store") {
      if (/^android\.(view|widget)\.|^android\.app\.Activity\b|^androidx\.recyclerview\./.test(ref)) {
        fail(w, `ui/store/ 禁止依赖 View/ViewHolder/Activity：${ref}`);
      }
    } else if (pkgKey === "ui/net") {
      if (/^android\.(view|widget|webkit)\.|^androidx\.recyclerview\./.test(ref)) {
        fail(w, `ui/net/ 禁止依赖 View/WebView：${ref}`);
      }
    }
    const dep = resolveDepKey(ref);
    if (!dep || dep === pkgKey) continue;
    if (!allowSet.has(dep)) {
      fail(w, `违反单向依赖矩阵：${pkgKey} 禁止依赖 ${dep}（引用 ${ref}）`);
    }
  }

  // 额外校验：代码级 FQCN 绕过拦截（防不写 import 直接写全限定名）
  if (pkgKey === "ui/model") {
    for (const [re, label] of [
      [/\borg\.json\./g, "org.json.*"],
      [/\bandroid\./g, "android.*"],
      [/\bandroidx\./g, "androidx.*"],
    ]) {
      if (re.test(code)) fail(w, `ui/model/ 禁止引用 ${label}`);
    }
  } else if (pkgKey === "ui/store") {
    if (/\b(?:android\.(?:view|widget)\.|android\.app\.Activity\b|androidx\.recyclerview\.)/.test(code)) {
      fail(w, "ui/store/ 禁止引用 View/ViewHolder/Activity");
    }
  } else if (pkgKey === "ui/net") {
    if (/\b(?:android\.(?:view|widget|webkit)\.|androidx\.recyclerview\.)/.test(code)) {
      fail(w, "ui/net/ 禁止引用 View/WebView");
    }
  }

  // 6. ui/chat/blocks/ 同级 Block 互调拦截（含同包直接类名）
  if (pkgKey === "ui/chat/blocks" && siblingNames.length > 0) {
    const selfName = path.basename(file, ".java");
    for (const sib of siblingNames) {
      if (sib === selfName) continue;
      const sibRe = new RegExp(`\\b${sib}\\b`);
      if (sibRe.test(code)) {
        fail(w, `禁止同级 Block 互相引用：${selfName} 引用了同包类 ${sib}`);
      }
    }
  }
}

// ── 1. 扫描 ui/ 目录 ─────────────────────────────────────────────────
const blocksDir = path.join(UI_ROOT, "chat", "blocks");
const blockSiblings = fs.existsSync(blocksDir)
  ? fs.readdirSync(blocksDir).filter((f) => f.endsWith(".java")).map((f) => f.slice(0, -5))
  : [];

const uiJavaFiles = walk(UI_ROOT, (_, name) => name.endsWith(".java"));
for (const file of uiJavaFiles) {
  const pkgKey = subpkgOf(file);
  const rule = MATRIX[pkgKey];
  if (!rule) {
    fail(rel(file), `未在依赖矩阵登记的 ui 子包：${pkgKey}（请对照 RULES-NATIVE.md 归入规定目录）`);
    continue;
  }
  checkScopedJava(file, pkgKey, rule.max, new Set(rule.allow), pkgKey === "ui/chat/blocks" ? blockSiblings : []);
}

// ── 2. 禁止 android/java-dev/ 残留、DevBridgeProvider 与 API 33 Charset 重载 ─
for (const file of walk(DEV_ROOT, () => true)) fail(rel(file), "P4 单 APK 已下线双生架构，严禁在 android/java-dev/ 保留任何文件");
const API33_MSG = "API 33 不兼容（minSdk 26 抛 NoSuchMethodError）：禁止向 URLEncoder.encode / URLDecoder.decode / toString 传入 StandardCharsets";
for (const file of walk(path.join(ROOT, "android", "java"), (_, name) => name.endsWith(".java"))) {
  if (path.basename(file).includes("DevBridgeProvider")) fail(rel(file), "P4 单 APK 严禁保留 DevBridgeProvider");
  const code = stripJava(fs.readFileSync(file, "utf8"));
  for (const m of code.matchAll(/\.\s*toString\s*\(\s*(?:java\.nio\.charset\.)?StandardCharsets\.[A-Z0-9_]+\s*\)/g)) {
    fail(`${rel(file)}:${code.slice(0, m.index).split("\n").length}`, API33_MSG);
  }
  for (const m of code.matchAll(/\b(?:URLEncoder\.encode|URLDecoder\.decode)\s*\(/g)) {
    let d = 1, i = m.index + m[0].length;
    while (i < code.length && d > 0) { if (code[i] === "(") d++; else if (code[i] === ")") d--; i++; }
    if (d === 0 && /,\s*(?:java\.nio\.charset\.)?StandardCharsets\.[A-Z0-9_]+\s*$/.test(code.slice(m.index + m[0].length, i - 1))) {
      fail(`${rel(file)}:${code.slice(0, m.index).split("\n").length}`, API33_MSG);
    }
  }
}

// ── 3. MainActivity.java 行数天花板守卫 ──────────────────────────────
const mainAct = path.join(JAVA_ROOT, "MainActivity.java");
if (fs.existsSync(mainAct)) {
  const lc = lineCount(fs.readFileSync(mainAct, "utf8"));
  if (lc > MAIN_ACTIVITY_MAX_LINES) {
    fail(rel(mainAct), `总行数 ${lc} 超过 P4 天花板 ${MAIN_ACTIVITY_MAX_LINES}（请将新功能拆入 ui/*）`);
  }
}

// ── 4. XML 红线：禁止 android:textIsSelectable="true" 与 sharedUserId ─
const manifestFile = path.join(ROOT, "android", "AndroidManifest.xml");
if (fs.existsSync(manifestFile)) {
  const mf = stripXmlComments(fs.readFileSync(manifestFile, "utf8"));
  if (/\bsharedUserId\b/.test(mf)) fail(rel(manifestFile), "安全红线：禁止声明 sharedUserId");
}
for (const xml of walk(RES_ROOT, (_, name) => name.endsWith(".xml"))) {
  const src = stripXmlComments(fs.readFileSync(xml, "utf8"));
  if (/android:textIsSelectable\s*=\s*"true"/.test(src)) {
    fail(rel(xml), '禁止在 XML 中写 android:textIsSelectable="true"（破坏 144Hz 优化）');
  }
}

// ── 5. 目录须知与网关文档边界检查 ────────────────────────────────────
for (const readme of walk(UI_ROOT, (_, name) => name === "README.md")) {
  const lc = lineCount(fs.readFileSync(readme, "utf8"));
  if (lc > README_MAX_LINES) fail(rel(readme), `目录接手须知 ${lc} 行超过上限 ${README_MAX_LINES} 行`);
}
for (const md of walk(GW_DIR, (_, name) => name.endsWith(".md"))) fail(rel(md), "严禁在 gateway/gw/ 下放置 .md 文档（防 APP.check() 误判，请放 docs/native-gateway.md）");

// ── 6. 网关原生模块安全禁令（若已落地）：禁 import() 热加载、ui-blocks.js 禁 export ─
const gwNativeFiles = fs.existsSync(GW_DIR)
  ? fs.readdirSync(GW_DIR).filter((n) => /^native.*\.mjs$/.test(n) || n === "ui-blocks.js").sort()
  : [];
for (const f of gwNativeFiles) {
  const full = path.join(GW_DIR, f);
  if (!fs.existsSync(full)) continue;
  const raw = fs.readFileSync(full, "utf8");
  const stripped = stripJava(raw);
  if (/\bimport\s*\(/.test(stripped)) {
    fail(rel(full), "安全红线：禁止使用动态 import() 热加载（请用 vm.runInNewContext 沙箱）");
  }
  if (f === "ui-blocks.js" && /^\s*export\b/m.test(stripped)) {
    fail(rel(full), "ui-blocks.js 必须采用无 export 的经典脚本写法（供 vm.runInNewContext 执行）");
  }
}

// ── 7. 多语言门禁：内置中英双语（java-en.json 必填；若存在扩展词典则须键集一致） ────
const i18nFiles = fs.existsSync(I18N_DIR)
  ? fs.readdirSync(I18N_DIR).filter((n) => /^java-.+\.json$/.test(n)).sort()
  : [];
if (!i18nFiles.includes("java-en.json")) {
  fail(rel(I18N_DIR), `缺少内置英文词典 java-en.json（当前找到 ${i18nFiles.length} 份）`);
} else {
  let refName = null, refKeys = null;
  for (const name of i18nFiles) {
    const full = path.join(I18N_DIR, name);
    let obj;
    try { obj = JSON.parse(fs.readFileSync(full, "utf8")); }
    catch (e) { fail(rel(full), `JSON 解析失败：${e.message}`); continue; }
    if (!obj || typeof obj !== "object" || Array.isArray(obj)) {
      fail(rel(full), "词典根元素必须是 JSON 对象"); continue;
    }
    const keys = Object.keys(obj).sort();
    if (!refKeys) { refName = name; refKeys = new Set(keys); continue; }
    const curSet = new Set(keys);
    const miss = [...refKeys].filter((k) => !curSet.has(k));
    const extra = keys.filter((k) => !refKeys.has(k));
    if (miss.length || extra.length) {
      fail(rel(full), `与 ${refName} 键不一致（${keys.length} vs ${refKeys.size}；缺 ${miss.length}，多 ${extra.length}）`);
    }
  }
}

// ── 8. 矢量图标登记一致性：res/drawable/ic_*.xml ↔ NativeHostBridge.drawableId ↔ ui/ 引用 ─
const bridgeFile = path.join(JAVA_ROOT, "NativeHostBridge.java");
if (fs.existsSync(bridgeFile)) {
  const xmlIcons = new Set(walk(path.join(RES_ROOT, "drawable"), (_, n) => /^ic_.*\.xml$/.test(n)).map((f) => path.basename(f, ".xml")));
  const bridgeMap = new Set([...fs.readFileSync(bridgeFile, "utf8").matchAll(/case\s+"(ic_[a-z0-9_]+)"\s*->\s*R\.drawable\.([a-z0-9_]+)\s*;/g)]
    .filter((m) => (m[1] === m[2] || fail(rel(bridgeFile), `图标映射错位：${m[1]} -> ${m[2]}`), true)).map((m) => m[1]));
  for (const ic of xmlIcons) if (!bridgeMap.has(ic)) fail(rel(bridgeFile), `矢量资源 ${ic}.xml 未在 NativeHostBridge.drawableId 登记`);
  for (const ic of bridgeMap) if (!xmlIcons.has(ic)) fail(rel(bridgeFile), `NativeHostBridge.drawableId 登记了不存在的资源 ${ic}`);
  for (const f of uiJavaFiles) {
    for (const m of fs.readFileSync(f, "utf8").matchAll(/"(ic_[a-z0-9_]+)"/g)) {
      if (!bridgeMap.has(m[1])) fail(rel(f), `引用了未登记的矢量图标 "${m[1]}"（请同步加入 res/drawable/ 与 NativeHostBridge.drawableId）`);
    }
  }
}

// ── 9. Android 根包/压缩行/诊断隔离/shell 互引与全局 UI 词法红线（R-21/R-22）
runNativeHostLint({ root: ROOT, javaRoot: JAVA_ROOT, uiRoot: UI_ROOT, stripJava, lineCount, walk, rel, fail });

if (errors.length) {
  console.error(`✗ native-lint 检出 ${errors.length} 处违规：`);
  for (const e of errors) console.error("  - " + e);
  process.exit(1);
}
console.log(`✓ native-lint 通过（ui ${uiJavaFiles.length} 文件 · i18n ${i18nFiles.length} 词典）`);
