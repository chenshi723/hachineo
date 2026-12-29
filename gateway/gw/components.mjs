import fs from "node:fs";
import path from "node:path";
import { LIVE, PREFIX, log } from "./config.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { handleGh } from "./gh-auth.mjs";
import {
  COMP_DIR,
  COMP_RUN_DIR,
  baseOwnedPaths,
  bootId,
  breathe,
  compClearStage,
  compDropDanglingDocs,
  compMcpSpec,
  compNeeds,
  compOlder,
  compRecFile,
  compSweepDanglingDocs,
  compVerCmp,
  createCompStore,
  createPhaseErrorAggregator,
  devkitIdentity,
  ownPkgId,
  rmTreeBatched,
  sha256File,
  skillDst,
  uptimeMs,
} from "./comp-store.mjs";
import { createCompIndex } from "./comp-index.mjs";
import { compRun, createCompManager, markChild, matchesMarkedProcess, unmarkChild } from "./comp-manage.mjs";
import { createCompRecover } from "./comp-recover.mjs";
import { createCompInstaller } from "./comp-install.mjs";

export { ghLoginEnv, parseGhDeviceOutput } from "./gh-auth.mjs";
export {
  COMP_DIR,
  COMP_RUN_DIR,
  baseOwnedPaths,
  bootId,
  breathe,
  compNeeds,
  compSweepDanglingDocs,
  devkitIdentity,
  rmTreeBatched,
  sha256File,
  skillDst,
  uptimeMs,
};
export { compRun, markChild, unmarkChild };

// ── 可选组件门面（组装索引、记录存储、卸载清理、中断恢复与安装切换，保持单实例隔离与既有导出契约）──
// 环境变量在模块求值时快照读取，保证测试中 `import("./components.mjs?i=N")` 拿到空内存缓存与最新配置。
const COMP_ENV = {
  indexUrl: process.env.CCAPP_COMPONENTS_INDEX ??
    "https://github.com/greyoak111/cccodroid/releases/download/components/components.json",
  communityUrl: process.env.CCAPP_COMPONENTS_COMMUNITY_INDEX ??
    "https://github.com/greyoak111/cccodroid-components/releases/download/index/components.json",
  mirror: {
    preset: process.env.CCAPP_COMPONENTS_INDEX_MIRROR ?? "https://cccodroid.net/components/official/components.json",
    community: process.env.CCAPP_COMPONENTS_COMMUNITY_INDEX_MIRROR ?? "https://cccodroid.net/components/community/components.json",
  },
  mirrorBase: process.env.CCAPP_COMPONENTS_MIRROR_BASE ?? "https://dl.cccodroid.net/components",
};

const COMP_JOBS = new Map();
export let compIndexCache = { at: 0, data: null, error: "" };

/** 安装/恢复心跳统一写端（6 字段契约与 InstallHeartbeat.java / GatewayService.java 对齐） */
function createInstallHeartbeat(id) {
  const mark = path.join(COMP_RUN_DIR, id + ".installing");
  let writeErrLogged = false;
  return {
    mark,
    write(phase, moved) {
      try {
        fs.writeFileSync(mark, JSON.stringify({ id, phase, moved, at: uptimeMs(), gw: process.pid, boot: bootId() }));
        writeErrLogged = false;
      } catch (err) {
        if (!writeErrLogged) {
          writeErrLogged = true;
          log(`[comp] ${id} 写入安装心跳失败：${err?.code || err?.message}`);
        }
      }
    },
    clear() {
      try { fs.rmSync(mark, { force: true }); }
      catch (err) { if (err?.code !== "ENOENT") log(`[comp] ${id} 清理安装心跳失败：${err?.code || err?.message}`); }
    },
  };
}

const store = createCompStore();
const index = createCompIndex({
  env: COMP_ENV,
  store,
  jobs: COMP_JOBS,
  getCache: () => compIndexCache,
  setCache: (next) => { compIndexCache = next; },
});
const manager = createCompManager({ store, index, jobs: COMP_JOBS });
const recovery = createCompRecover({
  store,
  removeFiles: manager.compRemoveFiles,
  createHeartbeat: createInstallHeartbeat,
});
const installer = createCompInstaller({
  store,
  index,
  manager,
  jobs: COMP_JOBS,
  recover: recovery.compRecover,
  createHeartbeat: createInstallHeartbeat,
});

export function compFsExclusive(fn) { return store.compFsExclusive(fn); }
export function compRecordInfo(id) { return store.compRecordInfo(id); }
export function compRecord(id) { return store.compRecord(id); }
export function compRecords() { return store.compRecords(); }
export function compJobsDeps() {
  return [...COMP_JOBS].filter(([, j]) => !j.finished && j.baseDeps).map(([id, j]) => ({ id, baseDeps: j.baseDeps }));
}
export function compIndex(force) { return index.compIndex(force); }
export function compBaseDeps(id, sha, rec) { return index.compBaseDeps(id, sha, rec); }
export function reapComponentRuns() { return manager.reapComponentRuns(); }
export function compMigrateLegacySkills() { return manager.compMigrateLegacySkills(); }
export function compHealSkills() { return manager.compHealSkills(); }
export function compRemove(id) { return manager.compRemove(id); }
export function compLeftovers() { return manager.compLeftovers(); }
export function compRecover() { return recovery.compRecover(); }
export function compRepair(id) { return installer.compRepair(id); }

if (PREFIX && LIVE) reapComponentRuns();

// 启动后预取一次索引：首次打开「扩展」页时不用干等两份索引下载验签
export function compPrefetch() {
  if (!PREFIX) return;
  compHealSkills().catch((err) => log(`[comp] 组件技能自愈失败：${err?.message || err}`));
  compIndex(false).catch((err) => log(`[comp] 预取组件索引失败：${err?.message || err}`));
}

export const _compForTest = {
  compWriteRecord: store.compWriteRecord,
  compRecordInfo: store.compRecordInfo,
  compRecFile,
  compDropDanglingDocs,
  compSweepDanglingDocs,
  compList: index.compList,
  compStart: installer.compStart,
  reapComponentRuns: manager.reapComponentRuns,
  compBuildFor: index.compBuildFor,
  ownPkgId,
  compState: index.compState,
  compVerCmp,
  compOlder,
  compInstall: installer.compInstall,
  compSwitch: installer.compSwitch,
  compRecover: recovery.compRecover,
  compClearStage,
  compMcpSpec,
  compInjectMoveError: installer.compInjectMoveError,
  compClearMoveError: installer.compClearMoveError,
  retireLegacyComponents: recovery.retireLegacyComponents,
  compUrls: index.compUrls,
  compRecovering: recovery.getRecovering,
  compRemoveFiles: manager.compRemoveFiles,
  compMigrateLegacySkills: manager.compMigrateLegacySkills,
  compHealSkills: manager.compHealSkills,
  matchesMarkedProcess,
  createPhaseErrorAggregator,
};

// ── 组件与 GitHub 路由 ──
async function handleComponents(req, res, p, u) {
  if (req.method === "GET" && p === "/api/components") {
    const r = u.searchParams.get("refresh");
    return sendJson(res, 200, await index.compList(r === "1" ? true : /^\d+$/.test(r || "") ? Number(r) * 1000 : false));
  }
  if (req.method !== "POST") return sendJson(res, 405, { error: "method" });
  const body = await readJsonObj(req, res);
  if (!body) return;
  const id = String(body.id || "");
  if (!/^[a-z0-9-]{1,40}$/.test(id)) return sendJson(res, 400, { ok: false, message: "bad id" });
  if (p === "/api/components/install") return sendJson(res, 200, await installer.compInstall(id));
  if (p === "/api/components/cancel") return sendJson(res, 200, manager.compCancel(id));
  if (p === "/api/components/remove") {
    const r = await manager.compRemove(id);
    if (r.ok) r.data = await manager.compDataInfo(id);
    return sendJson(res, 200, r);
  }
  if (p === "/api/components/purge") return sendJson(res, 200, await manager.compPurgeData(id));
  return sendJson(res, 404, { error: "not found" });
}

export async function routeComponents(req, res, u, p) {
  if (p === "/api/components" || p.startsWith("/api/components/")) return handleComponents(req, res, p, u);
  if (p.startsWith("/api/gh/")) return handleGh(req, res, p);
  return NEXT;
}
