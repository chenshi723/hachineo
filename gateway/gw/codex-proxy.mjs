// ─────────────────────────────────────────────────────────────────────
//  codex-proxy.mjs —— 防 SSRF + Responses↔Chat 本地回环代理（L1，codex 引擎族）
//  · 仅监听 127.0.0.1:0，Authorization Basic/Bearer 经 SHA-256 恒定时间比对；
//  · 出站经 SSRF BlockList + DNS Pinning + Happy Eyeballs + Android Conscrypt APEX 互斥 CA；
//  · 支持同厂商多模型共享端口、并发冷启单飞合并、代际优雅排空（drain）与 /responses/compact。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import http from "node:http";
import { log } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import {
  DEFAULT_OPENAI_MAX_CONCURRENCY, MAX_OPENAI_MAX_CONCURRENCY, MIN_OPENAI_MAX_CONCURRENCY, OPENAI_MODEL_RE,
  chatUrl, createSsrfBlockList, loadAndroidTrustedCas, modelsUrlOf, normalizeBase,
  normalizeMaxConcurrency, parseMaxConcurrency, redactKey, responsesCompactUrl, responsesUrl,
} from "./provider-util.mjs";
import {
  BadRequest, HttpError, chatJsonToResponsesJson, createResponsesSseTermTracker, formatSseEvent,
  isCompletedResponsesJson, rememberModelReasoning, responsesToChatRequest, sanitizeUpstreamHeaders,
  translateChatStreamToResponses,
} from "./codex-proxy-codec.mjs";
import {
  DEFAULT_FALLBACK_TTL_MS, DEFAULT_HAPPY_EYEBALLS_TIMEOUT_MS, DEFAULT_MAX_QUEUE,
  applyCachedResponsesReasoning, callUpstreamPinned, closeHttpServerSafe, collectProxyModels, createBoundedLru,
  createSlotLimiter, createTtlCache, describeUpstreamError, destroyAgentPair, destroyFreeSockets,
  downgradeResponsesReasoningEffort, fallbackCodexChatBody, isReasoningEffortRejection,
  isReasoningEffortValueRejection, isReasoningSummaryRejection, isResponsesRouteUnsupported,
  makePayloadTooLargeHttpError, makeProxyAgentPair, readBoundedStream, readRedactedError, readRequestBuffer,
  resolveProxyProviderId, sendJson, sendPayloadTooLargeResponse, sendUpstreamErrorJson,
  stripResponsesReasoningParam, stripResponsesReasoningSummaryParam, verifyLocalAuth, waitForDrain,
  waitResponseFinish, wrapUpstreamDecompress,
} from "./codex-proxy-transport.mjs";
import { handleCompactRequest } from "./codex-proxy-compact.mjs";
import {
  DEFAULT_GLOBAL_INFLIGHT_BUDGET_BYTES, clearProxy413Ledger, createByteBudget, recordProxy413Rejection,
  recordProxyRequestMetrics, resolveProxyBodyLimits,
} from "./codex-proxy-budget.mjs";

export {
  DEFAULT_OPENAI_MAX_CONCURRENCY, MAX_OPENAI_MAX_CONCURRENCY, MIN_OPENAI_MAX_CONCURRENCY, OPENAI_MODEL_RE,
  chatUrl, modelsUrlOf, normalizeBase, normalizeMaxConcurrency, parseMaxConcurrency, redactKey,
  responsesCompactUrl, responsesUrl,
};

const LOCAL_HOST = "127.0.0.1";
const DEFAULT_UPSTREAM_TIMEOUT_MS = 10 * 60 * 1000, DEFAULT_RESET_WINDOW_MS = 2_000, DEFAULT_DRAIN_TIMEOUT_MS = 30_000;
const ACTIVE_PROXIES = new Set(), DRAINING_INGRESSES = new Set(), INGRESSES = new Map(), INGRESS_INFLIGHT = new Map();
const GLOBAL_BYTE_BUDGET = createByteBudget(DEFAULT_GLOBAL_INFLIGHT_BUDGET_BYTES);
const RESPONSES_FALLBACK_CACHE = createTtlCache(DEFAULT_FALLBACK_TTL_MS);
const COMPACT_FALLBACK_CACHE = createTtlCache(DEFAULT_FALLBACK_TTL_MS);
const UNSUPPORTED_EFFORT_CACHE = createTtlCache(DEFAULT_FALLBACK_TTL_MS);

export function clearResponsesFallbackCache(baseUrl = "") {
  if (!baseUrl) { RESPONSES_FALLBACK_CACHE.clear(); COMPACT_FALLBACK_CACHE.clear(); UNSUPPORTED_EFFORT_CACHE.clear(); return; }
  let norm = String(baseUrl).trim();
  try { norm = normalizeBase(norm); } catch { /* 保留原始键继续尝试清理 */ }
  for (const cache of [RESPONSES_FALLBACK_CACHE, COMPACT_FALLBACK_CACHE, UNSUPPORTED_EFFORT_CACHE]) { cache.delete(norm); cache.deleteByPrefix(`${norm}::`); }
}

/** 创建独立防 SSRF & Responses↔Chat 本地回环代理服务器 */
export async function createCodexProxyServer(opts = {}) {
  const baseUrl = normalizeBase(opts.baseUrl || opts.upstreamBaseUrl);
  const apiKey = String(opts.apiKey || "").trim();
  const wireApi = opts.wireApi === "responses" ? "responses" : "chat";
  const allowLoopback = opts.allowLoopback === true;
  const { maxBodyBytes, maxCompactBodyBytes, maxUpstreamRespBytes, maxInflightBytes } = resolveProxyBodyLimits(opts);
  const ownBudget = Boolean(opts.maxInflightBytes || opts.byteBudget === false || maxInflightBytes > DEFAULT_GLOBAL_INFLIGHT_BUDGET_BYTES);
  const byteBudget = opts.byteBudget || (ownBudget ? createByteBudget(maxInflightBytes) : GLOBAL_BYTE_BUDGET);
  const upstreamTimeoutMs = Number.isInteger(opts.upstreamTimeoutMs) && opts.upstreamTimeoutMs > 0 ? opts.upstreamTimeoutMs : DEFAULT_UPSTREAM_TIMEOUT_MS;
  const defaultResetWindowMs = Number.isInteger(opts.resetWindowMs) && opts.resetWindowMs >= 0 ? opts.resetWindowMs : DEFAULT_RESET_WINDOW_MS;
  const defaultDrainTimeoutMs = Number.isInteger(opts.drainTimeoutMs) && opts.drainTimeoutMs > 0 ? opts.drainTimeoutMs : DEFAULT_DRAIN_TIMEOUT_MS;
  const fallbackTtlMs = Number.isFinite(opts.fallbackTtlMs) && opts.fallbackTtlMs > 0 ? opts.fallbackTtlMs : DEFAULT_FALLBACK_TTL_MS;
  const happyEyeballsTimeoutMs = Number.isInteger(opts.happyEyeballsTimeoutMs) && opts.happyEyeballsTimeoutMs >= 10
    ? opts.happyEyeballsTimeoutMs : DEFAULT_HAPPY_EYEBALLS_TIMEOUT_MS;
  const token = typeof opts.token === "string" && opts.token.length >= 16 ? opts.token : crypto.randomBytes(32).toString("hex");
  const basicUser = typeof opts.basicUser === "string" && opts.basicUser ? opts.basicUser : "codex";
  const blockList = createSsrfBlockList({ allowLoopback });
  const trustedCas = Array.isArray(opts.ca) ? opts.ca : loadAndroidTrustedCas(opts.caOpts || {});

  const authTag = apiKey ? crypto.createHash("sha256").update(apiKey).digest("hex").slice(0, 8) : "nokey";
  const state = {
    providerId: typeof opts.providerId === "string" ? opts.providerId.trim() : "",
    baseUrl, apiKey, wireApi, fallbackTtlMs,
    cacheEpoch: `${typeof opts.providerId === "string" ? opts.providerId.trim() : "anon"}:${authTag}:${wireApi}:${opts.reasoningMode || "openai_chat"}:${opts.allowDeveloperRole === true ? 1 : 0}`,
    model: typeof opts.model === "string" ? opts.model.trim() : (typeof opts.defaultModel === "string" ? opts.defaultModel.trim() : ""),
    models: collectProxyModels(opts), maxConcurrency: normalizeMaxConcurrency(opts.maxConcurrency),
    reasoningMode: opts.reasoningMode || "openai_chat", allowDeveloperRole: opts.allowDeveloperRole === true,
    fallbackToChatOn404: opts.fallbackToChatOn404 === true,
    allowLocalCompactFallback: opts.allowLocalCompactFallback === true,
  };

  const limiter = createSlotLimiter(state.maxConcurrency, opts.maxQueue ?? DEFAULT_MAX_QUEUE);
  const callReasoningLru = createBoundedLru(256);
  const inFlight = new Set(), resetTimers = new Set(), retiringAgents = new Set();
  let poolGen = 1, closed = false, draining = false, activeRequests = 0;
  let drainPromise = null, drainTimer = null, onDrained = null;

  const makeAgentPair = () => makeProxyAgentPair(state.maxConcurrency, trustedCas);
  let agents = makeAgentPair();

  const callUpstream = (targetUrl, headers, bodyBuf, stopCtrl) => callUpstreamPinned({
    targetUrl, headers, bodyBuf, stopCtrl, allowLoopback, lookupFn: opts.lookupFn, blockList,
    agents, poolGen, inFlight, happyEyeballsTimeoutMs,
  });

  const checkDrained = () => { if (draining && activeRequests === 0 && !closed && onDrained) { const fn = onDrained; onDrained = null; fn(); } };

  const readRedactedErr = (upRes, signal, entry) => readRedactedError(upRes, signal, state.apiKey, entry);

  async function handleResponsesPassthrough(req, res, reqJson, reqModel, stopCtrl, signal, reqBytes = 0) {
    const targetUrl = new URL(responsesUrl(state.baseUrl));
    const scope = `${state.baseUrl}::${state.cacheEpoch}::responses::${reqModel}`, effortKey = `${scope}::effort`, summaryKey = `${scope}::summary`, routeKey = `${scope}::route`;
    const headers = sanitizeUpstreamHeaders(req.headers, state.apiKey, { wireApi: "responses", stream: reqJson?.stream !== false });
    let sentBody = applyCachedResponsesReasoning(reqJson, {
      stripAll: UNSUPPORTED_EFFORT_CACHE.has(effortKey),
      stripSummary: UNSUPPORTED_EFFORT_CACHE.has(summaryKey),
      hasRejectedEffort: (v) => UNSUPPORTED_EFFORT_CACHE.has(`${scope}::effort:${v}`),
    });
    let { res: upRes, entry } = await callUpstream(targetUrl, headers, Buffer.from(JSON.stringify(sentBody), "utf8"), stopCtrl);
    let upStatus = upRes.statusCode || 502, cachedErr = null;
    const pendingNegs = [];

    for (let round = 0; round < 5 && (upStatus === 400 || upStatus === 422) && sentBody?.reasoning !== undefined; round++) {
      cachedErr = await readRedactedErr(upRes, signal, entry);
      let retryBody = null;
      if (sentBody.reasoning?.summary !== undefined && isReasoningSummaryRejection(upStatus, cachedErr)) {
        pendingNegs.push(summaryKey); retryBody = stripResponsesReasoningSummaryParam(sentBody);
      } else if (isReasoningEffortValueRejection(upStatus, cachedErr)) {
        const down = downgradeResponsesReasoningEffort(sentBody);
        const curEff = String(sentBody.reasoning?.effort || "").trim().toLowerCase();
        pendingNegs.push(down ? `${scope}::effort:${down.rejectedEffort}` : (curEff ? `${scope}::effort:${curEff}` : effortKey));
        retryBody = down ? down.body : stripResponsesReasoningParam(sentBody);
      } else if (isReasoningEffortRejection(upStatus, cachedErr)) {
        pendingNegs.push(effortKey); retryBody = stripResponsesReasoningParam(sentBody);
      }
      if (!retryBody) break;
      sentBody = retryBody;
      ({ res: upRes, entry } = await callUpstream(targetUrl, headers, Buffer.from(JSON.stringify(sentBody), "utf8"), stopCtrl));
      upStatus = upRes.statusCode || 502; cachedErr = null;
    }

    if (upStatus === 413) {
      const errText = cachedErr !== null ? cachedErr : await readRedactedErr(upRes, signal, entry);
      recordProxy413Rejection({ port, providerId: state.providerId, source: "upstream_413", actualBytes: reqBytes, message: errText });
      sendUpstreamErrorJson(res, 413, errText, upRes, { actualBytes: reqBytes }); return { handled: true };
    }
    if (state.fallbackToChatOn404 && (upStatus === 400 || upStatus === 404 || upStatus === 405 || upStatus === 422 || upStatus === 500 || upStatus === 501 || upStatus === 502)) {
      const errText = cachedErr !== null ? cachedErr : await readRedactedErr(upRes, signal, entry);
      if (isResponsesRouteUnsupported(upStatus, errText)) {
        log(`[codex-proxy] 上游 /v1/responses 返回 HTTP ${upStatus}，尝试切换 Chat Completions 转译 (${targetUrl.host})`);
        return { handled: false, routeNegKey: routeKey };
      }
      sendUpstreamErrorJson(res, upStatus, errText, upRes); return { handled: true };
    }
    if (cachedErr !== null) { sendUpstreamErrorJson(res, upStatus, cachedErr, upRes); return { handled: true }; }

    const { stream, cleanup } = wrapUpstreamDecompress(upRes);
    const outHeaders = {
      "content-type": upRes.headers["content-type"] || (reqJson?.stream !== false ? "text/event-stream; charset=utf-8" : "application/json; charset=utf-8"),
      "cache-control": "no-store", "x-content-type-options": "nosniff",
      ...(draining ? { connection: "close" } : {}),
      ...(upRes.headers["retry-after"] ? { "retry-after": upRes.headers["retry-after"] } : {}),
    };
    try {
      if (reqJson?.stream === false && upStatus >= 200 && upStatus < 300 && pendingNegs.length > 0) {
        const buf = await readBoundedStream(stream, maxUpstreamRespBytes, signal, () => { entry.lastActivityAt = Date.now(); });
        let parsed;
        try { parsed = JSON.parse(buf.toString("utf8")); } catch { throw new HttpError(502, "Upstream returned invalid JSON.", "bad_gateway"); }
        if (isCompletedResponsesJson(parsed)) {
          for (const k of pendingNegs) UNSUPPORTED_EFFORT_CACHE.add(k, state.fallbackTtlMs);
        }
        res.writeHead(upStatus, outHeaders); res.end(buf); return { handled: true };
      }
      res.writeHead(upStatus, outHeaders);
      res.socket?.setNoDelay?.(true);
      let aborted = false;
      const term = pendingNegs.length ? createResponsesSseTermTracker() : null;
      for await (const chunk of stream) {
        if (signal.aborted || res.destroyed || res.writableEnded) { aborted = true; stopCtrl.abort(); entry.abortUpstream(); break; }
        entry.lastActivityAt = Date.now();
        if (term) term.push(chunk);
        if (!res.write(chunk) && !(await waitForDrain(res, signal))) { aborted = true; stopCtrl.abort(); entry.abortUpstream(); break; }
      }
      if (!res.writableEnded && !res.destroyed) res.end();
      if (term) term.finish();
      if (!aborted && upStatus >= 200 && upStatus < 300 && term?.canCommit()) {
        for (const k of pendingNegs) UNSUPPORTED_EFFORT_CACHE.add(k, state.fallbackTtlMs);
      }
    } finally { cleanup(); }
    return { handled: true };
  }

  async function handleChatTranslation(req, res, reqJson, reqModel, stopCtrl, signal, routeNegKey = "", reqBytes = 0) {
    const provTag = state.providerId || state.baseUrl;
    const scope = `${state.baseUrl}::${state.cacheEpoch}::chat::${reqModel}`, effortKey = `${scope}::effort`, strictKey = `${scope}::tool_strict`;
    const translated = responsesToChatRequest(reqJson, {
      defaultModel: state.model, reasoningMode: state.reasoningMode, allowDeveloperRole: state.allowDeveloperRole,
      stripReasoningEffort: UNSUPPORTED_EFFORT_CACHE.has(effortKey), stripToolStrict: UNSUPPORTED_EFFORT_CACHE.has(strictKey),
      hasRejectedEffort: (v) => UNSUPPORTED_EFFORT_CACHE.has(`${scope}::effort:${v}`),
      providerId: provTag,
      lookupReasoningByCallId: (cid) => callReasoningLru.get(`${reqModel}::${cid}`),
    });
    const targetUrl = new URL(chatUrl(state.baseUrl));
    const headers = sanitizeUpstreamHeaders(req.headers, state.apiKey, { wireApi: "chat", stream: translated.stream });
    let curBody = translated.body;
    let { res: upRes, entry } = await callUpstream(targetUrl, headers, Buffer.from(JSON.stringify(curBody), "utf8"), stopCtrl);
    let touch = () => { entry.lastActivityAt = Date.now(); };
    let status = upRes.statusCode || 502;
    const pendingNegs = [];
    let pendingRemember = false;

    if (status < 200 || status >= 300) {
      let errText = await readRedactedErr(upRes, signal, entry);
      if (status === 413) {
        recordProxy413Rejection({ port, providerId: state.providerId, source: "upstream_413", actualBytes: reqBytes, message: errText });
        sendUpstreamErrorJson(res, 413, errText, upRes, { actualBytes: reqBytes }); return;
      }
      for (let round = 0; round < 6 && (status === 400 || status === 422); round++) {
        const fb = fallbackCodexChatBody(curBody, status, errText, { providerId: provTag, deferRemember: true });
        if (!fb) break;
        if (fb.cacheEffort) pendingNegs.push(effortKey);
        else if (typeof fb.cacheParam === "string" && fb.cacheParam.startsWith("effort:")) pendingNegs.push(`${scope}::${fb.cacheParam}`);
        if (fb.cacheParam === "tool_strict") pendingNegs.push(strictKey);
        if (fb.rememberedReasoning) pendingRemember = true;
        curBody = fb.body;
        ({ res: upRes, entry } = await callUpstream(targetUrl, headers, Buffer.from(JSON.stringify(curBody), "utf8"), stopCtrl));
        touch = () => { entry.lastActivityAt = Date.now(); };
        status = upRes.statusCode || 502;
        if (status >= 200 && status < 300) break;
        errText = await readRedactedErr(upRes, signal, entry);
      }
      if (status < 200 || status >= 300) {
        if (status === 413) recordProxy413Rejection({ port, providerId: state.providerId, source: "upstream_413", actualBytes: reqBytes, message: errText });
        sendUpstreamErrorJson(res, status, errText, upRes, status === 413 ? { actualBytes: reqBytes } : {}); return;
      }
    }
    const commitNegs = () => {
      for (const nk of pendingNegs) UNSUPPORTED_EFFORT_CACHE.add(nk, state.fallbackTtlMs);
      if (routeNegKey) RESPONSES_FALLBACK_CACHE.add(routeNegKey, state.fallbackTtlMs);
      if (pendingRemember && curBody.model) rememberModelReasoning(provTag, curBody.model);
    };

    const onToolCallReasoning = (cid, txt) => callReasoningLru.set(`${curBody.model}::${cid}`, txt);
    const { stream, cleanup } = wrapUpstreamDecompress(upRes);
    try {
      if (!translated.stream) {
        let parsed;
        try { parsed = JSON.parse((await readBoundedStream(stream, maxUpstreamRespBytes, signal, touch)).toString("utf8")); }
        catch { /* 上游返回非 JSON 响应体 */ throw new HttpError(502, "Upstream returned invalid JSON.", "bad_gateway"); }
        const outJson = chatJsonToResponsesJson(parsed, { customToolNames: translated.customToolNames, namespaceMap: translated.namespaceMap, model: curBody.model, providerId: provTag, onToolCallReasoning });
        if (outJson && outJson.status === "completed") commitNegs();
        sendJson(res, 200, outJson); return;
      }
      res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8", "cache-control": "no-store", "x-content-type-options": "nosniff", "x-accel-buffering": "no", ...(draining ? { connection: "close" } : {}) });
      res.socket?.setNoDelay?.(true);
      let needsDrain = false;
      const finalResp = await translateChatStreamToResponses(stream, {
        customToolNames: translated.customToolNames, namespaceMap: translated.namespaceMap, model: curBody.model, providerId: provTag, signal, onChunk: touch, onToolCallReasoning,
        emit: (type, payload) => { if (!res.destroyed && !res.writableEnded && !signal.aborted && !res.write(formatSseEvent(type, payload))) needsDrain = true; },
        waitFlush: async () => { if (!needsDrain) return true; needsDrain = false; const ok = await waitForDrain(res, signal); if (!ok) { stopCtrl.abort(); entry.abortUpstream(); } return ok; },
      });
      if (!signal.aborted && !res.destroyed && finalResp && finalResp.status === "completed") commitNegs();
      if (!res.destroyed && !res.writableEnded) res.end();
    } finally { cleanup(); }
  }

  async function handleRequest(req, res) {
    if (closed || draining) {
      sendJson(res, 503, { error: { type: "proxy_error", code: draining ? "proxy_draining" : "proxy_closed", message: "Local codex proxy is shutting down." } }, { connection: "close" });
      return;
    }
    activeRequests++;
    const stopCtrl = new AbortController(), signal = stopCtrl.signal;
    const onClientStop = () => { if (!res.writableFinished) stopCtrl.abort(); };
    res.once("close", onClientStop); res.once("error", onClientStop); req.once("aborted", onClientStop);
    let upstreamTimer = null;

    try {
      const expectedHost = `${LOCAL_HOST}:${req.socket.localPort}`;
      const remote = req.socket.remoteAddress;
      if ((remote !== LOCAL_HOST && remote !== `::ffff:${LOCAL_HOST}`) || req.headers.host !== expectedHost || req.headers.origin) {
        throw new HttpError(403, "Only local loopback requests are accepted.", "forbidden");
      }
      if (!verifyLocalAuth(req, token, basicUser)) {
        sendJson(res, 401, { error: { type: "authentication_error", message: "Unauthorized" } }, { "www-authenticate": 'Basic realm="codex-proxy", Bearer' });
        return;
      }
      const pathname = new URL(req.url || "/", `http://${expectedHost}`).pathname.replace(/\/+$/, "") || "/";
      if (req.method === "GET" && (pathname === "/v1/models" || pathname === "/models")) {
        const list = state.models.length ? state.models : (state.model ? [state.model] : []);
        sendJson(res, 200, { object: "list", data: list.map((id) => ({ id, object: "model", owned_by: "codex-proxy" })) });
        return;
      }
      const isCompact = req.method === "POST" && (pathname === "/v1/responses/compact" || pathname === "/responses/compact");
      const isResponses = req.method === "POST" && (pathname === "/v1/responses" || pathname === "/responses");
      if (!isResponses && !isCompact) throw new HttpError(404, `Unknown route: ${pathname}`, "not_found");

      const effectiveMaxBytes = isCompact ? maxCompactBodyBytes : maxBodyBytes;
      const declaredLen = Number(req.headers["content-length"]);
      const hasDeclared = Number.isFinite(declaredLen) && declaredLen >= 0;
      if (hasDeclared && declaredLen > effectiveMaxBytes) {
        throw makePayloadTooLargeHttpError({ message: "Request body exceeds size limit.", limitBytes: effectiveMaxBytes, actualBytes: declaredLen, source: "local_proxy" });
      }
      const release = await limiter.acquire(signal);
      const reserveInit = hasDeclared ? declaredLen : Math.min(effectiveMaxBytes, 16 * 1024 * 1024);
      let byteLease = null;
      try {
        byteLease = await byteBudget.acquire(reserveInit, signal);
        if (signal.aborted) return;
        let rawBuf = await readRequestBuffer(req, effectiveMaxBytes, signal, { lease: byteLease, reservedInitial: reserveInit, trackIncremental: !hasDeclared });
        const reqBytes = rawBuf.length;
        recordProxyRequestMetrics({ port, bytes: reqBytes });
        let reqJson;
        try { reqJson = JSON.parse(rawBuf.toString("utf8")); }
        catch { throw new BadRequest("Invalid JSON request body."); }
        finally { rawBuf = null; }

        upstreamTimer = setTimeout(() => stopCtrl.abort(), upstreamTimeoutMs);
        upstreamTimer.unref?.();
        if (isCompact) {
          await handleCompactRequest(req, res, reqJson, {
            state, signal, stopCtrl, maxBodyBytes: effectiveMaxBytes, maxUpstreamRespBytes, reqBytes, proxyPort: port, callUpstream,
            responsesFallbackCache: RESPONSES_FALLBACK_CACHE, compactFallbackCache: COMPACT_FALLBACK_CACHE, effortCache: UNSUPPORTED_EFFORT_CACHE,
          });
          return;
        }
        const reqModel = String(reqJson?.model || state.model || "").trim();
        const routeKey = `${state.baseUrl}::${state.cacheEpoch}::responses::${reqModel}::route`;
        let routeNegKey = "";
        if (state.wireApi === "responses" && !(state.fallbackToChatOn404 && RESPONSES_FALLBACK_CACHE.has(routeKey))) {
          const pass = await handleResponsesPassthrough(req, res, reqJson, reqModel, stopCtrl, signal, reqBytes);
          if (pass.handled) return;
          routeNegKey = pass.routeNegKey || "";
        }
        await handleChatTranslation(req, res, reqJson, reqModel, stopCtrl, signal, routeNegKey, reqBytes);
      } finally { clearTimeout(upstreamTimer); upstreamTimer = null; byteLease?.release(); release(); }
    } catch (err) {
      if (signal.aborted || res.destroyed) return;
      if (res.headersSent) { try { res.end(); } catch { /* 已发头后结束连接忽略异常 */ } return; }
      if (err?.code === "ERR_SSRF_BLOCKED") { sendJson(res, 403, { error: { type: "security_error", code: "ssrf_blocked", message: err.message } }); return; }
      if ((err instanceof HttpError && err.status === 413) || err?.status === 413) {
        const lim = err.limitBytes || (req.url?.includes("/compact") ? maxCompactBodyBytes : maxBodyBytes);
        recordProxy413Rejection({ port, providerId: state.providerId, source: err.source || "local_proxy", limitBytes: lim, actualBytes: err.actualBytes || 0, message: err.message });
        sendPayloadTooLargeResponse(req, res, { source: err.source || "local_proxy", limitBytes: lim, actualBytes: err.actualBytes || 0, message: err.message });
        return;
      }
      const status = err instanceof HttpError ? err.status : 502;
      const code = err instanceof HttpError ? err.code : "bad_gateway";
      sendJson(res, status, { error: { type: "proxy_error", code, message: redactKey(describeUpstreamError(err), state.apiKey) } });
    } finally {
      if (upstreamTimer) clearTimeout(upstreamTimer);
      res.off("close", onClientStop); res.off("error", onClientStop); req.off("aborted", onClientStop);
      if (draining) await waitResponseFinish(res);
      activeRequests--;
      checkDrained();
    }
  }

  const server = http.createServer((req, res) => {
    handleRequest(req, res).catch(() => { try { res.destroy(); } catch { /* 销毁异常连接失败可忽略 */ } });
  });
  server.headersTimeout = 15_000; server.keepAliveTimeout = 5_000;
  await new Promise((resolve, reject) => {
    const onErr = (e) => { server.off("listening", onOk); reject(e); };
    const onOk = () => { server.off("error", onErr); resolve(); };
    server.once("error", onErr); server.once("listening", onOk); server.listen(0, LOCAL_HOST);
  });
  const { port } = server.address();

  function resetPool(reason = "network_change", resetOpts = {}) {
    if (closed) return { reset: false, gen: poolGen, destroyedIdle: 0, watchedInFlight: 0 };
    const windowMs = Number.isFinite(resetOpts.windowMs) && resetOpts.windowMs >= 0 ? resetOpts.windowMs : defaultResetWindowMs;
    const forceImmediate = resetOpts.forceImmediate === true;
    const resetAt = Date.now(), oldAgents = agents;
    poolGen++; agents = makeAgentPair();
    const destroyedIdle = destroyFreeSockets(oldAgents.httpAgent) + destroyFreeSockets(oldAgents.httpsAgent);
    const oldInFlight = [...inFlight].filter((e) => e.gen < poolGen);
    const destroyOldPair = () => { retiringAgents.delete(oldAgents); destroyAgentPair(oldAgents); };
    if (forceImmediate) {
      for (const e of oldInFlight) e.abortUpstream();
      destroyOldPair();
      return { reset: true, gen: poolGen, reason, destroyedIdle, abortedStalled: oldInFlight.length, watchedInFlight: 0, windowMs: 0 };
    }
    if (oldInFlight.length === 0) {
      destroyOldPair();
      return { reset: true, gen: poolGen, reason, destroyedIdle, abortedStalled: 0, watchedInFlight: 0, windowMs };
    }
    retiringAgents.add(oldAgents);
    const timer = setTimeout(() => {
      resetTimers.delete(timer);
      if (closed) return;
      let stillHealthy = 0;
      for (const e of oldInFlight) {
        if (!inFlight.has(e)) continue;
        if (e.lastActivityAt <= resetAt) e.abortUpstream();
        else stillHealthy++;
      }
      destroyFreeSockets(oldAgents.httpAgent); destroyFreeSockets(oldAgents.httpsAgent);
      if (stillHealthy === 0) destroyOldPair();
    }, windowMs);
    timer.unref?.();
    resetTimers.add(timer);
    return { reset: true, gen: poolGen, reason, destroyedIdle, watchedInFlight: oldInFlight.length, windowMs };
  }

  async function close(closeOpts = {}) {
    if (closed) return;
    closed = true; draining = true; onDrained = null; callReasoningLru.clear();
    if (drainTimer) { clearTimeout(drainTimer); drainTimer = null; }
    ACTIVE_PROXIES.delete(handle); DRAINING_INGRESSES.delete(handle);
    for (const t of resetTimers) clearTimeout(t);
    resetTimers.clear();
    for (const e of [...inFlight]) e.abortAll();
    inFlight.clear();
    limiter.close();
    if (ownBudget) byteBudget.close();
    clearProxy413Ledger({ port });
    for (const pair of [agents, ...retiringAgents]) destroyAgentPair(pair);
    retiringAgents.clear();
    await closeHttpServerSafe(server, Boolean(closeOpts.graceful));
  }

  function drain(drainOpts = {}) {
    if (closed) return Promise.resolve();
    if (drainPromise) return drainPromise;
    draining = true;
    DRAINING_INGRESSES.add(handle);
    try { server.closeIdleConnections?.(); } catch { /* 清理空闲连接失败可忽略 */ }
    if (activeRequests === 0) return (drainPromise = close({ graceful: true }));
    const timeoutMs = Number.isInteger(drainOpts.timeoutMs) && drainOpts.timeoutMs > 0 ? drainOpts.timeoutMs : defaultDrainTimeoutMs;
    drainPromise = new Promise((resolve) => {
      let done = false;
      const finishDrain = (timedOut) => {
        if (done) return;
        done = true; onDrained = null;
        if (drainTimer) { clearTimeout(drainTimer); drainTimer = null; }
        close({ graceful: !timedOut }).then(resolve, resolve);
      };
      onDrained = () => finishDrain(false);
      drainTimer = setTimeout(() => finishDrain(true), timeoutMs);
      drainTimer.unref?.();
      if (activeRequests === 0) finishDrain(false);
    });
    return drainPromise;
  }

  const handle = {
    host: LOCAL_HOST, port, url: `http://${LOCAL_HOST}:${port}`, baseUrl: `http://${LOCAL_HOST}:${port}/v1`,
    upstreamBaseUrl: baseUrl, wireApi, token, key: token, basicUser,
    basicAuth: Buffer.from(`${basicUser}:${token}`).toString("base64"), authHeader: `Bearer ${token}`,
    get model() { return state.model; }, get models() { return [...state.models]; }, get maxConcurrency() { return state.maxConcurrency; },
    setMaxConcurrency(n) { state.maxConcurrency = limiter.setMaxActive(n); return state.maxConcurrency; },
    setModels(models) { state.models = collectProxyModels({ model: state.model, models: Array.isArray(models) ? models : [] }); return [...state.models]; },
    mergeModels(models) { state.models = collectProxyModels({ model: state.model, models: [...state.models, ...(Array.isArray(models) ? models : [])] }); return [...state.models]; },
    resetPool, drain, close,
    stats() { return { port, poolGen, activeRequests, inFlight: inFlight.size, draining, limiter: limiter.stats(), byteBudget: byteBudget.stats(), limits: { maxBodyBytes, maxCompactBodyBytes, maxUpstreamRespBytes, maxInflightBytes }, wireApi: state.wireApi, closed }; },
  };
  if (opts.registerGlobal !== false) ACTIVE_PROXIES.add(handle);
  return handle;
}

export async function ensureCodexIngress(provider, opts = {}) {
  if (!provider || typeof provider !== "object") throw new BadRequest("Provider configuration is required.");
  const providerId = resolveProxyProviderId(provider);
  const normBase = normalizeBase(provider.baseUrl || opts.baseUrl);
  const apiKey = String(provider.apiKey ?? opts.apiKey ?? "").trim();
  const wireApi = (provider.wireApi || opts.wireApi) === "responses" ? "responses" : "chat";
  const model = String(provider.defaultModel || provider.model || opts.model || "").trim();
  const allowLoopback = opts.allowLoopback === true || provider.allowLoopback === true;
  const fallbackToChatOn404 = opts.fallbackToChatOn404 === true || provider.fallbackToChatOn404 === true;
  // 签名绝不含 model：代理按 HTTP 请求体动态路由模型，同中转站多模型并发复用同一端口
  const sig = JSON.stringify([normBase, apiKey, wireApi, allowLoopback, fallbackToChatOn404]);
  const models = collectProxyModels({ ...provider, ...opts, model });
  const maxConcurrency = normalizeMaxConcurrency(provider.maxConcurrency ?? opts.maxConcurrency);

  for (;;) {
    const existing = INGRESSES.get(providerId);
    if (existing && existing._sig === sig && !existing.stats().closed && !existing.stats().draining) {
      existing.setMaxConcurrency(maxConcurrency);
      if (models.length) existing.mergeModels(models);
      return existing;
    }
    const inflight = INGRESS_INFLIGHT.get(providerId);
    if (inflight) {
      if (inflight.sig === sig && !inflight.cancelled) {
        const inst = await inflight.promise;
        if (!inst.stats().closed && !inst.stats().draining && INGRESSES.get(providerId) === inst) {
          inst.setMaxConcurrency(maxConcurrency);
          if (models.length) inst.mergeModels(models);
          return inst;
        }
        continue;
      }
      try { await inflight.promise; } catch { /* 前序冷启失败不影响当前配置启动 */ }
      continue;
    }

    const prev = INGRESSES.get(providerId);
    if (prev) {
      INGRESSES.delete(providerId);
      clearResponsesFallbackCache(prev.upstreamBaseUrl);
      clearResponsesFallbackCache(normBase);
      // 优雅排空旧代际：绝不粗暴打断在途流，后台排空完毕后自行 close()
      prev.drain({ timeoutMs: opts.drainTimeoutMs }).catch(() => { /* 旧代际排空异常可忽略 */ });
    }
    const entry = { sig, cancelled: false, promise: null };
    entry.promise = createCodexProxyServer({
      ...opts, providerId, baseUrl: normBase, apiKey, wireApi, model, models, maxConcurrency, allowLoopback, fallbackToChatOn404,
    }).then(async (inst) => {
      inst.providerId = providerId; inst._sig = sig;
      if (entry.cancelled) { await inst.close(); return inst; }
      INGRESSES.set(providerId, inst);
      log(`[codex-proxy] 本地防 SSRF 代理就绪 (${providerId}): ${inst.baseUrl} -> ${new URL(normBase).host} (${wireApi})`);
      return inst;
    }).finally(() => {
      if (INGRESS_INFLIGHT.get(providerId) === entry) INGRESS_INFLIGHT.delete(providerId);
    });
    INGRESS_INFLIGHT.set(providerId, entry);
    const inst = await entry.promise;
    if (entry.cancelled) throw new HttpError(503, "Local codex proxy startup cancelled.", "proxy_closed");
    return inst;
  }
}

export function codexIngressFor(providerId) {
  const isActive = (inst) => Boolean(inst && !inst.stats().closed && !inst.stats().draining);
  if (providerId == null) {
    const active = [...INGRESSES.values()].filter(isActive);
    return active.length === 1 ? active[0] : null;
  }
  const inst = INGRESSES.get(resolveProxyProviderId(providerId)) || null;
  return isActive(inst) ? inst : null;
}

export async function closeCodexIngress(providerId, opts = {}) {
  const immediate = opts?.immediate === true || opts?.graceful === false, wait = opts?.wait !== false;
  const stopOne = (inst) => {
    clearResponsesFallbackCache(inst.upstreamBaseUrl);
    return immediate ? inst.close() : inst.drain({ timeoutMs: opts?.drainTimeoutMs });
  };
  if (providerId == null) {
    for (const inf of INGRESS_INFLIGHT.values()) inf.cancelled = true;
    INGRESS_INFLIGHT.clear();
    const all = [...INGRESSES.values()];
    INGRESSES.clear();
    const tasks = all.map(stopOne);
    if (immediate) for (const d of [...DRAINING_INGRESSES]) tasks.push(d.close());
    if (wait) await Promise.all(tasks);
    return all.length;
  }
  const id = resolveProxyProviderId(providerId), inf = INGRESS_INFLIGHT.get(id);
  if (inf) { inf.cancelled = true; INGRESS_INFLIGHT.delete(id); }
  const inst = INGRESSES.get(id), tasks = [];
  if (inst) { INGRESSES.delete(id); tasks.push(stopOne(inst)); }
  if (immediate) for (const d of [...DRAINING_INGRESSES]) if (d.providerId === id) tasks.push(d.close());
  if (wait && tasks.length) await Promise.all(tasks);
  return inst ? 1 : 0;
}

export const drainCodexIngress = (providerId, opts = {}) => closeCodexIngress(providerId, { ...opts, graceful: true, immediate: false });

export function updateCodexConcurrency(providerId, maxConcurrency) {
  const id = typeof providerId === "number" ? (maxConcurrency != null ? resolveProxyProviderId(maxConcurrency) : null) : (providerId != null ? resolveProxyProviderId(providerId) : null);
  const inst = codexIngressFor(id), next = normalizeMaxConcurrency(typeof providerId === "number" ? providerId : maxConcurrency);
  return inst ? { updated: true, maxActive: inst.setMaxConcurrency(next) } : { updated: false, maxActive: next };
}

export function updateCodexModels(providerId, models) {
  const isObjArg = providerId && typeof providerId === "object" && !Array.isArray(providerId);
  const id = isObjArg ? resolveProxyProviderId(providerId) : (providerId != null ? resolveProxyProviderId(providerId) : null);
  const inst = codexIngressFor(id);
  return inst ? { updated: true, models: inst.setModels(isObjArg ? collectProxyModels(providerId) : (Array.isArray(models) ? models : [])) } : { updated: false, models: [] };
}

export function resetCodexProxyPools(reason = "network_change", opts = {}) {
  const results = [...ACTIVE_PROXIES].map((inst) => inst.resetPool(reason, opts));
  log(`[codex-proxy] 网络切换连接池重置 (${reason}): ${results.length} 个代理`);
  return { resetCount: results.length, reason, results };
}

onShutdown("codex-proxy", () => {
  for (const inf of INGRESS_INFLIGHT.values()) inf.cancelled = true;
  INGRESS_INFLIGHT.clear();
  for (const inst of new Set([...ACTIVE_PROXIES, ...DRAINING_INGRESSES])) inst.close().catch(() => { /* 退出清理忽略异常 */ });
  INGRESSES.clear();
});
