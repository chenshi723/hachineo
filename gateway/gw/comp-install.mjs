import fs from "node:fs";
import path from "node:path";
import { spawn } from "node:child_process";
import { PREFIX, log, tz } from "./config.mjs";
import { killTree } from "./claude.mjs";
import { termEnv } from "./terminal.mjs";
import { modulesMissingFor } from "./module-catalog.mjs";
import { relocateComponentStage, moveEntryNoSymlinkRename } from "./comp-relocate.mjs";
import { applyComponentCompatPatches, syncJavaHomeEnv } from "./comp-compat.mjs";
import { ghProxy, pget } from "./pget.mjs";
import { archiveProblem, parseTarListing } from "./archive-check.mjs";
import { writeAtomic } from "./statefile.mjs";
import { publishToolSnapshot } from "./runtime-assets.mjs";
import {
  COMP_DIR,
  COMP_RUN_DIR,
  RETIRED_COMPONENTS,
  UPSTREAM_PKG,
  baseOwnedPaths,
  breathe,
  compDropDanglingDocs,
  compMcpSpec,
  compNeeds,
  compOlder,
  compOnDevkit,
  compRecFile,
  createPhaseErrorAggregator,
  devkitIdentity,
  docLinkDangling,
  ownPkgId,
  rmTreeBatched,
  safeCompRel,
  sha256File,
} from "./comp-store.mjs";
import { allowUnsigned, compName, compUnsupported } from "./comp-index.mjs";
import { compRun, markChild, unmarkChild } from "./comp-manage.mjs";

function lstatOrNull(p) {
  try { return fs.lstatSync(p); }
  catch { return null; }
}

function rmForceQuiet(fp, label) {
  try { fs.rmSync(fp, { force: true }); }
  catch (err) { if (err?.code !== "ENOENT") log(`[comp] 清理${label}失败（${fp}）：${err?.code || err?.message}`); }
}

/**
 * 组件安装编排器：下载续传、tar 逃逸审计、MANIFEST 逐文件校验、跨包迁移、原子切换与回滚。
 */
export function createCompInstaller({ store, index, manager, jobs, recover, createHeartbeat }) {
  let _compMoveError = null;
  function compInjectMoveError(pred) { _compMoveError = typeof pred === "function" ? pred : null; }
  function compClearMoveError() { _compMoveError = null; }

  /** 把暂存区里的 usr/ 树逐个搬进 $PREFIX；返回搬进去的相对路径（文件与软链）。 */
  async function compMoveIn(stageUsr, rel = "", moved = [], skipped = [], orphans = new Set(), beat = () => {}) {
    const ents = fs.readdirSync(path.join(stageUsr, rel), { withFileTypes: true });
    for (let i = 0; i < ents.length; i++) {
      const d = ents[i];
      const r = rel ? rel + "/" + d.name : d.name;
      const src = path.join(stageUsr, r), dst = path.join(PREFIX, r);
      if (d.isDirectory()) {
        const st = lstatOrNull(dst);
        if (st && !st.isDirectory()) { skipped.push(r); continue; }
        if (!st) fs.mkdirSync(dst, { recursive: true });
        await compMoveIn(stageUsr, r, moved, skipped, orphans, beat);
        continue;
      }
      const exists = !!lstatOrNull(dst);
      if (exists && !orphans.has(r)) { skipped.push(r); continue; }
      if (_compMoveError && _compMoveError(r)) {
        const e = new Error(`EACCES: permission denied, rename '${src}' -> '${dst}'`);
        e.code = "EACCES";
        throw e;
      }
      moveEntryNoSymlinkRename(src, dst);
      moved.push(r);
      await breathe();
      if ((moved.length & 255) === 0) { beat(moved.length); await new Promise((r2) => setImmediate(r2)); }
    }
    return { moved, skipped };
  }

  /** 安装切换（在 compFsExclusive 里跑）：备份旧版同路径文件、搬移新版、失败回滚、提交点落盘 */
  async function compSwitch(id, b, tree, job) {
    const hb = createHeartbeat(id);
    try { fs.mkdirSync(COMP_RUN_DIR, { recursive: true }); }
    catch (err) { log(`[comp] 创建运行标记目录失败：${err?.code || err?.message}`); }
    let beatTotal = 0;
    const beat = (moved, phase = "move") => {
      hb.write(phase, moved);
      if (job) job.done = Math.max(job.done || 0, moved);
      log(`[comp] ${id} ${phase} ${moved}${beatTotal ? "/" + beatTotal : ""}`);
    };
    hb.write("switch", 0);
    try {
      const old = store.compRecord(id);
      const oldFiles = new Set(((old && old.files) || []).filter(safeCompRel));
      const bak = path.join(path.dirname(tree), id + ".old");
      if (fs.existsSync(bak)) throw new Error(tz("上次安装的备份还没恢复，请重试；不行就先卸载再重装"));
      const rec = {
        id, source: b.source || "", version: b.version, upstream: b.upstream, base: b.installedBase || b.base,
        ...(b._compat ? { upstreamBase: b.base } : {}), sha256: b.sha256, bin: b.bin || [],
        requires: b.requires || [], skill: "", state: "installing", at: Date.now(), files: [], shared: [],
        ...(Array.isArray(b.baseDeps) ? { baseDeps: b.baseDeps.map((d) => (typeof d === "string" ? d : d && d.name)).filter(Boolean) } : {}),
      };
      const list = [];
      await (async function walk(rel) {
        for (const d of fs.readdirSync(path.join(tree, "usr", rel), { withFileTypes: true })) {
          const r = rel ? rel + "/" + d.name : d.name;
          if (d.isDirectory()) { await walk(r); continue; }
          list.push(r);
          if ((list.length & 255) === 0) await breathe();
        }
      })("");
      beatTotal = list.length;
      if (job) { job.done = 0; job.total = beatTotal; job.files = true; }
      const orphans = store.compOrphans(list, id);
      if (orphans.size) log(`[comp] ${id}：${orphans.size} 个没人认领的旧文件被新包覆盖（${[...orphans].slice(0, 5).join(", ")}）`);
      const othersNeed = new Set();
      for (const [oid, orec] of store.compRecords()) if (oid !== id) for (const r of compNeeds(oid, orec)) othersNeed.add(r);
      const baseNow = baseOwnedPaths(new Set(list));
      const replaceable = new Set();
      for (const r of list) {
        const st = lstatOrNull(path.join(PREFIX, r));
        if (st && (st.isFile() || st.isSymbolicLink()) && (orphans.has(r) || (oldFiles.has(r) && !othersNeed.has(r) && !baseNow.has(r))))
          replaceable.add(r);
        (st && !replaceable.has(r) ? rec.shared : rec.files).push(r);
      }
      rec.backup = [...replaceable];
      const prevFile = compRecFile(id) + ".prev";
      if (old) {
        let rawOld;
        try {
          rawOld = fs.readFileSync(compRecFile(id));
        } catch (err) {
          log(`[comp] ${id} 读取旧记录失败，中止升级：${err?.code || err?.message}`);
          throw new Error(tz("安装记录写不进去（存储满了或没有权限），这次安装没有继续"));
        }
        if (!writeAtomic(prevFile, rawOld)) {
          log(`[comp] ${id} 另存旧记录 .prev 失败，中止升级`);
          throw new Error(tz("安装记录写不进去（存储满了或没有权限），这次安装没有继续"));
        }
      } else {
        rmForceQuiet(prevFile, "旧记录 .prev");
      }
      if (!store.compWriteRecord(id, rec)) throw new Error(tz("安装记录写不进去（存储满了或没有权限），这次安装没有继续"));
      const backed = [], moved = [];
      try {
        for (const r of replaceable) {
          const to = path.join(bak, r);
          fs.mkdirSync(path.dirname(to), { recursive: true });
          moveEntryNoSymlinkRename(path.join(PREFIX, r), to);
          backed.push(r);
          await breathe();
          if ((backed.length & 255) === 0) beat(backed.length, "backup");
        }
        const { skipped } = await compMoveIn(path.join(tree, "usr"), "", moved, [], orphans, beat);
        if (job) job.done = Math.max(job.done || 0, moved.length);
        rec.moved = true;
        if (skipped.length) log(`[comp] ${id}：${skipped.length} 个文件已经在了（工具包或别的组件放的），保留原样`);
        compDropDanglingDocs(rec);
        rec.committed = true;
        if (!store.compWriteRecord(id, rec)) {
          rec.committed = false;
          throw new Error(tz("安装记录写不进去（存储满了或没有权限），这次安装没有继续"));
        }
      } catch (e) {
        let restored = true;
        const restoreErrs = createPhaseErrorAggregator(`${id} 回滚放回备份`);
        const backAgain = backed.reverse();
        for (let i = 0; i < backAgain.length; i++) {
          const r = backAgain[i];
          try { fs.mkdirSync(path.dirname(path.join(PREFIX, r)), { recursive: true }); moveEntryNoSymlinkRename(path.join(bak, r), path.join(PREFIX, r)); }
          catch (err) { restored = false; restoreErrs.record(r, err); }
          await breathe();
          if ((i & 255) === 0) beat(i + 1, "switch");
        }
        restoreErrs.flush();
        const undoErrs = createPhaseErrorAggregator(`${id} 回滚撤销新文件`);
        for (let i = 0; i < moved.length; i++) {
          if (!replaceable.has(moved[i])) {
            try { fs.unlinkSync(path.join(PREFIX, moved[i])); }
            catch (err) { if (err?.code !== "ENOENT") undoErrs.record(moved[i], err); }
          }
          await breathe();
          if ((i & 255) === 0) beat(i + 1, "switch");
        }
        undoErrs.flush();
        if (restored) {
          if (old) {
            if (store.compWriteRecord(id, old)) {
              rmForceQuiet(prevFile, "旧记录 .prev");
              await rmTreeBatched(bak, (n) => beat(n, "switch"));
            } else {
              // 旧记录尚未写回：绝不删除 .prev，尝试写 rolledBack 章并清已空备份目录，留待下次启动恢复
              rec.rolledBack = true;
              rec.committed = false;
              store.compWriteRecord(id, rec);
              await rmTreeBatched(bak, (n) => beat(n, "switch"));
              log(`[comp] ${id}：回滚后旧记录没写回去，保留 .prev，下次启动会退回安装前`);
            }
          } else {
            await rmTreeBatched(bak, (n) => beat(n, "switch"));
            rmForceQuiet(prevFile, "旧记录 .prev");
            rmForceQuiet(compRecFile(id), "首次安装失败记录");
          }
        } else {
          log(`[comp] ${id}：回滚时有备份没放回去，记录留在 installing，下次启动会再恢复`);
        }
        throw e;
      }
      // 仅在新提交点（committed: true）可靠落盘后才进入旧备份与旧独有文件清理阶段
      await rmTreeBatched(bak, (n) => beat(n, "switch"));
      const rmOld = old ? await manager.compRemoveFiles(id, old, new Set(list), (n) => beat(n, "switch")) : null;
      if (!rmOld || rmOld.ok) {
        rmForceQuiet(prevFile, "旧记录 .prev");
      } else {
        log(`[comp] ${id}：新版本已提交，但清理旧版独有文件存在失败（${rmOld.firstError || "io error"}），保留 .prev 留待复核`);
      }
      return rec;
    } finally { hb.clear(); }
  }

  async function compRunInstall(id, b, job) {
    const stage = path.join(COMP_DIR, ".staging"), gz = path.join(stage, `${id}-${b.sha256.slice(0, 12)}.tar.gz`), tree = path.join(stage, id);
    fs.mkdirSync(stage, { recursive: true });
    const left = store.compRecord(id);
    if (left && left.state === "installing" && fs.existsSync(path.join(stage, id + ".old"))) await recover();
    if (fs.existsSync(gz)) {
      job.phase = "verifying"; job.done = 0; job.total = b.bytes;
      if ((await sha256File(gz, job)) !== b.sha256) { log(`[comp] ${id} 暂存的压缩包校验不符，删掉重下`); fs.rmSync(gz, { force: true }); }
    }
    // 1) 下载（断点续传）
    if (!fs.existsSync(gz)) {
      const part = gz + ".part";
      const mirrorUrl = index.compMirrorUrl(b);
      const urls = (index.getMirrorFirst() ? [mirrorUrl, b.url] : [b.url, mirrorUrl]).concat(ghProxy(b.url));
      const srcs = urls.filter(Boolean);
      let lastErr;
      for (let i = 0; i < 4 && !job.cancelled; i++) {
        const url = srcs[i % srcs.length];
        job.via = url === b.url ? "GitHub" : url.startsWith("https://gh-proxy.com/") ? "gh-proxy.com" : index.getMirrorHost();
        const err = await pget({
          curl: path.join(PREFIX, "bin", "curl"), url, file: part, total: b.bytes,
          onProgress: (d) => { job.done = d; }, cancelled: () => !!job.cancelled,
        });
        if (!err) { lastErr = null; if (url === b.url || url === mirrorUrl) index.setMirrorFirst(url !== b.url); break; }
        lastErr = new Error(err); if (job.cancelled) break; log(`[comp] ${id} 从 ${job.via} 下载中断：${err}`);
      }
      if (job.cancelled) throw new Error("cancelled");
      let have = 0;
      try { have = fs.statSync(part).size; }
      catch (err) { if (err?.code !== "ENOENT") log(`[comp] ${id} 读取续传分片大小失败：${err?.code || err?.message}`); }
      if (lastErr && (have !== b.bytes || fs.existsSync(part + ".seg"))) throw lastErr;
      job.phase = "verifying"; job.done = 0; job.total = b.bytes;
      const got = await sha256File(part, job);
      if (got !== b.sha256) { fs.rmSync(part, { force: true }); fs.rmSync(part + ".seg", { force: true }); throw new Error(tz("下载的文件校验不符（已删除，重试会重新下载）")); }
      fs.renameSync(part, gz);
    }
    if (job.cancelled) throw new Error("cancelled");
    // 2) 解到暂存区，按包内 MANIFEST 逐个核对
    job.phase = "verifying"; job.done = 0; job.total = 0;
    if (fs.existsSync(tree)) await rmTreeBatched(tree);
    fs.mkdirSync(tree, { recursive: true });
    try {
      const list = await new Promise((resolve, reject) => {
        const cmd = path.join(PREFIX, "bin", "tar"), args = ["-tzv", "--quoting-style=c", "-f", gz];
        const child = spawn(cmd, args, { env: termEnv(), stdio: ["ignore", "pipe", "pipe"], detached: true });
        job.child = child;
        const mark = markChild(child, cmd, args);
        const chunks = [];
        let bytes = 0, err = "", overflow = false;
        child.stdout.on("data", (d) => {
          bytes += d.length;
          if (bytes > (256 << 20)) { overflow = true; killTree(child); return; }
          chunks.push(d);
        });
        child.stderr.on("data", (d) => { err = (err + d).slice(-2000); });
        child.on("error", (e) => { job.child = null; unmarkChild(mark); reject(e); });
        child.on("close", (code) => {
          job.child = null; unmarkChild(mark);
          if (job.cancelled) return reject(new Error("cancelled"));
          if (overflow) return reject(new Error("tar listing too large"));
          if (code !== 0) return reject(new Error(err.trim() || `tar exit ${code}`));
          resolve(Buffer.concat(chunks).toString("utf8"));
        });
      });
      const bad = archiveProblem(parseTarListing(list));
      if (bad) throw new Error(tz("这个压缩包里有条目会写到包外面（{p}），为安全起见不解开", { p: String(bad.name).slice(0, 200) }));
      await compRun(job, path.join(PREFIX, "bin", "tar"), ["-xzf", gz, "-C", tree]);
    } catch (e) { if (!job.cancelled) fs.rmSync(gz, { force: true }); throw e; }
    const lx = `libexec/devkit/components/${id}`;
    const man = fs.readFileSync(path.join(tree, "usr", lx, "MANIFEST"), "utf8").split("\n").map((l) => l.trim()).filter(Boolean);
    if (!man.length) throw new Error(tz("组件包清单为空"));
    const manRelOk = (r) => typeof r === "string" && r.length > 0 && !r.startsWith("/") && !r.includes("\0") && !r.includes("\\")
      && r.split("/").every((seg) => seg && seg !== "." && seg !== "..");
    job.total = man.reduce((a, l) => a + (Number(l.split(" ")[1]) || 0), 0);
    for (const line of man) {
      await breathe();
      if (job.cancelled) throw new Error("cancelled");
      const [h, n, ...rest] = line.split(" "), rel = rest.join(" ");
      if (!manRelOk(rel) || !/^[0-9a-f]{64}$/i.test(h || "")) throw new Error(tz("组件包清单条目非法：{file}", { file: String(rel || line).slice(0, 120) }));
      const f = path.join(tree, "usr", rel);
      let st; try { st = fs.lstatSync(f); } catch { throw new Error(tz("组件包缺文件：{file}", { file: rel })); }
      if (st.isSymbolicLink() || !st.isFile()) throw new Error(tz("组件包里的文件类型异常：{file}", { file: rel }));
      if (st.size !== Number(n) || (await sha256File(f, null, st.size)) !== h) throw new Error(tz("组件包里的文件校验不符：{file}", { file: rel }));
      job.done += st.size;
    }
    // 2.5) 跨包名兼容迁移 + 补丁
    const ownPkg = ownPkgId();
    if (b._compat || ownPkg) {
      const rel = await relocateComponentStage(path.join(tree, "usr"), {
        fromPkg: UPSTREAM_PKG, ownPkg, toPrefix: PREFIX, compat: !!b._compat, yieldFn: breathe, cancelled: () => !!job.cancelled,
      });
      if (rel.didTrack1 || rel.didTrack2) log(`[comp] ${id} 兼容迁移（${rel.summary}）：改写 ${rel.files} 个文件、${rel.links} 条软链、${rel.paths} 条路径`);
    }
    applyComponentCompatPatches(path.join(tree, "usr"));
    const goneMods = modulesMissingFor(b.baseDeps);
    if (goneMods.length) throw new Error(tz("要先装工具包模块：{names}（扩展页上方「工具包模块」）", { names: goneMods.map((m) => m.name.zh || m.id).join("、") }));
    const compsNow = (index.getCache().data && index.getCache().data.components) || {};
    const dkNow = devkitIdentity();
    const goneReq = (b.requires || []).filter((rid) => !index.compDepOk(rid, compsNow, dkNow));
    if (goneReq.length) throw new Error(tz("要先装：{names}", { names: goneReq.map((rid) => compName(rid, compsNow).zh || rid).join("、") }));
    // 3) 切换
    const rec = await store.compFsExclusive(() => { if (job.cancelled) throw new Error("cancelled"); job.phase = "installing"; return compSwitch(id, b, tree, job); });
    syncJavaHomeEnv(PREFIX);
    // 4) 首次运行配置（postinst）
    const fr = path.join(PREFIX, lx, "first-run.sh");
    if (fs.existsSync(fr)) {
      try { await compRun(job, path.join(PREFIX, "bin", "sh"), [fr], { env: { ...termEnv(), PREFIX } }); }
      catch (e) { log(`[comp] ${id} first-run：${e.message}`); }
      syncJavaHomeEnv(PREFIX);
    }
    // 5) 锁内收尾：技能、共享文件复核、落盘 ok
    await store.compFsExclusive(async () => {
      if (b.skill) manager.compInstallSkill(id, b.skill, rec);
      const danglingDocs = (rec.shared || []).filter((r) => typeof r === "string" && docLinkDangling(r));
      if (danglingDocs.length) {
        rec.shared = (rec.shared || []).filter((r) => !danglingDocs.includes(r));
        log(`[comp] ${id}：${danglingDocs.length} 条共享文档软链是断的（底座没带 LICENSES），没留`);
      }
      const goneShared = (rec.shared || []).filter((r) => typeof r === "string" && !fs.existsSync(path.join(PREFIX, r)));
      if (goneShared.length) throw new Error(tz("安装期间有 {n} 个共享文件被卸载删掉了，请重新安装", { n: goneShared.length }));
      rec.state = "ok"; rec.at = Date.now();
      if (!store.compWriteRecord(id, rec)) throw new Error(tz("文件已放进去了，但安装记录没写成（存储满了或没有权限），请重装或卸载"));
      await rmTreeBatched(tree);
      fs.rmSync(gz, { force: true });
      if (job) job.done = job.total;
    });
    if (b.mcp) await manager.compRegisterMcp(id, b, rec);
    publishToolSnapshot();
  }

  /** 起安装任务：起了返回 { r, job }，没起返回给界面的结果 */
  async function compStart(id) {
    if (!PREFIX) return { ok: false, message: "only available in cccodroid" };
    if (RETIRED_COMPONENTS.has(id)) return { ok: false, message: tz("该组件已下线") };
    const cur = jobs.get(id);
    if (cur && !cur.finished) return { ok: false, message: "busy" };
    const dk = devkitIdentity();
    if (!dk || !dk.sha256) return { ok: false, message: tz("工具包还没装好（或是本地文件装的，没有版本身份），装不了组件") };
    const cache = index.getCache();
    const freshSigned = cache.data && Date.now() - cache.at < 60e3 && cache.data.components?.[id]?.signed;
    const ix = freshSigned ? cache : await index.compIndex(true);
    const pending = jobs.get(id);
    if (pending && !pending.finished) return { ok: false, message: "busy" };
    const entry = ix.data && ix.data.components && ix.data.components[id];
    if (!entry) return { ok: false, message: ix.error || tz("没有这个组件") };
    if (!entry.signed && !allowUnsigned()) return { ok: false, message: tz("索引没有通过验签，不能安装组件") };
    const un = compUnsupported(entry);
    if (un) return { ok: false, message: un === "mali" ? tz("这个组件只能用在 ARM Mali GPU（天玑、Exynos 等）的设备上，本机用不了") : tz("这个组件只能用在高通骁龙（Adreno GPU）的设备上，本机用不了") };
    const miss = (entry.requires || []).filter((rid) => !index.compDepOk(rid, ix.data.components, dk));
    if (miss.length) return { ok: false, message: tz("要先装：{names}", { names: miss.map((rid) => compName(rid, ix.data.components).zh || rid).join("、") }) };
    const b0 = index.compBuildFor(entry, dk, ix.data.components),
      b = b0 && { ...b0, installedBase: dk.sha256, source: entry.source, requires: entry.requires || [], mcp: compMcpSpec(entry) };
    if (!b) return { ok: false, message: tz("这个组件还没有对应当前工具包的版本，先更新工具包或稍后再试") };
    {
      const oldRec = store.compRecordInfo(id).rec;
      if (oldRec && oldRec.state === "ok" && compOnDevkit(oldRec, dk) && compOlder(b, oldRec))
        return { ok: false, message: tz("索引里的版本（{v}）比已装的（{now}）旧，已拒绝降级", { v: b.version, now: oldRec.version }) };
    }
    const needMods = modulesMissingFor(b.baseDeps);
    if (needMods.length) return { ok: false, needModules: needMods.map((m) => m.id), message: tz("要先装工具包模块：{names}（扩展页上方「工具包模块」）", { names: needMods.map((m) => m.name.zh || m.id).join("、") }) };
    const job = {
      phase: "downloading", done: 0, total: b.bytes, error: "", child: null, cancelled: false, finished: false,
      baseDeps: (Array.isArray(b.baseDeps) ? b.baseDeps : []).map((d) => (typeof d === "string" ? d : d && d.name)).filter(Boolean),
    };
    jobs.set(id, job);
    const stageRoot = path.join(COMP_DIR, ".staging"), stageTree = path.join(stageRoot, id), stageGz = path.join(stageRoot, `${id}-${b.sha256.slice(0, 12)}.tar.gz`);
    try {
      if (fs.existsSync(stageTree)) {
        try { await rmTreeBatched(stageTree); }
        catch (err) { log(`[comp] ${id} 清理旧解包树失败：${err?.message || err}`); }
      }
      let reuse = 0;
      try { if (fs.statSync(stageGz).size === b.bytes) reuse = b.bytes; }
      catch (err) { if (err?.code !== "ENOENT") log(`[comp] ${id} 检查复用压缩包失败：${err?.code || err?.message}`); }
      try {
        const sf = fs.statfsSync(path.dirname(PREFIX));
        const need = (b.bytes - reuse + b.installed) * 1.1;
        if (sf.bavail * sf.bsize < need) {
          if (jobs.get(id) === job) jobs.delete(id);
          return { ok: false, message: tz("存储空间不够：需要约 {n} MB", { n: Math.ceil(need / 1048576) }) };
        }
      } catch (err) {
        log(`[comp] ${id} 检查存储空间失败：${err?.code || err?.message}`);
      }
    } catch (e) {
      if (jobs.get(id) === job) jobs.delete(id);
      throw e;
    }
    job.promise = compRunInstall(id, b, job).then(
      () => {
        job.finished = true;
        log(`[comp] ${id} ${b.version} 装好了`);
      },
      async (e) => {
        if (/^[a-z0-9][a-z0-9-]*$/.test(id)) {
          try { await rmTreeBatched(path.join(COMP_DIR, ".staging", id)); }
          catch (rmErr) { log(`[comp] ${id} 失败后清理暂存树失败：${rmErr?.message || rmErr}`); }
        }
        job.finished = true; job.error = job.cancelled ? "" : e.message; log(`[comp] ${id} 安装失败：${e.message}`);
      },
    );
    return { r: { ok: true }, job };
  }

  async function compInstall(id) {
    const x = await compStart(id);
    return x.job ? x.r : x;
  }

  /** 核对记录的「修补」（reconcile.mjs）：同版本原地重装 */
  async function compRepair(id) {
    const x = await compStart(id);
    return x.job ? { ...x.r, done: x.job.promise.then(() => x.job.error || (x.job.cancelled ? tz("已取消") : "")) } : { ...x, done: Promise.resolve("") };
  }

  return {
    compStart,
    compInstall,
    compRepair,
    compSwitch,
    compInjectMoveError,
    compClearMoveError,
  };
}
