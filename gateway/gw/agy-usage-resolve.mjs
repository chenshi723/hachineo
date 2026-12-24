// ─────────────────────────────────────────────────────────────────────
//  agy-usage-resolve.mjs —— AGY 会话溯源、模型/供应商归属与三文件提交协议（L2）
//
//  提供 RootResolver、供应商与模型解析、Journal 恢复钩子及 RPC 兜底收据提交。
// ─────────────────────────────────────────────────────────────────────
import { SID_RE, log } from "./config.mjs";
import {
  normAgyModel,
  parseBrainTranscriptLine as parseBrainLine,
  readTranscriptRangeSync as readTranscriptRange,
} from "./usage-jsonl.mjs";
import { RUNS } from "./runs.mjs";
import { ACP_POOL } from "./acp-pool.mjs";
import {
  applyUsageBatchOps,
  collectUsageSessionStats,
  flushUsage,
  getFlushedUsageBatchId,
  getUsageLastBrainBatchId,
  hasUsageEntries,
  setFlushedUsageBatchId,
  setUsageLastBrainBatchId,
  usageAdd,
} from "./usage-ledger.mjs";
import {
  executeBrainCommitBatch,
  makeBrainBatchId,
  readPendingBrainJournal,
} from "./agy-journal.mjs";
import {
  AGY_JOURNAL_FILE,
  STATE,
  applyStateMarks,
  defaultConvState,
  flushStateOnly,
  isCapacityBlocked,
  listClaudeProjectFiles,
  lstatTranscriptPath,
} from "./agy-usage-store.mjs";
import {
  BILL,
  PROVIDER,
  flushBill,
  getBillLastBrainBatchId,
  noteTokenDelta,
  providerById,
  setBillLastBrainBatchId,
} from "./providers.mjs";
import { peekSessionPin } from "./session-pins.mjs";

/** 结合接口协议解析实际记账模型：OpenAI 兼容接口始终由本机转发层替换为上游配置模型，
 *  不采信 agy 写入 brain 转录本的 gemini-3.1-pro 占位名。 */
export function resolveUsageModel(rawModel, providerId = "", explicitModel = "") {
  const pid = typeof providerId === "string" ? providerId.trim() : "";
  const prov = pid ? providerById(pid) : null;
  if (prov?.protocol === "openai") {
    const real = String(explicitModel || prov.defaultModel || "").trim();
    if (real) return real;
  }
  return normAgyModel(rawModel || explicitModel || "antigravity");
}

let flushedBillBatchId = null;

export function getFlushedBillBatchId() {
  if (flushedBillBatchId === null) flushedBillBatchId = getBillLastBrainBatchId() || "";
  return flushedBillBatchId;
}

export function setFlushedBillBatchId(id) {
  flushedBillBatchId = typeof id === "string" ? id : "";
}

export function getCommitHooks() {
  return {
    getUsageBatchId: getUsageLastBrainBatchId,
    setUsageBatchId: setUsageLastBrainBatchId,
    getFlushedUsageBatchId,
    setFlushedUsageBatchId,
    applyUsageOp: (op) => { usageAdd(op.d, op.sid, op.model, op.ts); },
    flushUsage: () => flushUsage(false),
    getBillBatchId: () => getBillLastBrainBatchId(),
    setBillBatchId: (id) => {
      getFlushedBillBatchId();
      setBillLastBrainBatchId(id);
    },
    getFlushedBillBatchId,
    setFlushedBillBatchId,
    applyBillOp: (op) => { noteTokenDelta(op.pid, op.d, op.ts); },
    flushBill: () => flushBill(true),
    applyStateMarks,
    flushState: () => flushStateOnly(true),
  };
}

export function recoverPendingBrainJournal() {
  const pending = readPendingBrainJournal(AGY_JOURNAL_FILE);
  if (!pending) return { ok: true, pending: false, recovered: false };
  const res = executeBrainCommitBatch(AGY_JOURNAL_FILE, pending, getCommitHooks(), { skipJournalWrite: true });
  if (!res.ok) {
    log(`[agy-usage] 恢复未完成记账批次 ${pending.batchId} 失败（phase=${res.phase}）`);
    return {
      ok: false,
      pending: true,
      recovered: false,
      batchId: pending.batchId,
      phase: res.phase || "journal",
      ...(res.crashedAt ? { crashedAt: res.crashedAt } : {}),
      ...(isCapacityBlocked() ? { capacityBlocked: true } : {}),
    };
  }
  return { ok: true, pending: true, recovered: true, batchId: pending.batchId };
}

export function hasExistingLedger() {
  if (hasUsageEntries()) return true;
  if (Object.keys(BILL || {}).length > 0) return true;
  return false;
}

export function createRootResolver({ brainDir, claudeFiles, mainUsageSids, extraConvs = null } = {}) {
  const activeSids = new Map();
  for (const r of RUNS.values()) {
    if (r?.sessionId) activeSids.set(String(r.sessionId).toLowerCase(), String(r.sessionId));
  }
  for (const e of ACP_POOL.values()) {
    if (e?.sessionId) activeSids.set(String(e.sessionId).toLowerCase(), String(e.sessionId));
  }
  const cFiles = claudeFiles || listClaudeProjectFiles();
  const cFilesLower = new Map();
  if (cFiles instanceof Map) {
    for (const [k, v] of cFiles) cFilesLower.set(k.toLowerCase(), typeof v === "string" ? v : v.sid);
  } else if (cFiles instanceof Set) {
    for (const s of cFiles) cFilesLower.set(String(s).toLowerCase(), String(s));
  }
  const mainUsage = mainUsageSids || collectUsageSessionStats().mainUsageSids;
  const mainUsageLower = new Map();
  for (const s of mainUsage) mainUsageLower.set(String(s).toLowerCase(), String(s));

  const convByLower = new Map();
  for (const [cid, conv] of Object.entries(STATE.convs)) {
    convByLower.set(cid.toLowerCase(), { cid, conv });
  }
  if (extraConvs) {
    for (const [cid, conv] of extraConvs) {
      convByLower.set(cid.toLowerCase(), { cid, conv });
    }
  }

  const ensureMetaLoaded = (cid) => {
    const cl = cid.toLowerCase();
    if (convByLower.has(cl)) return convByLower.get(cl);
    const hit = lstatTranscriptPath(cid, brainDir);
    if (!hit) return null;
    const tmp = defaultConvState();
    readTranscriptRange(hit.tpath, hit.st, 0, (line, off) => {
      parseBrainLine(line, off, cid, tmp, hit.st);
    });
    if (!tmp.firstTs) tmp.firstTs = Math.floor(hit.st.birthtimeMs || hit.st.mtimeMs || Date.now());
    const entry = { cid, conv: tmp };
    convByLower.set(cl, entry);
    return entry;
  };

  const parentsOf = new Map();
  for (const [pLower, { conv: pConv }] of convByLower) {
    if (!pConv.firstTs || !Array.isArray(pConv.refs)) continue;
    for (const refLower of pConv.refs) {
      const child = convByLower.get(refLower);
      if (child && child.conv.firstTs > 0 && pConv.firstTs < child.conv.firstTs) {
        let set = parentsOf.get(refLower);
        if (!set) { set = new Set(); parentsOf.set(refLower, set); }
        set.add(pLower);
      }
    }
  }

  const isMainSid = (cl) => {
    if (activeSids.has(cl)) return activeSids.get(cl);
    if (cFilesLower.has(cl)) return cFilesLower.get(cl);
    if (mainUsageLower.has(cl)) {
      const entry = convByLower.get(cl);
      const c = entry?.conv;
      if (c && (c.parentConv || c.envelopeParent || (c.firstType === "SYSTEM_MESSAGE" && !c.hasUser))) {
        return null;
      }
      return mainUsageLower.get(cl);
    }
    return null;
  };

  const resolve = (cid, seen = new Set(), fromExplicitParent = false) => {
    const cl = String(cid || "").toLowerCase();
    if (!cl) return null;
    const direct = isMainSid(cl);
    if (direct) return direct;
    if (seen.has(cl)) return null;
    seen.add(cl);
    const entry = convByLower.get(cl) || ensureMetaLoaded(cid);
    const c = entry?.conv;
    if (c?.parentConv) {
      const r = resolve(c.parentConv, seen, true);
      if (r) return r;
    }
    if (c?.envelopeParent) {
      const ep = c.envelopeParent.toLowerCase();
      const pEntry = convByLower.get(ep) || ensureMetaLoaded(c.envelopeParent);
      const pConv = pEntry?.conv;
      const tsOk = !!isMainSid(ep) || !pConv || !pConv.firstTs || !c.firstTs || pConv.firstTs < c.firstTs;
      if (tsOk) {
        const r = resolve(c.envelopeParent, seen, fromExplicitParent);
        if (r) return r;
      }
    }
    const cands = [...(parentsOf.get(cl) || [])];
    cands.sort((a, b) => (convByLower.get(a)?.conv?.firstTs || 0) - (convByLower.get(b)?.conv?.firstTs || 0));
    for (const pLower of cands) {
      const pCid = convByLower.get(pLower)?.cid || pLower;
      const r = resolve(pCid, seen, fromExplicitParent);
      if (r) return r;
    }
    if (fromExplicitParent || (seen.size > 1 && c && (c.hasUser || c.firstType === "USER_INPUT") && !c.parentConv && !c.envelopeParent)) {
      return entry?.cid || cid;
    }
    return null;
  };

  return {
    resolve,
    resolveOrSelf: (cid) => resolve(cid) || cid,
    isMainSid: (cid) => !!isMainSid(String(cid || "").toLowerCase()),
  };
}

function readMapValue(mapOrObj, key1, key2) {
  if (!mapOrObj) return "";
  if (mapOrObj instanceof Map) return mapOrObj.get(key1) || mapOrObj.get(key2) || "";
  return mapOrObj[key1] || mapOrObj[key2] || "";
}

export function resolveProviderInfo(convId, attrSid, activeProviderMap, conv = null) {
  const direct = readMapValue(activeProviderMap, convId, attrSid);
  if (direct) return { providerId: direct, authoritative: true };
  for (const r of RUNS.values()) {
    if (!r.ended && (r.sessionId === attrSid || r.sessionId === convId)) {
      const p = r.exec?.provider || r.provider;
      if (p) return { providerId: p, authoritative: true };
    }
  }
  const pooled = ACP_POOL.get(attrSid) || ACP_POOL.get(convId);
  if (pooled?.providerId) return { providerId: pooled.providerId, authoritative: true };
  const remembered = (conv && conv.providerId)
    || STATE.convs[convId]?.providerId
    || STATE.convs[attrSid]?.providerId;
  if (remembered) return { providerId: remembered, authoritative: true };
  try {
    const sm = peekSessionPin(attrSid);
    if (sm?.provider) return { providerId: sm.provider, authoritative: true };
  } catch { /* 会话模型未初始化时忽略并走兜底 */ }
  return { providerId: (PROVIDER?.login ? PROVIDER.id : null) || "antigravity", authoritative: false };
}

export function resolveProviderId(convId, attrSid, activeProviderMap, conv = null) {
  return resolveProviderInfo(convId, attrSid, activeProviderMap, conv).providerId;
}

export function resolveExplicitModel(convId, attrSid, providerId, activeModelMap, conv = null) {
  const direct = readMapValue(activeModelMap, convId, attrSid);
  if (direct) return String(direct).trim();
  for (const r of RUNS.values()) {
    if (!r.ended && (r.sessionId === attrSid || r.sessionId === convId)) {
      const p = r.exec?.provider || r.provider;
      if ((!providerId || p === providerId) && r.exec?.model) return String(r.exec.model).trim();
    }
  }
  const pooled = ACP_POOL.get(attrSid) || ACP_POOL.get(convId);
  if (pooled?.model && (!providerId || pooled.providerId === providerId)) return String(pooled.model).trim();
  const remembered = (conv && conv.upstreamModel)
    || STATE.convs[convId]?.upstreamModel
    || STATE.convs[attrSid]?.upstreamModel;
  return remembered ? String(remembered).trim() : "";
}

/** 主回合、idle burst、自动标题共用的 RPC 兜底记账与持久化收据入口（B6-06） */
export function recordRpcFallbackUsage({
  convId = null,
  rootSid = null,
  turnId = null,
  providerId = "antigravity",
  model = "antigravity",
  iTok = 0,
  oTok = 0,
  cTok = 0,
  extraUsage = null,
  tsMs = Date.now(),
  crashAfter = null,
} = {}) {
  const rec = recoverPendingBrainJournal();
  if (!rec.ok) {
    return {
      ok: false,
      recorded: false,
      commitFailed: true,
      phase: rec.phase,
      ...(rec.crashedAt ? { crashedAt: rec.crashedAt } : {}),
      ...(rec.capacityBlocked || isCapacityBlocked() ? { capacityBlocked: true } : {}),
    };
  }
  const effTs = Number.isFinite(Number(tsMs)) && Number(tsMs) > 0 ? Math.floor(Number(tsMs)) : Date.now();
  const inTotal = Math.max(0, Math.floor(Number(iTok) || 0));
  const outTotal = Math.max(0, Math.floor(Number(oTok) || 0));
  const cacheTotal = Math.max(0, Math.floor(Number(cTok) || 0));
  const hasTokens = inTotal > 0 || outTotal > 0 || cacheTotal > 0;
  const cid = convId && SID_RE.test(String(convId)) ? String(convId) : null;
  const attrSid = rootSid || cid || null;
  const normM = resolveUsageModel(model || "antigravity", providerId);
  const rid = String(turnId || makeBrainBatchId());

  const existing = cid && Object.hasOwn(STATE.fallbackReceipts, cid)
    ? STATE.fallbackReceipts[cid].some((r) => r.id === rid)
    : false;
  const d = {};
  if (extraUsage && typeof extraUsage === "object") {
    for (const k of ["m", "t", "tl"]) if (extraUsage[k]) d[k] = extraUsage[k];
  }
  if (hasTokens && !existing) {
    if (inTotal > 0) d.i = inTotal;
    if (outTotal > 0) d.o = outTotal;
    if (cacheTotal > 0) d.c = cacheTotal;
  }

  const usageOps = Object.keys(d).length ? [{ d, sid: attrSid, model: normM, ts: effTs }] : [];
  const billOps = (hasTokens && !existing)
    ? [{ pid: providerId || "antigravity", d: { i: inTotal, o: outTotal, c: cacheTotal }, ts: effTs }]
    : [];
  const addReceipts = (cid && hasTokens && !existing)
    ? [[cid, { id: rid, tsMs: effTs, in: Math.max(0, inTotal - cacheTotal), cache: cacheTotal, out: outTotal }]]
    : [];

  if (!usageOps.length && !billOps.length && !addReceipts.length) {
    return { ok: true, recorded: false, duplicate: existing };
  }
  if (isCapacityBlocked()) return { ok: false, recorded: false, capacityBlocked: true };

  if (addReceipts.length || (usageOps.length && billOps.length)) {
    const batch = {
      v: 1,
      batchId: makeBrainBatchId(),
      usageOps,
      billOps,
      stateMarks: { addReceipts },
    };
    const res = executeBrainCommitBatch(AGY_JOURNAL_FILE, batch, getCommitHooks(), { crashAfter });
    return {
      ok: res.ok,
      recorded: res.ok,
      receiptId: rid,
      ...(!res.ok ? { commitFailed: true, ...(res.phase ? { phase: res.phase } : {}) } : {}),
      ...(res.crashedAt ? { crashedAt: res.crashedAt } : {}),
      ...(isCapacityBlocked() ? { capacityBlocked: true } : {}),
    };
  }
  applyUsageBatchOps(usageOps);
  const flushed = flushUsage(false);
  return {
    ok: flushed,
    recorded: flushed,
    receiptId: rid,
    ...(!flushed ? { commitFailed: true, phase: "usage" } : {}),
  };
}
