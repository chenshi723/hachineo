// ─────────────────────────────────────────────────────────────────────
//  codex-proxy-budget.mjs —— 代理分用途体积上限、预读字节预算与 413 关联台账（L0，零内部依赖）
// ─────────────────────────────────────────────────────────────────────

export const DEFAULT_MAX_BODY_BYTES = 64 * 1024 * 1024;
export const DEFAULT_MAX_COMPACT_BODY_BYTES = 128 * 1024 * 1024;
export const DEFAULT_MAX_UPSTREAM_RESP_BYTES = 32 * 1024 * 1024;
export const DEFAULT_GLOBAL_INFLIGHT_BUDGET_BYTES = 128 * 1024 * 1024;

const PROXY_413_LEDGER = new Map(); // key (port or "last") -> { at, port, providerId, source, limitBytes, actualBytes, message }
const PROXY_REQ_BYTES_BY_PORT = new Map(); // port -> { bytes, at }
const LEDGER_TTL_MS = 30_000;
const LEDGER_MAX_ENTRIES = 64;

const PAYLOAD_413_RE = /\b413\b|payload[_\s-]*too[_\s-]*large|request\s+body\s+exceeds\s+size\s+limit|body\s+too\s+large|entity\s+too\s+large|exceeds\s+(?:the\s+)?(?:maximum|size)\s+limit/i;
const EPIPE_OR_RESET_RE = /\b(?:epipe|econnreset|broken\s+pipe|socket\s+hang\s+up|write\s+epipe|premature\s+close|connection\s+closed)\b/i;

function posIntOr(raw, fallback) {
  const n = Number(raw);
  return Number.isInteger(n) && n > 0 ? n : fallback;
}

export function resolveProxyBodyLimits(opts = {}) {
  const maxBodyBytes = posIntOr(opts.maxBodyBytes, DEFAULT_MAX_BODY_BYTES);
  const maxCompactBodyBytes = posIntOr(opts.maxCompactBodyBytes, Math.max(DEFAULT_MAX_COMPACT_BODY_BYTES, maxBodyBytes));
  const maxUpstreamRespBytes = posIntOr(opts.maxUpstreamRespBytes, DEFAULT_MAX_UPSTREAM_RESP_BYTES);
  const maxInflightBytes = posIntOr(opts.maxInflightBytes, Math.max(DEFAULT_GLOBAL_INFLIGHT_BUDGET_BYTES, maxCompactBodyBytes));
  return { maxBodyBytes, maxCompactBodyBytes, maxUpstreamRespBytes, maxInflightBytes };
}

/**
 * 全局/实例级在途字节预算器：
 * 在读入请求体与 JSON.parse 之前预留字节额度，防止多路大请求并发同时缓冲打爆堆外/堆内内存；
 * 支持按分块增量记账（chunked 无 Content-Length）并在 abort / 错误 / 完成时幂等释放。
 */
export function createByteBudget(maxBytes = DEFAULT_GLOBAL_INFLIGHT_BUDGET_BYTES) {
  const limit = posIntOr(maxBytes, DEFAULT_GLOBAL_INFLIGHT_BUDGET_BYTES);
  let usedBytes = 0;
  let peakBytes = 0;
  let closed = false;
  const waiters = [];

  const pump = () => {
    while (!closed && waiters.length > 0) {
      const next = waiters[0];
      if (next.settled) { waiters.shift(); continue; }
      const need = Math.min(next.initialBytes, limit);
      if (usedBytes + need > limit && usedBytes > 0) break;
      waiters.shift();
      next.settled = true;
      if (next.signal && next.onAbort) next.signal.removeEventListener("abort", next.onAbort);
      if (next.signal?.aborted) continue;
      next.resolve(makeLease(need));
    }
  };

  const makeLease = (initial) => {
    let held = initial;
    let released = false;
    usedBytes += held;
    if (usedBytes > peakBytes) peakBytes = usedBytes;
    return {
      addBytes(delta) {
        if (released || closed) return true;
        const d = Math.max(0, Math.floor(Number(delta) || 0));
        if (!d) return true;
        if (usedBytes + d > limit && held > 0) return false;
        held += d;
        usedBytes += d;
        if (usedBytes > peakBytes) peakBytes = usedBytes;
        return true;
      },
      get heldBytes() { return held; },
      release() {
        if (released) return;
        released = true;
        usedBytes = Math.max(0, usedBytes - held);
        held = 0;
        pump();
      },
    };
  };

  return {
    acquire(initialBytes = 0, signal = null) {
      if (closed) return Promise.reject(Object.assign(new Error("Byte budget closed"), { status: 503, code: "proxy_closed" }));
      if (signal?.aborted) return Promise.reject(new Error("aborted"));
      const reqBytes = Math.max(0, Math.floor(Number(initialBytes) || 0));
      if (reqBytes > limit) {
        return Promise.reject(Object.assign(new Error("Request exceeds in-flight byte budget."), {
          status: 413, code: "payload_too_large", limitBytes: limit, actualBytes: reqBytes, source: "local_proxy",
        }));
      }
      if (waiters.length === 0 && (usedBytes + reqBytes <= limit || usedBytes === 0)) {
        return Promise.resolve(makeLease(reqBytes));
      }
      return new Promise((resolve, reject) => {
        const w = { settled: false, initialBytes: reqBytes, signal, onAbort: null, resolve, reject };
        w.onAbort = () => {
          if (w.settled) return;
          w.settled = true;
          const idx = waiters.indexOf(w);
          if (idx >= 0) waiters.splice(idx, 1);
          reject(new Error("aborted"));
        };
        if (signal) signal.addEventListener("abort", w.onAbort, { once: true });
        waiters.push(w);
      });
    },
    close() {
      if (closed) return;
      closed = true;
      for (const w of waiters.splice(0)) {
        if (w.settled) continue;
        w.settled = true;
        if (w.signal && w.onAbort) w.signal.removeEventListener("abort", w.onAbort);
        w.reject(Object.assign(new Error("Byte budget closed"), { status: 503, code: "proxy_closed" }));
      }
    },
    stats() { return { usedBytes, peakBytes, limitBytes: limit, queued: waiters.length, closed }; },
  };
}

export function buildPayloadTooLargeBody({ source = "local_proxy", limitBytes = 0, actualBytes = 0, message = "" } = {}) {
  const lim = Math.max(0, Math.floor(Number(limitBytes) || 0));
  const act = Math.max(0, Math.floor(Number(actualBytes) || 0));
  const msg = String(message || "").trim() || (
    source === "upstream_413"
      ? "Upstream rejected request with 413 Payload Too Large."
      : `Request body exceeds size limit${lim > 0 ? ` (${lim} bytes)` : ""}.`
  );
  return {
    error: {
      type: "payload_too_large",
      code: "payload_too_large",
      source: source === "upstream_413" ? "upstream_413" : "local_proxy",
      ...(lim > 0 ? { limitBytes: lim } : {}),
      ...(act > 0 ? { actualBytes: act } : {}),
      message: msg,
    },
  };
}

export function buildHumanPayloadTooLargeMessage({ source = "local_proxy", limitBytes = 0, actualBytes = 0 } = {}) {
  const fmtMb = (n) => `${(n / (1024 * 1024)).toFixed(1)} MiB`;
  const detail = [
    source === "upstream_413" ? "中转站/上游拒绝（HTTP 413）" : "本地代理请求体超限（HTTP 413）",
    actualBytes > 0 ? `当前约 ${fmtMb(actualBytes)}` : "",
    limitBytes > 0 ? `上限 ${fmtMb(limitBytes)}` : "",
  ].filter(Boolean).join("，");
  return `当前会话包含较多图片或历史内容，已超过单次请求的容量限制。原始会话仍已保留，请压缩上下文或新建继承摘要的会话后继续。（${detail}）`;
}

function pruneLedger(now = Date.now()) {
  for (const [k, v] of PROXY_413_LEDGER) {
    if (!v || now - v.at > LEDGER_TTL_MS) PROXY_413_LEDGER.delete(k);
  }
  while (PROXY_413_LEDGER.size > LEDGER_MAX_ENTRIES) {
    PROXY_413_LEDGER.delete(PROXY_413_LEDGER.keys().next().value);
  }
}

/** 代理拒绝或上游返回 413 时登记台账，供 codex-events / codex-turn 在 Rust 侧命中 EPIPE 时精确关联 */
export function recordProxy413Rejection({ port = 0, providerId = "", source = "local_proxy", limitBytes = 0, actualBytes = 0, message = "", now = Date.now() } = {}) {
  pruneLedger(now);
  const rec = {
    at: now,
    port: Number(port) || 0,
    providerId: String(providerId || ""),
    source: source === "upstream_413" ? "upstream_413" : "local_proxy",
    limitBytes: Math.max(0, Math.floor(Number(limitBytes) || 0)),
    actualBytes: Math.max(0, Math.floor(Number(actualBytes) || 0)),
    message: String(message || ""),
  };
  if (rec.port > 0) PROXY_413_LEDGER.set(`port:${rec.port}`, rec);
  if (rec.providerId) PROXY_413_LEDGER.set(`prov:${rec.providerId}`, rec);
  PROXY_413_LEDGER.set("last", rec);
  return rec;
}

export function lookupRecentProxy413({ port = 0, providerId = "", windowMs = 15_000, now = Date.now() } = {}) {
  pruneLedger(now);
  const keys = [];
  if (Number(port) > 0) keys.push(`port:${Number(port)}`);
  if (providerId) keys.push(`prov:${String(providerId)}`);
  if (keys.length === 0) keys.push("last");
  for (const k of keys) {
    const rec = PROXY_413_LEDGER.get(k);
    if (rec && now - rec.at <= windowMs) return rec;
  }
  return null;
}

export function clearProxy413Ledger({ port = 0, providerId = "" } = {}) {
  if (!port && !providerId) {
    PROXY_413_LEDGER.clear();
    PROXY_REQ_BYTES_BY_PORT.clear();
    return;
  }
  if (Number(port) > 0) {
    PROXY_413_LEDGER.delete(`port:${Number(port)}`);
    PROXY_REQ_BYTES_BY_PORT.delete(Number(port));
  }
  if (providerId) PROXY_413_LEDGER.delete(`prov:${String(providerId)}`);
}

export function recordProxyRequestMetrics({ port = 0, bytes = 0, now = Date.now() } = {}) {
  const p = Number(port) || 0;
  const b = Math.max(0, Math.floor(Number(bytes) || 0));
  if (p <= 0 || b <= 0) return;
  PROXY_REQ_BYTES_BY_PORT.set(p, { bytes: b, at: now });
  while (PROXY_REQ_BYTES_BY_PORT.size > LEDGER_MAX_ENTRIES) {
    PROXY_REQ_BYTES_BY_PORT.delete(PROXY_REQ_BYTES_BY_PORT.keys().next().value);
  }
}

export function lookupLastProxyRequestBytes(port = 0, maxAgeMs = 120_000, now = Date.now()) {
  const p = Number(port) || 0;
  if (p <= 0) return 0;
  const rec = PROXY_REQ_BYTES_BY_PORT.get(p);
  if (!rec || now - rec.at > maxAgeMs) return 0;
  return rec.bytes;
}

export function classifyCodex413Error(payload, { proxyPort = 0, providerId = "", now = Date.now() } = {}) {
  const errObj = payload?.error && typeof payload.error === "object" ? payload.error : payload;
  const info = errObj?.codexErrorInfo ?? payload?.codexErrorInfo ?? null;
  const status = Number(
    errObj?.httpStatusCode ?? errObj?.statusCode ?? errObj?.status
    ?? info?.httpStatusCode ?? info?.statusCode ?? info?.status ?? payload?.status ?? 0,
  );
  const msg = String(errObj?.message ?? payload?.message ?? (typeof payload === "string" ? payload : "")).trim();
  const code = String(errObj?.code ?? info?.code ?? info?.type ?? "").trim();

  if (status === 413 || code === "payload_too_large" || code === "CODEX_PAYLOAD_TOO_LARGE" || PAYLOAD_413_RE.test(msg)) {
    const rec = lookupRecentProxy413({ port: proxyPort, providerId, now });
    const source = rec?.source || (status === 413 && !proxyPort ? "upstream_413" : "local_proxy");
    const limitBytes = rec?.limitBytes || Number(errObj?.limitBytes ?? payload?.limitBytes ?? 0) || 0;
    const actualBytes = rec?.actualBytes || Number(errObj?.actualBytes ?? payload?.actualBytes ?? 0) || 0;
    return {
      is413: true,
      source,
      limitBytes,
      actualBytes,
      rawMessage: msg,
      humanMessage: buildHumanPayloadTooLargeMessage({ source, limitBytes, actualBytes }),
    };
  }

  if (proxyPort > 0 && EPIPE_OR_RESET_RE.test(msg)) {
    const rec = lookupRecentProxy413({ port: proxyPort, providerId, now });
    if (rec) {
      return {
        is413: true,
        source: rec.source,
        limitBytes: rec.limitBytes,
        actualBytes: rec.actualBytes,
        rawMessage: msg,
        humanMessage: buildHumanPayloadTooLargeMessage(rec),
      };
    }
  }
  return { is413: false };
}

export function describeUpstreamError(err) {
  if (!err) return "Upstream request failed.";
  if (err.message) return err.message;
  if (Array.isArray(err.errors) && err.errors.length) {
    return err.errors.map((e) => e?.message || e?.code || String(e)).filter(Boolean).join("; ") || "Upstream request failed.";
  }
  return err.code || "Upstream request failed.";
}

export function createTtlCache(defaultTtlMs = 10 * 60 * 1000, maxSize = 256) {
  const map = new Map();
  return {
    has(key, now = Date.now()) {
      const exp = map.get(key);
      if (exp === undefined) return false;
      if (exp <= now) { map.delete(key); return false; }
      return true;
    },
    add(key, ttlMs = defaultTtlMs, now = Date.now()) {
      if (!key) return;
      const ttl = Number.isFinite(ttlMs) && ttlMs > 0 ? ttlMs : defaultTtlMs;
      if (map.size >= maxSize) {
        for (const [k, exp] of map) { if (exp <= now) map.delete(k); }
        if (map.size >= maxSize) map.clear();
      }
      map.set(key, now + ttl);
    },
    delete(key) { if (key) map.delete(key); },
    deleteByPrefix(prefix) {
      if (!prefix) return;
      for (const k of map.keys()) { if (k === prefix || k.startsWith(prefix)) map.delete(k); }
    },
    clear() { map.clear(); },
    size() { return map.size; },
  };
}

export function createBoundedLru(maxSize = 256) {
  const map = new Map();
  return {
    get(key) {
      if (!key || !map.has(key)) return undefined;
      const v = map.get(key);
      map.delete(key);
      map.set(key, v);
      return v;
    },
    set(key, val) {
      if (!key || val === undefined || val === null || val === "") return;
      if (map.has(key)) map.delete(key);
      map.set(key, val);
      while (map.size > maxSize) map.delete(map.keys().next().value);
    },
    delete(key) { if (key) map.delete(key); },
    clear() { map.clear(); },
    size() { return map.size; },
  };
}

