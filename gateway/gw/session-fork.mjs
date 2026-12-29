// ─────────────────────────────────────────────────────────────────────
//  session-fork.mjs —— 按轮撤回（Rewind，仅撤对话不碰磁盘文件）与 Codex 历史事务对账
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, SID_RE, log, tz } from "./config.mjs";
import { findSessionFile, invalidatePeekCache, peekSession } from "./session-meta.mjs";
import { runOfSession } from "./runs.mjs";
import { checkSession, resealAfterEdit } from "./integrity.mjs";
import { forEachLine, lineWriter } from "./bigfile.mjs";
import { poolPort } from "./engine-port.mjs";
import { publish } from "./bus.mjs";
import { putHistorySyncNote } from "./pathnote.mjs";
import {
  beginHistoryTx,
  completeHistoryTx,
  isHistoryTxLocked,
  listPendingHistoryTxs,
  markHistoryTxLocalCommitted,
  markHistoryTxReconciling,
  precomputeTruncatedSha256,
  reconcilePendingHistoryTx,
  sha256FileHex,
} from "./session-history-tx.mjs";
import { hasInFlightRevert, isCodexSessionRuntime, listCodexThreadTurnsDescNow, revertCodexThreadNow } from "./session-rollout.mjs";
import { EDITS_DIR, SESSION_MUTATING, bumpSessionEditGen, locateUserTurn, pruneOrphanHeads, recordUndoEdit, turnUserText } from "./sessionops.mjs";

const sessionBusy = (id, exemptRunId = "") => {
  const r = runOfSession(id);
  const runBusy = Boolean(r && (!exemptRunId || r.id !== exemptRunId));
  return Boolean(runBusy || poolPort().hasIdleBurst(id) || isHistoryTxLocked(id));
};

function isValidSessionId(id) {
  return typeof id === "string" && id.length > 0 && SID_RE.test(id) && !id.includes("/") && !id.includes("\\");
}

function extractLineUserText(line) {
  try {
    const ev = JSON.parse(line);
    const t = turnUserText(ev);
    if (t != null) return t === "[图片]" ? "" : t;
    const c = ev?.message?.content;
    if (typeof c === "string") return c;
    if (Array.isArray(c)) {
      return c.filter((x) => x && x.type === "text" && x.text).map((x) => x.text).join("\n");
    }
  } catch { /* 非法 JSON 行跳过 */ }
  return "";
}

function atomicTruncateLocalFile(id, file, fromLine, expectedStat = null, expectedBeforeHash = "", expectedAfterHash = "") {
  let curStat;
  try { curStat = fs.statSync(file); } catch (e) { return { ok: false, error: `stat_failed:${e?.code || e?.message || e}` }; }
  let curHash = "";
  if (expectedBeforeHash || expectedAfterHash) {
    try { curHash = sha256FileHex(file); } catch (e) { return { ok: false, error: `hash_failed:${e?.code || e?.message || e}` }; }
    // 幂等崩溃恢复：本地已换名但清事务日志前崩溃时，若当前内容摘要已等于预期截后摘要则视为已提交
    if (expectedAfterHash && curHash === expectedAfterHash) {
      return { ok: true, alreadyApplied: true, size: curStat.size, mtimeMs: curStat.mtimeMs, removed: 0 };
    }
    if (expectedBeforeHash && curHash !== expectedBeforeHash) {
      return { ok: false, error: "local_file_drifted" };
    }
  } else if (expectedStat && (curStat.size !== expectedStat.size || curStat.mtimeMs !== expectedStat.mtimeMs)) {
    return { ok: false, error: "local_file_drifted" };
  }
  const dirty = checkSession(id, file);
  const tmp = file + ".tmp-rewind-" + process.pid + "-" + crypto.randomBytes(6).toString("hex");
  const w = lineWriter(tmp);
  let removed = 0;
  const removedUuids = new Set();
  try {
    forEachLine(file, (line, idx) => {
      if (idx >= fromLine) {
        if (line.trim()) {
          removed++;
          if (line.includes('"uuid"')) {
            try { const ev = JSON.parse(line); if (ev && typeof ev.uuid === "string" && ev.uuid) removedUuids.add(ev.uuid); } catch { /* 忽略损坏截断行 */ }
          }
        }
        return;
      }
      if (line.trim()) w.write(line);
    });
    w.close();
    fs.renameSync(tmp, file);
  } catch (e) {
    try { w.close(); } catch { /* 忽略失败句柄关闭 */ }
    try { fs.rmSync(tmp, { force: true }); } catch { /* 忽略临时文件清理 */ }
    return { ok: false, error: String(e?.message || e) };
  }
  resealAfterEdit(id, file, dirty);
  invalidatePeekCache(file);
  bumpSessionEditGen(id);
  if (removedUuids.size) pruneOrphanHeads(id, removedUuids);
  const st = fs.statSync(file);
  return { ok: true, size: st.size, mtimeMs: st.mtimeMs, removed };
}

/** 对账并尝试解锁因超时/断线进入 reconciling 状态的 Codex 历史事务 */
export async function reconcileSessionHistoryTx(id, { cwd = "", listTurnsDescFn = null, isWriterDrainedFn = null } = {}) {
  if (!isValidSessionId(id)) return { ok: false, status: "invalid", reconciled: false };
  const found = findSessionFile(id);
  const metaCwd = cwd || (found ? peekSession(found.file).cwd : "") || CFG.workspace;
  return await reconcilePendingHistoryTx(id, {
    listTurnsDescFn: typeof listTurnsDescFn === "function"
      ? listTurnsDescFn
      : (sid) => listCodexThreadTurnsDescNow({ sessionId: sid, cwd: metaCwd }),
    isWriterDrainedFn: typeof isWriterDrainedFn === "function"
      ? isWriterDrainedFn
      : (sid) => !hasInFlightRevert(sid) && !runOfSession(sid) && !SESSION_MUTATING.has(sid),
    applyLocalTruncateFn: async (tx) => {
      const targetFile = tx.localFile && fs.existsSync(tx.localFile) ? tx.localFile : findSessionFile(id)?.file;
      if (!targetFile || tx.cutFromLine < 0) return { ok: false, error: "missing_local_file" };
      const expected = tx.localSize >= 0 && tx.localMtimeMs >= 0 ? { size: tx.localSize, mtimeMs: tx.localMtimeMs } : null;
      const res = atomicTruncateLocalFile(id, targetFile, tx.cutFromLine, expected, tx.beforeHash || "", tx.expectedAfterHash || "");
      if (res.ok) {
        recordUndoEdit(id, null);
        if (!res.alreadyApplied) {
          publish({ type: "session_msg_deleted", sessionId: id, which: "rewind", removed: res.removed, size: res.size });
        }
      }
      return res;
    },
  });
}

/** 启动/后台批量对账所有挂起的 Codex 历史事务（跳过正在生成或损坏记录） */
export async function reconcileAllPendingHistoryTxs() {
  const listed = listPendingHistoryTxs();
  if (!listed.ok || listed.corrupt) {
    log(`[history-tx] 事务日志损坏或不可读，保持 fail-closed 锁定: ${listed.error || "corrupt"}`);
    return { ok: false, corrupt: true, total: 0, results: [] };
  }
  const results = [];
  for (const tx of listed.items) {
    if (!tx?.sessionId || runOfSession(tx.sessionId) || SESSION_MUTATING.has(tx.sessionId)) continue;
    try {
      const r = await reconcileSessionHistoryTx(tx.sessionId);
      results.push({ sessionId: tx.sessionId, ...r });
    } catch (e) {
      results.push({ sessionId: tx.sessionId, ok: false, status: "reconciling", error: String(e?.message || e) });
    }
  }
  return { ok: true, corrupt: false, total: listed.items.length, results };
}

/**
 * 撤回这一轮（含本轮回复及之后的所有轮次）：只撤对话记录、绝不动磁盘代码文件；
 * Codex 模式先持久化待决事务日志与本地备份，再按可证明的 engineTurnId 执行后端优先回退，
 * 结果不明时转入 reconciling 跨重启锁，绝不静默丢数据或脱钩。
 */
export async function rewindTurn(id, { userText = "", after = 0, uuid = "" } = {}, { exemptRunId = "" } = {}) {
  if (!isValidSessionId(id)) return { ok: false, status: 400, message: tz("会话号不合法。") };
  if (isHistoryTxLocked(id)) {
    return {
      ok: false,
      status: 409,
      code: "HISTORY_TX_RECONCILING",
      txStatus: "reconciling",
      backendReverted: false,
      message: tz("该会话有未确认的历史撤回正在对账中，请先完成对账。"),
    };
  }
  if (SESSION_MUTATING.has(id) || sessionBusy(id, exemptRunId)) {
    return { ok: false, status: 409, message: tz("这个会话正在生成中，等它答完再撤回。") };
  }
  SESSION_MUTATING.add(id);
  try {
    const loc = locateUserTurn(id, userText, after, uuid);
    if (!loc.ok) return loc;
    const { found, users, best } = loc;
    const targetUser = users[best];
    const from = targetUser.i;
    const origStat = fs.statSync(found.file);

    let restoredText = "";
    let removed = 0;
    forEachLine(found.file, (line, idx) => {
      if (idx === from) restoredText = extractLineUserText(line);
      if (idx >= from && line.trim()) removed++;
    });
    if (!removed) return { ok: false, status: 409, message: tz("这一轮在会话记录里没有可撤回的内容。") };

    const metaCwd = peekSession(found.file, origStat).cwd || CFG.workspace;
    const codexMode = isCodexSessionRuntime();
    let turnsRemoved = Math.max(1, users.length - best);
    let backendReverted = false;
    let backup = "";

    if (codexMode) {
      if (targetUser.isSteer) {
        return {
          ok: false,
          status: 409,
          code: "CODEX_STEER_NOT_REWINDABLE",
          backendReverted: false,
          message: tz("撤回失败：中途追加消息属于当前轮次的一部分，请撤回整轮。"),
        };
      }
      if (targetUser.engineThreadId && targetUser.engineThreadId !== id) {
        return {
          ok: false,
          status: 409,
          code: "CODEX_THREAD_OWNERSHIP_MISMATCH",
          backendReverted: false,
          message: tz("撤回失败：记录的引擎线程标识与当前会话不一致。"),
        };
      }
      const nonSteer = users.filter((u) => !u.isSteer);
      const nonSteerIdx = nonSteer.indexOf(targetUser);
      const beforeTurnId = String(targetUser.engineTurnId || "").trim();
      const expectedTailTurnId = String(nonSteer[nonSteer.length - 1]?.engineTurnId || "").trim();
      const expectedKeptTailTurnId = nonSteerIdx > 0 ? String(nonSteer[nonSteerIdx - 1]?.engineTurnId || "").trim() : "";
      if (!beforeTurnId || !expectedTailTurnId || (nonSteerIdx > 0 && !expectedKeptTailTurnId)) {
        return {
          ok: false,
          status: 409,
          code: "CODEX_TURN_ID_UNPROVABLE",
          backendReverted: false,
          message: tz("撤回失败：该历史轮次缺少引擎轮次标识，无法安全撤回。"),
        };
      }
      const allSuffixKnown = nonSteer.slice(nonSteerIdx).every((u) => Boolean(u.engineTurnId));
      const backendSuffixIds = allSuffixKnown ? nonSteer.slice(nonSteerIdx).map((u) => u.engineTurnId).reverse() : null;
      const allPrefixKnown = nonSteer.slice(0, nonSteerIdx).every((u) => Boolean(u.engineTurnId));
      const backendPrefixIds = allPrefixKnown ? nonSteer.slice(0, nonSteerIdx).map((u) => u.engineTurnId).reverse() : null;
      turnsRemoved = Math.max(1, nonSteer.length - nonSteerIdx);

      // 后端 RPC 前先做本地备份、计算前后内容摘要并持久化 pending 事务日志
      const beforeHash = sha256FileHex(found.file);
      const expectedAfterHash = precomputeTruncatedSha256(found.file, from);
      fs.mkdirSync(EDITS_DIR, { recursive: true });
      backup = id + "." + Date.now() + ".jsonl";
      const backupPath = path.join(EDITS_DIR, backup);
      fs.copyFileSync(found.file, backupPath);

      const txBegin = beginHistoryTx(id, {
        op: "rewind",
        engineThreadId: id,
        targetUserUuid: String(targetUser.uuid || uuid || ""),
        beforeTurnId,
        expectedTailTurnId,
        expectedKeptTailTurnId,
        backendPrefixIds,
        backendSuffixIds,
        localFile: found.file,
        localSize: origStat.size,
        localMtimeMs: origStat.mtimeMs,
        beforeHash,
        expectedAfterHash,
        cutFromLine: from,
        backupFile: backupPath,
        restoredText,
        turnsRemoved,
      });
      const dropBackup = () => { try { fs.rmSync(backupPath, { force: true }); } catch { /* 清理未使用撤回备份忽略 */ } };
      if (!txBegin.ok) {
        dropBackup();
        return { ok: false, status: 409, code: txBegin.error || "HISTORY_TX_LOCKED", txStatus: "reconciling", backendReverted: false, message: tz("撤回失败：该会话存在未完成的历史事务。") };
      }
      const opId = txBegin.tx.operationId;
      poolPort().closeSession(id);
      const rev = await revertCodexThreadNow({
        sessionId: id, cwd: metaCwd, numTurns: turnsRemoved, beforeTurnId, expectedTailTurnId, expectedSuffixIds: backendSuffixIds,
      });
      if (!rev.ok || !rev.reverted) {
        if (rev.ambiguous) {
          markHistoryTxReconciling(id, opId, rev.error || "revert_ambiguous");
          return { ok: false, status: 502, code: "HISTORY_TX_RECONCILING", txStatus: "reconciling", operationId: opId, backendReverted: false, error: rev.error || "revert_ambiguous", message: tz("撤回结果暂不确定，会话已锁定等待对账，本地记录未改动。") };
        }
        completeHistoryTx(id, opId);
        dropBackup();
        return { ok: false, status: 502, backendReverted: false, error: rev.error || "revert_failed", message: tz("撤回失败：引擎未能回退历史，本地记录未改动。") };
      }
      backendReverted = true;

      const trunc = atomicTruncateLocalFile(id, found.file, from, origStat, beforeHash, expectedAfterHash);
      if (!trunc.ok) {
        markHistoryTxReconciling(id, opId, trunc.error || "local_truncate_failed");
        return { ok: false, status: 409, code: "HISTORY_TX_RECONCILING", txStatus: "reconciling", operationId: opId, backendReverted: true, error: trunc.error || "local_truncate_failed", message: tz("撤回期间本地记录发生变化，会话已转入对账锁保护。") };
      }
      const marked = markHistoryTxLocalCommitted(id, opId);
      const cleared = completeHistoryTx(id, opId);
      if (!marked?.ok || !cleared) {
        markHistoryTxReconciling(id, opId, "history_tx_clear_failed");
        return { ok: false, status: 500, code: "HISTORY_TX_CLEAR_FAILED", txStatus: "reconciling", operationId: opId, backendReverted: true, error: "history_tx_clear_failed", message: tz("本地撤回已写入，但事务日志清理失败，会话已锁定等待对账。") };
      }
      recordUndoEdit(id, null);
      dropBackup();
      const finalRestored = restoredText || (userText && userText !== "[图片]" ? userText : "");
      log(`撤回轮次 ${id.slice(0, 8)}：从第 ${nonSteerIdx + 1} 轮起共 ${trunc.removed} 行（engineTurnId=${beforeTurnId}）`);
      publish({ type: "session_msg_deleted", sessionId: id, which: "rewind", removed: trunc.removed, size: trunc.size });
      return {
        ok: true,
        removed: trunc.removed,
        undo: "",
        restoredText: finalRestored,
        size: trunc.size,
        turnsRemoved,
        backendReverted,
        txStatus: "committed",
      };
    }

    poolPort().closeSession(id);
    fs.mkdirSync(EDITS_DIR, { recursive: true });
    backup = id + "." + Date.now() + ".jsonl";
    fs.copyFileSync(found.file, path.join(EDITS_DIR, backup));
    const trunc = atomicTruncateLocalFile(id, found.file, from, origStat);
    if (!trunc.ok) {
      return { ok: false, status: 409, message: tz("撤回期间会话发生了变化，请重试。"), error: trunc.error };
    }

    recordUndoEdit(id, { backup, size: trunc.size, mtime: trunc.mtimeMs, orphanHead: null, clearHistNote: true });
    putHistorySyncNote(
      id,
      `Session rewind notice: The user rewound the last ${turnsRemoved} turn(s) starting from turn #${best + 1} to revise their request. Ignore those rewound turn(s) and their assistant replies in your prior context, and treat this user message as the replacement for turn #${best + 1} (note: files on disk were NOT rolled back).`
    );

    const finalRestored = restoredText || (userText && userText !== "[图片]" ? userText : "");
    log(`撤回轮次 ${id.slice(0, 8)}：从第 ${best + 1} 轮起共 ${trunc.removed} 行`);
    publish({ type: "session_msg_deleted", sessionId: id, which: "rewind", removed: trunc.removed, size: trunc.size });
    return {
      ok: true,
      removed: trunc.removed,
      undo: backup,
      restoredText: finalRestored,
      size: trunc.size,
      turnsRemoved,
      backendReverted,
      txStatus: "committed",
    };
  } finally {
    SESSION_MUTATING.delete(id);
  }
}

/** 供 /undo [N] 复用同一条按真实轮次身份校验的撤回事务（可豁免当前命令自身占用的 runId） */
export async function rewindLastNTurns(id, count = 1, { exemptRunId = "" } = {}) {
  if (!isValidSessionId(id)) return { ok: false, status: 400, message: tz("会话号不合法。") };
  const n = Math.floor(Number(count) || 0);
  if (!Number.isInteger(n) || n < 1) return { ok: false, status: 400, message: tz("撤回轮数必须为正整数。") };
  const found = findSessionFile(id);
  if (!found) return { ok: false, status: 404, message: tz("找不到这个会话。") };
  const nonSteerUuids = [];
  forEachLine(found.file, (line) => {
    if (!line.includes('"user"') || line.includes(',"toolUseResult":')) return;
    let ev; try { ev = JSON.parse(line); } catch { return; }
    if (ev?.isSteer || ev?.kind === "steer") return;
    if (turnUserText(ev) != null && ev.uuid) nonSteerUuids.push(String(ev.uuid));
  });
  if (nonSteerUuids.length < n) {
    return { ok: false, status: 409, code: "CODEX_UNDO_OUT_OF_RANGE", message: tz("没有足够的可撤回历史轮次。") };
  }
  const targetUuid = nonSteerUuids[nonSteerUuids.length - n];
  return await rewindTurn(id, { uuid: targetUuid }, { exemptRunId });
}
