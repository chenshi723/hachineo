// ─────────────────────────────────────────────────────────────────────
//  codex-usage-rollout.mjs —— Codex Rollout 扫描/补算/EOF 引擎、厂商分类与 L1 账单落盘（L1）
//
//  覆盖：
//    1. 全量无 200 文件上限遍历 ~/.codex/sessions/**/rollout-*.jsonl（拒绝软链）
//    2. 单行解析 session_meta / turn_context / event_msg(token_count)，按单调累计水位拆单轮增量
//    3. OpenAI/Codex cached_input_tokens 扣减（杜绝缓存双计与 O(N^2) 累计双计）
//    4. 四渠道计费分类（codex-chatgpt / codex-openai / codex-relay / codex-custom）与 billAdd
//    5. 增量扫描 / 历史补算 / advanceRolloutCursorsToEof / hasRolloutWithUsage
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import zlib from "node:zlib";
import { CFG, LIVE, log } from "./config.mjs";
import { CODEX_PRESETS, isCodexCustomId } from "./engine-catalog.mjs";
import { isObj, loadState, saveState } from "./statefile.mjs";
import { setUsageLastBrainBatchId, usageAdd } from "./usage-ledger.mjs";
import { MAX_SINGLE_LINE, readLinesChunkedAsync, readLinesChunkedSync, splitUsageTokens } from "./usage-jsonl.mjs";
import {
  applyReceiptDeductions, consumeMatchingReceipt, extractCodexThreadIdFromName, isCursorAtEof,
  isRolloutTruncated, isZstdRolloutPath, listCodexRolloutFiles, makeEmptyCursor, planMatchingReceipt,
  resetCursorForTruncation, resolveCodexSessionsDir, resolveRootSid, shapeCursor, updateCursorFromCtx,
} from "./codex-usage-receipt.mjs";

export {
  extractCodexThreadIdFromName, listCodexRolloutFiles, makeEmptyCursor,
  resolveCodexSessionsDir, resolveRootSid, shapeCursor, updateCursorFromCtx,
};

const BILL_FILE = path.join(CFG.home, "ccapp-billing.json");
const KEEP_MS = 92 * 86400e3;
const MAX_PROBE_CACHE = 4096;

// ── 1. Codex 厂商计费分类与模型归属（67e3c56 不变量 #4） ─────────────

export function classifyCodexProvider(providerId = "", meta = {}) {
  const id = String(providerId || "").trim().toLowerCase();
  const proto = String(meta?.protocol || "").trim().toLowerCase();
  const auth = String(meta?.authType || meta?.auth_type || "").trim().toLowerCase();
  const base = String(meta?.baseUrl || meta?.base_url || "").trim().toLowerCase();
  if (id === "codex-chatgpt" || id === "chatgpt" || id === "oauth") return "codex-chatgpt";
  if (isCodexCustomId(id) || id === "custom") return "codex-custom";
  if (id === "codex-relay" || id === "relay") return "codex-relay";
  if (id === "codex-openai" || id === "openai" || id === "openai-api-key") return "codex-openai";
  if (auth === "chatgpt" || auth === "oauth" || base.includes("chatgpt.com")) return "codex-chatgpt";
  if (meta?.custom) return "codex-custom";
  if (proto === "codex-relay" || id.includes("relay")) return "codex-relay";
  if (base.includes("api.openai.com")) return "codex-openai";
  if (auth === "openai-api-key") return base && !base.includes("openai.com") ? "codex-custom" : "codex-openai";
  if (id && Object.hasOwn(CODEX_PRESETS, id)) return id;
  if (proto === "openai") return "codex-custom";
  if (id && id !== "codex" && id !== "default") return "codex-custom";
  return "codex-chatgpt";
}

export function resolveCodexUsageModel(rawModel, providerId = "", explicitModel = "") {
  const explicit = String(explicitModel || "").trim();
  const raw = String(rawModel || "").trim();
  const pid = providerId ? classifyCodexProvider(providerId) : "";
  if (explicit && (!raw || pid === "codex-openai" || pid === "codex-relay" || pid === "codex-custom")) return explicit;
  return raw || explicit || "codex";
}

// ── 2. L1 账单写入（优先使用 L2 注入 noteTokenDelta，未注入时原子写 ccapp-billing.json） ──

let boundBillSink = null, boundBillGetLastBatchId = null, boundBillSetLastBatchId = null, boundBillFlush = null;

export function bindCodexBillSink(sink, hooks = null) {
  if (sink === null) {
    boundBillSink = boundBillGetLastBatchId = boundBillSetLastBatchId = boundBillFlush = null;
    return;
  }
  if (typeof sink === "function") {
    boundBillSink = sink;
    boundBillGetLastBatchId = typeof hooks?.getLastBatchId === "function" ? hooks.getLastBatchId : null;
    boundBillSetLastBatchId = typeof hooks?.setLastBatchId === "function" ? hooks.setLastBatchId : null;
    boundBillFlush = typeof hooks?.flushBill === "function" ? hooks.flushBill : null;
    return;
  }
  if (isObj(sink)) {
    const addFn = typeof sink.billAdd === "function" ? sink.billAdd : (typeof sink.noteTokenDelta === "function" ? sink.noteTokenDelta : null);
    if (!addFn) throw new TypeError("codex bill sink object must provide billAdd or noteTokenDelta");
    boundBillSink = addFn;
    boundBillGetLastBatchId = typeof sink.getLastBatchId === "function" ? sink.getLastBatchId : (typeof sink.getBillLastBrainBatchId === "function" ? sink.getBillLastBrainBatchId : null);
    boundBillSetLastBatchId = typeof sink.setLastBatchId === "function" ? sink.setLastBatchId : (typeof sink.setBillLastBrainBatchId === "function" ? sink.setBillLastBrainBatchId : null);
    boundBillFlush = typeof sink.flushBill === "function" ? sink.flushBill : null;
    return;
  }
  throw new TypeError("codex bill sink must be a function, sink object, or null");
}

export const flushBoundCodexBill = (force = false) => (typeof boundBillFlush === "function" ? Boolean(boundBillFlush(force)) : true);

export function readBillLastBatchId() {
  if (typeof boundBillGetLastBatchId === "function") return String(boundBillGetLastBatchId() || "");
  return readBillLastBatchIdFromDisk();
}

export function readBillLastBatchIdFromDisk() {
  const data = loadState(BILL_FILE, { shape: (j) => (isObj(j) ? j : undefined), fallback: () => ({}) }).data;
  return typeof data?.__meta?.lastBrainBatchId === "string" ? data.__meta.lastBrainBatchId : "";
}

export function writeBillLastBatchIdToDisk(batchId) {
  if (LIVE === true && typeof boundBillSink !== "function") {
    log("[codex-usage-rollout] ⚠️ LIVE 模式下未绑定 boundBillSink，拒绝直接写 ccapp-billing.json (lastBrainBatchId)");
    return false;
  }
  const next = typeof batchId === "string" ? batchId : "";
  const data = loadState(BILL_FILE, { shape: (j) => (isObj(j) ? { ...j } : undefined), fallback: () => ({}) }).data;
  if (next) data.__meta = { ...(isObj(data.__meta) ? data.__meta : {}), lastBrainBatchId: next };
  else if (isObj(data.__meta)) delete data.__meta.lastBrainBatchId;
  return saveState(BILL_FILE, data, { mode: 0o600, pretty: false });
}

function appendHourlyBillTok(entry, add, tsMs) {
  const t = Number.isFinite(Number(tsMs)) && Number(tsMs) > 0 ? Number(tsMs) : Date.now();
  const hour = Math.floor(t / 3600e3) * 3600e3;
  const cut = Date.now() - KEEP_MS;
  entry.since ||= Date.now();
  entry.spends ||= [];
  entry.spentOld ||= 0;
  entry.tok ||= [];
  entry.tokOld ||= { in: 0, out: 0, cache: 0 };
  if (hour < cut) {
    entry.tokOld.in += add[0]; entry.tokOld.out += add[1]; entry.tokOld.cache += add[2];
    return;
  }
  const tok = entry.tok;
  const last = tok[tok.length - 1];
  if (last && last[0] === hour) {
    last[1] += add[0]; last[2] += add[1]; last[3] += add[2];
  } else if (!last || hour > last[0]) {
    tok.push([hour, add[0], add[1], add[2]]);
  } else {
    let idx = -1, insertAt = 0;
    for (let i = tok.length - 1; i >= 0; i--) {
      if (tok[i][0] === hour) { idx = i; break; }
      if (tok[i][0] < hour) { insertAt = i + 1; break; }
    }
    if (idx >= 0) { tok[idx][1] += add[0]; tok[idx][2] += add[1]; tok[idx][3] += add[2]; }
    else tok.splice(insertAt, 0, [hour, add[0], add[1], add[2]]);
  }
  while (tok.length && tok[0][0] < cut) {
    const x = tok.shift();
    entry.tokOld.in += x[1]; entry.tokOld.out += x[2]; entry.tokOld.cache += x[3];
  }
}

export const canWriteCodexBill = (customBillAdd = null) => (
  typeof customBillAdd === "function" || typeof boundBillSink === "function" || LIVE !== true
);

/** 写入 Codex 账单增量：d.i 为含缓存总输入，d.c 为缓存子集，自动扣减缓存避免双计 */
export function billAdd(providerId, delta, tsMs = Date.now(), opts = {}) {
  if (!delta || typeof delta !== "object") return false;
  const pid = classifyCodexProvider(providerId, opts.providerMeta);
  const rawIn = Math.max(0, Math.floor(Number(delta.i) || 0));
  const out = Math.max(0, Math.floor(Number(delta.o) || 0));
  const rawCache = Math.max(0, Math.floor(Number(delta.c) || 0));
  const cache = rawIn > 0 ? Math.min(rawIn, rawCache) : rawCache;
  const totalIn = Math.max(rawIn, cache);
  const uncachedIn = Math.max(0, totalIn - cache);
  if (uncachedIn + out + cache <= 0) return false;
  const sink = typeof opts.billAdd === "function" ? opts.billAdd : boundBillSink;
  if (sink) return sink(pid, { i: totalIn, o: out, c: cache }, tsMs) !== false;
  if (LIVE === true) {
    log("[codex-usage-rollout] ⚠️ LIVE 模式下未绑定 boundBillSink，拒绝直接写 ccapp-billing.json");
    return false;
  }
  const data = loadState(BILL_FILE, { shape: (j) => (isObj(j) ? { ...j } : undefined), fallback: () => ({}) }).data;
  const entry = isObj(data[pid]) ? { ...data[pid] } : {};
  if (Array.isArray(entry.tok)) entry.tok = entry.tok.map((r) => (Array.isArray(r) ? [...r] : r));
  if (isObj(entry.tokOld)) entry.tokOld = { ...entry.tokOld };
  appendHourlyBillTok(entry, [uncachedIn, out, cache], tsMs);
  data[pid] = entry;
  return saveState(BILL_FILE, data, { mode: 0o600, pretty: false });
}

export function makeCodexBatchId(tsMs = Date.now()) {
  const ms = Number.isFinite(Number(tsMs)) && Number(tsMs) > 0 ? Math.floor(Number(tsMs)) : Date.now();
  return `${ms.toString(36)}-${crypto.randomBytes(4).toString("hex")}`;
}

// ── 3. Rollout 单行解析与游标增量读 ──────────────────────────────────

/** 纯单行解析 Codex rollout JSONL，按单调累计水位拆单轮增量（防 O(N^2) 与缓存双计） */
export function parseCodexRolloutLine(lineStr, lineStartOffset, ctx, st) {
  if (!lineStr || lineStr.length < 10) return null;
  let obj;
  try { obj = JSON.parse(lineStr); } catch { /* 损坏 JSON 行跳过 */ return null; }
  if (!isObj(obj)) return null;
  const topType = typeof obj.type === "string" ? obj.type : "";
  const p = isObj(obj.payload) ? obj.payload : {};
  const tsRaw = obj.timestamp ?? p.timestamp ?? obj.created_at ?? "";
  const parsedTs = typeof tsRaw === "number" ? tsRaw : (tsRaw ? Date.parse(tsRaw) : NaN);
  const tsMs = Number.isFinite(parsedTs) && parsedTs > 0 ? Math.floor(parsedTs) : 0;
  if (!ctx.firstTs && tsMs > 0) ctx.firstTs = tsMs;

  if (topType === "session_meta") {
    const id = String(p.id || obj.id || "").trim();
    if (id) ctx.threadId = id;
    if (p.cwd) ctx.cwd = String(p.cwd);
    const prov = String(p.model_provider || p.provider || p.providerId || "").trim();
    if (prov) ctx.providerId = prov;
    if (p.model) ctx.model = String(p.model).trim();
    const par = String(p.parent_thread_id || p.parentThreadId || p.source?.subagent?.thread_spawn?.parent_thread_id || p.source?.subagent?.parent_thread_id || "").trim();
    if (par && par !== ctx.threadId) ctx.parentId = par;
    return null;
  }
  if (topType === "turn_context") {
    const tid = String(p.turn_id || p.turnId || "").trim();
    if (tid) ctx.turnId = tid;
    if (p.model) ctx.model = String(p.model).trim();
    const prov = String(p.model_provider || p.provider || p.providerId || "").trim();
    if (prov) ctx.providerId = prov;
    if (p.cwd) ctx.cwd = String(p.cwd);
    return null;
  }
  const evType = topType === "event_msg" ? String(p.type || "") : topType;
  if (evType === "task_started" || evType === "turn_started") {
    const tid = String(p.turn_id || p.turnId || obj.turn_id || "").trim();
    if (tid) ctx.turnId = tid;
    const cw = Number(p.model_context_window ?? p.modelContextWindow);
    if (Number.isFinite(cw) && cw > 0) ctx.contextWindow = Math.floor(cw);
    return null;
  }
  if (evType !== "token_count") return null;

  const rl = p.rate_limits || p.rateLimits || obj.rate_limits || obj.rateLimits;
  if (isObj(rl)) ctx.lastRateLimits = rl;
  const info = isObj(p.info) ? p.info : (isObj(obj.info) ? obj.info : p);
  const cw = Number(info.model_context_window ?? info.modelContextWindow ?? p.model_context_window);
  if (Number.isFinite(cw) && cw > 0) ctx.contextWindow = Math.floor(cw);
  const rawModel = String(info.model || p.model || obj.model || ctx.model || "").trim();
  if (rawModel) ctx.model = rawModel;
  const rawProv = String(info.model_provider || p.model_provider || p.provider || obj.model_provider || ctx.providerId || "").trim();
  if (rawProv) ctx.providerId = rawProv;

  const totalRaw = info.total_token_usage || info.totalTokenUsage || p.total_token_usage || p.totalTokenUsage || p.total || null;
  const lastRaw = info.last_token_usage || info.lastTokenUsage || p.last_token_usage || p.lastTokenUsage || p.last || null;
  const directRaw = !totalRaw && !lastRaw ? (info.usage || p.usage || obj.usage || null) : null;

  let dIn = 0, dCache = 0, dOut = 0;
  if (isObj(totalRaw)) {
    const tot = splitUsageTokens(totalRaw);
    const prev = ctx.lastTotal;
    if (prev && tot.totalIn === prev.totalIn && tot.cache === prev.cache && tot.out === prev.out) return null;
    if (prev && tot.totalIn >= prev.totalIn && tot.out >= prev.out) {
      const dTotalIn = tot.totalIn - prev.totalIn;
      dCache = Math.min(dTotalIn, Math.max(0, tot.cache - prev.cache));
      dIn = Math.max(0, dTotalIn - dCache);
      dOut = tot.out - prev.out;
    } else if (isObj(lastRaw)) {
      const last = splitUsageTokens(lastRaw);
      dIn = last.in; dCache = last.cache; dOut = last.out;
    } else {
      dIn = tot.in; dCache = tot.cache; dOut = tot.out;
    }
    ctx.lastTotal = { totalIn: tot.totalIn, cache: tot.cache, out: tot.out };
  } else if (isObj(lastRaw)) {
    const last = splitUsageTokens(lastRaw);
    dIn = last.in; dCache = last.cache; dOut = last.out;
  } else if (isObj(directRaw)) {
    const dir = splitUsageTokens(directRaw);
    dIn = dir.in; dCache = dir.cache; dOut = dir.out;
  } else {
    return null;
  }

  const totalIn = dIn + dCache;
  if (totalIn + dOut <= 0) return null;
  ctx.hasUsage = true;
  const fallbackTs = Math.floor((st && (st.birthtimeMs || st.mtimeMs)) || Date.now());
  return {
    stepKey: `off:${lineStartOffset}`,
    lineStartOffset,
    turnId: ctx.turnId || null,
    threadId: ctx.threadId || null,
    parentId: ctx.parentId || null,
    providerId: ctx.providerId || "",
    model: ctx.model || "codex",
    tsMs: tsMs > 0 ? tsMs : (ctx.firstTs || fallbackTs),
    in: dIn,
    cache: dCache,
    out: dOut,
    totalIn,
    contextWindow: ctx.contextWindow || 0,
    cumulative: Boolean(totalRaw),
    totalAfter: ctx.lastTotal ? { ...ctx.lastTotal } : null,
  };
}

function makeRolloutCtx(cursor, startOffset) {
  const seed = startOffset > 0 && cursor ? cursor : null;
  return {
    threadId: seed?.threadId || "", parentId: seed?.parentId || "", model: seed?.model || "",
    providerId: seed?.providerId || "", firstTs: seed?.firstTs || 0, hasUsage: Boolean(seed?.hasUsage),
    lastTotal: seed?.lastTotal ? { ...seed.lastTotal } : null,
    turnId: seed?.turnId || "", cwd: "", contextWindow: 0, lastRateLimits: null,
  };
}

function tryEmitCompleteTail(buf, n, pos, onLine) {
  if (n <= 0) return pos;
  const raw = buf.subarray(0, n).toString("utf8").trim();
  if (!raw) return pos + n;
  try {
    if (!isObj(JSON.parse(raw))) return pos;
    onLine(raw, pos);
    return pos + n;
  } catch { /* 尾部半行尚未写完时保留游标等待下次续扫 */ return pos; }
}

const MAX_ZSTD_COMPRESSED_BYTES = 32 * 1024 * 1024;
const MAX_ZSTD_DECOMPRESSED_BYTES = 64 * 1024 * 1024;

function readZstdRolloutSteps(fp, st, cursor, startOffset = 0) {
  const fallback = () => ({ steps: [], ctx: makeRolloutCtx(cursor, startOffset), nextOffset: startOffset, decompressedSize: cursor?.decompressedSize || 0, truncated: false });
  if (typeof zlib.zstdDecompressSync !== "function" || st.size <= 0 || st.size > MAX_ZSTD_COMPRESSED_BYTES) return fallback();
  try {
    const out = zlib.zstdDecompressSync(fs.readFileSync(fp), { maxOutputLength: MAX_ZSTD_DECOMPRESSED_BYTES });
    const truncated = (startOffset > 0 && out.length < startOffset) || (cursor?.decompressedSize > 0 && out.length < cursor.decompressedSize);
    const effectiveStart = truncated ? 0 : startOffset;
    const ctx = makeRolloutCtx(null, 0);
    const steps = [];
    let off = 0;
    while (off < out.length) {
      let nl = out.indexOf(10, off);
      if (nl < 0) nl = out.length;
      if (nl - off <= MAX_SINGLE_LINE) {
        const line = out.subarray(off, nl).toString("utf8").replace(/\r$/, "").trim();
        if (line) {
          const step = parseCodexRolloutLine(line, off, ctx, st);
          if (step && off >= effectiveStart) steps.push(step);
        }
      }
      off = nl + 1;
    }
    return { steps, ctx, nextOffset: out.length, decompressedSize: out.length, truncated };
  } catch { /* zstd 损坏或超出解压上限时安全跳过 */
    return fallback();
  }
}

export function readRolloutFileStepsSync(fp, st, cursor, startOffset = 0) {
  if (isZstdRolloutPath(fp)) return readZstdRolloutSteps(fp, st, cursor, startOffset);
  const ctx = makeRolloutCtx(cursor, startOffset);
  const steps = [];
  const handle = (line, off) => { const step = parseCodexRolloutLine(line, off, ctx, st); if (step) steps.push(step); };
  let nextOffset = readLinesChunkedSync(fp, st, startOffset, (line, off, skipped) => {
    if (!skipped && line) handle(line, off);
  }, { includeTrailingEof: false });
  const rem = st.size - nextOffset;
  if (rem > 0 && rem <= MAX_SINGLE_LINE) {
    let fd = null;
    try {
      fd = fs.openSync(fp, "r");
      const buf = Buffer.allocUnsafe(rem);
      nextOffset = tryEmitCompleteTail(buf, fs.readSync(fd, buf, 0, rem, nextOffset), nextOffset, handle);
    } catch { /* 读尾行失败保留安全游标 */ }
    finally { if (fd !== null) try { fs.closeSync(fd); } catch { /* 忽略关闭句柄异常 */ } }
  }
  return { steps, ctx, nextOffset };
}

export async function readRolloutFileStepsAsync(fp, st, cursor, startOffset = 0, { isAborted = null } = {}) {
  if (isZstdRolloutPath(fp)) return readZstdRolloutSteps(fp, st, cursor, startOffset);
  const ctx = makeRolloutCtx(cursor, startOffset);
  const steps = [];
  const handle = (line, off) => { const step = parseCodexRolloutLine(line, off, ctx, st); if (step) steps.push(step); };
  let nextOffset = await readLinesChunkedAsync(fp, st, startOffset, (line, off, skipped) => {
    if (!skipped && line) handle(line, off);
  }, { includeTrailingEof: false, isAborted });
  const rem = st.size - nextOffset;
  if (!isAborted?.() && rem > 0 && rem <= MAX_SINGLE_LINE) {
    let fh = null;
    try {
      fh = await fs.promises.open(fp, "r");
      const buf = Buffer.allocUnsafe(rem);
      const { bytesRead } = await fh.read(buf, 0, rem, nextOffset);
      nextOffset = tryEmitCompleteTail(buf, bytesRead, nextOffset, handle);
    } catch { /* 读尾行失败保留安全游标 */ }
    finally { if (fh !== null) try { await fh.close(); } catch { /* 忽略关闭句柄异常 */ } }
  }
  return { steps, ctx, nextOffset };
}

const probeCache = new Map();

export function probeCodexRolloutFile(fp, st) {
  const cacheKey = `${fp}|${st.size}|${st.mtimeMs}`;
  const hit = probeCache.get(cacheKey);
  if (hit) return hit;
  const { ctx } = readRolloutFileStepsSync(fp, st, null, 0);
  const info = { threadId: ctx.threadId || extractCodexThreadIdFromName(path.basename(fp)), hasUsage: Boolean(ctx.hasUsage) };
  probeCache.set(cacheKey, info);
  if (probeCache.size > MAX_PROBE_CACHE) probeCache.delete(probeCache.keys().next().value);
  return info;
}

// ── 4. 探测、增量扫描/历史补算与 EOF 推进引擎 ─────────────────────────

export function hasRolloutWithUsage(st, convId, cwdOrOpts = null) {
  const id = String(convId || "").trim();
  if (!id) return false;
  const files = listCodexRolloutFiles(isObj(cwdOrOpts) ? cwdOrOpts.sessionsDir : null);
  if (!files.length) return false;
  const idLower = id.toLowerCase();
  const deferred = [];
  for (const fp of files) {
    let fstat;
    try { fstat = fs.lstatSync(fp); } catch { /* 文件瞬时不可见跳过 */ continue; }
    if (fstat.isSymbolicLink() || !fstat.isFile() || fstat.size <= 0) continue;
    const cur = st.fileCursors[fp];
    const baseLower = path.basename(fp).toLowerCase();
    const matchByMeta = (cur?.threadId && cur.threadId.toLowerCase() === idLower) || baseLower.includes(idLower);
    if (!matchByMeta) {
      if (!(cur?.threadId && cur.size === fstat.size && cur.mtimeMs === fstat.mtimeMs)) deferred.push([fp, fstat]);
      continue;
    }
    if (isCursorAtEof(cur, fstat, isZstdRolloutPath(fp))) {
      if (cur.hasUsage) return true;
      continue;
    }
    const probed = probeCodexRolloutFile(fp, fstat);
    if (probed.hasUsage && (probed.threadId.toLowerCase() === idLower || baseLower.includes(idLower))) return true;
  }
  for (const [fp, fstat] of deferred) {
    const probed = probeCodexRolloutFile(fp, fstat);
    if (probed.hasUsage && probed.threadId && probed.threadId.toLowerCase() === idLower) return true;
  }
  return false;
}

export function advanceRolloutCursorsToEof(st, sessionsDir = null) {
  const files = listCodexRolloutFiles(sessionsDir);
  let filesAdvanced = 0;
  for (const fp of files) {
    let fstat;
    try { fstat = fs.lstatSync(fp); } catch { /* 文件瞬时不可见跳过 */ continue; }
    if (fstat.isSymbolicLink() || !fstat.isFile()) continue;
    const cursor = st.fileCursors[fp] || (st.fileCursors[fp] = makeEmptyCursor());
    const isZst = isZstdRolloutPath(fp);
    if (isRolloutTruncated(cursor, fstat, isZst)) resetCursorForTruncation(cursor);
    const { ctx, nextOffset, decompressedSize = 0, truncated = false } = !isCursorAtEof(cursor, fstat, isZst) && fstat.size > 0
      ? readRolloutFileStepsSync(fp, fstat, cursor, cursor.offset)
      : { ctx: cursor, nextOffset: isZst ? (cursor.decompressedSize || cursor.offset) : fstat.size, decompressedSize: cursor.decompressedSize || 0 };
    if (truncated) resetCursorForTruncation(cursor);
    const rawSid = ctx.threadId || cursor.threadId || extractCodexThreadIdFromName(path.basename(fp));
    updateCursorFromCtx(cursor, ctx, nextOffset, fstat, rawSid, isZst ? decompressedSize : 0);
    cursor.clearedOffset = nextOffset;
    cursor.maxUsageOffset = Math.max(cursor.maxUsageOffset, nextOffset - 1);
    cursor.maxBillOffset = Math.max(cursor.maxBillOffset, nextOffset - 1);
    filesAdvanced++;
  }
  return filesAdvanced;
}

export async function runRolloutScanOrImport(st, opts, { markDirty, onRateLimits }) {
  const {
    sessionsDir = null, focusConvs = null, onlyConvs = null, activeProviderMap = null,
    activeModelMap = null, providerId: defaultProvider = "", billAdd: customBillAdd = null,
    setBillLastBatchId = null, isAborted = null, wasCleared = false, cutoff = 0, mode = "scan",
  } = opts;
  const files = listCodexRolloutFiles(sessionsDir);
  if (!files.length) return { ok: true, billRefused: false, convs: 0, files: 0, addedUsageSteps: 0, addedBillSteps: 0 };

  const toSet = (arr) => (Array.isArray(arr) && arr.length ? new Set(arr.map((c) => String(c || "").trim().toLowerCase()).filter(Boolean)) : null);
  const onlySet = toSet(onlyConvs);
  const focusSet = toSet(focusConvs);
  const ordered = focusSet
    ? [...files].sort((a, b) => {
        const hit = (f) => (focusSet.has((st.fileCursors[f]?.threadId || extractCodexThreadIdFromName(path.basename(f))).toLowerCase()) ? 0 : 1);
        return hit(a) - hit(b);
      })
    : files;

  const touchedConvs = new Set();
  let addedUsageSteps = 0, addedBillSteps = 0, billRefused = false, billRefusedLogged = false;

  for (const fp of ordered) {
    if (isAborted?.()) return { ok: false, aborted: true, billRefused, convs: touchedConvs.size, files: files.length, addedUsageSteps, addedBillSteps };
    let fstat;
    try { fstat = fs.lstatSync(fp); } catch { /* 文件已移除跳过 */ continue; }
    if (fstat.isSymbolicLink() || !fstat.isFile() || fstat.size <= 0) continue;

    const cursor = st.fileCursors[fp] || (st.fileCursors[fp] = makeEmptyCursor());
    const isZst = isZstdRolloutPath(fp);
    const nameSid = extractCodexThreadIdFromName(path.basename(fp));
    if (onlySet) {
      const candidate = (cursor.threadId || nameSid).toLowerCase();
      if (!onlySet.has(candidate) && !onlySet.has(String(probeCodexRolloutFile(fp, fstat).threadId || "").toLowerCase())) continue;
    }
    if (isRolloutTruncated(cursor, fstat, isZst)) resetCursorForTruncation(cursor);
    let reimportCleared = mode === "import" && wasCleared && cursor.clearedOffset > 0;
    if (!reimportCleared && isCursorAtEof(cursor, fstat, isZst)) continue;

    let startOffset = reimportCleared ? (cursor.offset < cursor.clearedOffset ? cursor.offset : 0) : cursor.offset;
    const { steps, ctx, nextOffset, decompressedSize = 0, truncated = false } = await readRolloutFileStepsAsync(fp, fstat, cursor, startOffset, { isAborted });
    if (isAborted?.()) return { ok: false, aborted: true, billRefused, convs: touchedConvs.size, files: files.length, addedUsageSteps, addedBillSteps };
    if (truncated) { resetCursorForTruncation(cursor); startOffset = 0; reimportCleared = false; }

    const rawSid = ctx.threadId || cursor.threadId || nameSid || path.basename(fp, isZst ? ".jsonl.zst" : ".jsonl");
    if (ctx.parentId && rawSid && ctx.parentId !== rawSid) st.parents[rawSid] = ctx.parentId;
    if (ctx.lastRateLimits) onRateLimits(ctx.lastRateLimits);

    let firstSkippedOffset = Infinity, skippedStep = null;
    let lastTotalBeforeSkip = startOffset > 0 && cursor.lastTotal ? { ...cursor.lastTotal } : null;

    for (const step of steps) {
      const stepRawSid = step.threadId || rawSid;
      const stepRootSid = resolveRootSid(st, stepRawSid);
      const inClearedWindow = reimportCleared && step.lineStartOffset < cursor.clearedOffset;
      if (mode === "import" && !inClearedWindow && cutoff > 0 && !(step.tsMs < cutoff)) {
        if (step.lineStartOffset < firstSkippedOffset) { firstSkippedOffset = step.lineStartOffset; skippedStep = step; }
        break;
      }
      if (!inClearedWindow && st.ledgerCoveredUntilMs > 0 && step.tsMs <= st.ledgerCoveredUntilMs) {
        if (step.lineStartOffset > cursor.maxUsageOffset) cursor.maxUsageOffset = step.lineStartOffset;
        if (step.lineStartOffset > cursor.maxBillOffset) cursor.maxBillOffset = step.lineStartOffset;
        if (step.totalAfter) lastTotalBeforeSkip = step.totalAfter;
        continue;
      }
      const needBill = step.lineStartOffset > cursor.maxBillOffset;
      const allowUsage = inClearedWindow ? (cutoff <= 0 || step.tsMs < cutoff) : (step.lineStartOffset > cursor.maxUsageOffset);
      if (!needBill && !allowUsage) {
        if (step.totalAfter) lastTotalBeforeSkip = step.totalAfter;
        continue;
      }
      const plan = inClearedWindow
        ? { effStep: step, deductions: [] }
        : (needBill ? planMatchingReceipt(st, stepRawSid, stepRootSid, step) : { effStep: consumeMatchingReceipt(st, stepRawSid, stepRootSid, step, markDirty), deductions: [] });
      const effStep = plan.effStep;
      if (!effStep) {
        applyReceiptDeductions(plan.deductions, markDirty);
        if (step.lineStartOffset > cursor.maxUsageOffset) cursor.maxUsageOffset = step.lineStartOffset;
        if (step.lineStartOffset > cursor.maxBillOffset) cursor.maxBillOffset = step.lineStartOffset;
        if (step.totalAfter) lastTotalBeforeSkip = step.totalAfter;
        continue;
      }
      const rawProv = activeProviderMap?.[stepRawSid] || activeProviderMap?.[stepRootSid] || step.providerId || ctx.providerId || defaultProvider || "";
      const pid = classifyCodexProvider(rawProv);
      const model = resolveCodexUsageModel(step.model || ctx.model || "codex", pid, activeModelMap?.[stepRawSid] || activeModelMap?.[stepRootSid] || "");
      if (needBill) {
        const writable = canWriteCodexBill(customBillAdd);
        const billOk = writable && billAdd(pid, { i: effStep.totalIn, o: effStep.out, c: effStep.cache }, step.tsMs, { billAdd: customBillAdd });
        if (!billOk) {
          if (!billRefusedLogged) { billRefusedLogged = true; log(`[codex-usage-rollout] ⚠️ 账单写入被拒绝，暂停推进游标等待重试 (${writable ? "sink_refused" : "live_sink_unbound"})`); }
          billRefused = true;
          if (step.lineStartOffset < firstSkippedOffset) { firstSkippedOffset = step.lineStartOffset; skippedStep = step; }
          break;
        }
      }
      applyReceiptDeductions(plan.deductions, markDirty);
      if (allowUsage) {
        usageAdd({ i: effStep.totalIn, o: effStep.out, c: effStep.cache }, stepRootSid, model, step.tsMs);
        if (step.lineStartOffset > cursor.maxUsageOffset) cursor.maxUsageOffset = step.lineStartOffset;
        addedUsageSteps++; touchedConvs.add(stepRootSid);
      }
      if (needBill) {
        cursor.maxBillOffset = step.lineStartOffset;
        addedBillSteps++; touchedConvs.add(stepRootSid);
      }
      if (step.totalAfter) lastTotalBeforeSkip = step.totalAfter;
    }
    if (reimportCleared && !(firstSkippedOffset < cursor.clearedOffset)) cursor.clearedOffset = 0;
    const pausedCtx = Number.isFinite(firstSkippedOffset)
      ? { ...ctx, lastTotal: lastTotalBeforeSkip, ...(skippedStep ? { turnId: skippedStep.turnId || "", model: skippedStep.model || ctx.model, providerId: skippedStep.providerId || ctx.providerId } : {}) }
      : ctx;
    const targetOff = Number.isFinite(firstSkippedOffset) ? Math.max(startOffset, firstSkippedOffset) : nextOffset;
    if (targetOff >= cursor.offset) {
      updateCursorFromCtx(cursor, pausedCtx, targetOff, fstat, rawSid, isZst ? decompressedSize : 0);
    }
    markDirty();
  }

  const hasClearedPending = onlySet
    ? Object.values(st.fileCursors).some((c) => c?.clearedOffset > 0)
    : files.some((f) => st.fileCursors[f]?.clearedOffset > 0);
  if (mode === "import" && wasCleared && !hasClearedPending) { st.clearedAt = 0; markDirty(); }
  if (addedUsageSteps > 0 || addedBillSteps > 0) {
    const bid = makeCodexBatchId();
    if (addedUsageSteps > 0) setUsageLastBrainBatchId(bid);
    if (addedBillSteps > 0) {
      const setBatchFn = typeof setBillLastBatchId === "function" ? setBillLastBatchId : boundBillSetLastBatchId;
      if (typeof setBatchFn === "function") setBatchFn(bid);
      else if (typeof customBillAdd !== "function" && typeof boundBillSink !== "function") writeBillLastBatchIdToDisk(bid);
    }
    markDirty();
  }
  return { ok: !billRefused, billRefused, convs: touchedConvs.size, files: files.length, addedUsageSteps, addedBillSteps };
}
