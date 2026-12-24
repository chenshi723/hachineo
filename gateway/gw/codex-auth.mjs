// ─────────────────────────────────────────────────────────────────────
//  codex-auth.mjs —— Codex 鉴权、ChatGPT Device Code 状态机与凭据管理（L1）
//
//  覆盖：
//    1. ChatGPT Device Code 登录流（start / poll / cancel + 单调时钟防休眠漂移）
//    2. API Key / 自定义中转站凭据落盘（经 statefile.mjs 原子写 0600）
//    3. hasCodexSessionFiles / listCodexCredentialFiles（对齐 engine-port auth 组）
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { isCodexCustomId } from "./engine-catalog.mjs";
import { isObj, loadState, saveState } from "./statefile.mjs";
import { redactSecrets } from "./codex-guard.mjs";
import {
  DEVICE_LOGIN_STATES,
  cancelDeviceCodeLogin,
  clearDeviceCodeLoginFlows,
  getActiveCodexLogin,
  getDeviceCodeLoginState,
  handleLoginCompletedNotification,
  pollDeviceCodeLogin,
  startBrowserOAuthLogin,
  startDeviceCodeLogin,
} from "./codex-login-flow.mjs";

export {
  DEVICE_LOGIN_STATES,
  cancelDeviceCodeLogin,
  clearDeviceCodeLoginFlows,
  getActiveCodexLogin,
  getDeviceCodeLoginState,
  handleLoginCompletedNotification,
  pollDeviceCodeLogin,
  startBrowserOAuthLogin,
  startDeviceCodeLogin,
};

const API_PROVIDERS_FILE = "api-providers.json";
const CRED_NAME_RE = /^(?:auth\.json|api-providers\.json|\.credentials\.json|.*(?:token|oauth|cred).*\.json)$/i;
const SKIP_SCAN_DIRS = new Set(["sessions", "archived_sessions", "logs", "skills", "tmp", "node_modules", ".git", "sqlite"]);

export function defaultCodexHome() {
  const envHome = String(process.env.CODEX_HOME || "").trim();
  return envHome || path.join(CFG.home, ".codex");
}

function defaultCredRoots(extraRoots = []) {
  const roots = [
    defaultCodexHome(),
    path.join(CFG.home, ".codex"),
    path.join(CFG.home, ".codnexture", "shards"),
    path.join(CFG.home, ".cache", "hachineo-codex-shards"),
    ...(Array.isArray(extraRoots) ? extraRoots : []),
  ];
  return [...new Set(roots.filter((r) => typeof r === "string" && r.trim()).map((r) => path.resolve(r)))];
}

function decodeJwtPayload(token) {
  if (typeof token !== "string") return null;
  const parts = token.split(".");
  if (parts.length < 2 || !parts[1]) return null;
  try { return JSON.parse(Buffer.from(parts[1], "base64url").toString("utf8")); } catch { /* 非标准 JWT 忽略 */ return null; }
}

/** 读取本地 ~/.codex/auth.json 的非敏感 OAuth 登录摘要（绝不返回明文 token） */
export function readCodexOAuthSummary(codexHome = defaultCodexHome()) {
  const file = path.join(path.resolve(codexHome), "auth.json");
  try {
    const st = fs.lstatSync(file);
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > (2 << 20)) return { hasOAuthTokens: false, accountId: "", email: "", plan: "" };
    const j = JSON.parse(fs.readFileSync(file, "utf8"));
    const tok = isObj(j?.tokens) ? j.tokens : null;
    const hasTok = Boolean(tok && (tok.access_token || tok.refresh_token || tok.id_token));
    if (!hasTok) return { hasOAuthTokens: false, accountId: "", email: "", plan: "" };
    const jwt = decodeJwtPayload(tok.id_token) || decodeJwtPayload(tok.access_token);
    const email = String(tok.email || jwt?.email || "").trim();
    const plan = String(tok.plan_type || jwt?.["https://api.openai.com/auth"]?.chatgpt_plan_type || "").trim();
    const rawId = String(tok.account_id || jwt?.["https://api.openai.com/auth"]?.chatgpt_account_id || email || jwt?.sub || "").trim();
    const accountId = rawId
      ? `acct:${crypto.createHash("sha256").update(rawId).digest("hex").slice(0, 16)}`
      : `tok:${crypto.createHash("sha256").update(String(tok.refresh_token || tok.id_token || tok.access_token)).digest("hex").slice(0, 16)}`;
    return { hasOAuthTokens: true, accountId, email, plan };
  } catch { /* auth.json 缺失或损坏按未登录处理 */ return { hasOAuthTokens: false, accountId: "", email: "", plan: "" }; }
}

/** 查询 Codex 统一登录态（严格区分 ChatGPT OAuth 与 API Key / 中转站配置，绝不混判） */
export async function readCodexAccountStatus({ client = null, codexHome = defaultCodexHome() } = {}) {
  const local = loadCodexApiCredentials({ codexHome });
  const oauth = readCodexOAuthSummary(codexHome);
  let email = oauth.email || "";
  let plan = oauth.plan || "";
  let liveLoggedIn = false;
  if (client && typeof client.accountRead === "function") {
    try {
      const res = await client.accountRead({});
      const acct = res?.account;
      // 严格校验 type === "chatgpt"，绝不把带 email/id 的 API Key 账户误判为 ChatGPT OAuth 已登录
      if (acct && acct.type === "chatgpt") {
        liveLoggedIn = true;
        if (typeof acct.email === "string" && acct.email.trim()) email = acct.email.trim();
        const livePlan = typeof acct.planType === "string" ? acct.planType.trim() : (typeof acct.plan === "string" ? acct.plan.trim() : "");
        if (livePlan) plan = livePlan;
      }
    } catch { /* 离线或进程未就绪时回落本地 OAuth 凭据判断 */ }
  }
  const oauthLoggedIn = Boolean(liveLoggedIn || oauth.hasOAuthTokens);
  const hasApiKey = Boolean(local?.apiKey);
  const active = getActiveCodexLogin();
  const accountLabel = oauthLoggedIn ? (email || (plan ? `ChatGPT (${plan})` : "ChatGPT")) : "";
  const apiProviderId = hasApiKey ? (local?.providerId || (local?.baseUrl ? "codex-custom" : "codex-openai")) : "";
  const apiBaseUrl = hasApiKey ? (local?.baseUrl || "") : "";
  const apiWireApi = hasApiKey ? (local?.wireApi || "responses") : "";
  return {
    loggedIn: oauthLoggedIn,
    oauthLoggedIn,
    authMode: oauthLoggedIn ? "chatgpt" : (hasApiKey ? "apikey" : ""),
    email: oauthLoggedIn ? email : "",
    plan: oauthLoggedIn ? plan : "",
    accountLabel,
    hasOAuthTokens: oauthLoggedIn,
    hasApiKey,
    providerId: oauthLoggedIn ? "codex-chatgpt" : (apiProviderId || "codex-chatgpt"),
    baseUrl: apiBaseUrl,
    wireApi: apiWireApi || "responses",
    oauth: {
      loggedIn: oauthLoggedIn,
      email: oauthLoggedIn ? email : "",
      plan: oauthLoggedIn ? plan : "",
      accountId: oauth.accountId || "",
      accountLabel,
    },
    api: {
      configured: hasApiKey,
      providerId: apiProviderId,
      baseUrl: apiBaseUrl,
      wireApi: apiWireApi,
    },
    pending: Boolean(active),
    activeLogin: active,
  };
}

// ── API Key / 自定义中转站凭据落盘（0600 独立文件，严禁覆写 auth.json OAuth tokens） ──

function credShape(j) {
  if (!isObj(j)) return undefined;
  return j;
}

function normWireApi(raw, fallback = "responses") {
  const s = String(raw || fallback || "responses").trim().toLowerCase();
  if (s === "chat" || s === "chat_completions" || s === "chat-completions") return "chat_completions";
  return "responses";
}

/**
 * 同步 Codex API Key / 中转站凭据至 $CODEX_HOME/api-providers.json（唯一写者，0600 原子落盘，绝不碰 auth.json）。
 * 支持局部更新保留已有字段、显式 baseUrl/defaultModel: "" 清空，以及 clearKey/deleted 原子删空核验。
 */
export function syncCodexApiCredentials({
  id = "",
  providerId = "",
  apiKey = "",
  baseUrl = undefined,
  wireApi = "",
  authMode = "apikey",
  defaultModel = undefined,
  extraModels = undefined,
  clearKey = false,
  deleted = false,
  requireExisting = false,
  codexHome = defaultCodexHome(),
} = {}) {
  const pid = String(id || providerId || "").trim();
  if (!pid) return false;
  const file = path.join(path.resolve(codexHome), API_PROVIDERS_FILE);
  const res = loadState(file, { shape: credShape, fallback: () => ({}) });
  if (res.bad && !res.kept) return false;
  const existing = Object.create(null);
  if (!res.missing && !res.bad && isObj(res.data?.providers)) Object.assign(existing, res.data.providers);

  if (clearKey || deleted) {
    if (!Object.hasOwn(existing, pid)) return !requireExisting;
    delete existing[pid];
    const keys = Object.keys(existing);
    if (!keys.length) {
      try { fs.rmSync(file, { force: true }); }
      catch (e) { log(`[codex-creds] 删除空 api-providers.json 失败: ${e?.code || e?.message || e}`); return false; }
      try { fs.lstatSync(file); return false; }
      catch (e) { return e?.code === "ENOENT"; }
    }
    const last = res.data?.last_provider_id === pid ? keys[keys.length - 1] : res.data?.last_provider_id;
    return saveState(file, { version: 1, last_provider_id: last, providers: existing }, { mode: 0o600, pretty: true });
  }

  const key = String(apiKey || "").trim();
  const prev = Object.hasOwn(existing, pid) && isObj(existing[pid]) ? existing[pid] : null;
  const effKey = key || (typeof prev?.api_key === "string" ? prev.api_key.trim() : "");
  if (!effKey) return true;

  const explicitBase = baseUrl !== undefined;
  const cleanBase = explicitBase ? String(baseUrl || "").trim() : String(prev?.base_url || "").trim();
  const fallbackWire = isCodexCustomId(pid) ? "chat_completions" : "responses";
  const normWire = normWireApi(wireApi || prev?.wire_api, fallbackWire);
  const effModel = defaultModel !== undefined && defaultModel !== null
    ? String(defaultModel).trim()
    : String(prev?.default_model || "").trim();
  let effExtra = null;
  if (extraModels === undefined) {
    effExtra = Array.isArray(prev?.extra_models) ? prev.extra_models : null;
  } else if (Array.isArray(extraModels)) {
    effExtra = extraModels.filter((x) => (typeof x === "string" ? x.trim().length > 0 : (isObj(x) && typeof x.id === "string" && x.id.trim().length > 0)));
  }

  existing[pid] = {
    auth_mode: String(authMode || "apikey"),
    api_key: effKey,
    provider_id: pid,
    wire_api: normWire,
    ...(cleanBase ? { base_url: cleanBase } : {}),
    ...(effModel ? { default_model: effModel } : {}),
    ...(Array.isArray(effExtra) && effExtra.length ? { extra_models: effExtra } : {}),
    updated_at: new Date().toISOString(),
  };
  return saveState(file, { version: 1, last_provider_id: pid, providers: existing }, { mode: 0o600, pretty: true });
}

/** 将 API Key / 自定义中转站凭据按 providerId 以 0600 原子落盘至 $CODEX_HOME/api-providers.json（委托单一写者 syncCodexApiCredentials） */
export function saveCodexApiCredentials({
  codexHome = defaultCodexHome(),
  apiKey = "",
  providerId = "openai",
  baseUrl = "",
  wireApi = "responses",
  authMode = "apikey",
  defaultModel = "",
  extraModels = null,
} = {}) {
  const key = String(apiKey || "").trim();
  if (!key) return { ok: false, error: "API key is empty" };
  const pid = String(providerId || "openai").trim() || "openai";
  const file = path.join(path.resolve(codexHome), API_PROVIDERS_FILE);
  const cleanBase = String(baseUrl || "").trim();
  const normWire = normWireApi(wireApi, "responses");
  const ok = syncCodexApiCredentials({
    id: pid,
    apiKey: key,
    baseUrl: cleanBase,
    wireApi: normWire,
    authMode,
    defaultModel: String(defaultModel || "").trim(),
    extraModels: Array.isArray(extraModels) ? extraModels : [],
    codexHome,
  });
  return ok
    ? { ok: true, file, providerId: pid, baseUrl: cleanBase, wireApi: normWire, redactedKey: redactSecrets(key) }
    : { ok: false, file, error: "Failed to persist api-providers.json" };
}

/** 删除指定 providerId 的 API Key / 中转站凭据（委托单一写者 syncCodexApiCredentials，失败返回 false） */
export function deleteCodexApiCredentials({ codexHome = defaultCodexHome(), providerId = "" } = {}) {
  return syncCodexApiCredentials({ id: providerId, deleted: true, requireExisting: true, codexHome });
}

/** 按 providerId 读取已落盘的 API Key / 中转站凭据（未指定 providerId 时返回最近保存项；绝不混读 OAuth auth.json） */
export function loadCodexApiCredentials({ codexHome = defaultCodexHome(), providerId = "" } = {}) {
  const dir = path.resolve(codexHome);
  const pid = String(providerId || "").trim();
  const file = path.join(dir, API_PROVIDERS_FILE);
  const res = loadState(file, { shape: credShape, fallback: () => ({}) });
  if (!res.missing && !res.bad && isObj(res.data?.providers)) {
    const targetId = pid || String(res.data.last_provider_id || "").trim();
    const rec = targetId && Object.hasOwn(res.data.providers, targetId) ? res.data.providers[targetId] : null;
    if (isObj(rec)) {
      const key = typeof rec.api_key === "string" ? rec.api_key.trim() : "";
      if (key) {
        return {
          file,
          authMode: String(rec.auth_mode || "apikey"),
          providerId: String(rec.provider_id || targetId),
          baseUrl: typeof rec.base_url === "string" ? rec.base_url : "",
          wireApi: String(rec.wire_api || "responses"),
          defaultModel: typeof rec.default_model === "string" ? rec.default_model : "",
          extraModels: Array.isArray(rec.extra_models) ? rec.extra_models : [],
          apiKey: key,
          hasOAuthTokens: false,
          redactedKey: redactSecrets(key),
        };
      }
    }
    if (pid) return null;
  }
  return null;
}

/** 列出已落盘的全部 API Key / 中转站凭据条目 */
export function listCodexApiCredentials({ codexHome = defaultCodexHome() } = {}) {
  const dir = path.resolve(codexHome);
  const file = path.join(dir, API_PROVIDERS_FILE);
  const res = loadState(file, { shape: credShape, fallback: () => ({}) });
  if (res.missing || res.bad || !isObj(res.data?.providers)) return [];
  const out = [];
  for (const [id, rec] of Object.entries(res.data.providers)) {
    if (!isObj(rec)) continue;
    const key = typeof rec.api_key === "string" ? rec.api_key.trim() : "";
    if (!key) continue;
    out.push({
      file,
      authMode: String(rec.auth_mode || "apikey"),
      providerId: String(rec.provider_id || id),
      baseUrl: typeof rec.base_url === "string" ? rec.base_url : "",
      wireApi: String(rec.wire_api || "responses"),
      defaultModel: typeof rec.default_model === "string" ? rec.default_model : "",
      extraModels: Array.isArray(rec.extra_models) ? rec.extra_models : [],
      apiKey: key,
      redactedKey: redactSecrets(key),
    });
  }
  return out;
}

/** 判断是否存在已配置的 API Key / 中转站凭据（独立于 ChatGPT OAuth 登录态） */
export function hasCodexApiCredentials({ codexHome = defaultCodexHome(), providerId = "" } = {}) {
  return Boolean(loadCodexApiCredentials({ codexHome, providerId }));
}

function removeIfLstatExists(fp, removed) {
  try {
    fs.lstatSync(fp);
    fs.rmSync(fp, { force: true });
    removed.push(fp);
  } catch { /* 目标文件或断链不存在跳过 */ }
}

function purgeAuthFilesInDir(dir, { includeApiProviders = false, includeMcpCredentials = false } = {}, removed = []) {
  // 绝不删除 auth.json.lock（上游 storage_commit.rs 的稳定提交锁）；MCP .credentials.json 仅在全量重置/显式要求时清理
  const names = ["auth.json"];
  if (includeMcpCredentials) names.push(".credentials.json");
  if (includeApiProviders) names.push(API_PROVIDERS_FILE);
  for (const name of names) removeIfLstatExists(path.join(dir, name), removed);
  try {
    for (const ent of fs.readdirSync(dir, { withFileTypes: true })) {
      if (ent.name.startsWith("auth.json.tmp-")) removeIfLstatExists(path.join(dir, ent.name), removed);
    }
  } catch { /* 目录不存在或不可读忽略 */ }
  return removed;
}

/** 清理全部分片目录中残留的 home/auth.json（含副本与软链），根治登出后凭据复活 */
export function purgeShardAuthCopies({ shardsBases = null, includeMcpCredentials = false } = {}) {
  const bases = Array.isArray(shardsBases) && shardsBases.length
    ? shardsBases
    : [path.join(CFG.home, ".codnexture", "shards"), path.join(CFG.home, ".cache", "hachineo-codex-shards")];
  const removed = [];
  for (const rawBase of bases) {
    if (typeof rawBase !== "string" || !rawBase.trim()) continue;
    const base = path.resolve(rawBase);
    let ents;
    try { ents = fs.readdirSync(base, { withFileTypes: true }); }
    catch { /* 分片根目录不存在忽略 */ continue; }
    for (const ent of ents) {
      if (!ent.isDirectory() || ent.isSymbolicLink() || ent.name === "_sqlite") continue;
      purgeAuthFilesInDir(path.join(base, ent.name, "home"), { includeApiProviders: false, includeMcpCredentials }, removed);
    }
  }
  return removed;
}

/** 清理 Codex 凭据落盘文件（登出默认保留 API 厂商与无关 MCP OAuth 凭据，仅全量重置时清全部） */
export function clearCodexCredentials({
  codexHome = defaultCodexHome(),
  keepApiProviders = false,
  includeMcpCredentials = null,
  purgeShards = true,
  shardsBases = null,
} = {}) {
  const dir = path.resolve(codexHome);
  const clearMcp = includeMcpCredentials === null ? !keepApiProviders : Boolean(includeMcpCredentials);
  const removed = [];
  purgeAuthFilesInDir(dir, { includeApiProviders: !keepApiProviders, includeMcpCredentials: clearMcp }, removed);
  if (purgeShards !== false) {
    for (const fp of purgeShardAuthCopies({ shardsBases, includeMcpCredentials: clearMcp })) {
      if (!removed.includes(fp)) removed.push(fp);
    }
  }
  return removed;
}

// ── engine-port.mjs auth 组契约实现 ──────────────────────────────────

/** 递归列出 Codex 凭据特征文件（跳过符号链接与非凭据运行目录） */
export function listCodexCredentialFiles(extraRoots = []) {
  const out = [];
  const seen = new Set();
  const walk = (dir, depth) => {
    if (out.length >= 1000 || depth > 6) return;
    let entries;
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); }
    catch { /* 目录不存在或不可读时跳过 */ return; }
    for (const e of entries) {
      if (out.length >= 1000) return;
      if (e.isSymbolicLink()) continue;
      const fp = path.join(dir, e.name);
      if (e.isDirectory()) {
        if (SKIP_SCAN_DIRS.has(e.name)) continue;
        walk(fp, depth + 1);
        continue;
      }
      if (!e.isFile()) continue;
      if (!CRED_NAME_RE.test(e.name) || e.name.endsWith(".bak")) continue;
      if (!seen.has(fp)) { seen.add(fp); out.push(fp); }
    }
  };
  for (const root of defaultCredRoots(extraRoots)) walk(root, 0);
  return out;
}

/** 检测本机是否存在有效 ChatGPT OAuth 会话文件（严格排除 api-providers.json，避免仅配 API Key 时误报已登录 ChatGPT） */
export function hasCodexSessionFiles(extraRoots = []) {
  for (const fp of listCodexCredentialFiles(extraRoots)) {
    if (path.basename(fp).toLowerCase() === API_PROVIDERS_FILE) continue;
    let st;
    try { st = fs.lstatSync(fp); } catch { /* 竞态删除忽略 */ continue; }
    if (st.isSymbolicLink() || !st.isFile() || st.size <= 0 || st.size > (2 << 20)) continue;
    if (/\.json$/i.test(fp)) {
      try {
        const j = JSON.parse(fs.readFileSync(fp, "utf8"));
        if (!isObj(j) || Object.keys(j).length === 0) continue;
        const tok = isObj(j.tokens) ? j.tokens : null;
        const hasTok = Boolean(tok && (tok.access_token || tok.refresh_token || tok.id_token));
        const hasTopTok = Boolean(
          (typeof j.access_token === "string" && j.access_token.trim())
          || (typeof j.refresh_token === "string" && j.refresh_token.trim())
          || (typeof j.id_token === "string" && j.id_token.trim()),
        );
        if (hasTok || hasTopTok) return true;
      } catch { /* 损坏 JSON 不计为有效凭据 */ continue; }
    } else {
      return true;
    }
  }
  return false;
}
