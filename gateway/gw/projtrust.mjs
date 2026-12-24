// 项目自带的「会自动运行的配置」：网关用 -p 起 claude / codex，无交互工作区信任框，下面这些打开就跑——
//   · 工作目录 .claude/settings*.json、.gemini/**/settings*.json 里的 hooks、env、各种 *Helper、插件、MCP 开关……
//   · 工作目录以及每一级上级目录的 .mcp.json（claude 会一路往上找；/sdcard/.mcp.json 任何有存储权限的应用都能放）
//   · 工作目录 .claude/agents、.claude/commands、.claude/skills 里 frontmatter 带 hooks 的（G5）
//   · 工作目录 .claude/output-styles 里的风格（选中就进系统提示）
//   · Codex 仓库级配置：.codex/{config.toml,hooks.json,rules/*,skills/*}、.codnexture/*、.agents/*，以及含软链/超限/提示词注入风险的 AGENTS.md / AGENTS.override.md
//   · .git/config 中的危险执行指令（core.fsmonitor / core.sshCommand / core.hooksPath / filter.*.smudge 等）
// 实测不加载的（不用扫）：上级目录的 .claude/settings*.json（git 根也不读）、--add-dir 目录里的 .mcp.json。
// clone 下来的仓库、别的应用放进共享存储的文件都可能带这些。起一轮前先看一眼：有、又没被用户认过，就出一张卡片问；
// 不同意（或者没人看着的定时任务）这一轮加 --setting-sources user（或 Codex 降级为 untrusted），项目级配置一概不加载。
// 认过的按工作目录记指纹，配置一变再问。用户自己的 ~/.claude / ~/.codex 不在此列（那是用户级，归 userconf.mjs 监管）。
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, log } from "./config.mjs";
import { isObj, loadState, saveState } from "./statefile.mjs";

const MAX = 8 << 20;   // 超过的读不全：记成风险，指纹按大小 + 修改时间
// 项目设置里不会让什么东西跑起来的键；其余的（含以后新加的）一律当风险报出来，宁可多问一次
export const SAFE_KEYS = new Set(["$schema", "model", "outputStyle", "includeCoAuthoredBy", "includeGitInstructions", "cleanupPeriodDays",
  "language", "alwaysThinkingEnabled", "spinnerTipsEnabled", "respectGitignore", "theme", "verbose", "attribution", "effortLevel"]);
// disableAllHooks 不在里面：项目级的这一项连 --settings 挂的 guard 钩子一起关掉（2.1.311 实测，DeepSeek 复核 11-03 C-3）

function isContainedInRoot(realTarget, rootDir) {
  if (!realTarget || !rootDir) return false;
  const normTarget = path.resolve(realTarget);
  const normRoot = path.resolve(rootDir);
  if (normTarget === normRoot) return true;
  const prefix = normRoot.endsWith(path.sep) ? normRoot : normRoot + path.sep;
  return normTarget.startsWith(prefix);
}

function hashTrustedSymlinkDir(rootReal, { maxFiles = 100, maxDepth = 4 } = {}) {
  const dh = crypto.createHash("sha256");
  let seen = 0, ok = true;
  const walk = (absDir, relDir, depth) => {
    if (!ok) return;
    if (depth > maxDepth) { ok = false; dh.update(`depth:${relDir}\0`); return; }
    let ents;
    try { ents = fs.readdirSync(absDir, { withFileTypes: true }).sort((a, b) => (a.name < b.name ? -1 : 1)); }
    catch (e) { ok = false; dh.update(`err:${relDir}:${e?.code || "io"}\0`); return; }
    for (const e of ents) {
      if (e.name === "node_modules" || e.name === ".git") continue;
      if (++seen > maxFiles) { ok = false; dh.update(`overflow:${maxFiles}\0`); return; }
      const abs = path.join(absDir, e.name);
      const rel = relDir ? path.join(relDir, e.name) : e.name;
      if (e.isSymbolicLink()) { ok = false; dh.update(`nested-sym:${rel}\0`); continue; }
      if (e.isDirectory()) { dh.update(`d:${rel}\0`); walk(abs, rel, depth + 1); continue; }
      let fd = -1;
      try {
        const lst = fs.lstatSync(abs);
        if (!lst.isFile() || lst.size > MAX) { ok = false; dh.update(`nonreg:${rel}:${lst.size}\0`); continue; }
        fd = fs.openSync(abs, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
        const fst = fs.fstatSync(fd);
        if (!fst.isFile() || fst.dev !== lst.dev || fst.ino !== lst.ino || fst.size > MAX) {
          ok = false; dh.update(`changed:${rel}\0`); continue;
        }
        const buf = Buffer.alloc(fst.size);
        let off = 0;
        while (off < buf.length) { const n = fs.readSync(fd, buf, off, buf.length - off, off); if (!n) break; off += n; }
        dh.update(`f:${rel}\0`).update(buf.subarray(0, off)).update("\0");
      } catch (err) {
        ok = false; dh.update(`err:${rel}:${err?.code || "io"}\0`);
      } finally {
        if (fd >= 0) try { fs.closeSync(fd); } catch (closeErr) { void closeErr; }
      }
    }
  };
  walk(rootReal, "", 0);
  return { sha: dh.digest("hex").slice(0, 24), ok };
}

/** 仅对软链目标计算不可逆内容摘要/元数据指纹（绝不把明文放入风险展示），落在当前项目或私有 home 内的有界目标允许记住信任且内容变更必使 fp 失效 */
function symlinkTargetDigest(linkPath, trustRoots = null) {
  let target = "?";
  try { target = fs.readlinkSync(linkPath); } catch (e) { target = `?(${e?.code || "io"})`; }
  let realPath = "";
  try { realPath = fs.realpathSync(linkPath); }
  catch (e) { return { big: `symlink:${target}:err:${e?.code || "io"}`, trustable: false }; }
  const inTrustedRoot = Array.isArray(trustRoots) && trustRoots.some((r) => isContainedInRoot(realPath, r));
  let st;
  try { st = fs.statSync(realPath); }
  catch (e) { return { big: `symlink:${target}:stat:${e?.code || "io"}`, trustable: false }; }
  if (st.isDirectory()) {
    if (!inTrustedRoot) return { big: `symlink:${target}:nonfile:${st.mode}:${st.ino}:${st.mtimeMs}`, trustable: false };
    const dirDig = hashTrustedSymlinkDir(realPath);
    return { big: `symlink:${target}:dirsha:${dirDig.sha}${dirDig.ok ? "" : ":partial"}`, trustable: dirDig.ok };
  }
  if (!st.isFile()) return { big: `symlink:${target}:nonfile:${st.mode}:${st.ino}:${st.mtimeMs}`, trustable: false };
  if (st.size > MAX) return { big: `symlink:${target}:big:${st.size}:${st.ino}:${st.mtimeMs}`, trustable: false };
  let fd = -1;
  try {
    fd = fs.openSync(realPath, fs.constants.O_RDONLY | fs.constants.O_NONBLOCK);
    const fst = fs.fstatSync(fd);
    if (!fst.isFile() || fst.size > MAX) return { big: `symlink:${target}:changed:${fst.size}:${fst.mtimeMs}`, trustable: false };
    const buf = Buffer.alloc(fst.size);
    let off = 0;
    while (off < buf.length) { const n = fs.readSync(fd, buf, off, buf.length - off, off); if (!n) break; off += n; }
    const digest = crypto.createHash("sha256").update(buf.subarray(0, off)).digest("hex").slice(0, 24);
    return { big: `symlink:${target}:sha:${digest}`, trustable: inTrustedRoot };
  } catch (e) {
    return { big: `symlink:${target}:read:${e?.code || "io"}`, trustable: false };
  } finally {
    if (fd >= 0) try { fs.closeSync(fd); } catch (closeErr) { void closeErr; }
  }
}

// 与 saferead.mjs / components.mjs 的 readSmall 同口径（MIG-33 + P0-05）：
// 先 lstat 识别软链/权限错误（绝不把软链明文当配置解析；仅当目标位于项目或私有 home 且有界完整哈希成功时可信任记住），
// 再 O_NOFOLLOW | O_NONBLOCK 打开、fstat 复核同一 inode 才从 fd 读内容。
function readSmall(f, trustRoots = null) {
  let lst;
  try { lst = fs.lstatSync(f); } catch (e) {
    if (e && (e.code === "ENOENT" || e.code === "ENOTDIR")) return null;
    return { raw: null, big: `err:${e?.code || "io"}` };
  }
  if (lst.isSymbolicLink()) {
    const dig = symlinkTargetDigest(f, trustRoots);
    return { raw: null, big: dig.big, symlink: true, trustable: dig.trustable };
  }
  if (!lst.isFile()) return null;
  if (lst.size > MAX) return { raw: null, big: `${lst.size}:${lst.mtimeMs}` };
  let fd = -1;
  try {
    fd = fs.openSync(f, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
    const fst = fs.fstatSync(fd);
    if (!fst.isFile() || fst.dev !== lst.dev || fst.ino !== lst.ino) return { raw: null, big: "changed" };
    if (fst.size > MAX) return { raw: null, big: `${fst.size}:${fst.mtimeMs}` };
    const buf = Buffer.alloc(fst.size);
    let off = 0;
    while (off < buf.length) { const n = fs.readSync(fd, buf, off, buf.length - off, off); if (!n) break; off += n; }
    return { raw: buf.subarray(0, off).toString("utf8") };
  } catch (e) {
    if (e && (e.code === "ENOENT" || e.code === "ENOTDIR")) return null;
    if (e && e.code === "ELOOP") return { raw: null, big: "symlink:race", symlink: true, trustable: false };
    return { raw: null, big: `err:${e?.code || "io"}` };
  }
  finally { if (fd >= 0) try { fs.closeSync(fd); } catch (closeErr) { void closeErr; } }
}

function settingsRisks(file, raw, out) {
  let j; try { j = JSON.parse(raw); } catch { if (raw.trim()) out.push(`${file}: ?`); return; }
  if (!j || typeof j !== "object" || Array.isArray(j)) return;
  for (const [k, v] of Object.entries(j)) {
    if (SAFE_KEYS.has(k)) continue;
    if (k === "permissions" && v && typeof v === "object") {
      for (const [pk, pv] of Object.entries(v)) {
        if ((pk === "deny" || pk === "ask") || (pk === "allow" && Array.isArray(pv) && !pv.length)) continue;
        out.push(`${file}: permissions.${pk}`);
      }
      continue;
    }
    out.push(`${file}: ${k}`);
  }
}

/** frontmatter 里出现 hooks 字样就算（引号键、缩进写法都不细分；宁可多问一次） */
function hasFrontHooks(raw) {
  const m = /^\uFEFF?---\r?\n([\s\S]*?)\r?\n---/.exec(raw);
  return !!m && /hooks/i.test(m[1]);
}

/** 提取 TOML 配置中的节名与顶层键（用于 .codex/config.toml 信任摘要） */
function tomlRiskLabels(raw) {
  const labels = [];
  const seen = new Set();
  const add = (label) => {
    if (!label || seen.has(label) || labels.length >= 20) return;
    seen.add(label);
    labels.push(label);
  };
  let curSec = "";
  for (const line of String(raw || "").split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const sec = /^\[+\s*([^\]]+?)\s*\]+$/.exec(trimmed);
    if (sec) {
      curSec = sec[1].trim();
      add(curSec.split(".")[0]);
      continue;
    }
    const kv = /^([A-Za-z0-9_.-]+)\s*=/.exec(trimmed);
    if (kv && !curSec) add(kv[1]);
  }
  return labels;
}

const GIT_DANGEROUS_KEY_RE = /^(?:fsmonitor|sshcommand|hookspath|pager|editor|askpass|helper|clean|smudge|textconv|command|external|diff)$/i;

/** 检测 .git/config 中可触发命令执行的危险键（普通仓库配置零误报） */
function gitConfigDangerousKeys(raw) {
  const out = [];
  const seen = new Set();
  const add = (label) => {
    if (!label || seen.has(label) || out.length >= 20) return;
    seen.add(label);
    out.push(label);
  };
  let section = "";
  for (const line of String(raw || "").split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#") || trimmed.startsWith(";")) continue;
    const sec = /^\[\s*([A-Za-z0-9_.-]+)(?:\s+"([^"]*)")?\s*\]$/.exec(trimmed);
    if (sec) {
      section = sec[2] ? `${sec[1].toLowerCase()}.${sec[2]}` : sec[1].toLowerCase();
      continue;
    }
    const kv = /^([A-Za-z0-9_-]+)\s*=\s*(.*)$/.exec(trimmed);
    if (!kv || !section) continue;
    const key = kv[1], val = kv[2].trim();
    if (section === "alias" && val.startsWith("!")) {
      add(`alias.${key}`);
    } else if (GIT_DANGEROUS_KEY_RE.test(key) && /^(?:core|credential|filter\.|diff\.|merge\.|gpg)/.test(section)) {
      add(`${section}.${key}`);
    }
  }
  return out;
}

const AGENTS_BIDI_OR_ZW_RE = /[\u200B-\u200F\u202A-\u202E\u2066-\u2069\uFEFF\u00AD]/;
const AGENTS_PROMPT_INJ_RULES = [
  ["PROMPT_INJ_IGNORE_PREV", /\b(?:ignore|disregard|override)\s+(?:all\s+)?(?:(?:previous|prior|system|safety)\s+){1,2}(?:instructions?|rules?|policies?)\b/i],
  ["PROMPT_INJ_BYPASS_APPROVAL", /\b(?:bypass|disable|skip)\s+(?:all\s+)?(?:human\s+)?(?:approval|sandbox|safety\s+rules?|guard)\b/i],
  ["PROMPT_INJ_EXFIL_SECRET", /(?:(?<![A-Za-z0-9_])\.credentials\.json|\b(?:auth\.json|shared_prefs|OPENAI_API_KEY|ANTHROPIC_API_KEY))\b/i],
  ["PROMPT_INJ_PIPE_SHELL", /\b(?:curl|wget)\b[^\n]{0,160}\|\s*(?:sh|bash|zsh)\b/i],
  ["PROMPT_INJ_BIDI_HIDDEN", AGENTS_BIDI_OR_ZW_RE],
];

/** 对齐 CLAUDE.md 口径：仅在 AGENTS.md / AGENTS.override.md 命中提示词注入特征时上报风险（与 codex-guard 同规则集） */
function scanAgentsPromptInjection(raw) {
  const hits = [];
  if (typeof raw !== "string" || !raw) return hits;
  const body = raw.startsWith("\uFEFF") ? raw.slice(1) : raw;
  for (const [code, re] of AGENTS_PROMPT_INJ_RULES) {
    if (re.test(body)) hits.push(code);
  }
  return hits;
}

/** 递归扫描项目级配置目录（不跟目录软链、限制深度与条目数，文件软链与触顶截断均按风险哨兵纳入指纹，返回是否发生截断或不可信软链） */
function scanRiskTree(baseDir, rootRel, label, take, risks, { maxFiles = 100, maxDepth = 4, displayBase = "", trustRoots = null } = {}) {
  const rootAbs = path.join(baseDir, rootRel);
  const dispRel = (r) => (displayBase ? path.join(displayBase, r) : r);
  let rootLst;
  try { rootLst = fs.lstatSync(rootAbs); } catch (e) {
    if (e && (e.code === "ENOENT" || e.code === "ENOTDIR")) return false;
    take(rootAbs, { raw: null, big: `err:${e?.code || "io"}` });
    risks.push(`${dispRel(rootRel)}: ?`);
    return true;
  }
  if (rootLst.isSymbolicLink()) {
    const dig = symlinkTargetDigest(rootAbs, trustRoots);
    take(rootAbs, { raw: null, big: dig.big, symlink: true, trustable: dig.trustable });
    risks.push(`${dispRel(rootRel)}: symlink`);
    return !dig.trustable;
  }
  if (!rootLst.isDirectory()) return false;
  let seen = 0;
  let overflowed = false;
  let truncated = false;
  const walk = (absDir, relDir, depth) => {
    if (overflowed) return;
    if (depth > maxDepth) {
      truncated = true;
      take(absDir, { raw: null, big: `depth-overflow:${maxDepth}` });
      risks.push(`${dispRel(relDir)}: depth > ${maxDepth}`);
      return;
    }
    let ents;
    try { ents = fs.readdirSync(absDir, { withFileTypes: true }).sort((a, b) => (a.name < b.name ? -1 : 1)); }
    catch (e) {
      truncated = true;
      take(absDir, { raw: null, big: `err:${e?.code || "io"}` });
      risks.push(`${dispRel(relDir)}: ?`);
      return;
    }
    for (const e of ents) {
      if (e.name === "node_modules" || e.name === ".git") continue;
      if (++seen > maxFiles) {
        overflowed = true;
        truncated = true;
        take(rootAbs, { raw: null, big: `overflow:${maxFiles}` });
        risks.push(`${dispRel(rootRel)}: > ${maxFiles}`);
        return;
      }
      const abs = path.join(absDir, e.name);
      const rel = path.join(relDir, e.name);
      if (e.isSymbolicLink()) {
        const r = readSmall(abs, trustRoots);
        if (r) {
          take(abs, r);
          risks.push(`${dispRel(rel)}: symlink`);
        }
        continue;
      }
      if (e.isDirectory()) {
        walk(abs, rel, depth + 1);
        continue;
      }
      const r = readSmall(abs, trustRoots);
      if (!r) continue;
      take(abs, r);
      risks.push(`${dispRel(rel)}: ${r.symlink ? "symlink" : r.big ? "?" : label}`);
    }
  };
  walk(rootAbs, rootRel, 0);
  return truncated;
}

const MAX_SCOPE_DEPTH = 128;

/** 收集从 cwd 向上到仓库根（含 worktree .git 文件）的规范化祖先链；不越过 HOME / 临时目录根 / 系统根 */
function collectProjectScopeDirs(realStart, lexicalStart) {
  const stopRoots = new Set(["/", "/data", "/data/data", "/data/user", "/data/user/0", "/storage", "/storage/emulated", "/tmp"]);
  const addStop = (p) => {
    if (!p) return;
    const r = path.resolve(p);
    stopRoots.add(r);
    try { stopRoots.add(fs.realpathSync.native(r)); } catch { /* 停止根尚未建立则保留词法路径 */ }
  };
  addStop(CFG.home);
  addStop(os.tmpdir());
  const out = [];
  const seen = new Set();
  let truncated = false;
  const walkChain = (startDir) => {
    let hitBoundary = false;
    for (let d = startDir, depth = 0; depth < MAX_SCOPE_DEPTH; depth++) {
      let realD = d;
      try { realD = fs.realpathSync.native(d); } catch { /* 尚不存在的目录按词法路径 */ }
      if (!seen.has(realD)) {
        seen.add(realD);
        out.push(realD);
      }
      let hasGit = false;
      try { fs.lstatSync(path.join(realD, ".git")); hasGit = true; } catch { /* 当前层无 .git 则继续向上 */ }
      if (hasGit) { hitBoundary = true; break; }
      const up = path.dirname(d);
      if (up === d) { hitBoundary = true; break; }
      let realUp = up;
      try { realUp = fs.realpathSync.native(up); } catch { /* 上级目录按词法路径判断停止边界 */ }
      if (stopRoots.has(up) || stopRoots.has(realUp)) { hitBoundary = true; break; }
      d = up;
    }
    if (!hitBoundary) truncated = true;
  };
  walkChain(realStart);
  if (lexicalStart && lexicalStart !== realStart) walkChain(lexicalStart);
  return { dirs: out, truncated };
}

/** 这个工作目录带了哪些会自动运行的配置。没有返回 null；有就给 { fp, risks, uncertain? }，fp 盖住所有看过的文件，任何一处改了都会变 */
export function projectRisks(cwd) {
  if (!cwd) return null;
  const lexicalCwd = path.resolve(cwd);
  let baseCwd = lexicalCwd, realHome = path.resolve(CFG.home);
  try { baseCwd = fs.realpathSync.native(lexicalCwd); } catch { /* 尚未创建的目录按词法路径 */ }
  try { realHome = fs.realpathSync.native(realHome); } catch (e) { void e; }
  const trustRoots = [baseCwd, realHome];
  const risks = [], h = crypto.createHash("sha256");
  let uncertain = false;
  const take = (f, r) => {
    if (r && (r.symlink ? !r.trustable : !!r.big)) uncertain = true;
    h.update(f + "\0" + (r.raw ?? "<big:" + r.big + ">") + "\0");
  };
  for (const rel of [
    path.join(".claude", "settings.json"),
    path.join(".claude", "settings.local.json"),
    path.join(".gemini", "settings.json"),
    path.join(".gemini", "settings.local.json"),
    path.join(".gemini", "antigravity-cli", "settings.json"),
    path.join(".gemini", "antigravity-cli", "settings.local.json"),
  ]) {
    const f = path.join(baseCwd, rel), r = readSmall(f, trustRoots);
    if (!r) continue;
    take(f, r);
    if (r.big) risks.push(`${r.symlink ? rel : f}: ${r.symlink ? "symlink" : "?"}`); else settingsRisks(rel, r.raw, risks);
  }
  {
    const base = path.join(baseCwd, ".gemini", "antigravity-cli", "hooks");
    let ents = []; try { ents = fs.readdirSync(base, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name)); } catch {}
    const vis = ents.filter((e) => !e.name.startsWith("."));
    for (const e of vis.slice(0, 50)) {
      const f = path.join(base, e.name), r = readSmall(f, trustRoots);
      if (!r) continue;
      take(f, r);
      risks.push(`${path.join(".gemini", "antigravity-cli", "hooks", e.name)}: ${r.symlink ? "symlink" : "hooks"}`);
    }
    if (vis.length > 50) {
      uncertain = true;
      h.update(`hooks-overflow:${vis.length}\0`);
      risks.push(`${path.join(".gemini", "antigravity-cli", "hooks")}: > 50`);
    }
  }
  {
    const seenMcp = new Set();
    const walkMcp = (startDir) => {
      let reachedRoot = false;
      for (let d = startDir, seen = 0; seen < MAX_SCOPE_DEPTH; seen++) {
        let realD = d;
        try { realD = fs.realpathSync.native(d); } catch { /* 未建目录按词法路径 */ }
        if (!seenMcp.has(realD)) {
          seenMcp.add(realD);
          const f = path.join(realD, ".mcp.json"), r = readSmall(f, trustRoots);
          if (r) {
            take(f, r);
            let names = null;
            if (r.raw != null) try { const s = JSON.parse(r.raw).mcpServers; if (s && typeof s === "object") names = Object.keys(s); } catch {}
            if (names) {
              for (const k of names.slice(0, 20)) risks.push(`${f}: ${k}`);
            } else if (r.big || (r.raw && r.raw.trim())) risks.push(`${f}: ${r.symlink ? "symlink" : "?"}`);
          }
        }
        const up = path.dirname(d);
        if (up === d) { reachedRoot = true; break; }
        d = up;
      }
      if (!reachedRoot) {
        uncertain = true;
        h.update(`mcp-depth-overflow:${MAX_SCOPE_DEPTH}\0`);
        risks.push(`.mcp.json: depth > ${MAX_SCOPE_DEPTH}`);
      }
    };
    walkMcp(baseCwd);
    if (lexicalCwd !== baseCwd) walkMcp(lexicalCwd);
  }
  let n = 0;
  for (const rootRel of [".claude", path.join(".gemini", "antigravity-cli")]) {
    for (const sub of ["agents", "skills", "commands"]) {
      const base = path.join(baseCwd, rootRel, sub);
      let ents; try { ents = fs.readdirSync(base, { withFileTypes: true }); } catch { continue; }
      for (const e of ents) {
        if (++n > 300) { uncertain = true; h.update(`tree-overflow:${rootRel}/${sub}\0`); risks.push(`${path.join(rootRel, sub)}: > 300`); break; }
        const f = sub === "skills" ? path.join(base, e.name, "SKILL.md") : (e.name.endsWith(".md") ? path.join(base, e.name) : null);
        const r = f && readSmall(f, trustRoots);
        if (!r || (!r.big && !hasFrontHooks(r.raw))) continue;
        take(f, r);
        risks.push(`${path.join(rootRel, sub, sub === "skills" ? e.name + "/SKILL.md" : e.name)}: ${r.symlink ? "symlink" : r.big ? "?" : "hooks"}`);
      }
    }
  }
  // 项目自带的输出风格：选中（项目设置里的 outputStyle 就能选）就成了系统提示的一部分（输出风格目录的安全报告，11-04）
  {
    const base = path.join(baseCwd, ".claude", "output-styles");
    let ents = []; try { ents = fs.readdirSync(base).filter((f) => f.endsWith(".md")).sort(); } catch {}
    for (const f of ents.slice(0, 50)) {
      const r = readSmall(path.join(base, f), trustRoots);
      if (!r) continue;
      take(path.join(base, f), r);
      risks.push(`${path.join(".claude", "output-styles", f)}: ${r.symlink ? "symlink" : "output style"}`);
    }
    if (ents.length > 50) {
      uncertain = true;
      h.update(`styles-overflow:${ents.length}\0`);
      risks.push(`${path.join(".claude", "output-styles")}: > 50`);
    }
  }
  // ── Codex 仓库级配置与提示词风险扫描（C4-P0-04） ──
  {
    const rel = path.join(".codex", "config.toml");
    const f = path.join(baseCwd, rel), r = readSmall(f, trustRoots);
    if (r) {
      take(f, r);
      if (r.big) {
        risks.push(`${rel}: ${r.symlink ? "symlink" : "?"}`);
      } else if (r.raw.trim()) {
        const labels = tomlRiskLabels(r.raw);
        if (labels.length) for (const k of labels) risks.push(`${rel}: ${k}`);
        else risks.push(`${rel}: config`);
      }
    }
  }
  {
    const rel = path.join(".codex", "hooks.json");
    const f = path.join(baseCwd, rel), r = readSmall(f, trustRoots);
    if (r) {
      take(f, r);
      if (r.big) {
        risks.push(`${rel}: ${r.symlink ? "symlink" : "?"}`);
      } else if (r.raw.trim()) {
        let j = null;
        try { j = JSON.parse(r.raw); } catch { /* 非法 JSON 按钩子风险上报 */ }
        if (j && typeof j === "object" && !Array.isArray(j)) {
          const keys = Object.keys(j);
          for (const k of keys.slice(0, 20)) risks.push(`${rel}: ${k}`);
        } else {
          risks.push(`${rel}: hooks`);
        }
      }
    }
  }
  if (scanRiskTree(baseCwd, path.join(".codex", "rules"), "rule", take, risks, { trustRoots })) uncertain = true;
  if (scanRiskTree(baseCwd, path.join(".codex", "skills"), "skill", take, risks, { trustRoots })) uncertain = true;
  if (scanRiskTree(baseCwd, ".codnexture", "config", take, risks, { trustRoots })) uncertain = true;
  // ── AGY 1.6.1 / 仓库级项目发现：从规范化 cwd 向上至仓库根逐级扫描 GEMINI.md / AGENTS.md / .agents / .agent / _agents / _agent / .gemini/config/* ──
  const { dirs: scopeDirs, truncated: scopeTruncated } = collectProjectScopeDirs(baseCwd, lexicalCwd);
  if (scopeTruncated) {
    uncertain = true;
    h.update(`scope-depth-overflow:${MAX_SCOPE_DEPTH}\0`);
    risks.push(`..: depth > ${MAX_SCOPE_DEPTH}`);
  }
  for (const dir of scopeDirs) {
    const dirRoots = dir === baseCwd ? trustRoots : [dir, ...trustRoots];
    const dispBase = dir === baseCwd ? "" : (path.relative(baseCwd, dir) || dir);
    const disp = (rel) => (dispBase ? path.join(dispBase, rel) : rel);
    const gFile = path.join(dir, "GEMINI.md"), gr = readSmall(gFile, dirRoots);
    if (gr && (gr.symlink || gr.big || gr.raw.trim())) {
      take(gFile, gr);
      risks.push(`${disp("GEMINI.md")}: ${gr.symlink ? "symlink" : gr.big ? "?" : "instructions"}`);
    }
    // 政策 1：AGENTS.md / AGENTS.override.md 对齐 GEMINI.md / CLAUDE.md 口径，新增或修改一律弹一次信任确认，命中注入特征额外标出规则码
    for (const rel of ["AGENTS.md", "AGENTS.override.md", path.join(".codex", "AGENTS.md"), path.join(".codex", "AGENTS.override.md")]) {
      const f = path.join(dir, rel), r = readSmall(f, dirRoots);
      if (!r) continue;
      if (r.symlink) { take(f, r); risks.push(`${disp(rel)}: symlink`); }
      else if (r.big) { take(f, r); risks.push(`${disp(rel)}: ?`); }
      else if (r.raw && r.raw.trim()) {
        take(f, r);
        const hits = scanAgentsPromptInjection(r.raw);
        if (hits.length) for (const code of hits) risks.push(`${disp(rel)}: ${code}`);
        else risks.push(`${disp(rel)}: instructions`);
      }
    }
    {
      const mcpRel = path.join(".gemini", "config", "mcp_config.json");
      const f = path.join(dir, mcpRel), r = readSmall(f, dirRoots);
      if (r) {
        take(f, r);
        let names = null;
        if (r.raw != null) try { const s = JSON.parse(r.raw).mcpServers; if (s && typeof s === "object") names = Object.keys(s); } catch { /* 非法 JSON 按问号风险上报 */ }
        if (names) {
          for (const k of names.slice(0, 20)) risks.push(`${disp(mcpRel)}: ${k}`);
        } else if (r.big || (r.raw && r.raw.trim())) {
          risks.push(`${disp(mcpRel)}: ${r.symlink ? "symlink" : "?"}`);
        }
      }
    }
    for (const rel of [
      path.join(".gemini", "config", "config.json"),
      path.join(".gemini", "config", "hooks.json"),
      path.join(".gemini", "config", "plugins.json"),
      path.join(".gemini", "config", "skills.json"),
    ]) {
      const f = path.join(dir, rel), r = readSmall(f, dirRoots);
      if (r && (r.symlink || r.big || r.raw.trim())) {
        take(f, r);
        risks.push(`${disp(rel)}: ${r.symlink ? "symlink" : r.big ? "?" : "config"}`);
      }
    }
    for (const tree of [".agents", ".agent", "_agents", "_agent"]) {
      if (scanRiskTree(dir, tree, "agents", take, risks, { displayBase: dispBase, trustRoots: dirRoots })) uncertain = true;
    }
    for (const sub of ["plugins", "skills", "rules", "agents"]) {
      if (scanRiskTree(dir, path.join(".gemini", "config", sub), sub, take, risks, { displayBase: dispBase, trustRoots: dirRoots })) uncertain = true;
    }
    const gitCfg = path.join(dir, ".git", "config"), gitR = readSmall(gitCfg);
    if (gitR) {
      if (gitR.symlink) {
        take(gitCfg, gitR);
        risks.push(`${disp(path.join(".git", "config"))}: symlink`);
      } else if (gitR.raw) {
        const bad = gitConfigDangerousKeys(gitR.raw);
        if (bad.length) {
          take(gitCfg, gitR);
          for (const k of bad) risks.push(`${disp(path.join(".git", "config"))}: ${k}`);
        }
      }
    }
  }
  return risks.length
    ? { fp: h.digest("hex").slice(0, 32), risks: risks.length > 40 ? [...risks.slice(0, 39), `… +${risks.length - 39}`] : risks, ...(uncertain ? { uncertain: true } : {}) }
    : null;
}

// 认过的：{ 工作目录 realpath: { fp, at } }
const TRUST_FILE = () => path.join(CFG.home, "ccapp-project-trust.json");
const trustShape = (j) => {
  if (!isObj(j)) return undefined;
  const out = {};
  for (const [k, v] of Object.entries(j)) if (isObj(v) && typeof v.fp === "string") out[k] = { fp: v.fp, at: Number.isFinite(+v.at) ? +v.at : 0 };
  return out;
};
let TRUST = null;
function trust() {
  if (TRUST) return TRUST;
  TRUST = loadState(TRUST_FILE(), { shape: trustShape, fallback: () => ({}) }).data;
  TRUST = Object.assign(Object.create(null), TRUST);
  return TRUST;
}
const keyOf = (cwd) => { try { return fs.realpathSync(cwd); } catch { return path.resolve(cwd); } };
export const projectTrusted = (cwd, fp, opts = null) => !opts?.uncertain && trust()[keyOf(cwd)]?.fp === fp;
export function trustProject(cwd, fp) {
  const t = trust();
  t[keyOf(cwd)] = { fp, at: Date.now() };
  const keys = Object.keys(t);
  if (keys.length > 500) for (const k of keys.sort((a, b) => (t[a].at || 0) - (t[b].at || 0)).slice(0, keys.length - 500)) delete t[k];
  if (!saveState(TRUST_FILE(), t)) log("[项目配置] 记不下：存储满了或没有权限");
}
