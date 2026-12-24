// ─────────────────────────────────────────────────────────────────────
//  queue-plan.mjs —— 队列运行标记与中断回执的纯写序决策与回滚判定
//  说明：纯函数叶模块（零 IO、零模块级状态），供 queue.mjs 执行同步落盘计划与故障点对账。
//  与 formal/QueueReconcile.lean 语义对照：
//   - lean-legacy-mark-first  (L595-624, CE-5)：先写 RUN_MARK 再写 INTR_FILE，失败回滚内存致双文件分裂；
//   - lean-fixed-mark-fallback (L1957-2017, Fixed5)：保持 MARK 在前但接受 MARK 兜底，仅对空 runs/queue 证明；
//   - current-dual-order（现行生产语义）：
//       1) 非空列表：先原子写 INTR_FILE，再按需同步 RUN_MARK；INTR 失败不动 MARK，MARK 失败置 saved=null 待续写；
//       2) 空列表：先按需更新 RUN_MARK，再删 INTR_FILE；防止两步间崩溃复活已忽略卡片；
//       3) clearInterrupted：persist 失败即回滚内存并返回 false；
//       4) HTTP /api/interrupted/dismiss：双权威（INTR 或 RUN_MARK 兜底）任一成功即 200 ACK，双败才回滚并 500。
// ─────────────────────────────────────────────────────────────────────

export const QUEUE_PERSIST_MODELS = Object.freeze({
  LEGACY_MARK_FIRST: "lean-legacy-mark-first",
  FIXED_MARK_FALLBACK: "lean-fixed-mark-fallback",
  CURRENT_DUAL_ORDER: "current-dual-order",
});

/** 规划 writeRunMark 的单文件操作（删除或原子重写）与标记快照指针 */
export function planRunMarkWrite({ hasRuns, hasQueue, interrupted = null, hasHandoffs = false }) {
  if (!hasRuns && !hasQueue && !interrupted && !hasHandoffs) {
    return { op: "remove", nextMarked: null };
  }
  return { op: "write", nextMarked: interrupted };
}

/** 规划 saveRunMark 的活跃标志、是否需先落盘中断回执及传给 writeRunMark 的兜底快照 */
export function planSaveRunMark({
  hasRuns,
  hasActiveQueue,
  hasActiveAcpWork,
  interrupted,
  savedInterrupted,
}) {
  const runFlagOn = !!(hasRuns || hasActiveQueue || hasActiveAcpWork);
  const needPersistInterrupted = interrupted !== savedInterrupted;
  return {
    runFlagOn,
    needPersistInterrupted,
    resolveMarkInterrupted(persistOk) {
      return needPersistInterrupted && !persistOk ? interrupted : null;
    },
  };
}

/**
 * 规划 persistInterrupted() 的显式写序与按故障点回滚/状态判定（现行双写序语义）。
 * - 非空列表：[write intr] (+ 可选 [write mark])
 * - 空列表：  (可选 [write mark]) + [remove intr]
 */
export function planPersistInterrupted({ next, prevSaved, markedInterrupted }) {
  const list = Array.isArray(next) ? next : [];
  const isEmpty = list.length === 0;
  const needMark = !!(markedInterrupted && markedInterrupted !== list);
  const writes = isEmpty
    ? [
        ...(needMark ? [{ target: "mark", op: "write" }] : []),
        { target: "intr", op: "remove" },
      ]
    : [
        { target: "intr", op: "write" },
        ...(needMark ? [{ target: "mark", op: "write" }] : []),
      ];

  return {
    model: QUEUE_PERSIST_MODELS.CURRENT_DUAL_ORDER,
    mode: isEmpty ? "clear" : "non_empty",
    needMark,
    writes,
    resolveOutcome({ intrOk = true, markOk = true } = {}) {
      if (!isEmpty) {
        if (!intrOk) {
          return {
            ok: false,
            failedAt: "intr",
            warn: true,
            nextSaved: prevSaved,
            intrAttempted: true,
            markAttempted: false,
          };
        }
        if (needMark && !markOk) {
          return {
            ok: false,
            failedAt: "mark",
            warn: false,
            nextSaved: null,
            intrAttempted: true,
            markAttempted: true,
          };
        }
        return {
          ok: true,
          failedAt: null,
          warn: false,
          nextSaved: list,
          intrAttempted: true,
          markAttempted: needMark,
        };
      }
      if (needMark && !markOk) {
        return {
          ok: false,
          failedAt: "mark",
          warn: false,
          nextSaved: prevSaved,
          intrAttempted: false,
          markAttempted: true,
        };
      }
      if (!intrOk) {
        return {
          ok: false,
          failedAt: "intr",
          warn: true,
          nextSaved: prevSaved,
          intrAttempted: true,
          markAttempted: needMark,
        };
      }
      return {
        ok: true,
        failedAt: null,
        warn: false,
        nextSaved: list,
        intrAttempted: true,
        markAttempted: needMark,
      };
    },
  };
}

/** 规划 clearInterrupted(sid) 的过滤与回滚判定（空 sid 不清未建会话记录） */
export function planClearInterrupted({ prev, sid }) {
  const list = Array.isArray(prev) ? prev : [];
  if (!sid) return { changed: false, next: list };
  const next = list.filter((e) => e.sessionId !== sid);
  return { changed: next.length !== list.length, next };
}

export function resolveClearInterruptedOutcome({ prev, next, persistOk }) {
  if (persistOk) return { ok: true, rollback: false, next };
  return { ok: false, rollback: true, next: prev };
}

/** 规划 HTTP POST /api/interrupted/dismiss 的候选列表与双权威 ACK/回滚判定 */
export function planDismissInterrupted({ prev, id }) {
  const list = Array.isArray(prev) ? prev : [];
  const next = typeof id === "string" ? list.filter((e) => e.id !== id) : [];
  return { next, clearAll: typeof id !== "string" };
}

export function resolveDismissOutcome({ prev, next, saved, published }) {
  if (saved || published) {
    return {
      ok: true,
      status: 200,
      rollback: false,
      republish: false,
      next,
      authority: saved && published ? "both" : saved ? "intr" : "mark_fallback",
    };
  }
  return {
    ok: false,
    status: 500,
    error: "write_failed",
    rollback: true,
    republish: true,
    next: prev,
    authority: "none",
  };
}

/** 规划定时任务持久化交接（先落盘队列标记，再销调度收据；任一步失败即撤回队列项并重写标记） */
export function resolveEnqueueHandoffOutcome({ markOk, handoffOk }) {
  if (markOk && handoffOk) {
    return {
      ok: true,
      failedAt: null,
      rollback: false,
      publishState: true,
      pump: true,
    };
  }
  return {
    ok: false,
    failedAt: !markOk ? "mark" : "handoff",
    rollback: true,
    publishState: false,
    pump: false,
  };
}

/** 规划普通入队在 requireDurable 下的落盘判定（写盘失败必须撤回待发项并拒绝 200 ACK） */
export function resolveEnqueueDurableOutcome({ saved, requireDurable }) {
  if (!saved && requireDurable) {
    return { ok: false, rollback: true, pump: false };
  }
  return { ok: true, rollback: false, pump: true };
}

export const INTR_MAX = 20;
export const RUN_MARK_TEXT_KEEP = 64 << 10;

/** 规范化中断记录列表（兼容历史单对象格式，最多保留尾部 INTR_MAX 条） */
export function normalizeInterruptedList(v, max = INTR_MAX) {
  return (Array.isArray(v) ? v : v ? [v] : []).filter((e) => e && typeof e === "object" && e.id).slice(-max);
}

/** 投影单条运行中轮次到 ccapp-run-mark.json 结构 */
export function projectRunMarkRun(r, textKeep = RUN_MARK_TEXT_KEEP) {
  return {
    id: r.id,
    sessionId: r.sessionId,
    ...(r.cwd ? { cwd: r.cwd } : {}),
    text: typeof r.text === "string" ? r.text.slice(0, textKeep) : "",
    ...(typeof r.text === "string" && r.text.length > textKeep ? { textCut: true } : {}),
    startedAt: r.startedAt,
    ...(r.req && Object.keys(r.req).length ? { req: r.req } : {}),
    ...(r.sched ? { sched: r.sched } : {}),
    ...(r.sideTools?.size ? { sideTools: [...r.sideTools.values()].slice(-20) } : {}),
    ...(r.preSpawn ? { unstarted: true } : {}),
    ...(r.sealBase?.hash && r.sealBase.sid === r.sessionId ? { sealBase: { size: r.sealBase.size, hash: r.sealBase.hash } } : {}),
    ...(r.idle && !r.bgTasks ? { done: true } : {}),
  };
}

/** 构造 ccapp-run-mark.json 的持久化载荷（纯函数，含排队项会话号与车道规范化） */
export function buildRunMarkPayload({ appId = "", stopping = false, interrupted = null, recoveryHandoffs = [], liveRuns = [], runs = null, queue = [], resolveSid, textKeep = RUN_MARK_TEXT_KEEP }) {
  const projectedRuns = Array.isArray(runs) ? runs : liveRuns.map((r) => projectRunMarkRun(r, textKeep));
  const pendingItems = liveRuns.flatMap((r) => [
    ...(r.pendingInject || []).map((it) => ({ ...it, injected: false })),
    ...(r.slashFlight || []).map((it) => ({ ...it, injected: false, held: true })),
  ]);
  const fullQueue = [...pendingItems, ...queue].map((q) => {
    const sid = resolveSid ? resolveSid(q) : q.sessionId;
    return sid ? { ...q, sessionId: sid, lane: "s:" + sid } : q;
  });
  return {
    ...(appId ? { app: appId } : {}),
    ...(stopping ? { stop: true } : {}),
    ...(interrupted ? { interrupted } : {}),
    ...(recoveryHandoffs.length ? { schedHandoffs: recoveryHandoffs } : {}),
    runs: projectedRuns,
    queue: fullQueue,
  };
}

/** 规划启动恢复 recoverRunMark() 的中断记录解析、原因归类、合并与标记提交边界 */
export function planRecoverInterrupted({ rawMark, appId = "", now = Date.now(), currentInterrupted = [] }) {
  const runs = (Array.isArray(rawMark.runs) ? rawMark.runs : rawMark.run ? [rawMark.run] : [])
    .filter((r) => r && r.id)
    .sort((a, b) => (a.startedAt || 0) - (b.startedAt || 0));
  const queued = (Array.isArray(rawMark.queue) ? rawMark.queue : []).filter((q) => q && q.id && typeof q.message === "string");
  const cause = rawMark.app && appId && rawMark.app !== appId ? "update" : rawMark.stop ? "stop" : null;
  const fresh = runs.filter((r) => !r.done).map((r) => {
    const e = { ...r, at: now, ...(cause ? { cause } : {}), ...(r.unstarted && !r.why ? { why: "unstarted" } : {}) };
    const side = Array.isArray(r.sideTools) ? r.sideTools.filter((x) => typeof x === "string").slice(-20).map((s) => s.slice(0, 200)) : [];
    if (side.length) e.sideTools = side; else delete e.sideTools;
    return e;
  });
  const hasSnapshot = Array.isArray(rawMark.interrupted);
  const shouldCommit = fresh.length > 0 || hasSnapshot;
  let merged = null;
  if (shouldCommit) {
    const base = hasSnapshot ? normalizeInterruptedList(rawMark.interrupted) : (Array.isArray(currentInterrupted) ? currentInterrupted : []);
    const sids = new Set(fresh.map((r) => r.sessionId).filter(Boolean));
    const ids = new Set(fresh.map((r) => r.id));
    merged = normalizeInterruptedList([
      ...base.filter((e) => !ids.has(e.id) && !(e.sessionId && sids.has(e.sessionId))),
      ...fresh,
    ]);
  }
  const handoffs = Array.isArray(rawMark.schedHandoffs)
    ? rawMark.schedHandoffs.filter((s) => s && typeof s.taskId === "string" && Number.isFinite(s.scheduledAt))
    : [];
  return { runs, queued, fresh, hasSnapshot, shouldCommit, merged, handoffs };
}
