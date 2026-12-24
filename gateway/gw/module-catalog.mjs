import fs from "node:fs";
import path from "node:path";
import { PREFIX, log } from "./config.mjs";

// ── 工具包模块只读目录（纯查询层，不依赖安装作业/组件/扩展门面） ──
export const DK = PREFIX ? path.join(PREFIX, "libexec/devkit") : "";

/** modules.json 的 dir 与 FILES 行共用同一相对路径校验：只认 $PREFIX 内的普通相对路径（196-供应链.3） */
export const safeModRel = (r) => typeof r === "string" && r.length > 0 && !r.includes("\0") && !r.includes("\\") &&
  !path.isAbsolute(r) && r.split("/").every((p) => p && p !== "." && p !== "..");

export function modulesInfo() {
  if (!DK) return null;
  let j;
  try {
    j = JSON.parse(fs.readFileSync(path.join(DK, "modules.json"), "utf8"));
  } catch {
    /* modules.json 缺失或不是合法 JSON 时按整包工具包处理 */
    return null;
  }
  // 0.6.9 审计 198 P1-19：modules.json 是合法 JSON 但形状不对（modules 不是数组、里面混了 null
  // 或缺 id / dir 的条目）时，坏条目会一路带到 envFactsKey 的定时器里抛 TypeError，
  // 网关崩了重启、重启再崩。这里只放行能用的条目；连模块表都不是数组就当没有模块表。
  if (!j || typeof j !== "object" || Array.isArray(j) || !Array.isArray(j.modules)) {
    log("[mod] modules.json 形状不对（modules 不是数组），按整包工具包处理");
    return null;
  }
  const n = j.modules.length;
  j.modules = j.modules.filter((m) => m && typeof m === "object" && typeof m.id === "string" && m.id && safeModRel(m.dir));
  if (j.modules.length !== n) log(`[mod] modules.json 里有 ${n - j.modules.length} 个坏条目，已忽略`);
  return j;
}

export const blockOf = (mj, id) => (mj.modules || []).find((m) => m.id === id) || null;
export const dirOf = (m) => path.join(PREFIX, m.dir);

export function modInstalled(mj, id) {
  const m = blockOf(mj, id);
  if (!m) return false;
  if (m.kind === "base") return true;
  return fs.existsSync(path.join(dirOf(m), ".ok")) && fs.existsSync(path.join(dirOf(m), "MANIFEST"));
}

/** 收集安装某模块时会一并补齐的未装块（依赖闭包 + 声明该模块为 user 的未装共享层）；忽略缺失引用以免坏表抛错 */
function modInstallClosure(mods, byId, installedIds, id) {
  const blocks = [], seen = new Set();
  const visit = (cur) => {
    const b = cur && !seen.has(cur) ? byId.get(cur) : null;
    if (!b) return;
    seen.add(cur);
    for (const d of b.deps || []) visit(d);
    if (!installedIds.has(cur)) blocks.push(b);
  };
  visit(id);
  for (const s of mods) if (s.kind === "shared" && !installedIds.has(s.id) && (s.users || []).includes(id)) visit(s.id);
  return blocks;
}

/** 组件要用、但已装模块尚未提供的底座包 → 要先装的模块（最小覆盖集，优先默认模块与更小增量体积）。
 *  共用小包允许跨模块重复携带，因此先扣掉已装块已提供的包，再对真正缺失的包求覆盖。整包工具包或不知道依赖时返回 [] */
export function modulesMissingFor(baseDeps) {
  const mj = modulesInfo();
  if (!mj || !Array.isArray(baseDeps)) return [];
  const mods = mj.modules || [], byId = new Map(), installedIds = new Set(), installedPkgs = new Set();
  for (const m of mods) {
    byId.set(m.id, m);
    if (!modInstalled(mj, m.id)) continue;
    installedIds.add(m.id);
    for (const p of m.packages || []) if (p && p.name) installedPkgs.add(p.name);
  }
  const missing = new Set(baseDeps.map((d) => (typeof d === "string" ? d : d && d.name)).filter((n) => n && !installedPkgs.has(n)));
  if (!missing.size) return [];

  const cands = [], coverable = new Set();
  for (const m of mods) {
    if (m.kind === "base" || m.kind === "shared" || installedIds.has(m.id)) continue;
    const chain = modInstallClosure(mods, byId, installedIds, m.id), cov = new Set();
    for (const b of chain) for (const p of b.packages || []) if (p && missing.has(p.name)) cov.add(p.name);
    if (!cov.size) continue;
    for (const n of cov) coverable.add(n);
    cands.push({ m, chain, cov, fullRank: m.full !== false ? 0 : 1 });
  }

  const uncovered = new Set(coverable), pickedIds = new Set(), pickedBlocks = new Set();
  const pick = (c) => {
    if (pickedIds.has(c.m.id)) return;
    pickedIds.add(c.m.id);
    for (const b of c.chain) pickedBlocks.add(b.id);
    for (const n of c.cov) uncovered.delete(n);
  };
  while (uncovered.size) {
    // 1) 唯一提供者必选：某缺包只落在单个候选模块（或其共享层）时先选它，避免多推荐冗余模块
    const providers = new Map();
    for (const c of cands) if (!pickedIds.has(c.m.id)) {
      for (const n of c.cov) if (uncovered.has(n)) { const l = providers.get(n); l ? l.push(c) : providers.set(n, [c]); }
    }
    let forced = false;
    for (const l of providers.values()) if (l.length === 1 && !pickedIds.has(l[0].m.id)) { pick(l[0]); forced = true; }
    if (forced) continue;
    // 2) 共用小包或共享层：按「覆盖缺包最多 → 优先 full 默认模块 → 增量装后体积最小 → 原序」贪心择一
    let best = null;
    for (const c of cands) if (!pickedIds.has(c.m.id)) {
      let gain = 0, inc = 0;
      for (const n of c.cov) if (uncovered.has(n)) gain++;
      if (!gain) continue;
      for (const b of c.chain) if (!pickedBlocks.has(b.id)) inc += Number(b.installed) || 0;
      if (!best || gain > best.gain || (gain === best.gain && (c.fullRank < best.c.fullRank
        || (c.fullRank === best.c.fullRank && inc < best.inc)))) best = { c, gain, inc };
    }
    if (!best) break;
    pick(best.c);
  }
  // 兜底：若某未装共享层没有未装的 user 模块（如共享层 .ok 缺失而 user 仍已装），仍上报该共享层以免误放行
  for (const n of coverable) missing.delete(n);
  for (const s of missing.size ? mods : []) if (s.kind === "shared" && !installedIds.has(s.id) && !pickedBlocks.has(s.id)
    && (s.packages || []).some((p) => p && missing.has(p.name))) pickedIds.add(s.id);
  return mods.filter((m) => pickedIds.has(m.id)).map((b) => ({ id: b.id, name: b.name }));
}
