// ─────────────────────────────────────────────────────────────────────
//  agy-usage-match.mjs —— AGY 用量步骤集合运算与滑窗对账纯算法（L0）
//
//  严格零内部依赖：仅含纯数据清洗、步骤压缩/二分插入、滑窗匹配与收据对账算法。
// ─────────────────────────────────────────────────────────────────────

export const INLINE_EXTRA_KEY_CAP = 5000;
export const INLINE_CLAUDE_TURN_CAP = 50000;
export const MAX_SHARD_KEYS = 500_000;
export const MAX_STATE_BYTES = 16 << 20;
export const MAX_RECEIPTS_PER_CONV = 200;
export const RECEIPT_TTL_MS = 7 * 86400e3;

const isPlainObj = (v) => v !== null && typeof v === "object" && !Array.isArray(v);

export function cleanIntSteps(arr) {
  if (!Array.isArray(arr)) return [];
  const out = [];
  const seen = new Set();
  for (const x of arr) {
    if (Array.isArray(x) && x.length === 2) {
      const a = Number(x[0]), b = Number(x[1]);
      if (Number.isInteger(a) && Number.isInteger(b) && a >= 0 && b >= a && (b - a) <= MAX_SHARD_KEYS) {
        for (let v = a; v <= b && out.length < MAX_SHARD_KEYS; v++) {
          if (!seen.has(v)) { seen.add(v); out.push(v); }
        }
      }
      continue;
    }
    const n = Number(x);
    if (Number.isInteger(n) && n >= 0 && !seen.has(n) && out.length < MAX_SHARD_KEYS) {
      seen.add(n);
      out.push(n);
    }
  }
  out.sort((a, b) => a - b);
  return out;
}

export function compressIntSteps(arr) {
  if (!Array.isArray(arr) || arr.length < 3) return Array.isArray(arr) ? arr : [];
  const out = [];
  let i = 0;
  while (i < arr.length) {
    let j = i;
    while (j + 1 < arr.length && arr[j + 1] === arr[j] + 1) j++;
    if (j - i >= 2) out.push([arr[i], arr[j]]);
    else {
      for (let k = i; k <= j; k++) out.push(arr[k]);
    }
    i = j + 1;
  }
  return out;
}

export function cleanStrKeys(arr, cap = MAX_SHARD_KEYS) {
  if (!Array.isArray(arr)) return [];
  const out = [];
  const seen = new Set();
  for (const x of arr) {
    if (typeof x !== "string" || !x || seen.has(x)) continue;
    seen.add(x);
    out.push(x);
    if (out.length >= cap) break;
  }
  return out;
}

export function mergeStrKeys(base, extra, cap = MAX_SHARD_KEYS) {
  if (!Array.isArray(extra) || !extra.length) return base;
  const seen = new Set(base);
  for (const x of extra) {
    if (typeof x !== "string" || !x || seen.has(x)) continue;
    if (base.length >= cap) break;
    seen.add(x);
    base.push(x);
  }
  return base;
}

export function cleanReceiptsList(arr) {
  if (!Array.isArray(arr)) return [];
  const out = [];
  const seen = new Set();
  const minTs = Date.now() - RECEIPT_TTL_MS;
  for (const r of arr) {
    if (!isPlainObj(r) || typeof r.id !== "string" || !r.id || seen.has(r.id)) continue;
    const tsMs = Number.isFinite(+r.tsMs) && +r.tsMs > 0 ? Math.floor(+r.tsMs) : 0;
    if (tsMs > 0 && tsMs < minTs) continue;
    const inT = Math.max(0, Math.floor(Number(r.in) || 0));
    const cacheT = Math.max(0, Math.floor(Number(r.cache) || 0));
    const outT = Math.max(0, Math.floor(Number(r.out) || 0));
    if (inT + cacheT + outT <= 0) continue;
    seen.add(r.id);
    out.push({ id: r.id, tsMs, in: inT, cache: cacheT, out: outT });
  }
  return out.slice(-MAX_RECEIPTS_PER_CONV);
}

export function hasStep(maxStep, extraSteps, sidx) {
  if (sidx <= maxStep) return true;
  if (!Array.isArray(extraSteps) || !extraSteps.length) return false;
  // extraSteps is kept sorted
  let lo = 0, hi = extraSteps.length - 1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    const v = extraSteps[mid];
    if (v === sidx) return true;
    if (v < sidx) lo = mid + 1;
    else hi = mid - 1;
  }
  return false;
}

export function addIntStep(conv, maxField, extraField, sidx) {
  if (!Number.isInteger(sidx) || sidx < 0) return false;
  let maxStep = Number.isInteger(conv[maxField]) ? conv[maxField] : -1;
  const extra = Array.isArray(conv[extraField]) ? conv[extraField] : (conv[extraField] = []);
  if (hasStep(maxStep, extra, sidx)) return false;
  if (sidx === maxStep + 1) {
    maxStep = sidx;
    if (extra.length) {
      let i = 0;
      while (i < extra.length && extra[i] === maxStep + 1) {
        maxStep++;
        i++;
      }
      if (i > 0) extra.splice(0, i);
    }
    conv[maxField] = maxStep;
    return true;
  }
  // Sorted insert
  let lo = 0, hi = extra.length;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (extra[mid] < sidx) lo = mid + 1;
    else hi = mid;
  }
  extra.splice(lo, 0, sidx);
  return true;
}

/** 滑窗查找最早精确匹配区间 [start, end]，保留原 O(turns × steps²) 语义但降为 O(turns × steps)（B6-10） */
export function findEarliestStepWindow(brainSteps, cursor, ti, tc, to) {
  const n = brainSteps.length;
  const targetTot = ti + tc + to;
  let end = cursor;
  let si = 0, sc = 0, so = 0;
  for (let start = cursor; start < n; start++) {
    if (end < start) { end = start; si = 0; sc = 0; so = 0; }
    while (end < n && (si + sc + so) < targetTot) {
      const st = brainSteps[end];
      si += Math.max(0, st.in || 0);
      sc += Math.max(0, st.cache || 0);
      so += Math.max(0, st.out || 0);
      end++;
    }
    if (end > start && si === ti && sc === tc && so === to) {
      return [start, end - 1];
    }
    if (end > start) {
      const st0 = brainSteps[start];
      si -= Math.max(0, st0.in || 0);
      sc -= Math.max(0, st0.cache || 0);
      so -= Math.max(0, st0.out || 0);
    }
  }
  return null;
}

export function matchRecordedSteps(brainSteps, jsonlTurns) {
  const matched = new Set();
  const unmatchedTurns = [];
  const matches = [];
  let cursor = 0;
  for (const turn of jsonlTurns || []) {
    const ti = Math.max(0, turn.in || 0), tc = Math.max(0, turn.cache || 0), to = Math.max(0, turn.out || 0);
    if (ti === 0 && tc === 0 && to === 0) continue;
    const found = findEarliestStepWindow(brainSteps, cursor, ti, tc, to);
    if (found) {
      const [s0, s1] = found;
      const stepKeys = [];
      for (let idx = s0; idx <= s1; idx++) {
        matched.add(brainSteps[idx].stepKey);
        stepKeys.push(brainSteps[idx].stepKey);
      }
      matches.push({ turn, stepKeys });
      cursor = s1 + 1;
    } else {
      unmatchedTurns.push(turn);
    }
  }
  return { matched, unmatchedTurns, matches };
}

export async function matchRecordedStepsAsync(brainSteps, jsonlTurns, { isAborted = null, yieldEveryOps = 40000 } = {}) {
  const matched = new Set();
  const unmatchedTurns = [];
  const matches = [];
  const n = brainSteps.length;
  let cursor = 0;
  let work = 0;
  for (const turn of jsonlTurns || []) {
    if (isAborted?.()) return { matched, unmatchedTurns, matches, aborted: true };
    const ti = Math.max(0, turn.in || 0), tc = Math.max(0, turn.cache || 0), to = Math.max(0, turn.out || 0);
    if (ti === 0 && tc === 0 && to === 0) continue;
    const found = findEarliestStepWindow(brainSteps, cursor, ti, tc, to);
    work += Math.max(1, n - cursor);
    if (found) {
      const [s0, s1] = found;
      const stepKeys = [];
      for (let idx = s0; idx <= s1; idx++) {
        matched.add(brainSteps[idx].stepKey);
        stepKeys.push(brainSteps[idx].stepKey);
      }
      matches.push({ turn, stepKeys });
      cursor = s1 + 1;
    } else {
      unmatchedTurns.push(turn);
    }
    if (work >= yieldEveryOps) {
      work = 0;
      await new Promise((r) => setImmediate(r));
    }
  }
  return { matched, unmatchedTurns, matches, aborted: false };
}

/** 对账延迟到达的 brain transcript 与此前 RPC 兜底记账收据：命中的步骤仅补去重键、不再重复加数（B6-06） */
export function reconcileFallbackReceiptsWith(receipts, steps, isRecorded) {
  if (!Array.isArray(receipts) || !receipts.length || !Array.isArray(steps) || !steps.length) {
    return { matchedKeys: new Set(), consumedIds: [] };
  }
  const unrecorded = steps.filter((st) => !isRecorded(st.stepKey));
  if (!unrecorded.length) return { matchedKeys: new Set(), consumedIds: [] };
  const matchedKeys = new Set();
  const consumedIds = [];
  const { matches, unmatchedTurns } = matchRecordedSteps(unrecorded, receipts);
  for (const { turn, stepKeys } of matches) {
    consumedIds.push(turn.id);
    for (const k of stepKeys) matchedKeys.add(k);
  }
  // 兜底：若 RPC 将缓存折入 input_tokens 导致 (in, cache) 拆分不同但 (in+cache, out) 一致且时间相近（±10 分钟），仍精准对账
  if (unmatchedTurns.length) {
    const remaining = unrecorded.filter((st) => !matchedKeys.has(st.stepKey));
    const foldedSteps = remaining.map((st) => ({ ...st, in: st.in + st.cache, cache: 0 }));
    const foldedReceipts = unmatchedTurns.map((r) => ({ ...r, in: r.in + r.cache, cache: 0 }));
    const folded = matchRecordedSteps(foldedSteps, foldedReceipts);
    const stepByKey = new Map(remaining.map((st) => [st.stepKey, st]));
    for (const { turn, stepKeys } of folded.matches) {
      const tsOk = !turn.tsMs || stepKeys.every((k) => {
        const st = stepByKey.get(k);
        return !st?.tsMs || Math.abs(st.tsMs - turn.tsMs) <= 600_000;
      });
      if (!tsOk) continue;
      consumedIds.push(turn.id);
      for (const k of stepKeys) matchedKeys.add(k);
    }
  }
  return { matchedKeys, consumedIds };
}

export function isDeletedMainSession(cid, conv, allUsageSids, usageStBySid) {
  if (!allUsageSids.has(cid)) return false;
  if (usageStBySid && !(usageStBySid.get(cid) > 0)) return false;
  if (conv && (conv.parentConv || conv.envelopeParent)) return false;
  if (conv && conv.firstType === "SYSTEM_MESSAGE" && !conv.hasUser) return false;
  return true;
}
