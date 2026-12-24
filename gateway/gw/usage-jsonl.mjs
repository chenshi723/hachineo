// ─────────────────────────────────────────────────────────────────────
//  usage-jsonl.mjs —— Claude 兼容 JSONL 与 Brain transcript 纯行解析及分块读取内核
//  说明：严格叶模块（仅依赖 Node 内置 fs），绝不引入 usage / agy-usage / usage-ledger。
//        同步读取（清空建基线 / 实时增量）与异步读取（冷启引导 / 历史补算）外壳分离，
//        共享同一份行识别、模型归一、token 拆解、按首次顺序留最后值及超长行/半行边界。
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";

export const READ_CHUNK = 512 * 1024;
export const MAX_SINGLE_LINE = 16 << 20;
export const ASYNC_YIELD_BYTES = 1 << 20;

const MODEL_SUFFIX_RE = /-(?:tiered-)?(?:xhigh|high|medium|low|none|max)$/;
const CLAUDE_TYPE_RE = /"type"\s*:\s*"(user|assistant)"/;
const CLAUDE_ASST_TYPE_RE = /"type"\s*:\s*"assistant"/;
const UUID_GLOBAL_RE = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/gi;
const UUID_EXACT_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const ENVELOPE_SENDER_RE = /\[Message\][\s\S]*?\bsender=([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\b/i;

/** 仅允许无 USER_INPUT 的子代理会话保留合法 UUID 父会话，自愈清理主会话误标与非 UUID（如 system） */
export function sanitizeEnvelopeParent(raw, convId, firstType, hasUser) {
  if (hasUser || firstType === "USER_INPUT" || typeof raw !== "string") return null;
  const s = raw.trim().toLowerCase();
  if (!UUID_EXACT_RE.test(s)) return null;
  if (convId && s === String(convId).trim().toLowerCase()) return null;
  return s;
}

/** 从 makeBrainBatchId() 的 "<base36Ms>-<hex>" 提取毫秒时间戳（无效返回 0） */
export function parseBrainBatchTsMs(batchId) {
  if (typeof batchId !== "string" || !batchId) return 0;
  const dash = batchId.indexOf("-");
  const head = dash > 0 ? batchId.slice(0, dash) : "";
  if (!/^[0-9a-z]{6,12}$/i.test(head)) return 0;
  const ms = Number.parseInt(head, 36);
  return Number.isSafeInteger(ms) && ms >= 1_577_836_800_000 && ms <= 4_102_444_800_000 ? ms : 0;
}

export function normAgyModel(model) {
  const s = String(model || "").trim();
  if (!s) return "antigravity";
  return s.replace(MODEL_SUFFIX_RE, "") || s;
}

/** 统一拆解单次用量：区分 Anthropic（input 不含 cache_read）与 OpenAI/Codex（input 含 cached_input_tokens） */
export function splitUsageTokens(usage) {
  if (!usage || typeof usage !== "object") return { in: 0, cache: 0, out: 0, reasoning: 0, totalIn: 0 };
  const num = (v) => { const n = Number(v); return Number.isFinite(n) && n > 0 ? Math.floor(n) : 0; };
  const rawIn = num(usage.input_tokens ?? usage.inputTokens ?? usage.prompt_tokens);
  const out = num(usage.output_tokens ?? usage.outputTokens ?? usage.completion_tokens);
  const reasoning = num(usage.reasoning_output_tokens ?? usage.reasoningOutputTokens ?? usage.output_tokens_details?.reasoning_tokens);
  const hasAnthropicCache = usage.cache_read_input_tokens !== undefined || usage.cache_creation_input_tokens !== undefined;
  if (hasAnthropicCache) {
    const cacheCreate = num(usage.cache_creation_input_tokens);
    const cacheRead = num(usage.cache_read_input_tokens);
    const uncachedIn = rawIn + cacheCreate;
    return { in: uncachedIn, cache: cacheRead, out, reasoning, totalIn: uncachedIn + cacheRead };
  }
  const rawCached = num(
    usage.cached_input_tokens
    ?? usage.cachedInputTokens
    ?? usage.input_tokens_details?.cached_tokens
    ?? usage.prompt_tokens_details?.cached_tokens,
  );
  if (rawCached > 0) {
    const cache = rawIn > 0 ? Math.min(rawIn, rawCached) : rawCached;
    const uncachedIn = Math.max(0, rawIn - cache);
    return { in: uncachedIn, cache, out, reasoning, totalIn: uncachedIn + cache };
  }
  return { in: rawIn, cache: 0, out, reasoning, totalIn: rawIn };
}

/** 统一构造单条 assistant 回复的归一化用量记录（input + cache_creation 归入 in，cache_read 单列；自动防 Codex 缓存双计） */
export function buildClaudeTurn(id, tsMs, rawModel, usage) {
  if (!id || !usage || typeof usage !== "object") return null;
  const sp = splitUsageTokens(usage);
  return {
    id,
    tsMs,
    model: normAgyModel(rawModel || ""),
    in: sp.in,
    cache: sp.cache,
    out: sp.out,
  };
}

/** 纯单行解析主会话 ~/.claude/projects/<proj>/<sid>.jsonl 记录 */
export function parseClaudeJsonlLine(line, lineNo = 0) {
  if (!line || line.length < 20 || !CLAUDE_TYPE_RE.test(line)) return null;
  let e;
  try { e = JSON.parse(line); } catch { return null; }
  if (!e || typeof e !== "object" || e.isSidechain || !e.timestamp) return null;
  const tsMs = Date.parse(e.timestamp);
  if (!Number.isFinite(tsMs)) return null;
  const m = e.message || {};
  if (e.type === "user") {
    if (m.role !== "user" || e.isMeta || e.isCompactSummary) return null;
    return {
      kind: "user",
      tsMs,
      uuid: e.uuid || null,
      sessionId: e.sessionId || null,
      userKey: "u:" + (e.uuid || `${tsMs}:${lineNo}`),
      content: m.content,
    };
  }
  if (e.type === "assistant") {
    const rawModel = typeof m.model === "string" ? m.model : "";
    if (rawModel === "<synthetic>") return null;
    const id = m.id || e.uuid || null;
    const hasUsage = !!(m.usage && typeof m.usage === "object");
    const toolIds = [];
    if (Array.isArray(m.content)) {
      for (const c of m.content) {
        if (c && c.type === "tool_use" && c.id) toolIds.push(c.id);
      }
    }
    const turn = hasUsage && id ? buildClaudeTurn(id, tsMs, rawModel, m.usage) : null;
    return {
      kind: "assistant",
      tsMs,
      id,
      rawModel,
      model: normAgyModel(rawModel),
      sessionId: e.sessionId || null,
      hasUsage,
      turn,
      toolIds,
    };
  }
  return null;
}

/** 纯单行解析子代理 <sid>/subagents/*.jsonl（保留 isSidechain，只提取 token，不计提问/轮数/工具） */
export function parseClaudeSubagentLine(line) {
  if (!line || line.length < 20 || !CLAUDE_ASST_TYPE_RE.test(line)) return null;
  let e;
  try { e = JSON.parse(line); } catch { return null; }
  if (!e || typeof e !== "object" || e.type !== "assistant" || !e.timestamp) return null;
  const m = e.message || {};
  if (!m.id || !m.usage || typeof m.usage !== "object" || !m.model || m.model === "<synthetic>") return null;
  const tsMs = Date.parse(e.timestamp);
  if (!Number.isFinite(tsMs)) return null;
  return {
    kind: "subagent",
    tsMs,
    id: m.id,
    rawModel: m.model,
    model: normAgyModel(m.model),
    sessionId: e.sessionId || null,
    turn: buildClaudeTurn(m.id, tsMs, m.model, m.usage),
  };
}

/** 按首次出现顺序去重，同 id 保留最后一次到达的完整快照 */
export function createClaudeTurnCollector() {
  const seen = new Map();
  const order = [];
  return {
    add(turn) {
      if (!turn || !turn.id) return false;
      if (!seen.has(turn.id)) order.push(turn.id);
      seen.set(turn.id, turn);
      return true;
    },
    toArray() {
      return order.map((k) => seen.get(k));
    },
    get size() {
      return order.length;
    },
  };
}

export function createClaudeJsonlCollector({ cutoff = 0, collectOldKeys = false } = {}) {
  const turns = createClaudeTurnCollector();
  const oldKeys = collectOldKeys ? [] : null;
  let lineNo = 0;
  const onLine = (line, _off, skipped) => {
    lineNo++;
    if (skipped || !line) return;
    const rec = parseClaudeJsonlLine(line, lineNo);
    if (!rec) return;
    if (rec.kind === "assistant" && rec.hasUsage) {
      if (rec.turn) {
        turns.add(rec.turn);
        if (oldKeys && rec.tsMs < cutoff) oldKeys.push("a:" + rec.turn.id);
      }
      if (oldKeys && rec.tsMs < cutoff && rec.toolIds.length) {
        for (const tid of rec.toolIds) oldKeys.push("tl:" + tid);
      }
    } else if (oldKeys && rec.kind === "user" && rec.tsMs < cutoff) {
      oldKeys.push(rec.userKey);
    }
  };
  return {
    onLine,
    result: () => ({ turns: turns.toArray(), oldKeys: oldKeys || [] }),
  };
}

/** 纯单行解析 brain/<cid>/.system_generated/logs/transcript.jsonl */
export function parseBrainTranscriptLine(lineStr, lineStartOffset, convId, conv, st) {
  const convLower = convId.toLowerCase();
  UUID_GLOBAL_RE.lastIndex = 0;
  let um;
  while ((um = UUID_GLOBAL_RE.exec(lineStr)) !== null) {
    const u = um[0].toLowerCase();
    if (u !== convLower && conv.refs.length < 300 && !conv.refs.includes(u)) {
      conv.refs.push(u);
    }
  }
  let obj;
  try {
    obj = JSON.parse(lineStr);
  } catch {
    return null;
  }
  if (!obj || typeof obj !== "object" || Array.isArray(obj)) return null;
  const t = typeof obj.type === "string" ? obj.type : "";
  const tsRaw = obj.created_at || obj.timestamp || "";
  const parsedTs = tsRaw ? Date.parse(tsRaw) : NaN;
  const tsMs = Number.isFinite(parsedTs) && parsedTs > 0 ? Math.floor(parsedTs) : 0;
  if (!conv.firstTs && tsMs > 0) conv.firstTs = tsMs;
  if (lineStartOffset === 0 && !conv.firstType && t) conv.firstType = t;
  if (t === "USER_INPUT") {
    conv.hasUser = true;
    conv.envelopeParent = null;
  }
  if (obj.model) conv.lastModel = String(obj.model);

  if (!conv.hasUser && conv.firstType !== "USER_INPUT"
    && (t === "SYSTEM_MESSAGE" || obj.source === "SYSTEM" || obj.source === "SYSTEM_MESSAGE")
    && !conv.envelopeParent) {
    const txt = typeof obj.content === "string" ? obj.content : lineStr;
    const em = ENVELOPE_SENDER_RE.exec(txt);
    if (em && em[1] && em[1].toLowerCase() !== convLower) {
      conv.envelopeParent = em[1].toLowerCase();
    }
  }

  if (t !== "PLANNER_RESPONSE" && t !== "CHECKPOINT") return null;
  const inRaw = Math.max(0, Math.floor(Number(obj.input_tokens) || 0));
  const cacheR = Math.max(0, Math.floor(Number(obj.cache_read_tokens) || 0));
  const outT = Math.max(0, Math.floor(Number(obj.output_tokens) || 0));
  if (inRaw + cacheR + outT <= 0) return null;

  const rawIdx = obj.step_index;
  const hasNumIdx = rawIdx !== undefined && rawIdx !== null && rawIdx !== ""
    && Number.isInteger(Number(rawIdx)) && Number(rawIdx) >= 0;
  const stepKey = hasNumIdx ? Number(rawIdx) : `off:${lineStartOffset}`;
  const fallbackTs = Math.floor((st && (st.birthtimeMs || st.mtimeMs)) || Date.now());
  const effTs = tsMs > 0 ? tsMs : (conv.firstTs || fallbackTs);
  const model = normAgyModel(obj.model || conv.lastModel || "antigravity");
  return {
    stepIndex: hasNumIdx ? Number(rawIdx) : null,
    stepKey,
    lineStartOffset,
    type: t,
    tsMs: effTs,
    model,
    in: inRaw,
    cache: cacheR,
    out: outT,
  };
}

function emitCompleteChunkLines(buf, lastNl, baseOffset, onLine) {
  let lineStart = 0;
  while (lineStart <= lastNl) {
    const nl = buf.indexOf(0x0a, lineStart);
    if (nl < 0 || nl > lastNl) break;
    const lineEnd = nl > lineStart && buf[nl - 1] === 0x0d ? nl - 1 : nl;
    if (lineEnd > lineStart) {
      onLine(buf.subarray(lineStart, lineEnd).toString("utf8"), baseOffset + lineStart, false);
    }
    lineStart = nl + 1;
  }
}

function createLongLineAccum(lineStartOffset, firstSlice, maxSingleLine) {
  let total = firstSlice.length;
  let tooBig = total > maxSingleLine;
  const parts = tooBig ? [] : [firstSlice];
  const emitParts = (onLine) => {
    let lineStr = Buffer.concat(parts).toString("utf8");
    if (lineStr.endsWith("\r")) lineStr = lineStr.slice(0, -1);
    if (lineStr) onLine(lineStr, lineStartOffset, false);
  };
  return {
    feed(nb, nn, cursor, onLine) {
      const nl = nb.indexOf(0x0a, 0);
      if (nl >= 0 && nl < nn) {
        if (!tooBig && total + nl <= maxSingleLine) {
          parts.push(nb.subarray(0, nl));
          emitParts(onLine);
        } else {
          onLine(null, lineStartOffset, true);
        }
        return { foundNl: true, nextPos: cursor + nl + 1 };
      }
      total += nn;
      if (!tooBig && total <= maxSingleLine) parts.push(nb.subarray(0, nn));
      else { tooBig = true; parts.length = 0; }
      return { foundNl: false, nextCursor: cursor + nn };
    },
    flushEof(onLine) {
      if (!tooBig && total <= maxSingleLine) emitParts(onLine);
      else onLine(null, lineStartOffset, true);
    },
  };
}

function emitTrailingShortChunk(buf, n, pos, maxSingleLine, onLine) {
  if (n > maxSingleLine) {
    onLine(null, pos, true);
    return;
  }
  const lineEnd = n > 0 && buf[n - 1] === 0x0d ? n - 1 : n;
  if (lineEnd > 0) onLine(buf.subarray(0, lineEnd).toString("utf8"), pos, false);
}

/** 同步分块读行：专供清空建基线与实时增量扫描（零 await） */
export function readLinesChunkedSync(tpath, st, startOffset, onLine, {
  includeTrailingEof = false,
  readChunk = READ_CHUNK,
  maxSingleLine = MAX_SINGLE_LINE,
} = {}) {
  let fd = null;
  let pos = startOffset;
  try {
    fd = fs.openSync(tpath, "r");
    while (pos < st.size) {
      const len = Math.min(readChunk, st.size - pos);
      const buf = Buffer.allocUnsafe(len);
      const n = fs.readSync(fd, buf, 0, len, pos);
      if (n <= 0) break;
      const lastNl = buf.lastIndexOf(0x0a, n - 1);
      if (lastNl >= 0) {
        emitCompleteChunkLines(buf, lastNl, pos, onLine);
        pos += lastNl + 1;
        continue;
      }
      if (pos + n >= st.size && n < readChunk) {
        if (includeTrailingEof) {
          emitTrailingShortChunk(buf, n, pos, maxSingleLine, onLine);
          pos += n;
        }
        break;
      }
      const accum = createLongLineAccum(pos, buf.subarray(0, n), maxSingleLine);
      let cursor = pos + n;
      let foundNl = false;
      while (cursor < st.size) {
        const nextLen = Math.min(readChunk, st.size - cursor);
        const nb = Buffer.allocUnsafe(nextLen);
        const nn = fs.readSync(fd, nb, 0, nextLen, cursor);
        if (nn <= 0) break;
        const step = accum.feed(nb, nn, cursor, onLine);
        if (step.foundNl) {
          pos = step.nextPos;
          foundNl = true;
          break;
        }
        cursor = step.nextCursor;
      }
      if (!foundNl) {
        if (includeTrailingEof) {
          accum.flushEof(onLine);
          pos = cursor;
        }
        break;
      }
    }
  } finally {
    if (fd !== null) try { fs.closeSync(fd); } catch { /* 清理阶段关闭句柄忽略失败 */ }
  }
  return pos;
}

/** 异步分块读行：专供冷启引导与历史补算循环（定期让出事件循环，支持中途取消） */
export async function readLinesChunkedAsync(tpath, st, startOffset, onLine, {
  includeTrailingEof = false,
  isAborted = null,
  yieldEveryBytes = ASYNC_YIELD_BYTES,
  readChunk = READ_CHUNK,
  maxSingleLine = MAX_SINGLE_LINE,
} = {}) {
  let fh = null;
  let pos = startOffset;
  let sinceYield = 0;
  const maybeYield = async (bytes) => {
    sinceYield += bytes;
    if (sinceYield >= yieldEveryBytes) {
      sinceYield = 0;
      await new Promise((r) => setImmediate(r));
    }
  };
  try {
    fh = await fs.promises.open(tpath, "r");
    while (pos < st.size) {
      if (isAborted?.()) return pos;
      const len = Math.min(readChunk, st.size - pos);
      const buf = Buffer.allocUnsafe(len);
      const { bytesRead: n } = await fh.read(buf, 0, len, pos);
      if (n <= 0) break;
      const lastNl = buf.lastIndexOf(0x0a, n - 1);
      if (lastNl >= 0) {
        emitCompleteChunkLines(buf, lastNl, pos, onLine);
        pos += lastNl + 1;
        await maybeYield(n);
        continue;
      }
      if (pos + n >= st.size && n < readChunk) {
        if (includeTrailingEof) {
          emitTrailingShortChunk(buf, n, pos, maxSingleLine, onLine);
          pos += n;
        }
        break;
      }
      const accum = createLongLineAccum(pos, buf.subarray(0, n), maxSingleLine);
      let cursor = pos + n;
      let foundNl = false;
      await maybeYield(n);
      while (cursor < st.size) {
        if (isAborted?.()) return pos;
        const nextLen = Math.min(readChunk, st.size - cursor);
        const nb = Buffer.allocUnsafe(nextLen);
        const { bytesRead: nn } = await fh.read(nb, 0, nextLen, cursor);
        if (nn <= 0) break;
        const step = accum.feed(nb, nn, cursor, onLine);
        if (step.foundNl) {
          pos = step.nextPos;
          foundNl = true;
          await maybeYield(nn);
          break;
        }
        cursor = step.nextCursor;
        await maybeYield(nn);
      }
      if (!foundNl) {
        if (includeTrailingEof) {
          accum.flushEof(onLine);
          pos = cursor;
        }
        break;
      }
    }
  } finally {
    if (fh !== null) try { await fh.close(); } catch { /* 清理阶段关闭句柄忽略失败 */ }
  }
  return pos;
}

export function readTranscriptRangeSync(tpath, st, startOffset, onLine, opts = {}) {
  return readLinesChunkedSync(tpath, st, startOffset, (line, off) => {
    if (line !== null) onLine(line, off);
  }, { ...opts, includeTrailingEof: false });
}

export function readTranscriptRangeAsync(tpath, st, startOffset, onLine, opts = {}) {
  return readLinesChunkedAsync(tpath, st, startOffset, (line, off) => {
    if (line !== null) onLine(line, off);
  }, { ...opts, includeTrailingEof: false });
}

export function readClaudeJsonlSync(filePath, opts = {}) {
  try {
    const st = fs.lstatSync(filePath);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0) return { turns: [], oldKeys: [] };
    const col = createClaudeJsonlCollector(opts);
    readLinesChunkedSync(filePath, st, 0, col.onLine, {
      ...opts,
      includeTrailingEof: true,
    });
    return col.result();
  } catch {
    return { turns: [], oldKeys: [] };
  }
}

export async function readClaudeJsonlAsync(filePath, opts = {}) {
  try {
    const st = fs.lstatSync(filePath);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0) return { turns: [], oldKeys: [] };
    const col = createClaudeJsonlCollector(opts);
    await readLinesChunkedAsync(filePath, st, 0, col.onLine, {
      ...opts,
      includeTrailingEof: true,
      isAborted: opts.isAborted || null,
    });
    return col.result();
  } catch {
    return { turns: [], oldKeys: [] };
  }
}

/** 异步遍历单个兼容 JSONL 文件的全部物理行（含 EOF 尾行、跳过超长行、拒绝软链与非普通文件） */
export async function readClaudeFileLinesAsync(filePath, onLine, opts = {}) {
  try {
    const st = fs.lstatSync(filePath);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0) return false;
    await readLinesChunkedAsync(filePath, st, 0, onLine, {
      ...opts,
      includeTrailingEof: true,
      isAborted: opts.isAborted || null,
    });
    return true;
  } catch {
    return false;
  }
}
