// ─────────────────────────────────────────────────────────────────────
//  openaicompat-transport.mjs —— OpenAI 兼容桥限流器与上游传输所有者
//
//  职责边界（R-84）：
//  · 独占并发限流 / 异步排队 / Pre-Read 闸门 / 429·503 冷却（createBridgeLimiter）；
//  · 独占上游独立 HTTP/HTTPS keep-alive 连接池、陈旧连接单次重试、解压流包装、尾字节排空与错误体读取；
//  · 排队/执行/关闭/解压清理资源均严格单次幂等释放，不依赖入口代际与热更新装配。
// ─────────────────────────────────────────────────────────────────────
import http from "node:http";
import https from "node:https";
import zlib from "node:zlib";
import { log } from "./config.mjs";
import { BadCompletion, HttpError, redactKey } from "./openaicompat-codec.mjs";

export const DEFAULT_OPENAI_MAX_CONCURRENCY = 6;
export const MIN_OPENAI_MAX_CONCURRENCY = 1;
export const MAX_OPENAI_MAX_CONCURRENCY = 16;

const DEFAULT_MAX_QUEUE = 24;
const DEFAULT_MAX_QUEUE_BYTES = 48 * 1024 * 1024;
const DEFAULT_QUEUE_TIMEOUT_MS = 90_000;
const DEFAULT_COOLDOWN_BASE_MS = 500;
const DEFAULT_COOLDOWN_MAX_JITTER_MS = 2_000;
const DEFAULT_COOLDOWN_CAP_MS = 5_000;

const MAX_ERR_BODY = 4096;
const UPSTREAM_KEEPALIVE_MS = 15_000;
const UPSTREAM_MAX_SOCKETS = Math.max(16, MAX_OPENAI_MAX_CONCURRENCY);
const UPSTREAM_MAX_FREE_SOCKETS = 6;
export const UPSTREAM_DRAIN_REUSE_MS = 50;
export const UPSTREAM_DRAIN_REUSE_MAX_BYTES = 4096;
const STALE_SOCKET_ERROR_CODES = new Set([
  "ECONNRESET",
  "EPIPE",
  "ETIMEDOUT",
  "ERR_HTTP_SOCKET_EOF",
]);

export function parseMaxConcurrency(raw) {
  let n;
  if (typeof raw === "number") {
    n = raw;
  } else if (typeof raw === "string") {
    const t = raw.trim();
    if (!/^\d+$/.test(t)) return null;
    n = Number(t);
  } else {
    return null;
  }
  if (!Number.isInteger(n) || n < MIN_OPENAI_MAX_CONCURRENCY || n > MAX_OPENAI_MAX_CONCURRENCY) {
    return null;
  }
  return n;
}
export function normalizeMaxConcurrency(raw) {
  return parseMaxConcurrency(raw) ?? DEFAULT_OPENAI_MAX_CONCURRENCY;
}
export function resolveMaxConcurrency(raw) {
  return parseMaxConcurrency(process.env.CCAPP_OPENAI_MAX_CONCURRENCY) ?? normalizeMaxConcurrency(raw);
}

// ── 上游响应流解压、受控中止、keep-alive 尾排空与错误体读取 ────────────
export function makeDecompressor(headers) {
  const raw = String(headers?.["content-encoding"] || "");
  const tokens = raw.split(",").map((s) => s.trim().toLowerCase()).filter((s) => s && s !== "identity");
  if (!tokens.length) return null;
  const decs = [];
  for (let i = tokens.length - 1; i >= 0; i--) {
    const enc = tokens[i];
    if (enc === "gzip" || enc === "x-gzip") decs.push(zlib.createGunzip());
    else if (enc === "deflate") decs.push(zlib.createInflate());
    else if (enc === "br") decs.push(zlib.createBrotliDecompress());
    else {
      for (const d of decs) if (!d.destroyed) d.destroy();
      throw new BadCompletion("Unsupported Content-Encoding.");
    }
  }
  return decs;
}

/** 包装上游响应流，确保 abort / 上游 RST / 提前退出时解压流同步销毁，cleanup 严格幂等单次释放 */
export function wrapUpstreamBody(result, signal) {
  let decs;
  try {
    decs = makeDecompressor(result.headers);
  } catch (err) {
    if (!result.destroyed) result.destroy();
    throw err;
  }
  const onAbort = () => {
    if (!result.destroyed) result.destroy();
    if (decs) for (const d of decs) if (!d.destroyed) d.destroy(new Error("aborted"));
  };
  signal?.addEventListener("abort", onAbort, { once: true });
  result.on("error", (err) => {
    if (decs) for (const d of decs) if (!d.destroyed) d.destroy(err);
  });
  let body = result;
  if (decs) {
    result.on("close", () => {
      if (!result.complete) {
        for (const d of decs) if (!d.destroyed) d.destroy(new Error("Upstream connection closed prematurely."));
      }
    });
    let prev = result;
    for (const d of decs) {
      d.on("error", (err) => {
        if (!result.destroyed) result.destroy();
        for (const other of decs) if (other !== d && !other.destroyed) other.destroy(err);
      });
      prev = prev.pipe(d);
    }
    body = decs[decs.length - 1];
  }
  if (signal?.aborted) onAbort();
  else if (decs && (result.errored || (result.destroyed && !result.complete))) {
    const err = result.errored || new Error("Upstream connection closed prematurely.");
    for (const d of decs) if (!d.destroyed) d.destroy(err);
  }
  let cleaned = false;
  const cleanup = () => {
    if (cleaned) return;
    cleaned = true;
    signal?.removeEventListener("abort", onAbort);
    if (decs) for (const d of decs) if (!d.destroyed) d.destroy();
    if (!result.readableEnded && !result.destroyed) result.destroy();
  };
  return { body, cleanup };
}

/** 正常收尾后短排空残留尾字节（如 chunked `0\r\n\r\n`），确保 keep-alive 套接字完整归还连接池而不被过早销毁 */
export function drainUpstreamForReuse(result, body, signal, timeoutMs = UPSTREAM_DRAIN_REUSE_MS) {
  if (!result || result.readableEnded || result.destroyed || signal?.aborted) return Promise.resolve();
  return new Promise((resolve) => {
    let bytes = 0;
    let finished = false;
    const finish = (destroy) => {
      if (finished) return;
      finished = true;
      clearTimeout(timer);
      signal?.removeEventListener("abort", onAbort);
      result.off("data", onData);
      result.off("end", onEnd);
      result.off("close", onEnd);
      result.off("error", onEnd);
      if (destroy && !result.destroyed) result.destroy();
      resolve();
    };
    const onAbort = () => finish(true);
    const onData = (chunk) => {
      bytes += chunk.length;
      if (bytes > UPSTREAM_DRAIN_REUSE_MAX_BYTES) finish(true);
    };
    const onEnd = () => finish(false);
    const timer = setTimeout(() => finish(true), timeoutMs);
    timer.unref?.();
    signal?.addEventListener("abort", onAbort, { once: true });
    result.on("data", onData);
    result.once("end", onEnd);
    result.once("close", onEnd);
    result.once("error", onEnd);
    if (body && body !== result && !body.destroyed) body.resume();
    result.resume();
  });
}

/** 读取一小段上游非 200 错误体并脱敏（用于日志、提示与 400 参数降级识别） */
export async function readErrorSnippet(result, apiKey, signal) {
  const chunks = [];
  let size = 0;
  let cleanup = () => { if (!result.readableEnded && !result.destroyed) result.destroy(); };
  try {
    const wrapped = wrapUpstreamBody(result, signal);
    cleanup = wrapped.cleanup;
    const iter = typeof wrapped.body.iterator === "function"
      ? wrapped.body.iterator({ destroyOnReturn: false })
      : wrapped.body;
    for await (const chunk of iter) {
      const needBytes = MAX_ERR_BODY - size;
      if (needBytes <= 0) break;
      chunks.push(chunk.length > needBytes ? chunk.subarray(0, needBytes) : chunk);
      size += Math.min(chunk.length, needBytes);
      if (size >= MAX_ERR_BODY) break;
    }
  } catch { /* 读取上游错误体失败时按空处理，不覆盖原状态码 */ }
  finally { cleanup(); }
  const raw = Buffer.concat(chunks, size).toString("utf8").trim();
  let msg = raw;
  try {
    const parsed = JSON.parse(raw);
    msg = parsed?.error?.message || parsed?.message || parsed?.msg || (typeof parsed?.error === "string" ? parsed.error : raw);
  } catch { /* 非 JSON 错误体直接取纯文本 */ }
  const detail = redactKey(String(msg || ""), apiKey).replace(/\s+/g, " ").trim();
  return { detail, snippet: detail.slice(0, 240) };
}

// ── 独立隔离的上游 HTTP/HTTPS keep-alive 连接池与传输所有者 ────────────
function makeUpstreamAgent(AgentCtor) {
  const agent = new AgentCtor({
    keepAlive: true,
    keepAliveMsecs: UPSTREAM_KEEPALIVE_MS,
    maxSockets: UPSTREAM_MAX_SOCKETS,
    maxFreeSockets: UPSTREAM_MAX_FREE_SOCKETS,
    scheduling: "lifo",
  });
  agent.on("free", (socket) => {
    try { socket.unref?.(); } catch { /* 忽略已关闭套接字的 unref 异常 */ }
  });
  return agent;
}

export function isStaleSocketError(err) {
  if (!err) return false;
  if (typeof err.code === "string" && STALE_SOCKET_ERROR_CODES.has(err.code)) return true;
  const msg = typeof err.message === "string" ? err.message.toLowerCase() : "";
  return msg === "socket hang up" || msg.includes("socket hang up");
}

/**
 * 上游连接池与单次陈旧连接重试所有者。
 * 只连用户填的地址：忽略代理环境变量、不跟随重定向、绝不复用 globalAgent；
 * destroyAgents() 递增连接池代际并幂等销毁旧池，旧代陈旧连接失败时不再重试。
 */
export function createUpstreamTransport({ httpMod = http, httpsMod = https, writeLog = log } = {}) {
  let agents = null;
  let agentGen = 0;

  function getAgent(protocol) {
    if (!agents) {
      agents = {
        http: makeUpstreamAgent(httpMod.Agent),
        https: makeUpstreamAgent(httpsMod.Agent),
      };
    }
    return protocol === "https:" ? agents.https : agents.http;
  }

  function destroyAgents() {
    agentGen++;
    const cur = agents;
    agents = null;
    if (!cur) return false;
    try { cur.http.destroy(); } catch { /* 忽略清理异常 */ }
    try { cur.https.destroy(); } catch { /* 忽略清理异常 */ }
    return true;
  }

  function callOnce(url, apiKey, data, signal, usePool) {
    if (signal?.aborted) {
      const err = new Error("aborted");
      err.code = "ABORT_ERR";
      return Promise.reject({ err, reusedSocket: false });
    }
    const client = url.protocol === "https:" ? httpsMod : httpMod;
    const agent = usePool ? getAgent(url.protocol) : false;
    return new Promise((resolve, reject) => {
      let settled = false;
      const req = client.request({
        hostname: url.hostname.replace(/^\[|\]$/g, ""),
        port: url.port || (url.protocol === "https:" ? 443 : 80),
        path: url.pathname + url.search,
        method: "POST",
        agent,
        signal,
        headers: {
          authorization: `Bearer ${apiKey}`,
          "content-type": "application/json",
          "content-length": data.length,
          accept: "application/json, text/event-stream",
          "accept-encoding": "identity",
        },
      }, (res) => {
        settled = true;
        res.on("error", () => { /* 防止响应头到达至 wrapUpstreamBody 挂载间隙产生未捕获 error */ });
        resolve(res);
      });
      req.on("error", (err) => {
        if (!settled) {
          settled = true;
          reject({ err, reusedSocket: req.reusedSocket === true });
        }
        // 响应头到达后的网络错误由响应流接管，避免未捕获 error 事件
      });
      req.end(data);
    });
  }

  async function callUpstream(targetUrl, apiKey, bodyOrBuf, signal) {
    const url = targetUrl instanceof URL ? targetUrl : new URL(String(targetUrl));
    const data = Buffer.isBuffer(bodyOrBuf) ? bodyOrBuf : Buffer.from(JSON.stringify(bodyOrBuf), "utf8");
    const poolGen = agentGen;
    try {
      return await callOnce(url, apiKey, data, signal, true);
    } catch (failure) {
      const err = failure && Object.hasOwn(failure, "err") ? failure.err : failure;
      const reusedSocket = Boolean(failure && failure.reusedSocket === true);
      // 仅当复用了池中空闲连接、响应头尚未到达、未中止、连接池未被主动销毁且属于半关闭/陈旧连接传输错误时，用全新连接重试一次
      if (reusedSocket && poolGen === agentGen && !signal?.aborted && isStaleSocketError(err)) {
        const reason = redactKey(err?.code || err?.message || "socket closed", apiKey);
        writeLog(`[openai] 复用的上游 keep-alive 连接已失效（${reason}），使用新连接重试一次`);
        try {
          return await callOnce(url, apiKey, data, signal, false);
        } catch (retryFailure) {
          throw (retryFailure && Object.hasOwn(retryFailure, "err") ? retryFailure.err : retryFailure);
        }
      }
      throw err;
    }
  }

  function stats() {
    return { gen: agentGen, hasAgents: agents !== null };
  }

  return { getAgent, destroyAgents, callUpstream, stats };
}

const DEFAULT_TRANSPORT = createUpstreamTransport();
export function destroyUpstreamAgents() { return DEFAULT_TRANSPORT.destroyAgents(); }
export function callUpstream(targetUrl, apiKey, bodyOrBuf, signal) {
  return DEFAULT_TRANSPORT.callUpstream(targetUrl, apiKey, bodyOrBuf, signal);
}

// ── Per-Ingress 异步排队调度器（Pre-Read 闸门 + 主会话优先防饥饿 + 429/503 冷却 + 原地热更新）──
export function createBridgeLimiter(opts = {}) {
  let maxActive = normalizeMaxConcurrency(opts.maxActive);
  const maxQueue = Number.isInteger(opts.maxQueue) && opts.maxQueue >= 0 ? opts.maxQueue : DEFAULT_MAX_QUEUE;
  const maxQueueBytes = Number.isFinite(opts.maxQueueBytes) && opts.maxQueueBytes > 0 ? opts.maxQueueBytes : DEFAULT_MAX_QUEUE_BYTES;
  const queueTimeoutMs = Number.isFinite(opts.queueTimeoutMs) && opts.queueTimeoutMs > 0 ? opts.queueTimeoutMs : DEFAULT_QUEUE_TIMEOUT_MS;
  const cooldownBaseMs = Number.isFinite(opts.cooldownBaseMs) && opts.cooldownBaseMs >= 0 ? opts.cooldownBaseMs : DEFAULT_COOLDOWN_BASE_MS;
  const cooldownMaxJitterMs = Number.isFinite(opts.cooldownMaxJitterMs) && opts.cooldownMaxJitterMs >= cooldownBaseMs
    ? opts.cooldownMaxJitterMs
    : Math.max(cooldownBaseMs, DEFAULT_COOLDOWN_MAX_JITTER_MS);
  const cooldownCapMs = Number.isFinite(opts.cooldownCapMs) && opts.cooldownCapMs >= cooldownBaseMs
    ? opts.cooldownCapMs
    : Math.max(cooldownMaxJitterMs, DEFAULT_COOLDOWN_CAP_MS);
  const now = typeof opts.now === "function" ? opts.now : () => Date.now();
  const rand = typeof opts.rand === "function" ? opts.rand : () => Math.random();

  let active = 0;
  let reading = 0;
  let readingQueuedCount = 0;
  let readingQueuedBytes = 0;
  let queuedBytes = 0;
  let highStreak = 0;
  let consecutiveThrottles = 0;
  let cooldownUntil = 0;
  let cooldownTimer = null;
  let closed = false;

  const highQueue = [];   // priority === 0（主会话交互 / 标题生成）
  const normalQueue = []; // priority === 1（子代理 / workflow / swarm）

  const totalQueued = () => highQueue.length + normalQueue.length;
  const maxReaders = () => maxActive + 4;

  function makeRelease() {
    let done = false;
    return () => {
      if (done) return;
      done = true;
      if (active > 0) active--;
      pump();
    };
  }

  function armCooldownTimer() {
    if (closed || cooldownTimer) return;
    const rem = cooldownUntil - now();
    if (rem <= 0) return;
    cooldownTimer = setTimeout(() => {
      cooldownTimer = null;
      pump();
    }, rem);
    cooldownTimer.unref?.();
  }

  function removeWaiter(w) {
    if (w.settled) return false;
    w.settled = true;
    const q = w.priority === 0 ? highQueue : normalQueue;
    const idx = q.indexOf(w);
    if (idx >= 0) q.splice(idx, 1);
    queuedBytes = Math.max(0, queuedBytes - w.bytes);
    if (w.timer) { clearTimeout(w.timer); w.timer = null; }
    if (w.signal && w.onAbort) w.signal.removeEventListener("abort", w.onAbort);
    return true;
  }

  function pickNextWaiter() {
    if (highQueue.length && normalQueue.length) {
      if (highStreak >= 2) {
        highStreak = 0;
        return normalQueue.shift();
      }
      highStreak++;
      return highQueue.shift();
    }
    if (highQueue.length) {
      highStreak = Math.min(highStreak + 1, 2);
      return highQueue.shift();
    }
    if (normalQueue.length) {
      highStreak = 0;
      return normalQueue.shift();
    }
    return null;
  }

  function pump() {
    if (closed) return;
    if (now() < cooldownUntil) {
      if (totalQueued() > 0) armCooldownTimer();
      return;
    }
    while (active < maxActive && totalQueued() > 0) {
      const w = pickNextWaiter();
      if (!w || w.settled) continue;
      w.settled = true;
      queuedBytes = Math.max(0, queuedBytes - w.bytes);
      if (w.timer) { clearTimeout(w.timer); w.timer = null; }
      if (w.signal && w.onAbort) w.signal.removeEventListener("abort", w.onAbort);
      if (w.signal?.aborted) continue;
      active++;
      w.resolve(makeRelease());
    }
  }

  function enterRead(estBytes = 0) {
    if (closed) throw new HttpError(503, "Local bridge closed.");
    const bytes = Number.isFinite(estBytes) && estBytes > 0 ? estBytes : 0;
    if (reading >= maxReaders()) {
      throw new HttpError(429, "Too many concurrent incoming requests to the local bridge.");
    }
    const willNeedQueue = (active + reading) >= maxActive || totalQueued() > 0 || now() < cooldownUntil;
    if (willNeedQueue) {
      if (totalQueued() + readingQueuedCount >= maxQueue) {
        throw new HttpError(429, "Local bridge queue is full.");
      }
      if (queuedBytes + readingQueuedBytes >= maxQueueBytes || queuedBytes + readingQueuedBytes + bytes > maxQueueBytes) {
        throw new HttpError(429, "Local bridge queue memory budget exceeded.");
      }
    }
    reading++;
    if (willNeedQueue) {
      readingQueuedCount++;
      readingQueuedBytes += bytes;
    }
    let left = false;
    return () => {
      if (left) return;
      left = true;
      if (reading > 0) reading--;
      if (willNeedQueue) {
        if (readingQueuedCount > 0) readingQueuedCount--;
        readingQueuedBytes = Math.max(0, readingQueuedBytes - bytes);
      }
    };
  }

  function acquire({ bytes = 0, priority = 0, signal = null } = {}) {
    if (closed) return Promise.reject(new HttpError(503, "Local bridge closed."));
    if (signal?.aborted) return Promise.reject(new Error("aborted"));
    const byteCost = Number.isFinite(bytes) && bytes > 0 ? bytes : 0;
    const prio = priority === 0 ? 0 : 1;
    if (active < maxActive && totalQueued() === 0 && now() >= cooldownUntil) {
      active++;
      return Promise.resolve(makeRelease());
    }
    if (totalQueued() >= maxQueue) {
      return Promise.reject(new HttpError(429, "Local bridge queue is full."));
    }
    if (queuedBytes + byteCost > maxQueueBytes) {
      return Promise.reject(new HttpError(429, "Local bridge queue memory budget exceeded."));
    }
    return new Promise((resolve, reject) => {
      const waiter = {
        bytes: byteCost,
        priority: prio,
        signal,
        settled: false,
        timer: null,
        onAbort: null,
        resolve,
        reject,
      };
      waiter.onAbort = () => {
        if (removeWaiter(waiter)) reject(new Error("aborted"));
      };
      if (signal) signal.addEventListener("abort", waiter.onAbort, { once: true });
      waiter.timer = setTimeout(() => {
        if (removeWaiter(waiter)) reject(new HttpError(504, "Local bridge queue wait timed out."));
      }, queueTimeoutMs);
      waiter.timer.unref?.();
      queuedBytes += byteCost;
      (prio === 0 ? highQueue : normalQueue).push(waiter);
      if (now() < cooldownUntil) armCooldownTimer();
      else pump();
    });
  }

  function noteUpstreamThrottle() {
    if (closed) return 0;
    consecutiveThrottles++;
    const jitterSpan = Math.max(0, cooldownMaxJitterMs - cooldownBaseMs);
    const expBase = cooldownBaseMs * (2 ** Math.min(consecutiveThrottles - 1, 4));
    const r = Math.max(0, Math.min(1, rand()));
    const jitter = Math.min(jitterSpan, Math.floor(r * (jitterSpan + 1)));
    const delay = Math.min(cooldownCapMs, expBase + jitter);
    cooldownUntil = Math.max(cooldownUntil, now() + delay);
    if (totalQueued() > 0) armCooldownTimer();
    return delay;
  }

  function noteUpstreamSuccess() {
    consecutiveThrottles = 0;
    cooldownUntil = 0;
    if (cooldownTimer) { clearTimeout(cooldownTimer); cooldownTimer = null; }
    pump();
  }

  function setMaxActive(n) {
    const next = normalizeMaxConcurrency(n);
    maxActive = next;
    pump();
    return maxActive;
  }

  function close() {
    if (closed) return;
    closed = true;
    if (cooldownTimer) { clearTimeout(cooldownTimer); cooldownTimer = null; }
    const all = [...highQueue, ...normalQueue];
    highQueue.length = 0;
    normalQueue.length = 0;
    queuedBytes = 0;
    for (const w of all) {
      if (w.settled) continue;
      w.settled = true;
      if (w.timer) { clearTimeout(w.timer); w.timer = null; }
      if (w.signal && w.onAbort) w.signal.removeEventListener("abort", w.onAbort);
      w.reject(new HttpError(503, "Local bridge closed."));
    }
  }

  function stats() {
    return {
      active,
      reading,
      queued: totalQueued(),
      highQueued: highQueue.length,
      normalQueued: normalQueue.length,
      queuedBytes,
      maxActive,
      maxQueue,
      maxQueueBytes,
      queueTimeoutMs,
      consecutiveThrottles,
      cooldownUntil,
      closed,
    };
  }

  return { enterRead, acquire, noteUpstreamThrottle, noteUpstreamSuccess, setMaxActive, close, stats };
}
