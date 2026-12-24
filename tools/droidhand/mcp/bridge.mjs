/**
 * DroidHand loopback HTTP/1.1 bridge transport for MCP (Node.js ESM, zero deps).
 *
 * Enforces the unified DroidHand retry budget:
 *   - Read-only requests (GET, plus POST /screen/wait) retry at most once on
 *     pre-header disconnects (total wire attempts <= 2), never on timeout or half-stream.
 *   - Port discovery runs ONLY on clearly-unsent ECONNREFUSED and disables inner retries
 *     so retry budgets never multiply.
 *   - Writes with unknown outcome (post-connect disconnect, timeout, or half-stream)
 *     never retry and return a structured write_outcome_unknown payload.
 */

import http from "node:http";
import { OWNED_BRIDGE_CLIENT_FEATURES, OWNED_BRIDGE_FEATURES, negotiateBridgeHandshake, routeCapability } from "./privacy.mjs";

export const DEFAULT_HOST = "127.0.0.1";
export const DEFAULT_PORT = 18765;
export const DISCOVERY_PORT_START = 18765;
export const DISCOVERY_PORT_END = 18774;
export const DEFAULT_TIMEOUT_MS = 30000;
export const HEALTH_SCAN_TIMEOUT_MS = 450;

export const READ_ONLY_BRIDGE_POST_PATHS = new Set(["/screen/wait"]);

export function isReadOnlyBridgeRequest(method, reqPath) {
  const m = String(method || "GET").trim().toUpperCase();
  if (m === "GET") {
    return true;
  }
  if (m === "POST") {
    const rawPath = typeof reqPath === "string" ? reqPath : "";
    const basePath = rawPath.split("?", 1)[0];
    return READ_ONLY_BRIDGE_POST_PATHS.has(basePath);
  }
  return false;
}

export function parseLoopbackUrl(rawUrl) {
  if (typeof rawUrl !== "string" || !rawUrl.trim()) {
    throw new Error("Empty DroidHand URL");
  }
  let parsed;
  try {
    parsed = new URL(rawUrl.trim());
  } catch {
    throw new Error(`Invalid DroidHand URL: ${rawUrl}`);
  }
  if (parsed.protocol !== "http:") {
    throw new Error("DroidHand URL must use http://127.0.0.1:<port>");
  }
  if (parsed.hostname !== DEFAULT_HOST) {
    throw new Error("DroidHand URL must target loopback 127.0.0.1 only");
  }
  if (parsed.username || parsed.password) {
    throw new Error("DroidHand URL must not contain credentials");
  }
  if ((parsed.pathname && parsed.pathname !== "/") || parsed.search || parsed.hash) {
    throw new Error("DroidHand URL must not contain path, query, or fragment");
  }
  const port = Number(parsed.port);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error("DroidHand URL must specify a valid port (1..65535)");
  }
  if (parsed.host !== `${DEFAULT_HOST}:${port}`) {
    throw new Error("DroidHand URL must be http://127.0.0.1:<port>");
  }
  return {
    baseUrl: `http://${DEFAULT_HOST}:${port}`,
    host: DEFAULT_HOST,
    port,
  };
}

function defaultDiscoveryPorts() {
  const ports = [];
  for (let p = DISCOVERY_PORT_START; p <= DISCOVERY_PORT_END; p++) {
    ports.push(p);
  }
  return ports;
}

function isPreHeaderDisconnect(err) {
  if (!err || err.responseStarted) {
    return false;
  }
  if (err.code === "ETIMEDOUT" || err.code === "ECONNREFUSED" || err.code === "INCOMPLETE_RESPONSE") {
    return false;
  }
  return (
    err.code === "ECONNRESET"
    || err.code === "EPIPE"
    || err.code === "ECONNABORTED"
    || err.message === "socket hang up"
  );
}

function isClearlyUnsent(err) {
  return Boolean(
    err
    && err.code === "ECONNREFUSED"
    && !err.connected
    && !err.reusedSocket
    && !err.responseStarted,
  );
}

export class BridgeClient {
  constructor(options = {}) {
    this.loadConfig = typeof options.loadConfig === "function" ? options.loadConfig : () => ({});
    this.defaultTimeoutMs = options.defaultTimeoutMs ?? DEFAULT_TIMEOUT_MS;
    this.healthScanTimeoutMs = options.healthScanTimeoutMs ?? HEALTH_SCAN_TIMEOUT_MS;
    this.discoveryPorts = Array.isArray(options.discoveryPorts)
      ? options.discoveryPorts
      : defaultDiscoveryPorts();
    this.agent = options.agent || new http.Agent({
      keepAlive: true,
      maxSockets: 4,
      keepAliveMsecs: 2000,
    });

    this.config = this.loadConfig() || {};
    const explicitInput = options.url || process.env.DROIDHAND_URL || this.config.url;
    this.explicitUrl = Boolean(explicitInput);
    const initialUrl = explicitInput || `http://${DEFAULT_HOST}:${DEFAULT_PORT}`;
    this.endpoint = parseLoopbackUrl(initialUrl);
    this.token = String(options.token ?? process.env.DROIDHAND_TOKEN ?? this.config.token ?? "");
    this.discovered = false;
    this.handshakeState = null;
    this._connectionId = `mcp-${process.pid}-${Math.random().toString(16).slice(2, 10)}`;
    this._reqSeq = 0;
  }

  close() {
    this.revokeLocalSession("closed");
    this.agent.destroy();
  }

  nextRequestId() {
    const cid = this.handshakeState?.connectionId || this._connectionId;
    return `${cid}-${++this._reqSeq}`;
  }

  revokeLocalSession(reason = "revoked") {
    if (this.handshakeState) {
      this.handshakeState = { ...this.handshakeState, active: false, revokedReason: String(reason || "revoked") };
    }
  }

  bindHandshake(res) {
    if (!res || res.ok !== true || (res.protocolVersion === undefined && res.protocol === undefined)) {
      return null;
    }
    const neg = negotiateBridgeHandshake(res, OWNED_BRIDGE_CLIENT_FEATURES);
    if (!neg.ok) {
      this.handshakeState = { active: false, failed: true, error: neg.error || "unsupported_protocol", features: {} };
      return null;
    }
    const connId = typeof res.connection_id === "string" && res.connection_id.trim()
      ? res.connection_id.trim() : this._connectionId;
    const epoch = Number(res.revocation_epoch ?? res.confirm_policy?.revocation_epoch ?? 0) || 0;
    this.handshakeState = {
      active: true,
      failed: false,
      connectionId: connId,
      epoch,
      protocolVersion: neg.protocolVersion,
      buildId: neg.buildId,
      features: neg.features,
    };
    return this.handshakeState;
  }

  async handshake(clientHello = null) {
    const hello = clientHello && typeof clientHello === "object"
      ? clientHello
      : {
          protocolVersion: 3,
          buildId: "droidhand-mcp-v3",
          connection_id: this._connectionId,
          features: OWNED_BRIDGE_CLIENT_FEATURES,
        };
    const res = await this.json("/handshake", "POST", hello);
    if (res && res.ok === true && (res.protocolVersion !== undefined || res.protocol !== undefined)) {
      const bound = this.bindHandshake(res);
      if (!bound) {
        return { ok: false, status: "unsupported", executed: false, error: this.handshakeState?.error || "unsupported_protocol" };
      }
      return { ...res, features: bound.features, connection_id: bound.connectionId, revocation_epoch: bound.epoch };
    }
    if (res && res.ok === false && res.error && res.error !== "not_found"
      && res.http !== 404 && res.http !== 405 && res.http !== 501) {
      this.handshakeState = { active: false, failed: true, error: res.error, features: {} };
    }
    return res;
  }

  _prepareAuthRequest(reqPath, method, payload) {
    const clean = String(reqPath || "").split("?", 1)[0];
    if (clean === "/health" || clean === "/handshake" || clean === "/kill_switch") {
      return { blocked: null, reqPath, payload };
    }
    const st = this.handshakeState;
    if (!st) return { blocked: null, reqPath, payload };
    if (!st.active) {
      return {
        blocked: { ok: false, status: st.failed ? "unsupported" : "cancelled", executed: false, error: st.error || st.revokedReason || "session_revoked" },
        reqPath,
        payload,
      };
    }
    const cap = routeCapability(clean);
    if (cap && (!Object.prototype.hasOwnProperty.call(OWNED_BRIDGE_FEATURES, cap) || st.features[cap] !== true)) {
      return {
        blocked: { ok: false, status: "unsupported", executed: false, error: "capability_disabled", capability: cap },
        reqPath,
        payload,
      };
    }
    const reqId = this.nextRequestId();
    const m = String(method || "GET").trim().toUpperCase();
    if (m === "POST") {
      const nextPayload = payload && typeof payload === "object" && !Array.isArray(payload) ? { ...payload } : {};
      if (!nextPayload.connection_id) nextPayload.connection_id = st.connectionId;
      if (!nextPayload.request_id) nextPayload.request_id = reqId;
      if (st.epoch > 0 && !nextPayload.revocation_epoch) nextPayload.revocation_epoch = st.epoch;
      return { blocked: null, reqPath, payload: nextPayload };
    }
    const sep = reqPath.includes("?") ? "&" : "?";
    const sp = new URLSearchParams({ connection_id: st.connectionId, request_id: reqId });
    if (st.epoch > 0) sp.set("revocation_epoch", String(st.epoch));
    return { blocked: null, reqPath: `${reqPath}${sep}${sp.toString()}`, payload };
  }

  refreshCredentialsIfNeeded() {
    if (!this.token || !this.explicitUrl) {
      const latest = this.loadConfig() || {};
      if (!this.token) {
        this.token = String(process.env.DROIDHAND_TOKEN || latest.token || "");
      }
      if (!this.explicitUrl && latest.url) {
        this.endpoint = parseLoopbackUrl(latest.url);
        this.explicitUrl = true;
      }
    }
  }

  async rawRequest(
    endpoint,
    reqPath,
    {
      method = "GET",
      payload = undefined,
      timeoutMs = this.defaultTimeoutMs,
      headers = {},
      allowRetry = true,
    } = {},
  ) {
    const bodyBuf = payload !== undefined
      ? Buffer.from(JSON.stringify(payload), "utf8")
      : null;

    const reqHeaders = {
      Host: `${endpoint.host}:${endpoint.port}`,
      Connection: "keep-alive",
      ...headers,
    };
    if (this.token) {
      reqHeaders["X-DroidHand-Token"] = this.token;
    }
    if (bodyBuf !== null) {
      reqHeaders["Content-Type"] = "application/json; charset=utf-8";
      reqHeaders["Content-Length"] = String(bodyBuf.length);
    }

    const doOnce = () => new Promise((resolve, reject) => {
      let settled = false;
      let reusedSocket = false;
      let connected = false;
      let responseStarted = false;
      let responseEnded = false;

      const finishResolve = (val) => {
        if (settled) return;
        settled = true;
        resolve(val);
      };
      const finishReject = (err) => {
        if (settled) return;
        settled = true;
        reject(err);
      };
      const makeIncompleteError = (causeErr = null) => {
        const msg = causeErr ? String(causeErr.message || causeErr) : "incomplete_response";
        return Object.assign(new Error(msg), {
          code: "INCOMPLETE_RESPONSE",
          responseStarted: true,
          reusedSocket,
          connected,
        });
      };

      const req = http.request({
        agent: this.agent,
        hostname: endpoint.host,
        port: endpoint.port,
        path: reqPath,
        method,
        headers: reqHeaders,
      }, (res) => {
        responseStarted = true;
        const chunks = [];
        res.on("data", (chunk) => chunks.push(chunk));
        res.on("aborted", () => finishReject(makeIncompleteError()));
        res.on("error", (err) => {
          if (err && err.code === "ETIMEDOUT") {
            finishReject(Object.assign(err, { responseStarted: true, reusedSocket, connected }));
          } else {
            finishReject(makeIncompleteError(err));
          }
        });
        res.on("end", () => {
          responseEnded = true;
          if (!res.complete) {
            finishReject(makeIncompleteError());
            return;
          }
          finishResolve({
            status: res.statusCode || 0,
            headers: res.headers,
            body: Buffer.concat(chunks),
          });
        });
        res.on("close", () => {
          if (!settled && (!responseEnded || !res.complete)) {
            finishReject(makeIncompleteError());
          }
        });
      });

      req.on("socket", (socket) => {
        reusedSocket = Boolean(req.reusedSocket);
        if (reusedSocket || !socket.connecting) {
          connected = true;
        } else {
          socket.once("connect", () => {
            connected = true;
          });
        }
      });

      req.setTimeout(timeoutMs, () => {
        req.destroy(Object.assign(new Error("request_timeout"), {
          code: "ETIMEDOUT",
          responseStarted,
          reusedSocket,
          connected,
        }));
      });

      req.on("error", (err) => {
        const enriched = err instanceof Error ? err : new Error(String(err));
        if (enriched.responseStarted === undefined) enriched.responseStarted = responseStarted;
        if (enriched.reusedSocket === undefined) enriched.reusedSocket = reusedSocket;
        if (enriched.connected === undefined) enriched.connected = connected;
        if (responseStarted && enriched.code !== "ETIMEDOUT") {
          enriched.code = "INCOMPLETE_RESPONSE";
        }
        finishReject(enriched);
      });

      if (bodyBuf !== null) {
        req.write(bodyBuf);
      }
      req.end();
    });

    const readOnly = isReadOnlyBridgeRequest(method, reqPath);
    try {
      return await doOnce();
    } catch (err) {
      if (allowRetry && readOnly && isPreHeaderDisconnect(err)) {
        return await doOnce();
      }
      throw err;
    }
  }

  async discoverPort() {
    for (const port of this.discoveryPorts) {
      const candidate = { baseUrl: `http://${DEFAULT_HOST}:${port}`, host: DEFAULT_HOST, port };
      try {
        const res = await this.rawRequest(candidate, "/health", {
          method: "GET",
          timeoutMs: this.healthScanTimeoutMs,
          allowRetry: false,
        });
        if (res.status === 200) {
          const parsed = JSON.parse(res.body.toString("utf8"));
          if (parsed && parsed.ok && parsed.service === "droidhand") {
            this.endpoint = candidate;
            this.discovered = true;
            return candidate;
          }
        }
      } catch {
        // Continue scanning next port.
      }
    }
    return null;
  }

  async request(reqPath, options = {}) {
    this.refreshCredentialsIfNeeded();
    try {
      return await this.rawRequest(this.endpoint, reqPath, options);
    } catch (err) {
      if (!this.explicitUrl && isClearlyUnsent(err)) {
        const found = await this.discoverPort();
        if (found) {
          return await this.rawRequest(this.endpoint, reqPath, { ...options, allowRetry: false });
        }
      }
      throw err;
    }
  }

  formatTransportError(method, reqPath, err) {
    const readOnly = isReadOnlyBridgeRequest(method, reqPath);
    const code = err && err.code ? err.code : "";
    const detail = err ? String(err.message || err) : "unknown_error";
    const unsent = isClearlyUnsent(err);

    if (!readOnly && !unsent) {
      let cause = "bridge_unreachable";
      if (code === "ETIMEDOUT") {
        cause = "request_timeout";
      } else if (code === "INCOMPLETE_RESPONSE" || err?.responseStarted) {
        cause = "incomplete_response";
      }
      return {
        ok: false,
        error: "write_outcome_unknown",
        outcome: "unknown",
        recheck_required: true,
        retried: false,
        cause,
        detail,
        url: this.endpoint.baseUrl,
        hint: "Write request may have been executed before connection closed; re-observe before retrying.",
      };
    }

    if (code === "ETIMEDOUT") {
      return {
        ok: false,
        error: "request_timeout",
        retried: false,
        detail,
        url: this.endpoint.baseUrl,
        hint: "Ensure DroidHand App is open with Local HTTP Bridge enabled, or check DROIDHAND_URL/DROIDHAND_TOKEN.",
      };
    }

    if (code === "INCOMPLETE_RESPONSE" || err?.responseStarted) {
      return {
        ok: false,
        error: "incomplete_response",
        retried: false,
        detail,
        url: this.endpoint.baseUrl,
        hint: "Bridge closed the connection mid-response; re-read state.",
      };
    }

    return {
      ok: false,
      error: "bridge_unreachable",
      detail,
      url: this.endpoint.baseUrl,
      hint: "Ensure DroidHand App is open with Local HTTP Bridge enabled, or check DROIDHAND_URL/DROIDHAND_TOKEN.",
    };
  }

  async json(reqPath, method = "GET", payload = undefined, timeoutMs = this.defaultTimeoutMs) {
    const prep = this._prepareAuthRequest(reqPath, method, payload);
    if (prep.blocked) return prep.blocked;
    let res;
    try {
      res = await this.request(prep.reqPath, { method, payload: prep.payload, timeoutMs });
    } catch (err) {
      return this.formatTransportError(method, prep.reqPath, err);
    }

    if (res.status === 304) {
      return { ok: true, not_modified: true, http: 304 };
    }
    const text = res.body.toString("utf8");
    try {
      const parsed = JSON.parse(text);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        if (res.status >= 400 && parsed.ok === undefined) {
          parsed.ok = false;
        }
        if (res.status >= 400) {
          parsed.http = res.status;
        }
        if (parsed.error === "session_revoked" || parsed.error === "revoked_or_mismatched_epoch" || parsed.error === "kill_switch_active") {
          this.revokeLocalSession(parsed.error);
        }
        return parsed;
      }
    } catch {
      // Non-JSON response below.
    }
    return {
      ok: res.status >= 200 && res.status < 300,
      http: res.status,
      error: res.status === 401 ? "unauthorized" : (res.status >= 400 ? `http_${res.status}` : "non_json_response"),
      detail: text.slice(0, 300),
    };
  }

  async binaryOrJson(reqPath, timeoutMs = this.defaultTimeoutMs) {
    const prep = this._prepareAuthRequest(reqPath, "GET", undefined);
    if (prep.blocked) return { kind: "json", data: prep.blocked };
    let res;
    try {
      res = await this.request(prep.reqPath, { method: "GET", timeoutMs });
    } catch (err) {
      return {
        kind: "json",
        data: this.formatTransportError("GET", prep.reqPath, err),
      };
    }

    const ctype = String(res.headers["content-type"] || "").toLowerCase();
    if (res.status === 200 && ctype.startsWith("image/")) {
      const mimeType = ctype.split(";")[0].trim() || "image/jpeg";
      return {
        kind: "image",
        mimeType,
        base64: res.body.toString("base64"),
        width: Number(res.headers["x-droidhand-width"]) || undefined,
        height: Number(res.headers["x-droidhand-height"]) || undefined,
        screenWidth: Number(res.headers["x-droidhand-screen-width"]) || undefined,
        screenHeight: Number(res.headers["x-droidhand-screen-height"]) || undefined,
        dhash: res.headers["x-droidhand-dhash"] ? String(res.headers["x-droidhand-dhash"]) : undefined,
        frameSeq: res.headers["x-frame-seq"] !== undefined ? Number(res.headers["x-frame-seq"]) : undefined,
        etag: res.headers["etag"] ? String(res.headers["etag"]) : undefined,
      };
    }

    const text = res.body.toString("utf8");
    try {
      const parsed = JSON.parse(text);
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
        if (res.status >= 400 && parsed.ok === undefined) {
          parsed.ok = false;
        }
        if (res.status >= 400) {
          parsed.http = res.status;
        }
        if (parsed.ok && typeof parsed.base64 === "string" && parsed.base64.length > 0) {
          return {
            kind: "image",
            mimeType: parsed.mime || "image/jpeg",
            base64: parsed.base64,
            width: parsed.width,
            height: parsed.height,
            dhash: parsed.dhash,
          };
        }
        return { kind: "json", data: parsed };
      }
    } catch {
      // Fall through to non-JSON error.
    }

    return {
      kind: "json",
      data: {
        ok: false,
        http: res.status,
        error: res.status === 401 ? "unauthorized" : `http_${res.status}`,
        detail: text.slice(0, 300),
      },
    };
  }
}
