// ─────────────────────────────────────────────────────────────────────
//  codex-guard-heredoc.mjs —— Codex 守卫 Heredoc 脱敏/提取与只读检索模式剥离（L1）
// ─────────────────────────────────────────────────────────────────────
import path from "node:path";

const SAFE_HEREDOC_SINK_CMDS = new Set("cat,tee,grep,rg,wc,sort,uniq,head,tail,diff,tr,cut,base64,sha256sum,md5sum".split(","));
const SAFE_HEREDOC_CO_CMDS = new Set([...SAFE_HEREDOC_SINK_CMDS, ..."cd,mkdir,ls,stat,file,pwd,echo,printf,true,test,[,realpath,readlink,dirname,basename,touch,date".split(",")]);
const UNQUOTED_HEREDOC_SECRET_VAR_RE = /\$\{?(?:OPENAI_API_KEY|ANTHROPIC_API_KEY|GEMINI_API_KEY|CCAPP_GW_TOKEN|CCAPP_TOKEN_FILE|CCAPP_KEY_FILE|CCAPP_PRIV_SESS|GITHUB_TOKEN|GH_TOKEN|HISTFILE|AWS_[A-Z0-9_]+|[A-Z0-9_]*(?:SECRET|TOKEN|API_KEY|PASSWORD|PASSWD|CREDENTIAL)[A-Z0-9_]*)\b/i;
const SAFE_DELIM_CH_RE = /^[A-Za-z0-9_.-]$/;
const SAFE_WRAPPER_OPS = new Set(["", "&&", "||", ";", "\n", "\r"]);
const INTERP_HEREDOC_CMDS = new Set("python,python3,node,deno,bun,perl,ruby,php,lua,awk,gawk,mawk,sqlite3".split(","));
const HEREDOC_OP_RE = /(?:^|[^<])<<(?:[^<]|$)/;

const RO_SEARCH_CMDS = new Set(["rg", "grep", "egrep", "fgrep"]);
const GREP_SHORT_VAL = new Set("A,B,C,m,d,D".split(","));
const GREP_SHORT_BOOL = new Set("i,v,w,x,c,l,L,n,H,h,o,q,s,E,F,G,P,r,R,a,I,Z,z,b,T".split(","));
const GREP_LONG_VAL = new Set([
  "--after-context", "--before-context", "--context", "--max-count",
  "--devices", "--directories", "--label", "--binary-files",
  "--exclude", "--exclude-dir", "--include",
]);
const GREP_LONG_BOOL = new Set([
  "--extended-regexp", "--fixed-strings", "--basic-regexp", "--perl-regexp",
  "--ignore-case", "--no-ignore-case", "--invert-match", "--word-regexp", "--line-regexp",
  "--count", "--files-without-match", "--files-with-matches", "--line-number",
  "--with-filename", "--no-filename", "--only-matching", "--quiet", "--silent", "--no-messages",
  "--recursive", "--dereference-recursive", "--text", "--null", "--null-data",
  "--byte-offset", "--initial-tab", "--line-buffered", "--no-group-separator",
  "--color", "--colour",
]);
const GREP_LONG_OPT_EQ = new Set(["--color", "--colour"]);
const RG_SHORT_VAL = new Set("A,B,C,m,d,g,t,T,j,M,E,r".split(","));
const RG_SHORT_BOOL = new Set("i,s,S,v,w,x,c,l,n,N,H,I,o,q,F,P,U,a,b,p,z,0,h,V".split(","));
const RG_LONG_VAL = new Set([
  "--after-context", "--before-context", "--context", "--max-count", "--max-depth",
  "--glob", "--iglob", "--type", "--type-not", "--threads", "--max-columns",
  "--encoding", "--engine", "--replace", "--color", "--colors",
  "--context-separator", "--field-context-separator", "--field-match-separator",
  "--sort", "--sortr", "--path-separator", "--max-filesize",
]);
const RG_LONG_BOOL = new Set([
  "--ignore-case", "--case-sensitive", "--smart-case", "--invert-match",
  "--word-regexp", "--line-regexp", "--count", "--count-matches",
  "--files-with-matches", "--files-without-match", "--line-number", "--no-line-number",
  "--with-filename", "--no-filename", "--only-matching", "--quiet",
  "--fixed-strings", "--pcre2", "--multiline", "--multiline-dotall",
  "--text", "--null", "--null-data", "--byte-offset", "--pretty",
  "--heading", "--no-heading", "--column", "--no-column", "--vimgrep", "--json", "--stats",
  "--glob-case-insensitive", "--no-messages", "--no-config", "--trim", "--passthru",
  "--include-zero", "--max-columns-preview", "--crlf", "--mmap", "--no-mmap",
  "--one-file-system", "--stop-on-nonmatch", "--auto-hybrid-regex", "--search-zip",
]);
const RG_COLOR_VALS = new Set(["never", "auto", "always", "ansi"]);
const RG_DENY_LONG_RE = /^--(?:files|file|ignore-file|pre|pre-glob|hidden|no-ignore(?:-[a-z-]+)?|unrestricted|type-list|follow)(?:=|$)/;

function unquotePureShellLiteral(rawTok) {
  if (!rawTok) return null;
  let out = "", i = 0;
  while (i < rawTok.length) {
    const c = rawTok[i];
    if (c === "'") { const end = rawTok.indexOf("'", i + 1); if (end < 0) return null; out += rawTok.slice(i + 1, end); i = end + 1; }
    else if (c === '"') {
      let j = i + 1;
      while (j < rawTok.length && rawTok[j] !== '"') {
        const ch = rawTok[j];
        if (ch === "$" || ch === "`") return null;
        if (ch === "\\") {
          if (j + 1 >= rawTok.length) return null;
          const nx = rawTok[j + 1];
          if (nx === "\n" || (nx === "\r" && rawTok[j + 2] === "\n")) { j += nx === "\r" ? 3 : 2; continue; }
          out += (nx === '"' || nx === "\\" || nx === "$" || nx === "`") ? nx : `\\${nx}`;
          j += 2; continue;
        }
        out += ch; j++;
      }
      if (j >= rawTok.length) return null;
      i = j + 1;
    } else if (c === "\\" && rawTok[i + 1] === "'") { out += "'"; i += 2; }
    else return null;
  }
  return out;
}

function scanHeredocsOnLine(line, nextHasHeredoc = false) {
  const ops = [];
  let q = null, atWord = true, lastSig = "", hasUnsafeExpr = false, trailingBackslash = false;
  for (let i = 0; i < line.length; i++) {
    const c = line[i];
    if (q === "'") { if (c === "'") q = null; lastSig = c; continue; }
    if (q === '"') {
      if (c === "\\" && i + 1 < line.length) { i++; lastSig = "x"; continue; }
      if ((c === "$" && line[i + 1] === "(") || c === "`") { hasUnsafeExpr = true; lastSig = c; continue; }
      if (c === '"') q = null; lastSig = c; continue;
    }
    if (c === "\\") { if (i + 1 >= line.length) { trailingBackslash = true; break; } i++; atWord = false; lastSig = "x"; continue; }
    if (c === "#" && atWord) break;
    if (c === "(" || c === ")" || c === "`" || (c === "$" && (line[i + 1] === "'" || line[i + 1] === '"'))) { hasUnsafeExpr = true; atWord = false; lastSig = c; continue; }
    if (c === "'" || c === '"') { q = c; atWord = false; lastSig = c; continue; }
    if (c === " " || c === "\t") { atWord = true; continue; }
    if (c === "<" && line[i + 1] === "<") {
      if (line[i + 2] === "<") { i += 2; atWord = false; lastSig = "<"; continue; }
      const stripTabs = line[i + 2] === "-";
      let k = i + (stripTabs ? 3 : 2), delim = "", quoted = false, dq = null;
      while (k < line.length && (line[k] === " " || line[k] === "\t")) k++;
      for (; k < line.length; k++) {
        const ch = line[k];
        if (dq === "'") { if (ch === "'") dq = null; else if (SAFE_DELIM_CH_RE.test(ch)) delim += ch; else return { unsafe: true }; continue; }
        if (dq === '"') { if (ch === '"') dq = null; else if (ch !== "\\" && SAFE_DELIM_CH_RE.test(ch)) delim += ch; else return { unsafe: true }; continue; }
        if (ch === "'" || ch === '"') { dq = ch; quoted = true; continue; }
        if (ch === "\\") { if (k + 1 >= line.length || !SAFE_DELIM_CH_RE.test(line[k + 1])) return { unsafe: true }; quoted = true; delim += line[++k]; continue; }
        if (ch === " " || ch === "\t" || ch === ";" || ch === "|" || ch === "&" || ch === "<" || ch === ">") break;
        if (!SAFE_DELIM_CH_RE.test(ch)) return { unsafe: true };
        delim += ch;
      }
      if (dq !== null || !delim) return { unsafe: true };
      ops.push({ delim, quoted, stripTabs }); i = k - 1; atWord = false; lastSig = "x"; continue;
    }
    atWord = c === ";" || c === "|" || c === "&"; lastSig = c;
  }
  if (q !== null) return { unsafe: true };
  if (ops.length > 0 && (hasUnsafeExpr || trailingBackslash || lastSig === "|" || lastSig === "&")) return { unsafe: true };
  if (trailingBackslash && nextHasHeredoc) return { unsafe: true };
  return { unsafe: false, ops };
}

function hasUnquotedRedirChar(rawTok) {
  let q = null;
  for (let i = 0; i < rawTok.length; i++) {
    const c = rawTok[i];
    if (q === "'") { if (c === "'") q = null; continue; }
    if (q === '"') { if (c === "\\" && i + 1 < rawTok.length) i++; else if (c === '"') q = null; continue; }
    if (c === "\\" && i + 1 < rawTok.length) { i++; continue; }
    if (c === "'" || c === '"') { q = c; continue; }
    if (c === ">" || c === "<") return true;
  }
  return false;
}

export function createHeredocAndSearchHelpers(deps) {
  const {
    SEG_SHELL_CMDS, PIPE_SHELL_HEADS, DANGEROUS_ENV_ASSIGN_RE, isRgPre,
    tokenizeShell, normShellPathToken, findShellCommandOperand,
    splitShellSegmentsWithOps, advanceSegmentHead, collectShellSegments, parseGitCliInfo,
  } = deps;

  function isSafeHeredocSeg(toks, rawToks, hi, allowHeredoc) {
    for (let k = 0; k < hi; k++) {
      const t = toks[k];
      if (/^\d*(?:>\||&?>>?|<>|<<-?|<<<|<)$/.test(t)) { k++; continue; }
      if (!/^\d*(?:>\||&?>>?|<>|<)/.test(t) && !(/^[A-Za-z_][A-Za-z0-9_]*=/.test(t) && !DANGEROUS_ENV_ASSIGN_RE.test(t))) return false;
    }
    const rawHead = toks[hi] || "";
    if (!rawHead) return toks.length > 0 && toks.every((t) => /^[A-Za-z_][A-Za-z0-9_]*=/.test(t) && !DANGEROUS_ENV_ASSIGN_RE.test(t)) && !rawToks.some((t) => t.includes("<<"));
    if (/[/$`{]/.test(rawHead)) return false;
    const hb = path.posix.basename(rawHead).toLowerCase(), args = toks.slice(hi + 1);
    if (isRgPre(hb, args) || (rawToks.some((t) => t.includes("<<")) && (!allowHeredoc || !SAFE_HEREDOC_SINK_CMDS.has(hb)))) return false;
    return SAFE_HEREDOC_CO_CMDS.has(hb) || (hb === "git" && !parseGitCliInfo(args).isWrapper && !parseGitCliInfo(args).dangerousCfg);
  }

  /** 仅对纯非执行数据接收命令的安全 Heredoc 正文脱敏（解释器/未引号命令替换/未闭合一律 Fail-Closed） */
  function stripSafeHeredocBodies(raw, depth = 0) {
    if (typeof raw !== "string" || !raw.includes("<<")) return String(raw ?? "");
    if (depth < 3) {
      const { segs, subshells } = splitShellSegmentsWithOps(raw);
      if (segs.length && !subshells.length && segs.every((s) => SAFE_WRAPPER_OPS.has(s.prevOp) && SAFE_WRAPPER_OPS.has(s.nextOp))) {
        const rebuiltSegs = [];
        let maskedAny = false, okAll = true;
        for (const s of segs) {
          const normToks = s.rawToks.map(normShellPathToken), hi = advanceSegmentHead(normToks);
          const hb = normToks[hi] ? path.posix.basename(normToks[hi]).toLowerCase() : "";
          const pIdx = SEG_SHELL_CMDS.has(hb) ? findShellCommandOperand(normToks, hi + 1) : -1;
          if (pIdx >= 0 && s.rawToks[pIdx].includes("<<")) {
            const lit = normToks.slice(0, hi).some((t) => DANGEROUS_ENV_ASSIGN_RE.test(t)) ? null : unquotePureShellLiteral(s.rawToks[pIdx]);
            const masked = lit !== null ? stripSafeHeredocBodies(lit, depth + 1) : null;
            if (masked === null || masked === lit) { okAll = false; break; }
            const rebuilt = s.rawToks.slice();
            rebuilt[pIdx] = `'${masked.replace(/'/g, "'\\''")}'`;
            rebuiltSegs.push({ txt: rebuilt.join(" "), nextOp: s.nextOp }); maskedAny = true;
          } else if (segs.length > 1 && isSafeHeredocSeg(normToks, s.rawToks, hi, false)) {
            rebuiltSegs.push({ txt: s.rawToks.join(" "), nextOp: s.nextOp });
          } else { okAll = false; break; }
        }
        if (okAll && maskedAny) return rebuiltSegs.map((x) => x.txt + (x.nextOp ? (x.nextOp === "\n" || x.nextOp === "\r" ? "\n" : ` ${x.nextOp} `) : "")).join("");
      }
    }
    const lines = raw.split(/\r?\n/), kept = [];
    if (lines.length < 2) return raw;
    let sawMasked = false;
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i], scan = scanHeredocsOnLine(line, i + 1 < lines.length && lines[i + 1].includes("<<"));
      if (scan.unsafe) return raw;
      kept.push(line);
      for (const op of scan.ops) {
        let endIdx = -1;
        for (let j = i + 1; j < lines.length; j++) if ((op.stripTabs ? lines[j].replace(/^\t+/, "") : lines[j]) === op.delim) { endIdx = j; break; }
        if (endIdx < 0) return raw;
        const body = lines.slice(i + 1, endIdx).join("\n");
        if (!op.quoted && (/\\\r?\n/.test(body) || body.includes("$(") || body.includes("`") || body.includes("${!") || UNQUOTED_HEREDOC_SECRET_VAR_RE.test(body))) return raw;
        i = endIdx; sawMasked = true;
      }
    }
    if (!sawMasked) return raw;
    const keptNoComments = kept.filter((l) => !/^\s*#/.test(l)).join("\n");
    if (tokenizeShell(keptNoComments) === null) return raw;
    const segs = collectShellSegments(keptNoComments);
    return segs.length && segs.every((s) => isSafeHeredocSeg(s.toks, s.rawToks, s.hi, true)) ? kept.join("\n") : raw;
  }

  function unwrapShellWrapperLines(raw, depth, fn) {
    if (depth >= 3) return null;
    const { segs, subshells } = splitShellSegmentsWithOps(raw);
    if (!segs.length || subshells.length || !segs.every((s) => SAFE_WRAPPER_OPS.has(s.prevOp) && SAFE_WRAPPER_OPS.has(s.nextOp))) return null;
    const rebuiltSegs = [];
    let changedAny = false;
    for (const s of segs) {
      const normToks = s.rawToks.map(normShellPathToken), hi = advanceSegmentHead(normToks);
      const hb = normToks[hi] ? path.posix.basename(normToks[hi]).toLowerCase() : "";
      const pIdx = SEG_SHELL_CMDS.has(hb) ? findShellCommandOperand(normToks, hi + 1) : -1;
      if (pIdx >= 0 && s.rawToks[pIdx].includes("<<")) {
        if (normToks.slice(0, hi).some((t) => DANGEROUS_ENV_ASSIGN_RE.test(t))) return null;
        const lit = unquotePureShellLiteral(s.rawToks[pIdx]);
        if (lit === null) return null;
        const nextLit = fn(lit, depth + 1);
        if (nextLit === null || nextLit === lit) return null;
        const rebuilt = s.rawToks.slice();
        rebuilt[pIdx] = `'${nextLit.replace(/'/g, "'\\''")}'`;
        rebuiltSegs.push({ txt: rebuilt.join(" "), nextOp: s.nextOp });
        changedAny = true;
      } else if (!s.rawToks.some((t) => HEREDOC_OP_RE.test(t))) {
        rebuiltSegs.push({ txt: s.rawToks.join(" "), nextOp: s.nextOp });
      } else {
        return null;
      }
    }
    if (!changedAny) return null;
    return rebuiltSegs.map((x) => x.txt + (x.nextOp ? (x.nextOp === "\n" || x.nextOp === "\r" ? "\n" : ` ${x.nextOp} `) : "")).join("");
  }

  /** 提取已闭合 Heredoc 的正文拼接（混编 bash -c 包装与顶层 Heredoc 全部收集，绝不早退漏检） */
  function extractHeredocBodies(raw, depth = 0) {
    if (typeof raw !== "string" || !raw.includes("<<")) return "";
    const allBodies = [];
    let residual = raw;
    if (depth < 3) {
      const { segs, subshells } = splitShellSegmentsWithOps(raw);
      if (segs.length && !subshells.length) {
        for (const s of segs) {
          const normToks = s.rawToks.map(normShellPathToken), hi = advanceSegmentHead(normToks);
          const hb = normToks[hi] ? path.posix.basename(normToks[hi]).toLowerCase() : "";
          const pIdx = SEG_SHELL_CMDS.has(hb) ? findShellCommandOperand(normToks, hi + 1) : -1;
          if (pIdx >= 0 && s.rawToks[pIdx].includes("<<")) {
            const rawTok = s.rawToks[pIdx];
            const lit = unquotePureShellLiteral(rawTok);
            if (lit !== null) {
              const sub = extractHeredocBodies(lit, depth + 1);
              if (sub) allBodies.push(sub);
              const at = residual.indexOf(rawTok);
              if (at >= 0) residual = residual.slice(0, at) + "''" + residual.slice(at + rawTok.length);
            }
          }
        }
      }
    }
    const lines = residual.split(/\r?\n/);
    if (lines.length >= 2) {
      for (let i = 0; i < lines.length; i++) {
        const scan = scanHeredocsOnLine(lines[i], i + 1 < lines.length && lines[i + 1].includes("<<"));
        if (scan.unsafe) {
          if (i > 0 && depth < 3) {
            const tail = extractHeredocBodies(lines.slice(i).join("\n"), depth + 1);
            if (tail) allBodies.push(tail);
          }
          break;
        }
        for (const op of scan.ops) {
          let endIdx = -1;
          for (let j = i + 1; j < lines.length; j++) if ((op.stripTabs ? lines[j].replace(/^\t+/, "") : lines[j]) === op.delim) { endIdx = j; break; }
          if (endIdx < 0) return allBodies.join("\n");
          allBodies.push(lines.slice(i + 1, endIdx).join("\n"));
          i = endIdx;
        }
      }
    }
    return allBodies.join("\n");
  }

  /** 仅用于 Shell 词法/路径令牌解析阶段剥离带引号的直接解释器 Heredoc 正文（绝不绕过写敏感/cc-guard/凭据检测） */
  function stripQuotedHeredocBodiesForParsing(raw, depth = 0) {
    if (typeof raw !== "string" || !raw.includes("<<")) return String(raw ?? "");
    const wrapped = unwrapShellWrapperLines(raw, depth, stripQuotedHeredocBodiesForParsing);
    if (wrapped !== null) return wrapped;
    const lines = raw.split(/\r?\n/), kept = [];
    if (lines.length < 2) return raw;
    let sawStripped = false;
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i], scan = scanHeredocsOnLine(line, i + 1 < lines.length && lines[i + 1].includes("<<"));
      if (scan.unsafe) return raw;
      kept.push(line);
      for (const op of scan.ops) {
        let endIdx = -1;
        for (let j = i + 1; j < lines.length; j++) if ((op.stripTabs ? lines[j].replace(/^\t+/, "") : lines[j]) === op.delim) { endIdx = j; break; }
        if (endIdx < 0) return raw;
        if (!op.quoted) {
          const body = lines.slice(i + 1, endIdx).join("\n");
          if (/\\\r?\n/.test(body) || body.includes("$(") || body.includes("`") || body.includes("${!") || UNQUOTED_HEREDOC_SECRET_VAR_RE.test(body)) return raw;
        }
        i = endIdx; sawStripped = true;
      }
    }
    if (!sawStripped) return raw;
    const keptNoComments = kept.filter((l) => !/^\s*#/.test(l)).join("\n");
    if (tokenizeShell(keptNoComments) === null) return raw;
    const segs = collectShellSegments(keptNoComments);
    if (!segs.length) return raw;
    let inHerePipe = false;
    for (const s of segs) {
      if (s.prevOp !== "|") inHerePipe = false;
      const hb = s.headBase;
      if (!hb) {
        if (s.toks.length > 0 && s.toks.every((t) => /^[A-Za-z_][A-Za-z0-9_]*=/.test(t) && !DANGEROUS_ENV_ASSIGN_RE.test(t)) && !s.rawToks.some((t) => HEREDOC_OP_RE.test(t))) continue;
        return raw;
      }
      if (SEG_SHELL_CMDS.has(hb) || hb === "eval" || hb === "source" || hb === ".") return raw;
      if (s.toks.slice(0, s.hi).some((t) => DANGEROUS_ENV_ASSIGN_RE.test(t) || /^(?:xargs|parallel|eval)$/.test(path.posix.basename(t).toLowerCase()))) return raw;
      const segHasHere = s.rawToks.some((t) => HEREDOC_OP_RE.test(t));
      if (segHasHere) {
        if (!INTERP_HEREDOC_CMDS.has(hb) && !SAFE_HEREDOC_SINK_CMDS.has(hb)) return raw;
        inHerePipe = s.nextOp === "|";
      } else if (inHerePipe) {
        if (PIPE_SHELL_HEADS.has(hb) || hb === "xargs" || hb === "parallel") return raw;
        if (s.nextOp !== "|") inHerePipe = false;
      }
    }
    return kept.join("\n");
  }

  const harmlessRedirTokenLen = (rawToks, normToks, idx) => {
    const nt = normToks[idx] || "";
    if (/^\d*>&(?:[12]|-)$/.test(nt) || /^(?:\d*|&)>>?\/dev\/(?:null|zero|stdout|stderr)$/.test(nt)) return 1;
    if (/^(?:\d*|&)>>?$/.test(nt) && idx + 1 < normToks.length && /^\/dev\/(?:null|zero|stdout|stderr)$/.test(normToks[idx + 1] || "")) return 2;
    return 0;
  };
  const collectHarmlessRedirSkips = (rawToks, normToks) => {
    const skip = new Set();
    for (let i = 0; i < rawToks.length; i++) {
      if (splitShellSegmentsWithOps(rawToks[i]).subshells.length > 0) return null;
      if (hasUnquotedRedirChar(rawToks[i])) {
        const len = harmlessRedirTokenLen(rawToks, normToks, i);
        if (!len) return null;
        skip.add(i);
        if (len === 2) { skip.add(i + 1); i++; }
      }
    }
    return skip;
  };

  /** 识别干净只读 rg/grep/egrep/fgrep 段中纯检索模式参数下标（严格拆分 grep 与 rg 旗标白名单，仅跳过无害 2>/dev/null 等重定向，任何未知旗标/文件重定向一律 Fail-Closed） */
  function findReadOnlySearchPatternIndices(rawToks, normToks, hi) {
    const empty = new Set();
    if (!Array.isArray(rawToks) || !Array.isArray(normToks) || hi < 0 || hi >= normToks.length) return empty;
    const hb = normToks[hi] ? path.posix.basename(normToks[hi]).toLowerCase() : "";
    if (!RO_SEARCH_CMDS.has(hb)) return empty;
    const skipIdxs = collectHarmlessRedirSkips(rawToks, normToks);
    if (!skipIdxs) return empty;
    const args = normToks.filter((_, i) => i > hi && !skipIdxs.has(i));
    if (isRgPre(hb, args)) return empty;
    const isRg = hb === "rg";
    const shortVal = isRg ? RG_SHORT_VAL : GREP_SHORT_VAL;
    const shortBool = isRg ? RG_SHORT_BOOL : GREP_SHORT_BOOL;
    const longVal = isRg ? RG_LONG_VAL : GREP_LONG_VAL;
    const longBool = isRg ? RG_LONG_BOOL : GREP_LONG_BOOL;
    const explicitPatIdxs = new Set();
    const posIdxs = [];
    let stop = false;
    for (let i = hi + 1; i < normToks.length; i++) {
      if (skipIdxs.has(i)) continue;
      const a = normToks[i];
      if (!stop && a === "--") { stop = true; continue; }
      if (stop || !a.startsWith("-") || a === "-") { posIdxs.push(i); continue; }
      if (a.startsWith("--")) {
        if (isRg && RG_DENY_LONG_RE.test(a)) return empty;
        const eqIdx = a.indexOf("="), flagName = eqIdx >= 0 ? a.slice(0, eqIdx) : a, hasEq = eqIdx >= 0;
        if (flagName === "--regexp") {
          if (hasEq) { explicitPatIdxs.add(i); continue; }
          if (i + 1 >= normToks.length || skipIdxs.has(i + 1)) return empty;
          explicitPatIdxs.add(++i); continue;
        }
        if (longVal.has(flagName)) {
          if (hasEq) {
            if (isRg && flagName === "--color" && !RG_COLOR_VALS.has(a.slice(eqIdx + 1).toLowerCase())) return empty;
            continue;
          }
          if (i + 1 >= normToks.length || skipIdxs.has(i + 1)) return empty;
          if (isRg && flagName === "--color" && !RG_COLOR_VALS.has(normToks[i + 1].toLowerCase())) return empty;
          i++; continue;
        }
        if (longBool.has(flagName)) {
          if (hasEq && (isRg || !GREP_LONG_OPT_EQ.has(flagName))) return empty;
          continue;
        }
        return empty;
      }
      const flags = a.slice(1);
      for (let j = 0; j < flags.length; j++) {
        const f = flags[j];
        if (f === "e") {
          if (j + 1 < flags.length) explicitPatIdxs.add(i);
          else { if (i + 1 >= normToks.length || skipIdxs.has(i + 1)) return empty; explicitPatIdxs.add(++i); }
          break;
        }
        if (shortVal.has(f)) {
          if (j + 1 >= flags.length) { if (i + 1 >= normToks.length || skipIdxs.has(i + 1)) return empty; i++; }
          break;
        }
        if (!shortBool.has(f)) return empty;
      }
    }
    if (explicitPatIdxs.size) return explicitPatIdxs;
    return posIdxs.length ? new Set([posIdxs[0]]) : empty;
  }

  const SAFE_GIT_MSG_BOOL_FLAGS = new Set([
    "-a", "--all", "-s", "--signoff", "-n", "--no-verify", "--amend",
    "--allow-empty", "--allow-empty-message", "--no-edit", "--no-gpg-sign",
    "-v", "--verbose", "-q", "--quiet", "-f", "--force", "--include-untracked",
    "--staged", "--patch", "-p", "--no-ff", "--ff-only", "--squash", "--no-commit", "--annotate",
  ]);

  /** 识别安全 git 子命令（commit/tag/merge/revert/notes/stash）中的纯静态 -m/--message 消息参数下标（严格白名单标志，仅跳过无害重定向，遇未知/值参数 fail-closed） */
  function findSafeGitMessageIndices(rawToks, normToks, hi) {
    const empty = new Set();
    if (!Array.isArray(rawToks) || !Array.isArray(normToks) || hi < 0 || hi >= normToks.length) return empty;
    const hb = normToks[hi] ? path.posix.basename(normToks[hi]).toLowerCase() : "";
    if (hb !== "git") return empty;
    const skipIdxs = collectHarmlessRedirSkips(rawToks, normToks);
    if (!skipIdxs) return empty;
    const gi = parseGitCliInfo(normToks.filter((_, i) => i > hi && !skipIdxs.has(i)));
    if (gi.isWrapper || gi.dangerousCfg || gi.hasOutput || !/^(?:commit|tag|merge|revert|notes|stash)$/.test(gi.sub)) return empty;
    const msgIdxs = new Set();
    let seenSub = false;
    for (let i = hi + 1; i < normToks.length; i++) {
      if (skipIdxs.has(i)) continue;
      const a = normToks[i], rt = rawToks[i];
      if (!seenSub) {
        if (a === gi.sub) { seenSub = true; continue; }
        if (a === "-C") { if (i + 1 >= normToks.length || skipIdxs.has(i + 1)) return empty; i++; continue; }
        if (/^--(?:no-pager|paginate|literal-pathspecs|no-replace-objects)$/.test(a)) continue;
        return empty;
      }
      if (a === "--") break;
      if (a === "-m" || a === "--message" || (gi.sub === "commit" && /^-[asnvqf]+m$/.test(a))) {
        if (i + 1 >= normToks.length || skipIdxs.has(i + 1)) return empty;
        const nv = rawToks[++i];
        if (unquotePureShellLiteral(nv) !== null || (!nv.includes("$") && !nv.includes("`"))) msgIdxs.add(i);
        continue;
      }
      if ((a.startsWith("--message=") || (!a.startsWith("--") && a.startsWith("-m") && a.length > 2)) && !rt.includes("$") && !rt.includes("`")) {
        msgIdxs.add(i);
        continue;
      }
      if (a.startsWith("-") && a !== "-") {
        if (SAFE_GIT_MSG_BOOL_FLAGS.has(a) || (!a.startsWith("--") && /^-[asnvqfp]+$/.test(a))) continue;
        return empty;
      }
    }
    return msgIdxs;
  }

  /** 仅剥离只读 rg/grep/egrep/fgrep 的模式参数（保留全部文件路径与 Heredoc 正文，递归解包纯字面量 bash -lc，遇子壳返回原文） */
  function stripReadOnlySearchPatterns(raw, depth = 0, { stripQuotedEcho = false } = {}) {
    if (typeof raw !== "string" || !raw.trim()) return String(raw ?? "");
    if (raw.includes("<<") && /[\r\n]/.test(raw)) {
      const lines = raw.split(/\r?\n/), chunks = [];
      let outerBuf = [], sawHere = false, unsafe = false;
      const flushOuter = () => { if (outerBuf.length) { chunks.push({ raw: false, text: outerBuf.join("\n") }); outerBuf = []; } };
      for (let i = 0; i < lines.length; i++) {
        const line = lines[i], scan = scanHeredocsOnLine(line, i + 1 < lines.length && lines[i + 1].includes("<<"));
        if (scan.unsafe) { unsafe = true; outerBuf.push(...lines.slice(i)); break; }
        outerBuf.push(line);
        if (!scan.ops.length) continue;
        flushOuter();
        let cur = i;
        for (const op of scan.ops) {
          let endIdx = -1;
          for (let j = cur + 1; j < lines.length; j++) if ((op.stripTabs ? lines[j].replace(/^\t+/, "") : lines[j]) === op.delim) { endIdx = j; break; }
          if (endIdx < 0) { unsafe = true; break; }
          chunks.push({ raw: true, text: lines.slice(cur + 1, endIdx + 1).join("\n") });
          cur = endIdx; sawHere = true;
        }
        if (unsafe) { chunks.push({ raw: true, text: lines.slice(cur + 1).join("\n") }); break; }
        i = cur;
      }
      flushOuter();
      if (sawHere) {
        let anyChanged = false;
        const rebuilt = chunks.map((c) => {
          if (c.raw) return c.text;
          const next = stripReadOnlySearchPatterns(c.text, depth, { stripQuotedEcho });
          if (next !== c.text) anyChanged = true;
          return next;
        });
        return anyChanged ? rebuilt.join("\n") : raw;
      }
    }
    const { segs, subshells } = splitShellSegmentsWithOps(raw);
    if (!segs.length || subshells.length) return raw;
    const out = [];
    let changed = false;
    for (const s of segs) {
      const normToks = s.rawToks.map(normShellPathToken), hi = advanceSegmentHead(normToks);
      const hb = normToks[hi] ? path.posix.basename(normToks[hi]).toLowerCase() : "";
      const pIdx = depth < 3 && SEG_SHELL_CMDS.has(hb) ? findShellCommandOperand(normToks, hi + 1) : -1;
      if (pIdx >= 0) {
        const lit = normToks.slice(0, hi).some((t) => DANGEROUS_ENV_ASSIGN_RE.test(t)) ? null : unquotePureShellLiteral(s.rawToks[pIdx]);
        const nextLit = lit !== null ? stripReadOnlySearchPatterns(lit, depth + 1, { stripQuotedEcho }) : null;
        if (nextLit !== null && nextLit !== lit) {
          const rebuilt = s.rawToks.slice();
          rebuilt[pIdx] = `'${nextLit.replace(/'/g, "'\\''")}'`;
          out.push({ txt: rebuilt.join(" "), nextOp: s.nextOp });
          changed = true;
          continue;
        }
      }
      const patIdxs = findReadOnlySearchPatternIndices(s.rawToks, normToks, hi);
      if (patIdxs.size) {
        const rebuilt = s.rawToks.map((tok, idx) => {
          if (!patIdxs.has(idx)) return tok;
          const nt = normToks[idx];
          if (nt.startsWith("--regexp=")) return "--regexp=SEARCH_PATTERN";
          if (nt.startsWith("-") && nt !== "-" && !nt.startsWith("--") && nt.slice(1).includes("e")) return "-e SEARCH_PATTERN";
          return "SEARCH_PATTERN";
        });
        out.push({ txt: rebuilt.join(" "), nextOp: s.nextOp });
        changed = true;
      } else if (stripQuotedEcho && (hb === "echo" || hb === "printf") && s.nextOp !== "|") {
        const echoSkips = collectHarmlessRedirSkips(s.rawToks, normToks);
        let hasPrintfAssign = false;
        if (echoSkips && hb === "printf") {
          for (let idx = hi + 1; idx < normToks.length; idx++) {
            if (echoSkips.has(idx)) continue;
            const nt = normToks[idx];
            if (nt === "--" || !nt.startsWith("-")) break;
            if (/^-[A-Za-z]*v/.test(nt)) { hasPrintfAssign = true; break; }
          }
        }
        if (!echoSkips || hasPrintfAssign) {
          out.push({ txt: s.rawToks.join(" "), nextOp: s.nextOp });
        } else {
          let segChanged = false;
          const rebuilt = s.rawToks.slice();
          for (let idx = hi + 1; idx < s.rawToks.length; idx++) {
            if (echoSkips.has(idx)) continue;
            const tok = s.rawToks[idx];
            if (idx === hi + 1 && hb === "echo" && /^-[neE]+$/.test(normToks[idx])) continue;
            if (((tok.startsWith("'") && tok.endsWith("'")) || (tok.startsWith('"') && tok.endsWith('"'))) && unquotePureShellLiteral(tok) !== null) {
              rebuilt[idx] = "LITERAL_TEXT";
              segChanged = true;
            }
          }
          out.push({ txt: (segChanged ? rebuilt : s.rawToks).join(" "), nextOp: s.nextOp });
          if (segChanged) changed = true;
        }
      } else if (stripQuotedEcho && hb === "git") {
        const msgIdxs = findSafeGitMessageIndices(s.rawToks, normToks, hi);
        if (msgIdxs.size) {
          const rebuilt = s.rawToks.map((tok, idx) => {
            if (!msgIdxs.has(idx)) return tok;
            const nt = normToks[idx];
            if (nt.startsWith("--message=")) return "--message=GIT_MSG";
            if (!nt.startsWith("--") && nt.startsWith("-m") && nt.length > 2) return "-mGIT_MSG";
            return "GIT_MSG";
          });
          out.push({ txt: rebuilt.join(" "), nextOp: s.nextOp });
          changed = true;
        } else {
          out.push({ txt: s.rawToks.join(" "), nextOp: s.nextOp });
        }
      } else {
        out.push({ txt: s.rawToks.join(" "), nextOp: s.nextOp });
      }
    }
    if (!changed) return raw;
    return out.map((x) => x.txt + (x.nextOp ? (x.nextOp === "\n" || x.nextOp === "\r" ? "\n" : ` ${x.nextOp} `) : "")).join("");
  }

  /** 剥离只读检索模式与无管道纯静态引号 echo/printf/git -m 字面量（供 bypass 模式 cc-guard / 凭据文本检测降噪，绝不绕过写目标守卫） */
  const stripBenignReadOnlyArgs = (raw) => stripReadOnlySearchPatterns(raw, 0, { stripQuotedEcho: true });

  return {
    stripSafeHeredocBodies, extractHeredocBodies, stripQuotedHeredocBodiesForParsing,
    findReadOnlySearchPatternIndices, findSafeGitMessageIndices, stripReadOnlySearchPatterns, stripBenignReadOnlyArgs,
  };
}
