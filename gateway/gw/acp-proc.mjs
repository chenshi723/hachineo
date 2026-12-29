// ─────────────────────────────────────────────────────────────────────
//  acp-proc.mjs —— ACP 底层 /proc 进程树、子进程活性与任务日志读取工具
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";

export const TOOL_OUT_MAX = 20000;
export const ACP_IDLE_TTL_MS = Number(process.env.CCAPP_ACP_IDLE_MS) > 0 ? Number(process.env.CCAPP_ACP_IDLE_MS) : 30 * 60e3;
/** 存在后台子代理/命令但长时间静默时的保活上限（2 小时，进程仍有 CPU/日志活动时自动续期，不硬杀） */
export const ACP_BG_IDLE_TTL_MS = Number(process.env.CCAPP_ACP_BG_IDLE_MS) > 0 ? Number(process.env.CCAPP_ACP_BG_IDLE_MS) : 2 * 3600e3;
/** 判定常驻 agy acp 进程仍在干活的日志活跃窗口（2 分钟内有 acp-server-*-<pid>.log 写入即视为活跃） */
const ACP_ACTIVE_LOG_WINDOW_MS = 2 * 60e3;
/** 空闲池探测非常驻后台 shell 任务结束的轮询周期与宽限窗（默认每 1s 探测，确认结束后静默 15s 补唤醒一次） */
export const ACP_BG_POLL_MS = Number(process.env.CCAPP_ACP_BG_POLL_MS) > 0 ? Number(process.env.CCAPP_ACP_BG_POLL_MS) : 1000;
export const ACP_BG_GRACE_MS = Number(process.env.CCAPP_ACP_BG_GRACE_MS) > 0 ? Number(process.env.CCAPP_ACP_BG_GRACE_MS) : 15000;
export const ACP_BG_TASKLOG_SETTLE_MS = 1500;


export const UUID_EXACT_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
export const UUID_IN_STR_RE = /\b([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\b/i;

export function fileUriToLocalPath(uri) {
  const s = String(uri || "").trim();
  if (!s) return null;
  if (/^file:\/\//i.test(s)) {
    const raw = s.replace(/^file:\/\//i, "");
    try { return decodeURIComponent(raw); } catch { return raw; }
  }
  return path.isAbsolute(s) ? s : null;
}

/** 从工具输出中提取首行摘要 */
export function firstLineOf(s, max = 80) {
  const line = String(s || "").split("\n").map((x) => x.trim()).find(Boolean) || "";
  return line.length > max ? line.slice(0, max - 1) + "…" : line;
}

/** 从 /proc/<parentPid>/task/<tid>/children 收集所有线程的直接子 PID；目录或 children 文件不存在时返回 null */
function readTaskChildrenPids(procDir, parentPid) {
  const taskDir = path.join(procDir, String(parentPid), "task");
  let tids;
  try { tids = fs.readdirSync(taskDir); } catch { return null; }
  const pids = new Set();
  let foundAny = false;
  for (const tid of tids) {
    if (!/^\d+$/.test(tid)) continue;
    try {
      const txt = fs.readFileSync(path.join(taskDir, tid, "children"), "utf8");
      foundAny = true;
      for (const tok of txt.trim().split(/\s+/)) {
        if (/^\d+$/.test(tok)) {
          const n = Number(tok);
          if (Number.isInteger(n) && n > 0) pids.add(n);
        }
      }
    } catch { /* 扫描 /proc task/children 期间线程可能已退出或受权限限制 */ }
  }
  return foundAny ? pids : null;
}

/** 列出常驻 agy acp 进程当前存活（非僵尸）的直接子进程：{ pid, startTicks, key, hidden? }；
 *  1) 优先读 /proc/<parentPid>/task/<tid>/children：Android hidepid=2 下不可 dump 子进程仍会出现在父进程的 children 列表中，
 *     若 /proc/<pid>/stat 不可读但重查 children 仍在，按 hidden 存活子进程保守保留，避免误判已退出；
 *  2) 不存在 task/<tid>/children 时回退扫描 /proc/<pid>/stat（不按 uid 过滤，防止 0711 / PR_SET_DUMPABLE=0 的 root 属主子进程被漏扫）；
 *  3) /proc 不可读时返回 null（保守不误判结束）。 */
export function listAcpChildren(parentPid, procDir = "/proc") {
  if (!Number.isInteger(parentPid) || parentPid <= 0) return null;
  const parseStat = (pid) => {
    const s = fs.readFileSync(path.join(procDir, String(pid), "stat"), "utf8");
    const r = s.lastIndexOf(")");
    if (r < 0) return null;
    const f = s.slice(r + 2).split(" ");
    const st = f[0];
    const ppid = Number(f[1]);
    if (ppid !== parentPid || st === "Z" || st === "X") return null;
    const startTicks = String(f[19] || "0");
    return { pid, startTicks, key: `${pid}:${startTicks}` };
  };
  const childPids = readTaskChildrenPids(procDir, parentPid);
  if (childPids !== null) {
    const kids = [];
    let recheckedPids = null;
    for (const pid of childPids) {
      try {
        const info = parseStat(pid);
        if (info) kids.push(info);
      } catch {
        // 可能是刚退出竞态，也可能是 Android hidepid=2 下不可 dump 的存活子进程：重读一次 task/*/children 确认
        if (recheckedPids === null) recheckedPids = readTaskChildrenPids(procDir, parentPid) || new Set();
        if (recheckedPids.has(pid)) {
          kids.push({ pid, startTicks: "hidden", key: `${pid}:hidden`, hidden: true });
        }
      }
    }
    return kids;
  }
  let entries;
  try { entries = fs.readdirSync(procDir); } catch { return null; }
  const kids = [];
  for (const d of entries) {
    if (!/^\d+$/.test(d)) continue;
    try {
      const info = parseStat(Number(d));
      if (info) kids.push(info);
    } catch { /* 扫描 /proc 期间进程可能已退出或无权读取 stat */ }
  }
  return kids;
}

/** 当已归属 childKey 的子进程在 /proc 枚举中缺失时（例如 Android hidepid=2 下 PR_SET_DUMPABLE=0 导致 /proc/<pid> 不可见），
 *  通过 kill(pid, 0) 复核进程是否仍在运行：成功或 EPERM 视为仍存活，仅 ESRCH 才判已退出（R2-01 P2-1）。 */
export function isPidAliveFallback(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch (e) {
    return e?.code === "EPERM";
  }
}

/** S-1（P2-1）：kill(pid, 0) 兜底前先核对 /proc/<pid>/stat 的状态与第 22 字段 starttime，防止原进程已退出、PID 被新进程复用时误判仍存活。
 *  仅当 /proc/<pid>/stat 不可读（如 hidepid=2 抛 ENOENT/EACCES/EPERM）时才回退调用 isPidAlive(pid)。 */
export function isChildKeyAliveFallback(childKey, procDir = "/proc", isPidAlive = isPidAliveFallback) {
  if (typeof childKey !== "string" || !childKey.length) return false;
  const colon = childKey.indexOf(":");
  const pid = Number(colon >= 0 ? childKey.slice(0, colon) : childKey);
  const wantTicks = colon >= 0 ? childKey.slice(colon + 1) : "";
  if (!Number.isInteger(pid) || pid <= 0) return false;
  try {
    const statStr = fs.readFileSync(path.join(procDir, String(pid), "stat"), "utf8");
    const rp = statStr.lastIndexOf(")");
    if (rp >= 0) {
      const f = statStr.slice(rp + 2).trim().split(/\s+/);
      const st = f[0];
      const gotTicks = String(f[19] || "0");
      if (st === "Z" || st === "X") return false;
      if (wantTicks && wantTicks !== "hidden" && gotTicks !== wantTicks) return false;
      return true;
    }
  } catch {
    return typeof isPidAlive === "function" ? !!isPidAlive(pid) : false;
  }
  return false;
}

/** 读取 /proc/<pid>/stat 的第 22 字段 starttime；读不到返回 "" */
export function readProcStartTicks(pid, procDir = "/proc") {
  if (!Number.isInteger(pid) || pid <= 0) return "";
  try {
    const s = fs.readFileSync(path.join(procDir, String(pid), "stat"), "utf8");
    const rp = s.lastIndexOf(")");
    if (rp < 0) return "";
    const f = s.slice(rp + 2).trim().split(/\s+/);
    if (f[0] === "Z" || f[0] === "X") return "";
    return String(f[19] || "");
  } catch {
    return "";
  }
}

// 收集 rootPid 的全部存活子孙 PID（结合 /proc/<pid>/stat 的 ppid 与 /proc/<pid>/task/<tid>/children，覆盖 hidepid=2 不可 dump 子进程）
let procDirWarned = false, acpLogDirWarned = false;
const isExpectedProcPermErr = (e) => e?.code === "ENOENT" || e?.code === "EACCES" || e?.code === "EPERM";
export function listDescendantPids(rootPid, procDir = "/proc") {
  if (!Number.isInteger(rootPid) || rootPid <= 0) return [];
  const byParent = new Map();
  let entries = [];
  try { entries = fs.readdirSync(procDir); } catch (e) { if (!procDirWarned && !isExpectedProcPermErr(e)) { procDirWarned = true; log(`[acp-proc] 读取进程目录失败：${e?.message || e}`); } }
  for (const d of entries) {
    if (!/^\d+$/.test(d)) continue;
    try {
      const s = fs.readFileSync(path.join(procDir, d, "stat"), "utf8");
      const rp = s.lastIndexOf(")");
      if (rp < 0) continue;
      const f = s.slice(rp + 2).trim().split(/\s+/);
      if (f[0] === "Z" || f[0] === "X") continue;
      const ppid = Number(f[1]);
      if (Number.isInteger(ppid) && ppid > 0) {
        let arr = byParent.get(ppid);
        if (!arr) { arr = []; byParent.set(ppid, arr); }
        arr.push(Number(d));
      }
    } catch { /* 遍历 /proc 子孙树期间进程可能已退出或无权读取 */ }
  }
  const out = [];
  const seen = new Set([rootPid]);
  const stack = [rootPid];
  while (stack.length) {
    const p = stack.pop();
    const direct = byParent.get(p) || [];
    const taskKids = readTaskChildrenPids(procDir, p);
    const merged = taskKids ? [...direct, ...taskKids] : direct;
    for (const k of merged) {
      if (!Number.isInteger(k) || k <= 0 || seen.has(k)) continue;
      seen.add(k);
      out.push(k);
      stack.push(k);
    }
  }
  return out;
}

/** 安全精准终止单个已归属 childKey（pid:startTicks）的后台 shell/daemon 子进程及其子孙树：
 *  1) 先经 isChildKeyAliveFallback 核对 starttime 防 PID 复用；
 *  2) 核验目标 pid 确实是 parentPid 的存活后代且绝非 parentPid / 网关自身；
 *  3) 先 SIGTERM 整棵子树与进程组，宽限 graceMs 后再对经 startTicks 复核仍存活的节点补 SIGKILL。 */
export function killBgChildTree(parentPid, childKey, {
  procDir = "/proc",
  graceMs = 1500,
  isPidAlive = isPidAliveFallback,
  signalFn = (p, sig) => process.kill(p, sig),
} = {}) {
  if (!Number.isInteger(parentPid) || parentPid <= 0) return false;
  if (typeof childKey !== "string" || !childKey.length) return false;
  const colon = childKey.indexOf(":");
  const pid = Number(colon >= 0 ? childKey.slice(0, colon) : childKey);
  if (!Number.isInteger(pid) || pid <= 0 || pid === parentPid || pid === process.pid) return false;
  if (!isChildKeyAliveFallback(childKey, procDir, isPidAlive)) return false;
  const ancTree = listDescendantPids(parentPid, procDir);
  if (!ancTree.includes(pid)) {
    const directKids = listAcpChildren(parentPid, procDir);
    if (!directKids || !directKids.some((c) => c.pid === pid)) return false;
  }
  const subPids = listDescendantPids(pid, procDir);
  const targets = [
    { pid, key: childKey },
    ...subPids.filter((p) => p !== parentPid && p !== process.pid).map((p) => {
      const ticks = readProcStartTicks(p, procDir);
      return { pid: p, key: ticks ? `${p}:${ticks}` : `${p}:hidden` };
    }),
  ];
  const hit = (p, sig) => {
    try { signalFn(-p, sig); } catch { /* 进程组可能不存在或已全部退出（ESRCH） */ }
    try { signalFn(p, sig); } catch { /* 目标子进程可能已提前退出（ESRCH） */ }
  };
  for (const t of targets) hit(t.pid, "SIGTERM");
  if (graceMs > 0) {
    const timer = setTimeout(() => {
      for (const t of targets) {
        if (isChildKeyAliveFallback(t.key, procDir, isPidAlive)) hit(t.pid, "SIGKILL");
      }
    }, graceMs);
    timer.unref?.();
  }
  return true;
}

/** 扫描 agy 会话的 .system_generated/tasks/task-<N>.log（轻量仅 stat，不读内容） */
export function scanAcpTaskLogs(sessionId, brainDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain"), sinceMs = 0) {
  if (!sessionId || !brainDir) return [];
  const taskDir = path.join(brainDir, String(sessionId), ".system_generated", "tasks");
  let names;
  try { names = fs.readdirSync(taskDir); } catch { return []; }
  const out = [];
  for (const name of names) {
    const m = /^task-(\d+)\.log$/.exec(name);
    if (!m) continue;
    const logPath = path.join(taskDir, name);
    try {
      const st = fs.statSync(logPath);
      if (!st.isFile()) continue;
      if (sinceMs > 0 && st.mtimeMs < sinceMs - 2000) continue;
      const shortId = `task-${m[1]}`;
      out.push({
        num: Number(m[1]),
        shortId,
        fullId: `${sessionId}/${shortId}`,
        logPath,
        size: st.size,
        mtimeMs: st.mtimeMs,
      });
    } catch { /* 任务日志扫描期间可能被轮转或删除 */ }
  }
  out.sort((a, b) => a.num - b.num);
  return out;
}

/** 轻量读取后台任务日志文件末尾最多 maxBytes 字节，并折叠 \r 进度覆盖行，避免大日志 OOM 与界面乱码 */
export function readTaskLogTail(logPath, maxBytes = 4096) {
  if (!logPath || typeof logPath !== "string") return "";
  let st;
  try { st = fs.statSync(logPath); } catch { return ""; }
  if (!st.isFile() || st.size <= 0) return "";
  const cap = Math.max(256, Math.min(Number(maxBytes) || 4096, 32768));
  const offset = st.size > cap ? st.size - cap : 0;
  const len = st.size - offset;
  let fd = null;
  let raw = "";
  try {
    fd = fs.openSync(logPath, "r");
    const buf = Buffer.allocUnsafe(len);
    const n = fs.readSync(fd, buf, 0, len, offset);
    raw = buf.subarray(0, n).toString("utf8");
  } catch {
    return "";
  } finally {
    if (fd !== null) try { fs.closeSync(fd); } catch { /* 只读日志文件描述符释放兜底 */ }
  }
  const norm = raw.replace(/\r\n/g, "\n");
  let lines = norm.split("\n");
  if (offset > 0 && lines.length > 1) lines = lines.slice(1);
  // 折叠同一行内由 \r 覆盖刷新的进度条（如 git Receiving objects），只保留最后一段非空内容
  const clean = lines.map((line) => {
    if (!line.includes("\r")) return line;
    const segs = line.split("\r").map((s) => s.trimEnd()).filter(Boolean);
    return segs.length ? segs[segs.length - 1] : "";
  });
  const text = clean.join("\n").trim();
  return offset > 0 && text ? `…\n${text}` : text;
}

/** 轻量读取会话 transcript.jsonl 尾部（最多 maxBytes），提取 task-<N> → Task Description 精确映射，
 *  用于同轮并发多个 run_command / run_workflow 时零误绑匹配各自的工具卡。 */
export function readAcpTaskDescriptions(sessionId, brainDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain"), maxBytes = 262144) {
  const out = new Map();
  if (!sessionId || !brainDir) return out;
  const tp = path.join(brainDir, String(sessionId), ".system_generated", "logs", "transcript.jsonl");
  let st;
  try { st = fs.statSync(tp); } catch { return out; }
  if (!st.isFile() || st.size <= 0) return out;
  const cap = Math.max(4096, Math.min(Number(maxBytes) || 262144, 524288));
  const offset = st.size > cap ? st.size - cap : 0;
  const len = st.size - offset;
  let fd = null;
  let raw = "";
  try {
    fd = fs.openSync(tp, "r");
    const buf = Buffer.allocUnsafe(len);
    const n = fs.readSync(fd, buf, 0, len, offset);
    raw = buf.subarray(0, n).toString("utf8");
  } catch {
    return out;
  } finally {
    if (fd !== null) try { fs.closeSync(fd); } catch { /* transcript 只读文件描述符释放兜底 */ }
  }
  const lines = raw.split("\n");
  for (let i = offset > 0 && lines.length > 1 ? 1 : 0; i < lines.length; i++) {
    const line = lines[i];
    if (!line || !line.includes("task-")) continue;
    try {
      const obj = JSON.parse(line);
      const c = typeof obj?.content === "string" ? obj.content : "";
      if (!c) continue;
      // 兼容多行 CommandLine 的 Task Description（直到 Task logs are available at: / Command output: / 结尾）
      const m = /task id:\s*(?:[^\s/]+\/)?(task-\d+)\r?\nTask Description:\s*([\s\S]*?)(?:\r?\n(?:Task logs are available at:|Command output:|Log output:|Status:)|$)/i.exec(c);
      if (m && m[2].trim()) out.set(m[1], m[2].trim());
    } catch { /* 跳过尾部截断首行或正在刷盘的半行 JSON */ }
  }
  return out;
}

/** 非常驻后台 shell 任务结束或停止时，向关联前端工具卡补发 sub_done 收口「后台运行」状态 */
export function emitShellSubDone(item, status, emitFn) {
  if (!item || !item.toolId || item.type !== "shell") return;
  emitFn?.({ type: "sub_done", parent: item.toolId, status: status || "completed" });
}


/** 探测 agy acp 非常驻后台 shell 任务是否仍在运行：
 *  1) 存在无归属 shell（childKey === null）时严格 fail-closed 返回 active；
 *  2) 只要有任一任务归属的子进程仍在存活集合（或经 isChildKeyAliveFallback 核验仍存活），或存在非 daemon 的存活子进程，即视为仍在执行，绝不误触发；
 *  3) 全部非 daemon 子进程退出后，再核对对应 task-<N>.log 是否仍在 1.5s 内刷盘，确认落稳后才进入宽限窗。 */
export function acpBgShellActive(parentPid, {
  daemonChildKeys = null,
  sessionId = "",
  tasks = [],
  now = Date.now(),
  procDir = "/proc",
  brainDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain"),
  logSettleMs = ACP_BG_TASKLOG_SETTLE_MS,
  isPidAlive = isPidAliveFallback,
} = {}) {
  if (!Number.isInteger(parentPid) || parentPid <= 0) return { active: true, reason: "no-pid" };
  if (Array.isArray(tasks) && tasks.some((t) => t && t.childKey === null)) {
    return { active: true, reason: "unattributed" };
  }
  const kids = listAcpChildren(parentPid, procDir);
  if (kids === null) return { active: true, reason: "no-proc" };
  const liveKeys = new Set(kids.map((c) => c.key));
  if (Array.isArray(tasks) && tasks.some((t) => typeof t?.childKey === "string" && t.childKey.length > 0 && liveKeys.has(t.childKey))) {
    return { active: true, reason: "task-child", children: kids.filter((c) => tasks.some((t) => t?.childKey === c.key)) };
  }
  if (Array.isArray(tasks) && typeof isPidAlive === "function") {
    for (const t of tasks) {
      if (typeof t?.childKey !== "string" || !t.childKey.length) continue;
      if (isChildKeyAliveFallback(t.childKey, procDir, isPidAlive)) {
        const pid = Number(t.childKey.split(":")[0]);
        return { active: true, reason: "hidden-kill0-alive", pid };
      }
    }
  }
  const nonDaemon = daemonChildKeys?.size ? kids.filter((c) => !daemonChildKeys.has(c.key)) : kids;
  if (nonDaemon.length > 0) return { active: true, reason: "child", children: nonDaemon };
  if (sessionId && brainDir && logSettleMs > 0 && Array.isArray(tasks) && tasks.length) {
    const taskDir = path.join(brainDir, String(sessionId), ".system_generated", "tasks");
    for (const t of tasks) {
      const shortId = String(t?.id || "").split("/").pop();
      if (!/^task-\d+$/.test(shortId)) continue;
      try {
        const st = fs.statSync(path.join(taskDir, `${shortId}.log`));
        if (now - st.mtimeMs < logSettleMs) return { active: true, reason: "task-log" };
      } catch { /* 任务日志尚未生成或已清理，不视为活跃 */ }
    }
  }
  return { active: false, reason: "gone" };
}
/** 读取 /proc/<pid>/stat 的用户态+内核态 CPU 滴答总和；读不到返回 -1 */
export function readProcCpuTicks(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return -1;
  try {
    const s = fs.readFileSync(`/proc/${pid}/stat`, "utf8");
    const r = s.lastIndexOf(")");
    if (r < 0) return -1;
    const f = s.slice(r + 2).split(" ");
    const utime = Number(f[11]), stime = Number(f[12]);
    return Number.isFinite(utime) && Number.isFinite(stime) ? utime + stime : -1;
  } catch { return -1; }
}
/** 探测常驻 agy acp 进程在“看似空闲”期间是否仍在执行后台子代理/工作流/工具：
 *  子代理运行期间不会给父 ACP 流发 session/update，entry.lastUsed 纹丝不动；
 *  但 agy 进程本身会持续消耗 CPU 并刷新 ~/.gemini/antigravity-cli/log/acp-server-*-<pid>.log。
 *  两者任一活跃就说明绝不能空闲回收，防止误杀运行中的子代理导致 Server restart。 */
export function acpChildActive(pid, prevCpuTicks = -1, now = Date.now(), logDir = path.join(CFG.home, ".gemini", "antigravity-cli", "log")) {
  const cpuTicks = readProcCpuTicks(pid);
  if (prevCpuTicks >= 0 && cpuTicks >= 0 && cpuTicks - prevCpuTicks >= 5) {
    return { active: true, cpuTicks, reason: "cpu" };
  }
  if (Number.isInteger(pid) && pid > 0 && logDir) {
    try {
      const suffix = `-${pid}.log`;
      for (const f of fs.readdirSync(logDir)) {
        if (!f.startsWith("acp-server-") || !f.endsWith(suffix)) continue;
        const st = fs.statSync(path.join(logDir, f));
        if (now - st.mtimeMs < ACP_ACTIVE_LOG_WINDOW_MS) {
          return { active: true, cpuTicks, reason: "log" };
        }
      }
    } catch (e) { if (!acpLogDirWarned && !isExpectedProcPermErr(e)) { acpLogDirWarned = true; log(`[acp-proc] 扫描 ACP 活跃日志目录失败：${e?.message || e}`); } }
  }
  return { active: false, cpuTicks, reason: "" };
}

/** 读取指定进程及其全部存活子孙树的累计 CPU 滴答（含 utime/stime/cutime/cstime），读不到返回 -1 */
export function readSubtreeCpuTicks(rootPid, procDir = "/proc") {
  if (!Number.isInteger(rootPid) || rootPid <= 0) return -1;
  const readOne = (pid) => {
    try {
      const s = fs.readFileSync(path.join(procDir, String(pid), "stat"), "utf8");
      const r = s.lastIndexOf(")");
      if (r < 0) return -1;
      const f = s.slice(r + 2).trim().split(/\s+/);
      if (f[0] === "Z" || f[0] === "X") return -1;
      const ut = Number(f[11]), st = Number(f[12]);
      const cut = Number(f[13]) || 0, cst = Number(f[14]) || 0;
      return Number.isFinite(ut) && Number.isFinite(st) ? ut + st + cut + cst : -1;
    } catch { return -1; }
  };
  let total = 0, readable = false;
  for (const p of [rootPid, ...listDescendantPids(rootPid, procDir)]) {
    const t = readOne(p);
    if (t >= 0) { total += t; readable = true; }
  }
  return readable ? total : -1;
}

/** 为 send_message 目标子代理快照 transcript.jsonl 基线（start 或首次带 Recipient 的 update 时抓取，防快完工死锁） */
export function snapshotSendMessageBaseline(tool, state, rawTo) {
  if (!tool || tool._resumeBaseline || !state) return null;
  const target = String(rawTo || "").trim();
  if (!target) return null;
  const selfLower = String(state.sessionId || "").trim().toLowerCase();
  const targetLower = target.toLowerCase();
  if (selfLower && targetLower === selfLower) return null;
  const agents = state.acpAgents, byConv = state.acpAgentsByConv;
  const byConvHit = byConv?.get(target) || (byConv ? [...byConv.entries()].find(([k]) => k.toLowerCase() === targetLower)?.[1] : null);
  const rec = agents?.get(byConvHit || target) || (agents ? [...agents.values()].find((r) => r?.convId && r.convId.toLowerCase() === targetLower) : null);
  const convId = rec?.convId || (UUID_EXACT_RE.test(target) ? target : "");
  if (selfLower && convId && convId.toLowerCase() === selfLower) return null;
  const brainRoot = state.brainDir || path.join(CFG.home, ".gemini", "antigravity-cli", "brain");
  const lp = rec?.logPath || (convId && UUID_EXACT_RE.test(convId) && brainRoot
    ? path.join(brainRoot, convId, ".system_generated", "logs", "transcript.jsonl")
    : null);
  const base = { at: Date.now(), size: -1, mtimeMs: 0, logPath: lp };
  if (lp) {
    try {
      const st = fs.statSync(lp);
      if (st.isFile()) { base.size = st.size; base.mtimeMs = st.mtimeMs; }
    } catch { /* 目标转录本尚未落盘，保留 size=-1 清除陈旧基线 */ }
  }
  tool._resumeBaseline = base;
  return base;
}

export function isTranscriptInboundMsg(ev) {
  if (!ev || typeof ev !== "object") return false;
  if (ev.source === "USER_EXPLICIT" || ev.type === "USER_INPUT") return true;
  const isSys = ev.source === "SYSTEM" || ev.type === "SYSTEM_MESSAGE" || ev.source === "SYSTEM_MESSAGE";
  if (isSys) {
    const txt = typeof ev.content === "string" ? ev.content : JSON.stringify(ev);
    if (txt.includes("[Message]")) return true;
  }
  return false;
}

/** 自适应读取 transcript.jsonl 尾部（64KB -> 256KB -> 2MB），确保捕获实质非 CHECKPOINT 帧与入站边界，并识别未写完的尾部半行 */
export function readTranscriptTail(logPath, { caps = [64 * 1024, 256 * 1024, 2 * 1024 * 1024] } = {}) {
  let st;
  try { st = fs.statSync(logPath); } catch { return null; }
  if (!st.isFile() || st.size <= 0) return null;
  let fd = null, parsed = [], hasIncompleteTail = false;
  try {
    fd = fs.openSync(logPath, "r");
    for (let ci = 0; ci < caps.length; ci++) {
      const cap = caps[ci];
      const offset = st.size > cap ? st.size - cap : 0;
      const len = st.size - offset;
      const buf = Buffer.allocUnsafe(len);
      const n = fs.readSync(fd, buf, 0, len, offset);
      const tail = buf.subarray(0, n).toString("utf8");
      const rawLines = tail.split(/\r?\n/);
      let lastNonEmpty = rawLines.length - 1;
      while (lastNonEmpty >= 0 && !rawLines[lastNonEmpty].trim()) lastNonEmpty--;
      parsed = [];
      hasIncompleteTail = false;
      const startIdx = offset > 0 ? 1 : 0;
      for (let i = startIdx; i < rawLines.length; i++) {
        const s = rawLines[i].trim();
        if (!s) continue;
        try {
          const obj = JSON.parse(s);
          if (obj && typeof obj === "object") parsed.push(obj);
          else if (i === lastNonEmpty) hasIncompleteTail = true;
        } catch {
          if (i === lastNonEmpty) hasIncompleteTail = true;
        }
      }
      if (lastNonEmpty === 0 && offset > 0 && ci === caps.length - 1) {
        if (!/\r?\n\s*$/.test(tail) && !rawLines[0].trim().endsWith("}")) hasIncompleteTail = true;
      }
      if (hasIncompleteTail || offset === 0) break;
      const hasSub = parsed.some((ev) => ev && !(ev.type === "CHECKPOINT" && ev.source === "SYSTEM"));
      const hasInb = parsed.some((ev) => isTranscriptInboundMsg(ev));
      if (hasSub && hasInb) break;
    }
  } catch {
    return { st, parsed: [], hasIncompleteTail: false };
  } finally {
    if (fd !== null) try { fs.closeSync(fd); } catch { /* 关闭只读 fd 失败可忽略 */ }
  }
  return { st, parsed, hasIncompleteTail };
}

const INVOKE_ERR_TEXT_RE = /(?:^|\b)(?:error|failed|denied|rejected|disallowed|forbidden|invalid|unknown|cannot|unable|cancell?ed)\b/i;

/** 统计本轮 turnSteps 中因工具报错（无 conversationId）而未生成子代理的 invoke_subagent 调用次数，防止误判永久挂起 */
export function countFailedInvokeSubagents(turnSteps) {
  if (!Array.isArray(turnSteps) || !turnSteps.length) return 0;
  let totalFailed = 0;
  for (let si = 0; si < turnSteps.length; si++) {
    const step = turnSteps[si];
    if (step?.type !== "PLANNER_RESPONSE" || !Array.isArray(step.tool_calls)) continue;
    if (step.tool_calls.some((tc) => String(tc?.name || "").trim().toLowerCase() === "manage_subagents"
      && String((tc?.args || tc?.arguments || {}).Action ?? "").replace(/^"|"$/g, "").trim().toLowerCase() === "kill_all")) {
      totalFailed = 0;
    }
    const invokeCalls = step.tool_calls.filter((tc) => String(tc?.name || "").trim().toLowerCase() === "invoke_subagent");
    if (!invokeCalls.length) continue;
    const idOf = (x) => String(x?.id || x?.tool_call_id || x?.toolCallId || x?.call_id || "").trim();
    const invokeIds = new Set(invokeCalls.map(idOf).filter(Boolean));
    const otherIds = new Set(step.tool_calls.filter((tc) => String(tc?.name || "").trim().toLowerCase() !== "invoke_subagent").map(idOf).filter(Boolean));
    let spawned = 0, failed = 0;
    for (let j = si + 1; j < turnSteps.length; j++) {
      const st = turnSteps[j];
      if (!st || st.type === "CHECKPOINT" || st.type === "SYSTEM_MESSAGE") continue;
      if (st.type === "PLANNER_RESPONSE") break;
      const resId = idOf(st);
      if (resId && otherIds.has(resId) && !invokeIds.has(resId)) continue;
      const raw = typeof st.content === "string" ? st.content : (typeof st.output === "string" ? st.output : "");
      if (raw && /Created the following subagent|logAbsoluteUri/i.test(raw) && /"conversationId"\s*:\s*"[0-9a-f-]{36}"/i.test(raw)) {
        spawned += (raw.match(/"conversationId"\s*:\s*"[0-9a-f-]{36}"/gi) || []).length;
        continue;
      }
      const isErr = st.is_error === true || st.isError === true
        || /^(?:error|failed|cancell?ed)$/i.test(String(st.status || ""))
        || (raw && INVOKE_ERR_TEXT_RE.test(raw));
      if (isErr && (!invokeIds.size || !resId || invokeIds.has(resId))) failed++;
    }
    totalFailed += Math.min(failed, Math.max(0, invokeCalls.length - spawned));
  }
  return totalFailed;
}
