// ─────────────────────────────────────────────────────────────────────
//  session-history-tx.mjs —— 持久化历史写事务日志与跨重启对账锁（L1）
//
//  核心契约：
//    · 后端优先历史变更（Codex revert / undo）在发送 RPC 前先持久化 pending 日志；
//    · 超时、断线或服务端回包不确定时转入 reconciling 并跨重启锁定该会话，
//      阻止发送、编辑、重试、定时任务与二次撤回，直到按后端真实轮次表对账收敛。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG } from "./config.mjs";
import { forEachLine } from "./bigfile.mjs";
import { readSmallFile } from "./saferead.mjs";
import { isObj, saveState } from "./statefile.mjs";

const TX_FILE_NAME = "ccapp-history-tx.json";
const MAX_TX_FILE_BYTES = 4 << 20;
const MAX_TX_RESTORED_PREVIEW = 4096;
const RECONCILE_IN_FLIGHT = new Map();

export function sha256FileHex(file) {
  const h = crypto.createHash("sha256");
  const fd = fs.openSync(file, fs.constants.O_RDONLY);
  try {
    const buf = Buffer.allocUnsafe(65536);
    for (;;) {
      const n = fs.readSync(fd, buf, 0, buf.length, null);
      if (n <= 0) break;
      h.update(n === buf.length ? buf : buf.subarray(0, n));
    }
  } finally { fs.closeSync(fd); }
  return h.digest("hex");
}

export function precomputeTruncatedSha256(file, fromLine) {
  const h = crypto.createHash("sha256");
  forEachLine(file, (line, idx) => {
    if (idx >= fromLine) return false;
    if (line.trim()) h.update(line + "\n", "utf8");
  });
  return h.digest("hex");
}

function txFilePath() {
  return path.join(CFG.home, TX_FILE_NAME);
}

function txShape(j) {
  if (!isObj(j)) return undefined;
  const out = {};
  for (const [sid, rec] of Object.entries(j)) {
    if (!sid || !isObj(rec) || !rec.operationId || !rec.state) return undefined;
    out[sid] = rec;
  }
  return out;
}

/** 严格只读读取持久化事务表：绝不挪走损坏文件，文件存在但损坏/非普通文件/超限/不可读时持续 fail-closed 返回 corrupt:true */
export function readHistoryTxState() {
  const fp = txFilePath();
  let st;
  try { st = fs.lstatSync(fp); }
  catch (err) {
    if (err?.code === "ENOENT") return { ok: true, corrupt: false, map: {} };
    return { ok: false, corrupt: true, map: {}, error: `history_tx_unreadable:${err?.code || err?.message || err}` };
  }
  if (st.isSymbolicLink() || !st.isFile() || st.size > MAX_TX_FILE_BYTES) {
    return { ok: false, corrupt: true, map: {}, error: "history_tx_log_corrupt" };
  }
  const raw = readSmallFile(fp, MAX_TX_FILE_BYTES);
  if (raw == null) {
    return { ok: false, corrupt: true, map: {}, error: "history_tx_unreadable" };
  }
  let parsed;
  try { parsed = JSON.parse(raw); }
  catch { return { ok: false, corrupt: true, map: {}, error: "history_tx_log_corrupt" }; }
  const shaped = txShape(parsed);
  if (!shaped) {
    return { ok: false, corrupt: true, map: {}, error: "history_tx_log_corrupt" };
  }
  return { ok: true, corrupt: false, map: { ...shaped } };
}

function saveTxMap(map) {
  let raw;
  try { raw = JSON.stringify(map); }
  catch { return false; }
  if (Buffer.byteLength(raw, "utf8") > MAX_TX_FILE_BYTES) return false;
  if (!saveState(txFilePath(), map, { mode: 0o600, pretty: false })) return false;
  const check = readHistoryTxState();
  return Boolean(check.ok && !check.corrupt);
}

/** 查询单个会话的对外白名单事务状态（含显式布尔 locked，不暴露本机路径与备份正文） */
export function readHistoryTxForSession(sessionId) {
  const sid = String(sessionId || "").trim();
  const st = readHistoryTxState();
  if (st.corrupt) {
    return { ok: false, locked: true, corrupt: true, txStatus: "corrupt", tx: null, error: st.error || "history_tx_log_corrupt" };
  }
  const rec = sid && isObj(st.map[sid]) ? st.map[sid] : null;
  if (!rec) return { ok: true, locked: false, corrupt: false, txStatus: "", tx: null, error: "" };
  return {
    ok: true,
    locked: true,
    corrupt: false,
    txStatus: String(rec.state || "reconciling"),
    tx: {
      operationId: String(rec.operationId || ""),
      sessionId: String(rec.sessionId || sid),
      op: String(rec.op || "rewind"),
      state: String(rec.state || "reconciling"),
      turnsRemoved: Math.max(1, Math.floor(Number(rec.turnsRemoved) || 1)),
      startedAt: Number(rec.startedAt) || 0,
      updatedAt: Number(rec.updatedAt) || 0,
      lastError: String(rec.lastError || ""),
    },
    error: String(rec.lastError || ""),
  };
}

export function listPendingHistoryTxs() {
  const st = readHistoryTxState();
  if (st.corrupt) return { ok: false, corrupt: true, items: [], error: st.error || "history_tx_log_corrupt" };
  return { ok: true, corrupt: false, items: Object.values(st.map).map((rec) => ({ ...rec })) };
}

export function getPendingHistoryTx(sessionId) {
  const sid = String(sessionId || "").trim();
  if (!sid) return null;
  const st = readHistoryTxState();
  if (st.corrupt) {
    return { operationId: "corrupt", sessionId: sid, state: "corrupt", corrupt: true, lastError: st.error || "history_tx_log_corrupt" };
  }
  const rec = st.map[sid];
  return isObj(rec) ? { ...rec } : null;
}

export function isHistoryTxLocked(sessionId) {
  return Boolean(getPendingHistoryTx(sessionId));
}

export function beginHistoryTx(sessionId, fields = {}) {
  const sid = String(sessionId || "").trim();
  if (!sid) return { ok: false, error: "missing_session_id" };
  const st = readHistoryTxState();
  if (st.corrupt) return { ok: false, error: "history_tx_log_corrupt" };
  const map = st.map;
  if (isObj(map[sid])) {
    return { ok: false, error: "history_tx_in_progress", existing: { ...map[sid] } };
  }
  const now = Date.now();
  const tx = {
    operationId: String(fields.operationId || crypto.randomUUID()),
    sessionId: sid,
    engineThreadId: String(fields.engineThreadId || sid),
    op: String(fields.op || "rewind"),
    state: "pending",
    targetUserUuid: String(fields.targetUserUuid || ""),
    beforeTurnId: String(fields.beforeTurnId || ""),
    expectedTailTurnId: String(fields.expectedTailTurnId || ""),
    expectedKeptTailTurnId: String(fields.expectedKeptTailTurnId || ""),
    backendPrefixIds: Array.isArray(fields.backendPrefixIds) ? fields.backendPrefixIds.map(String) : null,
    backendSuffixIds: Array.isArray(fields.backendSuffixIds) ? fields.backendSuffixIds.map(String) : null,
    localFile: String(fields.localFile || ""),
    localSize: Number.isFinite(Number(fields.localSize)) ? Number(fields.localSize) : -1,
    localMtimeMs: Number.isFinite(Number(fields.localMtimeMs)) ? Number(fields.localMtimeMs) : -1,
    beforeHash: String(fields.beforeHash || ""),
    expectedAfterHash: String(fields.expectedAfterHash || ""),
    cutFromLine: Number.isFinite(Number(fields.cutFromLine)) ? Number(fields.cutFromLine) : -1,
    backupFile: String(fields.backupFile || ""),
    restoredText: String(fields.restoredText || "").slice(0, MAX_TX_RESTORED_PREVIEW),
    turnsRemoved: Math.max(1, Math.floor(Number(fields.turnsRemoved) || 1)),
    lastError: "",
    startedAt: now,
    updatedAt: now,
  };
  map[sid] = tx;
  if (!saveTxMap(map)) return { ok: false, error: "history_tx_persist_failed" };
  return { ok: true, tx: { ...tx } };
}

export function markHistoryTxLocalCommitted(sessionId, operationId = "") {
  const sid = String(sessionId || "").trim();
  if (!sid) return { ok: false, error: "missing_session_id" };
  const st = readHistoryTxState();
  if (st.corrupt) return { ok: false, error: "history_tx_log_corrupt" };
  const cur = st.map[sid];
  if (!isObj(cur)) return { ok: false, error: "tx_not_found" };
  if (operationId && cur.operationId !== operationId) return { ok: false, error: "operation_mismatch" };
  cur.state = "local_committed";
  cur.updatedAt = Date.now();
  return { ok: saveTxMap(st.map), tx: { ...cur } };
}

export function markHistoryTxReconciling(sessionId, operationId = "", reason = "") {
  const sid = String(sessionId || "").trim();
  if (!sid) return null;
  const st = readHistoryTxState();
  if (st.corrupt) return null;
  const cur = st.map[sid];
  if (!isObj(cur)) return null;
  if (operationId && cur.operationId !== operationId) return null;
  cur.state = "reconciling";
  cur.lastError = String(reason || cur.lastError || "").slice(0, 300);
  cur.updatedAt = Date.now();
  if (!saveTxMap(st.map)) return null;
  return { ...cur };
}

export function completeHistoryTx(sessionId, operationId = "") {
  const sid = String(sessionId || "").trim();
  if (!sid) return false;
  const st = readHistoryTxState();
  if (st.corrupt) return false;
  const cur = st.map[sid];
  if (!isObj(cur)) return !operationId;
  if (operationId && cur.operationId !== operationId) return false;
  delete st.map[sid];
  return saveTxMap(st.map);
}

async function runReconcilePendingHistoryTx(sid, { listTurnsDescFn, applyLocalTruncateFn, isWriterDrainedFn } = {}) {
  const tx = getPendingHistoryTx(sid);
  if (!tx) return { ok: true, status: "none", reconciled: false };
  if (tx.corrupt) {
    return { ok: false, status: "corrupt", reconciled: false, operationId: "corrupt", error: tx.lastError || "history_tx_log_corrupt" };
  }
  if (typeof listTurnsDescFn !== "function") {
    return { ok: false, status: "reconciling", reconciled: false, operationId: tx.operationId, error: "missing_turn_lister" };
  }
  // 必须在取证前确认在途写者已排空，绝不采信写者排空之前捕获的陈旧轮次快照
  if (typeof isWriterDrainedFn === "function") {
    const drainedBefore = await Promise.resolve(isWriterDrainedFn(sid, tx));
    if (!drainedBefore) {
      markHistoryTxReconciling(sid, tx.operationId, "revert_writer_still_active");
      return { ok: false, status: "reconciling", reconciled: false, operationId: tx.operationId, error: "revert_writer_still_active" };
    }
  }
  let listed;
  try {
    listed = await listTurnsDescFn(sid, tx);
  } catch (err) {
    markHistoryTxReconciling(sid, tx.operationId, String(err?.message || err));
    return { ok: false, status: "reconciling", reconciled: false, operationId: tx.operationId, error: String(err?.message || err) };
  }
  const latestAfterList = getPendingHistoryTx(sid);
  if (!latestAfterList || latestAfterList.corrupt || latestAfterList.operationId !== tx.operationId) {
    return { ok: false, status: latestAfterList?.corrupt ? "corrupt" : "reconciling", reconciled: false, operationId: tx.operationId, error: "tx_changed_during_reconcile" };
  }
  if (typeof isWriterDrainedFn === "function") {
    const drainedAfter = await Promise.resolve(isWriterDrainedFn(sid, tx));
    if (!drainedAfter) {
      markHistoryTxReconciling(sid, tx.operationId, "revert_writer_still_active");
      return { ok: false, status: "reconciling", reconciled: false, operationId: tx.operationId, error: "revert_writer_still_active" };
    }
  }
  if (!listed?.ok || !Array.isArray(listed.turns) || listed.incomplete === true) {
    const errCode = listed?.incomplete === true ? "turn_list_incomplete" : String(listed?.error || "list_failed");
    markHistoryTxReconciling(sid, tx.operationId, errCode);
    return { ok: false, status: "reconciling", reconciled: false, operationId: tx.operationId, error: errCode };
  }
  const turns = listed.turns.map((t) => String(t || "").trim()).filter(Boolean);
  const headId = turns[0] || "";
  const hasTarget = Boolean(tx.beforeTurnId && turns.includes(tx.beforeTurnId));

  const prefixOk = !Array.isArray(tx.backendPrefixIds)
    || (turns.length >= tx.backendPrefixIds.length && tx.backendPrefixIds.every((id, i) => turns[i] === id));
  const matchesCommittedPrefix = !hasTarget && prefixOk && (
    tx.expectedKeptTailTurnId ? headId === tx.expectedKeptTailTurnId : turns.length === 0
  );
  if (matchesCommittedPrefix) {
    const beforeApply = getPendingHistoryTx(sid);
    if (!beforeApply || beforeApply.corrupt || beforeApply.operationId !== tx.operationId) {
      return { ok: false, status: beforeApply?.corrupt ? "corrupt" : "reconciling", reconciled: false, operationId: tx.operationId, error: "tx_changed_during_reconcile" };
    }
    if (typeof applyLocalTruncateFn === "function") {
      try {
        const applied = await applyLocalTruncateFn(tx);
        if (!applied?.ok) {
          markHistoryTxReconciling(sid, tx.operationId, String(applied?.error || "local_apply_failed"));
          return { ok: false, status: "reconciling", reconciled: false, operationId: tx.operationId, error: String(applied?.error || "local_apply_failed") };
        }
      } catch (err) {
        markHistoryTxReconciling(sid, tx.operationId, String(err?.message || err));
        return { ok: false, status: "reconciling", reconciled: false, operationId: tx.operationId, error: String(err?.message || err) };
      }
    }
    if (!completeHistoryTx(sid, tx.operationId)) {
      return { ok: false, status: "reconciling", reconciled: false, operationId: tx.operationId, error: "history_tx_clear_failed" };
    }
    return { ok: true, status: "committed", reconciled: true, operationId: tx.operationId, tx };
  }

  const suffixOk = !Array.isArray(tx.backendSuffixIds)
    || (turns.length >= tx.backendSuffixIds.length && tx.backendSuffixIds.every((id, i) => turns[i] === id));
  const matchesUncommittedTail = hasTarget && suffixOk && (!tx.expectedTailTurnId || headId === tx.expectedTailTurnId);
  if (matchesUncommittedTail) {
    if (!completeHistoryTx(sid, tx.operationId)) {
      return { ok: false, status: "reconciling", reconciled: false, operationId: tx.operationId, error: "history_tx_clear_failed" };
    }
    return { ok: true, status: "aborted_uncommitted", reconciled: true, operationId: tx.operationId, tx };
  }

  markHistoryTxReconciling(sid, tx.operationId, `unexpected_backend_head:${headId || "empty"}`);
  return { ok: false, status: "reconciling", reconciled: false, operationId: tx.operationId, error: "unexpected_backend_head" };
}

/** 按后端真实轮次表（倒序）每会话单飞对账：先排空写者再取证，全链路校验同一 operationId，并发调用共享同一结果 */
export async function reconcilePendingHistoryTx(sessionId, opts = {}) {
  const sid = String(sessionId || "").trim();
  if (!sid) return { ok: true, status: "none", reconciled: false };
  const existing = RECONCILE_IN_FLIGHT.get(sid);
  if (existing) return await existing;
  const p = runReconcilePendingHistoryTx(sid, opts).finally(() => {
    if (RECONCILE_IN_FLIGHT.get(sid) === p) RECONCILE_IN_FLIGHT.delete(sid);
  });
  RECONCILE_IN_FLIGHT.set(sid, p);
  return await p;
}
