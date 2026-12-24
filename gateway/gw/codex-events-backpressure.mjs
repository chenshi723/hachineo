// ─────────────────────────────────────────────────────────────────────
//  codex-events-backpressure.mjs —— Codex 144Hz 帧合批与输出/Diff 三级背压（L1）
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { redactLiveOutput } from "./codex-guard.mjs";

export const CMD_HEAD_BYTES = 16 * 1024;
export const CMD_TAIL_BYTES = 64 * 1024;
export const CMD_MEM_CAP_BYTES = CMD_HEAD_BYTES + CMD_TAIL_BYTES; // 80 KB
export const DIFF_TIER1_LINES = 500;
export const DIFF_TIER1_BYTES = 100 * 1024;
export const DIFF_TIER2_LINES = 3000;
export const DIFF_TIER2_BYTES = 1024 * 1024;

const BATCHABLE_TYPES = new Set(["text_delta", "thinking_delta", "plan_delta", "tool_update"]);

export function safeStr(v, maxLen = 0) {
  let s = typeof v === "string" ? v : (v == null ? "" : (() => { try { return JSON.stringify(v); } catch { /* 循环对象回退占位 */ return "[unserializable]"; } })());
  if (maxLen > 0 && s.length > maxLen) s = s.slice(0, maxLen);
  return s;
}

/** 144Hz 帧预算合批器：连续文本/思考/命令输出按 7–16ms 合批；控制类事件 0ms 旁路并先 flush */
export function createFrameBatcher(emit, { windowMs = 12, maxBufferedChars = 128 * 1024 } = {}) {
  let curWindowMs = Math.max(7, Math.min(33, Number(windowMs) || 12)), timer = null, bufChars = 0;
  const order = [], pending = new Map();
  const flush = () => {
    if (timer) { clearTimeout(timer); timer = null; }
    if (!order.length) return;
    const keys = order.splice(0);
    bufChars = 0;
    for (const k of keys) { const ev = pending.get(k); pending.delete(k); if (ev) emit(ev); }
  };
  const push = (ev) => {
    if (!ev || typeof ev !== "object" || !ev.type) return;
    if (!BATCHABLE_TYPES.has(ev.type)) { flush(); emit(ev); return; }
    const key = ev.type === "tool_update" ? `tool_update:${ev.id || ""}` : `${ev.type}:${ev.itemId || ""}`;
    const prev = pending.get(key);
    const delta = ev.type === "tool_update" ? String(ev.output || "") : String(ev.text || "");
    if (!delta && !ev.degraded) return;
    if (prev) {
      if (ev.type === "tool_update") {
        prev.output = ev.replace ? delta : (prev.output + delta);
        if (ev.omittedBytes != null) prev.omittedBytes = ev.omittedBytes;
        if (ev.degraded) prev.degraded = true;
        if (ev.logFilePath) prev.logFilePath = ev.logFilePath;
      } else prev.text += delta;
    } else { pending.set(key, { ...ev }); order.push(key); }
    bufChars += delta.length;
    if (bufChars >= maxBufferedChars) { flush(); return; }
    if (!timer) { timer = setTimeout(flush, curWindowMs); timer.unref?.(); }
  };
  return {
    push, flush,
    setWindowMs(ms) { curWindowMs = Math.max(7, Math.min(33, Number(ms) || 12)); },
    get pendingCount() { return pending.size; },
    dispose() { if (timer) { clearTimeout(timer); timer = null; } pending.clear(); order.length = 0; bufChars = 0; },
  };
}

/** 命令输出三级背压：保留 Head 16KB + Tail 64KB（<= 80KB），超限可流式落盘 */
export function applyOutputBackpressure(rec, delta, { logDir = "", threadId = "", alreadyRedacted = false } = {}) {
  const rawChunk = typeof delta === "string" ? delta : safeStr(delta);
  const chunk = alreadyRedacted ? rawChunk : redactLiveOutput(rawChunk);
  if (!chunk) return { output: rec.output || "", omittedBytes: rec.omittedBytes || 0, degraded: !!rec.degraded, logFilePath: rec.logFilePath || null };
  rec.totalBytes = (rec.totalBytes || 0) + Buffer.byteLength(chunk, "utf8");
  if (rec.totalBytes <= CMD_MEM_CAP_BYTES && !rec.degraded) {
    rec.output = (rec.output || "") + chunk; rec.head = rec.output.slice(0, CMD_HEAD_BYTES); rec.tail = rec.output;
    return { output: rec.output, omittedBytes: 0, degraded: false, logFilePath: null };
  }
  if (!rec.degraded) {
    rec.degraded = true;
    const combined = (rec.output || "") + chunk;
    rec.head = combined.slice(0, CMD_HEAD_BYTES); rec.tail = combined.slice(-CMD_TAIL_BYTES);
    if (logDir) {
      try {
        fs.mkdirSync(logDir, { recursive: true });
        rec.logFilePath = path.join(logDir, `${String(threadId || "thr").replace(/[^A-Za-z0-9_-]/g, "_")}_${String(rec.id || "item").replace(/[^A-Za-z0-9_-]/g, "_")}.log`);
        fs.writeFileSync(rec.logFilePath, redactLiveOutput(combined), { mode: 0o600 });
      } catch { /* 落盘日志目录不可写时仅保留内存 Head+Tail */ }
    }
  } else {
    rec.tail = ((rec.tail || "") + chunk).slice(-CMD_TAIL_BYTES);
    if (rec.logFilePath) try { fs.appendFileSync(rec.logFilePath, redactLiveOutput(chunk)); } catch { /* 追加写盘失败不阻断流式展示 */ }
  }
  rec.omittedBytes = Math.max(0, rec.totalBytes - Buffer.byteLength(rec.head || "", "utf8") - Buffer.byteLength(rec.tail || "", "utf8"));
  rec.output = `${rec.head}\n...[omitted ${rec.omittedBytes} bytes]...\n${rec.tail}`;
  return { output: rec.output, omittedBytes: rec.omittedBytes, degraded: true, logFilePath: rec.logFilePath || null };
}

/** 超大 Diff 三级背压降级（Tier 1 全量 / Tier 2 文件折叠摘要 / Tier 3 落盘索引偏移表） */
export function degradeDiffPayload(diffText, { diffDir = "", turnId = "turn" } = {}) {
  const raw = typeof diffText === "string" ? diffText : safeStr(diffText);
  const bytes = Buffer.byteLength(raw, "utf8"), linesArr = raw ? raw.split("\n") : [], lineCount = linesArr.length;
  const files = [];
  let cur = null, offset = 0;
  for (const line of linesArr) {
    const len = Buffer.byteLength(line, "utf8") + 1;
    if (line.startsWith("diff --git ") || line.startsWith("*** Update File: ") || line.startsWith("*** Add File: ") || line.startsWith("*** Delete File: ")) {
      if (cur) { cur.byteLen = Math.max(0, offset - cur.startOffset); files.push(cur); }
      const p = line.startsWith("diff --git ") ? (line.split(/\s+/)[3] || "").replace(/^b\//, "") : line.replace(/^\*\*\* (?:Update|Add|Delete) File:\s*/, "").trim();
      cur = { path: p || "unknown", startOffset: offset, byteLen: 0, added: 0, removed: 0 };
    } else if (cur) {
      if (line.startsWith("+") && !line.startsWith("+++")) cur.added++;
      else if (line.startsWith("-") && !line.startsWith("---")) cur.removed++;
    }
    offset += len;
  }
  if (cur) { cur.byteLen = Math.max(0, bytes - cur.startOffset); files.push(cur); }
  if (lineCount < DIFF_TIER1_LINES && bytes < DIFF_TIER1_BYTES) return { tier: 1, mode: "full", diff: raw, lines: lineCount, bytes, files, patchFilePath: null };
  if (lineCount <= DIFF_TIER2_LINES && bytes <= DIFF_TIER2_BYTES) return { tier: 2, mode: "collapsed_summary", diff: null, preview: linesArr.slice(0, 80).join("\n"), lines: lineCount, bytes, files, patchFilePath: null };
  let patchFilePath = null;
  if (diffDir) {
    try {
      fs.mkdirSync(diffDir, { recursive: true });
      patchFilePath = path.join(diffDir, `${String(turnId || "turn").replace(/[^A-Za-z0-9_-]/g, "_")}.patch`);
      fs.writeFileSync(patchFilePath, redactLiveOutput(raw), { mode: 0o600 });
    } catch { /* 大 Diff 落盘失败时仅保留索引摘要 */ }
  }
  return { tier: 3, mode: "indexed_spill", diff: null, preview: linesArr.slice(0, 40).join("\n"), lines: lineCount, bytes, files, patchFilePath };
}
