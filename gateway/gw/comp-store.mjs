import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import { PREFIX, log } from "./config.mjs";
import { activeSkillsDir } from "./skill-meta.mjs";
import { safeModRel } from "./module-catalog.mjs";
import { writeAtomic } from "./statefile.mjs";

export const UPSTREAM_PKG = "cc.codroid";
export const COMP_DIR = PREFIX ? path.join(path.dirname(PREFIX), "components") : "";
export const COMP_RUN_DIR = PREFIX ? path.join(COMP_DIR, ".runs") : "";
// openai-bridge 组件已下线，由网关内置 openaicompat.mjs 转发层替代（现役 preset: openai）
export const RETIRED_COMPONENTS = new Set(["openai-bridge"]);
export const SKILL_NAME_RE = /^(?!\.)[A-Za-z0-9._-]{1,64}$/;
export const PKG_LIST = /^var\/lib\/dpkg\/info\/(.+)\.list$/;
export const MAX_COMP_RECORD_BYTES = 8 << 20;

const SMALL_FILE = 1 << 20;
let lastBreath = 0;
const PROBE_LOG_AT = new Map();

/** 系统能力/底座目录探测异常限频日志：同一探测键在窗口内只记一次，避免轮询刷盘。 */
export function logProbeOnce(key, message, windowMs = 60_000) {
  const now = Date.now();
  const prev = PROBE_LOG_AT.get(key) || 0;
  if (now - prev < windowMs) return false;
  PROBE_LOG_AT.set(key, now);
  log(message);
  return true;
}

/** 按阶段聚合批量文件/目录异常，仅保留首例与总计，避免千级异常触发同步写盘风暴。 */
export function createPhaseErrorAggregator(phaseLabel) {
  let count = 0;
  let firstTarget = "";
  let firstReason = "";
  return {
    record(target, err) {
      count++;
      if (count === 1) {
        firstTarget = String(target || "");
        firstReason = String(err?.code || err?.message || err || "unknown");
      }
    },
    get count() { return count; },
    get firstTarget() { return firstTarget; },
    get firstReason() { return firstReason; },
    flush(extra = "") {
      if (!count) return false;
      const detail = count > 1
        ? `（共 ${count} 项，首例 ${firstTarget}：${firstReason}）`
        : `（${firstTarget}：${firstReason}）`;
      log(`[comp] ${phaseLabel}失败${detail}${extra}`);
      return true;
    },
  };
}

export const safeCompRel = (r) => typeof r === "string" && r && !r.startsWith("/") && !r.split("/").includes("..");

const readListLines = (f) => {
  try { return fs.readFileSync(f, "utf8").split("\n").filter(Boolean); }
  catch { return []; }
};
const manifestPathOf = (l) => l.split(" ").slice(2).join(" ");

export function ownPkgId() {
  if (process.env.CCAPP_COMP_TARGET_PKG) return process.env.CCAPP_COMP_TARGET_PKG;
  if (!PREFIX) return "";
  return (/\/data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+)\/files\/usr\/?$/.exec(PREFIX) || [])[1] || "";
}

export const existsNoFollow = (f) => {
  try { fs.lstatSync(f); return true; }
  catch { return false; }
};

export function unlinkNoFollow(f) {
  try {
    const st = fs.lstatSync(f);
    if (!st.isDirectory()) fs.unlinkSync(f);
    return true;
  } catch (e) {
    if (e.code === "ENOENT") return false;
    throw e;
  }
}

/** 静默强制清理单文件（忽略 ENOENT，其他异常记日志），供安装/恢复/运行标记管理复用 */
export function rmForceQuiet(fp, label, action = "清理") {
  try { fs.rmSync(fp, { force: true }); }
  catch (err) { if (err?.code !== "ENOENT") log(`[comp] ${action}${label}失败（${fp}）：${err?.code || err?.message}`); }
}

/** 读普通文件（lstat + O_NOFOLLOW|O_NONBLOCK）：FIFO/设备文件直接当读不到，别把网关事件循环卡死 */
export function readSmall(f, max = 1 << 20) {
  try {
    if (!fs.lstatSync(f).isFile()) return null;
    const fd = fs.openSync(f, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
    try {
      const st = fs.fstatSync(fd);
      if (!st.isFile() || st.size > max) return null;
      const b = Buffer.alloc(st.size);
      let off = 0;
      while (off < b.length) { const n = fs.readSync(fd, b, off, b.length - off, off); if (!n) break; off += n; }
      return b.subarray(0, off).toString("utf8");
    } finally { fs.closeSync(fd); }
  } catch { return null; }
}

export function devkitIdentity() {
  try { return JSON.parse(fs.readFileSync(path.join(PREFIX, ".devkit-ok"), "utf8")); }
  catch { return null; }
}

export const compRecFile = (id) => path.join(COMP_DIR, id + ".json");

/** 底座认领的路径（相对 $PREFIX）：各包清单 + 工具包 / 模块清单。
 *  skip 里的 .list（相对路径）不算 —— 组件卸载时排除它自己带进来的包清单。
 *  但底座清单自己也列着的 .list 不能跳，避免卸旧组件误删新底座文件。 */
export function baseOwnedPaths(skip) {
  const s = new Set();
  const dk = path.join(PREFIX, "libexec/devkit");
  for (const l of readListLines(path.join(dk, "FILES"))) s.add(l);
  for (const f of [path.join(dk, "MANIFEST"), path.join(PREFIX, ".devkit-manifest")]) {
    for (const l of readListLines(f)) s.add(manifestPathOf(l));
  }
  let mods = [];
  try {
    mods = fs.readdirSync(path.join(dk, "modules"));
  } catch (err) {
    if (err?.code !== "ENOENT") logProbeOnce("base-modules-dir", `[comp] 读取底座模块目录失败：${err?.code || err?.message}`);
  }
  for (const m of mods) {
    const d = path.join(dk, "modules", m);
    for (const l of readListLines(path.join(d, "FILES"))) s.add(l);
    for (const f of ["MANIFEST", "MANIFEST.local"]) for (const l of readListLines(path.join(d, f))) s.add(manifestPathOf(l));
  }
  const info = path.join(PREFIX, "var/lib/dpkg/info");
  try {
    for (const f of fs.readdirSync(info)) {
      if (!f.endsWith(".list")) continue;
      const rel = "var/lib/dpkg/info/" + f;
      if (skip && skip.has(rel) && !s.has(rel)) continue;
      s.add(rel);
      for (const l of readListLines(path.join(info, f))) { const i = l.indexOf("/files/usr/"); if (i >= 0) s.add(l.slice(i + 11)); }
    }
  } catch (err) {
    if (err?.code !== "ENOENT") logProbeOnce("dpkg-info-dir", `[comp] 读取 dpkg 清单目录失败：${err?.code || err?.message}`);
  }
  return s;
}

// 给了 size 且是小文件就一次读完再算：逐个开流对成千个小文件很慢，循环里配合 breathe() 让一让
export function sha256File(f, job, size) {
  if (size !== undefined && size < SMALL_FILE) {
    try {
      if (job && job.cancelled) return Promise.reject(new Error("cancelled"));
      const b = fs.readFileSync(f); if (job) job.done += b.length; return Promise.resolve(crypto.createHash("sha256").update(b).digest("hex"));
    } catch (e) { return Promise.reject(e); }
  }
  return new Promise((resolve, reject) => {
    const h = crypto.createHash("sha256"), s = fs.createReadStream(f, { highWaterMark: 1 << 20 });
    // 校验中途点取消：别让整文件读完才停（0.6.9 审计 195-F.5）
    s.on("data", (c) => { h.update(c); if (job) job.done += c.length; if (job && job.cancelled) s.destroy(new Error("cancelled")); });
    s.on("end", () => resolve(h.digest("hex")));
    s.on("error", reject);
  });
}

// 长时间同步核对时隔几十毫秒让出一次事件循环，别让界面请求、SSE 干等
export async function breathe() {
  if (Date.now() - lastBreath < 40) return;
  await new Promise((r) => setImmediate(r));
  lastBreath = Date.now();
}

// 安装心跳的时间戳用开机以来的单调毫秒（/proc/uptime，安卓 SELinux 禁读时回落 os.uptime() → CLOCK_BOOTTIME），
// 和安卓侧 SystemClock.elapsedRealtime 同一基准（复核 P2-9 / P2-14 契约）
export function uptimeMs() {
  try {
    const ms = Math.round(Number(fs.readFileSync("/proc/uptime", "utf8").split(/\s+/)[0]) * 1000);
    if (ms > 0) return ms;
  } catch (err) {
    // 安卓 untrusted_app 读 /proc/uptime 恒定 EACCES，静默回落 os.uptime()
    void err;
  }
  try {
    const sec = Math.floor(os.uptime());
    if (sec > 0) return sec * 1000;
  } catch (err) {
    logProbeOnce("os-uptime", `[comp] 读取 os.uptime 失败：${err?.code || err?.message}`);
  }
  logProbeOnce("uptime-fallback", "[comp] /proc/uptime 与 os.uptime() 均读不到，心跳退回墙钟（看门狗会当成未来时间不放行）", 10 * 60_000);
  return Date.now();
}

/** 开机代号：心跳里带上，重启后的旧心跳在 Java 侧直接判无效（复核 R2-P3-4） */
export function bootId() {
  try { const b = fs.readFileSync("/proc/sys/kernel/random/boot_id", "utf8").trim(); if (b) return b; }
  catch (err) {
    if (err?.code !== "ENOENT" && err?.code !== "EACCES") logProbeOnce("boot-id", `[comp] 读取 boot_id 失败：${err?.code || err?.message}`);
  }
  return "";
}

/** 技能目录名来自组件包里 SKILL.md 的 name：先过白名单，再确认路径就在技能目录下一层 */
export const skillDst = (name, dir = activeSkillsDir()) => {
  if (typeof name !== "string" || !SKILL_NAME_RE.test(name)) return null;
  const dst = path.join(dir, name);
  return path.dirname(dst) === path.resolve(dir) ? dst : null;
};

/** 这条相对路径是不是「share/doc/ 或 glibc/share/doc/ 下、目标已经断了的软链」 */
export function docLinkDangling(rel) {
  if (typeof rel !== "string" || !/^(?:glibc\/)?share\/doc\//.test(rel)) return false;
  const abs = path.join(PREFIX, rel);
  try { if (!fs.lstatSync(abs).isSymbolicLink()) return false; } catch { return false; }
  try { fs.statSync(abs); return false; }
  catch (e) { return e.code === "ENOENT" || e.code === "ENOTDIR"; }
}

/** 安装收尾：本组件放进来的文档软链，目标不在就删掉、不记进清单。 */
export function compDropDanglingDocs(rec) {
  const keep = [];
  let n = 0;
  for (const r of rec.files || []) {
    if (!docLinkDangling(r)) { keep.push(r); continue; }
    try { fs.rmSync(path.join(PREFIX, r), { force: true }); n++; } catch { keep.push(r); }
  }
  if (n) { rec.files = keep; log(`[comp] ${rec.id}：${n} 个文档软链是断的（目标不在包里），没留`); }
  return n;
}

/** 卸载 / 升级后扫一遍 share/doc/，把已经断掉的软链清掉。只删软链本身；返回清掉的条数。 */
export function compSweepDanglingDocs() {
  let n = 0;
  const errs = createPhaseErrorAggregator("清扫悬空文档软链");
  const walk = (rel) => {
    let list; try { list = fs.readdirSync(path.join(PREFIX, rel), { withFileTypes: true }); } catch { return; }
    for (const d of list) {
      const r = rel + "/" + d.name;
      if (d.isDirectory()) { walk(r); continue; }
      if (!d.isSymbolicLink()) continue;
      try { fs.statSync(path.join(PREFIX, r)); }
      catch (e) {
        if (e.code !== "ENOENT" && e.code !== "ENOTDIR") continue;
        try { fs.rmSync(path.join(PREFIX, r), { force: true }); n++; }
        catch (rmErr) { if (rmErr?.code !== "ENOENT") errs.record(r, rmErr); }
      }
    }
  };
  for (const base of ["share/doc", "glibc/share/doc"]) {
    try { if (fs.lstatSync(path.join(PREFIX, base)).isDirectory()) walk(base); }
    catch (err) { if (err?.code !== "ENOENT") errs.record(base, err); }
  }
  errs.flush();
  if (n) log(`[comp] 清掉 ${n} 个悬空的文档软链`);
  return n;
}

/** 磁盘上某个包现在的文件清单（devkit 给每个包写的 var/lib/dpkg/info/<包>.list，绝对路径 → 相对 $PREFIX） */
export function compPkgFiles(pkg) {
  const out = [];
  try {
    for (const l of fs.readFileSync(path.join(PREFIX, "var/lib/dpkg/info", pkg + ".list"), "utf8").split("\n")) {
      const i = l.indexOf("/files/usr/");
      if (i >= 0 && l.length > i + 11) out.push(l.slice(i + 11));
    }
  } catch (err) {
    if (err?.code !== "ENOENT") log(`[comp] 读取包清单失败（${pkg}）：${err?.code || err?.message}`);
  }
  return out;
}

/** 已装组件要用的全部文件：files + shared（旧记录用包内 MANIFEST 补）+ 所带 dpkg 包的磁盘清单 */
export function compNeeds(id, rec) {
  const s = new Set([...(rec.files || []), ...(rec.shared || [])]);
  if (!rec.shared) {
    try {
      for (const line of fs.readFileSync(path.join(PREFIX, "libexec/devkit/components", id, "MANIFEST"), "utf8").split("\n")) {
        const rel = line.split(" ").slice(2).join(" ");
        if (rel) s.add(rel);
      }
    } catch (err) {
      if (err?.code !== "ENOENT") log(`[comp] 读取旧组件 MANIFEST 失败（${id}）：${err?.code || err?.message}`);
    }
  }
  for (const r of [...s]) { const m = PKG_LIST.exec(r); if (m) for (const f of compPkgFiles(m[1])) s.add(f); }
  return s;
}

/** 这条记录还属于当前工具包吗：base 对不上的记录，文件已随旧工具包没了 */
export function compOnDevkit(rec, dk = devkitIdentity()) {
  return !!(rec && dk && rec.base === dk.sha256);
}

// 版本号比较：数字段逐段比，缺的当 0
export function compVerCmp(a, b) {
  const x = String(a).split("."), y = String(b).split(".");
  for (let i = 0; i < Math.max(x.length, y.length); i++) {
    const d = (+x[i] || 0) - (+y[i] || 0);
    if (d) return d;
  }
  return 0;
}

// 索引里的构建是不是比已装记录旧（版本缺失时一律不当旧，宁可照旧显示可更新，也不误拦，195-V.1）
export function compOlder(build, rec) {
  return !!(build && rec && typeof build.version === "string" && build.version &&
    typeof rec.version === "string" && rec.version && compVerCmp(build.version, rec.version) < 0);
}

/** MCP 组件（索引里带 mcp: { name, bin }）：名字、命令都过白名单 */
export function compMcpSpec(entry) {
  const m = entry && entry.mcp;
  if (!m || typeof m !== "object") return null;
  const name = String(m.name || ""), bin = String(m.bin || "");
  if (!/^[a-z0-9][a-z0-9-]{0,39}$/.test(name) || !/^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(bin)) return null;
  return { name, bin };
}

// 分批递归删一棵树：大组件的暂存 / 备份有几百 MB 几千文件，同步 rm 会占死事件循环被看门狗杀（复核 R2-P2-4）
export async function rmTreeBatched(p, beat = () => {}) {
  const fileErrs = createPhaseErrorAggregator(`分批清理文件（${path.basename(p)}）`);
  const dirErrs = createPhaseErrorAggregator(`分批清理目录（${path.basename(p)}）`);
  const ents = [];
  (function walk(rel) {
    let ds; try { ds = fs.readdirSync(path.join(p, rel), { withFileTypes: true }); } catch { return; }
    for (const d of ds) {
      const r = rel ? rel + "/" + d.name : d.name;
      if (d.isDirectory()) walk(r); else ents.push(r);
    }
  })("");
  for (let i = 0; i < ents.length; i++) {
    try { fs.unlinkSync(path.join(p, ents[i])); }
    catch (err) { if (err?.code !== "ENOENT") fileErrs.record(ents[i], err); }
    await breathe();
    if ((i & 255) === 0) beat(i + 1);
  }
  fileErrs.flush();
  const dirs = [];
  (function walkDirs(rel) {
    let ds; try { ds = fs.readdirSync(path.join(p, rel), { withFileTypes: true }); } catch { return; }
    for (const d of ds) {
      const r = rel ? rel + "/" + d.name : d.name;
      if (d.isDirectory()) { walkDirs(r); dirs.push(r); }
    }
  })("");
  for (let i = 0; i < dirs.length; i++) {
    try { fs.rmdirSync(path.join(p, dirs[i])); }
    catch (err) { if (err?.code !== "ENOENT" && err?.code !== "ENOTEMPTY" && err?.code !== "EEXIST") dirErrs.record(dirs[i], err); }
    if ((i & 255) === 0) { await breathe(); beat(i + 1); }
  }
  try { fs.rmdirSync(p); }
  catch (err) { if (err?.code !== "ENOENT" && err?.code !== "ENOTEMPTY" && err?.code !== "EEXIST") dirErrs.record(p, err); }
  dirErrs.flush();
  return { fileErrors: fileErrs.count, dirErrors: dirErrs.count, firstError: fileErrs.firstReason || dirErrs.firstReason };
}

// 暂存区是所有组件共用的：只清这一个组件自己的东西（<id>-<sha12>.tar.gz[.part]、解包目录 <id> 和 <id>.old 备份）
export async function compClearStage(id, beat = () => {}) {
  const stage = path.join(COMP_DIR, ".staging");
  let list = []; try { list = fs.readdirSync(stage); } catch { return; }
  if (!/^[a-z0-9][a-z0-9-]*$/.test(id)) return;
  const mine = new RegExp("^" + id + "(-[0-9a-f]{12}\\.tar\\.gz(\\.part(\\.seg)?)?|\\.old)$");
  const errs = createPhaseErrorAggregator(`${id} 清理暂存项`);
  for (const n of list) {
    if (n !== id && !mine.test(n)) continue;
    const t = path.join(stage, n);
    try {
      if (fs.lstatSync(t).isDirectory()) await rmTreeBatched(t, beat);
      else fs.unlinkSync(t);
    } catch (err) {
      if (err?.code !== "ENOENT") errs.record(n, err);
    }
  }
  errs.flush();
}

/**
 * 创建与单次模块实例绑定的组件记录存储与跨组件串行文件锁（保证 `?i=` 重载隔离缓存）。
 */
export function createCompStore() {
  const COMP_REC_CACHE = new Map();
  let compFsTail = Promise.resolve();

  function compFsExclusive(fn) {
    // 链上一步失败不影响后面排队的人；异常原样交给对应调用方，链尾只吞掉传递态
    const run = compFsTail.catch((err) => { void err; }).then(fn);
    compFsTail = run.catch((err) => { void err; });
    return run;
  }

  /** 读组件记录，返回 { rec, missing, bad }（195-Z.11） */
  function compRecordInfo(id) {
    const f = compRecFile(id);
    let st;
    try { st = fs.lstatSync(f, { bigint: true }); }
    catch (e) { COMP_REC_CACHE.delete(id); return { rec: null, missing: e.code === "ENOENT", bad: e.code !== "ENOENT" }; }
    if (!st.isFile()) { COMP_REC_CACHE.delete(id); return { rec: null, missing: false, bad: true }; }
    const cacheable = st.size > 4096n;
    const sig = cacheable ? `${st.dev}:${st.ino}:${st.mtimeNs}:${st.ctimeNs}:${st.size}` : "";
    if (cacheable) {
      const hit = COMP_REC_CACHE.get(id);
      if (hit && hit.sig === sig) return hit.info;
    } else {
      COMP_REC_CACHE.delete(id);
    }
    const t = readSmall(f, MAX_COMP_RECORD_BYTES);
    if (t == null) { const info = { rec: null, missing: false, bad: true }; if (cacheable) COMP_REC_CACHE.set(id, { sig, info }); return info; }
    try {
      const j = JSON.parse(t);
      if (!j || typeof j !== "object" || Array.isArray(j)) { const info = { rec: null, missing: false, bad: true }; if (cacheable) COMP_REC_CACHE.set(id, { sig, info }); return info; }
      const info = { rec: j, missing: false, bad: false };
      if (cacheable) COMP_REC_CACHE.set(id, { sig, info });
      return info;
    } catch { const info = { rec: null, missing: false, bad: true }; if (cacheable) COMP_REC_CACHE.set(id, { sig, info }); return info; }
  }

  function compRecord(id) { return compRecordInfo(id).rec; }

  /** 写组件记录：临时文件 + fsync + 换名（195-Z.10） */
  function compWriteRecord(id, rec) {
    COMP_REC_CACHE.delete(id);
    return writeAtomic(compRecFile(id), JSON.stringify(rec, null, 1));
  }

  function compRemovalRecord(id) {
    let st;
    try { st = fs.lstatSync(compRecFile(id)); }
    catch (e) { if (e.code === "ENOENT") return { exists: false, rec: null }; throw e; }
    const rec = st.isFile() && !st.isSymbolicLink() ? compRecord(id) : null;
    const valid = rec && typeof rec === "object" && !Array.isArray(rec) && rec.id === id &&
      Array.isArray(rec.files) && rec.files.every(safeModRel) && (!rec.skill || !!skillDst(rec.skill));
    return { exists: true, rec: valid ? rec : null };
  }

  /** 已装、且装在当前工具包上的组件记录（id → rec）；installing 也算；坏记录按 MANIFEST 保守认领 */
  function compRecords() {
    const out = new Map(), dk = devkitIdentity();
    try {
      for (const f of fs.readdirSync(COMP_DIR)) if (f.endsWith(".json")) {
        const id = f.slice(0, -5);
        if (RETIRED_COMPONENTS.has(id)) continue;
        const r = compRecord(id);
        if (r && (r.state === "ok" || r.state === "installing" || r.state === "removing") && dk && r.base === dk.sha256) out.set(id, r);
        else if (!r) {
          try { if (fs.existsSync(path.join(PREFIX, "libexec/devkit/components", id, "MANIFEST"))) out.set(id, { files: [], shared: [] }); }
          catch (err) { log(`[comp] 检查损坏记录 MANIFEST 失败（${id}）：${err?.code || err?.message}`); }
        }
      }
    } catch (err) {
      if (err?.code !== "ENOENT") log(`[comp] 读取已装组件记录列表失败：${err?.code || err?.message}`);
    }
    return out;
  }

  /** 已装的组件里，requires 了 id 的那些（装在旧工具包上的不算） */
  function compUsers(id, dk = devkitIdentity(), recMap = null) {
    const out = [];
    if (recMap) {
      for (const [oid, r] of recMap) {
        if (oid !== id && compOnDevkit(r, dk) && (r.requires || []).includes(id)) out.push(oid);
      }
      return out;
    }
    try {
      for (const f of fs.readdirSync(COMP_DIR)) {
        if (!f.endsWith(".json") || f === id + ".json") continue;
        const r = compRecord(f.slice(0, -5));
        if (compOnDevkit(r, dk) && (r.requires || []).includes(id)) out.push(f.slice(0, -5));
      }
    } catch (err) {
      if (err?.code !== "ENOENT") log(`[comp] 检查组件依赖者列表失败：${err?.code || err?.message}`);
    }
    return out;
  }

  /** 没人认领的旧文件：不在任何 dpkg 包清单里，也没有其他已装组件在用 */
  function compOrphans(list, selfId) {
    const owned = new Set();
    try {
      for (const f of fs.readdirSync(path.join(PREFIX, "var/lib/dpkg/info")))
        if (f.endsWith(".list")) for (const r of compPkgFiles(f.slice(0, -5))) owned.add(r);
    } catch (err) {
      if (err?.code !== "ENOENT") log(`[comp] 读取 dpkg 包列表失败：${err?.code || err?.message}`);
    }
    for (const [id, rec] of compRecords()) if (id !== selfId) for (const r of compNeeds(id, rec)) owned.add(r);
    const out = new Set();
    const orphanErrs = createPhaseErrorAggregator(`${selfId || "comp"} 检查孤儿文件`);
    for (const r of list) {
      const own = selfId && (r.startsWith("lib/" + selfId + "/") || r.startsWith("share/" + selfId + "/"));
      if (!(r.startsWith("bin/") || own) || owned.has(r)) continue;
      try { const st = fs.lstatSync(path.join(PREFIX, r)); if (st.isFile() || (own && st.isSymbolicLink())) out.add(r); }
      catch (err) { if (err?.code !== "ENOENT") orphanErrs.record(r, err); }
    }
    orphanErrs.flush();
    return out;
  }

  return {
    compFsExclusive,
    compRecordInfo,
    compRecord,
    compWriteRecord,
    compRemovalRecord,
    compRecords,
    compUsers,
    compOrphans,
  };
}

/** 严格读取单个组件记录 JSON（与 comp-store 共享 8 MiB 上限与非软链普通文件校验，供 runtime-assets 快照复用） */
export function readCompRecordFileStrict(filePath) {
  let st;
  try { st = fs.lstatSync(filePath); }
  catch (e) { return { ok: false, missing: e?.code === "ENOENT", bad: e?.code !== "ENOENT", reason: e?.code || "stat_failed", rec: null }; }
  if (st.isSymbolicLink() || !st.isFile()) return { ok: false, missing: false, bad: true, reason: st.isSymbolicLink() ? "symlink" : "not_file", rec: null };
  if (st.size > MAX_COMP_RECORD_BYTES) return { ok: false, missing: false, bad: true, reason: "oversized", rec: null };
  const raw = readSmall(filePath, MAX_COMP_RECORD_BYTES);
  if (raw == null) return { ok: false, missing: false, bad: true, reason: "read_failed", rec: null };
  try {
    const j = JSON.parse(raw);
    if (!j || typeof j !== "object" || Array.isArray(j)) return { ok: false, missing: false, bad: true, reason: "invalid_json_shape", rec: null };
    return { ok: true, missing: false, bad: false, reason: "", rec: j };
  } catch {
    return { ok: false, missing: false, bad: true, reason: "invalid_json", rec: null };
  }
}

const eqCmdPath = (a, b) => {
  const sa = String(a || "").trim(), sb = String(b || "").trim();
  if (!sa || !sb) return false;
  return sa === sb || (path.isAbsolute(sa) && path.isAbsolute(sb) && path.resolve(sa) === path.resolve(sb));
};

/** 从组件安装记录派生受管 MCP 可执行目标路径集合（严格优先级：mcpTarget > mcpBin > mcpOwnedTargets > files/bin） */
export function deriveComponentMcpTargets(rec, prefix = PREFIX) {
  if (!rec || typeof rec !== "object") return [];
  if (typeof rec.mcpTarget === "string" && rec.mcpTarget.trim()) return [rec.mcpTarget.trim()];
  if (typeof rec.mcpBin === "string" && rec.mcpBin.trim() && prefix) return [path.join(prefix, "bin", rec.mcpBin.trim())];
  const saved = Array.isArray(rec.mcpOwnedTargets) ? rec.mcpOwnedTargets.filter((t) => typeof t === "string" && t.trim()) : [];
  if (saved.length) return [...new Set(saved.map((t) => t.trim()))];
  const out = new Set();
  if (prefix) {
    for (const rel of Array.isArray(rec.files) ? rec.files : []) if (typeof rel === "string" && /(?:^|\/)bin\//.test(rel)) out.add(path.join(prefix, rel));
    for (const b of Array.isArray(rec.bin) ? rec.bin : []) if (typeof b === "string" && b.trim()) out.add(path.join(prefix, "bin", b.trim()));
  }
  return [...out];
}

/** 核验某条 MCP 配置是否确实归属指定组件（绝不按名称盲猜：组件 MCP 必为受管 stdio 命令） */
export function matchesComponentMcpDef(rec, def, prefix = PREFIX) {
  if (!rec || typeof rec !== "object" || !def || typeof def !== "object") return false;
  if (def.url || def.serverUrl || def.type === "http" || def.type === "sse") return false;
  const cmd = String(def.command || "").trim();
  if (!cmd) return false;
  const targets = deriveComponentMcpTargets(rec, prefix);
  // 兼容旧版未记录 mcpTarget/mcpBin/bin 的存量记录：仅当仍为 stdio 定义时放行（HTTP/SSE 已被上方拦截）
  return targets.length ? targets.some((t) => eqCmdPath(cmd, t)) : true;
}

/** MCP 编辑或改名后同步受管组件记录：仍指向组件目标则联动新名，已被用户替换为其他定义则解除归属 */
export function syncCompMcpRecordsOnEdit(oldName, newName, nextDef, prevDef, prefix = PREFIX) {
  const compDir = prefix ? path.join(path.dirname(prefix), "components") : COMP_DIR;
  if (!compDir || !oldName) return 0;
  let ents = [];
  try { ents = fs.readdirSync(compDir); } catch { /* 组件目录未就绪时跳过 */ return 0; }
  let updated = 0;
  for (const name of ents) {
    if (!name.endsWith(".json") || name.startsWith(".")) continue;
    const fp = path.join(compDir, name);
    const rd = readCompRecordFileStrict(fp);
    if (!rd.ok || !rd.rec || rd.rec.mcp !== oldName) continue;
    if (!matchesComponentMcpDef(rd.rec, prevDef, prefix)) continue;
    const nextRec = { ...rd.rec };
    const sameCmd = !prevDef?.command || eqCmdPath(prevDef.command, nextDef?.command);
    if (sameCmd && matchesComponentMcpDef(rd.rec, nextDef, prefix)) {
      if (newName === oldName && nextRec.mcpTarget) continue;
      nextRec.mcp = newName;
      if (!nextRec.mcpTarget && prevDef?.command) nextRec.mcpTarget = String(prevDef.command).trim();
    } else {
      delete nextRec.mcp;
      delete nextRec.mcpTarget;
      delete nextRec.mcpBin;
    }
    if (writeAtomic(fp, JSON.stringify(nextRec, null, 1))) updated++;
  }
  return updated;
}
