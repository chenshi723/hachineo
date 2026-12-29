// ─────────────────────────────────────────────────────────────────────
//  provider-presets.mjs —— 厂商预设目录、配置合成、模型辅助与视图投影（L1 层）
// ─────────────────────────────────────────────────────────────────────
import { CFG, log } from "./config.mjs";
import { cleanModels, extraModelsOf } from "./model-codec.mjs";
import { isObj } from "./statefile.mjs";
import { sealed } from "./edition.mjs";
import {
  DEFAULT_PROXY_MAX_CONCURRENCY, PROXY_MODEL_RE, getEngineName, isEnginePortsBound,
  normalizeProxyMaxConcurrency, parseProxyMaxConcurrency,
} from "./engine-port.mjs";
import {
  AGY_FALLBACK_MODELS, CODEX_PRESETS, engineProfile, isCodexCustomId,
  isDynamicCodexCustomId, sanitizeProviderLabel,
} from "./engine-catalog.mjs";

export const RETIRED_PRESET_IDS = new Set([
  "local", "antigravity-adc", "anthropic", "anthropic-key",
  "deepseek", "glm", "qwen", "kimi", "minimax", "ark", "mimo", "stepfun", "qianfan", "hunyuan", "longcat", "xai", "meta",
]);
export const RETIRED_CUSTOM_IDS = new Set();

export const isCodexEngine = () => engineProfile(CFG.engine || (isEnginePortsBound() ? getEngineName() : null)).isCodex;
export const isOpenAiDevEnabled = () => !sealed();
export const isAgyOnlyMode = () => !isCodexEngine();

export const PRESETS = {
  antigravity: {
    label: "Google Antigravity 订阅登录", labelEn: "Google Antigravity sign-in", group: "antigravity", login: true, nativeModels: true, inlineImages: true,
    authType: "oauth-personal", baseUrl: "https://antigravity.google", authStyle: "oauth", defaultModel: null,
    hint: "使用个人 Google 账户（Free / Pro / Ultra）登录 Antigravity CLI，通过官方 ACP 协议本地运行，网关不碰凭据。",
    hintEn: "Sign in with a personal Google account (Free / Pro / Ultra) via official Antigravity CLI ACP; the gateway never touches credentials.",
    fallbackModels: AGY_FALLBACK_MODELS,
  },
  "antigravity-enterprise": {
    label: "Google Cloud / Gemini Enterprise", labelEn: "Google Cloud / Gemini Enterprise", group: "antigravity", login: true, nativeModels: true, inlineImages: true,
    authType: "oauth-business", baseUrl: "https://aiplatform.googleapis.com", authStyle: "oauth", defaultModel: null,
    hint: "适用于企业 SSO / Google Cloud 项目（Gemini Enterprise 或 Pay As You Go），同样由官方 agy CLI 完成登录。",
    hintEn: "For Gemini Enterprise / Google Cloud SSO authentication through the official agy CLI.",
    fallbackModels: [
      { id: "gemini-4-neon", name: "Gemini 4 Neon", context_window: 0, input_modalities: ["text", "image"], effort: { supported_levels: ["low", "medium", "high", "xhigh"], default_level: "high" } },
      { id: "gemini-4-carbon", name: "Gemini 4 Carbon", context_window: 0, input_modalities: ["text", "image"], effort: { supported_levels: ["low", "medium", "high"], default_level: "high" } },
      { id: "gemini-3.8-flash", name: "Gemini 3.8 Flash", context_window: 0, input_modalities: ["text", "image"], effort: { supported_levels: ["low", "medium", "high"], default_level: "high" } },
      { id: "claude-opus-5-5", name: "Claude Opus 5.5", context_window: 0, input_modalities: ["text", "image"], effort: { supported_levels: ["low", "medium", "high"], default_level: "high" } },
    ],
  },
  "gemini-key": {
    label: "Gemini API Key (AI Studio)", labelEn: "Gemini API Key (AI Studio)", group: "antigravity", nativeModels: true, inlineImages: true,
    authType: "gemini-api-key", authStyle: "gemini-api-key", modelsAuth: "x-goog-api-key",
    baseUrl: "https://generativelanguage.googleapis.com",
    modelsUrl: "https://generativelanguage.googleapis.com/v1beta/models",
    keyUrl: "https://aistudio.google.com/apikey",
    defaultModel: "gemini-3.8-flash", fastModel: "gemini-3.8-flash",
    hint: "使用 Google AI Studio 的 Gemini API Key：自动写入 ~/.gemini/antigravity-cli/settings.json（modelProvider=gemini）并注入 GEMINI_API_KEY。",
    hintEn: "Uses a Google AI Studio Gemini API key: sets modelProvider=gemini in ~/.gemini/antigravity-cli/settings.json and exports GEMINI_API_KEY.",
    fallbackModels: [
      { id: "gemini-4-neon", name: "Gemini 4 Neon", context_window: 0, input_modalities: ["text", "image"] },
      { id: "gemini-4-carbon", name: "Gemini 4 Carbon", context_window: 0, input_modalities: ["text", "image"] },
      { id: "gemini-4-argon", name: "Gemini 4 Argon", context_window: 0, input_modalities: ["text", "image"] },
      { id: "gemini-3.8-flash", name: "Gemini 3.8 Flash", context_window: 0, input_modalities: ["text", "image"] },
      { id: "gemini-3.1-pro", name: "Gemini 3.1 Pro", context_window: 0, input_modalities: ["text", "image"] },
    ],
  },
  "gemini-custom": {
    label: "自定义 Gemini 兼容端点", labelEn: "Custom Gemini-compatible endpoint", group: "antigravity", custom: true, nativeModels: false, inlineImages: true,
    authType: "gemini-api-key", authStyle: "gemini-api-key", modelsAuth: "x-goog-api-key", protocol: "gemini",
    baseUrl: "https://generativelanguage.googleapis.com",
    modelsUrl: "",
    defaultModel: "gemini-3.8-flash", fastModel: "gemini-3.8-flash",
    hint: "通过 GOOGLE_GEMINI_BASE_URL + GEMINI_API_KEY 指向任意 Gemini 兼容代理或自建端点。",
    hintEn: "Points agy to any Gemini-compatible endpoint via GOOGLE_GEMINI_BASE_URL and GEMINI_API_KEY.",
    fallbackModels: [
      { id: "gemini-4-neon", name: "Gemini 4 Neon", context_window: 0, input_modalities: ["text", "image"] },
      { id: "gemini-3.8-flash", name: "Gemini 3.8 Flash", context_window: 0, input_modalities: ["text", "image"] },
      { id: "gemini-3.1-pro", name: "Gemini 3.1 Pro", context_window: 0, input_modalities: ["text", "image"] },
    ],
  },
  openai: {
    label: "OpenAI 兼容接口（仅开发调试）", labelEn: "OpenAI-compatible endpoint (dev only)", group: "antigravity", custom: true, nativeModels: false, inlineImages: true,
    authType: "gemini-api-key", authStyle: "bearer", modelsAuth: "bearer", protocol: "openai",
    baseUrl: "",
    modelsUrl: "",
    defaultModel: "",
    maxConcurrency: DEFAULT_PROXY_MAX_CONCURRENCY,
    hint: "仅开发版供开发者交叉测试使用（正式发行版已下线）。通过网关内置的 Gemini→OpenAI 适配层连接接口，上游 Key 不出网关。",
    hintEn: "Dev-only bridge for local cross-testing (disabled in release builds). Connects Chat Completions endpoints via the local Gemini adapter; the upstream key never leaves the gateway.",
    fallbackModels: [],
  },
};
Object.setPrototypeOf(PRESETS, null);

export const bare = (o) => Object.assign(Object.create(null), o);
export const activePresets = () => (isCodexEngine() ? CODEX_PRESETS : PRESETS);
export const isBuiltinEnabled = (id) => Boolean(id && activePresets()[id] && (id !== "openai" || isOpenAiDevEnabled()));
export const isDynamicCodexEnabled = (id) => isCodexEngine() && isDynamicCodexCustomId(id);
export const presetOf = (id) => (isBuiltinEnabled(id) ? activePresets()[id] : (isDynamicCodexEnabled(id) ? CODEX_PRESETS["codex-custom"] : null));
export const isPresetEnabled = (id) => Boolean(presetOf(id));

export function isLegacyRetiredProvider(id) {
  if (typeof id !== "string") return false;
  if (id === "openai" && !isOpenAiDevEnabled()) return true;
  return RETIRED_PRESET_IDS.has(id) || RETIRED_CUSTOM_IDS.has(id) || /^custom-(?:\d+|openai-bridge.*)$/.test(id);
}

const USER_FIELDS = ["apiKey", "apiKeyEnv", "defaultModel", "fastModel", "extraEnv", "inlineImages", "wireApi"];
const STR_FIELDS = ["defaultModel", "fastModel", "apiKey", "apiKeyEnv", "baseUrl", "modelsUrl", "wireApi", "label"];
const CUSTOM_APIKEYENV_WARNED = new Set();

function cleanRaw(id, raw) {
  if (!raw || !STR_FIELDS.some((k) => raw[k] != null && typeof raw[k] !== "string")) return raw;
  const out = { ...raw };
  for (const k of STR_FIELDS) if (out[k] != null && typeof out[k] !== "string") { log(`⚠️ 接口 ${id} 的 ${k} 不是字符串，不用`); delete out[k]; }
  return out;
}

export function composeProvider(id, raw) {
  const pre = presetOf(id);
  if (!pre) return null;
  raw = cleanRaw(id, raw);
  const v = { ...pre };
  for (const k of USER_FIELDS) {
    if (pre.login && (k === "apiKey" || k === "apiKeyEnv")) continue;
    if (pre.custom && k === "apiKeyEnv") {
      if (raw && raw.apiKeyEnv && !CUSTOM_APIKEYENV_WARNED.has(id)) {
        CUSTOM_APIKEYENV_WARNED.add(id);
        log(`⚠️ [厂商] 自定义端点 ${id} 的 apiKeyEnv 已停用（安全边界，避免分享配置外泄环境变量），请改用 API Key 字段填写密钥`);
      }
      continue;
    }
    if (raw && raw[k] != null && raw[k] !== "") v[k] = raw[k];
  }
  if ((pre.custom || pre.group === "codex") && raw) {
    if (pre.custom && pre.group === "codex") {
      const lbl = sanitizeProviderLabel(raw.label);
      if (lbl) { v.label = lbl; v.labelEn = lbl; }
      else if (isDynamicCodexCustomId(id)) { const suf = id.slice(13); v.label = `自定义接口 (${suf})`; v.labelEn = `Custom API Endpoint (${suf})`; }
    }
    if (pre.custom && typeof raw.baseUrl === "string" && raw.baseUrl.trim()) v.baseUrl = raw.baseUrl.trim().replace(/\/+$/, "");
    if (pre.custom && "modelsUrl" in raw && typeof raw.modelsUrl === "string") v.modelsUrl = raw.modelsUrl.trim();
    const cw = Number(raw.contextWindow);
    if ((pre.custom || (pre.group === "codex" && !pre.login)) && Number.isInteger(cw) && cw >= 1024 && cw <= 16777216) v.contextWindow = cw;
    if (Array.isArray(raw.extraModels)) {
      const cleanExtra = extraModelsOf(raw);
      if (cleanExtra.length) v.extraModels = cleanExtra;
    }
    if (pre.protocol === "openai") {
      const mc = parseProxyMaxConcurrency(raw.maxConcurrency);
      if (mc != null) v.maxConcurrency = mc;
    }
  }
  if (raw && Array.isArray(raw.fallbackModels) && raw.fallbackModels.length) v.fallbackModels = cleanModels(raw.fallbackModels);
  if (Array.isArray(v.fallbackModels)) v.fallbackModels = cleanModels(v.fallbackModels);
  return v;
}

export function provShape(j) {
  if (!isObj(j)) return undefined;
  const providers = bare({});
  if (isObj(j.providers)) for (const [k, v] of Object.entries(j.providers)) if (isObj(v)) providers[k] = v;
  return { ...j, providers };
}

export function openAiConfiguredModels(p) {
  if (!p || p.protocol !== "openai") return [];
  const out = [], seen = new Set();
  const add = (raw) => {
    const id = typeof raw === "string" ? raw.trim() : "";
    if (!id || seen.has(id) || !PROXY_MODEL_RE.test(id)) return;
    seen.add(id);
    out.push(id);
  };
  add(p.defaultModel);
  add(p.fastModel);
  for (const e of extraModelsOf(p)) add(e.id);
  return out;
}

export function isOpenAiConfiguredModel(p, id) {
  const s = typeof id === "string" ? id.trim() : "";
  return !!s && openAiConfiguredModels(p).includes(s);
}

export function resolveOpenAiModel(p, want) {
  if (!p || p.protocol !== "openai") return typeof want === "string" ? want.trim() : "";
  const w = typeof want === "string" ? want.trim() : "";
  if (w && isOpenAiConfiguredModel(p, w)) return w;
  return String(p.defaultModel || "").trim();
}

export function acpAuthType(p) {
  if (!p) return null;
  if (p.authType) return p.authType;
  if (p.login) return "oauth-personal";
  if (p.protocol === "gemini") return "gemini-api-key";
  return `${p.id}-api-key`;
}

export function hasAcpKeyChannel(p) {
  if (!p) return false;
  if (p.login) return true;
  if (p.id === "codex-openai" || isCodexCustomId(p.id) || p.group === "codex" || p.protocol === "codex-relay" || p.authType === "openai-api-key") return true;
  if (p.protocol === "openai") return true;
  if (p.authType === "gemini-api-key" || p.authStyle === "gemini-api-key" || p.protocol === "gemini") return true;
  if (p.authType && /^(oauth-personal|oauth-business)$/.test(p.authType)) return true;
  return false;
}

export function usesAcp(p) {
  return Boolean(p && p.group !== "codex" && p.protocol !== "codex-relay");
}

export function buildProviderView(id, v, { activeId, plainRemoteFn }) {
  const key = String(v.apiKey || "").trim();
  return {
    id, label: v.label || id, labelEn: v.labelEn || "", group: v.group || "antigravity", custom: !!v.custom,
    login: !!v.login, nativeModels: !!v.nativeModels,
    baseUrl: v.baseUrl || "", modelsUrl: v.modelsUrl || "", authStyle: v.authStyle || "gemini-api-key",
    protocol: v.protocol === "gemini" || v.protocol === "openai" || v.protocol === "codex-relay" ? v.protocol : "",
    ...(v.group === "codex" && !v.login ? { wireApi: (v.wireApi === "chat_completions" || (!v.wireApi && v.protocol === "codex-relay")) ? "chat_completions" : "responses" } : {}),
    defaultModel: v.defaultModel || null, fastModel: v.fastModel || null, inlineImages: !!v.inlineImages, contextWindow: Number(v.contextWindow) || 0,
    ...(v.protocol === "openai" ? { maxConcurrency: normalizeProxyMaxConcurrency(v.maxConcurrency) } : {}),
    extraModels: (v.custom || v.group === "codex") ? extraModelsOf(v) : [],
    keyUrl: v.keyUrl || null, hint: v.hint || "", hintEn: v.hintEn || "",
    hasKey: !v.login && !!key, keyTail: !v.login && key ? key.slice(-4) : "",
    noAcpKeyChannel: !hasAcpKeyChannel(v),
    plainHttp: plainRemoteFn(v.baseUrl),
    active: id === activeId,
  };
}
