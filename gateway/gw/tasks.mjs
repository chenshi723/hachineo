import fs from "node:fs";
import path from "node:path";
import { CFG, LIVE } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { RUNS } from "./runs.mjs";
import { publish } from "./bus.mjs";
import { getEngineName } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";

const SID_RE = /^(?!\.{1,2}$)[A-Za-z0-9._-]{1,200}$/;

// 任务清单（TaskCreate / TaskUpdate）：AGY 存在 ~/.claude/tasks/<会话号>/<编号>.json，Codex 存在 ~/.codex/tasks/<会话号>/<编号>.json
export function tasksDir() {
  const prof = engineProfile(getEngineName());
  if (prof.isCodex) {
    const codexHome = process.env.CODEX_HOME || path.join(CFG.home, prof.cmdScopeSubdir);
    return path.join(codexHome, prof.tasksSubdir);
  }
  return path.join(CFG.home, prof.cmdScopeSubdir, prof.tasksSubdir);
}

export function tasksOf(sid) {
  // F-3：ACP/Codex 会话号不保证是 UUID（agy-sess-…/sess-… 均可），只按会话号形状放行（与 SID_RE 同口径，防目录穿越）
  if (!sid || !SID_RE.test(sid)) return null;
  const d = path.join(tasksDir(), sid);
  let names; try { names = fs.readdirSync(d).filter((n) => /^\d+\.json$/.test(n)); } catch { /* 会话尚无任务目录 */ return null; }
  const list = [];
  for (const n of names) {
    try {
      const t = JSON.parse(fs.readFileSync(path.join(d, n), "utf8"));
      if (!t || t.status === "deleted") continue;
      list.push({
        id: String(t.id || n.replace(".json", "")),
        subject: String(t.subject || "").slice(0, 200),
        status: t.status || "pending",
        active: t.activeForm ? String(t.activeForm).slice(0, 200) : "",
        blocked: Array.isArray(t.blockedBy) && t.blockedBy.length ? t.blockedBy.map(String) : undefined,
      });
    } catch { /* 单条损坏任务 JSON 跳过 */ }
  }
  if (!list.length) return null;
  list.sort((x, y) => (Number(x.id) || 0) - (Number(y.id) || 0));
  return list.slice(0, 60);
}

/** 写入会话任务清单（按引擎落盘 ~/.codex/tasks 或 ~/.claude/tasks，并同步广播变更） */
export function writeTasks(sid, items = []) {
  if (!sid || !SID_RE.test(sid)) return false;
  const d = path.join(tasksDir(), sid);
  const rows = Array.isArray(items) ? items.filter((x) => x && x.status !== "deleted").slice(0, 60) : [];
  fs.mkdirSync(d, { recursive: true });
  const keep = new Set();
  for (let i = 0; i < rows.length; i++) {
    const it = rows[i];
    const numId = /^\d+$/.test(String(it.id ?? "")) ? String(it.id) : String(i + 1);
    const fname = `${numId}.json`;
    keep.add(fname);
    const payload = {
      id: numId,
      subject: String(it.subject || it.step || "").slice(0, 200),
      status: String(it.status || "pending"),
      ...(it.activeForm || it.active ? { activeForm: String(it.activeForm || it.active).slice(0, 200) } : {}),
      ...(Array.isArray(it.blockedBy || it.blocked) && (it.blockedBy || it.blocked).length ? { blockedBy: (it.blockedBy || it.blocked).map(String) } : {}),
    };
    const fp = path.join(d, fname), tmp = `${fp}.tmp-${process.pid}`;
    fs.writeFileSync(tmp, JSON.stringify(payload, null, 2) + "\n", { mode: 0o600 });
    fs.renameSync(tmp, fp);
  }
  try {
    for (const n of fs.readdirSync(d)) {
      if (/^\d+\.json$/.test(n) && !keep.has(n)) {
        try { fs.unlinkSync(path.join(d, n)); } catch { /* 清理过期任务文件失败忽略 */ }
      }
    }
  } catch { /* 目录清理异常忽略 */ }
  tasksCheck(sid);
  return true;
}

const TASKS_SEEN = new Map();
export function forgetTasksSeen(sid) { if (sid) TASKS_SEEN.delete(sid); }
export function tasksCheck(sid) {
  if (!sid) return;
  const t = tasksOf(sid), j = JSON.stringify(t);
  if ((TASKS_SEEN.get(sid) ?? "null") === j) return;
  TASKS_SEEN.set(sid, j);
  if (TASKS_SEEN.size > 200) TASKS_SEEN.delete(TASKS_SEEN.keys().next().value);
  publish({ type: "tasks", sessionId: sid, tasks: t });
}

let tasksWatchTimer = null;
export function stopTasksWatch() {
  if (tasksWatchTimer) { clearInterval(tasksWatchTimer); tasksWatchTimer = null; }
}
export function startTasksWatch({ force = false } = {}) {
  if (tasksWatchTimer || (!force && !LIVE)) return false;
  tasksWatchTimer = setInterval(() => {
    for (const r of [...RUNS.values()]) tasksCheck(r.sessionId);
  }, 4000);
  tasksWatchTimer.unref?.();
  return true;
}
onShutdown("任务清单巡检", stopTasksWatch);
