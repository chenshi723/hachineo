// ─────────────────────────────────────────────────────────────────────
//  codex-proxy-transport.mjs —— 本地代理传输辅助：并发槽、背压排空、TTL 缓存与安全 Happy Eyeballs（L1，codex 引擎族）
// ─────────────────────────────────────────────────────────────────────
import http from "node:http";
import https from "node:https";
import zlib from "node:zlib";
import { OPENAI_MODEL_RE, normalizeMaxConcurrency, redactKey, resolveAndPinHost, sha256TimingSafeEqual } from "./provider-util.mjs";
import { BadRequest, HttpError, rememberModelReasoning, stepDownReasoningEffort } from "./codex-proxy-codec.mjs";
import { buildPayloadTooLargeBody, createBoundedLru, createTtlCache, describeUpstreamError } from "./codex-proxy-budget.mjs";
export { createBoundedLru, createTtlCache, describeUpstreamError, stepDownReasoningEffort };

export const DEFAULT_MAX_QUEUE = 32;
export const DEFAULT_FALLBACK_TTL_MS = 10 * 60 * 1000;
export const DEFAULT_HAPPY_EYEBALLS_TIMEOUT_MS = 250;
export const MAX_ERR_BODY_BYTES = 8192;

export function isReasoningEffortValueRejection(status, errText) {
  if (status !== 400 && status !== 422) return false;
  const raw = String(errText || "");
  const t = raw.toLowerCase();
  if (!/reasoning[_-]?effort|reasoning\.effort/.test(t)) return false;
  if (/unknown\s+(?:parameter|field|argument)|unrecognized\s+(?:parameter|field)|extra\s+inputs/.test(t)) return false;
  return /must\s+be|allowed\s+values|enum|one\s+of|invalid\s+value|unsupported\s+value|not\s+a\s+valid/.test(t)
    || (/\b(?:persistent|ultra|max|xhigh|high)\b/.test(t) && (/invalid|unsupported|not\s+supported|not\s+allowed|does\s+not\s+support/.test(t) || /不支持|无效|非法|不允许/.test(raw)));
}

export function isReasoningEffortRejection(status, errText) {
  if (status !== 400 && status !== 422) return false;
  const raw = String(errText || "");
  const t = raw.toLowerCase();
  return /reasoning[_-]?effort|reasoning\b/.test(t) &&
    (/unknown|unsupported|unrecognized|invalid|not\s+supported|does\s+not\s+support|not\s+permitted|extra\s+inputs|unexpected|not\s+allowed|must\s+be|allowed\s+values|enum|one\s+of|invalidparameter|bad_request/.test(t)
      || /不支持|无效|非法|不允许|未识别|参数错误/.test(raw));
}

export function isReasoningSummaryRejection(status, errText) {
  if (status !== 400 && status !== 422) return false;
  const raw = String(errText || "");
  const t = raw.toLowerCase();
  if (/reasoning\.summary|reasoning_summary/.test(t)) return true;
  if (/summar(?:y|ies)/.test(t) && (/reasoning|unsupported|unknown|invalid|unrecognized|not\s+allowed|not\s+permitted|verified/.test(t) || /不支持|无效|未识别/.test(raw))) return true;
  return /\bverified\b/.test(t) && /reasoning|summar(?:y|ies)|organization/.test(t);
}

export function isResponsesRouteUnsupported(status, errText) {
  const raw = String(errText || "");
  const t = raw.toLowerCase();
  if (/model_not_found|response_not_found|invalid_api_key|authentication|unauthorized|forbidden|rate_limit|insufficient_quota|context_length_exceeded|model\b[^.\n]{0,30}\bnot\s+found/.test(t)) {
    return false;
  }
  if (status === 404 || status === 405 || status === 501) return true;
  if (status !== 400 && status !== 422 && status !== 500 && status !== 502) return false;
  return /(?:responses?\b|\/v1\/responses|wire_api)[^.\n]{0,60}(?:not\s+support|unsupport|not\s+implement|not\s+availab|invalid|unknown|disabl|fail)/.test(t)
    || /(?:not\s+support|does\s+not\s+support|unsupport|not\s+implement|only\s+support|unknown\s+endpoint|invalid\s+url|convert_request_failed|no\s+available\s+channel)[^.\n]{0,60}(?:responses?\b|\/v1\/responses|chat\/completions|chat\s+completions|endpoint|route|wire_api|protocol|channel)/.test(t)
    || /convert_request_failed|unsupported_api|responses_not_supported|endpoint_not_supported|unknown_endpoint/.test(t)
    || /(?:不支持|暂不支持|未实现|仅支持)[^。\n]{0,40}(?:responses?|\/v1\/responses|chat\/completions|chat\s*接口|协议|接口|渠道|端点)/i.test(raw)
    || /(?:responses?|\/v1\/responses)[^。\n]{0,30}(?:不支持|暂不支持|未实现|不可用)/i.test(raw);
}

/** Chat Completions 400/422 多轮参数降级：逐项剔除上游不接受的可选字段或补齐缺失 reasoning_content */
export function fallbackCodexChatBody(body, status, errText, opts = {}) {
  if ((status !== 400 && status !== 422) || !body || typeof body !== "object") return null;
  const raw = String(errText || "");
  const t = raw.toLowerCase();
  if ((body.reasoning_effort !== undefined || body.reasoning !== undefined) && isReasoningEffortRejection(status, raw)) {
    const next = { ...body };
    const valueOnly = isReasoningEffortValueRejection(status, raw);
    const curVal = String(body.reasoning_effort ?? body.reasoning?.effort ?? "").toLowerCase();
    const lowered = valueOnly ? stepDownReasoningEffort(curVal) : null;
    if (valueOnly && lowered) {
      if (next.reasoning_effort !== undefined) next.reasoning_effort = lowered;
      if (next.reasoning && typeof next.reasoning === "object") next.reasoning = { ...next.reasoning, effort: lowered };
      return { body: next, tag: "downgrade_reasoning_effort", cacheEffort: false, cacheParam: `effort:${curVal}` };
    }
    delete next.reasoning_effort; delete next.reasoning;
    return { body: next, tag: "drop_reasoning_effort", cacheEffort: !valueOnly, cacheParam: valueOnly && curVal ? `effort:${curVal}` : "effort" };
  }
  if (Array.isArray(body.tools) && body.tools.some((x) => x?.function?.strict !== undefined)
      && /strict|additionalproperties|unknown\s+field|extra\s+inputs/.test(t)) {
    const next = { ...body, tools: body.tools.map((x) => (x?.function ? { ...x, function: Object.fromEntries(Object.entries(x.function).filter(([k]) => k !== "strict")) } : x)) };
    return { body: next, tag: "drop_tool_strict", cacheParam: "tool_strict" };
  }
  if (body.max_tokens !== undefined && /max_completion_tokens/.test(t)) {
    const next = { ...body, max_completion_tokens: body.max_tokens };
    delete next.max_tokens;
    return { body: next, tag: "max_completion_tokens" };
  }
  if (body.max_tokens !== undefined && /max_tokens/.test(t)
      && (/range|exceed|limit|valid|must\s+be|less\s+than|between|invalid|maximum/.test(t) || /最大|范围|超出|超过|无效|不支持/.test(raw))) {
    const next = { ...body };
    if (Number(body.max_tokens) > 8192) next.max_tokens = 8192;
    else delete next.max_tokens;
    return { body: next, tag: "clamp_max_tokens" };
  }
  if (body.stream_options !== undefined && /stream_options|include_usage/.test(t)) {
    const next = { ...body };
    delete next.stream_options;
    return { body: next, tag: "drop_stream_options" };
  }
  if (body.parallel_tool_calls !== undefined && /parallel_tool_calls/.test(t)) {
    const next = { ...body };
    delete next.parallel_tool_calls;
    return { body: next, tag: "drop_parallel_tool_calls" };
  }
  if ((body.temperature !== undefined && /temperature/.test(t)) || (body.top_p !== undefined && /top_p/.test(t))) {
    const next = { ...body };
    if (/temperature/.test(t)) delete next.temperature;
    if (/top_p/.test(t)) delete next.top_p;
    return { body: next, tag: "drop_sampling" };
  }
  if (Array.isArray(body.messages)
      && body.messages.some((m) => m?.role === "assistant" && Array.isArray(m.tool_calls) && m.tool_calls.length > 0 && m.reasoning_content === undefined)
      && (/missing[^.\n]{0,40}reasoning_content|reasoning_content[^.\n]{0,40}(?:missing|required|must\s+be|cannot\s+be\s+(?:null|empty|omitted)|is\s+not\s+set)|must\s+(?:include|contain|provide)[^.\n]{0,30}reasoning_content/.test(t)
        || /(?:缺少|缺失|必须(?:包含|提供|填写)|不能为空)[^。\n]{0,20}reasoning_content|reasoning_content[^。\n]{0,20}(?:缺少|缺失|必填|必须|不能为空)/.test(raw))) {
    const next = {
      ...body,
      messages: body.messages.map((m) => (m?.role === "assistant" && Array.isArray(m.tool_calls) && m.tool_calls.length > 0 && m.reasoning_content === undefined
        ? { ...m, reasoning_content: "" } : m)),
    };
    if (body.model && opts?.deferRemember !== true) rememberModelReasoning(opts?.providerId || "", body.model);
    return { body: next, tag: "inject_reasoning_content", rememberedReasoning: true };
  }
  if (Array.isArray(body.messages) && body.messages.some((m) => m?.reasoning_content !== undefined)
      && /reasoning_content/.test(t)
      && (/unknown|unsupported|unrecognized|invalid|not\s+permitted|extra\s+inputs|unexpected|not\s+allowed/.test(t) || /不支持|无效|非法/.test(raw))) {
    const next = { ...body, messages: body.messages.map((m) => (m && "reasoning_content" in m ? Object.fromEntries(Object.entries(m).filter(([k]) => k !== "reasoning_content")) : m)) };
    return { body: next, tag: "drop_reasoning_content" };
  }
  return null;
}

export function stripResponsesReasoningSummaryParam(reqJson) {
  if (!reqJson || typeof reqJson !== "object" || !reqJson.reasoning || typeof reqJson.reasoning !== "object" || reqJson.reasoning.summary === undefined) return null;
  const nextReasoning = { ...reqJson.reasoning };
  delete nextReasoning.summary;
  const next = { ...reqJson };
  if (Object.keys(nextReasoning).length > 0) next.reasoning = nextReasoning;
  else delete next.reasoning;
  return next;
}

export function applyCachedResponsesReasoning(reqJson, { stripAll = false, stripSummary = false, hasRejectedEffort = null } = {}) {
  if (!reqJson || typeof reqJson !== "object" || reqJson.reasoning === undefined) return reqJson;
  if (stripAll) return stripResponsesReasoningParam(reqJson) || reqJson;
  let out = stripSummary ? (stripResponsesReasoningSummaryParam(reqJson) || reqJson) : reqJson;
  if (typeof hasRejectedEffort === "function" && typeof out?.reasoning?.effort === "string" && out.reasoning.effort.trim()) {
    const orig = out.reasoning.effort.trim().toLowerCase();
    let eff = orig, guard = 0;
    while (eff && hasRejectedEffort(eff) && guard++ < 8) eff = stepDownReasoningEffort(eff);
    if (!eff) return stripResponsesReasoningParam(out) || out;
    if (eff !== orig) out = { ...out, reasoning: { ...out.reasoning, effort: eff } };
  }
  return out;
}

export function downgradeResponsesReasoningEffort(reqJson) {
  if (!reqJson || typeof reqJson !== "object" || !reqJson.reasoning || typeof reqJson.reasoning !== "object") return null;
  const curVal = String(reqJson.reasoning.effort || "").trim().toLowerCase();
  const lowered = stepDownReasoningEffort(curVal);
  if (!lowered) return null;
  return {
    body: { ...reqJson, reasoning: { ...reqJson.reasoning, effort: lowered } },
    rejectedEffort: curVal,
    nextEffort: lowered,
  };
}

export function stripResponsesReasoningParam(reqJson) {
  if (!reqJson || typeof reqJson !== "object" || reqJson.reasoning === undefined) return null;
  const next = { ...reqJson };
  delete next.reasoning;
  return next;
}

export function sendJson(res, status, body, extraHeaders = {}) {
  if (res.destroyed || res.writableEnded) return;
  res.writeHead(status, {
    "content-type": "application/json; charset=utf-8",
    "cache-control": "no-store",
    "x-content-type-options": "nosniff",
    ...extraHeaders,
  });
  res.end(JSON.stringify(body));
}

export function makePayloadTooLargeHttpError({ message = "Request body exceeds size limit.", limitBytes = 0, actualBytes = 0, source = "local_proxy" } = {}) {
  const err = new HttpError(413, message, "payload_too_large");
  err.limitBytes = Math.max(0, Math.floor(Number(limitBytes) || 0));
  err.actualBytes = Math.max(0, Math.floor(Number(actualBytes) || 0));
  err.source = source === "upstream_413" ? "upstream_413" : "local_proxy";
  return err;
}

export function sendPayloadTooLargeResponse(req, res, { source = "local_proxy", limitBytes = 0, actualBytes = 0, message = "" } = {}) {
  if (!res || res.destroyed || res.writableEnded) return;
  const body = buildPayloadTooLargeBody({ source, limitBytes, actualBytes, message });
  // 适度异步排空少量在途请求体（不缓存字节），让写端来得及读到结构化 HTTP 413 而非直接 EPIPE
  if (req && !req.complete && !req.destroyed) {
    let drained = 0;
    const MAX_DRAIN = 256 * 1024;
    const onData = (chunk) => {
      drained += chunk?.length || 0;
      if (drained >= MAX_DRAIN) { req.off("data", onData); req.pause?.(); }
    };
    req.on("data", onData);
    req.resume?.();
    const timer = setTimeout(() => { req.off("data", onData); req.pause?.(); }, 25);
    timer.unref?.();
    res.once("finish", () => { clearTimeout(timer); req.off("data", onData); });
  }
  sendJson(res, 413, body, { connection: "close" });
}

export function sendUpstreamErrorJson(res, status, errText, upRes, extraMeta = {}) {
  const extra = upRes?.headers?.["retry-after"] ? { "retry-after": upRes.headers["retry-after"] } : {};
  if (status === 413) {
    let parsedMsg = "";
    try {
      const p = JSON.parse(errText);
      parsedMsg = String(p?.error?.message ?? p?.message ?? "").trim();
    } catch { /* 非 JSON 上游 413 错误体按原文本保留 */ }
    sendJson(res, 413, buildPayloadTooLargeBody({
      source: "upstream_413",
      limitBytes: extraMeta.limitBytes || 0,
      actualBytes: extraMeta.actualBytes || 0,
      message: parsedMsg || errText || "Upstream rejected request with 413 Payload Too Large.",
    }), extra);
    return;
  }
  try { sendJson(res, status, JSON.parse(errText), extra); }
  catch { sendJson(res, status, { error: { type: "upstream_error", message: errText || `Upstream HTTP ${status}` } }, extra); }
}

export async function readRedactedError(upRes, signal, apiKey, entry) {
  const { stream, cleanup } = wrapUpstreamDecompress(upRes);
  try {
    const buf = await readBoundedStream(stream, MAX_ERR_BODY_BYTES, signal, () => {
      if (entry) entry.lastActivityAt = Date.now();
    });
    return redactKey(buf.toString("utf8"), apiKey);
  } catch { /* 读取上游错误体失败时按原状态码兜底 */
    return "";
  } finally { cleanup(); }
}

export async function waitResponseFinish(res) {
  if (!res || res.destroyed || res.writableFinished || !res.headersSent) return;
  if (!res.writableEnded) { try { res.end(); } catch { /* 结束响应流失败可忽略 */ return; } }
  if (res.writableFinished || res.destroyed) return;
  await new Promise((resolve) => {
    const done = () => { res.off("finish", done); res.off("close", done); res.off("error", done); resolve(); };
    res.once("finish", done); res.once("close", done); res.once("error", done);
  });
}

export function createSlotLimiter(initialMax, maxQueue = DEFAULT_MAX_QUEUE) {
  let maxActive = normalizeMaxConcurrency(initialMax), active = 0, closed = false;
  const queue = [];
  const makeRelease = () => {
    let done = false;
    return () => { if (!done) { done = true; if (active > 0) active--; pump(); } };
  };
  const pump = () => {
    while (!closed && active < maxActive && queue.length > 0) {
      const w = queue.shift();
      if (w.settled) continue;
      w.settled = true;
      if (w.signal && w.onAbort) w.signal.removeEventListener("abort", w.onAbort);
      if (w.signal?.aborted) continue;
      active++;
      w.resolve(makeRelease());
    }
  };
  return {
    acquire(signal) {
      if (closed) return Promise.reject(new HttpError(503, "Local codex proxy is closed.", "proxy_closed"));
      if (signal?.aborted) return Promise.reject(new Error("aborted"));
      if (active < maxActive && queue.length === 0) { active++; return Promise.resolve(makeRelease()); }
      if (queue.length >= maxQueue) return Promise.reject(new HttpError(429, "Local codex proxy queue is full.", "rate_limit_exceeded"));
      return new Promise((resolve, reject) => {
        const w = { settled: false, signal, onAbort: null, resolve, reject };
        w.onAbort = () => {
          if (w.settled) return;
          w.settled = true;
          const idx = queue.indexOf(w);
          if (idx >= 0) queue.splice(idx, 1);
          reject(new Error("aborted"));
        };
        if (signal) signal.addEventListener("abort", w.onAbort, { once: true });
        queue.push(w);
      });
    },
    setMaxActive(n) { maxActive = normalizeMaxConcurrency(n); pump(); return maxActive; },
    close() {
      if (closed) return;
      closed = true;
      for (const w of queue.splice(0)) {
        if (w.settled) continue;
        w.settled = true;
        if (w.signal && w.onAbort) w.signal.removeEventListener("abort", w.onAbort);
        w.reject(new HttpError(503, "Local codex proxy closed.", "proxy_closed"));
      }
    },
    stats() { return { active, queued: queue.length, maxActive, maxQueue, closed }; },
  };
}

/** 恒定时间校验 Authorization: Bearer <token> 或 Basic <base64(user:token)> */
export function verifyLocalAuth(req, expectedToken, basicUser) {
  const raw = req.headers.authorization;
  if (typeof raw !== "string" || !raw.trim()) return false;
  const sp = raw.indexOf(" ");
  if (sp <= 0) return false;
  const scheme = raw.slice(0, sp).toLowerCase(), value = raw.slice(sp + 1).trim();
  if (!value) return false;
  if (scheme === "bearer") return sha256TimingSafeEqual(value, expectedToken);
  if (scheme !== "basic") return false;
  let decoded;
  try { decoded = Buffer.from(value, "base64").toString("utf8"); } catch { return false; }
  const colon = decoded.indexOf(":");
  const passOk = sha256TimingSafeEqual(colon >= 0 ? decoded.slice(colon + 1) : decoded, expectedToken);
  return sha256TimingSafeEqual(decoded, `${basicUser}:${expectedToken}`) || passOk;
}

/** 安全等待写背压排空：竞态 drain / close / error / finish / abort，绝不因客户端断连永久挂起 */
export function waitForDrain(res, signal) {
  if (!res || res.destroyed || res.writableEnded || res.writableFinished || signal?.aborted) {
    return Promise.resolve(false);
  }
  return new Promise((resolve) => {
    let settled = false;
    const finish = (canContinue) => {
      if (settled) return;
      settled = true;
      res.off("drain", onDrain);
      res.off("close", onStop);
      res.off("error", onStop);
      res.off("finish", onStop);
      if (signal) signal.removeEventListener("abort", onStop);
      resolve(canContinue);
    };
    const onDrain = () => finish(true);
    const onStop = () => finish(false);
    res.once("drain", onDrain);
    res.once("close", onStop);
    res.once("error", onStop);
    res.once("finish", onStop);
    if (signal) signal.addEventListener("abort", onStop, { once: true });
  });
}

export function createDecompressor(encodingHeader) {
  const enc = String(encodingHeader || "").split(",")[0].trim().toLowerCase();
  if (!enc || enc === "identity") return null;
  if (enc === "zstd") return zlib.createZstdDecompress();
  if (enc === "gzip" || enc === "x-gzip") return zlib.createGunzip();
  if (enc === "deflate") return zlib.createInflate();
  if (enc === "br") return zlib.createBrotliDecompress();
  throw new HttpError(415, `Unsupported Content-Encoding: ${enc}`, "unsupported_encoding");
}

export function readBoundedStream(stream, maxBytes, signal, onChunk = null, budget = null) {
  if (signal?.aborted) return Promise.reject(new Error("aborted"));
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0, settled = false;
    const cleanup = (pauseStream) => {
      stream.off("data", onData); stream.off("end", onEnd); stream.off("error", onErr);
      stream.off("aborted", onAbort); stream.off("close", onAbort);
      signal?.removeEventListener("abort", onAbort);
      if (pauseStream) stream.pause?.();
    };
    const finish = (fn, v, pauseStream = false) => {
      if (settled) return;
      settled = true; cleanup(pauseStream); fn(v);
    };
    const onAbort = () => finish(reject, new Error("aborted"), false);
    const onErr = (e) => finish(reject, e, false);
    const onEnd = () => finish(resolve, Buffer.concat(chunks, size), false);
    const onData = (raw) => {
      if (signal?.aborted) { onAbort(); return; }
      if (onChunk) onChunk();
      const buf = Buffer.isBuffer(raw) ? raw : Buffer.from(raw);
      size += buf.length;
      if (size > maxBytes) {
        finish(reject, makePayloadTooLargeHttpError({ message: "Payload too large.", limitBytes: maxBytes, actualBytes: size, source: "local_proxy" }), true);
        return;
      }
      if (budget?.trackIncremental && budget.lease && size > budget.reservedInitial) {
        const delta = size - Math.max(budget.reservedInitial, size - buf.length);
        if (delta > 0 && !budget.lease.addBytes(delta)) {
          finish(reject, makePayloadTooLargeHttpError({ message: "In-flight request byte budget exceeded.", limitBytes: maxBytes, actualBytes: size, source: "local_proxy" }), true);
          return;
        }
      }
      chunks.push(buf);
    };
    signal?.addEventListener("abort", onAbort, { once: true });
    stream.on("data", onData); stream.once("end", onEnd); stream.once("error", onErr);
    stream.once("aborted", onAbort); stream.once("close", onAbort);
    stream.resume?.();
  });
}

export async function readRequestBuffer(req, maxBytes, signal, budget = null) {
  const declared = Number(req.headers["content-length"]);
  if (Number.isFinite(declared) && declared > maxBytes) {
    throw makePayloadTooLargeHttpError({ message: "Request body exceeds size limit.", limitBytes: maxBytes, actualBytes: declared, source: "local_proxy" });
  }
  let rawBuf = await readBoundedStream(req, maxBytes, signal, null, budget);
  const dec = createDecompressor(req.headers["content-encoding"]);
  if (!dec) return rawBuf;
  return new Promise((resolve, reject) => {
    const out = [];
    let outBytes = 0, settled = false;
    const fail = (err) => { if (!settled) { settled = true; rawBuf = null; dec.destroy(); reject(err); } };
    dec.on("data", (c) => {
      outBytes += c.length;
      if (outBytes > maxBytes) {
        fail(makePayloadTooLargeHttpError({
          message: "Decompressed request body exceeds size limit.",
          limitBytes: maxBytes,
          actualBytes: outBytes,
          source: "local_proxy",
        }));
        return;
      }
      out.push(c);
    });
    dec.on("end", () => { if (!settled) { settled = true; rawBuf = null; resolve(Buffer.concat(out, outBytes)); } });
    dec.on("error", (err) => fail(new BadRequest(`Failed to decompress request body: ${err.message}`)));
    dec.end(rawBuf);
  });
}

export function wrapUpstreamDecompress(upRes) {
  const dec = createDecompressor(upRes.headers["content-encoding"]);
  if (!dec) return { stream: upRes, cleanup: () => { if (!upRes.destroyed) upRes.destroy(); } };
  upRes.on("error", (e) => { if (!dec.destroyed) dec.destroy(e); });
  dec.on("error", () => { if (!upRes.destroyed) upRes.destroy(); });
  upRes.pipe(dec);
  return {
    stream: dec,
    cleanup: () => { if (!dec.destroyed) dec.destroy(); if (!upRes.destroyed) upRes.destroy(); },
  };
}

export function destroyFreeSockets(agent) {
  if (!agent?.freeSockets) return 0;
  let n = 0;
  for (const list of Object.values(agent.freeSockets)) {
    for (const sock of list || []) { n++; try { sock.destroy(); } catch { /* 销毁空闲连接异常可忽略 */ } }
  }
  return n;
}

/** 经单次 DNS Pinning + 纯安全集合 Happy Eyeballs 发起上游 POST（绝不二次 DNS 解析） */
export async function callUpstreamPinned({
  targetUrl, headers, bodyBuf, stopCtrl, allowLoopback, lookupFn, blockList,
  agents, poolGen, inFlight, happyEyeballsTimeoutMs = DEFAULT_HAPPY_EYEBALLS_TIMEOUT_MS,
}) {
  const isHttps = targetUrl.protocol === "https:";
  const pinned = await resolveAndPinHost(targetUrl.hostname, {
    allowLoopback,
    allowTunFakeIp: isHttps,
    lookupFn,
    blockList,
  });
  const client = isHttps ? https : http;
  const agent = isHttps ? agents.httpsAgent : agents.httpAgent;
  const multi = pinned.addresses.length > 1;
  const attemptTimeout = Number.isInteger(happyEyeballsTimeoutMs) && happyEyeballsTimeoutMs >= 10
    ? happyEyeballsTimeoutMs : DEFAULT_HAPPY_EYEBALLS_TIMEOUT_MS;

  return new Promise((resolve, reject) => {
    let settled = false, cleaned = false;
    const entry = {
      gen: poolGen, req: null, res: null, lastActivityAt: Date.now(),
      abortUpstream: () => {
        const e = Object.assign(new Error("Pool reset: stalled socket"), { code: "ECONNRESET" });
        try { entry.req?.destroy(e); } catch { /* 忽略销毁异常 */ }
        try { entry.res?.destroy(e); } catch { /* 忽略销毁异常 */ }
      },
      abortAll: () => {
        stopCtrl.abort();
        entry.abortUpstream();
      },
    };
    const onAbort = () => { entry.abortUpstream(); };
    const cleanupEntry = () => {
      if (cleaned) return;
      cleaned = true;
      inFlight.delete(entry);
      stopCtrl.signal.removeEventListener("abort", onAbort);
    };
    inFlight.add(entry);
    stopCtrl.signal.addEventListener("abort", onAbort, { once: true });

    const reqOpts = {
      hostname: targetUrl.hostname.replace(/^\[|\]$/g, ""),
      port: targetUrl.port || (isHttps ? 443 : 80),
      path: targetUrl.pathname + targetUrl.search,
      method: "POST",
      agent,
      lookup: pinned.lookup,
      ...(multi
        ? { autoSelectFamily: true, autoSelectFamilyAttemptTimeout: attemptTimeout }
        : { family: pinned.family, autoSelectFamily: false }),
      signal: stopCtrl.signal,
      headers: { ...headers, "content-length": bodyBuf.length },
      ...(isHttps ? { servername: pinned.hostname, rejectUnauthorized: true } : {}),
    };
    const upReq = client.request(reqOpts, (upRes) => {
      entry.res = upRes;
      entry.lastActivityAt = Date.now();
      upRes.once("end", cleanupEntry);
      upRes.once("close", cleanupEntry);
      upRes.on("error", cleanupEntry);
      if (!settled) { settled = true; resolve({ res: upRes, entry, cleanupEntry }); }
    });
    entry.req = upReq;
    upReq.on("error", (err) => { cleanupEntry(); if (!settled) { settled = true; reject(err); } });
    upReq.end(bodyBuf);
  });
}

export function collectProxyModels(opts) {
  const out = [], seen = new Set();
  const add = (raw) => {
    const id = typeof raw === "string" ? raw.trim() : "";
    if (id && !seen.has(id) && OPENAI_MODEL_RE.test(id)) { seen.add(id); out.push(id); }
  };
  add(opts.model); add(opts.defaultModel); add(opts.fastModel);
  for (const m of opts.models || []) add(typeof m === "string" ? m : m?.id);
  for (const m of opts.extraModels || []) add(typeof m === "string" ? m : m?.id);
  return out;
}

export function resolveProxyProviderId(p) {
  if (typeof p === "string" && p.trim()) return p.trim();
  if (p && typeof p === "object" && typeof p.id === "string" && p.id.trim()) return p.id.trim();
  return "default";
}

export function makeProxyAgentPair(maxConcurrency, trustedCas = []) {
  const baseOpts = { keepAlive: true, keepAliveMsecs: 15_000, maxSockets: Math.max(16, maxConcurrency), maxFreeSockets: 6, scheduling: "lifo" };
  const httpAgent = new http.Agent(baseOpts);
  const httpsAgent = new https.Agent({ ...baseOpts, rejectUnauthorized: true, minVersion: "TLSv1.2", ...(trustedCas.length > 0 ? { ca: trustedCas } : {}) });
  for (const ag of [httpAgent, httpsAgent]) ag.on("free", (s) => { try { s.unref?.(); } catch { /* 忽略已关套接字 unref 异常 */ } });
  return { httpAgent, httpsAgent };
}

export function destroyAgentPair(pair) {
  if (!pair) return;
  try { pair.httpAgent?.destroy(); } catch { /* 清理 HTTP Agent 失败可忽略 */ }
  try { pair.httpsAgent?.destroy(); } catch { /* 清理 HTTPS Agent 失败可忽略 */ }
}

export function closeHttpServerSafe(server, graceful = false) {
  return new Promise((resolve) => {
    let settled = false, forceTimer = null;
    const done = () => { if (!settled) { settled = true; clearTimeout(forceTimer); resolve(); } };
    if (graceful) {
      try { server.closeIdleConnections?.(); } catch { /* 清理空闲连接失败可忽略 */ }
      forceTimer = setTimeout(() => { try { server.closeAllConnections?.(); } catch { /* 强关残留连接失败可忽略 */ } }, 300);
      forceTimer.unref?.();
    } else {
      try { server.closeAllConnections?.(); } catch { /* 清理旧连接失败可忽略 */ }
    }
    server.close(done);
  });
}
