// ─────────────────────────────────────────────────────────────────────
//  sched-hooks.mjs —— 定时任务队列起跑守卫、重启恢复、回收站与收尾结算钩子
// ─────────────────────────────────────────────────────────────────────
import { log, tz } from "./config.mjs";
import { isObj } from "./statefile.mjs";
import { END_HOOKS, INTERRUPTED, RECOVER_HOOKS, START_GUARDS, wasResumed } from "./queue.mjs";
import { TRASH_HOOKS } from "./runs.mjs";
import { publish } from "./bus.mjs";
import { NAMES, saveNames } from "./sessions.mjs";
import { trashSession } from "./sessionops.mjs";
import { isLoginMode } from "./models.mjs";
import { getEngineName } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import {
  DB,
  HANDED_OFF,
  addRun,
  byId,
  cancelEpoch,
  cancelPending,
  cancelRetry,
  costToday,
  dropPending,
  getRunlog,
  matchesOccurrence,
  note,
  paused,
  refreshNext,
  save,
  scheduleRetry,
  settleHandoff,
  skipBeforeStart,
  spend,
  store,
} from "./sched-store.mjs";

let activeUninstall = null;

function removeHook(arr, fn) {
  const idx = arr.indexOf(fn);
  if (idx >= 0) arr.splice(idx, 1);
}

export function installSchedHooks({ RUNNING, pickTaskProvider }) {
  if (activeUninstall) activeUninstall();
  // 入队之后、真开跑之前任务被删 / 被关：不跑了，记一笔跳过（DeepSeek 复核 中-2；入队前那道见 fireNow）
  // runnableQueueCount() 传入 { dryRun: true } 只读查询：绝不修改 RUNNING、不写 RUNLOG/通知，防止已取消定时任务被误判成 recovered 复活执行（PBT-P0-1）
  const startGuard = (q, opts) => {
    if (!q.sched) return true;
    const dryRun = !!opts?.dryRun;
    const t = byId(q.sched.taskId);
    let ctx = RUNNING.get(q.sched.key);
    // 重启恢复的队列全挂起，不会自动到达这里。用户点放行时按独立投递重建上下文（#132），不当成旧 due。
    if (!ctx && t) {
      // retry 已入队后重启也能从 q.sched.origin 还原来源轮；不能拿恢复时的 current 计划冒充旧轮快照。
      const origin = isObj(q.sched.origin) ? q.sched.origin : { freq: t.freq, nextAt: t.nextAt };
      ctx = { taskId: t.id, startedAt: Date.now(), attempt: 0, trial: !!q.sched.trial, preserveOnce: !!q.sched.preserveOnce, reason: "recovered",
        freq: isObj(origin.freq) ? { ...origin.freq } : origin.freq, nextAt: origin.nextAt, epoch: cancelEpoch(t) };
      if (!dryRun) RUNNING.set(q.sched.key, ctx);
    } else if (ctx && wasResumed(q)) {
      // 用户明确放行了一个挂起项；普通提到队首不算新的手动投递。
      if (dryRun) ctx = { ...ctx, reason: "manual" };
      else ctx.reason = "manual";
    }
    // ENOSPC 导致 endRun 的 RUN_MARK 未清掉、重启后残留旧队列项时，该 scheduledAt 已在 RUNLOG 中完成执行，禁止 ⚡ 重复执行（TLA P2）
    if (!ctx?.trial && q.sched.scheduledAt != null && getRunlog().some((r) => r.taskId === q.sched.taskId && r.scheduledAt === q.sched.scheduledAt && r.st !== "skip")) {
      if (!dryRun) {
        RUNNING.delete(q.sched.key);
        log(`⏭ 定时任务${t ? "「" + t.name + "」" : ""}跳过：该次计划已完成`);
      }
      return false;
    }
    const why = skipBeforeStart(t, ctx);
    if (why) {
      if (!dryRun) {
        RUNNING.delete(q.sched.key);
        log(`⏭ 定时任务${t ? "「" + t.name + "」" : ""}跳过：${why}`);
        if (t) addRun({ taskId: t.id, at: Date.now(), st: "skip", msg: why });
      }
      return false;
    }
    if (ctx.trial) return true;
    // 排队期间会话可能被改钉到官方账户：真开跑前按这一条实际会用的那家再核一次订阅许可
    if (!DB.allowLogin && (() => { try { return isLoginMode(pickTaskProvider(q).P); } catch { return false; } })()) {
      if (!dryRun) {
        RUNNING.delete(q.sched.key);
        const msg = tz("用订阅账户跑定时任务默认关闭");
        log(`⏭ 定时任务「${t.name}」跳过：${msg}`);
        addRun({ taskId: t.id, at: Date.now(), st: "skip", msg });
        note(t, tz("定时任务已跳过"), engineProfile(getEngineName()).isCodex ? tz("「{n}」要用订阅账户跑：到定时任务页底部「订阅账户」里打开（无人值守使用以 OpenAI / ChatGPT 条款为准），或给任务换一个用 API Key 的接口", { n: t.name }) : tz("「{n}」要用订阅账户跑：到定时任务页底部「订阅账户」里打开（无人值守使用以 Google Antigravity 条款为准），或给任务换一个用 API Key 的接口", { n: t.name }), null, false);
      }
      return false;
    }
    // 排队期间别的任务可能把当天预算花完了：真开跑前再核一次（#119-2）
    if (DB.dailyBudget > 0 && costToday() >= DB.dailyBudget) {
      if (!dryRun) {
        RUNNING.delete(q.sched.key);
        const msg = tz("今天的花费已到上限");
        log(`⏭ 定时任务「${t.name}」跳过：${msg}`);
        addRun({ taskId: t.id, at: Date.now(), st: "skip", msg });
        note(t, tz("定时任务已跳过"), tz("「{n}」：今天的花费已到上限", { n: t.name }), null, false);
      }
      return false;
    }
    return true;
  };

  // 网关被系统结束时补记失败运行并写回 lastSid，按 runId 去重（195-AA.3）
  const recoverHook = (runs, evidence) => {
    // 队列先落盘、pending 还未销账时退出：以交接证据为准，不能再补跑。原队列依然按旧规则挂起。
    const started = [...(evidence?.runs || runs), ...INTERRUPTED].map((r) => r.sched);
    const queued = (evidence?.queue || []).map((q) => q.sched);
    for (const s of evidence?.handoffs || []) (s.started ? started : queued).push(s);
    const keep = [];
    for (const o of DB.pending) {
      const didStart = started.some((s) => matchesOccurrence(o, s));
      if (!didStart && !queued.some((s) => matchesOccurrence(o, s))) continue;
      HANDED_OFF.set(o, didStart);
      // 销账写失败时请队列保留交接证据，即使相应的中断卡/队列项随后被清掉也不能自动补跑。
      if (!settleHandoff(o, byId(o.taskId), didStart)) keep.push({ taskId: o.taskId, scheduledAt: o.at, started: didStart });
    }
    for (const r of [...runs, ...INTERRUPTED]) {
      if (!r.sched || !r.sched.taskId || r.sched.trial) continue;
      const t = byId(r.sched.taskId);
      if (!t) continue;
      // 已经交给队列并开始的一次性计划，保留中断结果，不再另记成「时间已过」。
      const when = r.sched.scheduledAt;
      const once = Number.isFinite(when) && t.on && t.freq?.kind === "once" && t.nextAt == null && !DB.pending.some((o) => o.taskId === t.id && o.at !== when);
      if (once) t.on = false;
      if (getRunlog().some((x) => x.runId === r.id || (Number.isFinite(when) && x.taskId === t.id && x.scheduledAt === when && x.st !== "skip"))) { if (once) save(); continue; }
      log(`⏰ 定时任务「${t.name}」上一轮被系统结束，记一次失败`);
      // 时间记这一轮开始的时候；时长不知道（停机那段不能算进去），不写
      addRun({ taskId: t.id, at: r.startedAt || Date.now(), st: "err", msg: tz("网关被系统结束，这一轮没跑完"), runId: r.id, sid: r.sessionId || null, attempt: 0 });
      // MIG-24 / C-06：已停用任务不排重试；仅启用中或本次刚触发自动收尾的 once 任务才按 retry>=1 排重试
      if ((t.on || once) && (+t.retry || 0) > 0) scheduleRetry(t.id, 1, 2 * 60000, { allowAutoOff: once, origin: isObj(r.sched.origin) ? r.sched.origin : { freq: t.freq, nextAt: t.nextAt } });
      if (r.sessionId && t.session === "same") { t.lastSid = r.sessionId; delete t.lostSid; save(); }
    }
    return keep;
  };

  // 会话进了回收站：接着它的任务放下 lastSid，详情里标「原来的对话已删除」，下一次新开（#173-3）
  const trashHook = (id) => {
    const before = [];
    for (const t of DB.tasks) if (t.lastSid === id) { before.push([t, t.lostSid]); t.lostSid = id; t.lastSid = null; }
    if (!before.length) return;
    // 回收站依据钩子的结果决定是否完成。写失败后保留重试依据，别把内存里的修改当成已落盘。
    if (!store()) {
      for (const [t, lostSid] of before) { t.lastSid = id; if (lostSid === undefined) delete t.lostSid; else t.lostSid = lostSid; }
      throw new Error(tz("没保存上：存储满了或没有权限"));
    }
    publish({ type: "sched", op: "edit" });
  };

  // 一轮结束：记运行记录、改会话名、通知、重试
  const endHook = (run, f) => {
    if (!run.sched) return;
    const ctx = RUNNING.get(run.sched.key); RUNNING.delete(run.sched.key);
    if (!ctx) return;
    const t = byId(run.sched.taskId), cost = Number(f.costRaw || f.costUsd || 0);
    // 跑着的时候任务被删了：已经花掉的钱照样记进当天的预算日桶，不然后面的任务会在超额以后继续跑（#149-1）。
    // 试跑也记（197-5.10）
    if (!t) { if (cost > 0) { spend(ctx.startedAt, cost); save(); } return; }
    const userStopped = run.userStopped === true;
    const dur = Date.now() - ctx.startedAt;
    const text = String(f.finalText || "").trim();
    let st = "ok", msg = text.split("\n").find((l) => l.trim()) || tz("（没有回复）");
    const over = run.overBudget || (t.limitCost > 0 && cost > t.limitCost);
    if (run.timedOut) { st = "err"; msg = tz("超过时长上限 {m} 分钟，已停", { m: t.limitMin || 15 }); }
    else if (run.overBudget) { st = "err"; msg = tz("花费 ${c}，超过单次上限 ${m}", { c: cost.toFixed(2), m: t.limitCost }); }
    else if (run.aborted || userStopped) { st = "err"; msg = tz("被停止"); }
    else if (f.failed || f.isError) { st = "err"; msg = text || tz("出错了"); }
    else if (t.limitCost > 0 && cost > t.limitCost) { st = "err"; msg = tz("花费 ${c}，超过单次上限 ${m}", { c: cost.toFixed(2), m: t.limitCost }); }
    if (run.denied?.length && st === "ok") msg += "  " + tz("（拒绝了 {n} 次要确认的操作）", { n: run.denied.length });
    const sid = run.sessionId || null;
    if (sid) {
      const d = new Date(ctx.startedAt), stamp = `${d.getMonth() + 1}-${d.getDate()} ${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
      // 试跑是新对话：用带时间的名字，也不写回任务的 lastSid（#119-4）。
      // 用户手动改过名的不覆盖：只改「还是任务名 / 任务名 · 时间」的（195-A.4）
      const want = t.session === "same" && !ctx.trial ? t.name : `${t.name} · ${stamp}`;
      const cur = NAMES[sid];
      if (!cur || cur === t.name || cur.startsWith(t.name + " · ")) { NAMES[sid] = want; saveNames(); }
      if (!DB.sids.includes(sid)) DB.sids.push(sid);
      if (DB.sids.length > 2000) DB.sids = DB.sids.slice(-2000);   // 只增不减（200-6-05）
      if (t.session === "same" && !ctx.trial) { t.lastSid = sid; delete t.lostSid; }
    }
    // 试跑花的钱也进日桶（197-5.10），再走原来的通知/提前返回
    spend(ctx.startedAt, cost); save();
    if (ctx.trial) { note(t, tz("试跑完成"), msg, sid, st === "ok"); return; }
    // 主动停止也取消已经离开 timer、还在等待槽位的旧自动投递；不影响下一个正常计划时刻。
    if (userStopped) { cancelPending(t); dropPending(t); }
    else if (st === "ok") cancelRetry(t.id);
    // 在 once / count 的自动关停前区分「本就关着的任务」和「因 once/count 自动关停、仍允许收尾重试的最后一轮」（C-06）。
    const autoOffRetry = ctx.reason === "retry" && !ctx.preserveOnce && ((t.freq?.kind === "once") || (t.until?.kind === "count" && (t.runsDone || 0) >= (+t.until.count || 1)));
    const wasOn = !!t.on;
    const mayRetry = !userStopped && ctx.epoch === cancelEpoch(t) && !paused(t) && (wasOn || autoOffRetry);
    // 不存对话的会话进回收站（含失败轮次，197-2.5），接着同一对话的不回收（#173-1/2/3）
    const drop = !!sid && t.saveSession === false && t.session !== "same";
    addRun({
      taskId: t.id,
      at: ctx.startedAt,
      ...(run.sched.scheduledAt != null ? { scheduledAt: run.sched.scheduledAt } : {}),
      ...(run.id ? { runId: run.id } : {}),
      st,
      msg: msg.slice(0, 300),
      full: text.slice(0, 2000),
      cost,
      dur,
      sid: drop ? null : sid,
      attempt: ctx.attempt,
    });
    t.runsDone = (t.runsDone || 0) + 1;
    if (t.until?.kind === "count" && t.runsDone >= (+t.until.count || 1)) t.on = false;
    // 手动「立刻跑一次」、未来 once 的保留轮及其重试，或运行中/重试窗口内已改期到未来的 once 任务，收尾时不自动关停（Lean Sched-CE2 + Sched-R4）
    const onceRescheduled = t.freq?.kind === "once" && (
      (ctx.freq && (ctx.freq.kind !== "once" || ctx.freq.date !== t.freq.date || ctx.freq.time !== t.freq.time))
      || (t.nextAt != null && t.nextAt !== ctx.nextAt && t.nextAt > ctx.startedAt)
      || (t.nextAt != null && t.nextAt > Date.now())
    );
    if (t.freq?.kind === "once" && ctx.reason !== "manual" && !ctx.preserveOnce && !onceRescheduled) t.on = false;
    const turnedOffNow = wasOn && !t.on;
    // 周期任务已到点、尚未被 tick 派发的 nextAt 不能在上一轮收尾时被 refreshNext 悄悄吞掉（Lean Sched-CE1）
    if (!t.on || t.nextAt == null) refreshNext(t);
    save();
    if (drop) { try { trashSession(sid); } catch { /* 回收临时会话失败不影响任务收尾 */ } }
    // 通知：每次 / 只在失败时 / 只在有发现时（回复不是那句固定的话）/ 不通知
    const found = !t.quiet || text.replace(/[\s。.!！]/g, "") !== String(t.quiet).replace(/[\s。.!！]/g, "");
    const want = t.notify === "none" ? false : t.notify === "fail" ? st !== "ok" : t.notify === "found" ? (st !== "ok" || found) : true;
    if (want) note(t, st === "ok" ? tz("定时任务完成：{n}", { n: t.name }) : tz("定时任务没成：{n}", { n: t.name }), msg, drop ? null : sid, st === "ok");
    // 超了花费上限不重试：重试就是再花一遍（#98 03-010）；已停用任务（非本轮 once/count 自动关停）绝不排重试（C-06）
    if (st === "err" && mayRetry && !over && ctx.attempt < (+t.retry || 0) && (t.on || turnedOffNow || autoOffRetry)) {
      scheduleRetry(t.id, ctx.attempt + 1, 2 * 60000, {
        allowAutoOff: turnedOffNow || autoOffRetry,
        preserveOnce: !!ctx.preserveOnce,
        origin: { freq: ctx.freq, nextAt: ctx.nextAt },
      });
    }
  };

  START_GUARDS.push(startGuard);
  RECOVER_HOOKS.push(recoverHook);
  TRASH_HOOKS.push(trashHook);
  END_HOOKS.push(endHook);

  let disposed = false;
  const uninstall = () => {
    if (disposed) return;
    disposed = true;
    removeHook(START_GUARDS, startGuard);
    removeHook(RECOVER_HOOKS, recoverHook);
    removeHook(TRASH_HOOKS, trashHook);
    removeHook(END_HOOKS, endHook);
    if (activeUninstall === uninstall) activeUninstall = null;
  };
  activeUninstall = uninstall;
  return uninstall;
}
