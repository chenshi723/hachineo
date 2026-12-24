// ─────────────────────────────────────────────────────────────────────
//  codex-compact-usage.mjs —— Codex 压缩上下文用量分类与追踪纯状态机（L0）
//
//  统一处理上游 Codex 0.178/0.179 真实压缩事件顺序：
//    item/started(contextCompaction)
//      -> [可选 A: 压缩前 LLM 用量，含非零分项]
//      -> B: recompute_token_usage 零分项重算估算（last.totalTokens > 0 且显式数字分项全为 0）
//      -> C: item/completed(contextCompaction) / thread/compacted
//      -> [可选后置 thread/tokenUsage/updated]
//  供 codex-compact.mjs（手动/自动/空闲）与 codex-events.mjs（轮内引擎自动压缩）复用。
// ─────────────────────────────────────────────────────────────────────

function isPlainObj(v) {
  return Boolean(v && typeof v === "object" && !Array.isArray(v));
}

/** 仅接受有限正数（四舍五入为正整数），0 / 负数 / NaN / 空值一律返回 null */
export function extractPositiveTokens(raw) {
  if (raw === null || raw === undefined || raw === "" || typeof raw === "boolean" || typeof raw === "object") return null;
  const n = Number(raw);
  return Number.isFinite(n) && n > 0 ? Math.round(n) : null;
}

/** 仅从 last（或显式平铺 context_tokens/contextTokens）提取单步上下文 token 数，绝不回退累计 total */
export function extractLastContextTokens(tokenUsage) {
  if (!isPlainObj(tokenUsage)) return null;
  const last = isPlainObj(tokenUsage.last) ? tokenUsage.last : null;
  if (last) {
    const fromLastTotal = extractPositiveTokens(last.totalTokens ?? last.total_tokens);
    if (fromLastTotal !== null) return fromLastTotal;
    const li = Number(last.inputTokens ?? last.input_tokens);
    const lo = Number(last.outputTokens ?? last.output_tokens);
    const sum = (Number.isFinite(li) && li > 0 ? li : 0) + (Number.isFinite(lo) && lo > 0 ? lo : 0);
    return sum > 0 ? Math.round(sum) : null;
  }
  if (isPlainObj(tokenUsage.total)) return null;
  return extractPositiveTokens(tokenUsage.context_tokens ?? tokenUsage.contextTokens);
}

/** 通用 tokenUsage 提取（存在 last 时绝不回退累计 total；兼容无 last 的历史 payload 与既有单测契约） */
export function extractUsageTokens(tokenUsage) {
  if (!isPlainObj(tokenUsage)) return null;
  const last = isPlainObj(tokenUsage.last) ? tokenUsage.last : null;
  if (last) return extractLastContextTokens(tokenUsage);

  const total = isPlainObj(tokenUsage.total) ? tokenUsage.total : null;
  if (total) {
    const fromTotal = extractPositiveTokens(total.totalTokens ?? total.total_tokens);
    if (fromTotal !== null) return fromTotal;
    const ti = Number(total.inputTokens ?? total.input_tokens);
    const to = Number(total.outputTokens ?? total.output_tokens);
    const sum = (Number.isFinite(ti) && ti > 0 ? ti : 0) + (Number.isFinite(to) && to > 0 ? to : 0);
    return sum > 0 ? Math.round(sum) : null;
  }

  const flat = extractPositiveTokens(
    tokenUsage.context_tokens ?? tokenUsage.contextTokens ?? tokenUsage.totalTokens ?? tokenUsage.total_tokens,
  );
  if (flat !== null) return flat;

  const fi = Number(tokenUsage.inputTokens ?? tokenUsage.input_tokens);
  const fo = Number(tokenUsage.outputTokens ?? tokenUsage.output_tokens);
  const flatSum = (Number.isFinite(fi) && fi > 0 ? fi : 0) + (Number.isFinite(fo) && fo > 0 ? fo : 0);
  return flatSum > 0 ? Math.round(flatSum) : null;
}

/**
 * 严格判定上游 Codex recompute_token_usage 零分项重算快照：
 *   - 必须存在对象 last 且 last.totalTokens > 0
 *   - inputTokens 与 outputTokens 必须显式存在且为数字 0（拒绝缺失、null、字符串 "0"、布尔值）
 *   - 可选分项 cachedInputTokens / reasoningOutputTokens / cacheWriteInputTokens 若存在也必须为数字 0
 */
export function isRecomputeEstimatedUsage(tokenUsage) {
  if (!isPlainObj(tokenUsage)) return null;
  const last = isPlainObj(tokenUsage.last) ? tokenUsage.last : null;
  if (!last) return null;
  const total = extractPositiveTokens(last.totalTokens ?? last.total_tokens);
  if (total === null) return null;

  const hasIn = Object.hasOwn(last, "inputTokens") || Object.hasOwn(last, "input_tokens");
  const hasOut = Object.hasOwn(last, "outputTokens") || Object.hasOwn(last, "output_tokens");
  if (!hasIn || !hasOut) return null;
  const inVal = Object.hasOwn(last, "inputTokens") ? last.inputTokens : last.input_tokens;
  const outVal = Object.hasOwn(last, "outputTokens") ? last.outputTokens : last.output_tokens;
  if (typeof inVal !== "number" || inVal !== 0 || typeof outVal !== "number" || outVal !== 0) return null;

  for (const [camel, snake] of [
    ["cachedInputTokens", "cached_input_tokens"],
    ["reasoningOutputTokens", "reasoning_output_tokens"],
    ["cacheWriteInputTokens", "cache_write_input_tokens"],
  ]) {
    if (Object.hasOwn(last, camel) && last[camel] !== undefined) {
      if (typeof last[camel] !== "number" || last[camel] !== 0) return null;
    }
    if (Object.hasOwn(last, snake) && last[snake] !== undefined) {
      if (typeof last[snake] !== "number" || last[snake] !== 0) return null;
    }
  }
  return { estimated: true, tokens: total };
}

/** 从压缩事件/响应对象提取直接 postTokens、estimated 与摘要 */
export function extractCompactPayload(obj) {
  if (!isPlainObj(obj)) return { post: null, estimated: false, summary: "" };
  const directPost = extractPositiveTokens(
    obj.postTokens ?? obj.post_tokens ?? obj.post ?? obj.contextTokens ?? obj.context_tokens,
  );
  const rawUsage = obj.tokenUsage ?? obj.token_usage ?? obj.usage;
  const recompute = isRecomputeEstimatedUsage(rawUsage);
  const fallbackUsage = isPlainObj(rawUsage) && !isPlainObj(rawUsage.total)
    ? extractUsageTokens(rawUsage)
    : extractLastContextTokens(rawUsage);
  const post = directPost !== null ? directPost : (recompute ? recompute.tokens : fallbackUsage);
  const estimated = post !== null && Boolean(
    obj.estimated === true || obj.approx === true || obj.usageSource === "estimated" || (directPost === null && recompute),
  );
  const summary = typeof obj.summary === "string" && obj.summary.trim()
    ? obj.summary.trim()
    : (typeof obj.text === "string" && obj.text.trim() ? obj.text.trim() : "");
  return { post, estimated, summary };
}

function snapshotLastFingerprint(tokenUsage) {
  if (!isPlainObj(tokenUsage)) return "";
  const last = isPlainObj(tokenUsage.last) ? tokenUsage.last : null;
  if (!last) return "";
  const norm = (a, b) => {
    const raw = Object.hasOwn(last, a) ? last[a] : last[b];
    if (raw === null || raw === undefined || raw === "" || typeof raw === "boolean" || typeof raw === "object") return "";
    const n = Number(raw);
    return Number.isFinite(n) ? String(Math.round(n)) : "";
  };
  return [
    norm("totalTokens", "total_tokens"),
    norm("inputTokens", "input_tokens"),
    norm("outputTokens", "output_tokens"),
    norm("cachedInputTokens", "cached_input_tokens"),
    norm("reasoningOutputTokens", "reasoning_output_tokens"),
    norm("cacheWriteInputTokens", "cache_write_input_tokens"),
  ].join("|");
}

function readTotalSnap(tokenUsage) {
  const tot = isPlainObj(tokenUsage?.total) ? tokenUsage.total : null;
  if (!tot) return null;
  const val = (a, b) => {
    const raw = Object.hasOwn(tot, a) ? tot[a] : tot[b];
    if (raw === null || raw === undefined || raw === "" || typeof raw === "boolean" || typeof raw === "object") return null;
    const n = Number(raw);
    return Number.isFinite(n) && n >= 0 ? Math.round(n) : null;
  };
  const totalTokens = val("totalTokens", "total_tokens");
  const inputTokens = val("inputTokens", "input_tokens");
  const outputTokens = val("outputTokens", "output_tokens");
  if (totalTokens === null && inputTokens === null && outputTokens === null) return null;
  return { totalTokens, inputTokens, outputTokens };
}

function isTotalStrictlyAdvancing(cur, prev) {
  if (!cur || !prev) return false;
  if (cur.totalTokens !== null && prev.totalTokens !== null && cur.totalTokens > prev.totalTokens) return true;
  if (cur.inputTokens !== null && prev.inputTokens !== null && cur.inputTokens > prev.inputTokens) return true;
  if (cur.outputTokens !== null && prev.outputTokens !== null && cur.outputTokens > prev.outputTokens) return true;
  return false;
}

/**
 * 压缩上下文用量分类状态机：
 *   - 仅在 item/started(contextCompaction) 之后且恰好只有 1 个活跃压缩条目、无并发歧义时暂存零分项重算候选
 *   - 仅当匹配 item/completed(contextCompaction) 或 thread/compacted 收敛时提交候选（对重复完成严格幂等）
 *   - 显式后置 actual thread/tokenUsage/updated 优先覆盖候选，且一旦进入 actual 不被迟到 recompute 降级
 *   - 记录压缩前快照指纹，拒绝同周期内未推进的压缩前旧快照重放
 *   - 失败、取消、跨轮切换时由调用方 reset() 清空候选，绝不回退 prePhaseTokens 或累计 total
 */
export function createCompactUsageTracker({ threadId = "" } = {}) {
  let boundThreadId = String(threadId || "").trim();
  let activeTurnId = "";
  let evidenceTurnId = "";
  const activeItemIds = new Set();
  const startedItemIds = new Set();
  const completedItemIds = new Set();
  const preLastFingerprints = new Set();
  const preLastValues = new Set();
  let preTotalSnap = null;
  let sawCompactEvidence = false;
  let sawCompacted = false;
  let everCompacted = false;
  let committedCompacted = false;
  let ambiguous = false;
  let preCandidate = null;
  let prePhaseTokens = null;
  let postTokens = null;
  let estimated = false;
  let usageSource = "unknown";
  let summary = "";

  const clearCycle = () => {
    activeItemIds.clear();
    startedItemIds.clear();
    sawCompacted = false;
    committedCompacted = false;
    ambiguous = false;
    preCandidate = null;
    postTokens = null;
    estimated = false;
    usageSource = "unknown";
  };

  const reset = () => {
    activeTurnId = "";
    evidenceTurnId = "";
    completedItemIds.clear();
    preLastFingerprints.clear();
    preLastValues.clear();
    preTotalSnap = null;
    sawCompactEvidence = false;
    everCompacted = false;
    prePhaseTokens = null;
    summary = "";
    clearCycle();
  };

  const setThreadId = (tid) => {
    const next = String(tid || "").trim();
    if (next) boundThreadId = next;
  };

  const threadMatches = (tid) => {
    const t = String(tid || "").trim();
    return !boundThreadId || !t || t === boundThreadId;
  };

  const turnMatches = (turnId) => {
    const tid = String(turnId || "").trim();
    const boundTurn = activeTurnId || evidenceTurnId;
    return !boundTurn || !tid || tid === boundTurn;
  };

  const recordPreSnapshot = (tokenUsage, lastCtx) => {
    const fp = snapshotLastFingerprint(tokenUsage);
    if (fp) preLastFingerprints.add(fp);
    if (lastCtx !== null) {
      prePhaseTokens = lastCtx;
      preLastValues.add(lastCtx);
    }
    const tot = readTotalSnap(tokenUsage);
    if (tot) {
      preTotalSnap = {
        totalTokens: Math.max(preTotalSnap?.totalTokens ?? 0, tot.totalTokens ?? 0),
        inputTokens: Math.max(preTotalSnap?.inputTokens ?? 0, tot.inputTokens ?? 0),
        outputTokens: Math.max(preTotalSnap?.outputTokens ?? 0, tot.outputTokens ?? 0),
      };
    }
  };

  const isPreCompactReplay = (tokenUsage, lastCtx) => {
    const fp = snapshotLastFingerprint(tokenUsage);
    const tot = readTotalSnap(tokenUsage);
    const totalAdvancing = isTotalStrictlyAdvancing(tot, preTotalSnap);
    if (totalAdvancing) return false;
    if (fp && preLastFingerprints.has(fp)) return true;
    if (tot && preTotalSnap && lastCtx !== null && (lastCtx === prePhaseTokens || preLastValues.has(lastCtx))) {
      return true;
    }
    return false;
  };

  const onTurnStarted = (turnId, { allowTurnSwitch = false } = {}) => {
    const tid = String(turnId || "").trim();
    if (activeTurnId && tid && tid !== activeTurnId) {
      if (!allowTurnSwitch) return false;
      reset();
      activeTurnId = tid;
      return true;
    }
    if (!activeTurnId && tid) {
      if (evidenceTurnId && evidenceTurnId !== tid) {
        reset();
      }
      activeTurnId = tid;
    }
    return true;
  };

  const onItemStarted = (item, turnId = "", threadIdArg = "") => {
    if (!isPlainObj(item) || item.type !== "contextCompaction") return { accepted: false, kind: "ignored" };
    if (!threadMatches(threadIdArg)) return { accepted: false, kind: "wrong_thread" };
    if (!turnMatches(turnId)) return { accepted: false, kind: "wrong_turn" };
    const tid = String(turnId || "").trim();
    if (tid) evidenceTurnId = tid;
    const id = item.id ? String(item.id) : "__anon__";
    if (id !== "__anon__" && (activeItemIds.has(id) || completedItemIds.has(id))) {
      return { accepted: false, duplicate: true, kind: "noop_duplicate", id, activeCount: activeItemIds.size, ambiguous };
    }
    if (activeItemIds.size === 0) {
      // 新一轮压缩波次开始：清空上一轮提交结果与歧义标记，确保二次压缩未知时不复用旧估算
      clearCycle();
    }
    activeItemIds.add(id);
    startedItemIds.add(id);
    if (activeItemIds.size > 1) {
      ambiguous = true;
      preCandidate = null;
    }
    sawCompactEvidence = true;
    return { accepted: true, id, activeCount: activeItemIds.size, ambiguous };
  };

  const onTokenUsage = (tokenUsage, turnId = "", threadIdArg = "") => {
    if (!threadMatches(threadIdArg)) return { kind: "wrong_thread", isRecompute: false, tokens: null };
    if (!turnMatches(turnId)) return { kind: "wrong_turn", isRecompute: false, tokens: null };
    const recompute = isRecomputeEstimatedUsage(tokenUsage);
    const lastCtx = extractLastContextTokens(tokenUsage);

    if (sawCompacted && activeItemIds.size === 0) {
      if (recompute) {
        if (usageSource === "actual") {
          return { kind: "ignored", reason: "actual_wins", tokens: null, estimated: false, usageSource, isRecompute: true };
        }
        postTokens = recompute.tokens;
        estimated = true;
        usageSource = "estimated";
        return { kind: "post", tokens: recompute.tokens, estimated: true, usageSource: "estimated", isRecompute: true };
      }
      if (lastCtx !== null) {
        if (isPreCompactReplay(tokenUsage, lastCtx)) {
          return { kind: "replay_ignored", tokens: null, estimated: false, usageSource, isRecompute: false };
        }
        postTokens = lastCtx;
        estimated = false;
        usageSource = "actual";
        return { kind: "post", tokens: lastCtx, estimated: false, usageSource: "actual", isRecompute: false };
      }
      return { kind: "ignored", tokens: null, estimated: false, usageSource, isRecompute: false };
    }

    if (activeItemIds.size === 1 && !ambiguous) {
      if (recompute) {
        const onlyId = activeItemIds.values().next().value;
        preCandidate = { tokens: recompute.tokens, itemId: onlyId };
        return { kind: "candidate", tokens: recompute.tokens, estimated: true, isRecompute: true };
      }
      if (lastCtx !== null) recordPreSnapshot(tokenUsage, lastCtx);
      return { kind: "pre_phase", tokens: lastCtx, isRecompute: false };
    }

    if (activeItemIds.size > 1 || ambiguous) {
      preCandidate = null;
      if (!recompute && lastCtx !== null) recordPreSnapshot(tokenUsage, lastCtx);
      return { kind: "ambiguous", tokens: lastCtx, isRecompute: Boolean(recompute) };
    }

    if (recompute) {
      // item/started 之前重放的零分项快照绝不缓存为候选
      return { kind: "stale_recompute", tokens: recompute.tokens, isRecompute: true };
    }
    if (lastCtx !== null) recordPreSnapshot(tokenUsage, lastCtx);
    return { kind: "normal", tokens: lastCtx, isRecompute: false };
  };

  const onItemCompleted = (item, turnId = "", threadIdArg = "") => {
    if (!isPlainObj(item) || item.type !== "contextCompaction") return { accepted: false, completed: false, kind: "ignored" };
    if (!threadMatches(threadIdArg)) return { accepted: false, completed: false, kind: "wrong_thread" };
    if (!turnMatches(turnId)) return { accepted: false, completed: false, kind: "wrong_turn" };
    const id = item.id ? String(item.id) : "";
    const itemKey = id || "__anon__";
    if (id && completedItemIds.has(id)) {
      return {
        accepted: false, completed: false, duplicate: true, kind: "noop_duplicate",
        post: postTokens, estimated, usageSource, summary, prePhaseTokens,
      };
    }
    if (startedItemIds.size > 0 && id && !startedItemIds.has(id)) return { accepted: false, completed: false, kind: "unknown_item" };
    if (committedCompacted && activeItemIds.size === 0) {
      return {
        accepted: false, completed: false, duplicate: true, kind: "noop_duplicate",
        post: postTokens, estimated, usageSource, summary, prePhaseTokens,
      };
    }
    activeItemIds.delete(itemKey);
    if (id) completedItemIds.add(id);
    const tid = String(turnId || "").trim();
    if (tid) evidenceTurnId = tid;
    sawCompactEvidence = true;

    const parsed = extractCompactPayload(item);
    if (parsed.summary) summary = parsed.summary;

    if (activeItemIds.size > 0) {
      return { accepted: true, completed: false, pending: activeItemIds.size };
    }

    sawCompacted = true;
    everCompacted = true;
    committedCompacted = true;
    if (parsed.post !== null) {
      postTokens = parsed.post;
      estimated = parsed.estimated;
      usageSource = parsed.estimated ? "estimated" : "actual";
    } else if (!ambiguous && preCandidate && (!id || preCandidate.itemId === id || preCandidate.itemId === "__anon__")) {
      postTokens = preCandidate.tokens;
      estimated = true;
      usageSource = "estimated";
    } else {
      postTokens = null;
      estimated = false;
      usageSource = "unknown";
    }
    preCandidate = null;
    return {
      accepted: true, completed: true, duplicate: false,
      post: postTokens, estimated, usageSource, summary, prePhaseTokens,
    };
  };

  const onThreadCompacted = (params = {}, turnId = "", threadIdArg = "") => {
    if (!threadMatches(threadIdArg)) return { accepted: false, completed: false, kind: "wrong_thread" };
    if (!turnMatches(turnId)) return { accepted: false, completed: false, kind: "wrong_turn" };
    const tid = String(turnId || "").trim();
    if (tid) evidenceTurnId = tid;
    sawCompactEvidence = true;
    const parsed = extractCompactPayload(params);
    if (parsed.summary) summary = parsed.summary;

    if (committedCompacted && activeItemIds.size === 0) {
      let postUpdated = false;
      if (parsed.post !== null && (usageSource !== "actual" || !parsed.estimated)) {
        if (postTokens !== parsed.post || estimated !== parsed.estimated) {
          postTokens = parsed.post;
          estimated = parsed.estimated;
          usageSource = parsed.estimated ? "estimated" : "actual";
          postUpdated = true;
        }
      }
      return {
        accepted: true, completed: true, duplicate: true,
        kind: postUpdated ? "post_updated" : "noop_duplicate",
        postUpdated,
        post: postTokens, estimated, usageSource, summary, prePhaseTokens,
      };
    }

    sawCompacted = true;
    everCompacted = true;
    committedCompacted = true;
    if (parsed.post !== null) {
      postTokens = parsed.post;
      estimated = parsed.estimated;
      usageSource = parsed.estimated ? "estimated" : "actual";
    } else if (!ambiguous && activeItemIds.size === 1 && preCandidate) {
      postTokens = preCandidate.tokens;
      estimated = true;
      usageSource = "estimated";
    } else if (postTokens === null) {
      estimated = false;
      usageSource = "unknown";
    }
    activeItemIds.clear();
    preCandidate = null;
    return {
      accepted: true, completed: true, duplicate: false, postUpdated: false,
      post: postTokens, estimated, usageSource, summary, prePhaseTokens,
    };
  };

  const getSnapshot = () => ({
    boundThreadId,
    activeTurnId,
    evidenceTurnId,
    sawCompactEvidence,
    sawCompacted,
    everCompacted,
    committedCompacted,
    activeCount: activeItemIds.size,
    post: postTokens,
    estimated,
    usageSource,
    summary,
    prePhaseTokens,
  });

  return {
    reset,
    setThreadId,
    threadMatches,
    turnMatches,
    onTurnStarted,
    onItemStarted,
    onTokenUsage,
    onItemCompleted,
    onThreadCompacted,
    getSnapshot,
  };
}

/** 将 codex-turn 事后绑定的 threadId / turnId 同步进事件状态里的 compactTracker */
export function syncCompactTrackerContext(state) {
  const tr = state?.compactTracker;
  if (!tr) return;
  if (state.threadId) tr.setThreadId?.(state.threadId);
  const snap = tr.getSnapshot?.();
  if (state.turnId && snap && !snap.activeTurnId) {
    tr.onTurnStarted?.(state.turnId, { allowTurnSwitch: false });
  }
}

/** 在事件状态与总线事件中提交压缩完成态（供 codex-events.mjs 复用） */
export function applyCompactedOutcomeToState(state, emit, id, res) {
  state.sawCompacted = true;
  state.postCompactActualUsageSeen = false;
  const curCtx = Number(state.usage?.context_tokens);
  const pre = res.prePhaseTokens || (Number.isFinite(curCtx) && curCtx > 0 ? Math.round(curCtx) : 0);
  state.lastCompaction = {
    id, pre, post: res.post, estimated: Boolean(res.estimated),
    usageSource: res.usageSource || "unknown", summary: res.summary || "",
  };
  const nextUsage = state.usage ? { ...state.usage } : {};
  if (res.post !== null) {
    nextUsage.context_tokens = res.post;
    if (res.estimated) nextUsage.context_estimated = true;
    else delete nextUsage.context_estimated;
    delete nextUsage.context_unknown;
  } else {
    delete nextUsage.context_tokens;
    delete nextUsage.context_estimated;
    nextUsage.context_unknown = true;
  }
  state.usage = nextUsage;
  emit({
    type: "compact", id, status: "completed",
    ...(pre > 0 ? { pre } : {}),
    ...(res.post !== null ? { post: res.post, ...(res.estimated ? { estimated: true } : {}) } : {}),
  });
}

/** 重复/兼容 thread/compacted 带来更精确的 postTokens 时同步刷新内存态与实时用量事件 */
export function syncCompactedPostUpdateToState(state, emit, res, ctxWin = 0) {
  if (!state || !res || res.post === null) return;
  if (state.lastCompaction) {
    Object.assign(state.lastCompaction, {
      post: res.post,
      estimated: Boolean(res.estimated),
      usageSource: res.usageSource || (res.estimated ? "estimated" : "actual"),
    });
  }
  const nextU = {
    ...(state.usage || {}),
    context_tokens: res.post,
    ...(res.estimated ? { context_estimated: true } : {}),
    ...(ctxWin > 0 ? { context_window: ctxWin } : {}),
  };
  if (!res.estimated) delete nextU.context_estimated;
  delete nextU.context_unknown;
  state.usage = nextU;
  emit({
    type: "usage",
    contextTokens: res.post,
    outputTokens: Number(nextU.output_tokens) || 0,
    ...(res.estimated ? { estimated: true } : {}),
    ...(ctxWin > 0 ? { contextWindow: ctxWin } : {}),
  });
}
