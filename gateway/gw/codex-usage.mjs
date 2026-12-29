// ─────────────────────────────────────────────────────────────────────
//  codex-usage.mjs —— Codex 配额限流解析、压缩阈值判定与真实 Rollout 用量/计费账本（L1）
//
//  覆盖：
//    1. 解析 GetAccountRateLimitsResponse（兼容 camelCase 与 rollout snake_case）与 readCodexRateLimits
//    2. 上下文压缩阈值判定（支持对象与位置参数，默认 80%）
//    3. 委托 codex-usage-rollout.mjs 执行全量 rollout 扫描、补算、EOF 推进与 L1 billAdd
//    4. 100% 对齐 engine-port.mjs `usage` 组全部 17 个方法，零顶层副作用
// ─────────────────────────────────────────────────────────────────────
import path from "node:path";
import { CFG, LIVE, log } from "./config.mjs";
import { isObj, loadState, saveState } from "./statefile.mjs";
import { onShutdown } from "./crashguard.mjs";
import { collectUsageSessionStats, flushUsage, getUsageLastBrainBatchId, usageAdd } from "./usage-ledger.mjs";
import { parseBrainBatchTsMs, splitUsageTokens } from "./usage-jsonl.mjs";
import {
  advanceRolloutCursorsToEof,
  billAdd,
  bindCodexBillSink,
  canWriteCodexBill,
  classifyCodexProvider,
  flushBoundCodexBill,
  hasRolloutWithUsage,
  readBillLastBatchId,
  resolveCodexUsageModel,
  resolveRootSid,
  runRolloutScanOrImport,
  shapeCursor,
} from "./codex-usage-rollout.mjs";

export { billAdd, bindCodexBillSink, canWriteCodexBill, classifyCodexProvider, resolveCodexUsageModel };

const USAGE_STATE_FILE = path.join(CFG.home, ".cache", "ccapp-codex-usage-state.json");
const PERIODIC_SYNC_MS = 20_000;
const FOLLOWUP_DELAY_MS = 350;
const MAX_RECEIPTS = 500_000;
const MAX_TURNS_PER_SID = 500_000;

// ── 1. GetAccountRateLimitsResponse 精确解析与读取 ───────────────────

export function formatWindowDuration(mins) {
  const m = Math.max(0, Math.floor(Number(mins) || 0));
  if (m === 0) return "0m";
  if (m < 60) return `${m}m`;
  if (m % 1440 === 0) return `${m / 1440}d`;
  if (m % 60 === 0) return `${m / 60}h`;
  return `${Math.floor(m / 1440)}d ${Math.floor((m % 1440) / 60)}h`;
}

function parseRateLimitWindow(raw) {
  if (!isObj(raw)) return null;
  const rawMins = raw.windowDurationMins ?? raw.window_minutes ?? raw.windowDurationMinutes;
  const rawReset = raw.resetsAt ?? raw.resets_at;
  const used = Math.max(0, Math.min(100, Math.round(Number(raw.usedPercent ?? raw.used_percent) || 0)));
  const mins = rawMins == null ? null : Math.max(0, Math.floor(Number(rawMins) || 0));
  const resetsAt = rawReset == null ? null : Math.floor(Number(rawReset) || 0);
  return {
    usedPercent: used,
    remainingPercent: 100 - used,
    windowDurationMins: mins,
    durationLabel: mins != null ? formatWindowDuration(mins) : "",
    resetsAt,
  };
}

function parseCreditsSnapshot(raw) {
  if (!isObj(raw)) return null;
  return {
    hasCredits: Boolean(raw.hasCredits ?? raw.has_credits),
    unlimited: Boolean(raw.unlimited),
    balance: raw.balance == null ? null : String(raw.balance),
  };
}

function parseRateLimitSnapshot(raw) {
  if (!isObj(raw)) return null;
  const strOrNull = (v) => (v == null ? null : String(v));
  const spendCtrl = raw.spendControlReached ?? raw.spend_control_reached;
  return {
    limitId: strOrNull(raw.limitId ?? raw.limit_id),
    limitName: strOrNull(raw.limitName ?? raw.limit_name),
    normalModelSlug: strOrNull(raw.normalModelSlug ?? raw.normal_model_slug),
    planType: strOrNull(raw.planType ?? raw.plan_type),
    primary: parseRateLimitWindow(raw.primary),
    secondary: parseRateLimitWindow(raw.secondary),
    credits: parseCreditsSnapshot(raw.credits),
    rateLimitReachedType: strOrNull(raw.rateLimitReachedType ?? raw.rate_limit_reached_type),
    spendControlReached: typeof spendCtrl === "boolean" ? spendCtrl : null,
  };
}

/** 解析 Codex `account/rateLimits/read` 或 rollout `rate_limits`（保留 ordinaryUsageAllowed 三态） */
export function parseAccountRateLimits(raw) {
  if (!isObj(raw)) {
    return {
      accountId: null, ordinaryUsageAllowed: null, rateLimits: null,
      rateLimitsByLimitId: {}, rateLimitResetCredits: { availableCount: 0, credits: [] },
    };
  }
  const byIdRaw = raw.rateLimitsByLimitId ?? raw.rate_limits_by_limit_id;
  const byId = {};
  if (isObj(byIdRaw)) {
    for (const [k, v] of Object.entries(byIdRaw)) {
      const parsed = parseRateLimitSnapshot(v);
      if (parsed) byId[k] = parsed;
    }
  }
  const resetRaw = isObj(raw.rateLimitResetCredits ?? raw.rate_limit_reset_credits)
    ? (raw.rateLimitResetCredits ?? raw.rate_limit_reset_credits) : null;
  const resetCredits = {
    availableCount: Math.max(0, Math.floor(Number(resetRaw?.availableCount ?? resetRaw?.available_count) || 0)),
    credits: Array.isArray(resetRaw?.credits)
      ? resetRaw.credits.filter(isObj).map((c) => ({
          id: String(c.id || ""),
          description: c.description == null ? null : String(c.description),
          grantedAt: (c.grantedAt ?? c.granted_at) == null ? null : Math.floor(Number(c.grantedAt ?? c.granted_at) || 0),
          expiresAt: (c.expiresAt ?? c.expires_at) == null ? null : Math.floor(Number(c.expiresAt ?? c.expires_at) || 0),
          resetType: (c.resetType ?? c.reset_type) == null ? null : String(c.resetType ?? c.reset_type),
        }))
      : [],
  };
  const ordinary = raw.ordinaryUsageAllowed ?? raw.ordinary_usage_allowed;
  const snapRaw = raw.rateLimits ?? raw.rate_limits ?? ((raw.primary || raw.secondary || raw.limitId || raw.limit_id) ? raw : null);
  const acctId = raw.accountId ?? raw.account_id;
  return {
    accountId: acctId == null ? null : String(acctId),
    ordinaryUsageAllowed: typeof ordinary === "boolean" ? ordinary : null,
    rateLimits: parseRateLimitSnapshot(snapRaw),
    rateLimitsByLimitId: byId,
    rateLimitResetCredits: resetCredits,
  };
}

/** 上下文压缩阈值判定（同时支持对象 `{ contextUsed, contextWindow, threshold }` 与位置参数） */
export function shouldPromptCompact(arg1, contextWindow, threshold = 0.8) {
  let rawUsed = arg1, rawWin = contextWindow, rawTh = threshold;
  if (isObj(arg1)) {
    rawUsed = arg1.contextUsed ?? arg1.totalTokens ?? 0;
    rawWin = arg1.contextWindow ?? 0;
    rawTh = arg1.threshold ?? 0.8;
  }
  const used = Math.max(0, Number(rawUsed) || 0);
  const win = Math.max(0, Number(rawWin) || 0);
  const th = Number.isFinite(Number(rawTh)) && Number(rawTh) > 0 && Number(rawTh) <= 1 ? Number(rawTh) : 0.8;
  const ratio = win > 0 ? used / win : 0;
  return { shouldCompact: win > 0 && ratio >= th, ratio, totalTokens: used, contextUsed: used, contextWindow: win, threshold: th };
}

// ── 2. 持久化状态与 engine-port `usage` 组全部方法 ───────────────────

function defaultState() {
  return {
    v: 2, bootstrapped: false, clearedAt: 0, ledgerCoveredUntilMs: 0,
    fileCursors: {}, sessionTotals: {}, receipts: {}, parents: {}, turns: {}, lastRateLimits: null,
  };
}

function shapeState(j) {
  if (!isObj(j)) return undefined;
  const fileCursors = {};
  if (isObj(j.fileCursors)) for (const [fp, cur] of Object.entries(j.fileCursors)) fileCursors[fp] = shapeCursor(cur);
  const sessionTotals = {};
  if (isObj(j.sessionTotals)) {
    for (const [sid, t] of Object.entries(j.sessionTotals)) {
      if (isObj(t)) {
        sessionTotals[sid] = {
          totalIn: Math.max(0, Math.floor(Number(t.totalIn) || 0)),
          cache: Math.max(0, Math.floor(Number(t.cache) || 0)),
          out: Math.max(0, Math.floor(Number(t.out) || 0)),
        };
      }
    }
  }
  return {
    v: Math.max(2, Number(j.v) || 2),
    bootstrapped: Boolean(j.bootstrapped),
    clearedAt: Number.isFinite(+j.clearedAt) ? Math.max(0, Math.floor(+j.clearedAt)) : 0,
    ledgerCoveredUntilMs: Number.isFinite(+j.ledgerCoveredUntilMs) ? Math.max(0, Math.floor(+j.ledgerCoveredUntilMs)) : 0,
    fileCursors,
    sessionTotals,
    receipts: isObj(j.receipts) ? { ...j.receipts } : {},
    parents: isObj(j.parents) ? { ...j.parents } : {},
    turns: isObj(j.turns) ? { ...j.turns } : {},
    lastRateLimits: isObj(j.lastRateLimits) ? j.lastRateLimits : null,
  };
}

let stateLoaded = false;
let stateDirty = false;
let STATE = defaultState();
const markDirty = () => { stateDirty = true; };

function ensureStateLoaded() {
  if (stateLoaded) return STATE;
  stateLoaded = true;
  STATE = loadState(USAGE_STATE_FILE, { shape: shapeState, fallback: defaultState }).data;
  return STATE;
}

export function getCodexUsageStateMeta() {
  const st = ensureStateLoaded();
  return {
    v: st.v, bootstrapped: st.bootstrapped, clearedAt: st.clearedAt,
    ledgerCoveredUntilMs: st.ledgerCoveredUntilMs,
    fileCursorCount: Object.keys(st.fileCursors).length,
    receiptCount: Object.keys(st.receipts).length,
  };
}

export function noteCodexRateLimits(raw) {
  const st = ensureStateLoaded();
  const parsed = parseAccountRateLimits(raw);
  st.lastRateLimits = { ...parsed, updatedAt: Date.now() };
  stateDirty = true;
  return parsed;
}

export function getLastCodexRateLimits() {
  return ensureStateLoaded().lastRateLimits;
}

export async function readCodexRateLimits({ client = null, refresh = false } = {}) {
  if (refresh && client && typeof client.readRateLimits === "function") {
    try {
      const raw = await client.readRateLimits({});
      if (raw) noteCodexRateLimits(raw);
    } catch (e) {
      log(`[codex-usage] 读取远端限流失败，回退本地缓存: ${e?.message || e}`);
    }
  }
  return getLastCodexRateLimits() || null;
}

export { readCodexRateLimits as readRateLimits };

export function flushCodexUsageState(force = false) {
  if (!stateLoaded && !force) return true;
  if (!force && !stateDirty) return true;
  const okBill = flushBoundCodexBill(force);
  const okUsage = flushUsage(force);
  if (!okBill || !okUsage) return false;
  const okState = saveState(USAGE_STATE_FILE, ensureStateLoaded(), { mode: 0o600, pretty: false });
  if (okState) stateDirty = false;
  return okState;
}

export function registerCodexParent(childId, parentId) {
  const c = String(childId || "").trim();
  const p = String(parentId || "").trim();
  if (!c || !p || c === p) return false;
  ensureStateLoaded().parents[c] = p;
  stateDirty = true;
  return true;
}

/** 冷启保护（67e3c56 不变量 #3）：账本已含历史批次时建立 ledgerCoveredUntilMs 防止双计 */
function ensureCodexBootstrap(opts = {}) {
  const st = ensureStateLoaded();
  if (st.bootstrapped) return st;
  const uBatchId = getUsageLastBrainBatchId();
  const bBatchId = typeof opts.billLastBatchId === "string" && opts.billLastBatchId
    ? opts.billLastBatchId : readBillLastBatchId();
  if (uBatchId || bBatchId) {
    const batchTs = Math.max(parseBrainBatchTsMs(uBatchId), parseBrainBatchTsMs(bBatchId));
    const cutoffMs = batchTs || collectUsageSessionStats().maxTokenTsMs || 0;
    if (cutoffMs > st.ledgerCoveredUntilMs) st.ledgerCoveredUntilMs = cutoffMs;
  }
  st.bootstrapped = true;
  stateDirty = true;
  return st;
}

export function hasCodexTranscript(convId, cwdOrOpts = null) {
  return hasRolloutWithUsage(ensureStateLoaded(), convId, cwdOrOpts);
}

export function recordCodexRpcFallbackUsage({
  convId = "", rootSid = "", turnId = "", providerId = "", providerMeta = null, model = "codex",
  iTok = 0, oTok = 0, cTok = 0, inputTokens, cachedInputTokens, outputTokens,
  usage = null, totalUsage = null, cumulative = false,
  extraUsage = null, tsMs = Date.now(), billAdd: customBillAdd = null,
} = {}) {
  const st = ensureStateLoaded();
  const now = Number.isFinite(Number(tsMs)) && Number(tsMs) > 0 ? Math.floor(Number(tsMs)) : Date.now();
  const key = String(turnId || `${convId || rootSid}:${now}`);
  if (Object.hasOwn(st.receipts, key)) return false;

  const sid = resolveRootSid(st, rootSid || convId || "");
  let totalIn = 0, cacheN = 0, outN = 0;
  if (isObj(totalUsage)) {
    const sp = splitUsageTokens(totalUsage);
    totalIn = sp.totalIn; cacheN = sp.cache; outN = sp.out;
  } else if (isObj(usage) || inputTokens !== undefined || cachedInputTokens !== undefined || outputTokens !== undefined) {
    const sp = splitUsageTokens({
      ...(isObj(usage) ? usage : {}),
      ...(inputTokens !== undefined ? { input_tokens: inputTokens } : {}),
      ...(cachedInputTokens !== undefined ? { cached_input_tokens: cachedInputTokens } : {}),
      ...(outputTokens !== undefined ? { output_tokens: outputTokens } : {}),
    });
    totalIn = sp.totalIn; cacheN = sp.cache; outN = sp.out;
  } else {
    const rawIn = Math.max(0, Math.floor(Number(iTok) || 0));
    const rawCache = Math.max(0, Math.floor(Number(cTok) || 0));
    cacheN = rawIn > 0 ? Math.min(rawIn, rawCache) : rawCache;
    totalIn = Math.max(rawIn, cacheN);
    outN = Math.max(0, Math.floor(Number(oTok) || 0));
  }

  let nextSessionTotal = null;
  if (isObj(totalUsage) || cumulative) {
    const prev = sid ? st.sessionTotals[sid] : null;
    const curTot = { totalIn, cache: cacheN, out: outN };
    if (prev && curTot.totalIn === prev.totalIn && curTot.cache === prev.cache && curTot.out === prev.out) {
      totalIn = 0; cacheN = 0; outN = 0;
    } else if (prev && curTot.totalIn >= prev.totalIn && curTot.out >= prev.out) {
      const dTotalIn = curTot.totalIn - prev.totalIn;
      cacheN = Math.min(dTotalIn, Math.max(0, curTot.cache - prev.cache));
      totalIn = dTotalIn; outN = curTot.out - prev.out;
    }
    if (sid) nextSessionTotal = curTot;
  }

  const pid = classifyCodexProvider(providerId || "", providerMeta || {});
  const resolvedModel = resolveCodexUsageModel(model, pid);
  if (totalIn + outN + cacheN > 0) {
    const billOk = billAdd(pid, { i: totalIn, o: outN, c: cacheN }, now, { billAdd: customBillAdd, providerMeta });
    if (!billOk) return false;
  }
  if (nextSessionTotal && sid) st.sessionTotals[sid] = nextSessionTotal;
  const delta = { ...(isObj(extraUsage) ? extraUsage : {}) };
  if (totalIn > 0) delta.i = (delta.i || 0) + totalIn;
  if (outN > 0) delta.o = (delta.o || 0) + outN;
  if (cacheN > 0) delta.c = (delta.c || 0) + cacheN;
  if (Object.keys(delta).length > 0) usageAdd(delta, sid, resolvedModel, now);

  st.receipts[key] = {
    sid, convId: String(convId || ""), turnId: String(turnId || ""), tsMs: now,
    totalIn, out: outN, cache: cacheN,
    remTotalIn: totalIn, remOut: outN, remCache: cacheN,
    consumed: totalIn + outN + cacheN <= 0,
  };
  const keys = Object.keys(st.receipts);
  if (keys.length > MAX_RECEIPTS) for (const k of keys.slice(0, keys.length - MAX_RECEIPTS)) delete st.receipts[k];
  stateDirty = true;
  return true;
}

let scanChain = Promise.resolve();
let eofEpoch = 0;
function withCodexScanLock(fn) {
  const next = scanChain.then(fn, fn);
  scanChain = next.catch(() => { /* 单飞扫描锁错误已由调用方承接，保持串行链不断裂 */ });
  return next;
}

export function scanCodexRollouts(opts = {}) {
  return withCodexScanLock(async () => {
    const scanEpoch = eofEpoch;
    const st = ensureCodexBootstrap(opts);
    const isAborted = () => Boolean(opts.isAborted?.()) || eofEpoch !== scanEpoch;
    const res = await runRolloutScanOrImport(st, { ...opts, isAborted, mode: "scan" }, { markDirty, onRateLimits: noteCodexRateLimits });
    if (!res.aborted && stateDirty && (res.addedUsageSteps > 0 || res.addedBillSteps > 0)) flushCodexUsageState();
    return res;
  });
}

export function scanCodexConv(convId, opts = {}) {
  const id = String(convId || "").trim();
  if (!id) return Promise.resolve({ ok: true, billRefused: false, convs: 0, files: 0, addedUsageSteps: 0, addedBillSteps: 0 });
  return withCodexScanLock(async () => {
    const scanEpoch = eofEpoch;
    const st = ensureCodexBootstrap(opts);
    const isAborted = () => Boolean(opts.isAborted?.()) || eofEpoch !== scanEpoch;
    const res = await runRolloutScanOrImport(st, { ...opts, isAborted, onlyConvs: [id], focusConvs: [id], mode: "scan" }, { markDirty, onRateLimits: noteCodexRateLimits });
    if (!res.aborted && stateDirty && (res.addedUsageSteps > 0 || res.addedBillSteps > 0)) flushCodexUsageState();
    return res;
  });
}

let followupTimer = null;
let pendingFollowupConvs = new Set();
let pendingFollowupProviders = Object.create(null);
let pendingFollowupModels = Object.create(null);
let pendingFollowupOpts = {};
export function scheduleCodexFollowup(convs = [], opts = {}) {
  for (const c of (Array.isArray(convs) ? convs : [])) if (c) pendingFollowupConvs.add(String(c));
  if (opts?.activeProviderMap && typeof opts.activeProviderMap === "object") Object.assign(pendingFollowupProviders, opts.activeProviderMap);
  if (opts?.activeModelMap && typeof opts.activeModelMap === "object") Object.assign(pendingFollowupModels, opts.activeModelMap);
  pendingFollowupOpts = { ...pendingFollowupOpts, ...opts };
  if (followupTimer) return false;
  followupTimer = setTimeout(() => {
    followupTimer = null;
    const focusConvs = [...pendingFollowupConvs];
    const activeProviderMap = { ...pendingFollowupProviders };
    const activeModelMap = { ...pendingFollowupModels };
    const baseOpts = pendingFollowupOpts;
    pendingFollowupConvs = new Set();
    pendingFollowupProviders = Object.create(null);
    pendingFollowupModels = Object.create(null);
    pendingFollowupOpts = {};
    scanCodexRollouts({ ...baseOpts, focusConvs, activeProviderMap, activeModelMap })
      .catch((e) => log(`[codex-usage] 补扫失败: ${e?.message || e}`));
  }, FOLLOWUP_DELAY_MS);
  followupTimer.unref?.();
  return true;
}

/** 清空统计或冷启建基线：清空旧回执/轮次表、设置 ledgerCoveredUntilMs、并将全部 rollout 推至 EOF */
export function advanceCodexToEof({ clearedAt = Date.now(), prevUsage = null, sessionsDir = null, billLastBatchId = "" } = {}) {
  eofEpoch++;
  const st = ensureStateLoaded();
  const clearTs = Number.isFinite(Number(clearedAt)) ? Math.floor(Number(clearedAt)) : Date.now();
  const batchTs = Math.max(parseBrainBatchTsMs(getUsageLastBrainBatchId()), parseBrainBatchTsMs(billLastBatchId || readBillLastBatchId()));
  st.bootstrapped = true;
  st.clearedAt = clearTs;
  st.ledgerCoveredUntilMs = Math.max(st.ledgerCoveredUntilMs || 0, clearTs, batchTs || 0);
  if (prevUsage && !clearTs) {
    st.ledgerCoveredUntilMs = Math.max(st.ledgerCoveredUntilMs, collectUsageSessionStats(prevUsage).maxTokenTsMs || 0);
  }
  st.receipts = {};
  st.turns = {};
  st.sessionTotals = {};
  const filesAdvanced = advanceRolloutCursorsToEof(st, sessionsDir);
  stateDirty = true;
  return { ok: true, clearedAt: st.clearedAt, ledgerCoveredUntilMs: st.ledgerCoveredUntilMs, filesAdvanced };
}

export function getCodexTurns(sid) {
  const arr = ensureStateLoaded().turns[String(sid || "")];
  return new Set(Array.isArray(arr) ? arr : []);
}

/** 严禁 .slice(-500) 截断旧轮次键（67e3c56 不变量 #2），避免超过 500 轮后旧轮次重计 */
export function recordCodexTurns(entries) {
  const st = ensureStateLoaded();
  const pairs = entries instanceof Map ? [...entries.entries()] : (isObj(entries) ? Object.entries(entries) : null);
  if (!pairs) return false;
  for (const [sid, keys] of pairs) {
    if (!sid || !keys) continue;
    const cur = Array.isArray(st.turns[sid]) ? st.turns[sid] : (st.turns[sid] = []);
    const seen = new Set(cur);
    for (const k of keys) {
      const s = String(k);
      if (s && !seen.has(s) && cur.length < MAX_TURNS_PER_SID) { seen.add(s); cur.push(s); }
    }
  }
  stateDirty = true;
  return true;
}

export async function prepareCodexImport(opts = {}) {
  const st = ensureCodexBootstrap(opts);
  return { ok: true, wasCleared: st.clearedAt > 0, ledgerCoveredUntilMs: st.ledgerCoveredUntilMs };
}

export function importCodexHistory(opts = {}) {
  return withCodexScanLock(async () => {
    const scanEpoch = eofEpoch;
    const st = ensureCodexBootstrap(opts);
    const isAborted = () => Boolean(opts.isAborted?.()) || eofEpoch !== scanEpoch;
    return runRolloutScanOrImport(st, { ...opts, isAborted, mode: "import" }, { markDirty, onRateLimits: noteCodexRateLimits });
  });
}

export function recoverPendingCodexJournal() {
  ensureStateLoaded();
  return { ok: true, recovered: false };
}

// ── 3. 配额刷新端口与后台定时同步（与 agy-usage.mjs 严格同契约） ────

let quotaRefreshPort = null;
let quotaUnboundLogged = false;
let syncTimer = null;
let syncStarted = false;

const quotaPortError = (msg, code, status) => Object.assign(new Error(msg), { code, status });

export function bindQuotaRefreshPort(fn) {
  if (fn === null) { quotaRefreshPort = null; quotaUnboundLogged = false; return; }
  if (typeof fn !== "function") throw new TypeError("quota refresh port must be a function or null");
  if (quotaRefreshPort !== null) throw quotaPortError("quota refresh port already bound", "QUOTA_REFRESH_PORT_ALREADY_BOUND", 500);
  quotaRefreshPort = fn;
  quotaUnboundLogged = false;
}

export const isQuotaRefreshPortBound = () => typeof quotaRefreshPort === "function";

export function notifyQuotaRefreshIfDue(now = Date.now()) {
  if (!isQuotaRefreshPortBound()) throw quotaPortError("quota refresh port not bound", "QUOTA_REFRESH_PORT_UNBOUND", 503);
  return quotaRefreshPort(now);
}

export function startCodexUsageSync({
  force = false, intervalMs = PERIODIC_SYNC_MS,
  billSink = null, billAdd: sinkAdd = null, getLastBatchId = null, setLastBatchId = null, flushBill = null,
  bindOnly = false,
} = {}) {
  if (billSink !== null) bindCodexBillSink(billSink);
  else if (typeof sinkAdd === "function") bindCodexBillSink({ billAdd: sinkAdd, getLastBatchId, setLastBatchId, flushBill });
  if (bindOnly) return true;
  if (syncStarted || (!force && !LIVE)) return false;
  syncStarted = true;
  syncTimer = setInterval(() => {
    scanCodexRollouts().catch((e) => log(`[codex-usage] 定时扫描失败: ${e?.message || e}`));
    try {
      if (isQuotaRefreshPortBound()) notifyQuotaRefreshIfDue()?.catch?.((e) => log(`[codex-usage] 额度刷新失败: ${e?.message || e}`));
    } catch (e) {
      if (e?.code === "QUOTA_REFRESH_PORT_UNBOUND" && quotaUnboundLogged) return;
      quotaUnboundLogged = true;
      log(`[codex-usage] 额度刷新异常: ${e?.message || e}`);
    }
  }, Math.max(1000, Number(intervalMs) || PERIODIC_SYNC_MS));
  syncTimer.unref?.();
  return true;
}

export function stopCodexUsageSync() {
  if (syncTimer) { clearInterval(syncTimer); syncTimer = null; }
  if (followupTimer) { clearTimeout(followupTimer); followupTimer = null; }
  pendingFollowupConvs = new Set();
  pendingFollowupProviders = Object.create(null);
  pendingFollowupModels = Object.create(null);
  pendingFollowupOpts = {};
  syncStarted = false;
  return true;
}

onShutdown("Codex 用量同步", () => {
  stopCodexUsageSync();
  flushCodexUsageState(false);
});
