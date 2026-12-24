#!/usr/bin/env node
// docs-link-check.mjs —— 仓库 Markdown 相对链接与活跃脚本/Lean 引用门禁（零外部依赖）
// 用法：node scripts/docs-link-check.mjs [--root <dir>]
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const DEFAULT_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const SKIP_DIRS = new Set([".git", "node_modules", "dist", "build", ".lake", "lake-packages"]);
const SKIP_PREFIXES = ["tools/droidhand/build", "android/build", "android/assets/app", "docs/archive", "devkit/out", "devkit/cache"];
const HISTORICAL_PREFIXES = ["docs/archive/", "docs/engineering/", "android/assets/whatsnew/", "gateway/web/changelog/"];
const IGNORE_SCHEME_RE = /^(?:https?:|mailto:|#|data:|javascript:|file:\/\/)/i;
const NEGATION_RE = /(?:禁|严禁|已退役|已删|已移除|不再|\bretired\b|\bremoved:?|\bdeleted\b|已无|并无|无此|无该|无\s*(?=`|scripts\/|formal\/))/i;
const ACTIVE_REF_RE = /(?<![A-Za-z0-9._/-])((?:scripts\/[a-zA-Z0-9._-]+\.(?:mjs|sh))|(?:formal\/[A-Za-z0-9._-]+\.lean))(?![A-Za-z0-9._/-])/g;

const BRAND_README_FILES = ["README.md", "README.zh-CN.md"];
const BRAND_CERT_SHA256 = "54:17:D7:59:89:DB:D0:B0:56:37:51:EE:69:A8:8A:39:80:C0:AD:53:18:24:BD:DE:A4:1B:D7:CA:DE:F4:0A:90";
const BRAND_APK_URL_RE = /github\.com\/chenshi723\/hachineo\/releases\/latest\/download\/hachineo\.apk/;
const BRAND_README_FORBIDDEN = [
  [/cccodroid/i, "cccodroid"],
  [/greyoak111\/cccodroid/, "greyoak111/cccodroid"],
  [/Claude Code/, "Claude Code"],
  [/downloads\.claude\.ai/, "downloads.claude.ai"],
  [/B7:03:61:59/, "B7:03:61:59 (legacy cert fingerprint)"],
  [/D3:41:C3:91/, "D3:41:C3:91 (legacy hachimia cert fingerprint)"],
];
const BRAND_REPO_FILES = [
  "android/java/ha/chi/neo/Updater.java",
  "gateway/gw/ccverified.mjs",
  "gateway/gw/notices.mjs",
  "devkit-pin.json",
  "devkit-sources.txt",
  "scripts/release.sh",
  "scripts/ship.mjs",
  "scripts/changelog.mjs",
  ".github/ISSUE_TEMPLATE/config.yml",
  "scripts/publish-devkit.mjs",
];
const BRAND_AUTO_MARKERS = ["README.zh-CN.md", "devkit-pin.json", "devkit-sources.txt", "android/java/ha/chi/neo/Updater.java"];

function findMatchLine(text, re) {
  const lines = text.split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) if (re.test(lines[i])) return i + 1;
  return 1;
}

/** 品牌、下载链接、签名证书指纹与发布仓库地址完整性门禁（D-07 / D-08） */
export function checkBrandReleaseIntegrity(rootDir = DEFAULT_ROOT) {
  const absRoot = path.resolve(rootDir);
  const errors = [];
  let checked = 0;

  for (const rel of BRAND_README_FILES) {
    checked++;
    const full = path.join(absRoot, rel);
    if (!fs.existsSync(full)) {
      errors.push({ file: rel, line: 1, kind: "brand-missing-file", target: rel, message: `缺少必需的品牌说明文件 (${rel})` });
      continue;
    }
    const text = fs.readFileSync(full, "utf8");
    if (!/^# HachiNeo/m.test(text)) {
      errors.push({ file: rel, line: 1, kind: "brand-readme", target: "# HachiNeo", message: `${rel} 缺少 # HachiNeo 标题` });
    }
    if (!/chenshi723\/hachineo/.test(text)) {
      errors.push({ file: rel, line: 1, kind: "brand-readme", target: "chenshi723/hachineo", message: `${rel} 未指向 chenshi723/hachineo` });
    }
    if (!BRAND_APK_URL_RE.test(text)) {
      errors.push({ file: rel, line: 1, kind: "brand-readme", target: "hachineo.apk", message: `${rel} 缺少 hachineo.apk 官方发布下载链接` });
    }
    if (!text.includes(BRAND_CERT_SHA256)) {
      errors.push({ file: rel, line: 1, kind: "brand-readme", target: BRAND_CERT_SHA256, message: `${rel} 缺少现役签名证书 SHA-256 指纹` });
    }
    for (const [re, label] of BRAND_README_FORBIDDEN) {
      if (re.test(text)) {
        errors.push({ file: rel, line: findMatchLine(text, re), kind: "brand-readme", target: label, message: `${rel} 不得包含历史品牌/旧证书残留 (${label})` });
      }
    }
  }

  for (const rel of BRAND_REPO_FILES) {
    checked++;
    const full = path.join(absRoot, rel);
    if (!fs.existsSync(full)) {
      errors.push({ file: rel, line: 1, kind: "brand-missing-file", target: rel, message: `缺少发布/仓库配置校验目标 (${rel})` });
      continue;
    }
    const text = fs.readFileSync(full, "utf8");
    if (/greyoak111\/hachimia/.test(text)) {
      errors.push({ file: rel, line: findMatchLine(text, /greyoak111\/hachimia/), kind: "brand-repo-url", target: "greyoak111/hachimia", message: `${rel} 仍残留旧仓库地址 greyoak111/hachimia` });
    }
    if (!/chenshi723\/hachineo/.test(text)) {
      errors.push({ file: rel, line: 1, kind: "brand-repo-url", target: "chenshi723/hachineo", message: `${rel} 应指向 chenshi723/hachineo` });
    }
    if (rel === "scripts/publish-devkit.mjs" && !/const REPO = "chenshi723\/hachineo"/.test(text)) {
      errors.push({ file: rel, line: 1, kind: "brand-repo-url", target: 'const REPO = "chenshi723/hachineo"', message: `${rel} 的 REPO 常量必须指向 chenshi723/hachineo` });
    }
  }

  return { checked, errors };
}

const toPosix = (p) => p.replace(/\\/g, "/");
const isEscaped = (s, idx) => { let n = 0; while (idx - 1 - n >= 0 && s[idx - 1 - n] === "\\") n++; return (n & 1) === 1; };

function walkMarkdown(rootDir, dir = rootDir, out = []) {
  if (!fs.existsSync(dir)) return out;
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, e.name);
    const rel = toPosix(path.relative(rootDir, full));
    if (e.isDirectory()) {
      if (!SKIP_DIRS.has(e.name) && !SKIP_PREFIXES.includes(rel)) walkMarkdown(rootDir, full, out);
    } else if (e.isFile() && e.name.endsWith(".md")) {
      out.push({ full, rel });
    }
  }
  return out;
}

/** 拆出单行内联代码片段，并用空格遮蔽代码片段生成副本供链接提取 */
function splitInlineCode(line) {
  const spans = [];
  let masked = "", prose = "", i = 0;
  while (i < line.length) {
    if (line[i] === "`" && !isEscaped(line, i)) {
      let tick = 1;
      while (line[i + tick] === "`") tick++;
      let j = i + tick, close = -1;
      while (j < line.length) {
        if (line[j] !== "`") { j++; continue; }
        let run = 1;
        while (line[j + run] === "`") run++;
        if (run === tick) { close = j; break; }
        j += run;
      }
      if (close !== -1) {
        spans.push(line.slice(i + tick, close));
        masked += " ".repeat(close + tick - i);
        prose += "`";
        i = close + tick;
        continue;
      }
      const raw = line.slice(i, i + tick);
      masked += raw; prose += raw;
      i += tick;
      continue;
    }
    masked += line[i]; prose += line[i++];
  }
  return { masked, prose, spans };
}

/** 从已遮蔽内联代码的单行提取 Markdown 链接/图片目标，支持嵌套括号与 <...> */
function extractLinkTargets(s) {
  const targets = [];
  let depth = 0;
  for (let i = 0; i < s.length; i++) {
    if (s[i] === "[" && !isEscaped(s, i)) { depth++; continue; }
    if (s[i] !== "]" || isEscaped(s, i) || depth === 0) continue;
    depth--;
    if (s[i + 1] !== "(") continue;
    let p = i + 2;
    while (p < s.length && (s[p] === " " || s[p] === "\t")) p++;
    let target = "";
    if (s[p] === "<") {
      const end = s.indexOf(">", p + 1);
      if (end === -1) continue;
      target = s.slice(p + 1, end);
      p = end + 1;
    } else {
      const start = p;
      for (let parens = 0; p < s.length && s[p] !== " " && s[p] !== "\t"; p++) {
        if (s[p] === "(" && !isEscaped(s, p)) parens++;
        else if (s[p] === ")" && !isEscaped(s, p)) { if (parens === 0) break; parens--; }
      }
      target = s.slice(start, p);
    }
    let quote = "", tp = 0, closed = false;
    for (let k = p; k < s.length; k++) {
      const c = s[k];
      if (quote) { if (c === quote && !isEscaped(s, k)) quote = ""; }
      else if (c === '"' || c === "'") quote = c;
      else if (c === "(") tp++;
      else if (c === ")") { if (tp === 0) { closed = true; break; } tp--; }
    }
    if (closed && target) targets.push(target);
  }
  return targets;
}

const REGEX_BEFORE_KW = new Set([
  "return", "throw", "case", "default", "delete", "void", "typeof",
  "in", "instanceof", "new", "else", "do", "yield", "await", "of",
]);

function escapeRegExp(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

/**
 * 剥离 JS 注释、正则字面量、模板文本与字符串字面量（保留 "./statefile.mjs" 字面量与模板 ${...} 内代码），
 * 供识别 ./statefile.mjs 导入别名及 saveState/writeAtomic 调用使用。
 */
function stripJsForStatefileScan(src) {
  let out = "";
  let i = 0;
  const n = src.length;
  let exprAllowed = true;
  const templateStack = [];

  const scanString = (quote) => {
    let val = "";
    let j = i + 1;
    while (j < n && src[j] !== quote) {
      if (src[j] === "\\") {
        val += src[j + 1] ?? "";
        j += 2;
        continue;
      }
      if (src[j] === "\n" || src[j] === "\r") break;
      val += src[j++];
    }
    if (j < n && src[j] === quote) j++;
    i = j;
    exprAllowed = false;
    return val === "./statefile.mjs" ? `${quote}./statefile.mjs${quote}` : `${quote}${quote}`;
  };

  const scanTemplateRest = () => {
    let closedByExpr = false;
    while (i < n && src[i] !== "`") {
      if (src[i] === "\\") {
        if (src[i + 1] === "\r" && src[i + 2] === "\n") { out += "\r\n"; i += 3; }
        else { out += src[i + 1] === "\n" ? "\n" : "  "; i += 2; }
        continue;
      }
      if (src[i] === "$" && src[i + 1] === "{") {
        templateStack.push(0);
        out += "  ";
        i += 2;
        exprAllowed = true;
        closedByExpr = true;
        break;
      }
      out += src[i] === "\n" ? "\n" : " ";
      i++;
    }
    if (!closedByExpr && i < n && src[i] === "`") {
      out += " ";
      i++;
      exprAllowed = false;
    }
  };

  while (i < n) {
    if (templateStack.length > 0 && templateStack[templateStack.length - 1] === 0 && src[i] === "}") {
      templateStack.pop();
      out += " ";
      i++;
      scanTemplateRest();
      continue;
    }

    const c = src[i], d = src[i + 1];
    if (c === "/" && d === "/") {
      while (i < n && src[i] !== "\n") { out += " "; i++; }
      continue;
    }
    if (c === "/" && d === "*") {
      out += "  ";
      i += 2;
      while (i < n && !(src[i] === "*" && src[i + 1] === "/")) {
        out += src[i] === "\n" ? "\n" : " ";
        i++;
      }
      if (i < n) { out += "  "; i += 2; }
      continue;
    }
    if (c === '"' || c === "'") {
      out += scanString(c);
      continue;
    }
    if (c === "`") {
      out += " ";
      i++;
      scanTemplateRest();
      continue;
    }
    if (c === "/" && exprAllowed) {
      out += " ";
      i++;
      let inClass = false;
      while (i < n && (inClass || src[i] !== "/")) {
        if (src[i] === "\\") { out += "  "; i += 2; continue; }
        if (src[i] === "\n") break;
        if (src[i] === "[") inClass = true;
        else if (src[i] === "]" && inClass) inClass = false;
        out += " ";
        i++;
      }
      if (i < n && src[i] === "/") { out += " "; i++; }
      while (i < n && /[a-z]/i.test(src[i])) { out += " "; i++; }
      exprAllowed = false;
      continue;
    }

    if (/[A-Za-z_$]/.test(c)) {
      let j = i + 1;
      while (j < n && /[A-Za-z0-9_$]/.test(src[j])) j++;
      const word = src.slice(i, j);
      out += word;
      i = j;
      exprAllowed = REGEX_BEFORE_KW.has(word);
      continue;
    }
    if (/[0-9]/.test(c)) {
      let j = i + 1;
      while (j < n && /[0-9A-Za-z_.]/.test(src[j])) j++;
      out += src.slice(i, j);
      i = j;
      exprAllowed = false;
      continue;
    }

    if (c === "{") {
      if (templateStack.length > 0) templateStack[templateStack.length - 1]++;
      exprAllowed = true;
    } else if (c === "}") {
      if (templateStack.length > 0 && templateStack[templateStack.length - 1] > 0) {
        templateStack[templateStack.length - 1]--;
      }
      exprAllowed = true;
    } else if (c === ")" || c === "]") {
      exprAllowed = false;
    } else if (!/\s/.test(c)) {
      exprAllowed = true;
    }
    out += c;
    i++;
  }
  return out;
}

function addDestructuredStatefileWriters(specList, callNames) {
  for (const rawPart of specList.split(",")) {
    const part = rawPart.trim();
    if (!part) continue;
    const m = part.match(/^([A-Za-z_$][\w$]*)(?:\s*:\s*([A-Za-z_$][\w$]*))?(?:\s*=.*)?$/);
    if (!m) continue;
    const [, imported, local] = m;
    if (imported === "saveState" || imported === "writeAtomic") {
      callNames.add(local || imported);
    }
  }
}

function isDirectCallAt(src, matchIndex, openParenIndex) {
  const before = src.slice(0, matchIndex).trimEnd();
  if (before.endsWith(".")) return false;
  if (/(?:\bfunction\s*\*?|\bclass)\s*$/.test(before)) return false;
  let depth = 0;
  let closeIdx = -1;
  for (let i = openParenIndex; i < src.length; i++) {
    const ch = src[i];
    if (ch === "(") depth++;
    else if (ch === ")") {
      depth--;
      if (depth === 0) {
        closeIdx = i;
        break;
      }
    }
  }
  if (closeIdx !== -1) {
    let j = closeIdx + 1;
    while (j < src.length && /\s/.test(src[j])) j++;
    if (src[j] === "{") return false;
  }
  return true;
}

function moduleCallsStatefileWriter(src) {
  const clean = stripJsForStatefileScan(src);
  const callNames = new Set();
  const nsNames = new Set();
  const promiseNames = new Set();

  const stripped = clean
    .replace(
      /\bimport\s+type\s+[^;\n]*from\s*["']\.\/statefile\.mjs["']\s*;?/g,
      " ",
    )
    .replace(
      /\bimport\s+(?:[A-Za-z_$][\w$]*\s*,\s*)?\{([^}]*)\}\s*from\s*["']\.\/statefile\.mjs["']\s*;?/g,
      (_, specList) => {
        for (const part of specList.split(",")) {
          const m = part.trim().match(/^([A-Za-z_$][\w$]*)(?:\s+as\s+([A-Za-z_$][\w$]*))?$/);
          if (!m) continue;
          const [, imported, local] = m;
          if (imported === "saveState" || imported === "writeAtomic") {
            callNames.add(local || imported);
          }
        }
        return " ";
      },
    )
    .replace(
      /\bimport\s*\*\s*as\s+([A-Za-z_$][\w$]*)\s+from\s*["']\.\/statefile\.mjs["']\s*;?/g,
      (_, ns) => {
        nsNames.add(ns);
        return " ";
      },
    )
    .replace(
      /\bimport\s+(?:[A-Za-z_$][\w$]*\s+from\s+)?["']\.\/statefile\.mjs["']\s*;?/g,
      " ",
    );

  if (/\bimport\s*\(\s*["']\.\/statefile\.mjs["']\s*\)/.test(stripped)) {
    if (/\(\s*await\s+import\s*\(\s*["']\.\/statefile\.mjs["']\s*\)\s*\)\s*(?:\?\.|\.)\s*(?:saveState|writeAtomic)\s*(?:\?\.)?\s*\(/.test(stripped)) {
      return true;
    }
    for (const m of stripped.matchAll(/\b(?:const|let|var)\s*\{([^}]*)\}\s*=\s*await\s+import\s*\(\s*["']\.\/statefile\.mjs["']\s*\)/g)) {
      addDestructuredStatefileWriters(m[1], callNames);
    }
    for (const m of stripped.matchAll(/\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*=\s*await\s+import\s*\(\s*["']\.\/statefile\.mjs["']\s*\)/g)) {
      nsNames.add(m[1]);
    }
    for (const m of stripped.matchAll(/\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*=\s*import\s*\(\s*["']\.\/statefile\.mjs["']\s*\)/g)) {
      promiseNames.add(m[1]);
    }
    for (const m of stripped.matchAll(/\bimport\s*\(\s*["']\.\/statefile\.mjs["']\s*\)\s*\.then\s*\(\s*(?:async\s*)?(?:function(?:\s+[A-Za-z_$][\w$]*)?)?\s*\(\s*\{([^}]*)\}\s*\)/g)) {
      addDestructuredStatefileWriters(m[1], callNames);
    }
    for (const m of stripped.matchAll(/\bimport\s*\(\s*["']\.\/statefile\.mjs["']\s*\)\s*\.then\s*\(\s*(?:async\s*)?(?:function(?:\s+[A-Za-z_$][\w$]*)?\s*\(\s*([A-Za-z_$][\w$]*)\s*\)|\(?\s*([A-Za-z_$][\w$]*)\s*\)?\s*=>)/g)) {
      nsNames.add(m[1] || m[2]);
    }
  }

  for (const p of promiseNames) {
    const pEsc = escapeRegExp(p);
    if (new RegExp(`\\(\\s*await\\s+${pEsc}\\s*\\)\\s*(?:\\?\\.|\\.)\\s*(?:saveState|writeAtomic)\\s*(?:\\?\\.)?\\s*\\(`).test(stripped)) {
      return true;
    }
    for (const m of stripped.matchAll(new RegExp(`\\b(?:const|let|var)\\s*\\{([^}]*)\\}\\s*=\\s*await\\s+${pEsc}\\b`, "g"))) {
      addDestructuredStatefileWriters(m[1], callNames);
    }
    for (const m of stripped.matchAll(new RegExp(`\\b(?:const|let|var)\\s+([A-Za-z_$][\\w$]*)\\s*=\\s*await\\s+${pEsc}\\b`, "g"))) {
      nsNames.add(m[1]);
    }
  }

  for (const ns of nsNames) {
    const nsEsc = escapeRegExp(ns);
    for (const m of stripped.matchAll(new RegExp(`\\b(?:const|let|var)\\s*\\{([^}]*)\\}\\s*=\\s*${nsEsc}\\b`, "g"))) {
      addDestructuredStatefileWriters(m[1], callNames);
    }
  }

  if (callNames.size === 0 && nsNames.size === 0) return false;

  if (callNames.size > 0) {
    const alt = [...callNames].map(escapeRegExp).join("|");
    const directPat = new RegExp(`\\b(?:${alt})\\s*(?:\\?\\.)?\\s*\\(`, "g");
    for (const m of stripped.matchAll(directPat)) {
      const openParen = m.index + m[0].lastIndexOf("(");
      if (isDirectCallAt(stripped, m.index, openParen)) return true;
    }
    const indirectCallPat = new RegExp(`(?<!\\.)\\b(?:${alt})\\s*(?:\\?\\.)?\\s*\\.\\s*(?:call|apply|bind)\\s*\\(`, "g");
    if (indirectCallPat.test(stripped)) return true;
  }

  if (nsNames.size > 0) {
    const nsAlt = [...nsNames].map(escapeRegExp).join("|");
    const nsPat = new RegExp(`(?<!\\.)\\b(?:${nsAlt})\\s*(?:\\?\\.|\\.)\\s*(?:saveState|writeAtomic)\\s*(?:\\?\\.)?\\s*\\(`, "g");
    if (nsPat.test(stripped)) return true;
  }
  return false;
}

function splitMarkdownTableRow(line) {
  const trimmed = line.trim();
  if (!trimmed.startsWith("|")) return null;
  const cells = [];
  let start = 1;
  for (let i = 1; i < trimmed.length; i++) {
    if (trimmed[i] === "|" && !isEscaped(trimmed, i)) {
      cells.push(trimmed.slice(start, i).trim());
      start = i + 1;
    }
  }
  const tail = trimmed.slice(start).trim();
  if (tail.length > 0) cells.push(tail);
  return cells;
}

function isTableSeparatorRow(cells) {
  return cells.length >= 3 && cells.every((c) => /^:?-{3,}:?$/.test(c.replace(/\s+/g, "")));
}

function stripParentheticalNotes(text) {
  let out = text;
  let prev;
  do {
    prev = out;
    out = out.replace(/[（(][^（）()]*[）)]/g, " ");
  } while (out !== prev);
  return out;
}

function parseStateWriterLedger(secLines) {
  const owners = new Set();
  let tableFound = false;
  let inTable = false;
  let currentDomain = "";
  let fenceChar = "", fenceLen = 0;

  for (let i = 0; i < secLines.length; i++) {
    const line = secLines[i];
    const fm = line.match(/^\s*(`{3,}|~{3,})/);
    if (fm) {
      const ch = fm[1][0], len = fm[1].length;
      if (!fenceChar) {
        if (ch !== "`" || !line.slice(fm[0].length).includes("`")) {
          fenceChar = ch; fenceLen = len;
          inTable = false;
          continue;
        }
      } else if (ch === fenceChar && len >= fenceLen && /^\s*(`{3,}|~{3,})\s*$/.test(line)) {
        fenceChar = ""; fenceLen = 0;
        continue;
      }
    }
    if (fenceChar) continue;

    const cells = splitMarkdownTableRow(line);
    if (!cells) {
      inTable = false;
      currentDomain = "";
      continue;
    }

    if (!inTable) {
      const nextLine = secLines[i + 1];
      const nextCells = typeof nextLine === "string" ? splitMarkdownTableRow(nextLine) : null;
      if (cells.length >= 3 && nextCells && isTableSeparatorRow(nextCells)) {
        tableFound = true;
        inTable = true;
        currentDomain = "";
        i++;
      }
      continue;
    }

    if (cells.length < 3 || isTableSeparatorRow(cells)) continue;

    const col1 = cells[0].replace(/[*_`]/g, "").trim();
    if (col1) currentDomain = col1;
    if (/无持久化状态模块/.test(currentDomain)) continue;

    const col3Clean = stripParentheticalNotes(cells[2]);
    for (const m of col3Clean.matchAll(/(?<![A-Za-z0-9._-])([A-Za-z0-9._-]+\.mjs)(?![A-Za-z0-9._-])/g)) {
      owners.add(m[1]);
    }
  }

  return { tableFound, owners };
}

const GATEWAY_DRIFT_RULES = [
  { re: /\b\d+\s*个?\s*(?:生产\s*ESM|ESM(?:\s*模块)?|生产\s*模块)|126\s*个?\s*模块/, desc: "硬编码模块总数（应指向 scripts/gw-layers.json）" },
  { re: /19\s*\/\s*42\s*\/\s*39\s*\/\s*22/, desc: "历史硬编码分层分布计数（应指向 scripts/gw-layers.json）" },
  { re: /^\|\s*`?(?:L[0-3]|workers|entrypoints)`?\s*\|\s*\d+\s*\|/, desc: "分层表硬编码模块数量单元格（应改为层级定义并指向 scripts/gw-layers.json）" },
];

/** RULES-GATEWAY.md 防漂移与 4.1 持久化写者台账防漏记门禁 */
export function checkGatewayDocsDrift(rootDir = DEFAULT_ROOT) {
  const absRoot = path.resolve(rootDir);
  const rulesRel = "RULES-GATEWAY.md";
  const rulesFull = path.join(absRoot, rulesRel);
  const errors = [];
  if (!fs.existsSync(rulesFull)) return { checked: 0, errors };

  const text = fs.readFileSync(rulesFull, "utf8");
  const lines = text.split(/\r?\n/);

  let fenceChar = "", fenceLen = 0;
  let sec41Idx = -1;
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const fm = line.match(/^\s*(`{3,}|~{3,})/);
    if (fm) {
      const ch = fm[1][0], len = fm[1].length;
      if (!fenceChar) {
        if (ch !== "`" || !line.slice(fm[0].length).includes("`")) { fenceChar = ch; fenceLen = len; continue; }
      } else if (ch === fenceChar && len >= fenceLen && /^\s*(`{3,}|~{3,})\s*$/.test(line)) {
        fenceChar = ""; fenceLen = 0; continue;
      }
    }
    if (fenceChar) continue;

    if (sec41Idx === -1 && /^###\s+4\.1(?:\s|$)/.test(line)) {
      sec41Idx = i;
    }

    for (const { re, desc } of GATEWAY_DRIFT_RULES) {
      const m = line.match(re);
      if (m) {
        errors.push({
          file: rulesRel,
          line: i + 1,
          kind: "docs-drift",
          target: m[0].trim(),
          message: `${rulesRel} 第 ${i + 1} 行存在${desc} (${m[0].trim()})`,
        });
      }
    }
  }

  const gwDir = path.join(absRoot, "gateway", "gw");
  if (fs.existsSync(gwDir) && fs.statSync(gwDir).isDirectory()) {
    if (sec41Idx === -1) {
      errors.push({
        file: rulesRel,
        line: 1,
        kind: "docs-ledger-missing-section",
        target: "### 4.1",
        message: `${rulesRel} 缺少 ### 4.1 持久化状态唯一写者台账小节，无法校验 gateway/gw/ 写盘模块`,
      });
    } else {
      let endIdx = lines.length;
      let secFenceChar = "", secFenceLen = 0;
      for (let i = sec41Idx + 1; i < lines.length; i++) {
        const line = lines[i];
        const fm = line.match(/^\s*(`{3,}|~{3,})/);
        if (fm) {
          const ch = fm[1][0], len = fm[1].length;
          if (!secFenceChar) {
            if (ch !== "`" || !line.slice(fm[0].length).includes("`")) { secFenceChar = ch; secFenceLen = len; continue; }
          } else if (ch === secFenceChar && len >= secFenceLen && /^\s*(`{3,}|~{3,})\s*$/.test(line)) {
            secFenceChar = ""; secFenceLen = 0; continue;
          }
        }
        if (!secFenceChar && /^#{1,3}\s+/.test(line)) {
          endIdx = i;
          break;
        }
      }
      const sec41Line = sec41Idx + 1;
      const { tableFound, owners } = parseStateWriterLedger(lines.slice(sec41Idx + 1, endIdx));
      if (!tableFound) {
        errors.push({
          file: rulesRel,
          line: sec41Line,
          kind: "docs-ledger-missing-section",
          target: "### 4.1",
          message: `${rulesRel} 第 ${sec41Line} 行 ### 4.1 小节未解析到有效的持久化状态唯一写者 Markdown 表格`,
        });
      } else {
        const gwFiles = fs.readdirSync(gwDir, { withFileTypes: true })
          .filter((e) => e.isFile() && e.name.endsWith(".mjs") && e.name !== "statefile.mjs")
          .map((e) => e.name)
          .sort();

        for (const fileName of gwFiles) {
          const src = fs.readFileSync(path.join(gwDir, fileName), "utf8");
          if (!moduleCallsStatefileWriter(src)) continue;
          if (!owners.has(fileName)) {
            errors.push({
              file: rulesRel,
              line: sec41Line,
              kind: "docs-ledger-missing",
              target: fileName,
              message: `gateway/gw/${fileName} 调用了 statefile.mjs 写盘接口，但未登记在 ${rulesRel} 4.1 持久化状态唯一写者台账中`,
            });
          }
        }
      }
    }
  }

  return { checked: 1, errors };
}

export function checkDocs(rootDir = DEFAULT_ROOT, opts = {}) {
  const absRoot = path.resolve(rootDir);
  const files = walkMarkdown(absRoot).sort((a, b) => a.rel.localeCompare(b.rel));
  const errors = [];
  let linksChecked = 0, refsChecked = 0;

  for (const { full, rel } of files) {
    const isHistorical = HISTORICAL_PREFIXES.some((p) => rel.startsWith(p));
    const lines = fs.readFileSync(full, "utf8").split(/\r?\n/);
    let fenceChar = "", fenceLen = 0;

    for (let idx = 0; idx < lines.length; idx++) {
      const line = lines[idx];
      const fm = line.match(/^\s*(`{3,}|~{3,})/);
      if (fm) {
        const ch = fm[1][0], len = fm[1].length;
        if (!fenceChar) {
          if (ch !== "`" || !line.slice(fm[0].length).includes("`")) { fenceChar = ch; fenceLen = len; continue; }
        } else if (ch === fenceChar && len >= fenceLen && /^\s*(`{3,}|~{3,})\s*$/.test(line)) {
          fenceChar = ""; fenceLen = 0; continue;
        }
      }
      if (fenceChar) continue;

      const { masked, prose, spans } = splitInlineCode(line);
      for (const rawTarget of extractLinkTargets(masked)) {
        const target = rawTarget.trim();
        if (!target || IGNORE_SCHEME_RE.test(target)) continue;
        const clean = target.split("#")[0].split("?")[0];
        if (!clean) continue;
        let decoded = clean;
        try { decoded = decodeURIComponent(clean); } catch {}
        const resolved = decoded.startsWith("/")
          ? path.resolve(absRoot, decoded.slice(1))
          : path.resolve(path.dirname(full), decoded);
        linksChecked++;
        if (!fs.existsSync(resolved)) {
          errors.push({ file: rel, line: idx + 1, kind: "broken-link", target, message: `目标路径不存在 (${toPosix(path.relative(absRoot, resolved))})` });
        }
      }

      if (!isHistorical && !NEGATION_RE.test(prose)) {
        for (const span of spans) {
          ACTIVE_REF_RE.lastIndex = 0;
          let m;
          while ((m = ACTIVE_REF_RE.exec(span)) !== null) {
            refsChecked++;
            if (!fs.existsSync(path.join(absRoot, m[1]))) {
              errors.push({ file: rel, line: idx + 1, kind: "missing-ref", target: m[1], message: `活跃文档引用的文件不存在 (${m[1]})` });
            }
          }
        }
      }
    }
  }
  const shouldCheckBrand = typeof opts.checkBrand === "boolean"
    ? opts.checkBrand
    : (absRoot === DEFAULT_ROOT || BRAND_AUTO_MARKERS.some((rel) => fs.existsSync(path.join(absRoot, rel))));
  let brandChecked = 0;
  if (shouldCheckBrand) {
    const brand = checkBrandReleaseIntegrity(absRoot);
    brandChecked = brand.checked;
    errors.push(...brand.errors);
  }
  const gatewayDrift = checkGatewayDocsDrift(absRoot);
  errors.push(...gatewayDrift.errors);
  return { filesChecked: files.length, linksChecked, refsChecked, brandChecked, errors };
}

function main() {
  const args = process.argv.slice(2);
  let rootDir = DEFAULT_ROOT;
  let checkBrand;
  for (let i = 0; i < args.length; i++) {
    if (args[i] === "--root" && args[i + 1]) rootDir = args[++i];
    else if (args[i] === "--check-brand") checkBrand = true;
    else if (args[i] === "--no-brand") checkBrand = false;
    else if (args[i] === "--help" || args[i] === "-h") { console.log("用法：node scripts/docs-link-check.mjs [--root <dir>] [--check-brand|--no-brand]"); process.exit(0); }
    else { console.error(`✗ 未知参数：${args[i]}`); process.exit(2); }
  }
  const res = checkDocs(rootDir, { checkBrand });
  if (res.errors.length > 0) {
    for (const e of res.errors) console.error(`✗ ${e.file}:${e.line} [${e.kind}] ${e.target} — ${e.message}`);
    console.error(`FAIL docs-link-check (${res.errors.length} error(s) in ${res.filesChecked} files)`);
    process.exit(1);
  }
  const brandNote = res.brandChecked ? `, ${res.brandChecked} brand files` : "";
  console.log(`PASS docs-link-check (${res.filesChecked} files, ${res.linksChecked} links, ${res.refsChecked} refs${brandNote})`);
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fs.realpathSync(fileURLToPath(import.meta.url))) main();
