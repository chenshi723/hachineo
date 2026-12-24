import fs from "node:fs";
import path from "node:path";
import { CFG, PREFIX, log, tz } from "./config.mjs";
import { NEXT, readBodyBuf, readJsonObj, sendJson } from "./http.mjs";
import { COMP_DIR, compIndex, compIndexCache, compRecord } from "./components.mjs";
import { ucAppBegin, ucAppWrote } from "./userconf.mjs";
import { readSmallFile } from "./saferead.mjs";
import { extIdOk, extOff, saveExtOff } from "./extoff.mjs";
import { modulesInfo } from "./module-catalog.mjs";
import { writeAtomic } from "./statefile.mjs";
import {
  addMcp, currentCodexExtRevision, disableMcp, editMcp, enableMcp, forgetMcp, getMcp, listMcp, listPlugins,
  mcpAddArgs, parseStdioTarget, pluginOp, quoteStdioArg, removeMcp, resetPluginStateFlight, withExtLock,
} from "./ext-cli.mjs";
import { SKILLS_DIR, activeSkillsDir, resolveSkillRoots, skillMeta } from "./skill-meta.mjs";
import { importSkill, skillDirOk, zipEntryCount } from "./skill-import.mjs";
import { getEngineName, poolPort } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import { publishToolSnapshot } from "./runtime-assets.mjs";

export { addMcp, editMcp, getMcp, parseStdioTarget, quoteStdioArg, removeMcp } from "./ext-cli.mjs";
export { SKILLS_DIR, resolveSkillRoots, skillMeta } from "./skill-meta.mjs";

// ── 扩展：技能目录、停用联动与 /api/ext/* 路由（插件/MCP 命令及 EXT_LOCK 在 ext-cli.mjs） ──
const USER_SETTINGS = () => path.join(CFG.home, ".claude", "settings.json");
function readSettingsFile(file) {
  // FIFO/设备/软链不能裸读：会同步阻塞或无限读（审查 11-05）
  const txt = readSmallFile(file, 1 << 20);
  if (txt == null) { try { fs.lstatSync(file); return { error: "unreadable or not a regular file", exists: true }; } catch { return { j: {}, exists: false }; } }
  if (!txt.trim()) return { j: {}, exists: true };
  try {
    const j = JSON.parse(txt);
    if (!j || typeof j !== "object" || Array.isArray(j)) throw new Error("not an object");
    return { j, exists: true };
  } catch (e) { return { error: e.message, badJson: true, exists: true }; }
}

const agentsSkillsDirPath = () => path.join(CFG.home, ".agents", "skills");

function listDirSkillNames(baseDir) {
  let ents = [];
  try {
    ents = fs.readdirSync(baseDir, { withFileTypes: true });
  } catch {
    /* 技能目录不存在或不可读时返回空列表 */
    return [];
  }
  return ents.filter((d) => !d.name.startsWith(".") && (d.isDirectory() || d.isSymbolicLink())).map((d) => d.name);
}
function listEditableSkillDirs() {
  return listDirSkillNames(activeSkillsDir());
}
function listToggleableSkillDirs() {
  return poolPort().listToggleableSkillDirs();
}
function listSkillsFromDir(baseDir, source, seen, { ov = null, toggleable = false, requireMeta = false } = {}) {
  let ents = [];
  try {
    ents = fs.readdirSync(baseDir, { withFileTypes: true });
  } catch {
    /* 外部技能目录不存在或不可读时跳过 */
    return [];
  }
  const items = [];
  for (const d of ents) {
    if (d.name.startsWith(".") || seen.has(d.name)) continue;
    if (!d.isDirectory()) {
      if (!d.isSymbolicLink()) continue;
      try {
        if (!fs.statSync(path.join(baseDir, d.name)).isDirectory()) continue;
      } catch {
        /* 忽略失效符号链接 */
        continue;
      }
    }
    const m = skillMeta(path.join(baseDir, d.name));
    if (requireMeta && !m) continue;
    seen.add(d.name);
    const mode = toggleable && ov && SKILL_MODES.includes(ov[d.name]) ? ov[d.name] : "on";
    items.push({
      dir: d.name,
      name: m?.name || d.name,
      description: m?.description || "",
      descEn: "",
      component: "",
      official: source === "system",
      ...(m ? {} : { orphan: true }),
      source,
      readonly: true,
      deletable: false,
      ...(toggleable ? { toggleable: true } : {}),
      mode,
    });
  }
  return items;
}
function listSkills() {
  const rootsCfg = resolveSkillRoots(getEngineName(), CFG.home);
  const baseDir = rootsCfg.primary;
  const baseSource = rootsCfg.primarySource;
  let ents = [];
  try {
    ents = fs.readdirSync(baseDir, { withFileTypes: true });
  } catch {
    /* 可编辑技能目录不存在或不可读时继续扫描外部技能目录 */
  }
  // 哪些是组件带来的：组件的安装记录里有 skill 名（分类索引条分「组件自带 / 自己装的」）
  const fromComp = new Map(), ov = skillOverrides();
  try {
    for (const f of fs.readdirSync(COMP_DIR)) {
      if (f.endsWith(".json")) { const r = compRecord(f.slice(0, -5)); if (r && r.skill) fromComp.set(r.skill, f.slice(0, -5)); }
    }
  } catch {
    /* 组件目录不可读时忽略 */
  }
  const seen = new Set();
  const items = [];
  for (const d of ents) {
    if (d.name.startsWith(".")) continue;
    if (!d.isDirectory() && !d.isSymbolicLink()) continue;
    seen.add(d.name);
    const m = skillMeta(path.join(baseDir, d.name));
    // 组件技能的 SKILL.md 是中文写的（给模型看的触发说明）：非中文界面显示组件索引里的英文简介
    const cid = fromComp.get(d.name) || "", ce = cid && compIndexCache.data && compIndexCache.data.components[cid];
    // 没有 SKILL.md 的目录也列出来（orphan）：官方目录里同名安装会提示「已有同名技能」，这里不列就删不掉，
    // 用户在「显示未安装 / 安装说同名」之间打转（195-J.10）
    const mode = SKILL_MODES.includes(ov[d.name]) ? ov[d.name] : "on";
    if (!m) items.push({ dir: d.name, name: d.name, description: "", descEn: "", component: cid, official: false, orphan: true, source: baseSource, readonly: false, deletable: true, mode });
    else items.push({ dir: d.name, name: m.name || d.name, description: m.description, descEn: (ce && ce.desc && ce.desc.en) || "", component: cid, official: false, source: baseSource, readonly: false, deletable: true, mode });
  }
  for (const extra of rootsCfg.extra) {
    items.push(...listSkillsFromDir(extra.dir, extra.source, seen, {
      ov: extra.toggleable ? ov : null,
      toggleable: !!extra.toggleable,
      requireMeta: !!extra.requireMeta,
    }));
  }
  const extraItems = poolPort().listExtraDiscoveredSkills({
    userHome: CFG.home,
    codexHome: process.env.CODEX_HOME || path.join(CFG.home, ".codex"),
    seen,
    overrides: ov,
    modes: SKILL_MODES,
  });
  if (Array.isArray(extraItems) && extraItems.length) items.push(...extraItems);
  return items;
}
// ── 停用 / 启用（F5）：技能走当前引擎端口 skillOverrides / setSkillMode ──
const SKILL_MODES = ["on", "name-only", "user-invocable-only", "off"];
export function skillOverrides() {
  return poolPort().skillOverrides();
}
async function setSkillMode(dir, mode, opts = {}) {
  if (!dir || dir.startsWith(".") || dir === ".system") return { ok: false, message: "bad name" };
  if (!skillDirOk(dir, listToggleableSkillDirs())) return { ok: false, message: "bad name" };
  if (!SKILL_MODES.includes(mode)) return { ok: false, message: "bad mode" };
  return poolPort().setSkillMode(dir, mode, opts);
}

/** 组件 / 工具包模块：只记名单（命令文件不动）；组件自带的技能跟着关 / 开。
 *  与 MCP 停用/忘记共用同一 EXT_LOCK，锁内调 toggleComponentSkill 避免重入与回滚覆盖并发修改。 */
function setOff(kind, id, on) {
  if (!extIdOk(id)) return Promise.resolve({ ok: false, message: "bad id" });
  return withExtLock(() => {
    let skill = "";
    if (kind === "comp") {
      const rec = compRecord(id);
      if (!rec) return { ok: false, message: tz("没装这个组件") };
      skill = typeof rec.skill === "string" && extIdOk(rec.skill) ? rec.skill : "";
    } else if (kind === "mod") {
      const mj = modulesInfo();
      const m = mj && (mj.modules || []).find((x) => x && x.id === id);
      if (!m || m.required || m.kind === "shared") return { ok: false, message: tz("这个模块不能停用") };
    } else return { ok: false, message: "bad kind" };
    const off = extOff(), prevKind = [...off[kind]], set = new Set(off[kind]);
    if (on) set.delete(id); else set.add(id);
    off[kind] = [...set];
    if (!saveExtOff(off)) return { ok: false, message: tz("停用名单写不进去") };
    const skillRoot = activeSkillsDir();
    if (skill && fs.existsSync(path.join(skillRoot, skill))) {
      try {
        poolPort().toggleComponentSkill(skill, on);
      } catch (e) {
        const cur = extOff();
        cur[kind] = prevKind;
        saveExtOff(cur);
        return { ok: false, message: e.message || tz("技能开关没写进去") };
      }
    }
    publishToolSnapshot();
    log(`${kind === "comp" ? "组件" : "模块"} ${id} ${on ? "已启用" : "已停用"}`);
    return { ok: true };
  });
}

function deleteSkill(dir) {
  if (!dir || dir.startsWith(".") || dir === ".system") return { ok: false, message: "bad name" };
  const baseDir = activeSkillsDir();
  if (!skillDirOk(dir, listEditableSkillDirs())) return { ok: false, message: "bad name" };
  const p = path.join(baseDir, dir);
  let st; try { st = fs.lstatSync(p); } catch { /* 目标目录不存在 */ return { ok: false, message: "not found" }; }
  // 没有 SKILL.md 的目录（导入到一半失败留下的）也要能删：列表里现在会把它列出来并说明（195-J.10）。
  // 只删 skills 目录下这一级的目录 / 软链本身，不跟链接
  if (!st.isDirectory() && !st.isSymbolicLink()) return { ok: false, message: "not found" };
  const ucb = ucAppBegin();
  fs.rmSync(p, { recursive: true, force: true });
  ucAppWrote([`${resolveSkillRoots(getEngineName(), CFG.home).primaryRel}/${dir}`], ucb);
  return { ok: true };
}

export const _extForTest = { importSkill, zipEntryCount, setSkillMode, deleteSkill, disableMcp, enableMcp, forgetMcp, setOff, listSkills, listMcp, mcpAddArgs, listPlugins, resetPlugins: resetPluginStateFlight };   // 只给测试用

// ── 路由：/api/ext/ ──
export async function routeExtensions(req, res, u, p) {
  // ── 扩展：插件 / 市场 / MCP / 技能 ──
  if (p.startsWith("/api/ext/")) {
    let body = {};
    if (req.method === "POST" && p !== "/api/ext/skills/import") {
      body = await readJsonObj(req, res);
      if (!body) return;
    }
    try {
      if (req.method === "GET" && p === "/api/ext/plugins") {
        return sendJson(res, 200, await listPlugins());
      }
      if (req.method === "POST" && p === "/api/ext/plugins/install") {
        const r = await pluginOp("install", String(body.id || ""));
        if (r.ok) log(`装了插件 ${body.id}`);
        return sendJson(res, 200, r);
      }
      const op = p.match(/^\/api\/ext\/plugins\/(uninstall|enable|disable)$/);
      if (req.method === "POST" && op) {
        const r = await pluginOp(op[1], String(body.id || ""));
        if (r.ok) log(`插件 ${op[1]} ${body.id}`);
        return sendJson(res, 200, r);
      }
      const extStatus = (r) => (r && (r.status === 409 || r.code === "REVISION_CONFLICT" || r.reason === "revision_conflict" || r.reason === "revision_required") ? 409 : 200);
      if (req.method === "GET" && p === "/api/ext/mcp") {
        const rev = poolPort().currentExtRevision();
        return sendJson(res, 200, { items: await listMcp(), ...(rev ? { revision: rev } : {}) });
      }
      if (req.method === "GET" && p === "/api/ext/mcp/get") return sendJson(res, 200, await getMcp({ name: u.searchParams.get("name") }));
      if (req.method === "POST" && p === "/api/ext/mcp/edit") { const r = await editMcp(body, { requireExpectedRevision: true }); return sendJson(res, extStatus(r), r); }
      if (req.method === "POST" && p === "/api/ext/mcp/add") { const r = await addMcp(body, { requireExpectedRevision: true }); return sendJson(res, extStatus(r), r); }
      if (req.method === "POST" && p === "/api/ext/mcp/remove") { const r = await removeMcp(body.name, { expectedRevision: body.expectedRevision, requireExpectedRevision: true }); return sendJson(res, extStatus(r), r); }
      if (req.method === "POST" && p === "/api/ext/mcp/disable") { const r = await disableMcp(String(body.name || ""), { expectedRevision: body.expectedRevision, requireExpectedRevision: true }); return sendJson(res, extStatus(r), r); }
      if (req.method === "POST" && p === "/api/ext/mcp/enable") { const r = await enableMcp(String(body.name || ""), { expectedRevision: body.expectedRevision, requireExpectedRevision: true }); return sendJson(res, extStatus(r), r); }
      if (req.method === "POST" && p === "/api/ext/mcp/forget") { const r = await forgetMcp(String(body.name || ""), { expectedRevision: body.expectedRevision, requireExpectedRevision: true }); return sendJson(res, extStatus(r), r); }
      if (req.method === "POST" && p === "/api/ext/mcp/reload") {
        await poolPort().reloadMcpServers();
        return sendJson(res, 200, { ok: true });
      }
      if (req.method === "POST" && p === "/api/ext/skills/mode") { const r = await setSkillMode(String(body.dir || ""), String(body.mode || ""), { expectedRevision: body.expectedRevision, requireExpectedRevision: true }); return sendJson(res, extStatus(r), r); }
      if (req.method === "GET" && p === "/api/ext/off") { const o = extOff(); return sendJson(res, 200, { comp: o.comp, mod: o.mod }); }
      if (req.method === "POST" && p === "/api/ext/off") return sendJson(res, 200, await setOff(String(body.kind || ""), String(body.id || ""), !!body.on));
      if (req.method === "GET" && p === "/api/ext/skills") {
        if (PREFIX) await compIndex(false).catch(() => { /* 离线时沿用已有索引缓存 */ });   // 组件技能的英文简介来自索引（有缓存，一般不联网）
        const rev = poolPort().currentExtRevision();
        return sendJson(res, 200, {
          items: listSkills(),
          dir: activeSkillsDir(),
          ...(engineProfile(getEngineName()).isCodex ? { agentsDir: agentsSkillsDirPath(), revision: rev } : {}),
          sealed: false,
        });
      }
      if (req.method === "POST" && p === "/api/ext/skills/delete") return sendJson(res, 200, deleteSkill(String(body.dir || "")));
      if (req.method === "POST" && p === "/api/ext/skills/import") return sendJson(res, 200, await importSkill(await readBodyBuf(req, 64 * 1024 * 1024)));
    } catch (e) { return sendJson(res, 200, { ok: false, message: e.message }); }
    return sendJson(res, 404, { error: "not found" });
  }
  return NEXT;
}
