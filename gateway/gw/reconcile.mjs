// ── 状态对账：各本「记录」和磁盘上实际的东西对一遍 ─────────────────────────────
//
// 0.3.9–0.3.11 的问题几乎都是两本账对不上，而且都要等到卸载 / 升级时才露馅：
// 组件记录说装着、文件已随旧 usr 没了；dpkg 清单写 /data/data、比对时拿 /data/user/0；模块 .ok 在、文件不全……
// 这里主动核一遍，只读不改：网关启动 1 分钟后一次，设置页「排障」里可以随时再核。
//   · 工具包：.devkit-ok 在不在；Antigravity CLI 程序在不在
//   · 组件（files/components/<id>.json）：没写完的记录、装在旧工具包上的、记录里的文件 / 命令不在、路径格式不对
//   · 包清单（var/lib/dpkg/info/*.list）：前缀是不是本应用；列的文件在不在
//   · 模块（libexec/devkit/modules/<id>/）：.ok 与 MANIFEST 是否成对；FILES 里的文件在不在
// 结果：GET /api/reconcile（?run=1 重核；?format=selftest 出 PASS/FAIL 行给 cccodroid-selftest），
// 本机实况里告诉 Claude，问题有变化时记一笔修复账本。
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, LIVE, PATHS, PREFIX, log, reqLang, tr, tz } from "./config.mjs";
import { ledger } from "./claude.mjs";
import { COMP_DIR, breathe, compRecord, compRepair, devkitIdentity } from "./components.mjs";
import { modInstalled, modRepair, modulesInfo } from "./modules.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { privCall } from "./usage.mjs";
import { saveState } from "./statefile.mjs";
import { getEngineName, housekeepPort } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import {
  buildCrossPkgReplacer, buildMirrorSpec, relocateMirrorsUnderDataDir, resolveExistingMirrorRel,
  rewriteDpkgListText, syncMirrorFilesList, verifyNoSymlinkChain, writePatchedFile,
} from "./comp-relocate.mjs";

const STATE = PREFIX ? path.join(CFG.home, ".cache", "cccodroid", "reconcile.json") : "";
let last = null, busy = null, reconcileRuns = 0;
// 「修补」动作（act）：comp / mod 在网关里重装并等它做完；devkit / claude 交给应用（「设置 → 更新」里那两个按钮做的事）。
// 没有 act 的（路径格式不对、清单前缀不对）没法自动修，照旧只给文字建议
const ACTS = ["comp", "mod", "devkit", "claude", "agy", "codex"];
const ID_RE = /^[a-z0-9][a-z0-9._-]{0,63}$/;
function actOk(a) { return !!a && typeof a === "object" && ACTS.includes(a.t) && (a.t === "devkit" || a.t === "claude" || a.t === "agy" || a.t === "codex" || (typeof a.id === "string" && ID_RE.test(a.id))); }
function normAct(f, a) {
  if (!a || !actOk(a)) return null;
  if (engineProfile(getEngineName()).isCodex && (a.t === "agy" || a.t === "claude") && (f.key === "codex" || f.key === "agy")) return { t: "codex" };
  return a;
}
// 上次的结果存在 home 下（同 uid 能写），读回来只认形状对的：findings 得是对象数组（审查 11-05 第 19 组 1 + Lean Reconcile-CE6b）
try { last = JSON.parse(fs.readFileSync(STATE, "utf8")); } catch { /* 缓存缺失或损坏时忽略 */ }
if (!last || typeof last !== "object" || !Array.isArray(last.findings)) last = null;
else last.findings = last.findings.filter((f) => f && typeof f === "object" && typeof f.key === "string" && typeof f.k === "string"
  && (f.v == null || typeof f.v === "object") && (f.fix == null || typeof f.fix === "string"))
  .map((f) => ({
    ...f,
    ...(f.samples !== undefined ? { samples: Array.isArray(f.samples) ? f.samples.filter((x) => typeof x === "string") : [] } : {}),
    act: f.act == null ? null : normAct(f, f.act),
  }));
/** 拼进系统提示的：压成一行、限长 —— 字段来自组件 / 模块记录和上面那份缓存，别让换行把「## 新规则」带进去 */
const one = (x, n = 260) => String(x == null ? "" : x).replace(/[\u0000-\u001f\u007f\u2028\u2029]+/g, " ").slice(0, n);

const exists = (f) => { try { fs.lstatSync(f); return true; } catch { return false; } };
const readLines = (f) => { try { return fs.readFileSync(f, "utf8").split("\n").filter(Boolean); } catch { return null; } };
/** 把软链目标解析为相对 $PREFIX 的路径（指向工具包外部返回 null） */
function linkTargetRel(rel, link) {
  let t;
  if (link.startsWith("/")) {
    const pre = PREFIX ? PREFIX.replace(/\/+$/, "") : "";
    if (pre && link.startsWith(pre + "/")) t = link.slice(pre.length + 1);
    else {
      const m = /^\/data\/(?:data|user\/\d+|user_de\/\d+)\/[^/]+\/files\/usr\/(.+)$/.exec(link);
      if (m) t = m[1];
      else return null;                        // 指到工具包外面：不归任何清单管
    }
  } else t = path.posix.normalize(path.posix.join(path.posix.dirname(rel), link));
  t = t.replace(/\/+$/, "");
  return t && !t.startsWith("../") && t !== ".." ? t : null;
}
/** 断掉的软链算不算缺：仅当目标在清单归属内且在 $PREFIX 下确实不存在时才算缺（0.6.11 真机） */
function linkTargetOwned(owned, rel, link) {
  if (!owned) return true;
  const t = linkTargetRel(rel, link);
  return t !== null && owned.has(t);
}
/** 这条相对路径算不算缺：纯 lstatSync 检查条目本身与 $PREFIX 内软链目标，避免异包绝对软链因 statSync 跟随不存在的异包路径被误判坏包 */
function gone(owned, goneCache, rel, seen = null) {
  if (goneCache && goneCache.has(rel)) return goneCache.get(rel);
  const f = path.join(PREFIX, rel);
  let res = false, st;
  try { st = fs.lstatSync(f); } catch { /* ignore missing path */ res = true; }
  if (!res && st.isSymbolicLink()) {
    let l;
    try { l = fs.readlinkSync(f); } catch { /* ignore readlink error */ res = true; }
    if (!res) {
      const t = linkTargetRel(rel, l);
      if (t !== null) {
        const nextSeen = seen ? new Set(seen) : new Set([rel]);
        if (nextSeen.has(t)) res = !owned || owned.has(t);
        else {
          nextSeen.add(t);
          let tst = null;
          try { tst = fs.lstatSync(path.join(PREFIX, t)); } catch { /* ignore missing target */ }
          res = !tst ? linkTargetOwned(owned, rel, l) : (tst.isSymbolicLink() ? gone(owned, goneCache, t, nextSeen) : false);
        }
      } else res = false;
    }
  }
  if (goneCache && !seen) goneCache.set(rel, res);
  return res;
}
/** share/doc/ 下的是文档（Termux 包的 copyright 多是指向不在包里的 LICENSES 的断链，components.mjs 装完还会清掉）：
 *  缺了不影响任何功能，不算缺。以前照算，排障页报「模块少了 N 个文件」、提示重装也修不好（0.6.11 真机） */
const isDoc = (r) => /(^|\/)share\/doc\//.test(r);
/** 一串相对 $PREFIX 的路径里不在磁盘上的（软链跟到目标）。每 256 个让出一次事件循环：
 *  本机要扫约 14.4 万路径，以前一次同步跑完，启动后头几秒的请求/SSE 全被堵住（0.6.9 审计 195-I.3） */
async function missingOf(owned, goneCache, rels) {
  const out = [];
  let n = 0;
  for (const r of rels) {
    if (!isDoc(r) && gone(owned, goneCache, r)) out.push(r);
    if ((++n & 255) === 0) await breathe();
  }
  return out;
}
const badRel = (r) => typeof r !== "string" || !r || r.startsWith("/") || r.split("/").includes("..");

// 本应用的包名（清单前缀要对得上的那个）：/data/user/0/<包>/files/usr 或 /data/data/<包>/files/usr（工作资料分区是 /data/user_de/N）
const OWN = PREFIX ? (/\/data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+)\/files\/usr\/?$/.exec(PREFIX) || [])[1] || "" : "";

const comp = (id) => ({ t: "comp", id }), mod = (id) => ({ t: "mod", id }), DEVKIT = { t: "devkit" };

const KNOWN_MIRROR_ROOTS = ["lib/racket/compiled", "share/gdb/auto-load"];
const MIRROR_ROOT_EXTRACT_RE = /^(.*?)(?:^|\/)data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+)(?:\/|$)/;
const MIRROR_MISSING_RE = /(?:^|\/)data\/(?:data|user\/\d+|user_de\/\d+)(?:\/|$)/;
const MIRROR_HEAL_LOCK_STALE_MS = 120_000;
const isRealDir = (p) => { try { return fs.lstatSync(p).isDirectory(); } catch { /* 路径不存在时返回 false */ return false; } };
const isSafeMirrorRootRel = (r) => typeof r === "string" && !!r && !r.startsWith("/") && !r.includes("\0") && r.split("/").every((s) => s && s !== "." && s !== "..");

function acquireMirrorHealLock(usrDir) {
  const tmpDir = path.join(usrDir, "tmp");
  let tmpSt = null;
  try { tmpSt = fs.lstatSync(tmpDir); } catch { /* tmp 尚不存在时按需创建 */ }
  if (tmpSt) { if (tmpSt.isSymbolicLink() || !tmpSt.isDirectory()) return null; }
  else { try { fs.mkdirSync(tmpDir, { recursive: true }); } catch { /* 无法建 tmp 目录则跳过自愈 */ return null; } }
  const lockPath = path.join(tmpDir, ".mirror-heal.lock");
  const flags = fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_WRONLY | (fs.constants.O_NOFOLLOW || 0);
  for (let attempt = 0; attempt < 2; attempt++) {
    let fd = -1;
    try { fd = fs.openSync(lockPath, flags, 0o600); fs.writeSync(fd, `${process.pid}:${Date.now()}\n`); fs.closeSync(fd); return lockPath; }
    catch (e) {
      if (fd >= 0) try { fs.closeSync(fd); } catch { /* 忽略关闭锁句柄失败 */ }
      if (e?.code !== "EEXIST" || attempt > 0) return null;
      try { if (Date.now() - fs.lstatSync(lockPath).mtimeMs <= MIRROR_HEAL_LOCK_STALE_MS) return null; fs.unlinkSync(lockPath); }
      catch { /* 陈旧锁检测或清理失败时放弃 */ return null; }
    }
  }
  return null;
}

function collectMetadataMirrorRoots(usrDir, spec, roots) {
  const addFromRel = (rel) => {
    if (typeof rel !== "string" || !rel.includes("data/")) return;
    const m = MIRROR_ROOT_EXTRACT_RE.exec(rel), rootRel = m && spec.mirrorPkgs.has(m[2]) ? m[1].replace(/\/+$/, "") : "";
    if (isSafeMirrorRootRel(rootRel)) roots.add(rootRel);
  };
  const metas = [path.join(usrDir, ".devkit-manifest"), path.join(usrDir, "libexec/devkit/MANIFEST"), path.join(usrDir, "libexec/devkit/FILES")];
  const modsDir = path.join(usrDir, "libexec/devkit/modules");
  if (isRealDir(modsDir)) for (const d of fs.readdirSync(modsDir, { withFileTypes: true })) if (d.isDirectory()) for (const n of ["MANIFEST.local", "MANIFEST", "FILES"]) metas.push(path.join(modsDir, d.name, n));
  const infoDir = path.join(usrDir, "var/lib/dpkg/info");
  if (isRealDir(infoDir)) for (const d of fs.readdirSync(infoDir, { withFileTypes: true })) if (d.isFile() && d.name.endsWith(".list")) metas.push(path.join(infoDir, d.name));
  for (const mf of metas) {
    let st; try { st = fs.lstatSync(mf); } catch { /* 清单不存在跳过 */ continue; }
    if (st.isSymbolicLink() || !st.isFile()) continue;
    const base = path.basename(mf), isList = base.endsWith(".list"), isMan = base.startsWith("MANIFEST") || base === ".devkit-manifest";
    let lines; try { lines = fs.readFileSync(mf, "utf8").split("\n"); } catch { /* 忽略不可读清单 */ continue; }
    for (const line of lines) {
      if (!line.includes("data/")) continue;
      let rel = line;
      if (isList) {
        if (line.startsWith(spec.targetUsr + "/")) rel = line.slice(spec.targetUsr.length + 1);
        else { const idx = line.indexOf("/files/usr/"); if (idx < 0) continue; rel = line.slice(idx + 11); }
      } else if (isMan) { const s1 = line.indexOf(" "), s2 = s1 > 0 ? line.indexOf(" ", s1 + 1) : -1; if (s2 <= s1) continue; rel = line.slice(s2 + 1); }
      addFromRel(rel);
    }
  }
  const compDir = path.join(path.dirname(usrDir), "components");
  if (isRealDir(compDir)) for (const d of fs.readdirSync(compDir, { withFileTypes: true })) {
    if (!d.isFile() || !d.name.endsWith(".json") || d.name === "openai-bridge.json") continue;
    const abs = path.join(compDir, d.name);
    let rec; try { const st = fs.lstatSync(abs); if (st.isSymbolicLink() || !st.isFile()) continue; rec = JSON.parse(fs.readFileSync(abs, "utf8")); } catch { /* 忽略不可读组件记录 */ continue; }
    if (rec && typeof rec === "object") for (const k of ["files", "shared"]) if (Array.isArray(rec[k])) for (const r of rec[k]) addFromRel(r);
  }
}

function syncMirrorManifest(usrDir, srcMan, dstMan, spec, rehashed) {
  let srcSt; try { srcSt = fs.lstatSync(srcMan); } catch { /* 清单不存在跳过 */ return false; }
  if (srcSt.isSymbolicLink() || !srcSt.isFile()) return false;
  try { const dstSt = fs.lstatSync(dstMan); if (dstSt.isSymbolicLink() || !dstSt.isFile()) return false; } catch { /* 目标尚未创建继续 */ }
  const raw = fs.readFileSync(srcMan, "utf8"), trailingNl = raw.endsWith("\n"), lines = raw.split("\n"), limit = trailingNl ? lines.length - 1 : lines.length, out = [];
  let changed = false;
  for (let i = 0; i < limit; i++) {
    let line = lines[i];
    const s1 = line.indexOf(" "), s2 = s1 > 0 ? line.indexOf(" ", s1 + 1) : -1;
    if (s2 > s1) {
      const rel = line.slice(s2 + 1), mapped = resolveExistingMirrorRel(usrDir, rel, spec), nextHash = rehashed && rehashed.get(mapped);
      if (nextHash) { const nextLine = `${nextHash} ${mapped}`; if (nextLine !== line) { line = nextLine; changed = true; } }
      else if (mapped !== rel) { line = line.slice(0, s2 + 1) + mapped; changed = true; }
    }
    out.push(line);
  }
  if (!changed) return false;
  writePatchedFile(dstMan, srcSt, Buffer.from(out.join("\n") + (trailingNl ? "\n" : ""), "utf8"));
  return true;
}

/** 幂等原地自愈嵌套镜像目录（如 lib/racket/compiled/data/data/<oldPkg>/files/usr）与全部清单，无需重下。 */
export function healNestedMirrors(usrDir, targetPrefix = usrDir, { scanMetadata = false } = {}) {
  const out = { movedDirs: 0, movedFiles: 0, syncedMeta: 0 }, spec = buildMirrorSpec(targetPrefix);
  if (!usrDir || !spec || !isRealDir(usrDir) || spec.toPkg === "ha.chi.neo") return out;
  const lockPath = acquireMirrorHealLock(usrDir);
  if (!lockPath) return out;
  try {
    let realUsr; try { realUsr = fs.realpathSync(usrDir); } catch { /* 无法解析 usr 路径则放弃 */ return out; }
    const roots = new Set();
    for (const kr of KNOWN_MIRROR_ROOTS) if (isRealDir(path.join(usrDir, kr, "data"))) roots.add(kr);
    if (scanMetadata) collectMetadataMirrorRoots(usrDir, spec, roots);
    const { replace } = buildCrossPkgReplacer([...spec.foreignPkgs], spec.targetUsr);
    const rewriteLink = replace ? (lt) => lt.startsWith("/") ? replace(lt, false)[0] : lt : null;
    const moveRoots = (list) => {
      for (const rootRel of list) {
        if (!isSafeMirrorRootRel(rootRel) || !verifyNoSymlinkChain(usrDir, rootRel, true)) continue;
        const mr = path.join(usrDir, rootRel);
        let realMr = ""; try { realMr = fs.realpathSync(mr); } catch { /* 忽略不可解析镜像根 */ continue; }
        if (!realMr.startsWith(realUsr + path.sep) || !isRealDir(path.join(mr, "data"))) continue;
        const r = relocateMirrorsUnderDataDir(mr, spec, rewriteLink);
        out.movedDirs += r.movedDirs; out.movedFiles += r.movedFiles;
      }
    };
    moveRoots(roots);
    if (!scanMetadata && out.movedDirs === 0 && out.movedFiles === 0) return out;
    if (!scanMetadata) {
      const extra = new Set();
      collectMetadataMirrorRoots(usrDir, spec, extra);
      for (const r of roots) extra.delete(r);
      moveRoots(extra);
    }
    const rehashed = new Map(), recordHash = (rel, abs) => {
      try { const buf = fs.readFileSync(abs); rehashed.set(rel, `${crypto.createHash("sha256").update(buf).digest("hex")} ${buf.length}`); }
      catch { /* 忽略并发消失的文件 */ }
    };
    const syncF = (rel) => { const abs = path.join(usrDir, rel); if (syncMirrorFilesList(usrDir, abs, spec)) { out.syncedMeta++; recordHash(rel, abs); } };
    syncF("libexec/devkit/FILES");
    const modsDir = path.join(usrDir, "libexec/devkit/modules");
    const modNames = isRealDir(modsDir) ? fs.readdirSync(modsDir, { withFileTypes: true }).filter((d) => d.isDirectory()).map((d) => d.name) : [];
    for (const name of modNames) syncF(`libexec/devkit/modules/${name}/FILES`);
    const infoDir = path.join(usrDir, "var/lib/dpkg/info");
    if (isRealDir(infoDir)) for (const d of fs.readdirSync(infoDir, { withFileTypes: true })) {
      if (!d.isFile() || !d.name.endsWith(".list")) continue;
      const abs = path.join(infoDir, d.name), txt = fs.readFileSync(abs, "latin1");
      if (!txt.includes("data/")) continue;
      const upd = rewriteDpkgListText(usrDir, txt, spec);
      if (upd !== txt) { writePatchedFile(abs, fs.lstatSync(abs), Buffer.from(upd, "latin1")); out.syncedMeta++; recordHash(`var/lib/dpkg/info/${d.name}`, abs); }
    }
    const compDir = path.join(path.dirname(usrDir), "components");
    if (isRealDir(compDir)) for (const d of fs.readdirSync(compDir, { withFileTypes: true })) {
      if (!d.isFile() || !d.name.endsWith(".json") || d.name === "openai-bridge.json") continue;
      const abs = path.join(compDir, d.name);
      let st, rec; try { st = fs.lstatSync(abs); if (st.isSymbolicLink() || !st.isFile()) continue; rec = JSON.parse(fs.readFileSync(abs, "utf8")); } catch { /* 忽略不可读组件记录 */ continue; }
      if (!rec || typeof rec !== "object") continue;
      let changed = false;
      for (const k of ["files", "shared"]) if (Array.isArray(rec[k])) rec[k] = rec[k].map((r) => { if (typeof r !== "string" || !r.includes("data/")) return r; const m = resolveExistingMirrorRel(usrDir, r, spec); if (m !== r) changed = true; return m; });
      if (changed) { writePatchedFile(abs, st, Buffer.from(JSON.stringify(rec) + "\n", "utf8")); out.syncedMeta++; }
    }
    const localBase = path.join(usrDir, ".devkit-manifest"), origBase = path.join(usrDir, "libexec/devkit/MANIFEST");
    if (syncMirrorManifest(usrDir, exists(localBase) ? localBase : origBase, localBase, spec, rehashed)) out.syncedMeta++;
    for (const name of modNames) {
      const d = path.join(modsDir, name), localM = path.join(d, "MANIFEST.local"), origM = path.join(d, "MANIFEST");
      if (syncMirrorManifest(usrDir, exists(localM) ? localM : origM, localM, spec, rehashed)) out.syncedMeta++;
    }
    return out;
  } finally { try { fs.unlinkSync(lockPath); } catch { /* 忽略释放锁文件失败 */ } }
}

/** 核一遍，返回 { at, findings:[{key, level:error|warn|info, k, v, fix, samples, act}] }。k/v 是 tz 的原句和变量，出门时再翻 */
export async function reconcileNow(deepHealed = false) {
  if (PREFIX && !deepHealed) {
    try {
      const h = healNestedMirrors(PREFIX, PREFIX, { scanMetadata: false });
      if (h.movedFiles || h.movedDirs || h.syncedMeta) log(`[reconcile] 嵌套镜像原地自愈：目录 ${h.movedDirs}、文件 ${h.movedFiles}、清单 ${h.syncedMeta}`);
    } catch (e) { log("[reconcile] 嵌套镜像自愈跳过：" + (e && e.message)); }
  }
  const F = [];
  let sawMirrorMissing = false;
  // 单轮局部 owned 与 lstat 缓存，彻底避免并发 reconcileNow 互相清空全局状态（P1-09 + Lean Reconcile-CE6a）
  const owned = new Set();
  const goneCache = new Map();
  // k、fix 用 tz() 包着：不带变量时原样返回，只是让 i18n/scan.mjs 把它们收进词典
  const add = (key, level, k, v, fix, samples, act) => F.push({ key, level, k, v: v || null, fix: fix || "", ...(samples && samples.length ? { samples: samples.slice(0, 8) } : {}), act: act && actOk(act) ? act : null });
  const dk = devkitIdentity();
  if (!dk) add("devkit", "error", tz("找不到工具包的安装标记（.devkit-ok），工具包可能没装完"), null, tz("设置 → 更新：修复工具包"), null, DEVKIT);
  const cliFindings = await housekeepPort().reconcileCli({ home: CFG.home, prefix: PREFIX });
  for (const cf of cliFindings || []) add(cf.key, cf.level, cf.k, cf.v, cf.fix, cf.samples, cf.act);

  // ── 第一阶段：单遍读取三类清单并同步建 owned（避免 438 份 .list / 10 份 FILES / 组件 JSON 重复读两遍，P1-09） ──
  const info = PREFIX ? path.join(PREFIX, "var/lib/dpkg/info") : "";
  let listNames = [];
  try { listNames = info ? fs.readdirSync(info).filter((f) => f.endsWith(".list")) : []; } catch (e) { if (e?.code !== "ENOENT") log(`[reconcile] 读取 dpkg info 目录失败：${e?.message || e}`); }
  const parsedLists = [];
  const foreign = new Map();
  const preClean = PREFIX ? PREFIX.replace(/\/+$/, "") : "";
  for (const f of listNames) {
    const rels = [];
    for (const l of readLines(path.join(info, f)) || []) {
      if (preClean && (l === preClean || preClean.startsWith(l + "/"))) continue;
      if (preClean && l.startsWith(preClean + "/")) {
        const tail = l.slice(preClean.length + 1);
        if (tail) { owned.add(tail); rels.push(tail); }
        continue;
      }
      const i = l.indexOf("/files/usr/");
      if (i < 0) continue;
      const tail = l.slice(i + 11);
      if (tail) owned.add(tail);
      const head = l.slice(0, i);
      const m = /^\/data\/(?:data|user\/\d+|user_de\/\d+)\/([^/]+)$/.exec(head);
      const pkgCompat = !OWN || (m && (m[1] === OWN || (OWN !== "ha.chi.neo" && (m[1] === "ha.chi.neo" || m[1] === "cc.codroid"))));
      if (!m || !pkgCompat) { foreign.set(head || "?", (foreign.get(head || "?") || 0) + 1); continue; }
      if (tail) rels.push(tail);
    }
    parsedLists.push([f, rels]);
    await breathe();
  }

  const mj = modulesInfo();
  const modFilesMap = new Map();
  for (const m of (mj && mj.modules) || []) {
    if (m.dir && !badRel(m.dir)) {
      const lines = readLines(path.join(PREFIX, m.dir, "FILES"));
      modFilesMap.set(m.id, lines);
      for (const r of lines || []) owned.add(r);
      await breathe();
    }
  }

  let compNames = [];
  try { compNames = fs.readdirSync(COMP_DIR).filter((f) => f.endsWith(".json") && f !== "openai-bridge.json"); } catch (e) { if (e?.code !== "ENOENT") log(`[reconcile] 读取组件目录失败：${e?.message || e}`); }
  const recs = [];
  const compFileOwner = new Map(); // rel -> compId，用于反查 .list 缺文件归属组件
  for (const f of compNames) {
    const id = f.slice(0, -5);
    const rec = compRecord(id);
    recs.push([id, rec]);
    if (rec && dk && rec.base === dk.sha256) {
      for (const k of ["files", "shared"]) {
        if (Array.isArray(rec[k])) {
          for (const r of rec[k]) if (typeof r === "string") {
            owned.add(r);
            if (k === "files" && !compFileOwner.has(r)) compFileOwner.set(r, id);
          }
        }
      }
    }
    await breathe();
  }

  // ── 第二阶段：核对组件、包清单与模块（命中 goneCache 不重复 lstat） ──
  for (const [id, rec] of recs) {
    await breathe();
    if (!rec) { add("comp-unreadable:" + id, "warn", tz("组件「{id}」的安装记录读不出来"), { id }, tz("到 扩展 页重新安装这个组件"), null, comp(id)); continue; }
    if (rec.state !== "ok") { add("comp-partial:" + id, "warn", tz("组件「{id}」上次没装完"), { id }, tz("到 扩展 页卸载后重装"), null, comp(id)); continue; }
    if (!dk || rec.base !== dk.sha256) { add("comp-outdated:" + id, "info", tz("组件「{id}」装在旧工具包上，换工具包后它的文件已经不在"), { id }, tz("到 扩展 页重新安装（要用时再装也行）"), null, comp(id)); continue; }
    const files = Array.isArray(rec.files) ? rec.files : [];
    const bad = files.filter(badRel);
    if (bad.length) add("comp-format:" + id, "error", tz("组件「{id}」的记录里有 {n} 个路径格式不对"), { id, n: bad.length }, tz("把诊断包发给开发者"), bad);
    const binsGone = (rec.bin || []).filter((b) => !exists(path.join(PREFIX, "bin", b)));
    const goneFiles = await missingOf(owned, goneCache, files.filter((r) => !badRel(r)));
    if (binsGone.length) add("comp-bin:" + id, "error", tz("组件「{id}」的命令不在了：{cmds}"), { id, cmds: binsGone.join(" ") }, tz("到 扩展 页重新安装这个组件"), null, comp(id));
    if (goneFiles.length) { if (goneFiles.some((r) => MIRROR_MISSING_RE.test(r))) sawMirrorMissing = true; add("comp-files:" + id, "error", tz("组件「{id}」少了 {n} 个文件（共 {total} 个）"), { id, n: goneFiles.length, total: files.length }, tz("到 扩展 页重新安装这个组件"), goneFiles, comp(id)); }
    const shared = (Array.isArray(rec.shared) ? rec.shared : []).filter((r) => !badRel(r));
    const sharedGone = await missingOf(owned, goneCache, shared);
    if (sharedGone.length) { if (sharedGone.some((r) => MIRROR_MISSING_RE.test(r))) sawMirrorMissing = true; add("comp-shared:" + id, "error", tz("组件「{id}」依赖的 {n} 个共享文件被删了"), { id, n: sharedGone.length }, tz("到 扩展 页重新安装这个组件"), sharedGone, comp(id)); }
  }

  const lacking = [];
  let lackN = 0;
  const lackCompIds = new Set();
  let lackHasNonComp = false;
  for (const [f, rels] of parsedLists) {
    // 兼容旧版 relocateTree 遗留的裸包名 gdb auto-load 目录行（如 share/gdb/auto-load/data/data/cc.codroid）：
    // 若磁盘上对应当前 OWN 目录存在，视为旧迁移残留，不误报缺文件（P1-08）
    const filtered = OWN ? rels.filter((r) => {
      const m = /^(.*\/data\/(?:data|user\/0)\/)([^/]+)$/.exec(r);
      if (m && m[2] !== OWN && exists(path.join(PREFIX, m[1] + OWN))) return false;
      return true;
    }) : rels;
    const goneList = await missingOf(owned, goneCache, filtered);
    if (goneList.length) {
      if (goneList.some((r) => MIRROR_MISSING_RE.test(r))) sawMirrorMissing = true;
      lacking.push(`${f.slice(0, -5)}：${goneList.length}（${goneList[0]}）`);
      lackN += goneList.length;
      const owner = compFileOwner.get(`var/lib/dpkg/info/${f}`) || compFileOwner.get(goneList[0]);
      if (owner) lackCompIds.add(owner); else lackHasNonComp = true;
    }
    await breathe();
  }
  if (foreign.size) add("list-prefix", "error", tz("{n} 条包清单记的不是本应用的路径"), { n: [...foreign.values()].reduce((a, b) => a + b, 0) },
    tz("把诊断包发给开发者"), [...foreign].map(([p, n]) => `${p}  ×${n}`));
  if (lacking.length) {
    const singleComp = !lackHasNonComp && lackCompIds.size === 1 ? [...lackCompIds][0] : null;
    add("list-files", "warn", tz("{n} 个包的文件不全（共缺 {m} 个）"), { n: lacking.length, m: lackN },
      singleComp ? tz("到 扩展 页重新安装组件「{id}」", { id: singleComp }) : tz("设置 → 更新：修复工具包"),
      lacking, singleComp ? comp(singleComp) : DEVKIT);
  }

  // ── 模块 ──
  for (const m of (mj && mj.modules) || []) {
    await breathe();
    if (m.kind === "base" || !m.dir || badRel(m.dir)) continue;
    const d = path.join(PREFIX, m.dir), ok = exists(path.join(d, ".ok")), man = exists(path.join(d, "MANIFEST"));
    const name = (m.name && (m.name.zh || m.name.en)) || m.id;
    if (ok && !man) { add("mod-manifest:" + m.id, "error", tz("模块「{name}」标着已装，却没有清单"), { name }, tz("到 扩展 → 工具包模块 卸载后重装"), null, mod(m.id)); continue; }
    if (!ok && man && exists(path.join(d, "FILES"))) { add("mod-partial:" + m.id, "warn", tz("模块「{name}」上次没装完"), { name }, tz("到 扩展 → 工具包模块 重新安装"), null, mod(m.id)); continue; }
    if (!modInstalled(mj, m.id)) continue;
    const files = modFilesMap.has(m.id) ? modFilesMap.get(m.id) : readLines(path.join(d, "FILES"));
    if (!files) { add("mod-files-list:" + m.id, "warn", tz("模块「{name}」缺文件列表（FILES），卸载时会删不干净"), { name }, tz("到 扩展 → 工具包模块 重新安装"), null, mod(m.id)); continue; }
    const goneMod = await missingOf(owned, goneCache, files.filter((r) => !badRel(r)));
    if (goneMod.length) {
      if (goneMod.some((r) => MIRROR_MISSING_RE.test(r))) sawMirrorMissing = true;
      add("mod-files:" + m.id, "error", tz("模块「{name}」少了 {n} 个文件（共 {total} 个）"), { name, n: goneMod.length, total: files.length }, tz("到 扩展 → 工具包模块 重新安装"), goneMod, mod(m.id));
    }
  }

  if (PREFIX && !deepHealed && sawMirrorMissing) {
    try {
      const h = healNestedMirrors(PREFIX, PREFIX, { scanMetadata: true });
      if (h.movedFiles || h.movedDirs || h.syncedMeta) {
        log(`[reconcile] 嵌套镜像深度自愈：目录 ${h.movedDirs}、文件 ${h.movedFiles}、清单 ${h.syncedMeta}`);
        return reconcileNow(true);
      }
    } catch (e) { log("[reconcile] 嵌套镜像深度自愈跳过：" + (e && e.message)); }
  }

  return { at: Date.now(), devkit: dk ? dk.sha256 || dk.tag || "" : "", findings: F };
}

const levelRank = { error: 0, warn: 1, info: 2 };
const keysOf = (r) => (r ? r.findings.filter((f) => f.level !== "info").map((f) => f.key).sort().join("\n") : "");

/** 核一遍并落盘；error / warn 这一组变了才记账（每次启动都记同样的问题会把账本刷满） */
export async function reconcileRun() {
  if (!PREFIX) return null;
  // 修复步骤正在改磁盘期间不启动中途扫描，避免陈旧扫描结果被修复收尾复用（Lean Reconcile-CE3）
  if (fixJob && fixJob.running && !fixReconciling) return busy || last;
  if (busy) return busy;
  reconcileRuns++;
  busy = (async () => {
    try {
      const t0 = Date.now(), r = await reconcileNow(), prev = last;
      r.ms = Date.now() - t0;
      r.findings.sort((a, b) => levelRank[a.level] - levelRank[b.level]);
      const bad = r.findings.filter((f) => f.level !== "info");
      if (keysOf(r) !== keysOf(prev)) {
        if (bad.length) ledger("verify", false, `状态对账：${bad.length} 处记录和磁盘对不上`, { samples: bad.slice(0, 5).map((f) => tzFill(f)) });
        else if (prev && keysOf(prev)) ledger("verify", true, "状态对账：记录和磁盘重新对上了");
      }
      last = r;
      if (STATE) saveState(STATE, r, { pretty: false });
      log(`[reconcile] ${r.ms} ms：${bad.length ? bad.map((f) => f.key).join(" ") : "无问题"}${r.findings.length > bad.length ? `（另有 ${r.findings.length - bad.length} 条提示）` : ""}`);
      return r;
    } catch (e) { log("[reconcile] 失败：" + (e && e.message)); return last; }
    finally { busy = null; }
  })();
  return busy;
}
const tzFill = (f) => tz(f.k, f.v);
const render = (f, lang) => ({ key: f.key, level: f.level, msg: tr(lang, tz(f.k, f.v)), fix: f.fix ? tr(lang, tz(f.fix)) : "", samples: f.samples || [], act: f.act ? f.act.t : "" });

/** 给本机实况：有 error / warn 才说（Claude 好如实告诉用户，而不是去绕） */
export function reconcileFacts() {
  const bad = (last && last.findings || []).filter((f) => f.level !== "info");
  if (!bad.length) return [];
  return [`- **状态对账发现 ${bad.length} 处记录和磁盘对不上**（相关功能可能用不了；修法照写的告诉用户，带「修补」的可以让用户在 设置 → 排障 →「核对记录」里一键修补；别自己动 $PREFIX 去补）：`,
    ...bad.slice(0, 6).map((f) => `  - ${one(tzFill(f))}${f.fix ? " —— " + one(f.fix, 160) : ""}`)];
}

let reconcileTimerStarted = false;
export function startReconcile() {
  if (reconcileTimerStarted || !PREFIX || !LIVE) return;
  reconcileTimerStarted = true;
  setTimeout(() => { reconcileRun().catch((e) => log(`[reconcile] 启动对账异常：${e?.message || e}`)); }, 60e3).unref?.();
}

// ── 修补（排障页每条的「修补」和顶部「全部修补」）──────────────────────────────
// 按上次核对的结果排步骤：先模块（组件要用它）、再组件，都在网关里一个接一个重装、等做完；
// 再把 Claude Code / 工具包交给应用（它们在应用进程里装，工具包修复期间网关会停一下）；网关里的步骤做完自动再核一遍。
// 要修工具包时，已装模块的「缺文件」就不单独修了：工具包修复会按已装的模块重装（Updater.planModules）。
let fixJob = null, fixReconciling = false;
const stepKey = (a) => a.id ? `${a.t}:${a.id}` : a.t;
/** 由选中的问题排出步骤（同一个组件 / 模块的几条问题并成一步） */
export function fixPlan(findings, keys) {
  const pick = (findings || []).map((f) => f && f.act ? { ...f, act: normAct(f, f.act) } : f)
    .filter((f) => f && f.act && actOk(f.act) && f.level !== "info" && (keys === "all" || (Array.isArray(keys) && keys.includes(f.key))));
  const devkit = pick.some((f) => f.act.t === "devkit");
  const steps = new Map();
  for (const f of pick) {
    if (devkit && f.act.t === "mod" && /^mod-files(-list)?:/.test(f.key)) continue;
    const k = stepKey(f.act);
    if (!steps.has(k)) steps.set(k, { act: f.act, k: f.k, v: f.v, keys: [] });
    steps.get(k).keys.push(f.key);
  }
  const order = { mod: 0, comp: 1, agy: 2, claude: 2, codex: 2, devkit: 3 };
  return [...steps.values()].sort((a, b) => order[a.act.t] - order[b.act.t]);
}
async function runStep(st) {
  const a = st.act;
  if (a.t === "mod" || a.t === "comp") {
    const r = await (a.t === "mod" ? modRepair(a.id) : compRepair(a.id));
    if (!r.ok) throw new Error(r.message || "failed");
    const err = await r.done;
    if (err) throw new Error(err);
    return;
  }
  const req = a.t === "codex" ? { op: "upd_apply", item: "codex" }
    : (a.t === "agy" || a.t === "claude") ? { op: "upd_apply", item: "agy" }
      : { op: "upd_repair", full: true };
  const r = await privCall(req);
  if (!r || r.ok === false) throw new Error((r && r.message) || "failed");
  st.msg = r.message || "";
  st.state = "handed";
}
async function fixRun(steps) {
  for (const st of steps) {
    st.state = "run";
    try { await runStep(st); if (st.state === "run") st.state = "ok"; }
    catch (e) { st.state = "fail"; st.msg = String(e && e.message || e).slice(0, 300); }
  }
  ledger("repair", steps.every((s) => s.state !== "fail"), `核对记录修补：${steps.map((s) => `${stepKey(s.act)} ${s.state}`).join("，")}`);
  // 交给应用的（工具包修复、重装 Antigravity CLI）这时才刚开始：马上再核只会核出旧结果，看着像「修完还是坏的」（0.6.11 真机）。
  // 工具包修复装完网关会重启，启动 1 分钟后自动再核；界面提示做完后再点「核对记录」
  // 若修复前或期间仍有旧扫描在途，等其结束后再发起全新的修复后核对，避免单飞合并复用陈旧结果（Lean Reconcile-CE3）
  if (!steps.some((s) => s.state === "handed")) {
    while (busy) { try { await busy; } catch (e) { log(`[reconcile] 等待前置自愈任务完成异常：${e?.message || e}`); } }
  }
  fixReconciling = true;
  try {
    if (!steps.some((s) => s.state === "handed")) await reconcileRun();
  } finally {
    fixReconciling = false;
  }
  fixJob.running = false; fixJob.end = Date.now();
}
const fixView = (lang) => !fixJob ? { running: false, steps: [] } : {
  running: fixJob.running, at: fixJob.at, end: fixJob.end || 0,
  steps: fixJob.steps.map((s) => ({ act: s.act.t, msg: tr(lang, tz(s.k, s.v)), state: s.state, note: s.msg ? tr(lang, s.msg) : "" })),
};

// GET /api/reconcile[?run=1][&format=selftest]；GET|POST /api/reconcile/fix
export async function routeReconcile(req, res, u, p) {
  if (p === "/api/reconcile/fix") {
    if (!PREFIX) return sendJson(res, 200, { ok: false, message: "only available in " + engineProfile(getEngineName()).appName });
    const lang = reqLang(req);
    if (req.method === "GET") return sendJson(res, 200, { ok: true, ...fixView(lang) });
    if (req.method !== "POST") return NEXT;
    const b = await readJsonObj(req, res);
    if (!b) return;
    const keys = b.keys === "all" ? "all" : Array.isArray(b.keys) && b.keys.length <= 200 && b.keys.every((k) => typeof k === "string" && k.length <= 200) ? b.keys : null;
    if (!keys) return sendJson(res, 400, { ok: false, message: tz("请求参数不对") });
    if ((fixJob && fixJob.running) || busy) return sendJson(res, 200, { ok: false, message: tz("正在修补或核对，等它结束再试") });
    const steps = fixPlan(last && last.findings, keys).map((s) => ({ ...s, state: "wait", msg: "" }));
    if (!steps.length) return sendJson(res, 200, { ok: false, message: tz("没有能自动修补的问题") });
    fixJob = { running: true, at: Date.now(), steps };
    fixRun(steps).catch((e) => { log("[reconcile] 修补出错：" + (e && e.message)); if (fixJob) fixJob.running = false; });
    return sendJson(res, 200, { ok: true, ...fixView(lang) });
  }
  if (p !== "/api/reconcile" || req.method !== "GET") return NEXT;
  if (!PREFIX) return sendJson(res, 200, { ok: true, supported: false });
  const r = u.searchParams.get("run") === "1" || !last ? await reconcileRun() : last;
  if (u.searchParams.get("format") === "selftest") {
    const lines = (r ? r.findings : []).filter((f) => f.level !== "info").map((f) => `FAIL 状态对账 :: ${tzFill(f)}${f.samples ? "：" + f.samples.slice(0, 3).join("，") : ""}`);
    if (r && !lines.length) lines.push(`PASS 状态对账 :: 记录与磁盘一致（${r.ms} ms）`);
    res.writeHead(200, { "content-type": "text/plain; charset=utf-8" });
    return res.end(lines.join("\n") + "\n");
  }
  const lang = reqLang(req);
  return sendJson(res, 200, { ok: true, supported: true, at: r ? r.at : 0, ms: r ? r.ms : 0, findings: r ? r.findings.map((f) => render(f, lang)) : [] });
}

export const _reconcileForTest = { runCount: () => reconcileRuns };
