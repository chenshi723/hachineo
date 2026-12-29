// ─────────────────────────────────────────────────────────────────────
//  codex-ext-skills.mjs —— Codex 技能受信身份解析、覆盖读写、回读校验与精确回滚（L2）
//
//  由 codex-ext-ops.mjs 复用与再导出，严禁被非 codex 引擎业务模块直接导入。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, log, tz } from "./config.mjs";
import { ucAppBegin, ucAppWrote } from "./userconf.mjs";
import { readCodexExtensionsSnapshot, restoreCodexSkillOverrideToml, withExtLock } from "./extension-store.mjs";
import { isEnginePortsBound, poolPort } from "./engine-port.mjs";
import { writeCodexSkillOverride } from "./engine-catalog.mjs";
import { activeSkillsDir } from "./skill-meta.mjs";
import { discoverCodexSkills } from "./codex-ext.mjs";

const codexHomeDir = () => process.env.CODEX_HOME || path.join(CFG.home, ".codex");
const normSkillReal = (p) => { try { return path.resolve(fs.realpathSync(p)).replace(/\/+$/, ""); } catch { /* 路径不存在时按空串回退 */ return ""; } };
const normSkillAbs = (p) => (p ? path.resolve(String(p)).replace(/\/+$/, "") : "");

/** 发现、展示与写入共用的 Codex 技能受信身份解析（兼容有效目录软链，拒绝悬空或非目录软链） */
export function resolveCodexSkillIdentity(dirName, homeDir = CFG.home) {
  const name = String(dirName || "").trim();
  if (!name || name.startsWith(".") || name === ".system" || /[/\\\0]/.test(name)) {
    return { found: false, trusted: false, name, absPath: "", realPath: "", paths: [] };
  }
  const bases = [activeSkillsDir(homeDir), path.join(homeDir, ".agents", "skills")];
  for (const base of bases) {
    const full = path.join(base, name);
    let lst;
    try { lst = fs.lstatSync(full); } catch { /* 当前根无该目录，继续检查下一根 */ continue; }
    if (!lst.isDirectory() && !lst.isSymbolicLink()) continue;
    if (lst.isSymbolicLink()) {
      try { if (!fs.statSync(full).isDirectory()) return { found: true, trusted: false, isSymlink: true, name, absPath: normSkillAbs(full), realPath: "", paths: [] }; }
      catch { return { found: true, trusted: false, isSymlink: true, name, absPath: normSkillAbs(full), realPath: "", paths: [] }; }
    }
    const realPath = normSkillReal(full);
    const absPath = normSkillAbs(full);
    const paths = [...new Set([
      realPath, absPath,
      realPath ? path.join(realPath, "SKILL.md") : "",
      absPath ? path.join(absPath, "SKILL.md") : "",
    ].filter(Boolean))];
    return { found: true, trusted: Boolean(realPath), isSymlink: lst.isSymbolicLink(), name, absPath, realPath, paths };
  }
  return { found: false, trusted: false, name, absPath: "", realPath: "", paths: [] };
}

function effectiveSkillMode(details, id) {
  const byPath = details?.byPath || {};
  const byName = details?.byName || {};
  for (const p of id.paths || []) {
    if (Object.prototype.hasOwnProperty.call(byPath, p)) return byPath[p] === false ? "off" : "on";
  }
  if (id.name && Object.prototype.hasOwnProperty.call(byName, id.name)) return byName[id.name] === false ? "off" : "on";
  return "on";
}

export function codexSkillOverrides() {
  const snap = readCodexExtensionsSnapshot(codexHomeDir());
  const out = {};
  if (!snap.ok) {
    Object.defineProperty(out, "__byPath", { value: {}, enumerable: false });
    Object.defineProperty(out, "__revision", { value: "", enumerable: false });
    Object.defineProperty(out, "__snapshotError", { value: { reason: snap.reason || "read_failed", error: snap.error || "" }, enumerable: false });
    return out;
  }
  const details = snap.skills || { byName: {}, byPath: {} };
  const byPath = details.byPath || {};
  for (const [k, en] of Object.entries(details.byName || {})) if (en === false) out[k] = "off";
  if (Object.keys(byPath).length) {
    for (const base of [path.join(CFG.home, ".agents", "skills"), activeSkillsDir()]) {
      let ents = []; try { ents = fs.readdirSync(base, { withFileTypes: true }); } catch { /* 技能目录不存在时跳过 */ continue; }
      for (const d of ents) {
        if (d.name.startsWith(".") || (!d.isDirectory() && !d.isSymbolicLink())) continue;
        const id = resolveCodexSkillIdentity(d.name);
        if (!id.trusted) continue;
        const eff = effectiveSkillMode(details, id);
        if (eff === "off") out[d.name] = "off"; else delete out[d.name];
      }
    }
  }
  Object.defineProperty(out, "__byPath", { value: byPath, enumerable: false });
  Object.defineProperty(out, "__revision", { value: snap.revision || "", enumerable: false });
  return out;
}

export async function codexSetSkillMode(dir, mode, opts = {}) {
  const id = resolveCodexSkillIdentity(dir);
  if (!id.found || !id.trusted) {
    return { ok: false, reason: "untrusted_skill_path", message: tz("技能目录路径无法安全解析，不能切换状态") };
  }
  const target = { name: dir, path: id.realPath, paths: id.paths };
  const wantMode = mode === "off" ? "off" : "on";
  const r = await withExtLock(() => {
    const ucb = ucAppBegin();
    const res = writeCodexSkillOverride(CFG.home, target, mode !== "off", {
      expectedRevision: opts?.expectedRevision,
      requireExpectedRevision: Boolean(opts?.requireExpectedRevision),
    });
    if (!res.ok) return res;
    ucAppWrote([".codex/config.toml"], ucb);
    const snap = readCodexExtensionsSnapshot(codexHomeDir());
    if (!snap.ok) return { ok: false, reason: "readback_failed", message: tz("配置文件暂时无法读取或格式异常，请稍后重试") };
    const actualMode = effectiveSkillMode(snap.skills, id);
    if (actualMode !== wantMode) {
      return { ok: false, reason: "verify_mode_mismatch", message: tz("技能状态未能生效，请检查 config.toml 中的 skills.config 配置") };
    }
    return { ...res, mode: actualMode };
  });
  if (!r.ok) {
    if (r.reason === "revision_conflict" || r.reason === "revision_required" || r.code === "REVISION_CONFLICT") {
      return { ok: false, status: 409, code: "REVISION_CONFLICT", reason: r.reason || "revision_conflict", currentRevision: r.currentRevision || "", message: r.message || tz("配置文件已被其他操作修改，请刷新后重试") };
    }
    return r;
  }
  log(`Codex 技能 ${dir} → ${wantMode}`);
  return { ok: true, mode: wantMode, ...(r.revision ? { revision: r.revision } : {}) };
}

export function codexToggleComponentSkill(skill, on, opts = {}) {
  const ucb = ucAppBegin();
  if (opts?.restoreSnapshot) {
    const snap = opts.restoreSnapshot;
    const r = restoreCodexSkillOverrideToml(codexHomeDir(), snap.target, snap.prevBlocks || [], {
      expectedRevision: snap.afterRevision,
    });
    if (!r.ok) return { ok: false, reason: r.reason || "restore_failed", message: r.message || tz("技能开关没写进去") };
    ucAppWrote([".codex/config.toml"], ucb);
    return { ok: true, revision: r.revision };
  }
  const id = resolveCodexSkillIdentity(skill);
  const target = id.trusted ? { name: skill, path: id.realPath, paths: id.paths } : skill;
  const r = writeCodexSkillOverride(CFG.home, target, on);
  if (!r.ok) throw new Error(r.message || tz("技能开关没写进去"));
  ucAppWrote([".codex/config.toml"], ucb);
  return {
    ok: true,
    revision: r.revision,
    snapshot: { target, prevBlocks: r.prevBlocks || [], afterRevision: r.revision, prevRevision: r.prevRevision || "" },
  };
}

export function codexListExtraDiscoveredSkills({ userHome = CFG.home, codexHome = "", seen = new Set(), overrides = {}, modes = ["on", "name-only", "user-invocable-only", "off"] } = {}) {
  const items = [], byPath = overrides?.__byPath || null;
  const resolvedCodexHome = codexHome || codexHomeDir();
  let discovered = [];
  try {
    const discoverFn = isEnginePortsBound() && typeof poolPort().discoverSkills === "function" ? poolPort().discoverSkills : discoverCodexSkills;
    discovered = discoverFn({ userHome, codexHome: resolvedCodexHome });
  } catch (e) { log(`[ext] discoverSkills 失败: ${e?.message || e}`); return items; }
  for (const s of discovered || []) {
    const dirName = path.basename(String(s?.dir || s?.name || "")).trim();
    if (!dirName || dirName.startsWith(".") || seen.has(dirName)) continue;
    seen.add(dirName);
    const isSystem = s.scope === "system" || String(s.dir || "").includes(`${path.sep}.system${path.sep}`);
    const src = isSystem ? "system" : (s.scope === "user" ? "agents" : (s.scope || "system"));
    const id = !isSystem && src === "agents" ? resolveCodexSkillIdentity(dirName, userHome) : null;
    const toggleable = Boolean(id && id.trusted);
    let pathOv;
    if (toggleable && byPath) {
      for (const p of id.paths || []) {
        if (Object.prototype.hasOwnProperty.call(byPath, p)) { pathOv = byPath[p]; break; }
      }
    }
    const mode = !toggleable ? "on" : (pathOv !== undefined ? (pathOv === false ? "off" : "on") : (modes.includes(overrides[dirName]) ? overrides[dirName] : "on"));
    items.push({
      dir: dirName, name: String(s.name || dirName), description: String(s.description || ""),
      descEn: "", component: "", official: isSystem, source: src, readonly: true, deletable: false,
      ...(toggleable ? { toggleable: true } : {}), mode,
    });
  }
  return items;
}

export function codexListToggleableSkillDirs() {
  const readNames = (d) => {
    try {
      return fs.readdirSync(d, { withFileTypes: true })
        .filter((e) => !e.name.startsWith(".") && (e.isDirectory() || e.isSymbolicLink()))
        .map((e) => e.name)
        .filter((name) => resolveCodexSkillIdentity(name).trusted);
    } catch { /* 技能目录不存在时返回空 */ return []; }
  };
  return [...new Set([...readNames(activeSkillsDir()), ...readNames(path.join(CFG.home, ".agents", "skills"))])];
}
