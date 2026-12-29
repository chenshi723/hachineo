// ─────────────────────────────────────────────────────────────────────
//  provider-probe.mjs —— 厂商连通性测试与上游模型清单拉取（L2 层）
// ─────────────────────────────────────────────────────────────────────
import { log, tz } from "./config.mjs";
import { normalizeModels } from "./model-codec.mjs";
import { fetchText } from "./http.mjs";
import { proxyPort } from "./engine-port.mjs";
import { CODEX_PRESETS } from "./engine-catalog.mjs";
import {
  fetchKeyed, geminiModelsUrlOf, isCodexApiPreset, modelsUrlOk, normalizeFetchBase,
  parseProviderModelsPayload, sameEffectiveOrigin, testOpenAiCompatible, validateCodexRelayUrlSync,
} from "./providers-sync.mjs";
import { isCodexEngine } from "./provider-presets.mjs";

function formatProviderTestResponse(r, text, key, viaModels) {
  if (r.ok) {
    let j = null; try { j = JSON.parse(text); } catch { /* 非 JSON 正文由下方格式校验处理 */ }
    const err = j && typeof j === "object" && (j.error || j.type === "error" || j.success === false) ? (j.error?.message || j.message || j.msg || (typeof j.error === "string" ? j.error : "")) : null;
    const shaped = j && typeof j === "object" && !Array.isArray(j) && err === null && (viaModels
      ? Array.isArray(j.data) || Array.isArray(j.models)
      : j.type === "message" || Array.isArray(j.content) || Array.isArray(j.candidates));
    if (shaped) {
      const n = viaModels ? normalizeModels(j).length : 0;
      return { ok: true, message: viaModels ? (n ? tz("密钥有效（模型清单，{n} 个模型）", { n }) : tz("密钥有效（模型清单）")) : tz("密钥有效（试发一条消息）") };
    }
    const what = err ? proxyPort().redactKey(String(err), key).slice(0, 200) : (text.trim() ? proxyPort().redactKey(text.trim(), key).slice(0, 120) : tz("（空）"));
    return { ok: false, status: r.status, message: tz("地址回了 {s}，但不是预期的格式，没法确认密钥有效：{what}", { s: r.status, what }) };
  }
  let msg = text.slice(0, 200);
  try { const j = JSON.parse(text); msg = j.error?.message || j.message || j.msg || msg; } catch { /* 保留原始文本片段 */ }
  msg = proxyPort().redactKey(String(msg == null ? "" : msg), key).slice(0, 200);
  return {
    ok: false, status: r.status,
    message: r.status === 401
      ? tz("密钥无效或与线路不匹配：{msg}", { msg })
      : r.status === 403
        ? tz("服务器拒绝访问（403）：可能是地区、网络或防火墙限制，不一定是密钥问题：{msg}", { msg })
        : `HTTP ${r.status}：${msg}`,
  };
}

export async function runTestProvider(id, { isExistingProvider, getProvidersMap }) {
  const v = isExistingProvider(id) ? getProvidersMap()[id] : null;
  if (!v) return { ok: false, message: tz("没有这家厂商") };
  if (v.login) return { ok: false, message: tz("账户登录不用测密钥，看登录状态即可") };
  const key = String(v.apiKey || "").trim();
  if (!key) return { ok: false, message: tz("还没填密钥") };
  if (v.protocol === "openai") return testOpenAiCompatible(v, key);
  if (isCodexApiPreset(id, v)) {
    const rawBase = String(v.baseUrl || "").trim();
    if (!rawBase) return { ok: false, message: tz("还没填接口地址") };
    const chk = validateCodexRelayUrlSync(rawBase);
    if (!chk.ok) return { ok: false, status: chk.status, error: chk.error, message: chk.message };
    const mUrl = v.modelsUrl ? String(v.modelsUrl).trim() : "";
    if (mUrl) {
      const mchk = validateCodexRelayUrlSync(mUrl);
      if (!mchk.ok) return { ok: false, status: mchk.status, error: mchk.error, message: mchk.message };
    }
    const probeFn = proxyPort().probeUpstreamModels;
    if (typeof probeFn !== "function") return { ok: false, message: tz("连不上：{err}", { err: "codex probe unavailable" }) };
    try {
      const probe = await probeFn(rawBase, key, Boolean(chk.isLoopback), mUrl ? { modelsUrl: mUrl } : {});
      if (probe.networkError) return { ok: false, message: tz("连不上：{err}", { err: proxyPort().redactKey(probe.error || "network error", key) }) };
      return formatProviderTestResponse({ ok: probe.ok, status: probe.upstreamStatus }, probe.rawText || "", key, true);
    } catch (e) {
      const blocked = e?.code === "ERR_SSRF_BLOCKED";
      return { ok: false, ...(blocked ? { status: 403, error: "ssrf_blocked" } : {}), message: tz("连不上：{err}", { err: proxyPort().redactKey(e?.message || String(e), key) }) };
    }
  }
  const isBearer = v.protocol === "codex-relay" || v.authStyle === "bearer";
  const auth = isBearer ? { authorization: `Bearer ${key}` } : { "x-goog-api-key": key };
  const mAuth = v.modelsAuth === "none" ? null : auth;
  try {
    let r, viaModels = false;
    const base = String(v.baseUrl || "").replace(/\/+$/, "");
    const effectiveModelsUrl = v.modelsUrl || (base ? (isBearer ? proxyPort().modelsUrlOf(base) : base + "/v1beta/models") : "");
    if (effectiveModelsUrl && mAuth && (v.modelsUrl ? modelsUrlOk(v) : true)) {
      viaModels = true;
      r = await fetchKeyed(effectiveModelsUrl, { headers: mAuth, signal: AbortSignal.timeout(15000) });
      if (!isBearer && !v.modelsUrl && r.status === 404) {
        try { await r.body?.cancel(); } catch { /* 释放 404 响应体 */ }
        viaModels = false;
        const mid = encodeURIComponent(v.defaultModel || "gemini-3.8-flash");
        r = await fetchKeyed(`${base}/v1beta/models/${mid}:generateContent`, {
          method: "POST", headers: { ...auth, "content-type": "application/json" }, signal: AbortSignal.timeout(30000),
          body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "hi" }] }], generationConfig: { maxOutputTokens: 1 } }),
        });
      }
    } else {
      const mid = encodeURIComponent(v.defaultModel || "gemini-3.8-flash");
      r = await fetchKeyed(`${base}/v1beta/models/${mid}:generateContent`, {
        method: "POST", headers: { ...auth, "content-type": "application/json" }, signal: AbortSignal.timeout(30000),
        body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "hi" }] }], generationConfig: { maxOutputTokens: 1 } }),
      });
    }
    let text;
    try { text = await fetchText(r); }
    catch (e) {
      if (/response too large/.test(String(e && e.message))) {
        return { ok: false, status: r.status, message: tz("地址回了 {s}，但响应体太大（超过 8 MB），没法确认密钥有效", { s: r.status }) };
      }
      throw e;
    }
    return formatProviderTestResponse(r, text, key, viaModels);
  } catch (e) {
    return { ok: false, message: tz("连不上：{err}", { err: proxyPort().redactKey(e.message, key) }) };
  }
}

export async function runFetchProviderModels(b = {}, {
  isExistingProvider, getProvidersMap, providerById, providerConfigCommitSeq, getOnFetchedWindows,
}) {
  const id = typeof b?.id === "string" ? b.id.trim() : "";
  const isDraft = !id && b?.draft === true && isCodexEngine();
  const v = isDraft ? { ...CODEX_PRESETS["codex-custom"], apiKey: "", baseUrl: "" } : (isExistingProvider(id) ? getProvidersMap()[id] : null);
  if (!v) return { ok: false, message: tz("没有这家厂商") };
  const isCodexApi = v.group === "codex" && !v.login;
  if (!isCodexApi && (!v.custom || (v.protocol !== "openai" && v.protocol !== "gemini"))) {
    return { ok: false, message: tz("（该厂商不提供模型清单）") };
  }
  if (b.baseUrl != null && typeof b.baseUrl !== "string") return { ok: false, message: tz("端点地址要以 http:// 或 https:// 开头") };
  if (b.apiKey != null && typeof b.apiKey !== "string") return { ok: false, message: tz("还没填密钥") };
  const rawKey = typeof b.apiKey === "string" ? b.apiKey.trim() : "", rawBase = typeof b.baseUrl === "string" ? b.baseUrl.trim() : "";
  let targetBase = "", key = "";
  if (rawKey) {
    key = rawKey;
    const baseSrc = rawBase || String(v.baseUrl || "").trim();
    if (!baseSrc) return { ok: false, message: tz("还没填接口地址") };
    try { targetBase = normalizeFetchBase(baseSrc, v.protocol); } catch (e) { return { ok: false, message: tz("端点地址不对：{msg}", { msg: e.message }) }; }
  } else {
    key = String(v.apiKey || "").trim();
    if (!key) return { ok: false, message: tz("还没填密钥") };
    const savedSrc = String(v.baseUrl || "").trim();
    if (!savedSrc) return { ok: false, message: tz("还没填接口地址") };
    let savedBase;
    try { savedBase = normalizeFetchBase(savedSrc, v.protocol); } catch (e) { return { ok: false, message: tz("端点地址不对：{msg}", { msg: e.message }) }; }
    if (rawBase) {
      let reqBase;
      try { reqBase = normalizeFetchBase(rawBase, v.protocol); } catch (e) { return { ok: false, message: tz("端点地址不对：{msg}", { msg: e.message }) }; }
      if (reqBase !== savedBase) return { ok: false, error: "need_key", message: tz("需要配置密钥") };
    }
    targetBase = savedBase;
  }
  if (!targetBase) return { ok: false, message: tz("还没填接口地址") };
  if (!key) return { ok: false, message: tz("还没填密钥") };
  const commitSeq0 = providerConfigCommitSeq();
  const finishFetch = (res) => {
    const live = res?.ok && !isDraft && id && providerConfigCommitSeq() === commitSeq0 && isExistingProvider(id) ? providerById(id) : null;
    if (live && (!live.custom || Boolean(live.baseUrl)) && sameEffectiveOrigin(live.baseUrl, targetBase)) {
      try { getOnFetchedWindows()?.(live, res.models); } catch (e) { log(`[provider] 记录模型窗口失败：${e?.message || e}`); }
    }
    return res;
  };
  if (isCodexApi) {
    let savedNorm = "";
    try { if (String(v.baseUrl || "").trim()) savedNorm = normalizeFetchBase(v.baseUrl, v.protocol); } catch { /* 旧保存地址格式不合规，不放行 loopback */ }
    const allowLoopback = Boolean(savedNorm && targetBase === savedNorm);
    const chk = validateCodexRelayUrlSync(targetBase, { allowLoopback });
    if (!chk.ok) return { ok: false, status: chk.status, error: chk.error, message: chk.message };
    const probeFn = proxyPort().probeUpstreamModels;
    if (typeof probeFn !== "function") return { ok: false, message: tz("连不上：{err}", { err: "codex probe unavailable" }) };
    try {
      const probe = await probeFn(targetBase, key, Boolean(chk.isLoopback && allowLoopback));
      if (probe.networkError) return { ok: false, message: tz("连不上：{err}", { err: proxyPort().redactKey(probe.error || "network error", key).slice(0, 200) }) };
      return finishFetch(parseProviderModelsPayload({ r: { ok: probe.ok, status: probe.upstreamStatus }, text: probe.rawText || "", v, key }));
    } catch (e) {
      const blocked = e?.code === "ERR_SSRF_BLOCKED";
      return { ok: false, ...(blocked ? { status: 403, error: "ssrf_blocked" } : {}), message: tz("连不上：{err}", { err: proxyPort().redactKey(e?.message || String(e), key).slice(0, 200) }) };
    }
  }
  const isBearer = v.protocol === "openai" || v.protocol === "codex-relay" || v.authStyle === "bearer";
  const cands = isBearer
    ? [...new Set([`${targetBase.replace(/\/(?:chat\/completions|responses|models)$/i, "")}/models`, proxyPort().modelsUrlOf(targetBase)])]
    : [geminiModelsUrlOf(targetBase)];
  const headers = isBearer ? { authorization: `Bearer ${key}` } : { "x-goog-api-key": key };
  try {
    let r = await fetchKeyed(cands[0], { headers, signal: AbortSignal.timeout(15000) });
    if (r.status === 404 && cands.length > 1) {
      try { await r.body?.cancel(); } catch { /* 释放 404 响应体 */ }
      r = await fetchKeyed(cands[1], { headers, signal: AbortSignal.timeout(15000) });
    }
    let text = "";
    try { text = await fetchText(r); }
    catch (e) { return { ok: false, status: r.status, message: tz("拉取模型清单失败：{msg}", { msg: proxyPort().redactKey(e?.message || String(e), key).slice(0, 200) }) }; }
    return finishFetch(parseProviderModelsPayload({ r, text, v, key }));
  } catch (e) {
    return { ok: false, message: tz("连不上：{err}", { err: proxyPort().redactKey(e?.message || String(e), key).slice(0, 200) }) };
  }
}
