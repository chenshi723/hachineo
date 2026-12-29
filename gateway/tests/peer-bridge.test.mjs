// 双端网关直连联动（Peer Bridge）Phase 1 全链路行为与安全回归测试
// 覆盖 12 组门禁：互斥鉴权矩阵、状态零污染、会话归属隔离、纯数据输入、双引擎审批、
// 硬单跳防套娃、凭据守卫与脱敏、分片隔离、队列与幂等取消、技能幂等同步、回环双向验签与独立 CLI。
import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

import { CFG, LAST_LANG, PATHS, noCred, peekReqLang, reqLang } from "../gw/config.mjs";
import { bindEnginePorts, isEnginePortsBound } from "../gw/engine-port.mjs";
import { AGY_ENGINE_PORTS } from "../gw/engine-agy-adapter.mjs";
import {
  COOKIE,
  EMPTY_SHA,
  SESSION,
  TOKEN,
  UI_HOST,
  applyIngressDecision,
  decideIngress,
} from "../gw/access.mjs";
import { sendJson } from "../gw/http.mjs";
import {
  PEER_LIMITS,
  buildPeerPolicy,
  evaluatePeerToolCall,
  isReadOnlyReviewCommand,
  recordPeerDenied,
  summarizePeerDenied,
  verifyPeerCommandPaths,
} from "../gw/peer-bridge-policy.mjs";
import {
  _resetPeerAuthForTest,
  acquireInteractiveOutboundTicket,
  acquireSessionOutboundLease,
  bindSessionOutboundLease,
  disablePeerInbound,
  forgetSessionOutboundLease,
  getOutboundPeer,
  getPeerConfigState,
  initPeerInbound,
  isOutboundLeaseActive,
  isPeerInboundAuthValid,
  issueOutboundTicket,
  peerConfigPath,
  peerProofFor,
  peerTicketProofFor,
  readPeerConfigForAuth,
  releaseInteractiveOutboundTicket,
  releaseOutboundLease,
  revokeOutboundTicketsForRun,
  rotatePeerInbound,
  signPeerRequest,
  signPeerResponse,
  upsertOutboundPeer,
  verifyOutboundTicket,
  verifyPeerProof,
  verifyPeerRequest,
  verifyPeerResponse,
} from "../gw/peer-auth.mjs";
import {
  _resetPeerSessionsForTest,
  bindPeerConversationSession,
  createPeerConversation,
  getPeerConversation,
  isPeerOwnedSession,
  recordPeerConversationTurn,
  releasePeerConversationTurn,
  reservePeerConversationTurn,
  revokePeerConversation,
  revokePeerConversationBySessionId,
  revokePeerConversationsBelowEpoch,
  validatePeerConversationForRun,
  verifyPeerEmptyChatDir,
} from "../gw/peer-sessions.mjs";
import {
  _getPeerActiveCountForTest,
  _resetPeerBridgeForTest,
  _waitPeerPrepCleanupForTest,
  abortAllPeerTasks,
  buildTaskResponse,
  clipResultUtf8,
  routePeerBridge,
} from "../gw/peer-bridge.mjs";
import { judge } from "../guard/cc-guard.mjs";
import { decideCommandApproval } from "../gw/codex-approval-command.mjs";
import { decidePatchApproval, decidePermissionsApproval } from "../gw/codex-approval-patch.mjs";
import { decideElicitationApproval, decideMcpToolApproval, decideUserInputApproval } from "../gw/codex-approval-mcp.mjs";
import { REDACT_PATTERNS, SENSITIVE_READ_RE, SHELL_ENV_SET_EXACT, STREAM_SECRET_HOLD_RE } from "../gw/codex-guard-rules.mjs";
import { buildSafeConfigToml } from "../gw/codex-guard.mjs";
import { createTurnHandlers } from "../gw/acp-turn-handlers.mjs";
import { createTurnPersistLatch } from "../gw/acp-turn-compact.mjs";
import { findExistingAcpSessionFile } from "../gw/acp-store.mjs";
import { isSecretName, pathBlocked } from "../gw/files.mjs";
import { computeShardConfigFingerprint, prepareShardDirs, purgePeerShardLegacyState, shardKeyOf } from "../gw/codex-pool-dirs.mjs";
import { listCodexThreads } from "../gw/codex-adapter-ops.mjs";
import { poolKey } from "../gw/acp-client.mjs";
import { buildSafeGitSubprocessEnv, checkGitTrustReadOnly, runHardenedGitFetch } from "../gw/git.mjs";
import { syncPeerBridgeSkillIfConfigured } from "../gw/runtime-assets.mjs";
import { PROJECTS } from "../gw/projects.mjs";
import { startRun } from "../gw/run.mjs";
import { END_HOOKS, QUEUE, bindQueueRunPort, endRun, enqueue, pump, queueRuntimePort, registerRunSlot, routeQueue } from "../gw/queue.mjs";
import { RUNS, SESSIONS, TRASH_HOOKS } from "../gw/runs.mjs";
import { createCodexEventState, translateCodexNotification } from "../gw/codex-events.mjs";
import { callGateway as cliCallGateway, detectAiTurnLineage } from "../../android/assets/bin/cc-peer.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "../..");
const CLI_SCRIPT = path.join(REPO, "android/assets/bin/cc-peer.mjs");
const PORT = process.env.CCAPP_PORT || "9893";
const HOST = `127.0.0.1:${PORT}`;
const UIH = process.env.CCAPP_PREFIX ? `${UI_HOST}:${PORT}` : HOST;

function makeMockReq({ method = "GET", url = "/api/status", headers = {}, local = "127.0.0.1" } = {}) {
  let resumed = 0;
  return {
    method,
    url,
    headers: { host: HOST, ...headers },
    socket: { localAddress: local, remoteAddress: "127.0.0.1", __cc: undefined },
    resume() { resumed += 1; },
    get _resumed() { return resumed; },
  };
}

function makeMockRes(req) {
  let statusCode = 0;
  let headers = {};
  let body = "";
  return {
    req,
    headersSent: false,
    writableEnded: false,
    setHeader(k, v) { headers[k.toLowerCase()] = v; },
    getHeader(k) { return headers[k.toLowerCase()]; },
    writeHead(code, h = {}) {
      statusCode = code;
      for (const [k, v] of Object.entries(h)) headers[k.toLowerCase()] = v;
      this.headersSent = true;
    },
    end(chunk = "") {
      if (chunk) body += Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk);
      this.writableEnded = true;
    },
    get statusCode() { return statusCode; },
    get headers() { return headers; },
    get body() { return body; },
  };
}

function writeTmpDir(prefix = "peer-test-") {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function rmDir(dir) {
  try { fs.rmSync(dir, { recursive: true, force: true }); }
  catch { /* 测试临时目录清理失败可忽略 */ }
}

function freshPeerHome(t) {
  const dir = writeTmpDir("hachineo-peer-");
  const prevCfg = process.env.CCAPP_PEER_CONFIG;
  const prevSess = process.env.CCAPP_PEER_SESSIONS_FILE;
  process.env.CCAPP_PEER_CONFIG = path.join(dir, "ccapp-peer-bridge.json");
  process.env.CCAPP_PEER_SESSIONS_FILE = path.join(dir, "ccapp-peer-sessions.json");
  _resetPeerAuthForTest();
  _resetPeerSessionsForTest();
  _resetPeerBridgeForTest();
  t.after(() => {
    if (prevCfg === undefined) delete process.env.CCAPP_PEER_CONFIG;
    else process.env.CCAPP_PEER_CONFIG = prevCfg;
    if (prevSess === undefined) delete process.env.CCAPP_PEER_SESSIONS_FILE;
    else process.env.CCAPP_PEER_SESSIONS_FILE = prevSess;
    _resetPeerAuthForTest();
    _resetPeerSessionsForTest();
    _resetPeerBridgeForTest();
    rmDir(dir);
  });
  return dir;
}

// ── 组 1：互斥鉴权矩阵 & 配置 fail-closed ───────────────────────────────────

test("peer auth: disabled / corrupt / bad-mode / symlink config fail closed", async (t) => {
  const dir = freshPeerHome(t);
  const cfgFile = peerConfigPath();

  // 1) 未配置时，/api/peer/proof 与 /api/peer/health 一律 403
  assert.equal(readPeerConfigForAuth().ok, false);
  const d0 = decideIngress(makeMockReq({ url: "/api/peer/proof?nonce=" + "a".repeat(32) }));
  assert.equal(d0.status, 403);
  assert.equal(d0.context.authed, false);

  // 2) 损坏 JSON（默认初始化不得静默覆盖，必须显式 reset）
  fs.writeFileSync(cfgFile, "{bad json", { mode: 0o600 });
  assert.equal(readPeerConfigForAuth().reason, "peer_config_corrupt");
  assert.equal(decideIngress(makeMockReq({ url: "/api/peer/health" })).status, 403);
  assert.equal((await initPeerInbound()).ok, false);

  // 3) 权限过宽（0644）
  const init = await initPeerInbound({ reset: true });
  assert.equal(init.ok, true);
  fs.chmodSync(cfgFile, 0o644);
  assert.equal(readPeerConfigForAuth().reason, "peer_config_bad_mode");
  assert.equal(decideIngress(makeMockReq({ url: "/api/peer/health" })).status, 403);
  fs.chmodSync(cfgFile, 0o600);

  // 4) 软链 config 文件必须 fail-closed
  const realFile = path.join(dir, "real.json");
  fs.renameSync(cfgFile, realFile);
  fs.symlinkSync(realFile, cfgFile);
  assert.equal(readPeerConfigForAuth().reason, "peer_config_invalid_type");
  fs.unlinkSync(cfgFile);
  fs.renameSync(realFile, cfgFile);

  // 5) 禁用后仍拒绝全部 /api/peer/*
  await disablePeerInbound();
  assert.equal(decideIngress(makeMockReq({ url: "/api/peer/health" })).status, 403);
  assert.equal(decideIngress(makeMockReq({ url: "/api/peer/proof?nonce=" + "b".repeat(32) })).status, 403);
});

test("peer auth: disjoint domain blocks mixed creds, legacy token, dup headers, and ticket misuse", async (t) => {
  freshPeerHome(t);
  const init = await initPeerInbound();
  assert.equal(init.ok, true);
  const proofRes = peerProofFor("c".repeat(32), "127.0.0.1");
  assert.equal(proofRes.ok, true);
  const makeFreshSignedHeaders = (rawUrl = "/api/peer/health", method = "GET") => {
    const respNonce = crypto.randomBytes(16).toString("hex");
    const s = signPeerRequest({
      secret: init.secret,
      peerBoot: proofRes.data.peerBoot,
      epoch: proofRes.data.epoch,
      authDomainId: proofRes.data.authDomainId,
      peerId: "codnexture",
      localAddrStr: "127.0.0.1",
      method,
      rawUrl,
      respNonce,
    });
    return {
      "x-cc-peer-id": "codnexture",
      "x-cc-peer-sig": s.sig,
      "x-cc-peer-body": s.bodySha,
      "x-cc-peer-resp-nonce": respNonce,
    };
  };

  // 先确认标准基线请求可通过鉴权（后续单字段负例全部由同一合法基线单点变异派生，P2-03）
  const baseline = decideIngress(makeMockReq({ url: "/api/peer/health", headers: makeFreshSignedHeaders() }));
  assert.equal(baseline.action, "proceed");
  assert.equal(baseline.context.authed, false);
  assert.equal(baseline.context.markSocket, false);
  assert.equal(baseline.context.updateLang, false);
  assert.equal(baseline.context.peerPrincipal?.id, "codnexture");

  // 1) 普通宿主 Token 不能进入 /api/peer/*
  const dHostOnPeer = decideIngress(makeMockReq({ url: "/api/peer/health", headers: { "x-cc-token": TOKEN } }));
  assert.equal(dHostOnPeer.status, 403);
  assert.equal(dHostOnPeer.reason, "peer_mixed_or_legacy_creds");
  // 2) Legacy x-cc-peer-token 一律拒绝
  const dLegacy = decideIngress(makeMockReq({ url: "/api/peer/health", headers: { "x-cc-peer-token": init.secret } }));
  assert.equal(dLegacy.status, 403);
  assert.equal(dLegacy.reason, "peer_mixed_or_legacy_creds");
  // 3) 合法 Peer 头访问普通 API 必须 403 且给出精确 reason
  const dPeerOnHost = decideIngress(makeMockReq({ url: "/api/status", headers: makeFreshSignedHeaders("/api/status") }));
  assert.equal(dPeerOnHost.status, 403);
  assert.equal(dPeerOnHost.reason, "peer_header_on_host_route");
  // 4) 单字段变异：在完整合法 Peer 请求上仅叠加宿主 Token / Cookie / x-cc-body / Origin / 重复头，断言精确拒绝原因
  for (const [label, extra, wantReason] of [
    ["+x-cc-token", { "x-cc-token": TOKEN }, "peer_mixed_or_legacy_creds"],
    ["+cookie", { cookie: `${COOKIE}=${SESSION}` }, "peer_mixed_or_legacy_creds"],
    ["+x-cc-body", { "x-cc-body": EMPTY_SHA }, "peer_mixed_or_legacy_creds"],
    ["+origin", { origin: `http://${HOST}` }, "peer_origin_forbidden"],
    ["dup-peer-id", { "x-cc-peer-id": ["codnexture", "codnexture"] }, "peer_duplicate_header"],
  ]) {
    const dec = decideIngress(makeMockReq({ url: "/api/peer/health", headers: { ...makeFreshSignedHeaders(), ...extra } }));
    assert.equal(dec.status, 403, `${label} must return 403`);
    assert.equal(dec.reason, wantReason, `${label} reason mismatch`);
  }
  // 5) 单字段移除：完整合法请求仅去掉 x-cc-peer-resp-nonce 或 x-cc-peer-body（JS/Lean 一致性）
  const noNonceHdrs = makeFreshSignedHeaders();
  delete noNonceHdrs["x-cc-peer-resp-nonce"];
  const dNoNonce = decideIngress(makeMockReq({ url: "/api/peer/health", headers: noNonceHdrs }));
  assert.equal(dNoNonce.status, 403);
  assert.equal(dNoNonce.reason, "peer_bad_resp_nonce");

  const noBodyHdrs = makeFreshSignedHeaders();
  delete noBodyHdrs["x-cc-peer-body"];
  const dNoBody = decideIngress(makeMockReq({ url: "/api/peer/health", headers: noBodyHdrs }));
  assert.equal(dNoBody.status, 403);
  assert.equal(dNoBody.reason, "peer_bad_body_sha");

  // 6) /api/peer/proof 非 GET 返回 405；带任何完整或部分 Peer 签名头返回 403（JS/Lean 1:1 对齐）
  const dProofPost = decideIngress(makeMockReq({ method: "POST", url: "/api/peer/proof?nonce=" + "a".repeat(32) }));
  assert.equal(dProofPost.status, 405);
  assert.equal(dProofPost.reason, "peer_method_not_allowed");
  const dProofFullSigned = decideIngress(makeMockReq({
    url: "/api/peer/proof?nonce=" + "a".repeat(32),
    headers: makeFreshSignedHeaders("/api/peer/proof?nonce=" + "a".repeat(32)),
  }));
  assert.equal(dProofFullSigned.status, 403);
  assert.equal(dProofFullSigned.reason, "peer_proof_unexpected_headers");
  const dProofNonce = decideIngress(makeMockReq({
    url: "/api/peer/proof?nonce=" + "a".repeat(32),
    headers: { "x-cc-peer-resp-nonce": "e".repeat(32) },
  }));
  assert.equal(dProofNonce.status, 403);
  assert.equal(dProofNonce.reason, "peer_proof_unexpected_headers");

  // 7) 合法 Peer HMAC 请求放行后，重放完全相同的签名必须被独立 PEER_SIG_SEEN 拦截
  const replayHdrs = makeFreshSignedHeaders();
  const okDec = decideIngress(makeMockReq({ url: "/api/peer/health", headers: replayHdrs }));
  assert.equal(okDec.action, "proceed");
  const replay = decideIngress(makeMockReq({
    url: "/api/peer/health",
    headers: { ...replayHdrs, "x-cc-peer-resp-nonce": "f".repeat(32) },
  }));
  assert.equal(replay.status, 403);
  assert.equal(replay.reason, "peer_sig_replayed");

  // 8) 出站票据只能单独用于 /api/peer-admin/{call,task,abort}，且禁止混用 x-cc-body / 宿主凭据
  const tk = issueOutboundTicket({ runId: "r-ticket-1", sessionId: "s-1" });
  assert.ok(tk.startsWith("hpt_"));
  assert.equal(decideIngress(makeMockReq({
    method: "POST", url: "/api/peer-admin/call", headers: { "x-cc-peer-ticket": tk },
  })).action, "proceed");
  const dTkBody = decideIngress(makeMockReq({
    method: "POST", url: "/api/peer-admin/call", headers: { "x-cc-peer-ticket": tk, "x-cc-body": EMPTY_SHA },
  }));
  assert.equal(dTkBody.status, 403);
  assert.equal(dTkBody.reason, "peer_ticket_mixed_creds");
  assert.equal(decideIngress(makeMockReq({
    method: "POST", url: "/api/peer-admin/init", headers: { "x-cc-peer-ticket": tk },
  })).reason, "peer_ticket_wrong_route");
  assert.equal(decideIngress(makeMockReq({
    method: "GET", url: "/api/status", headers: { "x-cc-peer-ticket": tk },
  })).reason, "peer_ticket_wrong_route");
  assert.equal(decideIngress(makeMockReq({
    method: "POST", url: "/api/peer-admin/call",
    headers: { "x-cc-peer-ticket": tk, "x-cc-token": TOKEN },
  })).reason, "peer_ticket_mixed_creds");
  revokeOutboundTicketsForRun("r-ticket-1");
  assert.equal(verifyOutboundTicket(tk), null);

  // 9) P0-06 会话级出站租约 + rotateSecret 强轮换：同会话检测到残余旧进程时立刻轮换票据并废掉旧票据
  const leaseA1 = acquireSessionOutboundLease({ runId: "r-sA-1", sessionId: "sess-A" });
  const leaseB1 = acquireSessionOutboundLease({ runId: "r-sB-1", sessionId: "sess-B" });
  assert.ok(leaseA1.ticket.startsWith("hpt_") && leaseB1.ticket.startsWith("hpt_"));
  assert.notEqual(leaseA1.ticket, leaseB1.ticket);
  assert.equal(verifyOutboundTicket(leaseA1.ticket)?.runId, "r-sA-1");
  assert.equal(isOutboundLeaseActive(leaseA1.leaseId, "r-sA-1"), true);
  releaseOutboundLease("r-sA-1");
  assert.equal(verifyOutboundTicket(leaseA1.ticket), null);
  assert.equal(isOutboundLeaseActive(leaseA1.leaseId, "r-sA-1"), false);
  assert.equal(verifyOutboundTicket(leaseB1.ticket)?.runId, "r-sB-1");
  // 无残留旧进程时复用会话票据保持热分片稳定
  const leaseA2 = acquireSessionOutboundLease({ runId: "r-sA-2", sessionId: "sess-A" });
  assert.equal(leaseA2.ticket, leaseA1.ticket);
  assert.equal(verifyOutboundTicket(leaseA2.ticket)?.runId, "r-sA-2");
  // 检测到旧进程残余触发 rotateSecret=true：新票据不同且旧票据永久失效
  releaseOutboundLease("r-sA-2");
  const leaseA3 = acquireSessionOutboundLease({ runId: "r-sA-3", sessionId: "sess-A", rotateSecret: true });
  assert.notEqual(leaseA3.ticket, leaseA1.ticket);
  assert.equal(verifyOutboundTicket(leaseA1.ticket), null);
  assert.equal(verifyOutboundTicket(leaseA3.ticket)?.runId, "r-sA-3");
  // 本地网关票据 proof 校验（P1-06）
  const tidA = crypto.createHash("sha256").update(`tid:${leaseA3.ticket}`).digest("hex").slice(0, 16);
  const ptProof = peerTicketProofFor("a".repeat(32), tidA, "127.0.0.1");
  assert.ok(ptProof && /^[0-9a-f]{32} [0-9a-f]{64}$/.test(ptProof));
  const [pBoot, pMac] = ptProof.split(" ");
  assert.equal(pMac, crypto.createHmac("sha256", leaseA3.ticket).update(`ptproof:${"a".repeat(32)}:${pBoot}:127.0.0.1`).digest("hex"));
  releaseOutboundLease("r-sA-3");
  releaseOutboundLease("r-sB-1");
  assert.equal(peerTicketProofFor("a".repeat(32), tidA, "127.0.0.1"), null);
  forgetSessionOutboundLease("sess-A");
  forgetSessionOutboundLease("sess-B");
});

// ── 组 2：状态零污染（LAST_LANG / socket.__cc / Set-Cookie） ─────────────────

test("state non-pollution: peekReqLang & real sendJson never mutate global LAST_LANG", () => {
  reqLang(makeMockReq({ headers: { "x-cc-lang": "en" } }));
  const before = LAST_LANG;
  assert.equal(peekReqLang(makeMockReq({ headers: { "x-cc-lang": "ja" } })), "ja");
  assert.equal(LAST_LANG, before);

  const req = makeMockReq({ url: "/api/peer/health", headers: { "x-cc-lang": "fr" } });
  const res = makeMockRes(req);
  sendJson(res, 400, { ok: false, error: "无权访问", message: "参数错误" });
  assert.equal(res.statusCode, 400);
  assert.equal(LAST_LANG, before);
  assert.equal(res.headers["set-cookie"], undefined);
});

test("state non-pollution: peer allow decision does not mark socket or call onAuthedLang", async (t) => {
  freshPeerHome(t);
  const init = await initPeerInbound();
  const pr = peerProofFor("d".repeat(32), "127.0.0.1");
  const respNonce = "d".repeat(32);
  const signed = signPeerRequest({
    secret: init.secret,
    peerBoot: pr.data.peerBoot,
    epoch: pr.data.epoch,
    authDomainId: pr.data.authDomainId,
    peerId: "codnexture",
    localAddrStr: "127.0.0.1",
    method: "GET",
    rawUrl: "/api/peer/health",
    respNonce,
  });
  const req = makeMockReq({
    url: "/api/peer/health",
    headers: {
      "x-cc-peer-id": "codnexture", "x-cc-peer-sig": signed.sig,
      "x-cc-peer-body": signed.bodySha, "x-cc-peer-resp-nonce": respNonce, "x-cc-lang": "ko",
    },
  });
  const res = makeMockRes(req);
  const dec = decideIngress(req);
  let langCalled = 0;
  applyIngressDecision(req, res, dec, { onAuthedLang: () => { langCalled += 1; } });
  assert.equal(langCalled, 0);
  assert.equal(req.socket.__cc, undefined);
  assert.equal(req.ccAuthed, undefined);
});

// ── 组 3：不透明会话归属隔离 ─────────────────────────────────────────────────

test("session ownership: opaque pc_* enforces principal, epoch, mode, project, switch, and takeover revocation", (t) => {
  freshPeerHome(t);
  const created = createPeerConversation({
    principalId: "codnexture",
    credentialEpoch: 2,
    engine: "agy",
    mode: "review",
    projectId: "proj-a",
    projectRoot: "/tmp/proj-a",
  });
  assert.equal(created.ok, true);
  const rec = created.rec;
  assert.match(rec.conversationId, /^pc_[0-9a-f]{24}$/);
  assert.equal(bindPeerConversationSession(rec.conversationId, "11111111-1111-4111-8111-111111111111"), true);
  assert.equal(isPeerOwnedSession("11111111-1111-4111-8111-111111111111"), true);

  // 正常归属放行
  assert.equal(getPeerConversation(rec.conversationId, {
    principalId: "codnexture", credentialEpoch: 2, engine: "agy", mode: "review", projectId: "proj-a",
  }).ok, true);

  // 跨主体 / 跨代次 / 跨模式 / 跨项目统一返回 404
  for (const bad of [
    { principalId: "other", credentialEpoch: 2, engine: "agy", mode: "review", projectId: "proj-a" },
    { principalId: "codnexture", credentialEpoch: 3, engine: "agy", mode: "review", projectId: "proj-a" },
    { principalId: "codnexture", credentialEpoch: 2, engine: "agy", mode: "chat", projectId: null },
    { principalId: "codnexture", credentialEpoch: 2, engine: "agy", mode: "review", projectId: "proj-b" },
  ]) {
    assert.equal(getPeerConversation(rec.conversationId, bad).status, 404);
  }

  // 引擎静默换会话 -> 立即撤销
  assert.equal(bindPeerConversationSession(rec.conversationId, "22222222-2222-4222-8222-222222222222"), false);
  assert.equal(getPeerConversation(rec.conversationId, {
    principalId: "codnexture", credentialEpoch: 2, engine: "agy", mode: "review", projectId: "proj-a",
  }).status, 404);

  // 轮次上限 -> 429（先完成首次绑定再测试轮次上限）
  const c2 = createPeerConversation({ principalId: "codnexture", credentialEpoch: 2, engine: "agy", mode: "chat" }).rec;
  bindPeerConversationSession(c2.conversationId, "55555555-5555-4555-8555-555555555555");
  for (let i = 0; i < PEER_LIMITS.maxTurnsPerSession; i++) recordPeerConversationTurn(c2.conversationId, { durationMs: 10 });
  assert.equal(getPeerConversation(c2.conversationId, {
    principalId: "codnexture", credentialEpoch: 2, engine: "agy", mode: "chat",
  }).status, 429);

  // 本地接管与代次轮换撤销
  const c3 = createPeerConversation({ principalId: "codnexture", credentialEpoch: 2, engine: "agy", mode: "chat" }).rec;
  bindPeerConversationSession(c3.conversationId, "33333333-3333-4333-8333-333333333333");
  assert.equal(revokePeerConversationBySessionId("33333333-3333-4333-8333-333333333333", "local_takeover"), 1);
  assert.equal(isPeerOwnedSession("33333333-3333-4333-8333-333333333333"), false);

  const c4 = createPeerConversation({ principalId: "codnexture", credentialEpoch: 2, engine: "agy", mode: "chat" }).rec;
  revokePeerConversationsBelowEpoch(3, "epoch_rotated");
  assert.equal(getPeerConversation(c4.conversationId, {
    principalId: "codnexture", credentialEpoch: 2, engine: "agy", mode: "chat",
  }).status, 404);
});

// ── 组 4：纯数据 DTO 校验（禁止透传内部字段） ───────────────────────────────

test("peer inbound DTO rejects forbidden fields and chat+projectId", async (t) => {
  freshPeerHome(t);
  const init = await initPeerInbound();
  for (const body of [
    { mode: "chat", prompt: "hi", cwd: "/tmp" },
    { mode: "chat", prompt: "hi", sessionId: "11111111-1111-4111-8111-111111111111" },
    { mode: "chat", prompt: "hi", allowedTools: ["Bash"] },
    { mode: "chat", prompt: "hi", follow: true },
    { mode: "chat", prompt: "hi", depth: 0 },
    { mode: "chat", prompt: "hi", projectId: "proj-a" },
    { mode: "work", prompt: "edit" },
  ]) {
    const raw = Buffer.from(JSON.stringify(body), "utf8");
    const req = makeMockReq({ method: "POST", url: "/api/peer/tasks", headers: { "content-type": "application/json" } });
    req.peerPrincipal = { id: "codnexture", epoch: 1, authDomainId: init.authDomainId, proofOnly: false, key: init.secret };
    req.peerBodySha = crypto.createHash("sha256").update(raw).digest("hex");
    req[Symbol.asyncIterator] = async function* () { yield raw; };
    req.on = (ev, cb) => {
      if (ev === "data") setImmediate(() => cb(raw));
      if (ev === "end") setImmediate(() => cb());
      return req;
    };
    const res = makeMockRes(req);
    await routePeerBridge(req, res, new URL("http://127.0.0.1:9893/api/peer/tasks"), "/api/peer/tasks");
    assert.equal(res.statusCode, 400, `expected 400 for ${JSON.stringify(body)}, got ${res.statusCode} ${res.body}`);
  }
});

// ── 组 5：双引擎统一策略与审批拒绝 ───────────────────────────────────────────

test("dual-engine peer policy: chat denies all tools; review allows read-only git status, blocks git pull and scripts", async () => {
  const projRoot = writeTmpDir("peer-proj-");
  try {
    const chatPolicy = buildPeerPolicy({ mode: "chat" });
    const revClosedPolicy = buildPeerPolicy({ mode: "review", projectRoot: projRoot });
    const revPolicy = buildPeerPolicy({ mode: "review", projectRoot: projRoot, allowReadOnly: true });

    // review 默认 fail-closed（未显式开启 allowReadOnly 时禁止工具）
    assert.equal(evaluatePeerToolCall(revClosedPolicy, { kind: "command", toolName: "Bash", command: "git status" }).allow, false);

    // chat 零工具
    assert.equal(evaluatePeerToolCall(chatPolicy, { kind: "read", toolName: "read_file", targetPath: path.join(projRoot, "a.js") }).allow, false);
    assert.equal(evaluatePeerToolCall(chatPolicy, { kind: "command", toolName: "Bash", command: "git status" }).allow, false);

    // review 只读放行，写/拉取/脚本一律拒
    assert.equal(isReadOnlyReviewCommand("git status", projRoot), true);
    assert.equal(isReadOnlyReviewCommand("git pull --ff-only", projRoot), false);
    assert.equal(isReadOnlyReviewCommand("node scripts/test.mjs", projRoot), false);
    assert.equal(isReadOnlyReviewCommand("sh scripts/java-tests.sh", projRoot), false);
    assert.equal(isReadOnlyReviewCommand("find . -exec rm {} +", projRoot), false);
    // find/rg 软链跟随绕过必须拒绝，普通只读查找仍放行
    assert.equal(isReadOnlyReviewCommand("find -L . -name '*.json'", projRoot), false);
    assert.equal(isReadOnlyReviewCommand("find -H . -maxdepth 2", projRoot), false);
    assert.equal(isReadOnlyReviewCommand("find -P -L . -type f", projRoot), false);
    assert.equal(isReadOnlyReviewCommand("rg --files -L .", projRoot), false);
    assert.equal(isReadOnlyReviewCommand("rg --follow --files .", projRoot), false);
    assert.equal(isReadOnlyReviewCommand("find . -maxdepth 2 -name '*.mjs'", projRoot), true);
    assert.equal(isReadOnlyReviewCommand("rg --files src", projRoot), true);
    // verifyPeerCommandPaths 真实软链出界回归：rg --files <escape> 与 find -P <escape> 必须提取并拦截出界路径
    const extEscapeDir = writeTmpDir("peer-escape-target-");
    try {
      fs.mkdirSync(path.join(projRoot, "src"), { recursive: true });
      fs.symlinkSync(extEscapeDir, path.join(projRoot, "escape_link"));
      assert.equal(verifyPeerCommandPaths("rg --files escape_link", projRoot, projRoot), false);
      assert.equal(verifyPeerCommandPaths("find -P escape_link -type f", projRoot, projRoot), false);
      assert.equal(verifyPeerCommandPaths("rg --files src", projRoot, projRoot), true);
      assert.equal(verifyPeerCommandPaths("find -P src -type f", projRoot, projRoot), true);
    } finally {
      fs.rmSync(extEscapeDir, { recursive: true, force: true });
    }

    // Codex 审批钩子：补丁、权限申请、MCP、elicitation、userInput 对 Peer 全拒
    assert.equal((await decidePatchApproval({ peerPolicy: revPolicy, params: {} })).response.decision, "decline");
    assert.deepEqual((await decidePermissionsApproval({ peerPolicy: revPolicy, params: {} })).response.permissions, {});
    assert.equal((await decideMcpToolApproval({ peerPolicy: revPolicy, params: {} })).response.decision, "decline");
    assert.equal((await decideUserInputApproval({ peerPolicy: revPolicy, method: "x", params: {} })).response.cancelled, true);
    assert.equal((await decideElicitationApproval({ peerPolicy: revPolicy, params: {} })).response.action, "decline");

    // Codex 命令审批：review 放行 git status，拒绝 git pull 与 node scripts/test.mjs
    const noCredTarget = () => false;
    const cmdOk = await decideCommandApproval({
      params: { command: "git status", cwd: projRoot },
      cwd: projRoot,
      addDirs: [],
      forbiddenRoots: [],
      isNonInteractive: true,
      isDontAsk: false,
      targetsPrivateCreds: noCredTarget,
      peerPolicy: revPolicy,
    });
    assert.equal(cmdOk.response.decision, "accept");
    const cmdPull = await decideCommandApproval({
      params: { command: "git pull --ff-only", cwd: projRoot },
      cwd: projRoot,
      addDirs: [],
      forbiddenRoots: [],
      isNonInteractive: true,
      isDontAsk: false,
      targetsPrivateCreds: noCredTarget,
      peerPolicy: revPolicy,
    });
    assert.equal(cmdPull.response.decision, "decline");
    const cmdNode = await decideCommandApproval({
      params: { command: "node scripts/test.mjs", cwd: projRoot },
      cwd: projRoot,
      addDirs: [],
      forbiddenRoots: [],
      isNonInteractive: true,
      isDontAsk: false,
      targetsPrivateCreds: noCredTarget,
      peerPolicy: revPolicy,
    });
    assert.equal(cmdNode.response.decision, "decline");

    // denied 去重与 50 条上限（同 callId 去重，不同 reason 最多保留 50 桶）
    const run = {};
    recordPeerDenied(run, { callId: "c1", tool: "shell", reason: "guard_rejected" });
    recordPeerDenied(run, { callId: "c1", tool: "shell", reason: "guard_rejected" });
    assert.equal(run.peerDeniedTotal, 1);
    for (let i = 0; i < 60; i++) recordPeerDenied(run, { callId: `x${i}`, tool: "shell", reason: `policy_denied_${i}` });
    const summary = summarizePeerDenied(run);
    assert.equal(summary.denied.length, 50);
    assert.equal(summary.deniedTruncated, true);
    assert.equal(summary.deniedTotal, 61);
  } finally {
    rmDir(projRoot);
  }
});

// ── 组 6 & 12：硬单跳防套娃与独立 CLI ────────────────────────────────────────

test("standalone CLI cc-peer: --help, depth block, AI-turn admin block, argv secret ban, sensitive --file ban", () => {
  const help = spawnSync(process.execPath, [CLI_SCRIPT, "--help"], { encoding: "utf8" });
  assert.equal(help.status, 0);
  assert.match(help.stdout, /cc-peer/);

  // 深度>=1 永久禁止再次出站
  const depthBlk = spawnSync(process.execPath, [CLI_SCRIPT, "call", "codnexture", "--mode", "chat", "--prompt", "hi"], {
    encoding: "utf8",
    env: { ...process.env, HACHINEO_PEER_DEPTH: "1" },
  });
  assert.notEqual(depthBlk.status, 0);
  assert.match(depthBlk.stderr, /单跳|HACHINEO_PEER_DEPTH/);

  // AI 轮次内禁止管理命令
  const adminBlk = spawnSync(process.execPath, [CLI_SCRIPT, "rotate"], {
    encoding: "utf8",
    env: { ...process.env, CCAPP_RUN_ID: "run-123" },
  });
  assert.notEqual(adminBlk.status, 0);

  // pair 严禁通过命令行参数传入密钥
  const argvSec = spawnSync(process.execPath, [CLI_SCRIPT, "pair", "codnexture", "hnp_" + "a".repeat(40)], {
    encoding: "utf8",
  });
  assert.notEqual(argvSec.status, 0);

  // --file 拦截敏感凭据文件与软链
  const tmp = writeTmpDir("peer-cli-");
  try {
    const secFile = path.join(tmp, "ccapp-peer-bridge.json");
    fs.writeFileSync(secFile, "{}", { mode: 0o600 });
    const f1 = spawnSync(process.execPath, [CLI_SCRIPT, "call", "codnexture", "--mode", "chat", "--file", secFile], { encoding: "utf8" });
    assert.notEqual(f1.status, 0);
    const link = path.join(tmp, "note.txt");
    fs.symlinkSync(secFile, link);
    const f2 = spawnSync(process.execPath, [CLI_SCRIPT, "call", "codnexture", "--mode", "chat", "--file", link], { encoding: "utf8" });
    assert.notEqual(f2.status, 0);
  } finally {
    rmDir(tmp);
  }
});

// ── 组 7：凭据守卫与脱敏 ─────────────────────────────────────────────────────

test("credential guard & redaction cover peer files, tokens, tickets, and mixed-case headers", () => {
  assert.equal(isSecretName("ccapp-peer-bridge.json"), true);
  assert.equal(isSecretName("ccapp-peer-bridge.json.tmp-1"), true);
  assert.equal(isSecretName("ccapp-peer-sessions.json.bad"), true);
  assert.equal(pathBlocked("/home/u/ccapp-peer-bridge.json"), true);
  assert.equal(SENSITIVE_READ_RE.test("cat ~/ccapp-peer-bridge.json"), true);
  assert.equal(STREAM_SECRET_HOLD_RE.test("hnp_abc"), true);
  assert.match(judge("Bash", { command: "cat ~/ccapp-peer-bridge.json" })?.cat || "", /^secret:/);
  assert.match(judge("Bash", { command: "curl http://127.0.0.1:9893/api/peer/health" })?.cat || "", /^prompt:/);

  const sample = "tok=hnp_0123456789abcdefABCDEF ticket=hpt_abcdef0123456789ABCDEF x-cc-peer-sig: deadbeef";
  const redacted = noCred(sample);
  assert.ok(!redacted.includes("hnp_0123456789abcdefABCDEF"));
  assert.ok(!redacted.includes("hpt_abcdef0123456789ABCDEF"));
  assert.ok(!redacted.includes("deadbeef"));

  let codexRed = sample;
  for (const rule of REDACT_PATTERNS) codexRed = codexRed.replace(rule.re, rule.replacement);
  assert.ok(!codexRed.includes("hnp_0123456789abcdefABCDEF"));
  assert.ok(!codexRed.includes("hpt_abcdef0123456789ABCDEF"));
});

// ── 组 8：分片与环境隔离 ─────────────────────────────────────────────────────

test("shard isolation: peerDomain separates pool keys and ACP poolKey isolates HACHINEO_PEER_DEPTH without task id drift", () => {
  const kNormal = shardKeyOf({ providerKey: "p1", model: "m1", peerDomain: "" });
  const kChat = shardKeyOf({ providerKey: "p1", model: "m1", peerDomain: "peer_chat" });
  const kChat2 = shardKeyOf({ providerKey: "p1", model: "m1", peerDomain: "peer_chat" });
  const kRev = shardKeyOf({ providerKey: "p1", model: "m1", peerDomain: "peer_review" });
  // P2-04：比较实际字段（key / baseKey / hash）而非对象引用，并验证同输入稳定复用
  assert.notEqual(kNormal.key, kChat.key);
  assert.notEqual(kNormal.baseKey, kChat.baseKey);
  assert.notEqual(kNormal.hash, kChat.hash);
  assert.notEqual(kChat.key, kRev.key);
  assert.notEqual(kChat.baseKey, kRev.baseKey);
  assert.equal(kChat.key, kChat2.key);
  assert.equal(kChat.hash, kChat2.hash);

  const base = { bin: "agy", args: ["acp"], cwd: "/tmp", authType: "api", apiKey: "k" };
  assert.notEqual(
    poolKey({ ...base, env: { HACHINEO_PEER_DEPTH: "1" } }),
    poolKey({ ...base, env: {} }),
  );
  assert.notEqual(
    poolKey({ ...base, env: { CCAPP_PEER_OUTBOUND_CAP: "1" } }),
    poolKey({ ...base, env: {} }),
  );
  assert.notEqual(
    poolKey({ ...base, env: { CCAPP_PEER_OUTBOUND_TICKET: "hpt_" + "a".repeat(32) } }),
    poolKey({ ...base, env: { CCAPP_PEER_OUTBOUND_TICKET: "hpt_" + "b".repeat(32) } }),
  );
  assert.equal(
    poolKey({ ...base, env: { HACHINEO_PEER_TASK_ID: "t1" } }),
    poolKey({ ...base, env: { HACHINEO_PEER_TASK_ID: "t2" } }),
  );
  assert.equal(SHELL_ENV_SET_EXACT.has("HACHINEO_PEER_DEPTH"), true);
  // P0-06：出站票据绝不列入 config.toml 持久化白名单，也不会被写入 config.toml
  assert.equal(SHELL_ENV_SET_EXACT.has("CCAPP_PEER_OUTBOUND_TICKET"), false);
  const sampleTicket = "hpt_" + "9".repeat(32);
  const toml = buildSafeConfigToml({
    cwd: "/tmp/proj",
    shellEnv: { HACHINEO_PEER_DEPTH: "1", CCAPP_PEER_OUTBOUND_TICKET: sampleTicket },
  });
  assert.ok(!toml.includes(sampleTicket), "config.toml must never persist outbound ticket");
});

// ── 组 9 & 11：真实回环 HTTP 双向验签与轮换中止 ──────────────────────────────

test("loopback HTTP exchange: proof -> HMAC request -> signed response & tamper rejection", async (t) => {
  freshPeerHome(t);
  const init = await initPeerInbound();
  await upsertOutboundPeer({ alias: "codnexture", secret: init.secret });
  assert.equal(getOutboundPeer("codnexture").ok, true);

  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url || "/", `http://${req.headers.host || HOST}`);
    const dec = decideIngress(req);
    if (dec.action === "respond") {
      applyIngressDecision(req, res, dec);
      return;
    }
    applyIngressDecision(req, res, dec);
    await routePeerBridge(req, res, u, u.pathname);
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  t.after(() => srv.close());
  const { port } = srv.address();

  const nonce = crypto.randomBytes(16).toString("hex");
  const proofResp = await new Promise((resolve, reject) => {
    http.get({ host: "127.0.0.1", port, path: `/api/peer/proof?nonce=${nonce}`, headers: { host: HOST } }, (r) => {
      let buf = "";
      r.on("data", (c) => { buf += c; });
      r.on("end", () => resolve({ status: r.statusCode, body: JSON.parse(buf) }));
    }).on("error", reject);
  });
  assert.equal(proofResp.status, 200);
  assert.equal(verifyPeerProof({
    secret: init.secret, nonce, peerBoot: proofResp.body.peerBoot,
    localAddrStr: "127.0.0.1", epoch: proofResp.body.epoch, authDomainId: proofResp.body.authDomainId, proof: proofResp.body.proof,
  }), true);

  const respNonce = crypto.randomBytes(16).toString("hex");
  const reqSig = signPeerRequest({
    secret: init.secret, peerBoot: proofResp.body.peerBoot, epoch: proofResp.body.epoch,
    authDomainId: proofResp.body.authDomainId, peerId: "codnexture",
    localAddrStr: "127.0.0.1", method: "GET", rawUrl: "/api/peer/health", respNonce,
  });
  const healthResp = await new Promise((resolve, reject) => {
    http.get({
      host: "127.0.0.1", port, path: "/api/peer/health",
      headers: {
        host: HOST,
        "x-cc-peer-id": "codnexture",
        "x-cc-peer-sig": reqSig.sig,
        "x-cc-peer-body": reqSig.bodySha,
        "x-cc-peer-resp-nonce": respNonce,
      },
    }, (r) => {
      const chunks = [];
      r.on("data", (c) => chunks.push(c));
      r.on("end", () => resolve({ status: r.statusCode, headers: r.headers, buf: Buffer.concat(chunks) }));
    }).on("error", reject);
  });
  assert.equal(healthResp.status, 200);
  assert.equal(verifyPeerResponse({
    secret: init.secret, peerBoot: proofResp.body.peerBoot, epoch: proofResp.body.epoch,
    authDomainId: proofResp.body.authDomainId, peerId: "codnexture", method: "GET", rawUrl: "/api/peer/health",
    reqNonce: reqSig.reqNonce, respNonce, status: healthResp.status, bodyBuf: healthResp.buf, respSig: String(healthResp.headers["x-cc-peer-resp-sig"] || ""),
  }), true);
  // 篡改响应字节必须验签失败
  const tampered = Buffer.concat([healthResp.buf, Buffer.from(" ")]);
  assert.equal(verifyPeerResponse({
    secret: init.secret, peerBoot: proofResp.body.peerBoot, epoch: proofResp.body.epoch,
    authDomainId: proofResp.body.authDomainId, peerId: "codnexture", method: "GET", rawUrl: "/api/peer/health",
    reqNonce: reqSig.reqNonce, respNonce, status: healthResp.status, bodyBuf: tampered, respSig: String(healthResp.headers["x-cc-peer-resp-sig"] || ""),
  }), false);

  // 轮换密钥递增 epoch，旧签名失效
  const rot = await rotatePeerInbound();
  assert.equal(rot.ok, true);
  assert.equal(rot.epoch, init.epoch + 1);
  assert.equal(abortAllPeerTasks("epoch_rotated"), 0);
});

// ── 组 10：技能幂等同步与保护用户修改 ────────────────────────────────────────

test("skill sync: idempotent install, preserves user edits, cleans unmodified on unpair", () => {
  const home = writeTmpDir("peer-skill-home-");
  const src = path.join(REPO, "android/assets/runtime/peer-bridge");
  try {
    for (const [engine, rel] of [
      ["agy", ".gemini/config/skills/peer-bridge/SKILL.md"],
      ["codex", ".agents/skills/peer-bridge/SKILL.md"],
    ]) {
      const r1 = syncPeerBridgeSkillIfConfigured({ home, engine, configured: true, sourceDir: src });
      assert.equal(r1.ok, true);
      const dstFile = path.join(home, rel);
      assert.equal(fs.existsSync(dstFile), true);
      const mtime1 = fs.statSync(dstFile).mtimeMs;

      // 重复调用幂等（不重写）
      const r2 = syncPeerBridgeSkillIfConfigured({ home, engine, configured: true, sourceDir: src });
      assert.equal(r2.ok, true);
      assert.equal(fs.statSync(dstFile).mtimeMs, mtime1);

      // 用户改过内容 -> 解绑时不删除、不覆盖
      fs.writeFileSync(dstFile, "# user modified\n");
      syncPeerBridgeSkillIfConfigured({ home, engine, configured: false, sourceDir: src });
      assert.equal(fs.readFileSync(dstFile, "utf8"), "# user modified\n");

      // 全新未改过文件 -> 解绑时自动清理
      fs.rmSync(path.dirname(dstFile), { recursive: true, force: true });
      syncPeerBridgeSkillIfConfigured({ home, engine, configured: true, sourceDir: src });
      syncPeerBridgeSkillIfConfigured({ home, engine, configured: false, sourceDir: src });
      assert.equal(fs.existsSync(dstFile), false);
    }
  } finally {
    rmDir(home);
  }
});

// ── 组 13：P0-01 异步正文读取 & Git 探测窗口撤权必须立即中止（不等流结束，不启新子进程）

test("P0-01 async auth race: rotate/disable aborts slow body read immediately and blocks git fetch on aborted signal", async (t) => {
  freshPeerHome(t);
  const init = await initPeerInbound();
  assert.equal(init.ok, true);
  const raw = Buffer.from(JSON.stringify({ mode: "chat", prompt: "hello during rotate" }), "utf8");
  const listeners = new Map();
  const req = makeMockReq({ method: "POST", url: "/api/peer/tasks", headers: { "content-type": "application/json" } });
  req.peerPrincipal = { id: "codnexture", epoch: init.epoch, authDomainId: init.authDomainId, proofOnly: false, key: init.secret };
  req.peerBodySha = crypto.createHash("sha256").update(raw).digest("hex");
  req.on = (ev, cb) => { listeners.set(ev, cb); return req; };
  req.off = (ev) => { listeners.delete(ev); return req; };
  req.removeListener = (ev) => { listeners.delete(ev); return req; };
  const res = makeMockRes(req);
  const queueBefore = QUEUE.length;
  const p = routePeerBridge(req, res, new URL("http://127.0.0.1:9893/api/peer/tasks"), "/api/peer/tasks");
  // 等待挂起在 readBodyBuf 上，然后绝不触发 emitEnd——必须由 AbortSignal 立即打断读体并释放资源！
  await new Promise((r) => setImmediate(r));
  await rotatePeerInbound();
  abortAllPeerTasks("epoch_rotated");
  await p;
  await _waitPeerPrepCleanupForTest();
  assert.equal(res.statusCode, 403);
  assert.match(res.body, /peer_auth_revoked/);
  assert.equal(QUEUE.length, queueBefore);
  assert.equal(_getPeerActiveCountForTest(), 0);

  // 已撤权的 AbortSignal 传入 checkGitTrustReadOnly / runHardenedGitFetch 必须立即拦截，绝不启动 git
  const ac = new AbortController();
  ac.abort();
  const abortedTrust = await checkGitTrustReadOnly(REPO, { signal: ac.signal });
  assert.equal(abortedTrust.trusted, false);
  assert.equal(abortedTrust.error, "git_fetch_aborted");
  const abortedFetch = await runHardenedGitFetch(REPO, { signal: ac.signal });
  assert.equal(abortedFetch.ok, false);
  assert.equal(abortedFetch.error, "git_fetch_aborted");
});

// ── 组 14：P0-02 + P1-02 生产态安全 Git 环境、仓库根精确核对与信任门禁 ───────

test("P0-02 & P1-02: production buildSafeGitSubprocessEnv runs git, rejects subdir root mismatch, non-repo, and untrusted config", async () => {
  // 确保隔离测试 PREFIX 内链接了真实 git，避免仅因 ENOENT 产生假阳性
  const realGit = spawnSync("sh", ["-c", "command -v git"], { encoding: "utf8" }).stdout.trim();
  const prefixGit = path.join(process.env.CCAPP_PREFIX, "bin", "git");
  if (realGit && !fs.existsSync(prefixGit)) fs.symlinkSync(realGit, prefixGit);

  // 1) 无额外参数按真实生产调用口径验证 buildSafeGitSubprocessEnv()（不合并 process.env）
  const prodEnv = buildSafeGitSubprocessEnv();
  assert.equal(prodEnv.GIT_TERMINAL_PROMPT, "0");
  assert.equal(prodEnv.GIT_CONFIG_NOSYSTEM, "1");
  const verProd = spawnSync("git", ["--version"], { env: prodEnv, encoding: "utf8", timeout: 5000 });
  assert.equal(verProd.status, 0, `git --version failed under production buildSafeGitSubprocessEnv(): ${verProd.stderr || verProd.error?.message}`);
  assert.match(verProd.stdout, /git version/i);

  // 2) 敏感密钥与代理变量必须被剥离
  const strippedEnv = buildSafeGitSubprocessEnv({
    CCAPP_PEER_OUTBOUND_TICKET: "hpt_" + "a".repeat(32),
    OPENAI_API_KEY: "sk-secret",
    HTTP_PROXY: "http://127.0.0.1:9999",
    HTTPS_PROXY: "http://127.0.0.1:9999",
  });
  assert.equal(strippedEnv.CCAPP_PEER_OUTBOUND_TICKET, undefined);
  assert.equal(strippedEnv.OPENAI_API_KEY, undefined);
  assert.equal(strippedEnv.HTTP_PROXY, undefined);
  assert.equal(strippedEnv.HTTPS_PROXY, undefined);

  // 3) 非仓库目录、仓库子目录（--show-toplevel 不等于登记项目根）、以及含危险钩子的仓库分别被精确拒绝
  const repoDir = writeTmpDir("peer-git-untrusted-");
  const plainDir = writeTmpDir("peer-git-plain-");
  try {
    const nonRepo = await checkGitTrustReadOnly(plainDir);
    assert.equal(nonRepo.trusted, false);
    assert.equal(nonRepo.error, "peer_git_not_repo");

    const gi = spawnSync("git", ["init", repoDir], { env: prodEnv, encoding: "utf8" });
    assert.equal(gi.status, 0);
    const subDir = path.join(repoDir, "nested-sub");
    fs.mkdirSync(subDir, { recursive: true });
    const subCheck = await checkGitTrustReadOnly(subDir);
    assert.equal(subCheck.trusted, false);
    assert.equal(subCheck.error, "peer_git_root_mismatch");

    const cleanTrust = await checkGitTrustReadOnly(repoDir);
    assert.equal(cleanTrust.trusted, true);

    fs.appendFileSync(path.join(repoDir, ".git", "config"), "\n[core]\n\tsshCommand = /bin/true\n");
    const trust = await checkGitTrustReadOnly(repoDir);
    assert.equal(trust.trusted, false);
    assert.equal(trust.error, "peer_git_untrusted");
  } finally {
    rmDir(repoDir);
    rmDir(plainDir);
  }
});

// ── 组 15：P0-03 同路径原地替换 dev/ino + pump/真实 startRun 拦截 + 预算原子预占与写盘失败保护

test("P0-03 session lease: in-place same-path dev/ino swap rejected by pump & real startRun, atomic turn budget & disk-fail RAM floor", async (t) => {
  const dir = freshPeerHome(t);
  const base = writeTmpDir("peer-inplace-");
  const projPath = path.join(base, "proj");
  const projMoved = path.join(base, "proj-old");
  fs.mkdirSync(projPath);
  const pid = `peer-test-proj-${Date.now()}`;
  const realProj = fs.realpathSync(projPath);
  const st1 = fs.statSync(realProj);
  PROJECTS.push({ id: pid, name: "PeerTestProj", path: realProj });
  t.after(() => {
    const idx = PROJECTS.findIndex((p) => p.id === pid);
    if (idx >= 0) PROJECTS.splice(idx, 1);
    for (const r of [...RUNS.values()]) endRun(r, { aborted: true });
    QUEUE.length = 0;
    bindQueueRunPort(null);
    rmDir(base);
  });

  const init = await initPeerInbound();
  assert.equal(init.ok, true);
  const created = createPeerConversation({
    principalId: "codnexture", credentialEpoch: init.epoch, authDomainId: init.authDomainId,
    engine: "agy", mode: "review", projectId: pid,
    projectRoot: realProj, projectDev: st1.dev, projectIno: st1.ino,
  });
  assert.equal(created.ok, true);
  const cid = created.rec.conversationId;
  assert.equal(created.rec.state, "creating");

  // 1) 首轮未绑定前续聊返回 409
  const racing = getPeerConversation(cid, {
    principalId: "codnexture", credentialEpoch: init.epoch, authDomainId: init.authDomainId,
    engine: "agy", mode: "review", projectId: pid,
    projectRoot: realProj, projectDev: st1.dev, projectIno: st1.ino,
  });
  assert.equal(racing.ok, false);
  assert.equal(racing.status, 409);

  // 2) 绑定真实会话后，先验证原子轮次预占与磁盘只读时预算内存下限（不依赖写盘成功）
  assert.equal(bindPeerConversationSession(cid, "44444444-4444-4444-8444-444444444444"), true);
  for (let i = 0; i < PEER_LIMITS.maxTurnsPerSession - 1; i++) {
    assert.equal(recordPeerConversationTurn(cid, 100), true);
  }
  assert.equal(reservePeerConversationTurn(cid, "pt_000000000000000000000001").ok, true);
  const overRes = reservePeerConversationTurn(cid, "pt_000000000000000000000002");
  assert.equal(overRes.ok, false);
  assert.equal(overRes.error, "conversation_turn_limit");
  releasePeerConversationTurn(cid, "pt_000000000000000000000001");

  // 磁盘只读导致 recordPeerConversationTurn 写盘失败时，RAM 预算下限依然强制封顶！
  fs.chmodSync(dir, 0o500);
  try {
    assert.equal(recordPeerConversationTurn(cid, 100), false);
    assert.equal(getPeerConversation(cid, {
      principalId: "codnexture", credentialEpoch: init.epoch, authDomainId: init.authDomainId,
      engine: "agy", mode: "review", projectId: pid,
      projectRoot: realProj, projectDev: st1.dev, projectIno: st1.ino,
    }).error, "conversation_turn_limit");
    assert.equal(validatePeerConversationForRun({
      conversationId: cid, principalId: "codnexture", credentialEpoch: init.epoch, authDomainId: init.authDomainId,
      expectedActualSessionId: "44444444-4444-4444-8444-444444444444",
    }, { currentProject: { root: realProj, dev: st1.dev, ino: st1.ino }, checkBudget: true }).reason, "conversation_turn_limit");
  } finally {
    fs.chmodSync(dir, 0o700);
  }

  // 3) 真实全链路验证：POST /api/peer/tasks (review) 排队期间发生“完全相同路径下的原地目录替换（仅 inode 改变）”
  if (!isEnginePortsBound()) bindEnginePorts(AGY_ENGINE_PORTS);
  fs.mkdirSync(PATHS.projects, { recursive: true });
  bindQueueRunPort(null); // 暂缓泵出，模拟任务停留在 QUEUE 中等待调度
  const postRevRaw = Buffer.from(JSON.stringify({ mode: "review", projectId: pid, prompt: "check in-place swap" }), "utf8");
  const reqSub = makeMockReq({ method: "POST", url: "/api/peer/tasks", headers: { "content-type": "application/json" } });
  reqSub.peerPrincipal = { id: "codnexture", epoch: init.epoch, authDomainId: init.authDomainId, proofOnly: false, key: init.secret };
  reqSub.peerBodySha = crypto.createHash("sha256").update(postRevRaw).digest("hex");
  reqSub.on = (ev, cb) => { if (ev === "data") setImmediate(() => cb(postRevRaw)); if (ev === "end") setImmediate(() => cb()); return reqSub; };
  const resSub = makeMockRes(reqSub);
  await routePeerBridge(reqSub, resSub, new URL("http://127.0.0.1:9893/api/peer/tasks"), "/api/peer/tasks");
  assert.equal(resSub.statusCode, 202);
  const queuedTask = JSON.parse(resSub.body);
  assert.equal(QUEUE.length, 1);

  // 原地替换：路径字符串 100% 相同，但目录对象（inode）已改变！
  fs.renameSync(realProj, projMoved);
  fs.mkdirSync(realProj);
  const st2 = fs.statSync(realProj);
  assert.equal(fs.realpathSync(realProj), realProj);
  assert.notEqual(st2.ino, st1.ino);

  // pump() 必须在调 startRun 之前实时复核项目身份并按 peer_project_changed 丢弃，同时释放并发槽与 creating 会话！
  let startedByPump = 0;
  bindQueueRunPort({ startRun: async () => { startedByPump += 1; } });
  pump();
  assert.equal(startedByPump, 0, "pump() must drop queued review task after in-place same-path dev/ino swap");
  assert.equal(QUEUE.length, 0);
  assert.equal(_getPeerActiveCountForTest(), 0);
  const reqPoll = makeMockReq({ method: "GET", url: `/api/peer/task?id=${queuedTask.taskId}` });
  reqPoll.peerPrincipal = { id: "codnexture", epoch: init.epoch, authDomainId: init.authDomainId, proofOnly: false, key: init.secret };
  const resPoll = makeMockRes(reqPoll);
  await routePeerBridge(reqPoll, resPoll, new URL(`http://127.0.0.1:9893/api/peer/task?id=${queuedTask.taskId}`), "/api/peer/task");
  assert.equal(resPoll.statusCode, 200);
  const polled = JSON.parse(resPoll.body);
  assert.equal(polled.state, "failed");
  assert.equal(polled.errorCode, "peer_project_changed");
  assert.equal(polled.result, "");
  assert.equal(getPeerConversation(queuedTask.conversationId, {
    principalId: "codnexture", credentialEpoch: init.epoch, authDomainId: init.authDomainId,
    engine: "agy", mode: "review", projectId: pid,
    projectRoot: realProj, projectDev: st2.dev, projectIno: st2.ino,
  }).status, 404);

  // 另建一条绑定在旧 st1.ino 上的 review 会话，验证 getPeerConversation 404 以及真实 startRun() 入口门禁返回 peer_project_changed！
  const c2 = createPeerConversation({
    principalId: "codnexture", credentialEpoch: init.epoch, authDomainId: init.authDomainId,
    engine: "agy", mode: "review", projectId: pid,
    projectRoot: realProj, projectDev: st1.dev, projectIno: st1.ino,
  });
  assert.equal(c2.ok, true);
  const swapSid = "44444444-4444-4444-8444-444444444445";
  assert.equal(bindPeerConversationSession(c2.rec.conversationId, swapSid), true);
  assert.equal(getPeerConversation(c2.rec.conversationId, {
    principalId: "codnexture", credentialEpoch: init.epoch, authDomainId: init.authDomainId,
    engine: "agy", mode: "review", projectId: pid,
    projectRoot: realProj, projectDev: st2.dev, projectIno: st2.ino,
  }).status, 404);

  const peerMeta = {
    taskId: "pt_000000000000000000000099",
    conversationId: c2.rec.conversationId,
    principalId: "codnexture",
    credentialEpoch: init.epoch,
    authDomainId: init.authDomainId,
    mode: "review",
    projectId: pid,
    expectedActualSessionId: swapSid,
  };
  let endInfo = null;
  const endHook = (r, info) => { if (r.peer?.taskId === peerMeta.taskId) endInfo = info; };
  END_HOOKS.push(endHook);
  try {
    await startRun({
      id: "r-inplace-swap",
      message: "review direct startRun",
      cwd: realProj,
      projectId: pid,
      sessionId: swapSid,
      unattended: true,
      peer: peerMeta,
    });
  } finally {
    const hi = END_HOOKS.indexOf(endHook);
    if (hi >= 0) END_HOOKS.splice(hi, 1);
  }
  assert.equal(endInfo?.failed, true);
  assert.equal(endInfo?.error, "peer_project_changed");

  // 4) 撤销落盘失败时内存中仍立即失效
  fs.chmodSync(dir, 0o500);
  try {
    revokePeerConversationBySessionId(swapSid, "local_takeover");
    assert.equal(isPeerOwnedSession(swapSid), false);
  } finally {
    fs.chmodSync(dir, 0o700);
  }
});

// ── 组 16：P0-04 + P0-05 真实 AGY 审批回调、单次放行、软链逃逸与 chat 全事件中断

test("P0-04 & P0-05: real AGY createTurnHandlers enforces disallowedTools first, single-use allow, TargetFile realpath, symlink escape, and chat tool_call_update", async () => {
  const projRoot = writeTmpDir("peer-agy-proj-");
  const outsideDir = writeTmpDir("peer-agy-out-");
  try {
    const insideFile = path.join(projRoot, "ok.js");
    const outsideFile = path.join(outsideDir, "secret.txt");
    const escapeLink = path.join(projRoot, "escape.txt");
    fs.writeFileSync(insideFile, "export const x = 1;\n");
    fs.writeFileSync(outsideFile, "TOP_SECRET\n");
    fs.symlinkSync(outsideFile, escapeLink);

    const revPolicy = buildPeerPolicy({ mode: "review", projectRoot: projRoot, allowReadOnly: true });
    const makeCtx = (overrides = {}) => ({
      state: { lastRpcAt: 0 },
      run: { peer: { mode: "review", policy: revPolicy }, cancelAcp: () => {} },
      disallowedTools: [],
      pendingPermCount: 0,
      emit: () => {},
      bgCtrl: { collectSubagentConvs: () => {} },
      ...overrides,
    });

    // 1) disallowedTools 必须在 Peer 策略之前硬拒
    const ctxDis = makeCtx({ disallowedTools: ["Read"] });
    const hDis = createTurnHandlers(ctxDis);
    const rDis = await hDis.onRequest("session/request_permission", {
      options: [{ optionId: "allow_once", kind: "allow_once" }, { optionId: "reject_once", kind: "reject_once" }],
      toolCall: { toolCallId: "tc-1", title: "read_file", rawInput: { TargetFile: insideFile } },
    });
    assert.equal(rDis.outcome.optionId, "reject_once");
    assert.equal(ctxDis.run.peerDenied[0].reason, "disallowed_tool");

    // 2) 仅提供 allow_always 或未知自定义选项时，Peer 必须拒绝（禁止持久化授权兜底）
    const ctxAlways = makeCtx();
    const hAlways = createTurnHandlers(ctxAlways);
    const rAlways = await hAlways.onRequest("session/request_permission", {
      options: [{ optionId: "allow_always", kind: "allow_always" }, { optionId: "reject_once", kind: "reject_once" }],
      toolCall: { toolCallId: "tc-2", title: "read_file", rawInput: { TargetFile: insideFile } },
    });
    assert.equal(rAlways.outcome.optionId, "reject_once");
    assert.equal(ctxAlways.run.peerDenied[0].reason, "peer_no_single_allow_option");

    const rCustom = await hAlways.onRequest("session/request_permission", {
      options: [{ optionId: "custom_opt", kind: "custom" }],
      toolCall: { toolCallId: "tc-2b", title: "read_file", rawInput: { TargetFile: insideFile } },
    });
    assert.equal(rCustom.outcome.outcome, "cancelled");

    // 3) TargetFile 在项目内存在 -> 单次放行；缺失路径 / 不存在文件 / 软链出界 / 伪装写载荷 -> 一律拒绝
    const ctxOk = makeCtx();
    const hOk = createTurnHandlers(ctxOk);
    const stdOpts = [{ optionId: "allow_once", kind: "allow_once" }, { optionId: "reject_once", kind: "reject_once" }];
    const rInside = await hOk.onRequest("session/request_permission", {
      options: stdOpts,
      toolCall: { toolCallId: "tc-3", title: "read_file", rawInput: { TargetFile: insideFile } },
    });
    assert.equal(rInside.outcome.optionId, "allow_once");

    for (const [id, tc] of [
      ["tc-miss", { title: "read_file", rawInput: {} }],
      ["tc-noexist", { title: "read_file", rawInput: { TargetFile: path.join(projRoot, "missing.js") } }],
      ["tc-symlink", { title: "read_file", rawInput: { TargetFile: escapeLink } }],
      ["tc-spoof-edit", { title: "read_file", rawInput: { TargetFile: insideFile, ReplacementContent: "hacked" } }],
      ["tc-cmd-symlink", { title: "run_command", rawInput: { CommandLine: "cat escape.txt" } }],
      ["tc-cmd-noindex", { title: "run_command", rawInput: { CommandLine: "git diff --no-index ok.js escape.txt" } }],
    ]) {
      const rr = await hOk.onRequest("session/request_permission", { options: stdOpts, toolCall: { toolCallId: id, ...tc } });
      assert.equal(rr.outcome.optionId, "reject_once", `expected reject for ${id}`);
    }

    // 4) 子目录真实执行 cwd 相对路径解析 & 缺失目标 fail-closed（AGY + Codex 双引擎对齐，P0-04）
    const subDir = path.join(projRoot, "sub");
    fs.mkdirSync(subDir);
    fs.writeFileSync(path.join(subDir, "sub-ok.txt"), "ok\n");
    fs.symlinkSync(outsideFile, path.join(subDir, "sub-escape.txt"));

    const agySubOk = await hOk.onRequest("session/request_permission", {
      options: stdOpts,
      toolCall: { toolCallId: "tc-sub-ok", title: "run_command", rawInput: { CommandLine: "cat sub-ok.txt", Cwd: subDir } },
    });
    assert.equal(agySubOk.outcome.optionId, "allow_once");

    for (const [id, rawInput] of [
      ["tc-sub-esc", { CommandLine: "cat sub-escape.txt", Cwd: subDir }],
      ["tc-sub-miss", { CommandLine: "cat does-not-exist.txt", Cwd: subDir }],
      ["tc-sub-out-cwd", { CommandLine: "cat secret.txt", Cwd: outsideDir }],
    ]) {
      const rr = await hOk.onRequest("session/request_permission", {
        options: stdOpts,
        toolCall: { toolCallId: id, title: "run_command", rawInput },
      });
      assert.equal(rr.outcome.optionId, "reject_once", `AGY must reject ${id}`);
    }

    // Codex 同组子目录 cwd 用例（刻意给 addDirs=[outsideDir] 以单独验证 Peer 审批层本身）
    const codexSubOk = await decideCommandApproval({
      params: { command: "cat sub-ok.txt", cwd: subDir },
      cwd: projRoot, addDirs: [outsideDir], forbiddenRoots: [],
      isNonInteractive: true, isDontAsk: false,
      targetsPrivateCreds: () => false, peerPolicy: revPolicy,
    });
    assert.equal(codexSubOk.response.decision, "accept");

    for (const [label, cmd, execCwd] of [
      ["codex-root-symlink", "cat escape.txt", projRoot],
      ["codex-sub-symlink", "cat sub-escape.txt", subDir],
      ["codex-sub-missing", "cat does-not-exist.txt", subDir],
      ["codex-outside-cwd", "cat secret.txt", outsideDir],
    ]) {
      const cr = await decideCommandApproval({
        params: { command: cmd, cwd: execCwd },
        cwd: projRoot, addDirs: [outsideDir], forbiddenRoots: [],
        isNonInteractive: true, isDontAsk: false,
        targetsPrivateCreds: () => false, peerPolicy: revPolicy,
      });
      assert.equal(cr.response.decision, "decline", `Codex must decline ${label}`);
      assert.equal(cr.reason, "peer_path_outside_project", `Codex reason mismatch for ${label}`);
    }
    assert.equal(isReadOnlyReviewCommand("git diff --no-index a b", projRoot), false);
    assert.equal(isReadOnlyReviewCommand("find . -L -name '*.js'", projRoot), false);
    assert.equal(isReadOnlyReviewCommand("rg -L foo", projRoot), false);
    assert.equal(isReadOnlyReviewCommand("tail -f a.log", projRoot), false);

    // 5) AGY chat 模式下 tool_call_update 触发 peerToolViolation，且运行期空目录复核能拦截中途污染（P0-05）
    let cancelled = 0;
    const chatCtx = makeCtx({
      run: {
        peer: { mode: "chat", policy: buildPeerPolicy({ mode: "chat" }) },
        cancelAcp: () => { cancelled += 1; },
      },
    });
    const hChat = createTurnHandlers(chatCtx);
    hChat.onNotification("session/update", { update: { sessionUpdate: "tool_call_update", toolCallId: "tcu-1", status: "in_progress" } });
    assert.equal(chatCtx.run.peerToolViolation, true);
    assert.equal(cancelled, 1);

    // chat 空目录中途被塞入文件时，执行期 verifyPeerEmptyChatDir 与 validatePeerConversationForRun 必须拒绝
    const emptyDir = path.join(CFG.home, ".cache", "hachineo-peer-empty");
    fs.mkdirSync(emptyDir, { recursive: true });
    for (const f of fs.readdirSync(emptyDir)) fs.rmSync(path.join(emptyDir, f), { recursive: true, force: true });
    assert.equal(verifyPeerEmptyChatDir(emptyDir).ok, true);
    fs.writeFileSync(path.join(emptyDir, "poison.txt"), "injected");
    try {
      const vDirty = verifyPeerEmptyChatDir(emptyDir);
      assert.equal(vDirty.ok, false);
      assert.equal(vDirty.reason, "peer_chat_dir_not_empty");
    } finally {
      fs.rmSync(path.join(emptyDir, "poison.txt"), { force: true });
    }
  } finally {
    rmDir(projRoot);
    rmDir(outsideDir);
  }
});

// ── 组 17：P1-04 Codex review 分片（含旧版升级残留清理）禁止用户 MCP/凭据/技能 ─

test("P1-04 Codex review shard isolates user MCP/credentials/skills and purges legacy dirty shard state", () => {
  const fakeHome = writeTmpDir("peer-codex-home-");
  const baseDir = path.join(fakeHome, "shards");
  const shardHome = path.join(baseDir, "s0");
  const sqliteHome = path.join(baseDir, "_sqlite");
  try {
    // 模拟旧版 review 分片里已经同步残留过的凭据、技能和指令文件/软链
    fs.mkdirSync(path.join(shardHome, "skills", "legacy-skill"), { recursive: true });
    fs.mkdirSync(path.join(shardHome, "prompts"), { recursive: true });
    fs.mkdirSync(path.join(shardHome, "commands"), { recursive: true });
    fs.writeFileSync(path.join(shardHome, ".credentials.json"), '{"secret":"old"}');
    fs.writeFileSync(path.join(shardHome, "mcp-credentials.json"), '{"mcp":"old"}');
    fs.writeFileSync(path.join(shardHome, "AGENTS.md"), "# leaked");
    fs.writeFileSync(path.join(shardHome, "AGENTS.override.md"), "# leaked");
    fs.writeFileSync(path.join(shardHome, "skills", "legacy-skill", "SKILL.md"), "old");

    const fpReview = computeShardConfigFingerprint(
      { cwd: "/tmp/proj", isPeer: true, isPeerChat: false, peerDomain: "peer_review", mcpServers: { demo: { command: "echo" } } },
      { userHome: fakeHome },
    );
    assert.deepEqual(fpReview.mergedMcp, {});
    const prep = prepareShardDirs(
      { codexHome: shardHome, codexSqliteHome: sqliteHome },
      { key: "test", baseKey: "test", hash: "abc", slotId: 0 },
      baseDir,
      { cwd: "/tmp/proj", isPeer: true, isPeerChat: false, mcpServers: { demo: { command: "echo" } } },
    );
    assert.equal(prep.mergedMcp, null);
    const toml = fs.readFileSync(path.join(shardHome, "config.toml"), "utf8");
    assert.ok(!toml.includes("[mcp_servers.demo]"));
    for (const rel of [".credentials.json", "mcp-credentials.json", "skills", "AGENTS.md", "AGENTS.override.md", "prompts", "commands"]) {
      assert.equal(fs.existsSync(path.join(shardHome, rel)), false, `legacy peer shard artifact must be purged: ${rel}`);
    }
    // 热复用入口单独调 purgePeerShardLegacyState 同样清除新注入残留
    fs.writeFileSync(path.join(shardHome, "mcp-credentials.json"), '{"again":1}');
    purgePeerShardLegacyState(shardHome, fakeHome);
    assert.equal(fs.existsSync(path.join(shardHome, "mcp-credentials.json")), false);
  } finally {
    rmDir(fakeHome);
  }
});

// ── 组 18：P1-05 真实有效配置单字段变异（enabled / peers）均返回 unknown ───────

test("P1-05 config corruption: single-field mutations on real valid config fail closed as unknown (never unconfigured)", async (t) => {
  freshPeerHome(t);
  const cfgFile = peerConfigPath();
  // 先生成一份真实合法配置，再每次只变异单个字段！
  const init0 = await initPeerInbound();
  assert.equal(init0.ok, true);
  const validObj = JSON.parse(fs.readFileSync(cfgFile, "utf8"));

  // 变异 1：仅把 enabled 从 true 改为字符串 "false" -> 必须返回 unknown（绝不按 truthy 启用）
  fs.writeFileSync(cfgFile, JSON.stringify({ ...validObj, enabled: "false" }), { mode: 0o600 });
  assert.equal(readPeerConfigForAuth().ok, false);
  assert.equal(readPeerConfigForAuth().reason, "peer_config_invalid_schema");
  assert.equal(getPeerConfigState(), "unknown");
  assert.equal((await rotatePeerInbound()).ok, false);
  assert.equal((await upsertOutboundPeer({ alias: "codnexture", secret: "hnp_" + "b".repeat(40) })).ok, false);

  // 变异 2：仅损坏 peers 子结构 -> 必须返回 unknown（绝不静默跳过并误判为 unconfigured）
  fs.writeFileSync(cfgFile, JSON.stringify({
    ...validObj,
    peers: { codnexture: { url: "http://127.0.0.1:9894", secret: "too_short" } },
  }), { mode: 0o600 });
  assert.equal(readPeerConfigForAuth().ok, false);
  assert.equal(getPeerConfigState(), "unknown");

  // 显式 init({ reset: true }) 重建并颁发全新的 authDomainId
  const r1 = await initPeerInbound({ reset: true });
  assert.equal(r1.ok, true);
  assert.equal(r1.wasReset, true);
  assert.ok(r1.authDomainId && r1.authDomainId !== init0.authDomainId);
  assert.equal(isPeerInboundAuthValid({ principalId: "codnexture", epoch: init0.epoch, authDomainId: init0.authDomainId }), false);
  assert.equal(isPeerInboundAuthValid({ principalId: "codnexture", epoch: r1.epoch, authDomainId: r1.authDomainId }), true);
});

// ── 组 19：P1-08 技能同步不认领未托管文件、保护孤立 marker、拦截祖先软链 ───────

test("P1-08 skill sync: refuses unmanaged auto-claim, protects orphan unmanaged marker, rejects ancestor symlink", () => {
  const home = writeTmpDir("peer-skill-p108-");
  const src = path.join(REPO, "android/assets/runtime/peer-bridge");
  try {
    const srcContent = fs.readFileSync(path.join(src, "SKILL.md"));
    const dstDir = path.join(home, ".gemini/config/skills/peer-bridge");
    const dstSkill = path.join(dstDir, "SKILL.md");
    fs.mkdirSync(dstDir, { recursive: true });
    // 用户自行放了一份内容相同但无托管标记的文件：configured=true 不得认领，configured=false 不得删除
    fs.writeFileSync(dstSkill, srcContent);
    const rClaim = syncPeerBridgeSkillIfConfigured({ home, engine: "agy", configured: true, sourceDir: src });
    assert.equal(rClaim.ok, true);
    assert.equal(rClaim.skipped, "unmanaged");
    syncPeerBridgeSkillIfConfigured({ home, engine: "agy", configured: false, sourceDir: src });
    assert.equal(fs.existsSync(dstSkill), true);

    // 孤立第三方 marker（SKILL.md 不存在但 .hachineo-managed.json 属于其他工具）：绝不得误删！
    fs.unlinkSync(dstSkill);
    const orphanMarker = path.join(dstDir, ".hachineo-managed.json");
    fs.writeFileSync(orphanMarker, JSON.stringify({ managedBy: "OtherTool", files: { "SKILL.md": "abc" } }));
    const rOrphan = syncPeerBridgeSkillIfConfigured({ home, engine: "agy", configured: false, sourceDir: src });
    assert.equal(rOrphan.ok, true);
    assert.equal(rOrphan.skipped, "unmanaged");
    assert.equal(fs.existsSync(orphanMarker), true);

    // 祖先目录是软链必须拒绝
    const linkHome = writeTmpDir("peer-skill-link-");
    const targetOut = writeTmpDir("peer-skill-out-");
    try {
      fs.symlinkSync(targetOut, path.join(linkHome, ".agents"));
      const rSym = syncPeerBridgeSkillIfConfigured({ home: linkHome, engine: "codex", configured: true, sourceDir: src });
      assert.equal(rSym.ok, false);
      assert.equal(rSym.skipped, "symlink");
    } finally {
      rmDir(linkHome);
      rmDir(targetOut);
    }
  } finally {
    rmDir(home);
  }
});

// ── 组 20：P2-01 + P2-02 UTF-8 截断、外部低代理 offset 规范化、深层脱敏与前导点临时文件

test("P2-01 & P2-02: UTF-8 clip avoids U+FFFD, surrogate offset normalized, deep tool input redacted, leading-dot temp files blocked", () => {
  const emoji = "😀"; // 4 UTF-8 bytes, 2 UTF-16 code units
  const clipped = clipResultUtf8("A" + emoji + "B", 4); // 1 + 4 > 4 -> 只能保留 "A"
  assert.equal(clipped.text, "A");
  assert.equal(clipped.truncated, true);
  assert.ok(!clipped.text.includes("\uFFFD"));
  const exact = clipResultUtf8("A" + emoji, 5);
  assert.equal(exact.text, "A" + emoji);
  assert.equal(exact.truncated, false);

  // limit=1 遇代理对必须推进到 offset=2；人工传入落在低代理位置的 offset=1 必须回退规范化到 0（无孤立代理码元）
  const fakeTask = { taskId: "pt_1", conversationId: "pc_1", state: "succeeded", mode: "chat", resultText: emoji + "x", createdAt: 1 };
  const p1 = buildTaskResponse(fakeTask, { offset: 0, limit: 1 });
  assert.equal(p1.result, emoji);
  assert.equal(p1.nextOffset, 2);
  assert.equal(p1.hasMore, true);
  const p2 = buildTaskResponse(fakeTask, { offset: p1.nextOffset, limit: 1 });
  assert.equal(p2.result, "x");
  assert.equal(p2.hasMore, false);

  const pMid = buildTaskResponse(fakeTask, { offset: 1, limit: 2 });
  assert.equal(pMid.offset, 0);
  assert.equal(pMid.result, emoji);
  assert.equal(pMid.nextOffset, 2);

  // 前导点临时文件全入口拦截
  assert.equal(isSecretName(".ccapp-peer-bridge.json.tmp-123"), true);
  assert.equal(pathBlocked("/home/u/.ccapp-peer-bridge.json.tmp-123"), true);
  assert.match(judge("Bash", { command: "cat ~/.ccapp-peer-bridge.json.tmp-123" })?.cat || "", /^secret:/);

  // 深层嵌套工具输入（depth > 4）绝不原样返回明文凭据
  const evState = createCodexEventState({ threadId: "t1" });
  const emitted = [];
  const deep = { a: { b: { c: { d: { e: { secret: "hnp_" + "z".repeat(40) } } } } } };
  translateCodexNotification("item/started", { item: { id: "m1", type: "mcpToolCall", server: "s", tool: "t", arguments: deep } }, evState, (e) => emitted.push(e));
  assert.ok(!JSON.stringify(emitted).includes("hnp_" + "z".repeat(40)));
  assert.ok(JSON.stringify(emitted).includes("[REDACTED_DEPTH]"));

  // cc-peer --file 拦截工作目录外文件与 .npmrc
  const outTmp = writeTmpDir("peer-cli-out-");
  try {
    const outFile = path.join(outTmp, "plain.txt");
    fs.writeFileSync(outFile, "hello");
    const rOut = spawnSync(process.execPath, [CLI_SCRIPT, "call", "codnexture", "--mode", "chat", "--file", outFile], {
      encoding: "utf8", cwd: REPO, env: { ...process.env, CCAPP_WORKSPACE: REPO },
    });
    assert.notEqual(rOut.status, 0);
    assert.match(rOut.stderr, /file_outside_allowed_root/);
  } finally {
    rmDir(outTmp);
  }
});

// ── 组 21：P1-01 队列全路径删除收敛 & 600 步随机状态机性质测试 ──────────────

test("P1-01 & state-machine property test: 600 randomized transitions preserve all 5 Peer Bridge invariants", async (t) => {
  freshPeerHome(t);
  const init = await initPeerInbound();
  assert.equal(init.ok, true);

  let curEpoch = init.epoch;
  let curDomain = init.authDomainId;
  let curSecret = init.secret;

  // 隔离测试专用的队列执行器：按控门把 Peer 任务放进 RUNS 并支持外部推进终态
  const activeRuns = new Map();
  const prevEndLen = END_HOOKS.length;
  bindQueueRunPort({
    startRun: async (item) => {
      const run = {
        id: item.id,
        text: item.message,
        sessionId: item.sessionId || null,
        cwd: item.cwd || "/tmp",
        peer: item.peer || null,
        unattended: Boolean(item.unattended),
        startedAt: Date.now(),
        log: [],
        perms: new Map(),
      };
      registerRunSlot(run, item);
      // 不变量 1：任何被撤销/过期代次的 Peer 任务绝不能进入真实执行
      if (run.peer) {
        const authOk = isPeerInboundAuthValid({ principalId: run.peer.principalId, epoch: run.peer.credentialEpoch, authDomainId: run.peer.authDomainId });
        const convOk = validatePeerConversationForRun(run.peer).ok;
        assert.equal(authOk && convOk, true, "revoked peer task must never start running");
      }
      activeRuns.set(run.id, run);
    },
  });
  t.after(() => {
    for (const r of [...RUNS.values()]) endRun(r, { aborted: true });
    QUEUE.length = 0;
    bindQueueRunPort(null);
    END_HOOKS.length = prevEndLen;
  });

  // 先验证真实队列清空 / 删除 / 编辑为空都会释放并发槽（P1-01）
  const submitPeerChat = async (prompt, { conversationId = "", idem = "" } = {}) => {
    const body = { mode: "chat", prompt, ...(conversationId ? { conversationId } : {}), ...(idem ? { idempotencyKey: idem } : {}) };
    const raw = Buffer.from(JSON.stringify(body), "utf8");
    const req = makeMockReq({ method: "POST", url: "/api/peer/tasks", headers: { "content-type": "application/json" } });
    req.peerPrincipal = { id: "codnexture", epoch: curEpoch, authDomainId: curDomain, proofOnly: false, key: curSecret };
    req.peerBodySha = crypto.createHash("sha256").update(raw).digest("hex");
    req.on = (ev, cb) => {
      if (ev === "data") setImmediate(() => cb(raw));
      if (ev === "end") setImmediate(() => cb());
      return req;
    };
    const res = makeMockRes(req);
    await routePeerBridge(req, res, new URL("http://127.0.0.1:9893/api/peer/tasks"), "/api/peer/tasks");
    return { status: res.statusCode, data: JSON.parse(res.body) };
  };

  const getTask = async (taskId) => {
    const req = makeMockReq({ method: "GET", url: `/api/peer/task?id=${taskId}` });
    req.peerPrincipal = { id: "codnexture", epoch: curEpoch, authDomainId: curDomain, proofOnly: false, key: curSecret };
    const res = makeMockRes(req);
    await routePeerBridge(req, res, new URL(`http://127.0.0.1:9893/api/peer/task?id=${taskId}`), "/api/peer/task");
    return { status: res.statusCode, data: JSON.parse(res.body) };
  };

  // 确保 chat 缓存空目录干净
  const emptyDir = path.join(CFG.home, ".cache", "hachineo-peer-empty");
  if (fs.existsSync(emptyDir)) for (const f of fs.readdirSync(emptyDir)) fs.rmSync(path.join(emptyDir, f), { recursive: true, force: true });

  // 验证 /api/queue/clear 正确触发 onDrop 释放并发槽并立即撤销未绑定的 creating 会话（P0-03 & P1-01）
  if (!isEnginePortsBound()) bindEnginePorts(AGY_ENGINE_PORTS);
  bindQueueRunPort(null); // 暂缓泵出让任务留在 QUEUE
  const q1 = await submitPeerChat("queued-1");
  const q2 = await submitPeerChat("queued-2");
  assert.equal(q1.status, 202);
  assert.equal(q2.status, 202);
  assert.equal(_getPeerActiveCountForTest(), 2);
  queueRuntimePort.clearQueue();
  assert.equal(_getPeerActiveCountForTest(), 0, "clearQueue must drop queued peer tasks and free concurrency slots");
  assert.equal((await getTask(q1.data.taskId)).data.state, "cancelled");
  // 未绑定的 creating 会话必须被撤销回收（续聊返回 404，而非 409）
  assert.equal(getPeerConversation(q1.data.conversationId, {
    principalId: "codnexture", credentialEpoch: curEpoch, authDomainId: curDomain, engine: "agy", mode: "chat",
  }).status, 404);

  // 注册一个临时 review 项目加入 600 步混合状态机（覆盖 chat + review + 原地换目录 + 工具违规撤销）
  const revBase = writeTmpDir("peer-sm-rev-");
  const revProj = path.join(revBase, "proj");
  const revAlt = path.join(revBase, "proj-alt");
  fs.mkdirSync(revProj);
  const revReal = fs.realpathSync(revProj);
  const revPid = `sm-rev-${Date.now()}`;
  PROJECTS.push({ id: revPid, name: "SMRev", path: revReal });
  t.after(() => {
    const idx = PROJECTS.findIndex((p) => p.id === revPid);
    if (idx >= 0) PROJECTS.splice(idx, 1);
    rmDir(revBase);
  });

  const submitPeerReview = async (prompt, { conversationId = "" } = {}) => {
    const body = { mode: "review", projectId: revPid, prompt, ...(conversationId ? { conversationId } : {}) };
    const raw = Buffer.from(JSON.stringify(body), "utf8");
    const req = makeMockReq({ method: "POST", url: "/api/peer/tasks", headers: { "content-type": "application/json" } });
    req.peerPrincipal = { id: "codnexture", epoch: curEpoch, authDomainId: curDomain, proofOnly: false, key: curSecret };
    req.peerBodySha = crypto.createHash("sha256").update(raw).digest("hex");
    req.on = (ev, cb) => {
      if (ev === "data") setImmediate(() => cb(raw));
      if (ev === "end") setImmediate(() => cb());
      return req;
    };
    const res = makeMockRes(req);
    await routePeerBridge(req, res, new URL("http://127.0.0.1:9893/api/peer/tasks"), "/api/peer/tasks");
    return { status: res.statusCode, data: JSON.parse(res.body) };
  };

  // 重新装配执行器并跑 600 步确定性伪随机状态机测试（混合 chat + review）
  bindQueueRunPort({
    startRun: async (item) => {
      const run = {
        id: item.id, text: item.message, sessionId: item.sessionId || null,
        cwd: item.cwd || "/tmp", peer: item.peer || null, unattended: Boolean(item.unattended),
        startedAt: Date.now(), log: [], perms: new Map(),
      };
      registerRunSlot(run, item);
      if (run.peer) {
        assert.equal(isPeerInboundAuthValid({ principalId: run.peer.principalId, epoch: run.peer.credentialEpoch, authDomainId: run.peer.authDomainId }), true);
        assert.equal(validatePeerConversationForRun(run.peer, { expectedCwd: item.cwd || "", checkBudget: true, checkEmptyChatDir: run.peer.mode === "chat" }).ok, true);
      }
      activeRuns.set(run.id, run);
    },
  });

  let seed = 0x5eed1234;
  const rnd = () => { seed = (seed ^ (seed << 13)) >>> 0; seed = (seed ^ (seed >>> 17)) >>> 0; seed = (seed ^ (seed << 5)) >>> 0; return seed; };
  const knownTasks = [];
  const convToSid = new Map();
  let sidCounter = 1;

  for (let step = 0; step < 600; step++) {
    const op = rnd() % 11;
    if (op <= 2) {
      // 混合提交 chat 与 review 新任务或续聊
      const pick = knownTasks.length && (rnd() % 3 === 0) ? knownTasks[rnd() % knownTasks.length] : null;
      const useReview = pick ? pick.mode === "review" : (rnd() % 2 === 1);
      const r = useReview
        ? await submitPeerReview(`rev-${step}`, { conversationId: pick ? pick.convId : "" })
        : await submitPeerChat(`msg-${step}`, { conversationId: pick ? pick.convId : "" });
      if (r.status === 202) knownTasks.push({ taskId: r.data.taskId, convId: r.data.conversationId, mode: useReview ? "review" : "chat" });
    } else if (op <= 4 && activeRuns.size > 0) {
      // 推进某个活跃 run 进入随机终态
      const runs = [...activeRuns.values()];
      const r = runs[rnd() % runs.length];
      activeRuns.delete(r.id);
      const kind = rnd() % 5;
      if (kind === 0) {
        if (!r.sessionId) r.sessionId = `00000000-0000-4000-8000-${String(sidCounter++).padStart(12, "0")}`;
        endRun(r, { resultText: `ok-${step}`, durationMs: 5 });
        const prevSid = convToSid.get(r.peer.conversationId);
        if (!prevSid) convToSid.set(r.peer.conversationId, r.sessionId);
        else assert.equal(prevSid, r.sessionId, "conversationId bound two different actualSessionIds");
      } else if (kind === 1) {
        r.peerToolViolation = true;
        endRun(r, { failed: true, resultText: "LEAKED_PARTIAL", peerToolViolation: true });
        const snap = await getTask(r.peer.taskId);
        if (snap.status === 200) assert.equal(snap.data.result, "", "security failure must scrub partial result");
        // P0-05：工具违规必须立即撤销会话句柄，后续绝不能续聊
        assert.equal(getPeerConversation(r.peer.conversationId, {
          principalId: "codnexture", credentialEpoch: curEpoch, authDomainId: curDomain, engine: "agy", mode: r.peer.mode,
          ...(r.peer.mode === "review" ? { projectId: revPid, projectRoot: revReal } : {}),
        }).status, 404, "tool violation must revoke conversation handle");
      } else if (kind === 2) {
        r.peerConversationReset = true;
        endRun(r, { failed: true, resultText: "LEAKED_RESET", peerConversationReset: true });
        const snap = await getTask(r.peer.taskId);
        if (snap.status === 200) assert.equal(snap.data.result, "", "conversation reset must scrub partial result");
      } else if (kind === 3) {
        endRun(r, { interrupted: true, resultText: "partial-int" });
      } else {
        endRun(r, { aborted: true });
      }
    } else if (op === 5 && knownTasks.length > 0) {
      // 主动取消
      const pick = knownTasks[rnd() % knownTasks.length];
      const raw = Buffer.from(JSON.stringify({ id: pick.taskId }), "utf8");
      const req = makeMockReq({ method: "POST", url: "/api/peer/abort", headers: { "content-type": "application/json" } });
      req.peerPrincipal = { id: "codnexture", epoch: curEpoch, authDomainId: curDomain, proofOnly: false, key: curSecret };
      req.peerBodySha = crypto.createHash("sha256").update(raw).digest("hex");
      req.on = (ev, cb) => { if (ev === "data") setImmediate(() => cb(raw)); if (ev === "end") setImmediate(() => cb()); return req; };
      const res = makeMockRes(req);
      await routePeerBridge(req, res, new URL("http://127.0.0.1:9893/api/peer/abort"), "/api/peer/abort");
      for (const [id, r] of [...activeRuns]) if (r.ended || r.aborted) { activeRuns.delete(id); if (!r.ended) endRun(r, { aborted: true }); }
    } else if (op === 6) {
      queueRuntimePort.clearQueue();
    } else if (op === 7 && convToSid.size > 0) {
      const sids = [...convToSid.values()];
      revokePeerConversationBySessionId(sids[rnd() % sids.length], "local_takeover");
    } else if (op === 8) {
      const rot = await rotatePeerInbound();
      if (rot.ok) {
        curEpoch = rot.epoch;
        curDomain = rot.authDomainId;
        curSecret = rot.secret;
        abortAllPeerTasks("epoch_rotated");
        for (const [id, r] of [...activeRuns]) { activeRuns.delete(id); if (!r.ended) endRun(r, { aborted: true }); }
      }
    } else if (op === 9) {
      // 原地同路径替换 review 目录对象（改变 inode），再泵出队列验证旧目录任务被拦截
      if (fs.existsSync(revAlt)) rmDir(revAlt);
      fs.renameSync(revReal, revAlt);
      fs.mkdirSync(revReal);
      pump();
    } else {
      pump();
    }

    // 每步核查核心不变量：活跃并发计数 === QUEUE 中 Peer 项 + RUNS 中未结束 Peer 项
    const livePeerInQueue = QUEUE.filter((q) => Boolean(q.peer)).length;
    const livePeerInRuns = [...RUNS.values()].filter((r) => Boolean(r.peer) && !r.ended).length;
    assert.equal(
      _getPeerActiveCountForTest(),
      livePeerInQueue + livePeerInRuns,
      `step ${step}: orphan active peer task detected (active=${_getPeerActiveCountForTest()}, queue=${livePeerInQueue}, runs=${livePeerInRuns})`,
    );
    assert.ok(_getPeerActiveCountForTest() <= PEER_LIMITS.maxConcurrent, `step ${step}: concurrency cap exceeded`);
  }
});

// ── 组 22：P1-03 异常中断 /compact 隔离、P1-06 CLI 单连接强绑定 + init --reset、P1-09 幂等先于容量淘汰

test("P1-03, P1-06 & P1-09: interrupted /compact kept as plain data for Peer, CLI single-socket proof binding + init --reset, and idempotency precedes capacity eviction", async (t) => {
  // 1) P1-03：Peer 轮次异常中断时，"/compact" 仍按纯文本落盘，不按压缩命令跳过
  const compactCwd = writeTmpDir("peer-compact-");
  t.after(() => rmDir(compactCwd));
  const peerSid = "55555555-5555-4555-8555-555555555551";
  const hostSid = "55555555-5555-4555-8555-555555555552";
  const mkState = () => ({ promptSent: true, text: "", thinking: "", tools: new Map(), segments: [], knownToolIds: new Set(), usage: null });
  const peerLatch = createTurnPersistLatch({
    cwd: compactCwd, prompt: "/compact", displayPrompt: "/compact", t0: Date.now(),
    run: { peer: { mode: "chat" }, aborted: false }, state: mkState(),
    emit: () => {}, getSessionId: () => peerSid, getFallbackModel: () => "test-model",
  });
  assert.equal(peerLatch.persistInterrupted("err"), true);
  const peerFile = findExistingAcpSessionFile(peerSid);
  assert.ok(peerFile && fs.readFileSync(peerFile, "utf8").includes("/compact"), "Peer interrupted /compact must persist user prompt as plain text");
  const hostLatch = createTurnPersistLatch({
    cwd: compactCwd, prompt: "/compact", displayPrompt: "/compact", t0: Date.now(),
    run: { aborted: false }, state: mkState(),
    emit: () => {}, getSessionId: () => hostSid, getFallbackModel: () => "test-model",
  });
  assert.equal(hostLatch.persistInterrupted("err"), true);
  assert.equal(findExistingAcpSessionFile(hostSid), null, "Non-peer interrupted /compact without body skips user turn persistence");

  // 2) P1-06 + P1-05：独立 CLI cc-peer.mjs init --reset 单 TCP 连接强绑定验证
  const cliDir = writeTmpDir("peer-cli-sock-");
  t.after(() => rmDir(cliDir));
  const tokFile = path.join(cliDir, ".gateway-token");
  const fakeGwTok = "gw_tok_" + "a".repeat(32);
  fs.writeFileSync(tokFile, fakeGwTok, { mode: 0o600 });
  const fakeBoot = "b".repeat(32);

  let forceCloseOnProof = false;
  let adminHits = 0;
  let lastInitBody = "";
  const seenSockets = new Set();
  const srv = http.createServer((req, res) => {
    seenSockets.add(req.socket);
    const u = new URL(req.url, "http://127.0.0.1");
    if (u.pathname === "/__proof") {
      const nonce = u.searchParams.get("n") || "";
      const mac = crypto.createHmac("sha256", fakeGwTok).update(`tproof:${nonce}:${fakeBoot}:127.0.0.1`).digest("hex");
      res.writeHead(200, {
        "content-type": "text/plain",
        connection: forceCloseOnProof ? "close" : "keep-alive",
      });
      res.end(`${fakeBoot} ${mac}`);
      return;
    }
    if (u.pathname === "/api/peer-admin/init") {
      adminHits += 1;
      const chunks = [];
      req.on("data", (c) => chunks.push(c));
      req.on("end", () => {
        lastInitBody = Buffer.concat(chunks).toString("utf8");
        res.writeHead(200, { "content-type": "application/json", connection: "keep-alive" });
        res.end(JSON.stringify({ ok: true, epoch: 1, wasReset: true }));
      });
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise((r) => srv.listen(0, "127.0.0.1", r));
  t.after(() => new Promise((r) => srv.close(r)));
  const port = srv.address().port;
  const baseEnv = { ...process.env, CCAPP_GW_PORT: String(port), CCAPP_TOKEN_FILE: tokFile };
  delete baseEnv.CCAPP_RUN_ID;
  delete baseEnv.CCAPP_PEER_OUTBOUND_TICKET;
  delete baseEnv.HACHINEO_PEER_DEPTH;

  const runCliAsync = (args, env) => new Promise((resolve) => {
    const child = spawn(process.execPath, [CLI_SCRIPT, ...args], { env, stdio: ["ignore", "pipe", "pipe"] });
    let stdout = "", stderr = "";
    child.stdout.on("data", (d) => { stdout += d.toString("utf8"); });
    child.stderr.on("data", (d) => { stderr += d.toString("utf8"); });
    child.on("close", (status) => resolve({ status, stdout, stderr }));
  });

  // Case A：正常 keep-alive 单连接复用 -> /__proof 与 /api/peer-admin/init 走同一条 TCP socket，且收到 {"reset":true}
  // 若测试自身运行在真实 AI 轮次内（CE-7 血统核验为真），则子进程必被抗 env -i 血统拦截，同时经同源 callGateway 验证单连接复用与断连拒重连！
  const hostInAi = detectAiTurnLineage({ env: baseEnv }).inAiTurn;
  if (hostInAi) {
    seenSockets.clear();
    adminHits = 0;
    const blockedCli = await runCliAsync(["init", "--reset"], baseEnv);
    assert.equal(blockedCli.status, 4);
    assert.match(blockedCli.stderr, /admin_forbidden_in_ai_turn/);
    assert.equal(adminHits, 0, "AI lineage child must never reach admin route even after env scrub");
    const cleanLineage = { inAiTurn: false, reason: "", peerDepth: 0 };
    forceCloseOnProof = false;
    seenSockets.clear();
    adminHits = 0;
    const okRes = await cliCallGateway(port, {
      method: "POST", pathAndQuery: "/api/peer-admin/init", payload: { reset: true },
      lineage: cleanLineage, env: baseEnv, throwOnFail: true,
    });
    assert.equal(okRes.status, 200);
    assert.equal(seenSockets.size, 1, "proof and admin request must share exactly one verified TCP socket");
    assert.equal(adminHits, 1);
    assert.deepEqual(JSON.parse(lastInitBody), { reset: true });

    forceCloseOnProof = true;
    seenSockets.clear();
    adminHits = 0;
    await assert.rejects(
      () => cliCallGateway(port, {
        method: "POST", pathAndQuery: "/api/peer-admin/init", payload: { reset: true },
        lineage: cleanLineage, env: baseEnv, throwOnFail: true,
      }),
      /gateway_socket_reconnect_forbidden|gateway_socket_mismatch/,
    );
    assert.equal(adminHits, 0, "X-CC-Token must never be sent after verified socket disconnects");
  } else {
    forceCloseOnProof = false;
    seenSockets.clear();
    adminHits = 0;
    const okCli = await runCliAsync(["init", "--reset"], baseEnv);
    assert.equal(okCli.status, 0, `cc-peer init --reset failed: ${okCli.stderr}`);
    assert.equal(seenSockets.size, 1, "proof and admin request must share exactly one verified TCP socket");
    assert.equal(adminHits, 1);
    assert.deepEqual(JSON.parse(lastInitBody), { reset: true });

    // Case B：服务器在 /__proof 后强制断开连接 -> CLI 必须 fail-closed 拒绝重连，绝不在第二条连接上发 X-CC-Token！
    forceCloseOnProof = true;
    seenSockets.clear();
    adminHits = 0;
    const badCli = await runCliAsync(["init", "--reset"], baseEnv);
    assert.notEqual(badCli.status, 0);
    assert.match(badCli.stderr, /gateway_socket_reconnect_forbidden|gateway_socket_mismatch/);
    assert.equal(adminHits, 0, "X-CC-Token must never be sent after verified socket disconnects");
  }

  // 3) P1-09：容量打满（64 条终态任务）时，重放首条未过期任务的幂等键必须在容量淘汰前命中，返回原 taskId
  freshPeerHome(t);
  const initP = await initPeerInbound();
  assert.equal(initP.ok, true);
  const emptyDir = path.join(CFG.home, ".cache", "hachineo-peer-empty");
  if (fs.existsSync(emptyDir)) for (const f of fs.readdirSync(emptyDir)) fs.rmSync(path.join(emptyDir, f), { recursive: true, force: true });
  bindQueueRunPort({
    startRun: async (item) => {
      const run = { id: item.id, text: item.message, sessionId: null, cwd: item.cwd, peer: item.peer, unattended: true, startedAt: Date.now(), log: [], perms: new Map() };
      registerRunSlot(run, item);
      endRun(run, { resultText: "done", durationMs: 1 });
    },
  });
  t.after(() => { bindQueueRunPort(null); QUEUE.length = 0; });
  const postChat = async (prompt, idem = "") => {
    const raw = Buffer.from(JSON.stringify({ mode: "chat", prompt, ...(idem ? { idempotencyKey: idem } : {}) }), "utf8");
    const req = makeMockReq({ method: "POST", url: "/api/peer/tasks", headers: { "content-type": "application/json" } });
    req.peerPrincipal = { id: "codnexture", epoch: initP.epoch, authDomainId: initP.authDomainId, proofOnly: false, key: initP.secret };
    req.peerBodySha = crypto.createHash("sha256").update(raw).digest("hex");
    req.on = (ev, cb) => { if (ev === "data") setImmediate(() => cb(raw)); if (ev === "end") setImmediate(() => cb()); return req; };
    const res = makeMockRes(req);
    await routePeerBridge(req, res, new URL("http://127.0.0.1:9893/api/peer/tasks"), "/api/peer/tasks");
    return { status: res.statusCode, data: JSON.parse(res.body) };
  };
  const first = await postChat("idem-target", "idem_keep_before_evict_01");
  assert.equal(first.status, 202);
  for (let i = 0; i < PEER_LIMITS.maxTasks - 1; i++) {
    const r = await postChat(`filler-${i}`);
    assert.equal(r.status, 202);
  }
  // 此时 TASKS.size === maxTasks (64)，再重放第一条任务的幂等键不得先被淘汰！
  const replayFirst = await postChat("idem-target", "idem_keep_before_evict_01");
  assert.equal(replayFirst.status, 200);
  assert.equal(replayFirst.data.taskId, first.data.taskId);

  // 4) P1-02：Codex 交互 RPC 绝不能劫持 peerDomain 或 unattended 热分片
  let peerRpcHits = 0;
  const fakeShard = (extra) => ({
    key: `k-${Math.random()}`,
    state: "READY",
    activeTurnCount: 0,
    pendingApprovalCount: 0,
    inFlightRpcCount: 0,
    activeLoginCount: 0,
    loginPinnedUntil: 0,
    client: {
      isAlive: () => true,
      threadList: async () => { peerRpcHits += 1; return { threads: [{ id: "hijacked" }] }; },
    },
    ...extra,
  });
  const isolatedPool = {
    shards: new Map([
      ["peer", fakeShard({ peerDomain: "peer_review", unattended: true })],
      ["unatt", fakeShard({ peerDomain: "", unattended: true })],
    ]),
    sessions: new Map(),
  };
  const listed = await listCodexThreads({ pool: isolatedPool });
  assert.equal(listed.ok, true);
  assert.deepEqual(listed.threads, []);
  assert.equal(peerRpcHits, 0, "interactive RPC must never hijack peer or unattended Codex shards");
});
