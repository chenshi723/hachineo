// ─────────────────────────────────────────────────────────────────────
//  codex-proxy-compact.mjs —— POST /v1/responses/compact 直通与 Chat/本地压缩降级（L1，codex 引擎族）
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import { log } from "./config.mjs";
import { chatUrl, redactKey, responsesCompactUrl } from "./provider-util.mjs";
import { mapChatUsage, sanitizeUpstreamHeaders, stringifyToolOutput } from "./codex-proxy-codec.mjs";
import { recordProxy413Rejection } from "./codex-proxy-budget.mjs";
import {
  isReasoningEffortRejection, isReasoningSummaryRejection, isResponsesRouteUnsupported, readBoundedStream,
  readRedactedError, sendJson, sendUpstreamErrorJson, stripResponsesReasoningParam,
  stripResponsesReasoningSummaryParam, wrapUpstreamDecompress,
} from "./codex-proxy-transport.mjs";

const COMPACT_SYSTEM_PROMPT = [
  "Summarize the conversation history concisely so work can continue seamlessly.",
  "Preserve the user's goal, key decisions, modified files, command/tool outcomes, errors, and remaining next steps.",
  "Output plain text summary only.",
].join(" ");

const MAX_TRANSCRIPT_CHARS = 48_000;
const MAX_LOCAL_SUMMARY_CHARS = 6_000;
const isObj = (v) => v !== null && typeof v === "object" && !Array.isArray(v);
const COMPACT_HARD_ERROR_RE = /model_not_found|response_not_found|invalid_api_key|authentication|unauthorized|forbidden|rate_limit|insufficient_quota|context_length_exceeded|model\b[^.\n]{0,30}\bnot\s+found/;

function isCompactRouteUnsupported(status, errText) {
  if (isResponsesRouteUnsupported(status, errText)) return true;
  if (status !== 400 && status !== 422 && status !== 500 && status !== 502) return false;
  const raw = String(errText || "");
  const t = raw.toLowerCase();
  if (COMPACT_HARD_ERROR_RE.test(t)) return false;
  return /compact(?:ion)?\b[^.\n]{0,60}(?:not\s+support|unsupport|not\s+implement|not\s+found|not\s+availab|invalid|unknown|disabl|unrecognized)/.test(t)
    || /(?:not\s+support|does\s+not\s+support|unsupport|not\s+implement|not\s+found|unknown|invalid|unrecognized)[^.\n]{0,60}(?:\/compact|compact(?:ion)?\b)/.test(t)
    || /(?:不支持|暂不支持|未实现|未知|无效)[^。\n]{0,30}(?:compact|\/compact|压缩接口|压缩端点)/i.test(raw)
    || /(?:compact|\/compact|压缩接口|压缩端点)[^。\n]{0,30}(?:不支持|暂不支持|未实现|不可用|不存在)/i.test(raw);
}

function clipText(str, maxChars) {
  const s = String(str || "").trim();
  if (s.length <= maxChars) return s;
  return `${s.slice(0, Math.max(0, maxChars - 16)).trimEnd()} ...[truncated]`;
}

function extractItemText(content) {
  if (typeof content === "string") return stringifyToolOutput(content);
  if (Array.isArray(content)) return stringifyToolOutput(content);
  if (isObj(content) && typeof content.text === "string") return stringifyToolOutput(content.text);
  return "";
}

/** 将 Responses compact 请求的 input 数组规整为精简可读记录，自动脱敏图片 base64 */
export function extractCompactionEntries(reqJson) {
  const entries = [];
  if (!isObj(reqJson)) return entries;
  const rawInput = typeof reqJson.input === "string"
    ? [{ type: "message", role: "user", content: reqJson.input }]
    : (Array.isArray(reqJson.input) ? reqJson.input : []);

  for (const item of rawInput) {
    if (!isObj(item)) continue;
    const type = item.type || (typeof item.role === "string" ? "message" : "");
    if (type === "message") {
      const role = String(item.role || "user").toLowerCase();
      if (role === "system" || role === "developer") continue;
      const text = extractItemText(item.content).trim();
      if (text) entries.push({ role, text });
    } else if (type === "agent_message") {
      const text = (typeof item.text === "string" ? item.text : extractItemText(item.content)).trim();
      if (text) entries.push({ role: "assistant", text });
    } else if (type === "function_call") {
      const args = clipText(typeof item.arguments === "string" ? item.arguments : JSON.stringify(item.arguments ?? {}), 400);
      entries.push({ role: "tool_call", text: `${item.name || "tool"}(${args})` });
    } else if (type === "custom_tool_call") {
      entries.push({ role: "tool_call", text: `${item.name || "custom_tool"}(${clipText(item.input, 400)})` });
    } else if (type === "function_call_output" || type === "custom_tool_call_output") {
      const out = clipText(stringifyToolOutput(item.output), 800);
      if (out) entries.push({ role: "tool_output", text: out });
    } else if (type === "compaction") {
      const text = typeof item.summary === "string" ? item.summary.trim() : "";
      if (text) entries.push({ role: "summary", text });
    }
  }
  return entries;
}

function buildTranscriptForChat(entries, instructions = "") {
  const lines = [];
  if (typeof instructions === "string" && instructions.trim()) {
    lines.push(`[instructions] ${clipText(instructions, 1200)}`);
  }
  for (const e of entries) lines.push(`[${e.role}] ${clipText(e.text, 2400)}`);
  const full = lines.join("\n");
  if (full.length <= MAX_TRANSCRIPT_CHARS) return full;
  const head = full.slice(0, Math.floor(MAX_TRANSCRIPT_CHARS * 0.35));
  const tail = full.slice(-Math.floor(MAX_TRANSCRIPT_CHARS * 0.6));
  return `${head}\n...[middle turns omitted]...\n${tail}`;
}

/** 确定性本地摘要兜底：上游 Chat 摘要不可用时仍保证返回合法 200 compaction 载荷 */
export function buildDeterministicCompactionSummary(entries) {
  if (!entries.length) return "";
  const lines = ["[Compacted conversation summary]"];
  const firstUser = entries.find((e) => e.role === "user");
  if (firstUser) lines.push(`Goal: ${clipText(firstUser.text, 800)}`);
  const recent = entries.slice(-10);
  for (const e of recent) {
    if (e === firstUser && recent.length > 1) continue;
    lines.push(`- ${e.role}: ${clipText(e.text, 500)}`);
  }
  return clipText(lines.join("\n"), MAX_LOCAL_SUMMARY_CHARS);
}

export function buildCompactionResponse(summaryText, usage = null, model = "") {
  const id = `cmp_${crypto.randomUUID().replace(/-/g, "").slice(0, 24)}`;
  const text = String(summaryText || "").trim();
  const output = text
    ? [{
        id: `msg_${id}`,
        type: "message",
        role: "assistant",
        status: "completed",
        content: [{ type: "output_text", text }],
      }]
    : [];
  return {
    id,
    object: "response.compaction",
    created_at: Math.floor(Date.now() / 1000),
    ...(model ? { model } : {}),
    output,
    ...(usage ? { usage } : {}),
  };
}

function extractChatAssistantText(parsed) {
  const msg = parsed?.choices?.[0]?.message;
  if (!isObj(msg)) return "";
  if (typeof msg.content === "string") return msg.content.trim();
  if (Array.isArray(msg.content)) {
    return msg.content.map((p) => (typeof p === "string" ? p : (isObj(p) && typeof p.text === "string" ? p.text : ""))).join("").trim();
  }
  return "";
}

/** 处理 POST /v1/responses/compact 与 POST /responses/compact */
export async function handleCompactRequest(req, res, reqJson, ctx) {
  const {
    state, signal, stopCtrl, maxBodyBytes, maxUpstreamRespBytes = maxBodyBytes,
    reqBytes = 0, proxyPort = 0, callUpstream,
    responsesFallbackCache, compactFallbackCache, effortCache,
  } = ctx;
  const respLimit = Number.isInteger(maxUpstreamRespBytes) && maxUpstreamRespBytes > 0 ? maxUpstreamRespBytes : maxBodyBytes;
  const effectiveModel = String(reqJson?.model || state.model || "").trim();
  const modelKey = `${state.baseUrl}::${state.cacheEpoch || "default"}::responses::${effectiveModel}`;
  const effortKey = `${modelKey}::effort`;
  const summaryKey = `${modelKey}::summary`;
  const routeKey = `${modelKey}::route`;
  const compactRouteKey = `${modelKey}::compact`;
  let pendingCompactNegKey = "";

  // 1. Responses 协议优先直通 <base>/responses/compact；路由不支持时等 Chat 摘要成功后才写负缓存
  const skipResponsesCompact = compactFallbackCache.has(compactRouteKey) || compactFallbackCache.has(state.baseUrl)
    || (state.fallbackToChatOn404 && responsesFallbackCache.has(routeKey));
  if (state.wireApi === "responses" && !skipResponsesCompact) {
    const targetUrl = new URL(responsesCompactUrl(state.baseUrl));
    const headers = sanitizeUpstreamHeaders(req.headers, state.apiKey, { wireApi: "responses", stream: false });
    let sentBody = reqJson;
    if (sentBody?.reasoning !== undefined) {
      if (effortCache.has(effortKey)) sentBody = stripResponsesReasoningParam(sentBody) || sentBody;
      else if (effortCache.has(summaryKey)) sentBody = stripResponsesReasoningSummaryParam(sentBody) || sentBody;
    }
    let upBodyBuf = Buffer.from(JSON.stringify(sentBody), "utf8");
    const upSentBytes = upBodyBuf.length;
    let { res: upRes, entry } = await callUpstream(targetUrl, headers, upBodyBuf, stopCtrl);
    upBodyBuf = null;
    let upStatus = upRes.statusCode || 502;
    let cachedErr = null;
    const pendingNegs = [];

    for (let round = 0; round < 2 && (upStatus === 400 || upStatus === 422) && sentBody?.reasoning !== undefined; round++) {
      cachedErr = await readRedactedError(upRes, signal, state.apiKey, entry);
      let retryBody = null;
      if (sentBody.reasoning?.summary !== undefined && isReasoningSummaryRejection(upStatus, cachedErr)) {
        pendingNegs.push(summaryKey);
        retryBody = stripResponsesReasoningSummaryParam(sentBody);
      } else if (isReasoningEffortRejection(upStatus, cachedErr)) {
        pendingNegs.push(effortKey);
        retryBody = stripResponsesReasoningParam(sentBody);
      }
      if (!retryBody) break;
      sentBody = retryBody;
      ({ res: upRes, entry } = await callUpstream(targetUrl, headers, Buffer.from(JSON.stringify(sentBody), "utf8"), stopCtrl));
      upStatus = upRes.statusCode || 502;
      cachedErr = null;
    }

    if (upStatus >= 200 && upStatus < 300) {
      const { stream, cleanup } = wrapUpstreamDecompress(upRes);
      try {
        const buf = await readBoundedStream(stream, respLimit, signal, () => { entry.lastActivityAt = Date.now(); });
        let parsed = null;
        if (pendingNegs.length) {
          try { parsed = JSON.parse(buf.toString("utf8")); } catch { parsed = null; }
          if (parsed && typeof parsed === "object" && !parsed.error && parsed.status !== "failed") {
            for (const nk of pendingNegs) effortCache.add(nk, state.fallbackTtlMs);
          }
        }
        if (res.destroyed || res.writableEnded) return;
        res.writeHead(upStatus, {
          "content-type": upRes.headers["content-type"] || "application/json; charset=utf-8",
          "cache-control": "no-store",
          "x-content-type-options": "nosniff",
        });
        res.end(buf);
      } finally { cleanup(); }
      return;
    }

    const errText = cachedErr !== null ? cachedErr : await readRedactedError(upRes, signal, state.apiKey, entry);
    if (upStatus === 413) {
      recordProxy413Rejection({ port: proxyPort, providerId: state.providerId, source: "upstream_413", actualBytes: reqBytes || upSentBytes, message: errText });
      sendUpstreamErrorJson(res, upStatus, errText, upRes, { actualBytes: reqBytes || upSentBytes });
      return;
    }
    if ((upStatus === 400 || upStatus === 404 || upStatus === 405 || upStatus === 422 || upStatus === 500 || upStatus === 501 || upStatus === 502)
        && isCompactRouteUnsupported(upStatus, errText)) {
      pendingCompactNegKey = compactRouteKey;
      log(`[codex-proxy] 上游 /v1/responses/compact 返回 HTTP ${upStatus}，尝试切换 Chat 摘要压缩 (${targetUrl.host})`);
    } else {
      sendUpstreamErrorJson(res, upStatus, errText, upRes);
      return;
    }
  }

  // 2. Chat Completions 摘要压缩（立即抽取文本并剥离图片 base64，释放原大型 JSON 引用）
  const entries = extractCompactionEntries(reqJson);
  const reqInstructions = reqJson?.instructions;
  reqJson = null;
  if (!entries.length) {
    sendJson(res, 400, { error: { type: "invalid_request_error", code: "empty_compaction_input", message: "No compactable conversation entries in input." } });
    return;
  }

  let lastUpStatus = 502;
  let lastErrText = "Chat compaction unavailable.";
  let lastUpRes = null;
  if (effectiveModel) {
    const transcript = buildTranscriptForChat(entries, reqInstructions);
    const chatBody = {
      model: effectiveModel,
      stream: false,
      messages: [
        { role: "system", content: COMPACT_SYSTEM_PROMPT },
        { role: "user", content: transcript },
      ],
    };
    const targetUrl = new URL(chatUrl(state.baseUrl));
    const headers = sanitizeUpstreamHeaders(req.headers, state.apiKey, { wireApi: "chat", stream: false });
    try {
      const { res: upRes, entry } = await callUpstream(targetUrl, headers, Buffer.from(JSON.stringify(chatBody), "utf8"), stopCtrl);
      lastUpStatus = upRes.statusCode || 502;
      lastUpRes = upRes;
      if (lastUpStatus >= 200 && lastUpStatus < 300) {
        const { stream, cleanup } = wrapUpstreamDecompress(upRes);
        try {
          const buf = await readBoundedStream(stream, respLimit, signal, () => { entry.lastActivityAt = Date.now(); });
          const parsed = JSON.parse(buf.toString("utf8"));
          const summary = extractChatAssistantText(parsed);
          if (summary) {
            if (pendingCompactNegKey) compactFallbackCache.add(pendingCompactNegKey, state.fallbackTtlMs);
            sendJson(res, 200, buildCompactionResponse(summary, mapChatUsage(parsed.usage), effectiveModel));
            return;
          }
          lastUpStatus = 502;
          lastErrText = "Upstream Chat compaction returned empty summary.";
        } finally { cleanup(); }
      } else {
        lastErrText = await readRedactedError(upRes, signal, state.apiKey, entry);
        if (lastUpStatus === 413) {
          recordProxy413Rejection({ port: proxyPort, providerId: state.providerId, source: "upstream_413", actualBytes: reqBytes, message: lastErrText });
        }
      }
    } catch (err) {
      if (err?.code === "ERR_SSRF_BLOCKED") throw err;
      if (signal.aborted) return;
      lastErrText = redactKey(err?.message || String(err), state.apiKey);
      log(`[codex-proxy] Chat 摘要压缩失败: ${lastErrText}`);
    }
  } else {
    lastUpStatus = 400;
    lastErrText = "Missing model for compaction.";
  }

  if (state.allowLocalCompactFallback === true && lastUpStatus !== 413) {
    const localSummary = buildDeterministicCompactionSummary(entries);
    sendJson(res, 200, buildCompactionResponse(localSummary, null, effectiveModel));
    return;
  }
  sendUpstreamErrorJson(res, lastUpStatus, lastErrText, lastUpRes, lastUpStatus === 413 ? { actualBytes: reqBytes } : {});
}
