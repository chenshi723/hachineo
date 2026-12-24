// ─────────────────────────────────────────────────────────────────────
//  providers-sync.mjs —— 厂商 URL 安全校验、防 SSRF、Codex 双轨落盘与运行时清理（L2）
//
//  严格遵循规则 #5（Engine Isolation Wall）：严禁导入 codex-*.mjs，
//  所有运行时驱逐与隧道/代理解绑均通过 engine-port.mjs（poolPort / proxyPort）执行。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import net from "node:net";
import path from "node:path";
import { CFG, log, tz } from "./config.mjs";
import { isCodexCustomId, isCodexRuntime } from "./engine-catalog.mjs";
import { PROXY_MODEL_RE, authPort, isEnginePortsBound, poolPort, proxyPort } from "./engine-port.mjs";
import { fetchText } from "./http.mjs";
import { isBlockedIp, normalizeBase, redactKey, resolveAndPinHost } from "./provider-util.mjs";
import { MODEL_ID_RE, extraModelsOf, okWindow } from "./model-codec.mjs";

export const DEFAULT_OPENAI_BASE = "https://api.openai.com/v1";
export const LOOPBACK_HOSTS = new Set(["127.0.0.1", "localhost", "::1", "[::1]"]);

export const loopHost = (h) => h === "localhost" || h === "[::1]" || /^127\.\d+\.\d+\.\d+$/.test(h);

/** 接口地址是不是发往别的机器的明文 http（Key 会明文过网）；本机回环不算 */
export function plainRemote(u) {
  try {
    const x = new URL(u);
    return x.protocol === "http:" && !loopHost(x.hostname.toLowerCase().replace(/\.$/, ""));
  } catch { /* 非法 URL 不按远程明文报警 */ return false; }
}

/** 模型清单地址能不能带密钥去问：要 https、和接口地址同一个主机与端口（回环允许 http） */
export function modelsUrlOk(p) {
  try {
    const m = new URL(p.modelsUrl), b = new URL(p.baseUrl);
    const h = m.hostname.toLowerCase().replace(/\.$/, "");
    if (h !== b.hostname.toLowerCase().replace(/\.$/, "")) return false;
    if (m.port !== b.port) return false;
    return m.protocol === "https:" || (loopHost(h) && m.protocol === "http:");
  } catch { /* 非法 URL 拒绝携带密钥 */ return false; }
}

/** 带密钥的请求：不跨源重定向，同源最多 3 次；非 GET 仅跟 307/308 */
export async function fetchKeyed(url, opts = {}) {
  let u = new URL(url);
  for (let i = 0; ; i++) {
    const r = await fetch(u, { ...opts, redirect: "manual" });
    if (r.status < 300 || r.status >= 400 || r.status === 304) return r;
    const loc = r.headers.get("location");
    let n = null;
    try { n = loc ? new URL(loc, u) : null; } catch { /* 重定向目标非法 */ }
    if (!n || n.origin !== u.origin || i >= 3 || (opts.method && opts.method !== "GET" && r.status !== 307 && r.status !== 308)) {
      try { await r.body?.cancel(); } catch { /* 释放拒绝的重定向响应体 */ }
      throw new Error(`HTTP ${r.status} redirect refused`);
    }
    try { await r.body?.cancel(); } catch { /* 释放中间跳转响应体 */ }
    u = n;
  }
}

export function normalizeFetchBase(raw, protocol) {
  const s = String(raw || "").trim();
  if (!s) return "";
  if (protocol === "openai" || protocol === "codex-relay") return proxyPort().normalizeBase(s);
  let u;
  try { u = new URL(s); } catch { /* 非法 URL */ throw new Error(tz("接口地址要以 http:// 或 https:// 开头")); }
  if (u.protocol !== "https:" && u.protocol !== "http:") throw new Error(tz("接口地址要以 http:// 或 https:// 开头"));
  if (u.username || u.password) throw new Error(tz("接口地址里不能带账号口令"));
  u.search = "";
  u.hash = "";
  return (u.origin + u.pathname).replace(/\/+$/, "");
}

export function geminiModelsUrlOf(base) {
  const b = String(base || "").replace(/\/+$/, "");
  if (/\/v1beta\/models$/i.test(b)) return b;
  if (/\/v1beta$/i.test(b)) return b + "/models";
  return b + "/v1beta/models";
}

export function parseFetchedContextWindow(m) {
  for (const cand of [m?.context_length, m?.context_window, m?.max_model_len, m?.max_allowed_size, m?.input_token_limit, m?.inputTokenLimit, m?.contextWindow]) {
    if (cand == null || cand === "" || typeof cand === "boolean") continue;
    const n = Number(cand);
    if (okWindow(n)) return n;
  }
  return 0;
}

export function isCodexApiPreset(id, pre) {
  if (!pre || pre.login) return false;
  return pre.group === "codex" || pre.protocol === "codex-relay" || id === "codex-openai" || isCodexCustomId(id);
}

export function allocateDynamicCodexId(existingMap) {
  for (let i = 0; i < 16; i++) {
    const cand = `codex-custom-${crypto.randomBytes(4).toString("hex")}`;
    if (!existingMap || !existingMap[cand]) return cand;
  }
  return null;
}

const isClearWin = (v) => v === null || v === "" || v === 0 || v === "0";
const isValidWin = (v) => (typeof v === "number" || (typeof v === "string" && v.trim() !== "")) && okWindow(Number(v));

export function applyContextWindowPatch(cur, b) {
  if (!("contextWindow" in b)) return null;
  if (isClearWin(b.contextWindow)) delete cur.contextWindow;
  else if (isValidWin(b.contextWindow)) cur.contextWindow = Number(b.contextWindow);
  else return { error: "bad_context_window", message: tz("上下文窗口填 1024 到 16777216 之间的整数，也可以写 256k、1m") };
  return null;
}

export function applyExtraModelsPatch(cur, b) {
  if (!("extraModels" in b)) return null;
  const list = Array.isArray(b.extraModels) ? b.extraModels : null;
  if (!list || list.length > 64) return { error: "bad_extra_models", message: tz("更多模型最多 64 个") };
  for (const e of list) {
    const eid = e && typeof e === "object" && typeof e.id === "string" ? e.id.trim() : "";
    if (!MODEL_ID_RE.test(eid)) return { error: "bad_extra_models", message: tz("模型名不能有空格、逗号或控制字符，不超过 128 个字符：{id}", { id: String(e && e.id || "").slice(0, 40) }) };
    if (e.contextWindow !== undefined && !isClearWin(e.contextWindow) && !isValidWin(e.contextWindow)) {
      return { error: "bad_context_window", message: tz("上下文窗口填 1024 到 16777216 之间的整数，也可以写 256k、1m") };
    }
  }
  const clean = extraModelsOf({ extraModels: list });
  if (clean.length) cur.extraModels = clean; else delete cur.extraModels;
  return null;
}

export function validateOpenAiCompatFields(eff) {
  const effModel = String(eff.defaultModel || "").trim();
  if (!eff.baseUrl) return { error: "bad_baseUrl", message: tz("先填 OpenAI 兼容接口地址，如 https://api.openai.com/v1") };
  if (!effModel) return { error: "need_model", message: tz("先填模型名，如 gpt-4o") };
  if (!PROXY_MODEL_RE.test(effModel)) return { error: "bad_model", message: tz("OpenAI 兼容接口还没填有效的模型名") };
  const effFast = String(eff.fastModel || "").trim();
  if (effFast && !PROXY_MODEL_RE.test(effFast)) return { error: "bad_model", message: tz("OpenAI 兼容接口还没填有效的模型名") };
  if (Array.isArray(eff.extraModels) && eff.extraModels.some((e) => !PROXY_MODEL_RE.test(String(e?.id || "").trim()))) {
    return { error: "bad_extra_models", message: tz("OpenAI 兼容接口还没填有效的模型名") };
  }
  if (!String(eff.apiKey || "").trim()) return { error: "need_key", message: tz("先把 API Key 粘进来再保存") };
  return null;
}

export function hasControlOrWs(s) {
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    if (c <= 0x20 || c === 0x7f) return true;
  }
  return false;
}

export function normWireApi(raw, fallback = "responses") {
  const s = String(raw || fallback || "responses").trim().toLowerCase();
  if (s === "chat" || s === "chat_completions" || s === "chat-completions") return "chat_completions";
  return "responses";
}

export function sameUrlOrigin(a, b) {
  try { return new URL(a).origin === new URL(b).origin; } catch { /* 非法 URL 按不同源处理 */ return false; }
}

/** 归一化空地址为官方 OpenAI 地址后再做同源比对（防止空 prevBase 绕过跨源防 Key 外泄校验） */
export function sameEffectiveOrigin(prevBase, nextBase) {
  const a = String(prevBase || "").trim() || DEFAULT_OPENAI_BASE;
  const b = String(nextBase || "").trim() || DEFAULT_OPENAI_BASE;
  return sameUrlOrigin(a, b);
}

/** 同步校验 Codex 中转站 URL 语法、明文限制、网关自端口与直连内网/保留 IP（SSRF 静态第一道闸） */
export function validateCodexRelayUrlSync(rawUrl, { allowLoopback = true } = {}) {
  const trimmed = String(rawUrl || "").trim();
  if (!trimmed) return { ok: true, normalized: "", isLoopback: false, host: "", port: 0 };
  if (hasControlOrWs(trimmed)) {
    return { ok: false, status: 400, error: "bad_baseUrl", message: tz("接口地址不能包含空格或控制字符") };
  }
  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    /* 非法 URL 语法 */
    return { ok: false, status: 400, error: "bad_baseUrl", message: tz("接口地址格式不正确") };
  }
  if (parsed.protocol !== "https:" && parsed.protocol !== "http:") {
    return { ok: false, status: 400, error: "bad_baseUrl", message: tz("接口地址要以 http:// 或 https:// 开头") };
  }
  if (parsed.username || parsed.password) {
    return { ok: false, status: 400, error: "bad_baseUrl", message: tz("接口地址里不能带账号口令") };
  }
  if (parsed.search || parsed.hash) {
    return { ok: false, status: 400, error: "bad_baseUrl", message: tz("接口地址不能包含查询参数或锚点") };
  }
  const host = parsed.hostname.toLowerCase();
  const isLoopback = LOOPBACK_HOSTS.has(host);
  const port = parsed.port ? Number(parsed.port) : (parsed.protocol === "https:" ? 443 : 80);
  if (parsed.protocol === "http:" && !isLoopback) {
    return { ok: false, status: 400, error: "bad_baseUrl", message: tz("非本机回环地址仅支持 https://") };
  }
  if (isLoopback && !allowLoopback) {
    return { ok: false, status: 403, error: "ssrf_blocked", message: tz("本机回环地址需先点击「保存」，再测试连接或拉取模型") };
  }
  if (isLoopback && Number(CFG.port) > 0 && port === Number(CFG.port)) {
    return { ok: false, status: 403, error: "ssrf_blocked", message: tz("不能填网关自身的本机端口") };
  }
  const stripped = host.replace(/^\[|\]$/g, "").replace(/\.+$/, "");
  const looksLikeNumericIp = !stripped.includes(":") && /^[0-9a-fA-FxX.]+$/.test(stripped) && /[0-9]/.test(stripped);
  if ((net.isIP(stripped) || looksLikeNumericIp) && !isLoopback) {
    if (isBlockedIp(stripped, { allowLoopback: false, allowTunFakeIp: false })) {
      return { ok: false, status: 403, error: "ssrf_blocked", message: tz("内网或保留 IP 地址已被安全拦截") };
    }
  }
  let normalized = "";
  try { normalized = normalizeBase(trimmed); } catch { /* 规范化失败 */ }
  if (!normalized) return { ok: false, status: 400, error: "bad_baseUrl", message: tz("接口地址格式不正确") };
  return { ok: true, normalized, isLoopback, host, port };
}

/** 异步 DNS 解析并钉死校验 Codex 中转站主机（防 DNS Rebinding / 内网 / 元数据地址 SSRF） */
export async function validateCodexRelayUrlAsync(rawUrl, { allowLoopback = true, lookupFn = null } = {}) {
  const sync = validateCodexRelayUrlSync(rawUrl, { allowLoopback });
  if (!sync.ok || !sync.normalized) return sync;
  try {
    const pinned = await resolveAndPinHost(sync.host, {
      allowLoopback: Boolean(allowLoopback && sync.isLoopback),
      allowTunFakeIp: sync.normalized.startsWith("https://"),
      ...(typeof lookupFn === "function" ? { lookupFn } : {}),
    });
    return { ...sync, pinned };
  } catch (err) {
    return {
      ok: false,
      status: 403,
      error: "ssrf_blocked",
      message: redactKey(String(err?.message || "blocked relay host")),
    };
  }
}

export function resolveCodexHomeDir() {
  const envHome = String(process.env.CODEX_HOME || "").trim();
  return envHome ? path.resolve(envHome) : path.join(CFG.home, ".codex");
}

/**
 * 同步 Codex API Key / 中转站配置至 $CODEX_HOME/api-providers.json（经 authPort() 单一写者委托）。
 * 仅在非 Codex 隔离单测（未绑定端口）时返回 true；Codex 运行态未绑端口将 fail-closed 抛 503。
 */
export function syncCodexApiProviderStore(opts = {}) {
  if (isEnginePortsBound()) return authPort().syncApiCredentials(opts);
  if (isCodexRuntime(CFG.engine)) return authPort().syncApiCredentials(opts);
  return true;
}

/** 温和驱逐配置受影响的 Codex 分片（空闲立关，忙碌标记 evictOnRelease 排空；未绑端口时静默跳过） */
export function evictCodexShardsForConfigChange(providerId = "", reason = "config_changed") {
  if (!isEnginePortsBound()) return;
  const pool = poolPort();
  if (typeof pool?.evictByAuth !== "function") return;
  const pid = String(providerId || "").trim();
  try {
    const r = pool.evictByAuth(pid ? { providerKey: pid } : null, { immediate: false, reason });
    if (r && typeof r.catch === "function") r.catch((e) => log(`[provider] evictByAuth 失败 (${pid || "all"}): ${e?.message || e}`));
  } catch (e) {
    log(`[provider] evictByAuth 失败 (${pid || "all"}): ${e?.message || e}`);
  }
}

/** 清理 Codex 厂商关联的分片池、本机入站代理与隧道放行表，并按剩余有效中转站重建放行表 */
export async function cleanupCodexProviderRuntime({
  id = "",
  reason = "provider_update",
  providersMap = null,
  codexHome = resolveCodexHomeDir(),
} = {}) {
  if (!isEnginePortsBound()) return;
  const pid = String(id || "").trim();
  const pool = poolPort();
  const px = proxyPort();
  const pending = [];
  if (pid && typeof pool.evictByAuth === "function") {
    try {
      const r = pool.evictByAuth({ providerKey: pid }, { immediate: false, reason });
      if (r && typeof r.then === "function") pending.push(r.catch((e) => log(`[provider] evictByAuth 失败 (${pid}): ${e?.message || e}`)));
    } catch (e) {
      log(`[provider] evictByAuth 失败 (${pid}): ${e?.message || e}`);
    }
  }
  if (pid && typeof px.closeIngress === "function") {
    try {
      const r = px.closeIngress(pid);
      if (r && typeof r.then === "function") pending.push(r.catch((e) => log(`[provider] closeIngress 失败 (${pid}): ${e?.message || e}`)));
    } catch (e) {
      log(`[provider] closeIngress 失败 (${pid}): ${e?.message || e}`);
    }
  }
  if (typeof px.clearTunnelEndpoints === "function") {
    try {
      px.clearTunnelEndpoints();
      if (typeof px.allowTunnelEndpoint === "function") {
        const seen = new Set();
        const allow = (raw) => {
          const s = String(raw || "").trim();
          if (!s || !s.startsWith("https://") || seen.has(s)) return;
          seen.add(s);
          px.allowTunnelEndpoint(s);
        };
        for (const p of Object.values(providersMap || {})) {
          if (p && p.group === "codex" && !p.login && p.apiKey && p.baseUrl) allow(p.baseUrl);
        }
        const entries = authPort().listApiCredentials({ codexHome });
        for (const rec of Array.isArray(entries) ? entries : []) {
          const recKey = rec?.apiKey || rec?.api_key;
          const recBase = rec?.baseUrl || rec?.base_url;
          if (rec && recKey && recBase) allow(recBase);
        }
      }
    } catch (e) {
      log(`[provider] 重建隧道放行表失败 (${pid}): ${e?.message || e}`);
    }
  }
  if (pending.length) await Promise.all(pending);
}

/** OpenAI 兼容接口的密钥测试：先白拿 /models，不行再发一条 max_tokens=1 的消息 */
export async function testOpenAiCompatible(v, key) {
  const model = String(v.defaultModel || "").trim();
  if (!String(v.baseUrl || "").trim()) return { ok: false, message: tz("还没填接口地址") };
  if (!model) return { ok: false, message: tz("还没填模型名") };
  if (!PROXY_MODEL_RE.test(model)) return { ok: false, message: tz("OpenAI 兼容接口还没填有效的模型名") };
  const headers = { authorization: `Bearer ${key}` };
  const errText = async (r) => {
    let text = "";
    try { text = await fetchText(r); } catch { /* 读错误响应体失败时按空处理 */ }
    let msg = text.trim().slice(0, 200);
    try { const j = JSON.parse(text); msg = j.error?.message || j.message || j.msg || msg; } catch { /* 非 JSON 错误体直接取纯文本 */ }
    return proxyPort().redactKey(String(msg || tz("（空）")), key).slice(0, 200);
  };
  try {
    const r = await fetchKeyed(proxyPort().modelsUrlOf(v.baseUrl), { headers, signal: AbortSignal.timeout(15000) });
    if (r.ok) {
      let j = null;
      try { j = JSON.parse(await fetchText(r)); } catch { /* 非 JSON 模型清单按无效处理并回落试发消息 */ }
      if (j && Array.isArray(j.data)) {
        return { ok: true, message: tz("密钥有效（模型清单，{n} 个模型）", { n: j.data.length }) };
      }
    } else if (r.status !== 404 && r.status !== 405) {
      return { ok: false, status: r.status, message: tz("地址回了 {s}：{msg}", { s: r.status, msg: await errText(r) }) };
    } else {
      try { await r.body?.cancel(); } catch { /* 取消未读响应体失败可忽略 */ }
    }
    const probe = async (tokenKey, tokenVal) => {
      const resp = await fetchKeyed(proxyPort().chatUrl(v.baseUrl), {
        method: "POST", headers: { ...headers, "content-type": "application/json" },
        signal: AbortSignal.timeout(30000),
        body: JSON.stringify({ model, messages: [{ role: "user", content: "hi" }], [tokenKey]: tokenVal, stream: false }),
      });
      let text = "";
      try { text = await fetchText(resp); } catch { /* 读响应体失败按空处理 */ }
      let j = null;
      try { j = JSON.parse(text); } catch { /* 非 JSON 响应按原文本处理 */ }
      return { resp, text, j };
    };
    let { resp, text, j } = await probe("max_tokens", 1);
    if (resp.status === 400 && /max_completion_tokens/i.test(String(j?.error?.message || j?.message || text))) {
      ({ resp, text, j } = await probe("max_completion_tokens", 16));
    }
    if (resp.ok && j && Array.isArray(j.choices)) return { ok: true, message: tz("密钥有效（试发一条消息）") };
    const msg = j?.error?.message || j?.message || text.trim().slice(0, 200) || tz("（空）");
    return { ok: false, status: resp.status, message: tz("地址回了 {s}，但没法确认密钥有效：{msg}", { s: resp.status, msg: proxyPort().redactKey(String(msg), key).slice(0, 200) }) };
  } catch (e) {
    return { ok: false, message: tz("连不上：{err}", { err: proxyPort().redactKey(e.message, key) }) };
  }
}

/** 解析上游 /models 响应正文并过滤合法模型列表（自动脱敏密钥） */
export function parseProviderModelsPayload({ r, text, v, key }) {
  let j = null;
  try { j = JSON.parse(text); } catch { /* 非 JSON 响应按原文本处理 */ }
  if (!r.ok) {
    const rawErr = j?.error?.message || j?.message || j?.msg || (typeof j?.error === "string" ? j.error : "") || text.trim() || tz("（空）");
    const clean = proxyPort().redactKey(String(rawErr), key).replace(/\s+/g, " ").trim().slice(0, 200) || tz("（空）");
    return { ok: false, status: r.status, message: tz("地址回了 {s}：{msg}", { s: r.status, msg: clean }) };
  }
  const embeddedErr = j && typeof j === "object" && !Array.isArray(j) && (j.error || j.type === "error" || j.success === false)
    ? (j.error?.message || j.message || j.msg || (typeof j.error === "string" ? j.error : ""))
    : null;
  const rawList = j && typeof j === "object" && !Array.isArray(j) && embeddedErr === null
    ? (Array.isArray(j.data) ? j.data : (Array.isArray(j.models) ? j.models : null))
    : null;
  if (!rawList) {
    const what = embeddedErr
      ? proxyPort().redactKey(String(embeddedErr), key).replace(/\s+/g, " ").trim().slice(0, 200)
      : (text.trim() ? proxyPort().redactKey(text.trim(), key).replace(/\s+/g, " ").trim().slice(0, 120) : tz("（空）"));
    return { ok: false, status: r.status, message: tz("拉取模型清单失败：{msg}", { msg: what || tz("（空）") }) };
  }
  const models = [];
  const seen = new Set();
  for (const m of rawList) {
    if (!m || typeof m !== "object") continue;
    let mid = "";
    if (typeof m.id === "string" && m.id.trim()) {
      mid = m.id.trim();
    } else if (typeof m.name === "string" && m.name.trim()) {
      mid = m.name.trim();
      if (v.protocol === "gemini" || /^models\//.test(mid)) mid = mid.replace(/^models\//, "");
    }
    if (!mid || seen.has(mid) || !MODEL_ID_RE.test(mid)) continue;
    if (v.protocol === "openai" && !PROXY_MODEL_RE.test(mid)) continue;
    seen.add(mid);
    models.push({ id: mid, contextWindow: parseFetchedContextWindow(m) });
    if (models.length >= 500) break;
  }
  return { ok: true, models };
}
