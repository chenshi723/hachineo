// ─────────────────────────────────────────────────────────────────────
//  usage-ledger.mjs —— 用量账本（ccapp-usage.json）唯一状态所有者与落盘写者
//  说明：严格位于下层（仅依赖 config / statefile / crashguard），
//        绝不反向引入 usage / agy-usage / devside / login / notices / ccverified。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { isObj, loadState, saveState } from "./statefile.mjs";
import { onShutdown } from "./crashguard.mjs";

// ── 使用统计：按 UTC 刻钟记录，前端换时区后仍能按本地日期分组 ──
// hours 留给旧版只知道整点的记录；新记录和从会话补回的记录在 quarters，两个表不重复。
// since：开始实时记录的时刻；它之前的小时可以从历史会话补算（imported 记补算时间，null = 还没补过）。
// 桶：m 消息数、t 回复轮数、tl 工具调用、i 输入 token（含缓存）、o 输出 token、s 当时用过的会话、md 各模型的轮数；x = 补算来的
//     （0.3.13 起）c 读缓存的输入 token（i 的一部分，算缓存命中）、mt 各模型的 token（i+o）、st 各会话的 token（i+o，用量页「最费的对话」）
const USAGE_FILE = path.join(CFG.home, "ccapp-usage.json");
export const QUARTER_MS = 15 * 60_000;
export const usageQuarter = (ts) => Math.floor(ts / QUARTER_MS);
const usageDefault = () => ({ v: 1, since: Date.now(), imported: null, off: false, hours: {}, quarters: {} });
export const USAGE = usageDefault();
let USAGE_UNREADABLE = false, USAGE_WARNED = false;

// hours / quarters 必须是普通对象：是数组/字符串时 usageAdd 会往上面写属性，在 stdout data 回调里把网关带走（P1-14）。
// 语法坏、形状不对一律留底成 .bad-* 再按默认值起（195-Z.2；以前解析失败不加保护，下一次 5 秒防抖就把原文件盖了）
const usageShape = (j) => {
  if (!isObj(j)) return undefined;
  const u = { ...j };
  for (const name of ["hours", "quarters"]) {
    if (j[name] !== undefined && !isObj(j[name])) return undefined;
    u[name] = j[name] || {};
    for (const [k, b] of Object.entries(u[name])) if (!/^\d+$/.test(k) || !isObj(b)) delete u[name][k];
  }
  u.since = Number.isFinite(+u.since) ? +u.since : Date.now();
  u.imported = Number.isFinite(+u.imported) ? +u.imported : null;
  u.off = !!u.off;
  u.v = +u.v || 1;
  if (typeof j.lastBrainBatchId === "string" && j.lastBrainBatchId) u.lastBrainBatchId = j.lastBrainBatchId;
  else delete u.lastBrainBatchId;
  return u;
};

{
  let st = null; try { st = fs.lstatSync(USAGE_FILE); } catch { /* 首次启动尚无用量文件，后续走默认值 */ }
  // 文件在但读不了（不是普通文件 / 太大）：别用默认值把它覆盖掉
  if (st && (!st.isFile() || st.size > (8 << 20))) USAGE_UNREADABLE = true;
  else Object.assign(USAGE, loadState(USAGE_FILE, { shape: usageShape, fallback: usageDefault, max: 8 << 20 }).data);
}

let usageTimer = null;
let usageDirty = false;
let flushedUsageBatchId = null;

function usageWrite() {
  if (USAGE_UNREADABLE) {
    if (!USAGE_WARNED) { USAGE_WARNED = true; log("使用统计文件读不了，暂停写盘，避免覆盖原文件"); }
    return false;
  }
  const ok = saveState(USAGE_FILE, USAGE, { pretty: false });
  if (ok) {
    usageDirty = false;
    flushedUsageBatchId = USAGE.lastBrainBatchId || "";
  }
  return ok;
}

/** now=true 立即写（返回是否写成）；否则 500ms 防抖（返回 true 只表示已排上） */
function usageSave(now) {
  usageDirty = true;
  clearTimeout(usageTimer); usageTimer = null;
  if (now) return usageWrite();
  usageTimer = setTimeout(() => { usageTimer = null; usageWrite(); }, 500);
  return true;
}

/** SIGTERM 收尾：把防抖里还没落盘的那一段写下去（server.mjs 的退出流程要调，195-W.2） */
export function flushUsage(onlyIfDirty = false) {
  if (onlyIfDirty && !usageDirty && !usageTimer) return true;
  clearTimeout(usageTimer); usageTimer = null;
  return usageWrite();
}

onShutdown("用量", () => flushUsage(false));
if (!USAGE_UNREADABLE && !fs.existsSync(USAGE_FILE)) {
  USAGE.v = 2;
  usageSave(true);
}

export function usageBucket(buckets, key) {
  return buckets[key] || (buckets[key] = { m: 0, t: 0, tl: 0, i: 0, o: 0, c: 0, s: [], md: {}, mt: {}, st: {} });
}

export function usageMerge(dst, src, sign) {
  for (const k of ["m", "t", "tl", "i", "o", "c"]) dst[k] = Math.max(0, (dst[k] || 0) + sign * (src[k] || 0));
  for (const k of ["md", "mt", "st"]) for (const [n, v] of Object.entries(src[k] || {})) {
    const x = ((dst[k] ||= {})[n] || 0) + sign * v;
    if (x > 0) dst[k][n] = x; else delete dst[k][n];
  }
  if (sign > 0) for (const id of src.s || []) if (!(dst.s ||= []).includes(id) && dst.s.length < 200) dst.s.push(id);
}

// 降级再升级的窗口：旧版把补算写在 hours（带 x），新版写在 quarters（也带 x），
// 两段是同一份 since 之前的补算——quarters 里有补算时，旧 hours 里带 x 的桶只信 quarters，不然翻倍。
export function usageLegacyHours(quarters, legacy) {
  if (!Object.values(quarters).some((b) => b.x)) return legacy;
  const out = {};
  for (const [h, b] of Object.entries(legacy)) if (!b.x) out[h] = b;
  return out;
}

// 兼容原来的按小时接口，也用于给 v1 的整点记录补上后来增加的字段。
export function usageHourly(quarters, legacy = {}) {
  const totals = {};
  for (const [q, b] of Object.entries(quarters)) usageMerge(usageBucket(totals, Math.floor(+q / 4)), b, 1);
  for (const [h, b] of Object.entries(usageLegacyHours(quarters, legacy))) {
    if (totals[h]) usageMerge(totals[h], b, 1);
    else totals[h] = b;
  }
  return totals;
}

function removeImportedEdge(buckets, key) {
  const b = buckets[key];
  if (!b?.xi) return false;
  usageMerge(b, b.xi, -1);
  delete b.xi;
  if (!(b.m || b.t || b.tl || b.i || b.o || b.c)) delete buckets[key];
  return true;
}

export function usageAdd(d, sid, model, ts) {
  if (USAGE.off) return;
  const b = usageBucket(USAGE.quarters, usageQuarter(ts || Date.now()));
  for (const k of ["m", "t", "tl", "i", "o", "c"]) if (d[k]) b[k] = (b[k] || 0) + d[k];
  if (sid && !b.s.includes(sid) && b.s.length < 200) b.s.push(sid);
  if (model && d.t) b.md[model] = (b.md[model] || 0) + d.t;
  const tok = (d.i || 0) + (d.o || 0);
  if (tok && model) (b.mt || (b.mt = {}))[model] = (b.mt[model] || 0) + tok;
  if (tok && sid) (b.st || (b.st = {}))[sid] = (b.st[sid] || 0) + tok;
  usageSave();
}

export function applyUsageBatchOps(ops) {
  if (!Array.isArray(ops)) return;
  for (const op of ops) usageAdd(op.d, op.sid, op.model, op.ts);
}

export function hasUsageEntries() {
  return Object.keys(USAGE.quarters || {}).length > 0 || Object.keys(USAGE.hours || {}).length > 0;
}

export function getUsageMeta() {
  return { since: USAGE.since, imported: USAGE.imported, off: !!USAGE.off, v: USAGE.v || 1 };
}

export function needsUsageV2Backfill() {
  return (USAGE.v || 1) < 2 && !!USAGE.imported;
}

export function getUsageSnapshot(detail) {
  const buckets = detail === "quarter"
    ? { hours: usageLegacyHours(USAGE.quarters, USAGE.hours), quarters: USAGE.quarters }
    : { hours: usageHourly(USAGE.quarters, USAGE.hours) };
  return { since: USAGE.since, imported: USAGE.imported, off: !!USAGE.off, ...buckets };
}

export function collectUsageSessionStats(usageObj = USAGE) {
  const usageStBySid = new Map();
  const mainUsageSids = new Set();
  const allUsageSids = new Set();
  let maxTokenTsMs = 0;
  for (const [name, unitMs] of [["hours", 3600e3], ["quarters", QUARTER_MS]]) {
    for (const [k, b] of Object.entries(usageObj?.[name] || {})) {
      if (!isObj(b)) continue;
      if ((b.i || 0) + (b.o || 0) + (b.c || 0) > 0) {
        const endMs = (+k + 1) * unitMs;
        if (endMs > maxTokenTsMs) maxTokenTsMs = endMs;
      }
      const isMainBucket = !!(b.m || b.t || b.tl || name === "hours");
      for (const sid of b.s || []) {
        allUsageSids.add(sid);
        if (isMainBucket) mainUsageSids.add(sid);
      }
      for (const [sid, v] of Object.entries(b.st || {})) {
        allUsageSids.add(sid);
        if (isMainBucket) mainUsageSids.add(sid);
        usageStBySid.set(sid, (usageStBySid.get(sid) || 0) + (Number(v) || 0));
      }
    }
  }
  return { usageStBySid, mainUsageSids, allUsageSids, maxTokenTsMs };
}

export function getUsageLastBrainBatchId() {
  return USAGE.lastBrainBatchId || "";
}

export function getFlushedUsageBatchId() {
  if (flushedUsageBatchId === null) flushedUsageBatchId = USAGE.lastBrainBatchId || "";
  return flushedUsageBatchId;
}

export function setFlushedUsageBatchId(id) {
  flushedUsageBatchId = typeof id === "string" ? id : "";
}

export function setUsageLastBrainBatchId(id) {
  // 在首次改写内存 lastBrainBatchId 前先固化磁盘基线，防止同进程刷盘失败被误判为已落盘
  getFlushedUsageBatchId();
  if (typeof id === "string" && id) USAGE.lastBrainBatchId = id;
  else delete USAGE.lastBrainBatchId;
  usageDirty = true;
}

export function stripUsageQuarterXi() {
  let stripped = false;
  for (const b of Object.values(USAGE.quarters || {})) {
    if (isObj(b) && b.xi) {
      delete b.xi;
      stripped = true;
    }
  }
  if (stripped) usageDirty = true;
  return stripped;
}

export function ensureUsageSinceIfEmpty(now = Date.now()) {
  if (!hasUsageEntries()) USAGE.since = now;
  return USAGE.since;
}

export function setUsageOff(off) {
  const before = USAGE.off;
  USAGE.off = !!off;
  if (!usageSave(true)) {
    USAGE.off = before;
    return { ok: false, off: before };
  }
  return { ok: true, off: USAGE.off };
}

export function clearUsageLedger({ all = false, from, to, now = Date.now() } = {}) {
  const before = { hours: USAGE.hours, quarters: USAGE.quarters, since: USAGE.since, imported: USAGE.imported };
  if (all) {
    USAGE.hours = {};
    USAGE.quarters = {};
    USAGE.since = now;
    USAGE.imported = now;
  } else {
    const f = Number(from), t = Number(to);
    if (!(f < t)) return { ok: false, error: "bad range" };
    // 旧整点记录跨越月界时无法拆开，只清完全落在所选月份里的桶。
    const outside = (buckets, ms) => Object.fromEntries(Object.entries(buckets).filter(([k]) => +k * ms < f || (+k + 1) * ms > t));
    USAGE.hours = outside(USAGE.hours, 3600e3);
    USAGE.quarters = outside(USAGE.quarters, QUARTER_MS);
  }
  if (!usageSave(true)) {
    Object.assign(USAGE, before);
    return { ok: false, error: "write_failed" };
  }
  return { ok: true, clearedAt: USAGE.since, prevUsage: before };
}

export function applyUsageExtraOnlyBackfill(quarters) {
  for (const [k, b] of Object.entries(usageHourly(quarters))) {
    const o = USAGE.hours[k];
    if (o) { o.c = b.c; o.mt = b.mt; o.st = b.st; }
  }
  const prevV = USAGE.v;
  USAGE.v = 2;
  if (!usageSave(true)) {
    USAGE.v = prevV;
    return false;
  }
  return true;
}

export function mergeUsageImportQuarters(until, quarters) {
  // Step 1 增量合并：绝不删 < oldHour / < until 旧桶（保住 11-28~12-02 已删旧主会话记录）
  const oldHour = Math.floor(until / 4);
  let mutated = removeImportedEdge(USAGE.hours, oldHour);
  const edge = quarters[until];
  delete quarters[until];
  for (const [k, b] of Object.entries(quarters)) {
    const dst = usageBucket(USAGE.quarters, k);
    usageMerge(dst, b, 1);
    dst.x = 1;
    mutated = true;
  }
  // 交界刻钟里 since 之后是实时数据；重补时先减掉上次补入的那一份（若旧版留过 xi）。
  if (removeImportedEdge(USAGE.quarters, until)) mutated = true;
  if (edge) {
    const b = usageBucket(USAGE.quarters, until);
    usageMerge(b, edge, 1);
    mutated = true;
  }
  if (mutated) usageDirty = true;
  return mutated;
}

export function markUsageImportComplete(ts = Date.now()) {
  const prevImported = USAGE.imported;
  const prevV = USAGE.v;
  USAGE.imported = ts;
  USAGE.v = 2;
  if (!usageSave(true)) {
    USAGE.imported = prevImported;
    USAGE.v = prevV;
    return false;
  }
  return true;
}
