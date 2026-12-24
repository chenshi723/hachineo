// ─────────────────────────────────────────────────────────────────────
//  codex-compact.mjs —— Codex thread/compact/start 异步等待器与 Token 提取（L1）
//
//  codex app-server 的 thread/compact/start RPC 会立即返回 {}，并在后台异步推送：
//    turn/started -> item/started(contextCompaction)
//    -> [可选 A: 压缩前 LLM 用量] -> [B: 零分项重算估算]
//    -> item/completed(contextCompaction) / thread/compacted -> [可选后置用量] -> turn/completed
//  本模块在发起 RPC 前挂载防泄漏通知与退出监听，准确等待异步压缩结束并提取压缩后上下文。
// ─────────────────────────────────────────────────────────────────────
import { redactLiveOutput } from "./codex-guard.mjs";
import {
  createCompactUsageTracker,
  extractCompactPayload,
  extractPositiveTokens,
  extractUsageTokens,
} from "./codex-compact-usage.mjs";

export { extractPositiveTokens, extractUsageTokens };

const DEFAULT_COMPACT_TIMEOUT_MS = 120_000;
const DEFAULT_QUIET_SETTLE_MS = 300;
const ERROR_GRACE_MS = 150;

function hasSyncCompactPayload(res) {
  if (!res || typeof res !== "object") return false;
  return res.postTokens != null
    || res.post_tokens != null
    || res.post != null
    || res.compacted === true
    || (typeof res.summary === "string" && res.summary.trim().length > 0);
}

function extractErrorMessage(raw, fallback = "Codex compact failed") {
  let msg = "";
  if (typeof raw === "string") msg = raw.trim();
  else if (raw && typeof raw === "object") {
    if (typeof raw.error?.message === "string" && raw.error.message.trim()) msg = raw.error.message.trim();
    else if (typeof raw.message === "string" && raw.message.trim()) msg = raw.message.trim();
    else if (typeof raw.error === "string" && raw.error.trim()) msg = raw.error.trim();
    else {
      try { msg = JSON.stringify(raw); } catch { /* 序列化错误对象失败时回退默认文案 */ }
    }
  }
  return redactLiveOutput(msg || fallback);
}

function invokeCompactRpc(client, tid) {
  return typeof client.threadCompact === "function"
    ? client.threadCompact({ threadId: tid })
    : client.request("thread/compact/start", { threadId: tid });
}

function failOutcome(threadId, error, extra = {}) {
  return {
    ok: false, compacted: false, threadId,
    post: null, estimated: false, usageSource: "unknown", summary: "", error, ...extra,
  };
}

/**
 * 在已有 Codex 客户端上执行 thread/compact/start 并等待异步压缩收敛：
 *   - mock 客户端（无 addNotificationListener）或同步返回压缩结果的响应立即收敛
 *   - 真实 app-server 返回 {} 后等待 turn/completed（或无 turn 包装的 thread/compacted 静默收敛）
 *   - 绝不把压缩前 LLM 调用的输入 token 误判为压缩后 postTokens，也绝不把未知 post 伪造成 0
 */
export async function runCodexCompactOnClient({
  client,
  threadId,
  timeoutMs = DEFAULT_COMPACT_TIMEOUT_MS,
  quietSettleMs = DEFAULT_QUIET_SETTLE_MS,
  signal = null,
  isAborted = null,
} = {}) {
  const tid = String(threadId || "").trim();
  if (!client) return failOutcome(tid, "missing_codex_client");
  if (!tid) return failOutcome("", "missing_session_id");
  if (signal?.aborted || isAborted?.()) {
    return failOutcome(tid, "aborted", { turnActiveOnExit: false });
  }

  const canListen = typeof client.addNotificationListener === "function";
  if (!canListen) {
    try {
      const res = await invokeCompactRpc(client, tid);
      const parsed = extractCompactPayload(res);
      const usageSource = parsed.post !== null ? (parsed.estimated ? "estimated" : "actual") : "unknown";
      return {
        ok: true, compacted: true, threadId: tid,
        post: parsed.post, estimated: parsed.estimated, usageSource, summary: parsed.summary, result: res,
      };
    } catch (err) {
      return failOutcome(tid, extractErrorMessage(err));
    }
  }

  const effTimeout = Math.max(50, Number(timeoutMs) || DEFAULT_COMPACT_TIMEOUT_MS);
  const effQuiet = Math.max(10, Number(quietSettleMs) || DEFAULT_QUIET_SETTLE_MS);

  let settled = false;
  let resolveDone = null;
  const donePromise = new Promise((r) => { resolveDone = r; });

  const tracker = createCompactUsageTracker({ threadId: tid });
  let sawTurnStarted = false;
  let terminalError = "";
  let errorTurnId = "";
  let timeoutTimer = null;
  let quietTimer = null;
  let errGraceTimer = null;
  let offNotif = null;
  let offExit = null;

  const clearTimers = () => {
    if (timeoutTimer) { clearTimeout(timeoutTimer); timeoutTimer = null; }
    if (quietTimer) { clearTimeout(quietTimer); quietTimer = null; }
    if (errGraceTimer) { clearTimeout(errGraceTimer); errGraceTimer = null; }
  };

  const finish = (outcome) => {
    if (settled) return;
    settled = true;
    clearTimers();
    resolveDone(outcome);
  };

  const armQuietTimer = () => {
    if (settled || sawTurnStarted) return;
    if (quietTimer) clearTimeout(quietTimer);
    quietTimer = setTimeout(() => {
      quietTimer = null;
      if (!settled && !sawTurnStarted) {
        const snap = tracker.getSnapshot();
        finish({
          ok: true, compacted: true, threadId: tid,
          post: snap.post, estimated: snap.estimated, usageSource: snap.usageSource, summary: snap.summary,
        });
      }
    }, effQuiet);
    quietTimer.unref?.();
  };

  const armErrGraceTimer = () => {
    if (settled || sawTurnStarted) return;
    if (errGraceTimer) clearTimeout(errGraceTimer);
    errGraceTimer = setTimeout(() => {
      errGraceTimer = null;
      if (!settled && !sawTurnStarted) {
        tracker.reset();
        finish(failOutcome(tid, terminalError || "Codex compaction error"));
      }
    }, ERROR_GRACE_MS);
    errGraceTimer.unref?.();
  };

  const sendInterruptBestEffort = () => {
    const activeTurnId = tracker.getSnapshot().activeTurnId;
    if (activeTurnId && typeof client.turnInterrupt === "function" && !client.closed) {
      try {
        Promise.resolve(client.turnInterrupt({ threadId: tid, turnId: activeTurnId }, 3000))
          .catch(() => { /* 中止或超时压缩时的 turn/interrupt 失败可忽略 */ });
      } catch { /* 同步抛出 turn/interrupt 异常可忽略 */ }
    }
  };

  const triggerAbort = () => {
    sendInterruptBestEffort();
    tracker.reset();
    finish(failOutcome(tid, "aborted", { turnActiveOnExit: Boolean(sawTurnStarted) }));
  };

  const onNotif = (method, params = {}) => {
    if (settled) return;
    if (isAborted?.()) { triggerAbort(); return; }
    const m = String(method || "");
    const p = params && typeof params === "object" ? params : {};
    const notifTid = p.threadId ?? p.thread_id ?? p.thread?.id;
    if (notifTid && String(notifTid) !== tid) return;
    const notifTurnId = String(p.turnId ?? p.turn_id ?? p.turn?.id ?? p.item?.turnId ?? p.item?.turn_id ?? "").trim();

    if (m === "turn/started") {
      if (!tracker.onTurnStarted(notifTurnId, { allowTurnSwitch: false })) return;
      sawTurnStarted = true;
      const boundTurn = tracker.getSnapshot().activeTurnId;
      if (boundTurn && errorTurnId && errorTurnId !== boundTurn) { terminalError = ""; errorTurnId = ""; }
      if (quietTimer) { clearTimeout(quietTimer); quietTimer = null; }
      if (errGraceTimer) { clearTimeout(errGraceTimer); errGraceTimer = null; }
      return;
    }

    // 严格绑定到本次压缩的 turnId：来自前序旧轮次的 item/compacted/tokenUsage/error 绝不串轮污染
    if (!tracker.turnMatches(notifTurnId)) return;

    if (m === "item/started") {
      tracker.onItemStarted(p.item, notifTurnId, notifTid ? String(notifTid) : tid);
      return;
    }

    if (m === "item/completed") {
      const r = tracker.onItemCompleted(p.item, notifTurnId, notifTid ? String(notifTid) : tid);
      if (r.accepted && r.completed && !r.duplicate && !sawTurnStarted) {
        if (errGraceTimer) { clearTimeout(errGraceTimer); errGraceTimer = null; }
        armQuietTimer();
      }
      return;
    }

    if (m === "thread/compacted") {
      const r = tracker.onThreadCompacted(p, notifTurnId, notifTid ? String(notifTid) : tid);
      if (r.accepted && r.completed && (!r.duplicate || r.postUpdated) && !sawTurnStarted) {
        if (errGraceTimer) { clearTimeout(errGraceTimer); errGraceTimer = null; }
        armQuietTimer();
      }
      return;
    }

    if (m === "thread/tokenUsage/updated") {
      const r = tracker.onTokenUsage(p.tokenUsage ?? p.token_usage ?? p, notifTurnId, notifTid ? String(notifTid) : tid);
      if (r.kind === "post" && !sawTurnStarted && quietTimer) armQuietTimer();
      return;
    }

    if (m === "error") {
      if (p.willRetry === true) return;
      terminalError = extractErrorMessage(p.error ?? p, "Codex compaction error");
      if (notifTurnId) errorTurnId = notifTurnId;
      const snap = tracker.getSnapshot();
      if (!sawTurnStarted && !snap.sawCompacted) armErrGraceTimer();
      return;
    }

    if (m === "turn/completed") {
      const snap = tracker.getSnapshot();
      // 未观察到任何压缩 turn/started 或压缩证据前，晚到的前序 turn/completed 绝不能确认本次压缩完成
      if (!sawTurnStarted && !snap.sawCompacted && !snap.sawCompactEvidence) return;
      const status = String(p.turn?.status || "completed").toLowerCase();
      const turnErr = p.turn?.error;
      if (status === "failed" || turnErr) {
        tracker.reset();
        finish(failOutcome(tid, extractErrorMessage(turnErr || terminalError || "Codex compaction failed")));
      } else if (status === "interrupted" || status === "cancelled" || status === "canceled") {
        tracker.reset();
        finish(failOutcome(tid, "Codex compaction interrupted"));
      } else if (terminalError && !snap.sawCompacted) {
        tracker.reset();
        finish(failOutcome(tid, terminalError));
      } else if (!snap.sawCompacted) {
        tracker.reset();
        finish(failOutcome(tid, snap.sawCompactEvidence
          ? "Codex compaction unconfirmed (start-only without completion)"
          : "Codex compaction ended without compaction evidence"));
      } else {
        finish({
          ok: true, compacted: true, threadId: tid,
          post: snap.post, estimated: snap.estimated, usageSource: snap.usageSource, summary: snap.summary,
          ...(snap.prePhaseTokens !== null ? { prePhaseTokens: snap.prePhaseTokens } : {}),
        });
      }
    }
  };

  try {
    offNotif = client.addNotificationListener(onNotif);
    if (typeof client.onExit === "function") {
      offExit = client.onExit((payload) => {
        const code = payload?.code ?? null;
        const sig = payload?.signal ?? null;
        tracker.reset();
        finish(failOutcome(tid, `CODEX_EXITED: codex app-server exited during compaction (code=${code}, signal=${sig})`));
      });
    }
    if (signal) signal.addEventListener("abort", triggerAbort, { once: true });

    timeoutTimer = setTimeout(() => {
      timeoutTimer = null;
      sendInterruptBestEffort();
      tracker.reset();
      finish(failOutcome(tid, `CODEX_COMPACT_TIMEOUT: compaction timed out after ${effTimeout}ms`, { turnActiveOnExit: Boolean(sawTurnStarted) }));
    }, effTimeout);
    timeoutTimer.unref?.();

    if (client.closed) {
      return failOutcome(tid, "CODEX_EXITED: codex client closed");
    }

    let rpcPromise;
    try {
      rpcPromise = Promise.resolve(invokeCompactRpc(client, tid));
    } catch (err) {
      return failOutcome(tid, extractErrorMessage(err));
    }
    rpcPromise.catch(() => { /* 错误由下方竞态结果分支接管，避免未捕获拒绝 */ });

    const race = await Promise.race([
      rpcPromise.then((res) => ({ kind: "rpc", res }), (err) => ({ kind: "rpc_err", err })),
      donePromise.then((out) => ({ kind: "done", out })),
    ]);

    if (race.kind === "done") return race.out;
    if (race.kind === "rpc_err") return failOutcome(tid, extractErrorMessage(race.err));

    const res = race.res;
    if (signal?.aborted || isAborted?.()) {
      triggerAbort();
      return failOutcome(tid, "aborted", { turnActiveOnExit: Boolean(sawTurnStarted) });
    }
    if (hasSyncCompactPayload(res)) {
      const parsed = extractCompactPayload(res);
      const snap = tracker.getSnapshot();
      const post = parsed.post !== null ? parsed.post : snap.post;
      const estimated = parsed.post !== null ? parsed.estimated : snap.estimated;
      const usageSource = post !== null ? (estimated ? "estimated" : "actual") : "unknown";
      return {
        ok: true, compacted: true, threadId: tid,
        post, estimated, usageSource, summary: parsed.summary || snap.summary, result: res,
      };
    }

    const out = await donePromise;
    return { ...out, result: out.result !== undefined ? out.result : res };
  } finally {
    clearTimers();
    try { offNotif?.(); } catch { /* 解绑通知监听异常可忽略 */ }
    try { offExit?.(); } catch { /* 解绑退出监听异常可忽略 */ }
    if (signal) {
      try { signal.removeEventListener("abort", triggerAbort); } catch { /* 解绑 abort 监听异常可忽略 */ }
    }
  }
}
