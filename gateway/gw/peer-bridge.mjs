// ── Peer Bridge L3 入站路由与任务生命周期模块（固定 5 条平坦路由，受 access.mjs 互斥鉴权保护） ──
// Phase 1 仅开放 chat / review；任务仅在本次网关进程周期内有效，绝不跨重启重放。
import crypto from "node:crypto";
import fs from "node:fs";
import { CFG, log, noCred } from "./config.mjs";
import { NEXT, readBodyBuf } from "./http.mjs";
import { PEER_LIMITS, PEER_MODES, PEER_PROTOCOL_VERSION, buildPeerPolicy, resolveLocalPeerProfile, summarizePeerDenied } from "./peer-bridge-policy.mjs";
import { PEER_BOOT, isPeerInboundAuthValid, peerProofFor, signPeerResponse } from "./peer-auth.mjs";
import { localAddr } from "./access.mjs";
import {
  bindPeerConversationSession, buildTaskResponse, clipResultUtf8, createPeerConversation, ensurePeerEmptyChatDir,
  getPeerConversation, recordPeerConversationTurn, releasePeerConversationTurn, reservePeerConversationTurn,
  revokePeerConversation, setPeerProjectResolver, validatePeerConversationForRun,
} from "./peer-sessions.mjs";
export { buildTaskResponse, clipResultUtf8 };
import { pathBlocked } from "./files.mjs";
import { holdsPrivate } from "./pathguard.mjs";
import { projectById } from "./projects.mjs";
import { projectRisks, projectTrusted } from "./projtrust.mjs";
import { ucPending } from "./userconf.mjs";
import { leftoverProcs } from "./leftover.mjs";
import { RUNS } from "./runs.mjs";
import { turnPort } from "./engine-port.mjs";
import { checkGitTrustReadOnly, runHardenedGitFetch } from "./git.mjs";
import { NAMES, setSessionName } from "./session-meta.mjs";
import { END_HOOKS, QUEUE, cancelPeerRun, enqueue, registerPeerQueueHooks, removeQueuedPeerTask } from "./queue.mjs";

const ALLOWED_TASK_FIELDS = new Set(["mode", "prompt", "conversationId", "projectId", "sync", "idempotencyKey"]);
const ALLOWED_ABORT_FIELDS = new Set(["id"]);
const IDEM_RE = /^[A-Za-z0-9_-]{8,64}$/;
const TASK_ID_RE = /^pt_[0-9a-f]{24}$/;
const TERMINAL_STATES = new Set(["succeeded", "failed", "cancelled", "timed_out", "interrupted"]);
const SECURITY_FAIL_CODES = new Set([
  "peer_conversation_reset", "peer_tool_violation", "peer_auth_revoked", "peer_project_changed",
  "peer_chat_dir_invalid", "peer_chat_dir_not_empty", "peer_conversation_revoked",
  "peer_session_mismatch", "peer_principal_mismatch", "peer_epoch_mismatch", "peer_domain_mismatch",
]);
const MAX_IDEM_CACHE = 128;

const TASKS = new Map(); // taskId -> taskRec
const IDEM_INDEX = new Map(); // `${principalId}:${authDomainId}:${epoch}:${key}` -> { hash, taskId }
const INFLIGHT_PREPARING = new Set(); // 正在读体/预检/git同步中的未入队请求句柄
const PREP_CLEANUP_PROMISES = new Set();
let hooksInstalled = false;

function currentEngine() {
  const e = String(process.env.APP_ENGINE || process.env.CCAPP_ENGINE || "agy").trim().toLowerCase();
  return e === "codex" ? "codex" : "agy";
}

function isTerminal(state) {
  return TERMINAL_STATES.has(state);
}

function sendPeerJson(req, res, status, obj, { skipSig = false } = {}) {
  const bodyBuf = Buffer.from(JSON.stringify(obj), "utf8");
  const headers = { "content-type": "application/json; charset=utf-8", "content-length": String(bodyBuf.length), "cache-control": "no-store" };
  const p = req?.peerPrincipal;
  const respNonce = req?.headers?.["x-cc-peer-resp-nonce"];
  const respNonceBound = !p?.respNonce || respNonce === p.respNonce;
  if (!skipSig && p && !p.proofOnly && p.key && respNonceBound && typeof respNonce === "string" && /^[0-9a-f]{32,128}$/.test(respNonce)) {
    const respSig = signPeerResponse({
      secret: p.key, peerBoot: PEER_BOOT, epoch: p.epoch, authDomainId: p.authDomainId || "legacy_v1",
      peerId: p.id, method: p.method || req?.method || "GET", rawUrl: p.rawUrl || String(req?.url || "/"),
      status, reqNonce: p.reqNonce || "", respNonce, bodyBuf,
    });
    if (respSig) {
      headers["x-cc-peer-resp-sig"] = respSig;
      headers["x-cc-peer-boot"] = PEER_BOOT;
      headers["x-cc-peer-epoch"] = String(p.epoch);
    }
  }
  res.writeHead(status, headers);
  res.end(bodyBuf);
}

function peerPrincipalOk(req, res) {
  const p = req?.peerPrincipal;
  if (!p || p.proofOnly) { sendPeerJson(req, res, 403, { ok: false, error: "forbidden" }, { skipSig: true }); return false; }
  if (p.respNonce && String(req.headers?.["x-cc-peer-resp-nonce"] || "") !== p.respNonce) {
    sendPeerJson(req, res, 403, { ok: false, error: "peer_resp_nonce_mismatch" }, { skipSig: true });
    return false;
  }
  return true;
}

async function readPeerJsonObject(req, res, signal = null) {
  let buf;
  try {
    buf = await readBodyBuf(req, PEER_LIMITS.maxBodyBytes, { signal });
  } catch (e) {
    if (e?.code === "ABORT_ERR" || signal?.aborted) {
      if (!res.headersSent && !res.writableEnded) sendPeerJson(req, res, 403, { ok: false, error: "peer_auth_revoked" });
      return null;
    }
    const code = e?.status === 413 ? 413 : 400;
    const err = code === 413 ? "body_too_large" : (String(e?.message || "").includes("signature") ? "bad_body_signature" : "bad_body");
    sendPeerJson(req, res, code, { ok: false, error: err });
    return null;
  }
  if (!buf.length) return {};
  try {
    const parsed = JSON.parse(buf.toString("utf8"));
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      sendPeerJson(req, res, 400, { ok: false, error: "invalid_json_object" });
      return null;
    }
    return parsed;
  } catch {
    /* 请求体不是合法 JSON 时统一返回 400 */
    sendPeerJson(req, res, 400, { ok: false, error: "invalid_json" });
    return null;
  }
}

function clearTaskTimer(task) {
  if (task?.deadlineTimer) {
    clearTimeout(task.deadlineTimer);
    task.deadlineTimer = null;
  }
}

function isTaskExpired(task, now = Date.now()) {
  return Boolean(task && isTerminal(task.state) && now - (task.finishedAt || task.createdAt) > PEER_LIMITS.taskTtlMs);
}

function finalizeTask(task, { state, errorCode = "", resultText = "", durationMs = null, denied = null, deniedTotal = null, deniedTruncated = null, scrubResult = false } = {}) {
  if (!task || isTerminal(task.state)) return false;
  clearTaskTimer(task);
  task.prepController = null;
  const now = Date.now();
  task.state = isTerminal(state) ? state : "failed";
  task.finishedAt = now;
  task.durationMs = Number.isFinite(durationMs) ? Math.max(0, Math.round(durationMs)) : Math.max(0, now - task.createdAt);
  if (errorCode) task.errorCode = String(errorCode).slice(0, 64);
  if (scrubResult || SECURITY_FAIL_CODES.has(task.errorCode)) {
    task.resultText = "";
    task.truncated = false;
  } else if (resultText !== undefined && resultText !== null && String(resultText).length > 0) {
    const clipped = clipResultUtf8(String(resultText));
    task.resultText = clipped.text;
    task.truncated = clipped.truncated;
  }
  if (Array.isArray(denied)) task.denied = denied;
  if (Number.isInteger(deniedTotal)) task.deniedTotal = deniedTotal;
  if (typeof deniedTruncated === "boolean") task.deniedTruncated = deniedTruncated;
  return true;
}

function ensurePeerHooks() {
  setPeerProjectResolver(resolveReviewProject);
  if (hooksInstalled) return;
  hooksInstalled = true;
  END_HOOKS.push((run, fields = {}) => {
    const tid = run?.peer?.taskId;
    if (!tid) return;
    const task = TASKS.get(tid);
    if (!task || isTerminal(task.state)) return;

    const summary = fields.peerSummary || summarizePeerDenied(run);
    const timedOut = Boolean(task.timedOut || fields.timedOut || run.timedOut || summary.timedOut);
    const aborted = Boolean(task.cancelledByCaller || fields.aborted || run.aborted);
    const interrupted = Boolean(fields.interrupted || run.peerInterrupted);
    let convReset = Boolean(fields.peerConversationReset || run.peerConversationReset || summary.peerConversationReset);
    const toolViolation = Boolean(fields.peerToolViolation || run.peerToolViolation || summary.peerToolViolation);
    let errorCode = String(fields.peerErrorCode || fields.error || "");

    const secViolation = convReset || toolViolation || SECURITY_FAIL_CODES.has(errorCode);
    if (secViolation) {
      const revReason = convReset ? "session_switched" : (toolViolation ? "peer_tool_violation" : errorCode);
      try { revokePeerConversation(task.conversationId, revReason); }
      catch { /* 撤销安全违规句柄异常不阻断终态收敛 */ }
    } else if (run.sessionId) {
      const boundOk = bindPeerConversationSession(task.conversationId, run.sessionId);
      if (!boundOk) {
        convReset = true;
        try { revokePeerConversation(task.conversationId, "session_switched"); }
        catch { /* 撤销旧会话句柄异常不阻断终态收敛 */ }
      } else if (!NAMES[run.sessionId]) {
        try { setSessionName(run.sessionId, `[联动] ${task.mode === "review" ? "只读复核" : "纯文本讨论"}`); }
        catch { /* 标题设置失败不影响联动任务终态收尾 */ }
      }
    } else if (timedOut || aborted || interrupted || fields.failed || errorCode) {
      try { releasePeerConversationTurn(task.conversationId, tid, { revokeIfCreating: true, reason: errorCode || "creating_failed" }); }
      catch { /* 回收首轮失败会话异常不阻断终态收敛 */ }
    }
    const dur = Number.isFinite(fields.durationMs) ? fields.durationMs : Math.max(0, Date.now() - task.createdAt);
    try { recordPeerConversationTurn(task.conversationId, { durationMs: dur, taskId: tid }); }
    catch { /* 记录轮次统计异常不阻断终态交付 */ }

    let nextState = "succeeded";
    let scrubResult = false;
    if (convReset) { nextState = "failed"; errorCode = "peer_conversation_reset"; scrubResult = true; }
    else if (toolViolation) { nextState = "failed"; errorCode = "peer_tool_violation"; scrubResult = true; }
    else if (SECURITY_FAIL_CODES.has(errorCode)) { nextState = "failed"; scrubResult = true; }
    else if (timedOut) { nextState = "timed_out"; errorCode = errorCode || "peer_timeout"; }
    else if (aborted) { nextState = "cancelled"; errorCode = errorCode || "peer_cancelled"; }
    else if (interrupted) { nextState = "interrupted"; errorCode = errorCode || "peer_interrupted"; }
    else if (fields.failed || errorCode) { nextState = "failed"; errorCode = errorCode || "peer_run_failed"; }
    const rawOut = scrubResult ? "" : (typeof fields.resultText === "string" && fields.resultText ? fields.resultText : (typeof fields.finalText === "string" ? fields.finalText : ""));
    finalizeTask(task, { state: nextState, errorCode, resultText: rawOut, durationMs: dur, denied: summary.denied, deniedTotal: summary.deniedTotal, deniedTruncated: summary.deniedTruncated, scrubResult });
  });

  if (typeof registerPeerQueueHooks === "function") {
    registerPeerQueueHooks({
      onStart: (run) => {
        const tid = run?.peer?.taskId;
        if (!tid) return;
        const task = TASKS.get(tid);
        if (!task || isTerminal(task.state)) return;
        task.state = "running";
        task.runId = run.id;
        task.startedAt = Date.now();
      },
      onDrop: (item, reason = "queue_dropped") => {
        const tid = item?.peer?.taskId;
        if (!tid) return;
        const task = TASKS.get(tid);
        if (!task || isTerminal(task.state)) return;
        const r = String(reason || "queue_dropped");
        releasePeerConversationTurn(task.conversationId, tid, { revokeIfCreating: true, reason: r });
        finalizeTask(task, { state: r === "queue_cleared" || r === "queue_removed" ? "cancelled" : "failed", errorCode: r, scrubResult: SECURITY_FAIL_CODES.has(r) });
      },
      onStartFailure: (item, err) => {
        const tid = item?.peer?.taskId;
        if (!tid) return;
        const task = TASKS.get(tid);
        if (!task || isTerminal(task.state)) return;
        log(`[peer-bridge] 任务启动失败 ${tid}: ${noCred(String(err?.message || err))}`);
        releasePeerConversationTurn(task.conversationId, tid, { revokeIfCreating: true, reason: "peer_start_failed" });
        finalizeTask(task, { state: "failed", errorCode: "peer_start_failed" });
      },
    });
  }
}

function activeTaskCount() {
  let n = 0;
  for (const t of TASKS.values()) if (!isTerminal(t.state)) n += 1;
  return n;
}
export const _getPeerActiveCountForTest = () => activeTaskCount();
export const _waitPeerPrepCleanupForTest = () => Promise.allSettled([...PREP_CLEANUP_PROMISES]);

function purgeExpiredTasks(now = Date.now()) {
  for (const [id, t] of TASKS) if (isTaskExpired(t, now)) TASKS.delete(id);
  for (const [k, v] of IDEM_INDEX) {
    const t = TASKS.get(v.taskId);
    if (!t || isTaskExpired(t, now)) IDEM_INDEX.delete(k);
  }
}

function evictTasksForCapacity() {
  if (TASKS.size >= PEER_LIMITS.maxTasks) {
    const finished = [...TASKS.values()]
      .filter((t) => isTerminal(t.state))
      .sort((a, b) => (a.finishedAt || a.createdAt) - (b.finishedAt || b.createdAt));
    while (TASKS.size >= PEER_LIMITS.maxTasks && finished.length > 0) {
      const dropId = finished.shift().taskId;
      TASKS.delete(dropId);
      for (const [k, v] of IDEM_INDEX) if (v.taskId === dropId) IDEM_INDEX.delete(k);
    }
  }
  while (IDEM_INDEX.size > MAX_IDEM_CACHE) IDEM_INDEX.delete(IDEM_INDEX.keys().next().value);
}

export function resolveReviewProject(projectId) {
  const proj = projectById(projectId);
  if (!proj || typeof proj.path !== "string" || !proj.path.trim()) return { ok: false, status: 404, error: "project_not_found" };
  let realRoot = "", st = null;
  try {
    realRoot = fs.realpathSync(proj.path);
    st = fs.statSync(realRoot);
    if (!st.isDirectory()) return { ok: false, status: 404, error: "project_not_found" };
  } catch {
    return { ok: false, status: 404, error: "project_not_found" };
  }
  if (pathBlocked(realRoot) || holdsPrivate(realRoot, { workspace: false })) return { ok: false, status: 403, error: "project_blocked" };
  return { ok: true, proj, realRoot, dev: st.dev, ino: st.ino };
}

function preflightReviewSyncGates(realRoot) {
  const ucp = ucPending(null);
  if (ucp) return { ok: false, status: 409, error: "peer_userconf_pending" };
  const active = new Map([...RUNS].map(([k, r]) => [String(k), r.childStart ?? null]));
  try {
    for (const [rid, t0] of (turnPort()?.activeOriginRuns?.() || [])) {
      if (!active.has(rid) || active.get(rid) == null || (t0 != null && +t0 < +active.get(rid))) active.set(rid, t0);
    }
  } catch { /* 测试未装配引擎端口时仅检查 RUNS */ }
  if (leftoverProcs(active).length > 0) return { ok: false, status: 409, error: "peer_background_process_pending" };
  const pr = projectRisks(realRoot);
  if (pr && (pr.uncertain || !projectTrusted(realRoot, pr.fp))) {
    return { ok: false, status: 403, error: pr.uncertain ? "peer_project_scan_uncertain" : "peer_project_untrusted" };
  }
  return { ok: true };
}

function cancelTaskInternal(task, { reason = "peer_cancelled", timedOut = false } = {}) {
  if (!task || isTerminal(task.state)) return false;
  if (timedOut) task.timedOut = true;
  else task.cancelledByCaller = true;
  if (task.prepController) {
    task.cleanupPending = true;
    try { task.prepController.abort(); } catch { /* 重复取消忽略 */ }
    releasePeerConversationTurn(task.conversationId, task.taskId, { revokeIfCreating: true, reason });
    finalizeTask(task, { state: timedOut ? "timed_out" : "cancelled", errorCode: reason, scrubResult: SECURITY_FAIL_CODES.has(reason) });
    return true;
  }
  const removed = typeof removeQueuedPeerTask === "function" ? removeQueuedPeerTask(task.taskId) : false;
  if (removed) {
    releasePeerConversationTurn(task.conversationId, task.taskId, { revokeIfCreating: true, reason });
    finalizeTask(task, { state: timedOut ? "timed_out" : "cancelled", errorCode: reason, scrubResult: SECURITY_FAIL_CODES.has(reason) });
    return true;
  }
  let cancelledRunning = false;
  if (task.runId && typeof cancelPeerRun === "function") cancelledRunning = Boolean(cancelPeerRun(task.runId));
  if (!cancelledRunning) {
    const stillQueued = QUEUE.some((q) => q?.peer?.taskId === task.taskId);
    if (!stillQueued) {
      releasePeerConversationTurn(task.conversationId, task.taskId, { revokeIfCreating: true, reason });
      finalizeTask(task, { state: timedOut ? "timed_out" : "cancelled", errorCode: reason, scrubResult: SECURITY_FAIL_CODES.has(reason) });
    }
  }
  return true;
}

/** 轮换密钥或关闭入站时立即中止所有准备中、排队中及运行中的 Peer 任务。 */
export function abortAllPeerTasks(reason = "peer_disabled") {
  let count = 0;
  for (const prep of INFLIGHT_PREPARING) {
    if (!prep.aborted) {
      prep.aborted = true;
      prep.abortReason = reason;
      try { prep.controller.abort(); } catch { /* 重复中止忽略 */ }
      if (!prep.task) count += 1;
    }
  }
  for (const task of TASKS.values()) {
    if (!isTerminal(task.state) && cancelTaskInternal(task, { reason })) count += 1;
  }
  return count;
}

export function _resetPeerBridgeForTest() {
  for (const prep of INFLIGHT_PREPARING) { prep.aborted = true; try { prep.controller.abort(); } catch { /* 重置清理忽略 */ } }
  INFLIGHT_PREPARING.clear();
  for (const t of TASKS.values()) clearTaskTimer(t);
  TASKS.clear();
  IDEM_INDEX.clear();
}

export async function routePeerBridge(req, res, u, p) {
  if (p === "/api/peer/proof") {
    if (req.method !== "GET") return sendPeerJson(req, res, 405, { ok: false, error: "method_not_allowed" });
    const nonce = u.searchParams.get("nonce") || "";
    const r = peerProofFor(nonce, localAddr(req));
    if (!r.ok) return sendPeerJson(req, res, r.status || 403, { ok: false, error: r.error });
    return sendPeerJson(req, res, 200, r.data);
  }

  if (p === "/api/peer/health") {
    if (req.method !== "GET") return sendPeerJson(req, res, 405, { ok: false, error: "method_not_allowed" });
    if (!peerPrincipalOk(req, res)) return;
    const self = resolveLocalPeerProfile(currentEngine(), CFG.port);
    return sendPeerJson(req, res, 200, { ok: true, protocolVersion: PEER_PROTOCOL_VERSION, alias: self.alias, engine: self.engine, modes: [...PEER_MODES], ready: true });
  }

  if (p === "/api/peer/tasks") {
    if (req.method !== "POST") return sendPeerJson(req, res, 405, { ok: false, error: "method_not_allowed" });
    if (!peerPrincipalOk(req, res)) return;
    ensurePeerHooks();
    const principal = req.peerPrincipal;
    const authDomainId = principal.authDomainId || "legacy_v1";
    const authStillValid = () => !prep.aborted && isPeerInboundAuthValid({ principalId: principal.id, epoch: principal.epoch, authDomainId });
    let markCleanupDone;
    const cleanupPromise = new Promise((r) => { markCleanupDone = r; });
    PREP_CLEANUP_PROMISES.add(cleanupPromise);
    const prep = { aborted: false, abortReason: "", controller: new AbortController(), task: null };
    INFLIGHT_PREPARING.add(prep);
    try {
      const b = await readPeerJsonObject(req, res, prep.controller.signal);
      if (!b) return;
      if (!authStillValid()) return sendPeerJson(req, res, 403, { ok: false, error: "peer_auth_revoked" });
      for (const k of Object.keys(b)) {
        if (!ALLOWED_TASK_FIELDS.has(k)) return sendPeerJson(req, res, 400, { ok: false, error: "invalid_field" });
      }
      const mode = typeof b.mode === "string" ? b.mode : "";
      if (!PEER_MODES.includes(mode)) return sendPeerJson(req, res, 400, { ok: false, error: "peer_mode_unsupported" });
      if (typeof b.prompt !== "string" || !b.prompt.trim()) return sendPeerJson(req, res, 400, { ok: false, error: "empty_prompt" });
      if (b.prompt.length > PEER_LIMITS.maxPromptChars || Buffer.byteLength(b.prompt, "utf8") > PEER_LIMITS.maxPromptBytes) {
        return sendPeerJson(req, res, 413, { ok: false, error: "prompt_too_large" });
      }
      const idemKey = b.idempotencyKey === undefined || b.idempotencyKey === null ? "" : String(b.idempotencyKey);
      if (idemKey && !IDEM_RE.test(idemKey)) return sendPeerJson(req, res, 400, { ok: false, error: "invalid_idempotency_key" });
      const syncFlag = Boolean(b.sync);
      if (b.sync !== undefined && typeof b.sync !== "boolean") return sendPeerJson(req, res, 400, { ok: false, error: "invalid_field" });
      const convIdIn = b.conversationId === undefined || b.conversationId === null ? "" : String(b.conversationId);
      const projectIdIn = b.projectId === undefined || b.projectId === null ? null : String(b.projectId).trim();
      if (mode === "chat" && projectIdIn) return sendPeerJson(req, res, 400, { ok: false, error: "chat_disallows_project" });
      if (mode === "chat" && syncFlag) return sendPeerJson(req, res, 400, { ok: false, error: "chat_disallows_sync" });
      if (mode === "review" && !projectIdIn) return sendPeerJson(req, res, 400, { ok: false, error: "project_required" });

      purgeExpiredTasks();
      const engine = currentEngine();
      const idemScope = idemKey ? `${principal.id}:${authDomainId}:${principal.epoch}:${idemKey}` : "";
      const reqHash = idemScope ? crypto.createHash("sha256").update(JSON.stringify([mode, projectIdIn, convIdIn, syncFlag, b.prompt])).digest("hex") : "";
      if (idemScope) {
        const hit = IDEM_INDEX.get(idemScope);
        if (hit) {
          if (hit.hash !== reqHash) return sendPeerJson(req, res, 409, { ok: false, error: "idem_conflict" });
          const ex = TASKS.get(hit.taskId);
          if (ex && !isTaskExpired(ex)) {
            return sendPeerJson(req, res, 200, { ok: true, duplicate: true, taskId: ex.taskId, conversationId: ex.conversationId, state: ex.state, mode: ex.mode });
          }
        }
      }
      if (activeTaskCount() >= PEER_LIMITS.maxConcurrent) return sendPeerJson(req, res, 429, { ok: false, error: "peer_busy" });

      let projInfo = null, targetCwd = "";
      if (mode === "chat") {
        try { targetCwd = ensurePeerEmptyChatDir(); }
        catch (e) { return sendPeerJson(req, res, 500, { ok: false, error: e?.code || "peer_chat_dir_invalid" }); }
      } else {
        projInfo = resolveReviewProject(projectIdIn);
        if (!projInfo.ok) return sendPeerJson(req, res, projInfo.status, { ok: false, error: projInfo.error });
        targetCwd = projInfo.realRoot;
      }

      let conv = null, expectResume = false;
      if (convIdIn) {
        const lookup = getPeerConversation(convIdIn, {
          principalId: principal.id, credentialEpoch: principal.epoch, authDomainId, engine, mode,
          projectId: mode === "review" ? projInfo.proj.id : null,
          projectRoot: mode === "review" ? projInfo.realRoot : null,
          projectDev: mode === "review" ? projInfo.dev : null,
          projectIno: mode === "review" ? projInfo.ino : null,
        });
        if (!lookup.ok) return sendPeerJson(req, res, lookup.status || 404, { ok: false, error: lookup.error });
        conv = lookup.rec;
        expectResume = Boolean(conv.actualSessionId);
      }

      if (mode === "review" && syncFlag) {
        const syncGate = preflightReviewSyncGates(projInfo.realRoot);
        if (!syncGate.ok) return sendPeerJson(req, res, syncGate.status, { ok: false, error: syncGate.error });
      }

      evictTasksForCapacity();
      const taskId = `pt_${crypto.randomBytes(12).toString("hex")}`;
      const timeoutMs = mode === "review" ? PEER_LIMITS.reviewTimeoutMs : PEER_LIMITS.chatTimeoutMs;
      const task = {
        taskId, queueId: null, runId: null, principalId: principal.id, credentialEpoch: principal.epoch, authDomainId,
        conversationId: conv?.conversationId || "", mode, state: "preparing", errorCode: "", resultText: "", truncated: false,
        denied: [], deniedTotal: 0, deniedTruncated: false, createdAt: Date.now(), startedAt: null, finishedAt: null,
        durationMs: 0, timedOut: false, cancelledByCaller: false, cleanupPending: false, deadlineTimer: null, prepController: prep.controller,
      };
      prep.task = task;
      TASKS.set(taskId, task);
      if (idemScope) IDEM_INDEX.set(idemScope, { hash: reqHash, taskId });
      task.deadlineTimer = setTimeout(() => { cancelTaskInternal(task, { reason: "peer_timeout", timedOut: true }); }, timeoutMs);
      task.deadlineTimer.unref?.();

      const failPrep = (status, error, { releaseIdem = true, scrubResult = false } = {}) => {
        releasePeerConversationTurn(task.conversationId, taskId, { revokeIfCreating: true, reason: error });
        finalizeTask(task, { state: task.timedOut ? "timed_out" : (task.cancelledByCaller ? "cancelled" : "failed"), errorCode: error, scrubResult });
        if (releaseIdem && idemScope && IDEM_INDEX.get(idemScope)?.taskId === taskId) IDEM_INDEX.delete(idemScope);
        return sendPeerJson(req, res, status, { ok: false, error });
      };

      if (mode === "review" && syncFlag) {
        const gitTrust = await checkGitTrustReadOnly(projInfo.realRoot, { signal: prep.controller.signal });
        if (!authStillValid() || isTerminal(task.state)) return failPrep(403, task.errorCode || "peer_auth_revoked", { scrubResult: true });
        if (!gitTrust.trusted) return failPrep(403, gitTrust.error || "peer_git_untrusted");
        const preFetchProj = resolveReviewProject(projectIdIn);
        if (!preFetchProj.ok || preFetchProj.realRoot !== projInfo.realRoot || preFetchProj.dev !== projInfo.dev || preFetchProj.ino !== projInfo.ino) {
          return failPrep(409, "peer_project_changed", { scrubResult: true });
        }
        const fetchRes = await runHardenedGitFetch(projInfo.realRoot, { timeout: 20000, signal: prep.controller.signal });
        if (!authStillValid() || isTerminal(task.state)) return failPrep(403, task.errorCode || "peer_auth_revoked", { scrubResult: true });
        if (!fetchRes.ok) return failPrep(502, fetchRes.error || "git_fetch_failed");
        const reProj = resolveReviewProject(projectIdIn);
        if (!reProj.ok || reProj.realRoot !== projInfo.realRoot || reProj.dev !== projInfo.dev || reProj.ino !== projInfo.ino) {
          return failPrep(409, "peer_project_changed", { scrubResult: true });
        }
        const postGate = preflightReviewSyncGates(reProj.realRoot);
        if (!postGate.ok) return failPrep(postGate.status, postGate.error);
        const postGit = await checkGitTrustReadOnly(reProj.realRoot, { signal: prep.controller.signal });
        if (!authStillValid() || isTerminal(task.state)) return failPrep(403, task.errorCode || "peer_auth_revoked", { scrubResult: true });
        if (!postGit.trusted) return failPrep(403, postGit.error || "peer_git_untrusted");
      }

      if (!conv) {
        const created = createPeerConversation({
          principalId: principal.id, credentialEpoch: principal.epoch, authDomainId, engine, mode,
          projectId: mode === "review" ? projInfo.proj.id : null,
          projectRoot: mode === "review" ? projInfo.realRoot : "",
          projectDev: mode === "review" ? projInfo.dev : null,
          projectIno: mode === "review" ? projInfo.ino : null,
        });
        if (!created.ok) return failPrep(created.status || 500, created.error);
        conv = created.rec;
        task.conversationId = conv.conversationId;
      } else {
        const reConv = validatePeerConversationForRun({
          taskId, conversationId: conv.conversationId, principalId: principal.id, credentialEpoch: principal.epoch,
          authDomainId, expectedActualSessionId: conv.actualSessionId || "",
        }, { expectedCwd: targetCwd, checkBudget: true, checkEmptyChatDir: mode === "chat" });
        if (!reConv.ok) return failPrep(reConv.reason === "conversation_turn_limit" || reConv.reason === "conversation_budget_exceeded" ? 429 : 404, reConv.reason === "conversation_turn_limit" || reConv.reason === "conversation_budget_exceeded" ? reConv.reason : "conversation_not_found", { scrubResult: true });
      }
      const resv = reservePeerConversationTurn(conv.conversationId, taskId);
      if (!resv.ok) return failPrep(resv.status || 429, resv.error, { scrubResult: true });

      if (!authStillValid() || isTerminal(task.state)) return failPrep(403, task.errorCode || "peer_auth_revoked", { scrubResult: true });
      const policy = buildPeerPolicy({ mode, projectRoot: mode === "review" ? projInfo.realRoot : "", allowReadOnly: mode === "review" });
      const peerSpec = Object.freeze({
        taskId, principalId: principal.id, credentialEpoch: principal.epoch, authDomainId,
        conversationId: conv.conversationId, expectedActualSessionId: conv.actualSessionId || "",
        expectResume, mode, projectId: mode === "review" ? projInfo.proj.id : null,
        projectRoot: mode === "review" ? projInfo.realRoot : "",
        projectDev: mode === "review" ? projInfo.dev : null,
        projectIno: mode === "review" ? projInfo.ino : null, policy,
      });
      task.prepController = null;
      task.state = "queued";
      const item = enqueue({ message: b.prompt, sessionId: conv.actualSessionId || undefined, cwd: targetCwd, projectId: mode === "review" ? projInfo.proj.id : null, internal: true, unattended: true, permissionMode: "default", timeoutMs, peer: peerSpec });
      if (!item) return failPrep(500, "peer_enqueue_failed");
      task.queueId = item.id;
      return sendPeerJson(req, res, 202, { ok: true, taskId, conversationId: conv.conversationId, state: task.state, mode });
    } finally {
      if (prep.task) prep.task.cleanupPending = false;
      INFLIGHT_PREPARING.delete(prep);
      PREP_CLEANUP_PROMISES.delete(cleanupPromise);
      markCleanupDone();
    }
  }

  if (p === "/api/peer/task") {
    if (req.method !== "GET") return sendPeerJson(req, res, 405, { ok: false, error: "method_not_allowed" });
    if (!peerPrincipalOk(req, res)) return;
    const id = u.searchParams.get("id") || "";
    if (!TASK_ID_RE.test(id)) return sendPeerJson(req, res, 404, { ok: false, error: "task_not_found" });
    const task = TASKS.get(id);
    const domain = req.peerPrincipal.authDomainId || "legacy_v1";
    if (!task || task.principalId !== req.peerPrincipal.id || task.credentialEpoch !== req.peerPrincipal.epoch || task.authDomainId !== domain) {
      return sendPeerJson(req, res, 404, { ok: false, error: "task_not_found" });
    }
    if (isTaskExpired(task)) {
      TASKS.delete(id);
      purgeExpiredTasks();
      return sendPeerJson(req, res, 404, { ok: false, error: "task_not_found" });
    }
    const offset = Number.parseInt(u.searchParams.get("offset") || "0", 10);
    const limit = Number.parseInt(u.searchParams.get("limit") || String(PEER_LIMITS.defaultPageLimit), 10);
    return sendPeerJson(req, res, 200, buildTaskResponse(task, {
      offset: Number.isFinite(offset) ? offset : 0,
      limit: Number.isFinite(limit) ? limit : PEER_LIMITS.defaultPageLimit,
    }));
  }

  if (p === "/api/peer/abort") {
    if (req.method !== "POST") return sendPeerJson(req, res, 405, { ok: false, error: "method_not_allowed" });
    if (!peerPrincipalOk(req, res)) return;
    const b = await readPeerJsonObject(req, res);
    if (!b) return;
    for (const k of Object.keys(b)) {
      if (!ALLOWED_ABORT_FIELDS.has(k)) return sendPeerJson(req, res, 400, { ok: false, error: "invalid_field" });
    }
    const id = typeof b.id === "string" ? b.id : "";
    if (!TASK_ID_RE.test(id)) return sendPeerJson(req, res, 404, { ok: false, error: "task_not_found" });
    const task = TASKS.get(id);
    const domain = req.peerPrincipal.authDomainId || "legacy_v1";
    if (!task || task.principalId !== req.peerPrincipal.id || task.credentialEpoch !== req.peerPrincipal.epoch || task.authDomainId !== domain) {
      return sendPeerJson(req, res, 404, { ok: false, error: "task_not_found" });
    }
    if (isTaskExpired(task)) {
      TASKS.delete(id);
      return sendPeerJson(req, res, 404, { ok: false, error: "task_not_found" });
    }
    cancelTaskInternal(task, { reason: "peer_cancelled" });
    return sendPeerJson(req, res, 200, { ok: true, taskId: task.taskId, state: task.state });
  }

  if (p === "/api/peer" || p.startsWith("/api/peer/")) {
    return sendPeerJson(req, res, 404, { ok: false, error: "not_found" });
  }
  return NEXT;
}
