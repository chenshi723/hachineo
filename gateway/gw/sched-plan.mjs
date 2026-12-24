// ─────────────────────────────────────────────────────────────────────
//  sched-plan.mjs —— 定时任务状态规整、落盘写序、回滚判定与系统闹钟计算的纯决策模块
//  说明：纯函数叶模块（零 IO、零模块级 DB），供 sched.mjs 在写盘前构造候选变更，
//        写盘成功后再按结果撤定时器、换代或推送闹钟，失败时原样回滚。
// ─────────────────────────────────────────────────────────────────────

const isPlainObj = (v) => !!v && typeof v === "object" && !Array.isArray(v);

export const schedDefault = () => ({
  tasks: [], dailyBudget: 0, missed: [], pending: [], sids: [], lastTick: 0,
  allowLogin: false, spent: {}, monthly: {}, monthlySeeded: false, retries: [],
});

/** ccapp-sched.json 加载形状规整（坏形状返 undefined 触发留底） */
export function schedShape(j) {
  if (!isPlainObj(j)) return undefined;
  if (j.tasks !== undefined && !Array.isArray(j.tasks)) return undefined;
  const d = { ...schedDefault(), ...j };
  d.tasks = (Array.isArray(j.tasks) ? j.tasks : [])
    .filter((t) => isPlainObj(t) && typeof t.id === "string" && (t.freq === undefined || isPlainObj(t.freq)))
    .map((t) => {
      if (t.freq && t.freq.kind === "weekly") {
        const days = Array.isArray(t.freq.days)
          ? [...new Set(t.freq.days.map(Number).filter((x) => Number.isInteger(x) && x >= 1 && x <= 7))].sort((a, b) => a - b)
          : [];
        return { ...t, freq: { ...t.freq, days: days.length ? days : [1] } };
      }
      return t;
    });
  d.missed = Array.isArray(j.missed) ? j.missed.filter((m) => isPlainObj(m) && typeof m.taskId === "string") : [];
  const pendingIds = new Set();
  d.pending = (Array.isArray(j.pending) ? j.pending : []).filter((o) => {
    if (!isPlainObj(o) || typeof o.taskId !== "string" || !Number.isFinite(o.at) || o.at <= 0 || pendingIds.has(o.taskId)) return false;
    pendingIds.add(o.taskId); return true;
  });
  d.sids = Array.isArray(j.sids) ? j.sids.filter((x) => typeof x === "string") : [];
  d.spent = isPlainObj(j.spent) ? j.spent : {};
  d.monthly = isPlainObj(j.monthly) ? j.monthly : {};
  d.dailyBudget = Number.isFinite(+j.dailyBudget) ? Math.max(0, +j.dailyBudget) : 0;
  const retryIds = new Set();
  d.retries = (Array.isArray(j.retries) ? j.retries : []).filter((r) => {
    if (!isPlainObj(r) || typeof r.taskId !== "string" || typeof r.at !== "number" || !Number.isFinite(r.at) || r.at <= 0 || retryIds.has(r.taskId)) return false;
    retryIds.add(r.taskId); return true;
  });
  d.lastTick = Number.isFinite(+j.lastTick) ? +j.lastTick : 0;
  d.allowLogin = !!j.allowLogin;
  d.monthlySeeded = !!j.monthlySeeded;
  return d;
}

/** 计算下一次系统闹钟唤醒时刻（毫秒；0 表示无计划）。同时纳入启用任务的 nextAt 与持久化重试 DB.retries（Lean Sched-CE6） */
export function computeNextAlarmAt({ tasks, retries, hasTaskById, taskById }) {
  let at = 0;
  for (const t of tasks || []) {
    if (t && t.on && t.nextAt && (!at || t.nextAt < at)) at = t.nextAt;
  }
  for (const r of retries || []) {
    const rat = Number(r && r.at);
    if (!r || !Number.isFinite(rat) || rat <= 0) continue;
    let valid = false;
    if (typeof taskById === "function") {
      const task = taskById(r.taskId);
      valid = !!(task && (task.on || r.allowAutoOff));
    } else if (typeof hasTaskById === "function") {
      valid = !!hasTaskById(r.taskId);
    }
    if (valid && (!at || rat < at)) at = rat;
  }
  return at;
}

/** 规划 DELETE /api/sched/:id：单次原子提交 tasks/missed/pending/retries，成功才撤内存重试定时器并推进闹钟 */
export function planSchedDelete({ taskId, isRunning, tasks, missed, pending, retries }) {
  if (isRunning) {
    return {
      allowed: false,
      status: 409,
      writes: [],
      next: null,
      resolveOutcome: () => ({ ok: false, status: 409, rollback: false, cancelPending: false, pushNext: false }),
    };
  }
  const next = {
    tasks: (tasks || []).filter((x) => x.id !== taskId),
    missed: (missed || []).filter((x) => x.taskId !== taskId),
    pending: (pending || []).filter((x) => x.taskId !== taskId),
    retries: (retries || []).filter((r) => r.taskId !== taskId),
  };
  return {
    allowed: true,
    status: 200,
    writes: [{ target: "sched_db", op: "store" }],
    next,
    resolveOutcome({ storeOk }) {
      if (storeOk) {
        return { ok: true, status: 200, rollback: false, cancelPending: true, pushNext: true };
      }
      return {
        ok: false,
        status: 500,
        error: "write_failed",
        rollback: true,
        cancelPending: false,
        pushNext: true,
      };
    },
  };
}

/** 规划 PATCH /api/sched/:id：保留任务对象身份与 WeakMap epoch，关停时仅在落盘成功后换代并撤重试 */
export function planSchedPatch({ taskId, bodyOn, pending }) {
  const turningOn = bodyOn === true;
  const turningOff = bodyOn === false;
  return {
    clearPauseAndSkip: turningOn,
    turningOff,
    nextPending: turningOff ? (pending || []).filter((o) => o.taskId !== taskId) : pending,
    writes: [{ target: "sched_db", op: "save" }],
    resolveOutcome({ saveOk }) {
      if (saveOk) {
        return { ok: true, status: 200, rollback: false, cancelPending: turningOff, pushNextOnRollback: false };
      }
      return {
        ok: false,
        status: 500,
        error: "write_failed",
        rollback: true,
        cancelPending: false,
        pushNextOnRollback: true,
      };
    },
  };
}

/** 规划 POST /api/sched/:id/pause：先算 pausedUntil 与 pending，重算 nextAt 后再绑定 skipAt（Lean Sched-CE4） */
export function planSchedPause({ taskId, mode, now, pending }) {
  const pausedUntil = mode === "1d" ? now + 864e5 : mode === "1w" ? 7 * 864e5 + now : 0;
  const skipNext = mode === "skip";
  return {
    pausedUntil,
    skipNext,
    nextPending: pausedUntil ? (pending || []).filter((o) => o.taskId !== taskId) : pending,
    resolveSkipAt(nextAtAfterRefresh) {
      return skipNext ? (nextAtAfterRefresh || now) : 0;
    },
    writes: [{ target: "sched_db", op: "save" }],
    resolveOutcome({ saveOk }) {
      if (saveOk) {
        return { ok: true, status: 200, rollback: false, cancelPending: !!pausedUntil, pushNextOnRollback: false };
      }
      return {
        ok: false,
        status: 500,
        error: "write_failed",
        rollback: true,
        cancelPending: false,
        pushNextOnRollback: true,
      };
    },
  };
}

/** 规划 POST /api/sched/missed：只有早于此次错过的 skipNext 才一并消费，写失败全部回滚 */
export function planSchedMissed({ missed, task, taskId, at, act }) {
  const list = Array.isArray(missed) ? missed : [];
  const index = list.findIndex((m) => m.taskId === taskId && (!at || m.at === at));
  if (index < 0) {
    return { found: false, status: 404, entry: null, hadSkip: false, writes: [] };
  }
  const entry = list[index];
  const hadSkip = !!(task && task.skipNext && (!task.skipAt || task.skipAt <= entry.at));
  return {
    found: true,
    index,
    entry,
    hadSkip,
    writes: [{ target: "sched_db", op: "save" }],
    resolveOutcome({ saveOk }) {
      if (!saveOk) {
        return { ok: false, status: 500, error: "write_failed", rollback: true, action: "none" };
      }
      return {
        ok: true,
        status: 200,
        rollback: false,
        action: task ? (act === "run" ? "fire_manual" : "log_skip") : "none",
      };
    },
  };
}

/** 规划 tick() 新计划收据与 nextAt 的同次原子提交：失败时回退 pending 与 nextAt 且不推进 lastTick */
export function resolveOccurrenceCommitOutcome({ storeOk }) {
  if (storeOk) {
    return { ok: true, rollback: false, dispatch: true, blockLastTick: false };
  }
  return { ok: false, rollback: true, dispatch: false, blockLastTick: true };
}

/** 规划 settleOccurrence 的字段变更与回滚判定（含 once 自动关停、missed 写入与广播） */
export function planOccurrenceSettle({ task, occurrence, missed, ask = false, consumeSkip = false }) {
  const list = Array.isArray(missed) ? missed : [];
  const autoTurnOffOnce = !!(task?.freq?.kind === "once" && task.nextAt == null);
  const addMissed = !!(ask && !list.some((m) => m.taskId === occurrence.taskId && m.at === occurrence.at));
  return {
    clearSkip: !!consumeSkip,
    autoTurnOffOnce,
    addMissed,
    nextMissed: addMissed ? [...list, { taskId: occurrence.taskId, at: occurrence.at }] : list,
    resolveOutcome({ retireOk }) {
      if (retireOk) return { ok: true, rollback: false, publishMissed: addMissed };
      return { ok: false, rollback: true, publishMissed: false };
    },
  };
}

/** 规划单字段写盘（allow-login / budget / create / trash hook）的提交与回滚判定 */
export function resolveSchedWriteOutcome({ ok, pushNextOnRollback = false }) {
  if (ok) return { ok: true, status: 200, rollback: false, pushNextOnRollback: false };
  return { ok: false, status: 500, error: "write_failed", rollback: true, pushNextOnRollback: !!pushNextOnRollback };
}
