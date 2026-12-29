// ─────────────────────────────────────────────────────────────────────
//  provider-upsert.mjs —— 厂商配置校验、保存、凭据同步与热更新逻辑（L2 层）
// ─────────────────────────────────────────────────────────────────────
import { log, tz } from "./config.mjs";
import { pruneDisallowedModelSettings } from "./settings-store.mjs";
import { RUNS, hasProviderAcpIdleBurst } from "./runs.mjs";
import {
  MAX_PROXY_MAX_CONCURRENCY, MIN_PROXY_MAX_CONCURRENCY, parseProxyMaxConcurrency, proxyPort,
} from "./engine-port.mjs";
import { MAX_DYNAMIC_CODEX_CUSTOM, isDynamicCodexCustomId, sanitizeProviderLabel } from "./engine-catalog.mjs";
import {
  applyContextWindowPatch, applyExtraModelsPatch, cleanupCodexProviderRuntime,
  evictCodexShardsForConfigChange, isCodexApiPreset, plainRemote, sameEffectiveOrigin,
  syncCodexApiProviderStore, validateCodexRelayUrlSync, validateOpenAiCompatFields,
} from "./providers-sync.mjs";
import { composeProvider, isCodexEngine, openAiConfiguredModels, presetOf } from "./provider-presets.mjs";

export function runUpsertProvider(id, b, opts = {}, ctx) {
  const {
    allocateCodexCustomProviderId, getRawProviders, getProvidersCfg, getActiveProviderId,
    saveProvidersRaw, setPendingCodexCleanup, applyProvider, notifyProviderConfigCommitted,
    clearProviderKeyCache, providerView,
  } = ctx;
  const skipCodexCleanup = opts?.skipCodexCleanup === true;
  if (!id && b?.create === true && isCodexEngine()) id = allocateCodexCustomProviderId();
  const pre = presetOf(id);
  if (!pre) return { error: "unknown_provider", message: tz("不支持该接口预设") };
  const rawMap = getRawProviders();
  const isNewDynamic = isDynamicCodexCustomId(id) && !rawMap[id];
  if (isNewDynamic && (b.clearKey || b.create !== true)) return { error: "unknown_provider", status: b.clearKey ? 400 : 404, message: tz("不支持该接口预设") };
  if (isNewDynamic && Object.keys(rawMap).filter(isDynamicCodexCustomId).length >= MAX_DYNAMIC_CODEX_CUSTOM) {
    return { error: "too_many_providers", status: 400, message: tz("最多可添加 {n} 个自定义兼容接口", { n: MAX_DYNAMIC_CODEX_CUSTOM }) };
  }
  const prevRaw = rawMap[id] || {};
  const cur = { ...prevRaw };
  let keyCleared = false;
  const str = (v) => String(v == null ? "" : v).trim();
  const customEditable = (pre.custom || pre.group === "codex") && (
    (pre.custom && "baseUrl" in b && str(b.baseUrl) !== str(prevRaw.baseUrl || pre.baseUrl)) ||
    (pre.custom && "modelsUrl" in b && str(b.modelsUrl) !== str(prevRaw.modelsUrl || "")) ||
    (pre.custom && pre.group === "codex" && "label" in b) ||
    "contextWindow" in b || "extraModels" in b || "wireApi" in b ||
    (pre.protocol === "openai" && "maxConcurrency" in b)
  );
  if (!pre.login && "apiKey" in b && !str(b.apiKey) && !cur.apiKey && !b.clearKey && !customEditable
    && !["defaultModel", "fastModel"].some((k) => k in b && str(b[k]) && str(b[k]) !== str(cur[k]))) {
    return { error: "need_key", message: tz("先把 API Key 粘进来再保存") };
  }
  let keyIgnored = false;
  if (pre.login && "apiKey" in b && str(b.apiKey)) keyIgnored = true;
  if ("apiKey" in b && str(b.apiKey) && !keyIgnored) cur.apiKey = str(b.apiKey);
  if (b.clearKey) delete cur.apiKey;
  if ("inlineImages" in b) {
    if (b.inlineImages === true) cur.inlineImages = true;
    else if (pre.inlineImages) cur.inlineImages = false;
    else delete cur.inlineImages;
  }
  for (const k of ["defaultModel", "fastModel"]) if (k in b) { if (str(b[k])) cur[k] = str(b[k]); else delete cur[k]; }
  if (pre.group === "codex" && !pre.login && "wireApi" in b) {
    const w = str(b.wireApi).toLowerCase();
    cur.wireApi = (w === "chat" || w === "chat_completions" || w === "chat-completions") ? "chat_completions" : "responses";
  }
  if (pre.custom && pre.group === "codex" && "label" in b) {
    const lbl = sanitizeProviderLabel(b.label);
    if (lbl) cur.label = lbl; else delete cur.label;
  }
  if (!pre.custom && pre.group === "codex" && !pre.login) {
    const xmErr = applyExtraModelsPatch(cur, b);
    if (xmErr) return xmErr;
    const cwErr = applyContextWindowPatch(cur, b);
    if (cwErr) return cwErr;
  }
  const isCodexApi = isCodexApiPreset(id, pre);
  const explicitEmptyBase = "baseUrl" in b && !str(b.baseUrl);
  if (isCodexApi && !pre.custom) {
    if ("baseUrl" in b && str(b.baseUrl)) {
      const chk = validateCodexRelayUrlSync(str(b.baseUrl));
      if (!chk.ok) return { error: chk.error, status: chk.status, message: chk.message };
    } else if (explicitEmptyBase) {
      delete cur.baseUrl;
    }
    if ("modelsUrl" in b && str(b.modelsUrl)) {
      const mchk = validateCodexRelayUrlSync(str(b.modelsUrl));
      if (!mchk.ok) return { error: mchk.error, status: mchk.status, message: mchk.message };
    }
  }
  if (pre.custom) {
    cur.protocol = pre.protocol === "openai" ? "openai" : (pre.protocol === "codex-relay" ? "codex-relay" : "gemini");
    if ("baseUrl" in b) {
      const u = str(b.baseUrl);
      if (isCodexApi) {
        const chk = validateCodexRelayUrlSync(u);
        if (!chk.ok) return { error: chk.error, status: chk.status, message: chk.message };
        if (chk.normalized) cur.baseUrl = chk.normalized; else delete cur.baseUrl;
      } else {
        if (u && !/^https?:\/\//i.test(u)) return { error: "bad_baseUrl", message: tz("端点地址要以 http:// 或 https:// 开头") };
        if (u) {
          if (pre.protocol === "openai") {
            try { cur.baseUrl = proxyPort().normalizeBase(u); }
            catch (e) { return { error: "bad_baseUrl", message: tz("端点地址不对：{msg}", { msg: e.message }) }; }
          } else cur.baseUrl = u.replace(/\/+$/, "");
        } else delete cur.baseUrl;
      }
    }
    if ("modelsUrl" in b) {
      const mu = str(b.modelsUrl);
      if (isCodexApi && mu) {
        const mchk = validateCodexRelayUrlSync(mu);
        if (!mchk.ok) return { error: mchk.error, status: mchk.status, message: mchk.message };
      }
      cur.modelsUrl = mu;
    }
    const cwErr = applyContextWindowPatch(cur, b);
    if (cwErr) return cwErr;
    const xmErr = applyExtraModelsPatch(cur, b);
    if (xmErr) return xmErr;
    if (pre.protocol === "openai" && "maxConcurrency" in b) {
      if (b.maxConcurrency === null || (typeof b.maxConcurrency === "string" && b.maxConcurrency.trim() === "")) {
        delete cur.maxConcurrency;
      } else {
        const mc = parseProxyMaxConcurrency(b.maxConcurrency);
        if (mc != null) {
          cur.maxConcurrency = mc;
        } else {
          return {
            error: "bad_max_concurrency",
            message: tz("并发上限需为 {min} 到 {max} 之间的整数", { min: MIN_PROXY_MAX_CONCURRENCY, max: MAX_PROXY_MAX_CONCURRENCY }),
          };
        }
      }
    }
    if (isNewDynamic && !cur.baseUrl) return { error: "bad_baseUrl", message: tz("还没填接口地址") };
    if (isNewDynamic && !String(cur.apiKey || "").trim()) return { error: "need_key", message: tz("先把 API Key 粘进来再保存") };
    if (pre.protocol === "openai" && !b.clearKey) {
      const compatErr = validateOpenAiCompatFields(composeProvider(id, cur));
      if (compatErr) return compatErr;
    }
    const origin = (u) => { try { return new URL(u).origin; } catch { return u || ""; } };
    const prevEff = composeProvider(id, prevRaw), nextEff = composeProvider(id, cur);
    const newRecipient = isCodexApi
      ? (!sameEffectiveOrigin(prevEff.baseUrl, nextEff.baseUrl)
        || !sameEffectiveOrigin(prevEff.modelsUrl || prevEff.baseUrl, nextEff.modelsUrl || nextEff.baseUrl))
      : (origin(nextEff.baseUrl) !== origin(prevEff.baseUrl)
        || origin(nextEff.modelsUrl || nextEff.baseUrl) !== origin(prevEff.modelsUrl || prevEff.baseUrl));
    if (cur.apiKey && !("apiKey" in b && str(b.apiKey)) && newRecipient) {
      delete cur.apiKey;
      keyCleared = true;
    }
  }
  const conn = (v) => [
    v.apiKey, v.baseUrl, v.modelsUrl, v.wireApi,
    ...(pre.protocol === "openai" ? [v.defaultModel] : []),
  ].map((x) => String(x || "")).join("\0");
  const connChanged = conn(prevRaw) !== conn(cur);
  if (connChanged && ([...RUNS.values()].some((r) => !r.ended && r.provider === id) || hasProviderAcpIdleBurst(id)))
    return { error: "busy", status: 409, message: tz("这一家正在用，等这一轮跑完再改地址或密钥。") };
  if (pre.login && cur.apiKey) { delete cur.apiKey; keyCleared = true; }
  const previous = rawMap[id];
  rawMap[id] = cur;
  try { saveProvidersRaw(); }
  catch (error) {
    const liveRaw = getRawProviders();
    if (previous === undefined) delete liveRaw[id]; else liveRaw[id] = previous;
    throw error;
  }
  if (pre.protocol === "openai") {
    const effNext = composeProvider(id, cur);
    if (b.clearKey || keyCleared || connChanged) {
      proxyPort().closeIngress();
    } else {
      proxyPort().updateConcurrency(effNext.maxConcurrency, effNext);
      proxyPort().updateModels(effNext);
    }
    if (id === getActiveProviderId()) {
      pruneDisallowedModelSettings(openAiConfiguredModels(effNext));
    }
  }
  if (isCodexApi) {
    const effNext = composeProvider(id, cur);
    let synced = false;
    try {
      synced = Boolean(syncCodexApiProviderStore({
        id, apiKey: effNext.apiKey || "", baseUrl: explicitEmptyBase ? "" : (effNext.baseUrl || ""),
        wireApi: effNext.wireApi || (pre.protocol === "codex-relay" ? "chat_completions" : "responses"),
        defaultModel: effNext.defaultModel || "",
        extraModels: Array.isArray(effNext.extraModels) ? effNext.extraModels : ("extraModels" in b ? [] : undefined),
        clearKey: Boolean(b.clearKey || keyCleared),
      }));
    } catch (e) { log(`[provider] 同步 ${id} 凭据异常，执行回滚: ${e?.code || e?.message || e}`); }
    if (!synced) {
      const liveRaw = getRawProviders();
      if (previous === undefined) delete liveRaw[id]; else liveRaw[id] = previous;
      try { saveProvidersRaw(); } catch (e) { log(`[provider] 回滚 ${id} 失败: ${e?.message || e}`); }
      return { ok: false, error: "codex_creds_sync_failed", status: 500, message: tz("保存接口凭据失败，配置已回滚。") };
    }
    if (!skipCodexCleanup && (b.clearKey || keyCleared || connChanged)) {
      setPendingCodexCleanup(cleanupCodexProviderRuntime({ id, reason: (b.clearKey || keyCleared) ? "provider_clear" : "provider_save", providersMap: getProvidersCfg().providers })
        .catch((e) => log(`[provider] Codex 清理异常 (${id}): ${e?.message || e}`)));
    } else if (!skipCodexCleanup && (prevRaw.contextWindow !== cur.contextWindow || String(prevRaw.defaultModel || "") !== String(cur.defaultModel || "") || JSON.stringify(prevRaw.extraModels || null) !== JSON.stringify(cur.extraModels || null))) {
      evictCodexShardsForConfigChange(id, "provider_model_config_changed");
    }
  }
  const baseOriginChanged = !sameEffectiveOrigin(prevRaw.baseUrl || pre.baseUrl || "", cur.baseUrl || pre.baseUrl || "");
  if (id === getActiveProviderId()) applyProvider();
  notifyProviderConfigCommitted({ id, reason: "upsert", baseOriginChanged });
  if (b.clearKey || keyCleared) clearProviderKeyCache(id);
  log(`[provider] 已保存 ${id}${"apiKey" in b && str(b.apiKey) && !keyIgnored ? "（含密钥）" : ""}`);
  const effBase = composeProvider(id, cur).baseUrl;
  return { ok: true, id, provider: providerView(id, getProvidersCfg().providers[id]), ...(keyCleared ? { keyCleared: true } : {}),
    ...(keyIgnored ? { keyIgnored: true, warning: tz("登录类厂商不用填 API Key，登录走官方流程；这次填的密钥没有保存。") } : {}),
    ...(plainRemote(effBase) ? { plainHttp: true, warning: tz("这个地址是明文 http，密钥和对话内容会不加密地发到对方机器上；能用 https 就换成 https。") } : {}) };
}
