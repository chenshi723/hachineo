import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, log, tz } from "./config.mjs";
import { SETTINGS, SETTINGS_HAD_LEGACY_KEYS, saveSettings } from "./settings-store.mjs";
import { MODEL_ID_RE, cleanModels, extraModelsOf, normalizeModels, okWindow } from "./model-codec.mjs";
export { MODEL_ID_RE, extraModelsOf };
import { RUNS, hasProviderAcpIdleBurst } from "./runs.mjs";
import { NEXT, fetchText, readJsonObj, sendJson } from "./http.mjs";
import { readSmallFile } from "./saferead.mjs";
import { isObj, loadState, saveState, stateUnread } from "./statefile.mjs";
import { onShutdown } from "./crashguard.mjs";
import { sealed } from "./edition.mjs";
import {
  DEFAULT_PROXY_MAX_CONCURRENCY, MAX_PROXY_MAX_CONCURRENCY, MIN_PROXY_MAX_CONCURRENCY, PROXY_MODEL_RE,
  getEngineName, isEnginePortsBound, normalizeProxyMaxConcurrency, parseProxyMaxConcurrency, proxyPort,
} from "./engine-port.mjs";
import { AGY_FALLBACK_MODELS, CODEX_PRESETS, MAX_DYNAMIC_CODEX_CUSTOM, engineProfile, isCodexCustomId, isDynamicCodexCustomId, sanitizeProviderLabel } from "./engine-catalog.mjs";
import {
  allocateDynamicCodexId, applyContextWindowPatch, applyExtraModelsPatch, cleanupCodexProviderRuntime,
  evictCodexShardsForConfigChange, fetchKeyed, geminiModelsUrlOf, isCodexApiPreset, modelsUrlOk, normalizeFetchBase,
  parseProviderModelsPayload, plainRemote, sameEffectiveOrigin, syncCodexApiProviderStore,
  testOpenAiCompatible, validateCodexRelayUrlAsync, validateCodexRelayUrlSync, validateOpenAiCompatFields,
} from "./providers-sync.mjs";
export { fetchKeyed, modelsUrlOk };

// ── 厂商配置（正式发行版 4 个内置预设：Google OAuth 订阅与企业、Gemini API Key 官方与自定义；开发版 !sealed() 额外开放 openai 交叉测试桥）──
const PROVIDERS_FILE = path.join(CFG.home, "ccapp-providers.json");
export const SEED_FILE = process.env.CCAPP_SEED || "/sdcard/DeepSeekHarness/claude-apk/config.json";

// 配置文件缺失时的最小兜底（Codex 回落 ChatGPT 订阅登录，AGY 回落 Google Antigravity）
export const BUILTIN_PROVIDER = engineProfile().builtinProvider;

// 已下线的历史预设 / 自定义端点（升级时自动平滑迁回 antigravity）
const RETIRED_PRESET_IDS = new Set([
  "local", "antigravity-adc", "anthropic", "anthropic-key",
  "deepseek", "glm", "qwen", "kimi", "minimax", "ark", "mimo", "stepfun", "qianfan", "hunyuan", "longcat", "xai", "meta",
]);
const RETIRED_CUSTOM_IDS = new Set();
const isCodexEngine = () => engineProfile(CFG.engine || (isEnginePortsBound() ? getEngineName() : null)).isCodex;
export const isOpenAiDevEnabled = () => !sealed();
const activePresets = () => (isCodexEngine() ? CODEX_PRESETS : PRESETS);
const isBuiltinEnabled = (id) => Boolean(id && activePresets()[id] && (id !== "openai" || isOpenAiDevEnabled()));
const isDynamicCodexEnabled = (id) => isCodexEngine() && isDynamicCodexCustomId(id);
const presetOf = (id) => (isBuiltinEnabled(id) ? activePresets()[id] : (isDynamicCodexEnabled(id) ? CODEX_PRESETS["codex-custom"] : null));
const isPresetEnabled = (id) => Boolean(presetOf(id));
const isExistingProvider = (id) => Boolean(isBuiltinEnabled(id) || (isDynamicCodexEnabled(id) && PROVIDERS_RAW.providers[id]));
export const allocateCodexCustomProviderId = () => (isCodexEngine() ? allocateDynamicCodexId(PROVIDERS_RAW.providers) : null);
export function isLegacyRetiredProvider(id) {
  if (typeof id !== "string") return false;
  if (id === "openai" && !isOpenAiDevEnabled()) return true;
  return RETIRED_PRESET_IDS.has(id) || RETIRED_CUSTOM_IDS.has(id) || /^custom-(?:\d+|openai-bridge.*)$/.test(id);
}

// ── 预设目录（正式版 4 个：OAuth ×2、Gemini API Key ×2；开发版额外开放 openai 调试桥）──
const PRESETS = {
  antigravity: {
    label: "Google Antigravity 订阅登录", labelEn: "Google Antigravity sign-in", group: "antigravity", login: true, nativeModels: true, inlineImages: true,
    authType: "oauth-personal", baseUrl: "https://antigravity.google", authStyle: "oauth", defaultModel: null,
    hint: "使用个人 Google 账户（Free / Pro / Ultra）登录 Antigravity CLI，通过官方 ACP 协议本地运行，网关不碰凭据。",
    hintEn: "Sign in with a personal Google account (Free / Pro / Ultra) via official Antigravity CLI ACP; the gateway never touches credentials.",
    // 窗口未知记 0：`agy models` 不报窗口，写死 1M 会让 learnWindow 学到的真实窗口永远纠正不了（MIG-1；C5 同款）。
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
    // 仅开发版（!sealed()）用于交叉测试：authType 仅过 ACP authenticate，真正交给 agy 的是网关现生成的本地一次性密钥。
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
// 预置条目只从配置文件里取这些"属于用户"的字段；gemini-custom 额外允许编辑地址、清单地址、窗口和补充模型。
const USER_FIELDS = ["apiKey", "apiKeyEnv", "defaultModel", "fastModel", "extraEnv", "inlineImages", "wireApi"];

// 配置提交同步信号：厂商配置提交落盘后同步通知订阅者（由 models.mjs 订阅并独占缓存世代），切掉 providers -> models 反向边。
const PROVIDER_COMMIT_LISTENERS = new Set();
let PROVIDER_COMMIT_SEQ = 0, onFetchedWindows = null;
export function registerFetchedWindowsHandler(fn) { onFetchedWindows = typeof fn === "function" ? fn : null; }
export function onProviderConfigCommitted(fn) {
  if (typeof fn !== "function") throw new TypeError("provider config listener must be a function");
  PROVIDER_COMMIT_LISTENERS.add(fn);
  return () => { PROVIDER_COMMIT_LISTENERS.delete(fn); };
}
export function providerConfigCommitSeq() { return PROVIDER_COMMIT_SEQ; }

function notifyProviderConfigCommitted(info) {
  PROVIDER_COMMIT_SEQ++;
  for (const fn of [...PROVIDER_COMMIT_LISTENERS]) {
    try { fn(info); } catch (e) { log(`[厂商] 配置变更通知回调失败：${e?.message || e}`); }
  }
}

/** OpenAI 兼容接口已配置的全部有效模型 ID（去重、defaultModel 排第一，依次为 fastModel 和 extraModels） */
export function openAiConfiguredModels(p) {
  if (!p || p.protocol !== "openai") return [];
  const out = [];
  const seen = new Set();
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

/** 合成一条生效配置：只收预设与白名单用户字段（阻止注入 id/explicit/login 等字段） */
const STR_FIELDS = ["defaultModel", "fastModel", "apiKey", "apiKeyEnv", "baseUrl", "modelsUrl", "wireApi", "label"];
function cleanRaw(id, raw) {
  if (!raw || !STR_FIELDS.some((k) => raw[k] != null && typeof raw[k] !== "string")) return raw;
  const out = { ...raw };
  for (const k of STR_FIELDS) if (out[k] != null && typeof out[k] !== "string") { log(`⚠️ 接口 ${id} 的 ${k} 不是字符串，不用`); delete out[k]; }
  return out;
}
const CUSTOM_APIKEYENV_WARNED = new Set();
function composeProvider(id, raw) {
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

// 两张表都不带原型：id 是外面传进来的，providers["constructor"] / PRESETS["__proto__"] 不能被当成认识的厂商（v0514 审查低-4）
Object.setPrototypeOf(PRESETS, null);
const bare = (o) => Object.assign(Object.create(null), o);
let PROVIDERS_RAW = { active: null, providers: bare({}) };   // 配置文件原样（只含用户字段）
let PROV_DISK_H = null;    // 盘上那份最后读写时的样子（见 providersDiskCheck）
const provHash = (s) => crypto.createHash("sha256").update(s).digest("hex");
/** 配置文件的形状：顶层是对象，providers 是对象、每条也是对象（别的丢掉） */
function provShape(j) {
  if (!isObj(j)) return undefined;
  const providers = bare({});
  if (isObj(j.providers)) for (const [k, v] of Object.entries(j.providers)) if (isObj(v)) providers[k] = v;
  return { ...j, providers };
}
// 升级时把已下线旧预设/自定义接口迁回 antigravity 的记录（给 /api/providers 提示界面用）。
export let PROVIDER_MIGRATED_FROM = null;
let PROVIDERS_RAW_HAD_ACTIVE = false, CLEANED_LOCAL = false, CLEANED_RETIRED_OPENAI = false;
function loadProviders() {
  // 读坏了（语法错、形状不对）：原文件留底成 .bad-*（厂商 Key 都在里面），按空表起。
  const r = loadState(PROVIDERS_FILE, { shape: provShape, fallback: () => null, max: 4 << 20 });
  if (r.data) {
    PROVIDERS_RAW = r.data;
    const raw = readSmallFile(PROVIDERS_FILE, 4 << 20);
    PROV_DISK_H = raw == null ? null : provHash(raw);
  } else if (r.bad) PROV_DISK_H = null;
  PROVIDERS_RAW_HAD_ACTIVE = Boolean(PROVIDERS_RAW.active);
  const providers = bare({});
  for (const id of Object.keys(activePresets())) if (isBuiltinEnabled(id)) providers[id] = composeProvider(id, PROVIDERS_RAW.providers[id]);
  if (isCodexEngine()) {
    for (const [id, raw] of Object.entries(PROVIDERS_RAW.providers)) if (isDynamicCodexCustomId(id) && isObj(raw)) providers[id] = composeProvider(id, raw);
  }
  if (!isOpenAiDevEnabled() && PROVIDERS_RAW.providers.openai) {
    delete PROVIDERS_RAW.providers.openai;
    CLEANED_RETIRED_OPENAI = true;
    log("[厂商] 正式发行版已下线 OpenAI 兼容接口：已自动清除旧版 openai 配置与密钥");
    const base = path.join(CFG.home, ".cache", "ccapp-key");
    for (const f of [base + "-openai", base + "-term-openai"]) { try { fs.unlinkSync(f); } catch { /* 清理不存在的旧密钥缓存可忽略 */ } }
  }
  for (const [id, raw] of Object.entries(PROVIDERS_RAW.providers)) if (!isExistingProvider(id) && !isDynamicCodexCustomId(id) && raw && typeof raw === "object") RETIRED_CUSTOM_IDS.add(id);
  const defActive = isCodexEngine() ? "codex-chatgpt" : "antigravity";
  let active = providers[PROVIDERS_RAW.active] ? PROVIDERS_RAW.active : defActive;
  if (PROVIDERS_RAW.active && !providers[PROVIDERS_RAW.active]) {
    if (isLegacyRetiredProvider(PROVIDERS_RAW.active)) {
      PROVIDER_MIGRATED_FROM = PROVIDERS_RAW.active;
      PROVIDERS_RAW.active = active;
      log(`[厂商] 旧接口 "${PROVIDER_MIGRATED_FROM}" 已移除，旧配置 active 已自动切回 ${active}`);
    } else {
      PROVIDERS_RAW.active = active;
    }
  }
  if (PROVIDERS_RAW.providers.local && !PROVIDERS_RAW.providers.local.baseUrl) {
    delete PROVIDERS_RAW.providers.local;
    CLEANED_LOCAL = true;
  }
  return { active, providers };
}

/** 纯 Antigravity CLI 模式（Codex 引擎下恒为 false，避免影响定时任务计费与厂商可见性） */
export const isAgyOnlyMode = () => !isCodexEngine();

/** ACP authenticate 用的认证方式 */
export function acpAuthType(p) {
  if (!p) return null;
  if (p.authType) return p.authType;
  if (p.login) return "oauth-personal";
  if (p.protocol === "gemini") return "gemini-api-key";
  return `${p.id}-api-key`;
}

/** 该厂商走 ACP / Codex 时有没有交 key / 凭据的通道 */
export function hasAcpKeyChannel(p) {
  if (!p) return false;
  if (p.login) return true;
  if (p.id === "codex-openai" || isCodexCustomId(p.id) || p.group === "codex" || p.protocol === "codex-relay" || p.authType === "openai-api-key") return true;
  // OpenAI 兼容接口走网关内置的 Gemini→OpenAI 适配层，agy 拿到的是本机一次性密钥
  if (p.protocol === "openai") return true;
  if (p.authType === "gemini-api-key" || p.authStyle === "gemini-api-key" || p.protocol === "gemini") return true;
  if (p.authType && /^(oauth-personal|oauth-business)$/.test(p.authType)) return true;
  return false;
}

/** 该厂商是否走 ACP（AGY 引擎走 ACP；Codex 引擎走原生 app-server，不走 ACP）。 */
export function usesAcp(p) {
  return Boolean(p && p.group !== "codex" && p.protocol !== "codex-relay");
}

/** 该厂商在选单里算不算能用：登录类或已配密钥即可用。
 *  OpenAI 兼容接口还必须填了地址和模型名，否则 agy 那头连不上。 */
export function isProviderUsable(p) {
  if (!p) return false;
  if (p.login) return true;
  if (!keyOf(p)) return false;
  if (p.protocol === "openai") return !!(String(p.baseUrl || "").trim() && String(p.defaultModel || "").trim());
  if (p.protocol === "codex-relay") return Boolean(String(p.baseUrl || "").trim());
  return true;
}

export function isProviderVisible(id, v) {
  return !!(v && isExistingProvider(id) && v.group === (isCodexEngine() ? "codex" : "antigravity"));
}
function saveProvidersRaw() {
  // 若启动加载时因 EIO/权限故障读不到原文件，绝不用内存空表覆写磁盘（防止把用户 API Key 全抹掉，P1-29）
  if (stateUnread(PROVIDERS_FILE)) {
    throw new Error("providers file unreadable on load; refusing to overwrite");
  }
  // 随机、独占且不跟随链接的临时文件；旧固定 .tmp 或碰撞文件都不能接收凭据。
  const temp = PROVIDERS_FILE + "." + crypto.randomBytes(12).toString("hex") + ".tmp";
  let fd, created = false;
  try {
    fd = fs.openSync(temp, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_NOFOLLOW, 0o600);
    created = true;
    const out = JSON.stringify(PROVIDERS_RAW, null, 2);
    fs.writeFileSync(fd, out);
    fs.fsyncSync(fd);     // 先落盘再换名：掉电时不会换上一个还没写进去的空文件（密钥都在这里）
    fs.closeSync(fd); fd = undefined;
    fs.renameSync(temp, PROVIDERS_FILE);
    PROV_DISK_H = provHash(out);
  } finally {
    if (fd !== undefined) fs.closeSync(fd);
    if (created) { try { fs.unlinkSync(temp); } catch {} }
  }
  PROVIDERS_CFG = loadProviders();
}
/** 网关跑着时厂商配置以内存为准：盘上被别人改了（换接口地址就能把密钥送出去），按内存写回，返回 true（调用方记留痕）。
 *  网关没跑时改的，启动时照常读进来 */
export function providersDiskCheck() {
  if (PROV_DISK_H == null) return false;
  const raw = readSmallFile(PROVIDERS_FILE, 4 << 20);
  if (raw != null && provHash(raw) === PROV_DISK_H) return false;
  try { saveProvidersRaw(); return true; } catch (e) { log(`[厂商配置] 写回失败：${e.message}`); return false; }
}
export let PROVIDERS_CFG = loadProviders();
// MIG-10：落盘放这里做（saveProvidersRaw 内部会再调一次 loadProviders，重入时 active 已是
// antigravity，不会重复迁移）。
if (PROVIDER_MIGRATED_FROM || CLEANED_LOCAL || CLEANED_RETIRED_OPENAI) { try { saveProvidersRaw(); } catch (e) { log(`[厂商] 迁移落盘失败：${e.message}`); } }

/** 给界面看的一家：密钥只露末四位 */
function providerView(id, v) {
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
    plainHttp: plainRemote(v.baseUrl),   // 远程明文 http：Key 明文过网，只警告不拦（0.6.9 审计 199-9-02）
    active: id === PROVIDER.id,
  };
}

let pendingCodexCleanup = null;

export function upsertProvider(id, b, opts = {}) {
  const skipCodexCleanup = opts?.skipCodexCleanup === true;
  if (!id && b?.create === true && isCodexEngine()) id = allocateCodexCustomProviderId();
  const pre = presetOf(id);
  if (!pre) return { error: "unknown_provider", message: tz("不支持该接口预设") };
  const isNewDynamic = isDynamicCodexCustomId(id) && !PROVIDERS_RAW.providers[id];
  if (isNewDynamic && (b.clearKey || b.create !== true)) return { error: "unknown_provider", status: b.clearKey ? 400 : 404, message: tz("不支持该接口预设") };
  if (isNewDynamic && Object.keys(PROVIDERS_RAW.providers).filter(isDynamicCodexCustomId).length >= MAX_DYNAMIC_CODEX_CUSTOM) {
    return { error: "too_many_providers", status: 400, message: tz("最多可添加 {n} 个自定义兼容接口", { n: MAX_DYNAMIC_CODEX_CUSTOM }) };
  }
  const prevRaw = PROVIDERS_RAW.providers[id] || {};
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
    // OpenAI 兼容接口三项缺一不可：地址、模型名、Key（清 Key 时不拦）
    if (pre.protocol === "openai" && !b.clearKey) {
      const compatErr = validateOpenAiCompatFields(composeProvider(id, cur));
      if (compatErr) return compatErr;
    }
    // 改了端点或模型清单 origin 且没给新 Key：清掉旧 Key（P1-2；Codex 将空地址归到官方 OpenAI 源）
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
  const previous = PROVIDERS_RAW.providers[id];
  PROVIDERS_RAW.providers[id] = cur;
  try { saveProvidersRaw(); }
  catch (error) {
    if (previous === undefined) delete PROVIDERS_RAW.providers[id]; else PROVIDERS_RAW.providers[id] = previous;
    throw error;
  }
  if (pre.protocol === "openai") {
    const effNext = composeProvider(id, cur);
    if (b.clearKey || keyCleared || connChanged) {
      proxyPort().closeIngress();
    } else {
      // maxConcurrency / extraModels / fastModel 不进入连接指纹：原地热更新运行中桥，零 409、零重建桥、零冷重启 ACP_POOL。
      proxyPort().updateConcurrency(effNext.maxConcurrency, effNext);
      proxyPort().updateModels(effNext);
    }
    if (id === PROVIDER.id) {
      const allowed = openAiConfiguredModels(effNext);
      let settingsDirty = false;
      if (SETTINGS.model && !allowed.includes(String(SETTINGS.model).trim())) {
        SETTINGS.model = null;
        settingsDirty = true;
      }
      if (SETTINGS.titleModel && SETTINGS.titleModel !== "off" && !allowed.includes(String(SETTINGS.titleModel).trim())) {
        SETTINGS.titleModel = null;
        settingsDirty = true;
      }
      if (settingsDirty) {
        try { saveSettings(); } catch (e) { log(`[厂商] 清理失效模型设置失败：${e.message}`); }
      }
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
      if (previous === undefined) delete PROVIDERS_RAW.providers[id]; else PROVIDERS_RAW.providers[id] = previous;
      try { saveProvidersRaw(); } catch (e) { log(`[provider] 回滚 ${id} 失败: ${e?.message || e}`); }
      return { ok: false, error: "codex_creds_sync_failed", status: 500, message: tz("保存接口凭据失败，配置已回滚。") };
    }
    if (!skipCodexCleanup && (b.clearKey || keyCleared || connChanged)) {
      pendingCodexCleanup = cleanupCodexProviderRuntime({ id, reason: (b.clearKey || keyCleared) ? "provider_clear" : "provider_save", providersMap: PROVIDERS_CFG.providers })
        .catch((e) => log(`[provider] Codex 清理异常 (${id}): ${e?.message || e}`));
    } else if (!skipCodexCleanup && (prevRaw.contextWindow !== cur.contextWindow || String(prevRaw.defaultModel || "") !== String(cur.defaultModel || "") || JSON.stringify(prevRaw.extraModels || null) !== JSON.stringify(cur.extraModels || null))) {
      evictCodexShardsForConfigChange(id, "provider_model_config_changed");
    }
  }
  const baseOriginChanged = !sameEffectiveOrigin(prevRaw.baseUrl || pre.baseUrl || "", cur.baseUrl || pre.baseUrl || "");
  if (id === PROVIDER.id) applyProvider();
  notifyProviderConfigCommitted({ id, reason: "upsert", baseOriginChanged });
  if (b.clearKey || keyCleared) clearProviderKeyCache(id);
  log(`[provider] 已保存 ${id}${"apiKey" in b && str(b.apiKey) && !keyIgnored ? "（含密钥）" : ""}`);
  const effBase = composeProvider(id, cur).baseUrl;
  return { ok: true, id, provider: providerView(id, PROVIDERS_CFG.providers[id]), ...(keyCleared ? { keyCleared: true } : {}),
    ...(keyIgnored ? { keyIgnored: true, warning: tz("登录类厂商不用填 API Key，登录走官方流程；这次填的密钥没有保存。") } : {}),
    ...(plainRemote(effBase) ? { plainHttp: true, warning: tz("这个地址是明文 http，密钥和对话内容会不加密地发到对方机器上；能用 https 就换成 https。") } : {}) };
}

function clearProviderKeyCache(id) {
  const safe = String(id).replace(/[^\w.-]/g, "_");
  const base = path.join(CFG.home, ".cache", "ccapp-key");
  for (const f of [base + "-" + safe, base + "-term-" + safe, ...(id === PROVIDER.id ? [base] : [])]) {
    try { fs.unlinkSync(f); } catch { /* 清理不存在的旧密钥缓存可忽略 */ }
  }
}

/** 删除/清空一家非登录厂商的用户配置，并同步清理 Codex 凭据与运行态资源 */
export async function deleteProvider(id) {
  if (!isExistingProvider(id)) return { error: "unknown_provider", status: 400, message: tz("不支持该接口预设") };
  const pre = presetOf(id);
  if (pre.login) return { error: "cannot_delete_login_provider", status: 400, message: tz("登录类厂商无需删除密钥配置") };
  if ([...RUNS.values()].some((r) => !r.ended && r.provider === id) || hasProviderAcpIdleBurst(id)) {
    return { error: "busy", status: 409, message: tz("这一家正在用，等这一轮跑完再改地址或密钥。") };
  }
  const previous = PROVIDERS_RAW.providers[id], prevActive = PROVIDERS_RAW.active;
  delete PROVIDERS_RAW.providers[id];
  if (PROVIDERS_RAW.active === id) PROVIDERS_RAW.active = isCodexEngine() ? "codex-chatgpt" : "antigravity";
  try { saveProvidersRaw(); }
  catch (error) {
    if (previous !== undefined) PROVIDERS_RAW.providers[id] = previous;
    PROVIDERS_RAW.active = prevActive;
    throw error;
  }
  const isCodexApiDel = isCodexApiPreset(id, pre);
  if (isCodexApiDel) {
    let delSynced = false;
    try { delSynced = Boolean(syncCodexApiProviderStore({ id, deleted: true })); }
    catch (e) { log(`[provider] 清理 ${id} 凭据异常，执行回滚: ${e?.code || e?.message || e}`); }
    if (!delSynced) {
      if (previous !== undefined) PROVIDERS_RAW.providers[id] = previous;
      PROVIDERS_RAW.active = prevActive;
      try { saveProvidersRaw(); } catch (e) { log(`[provider] 删除回滚 ${id} 失败: ${e?.message || e}`); }
      return { ok: false, error: "codex_creds_delete_failed", status: 500, message: tz("清理接口凭据失败，未完成删除。") };
    }
  }
  let settingsDirty = false;
  if (SETTINGS.provider === id) { SETTINGS.provider = null; SETTINGS.model = null; settingsDirty = true; }
  if (Array.isArray(SETTINGS.hiddenProviders) && SETTINGS.hiddenProviders.includes(id)) {
    SETTINGS.hiddenProviders = SETTINGS.hiddenProviders.filter((x) => x !== id); settingsDirty = true;
  }
  if (settingsDirty) { try { saveSettings(); } catch (e) { log(`[provider] 清理已删接口设置失败：${e.message}`); } }
  if (pre.protocol === "openai" && isEnginePortsBound()) proxyPort().closeIngress();
  if (isCodexApiDel) await cleanupCodexProviderRuntime({ id, reason: "provider_delete", providersMap: PROVIDERS_CFG.providers });
  if (id === PROVIDER.id || !PROVIDERS_CFG.providers[PROVIDER.id]) applyProvider();
  notifyProviderConfigCommitted({ id, reason: "delete" });
  clearProviderKeyCache(id);
  log(`[provider] 已清除 ${id}`);
  return { ok: true, id, deleted: true, provider: PROVIDERS_CFG.providers[id] ? providerView(id, PROVIDERS_CFG.providers[id]) : null };
}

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

/** 验密钥：有模型清单接口就拉清单（不花钱）；没有就发一条 max_tokens=1 的消息 */
// 上游的报错正文不受本机控制：个别网关会把收到的认证值原样写回 message 里，统一经 proxyPort().redactKey 抹除（UIFS-009）。
export async function testProvider(id) {
  const v = isExistingProvider(id) ? PROVIDERS_CFG.providers[id] : null;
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
      // 自定义 Gemini 代理如果没有 /v1beta/models（404），改用 Gemini generateContent 试发一条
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

/** 主动向上游拉取模型清单（支持表单未保存的 baseUrl/apiKey；严禁把已保存 Key 发往不同地址） */
export async function fetchProviderModels(b = {}) {
  const id = typeof b?.id === "string" ? b.id.trim() : "";
  const isDraft = !id && b?.draft === true && isCodexEngine();
  const v = isDraft ? { ...CODEX_PRESETS["codex-custom"], apiKey: "", baseUrl: "" } : (isExistingProvider(id) ? PROVIDERS_CFG.providers[id] : null);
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
      try { onFetchedWindows?.(live, res.models); } catch (e) { log(`[provider] 记录模型窗口失败：${e?.message || e}`); }
    }
    return res;
  };
  if (isCodexApi) {
    let savedNorm = "";
    try { if (String(v.baseUrl || "").trim()) savedNorm = normalizeFetchBase(v.baseUrl, v.protocol); } catch { /* 忽略非法旧地址 */ }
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
// ── 本机 token 账本（ccapp-billing.json）─────────────────────────────
const BILL_FILE = path.join(CFG.home, "ccapp-billing.json");
// 账本缺字段时 noteTokenDelta 会抛异常，而 server.mjs 不接 uncaughtException（整条 result 会带崩网关）。
// 读进来先补成完整形状；整体不是对象就按空账本处理。
function billShape(j, metaOut = null) {
  if (!j || typeof j !== "object" || Array.isArray(j)) return {};
  if (j.__meta && typeof j.__meta === "object" && !Array.isArray(j.__meta)) {
    if (metaOut && typeof j.__meta.lastBrainBatchId === "string" && j.__meta.lastBrainBatchId) {
      metaOut.lastBrainBatchId = j.__meta.lastBrainBatchId;
    }
    delete j.__meta;
  }
  for (const [id, b] of Object.entries(j)) {
    if (!b || typeof b !== "object" || Array.isArray(b)) { delete j[id]; continue; }
    // 数组元素也要校验：noteTokenDelta/noteBalance 直接按下标读，null/字符串会抛 TypeError 带崩网关
    if (!Array.isArray(b.spends)) b.spends = [];
    else b.spends = b.spends.filter((x) => Array.isArray(x) && x.length >= 2 && Number.isFinite(x[0]) && Number.isFinite(x[1]));
    if (!Array.isArray(b.tok)) b.tok = [];
    else b.tok = b.tok.filter((x) => Array.isArray(x) && x.length >= 4 && Number.isFinite(x[0]) && Number.isFinite(x[1]) && Number.isFinite(x[2]) && Number.isFinite(x[3]));
    if (!b.tokOld || typeof b.tokOld !== "object") b.tokOld = { in: 0, out: 0, cache: 0 };
    else for (const k of ["in", "out", "cache"]) if (typeof b.tokOld[k] !== "number") b.tokOld[k] = 0;
    if (typeof b.spentOld !== "number") b.spentOld = 0;
    if (typeof b.since !== "number") b.since = Date.now();
  }
  return j;
}
// 账本用无原型对象：provider id 为 __proto__ 时不能把 since/spends/tok 写到 Object.prototype
// 语法坏了 / 太大：原文件留底成 .bad-*，不再当空账本、500ms 后整份写回把消费历史清零（0.6.9 审计 195-Z.5）
let billLastBrainBatchId = "";
export const BILL = (() => {
  const out = Object.create(null);
  const meta = { lastBrainBatchId: "" };
  Object.assign(out, loadState(BILL_FILE, { shape: (j) => (isObj(j) ? billShape(j, meta) : undefined) }).data);
  if (meta.lastBrainBatchId) billLastBrainBatchId = meta.lastBrainBatchId;
  return out;
})();
let billSaveT = null;
let billDirty = false;
export function getBillLastBrainBatchId() { return billLastBrainBatchId; }
export function setBillLastBrainBatchId(id) {
  const next = typeof id === "string" ? id : "";
  if (billLastBrainBatchId !== next) {
    billLastBrainBatchId = next;
    billDirty = true;
  }
}
// 直接写目标文件会先截断：写一半被杀/满盘就把整个账本毁了，下次启动只能当空账本。临时文件 + fsync + 换名
export function flushBill(force = false) {
  if (!force && !billSaveT && !billDirty) return true;
  clearTimeout(billSaveT);
  billSaveT = null;
  if (!force && !billDirty) return true;
  const payload = billLastBrainBatchId ? { ...BILL, __meta: { lastBrainBatchId: billLastBrainBatchId } } : BILL;
  const ok = saveState(BILL_FILE, payload, { pretty: false });
  if (ok) billDirty = false;
  return ok;
}
const saveBill = () => { billDirty = true; clearTimeout(billSaveT); billSaveT = setTimeout(() => flushBill(false), 500); };
onShutdown("账本", () => flushBill(false));   // SIGTERM 时防抖还没到点的也写下去（195-W.2）
const billOf = (id) => {
  const b = (BILL[id] ||= {});
  b.since ||= Date.now(); b.spends ||= []; b.spentOld ||= 0; b.tok ||= []; b.tokOld ||= { in: 0, out: 0, cache: 0 };
  return b;
};
const KEEP_MS = 92 * 86400e3;   // 明细留三个月，更早的并进累计

async function fetchJson(url, headers) {
  const r = await fetch(url, { headers, signal: AbortSignal.timeout(15000) });
  const text = await fetchText(r);
  let j = null; try { j = JSON.parse(text); } catch {}
  if (!r.ok) throw new Error(`HTTP ${r.status}：${(j && (j.error?.message || j.message || j.msg)) || text.slice(0, 120)}`);
  return j;
}

/** 运行中的计量（usage.mjs usageMeter）每涨一次记一笔：d.i 是含缓存的输入、d.c 是其中读缓存的、d.o 输出。
 *  以前等 result 才按 result.usage 记：子代理的不在里面、中断的那轮没有 result、跨小时的全算到结束那个小时（0.6.9 审计 195-O.1/O.3/O.4）。
 *  写缓存的那部分并进输入（计量里分不出来） */
export function noteTokenDelta(id, d, tsMs = Date.now()) {
  if (!id || !d) return;
  const add = [Math.max(0, (d.i || 0) - (d.c || 0)), d.o || 0, d.c || 0];
  if (add[0] || add[1] || add[2]) noteAdd(id, add, tsMs);
}
function noteAdd(id, add, tsMs = Date.now()) {
  const b = billOf(id);
  const t = Number.isFinite(Number(tsMs)) && Number(tsMs) > 0 ? Number(tsMs) : Date.now();
  const hour = Math.floor(t / 3600e3) * 3600e3;
  const cut = Date.now() - KEEP_MS;
  if (hour < cut) {
    b.tokOld.in += add[0];
    b.tokOld.out += add[1];
    b.tokOld.cache += add[2];
  } else {
    const last = b.tok[b.tok.length - 1];
    if (last && last[0] === hour) {
      for (let i = 0; i < 3; i++) last[i + 1] += add[i];
    } else if (!last || hour > last[0]) {
      b.tok.push([hour, add[0], add[1], add[2]]);
    } else {
      let idx = -1;
      let insertAt = 0;
      for (let i = b.tok.length - 1; i >= 0; i--) {
        const h = b.tok[i][0];
        if (h === hour) { idx = i; break; }
        if (h < hour) { insertAt = i + 1; break; }
      }
      if (idx >= 0) {
        for (let i = 0; i < 3; i++) b.tok[idx][i + 1] += add[i];
      } else {
        b.tok.splice(insertAt, 0, [hour, add[0], add[1], add[2]]);
      }
    }
    while (b.tok.length && b.tok[0][0] < cut) {
      const x = b.tok.shift();
      b.tokOld.in += x[1];
      b.tokOld.out += x[2];
      b.tokOld.cache += x[3];
    }
  }
  saveBill();
}

// 汇率：界面货币跟语言走（中文显示人民币，其余显示美元），账户币种不同时按汇率换算并标「≈」。半天取一次
// 取不到时退避（0.6.9 审计 195-E.11：以前每次 /api/billing 都重新去等，离线时每次多等十几秒）：
// 失败后 1 分钟内不再试，连续失败翻倍到 1 小时；同时只有一个请求在路上，后来的等它
let FX = null, FX_FAIL = 0, FX_NEXT = 0, FX_FLY = null;
export async function usdCny() {
  if (FX && Date.now() - FX.at < 12 * 3600e3) return FX;
  if (Date.now() < FX_NEXT) return FX;
  if (FX_FLY) return FX_FLY;
  FX_FLY = (async () => {
    try {
      const j = await fetchJson("https://open.er-api.com/v6/latest/USD", {});
      if (j.result === "success" && j.rates && j.rates.CNY) { FX = { rate: +j.rates.CNY, at: Date.now(), src: "open.er-api.com" }; FX_FAIL = 0; return FX; }
      throw new Error("返回不对");
    } catch (e) {
      FX_FAIL++; FX_NEXT = Date.now() + Math.min(3600e3, 60e3 * 2 ** (FX_FAIL - 1));
      log(`汇率获取失败：${e.message}（${Math.round((FX_NEXT - Date.now()) / 60e3)} 分钟内不再试）`);
      return FX;
    } finally { FX_FLY = null; }
  })();
  return FX_FLY;
}

async function billingInfo(id) {
  const v = isExistingProvider(id) ? PROVIDERS_CFG.providers[id] : null;
  if (!v) return { error: tz("没有这家厂商") };
  const out = { id, kind: "none", hasKey: !!String(v.apiKey || "").trim() };
  const b = BILL[id];
  if (b) Object.assign(out, { since: b.since, tok: b.tok, tokOld: b.tokOld });
  return out;
}

export let PROVIDER = BUILTIN_PROVIDER;

/** 取密钥：登录类厂商恒为 null，其余仅认当前条目自带 apiKey 或内置厂商的 apiKeyEnv（绝不向历史配置文件回落） */
function loadApiKey(p) {
  if (!p || p.login) return null;
  if (p.apiKey) return String(p.apiKey).trim();
  // apiKeyEnv 只认内置厂商的（地址是我们定的）；自定义接口的配置能分享导入，填个别的变量名就把网关环境里的值送去它的地址（v0513b 低-1）
  if (p.apiKeyEnv && !p.custom && /^[A-Z][A-Z0-9_]{0,63}$/.test(p.apiKeyEnv) && process.env[p.apiKeyEnv]) {
    return String(process.env[p.apiKeyEnv]).trim();
  }
  return null;
}

export let API_KEY = null;   // 在 SETTINGS 载入后按「生效厂商」解析
/** 按 id 取一家（0.3.16 起各会话可以用不同的接口）：生效的那家直接给 PROVIDER；配置里没有的给 null */
export function providerById(id) {
  if (id === "openai" && !isOpenAiDevEnabled()) return null;
  if (!id || id === PROVIDER.id) return PROVIDER;
  if (PROVIDERS_CFG && PROVIDERS_CFG.providers[id]) return pickProvider(id);
  return id === BUILTIN_PROVIDER.id ? BUILTIN_PROVIDER : null;
}
/** 只允许选择当前版本启用的官方 / Gemini 接口（开发版含 openai 调试桥） */
export function isSelectableProvider(id) {
  return !!(isExistingProvider(id) && providerById(id));
}
/** 各家能不能用（有钥匙 / 走登录），给输入栏的模型面板按接口分组用。钥匙本身不出网关 */
export function providerBrief() {
  const ids = PROVIDERS_CFG
    ? Object.entries(PROVIDERS_CFG.providers).filter(([id, v]) => isProviderVisible(id, v)).map(([id]) => id)
    : [BUILTIN_PROVIDER.id];
  // 正在用的那家总会列出来——但 agy-only 下被隐藏的 Claude 预置除外（MIG-10：已迁走，不再列出）
  if (!ids.includes(PROVIDER.id) && isProviderVisible(PROVIDER.id, PROVIDER)) ids.unshift(PROVIDER.id);
  return ids.map((id) => {
    const p = providerById(id);
    return p && { id, label: p.label || id, labelEn: p.labelEn || "", login: !!p.login,
      nativeModels: !!p.nativeModels, usable: isProviderUsable(p), noAcpKeyChannel: !hasAcpKeyChannel(p), active: id === PROVIDER.id,
      keyMode: p.login ? "login" : (keyOf(p) ? "key" : "none"), defaultModel: p.defaultModel || null };
  }).filter(Boolean);
}
/** 这一家的密钥：生效的那家用已解析好的 API_KEY，别家现取（同样的回落规则，见 loadApiKey） */
export function keyOf(p) {
  if (!p || p === PROVIDER) return API_KEY;
  if (p.id === PROVIDER.id && !p.apiKey && !p.apiKeyEnv) return API_KEY;
  return loadApiKey(p);
}

/** 应用当前厂商：更新上游与密钥（升级迁移旧配置里已移除的接口） */
const STALE_BUILTIN_MODEL_RE = /^(?:deepseek|glm-|qwen|kimi|moonshot|minimax|doubao|hunyuan|ernie|step-|yi-)/i;
let MIGRATED_MODEL_CLEARED = false;
export function applyProvider() {
  // 若全局已显式切到有效 Gemini/Antigravity 预设，旧 ccapp-providers.json 残留的 active 不得再误伤有效跟随钉选
  if (SETTINGS.provider && isExistingProvider(SETTINGS.provider)) {
    PROVIDER_MIGRATED_FROM = null;
  } else if (!SETTINGS.provider && !PROVIDER_MIGRATED_FROM && !PROVIDERS_RAW_HAD_ACTIVE && !MIGRATED_MODEL_CLEARED) {
    // 旧版 BUILTIN_PROVIDER 为 deepseek：无 active 的旧设置里若残留已下线字段、旧第三方模型名或 max 档位，同步走默认迁移清净
    if (SETTINGS_HAD_LEGACY_KEYS
      || STALE_BUILTIN_MODEL_RE.test(String(SETTINGS.model || ""))
      || STALE_BUILTIN_MODEL_RE.test(String(SETTINGS.titleModel || ""))
      || SETTINGS.effort === "max") {
      PROVIDER_MIGRATED_FROM = "deepseek";
    }
  }
  if ((SETTINGS.provider && !isExistingProvider(SETTINGS.provider))
    || (PROVIDER_MIGRATED_FROM && !MIGRATED_MODEL_CLEARED && !SETTINGS.provider && (SETTINGS.model || SETTINGS.effort || SETTINGS.titleModel))) {
    if (SETTINGS.provider && isLegacyRetiredProvider(SETTINGS.provider)) PROVIDER_MIGRATED_FROM = SETTINGS.provider;
    MIGRATED_MODEL_CLEARED = true;
    log(`[厂商] 旧接口设置已清理（${PROVIDER_MIGRATED_FROM || SETTINGS.provider || "legacy"}），已自动切回 antigravity`);
    SETTINGS.provider = null;
    SETTINGS.model = null;
    SETTINGS.effort = null;
    SETTINGS.titleModel = null;
    try { saveSettings(); } catch (e) { log(`[厂商] 清掉旧 provider 设置失败：${e.message}`); }
  }
  PROVIDER = resolveProvider();
  CFG.upstream = PROVIDER.baseUrl || BUILTIN_PROVIDER.baseUrl;
  API_KEY = loadApiKey(PROVIDER);
}

// PERM_MODES 挪到 config.mjs：settings.mjs 加载时就要用，放这里会因循环依赖在单独导入时撞上暂时性死区（审查 10-30 v0.5.12 低5）
export { PERM_MODES } from "./config.mjs";

// id / explicit 放最后：条目里自带的同名字段不能盖过它们（见 composeProvider）
function pickProvider(id) { return { ...PROVIDERS_CFG.providers[id], id, explicit: !!PROVIDERS_RAW.providers[id] || !!presetOf(id) }; }
/** 生效厂商：设置里的 provider 优先，其次配置文件 active，最后内置兜底 */
function resolveProvider() {
  const want = SETTINGS.provider;
  if (PROVIDERS_CFG) {
    // explicit=true 标示条目来自现役 PRESETS 或 ccapp-providers.json 显式配置：
    // loadApiKey 仅认条目自身的 apiKey / 内置 apiKeyEnv，不再向旧版 ccapp-config.json 回落；
    // 已下线旧预设（deepseek / local / anthropic 等）的旧钉选迁移边界由 loadProviders / applyProvider 在此之前迁回 antigravity。
    const pick = pickProvider;
    if (want && PROVIDERS_CFG.providers[want]) return pick(want);
    const a = PROVIDERS_CFG.active;
    if (a && PROVIDERS_CFG.providers[a]) return pick(a);
  }
  return BUILTIN_PROVIDER;
}

// ── 路由：/api/providers /api/providers/save /api/providers/test /api/billing ──
export async function routeProviders(req, res, u, p) {
  // ── 厂商列表（供界面切换用）──
  if (req.method === "GET" && p === "/api/providers") {
    const list = Object.entries(PROVIDERS_CFG.providers)
      .filter(([id, v]) => isProviderVisible(id, v))
      .map(([id, v]) => providerView(id, v));
    return sendJson(res, 200, {
      active: PROVIDER.id,
      ...(PROVIDER_MIGRATED_FROM ? { migratedFrom: PROVIDER_MIGRATED_FROM } : {}),
      configFile: PROVIDERS_FILE,
      configFound: fs.existsSync(PROVIDERS_FILE),
      providers: list,
    });
  }
  // 存一家：仅接受当前版本启用的预设（正式发行版 4 个 Google / Gemini 预设；开发版 !sealed() 含 openai 调试桥）
  if (req.method === "POST" && p === "/api/providers/save") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const id = b.id ? String(b.id) : null;
    const pre = id ? presetOf(id) : (b.create === true && isCodexEngine() ? CODEX_PRESETS["codex-custom"] : null);
    if (pre && isCodexApiPreset(id || "codex-custom", pre)) {
      if ("baseUrl" in b && String(b.baseUrl ?? "").trim()) {
        const chk = await validateCodexRelayUrlAsync(b.baseUrl);
        if (!chk.ok) return sendJson(res, chk.status || 400, { ok: false, error: chk.error, message: chk.message });
      }
      if ("modelsUrl" in b && String(b.modelsUrl ?? "").trim()) {
        const mchk = await validateCodexRelayUrlAsync(b.modelsUrl);
        if (!mchk.ok) return sendJson(res, mchk.status || 400, { ok: false, error: mchk.error, message: mchk.message });
      }
    }
    const r = upsertProvider(id, b);
    if (pendingCodexCleanup) { const pClean = pendingCodexCleanup; pendingCodexCleanup = null; await pClean; }
    return sendJson(res, r.error ? r.status || 400 : 200, r);
  }
  if ((req.method === "POST" && p === "/api/providers/delete") || (req.method === "DELETE" && p.startsWith("/api/providers/"))) {
    let id = "";
    if (req.method === "POST") {
      const b = await readJsonObj(req, res);
      if (!b) return;
      id = String(b.id || "").trim();
    } else {
      try { id = decodeURIComponent(p.slice("/api/providers/".length)).trim(); } catch { /* 非法路径参数 */ }
    }
    const r = await deleteProvider(id);
    return sendJson(res, r.error ? r.status || 400 : 200, r);
  }
  if (req.method === "POST" && p === "/api/providers/test") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    return sendJson(res, 200, await testProvider(String(b.id || PROVIDER.id)));
  }
  if (req.method === "POST" && p === "/api/providers/fetch-models") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    return sendJson(res, 200, await fetchProviderModels(b));
  }
  if (req.method === "GET" && p === "/api/billing") {
    return sendJson(res, 200, await billingInfo(String(u.searchParams.get("id") || PROVIDER.id)));
  }
  return NEXT;
}

applyProvider();
/** 仅测试用：切换 edition.mjs _setSealed() 后重新从磁盘加载并执行封口/迁移 */
export function _reloadProvidersForTest() {
  if (!isOpenAiDevEnabled()) proxyPort().closeIngress();
  PROVIDERS_RAW = { active: null, providers: bare({}) };
  PROV_DISK_H = PROVIDER_MIGRATED_FROM = null;
  PROVIDERS_RAW_HAD_ACTIVE = CLEANED_LOCAL = CLEANED_RETIRED_OPENAI = MIGRATED_MODEL_CLEARED = false;
  RETIRED_CUSTOM_IDS.clear();
  PROVIDERS_CFG = loadProviders();
  if (PROVIDER_MIGRATED_FROM || CLEANED_LOCAL || CLEANED_RETIRED_OPENAI) {
    try { saveProvidersRaw(); } catch (e) { log(`[厂商] 迁移落盘失败：${e.message}`); }
  }
  applyProvider();
  notifyProviderConfigCommitted({ id: PROVIDER.id, reason: "reload" });
}
export const _billForTest = { billOf, billShape, noteTokenDelta, flushBill, BILL };   // 只给测试用
