// ─────────────────────────────────────────────────────────────────────
//  projtrust-git.mjs —— 项目信任扫描用 .git 配置/重定向/钩子检测辅助（L0）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";

const GIT_DANGEROUS_KEY_RE = /^(?:fsmonitor|sshcommand|hookspath|pager|editor|askpass|helper|clean|smudge|process|textconv|command|cmd|external|diff|program|defaultkeycommand|uploadpack|receivepack|promisor|partialclone|driver|gitproxy|alternaterefscommand|packobjectshook|gpgsign|worktreeconfig|difffilter|allow)$/i;
const GIT_DANGEROUS_SEC_RE = /^(?:core|credential|filter\.|(?:diff|difftool|merge|mergetool)(?:\.|$)|gpg|remote\.|extensions|uploadpack|commit|tag|protocol(?:\.|$)|interactive)/;
const GIT_BOOL_DISABLE_KEYS = new Set(["fsmonitor", "gpgsign", "promisor", "worktreeconfig", "pager", "external", "textconv"]);
const GIT_FALSE_VAL_RE = /^(?:false|no|off|0)$/i;
const GIT_BOOL_VAL_RE = /^(?:true|false|yes|no|on|off|1|0)$/i;
const MAX_SCAN_CONFIG_CHARS = 1 << 20;

function isContainedIn(realTarget, rootDir) {
  if (!realTarget || !rootDir) return false;
  const normTarget = path.resolve(realTarget);
  const normRoot = path.resolve(rootDir);
  if (normTarget === normRoot) return true;
  const prefix = normRoot.endsWith(path.sep) ? normRoot : normRoot + path.sep;
  return normTarget.startsWith(prefix);
}

function isStandardLinkedGitDir(realDir) {
  const norm = String(realDir || "").replace(/\\/g, "/");
  return /\/\.git\/(?:worktrees|modules)\/[^/]+(?:\/.*)?$/.test(norm);
}

function isStandardWorktreeCommonDir(gitDirReal, commonReal) {
  const normGit = String(gitDirReal || "").replace(/\\/g, "/");
  const idx = normGit.lastIndexOf("/.git/worktrees/");
  if (idx < 0) return false;
  const expected = normGit.slice(0, idx + "/.git".length);
  return String(commonReal || "").replace(/\\/g, "/") === expected;
}

/**
 * 轻量字符状态机解析 .git/config（对齐 git-config(1) 词法）：
 * 正确处理双引号、未转义行尾 `\` 续行、行内 `#`/`;` 注释、单行多个 `[section]`、
 * 空引号子节名 `[filter ""]` 与无 `=` 隐式布尔键，防止 INI 语法绕过。
 */
export function gitConfigDangerousKeys(raw) {
  const src = String(raw || "");
  if (src.length > MAX_SCAN_CONFIG_CHARS) return ["config.oversized"];
  const out = [];
  const seen = new Set();
  const add = (label) => {
    if (!label || seen.has(label) || out.length >= 24) return;
    seen.add(label);
    out.push(label);
  };

  const evaluate = (sec, key, val, hasEq) => {
    if (!sec || !key) return;
    const keyLow = key.toLowerCase();
    const trimmedVal = val.trim();
    if (sec === "alias") {
      if (trimmedVal.startsWith("!")) add(`alias.${key}`);
      return;
    }
    if (sec === "include" || sec.startsWith("includeif.")) {
      if (keyLow === "path" && trimmedVal !== "") add(`${sec}.${key}`);
      return;
    }
    if (sec === "pager") {
      if (hasEq && trimmedVal !== "" && !GIT_BOOL_VAL_RE.test(trimmedVal)) add(`pager.${key}`);
      return;
    }
    if (sec === "init") {
      if (keyLow === "templatedir" && trimmedVal !== "") add(`${sec}.${key}`);
      return;
    }
    if (sec === "sequence") {
      if (keyLow === "editor" && trimmedVal !== "") add(`${sec}.${key}`);
      return;
    }
    if (sec.startsWith("url.")) {
      if ((keyLow === "insteadof" || keyLow === "pushinsteadof") && trimmedVal !== "") add(`${sec}.${key}`);
      return;
    }
    if (sec.startsWith("difftool.") || sec.startsWith("mergetool.")) {
      if ((keyLow === "cmd" || keyLow === "path" || keyLow === "command") && trimmedVal !== "") {
        add(`${sec}.${key}`);
        return;
      }
    }
    if (sec === "protocol" || sec.startsWith("protocol.")) {
      if (keyLow === "allow") {
        if (!trimmedVal || !/^(?:never|user)$/i.test(trimmedVal)) add(`${sec}.${key}`);
      }
      return;
    }
    if (!GIT_DANGEROUS_KEY_RE.test(keyLow) || !GIT_DANGEROUS_SEC_RE.test(sec)) return;
    if (hasEq && trimmedVal === "") return;
    if (hasEq && GIT_BOOL_DISABLE_KEYS.has(keyLow) && GIT_FALSE_VAL_RE.test(trimmedVal)) return;
    add(`${sec}.${key}`);
  };

  const len = src.length;
  let i = 0;
  let section = "";

  const skipComment = () => {
    while (i < len && src[i] !== "\n") i++;
  };

  while (i < len) {
    const ch = src[i];
    if (ch === " " || ch === "\t" || ch === "\r" || ch === "\n") { i++; continue; }
    if (ch === "#" || ch === ";") { skipComment(); continue; }

    if (ch === "[") {
      i++;
      while (i < len && (src[i] === " " || src[i] === "\t")) i++;
      let secName = "";
      while (i < len && /[A-Za-z0-9_.-]/.test(src[i])) { secName += src[i++]; }
      while (i < len && (src[i] === " " || src[i] === "\t")) i++;
      let hasSub = false;
      let subName = "";
      if (i < len && src[i] === '"') {
        hasSub = true;
        i++;
        while (i < len && src[i] !== '"' && src[i] !== "\n") {
          if (src[i] === "\\" && i + 1 < len && src[i + 1] !== "\n") {
            subName += src[i + 1];
            i += 2;
          } else {
            subName += src[i++];
          }
        }
        if (i < len && src[i] === '"') i++;
      }
      while (i < len && src[i] !== "]" && src[i] !== "\n") i++;
      if (i < len && src[i] === "]") {
        i++;
        if (secName) section = hasSub ? `${secName.toLowerCase()}.${subName}` : secName.toLowerCase();
      }
      continue;
    }

    if (/[A-Za-z0-9_-]/.test(ch)) {
      let key = "";
      while (i < len && /[A-Za-z0-9_-]/.test(src[i])) key += src[i++];
      while (i < len && (src[i] === " " || src[i] === "\t")) i++;
      if (i < len && src[i] === "=") {
        i++;
        while (i < len && (src[i] === " " || src[i] === "\t")) i++;
        let val = "";
        let inQuote = false;
        while (i < len) {
          const c = src[i];
          if (!inQuote) {
            if (c === "#" || c === ";") { skipComment(); break; }
            if (c === "\r") { i++; continue; }
            if (c === "\n") { i++; break; }
            if (c === '"') { inQuote = true; i++; continue; }
            if (c === "\\") {
              if (i + 1 < len && src[i + 1] === "\n") { i += 2; continue; }
              if (i + 2 < len && src[i + 1] === "\r" && src[i + 2] === "\n") { i += 3; continue; }
              if (i + 1 < len) {
                const nx = src[i + 1];
                val += nx === "n" ? "\n" : nx === "t" ? "\t" : nx === "b" ? "\b" : nx;
                i += 2;
                continue;
              }
            }
            val += c;
            i++;
          } else {
            if (c === '"') { inQuote = false; i++; continue; }
            if (c === "\n") { i++; break; }
            if (c === "\\") {
              if (i + 1 < len && src[i + 1] === "\n") { i += 2; continue; }
              if (i + 2 < len && src[i + 1] === "\r" && src[i + 2] === "\n") { i += 3; continue; }
              if (i + 1 < len) {
                const nx = src[i + 1];
                val += nx === "n" ? "\n" : nx === "t" ? "\t" : nx === "b" ? "\b" : nx;
                i += 2;
                continue;
              }
            }
            val += c;
            i++;
          }
        }
        evaluate(section, key, val, true);
      } else {
        // 无 `=` 的合法隐式布尔键（git 视为 true）；跳过同行尾注释或空白，保留后续同行的 `[section]`
        while (i < len && (src[i] === " " || src[i] === "\t" || src[i] === "\r")) i++;
        if (i < len && (src[i] === "#" || src[i] === ";")) skipComment();
        else if (i < len && src[i] === "\n") i++;
        evaluate(section, key, "true", false);
      }
      continue;
    }
    i++;
  }
  return out;
}

/** 扫描 dir 下的 .git 目录或 .git 文件（含 gitdir:、commondir、config.worktree 与 hooks/*），返回是否有不确定状态。 */
export function scanProjectGitRisk(dir, { disp, readSmall, take, risks, trustRoots = null }) {
  let uncertain = false;
  const dotGit = path.join(dir, ".git");
  let dotSt = null;
  try { dotSt = fs.lstatSync(dotGit); } catch { return false; }
  if (dotSt.isSymbolicLink()) {
    take(dotGit, { symlink: true, target: "symlink" });
    risks.push(`${disp(".git")}: symlink`);
    return true;
  }
  let realDir = dir;
  try { realDir = fs.realpathSync(dir); } catch { /* 保留词法路径 */ }
  const roots = Array.isArray(trustRoots) && trustRoots.length ? trustRoots : [realDir];
  const insideTrusted = (p) => isContainedIn(p, realDir) || roots.some((r) => isContainedIn(p, r));

  const scanOneGitDir = (targetDir, labelPrefix, visited) => {
    let realTarget = targetDir;
    try { realTarget = fs.realpathSync(targetDir); } catch { /* 保留原路径 */ }
    if (visited.has(realTarget)) return;
    visited.add(realTarget);

    for (const cfgName of ["config", "config.worktree"]) {
      const cfgPath = path.join(realTarget, cfgName);
      const cfgR = readSmall(cfgPath, roots);
      if (!cfgR) continue;
      const cfgLabel = disp(path.join(labelPrefix, cfgName));
      if (cfgR.symlink) {
        take(cfgPath, cfgR);
        risks.push(`${cfgLabel}: symlink`);
        if (!cfgR.trustable) uncertain = true;
      } else if (cfgR.big) {
        take(cfgPath, cfgR);
        risks.push(`${cfgLabel}: ?`);
        uncertain = true;
      } else {
        // 即使内容干净也记入指纹（对外部/联动 gitDir，任何后续配置变更立即令信任失效）
        take(cfgPath, cfgR);
        if (cfgR.raw) {
          const bad = gitConfigDangerousKeys(cfgR.raw);
          for (const k of bad) risks.push(`${cfgLabel}: ${k}`);
        }
      }
    }

    const hooksDir = path.join(realTarget, "hooks");
    let hSt = null;
    try { hSt = fs.lstatSync(hooksDir); } catch { /* 无 hooks 目录跳过 */ }
    if (hSt) {
      if (hSt.isSymbolicLink()) {
        take(hooksDir, { symlink: true, target: "symlink" });
        risks.push(`${disp(path.join(labelPrefix, "hooks"))}: symlink`);
        uncertain = true;
      } else if (hSt.isDirectory()) {
        let ents = [];
        try { ents = fs.readdirSync(hooksDir, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name)); }
        catch { uncertain = true; risks.push(`${disp(path.join(labelPrefix, "hooks"))}: ?`); }
        for (const e of ents) {
          if (e.name.endsWith(".sample")) continue;
          const fp = path.join(hooksDir, e.name);
          if (e.isSymbolicLink()) {
            take(fp, { symlink: true, target: "symlink" });
            risks.push(`${disp(path.join(labelPrefix, "hooks", e.name))}: symlink`);
            uncertain = true;
            continue;
          }
          if (!e.isFile()) continue;
          const hr = readSmall(fp, roots);
          if (hr) {
            take(fp, hr);
            risks.push(`${disp(path.join(labelPrefix, "hooks", e.name))}: hook`);
            if (hr.big) uncertain = true;
          }
        }
      }
    }

    const commonFile = path.join(realTarget, "commondir");
    const cr = readSmall(commonFile, roots);
    if (cr) {
      const cLabel = disp(path.join(labelPrefix, "commondir"));
      if (cr.symlink || cr.big || !cr.raw || !cr.raw.trim()) {
        take(commonFile, cr);
        risks.push(`${cLabel}: ${cr.symlink ? "symlink" : "?"}`);
        uncertain = true;
      } else {
        take(commonFile, cr);
        const relCommon = cr.raw.split(/\r?\n/)[0].trim();
        const commonTarget = path.resolve(realTarget, relCommon);
        let commonReal = "";
        try {
          const cst = fs.lstatSync(commonTarget);
          if (cst.isSymbolicLink() || !cst.isDirectory()) {
            risks.push(`${cLabel}: commondir-unsafe`);
            uncertain = true;
            return;
          }
          commonReal = fs.realpathSync(commonTarget);
        } catch {
          risks.push(`${cLabel}: commondir-unreadable`);
          uncertain = true;
          return;
        }
        const trustedCommon = insideTrusted(commonReal) || isStandardWorktreeCommonDir(realTarget, commonReal);
        if (!trustedCommon) {
          risks.push(`${cLabel}: commondir-outside`);
          uncertain = true;
        }
        scanOneGitDir(commonReal, path.join(labelPrefix, "commondir"), visited);
      }
    }
  };

  let gitDir = dotGit;
  let gitDispPrefix = ".git";
  if (dotSt.isFile()) {
    const gr = readSmall(dotGit, roots);
    if (!gr || gr.big || gr.symlink) {
      take(dotGit, gr || { big: "unreadable" });
      risks.push(`${disp(".git")}: ?`);
      return true;
    }
    take(dotGit, gr);
    const m = /^\s*gitdir:\s*(.+?)\s*$/im.exec(gr.raw || "");
    if (!m || !m[1]) {
      risks.push(`${disp(".git")}: gitdir-invalid`);
      return true;
    }
    const target = path.resolve(dir, m[1]);
    let realTarget = "";
    try {
      const tst = fs.lstatSync(target);
      if (tst.isSymbolicLink() || !tst.isDirectory()) {
        risks.push(`${disp(".git")}: gitdir-unsafe`);
        return true;
      }
      realTarget = fs.realpathSync(target);
    } catch {
      risks.push(`${disp(".git")}: gitdir-unreadable`);
      return true;
    }
    const trustedGitDir = insideTrusted(realTarget) || isStandardLinkedGitDir(realTarget);
    if (!trustedGitDir) {
      risks.push(`${disp(".git")}: gitdir-outside`);
      uncertain = true;
    }
    gitDir = realTarget;
    gitDispPrefix = isContainedIn(realTarget, realDir)
      ? (path.relative(realDir, realTarget) || ".git")
      : ".git";
  } else if (!dotSt.isDirectory()) {
    return false;
  }

  scanOneGitDir(gitDir, gitDispPrefix, new Set());
  return uncertain;
}
