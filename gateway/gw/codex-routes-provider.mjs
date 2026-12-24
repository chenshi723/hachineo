// ─────────────────────────────────────────────────────────────────────
//  codex-routes-provider.mjs —— Codex 中转站/API Key 路由校验与安全落盘（L2）
//
//  覆盖安全不变量：
//    · 空 prevBase 规范为 https://api.openai.com/v1 再做 sameUrlOrigin，杜绝跨源偷 Key
//    · 显式 baseUrl: "" 同步清空 ccapp-providers.json 与 api-providers.json
//    · allowCodexTunnelEndpoint / rebuildCodexTunnelAllowlist 仅在落盘成功且 !clearKey 后执行
//    · 保存/清空后温和驱逐对应分片（evictCodexShardsByAuth）并关闭旧代理（closeCodexIngress）
//    · /provider/models 强制执行 validateRelayBaseUrl + resolveAndPinHost SSRF 校验
// ─────────────────────────────────────────────────────────────────────
import http from "node:http";
import https from "node:https";
import { tz } from "./config.mjs";
import { readJsonObj, sendJson } from "./http.mjs";
import { loadAndroidTrustedCas, modelsUrlOf, normalizeBase, resolveAndPinHost } from "./provider-util.mjs";
import { CODEX_PRESETS, isCodexCustomId, isDynamicCodexCustomId } from "./engine-catalog.mjs";
import { PROVIDERS_CFG, allocateCodexCustomProviderId, providerById, providerConfigCommitSeq, upsertProvider } from "./providers.mjs";
import {
  DEFAULT_OPENAI_BASE,
  hasControlOrWs,
  normWireApi,
  parseProviderModelsPayload,
  sameEffectiveOrigin,
  sameUrlOrigin,
  validateCodexRelayUrlSync,
} from "./providers-sync.mjs";
import { expireModelCache, rememberFetchedWindows } from "./models.mjs";
import { allowCodexTunnelEndpoint, clearCodexTunnelEndpoints } from "./codex-tunnel.mjs";
import { closeCodexIngress } from "./codex-proxy.mjs";
import { redactSecrets } from "./codex-guard.mjs";
import {
  listCodexApiCredentials,
  loadCodexApiCredentials,
} from "./codex-auth.mjs";
import { evictCodexShardsByAuth } from "./codex-pool.mjs";

const TEST_PROBE_TIMEOUT_MS = 12_000;

export async function validateRelayBaseUrl(rawUrl) {
  const r = validateCodexRelayUrlSync(rawUrl, { allowLoopback: true });
  if (!r.ok) return { ok: false, status: r.status || 400, error: r.message || r.error };
  return r;
}

/** 清空并基于当前已存有效 HTTPS 中转站重建隧道允许列表 */
export function rebuildCodexTunnelAllowlist() {
  clearCodexTunnelEndpoints();
  const allowed = [];
  const seen = new Set();
  const addUrl = (raw) => {
    const s = String(raw || "").trim();
    if (!s || !s.startsWith("https://") || seen.has(s)) return;
    seen.add(s);
    if (allowCodexTunnelEndpoint(s)) allowed.push(s);
  };
  const cfgProvs = PROVIDERS_CFG?.providers || {};
  for (const p of Object.values(cfgProvs)) {
    if (p && p.group === "codex" && !p.login && p.apiKey && p.baseUrl) addUrl(p.baseUrl);
  }
  for (const c of listCodexApiCredentials()) {
    if (!c || !c.apiKey || !c.baseUrl) continue;
    const pid = String(c.providerId || "").trim();
    const cfgEntry = pid ? cfgProvs[pid] : null;
    if (cfgEntry) {
      if (cfgEntry.group === "codex" && !cfgEntry.login && cfgEntry.apiKey) addUrl(c.baseUrl);
    } else if (pid && Object.hasOwn(CODEX_PRESETS, pid) && !CODEX_PRESETS[pid].login) {
      addUrl(c.baseUrl);
    }
  }
  return allowed;
}

function parseModelIdsFromText(text) {
  try {
    const j = JSON.parse(String(text || ""));
    const arr = Array.isArray(j?.data) ? j.data : (Array.isArray(j?.models) ? j.models : []);
    const out = [];
    for (const item of arr) {
      const id = typeof item === "string" ? item.trim() : String(item?.id || item?.name || "").trim();
      if (id && !out.includes(id)) out.push(id);
    }
    return out;
  } catch { /* 非 JSON 或结构不符时返回空列表 */ return []; }
}

/** 兼容 resolveAndPinHost 返回 { address, family, addresses, lookup } 与 { ip, family, addresses } 两种结构 */
function extractPinnedCandidates(pinned, fallbackHostname) {
  const host = String(pinned?.hostname || fallbackHostname || "").replace(/^\[|\]$/g, "");
  const out = [];
  const seen = new Set();
  const pushOne = (addr, fam) => {
    const s = typeof addr === "string" ? addr.trim() : "";
    if (!s || seen.has(s)) return;
    seen.add(s);
    out.push({ address: s, family: fam === 6 || s.includes(":") ? 6 : 4 });
  };
  if (Array.isArray(pinned?.addresses)) {
    for (const item of pinned.addresses) {
      if (typeof item === "string") pushOne(item, null);
      else if (item && typeof item === "object") pushOne(item.address || item.ip, item.family);
    }
  }
  pushOne(pinned?.address || pinned?.ip, pinned?.family);
  return { host, candidates: out };
}

function makeCandidateLookup(addr, family) {
  return (_hostname, opts, cb) => {
    const callback = typeof opts === "function" ? opts : cb;
    const all = typeof opts === "object" && opts?.all === true;
    process.nextTick(() => {
      if (all) callback(null, [{ address: addr, family }]);
      else callback(null, addr, family);
    });
  };
}

function probeCandidateOnce(u, isHttps, mod, cas, apiKey, servername, candidate, usePinnedLookup, timeoutMs = TEST_PROBE_TIMEOUT_MS) {
  const start = Date.now();
  return new Promise((resolve) => {
    const req = mod.request(
      {
        protocol: u.protocol,
        hostname: u.hostname.replace(/^\[|\]$/g, ""),
        port: u.port || (isHttps ? 443 : 80),
        path: u.pathname + u.search,
        method: "GET",
        agent: false,
        timeout: Math.max(1000, Number(timeoutMs) || TEST_PROBE_TIMEOUT_MS),
        headers: {
          Accept: "application/json",
          ...(apiKey ? { Authorization: `Bearer ${apiKey}` } : {}),
        },
        lookup: usePinnedLookup || makeCandidateLookup(candidate.address, candidate.family),
        family: candidate.family,
        autoSelectFamily: false,
        ...(isHttps
          ? {
              servername,
              rejectUnauthorized: true,
              minVersion: "TLSv1.2",
              ...(cas.length > 0 ? { ca: cas } : {}),
            }
          : {}),
      },
      (upRes) => {
        const status = upRes.statusCode || 0;
        const ok = status >= 200 && status < 300;
        const chunks = [];
        let bytes = 0;
        upRes.on("data", (c) => {
          if (bytes < 512 * 1024) { chunks.push(c); bytes += c.length; }
        });
        upRes.on("end", () => {
          const text = chunks.length ? Buffer.concat(chunks).toString("utf8") : "";
          resolve({
            ok,
            networkError: false,
            upstreamStatus: status,
            latencyMs: Date.now() - start,
            models: ok ? parseModelIdsFromText(text) : [],
            rawText: text,
            error: ok ? "" : `HTTP ${status}`,
          });
        });
        upRes.on("error", () => {
          resolve({ ok, networkError: false, upstreamStatus: status, latencyMs: Date.now() - start, models: [], rawText: "", error: ok ? "" : `HTTP ${status}` });
        });
      },
    );
    req.on("timeout", () => { req.destroy(new Error("upstream probe timeout")); });
    req.on("error", (err) => {
      resolve({ ok: false, networkError: true, upstreamStatus: 0, latencyMs: Date.now() - start, models: [], rawText: "", error: redactSecrets(String(err?.message || err)) });
    });
    req.end();
  });
}

async function probeSingleModelsUrl(targetUrl, apiKey, allowLoopback, timeoutMs = TEST_PROBE_TIMEOUT_MS) {
  const u = new URL(targetUrl);
  const isHttps = u.protocol === "https:";
  const mod = isHttps ? https : http;
  const cas = isHttps ? loadAndroidTrustedCas() : [];
  const pinned = await resolveAndPinHost(u.hostname, { allowLoopback, allowTunFakeIp: isHttps });
  const { host: servername, candidates } = extractPinnedCandidates(pinned, u.hostname);
  if (!candidates.length) {
    throw Object.assign(new Error(`No pinned IP address for ${u.hostname}`), { code: "ERR_SSRF_BLOCKED" });
  }
  let last = null;
  for (let i = 0; i < candidates.length; i++) {
    const useFn = i === 0 && typeof pinned?.lookup === "function" ? pinned.lookup : null;
    last = await probeCandidateOnce(u, isHttps, mod, cas, apiKey, servername, candidates[i], useFn, timeoutMs);
    if (!last.networkError) return last;
  }
  return last;
}

export async function probeUpstreamModels(baseUrl, apiKey, allowLoopback, opts = {}) {
  const explicitModelsUrl = typeof opts?.modelsUrl === "string" ? opts.modelsUrl.trim() : "";
  const norm = normalizeBase(baseUrl || DEFAULT_OPENAI_BASE) || DEFAULT_OPENAI_BASE;
  const candidates = explicitModelsUrl
    ? [explicitModelsUrl]
    : [...new Set([`${norm}/models`, modelsUrlOf(norm)])];
  let last = { ok: false, networkError: false, upstreamStatus: 0, latencyMs: 0, models: [], rawText: "", error: "no endpoint" };
  for (let i = 0; i < candidates.length; i++) {
    last = await probeSingleModelsUrl(candidates[i], apiKey, allowLoopback, opts?.timeoutMs);
    if (last.ok || (last.upstreamStatus !== 404 && last.upstreamStatus !== 405)) break;
  }
  return last;
}

export async function handleCodexProviderSave(req, res) {
  const body = await readJsonObj(req, res);
  if (!body) return;
  const creating = body.create === true && !String(body.id || "").trim();
  const clearKey = body.clearKey === true;
  if (creating && clearKey) return sendJson(res, 400, { error: tz("不支持该接口预设") });
  const id = creating ? allocateCodexCustomProviderId() : (String(body.id || "codex-custom").trim() || "codex-custom");
  if (!id) return sendJson(res, 400, { error: tz("不支持该接口预设") });
  const existingProv = providerById(id);
  const presetMeta = Object.hasOwn(CODEX_PRESETS, id) ? CODEX_PRESETS[id] : null;
  const knownRegistered = creating
    ? isDynamicCodexCustomId(id)
    : Boolean((presetMeta && !presetMeta.login) || (existingProv && existingProv.group === "codex" && !existingProv.login));
  if (!knownRegistered) {
    return sendJson(res, isDynamicCodexCustomId(id) ? 404 : 400, { error: tz("不支持该接口预设") });
  }
  const existingCred = creating ? null : loadCodexApiCredentials({ providerId: id });
  const isFixedOfficialPreset = Boolean((existingProv || presetMeta) && !(existingProv || presetMeta).custom);
  const rawKey = String(body.apiKey || "").trim();
  if (rawKey && hasControlOrWs(rawKey)) {
    return sendJson(res, 400, { error: tz("API Key 不能包含空格或控制字符") });
  }
  const prevBase = existingProv?.baseUrl || existingCred?.baseUrl || "";
  const hasExplicitBase = Object.prototype.hasOwnProperty.call(body, "baseUrl") && body.baseUrl !== undefined;
  const rawBaseInput = hasExplicitBase ? String(body.baseUrl ?? "").trim() : prevBase;
  const explicitEmptyBase = hasExplicitBase && !rawBaseInput;
  const relayCheck = await validateRelayBaseUrl(rawBaseInput);
  if (!relayCheck.ok) {
    return sendJson(res, relayCheck.status || 400, { error: relayCheck.error });
  }
  if (!clearKey && relayCheck.normalized) {
    try {
      await resolveAndPinHost(relayCheck.host, {
        allowLoopback: relayCheck.isLoopback,
        allowTunFakeIp: relayCheck.normalized.startsWith("https://"),
      });
    } catch (err) {
      return sendJson(res, 403, { error: redactSecrets(String(err?.message || "blocked relay host")) });
    }
  }
  const nextBaseUrl = hasExplicitBase ? relayCheck.normalized : prevBase;
  if (creating && !nextBaseUrl) {
    return sendJson(res, 400, { error: tz("还没填接口地址") });
  }
  const savedKey = existingProv?.apiKey || existingCred?.apiKey || "";
  const sameOrigin = sameEffectiveOrigin(prevBase, nextBaseUrl);
  let effectiveKey = "";
  if (!clearKey) {
    if (rawKey) effectiveKey = rawKey;
    else if (savedKey && sameOrigin) effectiveKey = savedKey;
    else return sendJson(res, 400, { error: savedKey && !sameOrigin ? tz("更换接口地址域名时，需重新填写 API Key") : tz("先把 API Key 粘进来再保存") });
  }
  const defaultWireApi = (existingProv?.protocol === "codex-relay" || isCodexCustomId(id)) ? "chat_completions" : "responses";
  const wireApi = body.wireApi !== undefined
    ? normWireApi(body.wireApi)
    : normWireApi(existingProv?.wireApi || existingCred?.wireApi || defaultWireApi);

  const patch = {
    ...(creating ? { create: true } : {}),
    wireApi,
    ...(hasExplicitBase ? { baseUrl: nextBaseUrl } : {}),
    ...(clearKey ? { clearKey: true } : effectiveKey ? { apiKey: effectiveKey } : {}),
    ...(Object.prototype.hasOwnProperty.call(body, "label") ? { label: body.label } : {}),
    ...(typeof body.defaultModel === "string" ? { defaultModel: body.defaultModel.trim() } : {}),
    ...(Array.isArray(body.extraModels) ? { extraModels: body.extraModels } : {}),
    ...(Object.prototype.hasOwnProperty.call(body, "contextWindow") ? { contextWindow: body.contextWindow } : {}),
  };
  const up = upsertProvider(id, patch, { skipCodexCleanup: true });
  if (!up?.ok) {
    return sendJson(res, up?.status || 400, {
      error: up?.error || "failed to save provider",
      ...(up?.message ? { message: up.message } : {}),
    });
  }
  // 非自定义官方预设（如 codex-openai）绝不允许外部自定义 baseUrl 污染 api-providers.json；仅保留显式清空恢复默认语义
  const effectiveSavedBase = isFixedOfficialPreset
    ? (explicitEmptyBase ? "" : (up?.provider?.baseUrl || existingProv?.baseUrl || presetMeta?.baseUrl || ""))
    : (up?.provider?.baseUrl ?? nextBaseUrl);

  // 仅在保存/清理彻底成功后执行唯一一次隧道允许列表更新、优雅驱逐受影响分片并关闭旧回环代理
  rebuildCodexTunnelAllowlist();
  evictCodexShardsByAuth({ providerKey: id }, { immediate: false, reason: clearKey ? "provider_clear" : "provider_save" });
  await closeCodexIngress(id);
  expireModelCache();
  return sendJson(res, 200, {
    ok: true,
    id,
    label: up?.provider?.label || "",
    message: "saved",
    wireApi,
    baseUrl: effectiveSavedBase,
    hasKey: Boolean(effectiveKey),
    provider: up?.provider || null,
  });
}

export async function handleCodexProviderTest(req, res) {
  const body = await readJsonObj(req, res);
  if (!body) return;
  const isDraft = body.draft === true && !String(body.id || "").trim();
  const id = isDraft ? "codex-custom" : (String(body.id || "codex-custom").trim() || "codex-custom");
  const existingProv = isDraft ? null : providerById(id);
  const existingCred = isDraft ? null : loadCodexApiCredentials({ providerId: id });
  const prevBase = existingProv?.baseUrl || existingCred?.baseUrl || "";
  const rawBaseInput = String(body.baseUrl ?? "").trim() || prevBase;
  const defaultWireApi = (existingProv?.protocol === "codex-relay" || isCodexCustomId(id)) ? "chat_completions" : "responses";
  const wireApi = body.wireApi !== undefined
    ? normWireApi(body.wireApi)
    : normWireApi(existingProv?.wireApi || existingCred?.wireApi || defaultWireApi);
  const relayCheck = await validateRelayBaseUrl(rawBaseInput);
  if (!relayCheck.ok) {
    return sendJson(res, relayCheck.status || 400, { ok: false, detectedWireApi: wireApi, error: relayCheck.error });
  }
  let apiKey = String(body.apiKey || "").trim();
  if (!apiKey) {
    const savedKey = existingProv?.apiKey || existingCred?.apiKey || "";
    if (savedKey && sameEffectiveOrigin(prevBase, relayCheck.normalized)) apiKey = savedKey;
  }
  // 收紧回环探测：仅允许已持久化同源回环或 CCAPP_TEST 隔离测试，与 /provider/models 对齐防未保存回环 SSRF
  const allowLoopback = Boolean(
    relayCheck.isLoopback
    && ((prevBase && sameUrlOrigin(relayCheck.normalized, prevBase)) || process.env.CCAPP_TEST === "1"),
  );
  if (relayCheck.isLoopback && !allowLoopback) {
    return sendJson(res, 403, {
      ok: false,
      upstreamStatus: 0,
      latencyMs: 0,
      detectedWireApi: wireApi,
      error: "ssrf_blocked",
      message: tz("本机回环地址需先点击「保存」，再测试连接或拉取模型"),
    });
  }
  try {
    const probe = await probeUpstreamModels(relayCheck.normalized, apiKey, allowLoopback);
    return sendJson(res, probe.ok ? 200 : 502, {
      ok: probe.ok,
      upstreamStatus: probe.upstreamStatus,
      latencyMs: probe.latencyMs,
      detectedWireApi: wireApi,
      models: probe.models || [],
      message: probe.ok ? "ok" : "",
      ...(probe.error ? { error: probe.error } : {}),
    });
  } catch (err) {
    return sendJson(res, 403, {
      ok: false,
      upstreamStatus: 0,
      latencyMs: 0,
      detectedWireApi: wireApi,
      error: redactSecrets(String(err?.message || "upstream blocked")),
    });
  }
}

export async function handleCodexProviderModels(req, res) {
  const body = await readJsonObj(req, res);
  if (!body) return;
  const commitSeq0 = providerConfigCommitSeq();
  const isDraft = body.draft === true && !String(body.id || "").trim();
  const id = isDraft ? "codex-custom" : (String(body.id || "codex-custom").trim() || "codex-custom");
  const existingProv = isDraft ? null : providerById(id);
  const existingCred = isDraft ? null : loadCodexApiCredentials({ providerId: id });
  const prevBase = existingProv?.baseUrl || existingCred?.baseUrl || "";
  const hasExplicitBase = Object.prototype.hasOwnProperty.call(body, "baseUrl") && String(body.baseUrl ?? "").trim() !== "";
  const rawBase = hasExplicitBase ? String(body.baseUrl).trim() : prevBase;
  const relayCheck = await validateRelayBaseUrl(rawBase);
  if (!relayCheck.ok) {
    return sendJson(res, relayCheck.status || 400, { ok: false, models: [], error: relayCheck.error });
  }
  const savedKey = existingProv?.apiKey || existingCred?.apiKey || "";
  const apiKey = String(body.apiKey || "").trim()
    || (savedKey && sameEffectiveOrigin(prevBase, relayCheck.normalized) ? savedKey : "");
  // 仅当目标回环地址已显式持久化为该厂商地址（且非网关自端口）时放行回环探测，拒绝任意未保存回环 SSRF
  const allowLoopback = Boolean(
    relayCheck.isLoopback
    && prevBase
    && sameUrlOrigin(relayCheck.normalized, prevBase),
  );
  if (relayCheck.isLoopback && !allowLoopback) {
    return sendJson(res, 403, {
      ok: false,
      models: [],
      error: "ssrf_blocked",
      message: tz("本机回环地址需先点击「保存」，再测试连接或拉取模型"),
    });
  }
  try {
    const probe = await probeUpstreamModels(relayCheck.normalized, apiKey, allowLoopback);
    if (!probe.ok) {
      return sendJson(res, 502, {
        ok: false,
        models: [],
        ...(probe.error ? { error: probe.error } : {}),
      });
    }
    const parsed = parseProviderModelsPayload({
      r: { ok: true, status: probe.upstreamStatus || 200 },
      text: probe.rawText || "",
      v: existingProv || { id, protocol: "codex-relay" },
      key: apiKey,
    });
    if (!parsed.ok) {
      return sendJson(res, 502, {
        ok: false,
        models: [],
        error: parsed.message || probe.error || "invalid models payload",
      });
    }
    const models = (parsed.models || []).map((m) => ({
      id: m.id,
      name: m.id,
      contextWindow: Number(m.contextWindow) || 0,
    }));
    const liveProv = !isDraft && id && providerConfigCommitSeq() === commitSeq0 ? providerById(id) : null;
    if (liveProv && (!liveProv.custom || Boolean(liveProv.baseUrl)) && sameEffectiveOrigin(liveProv.baseUrl || "", relayCheck.normalized)) {
      rememberFetchedWindows(liveProv, models);
    }
    return sendJson(res, 200, { ok: true, models });
  } catch (err) {
    return sendJson(res, 403, {
      ok: false,
      models: [],
      error: redactSecrets(String(err?.message || "upstream blocked")),
    });
  }
}
