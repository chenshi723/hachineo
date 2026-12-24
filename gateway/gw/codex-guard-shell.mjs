// ─────────────────────────────────────────────────────────────────────
//  codex-guard-shell.mjs —— Codex 守卫 Shell 词法、花括号、命令段与危险模式解析（L1）
// ─────────────────────────────────────────────────────────────────────
import path from "node:path";
import { createHeredocAndSearchHelpers } from "./codex-guard-heredoc.mjs";

const SEG_PREFIX_CMDS = new Set("!,time,command,builtin,exec,nohup,setsid,stdbuf,env,timeout,nice,ionice,chrt,taskset,xargs,busybox,toybox".split(","));
export const SEG_SHELL_CMDS = new Set("sh,bash,zsh,dash,ash,mksh,ksh,csh".split(","));
export const SAFE_INSPECT_CMDS = new Set("which,type,command,ls,stat,file,readlink,realpath,ldd,nm,readelf,llvm-readelf,objdump,llvm-objdump,pkg-config,echo,printf,test,[,cat,head,tail,sha256sum,sha1sum,md5sum,cksum,dirname,basename,grep,egrep,fgrep,rg,wc,diff,cmp,strings,od,hexdump,xxd,uname,id,date,true,false".split(","));
export const isDotDot = (s) => /(?:^|\/)\.\.(?:\/|$)/.test(s);
export const isRgPre = (base, args) => base === "rg" && Array.isArray(args) && args.some((a) => /(?:^|[\s\n"'`=(])--pre(?:-glob)?(?:=|$|[\s\n"'`)])/.test(a));
const PIPE_SHELL_HEADS = new Set("sh,bash,zsh,dash,ash,mksh,ksh,python,python3,node,perl,ruby".split(","));
const isWordSepCh = (c) => !c || c === " " || c === "\t" || c === "\n" || c === "\r" || c === ";" || c === "|" || c === "&" || c === "(" || c === ")";
const skipComment = (s, i) => { const nl = s.indexOf("\n", i + 1); return nl < 0 ? s.length - 1 : nl - 1; };
const ANSI_C_MAP = { a: "\x07", b: "\b", e: "\x1b", E: "\x1b", f: "\f", n: "\n", r: "\r", t: "\t", v: "\v", "'": "'", '"': '"', "\\": "\\", "?": "?" };
export function scanAnsiCEnd(s, start) {
  for (let i = start + 2; i < s.length; i++) {
    if (s[i] === "'") return i;
    if (s[i] === "\\" && i + 1 < s.length) i += (s[i + 1] === "c" && i + 2 < s.length) ? 2 : 1;
  }
  return -1;
}
function decodeAnsiC(s, start) {
  let text = "";
  for (let i = start + 2; i < s.length; i++) {
    if (s[i] === "'") return { text, end: i };
    if (s[i] === "\\" && i + 1 < s.length) {
      const nx = s[i + 1];
      if (nx in ANSI_C_MAP) { text += ANSI_C_MAP[nx]; i++; }
      else if (nx === "x") { const m = /^[0-9a-fA-F]{1,2}/.exec(s.slice(i + 2)); if (m) { text += String.fromCharCode(parseInt(m[0], 16)); i += 1 + m[0].length; } else { text += "\\x"; i++; } }
      else if (nx === "u" || nx === "U") { const m = (nx === "u" ? /^[0-9a-fA-F]{1,4}/ : /^[0-9a-fA-F]{1,8}/).exec(s.slice(i + 2)); const cp = m ? parseInt(m[0], 16) : -1; if (cp >= 0 && cp <= 0x10ffff) { text += String.fromCodePoint(cp); i += 1 + m[0].length; } else { text += "\\" + nx; i++; } }
      else if (nx >= "0" && nx <= "7") { const m = /^[0-7]{1,3}/.exec(s.slice(i + 1)); text += String.fromCharCode(parseInt(m[0], 8) & 0xff); i += m[0].length; }
      else if (nx === "c" && i + 2 < s.length) { text += String.fromCharCode(s.charCodeAt(i + 2) & 0x1f); i += 2; }
      else { text += "\\" + nx; i++; }
    } else text += s[i];
  }
  return null;
}
const PROC_SUB_PIPE_RE = /(?:^|[\s;|&(`])(?:[^\s;|&()`]*\/)?(?:sh|bash|zsh|dash|ash|mksh|ksh|python3?|node|perl|ruby|source|\.)\s+(?:<\s*)?<\(\s*(?:[^\s;|&()`]*\/)?(?:curl|wget)\b/i;

const GIT_DANGEROUS_CLI_CFG_RE = /^(?:core\.(?:pager|fsmonitor|sshCommand|hooksPath|editor|gitProxy|askPass)|diff\.external|alias\.[^=]+|pager\.[^=]+|gpg(?:\.[^=]*)?\.program|sequence\.editor|difftool(?:\.[^=]*)?\.cmd|mergetool(?:\.[^=]*)?\.cmd|credential(?:\.[^=]*)?\.helper|filter\.[^=]*\.(?:clean|smudge|process)|uploadpack\.packObjectsHook|include(?:If\.[^=]*)?\.path|protocol(?:\.[^=]*)?\.allow|http\.proxy|remote\.[^=]*\.(?:uploadpack|receivepack))=/i;
const GIT_GLOBAL_VAL_FLAGS = new Set(["-C", "-c", "--config-env", "--git-dir", "--work-tree", "--namespace", "--super-prefix", "--exec-path"]);
const GIT_CFG_READ_FLAGS = new Set(["--get", "--get-all", "--get-regexp", "--get-urlmatch", "--get-color", "--get-colorbool", "--list", "-l"]);
const GIT_CFG_WRITE_FLAGS = new Set(["--add", "--replace-all", "--unset", "--unset-all", "--rename-section", "--remove-section", "-e", "--edit"]);
const GIT_CFG_VAL_FLAGS = new Set(["-f", "--file", "--blob", "--type", "--default"]);

export const DANGEROUS_ENV_ASSIGN_RE = /^(?:GIT_SSH_COMMAND|GIT_CONFIG_PARAMETERS|GIT_CONFIG_KEY_\d+|GIT_CONFIG_VALUE_\d+|GIT_CONFIG_COUNT|GIT_EXEC_PATH|GIT_EXTERNAL_DIFF|GIT_TEMPLATE_DIR|LD_PRELOAD|BASH_ENV|ENV|NODE_OPTIONS)=/i;

// 对齐 pathguard.mjs SHARED_ROOT_RE / SHARED_TOP_SYS_RE / SYS_TOP_RE：仅拦根目录/系统目录/共享存储根及一级系统媒体目录与本/他应用根及 home/usr 整删
const CAT_DELETE_RE = /^(?:\/(?:$|\*|(?:system|system_ext|vendor|product|odm|oem|apex|etc|bin|sbin|usr|lib|lib64|dev|proc|sys|boot|root|mnt)(?:$|\/))|\/data(?:\/(?:data|user(?:_de)?(?:\/\d+)?))?(?:$|\/\*?$)|\/data\/(?:data|user(?:_de)?\/\d+)\/[^/]+(?:\/(?:files(?:\/(?:home|usr))?|hom|hm|homelink\d*|us|u|usrlink\d*))?(?:$|\/\*?$)|(?:~|\$\{?HOME\}?)(?:$|\/\*?$)|\/(?:sdcard|storage(?:\/(?:emulated(?:\/\d+)?|self(?:\/primary)?|[0-9a-f]{4}-[0-9a-f]{4}))?)(?:$|\/\*?$)|\/(?:sdcard|storage\/(?:emulated\/\d+|self\/primary|[0-9a-f]{4}-[0-9a-f]{4}))\/(?:android|dcim|pictures|download|downloads|documents|movies|music|podcasts|alarms|notifications|ringtones|audiobooks)(?:$|\/\*?$))/i;
const SHORT_ALIAS_TEXT_RE = /(\/data\/(?:user(?:_de)?\/\d+|data)\/[^/\s"'`;|&<>()]+)\/(?:(hom|hm|homelink\d*)|(us|u|usrlink\d*))(?=$|[\/\s"'`;|&<>()])/gi;
export const canonicalizeShortAliasesInText = (s) => (typeof s === "string" && s.includes("/data/") ? s.replace(SHORT_ALIAS_TEXT_RE, (_, pfx, hm) => `${pfx}/files/${hm ? "home" : "usr"}`) : String(s ?? ""));
const foldSinglePosixPath = (p) => {
  const s = canonicalizeShortAliasesInText(p);
  return (!s || !s.includes("..") ? s : (path.posix.normalize(s) || "/"));
};
const isCatastrophicDeleteTarget = (rawTarget) => {
  const s = foldSinglePosixPath(String(rawTarget ?? "").trim().replace(/\\/g, "/"));
  return Boolean(s && CAT_DELETE_RE.test(s.length > 1 ? s.replace(/\/+$/, "") : s));
};

/** 轻量 POSIX shell 词法切分（支持词首 # 注释与 ANSI-C $'...'，未闭合引号返回 null 触发 Fail-Closed） */
export function tokenizeShell(cmd) {
  const out = [];
  let cur = "", quote = null, atWord = true;
  for (let i = 0; i < cmd.length; i++) {
    const ch = cmd[i];
    if (ch === "\\" && quote !== "'" && i + 1 < cmd.length) {
      if (cmd[i + 1] === "\n" || (cmd[i + 1] === "\r" && cmd[i + 2] === "\n")) { i += cmd[i + 1] === "\r" ? 2 : 1; continue; }
      if (quote === '"' && !/["\\$`]/.test(cmd[i + 1])) { cur += "\\" + cmd[++i]; atWord = false; continue; }
      cur += cmd[++i]; atWord = false; continue;
    }
    if (quote) { if (ch === quote) quote = null; else cur += ch; continue; }
    if (ch === "#" && atWord) { i = skipComment(cmd, i); continue; }
    if (ch === "$" && cmd[i + 1] === "'") { const d = decodeAnsiC(cmd, i); if (!d) return null; cur += d.text; i = d.end; atWord = false; continue; }
    if (ch === "'" || ch === '"') { quote = ch; atWord = false; continue; }
    if (ch === " " || ch === "\t" || ch === "\n" || ch === "\r") { if (cur.length) { out.push(cur); cur = ""; } atWord = true; continue; }
    cur += ch; atWord = isWordSepCh(ch);
  }
  if (quote) return null;
  if (cur.length) out.push(cur);
  return out;
}

export function normShellPathToken(input) {
  const s = String(input ?? "");
  if (!s) return "";
  let out = "", quote = null, atWord = true;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (quote === "'") { if (ch === "'") quote = null; else out += ch; continue; }
    if (ch === quote) { quote = null; continue; }
    if (!quote && ch === "#" && atWord) { i = skipComment(s, i); continue; }
    if (!quote && ch === "$" && s[i + 1] === "'") { const d = decodeAnsiC(s, i); if (d) { out += d.text; i = d.end; atWord = false; continue; } }
    if (!quote && (ch === "'" || ch === '"')) { quote = ch; atWord = false; continue; }
    if (ch === "\\" && i + 1 < s.length) {
      if (s[i + 1] === "\n" || (s[i + 1] === "\r" && s[i + 2] === "\n")) { i += s[i + 1] === "\r" ? 2 : 1; continue; }
      if (!/[\x00-\x1F\x7F]/.test(s[i + 1])) { out += s[++i]; atWord = false; continue; }
    }
    out += ch; if (!quote) atWord = isWordSepCh(ch);
  }
  return out.replace(/\/{2,}/g, "/").replace(/\/(?:\.\/)+/g, "/").replace(/\/\.(?=$|[\s;|&<>()])/g, "/");
}

function foldTokenEmbeddedAbs(tok, depth = 0) {
  const nt = normShellPathToken(tok);
  if (!nt.includes("..")) return nt;
  if (nt.startsWith("/")) return foldSinglePosixPath(nt);
  const assignOrRedir = /^([^=<>:\s]*[=<>:]+)(\/.+)$/.exec(nt);
  if (assignOrRedir) return assignOrRedir[1] + foldSinglePosixPath(assignOrRedir[2]);
  const shortFlag = /^(-[A-Za-z0-9]+)((?:\/|\.)[^\s;|&<>()`]*)$/.exec(nt);
  if (shortFlag && shortFlag[2].includes("..")) return shortFlag[1] + foldSinglePosixPath(shortFlag[2]);
  if (depth < 4 && /\s/.test(nt)) {
    const sub = tokenizeShell(tok.trim()) || tokenizeShell(nt.trim());
    if (sub && sub.length > 1) return sub.map((s) => foldTokenEmbeddedAbs(s, depth + 1)).join(" ");
  }
  return nt.replace(/(?:^|[=<>:])(\/[^\s;|&<>()`]+)/g, (m, p) => m.slice(0, m.length - p.length) + foldSinglePosixPath(p))
    .replace(/(?:^|[\s=<>:])([^\s=<>:;|&()`]*\/\.\.(?:\/[^\s=<>:;|&()`]*)?)/g, (m, p) => m.slice(0, m.length - p.length) + foldSinglePosixPath(p));
}

export function foldShellDotDot(input) {
  const raw = String(input ?? ""), norm = normShellPathToken(raw);
  if (!norm || !norm.includes("..")) return norm;
  const views = [];
  if (norm.startsWith("/") && !/[;|&<>`\n\r]/.test(norm)) views.push(foldSinglePosixPath(norm));
  const toks = tokenizeShell(raw.trim());
  if (toks && toks.length) views.push(toks.map(foldTokenEmbeddedAbs).join(" "));
  else views.push(norm.replace(/\/[^\s"'`;|&<>()]+/g, (seg) => (seg.includes("..") ? foldSinglePosixPath(seg) : seg)));
  return [...new Set(views.filter(Boolean))].join("\n");
}

/** 严格 O(N) 线性查找最内层 bash 花括号展开（跳过 ${...} 与含空白/分隔符的块，杜绝 O(N²) 回溯） */
function findInnermostBrace(cur) {
  let open = -1;
  for (let i = 0; i < cur.length; i++) {
    const c = cur[i];
    if (c === "{") { open = (i > 0 && cur[i - 1] === "$") ? -1 : i; continue; }
    if (open < 0) continue;
    if (/[\s;|&<>()`]/.test(c)) { open = -1; continue; }
    if (c === "}") {
      const body = cur.slice(open + 1, i);
      if (body.includes(",") || /^-?(?:\d+\.\.-?\d+|[A-Za-z]\.\.[A-Za-z])(?:\.\.-?\d+)?$/.test(body)) return { idx: open, len: i - open + 1, body };
      open = -1;
    }
  }
  return null;
}

function expandBraceBody(body, maxAlts) {
  if (body.includes(",")) { const u = [...new Set(body.split(","))]; return u.length > maxAlts ? { alts: u.slice(0, maxAlts), truncated: true } : { alts: u, truncated: false }; }
  const intM = /^(-?\d+)\.\.(-?\d+)(?:\.\.(-?\d+))?$/.exec(body), chM = !intM ? /^([A-Za-z])\.\.([A-Za-z])(?:\.\.(-?\d+))?$/.exec(body) : null, m = intM || chM;
  if (!m) return { alts: [body], truncated: true };
  const a = intM ? Number(m[1]) : m[1].charCodeAt(0), b = intM ? Number(m[2]) : m[2].charCodeAt(0), step = Math.max(1, Math.abs(m[3] ? Number(m[3]) : 1));
  if (!Number.isSafeInteger(a) || !Number.isSafeInteger(b) || !Number.isSafeInteger(step)) return { alts: [], truncated: true };
  const count = Math.floor(Math.abs(b - a) / step) + 1, dir = a <= b ? 1 : -1, lim = Math.min(count, maxAlts), alts = [];
  const pad = intM && ((m[1].startsWith("0") && m[1].length > 1) || (m[2].startsWith("0") && m[2].length > 1)) ? Math.max(m[1].length, m[2].length) : 0;
  for (let i = 0; i < lim; i++) { const v = a + dir * i * step; alts.push(intM ? (pad && v >= 0 ? String(v).padStart(pad, "0") : String(v)) : String.fromCharCode(v)); }
  return { alts, truncated: count > maxAlts };
}

/** 线性有界 bash 花括号/序列展开，超限时返回 truncated:true 触发 Fail-Closed */
export function expandBraceVariants(tok, maxVariants = 32) {
  const s = String(tok ?? "");
  if (!s.includes("{") || (!s.includes(",") && !s.includes(".."))) return { variants: [s], truncated: false };
  const results = [], seen = new Set([s]), queue = [s], maxSteps = Math.max(64, maxVariants * 4);
  let steps = 0, truncated = false;
  while (queue.length) {
    if (results.length >= maxVariants || steps++ >= maxSteps) { truncated = true; break; }
    const cur = queue.shift(), match = findInnermostBrace(cur);
    if (!match) { results.push(cur); continue; }
    const { alts, truncated: bodyTrunc } = expandBraceBody(match.body, maxVariants);
    if (bodyTrunc) truncated = true;
    const pre = cur.slice(0, match.idx), suf = cur.slice(match.idx + match.len);
    for (const alt of alts) {
      const next = pre + alt + suf;
      if (seen.has(next)) continue;
      if (queue.length + results.length >= maxVariants) { truncated = true; break; }
      seen.add(next); queue.push(next);
    }
  }
  return { variants: results.length ? results : [s], truncated: truncated || queue.length > 0 };
}

export function expandShellBraceView(text, maxVariants = 32) {
  const s = String(text ?? "");
  if (!s.includes("{") || (!s.includes(",") && !s.includes(".."))) return { text: "", truncated: false };
  let changed = false, truncated = false;
  const parts = [];
  for (const tok of s.split(/\s+/)) {
    if (!tok) continue;
    const res = expandBraceVariants(tok, maxVariants);
    if (res.truncated) truncated = true;
    if (res.variants.length > 1 || res.variants[0] !== tok) { changed = true; parts.push(...res.variants); } else parts.push(tok);
  }
  return { text: changed ? parts.join(" ") : "", truncated };
}

/** 统一解析 sh/bash -c 选项簇（覆盖 -c -- / -c -l / -c -e / -co pipefail / --norc -c -- 等）并返回首个脚本操作数下标 */
export function findShellCommandOperand(toks, startIdx = 0) {
  if (!Array.isArray(toks)) return -1;
  let k = startIdx, hasC = false;
  while (k < toks.length) {
    const t = normShellPathToken(toks[k]);
    if (t === "--" || t === "-") { k++; break; }
    if (t === "-o" || t === "+o" || t === "-O" || t === "+O" || t === "--rcfile" || t === "--init-file") { k += 2; continue; }
    if (/^[+-][A-Za-z0-9]+$/.test(t)) {
      if (t[0] === "-" && t.includes("c")) hasC = true;
      k += (/[oO]$/.test(t) && k + 1 < toks.length) ? 2 : 1;
      continue;
    }
    if (t.startsWith("--")) { k++; continue; }
    break;
  }
  return hasC && k < toks.length ? k : -1;
}

function scanBalancedSubshell(s, start, closeCh) {
  let depth = 1, q = null, atWord = true;
  for (let i = start; i < s.length; i++) {
    const c = s[i];
    if (q) { if (c === "\\" && q === '"' && i + 1 < s.length) i++; else if (c === q) q = null; continue; }
    if (c === "#" && atWord) { i = skipComment(s, i); continue; }
    if (c === "\\" && i + 1 < s.length) { i++; atWord = false; continue; }
    if (c === "$" && s[i + 1] === "'") { const end = scanAnsiCEnd(s, i); if (end < 0) break; i = end; atWord = false; continue; }
    if (c === "'" || c === '"') { q = c; atWord = false; continue; }
    if (closeCh === ")" && c === "(") { depth++; atWord = true; continue; }
    if (c === closeCh && --depth === 0) return { inner: s.slice(start, i), end: i };
    atWord = isWordSepCh(c);
  }
  return { inner: s.slice(start), end: s.length - 1 };
}

/** 带连接符（&& / || / | / ; / & / \n / ( / )）的 Shell 命令段切分器 */
export function splitShellSegmentsWithOps(src) {
  const segs = [], subshells = [];
  let curSeg = [], cur = "", q = null, prevOp = "";
  const flushTok = () => { if (cur.length) { curSeg.push(cur); cur = ""; } };
  const flushSeg = (nextOp) => { flushTok(); if (curSeg.length) { segs.push({ rawToks: curSeg, prevOp, nextOp }); curSeg = []; } prevOp = nextOp; };
  const grabSub = (i, c) => {
    const sub = scanBalancedSubshell(src, i + (c === "`" ? 1 : 2), c === "`" ? "`" : ")");
    subshells.push(sub.inner); cur += src.slice(i, sub.end + 1); return sub.end;
  };
  for (let i = 0; i < src.length; i++) {
    const c = src[i];
    if (q === "'") { if (c === "'") q = null; cur += c; continue; }
    if (q === '"') {
      if (c === "\\" && i + 1 < src.length) { cur += c + src[++i]; continue; }
      if ((c === "$" && src[i + 1] === "(") || c === "`") { i = grabSub(i, c); continue; }
      if (c === '"') q = null; cur += c; continue;
    }
    if (c === "#" && !cur.length) { i = skipComment(src, i); continue; }
    if (c === "\\" && i + 1 < src.length) {
      if (src[i + 1] === "\n" || (src[i + 1] === "\r" && src[i + 2] === "\n")) { i += src[i + 1] === "\r" ? 2 : 1; continue; }
      cur += c + src[++i]; continue;
    }
    if (c === "$" && src[i + 1] === "'") {
      const end = scanAnsiCEnd(src, i);
      if (end < 0) { cur += src.slice(i); break; }
      cur += src.slice(i, end + 1); i = end; continue;
    }
    if (c === "'" || c === '"') { q = c; cur += c; continue; }
    if (((c === "$" || c === "<" || c === ">") && src[i + 1] === "(") || c === "`") { i = grabSub(i, c); continue; }
    if (c === ";" || c === "\n" || c === "\r" || c === "(" || c === ")") { flushSeg(c); continue; }
    if (c === "|") { if (cur.endsWith(">")) cur += c; else if (src[i + 1] === "|") { i++; flushSeg("||"); } else flushSeg("|"); continue; }
    if (c === "&") { if (cur.endsWith(">") || src[i + 1] === ">") cur += c; else if (src[i + 1] === "&") { i++; flushSeg("&&"); } else flushSeg("&"); continue; }
    if (c === " " || c === "\t") { flushTok(); continue; }
    cur += c;
  }
  flushSeg("");
  return { segs, subshells };
}

export function advanceSegmentHead(toks) {
  let hi = 0;
  while (hi < toks.length) {
    const t = toks[hi];
    if (/^\d*(?:>\||&?>>?|<>|<<-?|<<<|<)$/.test(t)) { hi += 2; continue; }
    if (/^[A-Za-z_][A-Za-z0-9_]*=/.test(t) || /^\d*(?:>\||&?>>?|<>|<)./.test(t)) { hi++; continue; }
    const b = path.posix.basename(t).toLowerCase();
    if (!SEG_PREFIX_CMDS.has(b)) break;
    hi++;
    if (!/^(?:!|builtin|nohup|setsid|busybox|toybox)$/.test(b)) {
      while (hi < toks.length && (toks[hi].startsWith("-") || /^[A-Za-z_][A-Za-z0-9_]*=/.test(toks[hi]) || (b === "timeout" && /^\d/.test(toks[hi])) || (b === "nice" && /^-?\d+$/.test(toks[hi])))) {
        if ((/^-(?:u|C|S|s|k|n|a|I)$/.test(toks[hi]) || (b === "env" && /^-[A-Za-z]*S$/.test(toks[hi])) || toks[hi] === "--split-string") && hi + 1 < toks.length) hi++;
        hi++;
      }
    }
  }
  return hi;
}

export function collectShellSegments(input) {
  const out = [], queue = [{ src: String(input ?? ""), depth: 0 }];
  while (queue.length && out.length < 256) {
    const { src, depth } = queue.shift();
    if (!src) continue;
    if (depth > 6) { out.push({ rawToks: ["__DEPTH_OVERFLOW__"], toks: ["__DEPTH_OVERFLOW__"], hi: 0, headBase: "__depth_overflow__", args: [], wrapperPayloadIdx: -1, prevOp: "", nextOp: "" }); continue; }
    const { segs, subshells } = splitShellSegmentsWithOps(src);
    for (const sub of subshells) if (sub && queue.length < 256) queue.push({ src: sub, depth: depth + 1 });
    for (const { rawToks, prevOp, nextOp } of segs) {
      const toks = rawToks.map(normShellPathToken), hi = advanceSegmentHead(toks);
      let inEnv = false;
      for (let k = 0; k < hi; k++) {
        const pt = toks[k];
        if (path.posix.basename(pt).toLowerCase() === "env") { inEnv = true; continue; }
        if (inEnv && (/^-[A-Za-z]*S$/.test(pt) || pt === "--split-string") && k + 1 < hi) queue.push({ src: toks[++k], depth: depth + 1 });
        else if (inEnv && (/^-[A-Za-z]*S.+/.test(pt) || pt.startsWith("--split-string="))) queue.push({ src: pt.startsWith("--") ? pt.slice(15) : pt.replace(/^-[A-Za-z]*S/, ""), depth: depth + 1 });
      }
      const head = toks[hi] || "", headBase = head ? path.posix.basename(head).toLowerCase() : "", args = toks.slice(hi + 1);
      let wrapperPayloadIdx = -1;
      if (SEG_SHELL_CMDS.has(headBase)) { const pIdx = findShellCommandOperand(toks, hi + 1); if (pIdx >= 0) { wrapperPayloadIdx = pIdx; queue.push({ src: toks[pIdx], depth: depth + 1 }); } }
      else if (headBase === "eval" && args.length) queue.push({ src: args.join(" "), depth: depth + 1 });
      else if (headBase === "find") { for (let k = 0; k < args.length; k++) if (/^-(?:exec|execdir|ok|okdir)$/.test(args[k])) { const end = args.findIndex((x, j) => j > k && (x === ";" || x === "+")), sub = args.slice(k + 1, end < 0 ? args.length : end); if (sub.length) queue.push({ src: sub.join(" "), depth: depth + 1 }); } }
      else if (headBase === "git") { for (let k = 0; k < args.length; k++) { const cfg = args[k] === "-c" ? args[k + 1] : (args[k].startsWith("-c") && args[k].length > 2 ? args[k].slice(2) : ""), bm = cfg && /^[^=]+=\s*!(.+)$/.exec(cfg); if (bm) queue.push({ src: bm[1], depth: depth + 1 }); } }
      out.push({ rawToks, toks, hi, headBase, args, wrapperPayloadIdx, prevOp, nextOp });
    }
  }
  return out;
}

export function extractFindRoots(args) {
  const roots = [];
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === "-H" || a === "-L" || a === "-P" || /^-O\d+$/.test(a)) continue;
    if (a === "-D" && i + 1 < args.length) { i++; continue; }
    if (a.startsWith("-") || a === "(" || a === "!" || a === ",") break;
    roots.push(a);
  }
  return roots;
}

function targetHitsCatastrophic(t) {
  const { variants, truncated } = expandBraceVariants(t, 32);
  if (variants.some(isCatastrophicDeleteTarget)) return true;
  if (!truncated) return false;
  const m = findInnermostBrace(t);
  return Boolean(m && m.body.includes(",") && m.body.split(",").some((alt) => isCatastrophicDeleteTarget(t.slice(0, m.idx) + alt + t.slice(m.idx + m.len))));
}

const DD_DENY_DST_RE = /^\/(?:dev\/(?!null$|zero$|stdout$|stderr$)|system\/|vendor\/|proc\/|sys\/|etc\/)/i;
const ddHitsDenyDst = (d) => expandBraceVariants(String(d || ""), 32).variants.some((v) => { const s = canonicalizeShortAliasesInText(v.trim().replace(/\\/g, "/")); return DD_DENY_DST_RE.test(s.startsWith("/") ? path.posix.normalize(s) : s); });

/** 命令头语义硬拒检：精准拦截 su/sudo/run-as/mkfs/dd of=系统设备/chmod 777/rm -rf 灾难根/find 灾难根 -delete */
export function hasHardDenyCommand(raw) {
  for (const { headBase, args, rawToks, toks, wrapperPayloadIdx } of collectShellSegments(raw)) {
    if (!headBase) continue;
    if (headBase === "__depth_overflow__") return true;
    if (/^(?:su|sudo|run-as|mkfs(?:\.[a-z0-9]+)?|setprop|reboot|mount|umount)$/.test(headBase)) return true;
    if ((headBase === "pm" && args[0] === "uninstall") || (headBase === "am" && args[0] === "force-stop")) return true;
    if (headBase === "chmod" && args.some((a) => /^0?777$/.test(a))) return true;
    if (headBase === "dd") {
      const dsts = args.filter((a) => /^of=/i.test(a)).map((a) => a.slice(3));
      for (let i = 0; i < toks.length; i++) if (i !== wrapperPayloadIdx) {
        const r = rawToks[i], rm = /^(?:\d*|&)?(?:>>?\|?|<>)(.+)$/.exec(r) || /(?:^|[^0-9&])(?:\d*|&)?(?:>>?\|?|<>)\s*([^\s;|&]+)$/.exec(r);
        if (rm) dsts.push(normShellPathToken(rm[1])); else if (/^(?:\d*|&)?(?:>>?\|?|<>)$/.test(r) && i + 1 < toks.length) dsts.push(toks[i + 1]);
      }
      if (dsts.some(ddHitsDenyDst)) return true;
    }
    if (headBase === "rm") {
      let hasFlag = false, stopOpts = false; const targets = [];
      for (const a of args) { if (!stopOpts && a === "--") stopOpts = true; else if (!stopOpts && a.startsWith("-")) { if (/^-[A-Za-z]*[rf]/i.test(a) || a === "--recursive" || a === "--force") hasFlag = true; } else targets.push(a); }
      if (hasFlag && targets.some(targetHitsCatastrophic)) return true;
    }
    if (headBase === "find" && extractFindRoots(args).some(targetHitsCatastrophic)) {
      if (args.includes("-delete")) return true;
      for (let k = 0; k < args.length; k++) if (/^-(?:exec|execdir|ok|okdir)$/.test(args[k])) {
        const eh = path.posix.basename(args[k + 1] || "").toLowerCase(), end = args.findIndex((x, j) => j > k && (x === ";" || x === "+"));
        if (/^(?:rm|unlink|shred|rmdir)$/.test(eh) || (SEG_SHELL_CMDS.has(eh) && /\b(?:rm|unlink|shred|rmdir)\b/.test(args.slice(k + 1, end < 0 ? args.length : end).join(" ")))) return true;
      }
    }
  }
  return false;
}

function isMutatingGitConfig(subArgs) {
  let hasReadFlag = false, stopOpts = false;
  const pos = [];
  for (let i = 0; i < subArgs.length; i++) {
    const a = subArgs[i];
    if (!stopOpts && a === "--") { stopOpts = true; continue; }
    if (!stopOpts && a.startsWith("-")) {
      if (GIT_CFG_WRITE_FLAGS.has(a)) return true;
      if (GIT_CFG_READ_FLAGS.has(a)) hasReadFlag = true;
      else if (GIT_CFG_VAL_FLAGS.has(a)) i++;
      continue;
    }
    pos.push(a);
  }
  return pos[0] === "set" || pos[0] === "unset" || (!(pos[0] === "list" || pos[0] === "get" || hasReadFlag) && pos.length >= 2);
}

export function parseGitCliInfo(args) {
  const cfgArgs = [];
  let sub = "", subIdx = -1, hasExecPath = false, hasGlobalOverride = false, hasOutput = false;
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (!sub) {
      if ((a === "-c" || a === "--config-env") && i + 1 < args.length) { cfgArgs.push(args[++i]); hasGlobalOverride = true; continue; }
      if ((a.startsWith("-c") && a.length > 2 && !a.startsWith("--")) || a.startsWith("--config-env=")) { cfgArgs.push(a.startsWith("--") ? a.slice(13) : a.slice(2)); hasGlobalOverride = true; continue; }
      if (a === "--exec-path" || a.startsWith("--exec-path=")) { hasExecPath = true; hasGlobalOverride = true; if (a === "--exec-path") i++; continue; }
      if (GIT_GLOBAL_VAL_FLAGS.has(a)) { hasGlobalOverride = true; i++; continue; }
      if (/^--(?:git-dir|work-tree|namespace|super-prefix)=/.test(a) || (a.startsWith("-C") && a.length > 2 && !a.startsWith("--"))) { hasGlobalOverride = true; continue; }
      if (!a.startsWith("-")) { sub = a; subIdx = i; }
      continue;
    }
    if (a === "--output" || a.startsWith("--output=") || a === "--ext-diff") hasOutput = true;
  }
  const mutatingCfg = sub === "config" && isMutatingGitConfig(args.slice(subIdx + 1));
  const dangerousCfg = hasExecPath || mutatingCfg || cfgArgs.some((c) => GIT_DANGEROUS_CLI_CFG_RE.test(c) || /^[^=]+=\s*!/.test(c));
  return { sub, hasGlobalOverride, hasOutput, dangerousCfg, isWrapper: cfgArgs.length > 0 || hasExecPath || mutatingCfg };
}

function hasUnquotedBrace(rawTok) {
  const s = String(rawTok ?? "");
  let q = null, sawOpen = false;
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (q === "'") { if (c === "'") q = null; continue; }
    if (q === '"') { if (c === "\\" && i + 1 < s.length) i++; else if (c === '"') q = null; continue; }
    if (c === "\\" && i + 1 < s.length) { i++; continue; }
    if (c === "$" && s[i + 1] === "'") { const end = scanAnsiCEnd(s, i); if (end < 0) break; i = end; continue; }
    if (c === "'" || c === '"') { q = c; continue; }
    if (c === "{" && (i === 0 || s[i - 1] !== "$")) sawOpen = true;
    else if (c === "}" && sawOpen) return true;
  }
  return false;
}

/** 扫描全部 Shell 命令段（含 bash -c / && / ; / subshell）：拦截嵌套 git -c / 写 git config、危险环境变量注入与花括号展开截断 */
export function inspectShellSegmentsRisk(raw) {
  let dangerousGit = false, dangerousEnv = false, braceTruncated = false, braceRiskTruncated = false;
  for (const seg of collectShellSegments(raw)) {
    if (seg.headBase === "git" && parseGitCliInfo(seg.args).dangerousCfg) dangerousGit = true;
    const isAssignCmd = /^(?:export|declare|typeset|local|readonly)$/.test(seg.headBase);
    for (let i = 0; i < seg.toks.length; i++) {
      if (i === seg.wrapperPayloadIdx) continue;
      if ((i < seg.hi || isAssignCmd) && DANGEROUS_ENV_ASSIGN_RE.test(seg.toks[i])) dangerousEnv = true;
      if ((!braceTruncated || !braceRiskTruncated) && hasUnquotedBrace(seg.rawToks[i]) && expandBraceVariants(seg.toks[i], 32).truncated) {
        braceTruncated = true;
        const t = seg.toks[i];
        const pureNumRange = /^[^,{}]*\{-?\d+\.\.-?\d+(?:\.\.-?\d+)?\}[^,{}]*$/.test(t) && !/(?:^|\/)(?:\.|\.\.)$|~|\/data\/(?:user|data)/i.test(t);
        if (!pureNumRange) braceRiskTruncated = true;
      }
    }
  }
  return { dangerousGit, dangerousEnv, braceTruncated, braceRiskTruncated };
}

/** 全管道 curl/wget -> shell/解释器 与进程替换 sh <(curl ...) 硬拒检测（无 160 字符截断、支持路径与 env 前缀） */
export function hasPipeToShell(raw, normRaw = "", braceRaw = "") {
  const views = [raw, normRaw, braceRaw].filter(Boolean);
  if (views.some((v) => PROC_SUB_PIPE_RE.test(v))) return true;
  const NET_HEADS = new Set(["curl", "wget"]);
  const segHeadIn = (seg, set) => set.has(seg.headBase) || ((seg.toks[seg.hi] || "").includes("{") && expandBraceVariants(seg.toks[seg.hi], 32).variants.some((v) => set.has(path.posix.basename(v).toLowerCase())));
  return views.some((text) => {
    let sawNetPipe = false;
    for (const seg of collectShellSegments(text)) {
      if (seg.prevOp !== "|") sawNetPipe = false;
      if (sawNetPipe && segHeadIn(seg, PIPE_SHELL_HEADS)) return true;
      sawNetPipe = seg.nextOp === "|" && (sawNetPipe || segHeadIn(seg, NET_HEADS));
    }
    return false;
  });
}

export const isTokenRedirTarget = (toks, i) => /^\d*(?:>\||&?>>?|<>)/.test(toks[i]) || (i > 0 && /^\d*(?:>\||&?>>?|<>)$/.test(toks[i - 1]));

/** 校验 /system/bin/<exe> 仅作为命令头调用或只读检查出现，绝非写入/删除目标 */
export function isSystemBinSafeInCommand(raw, binPath) {
  let saw = false;
  for (const seg of collectShellSegments(raw)) {
    for (let i = 0; i < seg.toks.length; i++) {
      if (i === seg.wrapperPayloadIdx || !seg.toks[i].includes(binPath)) continue;
      saw = true;
      if (isTokenRedirTarget(seg.toks, i) || !((i === seg.hi || (SAFE_INSPECT_CMDS.has(seg.headBase) && !isRgPre(seg.headBase, seg.args))) && seg.toks[i] === binPath)) return false;
    }
  }
  return saw;
}

/** 从单个 Shell 令牌或内联代码片段中提取全部潜在路径片段（内联代码优先保留带空格路径且跳过孤立 "/"） */
export function extractTokenPathParts(tok, { stripXmlClose = false, isInlineCodeTok = false } = {}) {
  const out = [], raw = String(tok ?? "");
  if (!raw) return out;
  const pushFlags = (v) => {
    if (!v) return; out.push(v);
    const m = /^-[A-Za-z0-9]+/.exec(v);
    if (m && m[0].length < v.length) out.push(v.slice(m[0].length));
    if (m && v.length > 2) for (let k = 2, lim = Math.min(v.length - 1, 256); k <= lim && /[A-Za-z0-9]/.test(v[k - 1]); k++) {
      const suf = v.slice(k);
      if (suf && (suf.includes("/") || suf.includes("..") || suf.startsWith(".") || suf.startsWith("~") || suf.length <= 255)) out.push(suf);
    }
  };
  const push = (v) => {
    if (!v) return;
    pushFlags(v);
    const n = normShellPathToken(v);
    if (n && n !== v) pushFlags(n);
    const src = n || v;
    if (src.includes("{") && (src.includes(",") || src.includes(".."))) {
      for (const b of expandBraceVariants(src, 32).variants) if (b !== v && b !== n) pushFlags(b);
    }
  };
  const splitSrc = stripXmlClose ? raw.replace(/<\/[A-Za-z_][A-Za-z0-9_.:-]*>/g, " ") : raw;
  if (isInlineCodeTok) {
    for (const seg of splitSrc.split(/["'`\n\r=>:,;|&<()[\]{}]+/)) {
      const t = seg.trim();
      if (!t) continue;
      if (/^(?:\/[^\s]|~\/|\.\.?\/)/.test(t) && !/\s\//.test(t)) push(t);
      else for (const item of t.split(/\s+/)) if (item && item !== "/") push(item);
    }
    return [...new Set(out)];
  }
  push(raw);
  const eqIdx = splitSrc.indexOf("=");
  if (eqIdx >= 0 && eqIdx + 1 < splitSrc.length) push(splitSrc.slice(eqIdx + 1));
  if (splitSrc.includes(">") || splitSrc.includes("<")) {
    for (const seg of splitSrc.split(/\d*(?:>\||&?>>?|<>|<)/)) {
      const t = seg.trim();
      if (!t) continue;
      if (/[|;&()`\n\r]/.test(t)) { const w = t.split(/[\s|;&()`\n\r]+/)[0]; if (w) push(w); }
      else push(t);
    }
  }
  if (/^https?:\/\/[^\s><;|&()`]+$/i.test(raw.trim())) return [...new Set(out)];
  for (const seg of splitSrc.split(/[\n\r=>:,;|&<()`]+/)) { const t = seg.trim(); if (t) push(t); }
  return [...new Set(out)];
}

function markShellScriptIndices(list, leadingShell = false) {
  const idxs = new Set();
  if (leadingShell) { const p0 = findShellCommandOperand(list, 0); if (p0 >= 0) idxs.add(p0); }
  for (let i = 0; i < list.length; i++) {
    const b = path.posix.basename(normShellPathToken(list[i])).toLowerCase();
    if (SEG_SHELL_CMDS.has(b)) { const p = findShellCommandOperand(list, i + 1); if (p >= 0) idxs.add(p); }
  }
  return idxs;
}

/** 展开包装器与嵌套 Shell 脚本载荷的待检令牌队列 */
export function expandWrapperScanTokens(tokens, isWrapper, isAuthorizedTok) {
  const topScripts = isWrapper ? markShellScriptIndices(tokens, true) : new Set();
  const out = [], queue = tokens.map((tok, i) => ({ tok, depth: 0, isScript: topScripts.has(i) }));
  while (queue.length && out.length < 256) {
    const { tok, depth, isScript } = queue.shift();
    if (typeof tok !== "string" || !tok) continue;
    const subToks = isScript && depth < 4 && /\s/.test(tok) ? tokenizeShell(tok) : null;
    if (Array.isArray(subToks) && subToks.length > 1) {
      const subScripts = markShellScriptIndices(subToks, false);
      for (let i = 0; i < subToks.length; i++) if (subToks[i] && queue.length + out.length < 256) queue.push({ tok: subToks[i], depth: depth + 1, isScript: subScripts.has(i) });
      continue;
    }
    out.push(tok);
    if (!isWrapper || depth >= 4 || isAuthorizedTok(tok)) continue;
    const payloads = /\s/.test(tok) ? [tok] : [];
    const eqIdx = tok.indexOf("=");
    if (eqIdx > 0 && eqIdx + 1 < tok.length) {
      const rhs = tok.slice(eqIdx + 1).replace(/^!/, "").trim();
      if (rhs && (/\s/.test(rhs) || rhs !== tok.slice(eqIdx + 1))) payloads.push(rhs);
    }
    for (const p of payloads) {
      const sub = tokenizeShell(p), parts = Array.isArray(sub) && sub.length > 1 ? sub : p.split(/\s+/).filter(Boolean);
      const subScripts = markShellScriptIndices(parts, false);
      for (let i = 0; i < parts.length; i++) if (parts[i] && parts[i] !== tok && queue.length + out.length < 256) queue.push({ tok: parts[i], depth: depth + 1, isScript: subScripts.has(i) });
    }
  }
  return out;
}

/** 剥离 Codex 最外层单层 Shell 壳（仅接受裸 bash/sh/zsh + -c/-lc + 单脚本参数，严防双引号反斜杠或外层展开绕过） */
export function unwrapSingleShellEnvelope(raw, argv = null) {
  const trimmed = typeof raw === "string" ? raw.trim() : "";
  if (!trimmed || !/^(?:bash|sh|zsh)\s+-(?:l)?c\s+/.test(trimmed)) return null;
  if (Array.isArray(argv) && argv.length === 3 && (argv[1] === "-c" || argv[1] === "-lc") && typeof argv[2] === "string" && /(?:^|\/)(?:bash|sh|zsh)$/.test(String(argv[0] || ""))) return argv[2].trim() ? argv[2] : null;
  const { segs, subshells } = splitShellSegmentsWithOps(trimmed);
  if (segs.length !== 1 || subshells.length > 0) return null;
  let q = "";
  for (let i = 0; i < trimmed.length; i++) {
    const ch = trimmed[i];
    if (q === "'") { if (ch === "'") q = ""; continue; }
    if (q === '"') { if (ch === "\\" && i + 1 < trimmed.length) i++; else if (ch === "$" || ch === "`") return null; else if (ch === '"') q = ""; continue; }
    if (ch === "\\" && i + 1 < trimmed.length) { i++; continue; }
    if (ch === "'" || ch === '"') { q = ch; continue; }
    if (/[|&;<>`$\n\r()]/.test(ch)) return null;
  }
  if (q) return null;
  const tokens = tokenizeShell(trimmed);
  if (!tokens || tokens.length !== 3 || !/^(?:bash|sh|zsh)$/.test(tokens[0]) || (tokens[1] !== "-c" && tokens[1] !== "-lc")) return null;
  return tokens[2] && tokens[2].trim() ? tokens[2] : null;
}

export const {
  stripSafeHeredocBodies, extractHeredocBodies, stripQuotedHeredocBodiesForParsing,
  findReadOnlySearchPatternIndices, findSafeGitMessageIndices, stripReadOnlySearchPatterns, stripBenignReadOnlyArgs,
} = createHeredocAndSearchHelpers({
  SEG_SHELL_CMDS, PIPE_SHELL_HEADS, DANGEROUS_ENV_ASSIGN_RE, isRgPre, tokenizeShell, normShellPathToken,
  findShellCommandOperand, splitShellSegmentsWithOps, advanceSegmentHead, collectShellSegments, parseGitCliInfo,
});
