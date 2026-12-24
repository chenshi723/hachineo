// ─────────────────────────────────────────────────────────────────────
//  sched-store.mjs —— 定时任务状态存储、系统时区跟随、闹钟同步、重试与待交接账本
// ─────────────────────────────────────────────────────────────────────
import path from "node:path";
import { execFile, execFileSync } from "node:child_process";
import { isDeepStrictEqual } from "node:util";
import { CFG, log, tz } from "./config.mjs";
import { isObj, loadState, saveState, writeAtomic } from "./statefile.mjs";
import { nextAtWithPolicy } from "./sched-calc.mjs";
import { guarded } from "./crashguard.mjs";
import { forgetRecoveryHandoff } from "./queue.mjs";
import { publish } from "./bus.mjs";
import { computeNextAlarmAt, planOccurrenceSettle, schedDefault, schedShape } from "./sched-plan.mjs";
import { PROVIDER_MIGRATED_FROM, isLegacyRetiredProvider } from "./providers.mjs";
import { getEngineName } from "./engine-port.mjs";
import { defaultProviderId } from "./engine-catalog.mjs";
import { dayKey, monthKey } from "./sched-validate.mjs";

const sysTz = () => { try { return execFileSync("getprop", ["persist.sys.timezone"], { encoding: "utf8", timeout: 2000 }).trim(); } catch { return ""; } };
let TZ_FROM_PROP = false, TZ_CHECKED = 0, TZ_CHECKING = false;
{
  const z = sysTz();
  if (z) { if (!process.env.TZ) process.env.TZ = z; TZ_FROM_PROP = true; }
}

export function followSysTz(now) {
  if (!TZ_FROM_PROP || TZ_CHECKING || now - TZ_CHECKED < 5 * 60000) return;
  TZ_CHECKED = now;
  TZ_CHECKING = true;
  execFile("getprop", ["persist.sys.timezone"], { encoding: "utf8", timeout: 2000 }, (err, out) => {
    TZ_CHECKING = false;
    const z = !err ? String(out || "").trim() : "";
    if (!z || z === process.env.TZ) return;
    log(`⏰ 系统时区 ${process.env.TZ} → ${z}，重排定时任务`);
    process.env.TZ = z;                    // node 见到 TZ 被改会重读时区
    const tNow = Date.now();
    for (const t of DB.tasks) if (t.on && t.nextAt != null && t.nextAt > tNow) refreshNext(t, tNow);   // 已到点的照常跑，跑完自然按新时区排
  });
}

const FILE = path.join(CFG.home, "ccapp-sched.json");
const RUNS_FILE = path.join(CFG.home, "ccapp-sched-runs.json");
const NEXT_FILE = path.join(CFG.home, "ccapp-sched-next");

export const DB = loadState(FILE, { shape: schedShape, fallback: schedDefault }).data;
// 运行记录也按形状过一遍：数组里混进 null 时 tick 里的 byId(RUNLOG[i].taskId) 会抛
let RUNLOG = loadState(RUNS_FILE, {
  shape: (j) => Array.isArray(j) ? j.filter((r) => isObj(r) && typeof r.taskId === "string") : undefined,
  fallback: () => [],
}).data;

// 每日预算用独立日桶记（不受 RUNLOG 500 条上限影响，#119-3），首次由当天 RUNLOG 补种
{
  const k = dayKey(Date.now());
  if (DB.spent[k] == null) {
    const c = RUNLOG.filter((r) => dayKey(r.at) === k).reduce((s, r) => s + (r.cost || 0), 0);
    if (c > 0) DB.spent[k] = c;
  }
}

export const getRunlog = () => RUNLOG;
export const byId = (id) => DB.tasks.find((t) => t.id === id) || null;

/** 返回这次是否写成；调用方要据它回 500，别写失败了还回 ok（195-N.1） */
export const store = () => {
  const ok = saveState(FILE, DB);
  if (!ok) log("定时任务保存失败（存储满了或没有权限）");
  return ok;
};

// 最近一次要跑的时刻（毫秒，0 = 没有）→ 外壳的系统闹钟。只在变了的时候报
let lastNext = -1;   // 上一次真正写进文件的值
let lastPub = -1;    // 上一次报给外壳的值（写失败也照报：在线的外壳先定上，落盘下次 save 再试）
export const getLastNext = () => lastNext;

export function pushNext() {
  // F-7 持久化重试也纳入系统闹钟：once/count 失败自动关停后 t.nextAt=null，
  // 不计入 DB.retries 会把闹钟写回 0，Doze 下重试无法准时唤醒（Lean Sched-CE6）；按任务存在及 allowAutoOff 过滤。
  const at = computeNextAlarmAt({ tasks: DB.tasks, retries: DB.retries, taskById: byId });
  if (at !== lastNext) {
    // 写失败不记账：tick 每 30 秒 save 一次，下次接着试。以前先记账后写，一次失败以后这个值就再也不写了，
    // 下次启动读到的还是旧时刻（0.6.9 审计 13-11）
    if (writeAtomic(NEXT_FILE, String(at))) lastNext = at;
  }
  if (at !== lastPub) { lastPub = at; publish({ type: "sched_next", at }); }
}

export const save = () => { const ok = store(); pushNext(); return ok; };
export const saveRuns = () => { RUNLOG = RUNLOG.slice(-500); return writeAtomic(RUNS_FILE, JSON.stringify(RUNLOG)); };

/** 换了全局接口：没单独指定接口的定时任务，模型名是给原来那家的，清掉（195-E.1）。返回清了几个 */
export function clearFollowingTaskModels() {
  let n = 0;
  for (const t of DB.tasks) if (t.model && !t.provider) { t.model = ""; n++; }
  if (n) save();
  return n;
}

/** F-G4-3：将已下线旧接口钉选懒迁回 antigravity（首次 tick / 路由 / 开跑时执行，避开模块顶层循环 import TDZ）。 */
export function migrateHiddenTaskPins() {
  const moved = [];
  for (const t of DB.tasks) {
    if (!t) continue;
    if (typeof t.provider === "string" && t.provider && isLegacyRetiredProvider(t.provider)) {
      const defProv = defaultProviderId(getEngineName());
      log(`[厂商] 旧接口 "${t.provider}" 已下线：定时任务「${t.name}」已自动切回 ${defProv}`);
      if (t.model) t.model = "";
      t.provider = defProv;
      moved.push(t.id);
    } else if (PROVIDER_MIGRATED_FROM && !t.provider && t.model) {
      log(`[厂商] 全局旧接口 "${PROVIDER_MIGRATED_FROM}" 已下线：清空跟随定时任务「${t.name}」的模型名 "${t.model}"`);
      t.model = "";
      moved.push(t.id);
    }
  }
  if (moved.length) save();
  return moved;
}

let MIGRATED_ONCE = false;
export function ensureMigrated() {
  if (MIGRATED_ONCE) return;
  MIGRATED_ONCE = true;
  migrateHiddenTaskPins();
}

// ── 失败重试定时器与落盘账本（DB.retries，F-7 重启恢复） ──
export const RETRY = new Map();
export const TIMEOUT_MAX = 2147483647;
export const RETRY_HANDOFF_FAILED = Symbol("retry-handoff-failed");

let fireHandler = null;
export function setFireHandler(fn) {
  if (fn != null && typeof fn !== "function") throw new TypeError("sched fireHandler must be a function or null");
  fireHandler = fn;
}

const persistRetry = (id, at, attempt, allowAutoOff = false, preserveOnce = false, origin = null) => {
  DB.retries = (DB.retries || []).filter((r) => r.taskId !== id);
  const record = {
    taskId: id, at, attempt, allowAutoOff: !!allowAutoOff,
    ...(preserveOnce ? { preserveOnce: true } : {}),
    ...(origin && Object.hasOwn(origin, "freq") ? { freq: origin.freq } : {}),
    ...(origin && Object.hasOwn(origin, "nextAt") ? { nextAt: origin.nextAt } : {}),
  };
  DB.retries.push(record);
  save();
  return record;
};

export const dropPersistedRetry = (id, expected = null) => {
  const before = DB.retries || [];
  if (expected && !before.includes(expected)) return false;
  const next = before.filter((r) => r.taskId !== id || (expected && r !== expected));
  if (next.length === before.length) return true;
  DB.retries = next;
  if (save()) return true;
  // 交接销账失败必须恢复收据；用户取消（无 expected）仍在内存里保持取消，不能因写盘失败当场复活。
  if (expected) { DB.retries = before; pushNext(); }
  return false;
};

export const cancelRetry = (id) => { clearTimeout(RETRY.get(id)); RETRY.delete(id); dropPersistedRetry(id); };

// 只在用户成功关掉或暂停时换代，重新启用不会复活旧投递。重启后队列仍挂起，未交接的计划随关停一起从盘上撤掉。
// once / count 在收尾自动关任务不换代，否则最后一轮的普通故障也不能重试。
const cancelEpochs = new WeakMap();
export const cancelEpoch = (t) => cancelEpochs.get(t) ?? 0;
export function cancelPending(t) { cancelEpochs.set(t, cancelEpoch(t) + 1); cancelRetry(t.id); }
export function dropPending(t) { DB.pending = DB.pending.filter((o) => o.taskId !== t.id); }
export const paused = (t) => t.pausedUntil > Date.now();

// due、自动补跑、自动重试受开关约束；手动试跑 / 立刻跑 / 人工补跑 / 恢复挂起项是独立的一次投递。
export function skipBeforeStart(t, ctx) {
  if (!t) return tz("排队时任务被关掉或删了");
  if (ctx.trial || !["due", "missed", "retry"].includes(ctx.reason)) return null;
  if (ctx.reason !== "retry" && !t.on) return tz("排队时任务被关掉或删了");
  if (paused(t)) return tz("暂停中");
  if (ctx.epoch !== cancelEpoch(t)) return tz("按设置跳过这一次");
  return null;
}

export const sameRetryHandoff = (q, taskId, source, preserveOnce) => {
  const s = q.sched;
  if (!s || s.taskId !== taskId || s.trial || !isObj(s.origin) || !!s.preserveOnce !== !!preserveOnce) return false;
  return isDeepStrictEqual(s.origin.freq ?? null, source.freq ?? null) && (s.origin.nextAt ?? null) === (source.nextAt ?? null);
};

// 交接写盘失败仍保留同一张收据，但持续 ENOSPC / 权限错误不能每秒刷盘；进程内按 1、2、4…秒退避，最多一分钟。
const handoffRetryDelay = (failures) => Math.min(60000, 1000 * 2 ** Math.min(6, Math.max(0, +failures || 0)));

export const armRetryTimer = (id, targetAt, attempt, { allowAutoOff = false, preserveOnce = false, snapshot = {}, receipt = null, segmented = false, handoffAttempt = 0 } = {}) => {
  const remaining = Math.max(0, targetAt - Date.now());
  const wait = Math.min(remaining, TIMEOUT_MAX);
  let timer = null;
  timer = setTimeout(guarded("sched 重试", () => {
    if (RETRY.get(id) !== timer) return;   // 已被更新/取消的旧回调不能销掉新收据
    if ((segmented || remaining > TIMEOUT_MAX) && Date.now() < targetAt) {
      armRetryTimer(id, targetAt, attempt, { allowAutoOff, preserveOnce, snapshot, receipt, segmented: true, handoffAttempt });
      return;
    }
    RETRY.delete(id);
    const t = byId(id);
    if (receipt && !DB.retries.includes(receipt)) return;
    if (!t) { dropPersistedRetry(id, receipt); return; }
    const again = () => {
      if ((!receipt || DB.retries.includes(receipt)) && byId(id) === t)
        scheduleRetry(id, attempt, handoffRetryDelay(handoffAttempt), { allowAutoOff, preserveOnce, origin: snapshot, handoffAttempt: handoffAttempt + 1 });
    };
    // 队列 checkpoint 成功后才销重试收据；任一步 ENOSPC 都保留收据并稍后重试，不能先跑再让重启重放。
    if (!fireHandler) {
      if (handoffAttempt === 0) log(`定时任务「${t.name}」重试触发时处理器尚未就绪，保留收据退避重排`);
      if (t.on || allowAutoOff) again();
      else dropPersistedRetry(id, receipt);
      return;
    }
    fireHandler(t, { reason: "retry", attempt, preserveOnce, origin: snapshot, retryReceipt: receipt }).then((item) => {
      if (item === RETRY_HANDOFF_FAILED) return again();
      // WAITING 去重（null）与起跑前条件变化（undefined）都不是写盘失败：没有队列项，按原语义销掉本次收据。
      if (item == null && receipt && DB.retries.includes(receipt) && !dropPersistedRetry(id, receipt)) again();
    }).catch((e) => { log("定时任务重试出错：" + e.message); again(); });
  }), wait);
  RETRY.set(id, timer);
};

export const scheduleRetry = (id, attempt, delayMs, { allowAutoOff = false, preserveOnce = false, origin, handoffAttempt = 0, targetAt = null } = {}) => {
  const cur = byId(id);
  if (!cur || (!cur.on && !allowAutoOff)) return;
  clearTimeout(RETRY.get(id));
  // 来源轮的 freq/nextAt 一并落盘：等待期间保存的新计划，不能被旧轮恢复后的重试收尾关掉。
  const source = origin || { freq: cur.freq, nextAt: cur.nextAt };
  const snapshot = { freq: isObj(source.freq) ? { ...source.freq } : source.freq, nextAt: source.nextAt };
  const delay = Math.max(0, Number(delayMs) || 0);
  const at = targetAt != null && Number.isFinite(targetAt) ? targetAt : Date.now() + delay;
  const segmented = Math.max(0, at - Date.now()) > TIMEOUT_MAX;
  const receipt = persistRetry(id, at, attempt, !!allowAutoOff, !!preserveOnce, origin ? snapshot : null);
  armRetryTimer(id, at, attempt, { allowAutoOff: !!allowAutoOff, preserveOnce: !!preserveOnce, snapshot, receipt, segmented, handoffAttempt });
};

// F-7 启动恢复：把盘上待执行的失败重试重新排上（任务已删的丢弃；已过期的立即排）。
// 内存里已有同任务定时器时保留其收据，不重复排也不误销账；已有有效记录原样沿用其对象与磁盘形状。
export function restoreRetries() {
  if (!DB.retries?.length) return;
  const list = [...DB.retries];
  let dropped = false;
  for (const r of list) {
    if (RETRY.has(r.taskId) || !DB.retries.includes(r)) continue;
    const t = byId(r.taskId);
    if (!t || !Number.isFinite(+r.at)) {
      DB.retries = DB.retries.filter((x) => x !== r);
      dropped = true;
      continue;
    }
    const origin = Object.hasOwn(r, "freq") || Object.hasOwn(r, "nextAt") ? { freq: r.freq, nextAt: r.nextAt } : null;
    if (!t.on && !r.allowAutoOff) continue;
    const source = origin || { freq: t.freq, nextAt: t.nextAt };
    const snapshot = { freq: isObj(source.freq) ? { ...source.freq } : source.freq, nextAt: source.nextAt };
    const at = +r.at;
    armRetryTimer(r.taskId, at, +r.attempt || 1, {
      allowAutoOff: !!r.allowAutoOff,
      preserveOnce: !!r.preserveOnce,
      snapshot,
      receipt: r,
      segmented: Math.max(0, at - Date.now()) > TIMEOUT_MAX,
    });
  }
  if (dropped) save();
  else pushNext();
}

// ── 下次什么时候跑（纯日历/cron/夏令时算法见 ./sched-calc.mjs） ──
export function refreshNext(t, from = Date.now()) {
  // 墙钟回拨 / 启动重排也不能把下一次拉回已经发射过的时刻之前；正常时区跟随仍走同一个本地日历算法。
  const floor = Math.max(from, Number(t.lastFiredAt) || 0);
  t.nextAt = t.on ? nextAtWithPolicy(t, Math.max(floor, t.pausedUntil || 0), true) : null;
}

// 启动时按当前时区重排未来任务（时钟回拨从 max(now,lastFiredAt) 起算，Sched-CE7b）；LIVE 下延后到 startSched() 执行（TLA-P0-2）
let schedBootInitialized = false;
export function initSchedBootState() {
  if (schedBootInitialized) return;
  schedBootInitialized = true;
  const now = Date.now();
  let changed = false;
  for (const t of DB.tasks) if (t.on && t.nextAt != null && t.nextAt > now) {
    refreshNext(t, Math.max(now, Number(t.lastFiredAt) || 0));
    changed = true;
  }
  if (changed) save();
  // 月度统计不再被 RUNLOG 的 500 条上限截断（197-5.11）：第一次启动用现有运行记录补种，之后由 addRun 累加
  if (!DB.monthlySeeded) {
    const m = {};
    for (const r of RUNLOG) {
      const b = m[monthKey(+r.at || 0)] || (m[monthKey(+r.at || 0)] = { cost: 0, runs: 0, ok: 0, err: 0, skip: 0 });
      if (r.st === "skip") b.skip++; else b.runs++;
      if (r.st === "ok") b.ok++; else if (r.st === "err") b.err++;
      b.cost += +r.cost || 0;
    }
    DB.monthly = m; DB.monthlySeeded = true; save();
  }
}

// ── 记账与通知 ──
export const spend = (ms, cost) => {
  if (!(cost > 0)) return;
  const k = dayKey(ms);
  DB.spent[k] = Math.round(((DB.spent[k] || 0) + cost) * 1e6) / 1e6;
  const cut = dayKey(Date.now() - 60 * 86400e3);
  for (const d of Object.keys(DB.spent)) if (d < cut) delete DB.spent[d];
};

export const costToday = () => DB.spent[dayKey(Date.now())] || 0;

export function addRun(rec, durable = false) {
  const before = RUNLOG;
  if (durable) RUNLOG = [...RUNLOG, rec]; else RUNLOG.push(rec);
  const saved = saveRuns();
  if (durable && !saved) { RUNLOG = before; return false; }
  // 月度聚合单独存：RUNLOG 只留最近 500 条，跳过也会占名额，月度统计会被截断（197-5.11）
  const k = monthKey(rec.at);
  const b = DB.monthly[k] || (DB.monthly[k] = { cost: 0, runs: 0, ok: 0, err: 0, skip: 0 });
  if (rec.st === "skip") b.skip++; else b.runs++;
  if (rec.st === "ok") b.ok++; else if (rec.st === "err") b.err++;
  b.cost = Math.round(((b.cost || 0) + (+rec.cost || 0)) * 1e6) / 1e6;
  save();
  publish({ type: "sched", op: "run", taskId: rec.taskId });
  return saved;
}

export function note(t, title, text, sessionId, ok) {
  publish({ type: "sched_note", taskId: t.id, title, text: String(text || "").slice(0, 200), sessionId: sessionId || null, ok: !!ok });
}

export function summary(t) {
  const runs = RUNLOG.filter((r) => r.taskId === t.id);
  const last = runs[runs.length - 1] || null;
  return { ...t, last: last && { st: last.st, at: last.at, msg: last.msg, sid: last.sid }, runs: runs.length };
}

export function monthStats() {
  const b = DB.monthly[monthKey(Date.now())] || { cost: 0, runs: 0, ok: 0, err: 0, skip: 0 };
  return { cost: b.cost || 0, runs: b.runs || 0, ok: b.ok || 0, err: b.err || 0, skip: b.skip || 0 };
}

// ── pending 交接账本：每个任务最多等一个计划，身份是 (taskId, at) ──
export const HANDED_OFF = new WeakMap();   // occurrence → 是否已有开跑证据（false 只是已入队）
export const OBSERVED = new WeakMap();     // 本进程内写失败重试仍按原派发理由；从盘上恢复的一律按错过处理
export const matchesOccurrence = (o, sched) => sched?.taskId === o.taskId && sched.scheduledAt === o.at;

export function retireOccurrence(o) {
  if (!DB.pending.includes(o)) return false;
  const before = DB.pending;
  DB.pending = before.filter((x) => x !== o);
  if (store()) { forgetRecoveryHandoff(o.taskId, o.at); return true; }
  DB.pending = before;
  return false;
}

export function settleOccurrence(t, o, { ask = false, consumeSkip = false } = {}) {
  const { on, skipNext, skipAt } = t, missed = DB.missed;
  const plan = planOccurrenceSettle({ task: t, occurrence: o, missed, ask, consumeSkip });
  if (plan.clearSkip) { t.skipNext = false; t.skipAt = 0; }
  if (plan.autoTurnOffOnce) t.on = false;
  if (plan.addMissed) DB.missed = plan.nextMissed;
  const out = plan.resolveOutcome({ retireOk: retireOccurrence(o) });
  if (out.rollback) { Object.assign(t, { on, skipNext, skipAt }); DB.missed = missed; return false; }
  if (out.publishMissed) publish({ type: "sched", op: "missed" });
  return true;
}

export function settleHandoff(o, t, started) {
  // 已开跑的一次性计划交接完即收口；只是排进队列的仍等用户放行或删除。
  return started && t ? settleOccurrence(t, o) : retireOccurrence(o);
}

export function skipOccurrence(t, o, msg, consumeSkip = false) {
  if (!DB.pending.includes(o)) return;
  // 日志先写；若进程在销账前退出，以计划时刻去重，不把已经跳过的计划再补跑。
  const already = RUNLOG.some((r) => r.taskId === o.taskId && r.scheduledAt === o.at);
  if (already || addRun({ taskId: o.taskId, at: o.at, scheduledAt: o.at, st: "skip", msg }, true)) settleOccurrence(t, o, { consumeSkip });
}

// ── 测试夹具：快照、注入与重置 ──
const SEED_KEYS = ["tasks", "missed", "pending", "retries", "sids", "allowLogin", "dailyBudget", "spent", "monthly", "monthlySeeded", "lastTick"];
export const clearRetryTimers = () => { for (const h of RETRY.values()) clearTimeout(h); RETRY.clear(); };
export const snapshotForTest = () => structuredClone({ tasks: DB.tasks, missed: DB.missed, pending: DB.pending, retries: DB.retries, allowLogin: DB.allowLogin, dailyBudget: DB.dailyBudget, spent: DB.spent, lastTick: DB.lastTick, runlog: RUNLOG });

export function seedForTest(patch = {}) {
  if (!isObj(patch)) return;
  for (const k of SEED_KEYS) if (k in patch) DB[k] = structuredClone(patch[k]);
  if ("runlog" in patch) RUNLOG = Array.isArray(patch.runlog) ? structuredClone(patch.runlog) : [];
  if ("tasks" in patch || "retries" in patch) {
    clearRetryTimers();
    for (const r of DB.retries || []) {
      const t = r && byId(r.taskId);
      if (t && Number.isFinite(+r.at)) {
        const snapshot = Object.hasOwn(r, "freq") || Object.hasOwn(r, "nextAt") ? { freq: isObj(r.freq) ? { ...r.freq } : r.freq, nextAt: r.nextAt } : { freq: isObj(t.freq) ? { ...t.freq } : t.freq, nextAt: t.nextAt };
        armRetryTimer(r.taskId, +r.at, +r.attempt || 1, { allowAutoOff: !!r.allowAutoOff, preserveOnce: !!r.preserveOnce, snapshot, receipt: r, segmented: Math.max(0, +r.at - Date.now()) > TIMEOUT_MAX });
      }
    }
  }
}

export function resetStoreForTest() {
  clearRetryTimers();
  Object.assign(DB, schedDefault());
  RUNLOG = [];
  lastNext = -1;
  lastPub = -1;
}
