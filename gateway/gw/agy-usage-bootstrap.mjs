// ─────────────────────────────────────────────────────────────────────
//  agy-usage-bootstrap.mjs —— AGY 冷启引导与清空 EOF 基线推进（L2）
//
//  负责首次启动对账历史账本/转录本，以及用量清空时的 billing 基线保留与游标推进。
// ─────────────────────────────────────────────────────────────────────
import { log } from "./config.mjs";
import {
  parseBrainBatchTsMs,
  parseBrainTranscriptLine as parseBrainLine,
  readClaudeJsonlAsync,
  readClaudeJsonlSync,
  readTranscriptRangeAsync,
  readTranscriptRangeSync as readTranscriptRange,
} from "./usage-jsonl.mjs";
import {
  isDeletedMainSession,
  matchRecordedSteps,
  matchRecordedStepsAsync,
} from "./agy-usage-match.mjs";
import { RUNS } from "./runs.mjs";
import {
  collectUsageSessionStats,
  flushUsage,
  getUsageLastBrainBatchId,
  getUsageMeta,
  stripUsageQuarterXi,
} from "./usage-ledger.mjs";
import {
  clearPendingBrainJournal,
  executeBrainCommitBatch,
  makeBrainBatchId,
} from "./agy-journal.mjs";
import {
  AGY_JOURNAL_FILE,
  STATE,
  addBillStep,
  applyStateMarks,
  bumpAgyGen,
  cleanConvState,
  clearAllClaudeTurnShards,
  defaultConvState,
  ensureConv,
  flushStateOnly,
  getAgyGen,
  getBrainDir,
  hasBillStep,
  hasUsageStep,
  importBackfillAppliedSync,
  isCapacityBlocked,
  listBrainConvIds,
  listClaudeProjectFiles,
  lstatTranscriptPath,
  markStateDirty,
  reconcileFallbackReceipts,
  recordAgyClaudeTurns,
  setCapacityBlocked,
} from "./agy-usage-store.mjs";
import { flushBill, getBillLastBrainBatchId } from "./providers.mjs";
import {
  createRootResolver,
  getCommitHooks,
  hasExistingLedger,
  recoverPendingBrainJournal,
  resolveExplicitModel,
  resolveProviderId,
  resolveUsageModel,
} from "./agy-usage-resolve.mjs";

let bootstrapPromise = null;

export function ensureBootstrappedQuickIfEmpty() {
  if (STATE.bootstrapped) return true;
  if (hasExistingLedger()) return false;
  STATE.bootstrapped = true;
  markStateDirty();
  return true;
}

export function ensureBootstrappedDetailed(opts = {}) {
  const rec = recoverPendingBrainJournal();
  if (!rec.ok) {
    return Promise.resolve({
      ok: false,
      commitFailed: true,
      phase: rec.phase,
      ...(rec.crashedAt ? { crashedAt: rec.crashedAt } : {}),
      ...(rec.capacityBlocked || isCapacityBlocked() ? { capacityBlocked: true } : {}),
    });
  }
  if (isCapacityBlocked()) return Promise.resolve({ ok: false, capacityBlocked: true });
  if (STATE.bootstrapped) return Promise.resolve({ ok: true });
  if (ensureBootstrappedQuickIfEmpty()) return Promise.resolve({ ok: true });
  if (bootstrapPromise) return bootstrapPromise;

  const gen = getAgyGen();
  const bdir = getBrainDir(opts.brainDir);

  bootstrapPromise = (async () => {
    if (gen !== getAgyGen()) return { ok: false, aborted: true };
    if (STATE.bootstrapped) return { ok: true };
    importBackfillAppliedSync();
    const { mainUsageSids, allUsageSids } = collectUsageSessionStats();
    const claudeFiles = listClaudeProjectFiles();
    const claudeTurnsBySid = new Map();
    const usageMeta0 = getUsageMeta();
    const collectPreImported = !!usageMeta0.imported;
    for (const [, info] of claudeFiles) {
      if (gen !== getAgyGen()) return { ok: false, aborted: true };
      const shouldMarkOld = collectPreImported && allUsageSids.has(info.sid);
      const parsed = await readClaudeJsonlAsync(info.filePath, {
        cutoff: usageMeta0.since,
        collectOldKeys: shouldMarkOld,
        isAborted: () => gen !== getAgyGen(),
      });
      if (parsed.turns.length) claudeTurnsBySid.set(info.sid, parsed.turns);
      if (shouldMarkOld && parsed.oldKeys.length) {
        recordAgyClaudeTurns(new Map([[info.sid, parsed.oldKeys]]));
      }
      await new Promise((r) => setImmediate(r));
    }
    if (collectPreImported) stripUsageQuarterXi();
    if (gen !== getAgyGen()) return { ok: false, aborted: true };

    const cids = listBrainConvIds(bdir);
    const brainData = new Map();
    for (const cid of cids) {
      if (gen !== getAgyGen()) return { ok: false, aborted: true };
      const hit = lstatTranscriptPath(cid, bdir);
      if (!hit) continue;
      const tmp = cleanConvState(STATE.convs[cid]) || defaultConvState();
      const steps = [];
      const completeOffset = await readTranscriptRangeAsync(hit.tpath, hit.st, 0, (line, off) => {
        const st = parseBrainLine(line, off, cid, tmp, hit.st);
        if (st) steps.push(st);
      }, { isAborted: () => gen !== getAgyGen() });
      if (!tmp.firstTs) tmp.firstTs = Math.floor(hit.st.birthtimeMs || hit.st.mtimeMs || Date.now());
      brainData.set(cid, { conv: tmp, steps, completeOffset, st: hit.st });
      await new Promise((r) => setImmediate(r));
    }
    if (gen !== getAgyGen()) return { ok: false, aborted: true };

    const extraConvs = new Map();
    for (const [cid, d] of brainData) extraConvs.set(cid, d.conv);
    const resolver = createRootResolver({ brainDir: bdir, claudeFiles, mainUsageSids, extraConvs });

    const subagentParentsLower = new Set(), treeBrainTotal = new Map();
    for (const [cid, d] of brainData) {
      const rootSid = resolver.resolveOrSelf(cid), rl = String(rootSid || cid).toLowerCase();
      if (rootSid && rl !== cid.toLowerCase()) subagentParentsLower.add(rl);
      let s = 0; for (const st of d.steps) s += st.in + st.cache + st.out;
      treeBrainTotal.set(rl, (treeBrainTotal.get(rl) || 0) + s);
    }
    const { usageStBySid, maxTokenTsMs } = collectUsageSessionStats();
    const uBatchId = getUsageLastBrainBatchId(), bBatchId = getBillLastBrainBatchId();
    const ledgerCoveredUntilMs = (uBatchId || bBatchId)
      ? (Math.max(parseBrainBatchTsMs(uBatchId), parseBrainBatchTsMs(bBatchId)) || maxTokenTsMs) : 0;

    const activeRuns = new Map();
    for (const r of RUNS.values()) {
      if (!r.ended && r.sessionId) activeRuns.set(r.sessionId, r.startedAt || 0);
    }

    const nowMs = Date.now();
    const usageMeta1 = getUsageMeta();
    const usageSince = Number(usageMeta1.since) || 0;
    const isPreSinceImported = !!usageMeta1.imported;
    const usageOps = [];
    const billOps = [];
    const usageKeys = [];
    const billKeys = [];
    const convMeta = [];
    const consumeReceipts = [];
    const seenBatchUsage = new Set();
    const seenBatchBill = new Set();
    const bKey = (cid, key) => `${cid}\0${typeof key}:${key}`;
    const stageUsage = (cid, conv, key, d, sid, model, ts) => {
      const bk = bKey(cid, key);
      if (seenBatchUsage.has(bk) || hasUsageStep(conv, key)) return;
      seenBatchUsage.add(bk);
      usageOps.push({ d, sid, model, ts });
      usageKeys.push([cid, key]);
    };
    const stageBill = (cid, conv, key, pid, d, ts) => {
      const bk = bKey(cid, key);
      if (seenBatchBill.has(bk) || hasBillStep(conv, key)) return;
      seenBatchBill.add(bk);
      billOps.push({ pid, d, ts });
      billKeys.push([cid, key]);
    };

    for (const [cid, data] of brainData) {
      if (gen !== getAgyGen()) return { ok: false, aborted: true };
      const liveConv = Object.hasOwn(STATE.convs, cid) ? STATE.convs[cid] : null;
      const conv = data.conv;
      if (liveConv?.parentConv) conv.parentConv = liveConv.parentConv;
      const convHadPriorBrainSteps = conv.maxStep >= 0 || conv.extraSteps.length > 0
        || conv.extraStepKeys.some((k) => !k.startsWith("jsonl-debounce:"));
      const steps = data.steps;
      const cidLower = cid.toLowerCase();
      const hasClaude = claudeFiles.has(cidLower);
      let skippedActiveOffset = Infinity;
      const fb = reconcileFallbackReceipts(cid, steps, conv);
      for (const rid of fb.consumedIds) consumeReceipts.push([cid, rid]);
      for (const k of fb.matchedKeys) {
        usageKeys.push([cid, k]);
        billKeys.push([cid, k]);
      }

      if (hasClaude) {
        const canonicalSid = claudeFiles.get(cidLower)?.sid || cid;
        const jTurns = claudeTurnsBySid.get(canonicalSid) || claudeTurnsBySid.get(cid) || [];
        const uTotal = usageStBySid.get(canonicalSid) || usageStBySid.get(cid) || 0;
        const jPreTotal = jTurns.reduce((acc, t) => acc + (usageSince > 0 && t.tsMs < usageSince ? t.in + t.cache + t.out : 0), 0);
        const jPostTotal = jTurns.reduce((acc, t) => acc + (!(usageSince > 0 && t.tsMs < usageSince) ? t.in + t.cache + t.out : 0), 0);
        const preRecordedInUsage = uTotal > 0 && (isPreSinceImported || uTotal >= jPreTotal + jPostTotal);
        const { matches, aborted } = await matchRecordedStepsAsync(steps, jTurns, { isAborted: () => gen !== getAgyGen() });
        if (aborted) return { ok: false, aborted: true };
        const recordedMatched = new Set();
        const unimportedMatched = new Set();
        const recordedTurns = [];
        for (const { turn, stepKeys } of matches) {
          const isPre = usageSince > 0 && turn.tsMs < usageSince;
          if (!isPre || preRecordedInUsage) {
            recordedTurns.push(turn);
            for (const k of stepKeys) {
              recordedMatched.add(k);
              usageKeys.push([cid, k]);
              billKeys.push([cid, k]);
            }
          } else {
            for (const k of stepKeys) unimportedMatched.add(k);
          }
        }
        if (!ledgerCoveredUntilMs && !convHadPriorBrainSteps && !subagentParentsLower.has(cidLower) && recordedTurns.length) {
          let jTotal = 0;
          for (const t of recordedTurns) jTotal += t.in + t.cache + t.out;
          const missing = jTotal - uTotal;
          if (missing > 0) {
            const foundTurn = recordedTurns.find((t) => (t.in + t.cache + t.out) === missing);
            if (foundTurn && nowMs - foundTurn.tsMs > 30_000 && foundTurn.tsMs >= (STATE.clearedAt || 0)) {
              const synKey = `jsonl-debounce:${foundTurn.id}`;
              const pid = resolveProviderId(cid, canonicalSid, null, conv);
              const expM = resolveExplicitModel(cid, canonicalSid, pid, null, conv);
              stageUsage(
                cid, conv, synKey,
                { i: foundTurn.in + foundTurn.cache, o: foundTurn.out, ...(foundTurn.cache > 0 ? { c: foundTurn.cache } : {}) },
                canonicalSid, resolveUsageModel(foundTurn.model, pid, expM), foundTurn.tsMs,
              );
            }
          }
        }
        const activeSince = activeRuns.get(canonicalSid) || activeRuns.get(cid);
        const isUnimportedHistoricalPreSince = usageSince > 0 && !preRecordedInUsage && jPreTotal > 0 && jPostTotal === 0 && !activeSince;
        const claudePid = resolveProviderId(cid, canonicalSid, null, conv);
        const claudeExpM = resolveExplicitModel(cid, canonicalSid, claudePid, null, conv);
        for (const st of steps) {
          if (recordedMatched.has(st.stepKey) || unimportedMatched.has(st.stepKey) || fb.matchedKeys.has(st.stepKey)) continue;
          // 仅对纯历史未补算会话（全部 jsonl 轮次均早于 since）留待 /api/usage/import；不得误伤当前/跨 since 回合
          if (isUnimportedHistoricalPreSince && st.tsMs < usageSince) continue;
          if (activeSince && st.tsMs >= activeSince - 5000) {
            if (st.lineStartOffset < skippedActiveOffset) skippedActiveOffset = st.lineStartOffset;
            continue;
          }
          if (ledgerCoveredUntilMs > 0 && st.tsMs <= ledgerCoveredUntilMs) { usageKeys.push([cid, st.stepKey]); billKeys.push([cid, st.stepKey]); continue; }
          if (st.tsMs < (STATE.clearedAt || 0)) continue;
          const iTok = st.in + st.cache;
          const effModel = resolveUsageModel(st.model, claudePid, claudeExpM);
          stageUsage(cid, conv, st.stepKey, { i: iTok, o: st.out, ...(st.cache > 0 ? { c: st.cache } : {}) }, canonicalSid, effModel, st.tsMs);
          stageBill(cid, conv, st.stepKey, claudePid, { i: iTok, o: st.out, c: st.cache }, st.tsMs);
        }
      } else if (isDeletedMainSession(cid, conv, allUsageSids, usageStBySid)) {
        for (const st of steps) {
          usageKeys.push([cid, st.stepKey]);
          billKeys.push([cid, st.stepKey]);
        }
      } else {
        const rootSid = resolver.resolveOrSelf(cid), rl = String(rootSid || cid).toLowerCase();
        const activeSince = activeRuns.get(rootSid) || activeRuns.get(cid);
        const rootU = usageStBySid.get(rootSid) || 0;
        const rootTreeCovered = rl !== cidLower && rootU > 0 && rootU >= (treeBrainTotal.get(rl) || Infinity);
        const rootPid = resolveProviderId(cid, rootSid, null, conv);
        const rootExpM = resolveExplicitModel(cid, rootSid, rootPid, null, conv);
        for (const st of steps) {
          if (fb.matchedKeys.has(st.stepKey)) continue;
          if (activeSince && st.tsMs >= activeSince - 5000) {
            if (st.lineStartOffset < skippedActiveOffset) skippedActiveOffset = st.lineStartOffset;
            continue;
          }
          if (rootTreeCovered || (ledgerCoveredUntilMs > 0 && st.tsMs <= ledgerCoveredUntilMs)) {
            usageKeys.push([cid, st.stepKey]); billKeys.push([cid, st.stepKey]); continue;
          }
          if (st.tsMs < (STATE.clearedAt || 0)) continue;
          const iTok = st.in + st.cache, effModel = resolveUsageModel(st.model, rootPid, rootExpM);
          stageUsage(cid, conv, st.stepKey, { i: iTok, o: st.out, ...(st.cache > 0 ? { c: st.cache } : {}) }, rootSid, effModel, st.tsMs);
          stageBill(cid, conv, st.stepKey, rootPid, { i: iTok, o: st.out, c: st.cache }, st.tsMs);
        }
      }
      const nextOffset = skippedActiveOffset < data.completeOffset ? skippedActiveOffset : data.completeOffset;
      const nextSize = skippedActiveOffset < data.completeOffset ? nextOffset : data.st.size;
      const nextMtimeMs = skippedActiveOffset < data.completeOffset ? 0 : data.st.mtimeMs;
      convMeta.push({
        cid, firstTs: conv.firstTs, firstType: conv.firstType, hasUser: conv.hasUser,
        parentConv: conv.parentConv, envelopeParent: conv.envelopeParent, lastModel: conv.lastModel,
        refs: conv.refs, offset: nextOffset, size: nextSize, mtimeMs: nextMtimeMs,
      });
      data.steps = null;
    }

    if (gen !== getAgyGen()) return { ok: false, aborted: true };
    if (isCapacityBlocked()) return { ok: false, capacityBlocked: true };
    const stateMarks = { bootstrapped: true, convMeta, usageKeys, billKeys, consumeReceipts };
    if (usageOps.length > 0 || billOps.length > 0) {
      const batch = { v: 1, batchId: makeBrainBatchId(), usageOps, billOps, stateMarks };
      const res = executeBrainCommitBatch(AGY_JOURNAL_FILE, batch, getCommitHooks(), { crashAfter: opts.crashAfter });
      if (!res.ok) {
        return {
          ok: false,
          commitFailed: true,
          ...(res.phase ? { phase: res.phase } : {}),
          ...(res.crashedAt ? { crashedAt: res.crashedAt } : {}),
          ...(isCapacityBlocked() ? { capacityBlocked: true } : {}),
        };
      }
      log(`[agy-usage] 冷启引导完成：补入 usage ${usageOps.length} 步，billing ${billOps.length} 步`);
    } else {
      applyStateMarks(stateMarks);
      if (isCapacityBlocked()) {
        STATE.bootstrapped = false;
        return { ok: false, capacityBlocked: true, phase: "state" };
      }
      if (!flushUsage(false)) {
        STATE.bootstrapped = false;
        return { ok: false, commitFailed: true, phase: "usage" };
      }
      if (!flushBill(true)) {
        STATE.bootstrapped = false;
        return { ok: false, commitFailed: true, phase: "bill" };
      }
      if (!flushStateOnly(true)) {
        STATE.bootstrapped = false;
        return {
          ok: false,
          commitFailed: true,
          phase: "state",
          ...(isCapacityBlocked() ? { capacityBlocked: true } : {}),
        };
      }
    }
    return { ok: true };
  })().finally(() => {
    bootstrapPromise = null;
  });

  return bootstrapPromise;
}

export async function ensureBootstrapped(opts = {}) {
  const res = await ensureBootstrappedDetailed(opts);
  return !!res.ok;
}

function populateBillingBaselineSync(bdir, prevUsage = null) {
  importBackfillAppliedSync();
  const { allUsageSids } = collectUsageSessionStats(prevUsage);
  const claudeFiles = listClaudeProjectFiles();
  const claudeTurnsBySid = new Map();
  for (const [, info] of claudeFiles) {
    const parsed = readClaudeJsonlSync(info.filePath);
    if (parsed.turns.length) claudeTurnsBySid.set(info.sid, parsed.turns);
  }
  const cids = listBrainConvIds(bdir);
  for (const cid of cids) {
    const hit = lstatTranscriptPath(cid, bdir);
    if (!hit) continue;
    const conv = ensureConv(cid);
    const steps = [];
    readTranscriptRange(hit.tpath, hit.st, 0, (line, off) => {
      const step = parseBrainLine(line, off, cid, conv, hit.st);
      if (step) steps.push(step);
    });
    if (!conv.firstTs) conv.firstTs = Math.floor(hit.st.birthtimeMs || hit.st.mtimeMs || Date.now());
    const cidLower = cid.toLowerCase();
    if (claudeFiles.has(cidLower)) {
      const canonicalSid = claudeFiles.get(cidLower)?.sid || cid;
      const jTurns = claudeTurnsBySid.get(canonicalSid) || claudeTurnsBySid.get(cid) || [];
      const { matched } = matchRecordedSteps(steps, jTurns);
      for (const k of matched) addBillStep(conv, k);
    } else if (isDeletedMainSession(cid, conv, allUsageSids)) {
      for (const st of steps) addBillStep(conv, st.stepKey);
    }
  }
}

export function advanceAgyBrainToEof({ clearedAt = Date.now(), brainDir = null, prevUsage = null } = {}) {
  recoverPendingBrainJournal();
  bumpAgyGen();
  clearPendingBrainJournal(AGY_JOURNAL_FILE);
  setCapacityBlocked(false);
  const bdir = getBrainDir(brainDir);
  if (!STATE.bootstrapped && (hasExistingLedger() || prevUsage)) {
    populateBillingBaselineSync(bdir, prevUsage);
  }
  STATE.bootstrapped = true;
  STATE.clearedAt = Number.isFinite(Number(clearedAt)) ? Math.floor(Number(clearedAt)) : Date.now();
  STATE.clearIsolated = true;
  clearAllClaudeTurnShards();
  STATE.fallbackReceipts = Object.create(null);

  // 用量已清空：在清空时刻把各会话已提交 usage 去重键归零，此后仅记录清空后新产生的实时步骤，
  // 手动历史补算时无需再全表清空，避免把清空后的新回合重复计两次（bill 去重键严格保留）。
  for (const conv of Object.values(STATE.convs)) {
    conv.maxStep = -1;
    conv.extraSteps = [];
    conv.extraStepKeys = [];
    conv.clearedOffset = conv.offset || 0;
  }

  const cids = listBrainConvIds(bdir);
  for (const cid of cids) {
    const hit = lstatTranscriptPath(cid, bdir);
    if (!hit) continue;
    const conv = ensureConv(cid);
    const completeOffset = readTranscriptRange(hit.tpath, hit.st, 0, (line, off) => {
      parseBrainLine(line, off, cid, conv, hit.st);
    });
    if (!conv.firstTs) conv.firstTs = Math.floor(hit.st.birthtimeMs || hit.st.mtimeMs || Date.now());
    conv.offset = completeOffset;
    conv.clearedOffset = completeOffset;
    conv.size = hit.st.size;
    conv.mtimeMs = hit.st.mtimeMs;
  }
  markStateDirty();
  return { convs: cids.length, clearedAt: STATE.clearedAt };
}
