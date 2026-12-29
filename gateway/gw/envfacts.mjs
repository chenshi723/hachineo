import fs from "node:fs";
import path from "node:path";
import { spawn } from "node:child_process";
import { CFG, HERE, LIVE, PREFIX, log } from "./config.mjs";
import { ensureShell, killTree } from "./claude.mjs";
import { RUNS } from "./runs.mjs";
import { termEnv } from "./terminal.mjs";
import { COMP_DIR, compRecord, devkitIdentity } from "./components.mjs";
import { modInstalled, modulesInfo } from "./modules.mjs";
import { readSmallFile } from "./saferead.mjs";
import { writeAtomic } from "./statefile.mjs";
import { guarded, onShutdown } from "./crashguard.mjs";

// ── 本机实况：TOOLS.md 是打包时在测试机上测的，这里补上「这台设备上实际怎样」 ──
// 自检（cccodroid-selftest）在本机跑一遍，失败项和 INFO（比如有没有硬件编码器）接在 TOOLS.md 后面；
// 装了哪些组件、用 pkg 装了哪些包，每轮现读。自检只在工具包或应用版本变了之后、空闲时重跑（要一两分钟 CPU）
export const ENV_FACTS = PREFIX ? path.join(CFG.home, ".cccodroid-env.json") : "";
/** 工具包版本：.devkit-ok 没有 tag 字段（0.6.9 审计 195-M.5），从 Release 的 base 地址里取，取不到再退回 tag */
export function devkitVersion(dk = devkitIdentity()) {
  const m = /\/devkit-([^/]+)\/?$/.exec(String((dk && dk.base) || ""));
  return m ? m[1] : String((dk && dk.tag) || "");
}
/** 已装组件的 id@版本：装/卸组件后自检要重跑（以前 key 不变，失败项永久留在系统提示里，0.6.9 审计 195-M.1） */
function installedCompKey() {
  try {
    return fs.readdirSync(COMP_DIR).filter((f) => f.endsWith(".json")).map((f) => compRecord(f.slice(0, -5)))
      .filter((r) => r && r.state === "ok").map((r) => `${r.id}@${r.version}`).sort().join(",");
  } catch { return ""; }
}
export function envFactsKey() {
  const dk = devkitIdentity() || {};
  let tag = ""; try { tag = (readSmallFile(path.join(HERE, "TAG"), 64) || "").trim(); } catch (e) { if (e?.code !== "ENOENT") log(`[envfacts] 读取版本 TAG 失败：${e?.message || e}`); }
  // 模块化工具包：装 / 卸模块后也要重测（自检按已装模块跑）
  const mj = modulesInfo(), mods = mj && Array.isArray(mj.modules) ? mj.modules.filter((m) => modInstalled(mj, m.id)).map((m) => m.id).join(",") : "";
  const comps = installedCompKey();
  return `${dk.sha256 || dk.tag || "?"}|${tag}${mods ? "|" + mods : ""}${comps ? "|c:" + comps : ""}`;
}
let envFactsJob = null, envFactsStarted = 0, envFactsErr = "";   // 最近一次没跑出结果的原因：设置页「本机自检」要显示（195-M.1）
const selftestPath = () => path.join(process.env.CCAPP_BIN || "", "cccodroid-selftest");
function envFactsRun(why = "工具包或应用换了版本") {
  const st = selftestPath();
  if (!PREFIX || envFactsJob || !fs.existsSync(st)) return;
  const key = envFactsKey(), nice = path.join(PREFIX, "bin", "nice");
  // 经 Claude 用的同一个 shell 包装起（挂着 termux-exec）：直接调 bash 的话 #!/usr/bin/env 一类脚本全报 bad interpreter，
  // 自检就会把「这台设备上 shebang 不能用」这种假结论告诉 Claude
  const sh = ensureShell();
  const argv = fs.existsSync(nice) ? [nice, "-n", "10", sh, st] : [sh, st];
  let out = "";
  log(`[env] 本机自检开始（${why}）`);
  envFactsStarted = Date.now(); envFactsErr = "";
  envFactsJob = spawn(argv[0], argv.slice(1), { env: { ...termEnv(), CCAPP_ENVFACTS: "1" }, cwd: CFG.home, detached: true, stdio: ["ignore", "pipe", "pipe"] });
  envFactsJob.stdout.setEncoding("utf8"); envFactsJob.stderr.setEncoding("utf8");   // 按流解码：多字节字符跨块不会被拆坏
  envFactsJob.stdout.on("data", guarded("envFacts stdout", (d) => { if (out.length < 1 << 20) out += d; }));
  envFactsJob.stderr.on("data", () => {});
  let timedOut = false;
  const t = setTimeout(() => { timedOut = true; try { killTree(envFactsJob); } catch { /* 超时收尾时自检子进程已退出 */ } }, 15 * 60e3);
  // 自检脚本可能在 existsSync 之后、spawn 之前被删/不可执行。不接 error 就是未处理的 error 事件，
  // server.mjs 只兜 unhandledRejection，整个网关会跟着退出
  let spawnFailed = false;
  envFactsJob.on("error", (e) => {
    spawnFailed = true; clearTimeout(t); envFactsJob = null;
    envFactsErr = "spawn: " + (e.code || e.message);
    log("[env] 自检启动失败：" + (e.code || e.message));
  });
  envFactsJob.on("close", guarded("envFacts close", () => {
    clearTimeout(t); envFactsJob = null;
    if (spawnFailed) return;
    // 超时强杀时输出只有半份：不能当完整结果写进去（0.6.9 审计 195-M.1）
    if (timedOut) { envFactsErr = "timeout"; log("[env] 自检超时，结果不完整，下次再试"); return; }
    const r = { key, at: Date.now(), pass: 0, fail: [], info: [] };
    for (const l of out.split("\n")) {
      if (l.startsWith("PASS ")) r.pass++;
      else if (l.startsWith("FAIL ")) r.fail.push(clipKeepTail(l.slice(5), 360));
      else if (l.startsWith("INFO ")) r.info.push(clipKeepTail(l.slice(5), 300));
    }
    if (!r.pass) { envFactsErr = "empty"; log("[env] 自检没跑出结果，下次再试"); return; }
    if (!writeAtomic(ENV_FACTS, JSON.stringify(r, null, 1))) envFactsErr = "write: failed";
    log(`[env] 本机自检：通过 ${r.pass} 项，失败 ${r.fail.length} 项`);
  }));
}
// 空闲（没有 claude 在跑）且结果过期时才跑：启动 2 分钟后看一次，之后每 5 分钟
function envFactsTick() {
  if (RUNS.size || envFactsJob) return;
  let cur = null; try { const raw = readSmallFile(ENV_FACTS, 256 << 10); cur = raw == null ? null : JSON.parse(raw); } catch (e) { log(`[envfacts] 解析既有自检结果失败，将重测：${e?.message || e}`); }
  // 结果最多用一周：修好组件 / 联网恢复后不用等工具包再换一次版本才重测（0.6.9 审计 195-M.1）
  const nextKey = envFactsKey();
  const expired = !cur || !cur.at || Date.now() - cur.at > 7 * 86400e3;
  if (!cur) envFactsRun("首次本机自检");
  else if (cur.key !== nextKey) {
    const oldParts = String(cur.key || "").split("|"), newParts = nextKey.split("|");
    const baseChanged = oldParts[0] !== newParts[0] || oldParts[1] !== newParts[1];
    envFactsRun(baseChanged ? "工具包或应用换了版本" : "模块或组件有变更");
  } else if (expired) envFactsRun("自检记录已过期");
}
/** 设置页「本机自检」：上次的结果 + 是不是正在跑 + 上次没跑出结果的原因（195-M.1） */
export function envFactsStatus() {
  let r = null; try { const raw = readSmallFile(ENV_FACTS, 256 << 10); r = raw == null ? null : JSON.parse(raw); } catch (e) { log(`[envfacts] 解析自检状态文件失败：${e?.message || e}`); }
  if (!r || typeof r !== "object") r = null;
  return {
    supported: !!PREFIX && fs.existsSync(selftestPath()), running: !!envFactsJob, startedAt: envFactsJob ? envFactsStarted : null,
    at: r && r.at || null, pass: r && +r.pass || 0, fail: r && Array.isArray(r.fail) ? r.fail.slice(0, 50) : [],
    info: r && Array.isArray(r.info) ? r.info.slice(0, 50) : [], stale: !!r && r.key !== envFactsKey(), error: envFactsErr || null,
  };
}
/** 用户点「重新自检」：不等过期、不看有没有 claude 在跑（自检本身 nice 10）；已经在跑就不另起 */
export function envFactsRerun() {
  if (!envFactsJob) envFactsRun("用户要求重新自检");
  return envFactsStatus();
}
// 定时器里读 modules.json / 拼 key，坏状态文件的形状问题不能带走网关（0.6.9 审计 198 P1-19）
const envFactsTickSafe = guarded("envFactsTick", envFactsTick);
let envFactsBootTimer = null, envFactsPollTimer = null, envFactsTimersStarted = false;
export function stopEnvFacts() {
  if (envFactsBootTimer) { clearTimeout(envFactsBootTimer); envFactsBootTimer = null; }
  if (envFactsPollTimer) { clearInterval(envFactsPollTimer); envFactsPollTimer = null; }
  envFactsTimersStarted = false;
}
export function startEnvFacts({ force = false } = {}) {
  if (envFactsTimersStarted || !PREFIX || (!force && !LIVE)) return false;
  envFactsTimersStarted = true;
  envFactsBootTimer = setTimeout(() => { envFactsBootTimer = null; envFactsTickSafe(); }, 2 * 60e3);
  envFactsBootTimer.unref?.();
  envFactsPollTimer = setInterval(envFactsTickSafe, 5 * 60e3);
  envFactsPollTimer.unref?.();
  return true;
}
onShutdown("本机自检定时", stopEnvFacts);

// 自检输出的异常行压成单行、限长，换行和控制符不让它带进成段的「指令」（11-04 报告）
/** 单行裁剪且保留失败尾部（优先保住 "<测试项> :: " 前缀 + 约 1/3 头部 + 约 2/3 尾部异常原因），同时过滤控制符与换行防注入。 */
export function clipKeepTail(x, max = 260) {
  const s = String(x == null ? "" : x).replace(/[\u0000-\u001f\u007f\u2028\u2029]+/g, " ").trim();
  if (s.length <= max || max < 20) return s.slice(0, max);
  const sep = s.indexOf(" :: ");
  const hasPrefix = sep > 0 && sep + 4 <= Math.floor(max * 0.45);
  const prefix = hasPrefix ? s.slice(0, sep + 4) : "";
  const body = hasPrefix ? s.slice(sep + 4) : s;
  const budget = max - prefix.length;
  if (body.length <= budget) return prefix + body;
  const ellipsis = " … ";
  const rem = budget - ellipsis.length;
  if (rem <= 6) return (prefix + body).slice(0, max);
  const head = Math.floor(rem / 3);
  const tail = rem - head;
  return prefix + body.slice(0, head) + ellipsis + body.slice(body.length - tail);
}
