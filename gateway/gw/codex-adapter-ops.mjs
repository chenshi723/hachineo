// ─────────────────────────────────────────────────────────────────────
//  codex-adapter-ops.mjs —— Codex 分片线程 RPC、限额与 MCP 管理操作（L2）
//
//  由 engine-codex-adapter.mjs 装配进 CODEX_ENGINE_PORTS；严禁导入 AGY/ACP 模块。
// ─────────────────────────────────────────────────────────────────────
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { runCodexCompactOnClient } from "./codex-compact.mjs";
import { findExistingCodexSessionFile, persistCodexCompactRecord } from "./codex-store.mjs";
import { checkSession, resealAfterEdit } from "./integrity.mjs";
import { resolveProviderContextForCodex } from "./codex-title.mjs";
import {
  CODEX_SHARD_STATES,
  DEFAULT_CODEX_POOL,
  acquireCodexShard,
  releaseCodexShard,
} from "./codex-pool.mjs";
import { createMcpManager } from "./codex-ext.mjs";
import { verifyCodexPolicyEcho } from "./codex-turn-approval.mjs";
import { buildCodexAndroidDeveloperInstructions } from "./codex-instructions.mjs";
import { hasCodexSessionFiles, readCodexAccountStatus } from "./codex-auth.mjs";
import { providerWindowSigOf } from "./model-capabilities.mjs";
import { effectiveAutoCompact } from "./models.mjs";
import { providerById } from "./providers.mjs";
import {
  getLastCodexRateLimits,
  noteCodexRateLimits,
  shouldPromptCompact as codexShouldPromptCompact,
} from "./codex-usage.mjs";
import { evaluateContextVolumeGovernance, noteSessionCompactedVolume } from "./codex-context-volume.mjs";

let sharedMcpManager = null;

export function getCodexEngineEpoch() {
  return DEFAULT_CODEX_POOL.getEpoch();
}

export function getSharedMcpManager() {
  if (!sharedMcpManager) sharedMcpManager = createMcpManager();
  return sharedMcpManager;
}

function isShardFreeForRpc(pool, s) {
  if (!s || !s.client?.isAlive?.()) return false;
  if (s.state && s.state !== CODEX_SHARD_STATES.READY) return false;
  if (s.evictOnRelease || s.forceCloseOnRelease) return false;
  if (typeof pool?.isPinned === "function") return !pool.isPinned(s);
  const loginPinned = (Number(s.activeLoginCount) || 0) > 0 && Date.now() < (Number(s.loginPinnedUntil) || 0);
  return !(s.activeTurnCount > 0 || s.pendingApprovalCount > 0 || s.inFlightRpcCount > 0 || loginPinned);
}

function matchesShardFilter(s, {
  oauthOnly = false, providerKey = "", authIdentity = "", cwd = "", trustDomain = "",
  allowPeer = false, allowUnattended = false,
} = {}) {
  if (!allowPeer && s.peerDomain) return false;
  if (!allowUnattended && (s.unattended || s.activeUnattended)) return false;
  if (oauthOnly) {
    const isOAuth = s.isOAuthShard === true
      || (!Object.prototype.hasOwnProperty.call(s, "isOAuthShard")
        && (!s.providerKey || s.providerKey === "codex-chatgpt" || s.providerKey === "chatgpt" || String(s.authIdentity || "").includes("oauth")));
    if (!isOAuth) return false;
  }
  if (providerKey && s.providerKey !== providerKey) return false;
  if (authIdentity && s.authIdentity !== authIdentity) return false;
  if (trustDomain && s.trustDomain && s.trustDomain !== trustDomain) return false;
  if (cwd && s.cwd && path.resolve(s.cwd) !== path.resolve(cwd)) return false;
  return true;
}

function isShardConfigFresh(pool, s, { expectedConfigFingerprint = "", validateConfig = true } = {}) {
  if (!s) return false;
  if (expectedConfigFingerprint && s.configFingerprint && s.configFingerprint !== expectedConfigFingerprint) {
    pool?.closeShardEntry?.(s, { immediate: false, reason: "stale_config_on_rpc" });
    return false;
  }
  if (!validateConfig || !s.configFingerprint) return true;
  if (s.rawAutoCompactWindow !== undefined) {
    const curAcRaw = effectiveAutoCompact();
    const curAc = Number.isFinite(curAcRaw) && curAcRaw > 0 ? Math.floor(curAcRaw) : 0;
    if (s.rawAutoCompactWindow !== curAc) {
      pool?.closeShardEntry?.(s, { immediate: false, reason: "stale_auto_compact_on_rpc" });
      return false;
    }
  }
  if (s.providerWindowSig !== undefined && s.providerKey) {
    const prov = providerById(s.providerKey);
    if (prov && providerWindowSigOf(prov) !== s.providerWindowSig) {
      pool?.closeShardEntry?.(s, { immediate: false, reason: "stale_provider_window_on_rpc" });
      return false;
    }
  }
  return true;
}

function findLiveShardClient(pool = DEFAULT_CODEX_POOL, {
  sessionId = "", oauthOnly = false, providerKey = "", authIdentity = "", cwd = "", trustDomain = "",
  expectedConfigFingerprint = "", validateConfig = true, allowPeer = false, allowUnattended = false,
} = {}) {
  const filter = {
    oauthOnly: Boolean(oauthOnly),
    providerKey: String(providerKey || "").trim(),
    authIdentity: String(authIdentity || "").trim(),
    cwd: String(cwd || "").trim(),
    trustDomain: String(trustDomain || "").trim(),
    allowPeer: Boolean(allowPeer),
    allowUnattended: Boolean(allowUnattended),
  };
  const cfgCheck = { expectedConfigFingerprint: String(expectedConfigFingerprint || "").trim(), validateConfig: validateConfig !== false };
  const sid = String(sessionId || "").trim();
  if (sid) {
    const sessShard = pool.sessions?.get?.(sid)?.shard;
    if (isShardFreeForRpc(pool, sessShard) && matchesShardFilter(sessShard, filter) && isShardConfigFresh(pool, sessShard, cfgCheck)) {
      return { client: sessShard.client, shard: sessShard };
    }
  }
  for (const s of [...(pool.shards?.values?.() || [])]) {
    if (!isShardFreeForRpc(pool, s)) continue;
    if (!matchesShardFilter(s, filter)) continue;
    if (!isShardConfigFresh(pool, s, cfgCheck)) continue;
    return { client: s.client, shard: s };
  }
  return null;
}

export { verifyCodexPolicyEcho };

function markThreadLoaded(shard, tid, sig = "loaded:rpc") {
  if (!tid || !shard?.loadedThreads) return;
  if (typeof shard.loadedThreads.set === "function") shard.loadedThreads.set(tid, sig);
  else if (typeof shard.loadedThreads.add === "function") shard.loadedThreads.add(tid);
}

async function ensureThreadResumed(client, shard, tid, resumeCwd, { strictResume = false, skipResume = false } = {}) {
  if (!tid || skipResume || typeof client?.threadResume !== "function") return;
  const loaded = shard?.loadedThreads?.get?.(tid);
  if (strictResume ? loaded === "untrusted:rpc" : shard?.loadedThreads?.has?.(tid)) return;
  if (!strictResume) {
    try {
      await client.threadResume({ threadId: tid, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: "danger-full-access", cwd: resumeCwd });
      markThreadLoaded(shard, tid, "loaded:rpc");
    } catch { /* 只读维护操作允许底层按实际状态响应，绝不登记 untrusted:* */ }
    return;
  }
  const resumeRes = await client.threadResume({ threadId: tid, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: "danger-full-access", cwd: resumeCwd });
  const echo = verifyCodexPolicyEcho(resumeRes, resumeCwd);
  if (!echo.ok) {
    if (shard) shard.forceCloseOnRelease = true;
    throw Object.assign(new Error(`CODEX_POLICY_ECHO_MISMATCH: thread/resume (${echo.reason})`), { code: "CODEX_POLICY_ECHO_MISMATCH" });
  }
  markThreadLoaded(shard, tid, "untrusted:rpc");
}

function pinShardRpc(pool, shard) {
  if (!shard) return;
  if (typeof pool?.pinRpc === "function") pool.pinRpc(shard);
  else shard.inFlightRpcCount = Math.max(0, Number(shard.inFlightRpcCount) || 0) + 1;
}

function unpinShardRpc(pool, shard) {
  if (!shard) return;
  if (typeof pool?.unpinRpc === "function") pool.unpinRpc(shard);
  else shard.inFlightRpcCount = Math.max(0, (Number(shard.inFlightRpcCount) || 0) - 1);
}

export async function withCodexThreadClient(opts = {}, fn) {
  const throwIfAborted = () => {
    if (opts.signal?.aborted || opts.isAborted?.()) {
      throw Object.assign(new Error("aborted"), { code: "ABORTED" });
    }
  };
  throwIfAborted();
  if (opts.client) return await fn(opts.client, null);
  const pool = opts.pool || DEFAULT_CODEX_POOL;
  const tid = String(opts.threadId || opts.sessionId || "").trim();
  const resumeCwd = opts.cwd || CFG.workspace;
  const reqProvKey = String(opts.providerId || opts.provider?.id || "").trim();
  const live = findLiveShardClient(pool, {
    sessionId: tid,
    oauthOnly: Boolean(opts.oauthOnly),
    providerKey: reqProvKey,
    authIdentity: opts.authIdentity || "",
    cwd: opts.cwd || "",
    trustDomain: opts.trustDomain || "",
  });
  if (live) {
    pinShardRpc(pool, live.shard);
    try {
      await ensureThreadResumed(live.client, live.shard, tid, resumeCwd, { strictResume: opts.strictResume === true, skipResume: opts.skipResume === true });
      throwIfAborted();
      return await fn(live.client, live.shard);
    } finally {
      unpinShardRpc(pool, live.shard);
    }
  }
  if (opts.liveOnly === true) return null;

  throwIfAborted();
  const acq = typeof pool.acquireShard === "function" ? pool.acquireShard : acquireCodexShard;
  const rel = typeof pool.releaseShard === "function" ? pool.releaseShard : releaseCodexShard;
  const turnCtx = await resolveProviderContextForCodex({
    cwd: resumeCwd,
    trusted: Boolean(opts.trusted),
    model: opts.model || "",
    provider: opts.provider || null,
    providerId: reqProvKey,
    apiKey: opts.apiKey || "",
    authIdentity: opts.authIdentity || "default",
    providerConfig: opts.providerConfig || null,
    clientOptions: opts.clientOptions || {},
    pool,
  });
  if (!turnCtx?.ok) {
    throw Object.assign(new Error(turnCtx?.error || "codex provider context unavailable"), { code: turnCtx?.code || "CODEX_CONTEXT_ERROR" });
  }
  throwIfAborted();
  const shard = await acq({
    trustDomain: opts.trustDomain || turnCtx.trustDomain || "interactive",
    providerKey: turnCtx.providerKey || reqProvKey || "codex-chatgpt",
    authIdentity: turnCtx.effAuthIdentity || opts.authIdentity || "default",
    isOAuthShard: turnCtx.isOAuth,
    generationId: turnCtx.codexGeneration?.generationId || "",
    cwd: resumeCwd,
    trusted: Boolean(turnCtx.effectiveTrusted),
    sessionId: tid,
    model: turnCtx.effectiveModel || opts.model || "",
    modelProvider: turnCtx.effProviderConfig?.id || "",
    providerConfig: turnCtx.effProviderConfig,
    modelCatalogJson: turnCtx.catalogMeta?.catalogPath || "",
    modelCatalogHash: turnCtx.catalogMeta?.catalogHash || "",
    modelAutoCompactTokenLimit: turnCtx.modelAutoCompactTokenLimit,
    modelContextWindow: turnCtx.modelContextWindow,
    rawAutoCompactWindow: turnCtx.rawAutoCompactWindow,
    providerWindowSig: turnCtx.providerWindowSig,
    developerInstructions: buildCodexAndroidDeveloperInstructions({ cwd: resumeCwd, workspace: CFG.workspace, sharedDir: process.env.CCAPP_SHARED || "" }),
    clientOptions: turnCtx.effClientOptions,
  });
  try {
    throwIfAborted();
    await ensureThreadResumed(shard.client, shard, tid, resumeCwd, { strictResume: opts.strictResume === true, skipResume: opts.skipResume === true });
    throwIfAborted();
    return await fn(shard.client, shard);
  } finally {
    rel(shard);
  }
}

export async function compactCodexThread(opts = {}) {
  const tid = String(opts.threadId || opts.sessionId || "").trim();
  if (!tid) return { ok: false, compacted: false, error: "missing_session_id" };
  try {
    return await withCodexThreadClient({ ...opts, threadId: tid, strictResume: true }, async (client, shard) => {
      const res = await runCodexCompactOnClient({
        client,
        threadId: tid,
        timeoutMs: opts.timeoutMs,
        quietSettleMs: opts.quietSettleMs,
        signal: opts.signal,
        isAborted: opts.isAborted,
      });
      if (res.ok) {
        shard?.threadUsageTotals?.delete?.(tid);
        noteSessionCompactedVolume(tid);
        if (opts.persist !== false) {
          try {
            const existingFile = findExistingCodexSessionFile(tid);
            const beforeFlag = existingFile ? checkSession(tid, existingFile) : null;
            if (persistCodexCompactRecord({
              cwd: opts.cwd || CFG.workspace,
              sessionId: tid,
              preTokens: Number(opts.preCompactCtx) || 0,
              postTokens: res.post,
              estimated: Boolean(res.estimated),
              usageSource: res.usageSource || "",
              summary: res.summary,
              model: opts.model || "codex",
              onlyIfExists: true,
            }) && existingFile) {
              resealAfterEdit(tid, existingFile, beforeFlag);
            }
          } catch (persistErr) {
            log(`[engine-codex] 压缩记录落盘失败 (${tid.slice(0, 8)}): ${persistErr?.message || persistErr}`);
          }
        }
      } else if (shard && (res.turnActiveOnExit || res.error === "aborted" || /^CODEX_COMPACT_TIMEOUT/.test(res.error || ""))) {
        shard.forceCloseOnRelease = true;
        shard.evictOnRelease = true;
        shard.evictReason = "compact_incomplete";
      }
      return res;
    });
  } catch (err) {
    return { ok: false, compacted: false, threadId: tid, error: String(err?.message || err) };
  }
}

async function collectTurnIdsDesc(client, tid, maxNeeded = Infinity) {
  if (typeof client.threadTurnsList !== "function") throw new Error("codex client missing threadTurnsList");
  const turns = [], seenIds = new Set(), seenCursors = new Set();
  let cursor = null;
  let incomplete = false;
  for (let page = 0; page < 200; page++) {
    const listed = await client.threadTurnsList({ threadId: tid, sortDirection: "desc", ...(cursor ? { cursor } : {}) });
    const rows = Array.isArray(listed?.turns) ? listed.turns : (Array.isArray(listed?.data) ? listed.data : null);
    if (!rows) throw new Error("invalid_turns_list_response");
    for (const row of rows) {
      const id = String(row?.id || row?.turnId || "").trim();
      if (!id || seenIds.has(id)) throw new Error("invalid_or_duplicate_turn_id");
      seenIds.add(id); turns.push(id);
    }
    const next = typeof listed?.nextCursor === "string" ? listed.nextCursor.trim() : "";
    if (turns.length >= maxNeeded) {
      if (next && maxNeeded === Infinity) incomplete = true;
      break;
    }
    if (!next) break;
    if (page === 199) { incomplete = true; break; }
    if (seenCursors.has(next)) throw new Error("turn_list_cursor_loop");
    seenCursors.add(next); cursor = next;
  }
  return { turns, incomplete };
}

export async function listCodexThreadTurnsDesc(opts = {}) {
  const tid = String(opts.threadId || opts.sessionId || "").trim();
  if (!tid) return { ok: false, turns: [], incomplete: false, error: "missing_session_id" };
  try {
    const { turns, incomplete } = await withCodexThreadClient({ ...opts, threadId: tid }, (client) => collectTurnIdsDesc(client, tid));
    return { ok: true, turns, incomplete, headTurnId: turns[0] || "" };
  } catch (err) {
    return { ok: false, turns: [], incomplete: false, error: String(err?.message || err) };
  }
}

export async function revertCodexThread(opts = {}) {
  const tid = String(opts.threadId || opts.sessionId || "").trim();
  if (!tid) return { ok: false, reverted: false, ambiguous: false, error: "missing_session_id" };
  const numTurns = Math.max(1, Math.floor(Number(opts.numTurns) || 1));
  const expectedTailTurnId = String(opts.expectedTailTurnId || "").trim();
  const expectedSuffixIds = Array.isArray(opts.expectedSuffixIds) ? opts.expectedSuffixIds.map((x) => String(x || "").trim()).filter(Boolean) : null;
  let beforeTurnId = String(opts.beforeTurnId || "").trim();
  let dispatched = false;
  try {
    const result = await withCodexThreadClient({ ...opts, threadId: tid, strictResume: true }, async (client, shard) => {
      if (!beforeTurnId) {
        const { turns, incomplete } = await collectTurnIdsDesc(client, tid, numTurns);
        if (turns.length < numTurns) throw new Error(incomplete ? "turn_list_incomplete" : `revert_turns_out_of_range:${numTurns}>${turns.length}`);
        beforeTurnId = turns[numTurns - 1];
      } else if (typeof client.threadTurnsList === "function" && opts.verifyExists !== false) {
        const { turns, incomplete } = await collectTurnIdsDesc(client, tid);
        if (incomplete) throw new Error("turn_list_incomplete");
        if (!turns.includes(beforeTurnId)) throw new Error(`revert_turn_not_found:${beforeTurnId}`);
        if (expectedTailTurnId && turns[0] !== expectedTailTurnId) throw new Error(`revert_tail_mismatch:${turns[0] || "empty"}!=${expectedTailTurnId}`);
        if (expectedSuffixIds && expectedSuffixIds.length > 0) {
          const targetPos = turns.indexOf(beforeTurnId);
          const actualSuffix = turns.slice(0, targetPos + 1);
          if (actualSuffix.length !== expectedSuffixIds.length || !expectedSuffixIds.every((id, i) => actualSuffix[i] === id)) {
            throw new Error(`revert_suffix_mismatch:${actualSuffix.join(",")}`);
          }
        }
      }
      if (!beforeTurnId || typeof client.threadRevert !== "function") throw new Error("codex client missing threadRevert");
      dispatched = true;
      try {
        return await client.threadRevert({ threadId: tid, beforeTurnId });
      } catch (err) {
        if (shard) {
          shard.forceCloseOnRelease = true;
          shard.evictOnRelease = true;
          shard.evictReason = "revert_ambiguous_drain";
        }
        throw err;
      }
    });
    return { ok: true, reverted: true, ambiguous: false, threadId: tid, numTurns, beforeTurnId, result };
  } catch (err) {
    return { ok: false, reverted: false, ambiguous: dispatched, threadId: tid, beforeTurnId, error: String(err?.message || err) };
  }
}

export async function forkCodexThread(opts = {}) {
  const tid = String(opts.threadId || opts.sessionId || "").trim();
  if (!tid) throw new Error("missing_session_id");
  const cwd = opts.cwd || CFG.workspace;
  const turnsToDrop = Math.max(0, Math.floor(Number(opts.turnsToDrop) || 0));
  const lastTurnId = String(opts.lastTurnId || "").trim();
  const timeoutMs = Math.max(5000, Math.min(32000, Number(opts.timeoutMs) || 25000));
  return await withCodexThreadClient({ ...opts, threadId: tid, cwd, skipResume: true }, async (client, shard) => {
    const forkParams = {
      threadId: tid, cwd, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: "danger-full-access",
      ...(lastTurnId ? { lastTurnId } : {}),
    };
    const res = typeof client.threadFork === "function" ? await client.threadFork(forkParams, timeoutMs) : await client.request("thread/fork", forkParams, timeoutMs);
    const newId = String(res?.thread?.id || res?.threadId || res?.sessionId || res?.id || "").trim();
    if (!newId) throw new Error("codex thread/fork 未返回新会话号");
    const archiveOrphan = async () => { try { if (typeof client.threadArchive === "function") await client.threadArchive({ threadId: newId }, 5000); else if (typeof client.request === "function") await client.request("thread/archive", { threadId: newId }, 5000); } catch { /* 归档孤儿分支失败可忽略 */ } };
    const echo = verifyCodexPolicyEcho(res, cwd);
    if (!echo.ok) {
      await archiveOrphan();
      throw new Error(`codex thread/fork 策略未按 untrusted 生效 (${echo.reason})`);
    }
    markThreadLoaded(shard, newId, "untrusted:fork");
    // 历史分叉不盲抄父线程最新 Plan 状态
    if (lastTurnId || turnsToDrop > 0) shard?.threadPlanModes?.delete?.(newId);
    let truncatedOnEngine = false;
    if (lastTurnId) {
      if (typeof client.threadTurnsList === "function") {
        try {
          const check = await collectTurnIdsDesc(client, newId, 2);
          truncatedOnEngine = check.turns.length > 0 && check.turns[0] === lastTurnId;
        } catch { truncatedOnEngine = false; }
      }
    } else if (turnsToDrop > 0) {
      const rev = await revertCodexThread({ threadId: newId, cwd, numTurns: turnsToDrop, client, pool: opts.pool });
      if (!rev?.ok || !rev?.reverted) { await archiveOrphan(); throw new Error(`codex 分叉后截断失败：${rev?.error || "revert failed"}`); }
      truncatedOnEngine = true;
    }
    return { sessionId: newId, engineForked: true, acpForked: false, truncatedOnEngine };
  });
}

export async function archiveCodexThread(opts = {}) {
  const tid = String(opts.threadId || opts.sessionId || "").trim();
  if (!tid) return { ok: false, archived: false, error: "missing_session_id" };
  try {
    const result = await withCodexThreadClient({ ...opts, threadId: tid, skipResume: true }, (client) => (
      typeof client.threadArchive === "function"
        ? client.threadArchive({ threadId: tid })
        : client.request("thread/archive", { threadId: tid })
    ));
    return { ok: true, archived: true, threadId: tid, result };
  } catch (err) {
    return { ok: false, archived: false, threadId: tid, error: String(err?.message || err) };
  }
}

export async function listCodexThreads(opts = {}) {
  const params = {};
  if (opts.cwd) params.cwd = String(opts.cwd);
  if (Number.isFinite(Number(opts.limit)) && Number(opts.limit) > 0) params.limit = Math.floor(Number(opts.limit));
  if (opts.cursor) params.cursor = String(opts.cursor);
  try {
    // 仅复用已存在的健康活分片（严禁在 GET /api/sessions 中冷启动 Codex 子进程）
    const result = await withCodexThreadClient({ ...opts, liveOnly: true }, (client) => (
      typeof client.threadList === "function"
        ? client.threadList(params)
        : client.request("thread/list", params)
    ));
    if (result == null) return { ok: true, threads: [] };
    const threads = Array.isArray(result?.threads) ? result.threads : (Array.isArray(result?.data) ? result.data : []);
    return { ok: true, threads, result };
  } catch (err) {
    return { ok: false, threads: [], error: String(err?.message || err) };
  }
}

export async function reloadCodexMcpServers(opts = {}) {
  const pool = opts.pool || DEFAULT_CODEX_POOL;
  const mgr = getSharedMcpManager();
  mgr.clearCache?.();
  const results = [];
  const errors = [];
  if (typeof pool?.evictAll === "function") {
    // 温和驱逐全部工作区分片（空闲立退并在下次借出时由 computeShardConfigFingerprint 重建 config.toml，忙碌分片排空后自动退出）
    const evicted = pool.evictAll({ immediate: false, reason: "mcp_reload" }) || [];
    for (const shardKey of evicted) results.push({ shardKey: String(shardKey || ""), evicted: true, servers: [] });
    return { ok: true, reloaded: evicted.length, evicted: evicted.length, results, errors };
  }
  for (const s of pool.shards?.values?.() || []) {
    if (!isShardFreeForRpc(pool, s)) continue;
    pinShardRpc(pool, s);
    try {
      const r = await mgr.reload(s.client);
      results.push({ shardKey: s.key || "", servers: r?.servers || [] });
    } catch (err) {
      errors.push({ shardKey: s.key || "", error: String(err?.message || err) });
    } finally {
      unpinShardRpc(pool, s);
    }
  }
  return { ok: errors.length === 0, reloaded: results.length, results, errors };
}

export function shouldPromptCompactAdapter(arg, win, threshold) {
  let used = arg;
  let contextWindow = win;
  let th = threshold;
  let sessionId = "";
  let maxBodyBytes = 0;
  if (arg && typeof arg === "object") {
    used = arg.contextUsed ?? arg.totalTokens ?? 0;
    contextWindow = arg.contextWindow ?? win ?? 0;
    th = arg.threshold ?? threshold;
    sessionId = String(arg.sessionId || "").trim();
    maxBodyBytes = Number(arg.maxBodyBytes) || 0;
  }
  const u = Math.max(0, Number(used) || 0);
  const w = Math.max(0, Number(contextWindow) || 0);
  const t = Number.isFinite(Number(th)) && Number(th) > 0 && Number(th) <= 1 ? Number(th) : 0.8;
  const tokRes = typeof codexShouldPromptCompact === "function"
    ? codexShouldPromptCompact(used, contextWindow, th)
    : { shouldCompact: w > 0 && u / w >= t, ratio: w > 0 ? u / w : 0, totalTokens: u, contextWindow: w, threshold: t };
  const vol = sessionId
    ? evaluateContextVolumeGovernance({ sessionId, ...(maxBodyBytes > 0 ? { maxBodyBytes } : {}) })
    : { volumeWarn: false, volumeTrigger: false, estimatedBytes: 0, measuredBytes: 0, imageCount: 0, imageBytes: 0, limitBytes: 0, ratio: 0, source: "none" };
  return {
    ...tokRes,
    shouldCompact: Boolean(tokRes.shouldCompact || vol.volumeTrigger),
    ratio: Math.max(Number(tokRes.ratio) || 0, Number(vol.ratio) || 0),
    volumeRatio: vol.ratio,
    volumeWarn: Boolean(vol.volumeWarn),
    volumeTrigger: Boolean(vol.volumeTrigger),
    estimatedBytes: vol.estimatedBytes,
    measuredBytes: vol.measuredBytes,
    imageCount: vol.imageCount,
    imageBytes: vol.imageBytes,
    limitBytes: vol.limitBytes,
    volumeSource: vol.source,
    reason: vol.volumeTrigger ? "request_volume" : (tokRes.shouldCompact ? "token_limit" : "none"),
  };
}

export async function readCodexAccountStatusAdapter(opts = {}) {
  if (opts?.client) return await readCodexAccountStatus(opts);
  const pool = opts.pool || DEFAULT_CODEX_POOL;
  const live = findLiveShardClient(pool, { oauthOnly: true });
  if (live?.shard) pinShardRpc(pool, live.shard);
  try {
    return await readCodexAccountStatus({ ...opts, client: live?.client || null });
  } finally {
    if (live?.shard) unpinShardRpc(pool, live.shard);
  }
}

export async function refreshCodexRateLimits(opts = {}) {
  const pool = opts.pool || DEFAULT_CODEX_POOL;
  let client = opts.client || null;
  let liveShard = null;
  let acquired = null;
  try {
    if (!client) {
      const live = findLiveShardClient(pool, { oauthOnly: true });
      if (live) {
        client = live.client;
        liveShard = live.shard || null;
        if (liveShard) pinShardRpc(pool, liveShard);
      } else if (opts.acquire === true && hasCodexSessionFiles()) {
        const acq = typeof pool.acquireShard === "function" ? pool.acquireShard : acquireCodexShard;
        acquired = await acq({ trustDomain: "interactive", providerKey: "codex-chatgpt", authIdentity: "oauth:default", cwd: CFG.workspace, trusted: false });
        client = acquired?.client || null;
      }
    }
    if (!client) return getLastCodexRateLimits();
    const raw = typeof client.readRateLimits === "function"
      ? await client.readRateLimits({})
      : await client.request("account/rateLimits/read", {});
    return noteCodexRateLimits(raw);
  } catch {
    /* 离线或非 OAuth 账户时回落最近缓存的限额快照 */
    return getLastCodexRateLimits();
  } finally {
    if (liveShard) unpinShardRpc(pool, liveShard);
    if (acquired) {
      const rel = typeof pool.releaseShard === "function" ? pool.releaseShard : releaseCodexShard;
      rel(acquired);
    }
  }
}
