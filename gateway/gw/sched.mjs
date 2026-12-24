// ── 定时任务 ──────────────────────────────────────────────────────────
// 到点入队无人值守执行，最近时刻写 ccapp-sched-next 并广播 sched_next 供系统闹钟唤醒；存储 ccapp-sched.json 与 ccapp-sched-runs.json（留 500 条）。
import fs from "node:fs";
import { LIVE, log, tz } from "./config.mjs";
import { isObj } from "./statefile.mjs";
import { ymdOk, parseCron, nextAtWithPolicy, nextAt } from "./sched-calc.mjs";
export { parseCron, nextAt };
import { guarded } from "./crashguard.mjs";
import { dec, NEXT, readJsonObj, sendJson } from "./http.mjs";
import { INTERRUPTED, QUEUE, enqueue, runnableQueueCount, sidForItem } from "./queue.mjs";
import { RUNS, maxParallel } from "./runs.mjs";
import { sessionPresence } from "./sessions.mjs";
import { projectById, projectDefaults } from "./projects.mjs";
import { isLoginMode } from "./models.mjs";
import { projectDefaultsForItem } from "./sessmodel.mjs";
import { detectLostProvider, pickProviderIntent } from "./run-intent.mjs";
import { planSchedDelete, planSchedMissed, planSchedPatch, planSchedPause, resolveOccurrenceCommitOutcome, resolveSchedWriteOutcome } from "./sched-plan.mjs";
import { isAgyOnlyMode, providerById, usdCny } from "./providers.mjs";
import { getEngineName } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import { DEFAULTS, clean, deviceState, schedPermOf } from "./sched-validate.mjs";
import {
  DB,
  HANDED_OFF,
  OBSERVED,
  RETRY,
  RETRY_HANDOFF_FAILED,
  addRun,
  byId,
  cancelEpoch,
  cancelPending,
  cancelRetry,
  clearFollowingTaskModels,
  costToday,
  dropPersistedRetry,
  ensureMigrated,
  followSysTz,
  getLastNext,
  getRunlog,
  initSchedBootState,
  matchesOccurrence,
  migrateHiddenTaskPins,
  monthStats,
  note,
  paused,
  pushNext,
  refreshNext,
  resetStoreForTest,
  restoreRetries,
  retireOccurrence,
  sameRetryHandoff,
  save,
  seedForTest,
  setFireHandler,
  settleHandoff,
  settleOccurrence,
  skipBeforeStart,
  skipOccurrence,
  snapshotForTest,
  store,
  summary,
} from "./sched-store.mjs";
import { installSchedHooks } from "./sched-hooks.mjs";

export { clearFollowingTaskModels, migrateHiddenTaskPins };

// 复用 run-intent.mjs 与入队同一口径（含会话钉选，审查 v0.5.20 03-013）
const taskItem = (t) => ({ projectId: t.projectId && projectById(t.projectId) ? t.projectId : null, sessionId: t.session === "same" && t.lastSid ? t.lastSid : null, provider: t.provider || null });
const pickTaskProvider = (item) => { const sid0 = sidForItem(item); return pickProviderIntent(item, { sid0, pdef0: projectDefaultsForItem(item, sid0) }); };
const usesLogin = (t) => { try { return isLoginMode(pickTaskProvider(taskItem(t)).P); } catch { return false; } };

// ── 跑一次 ──
const NULL_AT = new Map();  // 排不出下次时间的任务上次重算的时刻
const MANUAL = new Set();   // 手动「立刻跑一次」还没落到队列里的任务
const RUNNING = new Map();   // key → { taskId, startedAt, attempt, trial }
let keyN = 0;

/** 在跑 / 排着的任务。排队中的条目被用户在队列里 ✕ 掉（或清空）时没有结束钩子来删它：
 *  队列和运行里都已找不到的就清掉，不然任务一直显示「在跑」、到点不关、手动跑一直 409（DeepSeek 复核 中-1） */
function runningNow() {
  const alive = new Set();
  for (const x of [...QUEUE, ...RUNS.values()]) if (x.sched && x.sched.key) alive.add(x.sched.key);
  for (const k of [...RUNNING.keys()]) if (!alive.has(k)) RUNNING.delete(k);
  const out = [...RUNNING.values()];
  // 正在 30 分钟排队窗口里的也要算「在跑」：否则界面看不到、手动「立刻跑一次」也不会 409（审查 11-05）
  for (const id of WAITING) if (!out.some((x) => x.taskId === id)) out.push({ taskId: id, startedAt: Date.now(), waiting: true });
  return out;
}

const WAITING = new Set();   // 到点了、正排队等别的对话跑完的任务 id：计时别把它当成「没排上 / 时间已过」（审查 B17）
async function fire(t, { reason = "due", attempt = 0, trial = false, occurrence, origin, retryReceipt,
  preserveOnce = reason === "manual" && !trial && t.freq?.kind === "once" && Number.isFinite(t.nextAt) && t.nextAt > Date.now() } = {}) {
  if (trial) return fireNow(t, { reason, attempt, trial, preserveOnce, origin, retryReceipt });
  // 同任务已在排队时去重并记 skip，防止短间隔连续叠跑（审查 11-05 / F-6）
  if (WAITING.has(t.id)) { log(`⏭ 定时任务「${t.name}」已在排队，跳过这次重复入队`); addRun({ taskId: t.id, at: Date.now(), st: "skip", msg: tz("已在排队，跳过这次重复执行") }); return null; }
  WAITING.add(t.id);
  try { return await fireNow(t, { reason, attempt, trial, occurrence, preserveOnce, origin, retryReceipt }); } finally { WAITING.delete(t.id); }
}

async function fireNow(t, { reason, attempt, trial, occurrence, preserveOnce, origin, retryReceipt }) {
  ensureMigrated();   // F-G4-3 B1/O3：开跑前再核一次（重试/手动跑可能抢在首次 tick 之前）
  // preserveOnce 随 RUNNING、队列项和 DB.retries 传递：未来 once 的手动轮及其每次重试都只是额外投递，不消费原计划。
  // freq/nextAt 快照另用于识别运行中或重试等待中改期；旧轮不能关掉刚保存的新 once 计划。
  const source = origin || { freq: t.freq, nextAt: t.nextAt };
  const ctx = { taskId: t.id, reason, attempt, trial, preserveOnce: !!preserveOnce,
    freq: isObj(source.freq) ? { ...source.freq } : source.freq, nextAt: source.nextAt, epoch: cancelEpoch(t) };   // 在第一次 await 之前拍下
  // MARK 已写入、retry 销账前崩溃时，恢复收据和恢复队列可能同时存在。无论二者恢复顺序如何，
  // 已在队列里的同一来源轮就是持久交接证据；返回正常去重 null，由调用方销收据，失败仍会重排而不是再投一条。
  if (retryReceipt && QUEUE.some((q) => sameRetryHandoff(q, t.id, source, preserveOnce))) return null;
  const skip = (msg, consumeSkip = false) => {
    log(`⏭ 定时任务「${t.name}」跳过：${msg}`);
    if (occurrence) skipOccurrence(t, occurrence, msg, consumeSkip);
    else if (!trial) addRun({ taskId: t.id, at: Date.now(), st: "skip", msg });
  };
  const skipIfCancelled = () => {
    if (occurrence && !DB.pending.includes(occurrence)) return true;
    const why = skipBeforeStart(byId(t.id) === t ? t : null, ctx);
    if (why) skip(why);
    return !!why;
  };
  // 指定接口已删时先拦截，避免落入全局默认或订阅门禁报偏因
  if (t.provider && !providerById(t.provider)) {
    skip(tz("任务指定的接口已经删掉了：编辑任务重新选个接口"));
    if (!trial) note(t, tz("定时任务已跳过"), tz("「{n}」指定的接口已经删掉了：编辑任务重新选个接口", { n: t.name }), null, false);
    return;
  }
  const projDef = t.projectId && projectById(t.projectId) ? projectDefaults(projectById(t.projectId)) : null;
  const lost = detectLostProvider(taskItem(t), t.session === "same" && t.lastSid ? t.lastSid : null, projDef);
  if (lost) {
    skip(lost);
    if (!trial) note(t, tz("定时任务已跳过"), lost, null, false);
    return;
  }
  // 每日预算也管试跑：以前试跑跳过这道检查、花掉的钱也不进 DB.spent（197-5.10）
  if (DB.dailyBudget > 0 && costToday() >= DB.dailyBudget) {
    skip(tz("今天的花费已到上限"));
    if (!trial) note(t, tz("定时任务已跳过"), tz("「{n}」：今天的花费已到上限", { n: t.name }), null, false);
    return;
  }
  if (!trial) {
    if (t.until?.kind === "date" && t.until.date && (!ymdOk(t.until.date) || Date.now() > new Date(t.until.date + "T23:59:59").getTime())) { t.on = false; refreshNext(t); save(); return skip(tz("已过有效期，任务已关")); }
    if (t.skipNext && reason === "due" && (!t.skipAt || t.skipAt <= (occurrence?.at ?? t.nextAt))) {
      if (!occurrence) { t.skipNext = false; t.skipAt = 0; save(); }
      return skip(tz("按设置跳过这一次"), true);
    }
    if (usesLogin(t) && !DB.allowLogin) {
      skip(tz("用订阅账户跑定时任务默认关闭"));
      note(t, tz("定时任务已跳过"), engineProfile(getEngineName()).isCodex ? tz("「{n}」要用订阅账户跑：到定时任务页底部「订阅账户」里打开（无人值守使用以 OpenAI / ChatGPT 条款为准），或给任务换一个用 API Key 的接口", { n: t.name }) : tz("「{n}」要用订阅账户跑：到定时任务页底部「订阅账户」里打开（无人值守使用以 Google Antigravity 条款为准），或给任务换一个用 API Key 的接口", { n: t.name }), null, false);
      return;
    }
    const c = t.cond || {};
    if (c.wifi || c.charging || c.battery) {
      const st = await deviceState();
      // 判断不了（老版本 App、Priv 不通）也不跑：Wi-Fi、充电、电量保护条件一律宁可错过一次，不误触发（#108 09-001）
      if (c.wifi && st.wifi !== true) return skip(st.wifi === false ? tz("没连 Wi-Fi") : tz("判断不了是不是连着 Wi-Fi"));
      if (c.charging && st.charging !== true) return skip(st.charging === false ? tz("没在充电") : tz("判断不了是不是在充电"));
      if (c.battery && (st.battery == null || st.battery < c.battery)) return skip(st.battery == null ? tz("判断不了当前电量") : tz("电量 {b}%，低于 {m}%", { b: st.battery, m: c.battery }));
    }
  }
  // 并行槽和 queue.pump 用同一口径：idle 轮与队列中可立即起跑的未阻塞车道一并算占槽（A-07 + S-5 / P2-8a）
  const busySlots = () => RUNS.size + runnableQueueCount();
  const busy = busySlots() >= maxParallel();
  if (busy && !trial) {
    if (t.busy === "skip") return skip(tz("有对话在跑"));
    if (t.busy !== "run") {
      // 排队：每 30 秒看一次，最多等 30 分钟
      const deadline = Date.now() + 30 * 60000;
      while (busySlots() >= maxParallel()) {
        if (Date.now() > deadline) return skip(tz("有对话在跑，排队 30 分钟仍没轮到"));
        if (skipIfCancelled()) return;
        await new Promise((r) => setTimeout(r, 30000));
      }
    }
  }
  // 忙等醒来时槽可能刚空，或前面异步查过设备状态；真正入队前再核一次（B16）。
  if (skipIfCancelled()) return;
  const p = t.projectId ? projectById(t.projectId) : null;
  // 项目删了：不悄悄退回工作区跑（「可以改项目目录里的文件」到了工作区就是能改工作区，#178-7）
  if (t.projectId && !p) {
    skip(tz("任务所在的项目已经删掉了：编辑任务重新选个项目"));
    if (!trial) note(t, tz("定时任务已跳过"), tz("「{n}」所在的项目已经删掉了：编辑任务重新选个项目", { n: t.name }), null, false);
    return;
  }
  // 项目目录不存在时拦截，不静默退回工作区（195-K.1）
  if (p) {
    let isDir = false; try { isDir = fs.statSync(p.path).isDirectory(); } catch { /* 目录不存在或不可访问 */ }
    if (!isDir) {
      skip(tz("任务所在的项目目录已经不在了：编辑任务重新选个项目或目录"));
      if (!trial) note(t, tz("定时任务已跳过"), tz("「{n}」所在的项目目录已经不在了：编辑任务重新选个项目或目录", { n: t.name }), null, false);
      return;
    }
  }
  // 接着的对话已删时清空 lastSid 并标记 lostSid，本次新开对话（#173-3）
  if (!trial && t.session === "same" && t.lastSid) {
    const at = sessionPresence(t.lastSid);
    if (at === "unreadable") return skip(tz("读取历史失败：{msg}", { msg: "I/O" }));
    if (at === "missing") {
      log(`⏰ 定时任务「${t.name}」接着的对话 ${t.lastSid} 已不在，这次新开一个`);
      t.lostSid = t.lastSid; t.lastSid = null; save();
    }
  }
  const perm = schedPermOf(t);
  let message = String(t.prompt || "").trim();
  if (t.carryLast && t.session !== "same") {
    const last = [...getRunlog()].reverse().find((r) => r.taskId === t.id && r.st === "ok" && r.full);
    if (last) message = `${tz("（上一次的结果，供参考）")}\n${last.full}\n\n---\n\n${message}`;
  }
  const key = "s" + Date.now().toString(36) + (++keyN);
  RUNNING.set(key, { ...ctx, startedAt: Date.now() });
  const item = enqueue({
    internal: true, message, projectId: p ? p.id : null,
    sessionId: !trial && t.session === "same" && t.lastSid ? t.lastSid : null,
    model: t.model || null, effort: t.effort || null, provider: t.provider || null, ...perm,
    unattended: true, timeoutMs: Math.max(1, +t.limitMin || 15) * 60000, limitCost: +t.limitCost || 0,
    sched: { taskId: t.id, key, ...(trial ? { trial: true } : {}), ...(preserveOnce ? { preserveOnce: true } : {}),
      ...(reason === "retry" ? { origin: { freq: isObj(ctx.freq) ? { ...ctx.freq } : ctx.freq, nextAt: ctx.nextAt } } : {}),
      ...(occurrence ? { scheduledAt: occurrence.at } : {}) },
  }, occurrence ? (() => retireOccurrence(occurrence)) : retryReceipt ? (() => dropPersistedRetry(retryReceipt.taskId, retryReceipt)) : null,
  { requireDurable: !trial });
  if (!item) { RUNNING.delete(key); return retryReceipt ? RETRY_HANDOFF_FAILED : null; }   // 持久交接失败：保留计划/重试收据，由 timer 或下一次 tick 重试
  log(`⏰ 定时任务「${t.name}」开跑（${reason}${trial ? "，试跑" : ""}）`);
  if (!trial) { t.lastFiredAt = Date.now(); save(); }
  return item;
}

setFireHandler(fire);
installSchedHooks({ RUNNING, pickTaskProvider });

// ── 计时 ──
const skipsOccurrence = (t, o) => t.skipNext && (!t.skipAt || t.skipAt <= o.at);
function dispatchOccurrence(t, o, missed) {
  if (missed) {
    log(`⏰ 定时任务「${t.name}」错过 ${new Date(o.at).toLocaleString()}（${t.missed || "ask"}）`);
    const consumeSkip = skipsOccurrence(t, o);
    if (t.missed === "skip") return skipOccurrence(t, o, tz("错过了（当时应用没在跑），按设置跳过"), consumeSkip);
    if (t.missed !== "run") return settleOccurrence(t, o, { ask: true });
    if (consumeSkip) return skipOccurrence(t, o, tz("按设置跳过这一次"), true);
  }
  fire(t, { reason: missed ? "missed" : "due", occurrence: o }).catch((e) => log("定时任务投递出错：" + e.message));
}

/** alarmAt：外壳的系统闹钟响时带的计划时刻（没有 = 0）。Doze 把它推迟了几分钟时，这次计划照常执行（0.6.9 审计 13-04） */
function tick(alarmAt = 0) {
  ensureMigrated();   // F-G4-3 B1/O3：首次 tick 时把钉在 Claude 预置的任务迁回 antigravity
  const now = Date.now();
  followSysTz(now);
  const gap = DB.lastTick ? now - DB.lastTick : 0;
  let occurrenceWriteFailed = false;
  // 启动恢复的挂起队列没有 RUNNING 上下文，仍算已交接，别把一次性任务误报成过期。
  const live = new Set([...runningNow().map((x) => x.taskId), ...QUEUE.map((q) => q.sched?.taskId), ...[...RUNS.values()].map((r) => r.sched?.taskId)]);
  const carried = new Set(DB.pending.map((o) => o.taskId));
  for (const o of DB.pending) {
    if (WAITING.has(o.taskId)) continue;
    const t = byId(o.taskId);
    if (!t) { retireOccurrence(o); continue; }
    const didStart = HANDED_OFF.get(o) || [...RUNS.values(), ...INTERRUPTED].some((x) => matchesOccurrence(o, x.sched));
    if (didStart || HANDED_OFF.has(o) || QUEUE.some((q) => matchesOccurrence(o, q.sched))) settleHandoff(o, t, didStart);
    else if (getRunlog().some((r) => r.taskId === o.taskId && r.scheduledAt === o.at)) settleOccurrence(t, o, { consumeSkip: skipsOccurrence(t, o) });
    else if (!t.on || paused(t)) retireOccurrence(o);
    else dispatchOccurrence(t, o, OBSERVED.get(o) ?? true);
  }
  for (const t of DB.tasks) {
    if (!t.on) continue;
    if (carried.has(t.id)) {
      // 与原来的等待窗口一样：阻塞期间不累积第二次计划；但这次到点也不能静默丢掉——
      // 走 fire()，它在 WAITING 时只记一条 skip 运行记录（F-6），不叠加新计划、不入队。
      // refreshNext 已把 nextAt 推到未来，所以每到点只记一条，不会每拍重复记。
      if ((WAITING.has(t.id) || live.has(t.id)) && t.nextAt != null && t.nextAt <= now) {
        log(`⏭ 定时任务「${t.name}」已在运行或排队，跳过这次重复执行`);
        addRun({ taskId: t.id, at: now, scheduledAt: t.nextAt, st: "skip", msg: tz("已在排队，跳过这次重复执行") });
        refreshNext(t, now);
      }
      continue;
    }
    if (t.nextAt == null) {
      // 正排队或正在跑：只跑一次的任务这时 nextAt 已是空的，别当成「时间已过」把它关掉记一笔跳过（审查 B17）
      if (WAITING.has(t.id) || live.has(t.id)) continue;
      // 只跑一次、时间已过还没跑过：关掉并记一笔，免得界面一直显示启用却永远不跑（审查 v0.5.3 B7）。
      // 暂停过（pausedUntil 留着旧值）也要能关，以前它永远不等于 0，任务就永远关不掉（200-16-05）
      if (t.freq?.kind === "once" && (!t.pausedUntil || t.pausedUntil <= now)) { t.on = false; t.pausedUntil = 0; addRun({ taskId: t.id, at: now, st: "skip", msg: tz("只跑一次的时间已过，任务已关") }); continue; }
      // 排不出下次的（如 2 月 31 日）每 30 秒重算一遍要扫满一年：一小时看一次就够
      if (now - (NULL_AT.get(t.id) || 0) < 3600e3) continue;
      NULL_AT.set(t.id, now); refreshNext(t, now); continue;
    }
    if (t.nextAt > now) continue;
    const late = now - t.nextAt;
    // 这次闹钟正是按这个计划时刻叫醒的：Doze 推迟几分钟（精确闹钟在深睡里也会被系统押后）不等于应用没在跑，
    // 按到点执行（0.6.9 审计 13-04）。推迟超过 30 分钟多半是关机 / 强制停止前留下的旧闹钟，仍按错过处理
    const byAlarm = alarmAt > 0 && t.nextAt === alarmAt && late <= 30 * 60000;
    if (byAlarm && late > 3 * 60000) log(`⏰ 定时任务「${t.name}」的闹钟被系统推迟了 ${Math.round(late / 60000)} 分钟，仍按到点执行`);
    // 晚了 3 分钟以上：应用没在跑 / 机器睡死了 —— 按「错过了」的设置来，不默默补跑
    const missed = !byAlarm && (late > 3 * 60000 && gap > 3 * 60000 || late > 15 * 60000);
    const o = { taskId: t.id, at: t.nextAt };
    refreshNext(t, now);
    // 已在排队或仍在跑上一轮（含手动跑起或慢任务跨周期）：不叠加并发第二轮，
    // 留一条 skip 记录（F-6 + Lean Sched-CE3）；nextAt 已推到未来，每到点只记一条。
    if (WAITING.has(t.id) || live.has(t.id)) {
      log(`⏭ 定时任务「${t.name}」已在运行或排队，跳过这次重复执行`);
      addRun({ taskId: t.id, at: now, scheduledAt: o.at, st: "skip", msg: tz("已在排队，跳过这次重复执行") });
      continue;
    }
    // 新计划收据和 nextAt 在同一次原子写中提交，失败不推进、不投递，也不报新的闹钟时刻。
    DB.pending.push(o);
    const commitOut = resolveOccurrenceCommitOutcome({ storeOk: store() });
    if (commitOut.rollback) { DB.pending.pop(); t.nextAt = o.at; if (commitOut.blockLastTick) occurrenceWriteFailed = true; continue; }
    OBSERVED.set(o, missed);
    if (commitOut.dispatch) dispatchOccurrence(t, o, missed);
  }
  // 收据没写上，本拍还没处理完。保留上次 tick，否则短暂写错会把「错过/询问」变成新的到点执行。
  if (!occurrenceWriteFailed) DB.lastTick = now;
  save();
}

// 单测（LIVE=false）加载即初始化并恢复重试；真实网关延后到 startSched() 防 EADDRINUSE 重复实例破坏状态（TLA-P0-2）
let schedTimersStarted = false;
export function startSched() {
  initSchedBootState();
  if (schedTimersStarted) return;
  schedTimersStarted = true;
  restoreRetries();
  if (LIVE) setTimeout(guarded("sched 首次 tick", () => { tick(); setInterval(guarded("sched tick", tick), 30000); }), 5000);
}
if (!LIVE) {
  initSchedBootState();
  restoreRetries();
}

// ── 路由：/api/sched ──
export async function routeSched(req, res, u, p) {
  if (!p.startsWith("/api/sched")) return NEXT;
  ensureMigrated();   // F-G4-3 B1/O3：列表直接返回存下的 provider，先迁再读
  if (p === "/api/sched" && req.method === "GET") {
    DB.missed = DB.missed.filter((m) => byId(m.taskId));
    return sendJson(res, 200, { tasks: DB.tasks.map(summary), missed: DB.missed, sids: DB.sids.slice(-2000),
      budget: { daily: DB.dailyBudget, today: costToday(), month: monthStats() },
      allowLogin: !!DB.allowLogin, loginTasks: DB.tasks.filter(usesLogin).map((t) => t.id), fx: (!engineProfile(getEngineName()).isCodex && isAgyOnlyMode()) ? null : await Promise.race([usdCny().catch(() => null), new Promise((r) => setTimeout(() => r(null), 1500))]),
      running: runningNow().map((x) => x.taskId) });
  }
  if (p === "/api/sched" && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    // 每 30 秒整份写盘：任务数设个顶（11-03 审查 I-7）
    if (DB.tasks.length >= 500) return sendJson(res, 400, { error: tz("定时任务太多了（上限 500 个），先删掉一些") });
    let t;
    try { t = clean(b, { ...DEFAULTS, id: Date.now().toString(36) + Math.random().toString(36).slice(2, 5), created: Date.now(), runsDone: 0 }); }
    catch (e) { return sendJson(res, 400, { error: e.message }); }
    if (!t.name || !t.prompt) return sendJson(res, 400, { error: tz("名称和要做的事都要填") });
    refreshNext(t); DB.tasks.push(t);
    const out = resolveSchedWriteOutcome({ ok: save(), pushNextOnRollback: true });
    if (out.rollback) { DB.tasks.pop(); if (out.pushNextOnRollback) pushNext(); return sendJson(res, out.status, { ok: false, error: out.error, message: tz("没保存上：存储满了或没有权限") }); }
    log(`⏰ 新定时任务「${t.name}」 下次 ${t.nextAt ? new Date(t.nextAt).toLocaleString() : "—"}`);
    return sendJson(res, 200, { ok: true, task: summary(t) });
  }
  // 外壳的闹钟响了：立刻查一遍（不用等下一个 30 秒）。新外壳带上闹钟的计划时刻，Doze 推迟时据此照常执行（0.6.9 审计 13-04）
  if (p === "/api/sched/tick" && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    tick(Number(b.at) || 0);
    return sendJson(res, 200, { ok: true, next: getLastNext() });
  }
  if (p === "/api/sched/allow-login" && req.method === "PUT") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const before = DB.allowLogin; DB.allowLogin = !!b.on;
    const out = resolveSchedWriteOutcome({ ok: save() });
    if (out.rollback) { DB.allowLogin = before; return sendJson(res, out.status, { ok: false, error: out.error, message: tz("没保存上：存储满了或没有权限") }); }
    log(`⏰ 用订阅账户跑定时任务：${DB.allowLogin ? "已打开（用户确认了条款提示）" : "已关闭"}`);
    return sendJson(res, 200, { ok: true, allowLogin: DB.allowLogin });
  }
  if (p === "/api/sched/budget" && req.method === "PUT") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const before = DB.dailyBudget; DB.dailyBudget = Math.max(0, Math.min(1000, +b.daily || 0));
    const out = resolveSchedWriteOutcome({ ok: save() });
    if (out.rollback) { DB.dailyBudget = before; return sendJson(res, out.status, { ok: false, error: out.error, message: tz("没保存上：存储满了或没有权限") }); }
    return sendJson(res, 200, { ok: true });
  }
  if (p === "/api/sched/missed" && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const targetTask = byId(b.taskId);
    const plan = planSchedMissed({ missed: DB.missed, task: targetTask, taskId: b.taskId, at: b.at, act: b.act });
    if (!plan.found) return sendJson(res, plan.status, { error: "not missed" });
    const m = plan.entry, t = targetTask || byId(m.taskId);
    const prevSkipAt = t ? t.skipAt : 0;
    DB.missed.splice(plan.index, 1);
    if (plan.hadSkip) { t.skipNext = false; t.skipAt = 0; }
    const out = plan.resolveOutcome({ saveOk: save() });
    if (out.rollback) {
      DB.missed.splice(plan.index, 0, m);
      if (plan.hadSkip) { t.skipNext = true; t.skipAt = prevSkipAt; }
      return sendJson(res, out.status, { ok: false, error: out.error, message: tz("没保存上：存储满了或没有权限") });
    }
    if (out.action === "fire_manual") fire(t, { reason: "manual" });   // 人点的补跑，不是 tick 自动补跑
    else if (out.action === "log_skip") addRun({ taskId: t.id, at: m.at, st: "skip", msg: tz("错过了，没补跑") });
    return sendJson(res, 200, { ok: true });
  }
  if (p === "/api/sched/preview" && req.method === "POST") {
    // 表单里实时显示「下次 …」：不保存，只算
    const b = await readJsonObj(req, res);
    if (!b) return;
    try { const t = clean(b, { ...DEFAULTS }); const n1 = nextAtWithPolicy(t, Date.now(), true); const n2 = n1 && nextAtWithPolicy(t, n1, true); return sendJson(res, 200, { next: [n1, n2].filter(Boolean) }); }
    catch (e) { return sendJson(res, 200, { next: [], error: e.message }); }
  }
  const m = p.match(/^\/api\/sched\/([^/]+)(\/[a-z]+)?$/);
  if (!m) return NEXT;
  const t = byId(dec(m[1]));
  if (!t) return sendJson(res, 404, { error: tz("任务不存在") });
  const sub = m[2] || "";
  if (!sub && req.method === "GET") {
    const mine = getRunlog().filter((r) => r.taskId === t.id);
    // runsTotal：界面只拿到最近 100 次，据此说「只列出最近 100 次」（#178-3）
    return sendJson(res, 200, { task: summary(t), runs: mine.slice(-100).reverse().map(({ full, ...r }) => (r.sid ? r : { ...r, full })), runsTotal: mine.length, running: runningNow().some((x) => x.taskId === t.id) });
  }
  if (!sub && req.method === "PATCH") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    let patch;
    try { patch = clean(b, t); } catch (e) { return sendJson(res, 400, { error: e.message }); }
    const before = { ...t }, pending = DB.pending;
    const plan = planSchedPatch({ taskId: t.id, bodyOn: b.on, pending });
    Object.assign(t, patch);
    if (plan.clearPauseAndSkip) { t.pausedUntil = 0; t.skipNext = false; t.skipAt = 0; }
    if (plan.turningOff) DB.pending = plan.nextPending;
    refreshNext(t);
    const out = plan.resolveOutcome({ saveOk: save() });
    if (out.rollback) { DB.pending = pending; for (const k of Object.keys(t)) delete t[k]; Object.assign(t, before); if (out.pushNextOnRollback) pushNext(); return sendJson(res, out.status, { ok: false, error: out.error, message: tz("没保存上：存储满了或没有权限") }); }
    if (out.cancelPending) cancelPending(t);
    return sendJson(res, out.status, { ok: true, task: summary(t) });
  }
  if (!sub && req.method === "DELETE") {
    // 正在跑：删了的话这一次的记录、命名、通知、不存对话的回收都没人做了（#178-8）
    // 重试记录连同 tasks/missed/pending 在同一次落盘里原子提交；写失败前不撤内存定时器、不推进闹钟（R-28）
    const plan = planSchedDelete({
      taskId: t.id,
      isRunning: runningNow().some((x) => x.taskId === t.id),
      tasks: DB.tasks,
      missed: DB.missed,
      pending: DB.pending,
      retries: DB.retries,
    });
    if (!plan.allowed) return sendJson(res, plan.status, { error: tz("任务正在跑：等它跑完，或先在对话里停掉，再删") });
    const tasks0 = DB.tasks, missed0 = DB.missed, pending0 = DB.pending, retries0 = DB.retries;
    DB.tasks = plan.next.tasks; DB.missed = plan.next.missed; DB.pending = plan.next.pending; DB.retries = plan.next.retries;
    const out = plan.resolveOutcome({ storeOk: store() });
    if (out.rollback) {
      DB.tasks = tasks0; DB.missed = missed0; DB.pending = pending0; DB.retries = retries0;
      if (out.pushNext) pushNext();
      return sendJson(res, out.status, { ok: false, error: out.error, message: tz("没保存上：存储满了或没有权限") });
    }
    if (out.cancelPending) cancelPending(t);
    if (out.pushNext) pushNext();
    log(`⏰ 删除定时任务「${t.name}」`);
    return sendJson(res, out.status, { ok: true });
  }
  if (sub === "/run" && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    // 同一任务手动跑还没结束（在排队或在跑）就别再起一次：连点会重复执行、重复花钱（审查 E05 / v0.5.3 B5）
    if (MANUAL.has(t.id) || runningNow().some((r) => r.taskId === t.id)) return sendJson(res, 409, { error: tz("这个任务已经在跑了") });
    MANUAL.add(t.id);
    const go = fire(t, { reason: "manual", trial: !!b.trial }).finally(() => MANUAL.delete(t.id));
    // 有对话在跑时 fire 会排队等最多 30 分钟：别让请求一直挂着，先回「已排队」
    const item = await Promise.race([go, new Promise((r) => setTimeout(() => r("queued"), 3000))]);
    if (item === "queued") return sendJson(res, 200, { ok: true, queued: true });
    return sendJson(res, 200, { ok: !!item, id: item && item.id });
  }
  if (sub === "/pause" && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const before = { ...t }, pending = DB.pending;
    const plan = planSchedPause({ taskId: t.id, mode: b.mode, now: Date.now(), pending });
    t.pausedUntil = plan.pausedUntil;
    if (plan.pausedUntil) DB.pending = plan.nextPending;
    // 先按新 pausedUntil 重算 nextAt，再把 skipAt 绑到真正的新计划时刻（从暂停切到「跳过下一次」时避免绑在旧的暂停后 nextAt 上，Lean Sched-CE4）
    refreshNext(t);
    t.skipNext = plan.skipNext;
    t.skipAt = plan.resolveSkipAt(t.nextAt);   // 绑定到下一次计划，不让之前的未交接项消费它
    const out = plan.resolveOutcome({ saveOk: save() });
    if (out.rollback) { DB.pending = pending; for (const k of Object.keys(t)) delete t[k]; Object.assign(t, before); if (out.pushNextOnRollback) pushNext(); return sendJson(res, out.status, { ok: false, error: out.error, message: tz("没保存上：存储满了或没有权限") }); }
    if (out.cancelPending) cancelPending(t);
    return sendJson(res, out.status, { ok: true, task: summary(t) });
  }
  return NEXT;
}

function resetForTest() {
  MANUAL.clear(); WAITING.clear(); RUNNING.clear(); NULL_AT.clear();
  resetStoreForTest();
}

export const _schedForTest = {
  fire: (t, opts) => fire(typeof t === "string" ? byId(t) : (t && byId(t.id)) || t, opts),
  tick, clean, refreshNext, schedPermOf, DB, runlog: () => getRunlog(), running: () => runningNow(), costToday,
  hasRetry: (id) => RETRY.has(id), cancelRetry, restoreRetries, snapshot: snapshotForTest, seed: seedForTest, reset: resetForTest,
};
