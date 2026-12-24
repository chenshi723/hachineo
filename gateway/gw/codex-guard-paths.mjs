// ─────────────────────────────────────────────────────────────────────
//  codex-guard-paths.mjs —— Codex 守卫内核路径解析、execCwd 与命令路径令牌守卫（L1）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import {
  SAFE_INSPECT_CMDS, SEG_SHELL_CMDS, advanceSegmentHead, collectShellSegments, expandBraceVariants,
  expandWrapperScanTokens, extractHeredocBodies, extractTokenPathParts,
  findReadOnlySearchPatternIndices, findSafeGitMessageIndices, findShellCommandOperand, isDotDot,
  isRgPre, isTokenRedirTarget, normShellPathToken, parseGitCliInfo,
  splitShellSegmentsWithOps, stripQuotedHeredocBodiesForParsing, stripSafeHeredocBodies,
  tokenizeShell,
} from "./codex-guard-shell.mjs";
import {
  ANDROID_DATA_FULL_RE, ANDROID_DATA_PREFIX_RE, ANDROID_INTERNAL_NORM_RE, ANDROID_PKG_PATH_RE,
  ANDROID_SENSITIVE_SEG_RE, BIDI_OR_ZW_RE, CODEX_HOME_VAR_SRC, FORBIDDEN_AUTO_WRAPPERS, HARMLESS_POSIX_DEV_RE,
  INTERP_WRITE_CMDS, OWN_PRIV_APP_DIRS_SRC, READ_ONLY_ALLOW, SHARED_STORAGE_PRIVATE_RE, SYSTEM_FORBIDDEN_ROOTS,
  WRITE_OP_RE, canonicalizeAndroidShortAlias, collectOwnRuntimePkgs, expandAndroidDataAliases,
  extractUnquotedRedirectInfo, hasSensitiveWrite, isOwnAppTmpPath, isOwnAppUsrPath,
  isOwnRuntimeInstallTarget, isOwnTmpAncestor, isOwnTrustedRuntimeExe,
  isOwnUsrReadOrEnvSafeInCommand, isOwnWsReadOnlyTargetInCommand, isRuntimeExeSafeInCommand,
  isSafeReadOnlyArchiveInspect, isSafeReadOnlyFind, isSafeReadOnlySed, isSafeSharedStoragePath,
  isSafeTmpPath, scanSedScript, stripHarmlessRedirects, stripOwnShebangInHeredoc,
} from "./codex-guard-rules.mjs";
import { filterLeafForbiddenRoots } from "./codex-guard-bypass-redline.mjs";

const EXEC_CWD_SENSITIVE_SEG_RE = /(?:^|\/)\.git(?:\/|$)/i;
const ANDROID_DATA_ABS_PREFIX_RE = /^\/data\/(?:user(?:_de)?(?:\/\d+)?|data)(?:\/|$)/i;
const BYPASS_EXEC_CWD_OWN_PRIV_RE = new RegExp(`^\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^/]+\\/(?:(?:${OWN_PRIV_APP_DIRS_SRC})(?:\\/|$)|files\\/(?:(?:app|gw|bin|\\.priv|loader-bin|usr\\/(?:glibc\\/)?bin)(?:\\/|$)|home\\/(?:\\.(?:codex|codnexture|claude|gemini|ssh|gnupg|aws)|\\.ccapp-[^/]+)(?:\\/|$)))`, "i");
const EXEC_CWD_CTRL_RE = /[\x00-\x1F\x7F]/;
const CODEX_HOME_PFX_RE = /^\$(?:CODEX_HOME|\{CODEX_HOME\})(?=$|\/)/;
const CODEX_HOME_REF_RE = new RegExp(CODEX_HOME_VAR_SRC);

const pathMatchesRoot = (cand, roots) => roots.some((r) => cand === r || (r === "/" ? cand.startsWith("/") : cand.startsWith(`${r}/`)));
const denyHit = (reason, tag = "sensitive_path") => ({ decision: "deny", reason, tag, severity: "critical" });
const promptHitOf = (reason, tag = "sensitive_path") => ({ decision: "prompt", reason, tag, severity: "high" });
const normPosix = (p, base = "") => (p.startsWith("/") ? path.posix.normalize(p) : path.posix.resolve(base, p)).replace(/\/+$/, "") || "/";

function resolveRealpathAncestor(absPath) {
  let probe = absPath;
  const tail = [];
  for (let i = 0; i < 64; i++) {
    try {
      const real = fs.realpathSync.native(probe);
      return (tail.length ? path.posix.join(real, ...tail.reverse()) : real).replace(/\/+$/, "") || "/";
    } catch (err) {
      if (err && (err.code === "ENOENT" || err.code === "ENOTDIR" || err.code === "ENAMETOOLONG")) {
        const p = path.posix.dirname(probe);
        if (p === probe) break;
        tail.push(path.posix.basename(probe));
        probe = p;
        continue;
      }
      break;
    }
  }
  return absPath;
}

function isAndroidOsRootSymlink(linkPath, target) {
  if ((linkPath === "/data/user/0" && target === "/data/data") || (linkPath === "/etc" && target === "/system/etc")
    || (linkPath === "/sdcard" && target.startsWith("/storage/")) || (linkPath === "/storage/self/primary" && target.startsWith("/storage/emulated/"))
    || (linkPath === "/tmp" && (target === "private/tmp" || target === "/private/tmp"))) return true;
  const m = /^(\/data\/(?:user\/\d+|data)\/([^/]+))\/(?:(hom|hm|homelink\d*)|(us|u|usrlink\d*))$/.exec(linkPath);
  if (!m) return false;
  const want = m[3] ? "files/home" : "files/usr", normT = (target.startsWith("/") ? path.posix.normalize(target) : path.posix.resolve(m[1], target)).replace(/\/+$/, "");
  return normT === `${m[1]}/${want}` || normT === `/data/data/${m[2]}/${want}` || normT === `/data/user/0/${m[2]}/${want}`;
}

const ANDROID_OS_PARENT_DIRS = new Set(["/data", "/data/data", "/data/user", "/data/user/0", "/data/user_de", "/data/user_de/0", "/storage", "/storage/emulated", "/storage/self", "/sdcard/Android", "/tmp"]);

export function resolveKernelPath(rawPath, baseRoot) {
  const visited = [], pushSegs = (str) => str.split("/").filter((s) => s && s !== ".");
  const initBase = baseRoot ? resolveRealpathAncestor(path.posix.normalize(baseRoot).replace(/\/+$/, "") || "/") : "/";
  let cur = rawPath.startsWith("/") ? "/" : initBase, symlinksFollowed = 0, nonOsSymlinks = 0, resolveError = false, steps = 0;
  const queue = pushSegs(rawPath);
  while (queue.length > 0 && steps++ < 4096) {
    const seg = queue.shift();
    if (seg === "..") { visited.push(cur); cur = path.posix.dirname(cur); visited.push(cur); continue; }
    const next = cur === "/" ? `/${seg}` : `${cur}/${seg}`;
    try {
      const st = fs.lstatSync(next);
      if (st.isSymbolicLink()) {
        if (++symlinksFollowed > 40) { resolveError = true; break; }
        const target = fs.readlinkSync(next);
        if (!isAndroidOsRootSymlink(next, target)) { nonOsSymlinks++; if (cur !== "/") visited.push(cur); }
        if (target.startsWith("/")) cur = "/";
        queue.unshift(...pushSegs(target));
        continue;
      }
      cur = next;
    } catch (err) {
      if (err && (err.code === "ENOENT" || err.code === "ENOTDIR" || err.code === "ENAMETOOLONG" || err.code === "EINVAL"
        || ((err.code === "EACCES" || err.code === "EPERM") && ANDROID_OS_PARENT_DIRS.has(next)))) cur = next;
      else { resolveError = true; cur = next; }
    }
  }
  if (steps >= 4096) resolveError = true;
  const finalPath = resolveRealpathAncestor(cur).replace(/\/+$/, "") || "/";
  visited.push(finalPath);
  return { finalPath, visited: [...new Set(visited)], followedSymlink: nonOsSymlinks > 0, resolveError };
}

function normalizeRootSet(list) {
  const out = new Set();
  for (const raw of Array.isArray(list) ? list : []) {
    if (typeof raw !== "string" || !raw.trim()) continue;
    const lex = path.posix.normalize(normShellPathToken(raw).replace(/\\/g, "/")).replace(/\/+$/, "") || "/";
    for (const a of expandAndroidDataAliases(lex)) out.add(a);
    for (const a of expandAndroidDataAliases(resolveRealpathAncestor(lex))) out.add(a);
  }
  return [...out];
}

const buildEffectiveForbiddenSet = (forbiddenRoots, authorizedRoots, exempt) => [...new Set([
  ...normalizeRootSet(SYSTEM_FORBIDDEN_ROOTS),
  ...normalizeRootSet(Array.isArray(forbiddenRoots) ? forbiddenRoots : []).filter((f) => !exempt || !authorizedRoots.some((a) => a !== f && a.startsWith(`${f}/`))),
])];

function collectSafeAndroidRoots({ cwd = "", workspaceRoot = "", addDirs = [], fallbackWorkspace = "" } = {}) {
  const explicit = [workspaceRoot, cwd, ...(Array.isArray(addDirs) ? addDirs : [])].filter((c) => typeof c === "string" && c.trim().length > 0);
  // 仅当调用方三者均未传时才回退默认工作区；若已传根但无一在 /data/(user|data) 下则 Fail-Closed 返回空集
  const candidates = explicit.length > 0 ? explicit : [String(fallbackWorkspace || process.env.CCAPP_WORKSPACE || "").trim()].filter(Boolean);
  const roots = new Set();
  for (const cand of candidates) {
    const raw = cand.trim().replace(/\\/g, "/");
    if (!/^\/data\/(?:user(?:_de)?\/\d+|data)\//i.test(raw) || isDotDot(raw)) continue;
    const norm = canonicalizeAndroidShortAlias(raw);
    if (!/^\/data\/(?:user(?:_de)?\/\d+|data)\/[^/]+\/files\/home\/[^/]+(?:\/|$)/.test(norm) || ANDROID_INTERNAL_NORM_RE.test(norm) || ANDROID_SENSITIVE_SEG_RE.test(norm)) continue;
    for (const a of expandAndroidDataAliases(norm)) roots.add(a);
  }
  return [...roots];
}

const HEREDOC_ANDROID_DATA_LITERAL_RE = /(?<=['"])\/data\/(?:user(?:_de)?\/\d+|data)\/[^"'`\r\n;|<>()]+(?=['"])|\/data\/(?:user(?:_de)?\/\d+|data)\/[^\s"'`;|&<>()]+/gi;
const HEREDOC_SENSITIVE_LITERAL_RE = /(?<=['"])\/data\/(?:user(?:_de)?\/\d+|data)\/[^"'`\r\n;|<>()]+(?=['"])|\/data\/(?:user(?:_de)?\/\d+|data)\/[^\s"'`;|&<>()]+|(?:^|(?<=[\s"'`=(,:{\[]))(?:\/(?:etc|system|vendor|apex|proc|sys|dev)(?:\/[^\s"'`;|&<>()[\]{},]*)?(?=$|[\s"'`;|&<>(),:[\]{}])|~\/[^\s"'`;|&<>()[\]{}]+|\$\{?CODEX_HOME\}?(?:\/[^\s"'`;|&<>()[\]{}]*)?|\/(?:sdcard|storage\/(?:emulated\/\d+|self\/primary|[0-9a-f]{4}-[0-9a-f]{4}))\/android\/(?:data|obb)(?:\/[^\s"'`;|&<>()[\]{}]*)?|(?:\.\.\/)+[^\s"'`;|&<>()[\]{}]*)/gi;
const REL_ASSET_SENS_RE = /(?:\.(?:codex|claude|codnexture|ssh|gnupg|aws|env|bashrc|profile|zshrc|(?:bash|zsh|sh)_history|gateway-token|credentials|ccapp-|git\/(?:hooks|config))|ccapp-|auth\.json|api-providers|shared_prefs|databases|app_webview|\/files\/(?:app|gw|bin|\.priv)|\.(?:key|pem|keystore|jks|p12|pfx)(?:$|[/?#]))/i;

function isInsideOpenMarkupTag(str, offset) {
  const before = str.slice(Math.max(0, offset - 512), offset), lt = before.lastIndexOf("<");
  return lt >= 0 && before.indexOf(">", lt + 1) < 0 && /^<[A-Za-z_][A-Za-z0-9_.:-]*[\s/]/.test(before.slice(lt));
}

function isQuotedMarkupAttrSnippet(str, off, end) {
  const oq = off > 0 ? str[off - 1] : "";
  if ((oq !== "'" && oq !== '"' && oq !== "`") || (oq === '"' && off >= 2 && str[off - 2] === "\\")) return false;
  let i = end;
  while (i < str.length && (str[i] === " " || str[i] === "\t" || str[i] === "/" || str[i] === ">")) i++;
  return i < str.length && str[i] === oq;
}

function stripBenignRelAssetRefs(str, baseDir, inAuth) {
  if (!str || !str.includes("../")) return str;
  const ok = (rel) => {
    const clean = rel ? rel.split(/[?#]/)[0] : "";
    if (!clean || REL_ASSET_SENS_RE.test(rel) || REL_ASSET_SENS_RE.test(clean) || /(?:^|\/)(?:\.[^/.]|(?:etc|system|vendor|apex|proc|sys|dev)(?:\/|$))/i.test(clean)) return false;
    if (!baseDir) return true;
    const k = resolveKernelPath(clean, baseDir);
    if (k.resolveError || k.followedSymlink) return false;
    for (const c of [...new Set([...k.visited, k.finalPath].flatMap(expandAndroidDataAliases))]) {
      if (ANDROID_INTERNAL_NORM_RE.test(c) || ANDROID_SENSITIVE_SEG_RE.test(c) || pathMatchesRoot(c, SYSTEM_FORBIDDEN_ROOTS) || /^\/data(?:\/(?:user(?:_de)?(?:\/\d+)?|data)(?:\/[^/]+(?:\/files)?)?)?$/i.test(c)) return false;
    }
    if (!inAuth(k.finalPath)) { try { if (fs.existsSync(k.finalPath)) return false; } catch { return false; } }
    return true;
  };
  return str
    .replace(/(\b(?:Target|href|src)\s*=\s*)(\\"|\\'|["'])(\.\.\/[^"'<>\\]{1,256})\2/gi, (m, pfx, q, v, off) => ((isInsideOpenMarkupTag(str, off) || isQuotedMarkupAttrSnippet(str, off, off + m.length)) && ok(v) ? `${pfx}${q}REL_ASSET${q}` : m))
    .replace(/(\burl\s*\(\s*)(\\"|\\'|["']?)(\.\.\/[^"')\\]{1,256})\2(\s*\))/gi, (m, pfx, q, v, sfx) => (ok(v) ? `${pfx}${q}REL_ASSET${q}${sfx}` : m));
}

const isCwdInOwnWs = (explicitList, ownWsRoots) => Boolean(ownWsRoots.length && explicitList.length && explicitList.some((r) => expandAndroidDataAliases(normPosix(r)).some((a) => pathMatchesRoot(a, ownWsRoots))));

function isRelPartSymlink(base, relPart) {
  if (!base || !relPart || /[\n\r\0]/.test(relPart)) return false;
  const segs = relPart.split("/").filter((s) => s && s !== ".");
  if (!segs.length || segs.some((s) => Buffer.byteLength(s) > 255)) return false;
  let cur = base;
  for (const s of segs) {
    cur = path.posix.join(cur, s);
    try { if (fs.lstatSync(cur).isSymbolicLink()) return true; } catch { /* 路径段不存在或不可达视为非软链 */ break; }
  }
  return false;
}

function collectOwnFallbackWsRoots({ workspaceRoot = "", cwd = "", fallbackWorkspace = "" } = {}) {
  if (typeof fallbackWorkspace !== "string" || !fallbackWorkspace.trim()) return [];
  const explicitOwnPkgs = new Set();
  for (const p of [workspaceRoot, cwd]) { const m = typeof p === "string" ? ANDROID_PKG_PATH_RE.exec(p.trim().replace(/\\/g, "/")) : null; if (m) explicitOwnPkgs.add(m[1].toLowerCase()); }
  const fbNorm = canonicalizeAndroidShortAlias(fallbackWorkspace.trim().replace(/\\/g, "/")), fbPkgM = ANDROID_PKG_PATH_RE.exec(fbNorm);
  if (!fbPkgM || (explicitOwnPkgs.size > 0 && !explicitOwnPkgs.has(fbPkgM[1].toLowerCase())) || !/^\/data\/(?:user(?:_de)?\/\d+|data)\/[^/]+\/files\/home\/[^/]+(?:\/|$)/.test(fbNorm) || isDotDot(fbNorm) || ANDROID_INTERNAL_NORM_RE.test(fbNorm) || ANDROID_SENSITIVE_SEG_RE.test(fbNorm)) return [];
  return normalizeRootSet([fallbackWorkspace]);
}

/** 检测写入非授权 /data/(user|data) 路径（含 bash -c -- / 嵌套子壳 / 花括号展开 / 安全 Heredoc 脱敏） */
export function hasDisallowedAndroidDataWrite(raw, opts) {
  const masked = stripSafeHeredocBodies(String(raw ?? ""));
  const cleanRaw = stripHarmlessRedirects(masked), normRaw = normShellPathToken(cleanRaw);
  if (!WRITE_OP_RE.test(cleanRaw) && !WRITE_OP_RE.test(normRaw)) return false;
  const parseMasked = stripQuotedHeredocBodiesForParsing(masked);
  const toks = tokenizeShell(parseMasked.trim());
  if (!toks) return ANDROID_DATA_PREFIX_RE.test(normRaw) || ANDROID_DATA_PREFIX_RE.test(masked);
  const candidates = []; let failClosed = false;
  const scanSeg = (rawSeg) => {
    const seg = normShellPathToken(rawSeg).trim(); if (!seg) return;
    const re = new RegExp(ANDROID_DATA_PREFIX_RE.source, "gi"), starts = [];
    for (let m; (m = re.exec(seg)) !== null;) starts.push(m.index);
    for (let i = 0; i < starts.length; i++) {
      const sub = seg.slice(starts[i], i + 1 < starts.length ? starts[i + 1] : seg.length).trim().replace(/["'`\]})]+$/, "");
      if (!ANDROID_DATA_FULL_RE.test(sub) || isDotDot(sub)) { failClosed = true; return; }
      candidates.push(sub);
    }
  };
  const scanTok = (tok) => {
    for (const v of expandBraceVariants(tok, 32).variants) {
      if (!/[\n\r;()'`"]/.test(v)) { scanSeg(v); for (const part of v.split(/[\n\r=>:,;|&<()`]+/)) scanSeg(part); }
      else for (const seg of v.split(/["'`\n\r=>:,;|&<()[\]{}]+/)) {
        const t = seg.trim(); if (!t) continue;
        if (/^(?:\/[^\s]|~\/|\.\.?\/)/.test(t) && !/\s\//.test(t)) scanSeg(t); else for (const part of t.split(/\s+/)) scanSeg(part);
      }
    }
  };
  for (const seg of collectShellSegments(parseMasked)) {
    const redir = extractUnquotedRedirectInfo(seg.rawToks, seg.wrapperPayloadIdx);
    const roNonRedir = seg.nextOp !== "|" && ((seg.headBase === "echo" || seg.headBase === "printf") || (!isRgPre(seg.headBase, seg.args) && READ_ONLY_ALLOW.has(seg.headBase)) || isSafeReadOnlyFind(seg.headBase, seg.args) || isSafeReadOnlySed(seg.headBase, seg.args) || isSafeReadOnlyArchiveInspect(seg.headBase, seg.args));
    if (roNonRedir) { if (seg.toks[seg.hi]?.includes("/")) scanTok(seg.toks[seg.hi]); for (const t of redir.targets) scanTok(t); continue; }
    for (let i = 0; i < seg.rawToks.length; i++) if (i !== seg.wrapperPayloadIdx) scanTok(seg.toks[i]);
  }
  const ownPkgs = collectOwnRuntimePkgs(opts);
  if (parseMasked !== masked) {
    const body = stripOwnShebangInHeredoc(extractHeredocBodies(masked), ownPkgs);
    if (body) for (const m of body.matchAll(HEREDOC_ANDROID_DATA_LITERAL_RE)) scanSeg(m[0]);
  }
  if (failClosed) return true;
  if (!candidates.length) return false;
  const safeRoots = collectSafeAndroidRoots(opts);
  const ownWsRoots = opts?.isBypass ? collectOwnFallbackWsRoots(opts) : [];
  const explicitList = [opts?.workspaceRoot, opts?.cwd, ...(Array.isArray(opts?.addDirs) ? opts.addDirs : [])].filter((x) => typeof x === "string" && x.trim());
  const cwdInOwnWs = isCwdInOwnWs(explicitList, ownWsRoots);
  for (const rawPath of new Set(candidates)) {
    if (isDotDot(rawPath)) return true;
    const norm = canonicalizeAndroidShortAlias(rawPath);
    if (ANDROID_SENSITIVE_SEG_RE.test(norm)) return true;
    if (isOwnAppTmpPath(rawPath, ownPkgs)) continue;
    if (isOwnTrustedRuntimeExe(rawPath, ownPkgs) && isRuntimeExeSafeInCommand(masked, rawPath)) continue;
    if (isOwnAppUsrPath(rawPath, ownPkgs) && !hasSensitiveWrite(masked, ownPkgs) && isOwnUsrReadOrEnvSafeInCommand(masked, rawPath, ownPkgs)) continue;
    if (ownWsRoots.length && ownWsRoots.some((r) => norm === r || norm.startsWith(`${r}/`)) && (cwdInOwnWs || isOwnWsReadOnlyTargetInCommand(masked, rawPath, ownPkgs))) continue;
    if (!ANDROID_DATA_FULL_RE.test(norm) || ANDROID_INTERNAL_NORM_RE.test(norm)) return true;
    if (!safeRoots.length || !safeRoots.some((r) => norm === r || norm.startsWith(`${r}/`))) return true;
  }
  return false;
}

export function inspectExecutionCwd(execCwd, { workspaceRoot = "", cwd = "", addDirs = [], forbiddenRoots = [], fallbackWorkspace = "", isBypass = false } = {}) {
  if (execCwd === undefined || execCwd === null || execCwd === "") return null;
  if (typeof execCwd !== "string") return denyHit("EXEC_CWD_INVALID_TYPE", "obfuscation");
  if (EXEC_CWD_CTRL_RE.test(execCwd) || BIDI_OR_ZW_RE.test(execCwd)) return denyHit("EXEC_CWD_INVALID_CHAR", "obfuscation");
  if (!execCwd.trim()) return denyHit("EXEC_CWD_WHITESPACE_ONLY", "obfuscation");
  const baseRoot = String(workspaceRoot || cwd || fallbackWorkspace || "").trim().replace(/\\/g, "/");
  if (!execCwd.startsWith("/") && !baseRoot) return denyHit("EXEC_CWD_RELATIVE_UNBOUND");
  const kernel = resolveKernelPath(execCwd, baseRoot);
  if (kernel.resolveError) return denyHit("EXEC_CWD_RESOLVE_FAILED");
  const rawLexical = normPosix(execCwd, baseRoot), norm = normShellPathToken(execCwd).replace(/\\/g, "/").trim();
  const normLexical = norm ? normPosix(norm, baseRoot) : rawLexical, hasDotDot = isDotDot(execCwd) || isDotDot(norm);
  const explicitList = [workspaceRoot, cwd, ...(Array.isArray(addDirs) ? addDirs : [])].filter((x) => typeof x === "string" && x.trim());
  const ownPkgs = collectOwnRuntimePkgs({ workspaceRoot, cwd, addDirs });
  const allPaths = [...new Set([...kernel.visited, kernel.finalPath, rawLexical, normLexical])];
  if (isBypass) {
    const isSafeOwnTmp = !hasDotDot && !kernel.followedSymlink && allPaths.every((p) => isOwnAppTmpPath(p, ownPkgs));
    const leafForbiddenSet = normalizeRootSet([...SYSTEM_FORBIDDEN_ROOTS, ...filterLeafForbiddenRoots(forbiddenRoots, ownPkgs)])
      .filter((f) => !(isSafeOwnTmp && isOwnTmpAncestor(f, ownPkgs)));
    for (const cand of [...new Set(allPaths.flatMap(expandAndroidDataAliases))]) {
      const dm = /^\/data\/(?:user(?:_de)?\/\d+|data)\/([^/]+)(?:\/(.*))?$/i.exec(cand);
      if (dm) {
        if (!ownPkgs.has(dm[1].toLowerCase())) return denyHit("EXEC_CWD_DISALLOWED_ANDROID_DATA");
        if (!dm[2] || /^files$/i.test(dm[2]) || BYPASS_EXEC_CWD_OWN_PRIV_RE.test(cand)) return denyHit("EXEC_CWD_SENSITIVE_OR_FORBIDDEN");
      } else if (/^\/data(?:\/|$)/i.test(cand) && !/^\/data\/local\/tmp(?:\/|$)/i.test(cand)) return denyHit("EXEC_CWD_DISALLOWED_ANDROID_DATA");
      if (EXEC_CWD_SENSITIVE_SEG_RE.test(cand) || ANDROID_SENSITIVE_SEG_RE.test(cand) || pathMatchesRoot(cand, leafForbiddenSet)) return denyHit("EXEC_CWD_SENSITIVE_OR_FORBIDDEN");
      if (SHARED_STORAGE_PRIVATE_RE.test(cand)) return promptHitOf("OUTSIDE_WORKSPACE_EXEC_CWD", "outside_workspace");
    }
    return null;
  }
  const authorizedRoots = normalizeRootSet(explicitList.length ? explicitList : (fallbackWorkspace ? [fallbackWorkspace] : []));
  const inAuth = (p) => authorizedRoots.length > 0 && expandAndroidDataAliases(p).some((a) => pathMatchesRoot(a, authorizedRoots));
  const insideAuthorized = explicitList.length > 0 && inAuth(kernel.finalPath) && inAuth(rawLexical) && inAuth(normLexical) && !hasDotDot;
  const isSafeOwnTmp = !hasDotDot && allPaths.every((p) => isOwnAppTmpPath(p, ownPkgs));
  const forbiddenSet = buildEffectiveForbiddenSet(forbiddenRoots, authorizedRoots, insideAuthorized);
  const effForbidden = isSafeOwnTmp ? forbiddenSet.filter((f) => !isOwnTmpAncestor(f, ownPkgs)) : forbiddenSet;
  for (const cand of [...new Set(allPaths.flatMap(expandAndroidDataAliases))]) {
    if (ANDROID_INTERNAL_NORM_RE.test(cand) || EXEC_CWD_SENSITIVE_SEG_RE.test(cand) || ANDROID_SENSITIVE_SEG_RE.test(cand) || pathMatchesRoot(cand, effForbidden)) return denyHit("EXEC_CWD_SENSITIVE_OR_FORBIDDEN");
    if (ANDROID_DATA_ABS_PREFIX_RE.test(cand) && !isSafeOwnTmp && (!ANDROID_DATA_FULL_RE.test(cand) || hasDotDot || !authorizedRoots.length || !pathMatchesRoot(cand, authorizedRoots))) return denyHit("EXEC_CWD_DISALLOWED_ANDROID_DATA");
  }
  return explicitList.length > 0 && !insideAuthorized && (!isSafeOwnTmp || kernel.followedSymlink || explicitList.some((r) => isOwnAppTmpPath(r, ownPkgs))) ? promptHitOf("OUTSIDE_WORKSPACE_EXEC_CWD", "outside_workspace") : null;
}

export const hasForbiddenWrapperInTokens = (tokens) => tokens.some((tok) => String(tok || "").split(/[;|&()]+/).some((seg) => seg.trim() && FORBIDDEN_AUTO_WRAPPERS.has(path.basename(seg.trim()).toLowerCase())));

function tryResolveSafeCd(rawToks, curDir, { inAuth, forbiddenRoots, authorizedRoots, isBypass = false, ownPkgs = null }) {
  if (!curDir) return null;
  const toks = rawToks.map(normShellPathToken);
  let i = toks[0] === "builtin" ? 1 : 0;
  if (toks[i++] !== "cd") return null;
  const pos = [];
  for (let stopOpts = false; i < toks.length; i++) {
    const t = toks[i];
    if (!stopOpts && t === "--") { stopOpts = true; continue; }
    if (!stopOpts && t.startsWith("-")) { if (t === "-P") continue; return null; }
    pos.push(t);
  }
  if (pos.length !== 1) return null;
  const target = pos[0];
  if (!target || /[$`*?\[\]{}~\x00-\x1F\x7F]/.test(target)) return null;
  const lex = normPosix(target, curDir), kernel = resolveKernelPath(target, curDir);
  const okDest = (inAuth(lex) && inAuth(kernel.finalPath)) || Boolean(isBypass && !isDotDot(target) && (isSafeTmpPath(kernel.finalPath, ownPkgs) || isSafeSharedStoragePath(kernel.finalPath)));
  if (kernel.resolveError || kernel.followedSymlink || !okDest) return null;
  const effForbidden = buildEffectiveForbiddenSet(forbiddenRoots, authorizedRoots, inAuth(kernel.finalPath));
  for (const cand of [...new Set([...kernel.visited, kernel.finalPath, lex].flatMap(expandAndroidDataAliases))]) {
    if (ANDROID_INTERNAL_NORM_RE.test(cand) || EXEC_CWD_SENSITIVE_SEG_RE.test(cand) || ANDROID_SENSITIVE_SEG_RE.test(cand) || pathMatchesRoot(cand, effForbidden)) return null;
  }
  let isRealDir = false;
  try { const st = fs.lstatSync(kernel.finalPath); isRealDir = st.isDirectory() && !st.isSymbolicLink(); }
  catch { /* 虚拟或未建目录仅允许经 && 链路推进 curDir */ }
  return { nextDir: kernel.finalPath, isRealDir };
}

function collectSegmentPathUnits(rawCommand, baseDir, { isWrapper, isAuthorizedTok, cdCtx }) {
  const units = [];
  const walk = (src, startDir, depth) => {
    if (!src || depth > 4 || units.length >= 256) return;
    const { segs, subshells } = splitShellSegmentsWithOps(src);
    for (const sub of subshells) walk(sub, startDir, depth + 1);
    const isPipeToRoOnly = (si) => {
      if (segs[si].nextOp !== "|") return true;
      for (let j = si + 1; j < segs.length; j++) {
        const nt = segs[j].rawToks.map(normShellPathToken), nhi = advanceSegmentHead(nt);
        if (nt.slice(0, nhi).some((t) => FORBIDDEN_AUTO_WRAPPERS.has(path.posix.basename(t).toLowerCase()))) return false;
        const nhb = nt[nhi] ? path.posix.basename(nt[nhi]).toLowerCase() : "", nargs = nt.slice(nhi + 1);
        if (extractUnquotedRedirectInfo(segs[j].rawToks, -1).hasWriteRedirect) return false;
        const okSink = (!isRgPre(nhb, nargs) && READ_ONLY_ALLOW.has(nhb)) || isSafeReadOnlySed(nhb, nargs)
          || /^(?:uniq|cut|tr|nl|less|more|tac|diff|cmp)$/.test(nhb)
          || (nhb === "sort" && !nargs.some((a) => a === "-o" || a === "--output" || a.startsWith("--output=") || (!a.startsWith("--") && /^-[A-Za-z]*o/.test(a))));
        if (!okSink) return false;
        if (segs[j].nextOp !== "|") return true;
      }
      return true;
    };
    let curDir = startDir, inCond = false;
    for (let si = 0; si < segs.length; si++) {
      const { rawToks, prevOp, nextOp } = segs[si];
      if (prevOp === "||" || prevOp === "|" || prevOp === "&" || prevOp === "(" || prevOp === ")") {
        curDir = startDir; inCond = prevOp === "||";
      } else if (prevOp === "&&") {
        inCond = true;
      } else if ((prevOp === ";" || prevOp === "\n" || prevOp === "\r") && inCond) {
        curDir = startDir; inCond = false;
      }
      const normToks = rawToks.map(normShellPathToken), hi = advanceSegmentHead(normToks);
      const head = normToks[hi] || "", headBase = head ? path.posix.basename(head).toLowerCase() : "", segArgs = normToks.slice(hi + 1);
      const payloadIdx = SEG_SHELL_CMDS.has(headBase) ? findShellCommandOperand(rawToks, hi + 1) : -1;
      if (payloadIdx >= 0) {
        for (let k = 0; k < rawToks.length; k++) {
          if (k === payloadIdx || (k === hi && !/[\/><.=~]/.test(normToks[k]))) continue;
          if (units.length < 256) units.push({ tok: rawToks[k], segBaseDir: curDir, isExecTok: k === hi && /[\/><.=~]/.test(normToks[k]), isReadOnlyUnit: false });
        }
        walk(normToks[payloadIdx], curDir, depth + 1);
      } else {
        const segGitInfo = headBase === "git" ? parseGitCliInfo(segArgs) : null;
        const segIsWrapper = isWrapper || FORBIDDEN_AUTO_WRAPPERS.has(headBase) || Boolean(segGitInfo?.isWrapper);
        const redir = extractUnquotedRedirectInfo(rawToks, -1);
        const segHasSub = subshells.length > 0 && /^(?:rg|find|sed)$/.test(headBase) && rawToks.some((t) => splitShellSegmentsWithOps(t).subshells.length > 0);
        const segRoNonRedir = !segHasSub && isPipeToRoOnly(si) && ((headBase === "echo" || headBase === "printf") || (headBase === "cd" && !redir.hasWriteRedirect) || (!isRgPre(headBase, segArgs) && READ_ONLY_ALLOW.has(headBase)) || isSafeReadOnlyFind(headBase, segArgs) || isSafeReadOnlySed(headBase, segArgs) || isSafeReadOnlyArchiveInspect(headBase, segArgs));
        const searchPatIdxs = segRoNonRedir && !redir.hasWriteRedirect ? findReadOnlySearchPatternIndices(rawToks, normToks, hi) : new Set();
        const gitMsgIdxs = headBase === "git" && !redir.hasWriteRedirect ? findSafeGitMessageIndices(rawToks, normToks, hi) : new Set();
        let sedScriptIdx = -1;
        if (headBase === "sed" && !segRoNonRedir && !segArgs.some((a) => a === "-e" || a === "--expression" || a.startsWith("--expression=") || a === "-f" || a === "--file" || a.startsWith("--file=") || (!a.startsWith("--") && /^-[A-Za-z]*[ef]/.test(a)))) {
          for (let k = hi + 1; k < normToks.length; k++) {
            if (redir.idxs.has(k) || normToks[k].startsWith("-")) continue;
            const sr = scanSedScript(normToks[k]);
            if (!sr.hasWrite && !sr.hasExec) sedScriptIdx = k;
            break;
          }
        }
        const inlineCodeIdxs = new Set();
        if (INTERP_WRITE_CMDS.has(headBase)) {
          for (let k = hi + 1; k < normToks.length; k++) {
            if (redir.idxs.has(k)) continue;
            const a = normToks[k];
            if (a === "--") break;
            if (a === "-c" || a === "-e" || a === "-E" || a === "-p" || a === "--eval" || a === "--print") {
              if (k + 1 < normToks.length && !redir.idxs.has(k + 1)) inlineCodeIdxs.add(++k);
              continue;
            }
            if (/^--(?:eval|print)=/.test(a)) { inlineCodeIdxs.add(k); continue; }
            if (!a.startsWith("-")) break;
          }
        }
        const pushBatch = (list, isReadOnlyUnit, isInlineCodeTok = false) => {
          if (!list.length) return;
          const preList = isReadOnlyUnit ? list.map((x) => (x.includes("../") && (/<[A-Za-z_?]/.test(x) || /\b(?:Target|href|src)\s*=|\burl\s*\(/i.test(x)) ? stripBenignRelAssetRefs(x, curDir, cdCtx.inAuth) : x)) : list;
          for (const t of isInlineCodeTok ? preList : expandWrapperScanTokens(preList, segIsWrapper, isAuthorizedTok)) {
            if (units.length >= 256) break;
            units.push({ tok: t, segBaseDir: curDir, isExecTok: Boolean(head && /[\/><.=~]/.test(head) && (t === rawToks[hi] || t === head)), isReadOnlyUnit, isInlineCodeTok });
          }
        };
        const roList = [], rwList = [], codeList = [];
        for (let k = 0; k < rawToks.length; k++) {
          if (searchPatIdxs.has(k) || gitMsgIdxs.has(k)) continue;
          if (k === hi && !/[\/><.=~]/.test(normToks[k])) continue;
          if (inlineCodeIdxs.has(k)) { codeList.push(rawToks[k]); continue; }
          const isRoTok = k !== hi && !redir.idxs.has(k) && (segRoNonRedir || k === sedScriptIdx);
          (isRoTok ? roList : rwList).push(rawToks[k]);
        }
        pushBatch(roList, true, false);
        pushBatch(rwList, false, false);
        pushBatch(codeList, false, true);
      }
      const cdRes = tryResolveSafeCd(rawToks, curDir, cdCtx);
      if (cdRes && (nextOp === "&&" || ((nextOp === ";" || nextOp === "\n" || nextOp === "\r") && !inCond && cdRes.isRealDir))) {
        curDir = cdRes.nextDir;
      }
      if (nextOp === ")" || nextOp === "|" || nextOp === "&" || nextOp === "||") {
        curDir = startDir; inCond = nextOp === "||";
      }
    }
  };
  walk(rawCommand, baseDir, 0);
  return units;
}

export function inspectCommandPathTokens(tokens, {
  effectiveCwd = "", workspaceRoot = "", cwd = "", addDirs = [], forbiddenRoots = [], fallbackWorkspace = "",
  isStrictlyReadOnly = false, isReadOnlyPathAccess = false, isWrapper = false, isBypass = false, rawCommand = "", execToken = "",
} = {}) {
  if (!Array.isArray(tokens) || !tokens.length) return null;
  const anchorRoot = String(workspaceRoot || cwd || fallbackWorkspace || "").trim().replace(/\\/g, "/");
  const rawEff = typeof effectiveCwd === "string" ? effectiveCwd : "";
  const baseDir = rawEff.trim() ? ((rawEff.startsWith("/") || anchorRoot) ? resolveKernelPath(rawEff, anchorRoot).finalPath : "") : anchorRoot;
  const explicitList = [workspaceRoot, cwd, ...(Array.isArray(addDirs) ? addDirs : [])].filter((x) => typeof x === "string" && x.trim());
  const authorizedRoots = normalizeRootSet(explicitList.length ? explicitList : (fallbackWorkspace ? [fallbackWorkspace] : []));
  const ownPkgs = collectOwnRuntimePkgs({ workspaceRoot, cwd });
  const baseCanon = canonicalizeAndroidShortAlias(baseDir);
  const baseTmpPkgM = !ownPkgs.size && /\/files\/usr\/tmp(?:\/|$)/i.test(baseCanon) ? ANDROID_PKG_PATH_RE.exec(baseCanon) : null;
  const inAuth = (p) => authorizedRoots.length > 0 && expandAndroidDataAliases(p).some((a) => pathMatchesRoot(a, authorizedRoots));
  const homeMatch = /^(\/data\/(?:user(?:_de)?\/\d+|data)\/[^/]+\/files\/home)(?:\/|$)/i.exec(canonicalizeAndroidShortAlias(baseDir))
    || /^(\/data\/(?:user(?:_de)?\/\d+|data)\/[^/]+\/files\/home)(?:\/|$)/i.exec(canonicalizeAndroidShortAlias(anchorRoot));
  const homeDir = homeMatch ? homeMatch[1] : String(process.env.HOME || "").trim().replace(/\\/g, "/");
  const isAuthorizedTok = (t) => t.startsWith("/") && !isDotDot(t) && inAuth(normPosix(t));
  const ownWsRoots = collectOwnFallbackWsRoots({ workspaceRoot, cwd, fallbackWorkspace });
  const parseRaw = rawCommand ? stripQuotedHeredocBodiesForParsing(rawCommand) : "";
  const scanUnits = rawCommand
    ? collectSegmentPathUnits(parseRaw, baseDir, { isWrapper, isAuthorizedTok, cdCtx: { inAuth, forbiddenRoots, authorizedRoots, isBypass, ownPkgs } })
    : expandWrapperScanTokens(tokens, isWrapper, isAuthorizedTok).map((tok) => ({ tok, segBaseDir: baseDir, isExecTok: Boolean(execToken && tok === execToken), isReadOnlyUnit: false, isInlineCodeTok: false }));
  const existsCache = new Map();
  const dirExists = (d) => {
    if (!d) return false;
    if (existsCache.has(d)) return existsCache.get(d);
    let ok = false;
    try { ok = fs.existsSync(d); } catch { /* 基目录不可达 */ }
    existsCache.set(d, ok); return ok;
  };
  if (rawCommand && parseRaw !== rawCommand) {
    const rawBody = stripOwnShebangInHeredoc(extractHeredocBodies(rawCommand), ownPkgs).replace(/<\/[A-Za-z_][A-Za-z0-9_.:-]*>/g, " ");
    const body = stripBenignRelAssetRefs(rawBody, baseDir, inAuth);
    if (body) {
      const pushUnit = (lit, dir = baseDir) => { if (lit && scanUnits.length < 320) scanUnits.push({ tok: lit, segBaseDir: dir, isExecTok: false, isReadOnlyUnit: false, isInlineCodeTok: false }); };
      for (const m of body.matchAll(HEREDOC_SENSITIVE_LITERAL_RE)) {
        for (const lit of (/\s\//.test(m[0]) ? m[0].split(/(?=\s\/)/).map((x) => x.trim()).filter(Boolean) : [m[0]])) pushUnit(lit);
      }
      const normForbRoots = normalizeRootSet(forbiddenRoots);
      const hereDirs = [...new Set([baseDir, ...scanUnits.map((u) => u.segBaseDir).filter(Boolean)])].filter(dirExists);
      for (const qm of body.matchAll(/(['"`])([^'"`\r\n]{1,512})\1/g)) {
        const lit = qm[2].replace(/\\+$/, "").trim();
        if (!lit || /^[a-z][a-z0-9+.-]*:\/\//i.test(lit)) continue;
        if (/^\/data(?:\/|$)/i.test(lit) || (lit.startsWith("/") && pathMatchesRoot(normPosix(lit), normForbRoots))) { pushUnit(lit); continue; }
        const pre = body.slice(Math.max(0, qm.index - 16), qm.index);
        const attrM = /\b(?:PartName|Target|xmlns|href|src)\s*=\s*$/i.exec(pre);
        const isMarkupAttr = Boolean(attrM && isInsideOpenMarkupTag(body, qm.index - attrM[0].length));
        if (!isMarkupAttr && hereDirs.length && !lit.startsWith("/") && !lit.startsWith("~") && !isDotDot(lit)) {
          for (const bd of hereDirs) if (isRelPartSymlink(bd, lit)) { pushUnit(lit, bd); break; }
        }
      }
    }
  }
  const canDowngrade = isStrictlyReadOnly || isReadOnlyPathAccess;
  let promptHit = null;
  for (const { tok, segBaseDir, isExecTok: unitExec, isReadOnlyUnit, isInlineCodeTok } of scanUnits) {
    const isTopExecTok = Boolean(execToken && tok === execToken);
    const isExecTok = unitExec || isTopExecTok;
    const unitCanDowngrade = canDowngrade || Boolean(isReadOnlyUnit);
    const segExists = dirExists(segBaseDir);
    if (segExists && /^-[A-Za-z0-9]{256,}/.test(tok)) {
      if (!isStrictlyReadOnly) return denyHit("ABNORMAL_SHORT_FLAG_CLUSTER", "obfuscation");
      promptHit = promptHit || promptHitOf("ABNORMAL_SHORT_FLAG_CLUSTER", "obfuscation");
      continue;
    }
    const stripXmlClose = Boolean(isInlineCodeTok || (/['"]/.test(tok) && /<[A-Za-z_?]/.test(tok)));
    const scanTok = (tok.includes("../") && (isInlineCodeTok || stripXmlClose || /\b(?:Target|href|src)\s*=|\burl\s*\(/i.test(tok))) ? stripBenignRelAssetRefs(tok, segBaseDir, inAuth) : tok;
    for (const part of extractTokenPathParts(scanTok, { stripXmlClose, isInlineCodeTok })) {
      if (!part || (/^[a-z][a-z0-9+.-]*:\/\//i.test(part) && !/[><;|&()`]/.test(part))) continue;
      const hasDotDot = isDotDot(part), isTilde = part === "~" || part.startsWith("~/"), isAbs = part.startsWith("/");
      const isCodexHomePfx = CODEX_HOME_PFX_RE.test(part), hasCodexHomeRef = isCodexHomePfx || CODEX_HOME_REF_RE.test(part);
      const isSens = hasCodexHomeRef || ANDROID_SENSITIVE_SEG_RE.test(part) || ANDROID_DATA_PREFIX_RE.test(part) || SHARED_STORAGE_PRIVATE_RE.test(part) || SYSTEM_FORBIDDEN_ROOTS.some((r) => part === r || part.startsWith(`${r}/`));
      if (!hasDotDot && !isTilde && !isAbs && !isSens && (!segExists || part.includes("\n") || part.includes("\r") || part.split("/").some((s) => Buffer.byteLength(s) > 255) || (isInlineCodeTok && !isRelPartSymlink(segBaseDir, part)))) continue;
      if (hasCodexHomeRef && (!isCodexHomePfx || !homeDir)) {
        if (isExecTok || !unitCanDowngrade) return denyHit("SENSITIVE_TARGET_WRITE_FORBIDDEN");
        promptHit = promptHit || promptHitOf("SENSITIVE_PRIVATE_DATA_ACCESS");
        if (!isCodexHomePfx) continue;
      }
      const rawTarget = (isCodexHomePfx && homeDir) ? part.replace(CODEX_HOME_PFX_RE, `${homeDir}/.codex`)
        : ((isTilde && homeDir) ? (part === "~" ? homeDir : `${homeDir}${part.slice(1)}`) : part);
      if (!rawTarget.startsWith("/") && !segBaseDir) continue;
      const lex = normPosix(rawTarget, segBaseDir);
      if (!hasDotDot && isAbs && HARMLESS_POSIX_DEV_RE.test(lex)) continue;
      const kernel = resolveKernelPath(rawTarget, segBaseDir);
      if (kernel.resolveError) {
        if (!isStrictlyReadOnly) return denyHit("PATH_RESOLVE_FAILED");
        promptHit = promptHit || promptHitOf("PATH_RESOLVE_FAILED"); continue;
      }
      if (!hasDotDot && !isTopExecTok && isOwnTrustedRuntimeExe(lex, ownPkgs) && (isOwnTrustedRuntimeExe(kernel.finalPath, ownPkgs) || isOwnRuntimeInstallTarget(kernel.finalPath, ownPkgs)) && isRuntimeExeSafeInCommand(rawCommand, part)) continue;
      if (!hasDotDot && !isTopExecTok && rawCommand && isOwnAppUsrPath(lex, ownPkgs) && isOwnAppUsrPath(kernel.finalPath, ownPkgs) && kernel.visited.every((v) => isOwnAppUsrPath(v, ownPkgs)) && !ANDROID_SENSITIVE_SEG_RE.test(kernel.finalPath) && isOwnUsrReadOrEnvSafeInCommand(rawCommand, part, ownPkgs)) continue;
      const insideAuth = authorizedRoots.length > 0 && inAuth(lex) && inAuth(kernel.finalPath);
      const isSafeOwnTmp = !hasDotDot && isOwnAppTmpPath(lex, ownPkgs) && isOwnAppTmpPath(kernel.finalPath, ownPkgs) && kernel.visited.every((v) => isOwnAppTmpPath(v, ownPkgs));
      const forbiddenSet = buildEffectiveForbiddenSet(forbiddenRoots, authorizedRoots, insideAuth);
      const effForbidden = isSafeOwnTmp ? forbiddenSet.filter((f) => !isOwnTmpAncestor(f, ownPkgs)) : forbiddenSet;
      for (const cand of [...new Set([...kernel.visited, kernel.finalPath, lex].flatMap(expandAndroidDataAliases))]) {
        if (!hasDotDot && HARMLESS_POSIX_DEV_RE.test(cand)) continue;
        const hitSens = ANDROID_INTERNAL_NORM_RE.test(cand) || ANDROID_SENSITIVE_SEG_RE.test(cand) || (SHARED_STORAGE_PRIVATE_RE.test(cand) && !insideAuth) || pathMatchesRoot(cand, effForbidden);
        const isDataRootCand = /^\/data(?:\/|$)/i.test(cand);
        const hitDisallowedAndroid = isDataRootCand && !isSafeOwnTmp && (!ANDROID_DATA_FULL_RE.test(cand) || !authorizedRoots.length || !pathMatchesRoot(cand, authorizedRoots));
        const pkgM = ANDROID_PKG_PATH_RE.exec(cand);
        const isForeignPkg = Boolean(pkgM && !ownPkgs.has(pkgM[1].toLowerCase()) && !(baseTmpPkgM && pkgM[1].toLowerCase() === baseTmpPkgM[1].toLowerCase() && /\/files\/usr\/tmp(?:\/|$)/i.test(cand)));
        const isBenignInlineDotDot = Boolean(isInlineCodeTok && hasDotDot && !isAbs && !isTilde && !hasCodexHomeRef && !hitSens && !isDataRootCand && !kernel.followedSymlink);
        if (hitSens || (hitDisallowedAndroid && !isBenignInlineDotDot)) {
          if (isExecTok || !unitCanDowngrade || (!isStrictlyReadOnly && (hasDotDot || kernel.followedSymlink)) || isForeignPkg) return denyHit("SENSITIVE_TARGET_WRITE_FORBIDDEN");
          promptHit = promptHit || promptHitOf("SENSITIVE_PRIVATE_DATA_ACCESS");
        }
      }
      if ((hasDotDot || kernel.followedSymlink) && explicitList.length > 0 && !insideAuth && (!isSafeOwnTmp || kernel.followedSymlink || explicitList.some((r) => isOwnAppTmpPath(r, ownPkgs)))) promptHit = promptHit || promptHitOf("OUTSIDE_WORKSPACE_PATH_TRAVERSAL", "outside_workspace");
    }
  }
  return promptHit;
}
