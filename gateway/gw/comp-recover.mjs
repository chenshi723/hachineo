import fs from "node:fs";
import path from "node:path";
import { CFG, PREFIX, log } from "./config.mjs";
import { moveEntryNoSymlinkRename } from "./comp-relocate.mjs";
import { removeMcp } from "./ext-cli.mjs";
import {
  COMP_DIR,
  COMP_RUN_DIR,
  RETIRED_COMPONENTS,
  breathe,
  compClearStage,
  compRecFile,
  createPhaseErrorAggregator,
  devkitIdentity,
  docLinkDangling,
  existsNoFollow,
  readSmall,
  rmTreeBatched,
  safeCompRel,
  unlinkNoFollow,
} from "./comp-store.mjs";

function isOtherAliveGateway(hbRaw) {
  if (!hbRaw) return false;
  try {
    const j = JSON.parse(hbRaw);
    if (j && Number.isInteger(j.gw) && j.gw !== process.pid) {
      process.kill(j.gw, 0);
      return true;
    }
  } catch (err) {
    if (err?.code && err.code !== "ESRCH") log(`[comp] 检查其他网关存活状态异常：${err.code}`);
  }
  return false;
}

function rmForceQuiet(fp, label) {
  try { fs.rmSync(fp, { force: true }); }
  catch (err) { if (err?.code !== "ENOENT") log(`[comp] 启动恢复清理${label}失败（${fp}）：${err?.code || err?.message}`); }
}

/**
 * 安装中断恢复（compRecover 单飞）与已下线遗留组件清理控制器。
 * 不反向依赖 comp-install.mjs，保证星型无环 DAG。
 */
export function createCompRecover({ store, removeFiles, createHeartbeat }) {
  let compRecovering = null;

  async function compRecover() {
    if (compRecovering) return compRecovering;
    compRecovering = sweepRecover().finally(() => { compRecovering = null; });
    return compRecovering;
  }

  async function sweepRecover() {
    if (!COMP_DIR || !PREFIX) return;
    let entries = []; try { entries = fs.readdirSync(COMP_DIR); } catch { return; }
    const stage = path.join(COMP_DIR, ".staging");
    const prevOf = (id) => compRecFile(id) + ".prev";
    // 用 readSmall 读：FIFO / 软链 / 超大文件都当读不到（复核 P2-11 / P2-15）
    const readPrev = (id) => {
      const t = readSmall(prevOf(id), 8 << 20);
      if (t == null) return null;
      try { const j = JSON.parse(t); return j && typeof j === "object" && !Array.isArray(j) && j.id === id ? j : null; } catch { return null; }
    };
    const writePrevOrDrop = (id, prev) => {
      if (prev && store.compWriteRecord(id, prev)) {
        log(`[comp] ${id}：启动恢复把记录退回安装前`);
        rmForceQuiet(prevOf(id), "旧记录备份 .prev");
      } else if (!prev) {
        try { fs.rmSync(compRecFile(id), { force: true }); log(`[comp] ${id}：启动恢复删掉了半截安装记录，可以重新安装`); }
        catch (err) { log(`[comp] ${id}：启动恢复删除半截记录失败：${err?.code || err?.message}`); }
      } else {
        log(`[comp] ${id}：启动恢复想退回安装前，但记录写不进去；记录和 .prev 都留着，下次启动再试`);
      }
    };
    const dk = devkitIdentity();
    for (const f of entries) {
      if (!f.endsWith(".json")) continue;
      const id = f.slice(0, -5);
      const hb = createHeartbeat(id);
      const beat = (n) => hb.write("recover", n);
      let tookOver = false;   // 只有真接管了这条记录才清心跳（复核第三轮 P2-1）
      try {
        await store.compFsExclusive(async () => {
          const rec = store.compRecord(id);
          if (!rec || rec.state !== "installing") return;
          if (isOtherAliveGateway(readSmall(hb.mark, 4096))) return;
          try { fs.mkdirSync(COMP_RUN_DIR, { recursive: true }); }
          catch (err) { if (err?.code !== "EEXIST") log(`[comp] ${id} 创建心跳目录失败：${err?.code || err?.message}`); }
          beat(0);
          tookOver = true;
          const files = new Set(Array.isArray(rec.files) ? rec.files.filter(safeCompRel) : []);
          if (dk && rec.base && rec.base !== dk.sha256) {
            await compClearStage(id, beat);
            rmForceQuiet(compRecFile(id), "旧工具包组件记录");
            rmForceQuiet(prevOf(id), "旧工具包组件 .prev");
            log(`[comp] ${id}：启动恢复发现记录是旧工具包上的，已清掉（$PREFIX 里的文件没动）`);
            return;
          }
          const prev = readPrev(id);
          const prevFiles = new Set((prev && Array.isArray(prev.files) ? prev.files : []).filter(safeCompRel));
          const backupPlan = new Set(Array.isArray(rec.backup) ? rec.backup.filter(safeCompRel) : []);
          const bak = path.join(stage, id + ".old");
          const tree = path.join(stage, id);
          const missing = [...files].filter((r) => !docLinkDangling(r) && !fs.existsSync(path.join(PREFIX, r)));
          const danglingShared = (rec.shared || []).filter((r) => typeof r === "string" && docLinkDangling(r));
          const goneShared = (rec.shared || []).filter((r) => typeof r === "string" && !danglingShared.includes(r) && !fs.existsSync(path.join(PREFIX, r)));
          const noBakNoTree = !fs.existsSync(bak) && !fs.existsSync(tree);
          if ((rec.committed || noBakNoTree) && !rec.rolledBack) {
            // 有 .prev 且既无 committed 也无 moved 时，说明未获得新版提交凭据（如回滚后写旧记录失败且暂存树已被清），
            // 严禁仅凭“无 .old 无暂存树且同名文件都在”把旧版文件误判为新版 ok。
            if (!rec.committed && noBakNoTree && prev && !rec.moved) {
              const prevMissing = [...prevFiles].filter((r) => !docLinkDangling(r) && !fs.existsSync(path.join(PREFIX, r)));
              const prevShared = Array.isArray(prev.shared) ? prev.shared.filter(safeCompRel) : [];
              const prevGoneShared = prevShared.filter((r) => !docLinkDangling(r) && !fs.existsSync(path.join(PREFIX, r)));
              if (!prevMissing.length && !prevGoneShared.length) {
                const leftover = [...files].filter((r) => !prevFiles.has(r) && !backupPlan.has(r));
                const leftoverErrs = createPhaseErrorAggregator(`${id} 启动回滚清理残留新文件`);
                for (let i = 0; i < leftover.length; i++) {
                  try { fs.rmSync(path.join(PREFIX, leftover[i]), { force: true }); }
                  catch (err) { if (err?.code !== "ENOENT") leftoverErrs.record(leftover[i], err); }
                  await breathe();
                  if ((i & 255) === 0) beat(i + 1);
                }
                leftoverErrs.flush();
                writePrevOrDrop(id, prev);
              } else {
                log(`[comp] ${id}：上次安装缺少提交凭据且旧版文件不完整（${prevMissing.length} 个文件不在、${prevGoneShared.length} 个共享文件没了），记录留在 installing`);
              }
              await compClearStage(id, beat);
              return;
            }
            if (!missing.length && !goneShared.length) {
              if (rec.committed && prev) {
                const rmOld = await removeFiles(id, prev, files, beat);
                if (!rmOld || rmOld.ok) rmForceQuiet(prevOf(id), "旧记录备份 .prev");
              }
              rec.state = "ok"; rec.at = Date.now();
              if (store.compWriteRecord(id, rec)) {
                if (!rec.committed && prev) rmForceQuiet(prevOf(id), "旧记录备份 .prev");
                log(`[comp] ${id}：上次安装实际已完成，记录补成 ok`);
              } else {
                log(`[comp] ${id}：上次安装的文件都在，但补写 ok 记录失败`);
              }
            } else {
              log(`[comp] ${id}：上次安装没收尾（${missing.length} 个文件不在、${goneShared.length} 个共享文件没了），记录留在 installing，可以重新安装`);
            }
            await compClearStage(id, beat);
            return;
          }
          if (fs.existsSync(bak)) {
            const inBak = new Set();
            const list = [];
            let restored = true;
            const restoreErrs = createPhaseErrorAggregator(`${id} 启动回滚放回备份`);
            (function walk(rel) {
              let ds; try { ds = fs.readdirSync(path.join(bak, rel), { withFileTypes: true }); } catch (err) { restored = false; restoreErrs.record(rel || ".old", err); return; }
              for (const d of ds) {
                const r = rel ? rel + "/" + d.name : d.name;
                inBak.add(r);
                if (d.isDirectory()) walk(r); else list.push(r);
              }
            })("");
            for (let i = 0; i < list.length; i++) {
              const r = list[i];
              try { fs.mkdirSync(path.dirname(path.join(PREFIX, r)), { recursive: true }); moveEntryNoSymlinkRename(path.join(bak, r), path.join(PREFIX, r)); }
              catch (err) { restored = false; restoreErrs.record(r, err); }
              await breathe();
              if ((i & 255) === 0) beat(i + 1);
            }
            restoreErrs.flush();
            if (restored) {
              await rmTreeBatched(bak, (n) => beat(n));
            } else {
              log(`[comp] ${id}：启动回滚时有备份没放回去，记录留在 installing，下次启动再试`);
              return;
            }
            if (!prev) {
              rec.rolledBack = true;
              if (store.compWriteRecord(id, rec)) log(`[comp] ${id}：启动回滚放回了备份，但没有旧记录可对照，新文件没敢删，记录留在 installing（已盖章防第二轮补假 ok）`);
              else log(`[comp] ${id}：启动回滚放回了备份，但没有旧记录可对照，新文件没敢删，记录留在 installing（盖章没写进去，下次启动再试）`);
              return;
            }
            const del = [...files].filter((r) => !inBak.has(r) && !prevFiles.has(r));
            const delErrs = createPhaseErrorAggregator(`${id} 启动回滚清理新文件`);
            for (let i = 0; i < del.length; i++) {
              try { fs.rmSync(path.join(PREFIX, del[i]), { force: true }); }
              catch (err) { if (err?.code !== "ENOENT") delErrs.record(del[i], err); }
              await breathe();
              if ((i & 255) === 0) beat(i + 1);
            }
            delErrs.flush();
            writePrevOrDrop(id, prev);
            return;
          }
          const complete = (rec.committed || rec.moved || (backupPlan.size === 0 && !prev)) && !rec.rolledBack;
          if (complete && !missing.length && !goneShared.length) {
            rec.state = "ok"; rec.at = Date.now();
            if (store.compWriteRecord(id, rec)) log(`[comp] ${id}：上次安装实际已完成，记录补成 ok`);
            else log(`[comp] ${id}：上次安装的文件都在，但补写 ok 记录失败`);
            await compClearStage(id, beat);
            return;
          }
          const canTell = Array.isArray(rec.backup) || !!rec.moved || !!rec.committed;
          const del = canTell ? [...files].filter((r) => !prevFiles.has(r) && !backupPlan.has(r)) : [];
          if (!canTell && files.size) log(`[comp] ${id}：旧格式记录分不清哪些文件是这次搬进去的，都没敢删`);
          const undoErrs = createPhaseErrorAggregator(`${id} 启动恢复清理未完成安装文件`);
          for (let i = 0; i < del.length; i++) {
            try { fs.rmSync(path.join(PREFIX, del[i]), { force: true }); }
            catch (err) { if (err?.code !== "ENOENT") undoErrs.record(del[i], err); }
            await breathe();
            if ((i & 255) === 0) beat(i + 1);
          }
          undoErrs.flush();
          writePrevOrDrop(id, prev);
        });
      } catch (e) { log(`[comp] ${id} 启动恢复失败：${e.message}`); }
      if (tookOver) hb.clear();
    }
    await retireLegacyComponents();
  }

  /** 升级清理已下线组件（如 openai-bridge）：按原记录移除当前工具包独占文件，不跟随软链，不删用户目录 */
  async function retireLegacyComponents() {
    if (!COMP_DIR || !PREFIX) return;
    const srvDir = path.join(CFG.home, ".cccodroid", "services");
    const bridgeKitDir = path.join(CFG.home, ".local", "share", "ccr-bridge-kit");
    for (const id of RETIRED_COMPONENTS) {
      const recFile = compRecFile(id);
      const legacyFiles = [
        recFile,
        recFile + ".prev",
        ...(COMP_RUN_DIR ? [path.join(COMP_RUN_DIR, id + ".installing")] : []),
        path.join(srvDir, id + ".json"),
        path.join(srvDir, id + ".lock"),
        path.join(srvDir, id + "-app.json"),
      ];
      const stageBase = path.join(COMP_DIR, ".staging");
      const stageMineRe = new RegExp("^" + id + "(-[0-9a-f]{12}\\.tar\\.gz(\\.part(\\.seg)?)?|\\.old)$");
      const hasStage = (() => {
        try { return fs.readdirSync(stageBase).some((n) => n === id || stageMineRe.test(n)); } catch { return false; }
      })();
      const hasBridgeKit = id === "openai-bridge" && existsNoFollow(bridgeKitDir);
      if (!legacyFiles.some(existsNoFollow) && !hasStage && !hasBridgeKit) continue;
      let mcpName = "";
      try {
        await store.compFsExclusive(async () => {
          const { exists, rec } = store.compRemovalRecord(id);
          if (exists && rec) {
            mcpName = typeof rec.mcp === "string" && /^[a-z0-9][a-z0-9-]{0,39}$/.test(rec.mcp) ? rec.mcp : "";
            await removeFiles(id, rec, null, () => {});
          }
          for (const f of legacyFiles) {
            try { unlinkNoFollow(f); }
            catch (err) { log(`[comp] 清理下线组件遗留文件失败（${f}）：${err?.code || err?.message}`); }
          }
          await compClearStage(id);
          if (hasBridgeKit) {
            try {
              const st = fs.lstatSync(bridgeKitDir);
              if (st.isSymbolicLink()) fs.unlinkSync(bridgeKitDir);
              else fs.rmSync(bridgeKitDir, { recursive: true, force: true });
            } catch (err) {
              if (err?.code !== "ENOENT") log(`[comp] 清理 bridge-kit 失败：${err?.code || err?.message}`);
            }
          }
        });
        if (mcpName) {
          try { await removeMcp(mcpName); }
          catch (err) { log(`[comp] 清理下线组件 MCP（${mcpName}）失败：${err?.message || err}`); }
        }
        log(`[comp] 已清理下线组件 ${id} 的遗留记录`);
      } catch (e) {
        log(`[comp] 清理下线组件 ${id} 遗留记录失败：${e.message}`);
      }
    }
  }

  return {
    compRecover,
    retireLegacyComponents,
    getRecovering: () => compRecovering,
  };
}
