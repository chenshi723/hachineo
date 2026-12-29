#!/usr/bin/env node
// i18n 扫描：同时校验「网关提示语（gateway/web/lang-*.js）」与「原生 Java 界面（android/assets/i18n/java-*.json）」。
//
//   node i18n/scan.mjs                 汇总 + 逐条列出问题（默认 en）
//   node i18n/scan.mjs --missing-json  只输出「缺译键」的 JSON 骨架 {"中文": ""}
//   node i18n/scan.mjs --lang ja       指定词典（默认 en）
//   node i18n/scan.mjs --all           按 gateway/web/langs.js 注册表，逐个语言校验全覆盖（默认中英双语）
//
// 校验维度：
//   A. 网关源码（server.mjs / gw/*.mjs）中 tz()/L() 与动态字面量键在 lang-*.js 中的覆盖、键集对齐、占位符与未译英文检测
//      （说明：旧 Web SPA 已退役，lang-en.js 受 i18n-append-only.test.mjs 保护只追加不删键，故历史键按归档保留，强制已注册语种一致）
//   B. 原生 Java 源码（android/java/ha/chi/neo/**/*.java）中 Tr/NativeHostBridge/NativeTheme 的 t()/f() 字面量键
//      在 android/assets/i18n/java-*.json 中的覆盖、词典键集强一致与占位符一致性
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const WEB = path.join(ROOT, "gateway", "web");
const GW_DIR = path.join(ROOT, "gateway");
const JAVA_ROOT = path.join(ROOT, "android", "java", "ha", "chi", "neo");
const JAVA_I18N = path.join(ROOT, "android", "assets", "i18n");
const args = process.argv.slice(2);
const LANG = args.includes("--lang") ? args[args.indexOf("--lang") + 1] : "en";
const JSON_ONLY = args.includes("--missing-json");

// ── JS 词法扫描（跳过注释/正则，提取字符串字面量） ──────────────────────
function scanJs(src) {
  const lits = [];
  const n = src.length;
  let i = 0, lastSig = "";
  const unesc = (s) => s.replace(/\\(.)/g, (m, ch) => ({ n: "\n", t: "\t", r: "\r", b: "\b", f: "\f", v: "\v" }[ch] ?? ch));
  const stack = [{ kind: "code", brace: 0 }];
  while (i < n) {
    const top = stack[stack.length - 1];
    if (top.kind === "tmpl") {
      const start = top.chunk;
      let j = i;
      while (j < n) {
        const ch = src[j];
        if (ch === "\\") { j += 2; continue; }
        if (ch === "`" || (ch === "$" && src[j + 1] === "{")) break;
        j++;
      }
      if (j >= n) { i = n; break; }
      if (j > start) lits.push(unesc(src.slice(start, j)));
      if (src[j] === "`") { stack.pop(); i = j + 1; lastSig = "`"; continue; }
      stack.push({ kind: "code", brace: 0 });
      i = j + 2; lastSig = ""; continue;
    }
    const c = src[i], d = src[i + 1];
    if (/\s/.test(c)) { i++; continue; }
    if (c === "/" && d === "/") { while (i < n && src[i] !== "\n") i++; continue; }
    if (c === "/" && d === "*") { const e = src.indexOf("*/", i + 2); i = e < 0 ? n : e + 2; continue; }
    if (stack.length > 1 && c === "{") { top.brace++; i++; lastSig = c; continue; }
    if (stack.length > 1 && c === "}") {
      if (top.brace > 0) { top.brace--; i++; lastSig = c; continue; }
      stack.pop();
      stack[stack.length - 1].chunk = i + 1;
      i++; lastSig = c; continue;
    }
    if (c === '"' || c === "'") {
      let j = i + 1;
      while (j < n) {
        if (src[j] === "\\") { j += 2; continue; }
        if (src[j] === c || src[j] === "\n") break;
        j++;
      }
      const raw = src.slice(i, j + 1);
      let text;
      try { text = JSON.parse(c === '"' ? raw : '"' + raw.slice(1, -1).replace(/"/g, '\\"').replace(/\\'/g, "'") + '"'); }
      catch { text = unesc(raw.slice(1, -1)); }
      lits.push(text);
      i = j + 1; lastSig = c; continue;
    }
    if (c === "`") { stack.push({ kind: "tmpl", chunk: i + 1 }); i++; lastSig = "`"; continue; }
    if (c === "/" && (lastSig === "" || /[(,=:[!&|?{};+\-*%<>~^]/.test(lastSig) || /\b(return|typeof|case|in|of)$/.test(src.slice(Math.max(0, i - 8), i).trimEnd()))) {
      let j = i + 1, cls = false;
      while (j < n) {
        const ch = src[j];
        if (ch === "\\") { j += 2; continue; }
        if (ch === "[") cls = true; else if (ch === "]") cls = false;
        else if (ch === "/" && !cls) break;
        else if (ch === "\n") break;
        j++;
      }
      i = j + 1; while (i < n && /[a-z]/i.test(src[i])) i++;
      lastSig = "/"; continue;
    }
    lastSig = c; i++;
  }
  return lits;
}

// ── Java 剥离注释（保留字符串字面量与换行） ─────────────────────────────
function stripJavaComments(src) {
  let out = "", i = 0;
  const n = src.length;
  while (i < n) {
    const c = src[i], d = src[i + 1];
    if (c === "/" && d === "/") { while (i < n && src[i] !== "\n") { out += " "; i++; } continue; }
    if (c === "/" && d === "*") {
      out += "  "; i += 2;
      while (i < n && !(src[i] === "*" && src[i + 1] === "/")) { out += src[i] === "\n" ? "\n" : " "; i++; }
      if (i < n) { out += "  "; i += 2; }
      continue;
    }
    if (c === '"' || c === "'") {
      const q = c; out += c; i++;
      while (i < n && src[i] !== q) {
        if (src[i] === "\\") { out += src[i] + (src[i + 1] || ""); i += 2; continue; }
        out += src[i++];
      }
      if (i < n) out += src[i++];
      continue;
    }
    out += c; i++;
  }
  return out;
}

function walkJava(dir, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, e.name);
    if (e.isDirectory()) walkJava(full, out);
    else if (e.name.endsWith(".java")) out.push(full);
  }
  return out;
}

// ── 词典加载 ──────────────────────────────────────────────────────────
function loadLangs() {
  const sandbox = { window: {} };
  vm.runInNewContext(fs.readFileSync(path.join(WEB, "langs.js"), "utf8"), sandbox);
  return sandbox.window.I18N_LANGS || [];
}
function loadGwDict(lang) {
  const f = path.join(WEB, `lang-${lang}.js`);
  if (!fs.existsSync(f)) return null;
  const sandbox = { window: {} };
  vm.runInNewContext(fs.readFileSync(f, "utf8"), sandbox, { filename: f });
  return (sandbox.window.I18N_DICT || {})[lang] || {};
}
function loadJavaDict(lang) {
  const f = path.join(JAVA_I18N, `java-${lang}.json`);
  if (!fs.existsSync(f)) return null;
  return JSON.parse(fs.readFileSync(f, "utf8"));
}

// ── 收集网关与原生 Java 使用的键 ──────────────────────────────────────
const enGwRef = loadGwDict("en") || {};
const enJavaRef = loadJavaDict("en") || {};

const gwUsed = new Map();
const gwFiles = ["server.mjs", ...fs.readdirSync(path.join(GW_DIR, "gw")).filter((x) => x.endsWith(".mjs")).sort().map((x) => "gw/" + x)];
for (const f of gwFiles) {
  const src = fs.readFileSync(path.join(GW_DIR, f), "utf8");
  for (const m of src.matchAll(/(?:^|[^\w$.])(?:tz|L)\(\s*"((?:[^"\\]|\\.)*)"/g)) {
    const k = JSON.parse('"' + m[1] + '"');
    if (!gwUsed.has(k)) gwUsed.set(k, f);
  }
  for (const lit of scanJs(src)) {
    if (Object.hasOwn(enGwRef, lit) && !gwUsed.has(lit)) gwUsed.set(lit, `${f} (dynamic)`);
  }
}
// 独立 pkg CLI 用 L() 即时翻译（android/assets/bin/cli-i18n.mjs），与网关共用同一份词典。
{
  const rel = "android/assets/bin/pkg.mjs";
  const src = fs.readFileSync(path.join(ROOT, rel), "utf8");
  for (const m of src.matchAll(/(?:^|[^\w$.])L\(\s*"((?:[^"\\]|\\.)*)"/g)) {
    const k = JSON.parse('"' + m[1] + '"');
    if (!gwUsed.has(k)) gwUsed.set(k, rel);
  }
}

function readFirstArgExpr(src, openIdx) {
  let i = openIdx + 1, depth = 0, n = src.length;
  while (i < n) {
    const c = src[i];
    if (c === '"' || c === "'") {
      const q = c; i++;
      while (i < n && src[i] !== q) { i += src[i] === "\\" ? 2 : 1; }
      if (i < n) i++;
      continue;
    }
    if (c === "(" || c === "[" || c === "{") { depth++; i++; continue; }
    if (c === ")" || c === "]" || c === "}") {
      if (depth === 0) return src.slice(openIdx + 1, i);
      depth--; i++; continue;
    }
    if (c === "," && depth === 0) return src.slice(openIdx + 1, i);
    i++;
  }
  return "";
}

function extractJavaFirstArgKeys(rawExpr, out = []) {
  let s = rawExpr.trim();
  while (s.startsWith("(") && s.endsWith(")")) {
    let d = 0, wrapped = true;
    for (let i = 0; i < s.length - 1; i++) {
      const c = s[i];
      if (c === '"' || c === "'") {
        const q = c; i++;
        while (i < s.length && s[i] !== q) i += s[i] === "\\" ? 2 : 1;
        continue;
      }
      if (c === "(") d++;
      else if (c === ")") { d--; if (d === 0) { wrapped = false; break; } }
    }
    if (!wrapped) break;
    s = s.slice(1, -1).trim();
  }
  if (/^"(?:[^"\\]|\\.)*"$/.test(s)) {
    out.push(JSON.parse(s));
    return out;
  }
  // 顶层三目 cond ? thenExpr : elseExpr：跳过 cond（防 "extract".equals(k) 误报），递归提取真/假分支字面量
  let depth = 0, qPos = -1, tern = 0, colPos = -1;
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (c === '"' || c === "'") {
      const q = c; i++;
      while (i < s.length && s[i] !== q) i += s[i] === "\\" ? 2 : 1;
      continue;
    }
    if (c === "(" || c === "[" || c === "{") { depth++; continue; }
    if (c === ")" || c === "]" || c === "}") { depth--; continue; }
    if (depth !== 0) continue;
    if (c === "?") {
      if (qPos < 0) qPos = i;
      tern++;
    } else if (c === ":" && tern > 0) {
      tern--;
      if (tern === 0 && qPos >= 0) { colPos = i; break; }
    }
  }
  if (qPos >= 0 && colPos > qPos) {
    extractJavaFirstArgKeys(s.slice(qPos + 1, colPos), out);
    extractJavaFirstArgKeys(s.slice(colPos + 1), out);
  }
  return out;
}

const javaUsed = new Map();
for (const f of walkJava(JAVA_ROOT)) {
  const rel = path.relative(ROOT, f).replace(/\\/g, "/");
  const src = stripJavaComments(fs.readFileSync(f, "utf8"));
  for (const m of src.matchAll(/\b(?:Tr|NativeHostBridge|NativeTheme)\.(?:t|f)\s*\(/g)) {
    const firstArg = readFirstArgExpr(src, m.index + m[0].length - 1);
    for (const k of extractJavaFirstArgKeys(firstArg)) {
      if (!javaUsed.has(k)) javaUsed.set(k, rel);
    }
  }
}

// ── 质量校验函数 ──────────────────────────────────────────────────────
function placeholdersOf(s) {
  return [...String(s).matchAll(/\{(\w+)\}/g)].map((m) => m[1]).sort();
}
function placeholderMismatch(key, val) {
  const want = placeholdersOf(key);
  if (typeof val === "string") {
    const got = placeholdersOf(val);
    return want.length !== got.length || want.some((p, i) => p !== got[i]);
  }
  if (typeof val === "function") {
    const src = val.toString();
    return want.some((p) => !new RegExp(`\\bv\\.${p}\\b`).test(src));
  }
  return true;
}
function isRegexKey(k) {
  return /^\\\[.*\(\\\//.test(k) && k.includes("[^\\n");
}
function englishProseWords(s) {
  const cleaned = s
    .replace(/<[^>]+>/g, " ")
    .replace(/\{[^}]+\}/g, " ")
    .replace(/https?:\/\/\S+/g, " ")
    .replace(/(?:~\/|\/)[A-Za-z0-9._\-/]+/g, " ")
    .replace(/\$[A-Z_][A-Z0-9_]*/g, " ")
    .replace(/\b[A-Z0-9_]{2,}\b/g, " ");
  return cleaned.match(/[A-Za-z]{2,}/g) || [];
}
function isUntranslatedEn(key, val, enVal) {
  if (typeof val !== "string" || typeof enVal !== "string") return false;
  if (val !== enVal) return false;
  if (key === enVal || isRegexKey(key)) return false;
  return englishProseWords(val).length >= 3;
}

const enGwKeys = Object.keys(enGwRef);
const enJavaKeys = Object.keys(enJavaRef);

function checkLang(code) {
  const gwDict = loadGwDict(code);
  const javaDict = loadJavaDict(code);
  if (!gwDict || !javaDict) {
    return { missingFiles: [!gwDict && `gateway/web/lang-${code}.js`, !javaDict && `android/assets/i18n/java-${code}.json`].filter(Boolean) };
  }
  const gwCodeMiss = [...gwUsed].filter(([k]) => !Object.hasOwn(gwDict, k));
  const gwParityMiss = enGwKeys.filter((k) => !Object.hasOwn(gwDict, k));
  const gwParityExtra = Object.keys(gwDict).filter((k) => !Object.hasOwn(enGwRef, k));
  const gwPhBad = Object.entries(gwDict).filter(([k, v]) => placeholderMismatch(k, v));
  const gwUntr = code === "en" ? [] : Object.entries(gwDict).filter(([k, v]) => isUntranslatedEn(k, v, enGwRef[k]));

  const javaCodeMiss = [...javaUsed].filter(([k]) => !Object.hasOwn(javaDict, k));
  const javaParityMiss = enJavaKeys.filter((k) => !Object.hasOwn(javaDict, k));
  const javaParityExtra = Object.keys(javaDict).filter((k) => !Object.hasOwn(enJavaRef, k));
  const javaPhBad = Object.entries(javaDict).filter(([k, v]) => placeholderMismatch(k, v));

  const totalKeys = gwUsed.size + javaUsed.size;
  const totalMiss = gwCodeMiss.length + javaCodeMiss.length;
  const ok = !gwCodeMiss.length && !gwParityMiss.length && !gwParityExtra.length
    && !gwPhBad.length && !gwUntr.length
    && !javaCodeMiss.length && !javaParityMiss.length && !javaParityExtra.length
    && !javaPhBad.length;
  return {
    ok, totalKeys, totalMiss,
    gwCodeMiss, gwParityMiss, gwParityExtra, gwPhBad, gwUntr,
    javaCodeMiss, javaParityMiss, javaParityExtra, javaPhBad,
  };
}

if (args.includes("--all")) {
  console.log(`已接入键：网关 ${gwUsed.size} 个（词典归档 ${enGwKeys.length} 个），原生 Java ${javaUsed.size} 个（词典 ${enJavaKeys.length} 个）\n`);
  let failed = false;
  for (const l of loadLangs()) {
    if (l.code === "zh") { console.log(`  zh       ${l.name}（源语言）`); continue; }
    const r = checkLang(l.code);
    if (r.missingFiles) {
      console.log(`  ${l.code.padEnd(8)} ${l.name}  ✗ 缺 ${r.missingFiles.join(", ")}`);
      failed = true; continue;
    }
    const notes = [];
    if (r.gwParityMiss.length || r.gwParityExtra.length) notes.push(`网关词典错位 -${r.gwParityMiss.length}/+${r.gwParityExtra.length}`);
    if (r.javaParityMiss.length || r.javaParityExtra.length) notes.push(`Java 词典错位 -${r.javaParityMiss.length}/+${r.javaParityExtra.length}`);
    if (r.gwPhBad.length || r.javaPhBad.length) notes.push(`占位符不匹配 ${r.gwPhBad.length + r.javaPhBad.length}`);
    if (r.gwUntr.length) notes.push(`网关未译英文 ${r.gwUntr.length}`);
    console.log(`  ${l.code.padEnd(8)} ${l.name}  已译 ${r.totalKeys - r.totalMiss}/${r.totalKeys}${notes.length ? `，${notes.join("，")}` : ""}`);
    if (!r.ok) {
      for (const [k, w] of r.gwCodeMiss.slice(0, 5)) console.log(`      网关缺译：${w} ${JSON.stringify(k)}`);
      for (const [k, w] of r.javaCodeMiss.slice(0, 5)) console.log(`      Java 缺译：${w} ${JSON.stringify(k)}`);
      for (const [k] of [...r.gwPhBad, ...r.javaPhBad].slice(0, 5)) console.log(`      占位符：${JSON.stringify(k)}`);
      for (const [k] of r.gwUntr.slice(0, 5)) console.log(`      未译英文：${JSON.stringify(k)}`);
      failed = true;
    }
  }
  process.exit(failed ? 1 : 0);
}

const r = checkLang(LANG);
if (r.missingFiles) {
  console.error(`缺失词典文件：${r.missingFiles.join(", ")}`);
  process.exit(2);
}
if (JSON_ONLY) {
  const o = {};
  for (const [k] of [...r.gwCodeMiss, ...r.javaCodeMiss]) o[k] = "";
  process.stdout.write(JSON.stringify(o, null, 2) + "\n");
  process.exit(0);
}

const show = (title, rows, fmt) => {
  console.log(`\n## ${title}：${rows.length}`);
  for (const row of rows.slice(0, 400)) console.log("  " + fmt(row));
  if (rows.length > 400) console.log(`  …另有 ${rows.length - 400} 条`);
};
show(`A. 网关缺译（lang-${LANG}.js）`, r.gwCodeMiss, ([k, w]) => `${w}  ${JSON.stringify(k)}`);
show(`B. 网关词典键集差异（对比 lang-en.js）`, [...r.gwParityMiss.map((k) => ["-", k]), ...r.gwParityExtra.map((k) => ["+", k])], ([s, k]) => `${s} ${JSON.stringify(k)}`);
show(`C. 原生 Java 缺译（java-${LANG}.json）`, r.javaCodeMiss, ([k, w]) => `${w}  ${JSON.stringify(k)}`);
show(`D. 原生 Java 词典键集差异（对比 java-en.json）`, [...r.javaParityMiss.map((k) => ["-", k]), ...r.javaParityExtra.map((k) => ["+", k])], ([s, k]) => `${s} ${JSON.stringify(k)}`);
show("E. 占位符不匹配（网关 + Java）", [...r.gwPhBad, ...r.javaPhBad], ([k, v]) => `${JSON.stringify(k)} → ${JSON.stringify(typeof v === "function" ? v.toString() : v)}`);
if (LANG !== "en") show("F. 网关未译英文（与 lang-en.js 相同）", r.gwUntr, ([k, v]) => `${JSON.stringify(k)} → ${JSON.stringify(v)}`);
console.log(`\n已接入键 ${r.totalKeys} 个（网关 ${gwUsed.size} + Java ${javaUsed.size}），已译 ${r.totalKeys - r.totalMiss} 个。`);
process.exitCode = r.ok ? 0 : 1;
