// ─────────────────────────────────────────────────────────────────────
//  codex-usage-receipt.mjs —— Codex Rollout 发现、游标辅助与收据预算扣减（L1）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG } from "./config.mjs";
import { isObj } from "./statefile.mjs";

const RECEIPT_MATCH_WINDOW_MS = 10 * 60_000;
const UUID_GLOBAL_RE = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/gi;

export function resolveCodexSessionsDir(overrideDir = null) {
  if (overrideDir && typeof overrideDir === "string") return overrideDir;
  return path.join(process.env.CODEX_HOME || path.join(CFG.home, ".codex"), "sessions");
}

/** 递归遍历全部 rollout JSONL / JSONL.ZST 文件（无 200 上限，严格跳过软链，同目录 .jsonl 优先去重 .jsonl.zst） */
export function listCodexRolloutFiles(sessionsDir = null) {
  const root = resolveCodexSessionsDir(sessionsDir);
  if (!root || !fs.existsSync(root)) return [];
  const plain = [];
  const zst = [];
  const stack = [root];
  while (stack.length > 0) {
    const dir = stack.pop();
    let entries;
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); }
    catch { /* 目录不可读时跳过该分支 */ continue; }
    for (const e of entries) {
      if (e.isSymbolicLink()) continue;
      const fp = path.join(dir, e.name);
      if (e.isDirectory()) stack.push(fp);
      else if (e.isFile() && /\.jsonl$/i.test(e.name)) plain.push(fp);
      else if (e.isFile() && /\.jsonl\.zst$/i.test(e.name)) zst.push(fp);
    }
  }
  const plainSet = new Set(plain);
  const files = [...plain];
  for (const fp of zst) {
    if (!plainSet.has(fp.slice(0, -4))) files.push(fp);
  }
  files.sort();
  return files;
}

export function extractCodexThreadIdFromName(fileName) {
  const base = String(fileName || "").replace(/\.jsonl(?:\.zst)?$/i, "");
  if (!base) return "";
  UUID_GLOBAL_RE.lastIndex = 0;
  let lastUuid = "", m;
  while ((m = UUID_GLOBAL_RE.exec(base)) !== null) lastUuid = m[0].toLowerCase();
  if (lastUuid) return lastUuid;
  const rm = /^rollout-\d{4}-\d{2}-\d{2}T\d{2}-\d{2}-\d{2}-(.+)$/i.exec(base);
  return rm ? rm[1].trim() : base;
}

export function makeEmptyCursor() {
  return {
    offset: 0, size: 0, mtimeMs: 0, decompressedSize: 0, threadId: "", parentId: "", model: "", providerId: "", turnId: "",
    firstTs: 0, hasUsage: false, clearedOffset: 0, maxUsageOffset: -1, maxBillOffset: -1, lastTotal: null,
  };
}

export function shapeCursor(raw) {
  if (!isObj(raw)) return makeEmptyCursor();
  const lt = isObj(raw.lastTotal) ? {
    totalIn: Math.max(0, Math.floor(Number(raw.lastTotal.totalIn) || 0)),
    cache: Math.max(0, Math.floor(Number(raw.lastTotal.cache) || 0)),
    out: Math.max(0, Math.floor(Number(raw.lastTotal.out) || 0)),
  } : null;
  return {
    offset: Math.max(0, Math.floor(Number(raw.offset) || 0)),
    size: Math.max(0, Math.floor(Number(raw.size) || 0)),
    mtimeMs: Number.isFinite(Number(raw.mtimeMs)) ? Number(raw.mtimeMs) : 0,
    decompressedSize: Math.max(0, Math.floor(Number(raw.decompressedSize) || 0)),
    threadId: typeof raw.threadId === "string" ? raw.threadId : "",
    parentId: typeof raw.parentId === "string" ? raw.parentId : "",
    model: typeof raw.model === "string" ? raw.model : "",
    providerId: typeof raw.providerId === "string" ? raw.providerId : "",
    turnId: typeof raw.turnId === "string" ? raw.turnId : "",
    firstTs: Math.max(0, Math.floor(Number(raw.firstTs) || 0)),
    hasUsage: Boolean(raw.hasUsage),
    clearedOffset: Math.max(0, Math.floor(Number(raw.clearedOffset) || 0)),
    maxUsageOffset: Number.isFinite(Number(raw.maxUsageOffset)) ? Math.floor(Number(raw.maxUsageOffset)) : -1,
    maxBillOffset: Number.isFinite(Number(raw.maxBillOffset)) ? Math.floor(Number(raw.maxBillOffset)) : -1,
    lastTotal: lt,
  };
}

export const isZstdRolloutPath = (fp) => /\.jsonl\.zst$/i.test(String(fp || ""));

export function isCursorAtEof(cursor, fstat, isZst) {
  if (!cursor || cursor.size !== fstat.size || cursor.mtimeMs !== fstat.mtimeMs) return false;
  return isZst ? (cursor.decompressedSize > 0 && cursor.offset >= cursor.decompressedSize) : cursor.offset >= fstat.size;
}

export function isRolloutTruncated(cursor, fstat, isZst) {
  if (!cursor) return false;
  if (isZst) return cursor.size > 0 && fstat.size < cursor.size;
  return fstat.size < cursor.offset;
}

export function resetCursorForTruncation(cursor) {
  cursor.offset = 0;
  cursor.size = 0;
  cursor.mtimeMs = 0;
  cursor.decompressedSize = 0;
  cursor.lastTotal = null;
  cursor.maxUsageOffset = -1;
  cursor.maxBillOffset = -1;
  cursor.clearedOffset = 0;
  cursor.turnId = "";
}

export function resolveRootSid(st, rawSid) {
  let cur = String(rawSid || "").trim();
  const seen = new Set();
  while (cur && Object.hasOwn(st.parents, cur) && !seen.has(cur)) {
    seen.add(cur);
    cur = String(st.parents[cur] || "").trim() || cur;
  }
  return cur;
}

export function updateCursorFromCtx(cursor, ctx, nextOffset, fstat, fallbackSid, decompressedSize) {
  cursor.offset = nextOffset;
  cursor.size = fstat.size;
  cursor.mtimeMs = fstat.mtimeMs;
  if (decompressedSize !== undefined) cursor.decompressedSize = Math.max(0, Math.floor(Number(decompressedSize) || 0));
  if (ctx.threadId || fallbackSid) cursor.threadId = ctx.threadId || fallbackSid;
  if (ctx.parentId) cursor.parentId = ctx.parentId;
  if (ctx.model) cursor.model = ctx.model;
  if (ctx.providerId) cursor.providerId = ctx.providerId;
  if (ctx.turnId) cursor.turnId = ctx.turnId;
  if (ctx.firstTs) cursor.firstTs = ctx.firstTs;
  if (ctx.hasUsage) cursor.hasUsage = true;
  if (ctx.lastTotal) cursor.lastTotal = { ...ctx.lastTotal };
  else if ("lastTotal" in ctx && ctx.lastTotal === null) cursor.lastTotal = null;
}

function readReceiptBudget(rec) {
  const remTotalIn = Number.isFinite(rec.remTotalIn) ? rec.remTotalIn : Math.max(0, Math.floor(Number(rec.totalIn) || 0));
  const remOut = Number.isFinite(rec.remOut) ? rec.remOut : Math.max(0, Math.floor(Number(rec.out) || 0));
  const remCache = Number.isFinite(rec.remCache)
    ? Math.min(remTotalIn, Math.max(0, rec.remCache))
    : Math.min(remTotalIn, Math.max(0, Math.floor(Number(rec.cache) || 0)));
  return { remTotalIn, remOut, remCache, empty: remTotalIn <= 0 && remOut <= 0 && remCache <= 0 };
}

/** 两阶段纯计划：计算收据可扣减的预算与剩余 step，绝不修改 st.receipts 或触发 markDirty */
export function planMatchingReceipt(st, rawSid, rootSid, step) {
  const rawLower = String(rawSid || "").toLowerCase();
  const rootLower = String(rootSid || "").toLowerCase();
  const stepTurn = String(step.turnId || "");
  const rem = { totalIn: step.totalIn, out: step.out, cache: step.cache };
  const exactTurn = [];
  const fitFallback = [];
  const partialFallback = [];

  for (const rec of Object.values(st.receipts || {})) {
    if (!isObj(rec) || rec.consumed) continue;
    const rSid = String(rec.sid || "").toLowerCase();
    const rConv = String(rec.convId || "").toLowerCase();
    if (!((rSid && (rSid === rootLower || rSid === rawLower)) || (rConv && (rConv === rawLower || rConv === rootLower)))) continue;
    const budget = readReceiptBudget(rec);
    if (budget.empty) continue;
    const recTurn = String(rec.turnId || "");
    if (stepTurn && recTurn && recTurn === stepTurn) {
      exactTurn.push({ rec, budget });
      continue;
    }
    if (stepTurn && recTurn && !recTurn.startsWith("run:") && recTurn !== stepTurn) continue;
    if (Math.abs((step.tsMs || 0) - (rec.tsMs || 0)) > RECEIPT_MATCH_WINDOW_MS) continue;
    if (rem.totalIn <= budget.remTotalIn && rem.out <= budget.remOut && rem.cache <= budget.remCache) fitFallback.push({ rec, budget });
    else partialFallback.push({ rec, budget });
  }

  const deductions = [];
  for (const group of [exactTurn, fitFallback, partialFallback]) {
    for (const { rec, budget } of group) {
      if (rem.totalIn <= 0 && rem.out <= 0 && rem.cache <= 0) break;
      const useIn = Math.min(rem.totalIn, budget.remTotalIn);
      const useOut = Math.min(rem.out, budget.remOut);
      const useCache = Math.min(rem.cache, budget.remCache);
      if (useIn + useOut + useCache <= 0) continue;
      const nextIn = budget.remTotalIn - useIn;
      const nextOut = budget.remOut - useOut;
      const nextCache = Math.min(nextIn, Math.max(0, budget.remCache - useCache));
      rem.totalIn -= useIn;
      rem.out -= useOut;
      rem.cache = Math.min(rem.totalIn, Math.max(0, rem.cache - useCache));
      deductions.push({
        rec,
        remTotalIn: nextIn,
        remOut: nextOut,
        remCache: nextCache,
        consumed: nextIn <= 0 && nextOut <= 0 && nextCache <= 0,
      });
    }
    if (rem.totalIn <= 0 && rem.out <= 0 && rem.cache <= 0) break;
  }

  if (rem.totalIn <= 0 && rem.out <= 0 && rem.cache <= 0) return { effStep: null, deductions };
  if (rem.totalIn === step.totalIn && rem.out === step.out && rem.cache === step.cache) return { effStep: step, deductions };
  return { effStep: { ...step, totalIn: rem.totalIn, out: rem.out, cache: rem.cache }, deductions };
}

/** 提交阶段：仅在账单/用量事务允许提交时真正扣减收据预算 */
export function applyReceiptDeductions(deductions, markDirty) {
  if (!Array.isArray(deductions) || !deductions.length) return false;
  for (const d of deductions) {
    d.rec.remTotalIn = d.remTotalIn;
    d.rec.remOut = d.remOut;
    d.rec.remCache = d.remCache;
    d.rec.consumed = d.consumed;
    if (typeof markDirty === "function") markDirty();
  }
  return true;
}

export function consumeMatchingReceipt(st, rawSid, rootSid, step, markDirty) {
  const plan = planMatchingReceipt(st, rawSid, rootSid, step);
  applyReceiptDeductions(plan.deductions, markDirty);
  return plan.effStep;
}
