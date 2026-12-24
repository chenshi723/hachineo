// ── 双端网关直连联动（Peer Bridge）L3 管理与受控出站代理模块 ──
// 6 条宿主独占管理接口（严禁一次性票据调用）：
//   GET  /api/peer-admin/status
//   POST /api/peer-admin/init
//   POST /api/peer-admin/rotate
//   POST /api/peer-admin/disable
//   POST /api/peer-admin/pair
//   POST /api/peer-admin/unpair
// 3 条受控出站代理接口（允许宿主凭据，或 AI 轮次内一次性 X-CC-Peer-Ticket）：
//   POST /api/peer-admin/call
//   GET  /api/peer-admin/task
//   POST /api/peer-admin/abort
// 约束：出站只直连固定 127.0.0.1:9893/9894，禁代理/禁重定向，先 /api/peer/proof 再 HMAC 请求与应答验签。
import http from "node:http";
import net from "node:net";
import crypto from "node:crypto";
import { CFG, log, noCred } from "./config.mjs";
import { NEXT, readBodyBuf, sendJson } from "./http.mjs";
import { PEER_LIMITS, resolveTargetPeerEndpoint } from "./peer-bridge-policy.mjs";
import {
  disablePeerInbound,
  getOutboundPeer,
  getPeerConfigState,
  getPeerPublicStatus,
  initPeerInbound,
  isOutboundLeaseActive,
  removeOutboundPeer,
  rotatePeerInbound,
  signPeerRequest,
  upsertOutboundPeer,
  verifyPeerProof,
  verifyPeerResponse,
} from "./peer-auth.mjs";
import { revokeAllPeerConversations, revokePeerConversationsBelowEpoch } from "./peer-sessions.mjs";
import { syncPeerBridgeSkillIfConfigured } from "./runtime-assets.mjs";
import { abortAllPeerTasks } from "./peer-bridge.mjs";
import { END_HOOKS } from "./queue.mjs";

const ALLOWED_CALL_FIELDS = new Set(["target", "mode", "prompt", "conversationId", "projectId", "sync", "idempotencyKey"]);
const ALLOWED_INIT_FIELDS = new Set(["reset"]);
const ALLOWED_PAIR_FIELDS = new Set(["alias", "secret"]);
const ALLOWED_UNPAIR_FIELDS = new Set(["alias"]);
const ALLOWED_DISABLE_FIELDS = new Set(["clearPeers"]);
const ALLOWED_ABORT_FIELDS = new Set(["target", "id"]);
const TERMINAL_STATES = new Set(["succeeded", "failed", "cancelled", "timed_out", "interrupted"]);
const RETRY_DELAYS_MS = [300, 800, 1500];
const MAX_OUTBOUND_RESP_BYTES = 2 * 1024 * 1024;
const OUTBOUND_TASKS_BY_RUN = new Map(); // runId -> Map<taskId, { target, taskId }>
let adminHooksInstalled = false;

/** 单条已验证 TCP 套接字绑定代理（CE-9）：/api/peer/proof 与后续签名业务请求必须复用同一条物理连接，禁止静默重连。 */
export class SingleVerifiedSocketAgent extends http.Agent {
  constructor(host, port) {
    super({ keepAlive: true, maxSockets: 1 });
    this.targetHost = host;
    this.targetPort = port;
    this.verifiedSocket = null;
    this.connectCount = 0;
  }

  createConnection(_opts, cb) {
    if (this.connectCount > 0) {
      const err = new Error("peer_socket_reconnect_forbidden");
      if (typeof cb === "function") { cb(err); return undefined; }
      throw err;
    }
    this.connectCount += 1;
    const sock = net.connect({ host: this.targetHost, port: this.targetPort });
    this.verifiedSocket = sock;
    return sock;
  }
}

function ensureAdminHooks() {
  if (adminHooksInstalled) return;
  adminHooksInstalled = true;
  END_HOOKS.push((run, fields = {}) => {
    const rid = String(run?.id || "");
    if (!rid || !OUTBOUND_TASKS_BY_RUN.has(rid)) return;
    const wasAborted = Boolean(fields.aborted || fields.interrupted || fields.timedOut || run.aborted || run.timedOut);
    if (wasAborted) {
      abortOutboundPeerTasksForRun(rid).catch(() => { /* 父轮次中止传播远端取消失败由对端超时兜底 */ });
    } else {
      OUTBOUND_TASKS_BY_RUN.delete(rid);
    }
  });
}

export function trackOutboundPeerTask(runId, target, taskId) {
  const rid = String(runId || ""), tgt = String(target || "").trim().toLowerCase(), tid = String(taskId || "").trim();
  if (!rid || !tgt || !tid) return false;
  ensureAdminHooks();
  let m = OUTBOUND_TASKS_BY_RUN.get(rid);
  if (!m) { m = new Map(); OUTBOUND_TASKS_BY_RUN.set(rid, m); }
  m.set(tid, { target: tgt, taskId: tid });
  return true;
}

export function untrackOutboundPeerTask(runId, taskId) {
  const rid = String(runId || ""), tid = String(taskId || "").trim();
  const m = rid ? OUTBOUND_TASKS_BY_RUN.get(rid) : null;
  if (!m) return false;
  const deleted = m.delete(tid);
  if (!m.size) OUTBOUND_TASKS_BY_RUN.delete(rid);
  return deleted;
}

/** 父轮次中止时，向对端发送签名 /api/peer/abort 释放远端 maxConcurrent 槽位（CE-11）。 */
export async function abortOutboundPeerTasksForRun(runId, { abortFn = null } = {}) {
  const rid = String(runId || "");
  const m = rid ? OUTBOUND_TASKS_BY_RUN.get(rid) : null;
  if (!m || !m.size) return 0;
  const items = [...m.values()];
  OUTBOUND_TASKS_BY_RUN.delete(rid);
  let sent = 0;
  await Promise.allSettled(items.map(async ({ target, taskId }) => {
    const res = abortFn
      ? await abortFn({ target, taskId })
      : await callPeerSigned({ target, method: "POST", pathAndQuery: "/api/peer/abort", payloadObj: { id: taskId }, ticket: null });
    if (res && res.ok !== false) sent += 1;
  }));
  return sent;
}

export function _resetPeerAdminForTest() {
  OUTBOUND_TASKS_BY_RUN.clear();
}

function currentEngine() {
  const e = String(process.env.APP_ENGINE || process.env.CCAPP_ENGINE || "agy").trim().toLowerCase();
  return e === "codex" ? "codex" : "agy";
}

function syncSkillSafe() {
  const state = getPeerConfigState();
  if (state === "unknown") return;
  try {
    const r = syncPeerBridgeSkillIfConfigured({ home: CFG.home, engine: currentEngine(), configured: state === "configured" });
    if (r && r.ok === false) log(`[peer-admin] 同步 peer-bridge 技能未生效: ${r.error || "unknown"}`);
  } catch (e) {
    log(`[peer-admin] 同步 peer-bridge 技能失败: ${noCred(String(e?.message || e)).slice(0, 160)}`);
  }
}

async function readAdminJson(req, res) {
  let buf;
  try {
    buf = await readBodyBuf(req, PEER_LIMITS.maxBodyBytes);
  } catch (e) {
    const code = e?.status === 413 ? 413 : 400;
    sendJson(res, code, { ok: false, error: code === 413 ? "body_too_large" : "bad_body" });
    return null;
  }
  if (!buf.length) return {};
  try {
    const obj = JSON.parse(buf.toString("utf8"));
    if (!obj || typeof obj !== "object" || Array.isArray(obj)) {
      sendJson(res, 400, { ok: false, error: "invalid_json_object" });
      return null;
    }
    return obj;
  } catch {
    /* 请求体 JSON 解析失败返回 400 */
    sendJson(res, 400, { ok: false, error: "invalid_json" });
    return null;
  }
}

function rawLoopbackRequest({ host, port, method, pathAndQuery, headers = {}, bodyBuf = Buffer.alloc(0), timeoutMs = 15000, agent = false, requireVerifiedSocket = false }) {
  return new Promise((resolve) => {
    let settled = false;
    const done = (out) => { if (!settled) { settled = true; resolve(out); } };
    if (requireVerifiedSocket) {
      if (!(agent instanceof SingleVerifiedSocketAgent) || agent.connectCount !== 1 || !agent.verifiedSocket || agent.verifiedSocket.destroyed || !agent.verifiedSocket.writable) {
        done({ ok: false, error: "peer_socket_reconnect_forbidden" });
        return;
      }
    }
    let req;
    try {
      req = http.request({
        host, port, method, path: pathAndQuery, agent, timeout: timeoutMs,
        headers: {
          ...headers,
          host: headers.host || `${host}:${port}`,
          ...(agent ? { connection: "keep-alive" } : {}),
          ...(bodyBuf.length ? { "content-length": String(bodyBuf.length) } : {}),
        },
      }, (resp) => {
        if (agent instanceof SingleVerifiedSocketAgent && (agent.connectCount !== 1 || resp.socket !== agent.verifiedSocket)) {
          req.destroy();
          done({ ok: false, error: "peer_socket_mismatch" });
          return;
        }
        const chunks = [];
        let total = 0;
        resp.on("data", (c) => {
          total += c.length;
          if (total > MAX_OUTBOUND_RESP_BYTES) { req.destroy(); done({ ok: false, error: "peer_response_too_large" }); return; }
          chunks.push(c);
        });
        resp.on("end", () => done({ ok: true, status: resp.statusCode || 0, headers: resp.headers || {}, bodyBuf: Buffer.concat(chunks, total) }));
        resp.on("error", (err) => done({ ok: false, error: "peer_network_error", code: err?.code || "" }));
      });
    } catch (err) {
      done({ ok: false, error: err?.message === "peer_socket_reconnect_forbidden" ? "peer_socket_reconnect_forbidden" : "peer_network_error", code: err?.code || "" });
      return;
    }
    if (requireVerifiedSocket) {
      req.on("socket", (sock) => {
        if (sock !== agent.verifiedSocket || agent.connectCount !== 1) req.destroy(new Error("peer_socket_mismatch"));
      });
    }
    req.on("timeout", () => { req.destroy(); done({ ok: false, error: "peer_timeout" }); });
    req.on("error", (err) => {
      const msg = String(err?.message || "");
      const error = msg === "peer_socket_reconnect_forbidden" || msg === "peer_socket_mismatch"
        ? msg
        : (err?.code === "ECONNREFUSED" ? "peer_unreachable" : "peer_network_error");
      done({ ok: false, error, code: err?.code || "" });
    });
    if (bodyBuf.length) req.write(bodyBuf);
    req.end();
  });
}

function sleep(ms) {
  return new Promise((r) => { const t = setTimeout(r, ms); t.unref?.(); });
}

async function fetchVerifiedProof(peer, hostHeader = "") {
  const nonce = crypto.randomBytes(16).toString("hex");
  const pathAndQuery = `/api/peer/proof?nonce=${encodeURIComponent(nonce)}`;
  let lastErr = { ok: false, status: 502, error: "peer_unreachable" };
  for (let attempt = 0; attempt <= RETRY_DELAYS_MS.length; attempt++) {
    const agent = new SingleVerifiedSocketAgent(peer.host, peer.port);
    const resp = await rawLoopbackRequest({
      host: peer.host, port: peer.port, method: "GET", pathAndQuery, timeoutMs: 8000, agent,
      headers: hostHeader ? { host: hostHeader } : {},
    });
    if (!resp.ok) {
      agent.destroy();
      lastErr = { ok: false, status: 503, error: resp.error };
      if (resp.error === "peer_unreachable" && attempt < RETRY_DELAYS_MS.length) {
        await sleep(RETRY_DELAYS_MS[attempt]);
        continue;
      }
      return lastErr;
    }
    if (resp.status >= 300 && resp.status < 400) { agent.destroy(); return { ok: false, status: 502, error: "peer_redirect_forbidden" }; }
    if (resp.status !== 200) { agent.destroy(); return { ok: false, status: resp.status === 403 ? 403 : 502, error: "peer_proof_rejected" }; }
    let data;
    try { data = JSON.parse(resp.bodyBuf.toString("utf8")); }
    catch { /* proof 响应体非合法 JSON */ agent.destroy(); return { ok: false, status: 502, error: "peer_proof_invalid" }; }
    const ok = verifyPeerProof({
      secret: peer.secret, nonce, peerBoot: data?.peerBoot, localAddrStr: "127.0.0.1",
      epoch: data?.epoch, authDomainId: data?.authDomainId, proof: data?.proof,
    });
    if (!ok || data?.alias !== peer.alias || data?.engine !== peer.engine) {
      agent.destroy();
      return { ok: false, status: 502, error: "peer_proof_mismatch" };
    }
    return { ok: true, peerBoot: data.peerBoot, epoch: Number(data.epoch), authDomainId: String(data.authDomainId), agent };
  }
  return lastErr;
}

/** 执行单物理连接绑定的 proof -> psig3 请求 -> presp3 验签完整往返（CE-9, CE-12, CE-13）。 */
export async function dispatchPeerExchange({ peer, selfAlias, method, pathAndQuery, payloadObj = null, recheck = null, hostHeader = "" }) {
  const proof = await fetchVerifiedProof(peer, hostHeader);
  if (!proof.ok) return proof;
  const { agent } = proof;
  try {
    if (typeof recheck === "function") {
      const checkErr = recheck();
      if (checkErr) return checkErr;
    }
    const bodyBuf = payloadObj ? Buffer.from(JSON.stringify(payloadObj), "utf8") : Buffer.alloc(0);
    const respNonce = crypto.randomBytes(16).toString("hex");
    const { sig, bodySha, reqNonce } = signPeerRequest({
      secret: peer.secret, peerBoot: proof.peerBoot, epoch: proof.epoch, authDomainId: proof.authDomainId,
      peerId: selfAlias, localAddrStr: "127.0.0.1", method, rawUrl: pathAndQuery, bodyBuf, respNonce,
    });
    const resp = await rawLoopbackRequest({
      host: peer.host, port: peer.port, method, pathAndQuery, bodyBuf, timeoutMs: 30000, agent, requireVerifiedSocket: true,
      headers: {
        ...(hostHeader ? { host: hostHeader } : {}),
        "x-cc-peer-id": selfAlias,
        "x-cc-peer-sig": sig,
        "x-cc-peer-body": bodySha,
        "x-cc-peer-resp-nonce": respNonce,
        ...(bodyBuf.length ? { "content-type": "application/json; charset=utf-8" } : {}),
      },
    });
    if (!resp.ok) return { ok: false, status: resp.error === "peer_socket_reconnect_forbidden" || resp.error === "peer_socket_mismatch" ? 502 : 503, error: resp.error };
    if (resp.status >= 300 && resp.status < 400) return { ok: false, status: 502, error: "peer_redirect_forbidden" };
    const respSig = String(resp.headers["x-cc-peer-resp-sig"] || "");
    if (!verifyPeerResponse({
      secret: peer.secret, peerBoot: proof.peerBoot, epoch: proof.epoch, authDomainId: proof.authDomainId,
      peerId: selfAlias, method, rawUrl: pathAndQuery, status: resp.status, reqNonce, respNonce, bodyBuf: resp.bodyBuf, respSig,
    })) {
      return { ok: false, status: 502, error: "peer_response_sig_invalid" };
    }
    let data;
    try { data = JSON.parse(resp.bodyBuf.toString("utf8")); }
    catch { /* 对端响应体非合法 JSON */ return { ok: false, status: 502, error: "peer_response_invalid_json" }; }
    return { ok: true, status: resp.status, data };
  } finally {
    agent.destroy();
  }
}

async function callPeerSigned({ target, method, pathAndQuery, payloadObj = null, ticket = null }) {
  if (ticket && !isOutboundLeaseActive(ticket.leaseId, ticket.runId)) {
    return { ok: false, status: 403, error: "peer_ticket_revoked" };
  }
  const peerRes = getOutboundPeer(target);
  if (!peerRes.ok) return { ok: false, status: 400, error: peerRes.error };
  const { selfAlias, peer } = peerRes;
  const ep = resolveTargetPeerEndpoint(target, selfAlias);
  if (!ep || ep.host !== peer.host || ep.port !== peer.port) {
    return { ok: false, status: 400, error: "invalid_peer_target" };
  }
  return dispatchPeerExchange({
    peer, selfAlias, method, pathAndQuery, payloadObj,
    recheck: () => {
      if (ticket && !isOutboundLeaseActive(ticket.leaseId, ticket.runId)) return { ok: false, status: 403, error: "peer_ticket_revoked" };
      const livePeerRes = getOutboundPeer(target);
      if (!livePeerRes.ok || livePeerRes.peer.secret !== peer.secret || livePeerRes.peer.host !== peer.host || livePeerRes.peer.port !== peer.port) {
        return { ok: false, status: 409, error: "peer_config_changed" };
      }
      return null;
    },
  });
}

export async function routePeerAdmin(req, res, u, p) {
  if (p === "/api/peer-admin/status") {
    if (req.peerTicket) return sendJson(res, 403, { ok: false, error: "forbidden" });
    if (req.method !== "GET") return sendJson(res, 405, { ok: false, error: "method_not_allowed" });
    return sendJson(res, 200, getPeerPublicStatus());
  }

  if (p === "/api/peer-admin/init") {
    if (req.peerTicket) return sendJson(res, 403, { ok: false, error: "forbidden" });
    if (req.method !== "POST") return sendJson(res, 405, { ok: false, error: "method_not_allowed" });
    const b = await readAdminJson(req, res);
    if (!b) return;
    for (const k of Object.keys(b)) {
      if (!ALLOWED_INIT_FIELDS.has(k)) return sendJson(res, 400, { ok: false, error: "invalid_field" });
    }
    const r = await initPeerInbound({ reset: b.reset === true });
    if (!r.ok) return sendJson(res, 500, r);
    if (r.wasReset) {
      abortAllPeerTasks("config_reset");
      revokeAllPeerConversations("config_reset");
    }
    syncSkillSafe();
    return sendJson(res, 200, r);
  }

  if (p === "/api/peer-admin/rotate") {
    if (req.peerTicket) return sendJson(res, 403, { ok: false, error: "forbidden" });
    if (req.method !== "POST") return sendJson(res, 405, { ok: false, error: "method_not_allowed" });
    const r = await rotatePeerInbound();
    if (!r.ok) return sendJson(res, 500, r);
    abortAllPeerTasks("epoch_rotated");
    revokePeerConversationsBelowEpoch(r.epoch, "epoch_rotated");
    return sendJson(res, 200, r);
  }

  if (p === "/api/peer-admin/disable") {
    if (req.peerTicket) return sendJson(res, 403, { ok: false, error: "forbidden" });
    if (req.method !== "POST") return sendJson(res, 405, { ok: false, error: "method_not_allowed" });
    const b = await readAdminJson(req, res);
    if (!b) return;
    for (const k of Object.keys(b)) {
      if (!ALLOWED_DISABLE_FIELDS.has(k)) return sendJson(res, 400, { ok: false, error: "invalid_field" });
    }
    const r = await disablePeerInbound({ clearPeers: Boolean(b.clearPeers) });
    if (!r.ok) return sendJson(res, 500, r);
    abortAllPeerTasks("peer_disabled");
    revokePeerConversationsBelowEpoch(r.epoch, "peer_disabled");
    syncSkillSafe();
    return sendJson(res, 200, r);
  }

  if (p === "/api/peer-admin/pair") {
    if (req.peerTicket) return sendJson(res, 403, { ok: false, error: "forbidden" });
    if (req.method !== "POST") return sendJson(res, 405, { ok: false, error: "method_not_allowed" });
    const b = await readAdminJson(req, res);
    if (!b) return;
    for (const k of Object.keys(b)) {
      if (!ALLOWED_PAIR_FIELDS.has(k)) return sendJson(res, 400, { ok: false, error: "invalid_field" });
    }
    const r = await upsertOutboundPeer({ alias: b.alias, secret: b.secret });
    if (!r.ok) return sendJson(res, 400, r);
    syncSkillSafe();
    return sendJson(res, 200, r);
  }

  if (p === "/api/peer-admin/unpair") {
    if (req.peerTicket) return sendJson(res, 403, { ok: false, error: "forbidden" });
    if (req.method !== "POST") return sendJson(res, 405, { ok: false, error: "method_not_allowed" });
    const b = await readAdminJson(req, res);
    if (!b) return;
    for (const k of Object.keys(b)) {
      if (!ALLOWED_UNPAIR_FIELDS.has(k)) return sendJson(res, 400, { ok: false, error: "invalid_field" });
    }
    const r = await removeOutboundPeer(b.alias);
    if (!r.ok) return sendJson(res, 400, r);
    syncSkillSafe();
    return sendJson(res, 200, r);
  }

  if (p === "/api/peer-admin/call") {
    if (req.method !== "POST") return sendJson(res, 405, { ok: false, error: "method_not_allowed" });
    let clientAborted = false;
    const onAbort = () => { clientAborted = true; };
    const onClose = () => { if (!res.writableEnded) clientAborted = true; };
    req.on?.("aborted", onAbort);
    res.on?.("close", onClose);
    const b = await readAdminJson(req, res);
    if (!b) return;
    for (const k of Object.keys(b)) {
      if (!ALLOWED_CALL_FIELDS.has(k)) return sendJson(res, 400, { ok: false, error: "invalid_field" });
    }
    const target = typeof b.target === "string" ? b.target.trim().toLowerCase() : "";
    const payload = { mode: b.mode, prompt: b.prompt };
    if (b.conversationId !== undefined && b.conversationId !== null && b.conversationId !== "") payload.conversationId = b.conversationId;
    if (b.projectId !== undefined && b.projectId !== null && b.projectId !== "") payload.projectId = b.projectId;
    if (b.sync !== undefined) payload.sync = b.sync;
    if (b.idempotencyKey !== undefined && b.idempotencyKey !== null && b.idempotencyKey !== "") payload.idempotencyKey = b.idempotencyKey;
    const out = await callPeerSigned({ target, method: "POST", pathAndQuery: "/api/peer/tasks", payloadObj: payload, ticket: req.peerTicket || null });
    req.off?.("aborted", onAbort);
    res.off?.("close", onClose);
    if (!out.ok) return sendJson(res, out.status || 502, { ok: false, error: out.error });
    const createdTaskId = out.data?.taskId;
    if (createdTaskId) {
      const leaseExpired = Boolean(req.peerTicket && !isOutboundLeaseActive(req.peerTicket.leaseId, req.peerTicket.runId));
      if (clientAborted || leaseExpired) {
        callPeerSigned({ target, method: "POST", pathAndQuery: "/api/peer/abort", payloadObj: { id: createdTaskId }, ticket: null })
          .catch(() => { /* 调用方已断开时尽最大努力取消远端任务 */ });
        if (!res.headersSent && !res.writableEnded) sendJson(res, 499, { ok: false, error: "peer_caller_aborted" });
        return;
      }
      if (req.peerTicket?.runId) trackOutboundPeerTask(req.peerTicket.runId, target, createdTaskId);
    }
    return sendJson(res, out.status, out.data);
  }

  if (p === "/api/peer-admin/task") {
    if (req.method !== "GET") return sendJson(res, 405, { ok: false, error: "method_not_allowed" });
    const target = (u.searchParams.get("target") || "").trim().toLowerCase();
    const id = (u.searchParams.get("id") || "").trim();
    const offset = u.searchParams.get("offset") || "0";
    const limit = u.searchParams.get("limit") || String(PEER_LIMITS.defaultPageLimit);
    const qs = new URLSearchParams({ id, offset, limit }).toString();
    const out = await callPeerSigned({ target, method: "GET", pathAndQuery: `/api/peer/task?${qs}`, ticket: req.peerTicket || null });
    if (!out.ok) return sendJson(res, out.status || 502, { ok: false, error: out.error });
    if (req.peerTicket?.runId && TERMINAL_STATES.has(out.data?.state)) untrackOutboundPeerTask(req.peerTicket.runId, id);
    return sendJson(res, out.status, out.data);
  }

  if (p === "/api/peer-admin/abort") {
    if (req.method !== "POST") return sendJson(res, 405, { ok: false, error: "method_not_allowed" });
    const b = await readAdminJson(req, res);
    if (!b) return;
    for (const k of Object.keys(b)) {
      if (!ALLOWED_ABORT_FIELDS.has(k)) return sendJson(res, 400, { ok: false, error: "invalid_field" });
    }
    const target = typeof b.target === "string" ? b.target.trim().toLowerCase() : "";
    const out = await callPeerSigned({ target, method: "POST", pathAndQuery: "/api/peer/abort", payloadObj: { id: b.id }, ticket: req.peerTicket || null });
    if (req.peerTicket?.runId && b.id) untrackOutboundPeerTask(req.peerTicket.runId, b.id);
    if (!out.ok) return sendJson(res, out.status || 502, { ok: false, error: out.error });
    return sendJson(res, out.status, out.data);
  }

  if (p === "/api/peer-admin" || p.startsWith("/api/peer-admin/")) {
    return sendJson(res, 404, { ok: false, error: "not_found" });
  }
  return NEXT;
}
