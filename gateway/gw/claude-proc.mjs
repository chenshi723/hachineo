// ─────────────────────────────────────────────────────────────────────
//  claude-proc.mjs —— 运行子进程树遍历、按 runId 清理与孤儿进程回收（L1 层）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS, PREFIX, log } from "./config.mjs";
import { readCodexLocalMeta } from "./engine-catalog.mjs";

/** 进程启动时刻（开机后的滴答，/proc/<pid>/stat 第 22 项）；读不到 null */
function startTicks(pid, st) {
  try { st ??= fs.readFileSync("/proc/" + pid + "/stat", "utf8"); return +st.slice(st.lastIndexOf(")") + 2).split(" ")[19]; } catch { return null; }
}

/** pid 的直接子进程，按 /proc/<pid>/task/<tid>/children 列（看得见 pid 才读得到；列出来的子进程本身看不见也照样列） */
export function childrenOf(pid) {
  const out = [];
  let tids = [];
  try { tids = fs.readdirSync(`/proc/${pid}/task`); } catch { return out; }
  for (const t of tids) {
    try {
      for (const x of fs.readFileSync(`/proc/${pid}/task/${t}/children`, "utf8").split(/\s+/)) {
        if (/^\d+$/.test(x)) out.push(+x);
      }
    } catch { /* 扫描期间线程或 children 节点已退出 */ }
  }
  return out;
}

/** root 的全部子孙 pid（读 /proc/<pid>/stat 的第 4 列 ppid）。
 *  发行版里子进程不可转储（libccnodump.so），/proc 里看不见它：经 children 文件补上这一环，它下面的子孙照样找得到 */
export function descendants(root) {
  const kids = new Map();
  let names = [];
  try { names = fs.readdirSync("/proc"); } catch { return []; }
  for (const n of names) {
    if (!/^\d+$/.test(n)) continue;
    let st;
    try { st = fs.readFileSync(`/proc/${n}/stat`, "utf8"); } catch { continue; }
    const f = st.slice(st.lastIndexOf(")") + 2).split(" ");
    const ppid = +f[1];
    if (!kids.has(ppid)) kids.set(ppid, []);
    kids.get(ppid).push(+n);
  }
  const out = [], stack = [root], seen = new Set([root]);
  while (stack.length) {
    const p = stack.pop();
    for (const k of [...(kids.get(p) || []), ...childrenOf(p)]) if (!seen.has(k)) { seen.add(k); out.push(k); stack.push(k); }
  }
  return out;
}

export function killTree(child) {
  if (!child || !child.pid) return;
  const tree = descendants(child.pid);
  if (child.claudePid > 0 && child.claudePid !== child.pid) {
    for (const p of [child.claudePid, ...descendants(child.claudePid)]) if (!tree.includes(p)) tree.push(p);
  }
  try { process.kill(-child.pid, "SIGKILL"); } catch { try { child.kill("SIGKILL"); } catch { /* 主进程已退出 */ } }
  for (const p of tree) {
    try { process.kill(-p, "SIGKILL"); } catch { /* 子进程组已退出 */ }
    try { process.kill(p, "SIGKILL"); } catch { /* 子进程已退出 */ }
  }
}

/** 显式取消一轮时，清掉这一轮用 setsid / nohup 双 fork 脱出去、已经不在进程树里的后代（FIND-044）。 */
export function killRunProcs(runId, sinceTicks = null, { excludePids = null, signal = "SIGKILL" } = {}) {
  if (runId == null || runId === "") return 0;
  const uid = process.getuid?.();
  if (uid == null) return 0;
  const statF = (pid) => { try { const s = fs.readFileSync(`/proc/${pid}/stat`, "utf8"); return s.slice(s.lastIndexOf(")") + 2).split(" "); } catch { /* 已退出 */ return null; } };
  const self = new Set(), protPgids = new Set();
  const addProt = (p) => { self.add(p); if (p > 1) protPgids.add(p); const f = statF(p); if (f && +f[2] > 1) protPgids.add(+f[2]); return f; };
  for (let p = process.pid, i = 0; p > 1 && i < 64; i++) { const f = addProt(p); if (!f) break; p = +f[1]; }
  if (excludePids) for (const ep of excludePids) if (Number.isInteger(ep) && ep > 0) addProt(ep);
  let names = [];
  try { names = fs.readdirSync("/proc"); } catch { return 0; }
  const victims = [];
  for (const n of names) {
    if (!/^\d+$/.test(n)) continue;
    const pid = +n;
    if (self.has(pid)) continue;
    try {
      if (fs.statSync("/proc/" + n).uid !== uid) continue;
      const env = "\0" + fs.readFileSync(`/proc/${n}/environ`, "latin1");
      if (!env.includes("\0CCAPP_RUN_ID=" + runId + "\0") || !env.includes("\0CCAPP_RUN=1\0")) continue;
      const t = startTicks(pid, fs.readFileSync(`/proc/${n}/stat`, "utf8"));
      if (sinceTicks != null && (t == null || !Number.isFinite(t) || t < +sinceTicks)) continue;
      victims.push(pid);
    } catch { /* 扫描期间进程已退出或 environ 不可读 */ }
  }
  const hit = (p) => {
    if (self.has(p)) return;
    const f = statF(p), g = f ? +f[2] : 0;
    if (g > 1 && !protPgids.has(g)) { try { process.kill(-g, signal); } catch { /* 进程组已退出 */ } }
    try { process.kill(p, signal); } catch { /* 进程已退出 */ }
  };
  for (const pid of victims) { const tree = descendants(pid); hit(pid); for (const p of tree) hit(p); }
  return victims.length;
}

function isOrphanTarget(env, cmd, codexBin) {
  if (env.includes("\0CCAPP_RUN=1\0")) return true;
  if (PATHS.agy && cmd.includes(PATHS.agy)) return true;
  const cmdLine = cmd.replace(/\0/g, " ").trim();
  if (/(?:^|\/|\s)codex(?:\s|$)/.test(cmdLine) && /\bapp-server\b/.test(cmdLine)) return true;
  if (codexBin && cmd.includes(codexBin)) return true;
  if (env.includes("\0CCAPP_RUN_ID=") && /\bcodex\b/.test(cmdLine)) return true;
  return false;
}

export function reapOrphans({ procDir = "/proc", uid = process.getuid(), killFn = null, force = false } = {}) {
  if (procDir === "/proc" && !PREFIX && !force) return [];
  const victims = [], codexBin = readCodexLocalMeta(CFG.home)?.binPath || "";
  const doKill = killFn || ((p, sig) => process.kill(p, sig));
  let names = [];
  try { names = fs.readdirSync(procDir); } catch { /* procfs 不可读时跳过 */ return victims; }
  for (const n of names) {
    if (!/^\d+$/.test(n) || +n === process.pid) continue;
    try {
      const pDir = path.join(procDir, n);
      if (procDir === "/proc" && fs.statSync(pDir).uid !== uid) continue;
      const st = fs.readFileSync(path.join(pDir, "stat"), "utf8");
      if (+st.slice(st.lastIndexOf(")") + 2).split(" ")[1] !== 1) continue;
      const env = "\0" + fs.readFileSync(path.join(pDir, "environ"), "latin1");
      const cmd = fs.readFileSync(path.join(pDir, "cmdline"), "utf8");
      if (!isOrphanTarget(env, cmd, codexBin)) continue;
      const gw = +(/\0CCAPP_GW_PID=(\d+)\0/.exec(env) || [])[1];
      const readTicks = (pid, rawSt) => {
        try { const s = rawSt || fs.readFileSync(path.join(procDir, String(pid), "stat"), "utf8"); const v = +s.slice(s.lastIndexOf(")") + 2).split(" ")[19]; return Number.isFinite(v) ? v : null; }
        catch { /* 进程已退出 */ return null; }
      };
      const t0 = gw ? (procDir === "/proc" ? startTicks(gw) : readTicks(gw)) : null;
      if (t0 != null && t0 <= (procDir === "/proc" ? startTicks(+n, st) : readTicks(+n, st))) continue;
      if (gw === process.pid && t0 == null) continue;
      victims.push([+n, cmd.replace(/\0/g, " ").trim().slice(0, 80)]);
    } catch { /* 瞬态进程退出忽略 */ }
  }
  for (const [pid, cmd] of victims) {
    const tree = procDir === "/proc" ? descendants(pid) : [];
    try { doKill(-pid, "SIGKILL"); } catch { /* 进程组可能已退出 */ }
    try { doKill(pid, "SIGKILL"); } catch { /* 进程可能已退出 */ }
    for (const p of tree) {
      try { doKill(-p, "SIGKILL"); } catch { /* 子进程组已退出 */ }
      try { doKill(p, "SIGKILL"); } catch { /* 子进程已退出 */ }
    }
    log(`  清掉上一任留下的孤儿 pid=${pid}（连子孙 ${tree.length} 个）：${cmd}`);
  }
  return victims;
}
