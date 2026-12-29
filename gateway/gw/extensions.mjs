import fs from "node:fs";
import path from "node:path";
import { CFG, PREFIX, log, tz } from "./config.mjs";
import { NEXT, readBodyBuf, readJsonObj, sendJson } from "./http.mjs";
import { COMP_DIR, compIndex, compIndexCache, compRecord } from "./components.mjs";
import { ucAppBegin, ucAppWrote } from "./userconf.mjs";
import { extIdOk, extOff, saveExtOff } from "./extoff.mjs";
import { modulesInfo } from "./module-catalog.mjs";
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
const agentsSkillsDirPath = () => path.join(CFG.home, ".agents", "skills");

function evictAgyPoolIfNeeded(reason) {
  if (engineProfile(getEngineName()).isCodex) return;
  try { poolPort().reloadMcpServers?.()?.catch?.((e) => log(`[ext] 扩展变更回收 AGY 空闲进程失败 (${reason})：${e?.message || e}`)); }
  catch (e) { log(`[ext] 扩展变更回收 AGY 空闲进程失败 (${reason})：${e?.message || e}`); }
}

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
function skillModeForDir(ov, dirName, fullDir) {
  if (!ov) return "on";
  const byPath = ov.__byPath;
  if (byPath && fullDir) {
    const abs = path.resolve(fullDir).replace(/\/+$/, "");
    let rp = "";
    try { rp = path.resolve(fs.realpathSync(fullDir)).replace(/\/+$/, ""); } catch { /* 路径不存在时按绝对路径与名称回退 */ }
    for (const cand of [rp, abs, rp ? path.join(rp, "SKILL.md") : "", abs ? path.join(abs, "SKILL.md") : ""]) {
      if (cand && Object.prototype.hasOwnProperty.call(byPath, cand)) return byPath[cand] === false ? "off" : "on";
    }
  }
  return SKILL_MODES.includes(ov[dirName]) ? ov[dirName] : "on";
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
    const fullDir = path.join(baseDir, d.name);
    const m = skillMeta(fullDir);
    if (requireMeta && !m) continue;
    seen.add(d.name);
    const mode = toggleable ? skillModeForDir(ov, d.name, fullDir) : "on";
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
function listSkills(ovOverride = null) {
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
  const fromComp = new Map(), ov = ovOverride || skillOverrides();
  try {
    for (const f of fs.readdirSync(COMP_DIR)) {
      if (f.endsWith(".json")) { const r = compRecord(f.slice(0, -5)); if (r && r.skill) fromComp.set(r.skill, f.slice(0, -5)); }
    }
  } catch {
    /* 组件目录不可读时忽略 */
  }
  const seen = new Set();
  const items = [];
  const isCodex = engineProfile(getEngineName()).isCodex;
  const toggleableSet = isCodex ? new Set(listToggleableSkillDirs()) : null;
  for (const d of ents) {
    if (d.name.startsWith(".")) continue;
    if (!d.isDirectory() && !d.isSymbolicLink()) continue;
    seen.add(d.name);
    const fullDir = path.join(baseDir, d.name);
    const m = skillMeta(fullDir);
    // 组件技能的 SKILL.md 是中文写的（给模型看的触发说明）：非中文界面显示组件索引里的英文简介
    const cid = fromComp.get(d.name) || "", ce = cid && compIndexCache.data && compIndexCache.data.components[cid];
    // 没有 SKILL.md 的目录也列出来（orphan）：官方目录里同名安装会提示「已有同名技能」，这里不列就删不掉，
    // 用户在「显示未安装 / 安装说同名」之间打转（195-J.10）
    const mode = skillModeForDir(ov, d.name, fullDir);
    const toggleable = isCodex && toggleableSet.has(d.name);
    if (!m) items.push({ dir: d.name, name: d.name, description: "", descEn: "", component: cid, official: false, orphan: true, source: baseSource, readonly: false, deletable: true, toggleable, mode });
    else items.push({ dir: d.name, name: m.name || d.name, description: m.description, descEn: (ce && ce.desc && ce.desc.en) || "", component: cid, official: false, source: baseSource, readonly: false, deletable: true, toggleable, mode });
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
  if (!engineProfile(getEngineName()).isCodex) return poolPort().setSkillMode(dir, mode, opts);
  if (!dir || dir.startsWith(".") || dir === ".system") return { ok: false, message: "bad name" };
  if (!skillDirOk(dir, listToggleableSkillDirs())) return { ok: false, message: "bad name" };
  if (!SKILL_MODES.includes(mode)) return { ok: false, message: "bad mode" };
  return poolPort().setSkillMode(dir, mode, opts);
}

// 按资源键（组件/模块 id 与共享 MCP 名）严格字典序串行化整笔启停事务，
// 防止同 ID 或共享 MCP 的并发失败回滚越过后续成功写入，且绝不在非重入 EXT_LOCK 内重入。
const SET_OFF_QUEUES = new Map();
function withResourceQueues(rawKeys, fn) {
  const keys = [...new Set(rawKeys.filter(Boolean))].sort();
  const acquire = (idx) => {
    if (idx >= keys.length) return Promise.resolve().then(fn);
    const key = keys[idx];
    const prev = SET_OFF_QUEUES.get(key) || Promise.resolve();
    let release;
    const gate = new Promise((r) => { release = r; });
    const tail = prev.then(() => gate);
    SET_OFF_QUEUES.set(key, tail);
    return prev.then(() => acquire(idx + 1)).finally(() => {
      release();
      if (SET_OFF_QUEUES.get(key) === tail) SET_OFF_QUEUES.delete(key);
    });
  };
  return acquire(0);
}

/** 组件 / 工具包模块：只记名单（命令文件不动）；组件自带的技能与 MCP 按归属校验后事务联动。 */
async function setOff(kind, id, on) {
  if (!extIdOk(id)) return { ok: false, message: "bad id" };
  const initialRec = kind === "comp" ? compRecord(id) : null;
  const initialMcp = initialRec && typeof initialRec.mcp === "string" && extIdOk(initialRec.mcp) ? initialRec.mcp : "";
  return withResourceQueues([`${kind}:${id}`, initialMcp ? `mcp:${initialMcp}` : ""], async () => {
    let rec = null, skill = "", mcpName = "";
    if (kind === "comp") {
      rec = compRecord(id);
      if (!rec) return { ok: false, message: tz("没装这个组件") };
      skill = typeof rec.skill === "string" && extIdOk(rec.skill) ? rec.skill : "";
      mcpName = typeof rec.mcp === "string" && extIdOk(rec.mcp) ? rec.mcp : "";
    } else if (kind === "mod") {
      const mj = modulesInfo();
      const m = mj && (mj.modules || []).find((x) => x && x.id === id);
      if (!m || m.required || m.kind === "shared") return { ok: false, message: tz("这个模块不能停用") };
    } else return { ok: false, message: "bad kind" };

    // H03 + H08：改写 extOff / 技能前先在 MCP 写锁内复核所有权与可预检拒绝条件（如 tools 子表）
    let effectiveMcp = mcpName;
    let mcpSkippedOwnerMismatch = false;
    if (effectiveMcp) {
      const pre = on
        ? await enableMcp(effectiveMcp, { verifyComponentOwner: rec, precheckOnly: true })
        : await disableMcp(effectiveMcp, { verifyComponentOwner: rec, precheckOnly: true });
      if (pre?.ownerMismatch) {
        effectiveMcp = "";
        mcpSkippedOwnerMismatch = true;
        log(`[ext] 组件 ${id} 跳过联动 MCP ${mcpName}：目标配置已不再归属该组件`);
      } else if (pre?.notFound || pre?.reason === "not_found") {
        effectiveMcp = "";
      } else if (pre && !pre.ok) {
        return { ok: false, ...(pre.reason ? { reason: pre.reason } : {}), message: pre.message || tz("联动 MCP 切换失败") };
      }
    }

    const step = await withExtLock(() => {
      const off = extOff(), set = new Set(off[kind]), wasOff = set.has(id);
      if (on) set.delete(id); else set.add(id);
      off[kind] = [...set];
      if (!saveExtOff(off)) return { ok: false, message: tz("停用名单写不进去") };
      const skillRoot = activeSkillsDir();
      let skillToggled = false, skillSnapshot = null;
      if (skill && fs.existsSync(path.join(skillRoot, skill))) {
        try {
          const skRes = poolPort().toggleComponentSkill(skill, on);
          if (skRes && skRes.ok === false) throw new Error(skRes.message || tz("技能开关没写进去"));
          skillToggled = true;
          skillSnapshot = skRes?.snapshot || null;
        } catch (e) {
          const cur = extOff(), curSet = new Set(cur[kind]);
          if (wasOff) curSet.add(id); else curSet.delete(id);
          cur[kind] = [...curSet];
          const rbOk = saveExtOff(cur);
          return {
            ok: false,
            ...(rbOk ? {} : { rollbackFailed: true }),
            message: rbOk ? (e.message || tz("技能开关没写进去")) : tz("技能开关没写进去，且停用名单回滚失败，请重试"),
          };
        }
      }
      return { ok: true, wasOff, skill: skillToggled ? skill : "", skillSnapshot };
    });
    if (!step.ok) return step;

    if (effectiveMcp) {
      const rev = poolPort().currentExtRevision();
      const mcpOpts = { verifyComponentOwner: rec, ...(rev ? { expectedRevision: rev } : {}) };
      const mr = on ? await enableMcp(effectiveMcp, mcpOpts) : await disableMcp(effectiveMcp, mcpOpts);
      if (mr?.ownerMismatch) {
        mcpSkippedOwnerMismatch = true;
        log(`[ext] 组件 ${id} 跳过联动 MCP ${effectiveMcp}：目标配置已不再归属该组件`);
      } else if (mr && !mr.ok && !mr.notFound && mr.reason !== "not_found") {
        const rb = await withExtLock(() => {
          const cur = extOff(), curSet = new Set(cur[kind]);
          if (step.wasOff) curSet.add(id); else curSet.delete(id);
          cur[kind] = [...curSet];
          const offRestored = saveExtOff(cur);
          let skillRestored = true, skillErr = "";
          if (step.skill) {
            try {
              const rr = poolPort().toggleComponentSkill(step.skill, !on, step.skillSnapshot ? { restoreSnapshot: step.skillSnapshot } : {});
              if (rr && rr.ok === false) { skillRestored = false; skillErr = rr.message || rr.reason || "skill_restore_failed"; }
            } catch (err) {
              skillRestored = false;
              skillErr = err?.message || String(err);
            }
          }
          publishToolSnapshot();
          return { ok: offRestored && skillRestored, offRestored, skillRestored, skillErr };
        });
        if (!rb.ok) {
          log(`[ext] 组件 ${id} 联动 MCP 失败后回滚未完成：offRestored=${rb.offRestored} skillRestored=${rb.skillRestored} ${rb.skillErr}`);
          return {
            ok: false,
            rollbackFailed: true,
            rollbackError: rb.skillErr || (!rb.offRestored ? "extoff_restore_failed" : "rollback_failed"),
            message: tz("联动 MCP 切换失败，且状态回滚未完成，请刷新后重试"),
          };
        }
        return { ok: false, ...(mr.reason ? { reason: mr.reason } : {}), message: mr.message || tz("联动 MCP 切换失败") };
      }
    }
    publishToolSnapshot();
    log(`${kind === "comp" ? "组件" : "模块"} ${id} ${on ? "已启用" : "已停用"}`);
    return { ok: true, ...(mcpSkippedOwnerMismatch ? { mcpSkippedOwnerMismatch: true } : {}) };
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
  evictAgyPoolIfNeeded("skill-delete");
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
      const op = p.match(/^\/api\/ext\/plugins\/(uninstall|enable|disable)$/);
      if (req.method === "POST" && op) {
        const r = await pluginOp(op[1], String(body.id || ""));
        if (r.ok) log(`插件 ${op[1]} ${body.id}`);
        return sendJson(res, 200, r);
      }
      const extStatus = (r) => (r && (r.status === 409 || r.code === "REVISION_CONFLICT" || r.reason === "revision_conflict" || r.reason === "revision_required") ? 409 : 200);
      if (req.method === "GET" && p === "/api/ext/mcp") {
        const mcpRes = await listMcp();
        if (mcpRes && !Array.isArray(mcpRes) && mcpRes.ok === false) return sendJson(res, 200, mcpRes);
        const rev = (mcpRes && typeof mcpRes.__revision === "string" && mcpRes.__revision) || poolPort().currentExtRevision();
        return sendJson(res, 200, { items: Array.isArray(mcpRes) ? mcpRes : [], ...(rev ? { revision: rev } : {}) });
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
        const isCodex = engineProfile(getEngineName()).isCodex;
        const ov = skillOverrides();
        if (isCodex && ov && ov.__snapshotError) {
          return sendJson(res, 200, {
            ok: false,
            transientError: true,
            reason: ov.__snapshotError.reason || "read_failed",
            message: tz("配置文件暂时无法读取或格式异常，请稍后重试"),
          });
        }
        const rev = isCodex ? (typeof ov?.__revision === "string" ? ov.__revision : poolPort().currentExtRevision("skills")) : "";
        return sendJson(res, 200, {
          items: listSkills(ov),
          dir: activeSkillsDir(),
          ...(isCodex ? { agentsDir: agentsSkillsDirPath(), revision: rev } : {}),
          sealed: false,
        });
      }
      if (req.method === "POST" && p === "/api/ext/skills/delete") return sendJson(res, 200, deleteSkill(String(body.dir || "")));
      if (req.method === "POST" && p === "/api/ext/skills/import") {
        const ac = new AbortController();
        const onDisconnect = () => { if (!res.writableFinished) ac.abort(new Error("client disconnected")); };
        if (typeof req?.once === "function") req.once("aborted", onDisconnect);
        if (typeof res?.once === "function") res.once("close", onDisconnect);
        let committedAny = false;
        try {
          const buf = await readBodyBuf(req, 64 * 1024 * 1024, { signal: ac.signal });
          if (ac.signal.aborted || res.writableEnded || res.destroyed) return;
          const r = await importSkill(buf, { signal: ac.signal, onCommitted: () => { committedAny = true; } });
          if (r && r.ok) committedAny = true;
          if (res.writableEnded || res.destroyed) return;
          return sendJson(res, 200, r);
        } finally {
          if (committedAny) evictAgyPoolIfNeeded("skill-import");
          if (typeof req?.off === "function") req.off("aborted", onDisconnect);
          if (typeof res?.off === "function") res.off("close", onDisconnect);
        }
      }
    } catch (e) {
      if (res.writableEnded || res.destroyed) return;
      return sendJson(res, 200, { ok: false, message: e.message });
    }
    return sendJson(res, 404, { error: "not found" });
  }
  return NEXT;
}
