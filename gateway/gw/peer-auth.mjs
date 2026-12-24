// ── 双端网关直连联动（Peer Bridge）L1 认证、独立防重放与出站一次性票据模块 ──
// 约束：
//   - 单写者策略：本进程内通过写串行队列 + writeAtomic(..., 0600) 持久化 ~/ccapp-peer-bridge.json；
//   - 鉴权纯读取：readPeerConfigForAuth() 只读、无修复/移动/缓存回落，损坏或权限过宽一律 fail-closed；
//   - 独立防重放表 PEER_SIG_SEEN 与独立启动标识 PEER_BOOT，与宿主 SIG_SEEN / BOOT 完全隔离；
//   - 不导入 access.mjs（由 access.mjs 单向导入本模块），杜绝循环依赖。
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG } from "./config.mjs";
import { PEER_ENDPOINTS, PEER_LIMITS, resolveLocalPeerProfile, resolveTargetPeerEndpoint } from "./peer-bridge-policy.mjs";
import { writeAtomic } from "./statefile.mjs";

export const PEER_BOOT = crypto.randomBytes(16).toString("hex");
export const EMPTY_PEER_SHA = crypto.createHash("sha256").update("").digest("hex");

const PEER_SIG_SEEN_MAX = 4000;
const PEER_SIG_SEEN = new Map(); // `${authDomainId}:${epoch}:${nonce}` -> expMs
const SESSION_OUTBOUND_SECRETS = new Map(); // sessionId -> ticket (仅内存态，同会话热复用)
const ACTIVE_OUTBOUND_LEASES = new Map(); // ticket -> { runId, leaseId, sessionId, createdAt, expiresAt }
const RUN_TO_OUTBOUND_SECRET = new Map(); // runId -> ticket
const MANUAL_OUTBOUND_TICKETS = new Map(); // 显式签发的单次票据 ticket -> { runId, leaseId, sessionId, createdAt, expiresAt }
const OUTBOUND_TICKET_MAX = 128;
const SESSION_SECRET_MAX = 500;
const SECRET_RE = /^hnp_[A-Za-z0-9_-]{32,128}$/;
const NONCE_RE = /^[0-9a-f]{32,128}$/;
const SIG_RE = /^(\d{10,16})\.([0-9a-f]{32})\.([0-9a-f]{32,128})\.([0-9a-f]{64})$/;
const SHA256_RE = /^[0-9a-f]{64}$/;
const ALIAS_RE = /^[a-z0-9_-]{2,32}$/;
const AUTH_DOMAIN_RE = /^[a-z0-9_-]{8,64}$/;
const TICKET_RE = /^hpt_[A-Za-z0-9_-]{24,96}$/;
const noNewline = (s) => typeof s === "string" && s.length > 0 && !/[\r\n]/.test(s);

let writeChain = Promise.resolve();

export function peerConfigPath() {
  return process.env.CCAPP_PEER_CONFIG || path.join(CFG.home, "ccapp-peer-bridge.json");
}

function localEngineName() {
  const e = String(process.env.APP_ENGINE || process.env.CCAPP_ENGINE || "agy").trim().toLowerCase();
  return e === "codex" ? "codex" : "agy";
}

function defaultConfig() {
  const self = resolveLocalPeerProfile(localEngineName(), CFG.port);
  return {
    version: 1,
    authDomainId: crypto.randomBytes(12).toString("hex"),
    enabled: false,
    epoch: 1,
    self: { alias: self.alias, engine: self.engine, appId: self.appId, port: self.port },
    inbound: { secret: "", createdAt: 0, rotatedAt: 0 },
    peers: {},
  };
}

function timingSafeStr(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const ab = Buffer.from(a);
  const bb = Buffer.from(b);
  return ab.length === bb.length && crypto.timingSafeEqual(ab, bb);
}

function hmacHex(secret, msg) {
  return crypto.createHmac("sha256", secret).update(msg).digest("hex");
}

function sha256Hex(buf) {
  return crypto.createHash("sha256").update(buf || Buffer.alloc(0)).digest("hex");
}

function makePeerSecret() {
  return `hnp_${crypto.randomBytes(32).toString("base64url")}`;
}

function normalizeConfig(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  if (raw.version !== 1) return null;
  if (typeof raw.enabled !== "boolean") return null;
  const epoch = Number(raw.epoch);
  if (!Number.isInteger(epoch) || epoch < 1) return null;
  const authDomainId = raw.authDomainId === undefined ? "legacy_v1" : String(raw.authDomainId || "");
  if (!AUTH_DOMAIN_RE.test(authDomainId)) return null;
  const selfProfile = resolveLocalPeerProfile(raw.self?.engine || localEngineName(), raw.self?.port || CFG.port);
  const inboundSecret = typeof raw.inbound?.secret === "string" ? raw.inbound.secret : "";
  if (inboundSecret && !SECRET_RE.test(inboundSecret)) return null;
  const peers = {};
  if (raw.peers !== undefined) {
    if (!raw.peers || typeof raw.peers !== "object" || Array.isArray(raw.peers)) return null;
    for (const [k, v] of Object.entries(raw.peers)) {
      const ep = resolveTargetPeerEndpoint(k, selfProfile.alias);
      if (!ep || !v || typeof v !== "object" || Array.isArray(v)) return null;
      if (typeof v.secret !== "string" || !SECRET_RE.test(v.secret)) return null;
      peers[ep.alias] = {
        alias: ep.alias,
        engine: ep.engine,
        appId: ep.appId,
        host: ep.host,
        port: ep.port,
        secret: v.secret,
        pairedAt: Number.isFinite(Number(v.pairedAt)) ? Number(v.pairedAt) : 0,
        modes: ["chat", "review"],
      };
    }
  }
  return {
    version: 1,
    authDomainId,
    enabled: raw.enabled,
    epoch,
    self: { alias: selfProfile.alias, engine: selfProfile.engine, appId: selfProfile.appId, port: selfProfile.port },
    inbound: {
      secret: inboundSecret,
      createdAt: Number.isFinite(Number(raw.inbound?.createdAt)) ? Number(raw.inbound.createdAt) : 0,
      rotatedAt: Number.isFinite(Number(raw.inbound?.rotatedAt)) ? Number(raw.inbound.rotatedAt) : 0,
    },
    peers,
  };
}

/**
 * 纯鉴权读取：零副作用（不建目录、不留底、不改权限、不退回旧缓存）。
 * 缺失、软链、非常规文件、超过 64 KiB、权限对组/他人开放、JSON 损坏均 fail-closed。
 */
export function readPeerConfigForAuth() {
  const file = peerConfigPath();
  let st;
  try {
    st = fs.lstatSync(file);
  } catch (e) {
    return { ok: false, reason: e?.code === "ENOENT" ? "peer_not_configured" : "peer_config_unreadable" };
  }
  if (!st.isFile() || st.isSymbolicLink()) return { ok: false, reason: "peer_config_invalid_type" };
  if (st.size > PEER_LIMITS.maxConfigBytes) return { ok: false, reason: "peer_config_too_large" };
  if ((st.mode & 0o077) !== 0) return { ok: false, reason: "peer_config_bad_mode" };
  let raw;
  try {
    raw = fs.readFileSync(file, "utf8");
  } catch {
    /* 读取失败直接按关闭处理，避免回退到过期缓存 */
    return { ok: false, reason: "peer_config_unreadable" };
  }
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch {
    /* JSON 损坏直接 fail-closed，不自动移动或修复 */
    return { ok: false, reason: "peer_config_corrupt" };
  }
  const cfg = normalizeConfig(parsed);
  if (!cfg) return { ok: false, reason: "peer_config_invalid_schema" };
  return { ok: true, cfg };
}

function readConfigForWrite() {
  const file = peerConfigPath();
  try {
    fs.lstatSync(file);
  } catch (e) {
    if (e?.code === "ENOENT") return defaultConfig();
    throw Object.assign(new Error("peer_config_unreadable"), { code: "peer_config_unreadable" });
  }
  const r = readPeerConfigForAuth();
  if (r.ok) return r.cfg;
  // 若文件已损坏或权限异常，管理写入拒绝静默覆盖以防代次回退，仅显式 init({ reset: true }) 可重置
  throw Object.assign(new Error(r.reason), { code: r.reason });
}

/** 串行化单写者更新：严格检查 writeAtomic 返回值，失败时绝不报告成功。 */
export function mutatePeerConfig(mutator, { allowReset = false } = {}) {
  const run = async () => {
    const file = peerConfigPath();
    let cur;
    let wasReset = false;
    try {
      cur = readConfigForWrite();
    } catch (e) {
      if (!allowReset) return { ok: false, error: e?.code || "peer_config_unreadable" };
      cur = defaultConfig();
      wasReset = true;
    }
    const next = mutator(structuredClone(cur));
    if (!next || typeof next !== "object") return { ok: false, error: "peer_config_invalid_mutation" };
    const norm = normalizeConfig(next);
    if (!norm) return { ok: false, error: "peer_config_invalid_schema" };
    const ok = writeAtomic(file, JSON.stringify(norm, null, 2) + "\n", { mode: 0o600 });
    if (!ok) return { ok: false, error: "peer_config_write_failed" };
    return { ok: true, cfg: norm, wasReset };
  };
  const nextPromise = writeChain.then(run, run);
  writeChain = nextPromise.catch(() => { /* 保持后续写队列不断链 */ });
  return nextPromise;
}

export async function initPeerInbound({ reset = false } = {}) {
  const now = Date.now();
  const res = await mutatePeerConfig((cfg) => {
    if (reset) {
      cfg.authDomainId = crypto.randomBytes(12).toString("hex");
      cfg.epoch = 1;
      cfg.inbound.secret = makePeerSecret();
      cfg.inbound.createdAt = now;
      cfg.inbound.rotatedAt = now;
    } else if (!cfg.inbound.secret) {
      cfg.inbound.secret = makePeerSecret();
      cfg.inbound.createdAt = now;
      cfg.inbound.rotatedAt = now;
    }
    cfg.enabled = true;
    return cfg;
  }, { allowReset: Boolean(reset) });
  if (!res.ok) return res;
  if (reset || res.wasReset) PEER_SIG_SEEN.clear();
  return {
    ok: true,
    alias: res.cfg.self.alias,
    engine: res.cfg.self.engine,
    port: res.cfg.self.port,
    epoch: res.cfg.epoch,
    authDomainId: res.cfg.authDomainId,
    enabled: res.cfg.enabled,
    secret: res.cfg.inbound.secret,
    wasReset: Boolean(reset || res.wasReset),
  };
}

export async function rotatePeerInbound() {
  const now = Date.now();
  const res = await mutatePeerConfig((cfg) => {
    cfg.epoch += 1;
    cfg.inbound.secret = makePeerSecret();
    if (!cfg.inbound.createdAt) cfg.inbound.createdAt = now;
    cfg.inbound.rotatedAt = now;
    cfg.enabled = true;
    return cfg;
  });
  if (!res.ok) return res;
  PEER_SIG_SEEN.clear();
  return {
    ok: true,
    alias: res.cfg.self.alias,
    epoch: res.cfg.epoch,
    authDomainId: res.cfg.authDomainId,
    enabled: res.cfg.enabled,
    secret: res.cfg.inbound.secret,
  };
}

export async function disablePeerInbound({ clearPeers = false } = {}) {
  const res = await mutatePeerConfig((cfg) => {
    cfg.epoch += 1;
    cfg.enabled = false;
    if (clearPeers) cfg.peers = {};
    return cfg;
  });
  if (!res.ok) {
    if (res.error === "peer_not_configured") {
      PEER_SIG_SEEN.clear();
      return { ok: true, enabled: false, epoch: 1, peerCount: 0 };
    }
    return res;
  }
  PEER_SIG_SEEN.clear();
  return {
    ok: true,
    enabled: false,
    epoch: res.cfg.epoch,
    authDomainId: res.cfg.authDomainId,
    peerCount: Object.keys(res.cfg.peers).length,
  };
}

export async function upsertOutboundPeer({ alias, secret }) {
  const curRead = readPeerConfigForAuth();
  if (!curRead.ok && curRead.reason !== "peer_not_configured") {
    return { ok: false, error: curRead.reason };
  }
  const selfAlias = curRead.ok ? curRead.cfg.self.alias : resolveLocalPeerProfile(localEngineName(), CFG.port).alias;
  const ep = resolveTargetPeerEndpoint(alias, selfAlias);
  if (!ep) return { ok: false, error: "invalid_peer_alias" };
  if (typeof secret !== "string" || !SECRET_RE.test(secret)) return { ok: false, error: "invalid_peer_secret" };
  const now = Date.now();
  const res = await mutatePeerConfig((cfg) => {
    cfg.peers[ep.alias] = {
      alias: ep.alias,
      engine: ep.engine,
      appId: ep.appId,
      host: ep.host,
      port: ep.port,
      secret,
      pairedAt: now,
      modes: ["chat", "review"],
    };
    return cfg;
  });
  if (!res.ok) return res;
  return {
    ok: true,
    peer: { alias: ep.alias, engine: ep.engine, appId: ep.appId, host: ep.host, port: ep.port, pairedAt: now, modes: ["chat", "review"] },
    peerCount: Object.keys(res.cfg.peers).length,
  };
}

export async function removeOutboundPeer(alias) {
  const ep = resolveTargetPeerEndpoint(alias);
  if (!ep) return { ok: false, error: "invalid_peer_alias" };
  const res = await mutatePeerConfig((cfg) => {
    delete cfg.peers[ep.alias];
    return cfg;
  });
  if (!res.ok) return res;
  return { ok: true, removed: ep.alias, peerCount: Object.keys(res.cfg.peers).length };
}

export function getOutboundPeer(alias) {
  const r = readPeerConfigForAuth();
  if (!r.ok) return { ok: false, error: r.reason };
  const ep = resolveTargetPeerEndpoint(alias, r.cfg.self.alias);
  if (!ep) return { ok: false, error: "invalid_peer_alias" };
  const peer = r.cfg.peers[ep.alias];
  if (!peer) return { ok: false, error: "peer_not_paired" };
  return { ok: true, selfAlias: r.cfg.self.alias, peer };
}

/** 区分已配置、明确未配置与读取异常三态，防止配置暂时不可读时误卸载联动技能。 */
export function getPeerConfigState() {
  const r = readPeerConfigForAuth();
  if (r.ok) return Object.keys(r.cfg.peers).length > 0 ? "configured" : "unconfigured";
  return r.reason === "peer_not_configured" ? "unconfigured" : "unknown";
}

export function hasConfiguredPeers() {
  return getPeerConfigState() === "configured";
}

/** 异步恢复点复核：确认入站主体、凭据代次与授权域仍处于启用且匹配状态。 */
export function isPeerInboundAuthValid({ principalId, epoch, authDomainId = null } = {}) {
  const r = readPeerConfigForAuth();
  if (!r.ok || !r.cfg.enabled || !r.cfg.inbound.secret) return false;
  const { cfg } = r;
  if (Number(cfg.epoch) !== Number(epoch)) return false;
  if (authDomainId != null && cfg.authDomainId !== String(authDomainId)) return false;
  const pid = String(principalId || "").trim().toLowerCase();
  if (!ALIAS_RE.test(pid) || pid === cfg.self.alias || !Object.hasOwn(PEER_ENDPOINTS, pid)) return false;
  return true;
}

export function getPeerPublicStatus() {
  const self = resolveLocalPeerProfile(localEngineName(), CFG.port);
  const r = readPeerConfigForAuth();
  if (!r.ok) {
    return { ok: true, configured: false, reason: r.reason, enabled: false, epoch: 0, authDomainId: "", inboundConfigured: false, self, peers: [] };
  }
  const peers = Object.values(r.cfg.peers).map(({ alias, engine, appId, host, port, pairedAt, modes }) => ({ alias, engine, appId, host, port, pairedAt, modes }));
  return { ok: true, configured: true, enabled: r.cfg.enabled, epoch: r.cfg.epoch, authDomainId: r.cfg.authDomainId, inboundConfigured: Boolean(r.cfg.inbound.secret), self: r.cfg.self, peers };
}

/** 应答 /api/peer/proof 挑战：证明对端进程确实持有当前入站凭据且未关闭（绑定 authDomainId）。 */
export function peerProofFor(nonce, localAddrStr = "127.0.0.1") {
  const n = String(nonce || "");
  if (!NONCE_RE.test(n)) return { ok: false, status: 400, error: "bad_nonce" };
  const r = readPeerConfigForAuth();
  if (!r.ok || !r.cfg.enabled || !r.cfg.inbound.secret) return { ok: false, status: 403, error: "peer_disabled" };
  const { cfg } = r;
  const proof = hmacHex(cfg.inbound.secret, `pproof:${n}:${PEER_BOOT}:${localAddrStr}:${cfg.epoch}:${cfg.authDomainId}`);
  return { ok: true, data: { ok: true, peerBoot: PEER_BOOT, epoch: cfg.epoch, authDomainId: cfg.authDomainId, engine: cfg.self.engine, alias: cfg.self.alias, proof } };
}

export function verifyPeerProof({ secret, nonce, peerBoot, localAddrStr = "127.0.0.1", epoch, authDomainId, proof }) {
  if (!SECRET_RE.test(String(secret || "")) || !NONCE_RE.test(String(nonce || ""))) return false;
  if (!/^[0-9a-f]{32}$/.test(String(peerBoot || "")) || !AUTH_DOMAIN_RE.test(String(authDomainId || ""))) return false;
  if (!Number.isInteger(Number(epoch)) || Number(epoch) < 1 || !SHA256_RE.test(String(proof || ""))) return false;
  const want = hmacHex(secret, `pproof:${nonce}:${peerBoot}:${localAddrStr}:${Number(epoch)}:${authDomainId}`);
  return timingSafeStr(proof, want);
}

/** psig3 请求签名：全字段换行定界绑定 (authDomainId, peerId, method, rawUrl, ts, reqNonce, respNonce, bodySha, peerBoot, epoch, localAddrStr)（CE-12）。 */
export function signPeerRequest({ secret, peerBoot, epoch, authDomainId, peerId, localAddrStr = "127.0.0.1", method = "GET", rawUrl = "/", bodyBuf = Buffer.alloc(0), ts = Date.now(), nonce = crypto.randomBytes(16).toString("hex"), respNonce = crypto.randomBytes(16).toString("hex") }) {
  const bodySha = sha256Hex(bodyBuf), mUp = String(method || "GET").toUpperCase();
  const pid = String(peerId || "").trim().toLowerCase(), ad = String(authDomainId || ""), rpn = String(respNonce || "");
  const payload = `psig3:${ad}\n${pid}\n${mUp}\n${rawUrl}\n${ts}\n${nonce}\n${rpn}\n${bodySha}\n${peerBoot}\n${Number(epoch)}\n${localAddrStr}`;
  const sigHex = hmacHex(secret, payload);
  return { sig: `${ts}.${nonce}.${rpn}.${sigHex}`, bodySha, reqNonce: nonce, respNonce: rpn };
}

/** 核验入站 Peer psig3 签名与独立防重放表；满表绝不提前淘汰未过期的活跃随机数。 */
export function verifyPeerRequest({ peerId, sig, bodySha, rawUrl, method, localAddrStr = "127.0.0.1", respNonce = null, now = Date.now() }) {
  const r = readPeerConfigForAuth();
  if (!r.ok || !r.cfg.enabled || !r.cfg.inbound.secret) return { ok: false, reason: "peer_disabled" };
  const { cfg } = r;
  const pid = String(peerId || "").trim().toLowerCase();
  if (!ALIAS_RE.test(pid) || pid === cfg.self.alias || !Object.hasOwn(PEER_ENDPOINTS, pid)) return { ok: false, reason: "peer_unknown_principal" };
  const m = SIG_RE.exec(String(sig || "")), body = String(bodySha || EMPTY_PEER_SHA);
  if (!m || !SHA256_RE.test(body)) return { ok: false, reason: "peer_bad_sig_format" };
  const [, tsStr, reqNonce, sigRespNonce, sigHex] = m;
  if (respNonce !== null && respNonce !== undefined && (!NONCE_RE.test(String(respNonce)) || !timingSafeStr(sigRespNonce, String(respNonce)))) {
    return { ok: false, reason: "peer_resp_nonce_mismatch" };
  }
  const ts = Number(tsStr), mUp = String(method || "GET").toUpperCase(), url = String(rawUrl || "");
  if (!noNewline(cfg.authDomainId) || !noNewline(pid) || !noNewline(mUp) || !noNewline(url) || !noNewline(String(localAddrStr || ""))) {
    return { ok: false, reason: "peer_bad_sig_format" };
  }
  if (Math.abs(now - ts) > 60e3) return { ok: false, reason: "peer_sig_expired" };
  const want = hmacHex(cfg.inbound.secret, `psig3:${cfg.authDomainId}\n${pid}\n${mUp}\n${url}\n${tsStr}\n${reqNonce}\n${sigRespNonce}\n${body}\n${PEER_BOOT}\n${cfg.epoch}\n${localAddrStr}`);
  if (!timingSafeStr(sigHex, want)) return { ok: false, reason: "peer_sig_mismatch" };
  const seenKey = `${cfg.authDomainId}:${cfg.epoch}:${pid}:${reqNonce}`;
  const seenExp = PEER_SIG_SEEN.get(seenKey);
  if (seenExp !== undefined && seenExp >= now) return { ok: false, reason: "peer_sig_replayed" };
  if (PEER_SIG_SEEN.size >= PEER_SIG_SEEN_MAX) {
    for (const [k, exp] of PEER_SIG_SEEN) if (exp < now) PEER_SIG_SEEN.delete(k);
    if (PEER_SIG_SEEN.size >= PEER_SIG_SEEN_MAX) return { ok: false, reason: "peer_replay_table_full" };
  }
  PEER_SIG_SEEN.set(seenKey, ts + 60e3);
  return {
    ok: true,
    principal: Object.freeze({ id: pid, epoch: cfg.epoch, authDomainId: cfg.authDomainId, key: cfg.inbound.secret, reqNonce, respNonce: sigRespNonce, method: mUp, rawUrl: url, proofOnly: false }),
    bodySha: body,
  };
}

/** presp3 应答签名：全字段绑定请求上下文与应答状态/体，杜绝跨请求响应拼接（CE-13）。 */
export function signPeerResponse({ secret, peerBoot = PEER_BOOT, epoch, authDomainId, peerId, method, rawUrl, status, reqNonce, respNonce, bodyBuf }) {
  const ad = String(authDomainId || ""), pid = String(peerId || "").trim().toLowerCase(), mUp = String(method || "").toUpperCase(), url = String(rawUrl || "");
  if (!secret || !AUTH_DOMAIN_RE.test(ad) || !ALIAS_RE.test(pid) || !noNewline(mUp) || !noNewline(url)) return "";
  if (!NONCE_RE.test(String(reqNonce || "")) || !NONCE_RE.test(String(respNonce || "")) || !Number.isInteger(Number(status))) return "";
  return hmacHex(secret, `presp3:${ad}\n${pid}\n${mUp}\n${url}\n${Number(status)}\n${reqNonce}\n${respNonce}\n${sha256Hex(bodyBuf)}\n${peerBoot}\n${Number(epoch)}`);
}

export function verifyPeerResponse({ secret, peerBoot, epoch, authDomainId, peerId, method, rawUrl, status, reqNonce, respNonce, bodyBuf, respSig }) {
  if (!SHA256_RE.test(String(respSig || ""))) return false;
  const want = signPeerResponse({ secret, peerBoot, epoch, authDomainId, peerId, method, rawUrl, status, reqNonce, respNonce, bodyBuf });
  return Boolean(want) && timingSafeStr(respSig, want);
}

/** 仅给正常深度 0 的用户交互轮次签发内存态出站租约；满容时只清理已过期票据，绝不挤掉未过期票据（CE-10）。 */
export function issueOutboundTicket({ runId, sessionId = "", ttlMs = 1800000, now = Date.now() } = {}) {
  const rid = String(runId || "");
  if (!rid) return "";
  if (MANUAL_OUTBOUND_TICKETS.size >= OUTBOUND_TICKET_MAX) {
    for (const [k, v] of MANUAL_OUTBOUND_TICKETS) if (v.expiresAt <= now) MANUAL_OUTBOUND_TICKETS.delete(k);
    if (MANUAL_OUTBOUND_TICKETS.size >= OUTBOUND_TICKET_MAX) {
      throw Object.assign(new Error("peer_ticket_capacity_full"), { code: "peer_ticket_capacity_full", status: 429 });
    }
  }
  const ticket = `hpt_${crypto.randomBytes(24).toString("base64url")}`;
  const leaseId = crypto.randomBytes(12).toString("hex");
  MANUAL_OUTBOUND_TICKETS.set(ticket, { runId: rid, leaseId, sessionId: String(sessionId || ""), createdAt: now, expiresAt: now + Math.max(1000, Number(ttlMs) || 1800000) });
  return ticket;
}

export function acquireSessionOutboundLease({ runId, sessionId = "", ttlMs = 1800000, rotateSecret = false } = {}) {
  const rid = String(runId || "");
  if (!rid) return null;
  const sid = String(sessionId || "").trim(), now = Date.now();
  if (rotateSecret && sid) {
    const oldTicket = SESSION_OUTBOUND_SECRETS.get(sid);
    if (oldTicket) {
      SESSION_OUTBOUND_SECRETS.delete(sid);
      const oldLease = ACTIVE_OUTBOUND_LEASES.get(oldTicket);
      if (oldLease) { RUN_TO_OUTBOUND_SECRET.delete(oldLease.runId); ACTIVE_OUTBOUND_LEASES.delete(oldTicket); }
    }
  }
  let ticket = sid ? SESSION_OUTBOUND_SECRETS.get(sid) || "" : "";
  if (!ticket) {
    ticket = `hpt_${crypto.randomBytes(24).toString("base64url")}`;
    if (sid) {
      SESSION_OUTBOUND_SECRETS.set(sid, ticket);
      if (SESSION_OUTBOUND_SECRETS.size > SESSION_SECRET_MAX) SESSION_OUTBOUND_SECRETS.delete(SESSION_OUTBOUND_SECRETS.keys().next().value);
    }
  }
  const leaseId = crypto.randomBytes(12).toString("hex");
  ACTIVE_OUTBOUND_LEASES.set(ticket, { runId: rid, leaseId, sessionId: sid, createdAt: now, expiresAt: now + Math.max(1000, Number(ttlMs) || 1800000) });
  RUN_TO_OUTBOUND_SECRET.set(rid, ticket);
  return { ticket, leaseId };
}

export function bindSessionOutboundLease(runId, sessionId) {
  const rid = String(runId || ""), sid = String(sessionId || "").trim();
  const ticket = rid && sid ? RUN_TO_OUTBOUND_SECRET.get(rid) : "";
  if (!ticket) return false;
  if (!SESSION_OUTBOUND_SECRETS.has(sid)) {
    SESSION_OUTBOUND_SECRETS.set(sid, ticket);
    if (SESSION_OUTBOUND_SECRETS.size > SESSION_SECRET_MAX) SESSION_OUTBOUND_SECRETS.delete(SESSION_OUTBOUND_SECRETS.keys().next().value);
  }
  const lease = ACTIVE_OUTBOUND_LEASES.get(ticket);
  if (lease && lease.runId === rid) lease.sessionId = sid;
  return true;
}

export function releaseOutboundLease(runId) {
  const rid = String(runId || "");
  if (!rid) return 0;
  let n = 0;
  const ticket = RUN_TO_OUTBOUND_SECRET.get(rid);
  if (ticket) {
    RUN_TO_OUTBOUND_SECRET.delete(rid);
    const cur = ACTIVE_OUTBOUND_LEASES.get(ticket);
    if (cur && cur.runId === rid) { ACTIVE_OUTBOUND_LEASES.delete(ticket); n++; }
  }
  return n + revokeOutboundTicketsForRun(rid);
}

export function forgetSessionOutboundLease(sessionId) {
  const sid = String(sessionId || "").trim();
  const ticket = sid ? SESSION_OUTBOUND_SECRETS.get(sid) : "";
  if (!ticket) return false;
  SESSION_OUTBOUND_SECRETS.delete(sid);
  const cur = ACTIVE_OUTBOUND_LEASES.get(ticket);
  if (cur) { RUN_TO_OUTBOUND_SECRET.delete(cur.runId); ACTIVE_OUTBOUND_LEASES.delete(ticket); }
  return true;
}

export const acquireInteractiveOutboundTicket = (runId, sessionId = "") => acquireSessionOutboundLease({ runId, sessionId })?.ticket || "";
export const releaseInteractiveOutboundTicket = (runId) => releaseOutboundLease(runId);

export function verifyOutboundTicket(ticket, { now = Date.now() } = {}) {
  const t = String(ticket || "");
  if (!TICKET_RE.test(t)) return null;
  for (const map of [ACTIVE_OUTBOUND_LEASES, MANUAL_OUTBOUND_TICKETS]) {
    let matched = null;
    for (const [k, v] of map) if (timingSafeStr(k, t)) matched = { key: k, rec: v };
    if (!matched) continue;
    if (matched.rec.expiresAt <= now) {
      map.delete(matched.key);
      if (map === ACTIVE_OUTBOUND_LEASES) RUN_TO_OUTBOUND_SECRET.delete(matched.rec.runId);
      return null;
    }
    return Object.freeze({ runId: matched.rec.runId, leaseId: matched.rec.leaseId, sessionId: matched.rec.sessionId });
  }
  return null;
}

export function isOutboundLeaseActive(leaseId, runId = "", { now = Date.now() } = {}) {
  const lid = String(leaseId || ""), rid = String(runId || "");
  if (!lid) return false;
  for (const map of [ACTIVE_OUTBOUND_LEASES, MANUAL_OUTBOUND_TICKETS]) {
    for (const v of map.values()) if (v.leaseId === lid && (!rid || v.runId === rid) && v.expiresAt >= now) return true;
  }
  return false;
}

/** 供 cc-peer 在 AI 票据路径向本机网关核验身份（不回传票据明文，仅按 tid 定位活跃租约并计算 HMAC）。 */
export function peerTicketProofFor(nonce, tid, localAddrStr = "127.0.0.1", { now = Date.now() } = {}) {
  const n = String(nonce || ""), id = String(tid || "");
  if (!NONCE_RE.test(n) || !/^[0-9a-f]{16}$/.test(id)) return null;
  for (const map of [ACTIVE_OUTBOUND_LEASES, MANUAL_OUTBOUND_TICKETS]) {
    for (const [secret, rec] of map) {
      if (rec.expiresAt < now) continue;
      if (timingSafeStr(sha256Hex(`tid:${secret}`).slice(0, 16), id)) {
        return `${PEER_BOOT} ${hmacHex(secret, `ptproof:${n}:${PEER_BOOT}:${localAddrStr}`)}`;
      }
    }
  }
  return null;
}

export function revokeOutboundTicket(ticket) {
  const t = String(ticket || ""), a = ACTIVE_OUTBOUND_LEASES.get(t);
  if (a) { RUN_TO_OUTBOUND_SECRET.delete(a.runId); ACTIVE_OUTBOUND_LEASES.delete(t); return true; }
  return MANUAL_OUTBOUND_TICKETS.delete(t);
}

export function revokeOutboundTicketsForRun(runId) {
  const rid = String(runId || "");
  if (!rid) return 0;
  let n = 0;
  for (const [k, v] of MANUAL_OUTBOUND_TICKETS) if (v.runId === rid) { MANUAL_OUTBOUND_TICKETS.delete(k); n++; }
  return n;
}

export function _resetPeerAuthForTest() {
  PEER_SIG_SEEN.clear(); SESSION_OUTBOUND_SECRETS.clear(); ACTIVE_OUTBOUND_LEASES.clear();
  RUN_TO_OUTBOUND_SECRET.clear(); MANUAL_OUTBOUND_TICKETS.clear();
}
