// ─────────────────────────────────────────────────────────────────────
//  openaicompat.mjs —— 本机 Gemini → OpenAI 兼容转发层（仅开发版 !sealed() 可用）
//
//  仅用于开发者在本地开发版（edition.mjs 中 SEALED = false）进行交叉测试与调试；
//  正式发行版（sealed() === true）下硬性禁用，不暴露入口且拒绝启动转发层。
//  Antigravity CLI（agy）只会讲 Gemini 协议，也只肯把密钥交给
//  GOOGLE_GEMINI_BASE_URL 指向的端点。开发调试需要连接 OpenAI 协议端点时，
//  网关在本进程里起一个只绑 127.0.0.1 的小 HTTP 服务：
//
//      agy ──Gemini──▶ 本模块（随机一次性本地密钥）──OpenAI Chat Completions──▶ 用户配置的接口
//
//  · 本地密钥每个网关进程随机生成，只在环境变量里交给 agy，不写盘、不进日志。
//  · 上游地址、上游密钥只在本进程内存里，不下发给 agy。
//  · 只接受回环连接、精确 Host、x-goog-api-key；不接受 ?key= 查询串。
//  · 只转发 /v1beta|v1/models/<id>:(stream)generateContent；模型名一律换成用户配置的那个。
// ─────────────────────────────────────────────────────────────────────
import crypto from "node:crypto";
import http from "node:http";
import { log, tz } from "./config.mjs";
import { onShutdown } from "./crashguard.mjs";
import { sealed } from "./edition.mjs";
import {
  BadRequest,
  EFFORT_SLOTS,
  HttpError,
  OPENAI_EFFORTS,
  fallbackOpenAiBody,
  formatErrorResponse,
  formatSseCandidate,
  normalizeEffort,
  redactKey,
  toOpenAI,
  translateCompletion,
} from "./openaicompat-codec.mjs";
import {
  DEFAULT_OPENAI_MAX_CONCURRENCY,
  MAX_OPENAI_MAX_CONCURRENCY,
  MIN_OPENAI_MAX_CONCURRENCY,
  callUpstream,
  createBridgeLimiter,
  destroyUpstreamAgents,
  drainUpstreamForReuse,
  normalizeMaxConcurrency,
  parseMaxConcurrency,
  readErrorSnippet,
  resolveMaxConcurrency,
  wrapUpstreamBody,
} from "./openaicompat-transport.mjs";
export {
  DEFAULT_OPENAI_MAX_CONCURRENCY,
  MAX_OPENAI_MAX_CONCURRENCY,
  MIN_OPENAI_MAX_CONCURRENCY,
  OPENAI_EFFORTS,
  createBridgeLimiter,
  destroyUpstreamAgents,
  normalizeMaxConcurrency,
  parseMaxConcurrency,
  redactKey,
};

const HOST = "127.0.0.1";
const MAX_BODY = 32 * 1024 * 1024;      // agy 一轮的上下文 + 工具结果
const UPSTREAM_TIMEOUT_MS = 10 * 60 * 1000;
export const OPENAI_MODEL_RE = /^(?!.*:\/\/)[A-Za-z0-9_][A-Za-z0-9_.:/@+-]{0,199}$/;
const object = (x) => x !== null && typeof x === "object" && !Array.isArray(x);
const field = (o, camel, snake) => o?.[camel] ?? o?.[snake];
function systemTextOf(request) {
  const system = field(request, "systemInstruction", "system_instruction");
  if (!system || !Array.isArray(system.parts)) return "";
  return system.parts.filter((p) => typeof p?.text === "string").map((p) => p.text).join("\n");
}
function declaredToolNamesOf(request) {
  const names = new Set();
  if (!Array.isArray(request?.tools)) return names;
  for (const group of request.tools) {
    if (!object(group)) continue;
    const fs = field(group, "functionDeclarations", "function_declarations");
    if (!Array.isArray(fs)) continue;
    for (const f of fs) {
      if (typeof f?.name === "string" && f.name) names.add(f.name);
    }
  }
  return names;
}
function classifyAgentRole(request, declaredNames = null) {
  const names = declaredNames || declaredToolNamesOf(request);
  const sys = systemTextOf(request);
  const isWorkflowChild = names.has("finish");
  const isSubagent = sys.includes("<subagent_reminder>");
  const isSwarmWorker = sys.includes("<swarm_worker>");
  return { isWorkflowChild, isSubagent, isSwarmWorker, isChild: isWorkflowChild || isSubagent || isSwarmWorker };
}
function classifyPriority(request) {
  return classifyAgentRole(request).isChild ? 1 : 0;
}
const LOCAL_KEY = /^[0-9a-f]{48}$/;

/** 用户填的 OpenAI 接口地址：必须是 http(s)、不带账号口令；只写主机时补 /v1（OpenAI 生态惯例） */
export function normalizeBase(raw) {
  let u;
  try { u = new URL(String(raw || "").trim()); } catch { throw new Error(tz("接口地址要以 http:// 或 https:// 开头")); }
  if (u.protocol !== "https:" && u.protocol !== "http:") throw new Error(tz("接口地址要以 http:// 或 https:// 开头"));
  if (u.username || u.password) throw new Error(tz("接口地址里不能带账号口令"));
  u.search = "";
  u.hash = "";
  let p = u.pathname.replace(/\/+$/, "");
  if (!p) p = "/v1";
  return u.origin + p;
}
export function chatUrl(raw) {
  const b = normalizeBase(raw);
  return /\/chat\/completions$/.test(b) ? b : b + "/chat/completions";
}
export function modelsUrlOf(raw) {
  const b = normalizeBase(raw);
  return /\/chat\/completions$/.test(b) ? b.replace(/\/chat\/completions$/, "/models") : b + "/models";
}

// ── 本机 HTTP 入口 ────────────────────────────────────────────────────
function json(res, status, body) {
  res.writeHead(status, { "content-type": "application/json; charset=utf-8", "cache-control": "no-store", "x-content-type-options": "nosniff" });
  res.end(JSON.stringify(body));
}
function authenticate(req, url, routesByKey) {
  const token = req.headers["x-goog-api-key"];
  if (url.searchParams.has("key") || typeof token !== "string" || !LOCAL_KEY.test(token)) return null;
  const buf = Buffer.from(token, "ascii");
  let matched = null;
  for (const [key, route] of routesByKey.entries()) {
    const keyBuf = Buffer.from(key, "ascii");
    if (keyBuf.length === buf.length && crypto.timingSafeEqual(buf, keyBuf)) matched = route;
  }
  return matched;
}
function readJson(req, signal) {
  const declared = Number(req.headers["content-length"]);
  if (Number.isFinite(declared) && declared > MAX_BODY) throw new HttpError(413, "Request is too large.");
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0, settled = false;
    const cleanup = () => {
      if (signal) signal.removeEventListener("abort", onAbort);
      req.off("data", onData);
      req.off("end", onEnd);
      req.off("error", onErr);
      req.off("aborted", onAbort);
    };
    const fail = (err) => {
      if (settled) return;
      settled = true;
      chunks.length = 0;
      cleanup();
      reject(err);
    };
    const onAbort = () => fail(new Error("aborted"));
    const onErr = (err) => fail(err);
    const onData = (chunk) => {
      if (settled) return;
      size += chunk.length;
      if (size > MAX_BODY) { fail(new HttpError(413, "Request is too large.")); return; }
      chunks.push(chunk);
    };
    const onEnd = () => {
      if (settled) return;
      settled = true;
      cleanup();
      try {
        resolve(JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(Buffer.concat(chunks, size))));
      } catch { reject(new BadRequest("Invalid JSON.")); }
    };
    if (signal?.aborted) { onAbort(); return; }
    if (signal) signal.addEventListener("abort", onAbort, { once: true });
    req.on("data", onData);
    req.on("end", onEnd);
    req.on("error", onErr);
    req.on("aborted", onAbort);
  });
}

async function writeFrame(res, signal, parts, reason, usage) {
  if (signal.aborted || res.destroyed || res.writableEnded) throw new Error("aborted");
  if (!res.headersSent) {
    res.writeHead(200, { "content-type": "text/event-stream; charset=utf-8", "cache-control": "no-store", "x-content-type-options": "nosniff" });
    res.socket?.setNoDelay?.(true);
  }
  const buf = Buffer.from(formatSseCandidate(parts, reason, usage));
  if (!res.write(buf)) {
    if (signal.aborted || res.destroyed || res.writableEnded) throw new Error("aborted");
    await new Promise((resolve, reject) => {
      let settled = false;
      const cleanup = () => {
        clearInterval(t);
        res.off("drain", done);
        res.off("close", aborted);
        res.off("error", aborted);
        signal.removeEventListener("abort", aborted);
      };
      const done = () => {
        if (settled) return;
        settled = true;
        cleanup();
        resolve();
      };
      const aborted = () => {
        if (settled) return;
        settled = true;
        cleanup();
        reject(new Error("aborted"));
      };
      const t = setInterval(() => {
        if (signal.aborted || res.destroyed || res.writableEnded) aborted();
        else if (res.writableLength === 0) done();
      }, 200);
      t.unref?.();
      res.once("drain", done);
      res.once("close", aborted);
      res.once("error", aborted);
      signal.addEventListener("abort", aborted, { once: true });
    });
  }
}

async function translate(response, res, stream, signal, apiKey) {
  await translateCompletion(response, {
    stream,
    signal,
    apiKey,
    onFrame: async (parts, reason, usage, isFinal) => {
      await writeFrame(res, signal, parts, reason, usage);
      if (isFinal) res.end();
    },
    onJson: (payload) => json(res, 200, payload),
  });
}

async function handle(req, res, conn, routesByKey, limiter, activeStops = null) {
  const stop = new AbortController();
  const signal = stop.signal;
  if (activeStops) activeStops.add(stop);
  res.once("close", () => { if (!res.writableFinished) stop.abort(); });
  let upstreamTimer = null;
  let keepStopForDrain = false;
  try {
    const expectedHost = `${HOST}:${req.socket.localPort}`;
    if (req.socket.remoteAddress !== HOST || req.headers.host !== expectedHost || req.headers.origin || !req.url?.startsWith("/") || req.url.startsWith("//")) {
      throw new HttpError(403, "Only local CLI requests are accepted.");
    }
    const url = new URL(req.url, `http://${expectedHost}`);
    const route = authenticate(req, url, routesByKey);
    if (!route) throw new HttpError(401, "Invalid local bridge key.");
    const match = /^\/(?:v1beta|v1)\/models(?:\/(.+))?$/.exec(url.pathname);
    if (!match) throw new HttpError(404, "Unknown Gemini route.");
    let id;
    try { id = match[1] == null ? null : decodeURIComponent(match[1]); } catch { throw new BadRequest("Invalid Gemini model path."); }
    const modelInfo = (m) => ({ name: `models/${m}`, displayName: m, supportedGenerationMethods: ["generateContent", "streamGenerateContent"] });
    if (req.method === "GET") {
      const list = Array.isArray(conn.models) && conn.models.length ? conn.models : [conn.model];
      if (id == null) return json(res, 200, { models: list.map(modelInfo) });
      if (!list.includes(id)) throw new HttpError(404, "This model is not configured in the local bridge.");
      return json(res, 200, modelInfo(id));
    }
    const operation = /^(.*):(generateContent|streamGenerateContent)$/.exec(id ?? "");
    if (req.method !== "POST" || !operation) throw new HttpError(404, "Unknown Gemini route.");
    if (!operation[1] || operation[1].length > 200) throw new BadRequest("Invalid Gemini model path.");
    const stream = operation[2] === "streamGenerateContent";

    // Pre-Read 准入闸门：先判 Content-Length 超限 (413) 与队满 / 字节预算 / 并发读体上限 (429)，
    // 转换完成后只执行一次 Buffer.from(JSON.stringify(reqBody)) 并释放原始 Gemini 对象。
    const declared = Number(req.headers["content-length"]);
    if (Number.isFinite(declared) && declared > MAX_BODY) throw new HttpError(413, "Request is too large.");
    const estBytes = Number.isFinite(declared) && declared > 0 ? declared : 0;
    const leaveRead = limiter.enterRead(estBytes);
    let bodyBuf;
    let priority;
    try {
      const input = await readJson(req, signal);
      priority = classifyPriority(input);
      const reqBody = toOpenAI(input, route.model, stream, route.effort);
      bodyBuf = Buffer.from(JSON.stringify(reqBody), "utf8");
    } finally {
      leaveRead();
    }
    if (signal.aborted) return;

    // 排队阶段不提前写响应头、走 queueTimeoutMs；拿到执行槽位后再启动 UPSTREAM_TIMEOUT_MS。
    const release = await limiter.acquire({ bytes: bodyBuf.length, priority, signal });
    try {
      if (signal.aborted) return;
      upstreamTimer = setTimeout(() => stop.abort(), UPSTREAM_TIMEOUT_MS);
      upstreamTimer.unref?.();
      const upstreamUrl = new URL(chatUrl(conn.baseUrl));
      let result = await callUpstream(upstreamUrl, conn.apiKey, bodyBuf, signal);
      let parsedBody = null;
      for (let attempt = 0; attempt < 5 && result.statusCode === 400; attempt++) {
        const { detail, snippet } = await readErrorSnippet(result, conn.apiKey, signal);
        if (signal.aborted) return;
        if (parsedBody == null) parsedBody = JSON.parse(bodyBuf.toString("utf8"));
        const retryBody = fallbackOpenAiBody(parsedBody, detail);
        if (!retryBody) {
          log(`[openai] 上游返回 HTTP 400${snippet ? `：${snippet}` : ""}`);
          throw new HttpError(400, snippet
            ? `Chat Completions request failed (HTTP 400): ${snippet}`
            : "Chat Completions request failed (HTTP 400). Check the local bridge and its configured upstream.");
        }
        parsedBody = retryBody;
        bodyBuf = Buffer.from(JSON.stringify(parsedBody), "utf8");
        result = await callUpstream(upstreamUrl, conn.apiKey, bodyBuf, signal);
      }
      if (result.statusCode !== 200) {
        const status = result.statusCode;
        if (status === 429 || status === 503) limiter.noteUpstreamThrottle();
        const { snippet } = await readErrorSnippet(result, conn.apiKey, signal);
        log(`[openai] 上游返回 HTTP ${status}${snippet ? `：${snippet}` : ""}`);
        const mapped = [400, 401, 402, 403, 404, 413, 429, 503, 504].includes(status) ? status : 502;
        throw new HttpError(mapped, snippet
          ? `Chat Completions request failed (HTTP ${status}): ${snippet}`
          : `Chat Completions request failed (HTTP ${status}). Check the local bridge and its configured upstream.`);
      }
      limiter.noteUpstreamSuccess();
      // 少数网关/CDN 不认 accept-encoding: identity，照样压缩；用可控包装解开并保证中断/退出不挂死
      const { body, cleanup } = wrapUpstreamBody(result, signal);
      let deferredDrain = false;
      try {
        await translate(body, res, stream, signal, conn.apiKey);
        if (!result.readableEnded && !result.destroyed && !signal.aborted) {
          // 响应已通过 res.end() 交付给客户端：立刻释放并发槽位，残留尾字节（如 gzip 尾帧或 chunked 0\r\n\r\n）
          // 在后台短排空（≤50ms / ≤4KB）后归还连接池或销毁，避免客户端收尾后仍占用 active 槽位
          deferredDrain = true;
          keepStopForDrain = true;
          clearTimeout(upstreamTimer);
          upstreamTimer = null;
          release();
          drainUpstreamForReuse(result, body, signal).finally(() => {
            cleanup();
            if (activeStops) activeStops.delete(stop);
          });
        }
      } finally {
        if (!deferredDrain) cleanup();
      }
    } finally {
      clearTimeout(upstreamTimer);
      upstreamTimer = null;
      release();
    }
  } catch (err) {
    if (res.destroyed || signal.aborted) return;
    if (res.headersSent) { res.destroy(); return; }
    res.setHeader("connection", "close");
    req.resume();
    const { status, body } = formatErrorResponse(err);
    json(res, status, body);
  } finally {
    if (upstreamTimer) clearTimeout(upstreamTimer);
    if (activeStops && !keepStopForDrain) activeStops.delete(stop);
  }
}

// ── 生命周期：同一时刻只保留一份，配置一变就换新的 ────────────────────
function collectOpenAiModels(p, defaultModel) {
  const models = [];
  const seen = new Set();
  const add = (raw) => {
    const id = typeof raw === "string" ? raw.trim() : "";
    if (!id || seen.has(id) || !OPENAI_MODEL_RE.test(id)) return;
    seen.add(id);
    models.push(id);
  };
  add(defaultModel ?? p?.defaultModel);
  add(p?.fastModel);
  if (Array.isArray(p?.extraModels)) {
    for (const e of p.extraModels) add(typeof e === "string" ? e : e?.id);
  }
  return models;
}

function connectionOf(p) {
  if (!p || p.protocol !== "openai") return null;
  const baseUrl = normalizeBase(p.baseUrl);
  const apiKey = String(p.apiKey || "").trim();
  const model = String(p.defaultModel || "").trim();
  if (!apiKey) throw new Error(tz("OpenAI 兼容接口还没填 API Key"));
  if (!OPENAI_MODEL_RE.test(model)) throw new Error(tz("OpenAI 兼容接口还没填有效的模型名"));
  // maxConcurrency / models（fastModel、extraModels）刻意不进入 sig：
  // 改动这些字段只做原地热更新，零 409、零重建桥、零冷重启 ACP_POOL。
  const maxConcurrency = resolveMaxConcurrency(p.maxConcurrency);
  const models = collectOpenAiModels(p, model);
  return { baseUrl, apiKey, model, models, maxConcurrency, sig: JSON.stringify([baseUrl, apiKey, model]) };
}
let CURRENT = null;      // { sig, key, keys, routesBySlot, routesByKey, port, url, server, conn, limiter }
let STARTING = null;
let INGRESS_GEN = 0;

function getOrMintRouteKey(routesBySlot, routesByKey, model, effort) {
  const slot = `${model}\0${effort}`;
  let k = routesBySlot.get(slot);
  if (!k) {
    do {
      k = crypto.randomBytes(24).toString("hex");
    } while (routesByKey.has(k));
    routesBySlot.set(slot, k);
    routesByKey.set(k, { model, effort });
  }
  return k;
}

function viewIngress(cur, effort, wantModel = "") {
  if (!cur) return null;
  const eff = normalizeEffort(effort);
  const want = typeof wantModel === "string" ? wantModel.trim() : "";
  const list = Array.isArray(cur.conn.models) && cur.conn.models.length ? cur.conn.models : [cur.conn.model];
  const targetModel = want && list.includes(want) ? want : cur.conn.model;
  const key = getOrMintRouteKey(cur.routesBySlot, cur.routesByKey, targetModel, eff);
  return { ...cur, key, model: targetModel, effort: eff };
}

function disposeIngressInstance(inst) {
  if (!inst || inst._disposed) return false;
  inst._disposed = true;
  if (inst.activeStops) {
    for (const s of inst.activeStops) {
      try { s.abort(); } catch { /* 同步中止在途请求失败可忽略 */ }
    }
    inst.activeStops.clear();
  }
  try { inst.limiter?.close(); } catch { /* 清理排队调度器失败可忽略 */ }
  try { inst.server?.close(); } catch { /* 关闭旧监听失败可忽略 */ }
  try { inst.server?.closeAllConnections?.(); } catch { /* 清理旧连接失败可忽略 */ }
  return true;
}

function closeCurrent() {
  INGRESS_GEN++;
  const cur = CURRENT;
  CURRENT = null;
  disposeIngressInstance(cur);
  destroyUpstreamAgents();
}
export function closeOpenAiIngress() { closeCurrent(); }
onShutdown("openai-ingress", closeOpenAiIngress);

function matchesCurrentIngress(p) {
  if (!CURRENT) return false;
  if (p === undefined) return true;
  let conn;
  try { conn = connectionOf(p); } catch { return false; }
  return Boolean(conn && CURRENT.sig === conn.sig);
}

/** 原地热更新当前运行中 OpenAI 桥的并发上限（不重建端口、不断开在途请求、不重启 ACP_POOL） */
export function updateOpenAiConcurrency(n, p) {
  const next = resolveMaxConcurrency(n);
  if (!matchesCurrentIngress(p)) return { updated: false, maxActive: next };
  CURRENT.conn.maxConcurrency = next;
  const applied = CURRENT.limiter.setMaxActive(next);
  return { updated: true, maxActive: applied };
}

/** 原地热更新当前运行中 OpenAI 桥的已配置模型清单（保留已签发路由密钥供在途请求平滑完成，零端口重启、零 409） */
export function updateOpenAiModels(p) {
  let conn;
  try { conn = connectionOf(p); } catch { return { updated: false, models: [] }; }
  if (!conn || !CURRENT || CURRENT.sig !== conn.sig) {
    return { updated: false, models: conn ? [...conn.models] : [] };
  }
  CURRENT.conn.models = conn.models;
  return { updated: true, models: [...CURRENT.conn.models] };
}

/** 读取当前运行中 OpenAI 桥的排队调度器快照（供测试与诊断观测） */
export function getOpenAiBridgeStats() {
  return CURRENT?.limiter ? CURRENT.limiter.stats() : null;
}

/** 同步取已经起好的入口（agyEnv 用）；配置不匹配或还没起好时返回 null。
 *  按 (model, effort) 取对应的本机一次性密钥，不同会话并行使用不同模型/思考强度互不串台。 */
export function openAiIngressFor(p, effort = "", model = "") {
  if (sealed()) return null;
  let conn;
  try { conn = connectionOf(p); } catch { return null; }
  const wantModel = typeof model === "string" ? model : (model?.model || "");
  return conn && CURRENT && CURRENT.sig === conn.sig ? viewIngress(CURRENT, effort, wantModel) : null;
}

/** 确保本机入口已按这家配置运行；返回 {key, keys, model, effort, url, port} */
export async function ensureOpenAiIngress(p, effort = "", opts = null) {
  if (sealed()) throw new Error("OpenAI-compatible bridge is disabled in release builds (dev only).");
  const conn = connectionOf(p);
  if (!conn) return null;
  const wantModel = typeof opts === "string" ? opts : (opts?.model || "");
  const syncLive = () => {
    if (!CURRENT || CURRENT.sig !== conn.sig) return;
    if (CURRENT.conn.maxConcurrency !== conn.maxConcurrency) {
      CURRENT.conn.maxConcurrency = conn.maxConcurrency;
      CURRENT.limiter.setMaxActive(conn.maxConcurrency);
    }
    CURRENT.conn.models = conn.models;
  };
  while (STARTING) {
    const waitGen = INGRESS_GEN;
    await STARTING.catch(() => { /* 等待前一次启动收尾 */ });
    if (waitGen !== INGRESS_GEN) return null;
    if (CURRENT && CURRENT.sig === conn.sig) {
      syncLive();
      return viewIngress(CURRENT, effort, wantModel);
    }
  }
  if (CURRENT && CURRENT.sig === conn.sig) {
    syncLive();
    return viewIngress(CURRENT, effort, wantModel);
  }
  const startPromise = (async () => {
    closeCurrent();
    const gen = INGRESS_GEN;
    const routesBySlot = new Map();
    const routesByKey = new Map();
    const keys = Object.create(null);
    for (const slot of EFFORT_SLOTS) keys[slot] = getOrMintRouteKey(routesBySlot, routesByKey, conn.model, slot);
    const limiter = createBridgeLimiter({ maxActive: conn.maxConcurrency, ...(opts?.limiterOpts || {}) });
    const activeStops = new Set();
    const server = http.createServer((req, res) => {
      handle(req, res, conn, routesByKey, limiter, activeStops).catch(() => { try { res.destroy(); } catch { /* 销毁异常连接失败可忽略 */ } });
    });
    server.headersTimeout = 15_000;
    server.requestTimeout = 60_000;
    server.keepAliveTimeout = 1_000;
    const pendingInst = { server, limiter, activeStops };
    try {
      await new Promise((resolve, reject) => {
        const fail = (e) => { server.off("listening", ok); reject(e); };
        const ok = () => { server.off("error", fail); resolve(); };
        server.once("error", fail);
        server.once("listening", ok);
        server.listen(0, HOST);
      });
    } catch (err) {
      disposeIngressInstance(pendingInst);
      throw err;
    }
    if (gen !== INGRESS_GEN) {
      disposeIngressInstance(pendingInst);
      return null;
    }
    const port = server.address().port;
    CURRENT = { sig: conn.sig, key: keys[""], keys, routesBySlot, routesByKey, port, url: `http://${HOST}:${port}`, server, conn, limiter, activeStops };
    log(`[openai] 本机 Gemini→OpenAI 转发已就绪：127.0.0.1:${port} → ${new URL(conn.baseUrl).host}（并发上限 ${conn.maxConcurrency}）`);
    return CURRENT;
  })();
  const tracked = startPromise.finally(() => { if (STARTING === tracked) STARTING = null; });
  STARTING = tracked;
  return viewIngress(await tracked, effort, wantModel);
}
