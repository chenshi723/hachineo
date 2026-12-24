// ─────────────────────────────────────────────────────────────────────
//  agy-usage.mjs —— AGY Brain 用量账本稳定门面、实时增量扫描与后台调度（L2）
//
//  拆分结构：
//    - agy-usage-match.mjs (L0)：纯步骤集合运算与滑窗对账算法
//    - agy-usage-store.mjs (L1)：STATE 单例、分片落盘与脑目录安全 IO
//    - agy-usage-resolve.mjs (L2)：RootResolver 溯源、模型/供应商解析与三文件提交
//    - agy-usage-bootstrap.mjs (L2)：冷启历史引导与清空 EOF 基线推进
//    - agy-usage-import.mjs (L2)：历史转录本全量补算流程
// ─────────────────────────────────────────────────────────────────────
import { LIVE, log } from "./config.mjs";
import {
  normAgyModel,
  parseBrainTranscriptLine as parseBrainLine,
  readClaudeJsonlSync,
  readTranscriptRangeSync as readTranscriptRange,
} from "./usage-jsonl.mjs";
import { matchRecordedSteps } from "./agy-usage-match.mjs";
import { onShutdown } from "./crashguard.mjs";
import { RUNS } from "./runs.mjs";
import { ACP_LIVE_CLIENTS, ACP_POOL } from "./acp-pool.mjs";
import { applyUsageBatchOps, flushUsage, getFlushedUsageBatchId } from "./usage-ledger.mjs";
import { executeBrainCommitBatch, makeBrainBatchId } from "./agy-journal.mjs";
import {
  AGY_JOURNAL_FILE,
  STATE,
  applyStateMarks,
  cleanConvState,
  ensureConv,
  flushStateOnly,
  getAgyClaudeTurns,
  getBrainDir,
  hasBillStep,
  hasBrainTranscript,
  hasUsageStep,
  isCapacityBlocked,
  isStateDirty,
  listBrainConvIds,
  lstatNonSymlinkDir,
  lstatTranscriptPath,
  reconcileFallbackReceipts,
  recordAgyClaudeTurns,
  registerBrainParent,
} from "./agy-usage-store.mjs";
import { flushBill, noteTokenDelta, providerById } from "./providers.mjs";
import {
  createRootResolver,
  getCommitHooks,
  getFlushedBillBatchId,
  recordRpcFallbackUsage,
  recoverPendingBrainJournal,
  resolveExplicitModel,
  resolveProviderInfo,
  resolveUsageModel,
} from "./agy-usage-resolve.mjs";
import {
  advanceAgyBrainToEof,
  ensureBootstrapped,
  ensureBootstrappedDetailed,
  ensureBootstrappedQuickIfEmpty,
} from "./agy-usage-bootstrap.mjs";
import { importBrainHistory, prepareBrainImport } from "./agy-usage-import.mjs";

export {
  advanceAgyBrainToEof,
  ensureBootstrapped,
  getAgyClaudeTurns,
  hasBrainTranscript,
  importBrainHistory,
  isCapacityBlocked,
  matchRecordedSteps,
  normAgyModel,
  prepareBrainImport,
  readClaudeJsonlSync,
  recordAgyClaudeTurns,
  recordRpcFallbackUsage,
  recoverPendingBrainJournal,
  registerBrainParent,
  resolveUsageModel,
};

const FOLLOWUP_DELAY_MS = 350;
const PERIODIC_SCAN_MS = 20_000;

let followupTimer = null;
const pendingFollowupConvs = new Set();
let pendingFollowupProviders = null;
let pendingFollowupModels = null;
let pendingFollowupBrainDir = null;
let quotaRefreshPort = null;
let quotaRefreshUnboundLogged = false;

function scanAgyBrainSync(opts = {}) {
  const rec = recoverPendingBrainJournal();
  if (!rec.ok) {
    return {
      ok: false,
      scanned: 0,
      addedUsageSteps: 0,
      addedBillSteps: 0,
      commitFailed: true,
      phase: rec.phase,
      ...(rec.crashedAt ? { crashedAt: rec.crashedAt } : {}),
      ...(rec.capacityBlocked || isCapacityBlocked() ? { capacityBlocked: true } : {}),
    };
  }
  if (isCapacityBlocked()) return { ok: false, scanned: 0, addedUsageSteps: 0, addedBillSteps: 0, capacityBlocked: true };
  const bdir = getBrainDir(opts.brainDir);
  if (!lstatNonSymlinkDir(bdir)) return { scanned: 0, addedUsageSteps: 0, addedBillSteps: 0 };

  let targetIds;
  if (opts.focusConvs) {
    targetIds = [];
    const seen = new Set();
    for (const id of opts.focusConvs) {
      if (!id) continue;
      const s = String(id).trim();
      if (!s || seen.has(s)) continue;
      seen.add(s);
      targetIds.push(s);
    }
  } else {
    targetIds = listBrainConvIds(bdir);
  }

  const parsedByConv = new Map();
  const stagedMeta = [];
  const extraConvs = new Map();

  for (const cid of targetIds) {
    const hit = lstatTranscriptPath(cid, bdir);
    if (!hit) continue;
    const conv = ensureConv(cid);
    const { tpath, st } = hit;
    if (st.size === conv.size && st.mtimeMs === conv.mtimeMs) continue;
    const startOffset = st.size < conv.offset ? 0 : conv.offset;
    if (startOffset >= st.size && st.size === conv.size) {
      stagedMeta.push({ cid, conv, nextOffset: startOffset, nextSize: st.size, nextMtimeMs: st.mtimeMs, tmp: null });
      continue;
    }
    const tmp = cleanConvState(conv);
    const newSteps = [];
    let nextOffset;
    try {
      nextOffset = readTranscriptRange(tpath, st, startOffset, (line, off) => {
        const step = parseBrainLine(line, off, cid, tmp, st);
        if (step) newSteps.push(step);
      });
    } catch (e) {
      // 日志轮换导致文件在 lstat 后瞬间消失：保留旧游标待下轮重试，不阻塞同批其余会话
      if (e && (e.code === "ENOENT" || e.code === "ESTALE")) continue;
      throw e;
    }
    if (!tmp.firstTs) tmp.firstTs = Math.floor(st.birthtimeMs || st.mtimeMs || Date.now());
    extraConvs.set(cid, tmp);
    const entry = { cid, conv, tmp, steps: newSteps, nextOffset, nextSize: st.size, nextMtimeMs: st.mtimeMs };
    if (newSteps.length) parsedByConv.set(cid, entry);
    else stagedMeta.push(entry);
  }

  const entryToMeta = (entry) => ({
    cid: entry.cid,
    firstTs: entry.tmp?.firstTs || 0,
    firstType: entry.tmp?.firstType || null,
    hasUser: !!entry.tmp?.hasUser,
    envelopeParent: entry.tmp?.envelopeParent || null,
    lastModel: entry.tmp?.lastModel || "",
    providerId: entry.tmp?.providerId || "",
    upstreamModel: entry.tmp?.upstreamModel || "",
    refs: entry.tmp?.refs || [],
    offset: entry.nextOffset,
    size: entry.nextSize,
    mtimeMs: entry.nextMtimeMs,
  });

  if (!parsedByConv.size) {
    if (stagedMeta.length) applyStateMarks({ convMeta: stagedMeta.map(entryToMeta) });
    return { scanned: targetIds.length, addedUsageSteps: 0, addedBillSteps: 0 };
  }

  const resolver = createRootResolver({ brainDir: bdir, extraConvs });
  const clearedAt = STATE.clearedAt || 0;
  const usageOps = [];
  const billOps = [];
  const usageKeys = [];
  const billKeys = [];
  const convMeta = [];
  const consumeReceipts = [];
  const seenBatchUsage = new Set();
  const seenBatchBill = new Set();
  const bKey = (cid, key) => `${cid}\0${typeof key}:${key}`;

  for (const [cid, entry] of parsedByConv) {
    const { conv, steps } = entry;
    const attrSid = resolver.resolveOrSelf(cid);
    const pidInfo = resolveProviderInfo(cid, attrSid, opts.activeProviderMap, conv);
    const pid = pidInfo.providerId;
    const explicitModel = resolveExplicitModel(cid, attrSid, pid, opts.activeModelMap, conv);
    const provObj = pid ? providerById(pid) : null;
    if (pidInfo.authoritative && entry.tmp) {
      entry.tmp.providerId = pid;
      if (provObj?.protocol === "openai") {
        const upM = String(explicitModel || provObj.defaultModel || "").trim();
        if (upM) entry.tmp.upstreamModel = upM;
      }
    }
    const clearedOff = conv.clearedOffset || 0;
    const fb = reconcileFallbackReceipts(cid, steps, conv);
    for (const rid of fb.consumedIds) consumeReceipts.push([cid, rid]);
    for (const k of fb.matchedKeys) {
      usageKeys.push([cid, k]);
      billKeys.push([cid, k]);
    }
    for (const st of steps) {
      if (fb.matchedKeys.has(st.stepKey)) continue;
      if (clearedAt > 0 && (st.tsMs < clearedAt || st.lineStartOffset < clearedOff)) {
        // 清空边界前的旧步骤绝不混入实时 usage 去重键，留待手动历史补算准确恢复
        continue;
      }
      const iTok = st.in + st.cache;
      const bk = bKey(cid, st.stepKey);
      if (!seenBatchUsage.has(bk) && !hasUsageStep(conv, st.stepKey)) {
        seenBatchUsage.add(bk);
        usageOps.push({
          d: { i: iTok, o: st.out, ...(st.cache > 0 ? { c: st.cache } : {}) },
          sid: attrSid,
          model: resolveUsageModel(st.model, pid, explicitModel),
          ts: st.tsMs,
        });
        usageKeys.push([cid, st.stepKey]);
      }
      if (!seenBatchBill.has(bk) && !hasBillStep(conv, st.stepKey)) {
        seenBatchBill.add(bk);
        billOps.push({ pid, d: { i: iTok, o: st.out, c: st.cache }, ts: st.tsMs });
        billKeys.push([cid, st.stepKey]);
      }
    }
    convMeta.push(entryToMeta(entry));
  }
  for (const entry of stagedMeta) convMeta.push(entryToMeta(entry));

  const stateMarks = { convMeta, usageKeys, billKeys, consumeReceipts };
  if (!opts.noFlush && (usageOps.length > 0 || billOps.length > 0)) {
    const batch = { v: 1, batchId: makeBrainBatchId(), usageOps, billOps, stateMarks };
    const commitRes = executeBrainCommitBatch(AGY_JOURNAL_FILE, batch, getCommitHooks(), { crashAfter: opts.crashAfter });
    if (!commitRes.ok) {
      return {
        ok: false,
        scanned: targetIds.length,
        addedUsageSteps: 0,
        addedBillSteps: 0,
        commitFailed: true,
        ...(commitRes.phase ? { phase: commitRes.phase } : {}),
        ...(commitRes.crashedAt ? { crashedAt: commitRes.crashedAt } : {}),
        ...(isCapacityBlocked() ? { capacityBlocked: true } : {}),
      };
    }
  } else {
    applyUsageBatchOps(usageOps);
    for (const op of billOps) noteTokenDelta(op.pid, op.d, op.ts);
    applyStateMarks(stateMarks);
    if (!opts.noFlush && (usageKeys.length > 0 || billKeys.length > 0 || consumeReceipts.length > 0)) {
      if (!flushStateOnly(true)) {
        return {
          ok: false,
          scanned: targetIds.length,
          addedUsageSteps: 0,
          addedBillSteps: 0,
          commitFailed: true,
          phase: "state",
          ...(isCapacityBlocked() ? { capacityBlocked: true } : {}),
        };
      }
    }
  }
  return { ok: true, scanned: targetIds.length, addedUsageSteps: usageOps.length, addedBillSteps: billOps.length };
}

export async function scanAgyBrain(opts = {}) {
  if (!STATE.bootstrapped && !ensureBootstrappedQuickIfEmpty()) {
    const boot = await ensureBootstrappedDetailed(opts);
    if (!boot.ok) {
      return {
        ok: false,
        scanned: 0,
        addedUsageSteps: 0,
        addedBillSteps: 0,
        ...(boot.aborted ? { aborted: true } : {}),
        ...(boot.capacityBlocked ? { capacityBlocked: true } : {}),
        ...(boot.commitFailed ? { commitFailed: true } : {}),
        ...(boot.phase ? { phase: boot.phase } : {}),
        ...(boot.crashedAt ? { crashedAt: boot.crashedAt } : {}),
        ...(!boot.aborted && !boot.capacityBlocked && !boot.commitFailed ? { bootstrapFailed: true } : {}),
      };
    }
  }
  return scanAgyBrainSync(opts);
}

export function scanAgyBrainConv(convId, opts = {}) {
  if (!convId) return Promise.resolve({ scanned: 0, addedUsageSteps: 0, addedBillSteps: 0 });
  if (opts.rootSid && opts.rootSid !== convId) {
    registerBrainParent(convId, opts.rootSid);
  }
  const activeProviderMap = opts.activeProviderMap || (opts.providerId
    ? { [convId]: opts.providerId, ...(opts.rootSid ? { [opts.rootSid]: opts.providerId } : {}) }
    : undefined);
  const activeModelMap = opts.activeModelMap || (opts.model
    ? { [convId]: opts.model, ...(opts.rootSid ? { [opts.rootSid]: opts.model } : {}) }
    : undefined);
  return scanAgyBrain({
    ...opts,
    focusConvs: [convId],
    ...(activeProviderMap ? { activeProviderMap } : {}),
    ...(activeModelMap ? { activeModelMap } : {}),
  });
}

export function scheduleAgyBrainFollowup(convIds = null, opts = {}) {
  if (typeof convIds === "string") {
    pendingFollowupConvs.add(convIds);
  } else if (convIds && typeof convIds[Symbol.iterator] === "function") {
    for (const id of convIds) if (id) pendingFollowupConvs.add(String(id));
  }
  if (opts.brainDir) pendingFollowupBrainDir = opts.brainDir;
  if (opts.activeProviderMap) {
    pendingFollowupProviders ||= new Map();
    const entries = opts.activeProviderMap instanceof Map
      ? opts.activeProviderMap.entries()
      : Object.entries(opts.activeProviderMap);
    for (const [k, v] of entries) if (k && v) pendingFollowupProviders.set(k, v);
  }
  if (opts.activeModelMap) {
    pendingFollowupModels ||= new Map();
    const entries = opts.activeModelMap instanceof Map
      ? opts.activeModelMap.entries()
      : Object.entries(opts.activeModelMap);
    for (const [k, v] of entries) if (k && v) pendingFollowupModels.set(k, v);
  }
  if (followupTimer) clearTimeout(followupTimer);
  followupTimer = setTimeout(() => {
    followupTimer = null;
    const focus = pendingFollowupConvs.size ? [...pendingFollowupConvs] : null;
    const apm = pendingFollowupProviders;
    const amm = pendingFollowupModels;
    const bdir = pendingFollowupBrainDir;
    pendingFollowupConvs.clear();
    pendingFollowupProviders = null;
    pendingFollowupModels = null;
    pendingFollowupBrainDir = null;
    scanAgyBrain({
      ...(focus ? { focusConvs: focus } : {}),
      ...(apm ? { activeProviderMap: apm } : {}),
      ...(amm ? { activeModelMap: amm } : {}),
      ...(bdir ? { brainDir: bdir } : {}),
    }).catch((e) => log(`[agy-usage] 跟进扫描失败: ${e?.message || e}`));
  }, FOLLOWUP_DELAY_MS);
  followupTimer.unref?.();
}

export function flushAgyUsageState(force = false) {
  if (!force && !isStateDirty()) return true;
  if (!flushUsage()) return false;
  if (!flushBill(true)) return false;
  return flushStateOnly(force);
}

export function hasActiveAcpWork() {
  if (ACP_LIVE_CLIENTS.size > 0) return true;
  for (const e of ACP_POOL.values()) {
    if (!e) continue;
    if (e.busy || e.idleBurstActive || e.idleRun || e.bgTasks?.size > 0) return true;
    for (const rec of e.acpAgents?.values() || []) if (rec?.status === "running") return true;
  }
  return false;
}

function quotaPortError(msg, code, status) {
  return Object.assign(new Error(msg), { code, status });
}

export function bindQuotaRefreshPort(fn) {
  if (fn === null) { quotaRefreshPort = null; quotaRefreshUnboundLogged = false; return; }
  if (typeof fn !== "function") throw new TypeError("quota refresh port must be a function or null");
  if (quotaRefreshPort !== null) throw quotaPortError("quota refresh port already bound", "QUOTA_REFRESH_PORT_ALREADY_BOUND", 500);
  quotaRefreshPort = fn;
  quotaRefreshUnboundLogged = false;
}

export const isQuotaRefreshPortBound = () => typeof quotaRefreshPort === "function";

export function notifyQuotaRefreshIfDue(now = Date.now()) {
  if (!isQuotaRefreshPortBound()) throw quotaPortError("quota refresh port not bound", "QUOTA_REFRESH_PORT_UNBOUND", 503);
  return quotaRefreshPort(now);
}

export function getAgyUsageState() {
  recoverPendingBrainJournal();
  return STATE;
}

let agyBootTimer = null;
let agyScanTimer = null;
let agyStarted = false;

export function stopAgyUsage() {
  if (agyBootTimer) { clearTimeout(agyBootTimer); agyBootTimer = null; }
  if (agyScanTimer) { clearInterval(agyScanTimer); agyScanTimer = null; }
  if (followupTimer) { clearTimeout(followupTimer); followupTimer = null; }
  pendingFollowupConvs.clear();
  pendingFollowupProviders = pendingFollowupModels = pendingFollowupBrainDir = null;
  agyStarted = false;
}

export function startAgyUsage({ force = false } = {}) {
  if (agyStarted || (!force && !LIVE)) return false;
  agyStarted = true;
  try {
    getFlushedUsageBatchId();
    getFlushedBillBatchId();
    recoverPendingBrainJournal();
  } catch { /* 启动恢复失败不阻断冷启，由后续扫描重试 */ }
  agyBootTimer = setTimeout(() => {
    agyBootTimer = null;
    ensureBootstrapped().catch((e) => log(`[agy-usage] 冷启引导失败: ${e?.message || e}`));
  }, 1500);
  agyBootTimer.unref?.();
  agyScanTimer = setInterval(() => {
    if (!(RUNS.size > 0 || hasActiveAcpWork())) return;
    scanAgyBrain().catch((e) => log(`[agy-usage] 定时扫描失败: ${e?.message || e}`));
    try {
      notifyQuotaRefreshIfDue()?.catch?.((e) => log(`[agy-usage] 额度刷新通知失败: ${e?.message || e}`));
    } catch (e) {
      if (e?.code === "QUOTA_REFRESH_PORT_UNBOUND") {
        if (quotaRefreshUnboundLogged) return;
        quotaRefreshUnboundLogged = true;
      }
      log(`[agy-usage] 额度刷新通知失败: ${e?.message || e}`);
    }
  }, PERIODIC_SCAN_MS);
  agyScanTimer.unref?.();
  return true;
}

onShutdown("agy用量状态", () => { stopAgyUsage(); flushAgyUsageState(false); });
