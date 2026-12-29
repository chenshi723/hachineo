import crypto from "node:crypto";
import fs from "node:fs";
import { log } from "./config.mjs";
import { isObj, writeAtomic } from "./statefile.mjs";

const MAX_JOURNAL_BYTES = 16 << 20;

export function makeBrainBatchId() {
  return `${Date.now().toString(36)}-${crypto.randomBytes(6).toString("hex")}`;
}

export function readPendingBrainJournal(journalFile) {
  try {
    const st = fs.lstatSync(journalFile);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > MAX_JOURNAL_BYTES) return null;
    const raw = fs.readFileSync(journalFile, "utf8");
    const j = JSON.parse(raw);
    if (!isObj(j) || j.v !== 1 || typeof j.batchId !== "string" || !j.batchId) return null;
    if (!Array.isArray(j.usageOps) || !Array.isArray(j.billOps) || !isObj(j.stateMarks)) return null;
    return j;
  } catch {
    return null;
  }
}

function writePendingBrainJournal(journalFile, batch) {
  const payload = JSON.stringify(batch);
  if (Buffer.byteLength(payload, "utf8") > MAX_JOURNAL_BYTES) return false;
  return writeAtomic(journalFile, payload, { mode: 0o600 });
}

export function clearPendingBrainJournal(journalFile) {
  try {
    fs.rmSync(journalFile, { force: true });
  } catch (e) { if (e?.code !== "ENOENT") log(`[agy-journal] 清理已完成日志失败：${e?.message || e}`); }
}

const UNFLUSHED_CAP = 200;
const unflushedUsage = new Set();
const unflushedBill = new Set();

function trackUnflushed(set, key) {
  set.delete(key);
  set.add(key);
  while (set.size > UNFLUSHED_CAP) set.delete(set.values().next().value);
}

/**
 * 可崩溃恢复的三文件（USAGE / BILL / STATE）幂等提交协议（B6-03）：
 * 1. 先原子落盘带 batchId 的提交日志（journal）；
 * 2. USAGE 尚未应用该 batchId 时同步写入增量并记录 lastBrainBatchId，未确认落盘前绝不跳过刷盘；
 * 3. BILL 尚未应用该 batchId 时同步写入增量并记录 lastBrainBatchId，未确认落盘前绝不跳过刷盘；
 * 4. 幂等写入 STATE 去重键/游标/收据并落盘；
 * 5. 清理提交日志。
 * 任意相邻两步之间进程退出或同进程刷盘失败后重试，均按「已应用」与「已落盘」双态跳过已完成部分，零重复记账且零漏刷盘。
 */
export function executeBrainCommitBatch(journalFile, batch, hooks, opts = {}) {
  if (!batch || !batch.batchId) return { ok: false, phase: "invalid" };
  const crashAfter = opts.crashAfter || null;
  const batchKey = `${journalFile}\0${batch.batchId}`;

  if (!opts.skipJournalWrite) {
    if (!writePendingBrainJournal(journalFile, batch)) {
      return { ok: false, phase: "journal", batchId: batch.batchId };
    }
    if (crashAfter === "journal") return { ok: false, phase: "journal", crashedAt: "journal", batchId: batch.batchId };
  }

  if (batch.usageOps.length > 0) {
    const usageApplied = hooks.getUsageBatchId() === batch.batchId;
    const usageFlushed = usageApplied && (hooks.getFlushedUsageBatchId
      ? hooks.getFlushedUsageBatchId() === batch.batchId
      : !unflushedUsage.has(batchKey));
    if (!usageApplied) {
      for (const op of batch.usageOps) hooks.applyUsageOp(op);
      hooks.setUsageBatchId(batch.batchId);
    }
    if (!usageFlushed) {
      if (!hooks.flushUsage()) {
        trackUnflushed(unflushedUsage, batchKey);
        return { ok: false, phase: "usage", batchId: batch.batchId };
      }
      unflushedUsage.delete(batchKey);
      hooks.setFlushedUsageBatchId?.(batch.batchId);
      if (crashAfter === "usage") return { ok: false, phase: "usage", crashedAt: "usage", batchId: batch.batchId };
    }
  }

  if (batch.billOps.length > 0) {
    const billApplied = hooks.getBillBatchId() === batch.batchId;
    const billFlushed = billApplied && (hooks.getFlushedBillBatchId
      ? hooks.getFlushedBillBatchId() === batch.batchId
      : !unflushedBill.has(batchKey));
    if (!billApplied) {
      for (const op of batch.billOps) hooks.applyBillOp(op);
      hooks.setBillBatchId(batch.batchId);
    }
    if (!billFlushed) {
      if (!hooks.flushBill()) {
        trackUnflushed(unflushedBill, batchKey);
        return { ok: false, phase: "bill", batchId: batch.batchId };
      }
      unflushedBill.delete(batchKey);
      hooks.setFlushedBillBatchId?.(batch.batchId);
      if (crashAfter === "bill") return { ok: false, phase: "bill", crashedAt: "bill", batchId: batch.batchId };
    }
  }

  hooks.applyStateMarks(batch.stateMarks);
  if (!hooks.flushState()) return { ok: false, phase: "state", batchId: batch.batchId };
  if (crashAfter === "state") return { ok: false, phase: "state", crashedAt: "state", batchId: batch.batchId };

  clearPendingBrainJournal(journalFile);
  return { ok: true, batchId: batch.batchId };
}
