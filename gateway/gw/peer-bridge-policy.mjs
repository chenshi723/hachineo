// ── 双端网关直连联动（Peer Bridge）L0 纯策略与常量模块 ──
// 约束：L0 模块不得导入任何仓库内其他模块（仅依赖语言内建能力）。
// 覆盖：协议版本、固定回环端点白名单、速率与容量限额、敏感凭据正则、
// 引擎中立的工具与只读命令判定（chat 零工具 / review 真只读）、统一路径核验与拒绝记录汇总。
import fs from "node:fs";
import path from "node:path";

export const PEER_PROTOCOL_VERSION = 1;
export const PEER_MODES = Object.freeze(["chat", "review"]);

export const PEER_ENDPOINTS = Object.freeze({
  hachineo: Object.freeze({ alias: "hachineo", engine: "agy", appId: "ha.chi.neo", host: "127.0.0.1", port: 9893 }),
  codnexture: Object.freeze({ alias: "codnexture", engine: "codex", appId: "ha.chi.codnexture", host: "127.0.0.1", port: 9894 }),
});

export const PEER_LIMITS = Object.freeze({
  maxPromptChars: 200000, maxPromptBytes: 400000, maxBodyBytes: 524288, maxResultBytes: 1048576,
  defaultPageLimit: 32768, maxPageLimit: 65536, maxTasks: 32, maxConcurrent: 2,
  maxActiveSessions: 32, maxTurnsPerSession: 6, taskTtlMs: 3600000, chatTimeoutMs: 180000,
  reviewTimeoutMs: 300000, maxDeniedEntries: 50, maxSessionBudgetMs: 1200000,
  maxConfigBytes: 65536, maxSessionsBytes: 524288,
});

export const PEER_SENSITIVE_FILE_RE = /(?:\.?ccapp-peer-(?:bridge|sessions)\.json(?:\.tmp[.-][A-Za-z0-9_-]+|\.bad[.-][A-Za-z0-9_-]+)?|hnp_[A-Za-z0-9_-]{16,}|hpt_[A-Za-z0-9_-]{16,})/i;
export const PEER_SECRET_HEADER_RE = /\b(x-cc-peer-(?:token|sig|ticket|resp-sig|body|id)\s*[:=]\s*)([^\s,;'"`]+)/gi;
export const PEER_SECRET_TOKEN_RE = /\b(hnp_[A-Za-z0-9_-]{16,}|hpt_[A-Za-z0-9_-]{16,})\b/g;

export const PEER_PATH_FIELDS = Object.freeze([
  "TargetFile", "Path", "path", "file_path", "FilePath", "target", "AbsolutePath",
  "SearchPath", "DirectoryPath", "SearchDirectory", "TargetDirectory", "Directory",
  "notebook_path", "file", "dir", "directory", "folder",
]);

export const PEER_EXACT_PATH_REQUIRED_TOOLS = Object.freeze(new Set([
  "read_file", "Read", "view_file", "view_file_outline", "view_code_item",
  "list_dir", "find_by_name", "grep_search",
]));

const READ_ONLY_TOOL_NAMES = new Set(["read_file", "Read", "list_dir", "find_by_name", "grep_search", "view_file", "view_file_outline", "view_code_item", "Glob", "Grep", "LS"]);
const COMMAND_TOOL_NAMES = new Set(["run_command", "Bash", "shell", "exec_command", "command_execution", "shell_command"]);
const WRITE_TOOL_NAMES = new Set(["write_file", "edit_file", "replace_file_content", "multi_replace_file_content", "Write", "Edit", "MultiEdit", "NotebookEdit", "apply_patch"]);
const NETWORK_TOOL_RE = /^(?:search_web|web_search|webSearch|WebSearch|WebFetch|read_url_content|fetch_url|open_browser_url)$/i;
const DEVICE_TOOL_RE = /^(?:dh_|droidhand|device|browser_|image_gen|generate_image)/i;
const DENIED_TOOL_ENUM = new Set(["shell", "read", "write", "patch", "mcp", "subagent", "device", "network", "unknown"]);

const SENSITIVE_ARG_RE = /(?:ccapp-peer-(?:bridge|sessions)\.json|\.gateway-token\b|ccapp-(?:providers|config|seed)\.json\b|api-providers[\w.-]*\.json\b|\.ccapp-(?:userconf|noguard|safe-mode)\b|\.codex\/auth\.json\b|\.claude\/\.credentials\.json\b|\.gemini\/antigravity-cli\/(?:\.?credentials|oauth_creds|google_accounts|plugin-secrets|mcp-oauth-tokens|auth|session)[\w.-]*\.json\b|\.codnexture\/shards\b|\.ssh\b|\.gnupg\b|\.aws\/credentials\b|\.config\/gh\/hosts\.ya?ml\b|\.git-credentials\b|\.netrc\b|\.(?:bash|zsh|sh)_history\b|\.(?:keystore|jks|p12|pfx|pem)\b|(?:^|\/)\.env(?:\.(?!(?:example|sample|template|dist)(?:$|\/))[\w.-]+)?$|\.(?:npmrc|pypirc)\b)/i;

const SHELL_META_RE = /[;&|`$<>()\n\r\\]/;
const ALLOWED_PLAIN_CMDS = new Set(["ls", "cat", "head", "tail", "wc", "stat", "file", "pwd", "rg", "grep", "find"]);
const ALLOWED_GIT_SUBCMDS = new Set(["status", "diff", "log", "show", "rev-parse", "ls-files", "ls-tree", "grep", "describe", "merge-base", "shortlog", "branch"]);
// 严格字符级短选项 + 精确长选项白名单（与 formal/PeerBridgeCore.lean §4A 同构，消除 CE-1..CE-5 黑名单绕过）
const GIT_GREP_SHORT = new Set([..."niwlcEFIqvhHopW"]);
const GIT_GREP_LONG = new Set(["--line-number", "--ignore-case", "--word-regexp", "--files-with-matches", "--count", "--extended-regexp", "--fixed-strings", "--cached", "--show-function", "--function-context", "--only-matching", "--invert-match", "--quiet", "--no-filename", "--with-filename", "--heading", "--break"]);
const RG_SHORT = new Set([..."niwlcFqvSsHoI"]);
const RG_LONG = new Set(["--line-number", "--ignore-case", "--word-regexp", "--files-with-matches", "--count", "--fixed-strings", "--smart-case", "--case-sensitive", "--files", "--hidden", "--invert-match", "--only-matching", "--quiet", "--with-filename", "--no-filename", "--no-heading", "--column", "--vimgrep", "--stats"]);
const GREP_SHORT = new Set([..."niwlcEFIqvrHhos"]);
const GREP_LONG = new Set(["--line-number", "--ignore-case", "--word-regexp", "--files-with-matches", "--count", "--extended-regexp", "--fixed-strings", "--recursive", "--only-matching", "--invert-match", "--quiet", "--silent", "--with-filename", "--no-filename", "--binary-files=without-match", "--color=never"]);
const LS_SHORT = new Set([..."laA1htrSdF"]);
const LS_LONG = new Set(["--all", "--almost-all", "--human-readable", "--directory", "--reverse", "--classify", "--no-group"]);
const PLAIN_ALLOW = {
  ls: { short: LS_SHORT, long: LS_LONG },
  cat: { short: new Set([..."nbs"]), long: new Set(["--number", "--squeeze-blank", "--number-nonblank"]) },
  head: { short: new Set([..."qv"]), long: new Set(["--quiet", "--silent", "--verbose"]), numFlags: new Set(["-n", "-c", "--lines", "--bytes"]), allowNumDash: true },
  tail: { short: new Set([..."qv"]), long: new Set(["--quiet", "--silent", "--verbose"]), numFlags: new Set(["-n", "-c", "--lines", "--bytes"]), allowNumDash: true, allowPlusNum: true },
  wc: { short: new Set([..."lwcmL"]), long: new Set(["--lines", "--words", "--bytes", "--chars", "--max-line-length"]) },
  stat: { short: new Set([..."t"]), long: new Set(["--terse"]) },
  file: { short: new Set([..."bi"]), long: new Set(["--brief", "--mime", "--mime-type", "--mime-encoding"]) },
  pwd: { short: new Set([..."P"]), long: new Set(["--physical"]) },
};
const SEARCH_NUM_FLAGS = new Set(["-A", "-B", "-C", "-m", "--max-count", "--context", "--after-context", "--before-context"]);
const FIND_BOOL_FLAGS = new Set(["-print", "-empty", "-prune", "-not", "-and", "-or", "-a", "-o", "-depth", "-xdev", "-mount", "-P"]);
const FIND_PATH_FLAGS = new Set(["-name", "-iname", "-path", "-ipath"]);
const GIT_BRANCH_ALLOW = new Set(["--list", "-l", "-a", "--all", "-r", "--remotes", "-v", "-vv", "--verbose", "--show-current", "--no-color", "--merged", "--no-merged", "--contains", "--no-contains"]);
const GIT_SUB_ALLOW = {
  status: { short: new Set([..."sbu"]), long: new Set(["--short", "--branch", "--porcelain", "--porcelain=v1", "--porcelain=v2", "--long", "--ignored", "--untracked-files", "--untracked-files=no", "--untracked-files=normal", "--untracked-files=all", "--no-ahead-behind", "--renames", "--no-renames", "--no-color"]) },
  diff: { short: new Set([..."psbwWMR"]), long: new Set(["--cached", "--staged", "--stat", "--numstat", "--shortstat", "--summary", "--name-only", "--name-status", "--patch", "--no-patch", "--raw", "--check", "--color=never", "--no-color", "--ignore-all-space", "--ignore-space-change", "--ignore-blank-lines", "--word-diff", "--function-context", "--find-renames", "--no-renames"]), numEq: new Set(["--unified"]), allowUDash: true },
  log: { short: new Set([..."ps"]), long: new Set(["--oneline", "--stat", "--numstat", "--shortstat", "--name-only", "--name-status", "--patch", "--no-patch", "--graph", "--decorate", "--all", "--first-parent", "--merges", "--no-merges", "--reverse", "--abbrev-commit", "--no-color", "--color=never"]), numFlags: new Set(["-n", "--max-count"]), numEq: new Set(["--max-count", "--skip", "--abbrev"]), strEq: new Set(["--format", "--pretty", "--since", "--until", "--author", "--grep"]), allowNumDash: true },
  show: { short: new Set([..."ps"]), long: new Set(["--oneline", "--stat", "--numstat", "--shortstat", "--name-only", "--name-status", "--patch", "--no-patch", "--abbrev-commit", "--no-color", "--color=never"]), strEq: new Set(["--format", "--pretty"]), numEq: new Set(["--unified", "--abbrev"]), allowUDash: true },
  "rev-parse": { short: new Set(), long: new Set(["--show-toplevel", "--show-prefix", "--is-inside-work-tree", "--abbrev-ref", "--short", "--verify", "--symbolic", "--symbolic-full-name", "--is-bare-repository", "--show-cdup"]), numEq: new Set(["--short"]) },
  "ls-files": { short: new Set([..."cmdoisu"]), long: new Set(["--cached", "--modified", "--deleted", "--others", "--ignored", "--stage", "--unmerged", "--exclude-standard", "--full-name"]) },
  "ls-tree": { short: new Set([..."rtdl"]), long: new Set(["--full-tree", "--full-name", "--name-only", "--long", "--abbrev"]), numEq: new Set(["--abbrev"]) },
  describe: { short: new Set(), long: new Set(["--tags", "--always", "--long", "--exact-match", "--dirty", "--all", "--contains"]), numEq: new Set(["--abbrev"]) },
  "merge-base": { short: new Set(), long: new Set(["--is-ancestor", "--all", "--octopus", "--independent"]) },
  shortlog: { short: new Set([..."sne"]), long: new Set(["--summary", "--numbered", "--email", "--all", "--no-merges"]), strEq: new Set(["--since", "--until"]) },
};
const CODEX_CHAT_FORBIDDEN_ITEMS = new Set(["commandExecution", "fileChange", "mcpToolCall", "dynamicToolCall", "collabAgentToolCall", "subAgentActivity", "webSearch", "imageView", "sleep", "imageGeneration", "functionCallOutput"]);
const CODEX_REVIEW_FORBIDDEN_ITEMS = new Set(["fileChange", "mcpToolCall", "dynamicToolCall", "collabAgentToolCall", "subAgentActivity", "webSearch", "imageView", "sleep", "imageGeneration", "functionCallOutput"]);

/** 按引擎或端口解析本机端点信息；严格仅允许已知双端。 */
export function resolveLocalPeerProfile(engine, port) {
  const base = String(engine || "").trim().toLowerCase() === "codex" ? PEER_ENDPOINTS.codnexture : PEER_ENDPOINTS.hachineo;
  const p = Number.isInteger(Number(port)) && Number(port) > 0 && Number(port) <= 65535 ? Number(port) : base.port;
  return Object.freeze({ alias: base.alias, engine: base.engine, appId: base.appId, host: "127.0.0.1", port: p });
}

/** 仅允许按固定别名或引擎名解析对端，拒绝任意 URL / 主机 / 端口及自指目标。 */
export function resolveTargetPeerEndpoint(aliasOrEngine, selfAlias = "") {
  const raw = String(aliasOrEngine || "").trim().toLowerCase();
  if (!raw || raw.includes("://") || raw.includes("/") || raw.includes(":")) return null;
  const ep = (raw === "hachineo" || raw === "agy") ? PEER_ENDPOINTS.hachineo
    : ((raw === "codnexture" || raw === "codex") ? PEER_ENDPOINTS.codnexture : null);
  if (!ep || (selfAlias && ep.alias === String(selfAlias).trim().toLowerCase())) return null;
  return ep;
}

/** 构造引擎中立且不可变的 Peer 能力策略（Phase 1 仅开放 chat / review）。 */
export function buildPeerPolicy({ mode, projectRoot = "", allowReadOnly = false } = {}) {
  const m = mode === "review" ? "review" : "chat";
  const root = m === "review" && typeof projectRoot === "string" ? projectRoot : "";
  return Object.freeze({ mode: m, allowTools: m === "review" && Boolean(allowReadOnly) && Boolean(root), projectRoot: root, allowWrite: false, allowMcp: false, allowNetwork: false });
}

/** 将不含 shell 元字符的命令字符串拆分为参数数组；存在未闭合引号或元字符时返回 null。 */
export function tokenizeSafeCommand(cmdStr) {
  if (typeof cmdStr !== "string") return null;
  const s = cmdStr.trim();
  if (!s || s.length > 4096 || SHELL_META_RE.test(s)) return null;
  const tokens = [];
  let cur = "", quote = "", inTok = false;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (quote) { if (ch === quote) quote = ""; else cur += ch; continue; }
    if (ch === "'" || ch === '"') { quote = ch; inTok = true; continue; }
    if (ch === " " || ch === "\t") { if (inTok) { tokens.push(cur); cur = ""; inTok = false; } continue; }
    cur += ch; inTok = true;
  }
  if (quote) return null;
  if (inTok) tokens.push(cur);
  return tokens.length ? tokens : null;
}

/** 从各引擎的工具输入中提取命令行字符串。 */
export function extractCommandString(input) {
  if (!input) return "";
  if (typeof input === "string") return input;
  if (typeof input !== "object") return "";
  if (typeof input.CommandLine === "string") return input.CommandLine;
  if (typeof input.cmd === "string") return input.cmd;
  if (typeof input.command === "string") return input.command;
  if (Array.isArray(input.command)) {
    const arr = input.command.map((x) => String(x));
    return arr.length === 3 && /^(?:\/(?:usr\/)?bin\/)?(?:ba|z|da)?sh$/.test(arr[0]) && /^-[a-z]*c$/.test(arr[1]) ? arr[2] : arr.join(" ");
  }
  return "";
}

function isPathWithinRoot(candidate, root) {
  if (!root || typeof candidate !== "string") return false;
  const cleanRoot = root.replace(/\/+$/, ""), cleanCand = candidate.replace(/\/+$/, "");
  return Boolean(cleanRoot) && (cleanCand === cleanRoot || cleanCand.startsWith(cleanRoot + "/"));
}

function isArgSafeForReadOnly(arg, projectRoot) {
  if (!arg || typeof arg !== "string") return true;
  if (arg.includes("\0")) return false;
  if (SENSITIVE_ARG_RE.test(arg) || PEER_SENSITIVE_FILE_RE.test(arg)) return false;
  if (arg === ".." || arg.startsWith("../") || arg.endsWith("/..") || arg.includes("/../")) return false;
  if (arg.startsWith("~")) return false;
  // 短选项簇绝不允许夹带路径分隔符、~ 或 ..（CE-5 纵深防御）
  if (arg.startsWith("-") && !arg.startsWith("--") && (arg.includes("/") || arg.includes("~") || arg.includes(".."))) return false;
  const maybePath = arg.startsWith("-") ? (arg.includes("=") ? arg.slice(arg.indexOf("=") + 1) : "") : arg;
  if (maybePath.startsWith("~") || maybePath === ".." || maybePath.includes("/../") || maybePath.endsWith("/..")) return false;
  if (maybePath.startsWith("/")) {
    if (SENSITIVE_ARG_RE.test(maybePath) || PEER_SENSITIVE_FILE_RE.test(maybePath)) return false;
    if (!projectRoot || !isPathWithinRoot(maybePath, projectRoot)) return false;
  }
  return true;
}

function isSafeTokenAllowlisted(a, allowedShort, allowedLong, projectRoot) {
  if (a === "--") return true;
  if (a.startsWith("--")) return allowedLong.has(a);
  if (a.length >= 2 && a[0] === "-" && a[1] !== "-") {
    for (let i = 1; i < a.length; i++) if (!allowedShort.has(a[i])) return false;
    return true;
  }
  return isArgSafeForReadOnly(a, projectRoot);
}

function checkSearchArgs(args, allowedShort, allowedLong, projectRoot, { allowRgExtra = false } = {}) {
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === "--") {
      for (let j = i + 1; j < args.length; j++) if (!isArgSafeForReadOnly(args[j], projectRoot)) return false;
      return true;
    }
    if (a === "-e" || a === "--regexp") {
      if (i + 1 >= args.length) return false;
      const pat = args[++i];
      if (!pat || !isArgSafeForReadOnly(pat, projectRoot)) return false;
      continue;
    }
    if (SEARCH_NUM_FLAGS.has(a) || (allowRgExtra && a === "--max-depth")) {
      if (i + 1 >= args.length || !/^\d{1,5}$/.test(args[++i])) return false;
      continue;
    }
    if (allowRgExtra && (a === "-t" || a === "-T" || a === "--type" || a === "--type-not")) {
      if (i + 1 >= args.length || !/^[A-Za-z0-9_-]{1,32}$/.test(args[++i])) return false;
      continue;
    }
    if (allowRgExtra && (a === "-g" || a === "--glob")) {
      if (i + 1 >= args.length) return false;
      const g = args[++i];
      if (!g || g.startsWith("/") || g.startsWith("~") || g.includes("..") || !isArgSafeForReadOnly(g, projectRoot)) return false;
      continue;
    }
    if (a.startsWith("--") && a.includes("=")) {
      if (allowedLong.has(a)) continue;
      const eq = a.indexOf("="), fn = a.slice(0, eq), val = a.slice(eq + 1);
      if ((SEARCH_NUM_FLAGS.has(fn) || (allowRgExtra && fn === "--max-depth")) && /^\d{1,5}$/.test(val)) continue;
      if (allowRgExtra && (fn === "--type" || fn === "--type-not") && /^[A-Za-z0-9_-]{1,32}$/.test(val)) continue;
      if (allowRgExtra && fn === "--glob" && val && !val.startsWith("/") && !val.startsWith("~") && !val.includes("..") && isArgSafeForReadOnly(val, projectRoot)) continue;
      return false;
    }
    if (!isSafeTokenAllowlisted(a, allowedShort, allowedLong, projectRoot)) return false;
  }
  return true;
}

function checkPlainCmdArgs(bin, args, projectRoot) {
  if (bin === "rg") return checkSearchArgs(args, RG_SHORT, RG_LONG, projectRoot, { allowRgExtra: true });
  if (bin === "grep") return checkSearchArgs(args, GREP_SHORT, GREP_LONG, projectRoot);
  if (bin === "find") {
    for (let i = 0; i < args.length; i++) {
      const a = args[i];
      if (a === "--") continue;
      if (a === "!" || a === "(" || a === ")") continue;
      if (!a.startsWith("-")) { if (!isArgSafeForReadOnly(a, projectRoot)) return false; continue; }
      if (FIND_BOOL_FLAGS.has(a)) continue;
      if (a === "-maxdepth" || a === "-mindepth") { if (i + 1 >= args.length || !/^\d{1,3}$/.test(args[++i])) return false; continue; }
      if (a === "-type") { if (i + 1 >= args.length || !/^[fdlcbps](,[fdlcbps])*$/.test(args[++i])) return false; continue; }
      if (a === "-size") { if (i + 1 >= args.length || !/^[+-]?\d+[bcwkMG]?$/.test(args[++i])) return false; continue; }
      if (FIND_PATH_FLAGS.has(a)) {
        if (i + 1 >= args.length) return false;
        const v = args[++i];
        if (!v || v.startsWith("/") || v.startsWith("~") || v.includes("..") || !isArgSafeForReadOnly(v, projectRoot)) return false;
        continue;
      }
      return false;
    }
    return true;
  }
  const spec = PLAIN_ALLOW[bin];
  if (!spec) return false;
  const numRe = spec.allowPlusNum ? /^[+]?\d{1,7}$/ : /^\d{1,7}$/;
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === "--") {
      for (let j = i + 1; j < args.length; j++) if (!isArgSafeForReadOnly(args[j], projectRoot)) return false;
      return true;
    }
    if (spec.numFlags?.has(a)) { if (i + 1 >= args.length || !numRe.test(args[++i])) return false; continue; }
    if (spec.allowNumDash && /^-\d{1,6}$/.test(a)) continue;
    if (a.startsWith("--") && a.includes("=")) {
      const eq = a.indexOf("="), fn = a.slice(0, eq), val = a.slice(eq + 1);
      if (spec.numFlags?.has(fn) && numRe.test(val)) continue;
      return false;
    }
    if (!isSafeTokenAllowlisted(a, spec.short, spec.long, projectRoot)) return false;
  }
  return true;
}

function checkGitSubcmdArgs(sub, args, projectRoot) {
  if (sub === "grep") return checkSearchArgs(args, GIT_GREP_SHORT, GIT_GREP_LONG, projectRoot);
  if (sub === "branch") return args.every((a) => GIT_BRANCH_ALLOW.has(a));
  const spec = GIT_SUB_ALLOW[sub];
  if (!spec) return false;
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a === "--") {
      for (let j = i + 1; j < args.length; j++) if (!isArgSafeForReadOnly(args[j], projectRoot)) return false;
      return true;
    }
    if (spec.numFlags?.has(a)) { if (i + 1 >= args.length || !/^\d{1,5}$/.test(args[++i])) return false; continue; }
    if (spec.allowNumDash && /^-\d{1,5}$/.test(a)) continue;
    if (spec.allowUDash && /^-U\d{0,4}$/.test(a)) continue;
    if (a.startsWith("--") && a.includes("=")) {
      if (spec.long.has(a)) continue;
      const eq = a.indexOf("="), fn = a.slice(0, eq), val = a.slice(eq + 1);
      if (spec.numEq?.has(fn) && /^\d{1,5}$/.test(val)) continue;
      if (spec.strEq?.has(fn) && val && !val.startsWith("/") && !val.startsWith("~") && !val.includes("..") && isArgSafeForReadOnly(val, projectRoot)) continue;
      return false;
    }
    if (!isSafeTokenAllowlisted(a, spec.short, spec.long, projectRoot)) return false;
  }
  return true;
}

/** 严格校验 review 模式允许的只读命令：禁止一切 shell 元字符、写操作、Git 同步/变更与未知选项（CE-1..CE-5）。 */
export function isReadOnlyReviewCommand(cmdStr, projectRoot = "") {
  const toks = tokenizeSafeCommand(cmdStr);
  if (!toks || !toks.length) return false;
  const bin = toks[0];
  if (bin.includes("/")) return false;
  if (bin === "git") {
    if (toks.length < 2) return false;
    const sub = toks[1];
    if (sub.startsWith("-") || !ALLOWED_GIT_SUBCMDS.has(sub)) return false;
    return checkGitSubcmdArgs(sub, toks.slice(2), projectRoot);
  }
  if (!ALLOWED_PLAIN_CMDS.has(bin)) return false;
  return checkPlainCmdArgs(bin, toks.slice(1), projectRoot);
}

function extractSearchCommandPaths(args, { allowRgExtra = false } = {}) {
  const afterDashPaths = [], otherPaths = [];
  let sawDoubleDash = false, sawPattern = false, explicitPattern = false;
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (!sawDoubleDash && a === "--") { sawDoubleDash = true; continue; }
    if (!sawDoubleDash && a.startsWith("-")) {
      const fn = a.includes("=") ? a.slice(0, a.indexOf("=")) : a;
      if (fn === "-e" || fn === "--regexp" || (a.length > 2 && a.startsWith("-e") && !a.startsWith("--")) || (allowRgExtra && fn === "--files")) explicitPattern = true;
      const needsVal = fn === "-e" || fn === "--regexp" || SEARCH_NUM_FLAGS.has(fn)
        || (allowRgExtra && (fn === "-g" || fn === "--glob" || fn === "-t" || fn === "--type" || fn === "-T" || fn === "--type-not" || fn === "--max-depth"));
      if (needsVal && !a.includes("=")) i++;
      continue;
    }
    if (!explicitPattern && !sawPattern) { sawPattern = true; continue; }
    (sawDoubleDash ? afterDashPaths : otherPaths).push(a);
  }
  return { afterDashPaths, otherPaths };
}

/** 从只读命令中提取可能指向文件或目录的参数，供上层用 fs.realpathSync 复核软链不出界。 */
export function extractReadOnlyCommandPaths(cmdStr) {
  const toks = tokenizeSafeCommand(cmdStr);
  if (!toks || toks.length < 2) return [];
  const bin = toks[0];
  const out = [];
  if (bin === "find") {
    let sawPath = false;
    for (let i = 1; i < toks.length; i++) {
      const a = toks[i];
      if (!sawPath && (a === "-P" || a === "-H" || a === "-L" || a === "--")) continue;
      if (a.startsWith("-") || a === "!" || a === "(") break;
      sawPath = true;
      out.push(a);
    }
    return out;
  }
  if (bin === "rg" || bin === "grep") {
    const { afterDashPaths, otherPaths } = extractSearchCommandPaths(toks.slice(1), { allowRgExtra: bin === "rg" });
    return [...otherPaths, ...afterDashPaths];
  }
  if (bin === "git") {
    if (toks[1] === "grep") {
      const { afterDashPaths, otherPaths } = extractSearchCommandPaths(toks.slice(2));
      return [...otherPaths, ...afterDashPaths];
    }
    let afterDash = false;
    for (let i = 2; i < toks.length; i++) {
      const a = toks[i];
      if (!afterDash && a === "--") { afterDash = true; continue; }
      if (afterDash || (!a.startsWith("-") && (a.includes("/") || a.startsWith(".")))) out.push(a);
    }
    return out;
  }
  const expectsVal = bin === "head" || bin === "tail" ? new Set(["-n", "-c", "--lines", "--bytes"]) : new Set();
  let sawDoubleDash = false;
  for (let i = 1; i < toks.length; i++) {
    const a = toks[i];
    if (!sawDoubleDash && a === "--") { sawDoubleDash = true; continue; }
    if (!sawDoubleDash && a.startsWith("-")) {
      const fn = a.includes("=") ? a.slice(0, a.indexOf("=")) : a;
      if (expectsVal.has(fn) && !a.includes("=")) i++;
      continue;
    }
    out.push(a);
  }
  return out;
}

/** 提取工具输入中所有非空路径字段。 */
export function extractPeerInputPaths(input, targetPath = "") {
  const out = [];
  if (typeof targetPath === "string" && targetPath.trim()) out.push(targetPath.trim());
  const obj = input && typeof input === "object" ? input : null;
  if (obj) {
    for (const f of PEER_PATH_FIELDS) {
      const v = obj[f];
      if (typeof v === "string" && v.trim()) out.push(v.trim());
    }
  }
  return out;
}

function resolveRealProjectAndCwd(projectRoot, rawExecCwd = "") {
  if (!projectRoot) return null;
  let realRoot = "";
  try { realRoot = fs.realpathSync(projectRoot); } catch { /* 根目录不可解析 fail-closed */ return null; }
  const rootPrefix = realRoot.endsWith(path.sep) ? realRoot : realRoot + path.sep;
  const inRoot = (p) => p === realRoot || p.startsWith(rootPrefix);
  let realExecCwd = realRoot;
  if (typeof rawExecCwd === "string" && rawExecCwd.trim()) {
    const absCwd = path.isAbsolute(rawExecCwd) ? path.resolve(rawExecCwd) : path.resolve(realRoot, rawExecCwd);
    try {
      realExecCwd = fs.realpathSync(absCwd);
      if (!fs.statSync(realExecCwd).isDirectory() || !inRoot(realExecCwd)) return null;
    } catch { /* 执行目录不可解析或越界 fail-closed */ return null; }
  }
  return { realRoot, rootPrefix, realExecCwd, inRoot };
}

function checkRealTargetInRoot(absPath, ctx, { allowMissingNonSymlink = false } = {}) {
  try {
    const rt = fs.realpathSync(absPath);
    return ctx.inRoot(rt);
  } catch (e) {
    if (!allowMissingNonSymlink || e?.code !== "ENOENT") return false;
    try { fs.lstatSync(absPath); return false; } catch { /* 非悬空软链再查最近存在祖先 */ }
    let cur = path.dirname(absPath);
    while (cur && cur !== path.dirname(cur)) {
      try { return ctx.inRoot(fs.realpathSync(cur)); } catch { cur = path.dirname(cur); }
    }
    return false;
  }
}

/** 双引擎统一只读工具真实路径校验：按真实执行目录解析相对路径，目标必须真实存在且落在项目根内。 */
export function verifyPeerReadToolPaths(toolName, tcInput, guardInput, projectRoot) {
  const rawCwd = tcInput?.Cwd ?? tcInput?.cwd ?? tcInput?.WorkingDirectory ?? tcInput?.working_directory
    ?? guardInput?.Cwd ?? guardInput?.cwd ?? guardInput?.WorkingDirectory ?? guardInput?.working_directory ?? "";
  const ctx = resolveRealProjectAndCwd(projectRoot, rawCwd);
  if (!ctx) return false;
  const paths = [...extractPeerInputPaths(tcInput), ...extractPeerInputPaths(guardInput)];
  if (!paths.length) return !PEER_EXACT_PATH_REQUIRED_TOOLS.has(String(toolName || ""));
  for (const raw of paths) {
    const abs = path.isAbsolute(raw) ? path.resolve(raw) : path.resolve(ctx.realExecCwd, raw);
    if (!checkRealTargetInRoot(abs, ctx, { allowMissingNonSymlink: false })) return false;
  }
  return true;
}

function verifyGitPathToken(a, ctx, afterDash) {
  if (afterDash && /[*?[\]]/.test(a)) {
    if (a.includes("..")) return false;
    const prefixDir = a.split(/[*?[\]]/)[0].replace(/\/[^/]*$/, "") || ".";
    const absDir = path.isAbsolute(prefixDir) ? path.resolve(prefixDir) : path.resolve(ctx.realExecCwd, prefixDir);
    return checkRealTargetInRoot(absDir, ctx, { allowMissingNonSymlink: false });
  }
  const abs = path.isAbsolute(a) ? path.resolve(a) : path.resolve(ctx.realExecCwd, a);
  const explicitPath = afterDash || a.startsWith("/") || a.startsWith("./") || a.startsWith("../") || a === "." || a === "..";
  return checkRealTargetInRoot(abs, ctx, { allowMissingNonSymlink: !explicitPath });
}

/** 双引擎统一只读命令真实路径校验：先核命令白名单，再按真实 execCwd 解析所有路径参数。 */
export function verifyPeerCommandPaths(cmdStr, rawExecCwd, projectRoot) {
  const ctx = resolveRealProjectAndCwd(projectRoot, rawExecCwd);
  if (!ctx || !isReadOnlyReviewCommand(cmdStr, projectRoot)) return false;
  const toks = tokenizeSafeCommand(cmdStr);
  if (!toks || !toks.length) return false;
  if (toks[0] === "git") {
    if (toks[1] === "grep") {
      const { afterDashPaths, otherPaths } = extractSearchCommandPaths(toks.slice(2));
      return afterDashPaths.every((a) => verifyGitPathToken(a, ctx, true))
        && otherPaths.every((a) => verifyGitPathToken(a, ctx, false));
    }
    let afterDash = false;
    for (let i = 2; i < toks.length; i++) {
      const a = toks[i];
      if (!afterDash && a === "--") { afterDash = true; continue; }
      if (!afterDash && (a.startsWith("-") || (!a.includes("/") && !a.startsWith(".")))) continue;
      if (!verifyGitPathToken(a, ctx, afterDash)) return false;
    }
    return true;
  }
  for (const raw of extractReadOnlyCommandPaths(cmdStr)) {
    const abs = path.isAbsolute(raw) ? path.resolve(raw) : path.resolve(ctx.realExecCwd, raw);
    if (!checkRealTargetInRoot(abs, ctx, { allowMissingNonSymlink: false })) return false;
  }
  return true;
}

/** 根据工具名推断工具类别。 */
export function classifyPeerToolName(toolName, explicitKind = "") {
  const ek = String(explicitKind || "").trim().toLowerCase();
  if (ek && DENIED_TOOL_ENUM.has(ek)) return ek;
  if (ek === "command" || ek === "execute") return "shell";
  if (ek === "edit") return "write";
  if (ek === "fetch") return "network";
  const name = String(toolName || "");
  if (COMMAND_TOOL_NAMES.has(name)) return "shell";
  if (READ_ONLY_TOOL_NAMES.has(name)) return "read";
  if (WRITE_TOOL_NAMES.has(name)) return name === "apply_patch" ? "patch" : "write";
  if (NETWORK_TOOL_RE.test(name)) return "network";
  if (/^mcp__|^mcp\b|call_mcp_tool|list_resources|read_resource/i.test(name)) return "mcp";
  if (/subagent|invoke_subagent|define_subagent|manage_subagents|collabAgent|collab_agent|^task$/i.test(name)) return "subagent";
  if (DEVICE_TOOL_RE.test(name)) return "device";
  return "unknown";
}

function classifyCodexItemTool(type) {
  if (type === "commandExecution") return "shell";
  if (type === "fileChange") return "patch";
  if (type === "mcpToolCall") return "mcp";
  if (type === "collabAgentToolCall" || type === "subAgentActivity") return "subagent";
  if (type === "webSearch") return "network";
  return "unknown";
}

/** 统一双引擎运行时事件监控（CE-6）：chat 禁止一切工具，review 禁止一切非只读/内置越权工具（AGY 与 Codex 同构）。 */
export function checkPeerRuntimeItemViolation(engine, peer, item, phase = "") {
  if (!peer || typeof peer !== "object") return null;
  const mode = peer.mode === "review" ? "review" : "chat";
  const root = String(peer.policy?.projectRoot || peer.projectRoot || "");
  if (engine === "codex") {
    const type = String(item?.type || "");
    if (!type) return null;
    const forbidden = mode === "chat" ? CODEX_CHAT_FORBIDDEN_ITEMS : CODEX_REVIEW_FORBIDDEN_ITEMS;
    if (forbidden.has(type)) return { tool: classifyCodexItemTool(type), reason: "peer_tool_violation" };
    if (mode === "review" && type === "commandExecution" && phase === "completed") {
      const st = String(item?.status || "").toLowerCase();
      if (st !== "declined" && st !== "cancelled" && st !== "canceled" && st !== "failed" && st !== "error") {
        const cmd = extractCommandString(item);
        if (cmd && !isReadOnlyReviewCommand(cmd, root)) return { tool: "shell", reason: "peer_tool_violation" };
      }
    }
    return null;
  }
  if (engine === "agy") {
    const name = String(item?.name || "").trim(), rawName = String(item?.rawName || "").trim();
    const guardName = String(item?.guardName || "").trim(), title = String(item?.title || "").trim();
    const kind = String(item?.kind || "").trim().toLowerCase();
    if (mode === "chat") return { tool: classifyPeerToolName(name || rawName || title, kind), reason: "peer_tool_violation" };
    if (!name && !rawName && !guardName && !title && !kind) return item?.hasExisting ? null : { tool: "unknown", reason: "peer_tool_violation" };
    const strictCats = [name, rawName, guardName].filter(Boolean).map((n) => classifyPeerToolName(n));
    if (kind && kind !== "search") strictCats.push(classifyPeerToolName("", kind));
    const titleCat = title ? classifyPeerToolName(title) : "";
    if (!strictCats.length && titleCat) strictCats.push(titleCat);
    else if (titleCat && titleCat !== "read" && titleCat !== "shell" && titleCat !== "unknown") strictCats.push(titleCat);
    const badCat = strictCats.find((c) => c !== "read" && c !== "shell");
    if (!strictCats.length || badCat) return { tool: badCat || "unknown", reason: "peer_tool_violation" };
    if (strictCats.includes("shell") && String(item?.status || "").toLowerCase() === "completed") {
      const cmd = extractCommandString(item?.input);
      if (cmd && !isReadOnlyReviewCommand(cmd, root)) return { tool: "shell", reason: "peer_tool_violation" };
    }
    return null;
  }
  return null;
}

/** 引擎中立的 Peer 工具授权判定（仅应答策略层，调用方必须先过 cc-guard / codex-guard / 私有凭据防线）。 */
export function evaluatePeerToolCall(policy, { kind = "", toolName = "", input = null, command = "", targetPath = "", projectRoot = "" } = {}) {
  const toolCategory = classifyPeerToolName(toolName, kind);
  if (!policy || typeof policy !== "object" || policy.mode === "chat" || !policy.allowTools) return { allow: false, reason: "peer_chat_no_tools", toolCategory };
  if (policy.mode !== "review") return { allow: false, reason: "peer_mode_unsupported", toolCategory };
  const root = String(projectRoot || policy.projectRoot || "");
  if (!root) return { allow: false, reason: "peer_project_missing", toolCategory };
  const isDeniedCat = (c) => c === "patch" || c === "write" || c === "mcp" || c === "subagent" || c === "network" || c === "device";
  if (isDeniedCat(kind) || isDeniedCat(toolCategory)) return { allow: false, reason: "peer_review_read_only", toolCategory };
  if (kind === "read" || (!kind && toolCategory === "read")) {
    const paths = extractPeerInputPaths(input, targetPath);
    if (!paths.length && PEER_EXACT_PATH_REQUIRED_TOOLS.has(String(toolName || ""))) return { allow: false, reason: "peer_read_missing_path", toolCategory: "read" };
    for (const p of paths) {
      if (p.includes("\0") || SENSITIVE_ARG_RE.test(p) || PEER_SENSITIVE_FILE_RE.test(p)) return { allow: false, reason: "peer_secret_blocked", toolCategory: "read" };
      if (p === ".." || p.startsWith("../") || p.includes("/../") || p.endsWith("/..") || p.startsWith("~")) return { allow: false, reason: "peer_path_outside_project", toolCategory: "read" };
      if (p.startsWith("/") && !isPathWithinRoot(p, root)) return { allow: false, reason: "peer_path_outside_project", toolCategory: "read" };
    }
    return { allow: true, reason: "peer_review_read_allowed", toolCategory: "read" };
  }
  if (kind === "command" || (!kind && toolCategory === "shell")) {
    const cmd = command || extractCommandString(input);
    if (!cmd) return { allow: false, reason: "peer_review_cmd_empty", toolCategory: "shell" };
    if (SENSITIVE_ARG_RE.test(cmd) || PEER_SENSITIVE_FILE_RE.test(cmd)) return { allow: false, reason: "peer_secret_blocked", toolCategory: "shell" };
    if (!isReadOnlyReviewCommand(cmd, root)) return { allow: false, reason: "peer_review_cmd_blocked", toolCategory: "shell" };
    return { allow: true, reason: "peer_review_cmd_allowed", toolCategory: "shell" };
  }
  return { allow: false, reason: "peer_unknown_tool", toolCategory: "unknown" };
}

const sanitizeReasonCode = (reason) => String(reason || "policy_denied").toLowerCase().replace(/[^a-z0-9_]/g, "_").slice(0, 48) || "policy_denied";

/** 统一记录脱敏、按 callId 去重、上限 50 条的拒绝事件。 */
export function recordPeerDenied(run, { callId = "", tool = "unknown", reason = "policy_denied" } = {}) {
  if (!run || typeof run !== "object") return false;
  if (!Array.isArray(run.peerDenied)) run.peerDenied = [];
  if (!(run.peerDeniedSeen instanceof Set)) run.peerDeniedSeen = new Set();
  if (!Number.isInteger(run.peerDeniedTotal)) run.peerDeniedTotal = 0;
  if (typeof run.peerDeniedTruncated !== "boolean") run.peerDeniedTruncated = false;
  const key = callId ? String(callId).slice(0, 128) : "";
  if (key) { if (run.peerDeniedSeen.has(key)) return false; run.peerDeniedSeen.add(key); }
  const safeTool = DENIED_TOOL_ENUM.has(tool) ? tool : "unknown", safeReason = sanitizeReasonCode(reason);
  run.peerDeniedTotal += 1;
  const existing = run.peerDenied.find((x) => x.tool === safeTool && x.reason === safeReason);
  if (existing) { existing.count += 1; return true; }
  if (run.peerDenied.length >= PEER_LIMITS.maxDeniedEntries) { run.peerDeniedTruncated = true; return true; }
  run.peerDenied.push({ tool: safeTool, reason: safeReason, count: 1 });
  return true;
}

/** 汇总本轮 Peer 拒绝记录，确保不泄露原始命令、路径或载荷。 */
export function summarizePeerDenied(run) {
  const denied = Array.isArray(run?.peerDenied) ? run.peerDenied.map((x) => ({ tool: x.tool, reason: x.reason, count: x.count })) : [];
  return { denied, deniedTotal: Number.isInteger(run?.peerDeniedTotal) ? run.peerDeniedTotal : denied.reduce((n, x) => n + x.count, 0), deniedTruncated: Boolean(run?.peerDeniedTruncated) };
}
