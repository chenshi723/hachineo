// ─────────────────────────────────────────────────────────────────────
//  agy-usage-import.mjs —— AGY 历史转录本全量补算流程（L2）
//
//  负责清空隔离解除准备（prepareBrainImport）与脑目录全量补算提交（importBrainHistory）。
// ─────────────────────────────────────────────────────────────────────
import {
  normAgyModel,
  parseBrainTranscriptLine as parseBrainLine,
  readTranscriptRangeAsync,
} from "./usage-jsonl.mjs";
import { isDeletedMainSession, matchRecordedStepsAsync } from "./agy-usage-match.mjs";
import { RUNS } from "./runs.mjs";
import { collectUsageSessionStats, flushUsage, getUsageMeta } from "./usage-ledger.mjs";
import { executeBrainCommitBatch, makeBrainBatchId } from "./agy-journal.mjs";
import {
  AGY_JOURNAL_FILE,
  STATE,
  applyStateMarks,
  cleanConvState,
  clearAllClaudeTurnShards,
  defaultConvState,
  flushStateOnly,
  getBrainDir,
  hasBillStep,
  hasUsageStep,
  isCapacityBlocked,
  listBrainConvIds,
  lstatTranscriptPath,
  markStateDirty,
  reconcileFallbackReceipts,
} from "./agy-usage-store.mjs";
import { flushBill } from "./providers.mjs";
import {
  createRootResolver,
  getCommitHooks,
  resolveExplicitModel,
  resolveProviderId,
  resolveUsageModel,
} from "./agy-usage-resolve.mjs";
import { ensureBootstrappedDetailed } from "./agy-usage-bootstrap.mjs";

export async function prepareBrainImport(opts = {}) {
  const boot = await ensureBootstrappedDetailed(opts);
  if (!boot.ok) {
    return {
      ok: false,
      wasCleared: false,
      ...(boot.aborted ? { aborted: true } : {}),
      ...(boot.capacityBlocked ? { capacityBlocked: true } : {}),
      ...(boot.commitFailed ? { commitFailed: true } : {}),
      ...(boot.phase ? { phase: boot.phase } : {}),
      ...(boot.crashedAt ? { crashedAt: boot.crashedAt } : {}),
      ...(!boot.aborted && !boot.capacityBlocked && !boot.commitFailed ? { bootstrapFailed: true } : {}),
    };
  }
  const wasCleared = (STATE.clearedAt || 0) > 0;
  if (wasCleared) {
    const legacyMixed = !STATE.clearIsolated;
    if (legacyMixed) {
      STATE.clearedAt = 0;
      STATE.clearIsolated = false;
      clearAllClaudeTurnShards();
      for (const conv of Object.values(STATE.convs)) {
        conv.maxStep = -1;
        conv.extraSteps = [];
        conv.extraStepKeys = [];
        conv.clearedOffset = 0;
        // Strictly preserve maxBillStep, extraBillSteps, extraBillKeys!
      }
      markStateDirty();
    }
    // clearIsolated 路径推迟到 importBrainHistory 提交 stateMarks.clearCleared 时解除清空边界，
    // 防止补算失败或被清空竞态中止时丢失 wasCleared 语义。
  }
  return { ok: true, wasCleared };
}

export async function importBrainHistory({
  claudeTurnsBySid = new Map(),
  claudeFiles = new Set(),
  cutoff = 0,
  wasCleared = false,
  isAborted = null,
  brainDir = null,
  crashAfter = null,
} = {}) {
  const boot = await ensureBootstrappedDetailed({ brainDir });
  if (isAborted?.() || boot.aborted) return { ok: false, aborted: true };
  if (!boot.ok) {
    return {
      ok: false,
      convs: 0,
      addedUsageSteps: 0,
      addedBillSteps: 0,
      ...(boot.capacityBlocked ? { capacityBlocked: true } : {}),
      ...(boot.commitFailed ? { commitFailed: true } : {}),
      ...(boot.phase ? { phase: boot.phase } : {}),
      ...(boot.crashedAt ? { crashedAt: boot.crashedAt } : {}),
      ...(!boot.capacityBlocked && !boot.commitFailed ? { bootstrapFailed: true } : {}),
    };
  }
  if (isCapacityBlocked()) {
    return { ok: false, convs: 0, addedUsageSteps: 0, addedBillSteps: 0, capacityBlocked: true };
  }

  const bdir = getBrainDir(brainDir);
  const cids = listBrainConvIds(bdir);
  const { usageStBySid, mainUsageSids, allUsageSids } = collectUsageSessionStats();

  const claudeFileSet = new Set();
  const claudeLowerMap = new Map();
  if (claudeFiles instanceof Set) {
    for (const s of claudeFiles) { claudeFileSet.add(s); claudeLowerMap.set(String(s).toLowerCase(), String(s)); }
  } else if (claudeFiles instanceof Map) {
    for (const [k, v] of claudeFiles) {
      const s = typeof v === "string" ? v : v.sid;
      claudeFileSet.add(s);
      claudeLowerMap.set(k.toLowerCase(), s);
    }
  }

  const brainData = new Map();
  const extraConvs = new Map();
  for (const cid of cids) {
    if (isAborted?.()) return { ok: false, aborted: true };
    const hit = lstatTranscriptPath(cid, bdir);
    if (!hit) continue;
    const prevConv = Object.hasOwn(STATE.convs, cid) ? STATE.convs[cid] : null;
    const tmp = prevConv ? cleanConvState(prevConv) : defaultConvState();
    const steps = [];
    const completeOffset = await readTranscriptRangeAsync(hit.tpath, hit.st, 0, (line, off) => {
      const step = parseBrainLine(line, off, cid, tmp, hit.st);
      if (step) steps.push(step);
    }, { isAborted });
    if (isAborted?.()) return { ok: false, aborted: true };
    if (!tmp.firstTs) tmp.firstTs = Math.floor(hit.st.birthtimeMs || hit.st.mtimeMs || Date.now());
    brainData.set(cid, { conv: tmp, steps, completeOffset, st: hit.st });
    extraConvs.set(cid, tmp);
    await new Promise((r) => setImmediate(r));
  }

  const resolver = createRootResolver({ brainDir: bdir, claudeFiles: claudeFileSet, mainUsageSids, extraConvs });

  // Identify parents that have any subagent/child conversation attributed to them
  const subagentParentsLower = new Set();
  for (const cid of brainData.keys()) {
    const rootSid = resolver.resolveOrSelf(cid);
    if (rootSid && rootSid.toLowerCase() !== cid.toLowerCase()) {
      subagentParentsLower.add(rootSid.toLowerCase());
    }
  }

  const activeRuns = new Map();
  for (const r of RUNS.values()) {
    if (!r.ended && r.sessionId) activeRuns.set(r.sessionId, r.startedAt || 0);
  }

  const usageOps = [];
  const billOps = [];
  const usageKeys = [];
  const billKeys = [];
  const consumeReceipts = [];
  const seenUsage = new Set();
  const seenBill = new Set();
  const batchKey = (cid, key) => `${cid}\0${typeof key}:${key}`;
  const enqueueUsage = (cid, conv, key, tsMs, inRaw, cacheR, outT, model, attrSid) => {
    const bk = batchKey(cid, key);
    if (seenUsage.has(bk) || hasUsageStep(conv, key)) return;
    seenUsage.add(bk);
    const pid = resolveProviderId(cid, attrSid, null, conv);
    const expM = resolveExplicitModel(cid, attrSid, pid, null, conv);
    usageOps.push({
      d: { i: inRaw + cacheR, o: outT, ...(cacheR > 0 ? { c: cacheR } : {}) },
      sid: attrSid,
      model: resolveUsageModel(model, pid, expM),
      ts: tsMs,
    });
    usageKeys.push([cid, key]);
  };
  const enqueueBill = (cid, conv, key, tsMs, inRaw, cacheR, outT, attrSid) => {
    const bk = batchKey(cid, key);
    if (seenBill.has(bk) || hasBillStep(conv, key)) return;
    seenBill.add(bk);
    billOps.push({
      pid: resolveProviderId(cid, attrSid, null, conv),
      d: { i: inRaw + cacheR, o: outT, c: cacheR },
      ts: tsMs,
    });
    billKeys.push([cid, key]);
  };
  const skippedOffsets = new Map(); // cid -> min lineStartOffset skipped

  const nowMs = Date.now();
  for (const [cid, data] of brainData) {
    if (isAborted?.()) return { ok: false, aborted: true };
    const { conv, steps } = data;
    const cidLower = cid.toLowerCase();
    const hasClaude = claudeLowerMap.has(cidLower);
    const convHadPriorBrainSteps = conv.maxStep >= 0 || conv.extraSteps.length > 0
      || conv.extraStepKeys.some((k) => !k.startsWith("jsonl-debounce:"));
    const fb = reconcileFallbackReceipts(cid, steps, conv);
    for (const rid of fb.consumedIds) consumeReceipts.push([cid, rid]);
    for (const k of fb.matchedKeys) {
      usageKeys.push([cid, k]);
      billKeys.push([cid, k]);
    }

    if (hasClaude) {
      const canonicalSid = claudeLowerMap.get(cidLower);
      const jTurns = claudeTurnsBySid.get(canonicalSid) || claudeTurnsBySid.get(cid) || [];
      const { unmatchedTurns, matches, aborted } = await matchRecordedStepsAsync(steps, jTurns, { isAborted });
      if (aborted) return { ok: false, aborted: true };

      if (wasCleared) {
        const activeSince = activeRuns.get(canonicalSid) || activeRuns.get(cid);
        for (const st of steps) {
          if (fb.matchedKeys.has(st.stepKey)) continue;
          if (activeSince && st.tsMs >= activeSince - 5000) {
            const prev = skippedOffsets.get(cid) ?? Infinity;
            if (st.lineStartOffset < prev) skippedOffsets.set(cid, st.lineStartOffset);
            continue;
          }
          enqueueUsage(cid, conv, st.stepKey, st.tsMs, st.in, st.cache, st.out, st.model, canonicalSid);
          enqueueBill(cid, conv, st.stepKey, st.tsMs, st.in, st.cache, st.out, canonicalSid);
        }
        for (const ut of unmatchedTurns) {
          if (cutoff > 0 && !(ut.tsMs < cutoff)) continue;
          const synKey = `jsonl-turn:${ut.id}`;
          enqueueUsage(cid, conv, synKey, ut.tsMs, ut.in, ut.cache, ut.out, normAgyModel(ut.model), canonicalSid);
        }
      } else {
        const uTotal = usageStBySid.get(canonicalSid) || usageStBySid.get(cid) || 0;
        const hasTokensInUsage = uTotal > 0;
        const jPreTotal = jTurns.reduce((acc, t) => acc + (cutoff > 0 && t.tsMs < cutoff ? t.in + t.cache + t.out : 0), 0);
        const jPostTotal = jTurns.reduce((acc, t) => acc + (!(cutoff > 0 && t.tsMs < cutoff) ? t.in + t.cache + t.out : 0), 0);
        const preRecordedInUsage = convHadPriorBrainSteps
          || (hasTokensInUsage && (!!getUsageMeta().imported || uTotal >= jPreTotal + jPostTotal));
        const recordedMatched = new Set();
        const recordedPostTurns = [];
        for (const { turn, stepKeys } of matches) {
          const isPre = cutoff > 0 && turn.tsMs < cutoff;
          if (!isPre) recordedPostTurns.push(turn);
          if (!isPre || preRecordedInUsage) {
            for (const k of stepKeys) {
              recordedMatched.add(k);
              usageKeys.push([cid, k]);
              billKeys.push([cid, k]);
            }
          }
        }

        // Strict main_debounce_lost guard: only when cid had no prior real-time brain accounting
        // and no subagents are attributed to cid
        const debouncePool = preRecordedInUsage ? jTurns : recordedPostTurns;
        if (!convHadPriorBrainSteps && !subagentParentsLower.has(cidLower) && debouncePool.length) {
          let jTotal = 0;
          for (const t of debouncePool) jTotal += t.in + t.cache + t.out;
          const missing = jTotal - uTotal;
          if (missing > 0) {
            const foundTurn = debouncePool.find((t) => (t.in + t.cache + t.out) === missing);
            if (foundTurn && nowMs - foundTurn.tsMs > 30_000) {
              const synKey = `jsonl-debounce:${foundTurn.id}`;
              enqueueUsage(
                cid, conv, synKey, foundTurn.tsMs,
                foundTurn.in, foundTurn.cache, foundTurn.out,
                normAgyModel(foundTurn.model), canonicalSid,
              );
            }
          }
        }

        const activeSince = activeRuns.get(canonicalSid) || activeRuns.get(cid);
        for (const st of steps) {
          if (recordedMatched.has(st.stepKey) || fb.matchedKeys.has(st.stepKey)) continue;
          if (activeSince && st.tsMs >= activeSince - 5000) {
            const prev = skippedOffsets.get(cid) ?? Infinity;
            if (st.lineStartOffset < prev) skippedOffsets.set(cid, st.lineStartOffset);
            continue;
          }
          enqueueUsage(cid, conv, st.stepKey, st.tsMs, st.in, st.cache, st.out, st.model, canonicalSid);
          enqueueBill(cid, conv, st.stepKey, st.tsMs, st.in, st.cache, st.out, canonicalSid);
        }
        if (!preRecordedInUsage) {
          for (const ut of unmatchedTurns) {
            if (cutoff > 0 && !(ut.tsMs < cutoff)) continue;
            const synKey = `jsonl-turn:${ut.id}`;
            enqueueUsage(cid, conv, synKey, ut.tsMs, ut.in, ut.cache, ut.out, normAgyModel(ut.model), canonicalSid);
          }
        }
      }
    } else if (isDeletedMainSession(cid, conv, allUsageSids)) {
      if (wasCleared) {
        for (const st of steps) {
          if (fb.matchedKeys.has(st.stepKey)) continue;
          enqueueUsage(cid, conv, st.stepKey, st.tsMs, st.in, st.cache, st.out, st.model, cid);
          enqueueBill(cid, conv, st.stepKey, st.tsMs, st.in, st.cache, st.out, cid);
        }
      } else {
        for (const st of steps) {
          usageKeys.push([cid, st.stepKey]);
          billKeys.push([cid, st.stepKey]);
        }
      }
    } else {
      const rootSid = resolver.resolveOrSelf(cid);
      const activeSince = activeRuns.get(rootSid) || activeRuns.get(cid);
      for (const st of steps) {
        if (fb.matchedKeys.has(st.stepKey)) continue;
        if (activeSince && st.tsMs >= activeSince - 5000) {
          const prev = skippedOffsets.get(cid) ?? Infinity;
          if (st.lineStartOffset < prev) skippedOffsets.set(cid, st.lineStartOffset);
          continue;
        }
        enqueueUsage(cid, conv, st.stepKey, st.tsMs, st.in, st.cache, st.out, st.model, rootSid);
        enqueueBill(cid, conv, st.stepKey, st.tsMs, st.in, st.cache, st.out, rootSid);
      }
    }
    data.steps = null;
    await new Promise((r) => setImmediate(r));
  }

  if (isAborted?.()) return { ok: false, aborted: true };

  const convMeta = [];
  for (const [cid, data] of brainData) {
    const skipOff = skippedOffsets.get(cid);
    const hasSkip = skipOff !== undefined && skipOff < data.completeOffset;
    convMeta.push({
      cid,
      firstTs: data.conv.firstTs,
      firstType: data.conv.firstType,
      hasUser: data.conv.hasUser,
      envelopeParent: data.conv.envelopeParent,
      lastModel: data.conv.lastModel,
      refs: data.conv.refs,
      offset: hasSkip ? skipOff : data.completeOffset,
      size: hasSkip ? skipOff : data.st.size,
      mtimeMs: hasSkip ? 0 : data.st.mtimeMs,
    });
  }

  const stateMarks = {
    convMeta,
    usageKeys,
    billKeys,
    consumeReceipts,
    ...(wasCleared ? { clearCleared: true } : {}),
  };
  if (usageOps.length > 0 || billOps.length > 0) {
    if (usageOps.length === 0 && !flushUsage(true)) {
      return {
        ok: false,
        convs: brainData.size,
        addedUsageSteps: 0,
        addedBillSteps: 0,
        commitFailed: true,
        phase: "usage",
      };
    }
    const batch = { v: 1, batchId: makeBrainBatchId(), usageOps, billOps, stateMarks };
    const commitRes = executeBrainCommitBatch(AGY_JOURNAL_FILE, batch, getCommitHooks(), { crashAfter });
    if (!commitRes.ok) {
      return {
        ok: false,
        convs: brainData.size,
        addedUsageSteps: 0,
        addedBillSteps: 0,
        commitFailed: true,
        ...(commitRes.phase ? { phase: commitRes.phase } : {}),
        ...(commitRes.crashedAt ? { crashedAt: commitRes.crashedAt } : {}),
        ...(isCapacityBlocked() ? { capacityBlocked: true } : {}),
      };
    }
  } else {
    applyStateMarks(stateMarks);
    if (isCapacityBlocked()) {
      return {
        ok: false,
        convs: brainData.size,
        addedUsageSteps: 0,
        addedBillSteps: 0,
        capacityBlocked: true,
        phase: "state",
      };
    }
    if (!flushUsage(true)) {
      return {
        ok: false,
        convs: brainData.size,
        addedUsageSteps: 0,
        addedBillSteps: 0,
        commitFailed: true,
        phase: "usage",
      };
    }
    if (!flushBill(false)) {
      return {
        ok: false,
        convs: brainData.size,
        addedUsageSteps: 0,
        addedBillSteps: 0,
        commitFailed: true,
        phase: "bill",
      };
    }
    if (!flushStateOnly(true)) {
      return {
        ok: false,
        convs: brainData.size,
        addedUsageSteps: 0,
        addedBillSteps: 0,
        commitFailed: true,
        phase: "state",
        ...(isCapacityBlocked() ? { capacityBlocked: true } : {}),
      };
    }
  }

  return {
    ok: true,
    convs: brainData.size,
    addedUsageSteps: usageOps.length,
    addedBillSteps: billOps.length,
  };
}
