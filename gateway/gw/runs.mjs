import fs from "node:fs";
import path from "node:path";
import { CFG, LIVE, log } from "./config.mjs";
import { SETTINGS } from "./settings-store.mjs";
import { writeAtomic } from "./statefile.mjs";
import { guarded } from "./crashguard.mjs";

// ── 会话进程状态 ──────────────────────────────────────────────────────
export const SESSIONS = new Map();   // 内存里记录本次运行见过的会话
const SESSIONS_MAX = 5000;
export function upsertSessionRecord(id, rec, { ifMissing = false } = {}) {
  const sid = String(id || "").trim();
  if (!sid || !rec || typeof rec !== "object") return false;
  if (ifMissing && SESSIONS.has(sid)) return false;
  SESSIONS.set(sid, rec);
  while (SESSIONS.size > SESSIONS_MAX) SESSIONS.delete(SESSIONS.keys().next().value);
  return true;
}
export function deleteSessionRecord(id) {
  if (!id) return false;
  return SESSIONS.delete(id);
}
// 正在跑的轮次（并行多会话）：runId → run。同一个会话同时只跑一轮，不同会话按设置里的上限同时跑
export const RUNS = new Map();
export const runList = () => [...RUNS.values()];
export const latestRun = () => { let r = null; for (const x of RUNS.values()) if (!r || x.startedAt >= r.startedAt) r = x; return r; };
/** 会话进了回收站之后同步调用 f(id)：清中断记录、通知界面…
 *  只在搬移提交后调用；崩溃或钩子抛错时可能重放，钩子要能重复执行。
 *  放在这里而不是 sessionops：queue 已经引用这个模块，不会绕成循环引用（#173） */
export const TRASH_HOOKS = [];
/** 唯一 TRASH_HOOKS 注册入口（幂等去重） */
export function registerTrashHook(fn) {
  if (typeof fn === "function" && !TRASH_HOOKS.includes(fn)) TRASH_HOOKS.push(fn);
}
/** 跨层共享会话变更互斥锁（L1 归属，供撤回/分叉/移动/原地恢复共享，避免 L2 反向依赖 L3 sessionops） */
export const SESSION_MUTATING = new Set();
export const isSessionMutating = (sid) => Boolean(sid && SESSION_MUTATING.has(sid));
export function tryLockSessionMutating(sid) {
  if (!sid || SESSION_MUTATING.has(sid)) return false;
  SESSION_MUTATING.add(sid);
  return true;
}
export function unlockSessionMutating(sid) {
  if (sid) SESSION_MUTATING.delete(sid);
}
export const runOfSession = (sid) => (sid && runList().find((r) => r.sessionId === sid)) || null;
let acpIdleBurstForProvider = null;
/** 注册按厂商 ID 查询 ACP 空闲冲刷是否活跃的钩子（由 acp-pool.mjs 注入，避免与 providers.mjs 成环） */
export function registerAcpIdleBurstForProvider(fn) {
  acpIdleBurstForProvider = typeof fn === "function" ? fn : null;
}
export function hasProviderAcpIdleBurst(providerId) {
  return acpIdleBurstForProvider ? Boolean(acpIdleBurstForProvider(providerId)) : false;
}
// ── 空闲轮次退休同步端口（由组装端 server.mjs 注入 queue.abortRun(live, { hold: false })，切掉 sessions -> queue 动态回边） ──
let retireIdlePort = null;
const RETIRE_IDLE_TIMEOUT_MS = 8000;
const RETIRE_IDLE_POLL_MS = 100;
const RETIRING_IDLE = new Map(); // sid -> in-flight retire promise

function makeRetireIdleError(msg, code) {
  const err = new Error(msg);
  err.code = code;
  err.status = 503;
  return err;
}

/** 同步绑定空闲轮次退休端口 `(liveRun) => boolean`；传 null 解绑（隔离测试用）。 */
export function bindRetireIdlePort(fn) {
  if (fn !== null && typeof fn !== "function") {
    throw new TypeError("session retireIdle port must be a function or null");
  }
  retireIdlePort = fn;
}

export function isRetireIdlePortBound() {
  return typeof retireIdlePort === "function";
}

/** 只剩后台任务的 idle 轮：先经组装端注入的 retireIdle 端口结束它、等待退出（最多 8 秒）并复核 RUNS 与活跃 idleBurst。
 *  真正在生成的或存在活跃 idleBurst 返回 false（调用方回 409）；缺接线或端口返回 Promise 显式抛 503，绝不静默放行。 */
export async function retireIdleSession(
  id,
  hasBurst,
  { timeoutMs = RETIRE_IDLE_TIMEOUT_MS, pollMs = RETIRE_IDLE_POLL_MS, now = Date.now } = {},
) {
  const burstActive = () => (typeof hasBurst === "function" ? Boolean(hasBurst(id)) : false);
  if (burstActive()) return false;
  const live = runOfSession(id);
  if (!live) return true;
  if (!live.idle) return false;
  const inflight = RETIRING_IDLE.get(id);
  if (inflight) {
    const ok = await inflight;
    return ok && !runOfSession(id) && !burstActive();
  }
  if (typeof retireIdlePort !== "function") {
    const err = makeRetireIdleError("session retireIdle port not bound", "SESSION_RETIRE_IDLE_UNBOUND");
    log("结束空闲轮失败：" + err.message);
    throw err;
  }
  const runRetire = (async () => {
    let retired;
    try {
      retired = retireIdlePort(live);
    } catch (e) {
      log("结束空闲轮失败：" + (e?.message || e));
      return false;
    }
    if (retired !== null && (typeof retired === "object" || typeof retired === "function") && typeof retired.then === "function") {
      const err = makeRetireIdleError("session retireIdle port must be synchronous", "SESSION_RETIRE_IDLE_ASYNC");
      log("结束空闲轮失败：" + err.message);
      throw err;
    }
    if (!retired) return !runOfSession(id) && !burstActive();
    const rawTimeout = timeoutMs === undefined ? RETIRE_IDLE_TIMEOUT_MS : Number(timeoutMs);
    const capMs = Number.isFinite(rawTimeout) ? Math.max(0, Math.min(RETIRE_IDLE_TIMEOUT_MS, rawTimeout)) : RETIRE_IDLE_TIMEOUT_MS;
    const rawPoll = pollMs === undefined ? RETIRE_IDLE_POLL_MS : Number(pollMs);
    const stepMs = Number.isFinite(rawPoll) ? Math.max(1, Math.min(capMs || 1, rawPoll)) : RETIRE_IDLE_POLL_MS;
    const until = now() + capMs;
    while (runOfSession(id) && now() < until) {
      await new Promise((r) => setTimeout(r, stepMs));
    }
    return !runOfSession(id) && !burstActive();
  })();
  RETIRING_IDLE.set(id, runRetire);
  try {
    return await runRetire;
  } finally {
    if (RETIRING_IDLE.get(id) === runRetire) RETIRING_IDLE.delete(id);
  }
}
// 同时跑几轮：每个 claude 进程要占几百 MB 内存，开多大由用户自己把握
export const MAX_PARALLEL_CAP = 16;
export const maxParallel = () => Math.max(1, Math.min(MAX_PARALLEL_CAP, Math.round(Number(SETTINGS.maxParallel)) || 3));
// 有任务在跑时落一个标记文件：HachiNeo 的冻结检测只把「跑任务时被冻」算数 ——
// 空闲时被厂商冻结器冻住无害，以前每次都记，设置页的提醒就老是弹
const RUN_FLAG = path.join(CFG.home, ".run-active");
const RUN_FLAG_LOCK = path.join(CFG.home, ".run-active.lock");
const RUN_PID = String(process.pid);
let wantOn = false;    // 想要的状态
let flagOn = null;     // 上一次确认生效的状态：写失败时与 wantOn 不同，靠定时器重试
let flagTimer = null;
let flagTries = 0;
// 真实网关进程拿到监听端口前（EADDRINUSE 注定退出的重复实例）禁止写删 .run-active 与共享运行标记（TLA-P0-2 / TLA-P1-4）。
// 单元测试（LIVE=false，直接导入子模块而不经 server.mjs）默认放行；真实网关由 server.mjs 在 listening 回调内调用 markGatewayReady()。
let gatewayReady = !LIVE;
export function isGatewayReady() { return gatewayReady; }
export function markGatewayReady() {
  if (gatewayReady) return;
  gatewayReady = true;
  runFlag(wantOn);
}

/** 标记文件的主人还活着吗。pid 被复用成别的进程时也当活着：宁可当「有任务」，也别把另一个网关的标记删了 */
function ownerAlive(pid) {
  try { process.kill(pid, 0); return true; }
  catch (e) { return e.code === "EPERM"; }
}

/** 用 O_CREAT|O_EXCL 锁文件串行化跨进程 .run-active 的读-判-删与写入，消除 readFileSync→rmSync 之间的 TOCTOU（TLA-P1-4） */
function withFlagLock(fn) {
  let fd = -1;
  for (let i = 0; i < 2; i++) {
    try {
      fd = fs.openSync(RUN_FLAG_LOCK, "wx", 0o600);
      try { fs.writeFileSync(fd, RUN_PID); } catch (e) { log(`[runs] 写入运行锁 PID 失败：${e?.message || e}`); }
      break;
    } catch (e) {
      if (e.code === "EEXIST") {
        // 陈旧锁（进程崩溃留下超过 5 秒或锁主已退出）可安全回收
        try {
          const st = fs.statSync(RUN_FLAG_LOCK);
          const owner = fs.readFileSync(RUN_FLAG_LOCK, "utf8").trim();
          const n = /^\d+$/.test(owner) ? Number(owner) : 0;
          if (Date.now() - st.mtimeMs > 5000 || (n > 0 && n !== process.pid && !ownerAlive(n))) {
            fs.rmSync(RUN_FLAG_LOCK, { force: true });
            continue;
          }
        } catch { continue; }
        return false;   // 另一个进程正在操作，交给 syncFlag 退避重试
      }
      return false;
    }
  }
  if (fd < 0) return false;
  try { return fn(); }
  finally {
    try { fs.closeSync(fd); } catch { /* 锁文件句柄释放兜底 */ }
    try { fs.rmSync(RUN_FLAG_LOCK, { force: true }); } catch (e) { if (e?.code !== "ENOENT") log(`[runs] 清理运行锁文件失败：${e?.message || e}`); }
  }
}

/** 删标记。只删自己的，或主人已经不在了的残留 —— 另一个还活着的网关（开发时手起第二个、热替换的交接间隙）
 *  写的标记不能碰：删了它，界面一划走外壳就把正在跑任务的服务停了（0.6.9 审计 13-03） */
function dropFlag() {
  if (!fs.existsSync(RUN_FLAG)) return true;   // 本来就没有，不必加锁
  return withFlagLock(() => {
    let pid = "";
    try { pid = fs.readFileSync(RUN_FLAG, "utf8").trim(); } catch { return true; }   // 本来就没有
    if (pid !== RUN_PID) {
      const n = /^\d+$/.test(pid) ? Number(pid) : 0;
      if (n > 0 && n !== process.pid && ownerAlive(n)) return true;
    }
    try { fs.rmSync(RUN_FLAG, { force: true }); return true; } catch { return false; }
  });
}

function syncFlag() {
  if (flagTimer) { clearTimeout(flagTimer); flagTimer = null; }
  if (!gatewayReady) return;
  const want = wantOn;
  const ok = want
    ? withFlagLock(() => writeAtomic(RUN_FLAG, RUN_PID, { mode: 0o600 }))
    : dropFlag();
  if (ok) { flagOn = want; flagTries = 0; return; }
  // 写不上（存储满、home 暂时不可写）：开始跑时没写上，界面一划走服务就停；跑完没删掉，服务永远不退出。
  // 退避重试到写成为止，状态又变了就按新的来（0.6.9 审计 13-03）
  flagOn = null;
  const ms = Math.min(30000, 500 * (1 << Math.min(flagTries++, 6)));
  flagTimer = setTimeout(guarded("同步 .run-active", syncFlag), ms);
}

export const runFlag = (on) => {
  on = !!on;
  if (!gatewayReady) { wantOn = on; return; }
  if (on === wantOn && flagTimer) return;   // 同一状态的重试已经排着，别每次调用都立刻重来
  wantOn = on;
  if (flagOn === wantOn && !flagTimer) return;
  syncFlag();
};
// 单元测试（LIVE=false）加载即清残留；真实网关延后到 server.listen 拿到端口后的 markGatewayReady()（TLA-P0-2 / TLA-P1-4）
if (!LIVE) runFlag(false);

// 最近真正跑过的会话。落盘保存 —— 网关重启（热替换/重开 App）后前端还能接回原来的对话。
const LAST_SESSION_FILE = path.join(CFG.home, "ccapp-last-session.json");
export let LAST_SESSION = (() => {
  try {
    const j = JSON.parse(fs.readFileSync(LAST_SESSION_FILE, "utf8"));
    if (j && j.id) return { id: String(j.id), at: Number(j.at) || 0 };
  } catch (e) { if (e?.code !== "ENOENT") log(`[runs] 读取最近会话记录失败：${e?.message || e}`); }
  return null;
})();
export function rememberSession(id) {
  if (!id) return;
  LAST_SESSION = { id: String(id), at: Date.now() };
  // 临时文件 + 换名：以前直接写目标文件，写到一半被结束就留下半截 JSON，下次启动退回欢迎页（FIND-013）
  if (!writeAtomic(LAST_SESSION_FILE, JSON.stringify(LAST_SESSION))) {
    log(`[runs] ⚠️ 写入最近会话失败: ${LAST_SESSION_FILE}`);
  }
}
export function forgetSession() {
  try { fs.rmSync(LAST_SESSION_FILE, { force: true }); } catch { return false; }
  LAST_SESSION = null;
  return true;
}
