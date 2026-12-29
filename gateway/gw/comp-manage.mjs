import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { spawn } from "node:child_process";
import { CFG, PREFIX, log, tz } from "./config.mjs";
import { killTree } from "./claude.mjs";
import { termEnv } from "./terminal.mjs";
import { addMcp, removeMcp } from "./ext-cli.mjs";
import { getEngineName, isEnginePortsBound, poolPort } from "./engine-port.mjs";
import { engineProfile } from "./engine-catalog.mjs";
import { activeSkillsDir, resolveSkillRoots, skillMeta } from "./skill-meta.mjs";
import { SKILL_OWNER, copySkillDirNoLink, readSkillOwnerStrict, reconcileLegacySkillDir, removeOwnedSkillDir, writeSkillOwnershipFiles } from "./comp-skill-own.mjs";
import { ucAppBegin, ucAppWrote } from "./userconf.mjs";
import { publishToolSnapshot } from "./runtime-assets.mjs";
import {
  COMP_DIR, COMP_RUN_DIR, RETIRED_COMPONENTS, baseOwnedPaths, breathe, compClearStage,
  compNeeds, compRecFile, compSweepDanglingDocs, createPhaseErrorAggregator,
  deriveComponentMcpTargets, devkitIdentity, existsNoFollow, readSmall, rmForceQuiet,
  safeCompRel, skillDst,
} from "./comp-store.mjs";

// ~/.cccodroid 下别的子系统的目录：不是组件的运行数据，永远不许按「组件」删（11-03 审查 M-8）
const COMP_DATA_RESERVED = new Set(["custom", "bin", "services", "agents", "local-mode", "cache", "tmp", "logs"]);
const isSymlinkNoThrow = (p) => { try { return fs.lstatSync(p).isSymbolicLink(); } catch { return false; } };

function evictAgyPoolForComp(reason) {
  if (!isEnginePortsBound() || engineProfile(getEngineName()).isCodex) return;
  try { poolPort().reloadMcpServers?.()?.catch?.((e) => log(`[comp] 组件变更回收 AGY 空闲进程失败 (${reason})：${e?.message || e}`)); }
  catch (e) { log(`[comp] 组件变更回收 AGY 空闲进程失败 (${reason})：${e?.message || e}`); }
}

function readJsonOrNull(fp) {
  try { return JSON.parse(fs.readFileSync(fp, "utf8")); }
  catch { return null; }
}

function isPidAlive(pid) {
  try { process.kill(pid, 0); return true; }
  catch { return false; }
}

function readProcCmdline(pid) {
  try {
    const raw = fs.readFileSync(`/proc/${pid}/cmdline`, "utf8");
    return raw && raw.length > 0 ? raw : null;
  } catch { return null; }
}

const LOADER_OR_WRAPPER_RE = /^(?:ld-linux.*|linker(?:64)?|libccrun\.so|env|sh|bash|dash|ash|node|python(?:\d+(?:\.\d+)*)?)$/;

/** 保守核验孤儿进程身份：读取失败（null）或命令名为空一律拒绝；按 NUL 分割 argv 精确比对路径或 basename，严禁空串/子串误杀。 */
export function matchesMarkedProcess(cmdlineRaw, markObj) {
  if (typeof cmdlineRaw !== "string" || cmdlineRaw.length === 0) return false;
  if (!markObj || !Number.isInteger(markObj.pid) || markObj.pid <= 0 || markObj.pid === process.pid) return false;
  const expectedCmd = typeof markObj.cmd === "string" ? markObj.cmd.trim() : "";
  if (!expectedCmd) return false;
  const expectedBase = path.basename(expectedCmd);
  if (!expectedBase || expectedBase === "." || expectedBase === "..") return false;
  const argv = cmdlineRaw.split("\0").filter(Boolean);
  if (!argv.length) return false;
  const tokenMatches = (tok) => tok === expectedCmd || path.basename(tok) === expectedBase;
  let cmdMatched = false;
  if (tokenMatches(argv[0])) {
    cmdMatched = true;
  } else if (LOADER_OR_WRAPPER_RE.test(path.basename(argv[0]))) {
    // shebang 脚本或动态加载器（ld-linux / linker64 / libccrun.so / sh）拉起的目标程序位于后续前几个可执行参数位
    for (let i = 1; i < Math.min(argv.length, 6); i++) {
      const tok = argv[i];
      if (!tok || tok.startsWith("-")) continue;
      if (tokenMatches(tok)) { cmdMatched = true; break; }
    }
  }
  if (!cmdMatched) return false;
  // 若标记的目标本身是通用壳/解释器（如 first-run.sh 用的 sh），仅靠 basename 易在 PID 复用时误杀无关 shell：
  // 须进一步比对非选项参数令牌（若有 args），或要求精确绝对路径一致
  if (LOADER_OR_WRAPPER_RE.test(expectedBase)) {
    const rawArgs = typeof markObj.args === "string" ? markObj.args.trim() : "";
    const expectedArgTokens = rawArgs
      ? rawArgs.split(/\s+/).filter((t) => t && !t.startsWith("-"))
      : [];
    if (expectedArgTokens.length > 0) {
      const procArgs = argv.slice(1);
      const hasArgMatch = expectedArgTokens.some((want) => {
        const wantBase = want.includes("/") ? path.basename(want) : "";
        return procArgs.some((a) => a === want || (wantBase && a.endsWith("/" + wantBase)));
      });
      if (!hasArgMatch) return false;
    } else if (expectedCmd.includes("/") && argv[0] !== expectedCmd) {
      return false;
    }
  }
  return true;
}

function rmdirEmptyQuiet(dir) {
  try { fs.rmdirSync(dir); }
  catch (err) {
    if (err?.code !== "ENOENT" && err?.code !== "ENOTEMPTY" && err?.code !== "EEXIST" && err?.code !== "ENOTDIR") {
      log(`[comp] 删除空目录失败（${dir}）：${err?.code || err?.message}`);
    }
  }
}

/** 落一份运行标记；office 的转换子进程也走这里（0.6.9 审计 195-T.4），别另起一套 */
export function markChild(child, cmd, args) {
  if (!COMP_RUN_DIR || !child.pid) return "";
  try {
    fs.mkdirSync(COMP_RUN_DIR, { recursive: true });
    const f = path.join(COMP_RUN_DIR, `${child.pid}-${crypto.randomBytes(4).toString("hex")}.json`);
    fs.writeFileSync(f, JSON.stringify({ pid: child.pid, gw: process.pid, cmd, args: args.map(String).join(" ").slice(0, 4000), at: Date.now() }), { mode: 0o600 });
    return f;
  } catch { return ""; }
}

export const unmarkChild = (f) => {
  if (!f) return;
  rmForceQuiet(f, "子进程运行标记");
};

export function compRun(job, cmd, args, opts = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(cmd, args, { env: termEnv(), stdio: ["ignore", "pipe", "pipe"], detached: true, ...opts });
    job.child = child;
    const mark = markChild(child, cmd, args);
    let err = "";
    child.stdout.on("data", () => {});
    child.stderr.on("data", (d) => { err = (err + d).slice(-2000); });
    child.on("error", (e) => { job.child = null; unmarkChild(mark); reject(e); });
    child.on("exit", (code) => {
      job.child = null;
      unmarkChild(mark);
      job.cancelled
        ? reject(new Error("cancelled"))
        : code === 0
          ? resolve()
          : reject(new Error(tz("{cmd} 退出码 {code}：{err}", {
            cmd: path.basename(cmd),
            code,
            err: `${err.trim().split("\n").filter((l) => l.trim() && !/Exiting with failure status|Error is not recoverable/.test(l)).slice(-3).join(" · ") || err.trim().split("\n").pop() || ""}`,
          })));
    });
  });
}

/**
 * 创建组件运行时清理、卸载、技能/MCP 维护与遗留数据管理器。
 */
export function createCompManager({ store, index, jobs }) {
  /** 清掉上一任网关留下的组件子进程；只在启动时调用 */
  function reapComponentRuns() {
    if (!COMP_RUN_DIR) return 0;
    let files = []; try { files = fs.readdirSync(COMP_RUN_DIR); } catch { return 0; }
    let n = 0;
    for (const f of files) {
      const p = path.join(COMP_RUN_DIR, f);
      if (f.endsWith(".installing")) {
        const j = readJsonOrNull(p);
        if (j && Number.isInteger(j.gw) && j.gw !== process.pid && isPidAlive(j.gw)) continue;
        const rec = store.compRecord(f.slice(0, -".installing".length));
        if (!rec || rec.state !== "installing") rmForceQuiet(p, "残留安装心跳");
        continue;
      }
      if (!f.endsWith(".json")) continue;
      const j = readJsonOrNull(p);
      if (j && Number.isInteger(j.gw) && j.gw !== process.pid && isPidAlive(j.gw)) continue;
      const alive = !!(j && Number.isInteger(j.pid) && j.pid > 0 && isPidAlive(j.pid));
      const cmdline = alive ? readProcCmdline(j.pid) : null;
      const mine = alive && matchesMarkedProcess(cmdline, j);
      if (alive && mine) {
        try { killTree({ pid: j.pid }); n++; }
        catch (err) { if (err?.code !== "ESRCH") log(`[comp] 结束孤儿组件进程 ${j.pid} 失败：${err?.code || err?.message}`); }
      }
      rmForceQuiet(p, "子进程运行标记");
    }
    if (n) log(`[comp] 清掉上一任网关留下的 ${n} 个组件子进程`);
    return n;
  }

  /** 删掉一个组件放进去的文件；共享文件转记到其他依赖组件名下，底座认领的文件不删；返回结构化失败计数与剩余清单。 */
  async function compRemoveFiles(id, rec, keep = null, beat = () => {}) {
    const files = (Array.isArray(rec.files) ? rec.files : []).filter(safeCompRel);
    const others = [];
    for (const [oid, orec] of store.compRecords()) if (oid !== id) others.push({ id: oid, rec: orec, needs: compNeeds(oid, orec), gained: [] });
    const dk = devkitIdentity();
    const ownLists = rec && (!rec.base || (dk && rec.base === dk.sha256));
    const base = baseOwnedPaths(ownLists ? new Set(files) : new Set());
    let baseKept = 0;
    let removedCount = 0;
    const failedFiles = [];
    const failedPycParents = [];
    const ownershipFailures = [];
    const skillFailures = [];
    const fileErrs = createPhaseErrorAggregator(`${id} 删除组件文件`);
    const pycErrs = createPhaseErrorAggregator(`${id} 删除 pyc 缓存`);
    const dirErrs = createPhaseErrorAggregator(`${id} 删除空目录`);
    const dirs = new Set();
    const pyc = new Map();
    const pycReadFailed = new Set();
    const pycOf = (d) => {
      if (!pyc.has(d)) {
        let l = [];
        try { l = fs.readdirSync(path.join(PREFIX, d)); }
        catch (err) {
          if (err?.code !== "ENOENT") {
            pycErrs.record(d, err);
            pycReadFailed.add(d);
          }
        }
        pyc.set(d, l);
      }
      return pyc.get(d);
    };
    for (let i = 0; i < files.length; i++) {
      const r = files[i];
      const keeper = others.find((o) => o.needs.has(r));
      if (keeper) { keeper.gained.push(r); continue; }
      if (keep && keep.has(r)) continue;
      if (base.has(r)) { baseKept++; continue; }
      try {
        fs.unlinkSync(path.join(PREFIX, r));
        removedCount++;
      } catch (err) {
        if (err?.code !== "ENOENT") {
          failedFiles.push(r);
          fileErrs.record(r, err);
        }
      }
      for (let d = path.dirname(r); d && d !== "."; d = path.dirname(d)) dirs.add(d);
      if (r.endsWith(".py")) {
        const pc = path.join(path.dirname(r), "__pycache__"), stem = path.basename(r, ".py") + ".";
        let pycFailedForR = false;
        const pycList = pycOf(pc);
        if (pycReadFailed.has(pc)) pycFailedForR = true;
        for (const f of pycList) {
          if (f.startsWith(stem) && f.endsWith(".pyc")) {
            try { fs.unlinkSync(path.join(PREFIX, pc, f)); }
            catch (err) {
              if (err?.code !== "ENOENT") {
                pycErrs.record(`${pc}/${f}`, err);
                pycFailedForR = true;
              }
            }
          }
        }
        if (pycFailedForR) failedPycParents.push(r);
        dirs.add(pc);
      }
      await breathe();
      if ((i & 255) === 0) beat(i + 1);
    }
    fileErrs.flush();
    pycErrs.flush();
    const untransferred = [];
    for (const o of others) {
      if (!o.gained.length) continue;
      o.rec.files = [...new Set([...(o.rec.files || []), ...o.gained])];
      if (store.compWriteRecord(o.id, o.rec)) {
        log(`[comp] ${id}：${o.gained.length} 个文件 ${o.id} 也要用，留下归它`);
      } else {
        ownershipFailures.push({ targetId: o.id, count: o.gained.length });
        untransferred.push(...o.gained);
        log(`[comp] ⚠️ ${id}：${o.gained.length} 个文件 ${o.id} 也要用，但 ${o.id} 的记录写不进去，没归到它名下`);
      }
    }
    if (baseKept) log(`[comp] ${id}：${baseKept} 个文件现在归工具包，留下`);
    const dirsSorted = [...dirs].sort((a, b) => b.length - a.length);
    for (let i = 0; i < dirsSorted.length; i++) {
      const dp = path.join(PREFIX, dirsSorted[i]);
      try { fs.rmdirSync(dp); }
      catch (err) {
        if (err?.code !== "ENOENT" && err?.code !== "ENOTEMPTY" && err?.code !== "EEXIST" && err?.code !== "ENOTDIR") {
          dirErrs.record(dirsSorted[i], err);
        }
      }
      if ((i & 1023) === 0) await breathe();
    }
    dirErrs.flush();
    const sks = [rec.skill && skillDst(rec.skill), rec.skill && resolveSkillRoots().engine !== "codex" && skillDst(rec.skill, path.join(CFG.home, ".claude", "skills"))];
    for (const sk of new Set(sks.filter((d) => d && existsNoFollow(d)))) {
      const ucb = ucAppBegin();
      try {
        const res = removeOwnedSkillDir(sk, id, rec);
        if (res.ok === false) {
          skillFailures.push({ path: sk, error: res.reason || "skill_cleanup_failed", failedFiles: res.failedFiles || [] });
          log(`[comp] ${id} 删除技能目录未完成（${sk}）：${res.reason || "cleanup_failed"}`);
        } else if (!res.skipped) ucAppWrote([sk], ucb);
        else if (res.reason === "unowned_or_unreadable") log(`[comp] ${id}：跳过无归属标记的技能目录（保留为只读） ${sk}`);
      } catch (err) {
        skillFailures.push({ path: sk, error: String(err?.code || err?.message || err) });
        log(`[comp] ${id} 删除技能目录失败（${sk}）：${err?.code || err?.message}`);
      }
    }
    compSweepDanglingDocs();
    const ok = failedFiles.length === 0 && pycErrs.count === 0 && ownershipFailures.length === 0 && skillFailures.length === 0;
    const remainingFiles = [...new Set([...failedFiles, ...failedPycParents, ...untransferred])];
    const firstError = fileErrs.firstReason
      || pycErrs.firstReason
      || (ownershipFailures[0] ? `ownership write failed (${ownershipFailures[0].targetId})` : "")
      || (skillFailures[0] ? skillFailures[0].error : "");
    return {
      ok,
      removed: removedCount,
      failedFiles,
      remainingFiles,
      pycFailures: pycErrs.count,
      ownershipFailures,
      skillFailures,
      firstError,
    };
  }

  async function compRegisterMcp(id, b, rec) {
    const m = b.mcp;
    if (!m || !(rec.files || []).includes("bin/" + m.bin)) return;
    const mcpTarget = path.join(PREFIX, "bin", m.bin);
    const r = await addMcp({ name: m.name, transport: "stdio", target: mcpTarget });
    if (!r.ok) { log(`[comp] ${id} 注册 MCP ${m.name} 失败：${r.message || "?"}`); return; }
    rec.mcp = m.name;
    rec.mcpTarget = mcpTarget;
    rec.mcpBin = m.bin;
    if (!store.compWriteRecord(id, rec)) log(`[comp] ${id} 注册了 MCP ${m.name}，但安装记录没写进去`);
    else log(`[comp] ${id} 已注册 MCP ${m.name}`);
    evictAgyPoolForComp("comp-mcp-register");
  }

  /** 把组件带的 skill 目录拷进当前引擎技能目录 */
  function compInstallSkill(id, rel, rec) {
    const src = path.join(PREFIX, rel.replace(/^usr\//, ""));
    const name = (skillMeta(src) || {}).name || id;
    const dst = skillDst(name);
    if (!dst) { log(`[comp] ${id} 技能名不合法，没装：${String(name).slice(0, 80)}`); return; }
    const ucb = ucAppBegin();
    rmdirEmptyQuiet(dst);
    if (readSkillOwnerStrict(dst).owner === id) {
      const rmOld = removeOwnedSkillDir(dst, id, rec);
      if (rmOld.ok === false) { log(`[comp] ${id} 清理旧技能目录未完成，暂不覆盖安装：${rmOld.reason || "cleanup_failed"}`); return; }
    }
    if (existsNoFollow(dst)) { log(`[comp] ${id} 的技能 ${name} 跟已有技能同名，没装（保留原来的）`); return; }
    const skillsDir = activeSkillsDir(), stage = path.join(skillsDir, `.stage-${id}-${process.pid}-${crypto.randomBytes(4).toString("hex")}`);
    try {
      fs.mkdirSync(skillsDir, { recursive: true });
      const relFiles = copySkillDirNoLink(src, stage);
      rec.skillFiles = writeSkillOwnershipFiles(stage, id, relFiles);
      fs.renameSync(stage, dst);
      rec.skill = name;
      ucAppWrote([dst], ucb);
      if (resolveSkillRoots().engine !== "codex") {
        const legacyDst = skillDst(name, path.join(CFG.home, ".claude", "skills"));
        if (legacyDst && legacyDst !== dst && readSkillOwnerStrict(legacyDst).owner === id) {
          const ucbOld = ucAppBegin();
          const rmLeg = removeOwnedSkillDir(legacyDst, id, rec);
          if (rmLeg.ok !== false && !rmLeg.skipped) ucAppWrote([legacyDst], ucbOld);
        }
      }
      evictAgyPoolForComp("comp-skill-install");
    } catch (e) {
      try { fs.rmSync(stage, { recursive: true, force: true }); }
      catch (rmErr) { if (rmErr?.code !== "ENOENT") log(`[comp] ${id} 清理技能暂存目录失败：${rmErr?.code || rmErr?.message}`); }
      log(`[comp] ${id} 技能没装上：${e.message}`);
    }
  }

  /** AGY 存量组件技能安全迁移：~/.claude/skills/<dir> → ~/.gemini/config/skills/<dir>（默认仅发布核验，不自动删源；拒绝软链与残缺覆盖） */
  function compMigrateLegacySkillsSync(opts = {}) {
    const res = { migrated: 0, cleaned: 0, verified: 0, skipped: 0, failed: 0 };
    if (resolveSkillRoots().engine === "codex") return res;
    const claudeDir = path.join(CFG.home, ".claude"), legacyRoot = path.join(claudeDir, "skills");
    const geminiDir = path.join(CFG.home, ".gemini"), gCfgDir = path.join(geminiDir, "config"), activeRoot = activeSkillsDir();
    if (path.resolve(legacyRoot) === path.resolve(activeRoot) || !existsNoFollow(legacyRoot)) return res;
    for (const p of [claudeDir, legacyRoot, geminiDir, gCfgDir, activeRoot]) {
      if (isSymlinkNoThrow(p)) { log(`[comp] 跳过遗留技能迁移（发现软链）：${p}`); return res; }
    }
    let files; try { files = fs.readdirSync(COMP_DIR); } catch { return res; }
    let anyBackfilled = false;
    for (const f of files) {
      if (!f.endsWith(".json")) continue;
      const id = f.slice(0, -5), rec = store.compRecord(id);
      if (!rec || rec.state !== "ok" || !rec.skill || (jobs.get(id) && !jobs.get(id).finished)) continue;
      const src = skillDst(rec.skill, legacyRoot), dst = skillDst(rec.skill, activeRoot);
      if (!src || !dst || !existsNoFollow(src)) continue;
      const ownSrc = readSkillOwnerStrict(src);
      if (!ownSrc.ok || ownSrc.owner !== id) { res.skipped++; continue; }
      const ucb = ucAppBegin();
      try {
        const st = reconcileLegacySkillDir(src, dst, id, rec, opts);
        if (st.backfilled) anyBackfilled = true;
        if (st.skillFiles) rec.skillFiles = st.skillFiles;
        const nextMig = { state: st.state, ...(st.reason ? { reason: st.reason } : {}), at: Date.now() };
        const changedMig = !rec.skillMigration || rec.skillMigration.state !== nextMig.state || rec.skillMigration.reason !== nextMig.reason;
        if (st.skillFiles || changedMig) { rec.skillMigration = nextMig; store.compWriteRecord(id, rec); }
        if (st.touched?.length) ucAppWrote(st.touched, ucb);
        if (st.action === "migrated") { res.migrated++; log(`[comp] ${id} 已安全迁移遗留技能 ${rec.skill}（${st.state}）`); }
        else if (st.action === "cleaned") res.cleaned++;
        else if (st.action === "verified") res.verified++;
        else if (st.action === "failed") { res.failed++; res.skipped++; log(`[comp] ${id} 遗留技能迁移/清理未完成（${st.reason || st.state}）`); }
        else res.skipped++;
      } catch (e) { log(`[comp] ${id} 迁移遗留技能 ${rec.skill} 失败：${e.message}`); res.failed++; res.skipped++; }
    }
    if (res.migrated || res.cleaned || anyBackfilled) { publishToolSnapshot(); evictAgyPoolForComp("comp-skill-migrate"); }
    return res;
  }

  // v0.1.9 拼错了 skill 路径（多了一层 usr/），装好的组件没有 skill：发现就补上；同时自愈迁移 AGY 遗留技能
  function compHealSkillsSync() {
    compMigrateLegacySkillsSync();
    let fs_; try { fs_ = fs.readdirSync(COMP_DIR); } catch { return; }
    for (const f of fs_) {
      if (!f.endsWith(".json")) continue;
      const id = f.slice(0, -5), rec = store.compRecord(id);
      if (!rec || rec.state !== "ok" || rec.skill || (jobs.get(id) && !jobs.get(id).finished)) continue;
      const rel = [
        `usr/share/hachineo/components/${id}/skill`,
        `usr/share/cccodroid/components/${id}/skill`,
      ].find((c) => fs.existsSync(path.join(PREFIX, c.slice(4), "SKILL.md")));
      if (!rel) continue;
      rmdirEmptyQuiet(path.join(activeSkillsDir(), id));
      try {
        const want = skillDst((skillMeta(path.join(PREFIX, rel.slice(4))) || {}).name || id);
        if (!want) continue;
        const owner = (readSmall(path.join(want, SKILL_OWNER), 512) || "").trim();
        if (fs.existsSync(want) && owner !== id && (!fs.statSync(want).isDirectory() || fs.readdirSync(want).length)) continue;
        compInstallSkill(id, rel, rec);
        if (rec.skill) {
          if (store.compWriteRecord(id, rec)) log(`[comp] ${id} 补装技能 ${rec.skill}`);
          else log(`[comp] ${id} 补装技能 ${rec.skill}，但安装记录写不进去，下次启动再补`);
        }
      } catch (e) { log(`[comp] ${id} 补装技能出错：${e.message}`); }
    }
  }
  const compMigrateLegacySkills = (opts) => store.compFsExclusive(() => compMigrateLegacySkillsSync(opts));
  const compHealSkills = () => store.compFsExclusive(() => compHealSkillsSync());

  function compCancel(id) {
    const job = jobs.get(id);
    if (!job || job.finished) return { ok: false, message: "not running" };
    if (job.phase === "installing") return { ok: false, message: tz("正在放进工具包，这一步不能中断") };
    if (job.phase === "removing") return { ok: false, message: tz("正在卸载，这一步不能取消，请等待完成") };
    job.cancelled = true;
    if (job.child) killTree(job.child);
    return { ok: true };
  }

  async function compRemove(id) {
    if (!PREFIX) return { ok: false, message: "only available in cccodroid" };
    if (typeof id !== "string" || !/^[a-z0-9-]{1,40}$/.test(id)) return { ok: false, message: "bad id" };
    const job = jobs.get(id);
    if (job && !job.finished) return { ok: false, message: "busy" };
    const users = store.compUsers(id);
    if (users.length) {
      const comps = (index.getCache().data && index.getCache().data.components) || {};
      const nameOf = (rid) => (comps[rid] && comps[rid].name) || { zh: rid, en: rid };
      return { ok: false, message: tz("{names} 要用它，先卸载那些组件", { names: users.map((rid) => nameOf(rid).zh || rid).join("、") }) };
    }
    const removal = { phase: "removing", finished: false };
    jobs.set(id, removal);
    try {
      let mcpName = "", mcpOwnerRec = null, removedFilesLen = 0;
      const finalizeRemoval = async () => {
        fs.rmSync(compRecFile(id), { force: true });
        rmForceQuiet(compRecFile(id) + ".prev", "旧组件记录备份");
        rmForceQuiet(path.join(COMP_RUN_DIR, id + ".installing"), "安装心跳标记");
        await compClearStage(id);
        log(`[comp] ${id} 已卸载（${removedFilesLen} 个文件）`);
      };
      const out = await store.compFsExclusive(async () => {
        const { exists, rec } = store.compRemovalRecord(id);
        mcpName = rec && typeof rec.mcp === "string" && /^[a-z0-9][a-z0-9-]{0,39}$/.test(rec.mcp) ? rec.mcp : "";
        mcpOwnerRec = rec ? { ...rec } : null;
        removedFilesLen = rec ? rec.files.length : 0;
        if (!exists) return { ok: false, message: "not installed" };
        let rmRes = null;
        if (rec) rmRes = await compRemoveFiles(id, rec);
        else log(`[comp] ${id} 卸载恢复：安装记录缺失或损坏，未删除工具包内文件和技能`);
        if (rmRes && !rmRes.ok) {
          const failCount = rmRes.failedFiles.length + rmRes.pycFailures + rmRes.ownershipFailures.length + rmRes.skillFailures.length;
          store.compWriteRecord(id, { ...rec, state: "removing", files: rmRes.remainingFiles, removeError: rmRes.firstError || "uninstall io error", at: Date.now() });
          publishToolSnapshot();
          log(`[comp] ${id} 卸载未完成（${failCount} 项失败，首例：${rmRes.firstError || "unknown"}），保留记录进入异常态`);
          return { ok: false, state: "damaged", failedCount: failCount, failedFiles: rmRes.failedFiles.length, ownershipFailures: rmRes.ownershipFailures.length, message: tz("卸载未完成（部分文件删除或共享归属保存失败），请重试卸载") };
        }
        if (mcpName) {
          // 在移除受管 MCP 成功前保留可重试记录（清空 files 前保留从 files/bin 派生的所有权目标路径，防止重试退化为按名匹配）
          const derivedTargets = deriveComponentMcpTargets(rec, PREFIX);
          mcpOwnerRec = {
            ...rec, state: "removing", files: [], skill: "", mcpPendingRemove: true,
            ...(derivedTargets.length ? { mcpOwnedTargets: derivedTargets } : {}), at: Date.now(),
          };
          store.compWriteRecord(id, mcpOwnerRec);
          publishToolSnapshot();
          return { ok: true, pendingMcp: true };
        }
        await finalizeRemoval();
        return { ok: true };
      });
      if (out.ok && out.pendingMcp) {
        const rev = isEnginePortsBound() ? poolPort().currentExtRevision() : undefined;
        const r = await removeMcp(mcpName, { verifyComponentOwner: mcpOwnerRec, ...(rev ? { expectedRevision: rev } : {}) });
        if (r && !r.ok && !r.notFound && r.reason !== "not_found" && !r.ownerMismatch) {
          log(`[comp] ${id} 移除 MCP ${mcpName} 失败（保留可重试卸载记录）：${r.message || "?"}`);
          return { ok: false, state: "damaged", message: r.message || tz("卸载未完成（部分文件删除或共享归属保存失败），请重试卸载") };
        }
        log(r?.ownerMismatch ? `[comp] ${id} 跳过移除 MCP ${mcpName}（已不再归属该组件）` : `[comp] ${id} 已移除 MCP ${mcpName}`);
        await store.compFsExclusive(finalizeRemoval);
      }
      if (out.ok) {
        publishToolSnapshot();
        evictAgyPoolForComp("comp-remove");
        return { ok: true };
      }
      return out;
    } catch (e) {
      log(`[comp] ${id} 卸载失败：${e.message}`);
      return { ok: false, message: e.message };
    } finally { if (jobs.get(id) === removal) jobs.delete(id); }
  }

  // ── 组件运行数据（~/.cccodroid/<id>/）──
  function compDataDir(id) { return path.join(CFG.home, ".cccodroid", id); }

  function compDataKnown(id) {
    if (COMP_DATA_RESERVED.has(id) || RETIRED_COMPONENTS.has(id)) return false;
    index.compLoadDiskCache();
    const cache = index.getCache();
    return !!(cache.data && cache.data.components && Object.prototype.hasOwnProperty.call(cache.data.components, id));
  }

  function compDataShared(id) {
    try { return fs.readdirSync(COMP_DIR).some((f) => f.endsWith(".json") && f.startsWith(id + "-")); }
    catch { return false; }
  }

  async function compDuBytes(dir) {
    let n = 0;
    const errs = createPhaseErrorAggregator(`统计运行数据大小（${path.basename(dir)}）`);
    const walk = async (d) => {
      let es; try { es = await fs.promises.readdir(d, { withFileTypes: true }); } catch { return; }
      for (const e of es) {
        const p = path.join(d, e.name);
        if (e.isDirectory()) await walk(p);
        else {
          try { n += (await fs.promises.lstat(p)).size; }
          catch (err) { if (err?.code !== "ENOENT") errs.record(p, err); }
        }
      }
    };
    await walk(dir);
    errs.flush();
    return n;
  }

  async function compDataInfo(id) {
    const dir = compDataDir(id);
    try { if (!fs.lstatSync(dir).isDirectory()) return null; } catch { return null; }
    if (!store.compRecordInfo(id).missing || compDataShared(id) || !compDataKnown(id)) return null;
    return { path: "~/.cccodroid/" + id, bytes: await compDuBytes(dir) };
  }

  async function compLeftovers() {
    const out = [];
    let ns = [];
    try { ns = fs.readdirSync(path.join(CFG.home, ".cccodroid")); }
    catch (err) { if (err?.code !== "ENOENT") log(`[comp] 读取组件运行数据目录失败：${err?.code || err?.message}`); }
    for (const id of ns) { const i = await compDataInfo(id).catch(() => null); if (i) out.push({ id, ...i }); }
    return out;
  }

  async function compPurgeData(id) {
    if (!store.compRecordInfo(id).missing) return { ok: false, message: "still installed" };
    if (compDataShared(id)) return { ok: false, message: "shared" };
    if (!compDataKnown(id)) return { ok: false, message: "not a component" };
    const dir = compDataDir(id);
    try { if (!fs.lstatSync(dir).isDirectory()) return { ok: true }; } catch { return { ok: true }; }
    const rm = () => fs.promises.rm(dir, { recursive: true, force: true });
    try { await rm(); }
    catch {
      const chmodErrs = createPhaseErrorAggregator(`${id} 修复运行数据目录权限`);
      const fix = async (d) => {
        try { await fs.promises.chmod(d, 0o700); }
        catch (err) { if (err?.code !== "ENOENT") chmodErrs.record(d, err); }
        let es; try { es = await fs.promises.readdir(d, { withFileTypes: true }); } catch { return; }
        for (const e of es) if (e.isDirectory()) await fix(path.join(d, e.name));
      };
      await fix(dir);
      chmodErrs.flush();
      try { await rm(); } catch (e) { return { ok: false, message: e.message }; }
    }
    log(`[comp] ${id} 的运行数据已删除`);
    return { ok: true };
  }

  return { reapComponentRuns, compRemoveFiles, compRegisterMcp, compInstallSkill, compMigrateLegacySkills, compHealSkills, compCancel, compRemove, compDataInfo, compLeftovers, compPurgeData };
}
