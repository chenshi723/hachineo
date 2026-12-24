// ─────────────────────────────────────────────────────────────────────
//  sched-validate.mjs —— 定时任务字段校验规整、权限档位映射与设备条件探测
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import { tz } from "./config.mjs";
import { isObj } from "./statefile.mjs";
import { ymdOk, hm, hmOk, parseCron } from "./sched-calc.mjs";
import { capList } from "./settings-store.mjs";
import { projectById } from "./projects.mjs";
import { privCall } from "./usage.mjs";
import { isSelectableProvider } from "./providers.mjs";
import { getEngineName } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";

export const KINDS = ["daily", "weekly", "monthly", "every", "once", "cron"];

export const DEFAULTS = {
  on: true, session: "new", perm: "ro", busy: "queue", missed: "ask", notify: "all", saveSession: true, carryLast: false,
  cond: { wifi: false, charging: false, battery: 0 }, limitCost: 0, limitMin: 15, retry: 0, until: { kind: "ever" }, freq: { kind: "daily", time: "09:00" },
};

export const CODEX_RO_TOOLS = [
  "Read", "Grep", "Glob", "WebSearch", "ImageView",
  ...["ls", "cat", "head", "tail", "wc", "stat", "file", "pwd", "which", "rg", "grep", "git status", "git diff", "git log", "git show", "git rev-parse", "git branch --list"].map((c) => `Bash(${c}:*)`),
];
export const CODEX_WRITE_TOOLS = ["ApplyPatch", "Edit", "Write", "MultiEdit", "NotebookEdit"];

export function schedPermOf(t, codex = engineProfile(getEngineName()).isCodex) {
  if (t.perm === "custom") return { permissionMode: "default", allowedTools: capList(String(t.tools || "").split(/[,，\n]/).map((x) => x.trim()).filter(Boolean), 200, 512, 8192) };
  if (codex) return t.perm === "proj" ? { permissionMode: "acceptEdits", allowedTools: [...CODEX_WRITE_TOOLS, ...CODEX_RO_TOOLS] } : { permissionMode: "plan", allowedTools: [...CODEX_RO_TOOLS], disallowedTools: [...CODEX_WRITE_TOOLS] };
  return t.perm === "proj" ? { permissionMode: "acceptEdits" } : { permissionMode: "default", disallowedTools: ["Edit", "Write", "MultiEdit", "NotebookEdit"] };
}

export function monthKey(ms) {
  const d = new Date(ms);
  return d.getFullYear() + "-" + String(d.getMonth() + 1).padStart(2, "0");
}

export function dayKey(ms) {
  const d = new Date(ms);
  return d.getFullYear() + "-" + String(d.getMonth() + 1).padStart(2, "0") + "-" + String(d.getDate()).padStart(2, "0");
}

// ── 条件：充电 / 电量 / Wi-Fi ──
function readSys(f) { try { return fs.readFileSync(f, "utf8").trim(); } catch { return null; } }

export async function deviceState() {
  const st = { charging: null, battery: null, wifi: null };
  try {
    const r = await privCall({ op: "device_status" }, 3000);
    if (r && r.ok !== false) {
      if (typeof r.charging === "boolean") st.charging = r.charging;
      if (Number.isFinite(+r.battery)) st.battery = +r.battery;
      if (typeof r.wifi === "boolean") st.wifi = r.wifi;
      else if (typeof r.network === "string") st.wifi = /wifi/i.test(r.network);
    }
  } catch { /* Priv 不可用时回退 sysfs 电池状态探测 */ }
  if (st.battery == null) { const c = readSys("/sys/class/power_supply/battery/capacity"); if (c != null && /^\d+$/.test(c)) st.battery = +c; }
  if (st.charging == null) { const s = readSys("/sys/class/power_supply/battery/status"); if (s) st.charging = /^(Charging|Full)$/i.test(s); }
  return st;
}

// ── 校验 / 整理前端交来的任务 ──
export function clean(b, old = {}) {
  const t = { ...old };
  const s = (k, n = 200) => { if (typeof b[k] === "string") t[k] = b[k].trim().slice(0, n); };
  s("name", 60); s("prompt", 8000); s("tools", 500); s("model", 200); s("effort", 20); s("provider", 40); s("quiet", 60);
  if (typeof b.provider === "string" && t.provider && !isSelectableProvider(t.provider)) {
    throw new Error(engineProfile(getEngineName()).isCodex ? tz("该接口在当前模式下不可用，请重新选择接口") : tz("该接口在纯 Antigravity 模式下不可用，请重新选择接口"));
  }
  if ("projectId" in b) t.projectId = b.projectId && projectById(b.projectId) ? b.projectId : null;
  if (b.freq && KINDS.includes(b.freq.kind)) {
    const f = b.freq, o = { ...(isObj(old.freq) ? old.freq : {}), kind: f.kind };   // F-5：部分 PATCH 未给的字段沿用 old.freq，别整体丢掉
    // 以前非法字段逐项静默丢掉：monthly 29–31 变成 1 号、weekly 空/小数永不跑、daily 99:99 归一成错时间（200-16-04）。
    // 只校验给了的字段，没给的那项仍沿用 old / 默认
    if ("time" in f) { if (!hmOk(f.time)) throw new Error(tz("时间要填 0–23 时、0–59 分")); o.time = f.time; }
    if ("days" in f) {
      if (!Array.isArray(f.days) || !f.days.length || !f.days.every((x) => Number.isInteger(+x) && +x >= 1 && +x <= 7))
        throw new Error(tz("星期要选 1–7 之间的整数值，至少一天"));
      o.days = [...new Set(f.days.map(Number))].sort((a, b2) => a - b2);
    }
    if ("day" in f) {
      if (f.day !== "last" && !(Number.isInteger(+f.day) && +f.day >= 1 && +f.day <= 31)) throw new Error(tz("每月几号要填 1–31 或「最后一天」"));
      o.day = f.day === "last" ? "last" : +f.day;
    }
    if ("hours" in f) { if (!(Number.isInteger(+f.hours) && +f.hours >= 1 && +f.hours <= 24)) throw new Error(tz("每隔几小时要填 1–24 的整数")); o.hours = +f.hours; }
    if ("from" in f) { if (!hmOk(f.from)) throw new Error(tz("开始时间要填 0–23 时、0–59 分")); o.from = f.from; }
    if ("to" in f) { if (!hmOk(f.to)) throw new Error(tz("结束时间要填 0–23 时、0–59 分")); o.to = f.to; }
    if (f.kind === "every" && o.from && o.to) {
      const [a, b0] = hm(o.from), [c, d] = hm(o.to);
      // 22:00–02:00 这种跨午夜窗口在 nextAt 的每日循环里永远不命中：保存时就拒绝，别存下一个永不跑的任务
      if (a * 60 + b0 > c * 60 + d) throw new Error(tz("「每隔几小时」的开始时间要早于结束时间；跨午夜请拆成两个任务"));
    }
    if (f.kind === "once") {
      const date = f.date || o.date;
      if (!ymdOk(date)) throw new Error(tz("只跑一次要填一个日期"));
      o.date = date;
    } else if ("date" in f) { if (!ymdOk(f.date)) throw new Error(tz("日期格式是 YYYY-MM-DD")); o.date = f.date; }
    if (f.kind === "cron") {
      const expr = (typeof f.cron === "string" && f.cron.trim()) ? f.cron.trim() : o.cron;
      if (!expr) throw new Error(tz("cron 表达式要填五段：分 时 日 月 周"));
      parseCron(expr); o.cron = expr;
    } else if ("cron" in f && typeof f.cron === "string") { parseCron(f.cron); o.cron = f.cron.trim(); }
    t.freq = o;
  }
  const pick = (k, opts) => { if (opts.includes(b[k])) t[k] = b[k]; };
  pick("session", ["new", "same"]); pick("perm", ["ro", "proj", "custom"]); pick("busy", ["queue", "skip", "run"]);
  pick("missed", ["ask", "run", "skip"]); pick("notify", ["all", "fail", "found", "none"]);
  for (const k of ["on", "saveSession", "carryLast"]) if (typeof b[k] === "boolean") t[k] = b[k];
  if (b.cond && typeof b.cond === "object") t.cond = { wifi: !!b.cond.wifi, charging: !!b.cond.charging, battery: [0, 15, 30, 50].includes(+b.cond.battery) ? +b.cond.battery : 0 };
  if ("limitCost" in b) t.limitCost = Math.max(0, Math.min(100, +b.limitCost || 0));
  if ("limitMin" in b) t.limitMin = Math.max(1, Math.min(600, +b.limitMin || 15));
  if ("retry" in b) t.retry = Math.max(0, Math.min(3, +b.retry || 0));
  // 直接调接口也不收 0 次 / 没日期：不然 clean 后 count 成 undefined，详情显示「跑满 undefined 次」（审查 E10）
  if (b.until?.kind === "count" && !(Number.isInteger(+b.until.count) && +b.until.count >= 1)) throw new Error(tz("次数至少填 1"));
  if (b.until?.kind === "date" && !ymdOk(b.until.date)) throw new Error(tz("到期日要填一个日期"));
  if (b.until && ["ever", "date", "count"].includes(b.until.kind)) t.until = { kind: b.until.kind, date: ymdOk(b.until.date) ? b.until.date : undefined, count: +b.until.count || undefined };
  return t;
}
