// 定时任务的纯日期/cron/夏令时下次执行时刻计算（叶子模块，无状态，从 sched.mjs 拆出）
import { tz } from "./config.mjs";
import { isObj } from "./statefile.mjs";

// 真日历日期校验：拦掉 2026-99-99（NaN 永不过期）与 2099-02-31（Date 静默顺延到 03-03，Lean Sched-CE8）
export const ymdParse = (s) => {
  const m = String(s || "").match(/^(\d{4})-(\d{2})-(\d{2})$/);
  if (!m) return null;
  const y = +m[1], mo = +m[2], day = +m[3];
  if (mo < 1 || mo > 12 || day < 1 || day > 31) return null;
  const d = new Date(0);
  d.setUTCFullYear(y, mo - 1, day);
  return d.getUTCFullYear() === y && d.getUTCMonth() === mo - 1 && d.getUTCDate() === day ? [y, mo, day] : null;
};
export const ymdOk = (s) => ymdParse(s) !== null;

// 时/分要在范围内：以前 99:99 能过正则，setHours 会自己进位成错误时间（200-16-04）。解析数据时按默认值兜底，保存时另用 hmOk 拒绝
export const hmParse = (s) => {
  const m = String(s || "").match(/^(\d{1,2}):(\d{2})$/); if (!m) return null;
  const h = +m[1], mi = +m[2];
  return h >= 0 && h <= 23 && mi >= 0 && mi <= 59 ? [h, mi] : null;
};
export const hm = (s, d = "09:00") => hmParse(s) || hmParse(d) || [9, 0];
export const hmOk = (s) => hmParse(s) !== null;
const at = (base, h, mi) => { const d = new Date(base); d.setHours(h, mi, 0, 0); return d; };

// 秋季回拨时同一本地分钟可能有两个绝对时刻。生产排程只认第一次；导出的 nextAt 保留 #132 的原始搜索语义。
export function repeatedLocalMinute(d) {
  for (let back = 1; back <= 120; back++) {
    const p = new Date(d.getTime() - back * 60000);
    if (p.getFullYear() === d.getFullYear() && p.getMonth() === d.getMonth() && p.getDate() === d.getDate()
      && p.getHours() === d.getHours() && p.getMinutes() === d.getMinutes()) return true;
  }
  return false;
}

function cronField(spec, lo, hi) {
  const set = new Set();
  for (const part of String(spec).split(",")) {
    const slashParts = part.split("/");
    // 拒绝多余斜杠（如 */2/garbage 或 1-5/2/0，Fuzz P2）
    if (slashParts.length > 2) throw new Error(tz("cron 的步长不对：{f}", { f: String(part) }));
    const [rng, stepS] = slashParts;
    // 步长非法或溢出为 Infinity 时拒绝：*/0 保存后变成每分钟跑一次（199-16-01 + Fuzz P2）
    if (stepS !== undefined && (!/^\d+$/.test(stepS) || !Number.isFinite(+stepS) || +stepS < 1)) throw new Error(tz("cron 的步长不对：{f}", { f: String(part) }));
    if (!/^(\*|\d+)(-\d+)?$/.test(rng)) throw new Error(tz("cron 的字段值不对：{f}", { f: String(part) }));
    const step = stepS !== undefined ? +stepS : 1;
    let a = lo, b = hi;
    if (rng !== "*") {
      const m = rng.split("-");
      a = +m[0];
      b = m.length > 1 ? +m[1] : (stepS !== undefined ? hi : a);
      if (!Number.isFinite(a) || !Number.isFinite(b) || a > b || a < lo || a > hi) {
        throw new Error(tz("cron 的字段值超出了范围：{f}", { f: String(part) }));
      }
    }
    // 上界夹到 hi 再循环：「1-999999999999」这种范围原样循环会同步空转几十分钟，把网关整个卡死（审查 M1，sched.test.mjs 锁定）
    b = Math.min(hi, b);
    let added = false;
    for (let v = a; v <= b; v += step) if (v >= lo && v <= hi) { set.add(v); added = true; }
    // 单个逗号项展开为空（如 999,1 或 13,1）直接拒绝，不静默丢弃越界项（Fuzz P2）
    if (!added) throw new Error(tz("cron 的字段值超出了范围：{f}", { f: String(part) }));
  }
  // 「5-3」这种反向范围或越界值展开是空的：保存时就报错，别存下一个永远不跑的任务（审查 v0.5.3 B6）
  if (!set.size) throw new Error(tz("cron 的字段值超出了范围：{f}", { f: String(spec) }));
  return set;
}

export function parseCron(expr) {
  const f = String(expr || "").trim().split(/\s+/);
  if (f.length !== 5) throw new Error(tz("cron 要五段：分 时 日 月 周"));
  // 星期按 0..7 展开，再把 7（星期日的别名）并进 0。先替换字符串再展开会把 1-7 变成 1-0，范围就空了（issue #16）
  const dow = new Set([...cronField(f[4], 0, 7)].map((d) => (d === 7 ? 0 : d)));
  return { min: cronField(f[0], 0, 59), hour: cronField(f[1], 0, 23), dom: cronField(f[2], 1, 31), mon: cronField(f[3], 1, 12), dow, domAny: f[2] === "*", dowAny: f[4] === "*" };
}

export function nextAtWithPolicy(task, from, firstRepeatedOnly) {
  if (!task || typeof task !== "object" || !Number.isFinite(from)) return null;
  const fq = isObj(task.freq) ? task.freq : {}, now = new Date(from);
  if (isNaN(now.getTime())) return null;
  const after = (d) => d.getTime() > from;
  if (fq.kind === "once") {
    if (!ymdOk(fq.date)) return null;
    const [h, mi] = hm(fq.time, "09:00"); const d = new Date(fq.date + "T00:00:00"); if (isNaN(d)) return null;
    d.setHours(h, mi, 0, 0); return after(d) ? d.getTime() : null;
  }
  if (fq.kind === "cron") {
    let c; try { c = parseCron(fq.cron); } catch { return null; }
    // 分、时按绝对毫秒往前走，防秋季回拨重复小时选回 from 之前（#132）；8 年上限覆盖闰日与世纪非闰年（Lean Sched-CE5）
    const maxMinutes = 8 * 366 * 24 * 60 + 1440;
    let d = new Date(Math.floor(from / 60000) * 60000 + 60000);
    for (let elapsed = 0; elapsed < maxMinutes; ) {
      const domOk = c.dom.has(d.getDate()), dowOk = c.dow.has(d.getDay());
      const dayOk = c.mon.has(d.getMonth() + 1) && (c.domAny && c.dowAny ? true : c.domAny ? dowOk : c.dowAny ? domOk : domOk || dowOk);
      if (!dayOk) {
        const n = new Date(d); n.setDate(n.getDate() + 1); n.setHours(0, 0, 0, 0);
        const next = n > d ? n : new Date(d.getTime() + 3600e3);
        elapsed += Math.max(1, Math.floor((next.getTime() - d.getTime()) / 60000));
        d = next;
        continue;
      }
      if (!c.hour.has(d.getHours())) {
        const step = 60 - d.getMinutes();
        const cand = new Date(d.getTime() + step * 60000);
        // 非整点 DST 切换（如 Pacific/Chatham :45）：跨步前后时区偏移变化时退回逐分钟推进，避免跳过目标分钟。
        if (cand.getTimezoneOffset() !== d.getTimezoneOffset()) {
          d = new Date(d.getTime() + 60000); elapsed++;
        } else {
          d = cand; elapsed += Math.max(1, step);
        }
        continue;
      }
      if (c.min.has(d.getMinutes()) && after(d)) {
        if (!firstRepeatedOnly || !repeatedLocalMinute(d)) return d.getTime();
      }
      d = new Date(d.getTime() + 60000); elapsed++;
    }
    return null;
  }
  for (let k = 0; k < 400; k++) {
    const day = new Date(now); day.setDate(now.getDate() + k);
    if (fq.kind === "every") {
      const hrs = Number.isFinite(+fq.hours) && +fq.hours > 0 ? Math.min(24, +fq.hours) : 2;
      const [h0, m0] = hm(fq.from, "00:00"), [h1, m1] = hm(fq.to, "23:59"), step = Math.max(1, hrs) * 60;
      for (let t = h0 * 60 + m0; t <= h1 * 60 + m1; t += step) { const d = at(day, Math.floor(t / 60), t % 60); if (after(d)) return d.getTime(); }
      continue;
    }
    const [h, mi] = hm(fq.time);
    const d = at(day, h, mi);
    if (!after(d)) continue;
    if (fq.kind === "weekly") {
      if (fq.days !== undefined && fq.days !== null && !Array.isArray(fq.days)) return null;
      const wd = ((d.getDay() + 6) % 7) + 1;
      const days = Array.isArray(fq.days) ? fq.days : [1];
      if (!days.includes(wd)) continue;
    }
    if (fq.kind === "monthly") {
      const last = new Date(d.getFullYear(), d.getMonth() + 1, 0).getDate();
      const rawDay = +fq.day;
      const want = fq.day === "last" ? last : Math.min(Number.isFinite(rawDay) && rawDay >= 1 ? Math.floor(rawDay) : 1, last);
      if (d.getDate() !== want) continue;
    }
    return d.getTime();
  }
  return null;
}

export function nextAt(task, from = Date.now()) { return nextAtWithPolicy(task, from, false); }
