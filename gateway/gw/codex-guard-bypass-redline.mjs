// ─────────────────────────────────────────────────────────────────────
//  codex-guard-bypass-redline.mjs —— 全部放行（交互式 bypass）额外 Android/Codex/.git/cd 穿越红线检（L1）
// ─────────────────────────────────────────────────────────────────────
import path from "node:path";
import {
  DANGEROUS_ENV_ASSIGN_RE, canonicalizeShortAliasesInText, collectShellSegments, expandShellBraceView,
  extractHeredocBodies, extractTokenPathParts, foldShellDotDot, isRgPre, isTokenRedirTarget,
  normShellPathToken, stripQuotedHeredocBodiesForParsing, tokenizeShell,
} from "./codex-guard-shell.mjs";
import {
  CODEX_HOME_IDENT_TAIL_SRC, CREDENTIAL_JSON_FILES_SRC, DATA_PATH_BOUNDARY_SRC, DATA_PKG_PATH_SRC,
  ENV_FILE_NOT_SAMPLE_SRC, INTERP_WRITE_CMDS, OTHER_PKG_PATH_RE, OWN_PRIV_APP_DIRS_SRC,
  OWN_PRIV_FILES_SRC, READ_ONLY_ALLOW, RO_OWN_WS_CMDS, SENS_END_SRC, SENS_TRAIL_SRC,
  canonicalizeAndroidShortAlias, expandAndroidDataAliases, isBypassSafeReadOnlyConfigPath,
  isInlineInterpreterSeg, isOwnTrustedRuntimeExe, stripOwnShebangInHeredoc,
} from "./codex-guard-bypass.mjs";
import { isInterpMutatingSeg, isSafeRoPipeChain } from "./codex-guard-bypass-safe.mjs";

const GLOB_TAIL_SRC = "(?:\\/(?:\\.?[*?][^\\s\"'`;|&<>()\\]}:,]*|\\.?\\[[^\\]\\s\"'`;|&<>()/]+\\][^\\s\"'`;|&<>()\\]}:,]*|\\.?))?\\/?";
const BYPASS_PRIV_STORAGE_RE = new RegExp(
  `(?:${DATA_PATH_BOUNDARY_SRC}${DATA_PKG_PATH_SRC}(?:\\/files)?${GLOB_TAIL_SRC}${SENS_END_SRC}|(?:${DATA_PATH_BOUNDARY_SRC}\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^/\\s"'\`;|&<>()]+\\/files|(?:~|\\$\\{?HOME\\}?)\\/\\.\\.)\\/(?:app|gw|bin|\\.priv)${SENS_TRAIL_SRC}|(?:${DATA_PATH_BOUNDARY_SRC}\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^/\\s"'\`;|&<>()]+\\/(?:${OWN_PRIV_APP_DIRS_SRC})|\\/shared_prefs|(?:\\.\\.\\/)+(?:${OWN_PRIV_APP_DIRS_SRC}))${SENS_TRAIL_SRC}|(?:(?:environ|ENV)\\s*(?:\\[\\s*["']|\\.get\\s*\\(\\s*["'])|getenv\\s*\\(\\s*["']|Deno\\.env\\.get\\s*\\(\\s*["']|process\\.env(?:\\.|\\s*\\[\\s*["'\`])|\\$\\{?)${CODEX_HOME_IDENT_TAIL_SRC}|(?:^|[\\/\\s"'=~@<>:])\\.codex${SENS_TRAIL_SRC}|(?:^|[\\/\\s"'=~@<>:])\\.codex\\/auth\\.json${SENS_END_SRC}|(?:^|[\\/\\s"'=~@<>:])auth\\.json${SENS_END_SRC}|(?:^|[\\/\\s"'=~@<>:])\\.codnexture${SENS_TRAIL_SRC}|(?:^|[\\/\\s"'=~@<>:])\\.gateway-token${SENS_END_SRC}|(?:^|[\\/\\s"'=~@<>:])\\.ccapp-noguard${SENS_END_SRC}|\\/api\\/guard\\/bypass-all\\b|(?:^|[\\/\\s"'=~@<>:])${CREDENTIAL_JSON_FILES_SRC}${SENS_END_SRC}|(?:^|[\\/\\s"'=~@<>:])${ENV_FILE_NOT_SAMPLE_SRC}|\\/proc\\/(?:self|\\d+)\\/environ\\b|\\/(?:sdcard|storage\\/(?:emulated\\/\\d+|self\\/primary|[0-9a-f]{4}-[0-9a-f]{4}))\\/android\\/(?:data|obb)${SENS_TRAIL_SRC})`,
  "i",
);
const BYPASS_PROTECTED_BIN_RE = new RegExp(
  `${DATA_PATH_BOUNDARY_SRC}\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^/\\s"'\`;|&<>()]+\\/(?:files\\/(?:loader-bin|usr\\/(?:glibc\\/)?bin)|(?:us|u|usrlink\\d*)\\/(?:glibc\\/)?bin)${SENS_TRAIL_SRC}`,
  "i",
);
const COARSE_OWN_CONTAINER_RE = /^\/data\/(?:user(?:_de)?\/\d+|data)\/([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)(?:\/files(?:\/(?:usr|home))?)?$/i;
const LOADER_BIN_SAFE_RO_CMDS = new Set("ls,stat,file,readelf,llvm-readelf,objdump,llvm-objdump,nm,ldd,readlink,realpath,which,type,dirname,basename,echo,printf,test,[".split(","));
const BULK_HOME_SWEEP_CMDS = new Set("tar,zip,cp,rsync,find,rg,grep,egrep,fgrep,7z,7za,pax,cpio".split(","));
const EXACT_HOME_TOK_RE = new RegExp(`^(?:~|\\$\\{?HOME\\}?|\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^/]+\\/(?:files\\/home|hom|hm|homelink\\d*))${GLOB_TAIL_SRC}$`, "i");
const BYPASS_OTHER_PKG_HEAD_RE = /^\/data\/(?:user(?:_de)?\/\d+|data)\/([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)(?:\/|$)/i;
const BYPASS_GIT_HOOK_CFG_RE = /(?:\.git\/(?:hooks|config)|\.codex)(?=$|[\/\s"'`;|&<>()\]}:,])/i;
const BYPASS_DOTDOT_SENS_RE = new RegExp(`^\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^/]+\\/(?:(?!files(?:\\/|$))[^/]+|${OWN_PRIV_FILES_SRC}(?:\\/|$)|files\\/home\\/(?:\\.(?:codex|codnexture|ssh|gnupg|gateway-token|ccapp-noguard|env|bash_history|zsh_history|npmrc|netrc|pypirc|git-credentials|aws|kube|docker)|${CREDENTIAL_JSON_FILES_SRC})(?:\\/|$))`, "i");
const BYPASS_DOTDOT_MUT_RE = /^\/data\/(?:user(?:_de)?\/\d+|data)\/[^/]+\/files\/home\/(?:\.(?:bashrc|bash_profile|profile|zshrc)|ccapp-(?:settings|project-trust|session-seals|userconf)\.json)(?:\/|$)/i;
const BYPASS_SENS_CD_RE = /^(?:\/data(?:\/(?:data|user(?:_de)?(?:\/\d+)?))?|\/data\/(?:data|user(?:_de)?\/\d+)\/[^/]+(?:\/(?:files(?:\/(?:app|gw|bin|\.priv|loader-bin|usr\/(?:glibc\/)?bin)(?:\/.*)?)?|(?:us|u|usrlink\d*)\/(?:glibc\/)?bin(?:\/.*)?|(?:shared_prefs|databases|app_webview)(?:\/.*)?))?|\/proc\/(?:self|\d+)(?:\/.*)?|\/(?:sdcard|storage\/(?:emulated\/\d+|self\/primary|[0-9a-f]{4}-[0-9a-f]{4}))\/android(?:\/.*)?|.*\/(?:\.git|\.codex|\.codnexture|\.ssh|\.gnupg)(?:\/.*)?)$/i;
const BYPASS_DOTDOT_LIT_RE = /(?:\.\.\/)+[^\s"'`;|&<>()\\]+/g;

const MCP_STDIO_RUNTIME_ENV_KEYS = Object.freeze([
  "PATH", "PREFIX", "TMPDIR", "LD_LIBRARY_PATH", "SSL_CERT_FILE", "CURL_CA_BUNDLE", "TERMINFO", "TERMINFO_DIRS",
  "CCAPP_EXEC", "CCAPP_LOADER_BIN", "CCAPP_LD", "CCAPP_LOADER_RUN", "CCAPP_BIONIC_PRELOAD", "CCAPP_GLIBC_LIB",
  "CCAPP_GLIBC_PRELOAD", "CCAPP_STATIC_RUN", "CCAPP_SHELL", "CCAPP_RUNTIME", "CCAPP_PREFIX", "CCAPP_HOME",
  "CCAPP_WORKSPACE", "CCAPP_ENGINE", "TERMUX_APP__DATA_DIR", "TERMUX_APP__LEGACY_DATA_DIR",
  "TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE", "ANDROID__BUILD_VERSION_SDK",
]);

/** 提取本地 stdio MCP 进程必需的非凭据运行环境（防 targetSdk 36 loader-bin 缺少 CCAPP_* / TLS 报错 127） */
export function collectSafeMcpRuntimeEnv(srcEnv, denyKeyRe = null) {
  if (!srcEnv || typeof srcEnv !== "object") return [];
  const out = [];
  for (const k of MCP_STDIO_RUNTIME_ENV_KEYS) {
    if (denyKeyRe?.test(k) || !Object.prototype.hasOwnProperty.call(srcEnv, k)) continue;
    const v = srcEnv[k];
    if (v === undefined || v === null) continue;
    const sv = String(v);
    if (sv.trim()) out.push([k, sv]);
  }
  return out;
}

const DIAG_Q = "(?:\\\\{0,3}[\"']|'\\\\'')";
const DIAG_SUB = "(?:(?!\\.\\.\\/)[A-Za-z0-9_.-]+\\/)*";
const DIAG_NAME = "ccapp-(?:settings|project-trust)\\.json";
const DIAG_ZIP_ENTRY_TEST_RE = new RegExp(
  `(?:(?:\\.writestr|\\bZipInfo)\\s*\\(\\s*(?:(?:zinfo_or_arcname|arcname|filename|name)\\s*=\\s*)?${DIAG_Q}${DIAG_SUB}${DIAG_NAME}${DIAG_Q}\\s*[,)]|${DIAG_Q}${DIAG_SUB}${DIAG_NAME}${DIAG_Q}\\s*:|(?<![A-Za-z0-9_.)\\]])[(\\[\\{]\\s*${DIAG_Q}${DIAG_SUB}${DIAG_NAME}${DIAG_Q}\\s*,(?!\\s*(?:[)\\]\\}]|$)))`,
  "i",
);
const DIAG_ZIP_ENTRY_REPL_RE = new RegExp(
  `((?:\\.(?:writestr|read|getinfo)|\\bZipInfo)\\s*\\(\\s*(?:(?:zinfo_or_arcname|arcname|filename|name)\\s*=\\s*)?${DIAG_Q}${DIAG_SUB})${DIAG_NAME}(${DIAG_Q}\\s*[,)])`
  + `|(${DIAG_Q}${DIAG_SUB})${DIAG_NAME}(${DIAG_Q}\\s*(?::|\\s+(?:not\\s+)?in\\b))`
  + `|((?<![A-Za-z0-9_.)\\]])[(\\[\\{]\\s*${DIAG_Q}${DIAG_SUB})${DIAG_NAME}(${DIAG_Q}\\s*,(?!\\s*(?:[)\\]\\}]|$)))`,
  "gi",
);
const DIAG_ZIP_FORBID_RE = /(?:\b(?:open|open_code|fdopen|FileIO|BufferedWriter|BufferedReader|TextIOWrapper|environ|getenv|globals|locals|vars|builtins|__builtins__|__subclasses__|__globals__|__loader__|__spec__|codecs|write_text|write_bytes|read_text|read_bytes|writeFile|writeFileSync|appendFile|createWriteStream|extract|extractall|unpack_archive|chdir|expanduser|rename|replace|remove|unlink|rmdir|truncate|chmod|chown|symlink|symlink_to|hardlink_to|mknod|mkfifo|touch|shutil|tarfile|sqlite3|subprocess|system|popen|exec|exec[lv]p?e?|spawn[lv]p?e?|posix_spawn\w*|fork(?:pty)?|eval|compile|__import__|importlib|getattr|setattr|ctypes|pardir|dirname\s*\(\s*(?:(?:os\.)?getcwd|(?:pathlib\.)?Path\.cwd))\b|\.(?:write|home|link)\s*\(|\.(?:parents\b|parent(?!\.mkdir\s*\())|\b(?:HOME|CODEX_HOME)\b|~\/|['"]~['"]|['"]\.\.['"]|\.\.(?:\/|\\)|\/files\/(?:home|app|gw|bin|\.priv)\b|(?:ccapp-(?:providers|session-seals|userconf)|api-providers|auth)\.json|\.(?:codex|claude|codnexture|ssh|env|bashrc|profile|gateway-token)\b|ZipFile\s*\([^)\r\n]*ccapp-)/i;
const DIAG_ZIP_ALIAS_FORBID_RE = /(?:\bimport\s+[^\r\n]*\b(?:zipfile|pathlib|os(?:\.path)?)\s+as\b|\bfrom\s+(?:zipfile|pathlib|os(?:\.path)?)\s+import\s+(?:\*|[^\r\n]*\bas\b)|(?:^|[^\w.])(?:[A-Za-z_][A-Za-z0-9_]*)\s*=\s*(?:(?:zipfile\.)?ZipFile\b(?!\s*\()|(?:pathlib\.)?Path\b(?!\s*[.(])|(?:zipfile|pathlib)\b(?!\s*\.)))/m;
const DIAG_ZIP_ALLOWED_PY_IMPORTS = new Set([
  "zipfile", "json", "os", "os.path", "pathlib", "tempfile", "io", "time", "datetime", "sys",
]);
const DIAG_ZIP_NO_ALIAS_MODS = new Set(["zipfile", "pathlib", "os", "os.path"]);

function scanPyLex(src, maskStrings) {
  let out = "", q = null;
  for (let i = 0; i < src.length; i++) {
    const c = src[i];
    if (q) {
      if (c === "\\" && i + 1 < src.length) {
        if (!maskStrings) out += c + src[i + 1];
        i++;
        continue;
      }
      if (q.length === 3 ? src.startsWith(q, i) : c === q) {
        out += maskStrings ? '""' : q;
        if (q.length === 3) i += 2;
        q = null;
        continue;
      }
      if (!maskStrings) out += c;
      continue;
    }
    if (c === "#") {
      while (i + 1 < src.length && src[i + 1] !== "\n" && src[i + 1] !== "\r") i++;
      continue;
    }
    if (c === "'" || c === '"') {
      if (src.startsWith(c + c + c, i)) { q = c + c + c; i += 2; }
      else q = c;
      if (!maskStrings) out += q;
      continue;
    }
    out += c;
  }
  return q ? null : out;
}

function hasOnlyAllowedPyImports(noComments) {
  const masked = scanPyLex(noComments, true);
  if (masked === null) return false;
  const joined = masked.replace(/\\\r?\n/g, " ");
  const clauses = [];
  let start = 0, dp = 0, db = 0, dc = 0;
  for (let i = 0; i < joined.length; i++) {
    const c = joined[i];
    if (c === "(") dp++; else if (c === ")") { if (--dp < 0) return false; }
    else if (c === "[") db++; else if (c === "]") { if (--db < 0) return false; }
    else if (c === "{") dc++; else if (c === "}") { if (--dc < 0) return false; }
    else if (dp === 0 && db === 0 && dc === 0 && (c === "\r" || c === "\n" || c === ";" || c === ":")) {
      clauses.push(joined.slice(start, i).trim());
      start = i + 1;
    }
  }
  if (dp !== 0 || db !== 0 || dc !== 0) return false;
  clauses.push(joined.slice(start).trim());
  for (const clause of clauses) {
    if (!clause) continue;
    if (/^import\b/.test(clause)) {
      const rest = clause.slice(6).trim();
      if (!rest) return false;
      for (const item of rest.split(",")) {
        const m = /^([A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*)(?:\s+as\s+([A-Za-z_][A-Za-z0-9_]*))?$/.exec(item.trim());
        if (!m || !DIAG_ZIP_ALLOWED_PY_IMPORTS.has(m[1])) return false;
        if (m[2] && DIAG_ZIP_NO_ALIAS_MODS.has(m[1])) return false;
      }
    } else if (/^from\b/.test(clause)) {
      const m = /^from\s+([A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*)\s+import\s+([\s\S]+)$/.exec(clause);
      if (!m || !DIAG_ZIP_ALLOWED_PY_IMPORTS.has(m[1])) return false;
      if (DIAG_ZIP_NO_ALIAS_MODS.has(m[1]) && (/(?:^|[\s,(])\*(?:$|[\s,)])/.test(m[2]) || /\bas\b/.test(m[2]))) return false;
    } else if (/\bimport\b/.test(clause)) {
      return false;
    }
  }
  return true;
}

function scanBalancedEnd(s, start, openCh, closeCh) {
  let depth = 0, q = null;
  for (let i = start; i < s.length; i++) {
    const c = s[i];
    if (q) { if (c === "\\") { i++; continue; } if (c === q) q = null; continue; }
    if (c === "'" || c === '"') { q = c; continue; }
    if (c === openCh) depth++;
    else if (c === closeCh && --depth === 0) return i;
  }
  return -1;
}

function stripOuterParens(expr) {
  let s = String(expr || "").trim();
  while (s.startsWith("(") && s.endsWith(")") && scanBalancedEnd(s, 0, "(", ")") === s.length - 1) s = s.slice(1, -1).trim();
  return s;
}

function splitTopLevel(expr, sepCh) {
  const parts = [];
  let start = 0, dp = 0, db = 0, dc = 0, q = null;
  for (let i = 0; i < expr.length; i++) {
    const c = expr[i];
    if (q) { if (c === "\\") { i++; continue; } if (c === q) q = null; continue; }
    if (c === "'" || c === '"') { q = c; continue; }
    if (c === "(") dp++; else if (c === ")") { if (--dp < 0) return null; }
    else if (c === "[") db++; else if (c === "]") { if (--db < 0) return null; }
    else if (c === "{") dc++; else if (c === "}") { if (--dc < 0) return null; }
    else if (c === sepCh && dp === 0 && db === 0 && dc === 0) { parts.push(expr.slice(start, i).trim()); start = i + 1; }
  }
  if (q || dp !== 0 || db !== 0 || dc !== 0) return null;
  parts.push(expr.slice(start).trim());
  if (sepCh === "," && parts.length >= 2 && parts[parts.length - 1] === "") parts.pop();
  return parts;
}

function unwrapCallArgs(expr, fnRe) {
  const m = fnRe.exec(expr);
  if (!m) return null;
  const openIdx = m[0].length - 1;
  return scanBalancedEnd(expr, openIdx, "(", ")") === expr.length - 1 ? expr.slice(openIdx + 1, -1).trim() : null;
}

function extractFirstCallArg(body, openIdx) {
  let dp = 0, db = 0, dc = 0, q = null;
  for (let i = openIdx + 1; i < body.length; i++) {
    const c = body[i];
    if (q) { if (c === "\\") { i++; continue; } if (c === q) q = null; continue; }
    if (c === "'" || c === '"') { q = c; continue; }
    if (c === "(") dp++; else if (c === "[") db++; else if (c === "{") dc++;
    else if (c === "]") { if (--db < 0) return null; }
    else if (c === "}") { if (--dc < 0) return null; }
    else if (c === ")") { if (dp === 0 && db === 0 && dc === 0) return body.slice(openIdx + 1, i).trim(); if (--dp < 0) return null; }
    else if (c === "," && dp === 0 && db === 0 && dc === 0) return body.slice(openIdx + 1, i).trim();
  }
  return null;
}

function extractBalancedRhs(body, startIdx) {
  let dp = 0, db = 0, dc = 0, q = null;
  for (let i = startIdx; i < body.length; i++) {
    const c = body[i];
    if (q) { if (c === "\\") { i++; continue; } if (c === q) q = null; continue; }
    if (c === "'" || c === '"') { q = c; continue; }
    if (c === "(") dp++; else if (c === ")") { if (--dp < 0) return null; }
    else if (c === "[") db++; else if (c === "]") { if (--db < 0) return null; }
    else if (c === "{") dc++; else if (c === "}") { if (--dc < 0) return null; }
    else if (dp === 0 && db === 0 && dc === 0 && (c === "\r" || c === "\n" || c === ";" || c === "#")) return body.slice(startIdx, i).trim();
  }
  return q || dp !== 0 || db !== 0 || dc !== 0 ? null : body.slice(startIdx).trim();
}

function getSingleAssignedRhs(body, varName) {
  if (new RegExp(`\\b${varName}\\s*(?:\\+=|-=|\\*=|\\/=|\\/\\/=|%=|\\|=|&=|\\^=)`).test(body)) return null;
  if (new RegExp(`(?:,\\s*${varName}\\b[^=\\r\\n]*=(?!=)|\\b(?:for|as)\\s+${varName}\\b)`).test(body)) return null;
  const allAssigns = [...body.matchAll(new RegExp(`\\b${varName}[ \\t]*=(?!=)`, "g"))];
  const stmtAssigns = [...body.matchAll(new RegExp(`(?:^|[\\r\\n;])[ \\t]*${varName}[ \\t]*=(?!=)`, "g"))];
  if (allAssigns.length !== 1 || stmtAssigns.length !== 1) return null;
  return extractBalancedRhs(body, stmtAssigns[0].index + stmtAssigns[0][0].length);
}

function unquotePySimpleLit(expr) {
  const s = stripOuterParens(expr);
  const m = /^(?:[rR])?(?:"([^"\\\r\n$`{}]+)"|'([^'\\\r\n$`{}]+)')$/.exec(s);
  return m ? (m[1] ?? m[2]) : null;
}

function isSafePyPathStr(val, allowAbs) {
  if (!val || /ccapp-|[\x00-\x1F\x7F]|\.\.|~|\/files\/(?:home|app|gw|bin|\.priv)\b/i.test(val)) return false;
  if (val.startsWith("/")) {
    if (!allowAbs) return false;
    if (/^\/(?:sdcard|storage\/(?:emulated\/\d+|self\/primary))\/android\/(?:data|obb)(?:\/|$)/i.test(val)) return false;
    return /^\/(?:(?:private\/)?tmp|sdcard|storage\/(?:emulated\/\d+|self\/primary))(?:\/|$)/i.test(val);
  }
  return true;
}

function splitTrailingJoinpath(expr) {
  let dp = 0, db = 0, dc = 0, q = null, jpIdx = -1;
  for (let i = 0; i < expr.length; i++) {
    const c = expr[i];
    if (q) { if (c === "\\") { i++; continue; } if (c === q) q = null; continue; }
    if (c === "'" || c === '"') { q = c; continue; }
    if (c === "(") dp++; else if (c === ")") { if (--dp < 0) return null; }
    else if (c === "[") db++; else if (c === "]") { if (--db < 0) return null; }
    else if (c === "{") dc++; else if (c === "}") { if (--dc < 0) return null; }
    else if (dp === 0 && db === 0 && dc === 0 && expr.startsWith(".joinpath", i) && /^\.joinpath\s*\(/.test(expr.slice(i))) jpIdx = i;
  }
  if (jpIdx <= 0) return null;
  const openIdx = expr.indexOf("(", jpIdx);
  if (scanBalancedEnd(expr, openIdx, "(", ")") !== expr.length - 1) return null;
  const args = splitTopLevel(expr.slice(openIdx + 1, -1).trim(), ",");
  return args && args.length ? { recv: expr.slice(0, jpIdx).trim(), args } : null;
}

function isSafeDirBaseExpr(rawExpr, body, allowAbs, depth, seen) {
  if (depth > 5) return false;
  let expr = stripOuterParens(rawExpr);
  if (!expr || /ccapp-/i.test(expr)) return false;
  if (/\.resolve\s*\(\s*\)$/.test(expr)) expr = stripOuterParens(expr.replace(/\.resolve\s*\(\s*\)$/, ""));
  if (allowAbs && (/^os\.getcwd\s*\(\s*\)$/.test(expr) || /^(?:pathlib\.)?Path\.cwd\s*\(\s*\)$/.test(expr) || /^tempfile\.gettempdir\s*\(\s*\)$/.test(expr))) return true;
  const lit = unquotePySimpleLit(expr);
  if (lit !== null) return isSafePyPathStr(lit, allowAbs);
  const wrapInner = unwrapCallArgs(expr, /^(?:str|os\.fspath|os\.path\.(?:abspath|normpath))\s*\(/);
  if (wrapInner !== null) return isSafeDirBaseExpr(wrapInner, body, allowAbs, depth + 1, seen);
  const jp = splitTrailingJoinpath(expr);
  if (jp) return isSafeDirBaseExpr(jp.recv, body, allowAbs, depth + 1, seen) && jp.args.every((a) => isSafeDirBaseExpr(a, body, false, depth + 1, seen));
  const joinInner = unwrapCallArgs(expr, /^(?:os\.path\.join|(?:pathlib\.)?Path)\s*\(/);
  if (joinInner !== null) {
    const args = splitTopLevel(joinInner, ",");
    return Boolean(args && args.length >= 1 && args.every((a, i) => isSafeDirBaseExpr(a, body, allowAbs && i === 0, depth + 1, seen)));
  }
  const slashParts = splitTopLevel(expr, "/");
  if (slashParts && slashParts.length >= 2) {
    return slashParts.every((p, i) => isSafeDirBaseExpr(p, body, allowAbs && i === 0, depth + 1, seen));
  }
  if (/^[A-Za-z_][A-Za-z0-9_]*$/.test(expr) && !seen.has(expr)) {
    const rhs = getSingleAssignedRhs(body, expr);
    return rhs ? isSafeDirBaseExpr(rhs, body, allowAbs, depth + 1, new Set([...seen, expr])) : false;
  }
  return false;
}

function isSafeZipPathExpr(rawExpr, body, allowAbs = true, depth = 0, seen = new Set()) {
  if (depth > 5) return false;
  let expr = stripOuterParens(rawExpr);
  if (!expr || /ccapp-/i.test(expr)) return false;
  if (/\.resolve\s*\(\s*\)$/.test(expr)) expr = stripOuterParens(expr.replace(/\.resolve\s*\(\s*\)$/, ""));
  const lit = unquotePySimpleLit(expr);
  if (lit !== null) return isSafePyPathStr(lit, allowAbs) && /\.(?:zip|docx|xlsx|pptx)$/i.test(lit);
  const wrapInner = unwrapCallArgs(expr, /^(?:str|os\.fspath|os\.path\.(?:abspath|normpath))\s*\(/);
  if (wrapInner !== null) return isSafeZipPathExpr(wrapInner, body, allowAbs, depth + 1, seen);
  const jp = splitTrailingJoinpath(expr);
  if (jp) {
    return isSafeDirBaseExpr(jp.recv, body, allowAbs, depth + 1, seen)
      && jp.args.slice(0, -1).every((a) => isSafeDirBaseExpr(a, body, false, depth + 1, seen))
      && isSafeZipPathExpr(jp.args[jp.args.length - 1], body, false, depth + 1, seen);
  }
  const joinInner = unwrapCallArgs(expr, /^(?:os\.path\.join|(?:pathlib\.)?Path)\s*\(/);
  if (joinInner !== null) {
    const args = splitTopLevel(joinInner, ",");
    if (!args || !args.length) return false;
    if (args.length === 1) return isSafeZipPathExpr(args[0], body, allowAbs, depth + 1, seen);
    return args.slice(0, -1).every((a, i) => isSafeDirBaseExpr(a, body, allowAbs && i === 0, depth + 1, seen))
      && isSafeZipPathExpr(args[args.length - 1], body, false, depth + 1, seen);
  }
  const slashParts = splitTopLevel(expr, "/");
  if (slashParts && slashParts.length >= 2) {
    return slashParts.slice(0, -1).every((p, i) => isSafeDirBaseExpr(p, body, allowAbs && i === 0, depth + 1, seen))
      && isSafeZipPathExpr(slashParts[slashParts.length - 1], body, false, depth + 1, seen);
  }
  if (/^[A-Za-z_][A-Za-z0-9_]*$/.test(expr) && !seen.has(expr)) {
    const rhs = getSingleAssignedRhs(body, expr);
    return rhs ? isSafeZipPathExpr(rhs, body, allowAbs, depth + 1, new Set([...seen, expr])) : false;
  }
  return false;
}

function isSafeZipFileTargetOk(body) {
  const calls = [...body.matchAll(/\bZipFile\s*\(/g)];
  if (!calls.length) return false;
  for (const m of calls) {
    const rawArg = extractFirstCallArg(body, m.index + m[0].length - 1);
    if (!rawArg) return false;
    const arg = rawArg.replace(/^file\s*=\s*/, "").trim();
    if (!isSafeZipPathExpr(arg, body, true, 0, new Set())) return false;
  }
  return true;
}

export const replaceDiagZipEntries = (text) => String(text ?? "").replace(DIAG_ZIP_ENTRY_REPL_RE, (_, a1, a2, b1, b2, c1, c2) => (
  a1 !== undefined ? `${a1}SAFE_DIAG_ZIP_ENTRY${a2}`
    : (b1 !== undefined ? `${b1}SAFE_DIAG_ZIP_ENTRY${b2}` : `${c1}SAFE_DIAG_ZIP_ENTRY${c2}`)
));

/** 校验纯 Python zipfile.ZipFile + .writestr 诊断包构造体（严禁注释伪装/非白名单导入/磁盘写/open/environ/别名/重绑定/HOME/敏感路径，且目标确为安全 .zip） */
export const isSafeDiagZipBuilderBody = (body) => {
  const raw = String(body ?? "");
  if (!raw) return false;
  const s = scanPyLex(raw, false);
  if (!s) return false;
  return Boolean(
    DIAG_ZIP_ENTRY_TEST_RE.test(s)
    && /\.writestr\s*\(/.test(s)
    && hasOnlyAllowedPyImports(s)
    && !DIAG_ZIP_FORBID_RE.test(s)
    && !DIAG_ZIP_ALIAS_FORBID_RE.test(s)
    && isSafeZipFileTargetOk(s),
  );
};

export const maskSafeDiagZipBuilderText = (body) => (isSafeDiagZipBuilderBody(body) ? replaceDiagZipEntries(body) : body);

/** 判断路径是否为本应用 4 个粗粒度非敏感容器前缀（包根、files、files/usr、files/home） */
export function isCoarseOwnContainerRoot(rootPath, ownPkgs) {
  if (typeof rootPath !== "string" || !rootPath.trim() || !ownPkgs?.size) return false;
  const canon = canonicalizeAndroidShortAlias(rootPath.trim().replace(/\\/g, "/")).replace(/\/+$/, "");
  const m = COARSE_OWN_CONTAINER_RE.exec(canon);
  return Boolean(m && ownPkgs.has(m[1].toLowerCase()));
}

/** 仅剥离本应用粗粒度非敏感容器根，100% 保留所有叶子敏感目录与自定义禁止根 */
export function filterLeafForbiddenRoots(forbiddenRoots, ownPkgs) {
  if (!Array.isArray(forbiddenRoots) || !forbiddenRoots.length) return [];
  if (!ownPkgs?.size) return forbiddenRoots.filter((r) => typeof r === "string" && r.trim());
  return forbiddenRoots.filter((r) => typeof r === "string" && r.trim() && !isCoarseOwnContainerRoot(r, ownPkgs));
}

function hasRootMention(text, root) {
  const cleanRoot = typeof root === "string" ? root.replace(/\/+$/, "") : "";
  if (!text || cleanRoot.length <= 8) return false;
  let from = 0;
  while (from < text.length) {
    const idx = text.indexOf(cleanRoot, from);
    if (idx < 0) return false;
    const prev = idx > 0 ? text[idx - 1] : "";
    const next = idx + cleanRoot.length < text.length ? text[idx + cleanRoot.length] : "";
    const prevOk = !prev || !/[A-Za-z0-9._-]/.test(prev) || /(?:^|[\s"'=:,;|&<>()`\[{@}])-[A-Za-z0-9]+$/.test(text.slice(Math.max(0, idx - 32), idx));
    const nextOk = !next || /[\/\s"'`;|&<>()\]}:,]/.test(next);
    if (prevOk && nextOk) return true;
    from = idx + 1;
  }
  return false;
}

function isProtectedBinMutatedInView(view, ownPkgs) {
  const hereBody = stripOwnShebangInHeredoc(extractHeredocBodies(view), ownPkgs);
  if (hereBody && (BYPASS_PROTECTED_BIN_RE.test(hereBody) || BYPASS_PROTECTED_BIN_RE.test(canonicalizeShortAliasesInText(normShellPathToken(hereBody))))) return true;
  const parseView = stripQuotedHeredocBodiesForParsing(view);
  if (tokenizeShell(parseView.trim()) === null) return true;
  const segs = collectShellSegments(parseView);
  if (!segs.length) return true;
  let sawInSegs = false;
  const taintedVars = new Set();
  for (let si = 0; si < segs.length; si++) {
    const seg = segs[si];
    for (let i = 0; i < seg.toks.length; i++) {
      if (i === seg.wrapperPayloadIdx) continue;
      const t = seg.toks[i], tn = canonicalizeShortAliasesInText(normShellPathToken(t));
      const tb = canonicalizeShortAliasesInText(expandShellBraceView(normShellPathToken(t)).text || "");
      const tf = (tn.includes("..") || tb.includes("..")) ? foldShellDotDot(tb || tn) : tn;
      if (![t, tn, tb, tf].some((s) => BYPASS_PROTECTED_BIN_RE.test(s))) continue;
      sawInSegs = true;
      if (isTokenRedirTarget(seg.toks, i) || />/.test(t)) return true;
      const assignM = /^([A-Za-z_][A-Za-z0-9_]*)=(.+)$/.exec(t);
      if (i < seg.hi) { if (assignM ? !DANGEROUS_ENV_ASSIGN_RE.test(t) && (taintedVars.add(assignM[1]), true) : isOwnTrustedRuntimeExe(t, ownPkgs)) continue; return true; }
      if (i === seg.hi) { if (isOwnTrustedRuntimeExe(t, ownPkgs)) continue; return true; }
      if (/^(?:export|declare|typeset|local|readonly)$/.test(seg.headBase) && assignM && !DANGEROUS_ENV_ASSIGN_RE.test(t)) { taintedVars.add(assignM[1]); continue; }
      if (LOADER_BIN_SAFE_RO_CMDS.has(seg.headBase) && isSafeRoPipeChain(segs, si, LOADER_BIN_SAFE_RO_CMDS)) continue;
      if (i > seg.hi && seg.prevOp !== "|" && isSafeRoPipeChain(segs, si, LOADER_BIN_SAFE_RO_CMDS) && isInlineInterpreterSeg(seg, false) && !isInterpMutatingSeg(seg, seg.args.join(" "))) continue;
      return true;
    }
  }
  const isAssignHead = (s) => /^(?:export|declare|typeset|local|readonly)$/.test(s.headBase);
  for (let pass = 0; pass < 4 && taintedVars.size; pass++) {
    let added = false;
    const propRe = new RegExp(`\\$\\{?(?:${[...taintedVars].join("|")})(?=$|[}\\/\\s"'\`;|&<>):-])`);
    for (const seg of segs) for (let k = 0; k < seg.toks.length; k++) {
      if (k === seg.wrapperPayloadIdx || !(k < seg.hi || isAssignHead(seg))) continue;
      const m = /^([A-Za-z_][A-Za-z0-9_]*)=(.+)$/.exec(seg.toks[k]);
      if (m && !taintedVars.has(m[1]) && propRe.test(m[2])) { taintedVars.add(m[1]); added = true; }
    }
    if (!added) break;
  }
  if (taintedVars.size) {
    const vSrc = [...taintedVars].join("|"), varRe = new RegExp(`(?:\\$\\{?(?:${vSrc})(?=$|[}\\/\\s"'\`;|&<>):-])|\\b(?:environ|process\\.env|ENV|getenv)[^\\n;]{0,40}\\b(?:${vSrc})\\b)`);
    for (let si = 0; si < segs.length; si++) {
      const seg = segs[si], isAsgn = isAssignHead(seg), pipeOk = isSafeRoPipeChain(segs, si, LOADER_BIN_SAFE_RO_CMDS);
      const isRo = (LOADER_BIN_SAFE_RO_CMDS.has(seg.headBase) || ((READ_ONLY_ALLOW.has(seg.headBase) || RO_OWN_WS_CMDS.has(seg.headBase)) && !isRgPre(seg.headBase, seg.args))) && pipeOk;
      const isRoInterp = seg.prevOp !== "|" && pipeOk && isInlineInterpreterSeg(seg, false) && !isInterpMutatingSeg(seg, seg.args.join(" "));
      for (let i = 0; i < seg.toks.length; i++) {
        if (i === seg.wrapperPayloadIdx || !varRe.test(seg.toks[i])) continue;
        const t = seg.toks[i], isRedir = isTokenRedirTarget(seg.toks, i) || />/.test(t);
        if ((i < seg.hi || isAsgn) && /^[A-Za-z_][A-Za-z0-9_]*=/.test(t) && !isRedir) continue;
        if (isRedir || (!isRo && !isRoInterp)) return true;
      }
    }
  }
  return !sawInSegs;
}

function hasBulkHomeSweepInView(view) {
  for (const seg of collectShellSegments(stripQuotedHeredocBodiesForParsing(view))) {
    if (!BULK_HOME_SWEEP_CMDS.has(seg.headBase)) continue;
    for (const a of seg.args) {
      const raw = String(a || "").trim().replace(/\\/g, "/"), eq = raw.indexOf("=");
      const cands = [raw, ...(eq > 0 ? [raw.slice(eq + 1)] : []), ...(raw.startsWith("-C") && raw.length > 2 ? [raw.slice(2)] : [])];
      if (cands.some((c) => EXACT_HOME_TOK_RE.test(c) || EXACT_HOME_TOK_RE.test(canonicalizeShortAliasesInText(normShellPathToken(c)).replace(/\/+$/, "")))) return true;
    }
  }
  return false;
}

/** 全部放行模式单层黑名单判定（零粗粒度容器遮蔽，直检跨包/私有目录/凭据/受保护二进制写/批量主目录打包/叶子禁止根） */
export function matchesBypassPrivateBlacklist(views, { ownPkgs, leafForbiddenRoots = [], hasMutatingOp = false, isBypassPureRo = false, isCommand = true, forceMutating = false } = {}) {
  const leafCands = [];
  for (const r of Array.isArray(leafForbiddenRoots) ? leafForbiddenRoots : []) {
    if (typeof r !== "string" || r.length <= 8) continue;
    const normR = canonicalizeShortAliasesInText(normShellPathToken(r.replace(/\\/g, "/")).replace(/\/+$/, ""));
    if (isBypassPureRo && !hasMutatingOp && (isBypassSafeReadOnlyConfigPath(r, ownPkgs) || isBypassSafeReadOnlyConfigPath(normR, ownPkgs))) continue;
    for (const rc of new Set([r.replace(/\/+$/, ""), ...(normR.length > 8 ? expandAndroidDataAliases(normR) : [])])) if (rc.length > 8) leafCands.push(rc);
  }
  let sawProtectedBin = false;
  for (const v of Array.isArray(views) ? views : []) {
    if (!v) continue;
    OTHER_PKG_PATH_RE.lastIndex = 0;
    for (let m; (m = OTHER_PKG_PATH_RE.exec(v)) !== null;) {
      if (!ownPkgs?.size || !ownPkgs.has(m[1].toLowerCase())) return { reason: "CROSS_APP_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
    }
    if (BYPASS_PRIV_STORAGE_RE.test(v)) return { reason: "SENSITIVE_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
    if (forceMutating && BYPASS_GIT_HOOK_CFG_RE.test(v)) return { reason: "GIT_HOOK_OR_CONFIG_MUTATION", tag: "sensitive_path" };
    if (BYPASS_PROTECTED_BIN_RE.test(v)) {
      if (forceMutating) return { reason: "SENSITIVE_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
      sawProtectedBin = true;
    }
    if (leafCands.some((rc) => hasRootMention(v, rc))) return { reason: "SENSITIVE_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
  }
  const rawView = (Array.isArray(views) && views[0]) || "";
  if (isCommand && sawProtectedBin && isProtectedBinMutatedInView(rawView, ownPkgs)) return { reason: "SENSITIVE_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
  if (isCommand && rawView && hasBulkHomeSweepInView(rawView)) return { reason: "SENSITIVE_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
  return null;
}

/** 全部放行模式（对齐 HachiNeo 兜底基线）：识别跨应用/私有存储/叶子禁止根/cd 与 ../ 敏感穿越/篡改 .git hooks 红线（一律只弹窗，绝不静默拒绝） */
export function findBypassExtraRedLine(ccViews, parseRaw, { ownPkgs, effectiveCwd = "", hasMutatingOp = false, isBypassPureRo = false, leafForbiddenRoots = [] } = {}) {
  const blHit = matchesBypassPrivateBlacklist(ccViews, { ownPkgs, leafForbiddenRoots, hasMutatingOp, isBypassPureRo });
  if (blHit) return blHit;
  const base = effectiveCwd ? canonicalizeShortAliasesInText(effectiveCwd.replace(/\\/g, "/")).replace(/\/+$/, "") : "";
  const homeDir = (/^(\/data\/(?:user(?:_de)?\/\d+|data)\/[^/]+\/files\/home)(?:\/|$)/i.exec(base)?.[1])
    || canonicalizeShortAliasesInText(String(process.env.CCAPP_HOME || process.env.HOME || "").replace(/\\/g, "/")).replace(/\/+$/, "");
  const homeAliases = homeDir ? expandAndroidDataAliases(homeDir) : [];
  const isHomeDir = (p) => Boolean(p && (homeAliases.includes(p) || EXACT_HOME_TOK_RE.test(p)));
  const checkRes = (rawRes, segIsSafeRoBin = false) => {
    const res = canonicalizeShortAliasesInText(rawRes);
    const pm = BYPASS_OTHER_PKG_HEAD_RE.exec(res);
    if (pm && (!ownPkgs?.size || !ownPkgs.has(pm[1].toLowerCase()))) return { reason: "CROSS_APP_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
    if (isBypassPureRo && !hasMutatingOp && isBypassSafeReadOnlyConfigPath(res, ownPkgs)) return null;
    if (BYPASS_PRIV_STORAGE_RE.test(res) || BYPASS_DOTDOT_SENS_RE.test(res) || (!segIsSafeRoBin && BYPASS_PROTECTED_BIN_RE.test(res))) return { reason: "SENSITIVE_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
    if (hasMutatingOp && (BYPASS_DOTDOT_MUT_RE.test(res) || BYPASS_GIT_HOOK_CFG_RE.test(res))) return { reason: "SENSITIVE_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
    return matchesBypassPrivateBlacklist([res], { ownPkgs, leafForbiddenRoots, hasMutatingOp, isBypassPureRo, isCommand: false });
  };
  const resolveRel = (dir, tok) => {
    const t = canonicalizeShortAliasesInText(String(tok || "").replace(/\\/g, "/"));
    if (!t) return "";
    if (t === "~" || t === "$HOME" || t === "${HOME}") return homeDir || "";
    if (t.startsWith("~/")) return homeDir ? canonicalizeShortAliasesInText(path.posix.resolve(homeDir, t.slice(2))) : "";
    if (/^\$\{?HOME\}?\//.test(t)) return homeDir ? canonicalizeShortAliasesInText(path.posix.resolve(homeDir, t.replace(/^\$\{?HOME\}?\//, ""))) : "";
    if (t.startsWith("/")) return canonicalizeShortAliasesInText(path.posix.normalize(t)).replace(/\/+$/, "") || "/";
    return dir ? canonicalizeShortAliasesInText(path.posix.resolve(dir, t)).replace(/\/+$/, "") || "/" : "";
  };
  for (const v of ccViews) {
    if (!v) continue;
    if (hasMutatingOp && BYPASS_GIT_HOOK_CFG_RE.test(v)) return { reason: "GIT_HOOK_OR_CONFIG_MUTATION", tag: "sensitive_path" };
    if (base && v.includes("../")) {
      BYPASS_DOTDOT_LIT_RE.lastIndex = 0;
      for (let m; (m = BYPASS_DOTDOT_LIT_RE.exec(v)) !== null;) { const hit = checkRes(path.posix.resolve(base, m[0])); if (hit) return hit; }
    }
  }
  let curDir = base, prevDir = base, deferredSensHit = null;
  const segs = collectShellSegments(stripQuotedHeredocBodiesForParsing(ccViews[0] || parseRaw || ""));
  for (let si = 0; si < segs.length; si++) {
    const seg = segs[si];
    if (seg.headBase === "cd" || seg.headBase === "pushd") {
      const target = seg.args.find((a) => a && a !== "--" && (a === "-" || !a.startsWith("-"))) || "";
      const nextDir = !target ? homeDir : (target === "-" ? prevDir : resolveRel(curDir, target));
      if (nextDir) {
        const pm = BYPASS_OTHER_PKG_HEAD_RE.exec(nextDir);
        if (pm && (!ownPkgs?.size || !ownPkgs.has(pm[1].toLowerCase()))) return { reason: "CROSS_APP_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
        if (BYPASS_SENS_CD_RE.test(nextDir)) deferredSensHit ||= { reason: "SENSITIVE_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
        prevDir = curDir; curDir = nextDir;
      }
      continue;
    }
    let segDir = "";
    const segIsSafeRoBin = LOADER_BIN_SAFE_RO_CMDS.has(seg.headBase) && isSafeRoPipeChain(segs, si, LOADER_BIN_SAFE_RO_CMDS);
    for (let i = 0; i < seg.toks.length; i++) {
      if (i === seg.wrapperPayloadIdx) continue;
      const t = seg.toks[i];
      const dirArg = ((t === "-C" || t === "--directory" || t === "--chdir") && i + 1 < seg.toks.length) ? seg.toks[i + 1]
        : (t.startsWith("--directory=") ? t.slice(12) : (t.startsWith("--chdir=") ? t.slice(8) : (t.startsWith("-C") && t.length > 2 ? t.slice(2) : "")));
      if (dirArg) {
        const dRes = resolveRel(curDir, dirArg);
        if (dRes) {
          const pm = BYPASS_OTHER_PKG_HEAD_RE.exec(dRes);
          if (pm && (!ownPkgs?.size || !ownPkgs.has(pm[1].toLowerCase()))) return { reason: "CROSS_APP_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
          if (BYPASS_SENS_CD_RE.test(dRes)) deferredSensHit ||= { reason: "SENSITIVE_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
          segDir = dRes;
        }
      }
      const effDir = segDir || curDir;
      const shouldResolveRel = Boolean(effDir && (segDir || curDir !== base || isHomeDir(effDir) || /^\/data\/(?:user(?:_de)?\/\d+|data)\/[^/]+\/files\/usr(?:\/|$)/i.test(effDir)));
      if (!shouldResolveRel) continue;
      const redirM = /^\d*(?:>\||&?>>?|<>|<)(.+)$/.exec(t), prevIsRedir = i > 0 && /^\d*(?:>\||&?>>?|<>|<)$/.test(seg.toks[i - 1]);
      const isInline = INTERP_WRITE_CMDS.has(seg.headBase) && i > seg.hi && !t.startsWith("-");
      const cands = redirM ? [redirM[1]] : (prevIsRedir ? [t] : (isInline ? extractTokenPathParts(t, { isInlineCodeTok: true }) : (i > seg.hi && !/^--?[A-Za-z0-9_-]+$/.test(t) && !/^\d*(?:>\||&?>>?|<>|<<-?|<<<|<)$/.test(t) ? [t, ...(t.includes("=") ? [t.slice(t.indexOf("=") + 1)] : [])] : [])));
      for (const c of cands) {
        if (!c || /^[a-z][a-z0-9+.-]*:\/\//i.test(c)) continue;
        const res = resolveRel(effDir, c);
        if (!res) continue;
        if (BULK_HOME_SWEEP_CMDS.has(seg.headBase) && isHomeDir(res)) deferredSensHit ||= { reason: "SENSITIVE_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
        const hit = checkRes(res, segIsSafeRoBin);
        if (hit) { if (hit.reason === "CROSS_APP_PRIVATE_DATA_ACCESS") return hit; deferredSensHit ||= hit; }
        if ((c === ".." || c.includes("..")) && BYPASS_SENS_CD_RE.test(res)) deferredSensHit ||= { reason: "SENSITIVE_PRIVATE_DATA_ACCESS", tag: "sensitive_path" };
      }
    }
  }
  return deferredSensHit;
}

/** 识别本机设备控制与 DroidHand MCP 配置（含重命名、shell 包装与私有套接字环境变量注入） */
export function isDeviceMcpServerConfig(name, cfg) {
  const n = String(name || "").trim().toLowerCase();
  if (n === "device" || n === "droidhand") return true;
  if (!cfg || typeof cfg !== "object") return false;
  const devRe = /(?:device-mcp\.mjs|droidhand(?:_mcp)?\.py)\b/i;
  if (typeof cfg.command === "string" && devRe.test(cfg.command)) return true;
  if (Array.isArray(cfg.args) && cfg.args.some((a) => devRe.test(String(a || "")))) return true;
  const envVars = cfg.envVars || cfg.env_vars;
  if (Array.isArray(envVars) && envVars.some((k) => String(k || "").trim() === "CCAPP_PRIV_SOCK")) return true;
  if (Array.isArray(cfg.env) && cfg.env.some((e) => String(e?.name || "").trim() === "CCAPP_PRIV_SOCK")) return true;
  return Boolean(cfg.env && typeof cfg.env === "object" && Object.prototype.hasOwnProperty.call(cfg.env, "CCAPP_PRIV_SOCK"));
}
