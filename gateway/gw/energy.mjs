// ─────────────────────────────────────────────────────────────────────
//  energy.mjs —— 本应用耗电统计采样、报表生成与 LIVE 单计时器生命周期所有者
//  说明：
//   - 独占 ccapp-energy.json 状态与单计时器采样生命周期（订阅/取消/重启/关机清理）；
//   - 仅向下调用 device-ops.mjs 的 privCall，绝不接管或再导出设备命令；
//   - 绝不反向依赖 usage.mjs / agy-usage.mjs / devside.mjs / http.mjs。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn } from "node:child_process";
import { CFG, HERE, PREFIX, tz } from "./config.mjs";
import { killTree, toolEnv } from "./claude.mjs";
import { privCall } from "./device-ops.mjs";
import { isObj, loadState, saveState } from "./statefile.mjs";
import { onShutdown } from "./crashguard.mjs";

// 应用身份能直接量的只有自己进程的 CPU 时间（/proc/<pid>/stat，同 uid 的进程才看得见）；
// 电量、充电、亮屏和前台时长由 Java（Battery.java，经 Priv 套接字 op=battery）给，开发端没有这一层就只记 CPU。
// 每 5 分钟采一次，按「小时」「天」两级桶存（8 天 / 120 天），周由天现算。
// 系统自己的估算（dumpsys batterystats，按电源模型折成 mAh）要 Shizuku，只在用户点了才查一次 —— 那条命令本身就不轻。
const ENERGY_FILE = path.join(CFG.home, ".cache", "ccapp-energy.json");
export const ENERGY_STEP = 5 * 60e3;
export const ENERGY_HOUR = 3600e3;
const INITIAL_SAMPLE_DELAY_MS = 20e3;
const MY_UID = process.getuid();
const CLK_TCK = 100;   // 安卓内核一律 100

export const energyDefault = () => ({ v: 1, last: null, hours: {}, days: {}, levels: [], sys: null });

// hours/days/levels 形状坏会让采样永久静默失败、/api/energy 500（200-5-04）：按形状规整，坏的留底
export const energyShape = (j) => {
  if (!isObj(j)) return undefined;
  const e = { ...j };
  for (const k of ["hours", "days"]) {
    if (e[k] !== undefined && !isObj(e[k])) return undefined;
    e[k] = e[k] || {};
  }
  if (!Array.isArray(e.levels)) return undefined;
  e.levels = e.levels.filter((x) => Array.isArray(x) && x.length >= 3 && Number.isFinite(+x[0]));
  return e;
};

export const energyDayKey = (ts) => {
  const d = new Date(ts);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
};

// 用本地分/秒/毫秒反推这一小时的真实起点：回拨的重复小时里，setMinutes(0) 会选到第一次的那一小时，
// 第二次 02:30 算出 00:00Z 而不是 01:00Z，h+1h 落在 t 之前，energySpread 的游标会倒退甚至卡死（#119-1）
export const energyHourStart = (ts) => {
  const d = new Date(ts);
  return ts - (d.getMinutes() * 60 + d.getSeconds()) * 1000 - d.getMilliseconds();
};

/** 本 uid 所有进程：pid → [启动时刻(tick), 自身+已回收子进程的 CPU(tick), ppid] */
function defaultReadProcs() {
  const pids = {};
  let total = 0;
  let dirs = [];
  try { dirs = fs.readdirSync("/proc"); } catch { /* 非 procfs 环境降级为空样本 */ return { pids, total }; }
  for (const d of dirs) {
    if (!/^\d+$/.test(d)) continue;
    try {
      if (fs.statSync("/proc/" + d).uid !== MY_UID) continue;
      const st = fs.readFileSync(`/proc/${d}/stat`, "utf8");
      const f = st.slice(st.lastIndexOf(")") + 2).split(" ");
      const v = +f[11] + +f[12] + +f[13] + +f[14];   // utime stime cutime cstime
      pids[d] = [+f[19], v, +f[1]];
      total += v;
    } catch { /* 短命进程退出或权限变化时跳过该条目 */ }
  }
  return { pids, total };
}

function defaultReadUptimeMs() {
  let up = 0;
  try { up = parseFloat(fs.readFileSync("/proc/uptime", "utf8")) * 1000; } catch { /* /proc/uptime 不可读时回退 os.uptime */ }
  if (!(up > 0)) {
    try { up = Math.floor(os.uptime()) * 1000; } catch { /* 系统 uptime 不可用时保持 0 */ }
  }
  return up > 0 ? up : 0;
}

/** 系统自己的账（dumpsys batterystats --checkin，自上次充满起）：本应用折算多少 mAh、在所有应用里排第几 */
function runSystemBatterystats(energy, file, save, nowFn) {
  return new Promise((resolve) => {
    // 两路输出并成一路：开发端的 priv（rish）在没有终端时会把一部分 stdout 吐到 stderr，分开收就是两半残缺的行
    // priv 用随包那份的绝对路径：PATH 里排在前面的目录（~/bin 之类）可能被放了同名程序（复核 11-03，L-9 余项）
    const priv = [path.join(HERE, "bin", "priv")].find((f) => fs.existsSync(f)) || "priv";
    const child = spawn("sh", ["-c", (priv.startsWith("/") ? "sh " : "") + "\"$0\" \"dumpsys batterystats --checkin\" 2>&1 </dev/null", priv], {
      env: { ...toolEnv() }, stdio: ["ignore", "pipe", "pipe"], detached: true,
    });
    const MAX = 32 << 20;
    const outChunks = [];
    let outLen = 0, errOut = "", settled = false, errMsg = "", truncated = false;
    const finish = () => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      if (truncated) return resolve({ ok: false, message: errMsg || "stdout maxBuffer exceeded" });
      const out = Buffer.concat(outChunks).toString("utf8");
      if (!out || !out.includes(",l,pwi,")) return resolve({ ok: false, message: (errOut || errMsg || tz("没拿到数据")).trim().slice(0, 300) });
      const apps = {}, names = {};
      let cap = 0, used = 0, since = 0, me = null;
      for (const line of out.split("\n")) {
        const f = line.split(",");
        if (f[0] !== "9") continue;
        const uid = +f[1];
        if (f[2] === "i" && f[3] === "uid") (names[f[4]] ||= f[5]);
        if (f[2] !== "l") continue;
        if (f[3] === "pwi" && f[4] === "uid" && uid >= 10000) apps[uid] = { mah: +f[5], screen: +f[7] || 0 };
        else if (f[3] === "pws") { cap = +f[4]; used = +f[5]; }
        else if (f[3] === "bt" && uid === 0) since = +f[3 + 2] || 0;
        else if (f[3] === "cpu" && uid === MY_UID) (apps[uid] ||= { mah: 0, screen: 0 }).cpuMs = +f[4] + +f[5];
        else if (f[3] === "fg" && uid === MY_UID) (apps[uid] ||= { mah: 0, screen: 0 }).fgMs = +f[4];
      }
      const rank = Object.entries(apps).sort((a, b) => b[1].mah - a[1].mah);
      const i = rank.findIndex(([u]) => +u === MY_UID);
      if (i >= 0) me = { ...apps[MY_UID], rank: i + 1 };
      energy.sys = {
        at: nowFn(), cap, used, sinceMs: since, me,
        apps: rank.length, top: rank.slice(0, 5).map(([u, a]) => ({ name: names[u] || "uid " + u, mah: a.mah, me: +u === MY_UID })),
      };
      save(file, energy);
      resolve({ ok: true, sys: energy.sys });
    };
    const timer = setTimeout(() => { errMsg = "timeout"; killTree(child); }, 60000);
    timer.unref?.();
    child.stdout.on("data", (d) => {
      if (truncated) return;
      outLen += d.length;
      if (outLen > MAX) { truncated = true; errMsg = "stdout maxBuffer exceeded"; killTree(child); return; }
      outChunks.push(d);
    });
    child.stderr.on("data", (d) => { if (errOut.length < 4000) errOut += d; });
    child.on("error", (e) => { errMsg = e.message; finish(); });
    child.on("close", () => finish());
  });
}

/** 构造独立可测试的耗电采样器实例（单计时器 + 单飞去重 + 显式订阅/取消/重启生命周期） */
export function createEnergySampler({
  file = ENERGY_FILE,
  now = () => Date.now(),
  readProcs = defaultReadProcs,
  readUptimeMs = defaultReadUptimeMs,
  readBattery = () => (PREFIX ? privCall({ op: "battery" }, 5000) : Promise.resolve(null)),
  hasNative = () => !!PREFIX,
  load = (fp) => loadState(fp, { shape: energyShape, fallback: energyDefault, max: 8 << 20 }).data,
  save = (fp, data) => saveState(fp, data, { pretty: false }),
  setTimeoutFn = setTimeout,
  clearTimeoutFn = clearTimeout,
  setIntervalFn = setInterval,
  clearIntervalFn = clearInterval,
  initialDelayMs = INITIAL_SAMPLE_DELAY_MS,
  stepMs = ENERGY_STEP,
  runSystem = null,
} = {}) {
  const energy = energyDefault();
  Object.assign(energy, load(file));

  let energyBusy = null;
  let startTimer = null;
  let pollTimer = null;
  let timerGen = 0;
  const subscribers = new Set();
  let liveUnsub = null;

  /** 把一段时间 [a, b) 里的量按时长摊进各小时桶和天桶 */
  function spread(a, b, add) {
    if (!(b > a)) return;
    for (let t = a; t < b;) {
      const h = energyHourStart(t), end = Math.min(b, h + ENERGY_HOUR);
      if (!(end > t)) break;   // 时区规则异常也不让游标倒退（#119-1）
      const frac = (end - t) / (b - a);
      for (const box of [energy.hours[h] ||= {}, energy.days[energyDayKey(t)] ||= {}]) {
        for (const [k, v] of Object.entries(add)) if (v) box[k] = Math.round(((box[k] || 0) + v * frac) * 1000) / 1000;
      }
      t = end;
    }
  }

  async function sample() {
    const ts = now();
    const rawCur = readProcs();
    const cur = {
      pids: isObj(rawCur?.pids) ? rawCur.pids : {},
      total: Number.isFinite(rawCur?.total) && rawCur.total > 0 ? rawCur.total : 0,
    };
    const bat = await readBattery();
    const prev = energy.last;
    if (prev) {
      // CPU 增量：活着的进程看差值；退出的进程时间会并进父进程的 cutime（父进程也是我们的，就已经在 total 里），
      // 父进程不在了（被 init 收养）它的时间就跟着消失，要补回来
      let d = cur.total - (prev.total || 0);
      // 往上找第一个还活着的祖先：子进程被回收时 CPU 并进父进程，父进程再被回收又并进祖父……一路并上去。
      // 只看直接父进程的话，孙进程和父进程在同一个采样间隔里先后被回收，孙进程那段会再补一次（#150-3）。
      const pp = prev.pids || {};
      const folded = (ppid) => {
        for (let p = ppid, k = 0; p && k < 64; k++) {
          const was = pp[p], curP = cur.pids[p];
          if (!was) return false;                       // 上一级不是我们的进程（init、别的 uid）：时间跟着丢了
          if (curP && curP[0] === was[0]) return true;  // 这一级还活着，已经计进它的 cutime
          p = was[2];
        }
        return false;
      };
      for (const [pid, [start, v, ppid]] of Object.entries(pp)) {
        const curP = cur.pids[pid];
        if (curP && curP[0] === start) continue;
        if (!folded(ppid)) d += v;
      }
      // 中间断了很久（网关没跑 / 关机）：只摊到现存最老的进程起来以后
      let from = prev.ts;
      if (ts - prev.ts > 2 * stepMs) {
        const up = readUptimeMs();
        if (up > 0) {
          const starts = Object.values(cur.pids).map((x) => x?.[0]).filter(Number.isFinite);
          if (starts.length) {
            const boot = ts - up;
            const oldest = Math.min(...starts) * (1000 / CLK_TCK) + boot;
            if (oldest > from) from = Math.min(oldest, ts - 1000);
          }
        }
      }
      const add = { c: Math.max(0, d) / CLK_TCK };
      if (bat && bat.ok && prev.bat) {
        const df = (o, k) => (o[k] >= prev.bat[k] ? o[k] - prev.bat[k] : o[k]) / 1000;   // 变小 = 应用进程重启过，从零数
        add.f = df(bat, "fgMs");
        add.s = df(bat, "screenMs");
        // 整机掉电（百分点）：两头都没在充电才算
        if (!bat.charging && !prev.bat.charging && bat.level >= 0 && prev.bat.level > bat.level) add.d = prev.bat.level - bat.level;
      }
      spread(from, ts, add);
    }
    energy.last = {
      ts,
      total: cur.total,
      pids: cur.pids,
      bat: bat && bat.ok ? { fgMs: bat.fgMs, screenMs: bat.screenMs, level: bat.level, charging: bat.charging } : null,
    };
    if (bat && bat.ok && bat.level >= 0) energy.levels.push([ts, Math.round(bat.level * 10) / 10, bat.charging ? 1 : 0]);
    // 修剪：小时桶 8 天、天桶 120 天、电量曲线 26 小时
    const hCut = ts - 8 * 86400e3, dCut = energyDayKey(ts - 120 * 86400e3), lCut = ts - 26 * ENERGY_HOUR;
    for (const k of Object.keys(energy.hours)) if (+k < hCut) delete energy.hours[k];
    for (const k of Object.keys(energy.days)) if (k < dCut) delete energy.days[k];
    while (energy.levels.length && energy.levels[0][0] < lCut) energy.levels.shift();
    save(file, energy);
    return bat;
  }

  function sampleOnce() {
    return (energyBusy ||= sample().finally(() => { energyBusy = null; }));
  }

  function disarmTimers() {
    timerGen++;
    if (startTimer !== null) {
      clearTimeoutFn(startTimer);
      startTimer = null;
    }
    if (pollTimer !== null) {
      clearIntervalFn(pollTimer);
      pollTimer = null;
    }
  }

  function armTimers() {
    if (startTimer !== null || pollTimer !== null) return;
    const gen = ++timerGen;
    startTimer = setTimeoutFn(() => {
      if (timerGen !== gen || subscribers.size === 0) return;
      startTimer = null;
      sampleOnce().catch(() => { /* 定时采样偶发异常留待下个周期重试 */ });
    }, initialDelayMs);
    startTimer?.unref?.();
    pollTimer = setIntervalFn(() => {
      if (timerGen !== gen || subscribers.size === 0) return;
      sampleOnce().catch(() => { /* 定时采样偶发异常留待下个周期重试 */ });
    }, stepMs);
    pollTimer?.unref?.();
  }

  /** 订阅周期采样：多个订阅者共享唯一一组计时器；全部取消后立即撤回计时器 */
  function subscribe() {
    const token = Symbol("energy-sub");
    subscribers.add(token);
    if (subscribers.size === 1) armTimers();
    let active = true;
    return () => {
      if (!active) return;
      active = false;
      subscribers.delete(token);
      if (subscribers.size === 0) disarmTimers();
    };
  }

  function start() {
    if (!liveUnsub) liveUnsub = subscribe();
    return liveUnsub;
  }

  function stop() {
    liveUnsub = null;
    subscribers.clear();
    disarmTimers();
  }

  function getState() {
    return {
      running: subscribers.size > 0 && (startTimer !== null || pollTimer !== null),
      subscribers: subscribers.size,
      hasInitialTimer: startTimer !== null,
      hasIntervalTimer: pollTimer !== null,
      sampling: energyBusy !== null,
    };
  }

  /** 给设置页：view = hour（近 24 小时）/ day（近 14 天）/ week（近 12 周，周一起） */
  async function report(view) {
    const bat = await sampleOnce().catch(() => null);
    const ts = now(), bars = [];
    const sum = (to, o) => { for (const k of ["c", "f", "s", "d"]) to[k] = (to[k] || 0) + (o[k] || 0); return to; };
    if (view === "day" || view === "week") {
      const n = view === "day" ? 14 : 12, d0 = new Date(ts); d0.setHours(12, 0, 0, 0);
      if (view === "week") d0.setDate(d0.getDate() - ((d0.getDay() + 6) % 7));   // 本周一
      for (let i = n - 1; i >= 0; i--) {
        const s = new Date(d0); s.setDate(s.getDate() - i * (view === "day" ? 1 : 7));
        const b = { t: energyDayKey(s.getTime()) };
        for (let j = 0; j < (view === "day" ? 1 : 7); j++) {
          const x = new Date(s); x.setDate(x.getDate() + j);
          const o = energy.days[energyDayKey(x.getTime())];
          if (o) sum(b, o);
        }
        bars.push(b);
      }
    } else {
      const h0 = energyHourStart(ts);
      for (let i = 23; i >= 0; i--) {
        const h = h0 - i * ENERGY_HOUR;   // 夏令时那天会有一格错位，不影响看趋势
        bars.push(sum({ t: h }, energy.hours[h] || {}));
      }
    }
    const hourKeys = Object.keys(energy.hours).map(Number).filter(Number.isFinite);
    const first = hourKeys.length ? Math.min(...hourKeys, ts) : ts;
    return {
      ok: true,
      view,
      now: ts,
      bars,
      since: first,
      levels: view === "hour" || !view ? energy.levels.filter((l) => l[0] >= ts - 24 * ENERGY_HOUR) : [],
      battery: bat && bat.ok ? { level: bat.level, charging: bat.charging, currentUa: bat.currentUa, temp: bat.temp, screen: bat.screen } : null,
      native: !!hasNative(),
      sys: energy.sys,
    };
  }

  function system() {
    if (runSystem) return runSystem(energy, file, save, now);
    return runSystemBatterystats(energy, file, save, now);
  }

  return {
    sampleOnce,
    report,
    system,
    subscribe,
    start,
    stop,
    getState,
  };
}

const defaultSampler = createEnergySampler();
onShutdown("耗电采样", () => defaultSampler.stop());

export const energySampleOnce = () => defaultSampler.sampleOnce();
export const energyReport = (view) => defaultSampler.report(view);
export const energySystem = () => defaultSampler.system();
export const subscribeEnergySampling = () => defaultSampler.subscribe();
export const startEnergySampling = () => defaultSampler.start();
export const stopEnergySampling = () => defaultSampler.stop();
export const getEnergySamplerState = () => defaultSampler.getState();
