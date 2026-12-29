// ─────────────────────────────────────────────────────────────────────
//  codex-routes.mjs —— Codnexture (Codex) 认证、配额与中转站 HTTP 路由处理器（L2）
//
//  与 Android 端 ui/net/SettingsLoginClient.java 保持 1:1 路由与字段契约：
//    POST /api/codex/login/device/start
//    GET  /api/codex/login/device/poll
//    POST /api/codex/login/device/cancel
//    POST /api/codex/provider/save
//    POST /api/codex/provider/test
//    POST /api/codex/provider/models
//    POST /api/codex/install
// ─────────────────────────────────────────────────────────────────────
import { log, tz } from "./config.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { getEngineName, poolPort, proxyPort } from "./engine-port.mjs";
import { RUNS, isSessionMutating, runOfSession, tryLockSessionMutating, unlockSessionMutating } from "./runs.mjs";
import { isHistoryTxLocked } from "./session-history-tx.mjs";
import { providerById } from "./providers.mjs";
import { expireModelCache, fetchModels } from "./models.mjs";
import { clearCodexOfficialModelCache } from "./codex-models.mjs";
import { getLastCodexRateLimits, noteCodexRateLimits } from "./codex-usage.mjs";
import {
  CODEX_MANIFEST_PUBKEY_PEM, DEFAULT_CODEX_RELEASE_BASE, codexBinaryPath, createCodexInstallProbes,
  installCodexBinary, isCodexInstalled, readCodexInstallState, verifyCodexBinarySeal,
} from "./install-codex.mjs";
import { redactSecrets } from "./codex-guard.mjs";
import {
  DEVICE_LOGIN_STATES, cancelDeviceCodeLogin, clearCodexCredentials, clearDeviceCodeLoginFlows,
  defaultCodexHome, getActiveCodexLogin, getDeviceCodeLoginState, handleLoginCompletedNotification,
  pollDeviceCodeLogin, readCodexAccountStatus, startBrowserOAuthLogin, startDeviceCodeLogin,
} from "./codex-auth.mjs";
import { DEFAULT_CODEX_POOL } from "./codex-pool.mjs";
import { handleCodexProviderModels, handleCodexProviderSave, handleCodexProviderTest } from "./codex-routes-provider.mjs";
import { recoverOversizedCodexSession } from "./codex-recovery.mjs";

const LOOPBACK_HOSTS = new Set(["127.0.0.1", "localhost", "::1", "[::1]"]);
let activeInstallPromise = null;
const LOGIN_PINNED_SHARDS = new Map(); // loginId -> shard
const UNBOUND_LOGIN_SHARDS = new Set();
let authHandlerRegistered = false;

function isDeadLoginShard(shard) {
  return !shard || shard.state === "CLOSING" || (typeof shard.client?.isAlive === "function" && !shard.client.isAlive());
}

function pruneClosingPinnedShards() {
  for (const [k, s] of [...LOGIN_PINNED_SHARDS.entries()]) {
    if (isDeadLoginShard(s)) LOGIN_PINNED_SHARDS.delete(k);
  }
  for (const s of [...UNBOUND_LOGIN_SHARDS]) {
    if (isDeadLoginShard(s)) UNBOUND_LOGIN_SHARDS.delete(s);
  }
}

function pinShardForLogin(shard, loginId = "") {
  pruneClosingPinnedShards();
  if (!shard || isDeadLoginShard(shard)) return;
  DEFAULT_CODEX_POOL.pinLogin?.(shard);
  const id = String(loginId || "").trim();
  if (id) {
    LOGIN_PINNED_SHARDS.set(id, shard);
    UNBOUND_LOGIN_SHARDS.delete(shard);
  } else {
    UNBOUND_LOGIN_SHARDS.add(shard);
  }
}

function bindPinnedShardLoginId(shard, loginId) {
  pruneClosingPinnedShards();
  const id = String(loginId || "").trim();
  if (!shard || !id || isDeadLoginShard(shard)) return;
  UNBOUND_LOGIN_SHARDS.delete(shard);
  const existing = LOGIN_PINNED_SHARDS.get(id);
  if (existing && !isDeadLoginShard(existing)) {
    // 同 loginId 已绑定有效分片：无论复用同分片或并发另借他分片，均保留原绑定并退回本次多加的 pin 计数
    DEFAULT_CODEX_POOL.unpinLogin?.(shard);
    return;
  }
  for (const [oldId, oldShard] of [...LOGIN_PINNED_SHARDS.entries()]) {
    if (oldShard === shard && oldId !== id) {
      LOGIN_PINNED_SHARDS.delete(oldId);
      DEFAULT_CODEX_POOL.unpinLogin?.(shard);
    }
  }
  LOGIN_PINNED_SHARDS.set(id, shard);
}

function unpinShardForLogin({ loginId = "", shard = null, all = false } = {}) {
  pruneClosingPinnedShards();
  if (all) {
    for (const s of new Set([...LOGIN_PINNED_SHARDS.values(), ...UNBOUND_LOGIN_SHARDS])) {
      DEFAULT_CODEX_POOL.unpinLogin?.(s, { forceAll: true });
    }
    LOGIN_PINNED_SHARDS.clear();
    UNBOUND_LOGIN_SHARDS.clear();
    return;
  }
  const id = String(loginId || "").trim();
  if (id && LOGIN_PINNED_SHARDS.has(id)) {
    const s = LOGIN_PINNED_SHARDS.get(id);
    LOGIN_PINNED_SHARDS.delete(id);
    DEFAULT_CODEX_POOL.unpinLogin?.(s);
    return;
  }
  if (shard) {
    UNBOUND_LOGIN_SHARDS.delete(shard);
    for (const [k, v] of [...LOGIN_PINNED_SHARDS.entries()]) {
      if (v === shard) LOGIN_PINNED_SHARDS.delete(k);
    }
    DEFAULT_CODEX_POOL.unpinLogin?.(shard, { forceAll: true });
  }
}

const isTerminalDeviceState = (state) => (
  state !== DEVICE_LOGIN_STATES.AWAITING_VERIFY && state !== DEVICE_LOGIN_STATES.REQUESTING
);

function onCodexAuthMutated(triggerRefresh = false) {
  clearCodexOfficialModelCache();
  expireModelCache();
  if (triggerRefresh) {
    const p = providerById("codex-chatgpt");
    if (p) fetchModels(true, p).catch(() => { /* 登录成功后后台刷新模型失败不影响主流程 */ });
  }
}

function mapDeviceStateToPollStatus(state) {
  switch (state) {
    case DEVICE_LOGIN_STATES.AWAITING_VERIFY:
    case DEVICE_LOGIN_STATES.REQUESTING:
      return "pending";
    case DEVICE_LOGIN_STATES.SUCCESS:
      return "succeeded";
    case DEVICE_LOGIN_STATES.EXPIRED:
      return "expired";
    case DEVICE_LOGIN_STATES.CANCELLED:
      return "cancelled";
    default:
      return "failed";
  }
}

export function makeAuthNotificationHandler() {
  return (method, params) => {
    if (method === "account/login/completed") {
      const completedId = String(params?.loginId || params?.id || "").trim();
      const flow = handleLoginCompletedNotification(params);
      if (!flow) return; // 未知或已清空的 loginId 绝不触发状态刷新或错解其他登录钉住
      if (completedId) unpinShardForLogin({ loginId: completedId });
      if (params?.success && flow.accepted && flow.state === DEVICE_LOGIN_STATES.SUCCESS) onCodexAuthMutated(true);
    } else if (method === "account/rateLimits/updated") {
      try { noteCodexRateLimits(params); } catch { /* 解析限流推送失败忽略 */ }
    }
  };
}

function resolveClientForLoginId(loginId) {
  pruneClosingPinnedShards();
  const id = String(loginId || "").trim();
  if (id && LOGIN_PINNED_SHARDS.has(id)) {
    const pinned = LOGIN_PINNED_SHARDS.get(id);
    if (!isDeadLoginShard(pinned) && pinned.client) return { client: pinned.client, shard: pinned };
  }
  return null;
}

function ensureDefaultAuthHandlerRegistered() {
  if (authHandlerRegistered) return;
  authHandlerRegistered = true;
  DEFAULT_CODEX_POOL.setDefaultAuthNotificationHandler?.(makeAuthNotificationHandler());
}

/** 仅选择 isOAuthShard === true 的活分片（严禁误抓 API Key / 中转站分片发起登录或登出） */
export async function resolveAuthClient({ allowColdStart = false, pinForLogin = false } = {}) {
  ensureDefaultAuthHandlerRegistered();
  pruneClosingPinnedShards();
  const shards = [...(DEFAULT_CODEX_POOL.shards?.values?.() || [])];
  const isUsableOAuthShard = (shard) => Boolean(
    shard
    && shard.isOAuthShard === true
    && shard.state !== "CLOSING"
    && shard.client
    && typeof shard.client.accountLoginStart === "function"
    && (typeof shard.client.isAlive !== "function" || shard.client.isAlive()),
  );
  const preferred = shards.find((s) => isUsableOAuthShard(s) && s.authListenerAttached === true)
    || shards.find((s) => isUsableOAuthShard(s) && s.activeTurnCount === 0)
    || shards.find((s) => isUsableOAuthShard(s));
  if (preferred) {
    if (!preferred.authListenerAttached && preferred.activeTurnCount === 0 && typeof preferred.client.setHandlers === "function") {
      preferred.client.setHandlers({ onNotification: makeAuthNotificationHandler() });
      preferred.authListenerAttached = true;
    }
    if (pinForLogin) pinShardForLogin(preferred);
    return { client: preferred.client, shard: preferred, error: "" };
  }

  if (!allowColdStart) return { client: null, shard: null, error: "" };
  if (!isCodexInstalled()) return { client: null, shard: null, error: "codex binary is not installed" };
  try {
    const shard = await DEFAULT_CODEX_POOL.acquireShard({
      trustDomain: "auth",
      providerKey: "codex-chatgpt",
      authIdentity: "device-login",
      isOAuthShard: true,
      authListenerAttached: true,
      codexHomeOverride: defaultCodexHome(),
      onNotification: makeAuthNotificationHandler(),
    });
    // 登录期间先钉住再 releaseShard，防止 overWarm / trimMemory 立即误杀刚冷启的认证分片
    if (pinForLogin) pinShardForLogin(shard);
    DEFAULT_CODEX_POOL.releaseShard(shard);
    if (shard?.client && typeof shard.client.accountLoginStart === "function") {
      return { client: shard.client, shard, error: "" };
    }
    if (pinForLogin) unpinShardForLogin({ shard });
    return { client: null, shard: null, error: "codex auth client unavailable" };
  } catch (err) {
    const msg = redactSecrets(String(err?.message || err || "codex app-server startup failed"));
    log(`[codex-routes] 认证分片冷启失败: ${msg}`);
    return { client: null, shard: null, error: msg };
  }
}

async function resolveCodexRateLimits({ client = null, refresh = false } = {}) {
  if (refresh && client && typeof client.readRateLimits === "function") {
    try {
      const raw = await client.readRateLimits({});
      if (raw) noteCodexRateLimits(raw);
    } catch { /* 读取远端限流状态失败时回退本地缓存 */ }
  }
  return getLastCodexRateLimits() || null;
}

function hasActiveCodexOAuthRun() {
  for (const r of RUNS.values()) {
    if (r.ended) continue;
    const pid = String(r.provider || r.exec?.provider || "").trim();
    if (!pid) continue;
    if (pid === "codex-chatgpt" || providerById(pid)?.login) return true;
  }
  for (const s of DEFAULT_CODEX_POOL.shards?.values?.() || []) {
    if (s && s.isOAuthShard === true && s.state !== "CLOSING" && Number(s.activeTurnCount) > 0) return true;
  }
  return false;
}

async function performCodexLogout() {
  unpinShardForLogin({ all: true });
  const liveOAuthShards = [...(DEFAULT_CODEX_POOL.shards?.values?.() || [])].filter((s) => Boolean(
    s && s.isOAuthShard === true && s.state !== "CLOSING" && s.client
    && (typeof s.client.isAlive !== "function" || s.client.isAlive()),
  ));
  const primaryClient = liveOAuthShards.find((s) => typeof s.client.accountLoginCancel === "function")?.client
    || liveOAuthShards[0]?.client
    || null;
  const active = getActiveCodexLogin();
  if (active?.loginId) {
    await cancelDeviceCodeLogin(active.loginId, { client: primaryClient });
  }
  clearDeviceCodeLoginFlows();
  // 向所有活 OAuth 分片逐一广播登出（不仅限第一个分片），异常互不阻断
  const logoutTasks = liveOAuthShards
    .filter((s) => typeof s.client?.accountLogout === "function")
    .map((s) => Promise.resolve().then(() => s.client.accountLogout({})).catch(() => {
      /* 远端/进程内登出异常不阻断其他分片与本地凭据清除 */
    }));
  if (logoutTasks.length > 0) await Promise.allSettled(logoutTasks);
  // 先停止/驱逐 OAuth 写者分片，再清主账号 auth.json（保留无关 MCP .credentials.json 与稳定提交锁）
  DEFAULT_CODEX_POOL.evictByAuthIdentity({ oauthOnly: true }, { immediate: false, reason: "logout" });
  const removed = clearCodexCredentials({ keepApiProviders: true, includeMcpCredentials: false, purgeShards: true });
  onCodexAuthMutated(false);
  return removed.length;
}

export async function handleCodexRoutes(req, res, u, p) {
  const isCodexLoginCompat = getEngineName() === "codex" && p.startsWith("/api/login/");
  if (!p.startsWith("/api/codex/") && !isCodexLoginCompat) return NEXT;
  if (getEngineName() !== "codex") {
    return sendJson(res, 404, { error: "codex engine is not active" });
  }

  if (p === "/api/codex/trim-memory" && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const level = b.androidLevel ?? b.level ?? b.trimLevel ?? "background";
    const trimmed = poolPort().onTrimMemory?.(level) ?? [];
    return sendJson(res, 200, { ok: true, level: b.level ?? level, androidLevel: Number.isFinite(Number(b.androidLevel)) ? Number(b.androidLevel) : undefined, trimmed, engineEpoch: poolPort().getEngineEpoch?.() || 1 });
  }

  if (p === "/api/codex/network-reset" && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const reason = String(b.reason || "network_change").slice(0, 80);
    const reset = proxyPort().resetPools?.(reason, b) ?? null;
    return sendJson(res, 200, { ok: true, reason, reset, engineEpoch: poolPort().getEngineEpoch?.() || 1 });
  }

  // 标准 /api/login/* 路由在 Codex 引擎下直接接管，避免前端抽屉/欢迎页/设置误调 agy login
  if (p === "/api/login/status" && req.method === "GET") {
    const refresh = u.searchParams.get("refresh") === "1";
    const { client } = await resolveAuthClient({ allowColdStart: refresh });
    const st = await readCodexAccountStatus({ client });
    if (st.loggedIn && st.oauthLoggedIn && !st.pending && !getActiveCodexLogin()) unpinShardForLogin({ all: true });
    const limits = await resolveCodexRateLimits({ client, refresh });
    return sendJson(res, 200, {
      loggedIn: st.loggedIn,
      oauthLoggedIn: st.oauthLoggedIn,
      authMethod: st.authMode || "chatgpt",
      email: st.email || null,
      org: null,
      plan: st.plan || null,
      accountLabel: st.accountLabel || st.email || "ChatGPT 账户登录 (Codex)",
      hasApiKey: st.hasApiKey,
      oauth: st.oauth,
      api: st.api,
      pending: st.pending,
      waitingCode: false,
      codeSent: false,
      url: st.activeLogin?.authUrl || st.activeLogin?.verificationUrl || null,
      limits,
      rateLimits: limits,
      last: limits?.updatedAt ? { at: limits.updatedAt, ok: true } : null,
    });
  }
  if (p === "/api/login/start" && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const { client, shard, error } = await resolveAuthClient({ allowColdStart: true, pinForLogin: true });
    try {
      const curStatus = await readCodexAccountStatus({ client });
      if (curStatus.loggedIn && curStatus.oauthLoggedIn) {
        unpinShardForLogin({ shard });
        return sendJson(res, 200, {
          ok: true,
          alreadyLoggedIn: true,
          email: curStatus.email || null,
          plan: curStatus.plan || null,
          accountLabel: curStatus.accountLabel || curStatus.email || "ChatGPT",
          method: "chatgpt",
        });
      }
      if (!client) {
        unpinShardForLogin({ shard });
        return sendJson(res, 200, { ok: false, message: error || "codex app-server is not running" });
      }
      const flow = await startBrowserOAuthLogin({ client });
      if (flow.state !== DEVICE_LOGIN_STATES.AWAITING_VERIFY) {
        unpinShardForLogin({ shard });
        return sendJson(res, 200, { ok: false, message: flow.error || "ChatGPT OAuth unavailable" });
      }
      bindPinnedShardLoginId(shard, flow.loginId);
      return sendJson(res, 200, {
        ok: true,
        url: flow.authUrl,
        manualUrl: flow.authUrl,
        loginId: flow.loginId,
        auto: true,
        waitingCode: false,
        pending: true,
        method: "chatgpt",
      });
    } catch (err) {
      unpinShardForLogin({ shard });
      throw err;
    }
  }
  if (p === "/api/login/cancel" && req.method === "POST") {
    const active = getActiveCodexLogin();
    if (active?.loginId) {
      const { client } = resolveClientForLoginId(active.loginId) || (await resolveAuthClient());
      await cancelDeviceCodeLogin(active.loginId, { client });
      unpinShardForLogin({ loginId: active.loginId });
    } else {
      unpinShardForLogin({ all: true });
    }
    return sendJson(res, 200, { ok: true });
  }
  if (p === "/api/login/logout" && req.method === "POST") {
    if (hasActiveCodexOAuthRun()) return sendJson(res, 409, { ok: false, error: "busy", message: tz("这一轮还在生成，等它跑完再退出登录。") });
    const deleted = await performCodexLogout();
    return sendJson(res, 200, { ok: true, deleted, message: deleted ? "已退出 ChatGPT / Codex 登录。" : "当前没有本地登录凭据。" });
  }

  if (p === "/api/codex/login/status" && req.method === "GET") {
    const refresh = u.searchParams.get("refresh") === "1";
    const { client } = await resolveAuthClient({ allowColdStart: refresh });
    const st = await readCodexAccountStatus({ client });
    if (st.loggedIn && st.oauthLoggedIn && !st.pending && !getActiveCodexLogin()) unpinShardForLogin({ all: true });
    const limits = await resolveCodexRateLimits({ client, refresh });
    return sendJson(res, 200, { ok: true, ...st, limits, rateLimits: limits });
  }

  if (p === "/api/codex/login/oauth/start" && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const { client, shard, error } = await resolveAuthClient({ allowColdStart: true, pinForLogin: true });
    if (!client) {
      unpinShardForLogin({ shard });
      return sendJson(res, 503, { error: error || "codex app-server is not running" });
    }
    try {
      const flow = await startBrowserOAuthLogin({ client });
      if (flow.state !== DEVICE_LOGIN_STATES.AWAITING_VERIFY) {
        unpinShardForLogin({ shard });
        return sendJson(res, flow.state === DEVICE_LOGIN_STATES.POLICY_BLOCKED ? 403 : 502, {
          error: flow.error || "ChatGPT browser login unavailable",
        });
      }
      bindPinnedShardLoginId(shard, flow.loginId);
      return sendJson(res, 200, {
        ok: true,
        deviceAuthId: flow.loginId,
        loginId: flow.loginId,
        authUrl: flow.authUrl,
        verificationUri: flow.authUrl,
        expiresInSec: flow.remainingSec,
        intervalSec: 3,
      });
    } catch (err) {
      unpinShardForLogin({ shard });
      throw err;
    }
  }

  if (p === "/api/codex/login/logout" && req.method === "POST") {
    if (hasActiveCodexOAuthRun()) return sendJson(res, 409, { ok: false, error: "busy", message: tz("这一轮还在生成，等它跑完再退出登录。") });
    const deleted = await performCodexLogout();
    return sendJson(res, 200, { ok: true, deleted, message: "logged out" });
  }

  if (p === "/api/codex/login/device/start" && req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const { client, shard, error } = await resolveAuthClient({ allowColdStart: true, pinForLogin: true });
    if (!client) {
      unpinShardForLogin({ shard });
      return sendJson(res, 503, { error: error || "codex app-server is not running" });
    }
    try {
      const flow = await startDeviceCodeLogin({ client });
      if (flow.state !== DEVICE_LOGIN_STATES.AWAITING_VERIFY) {
        unpinShardForLogin({ shard });
        return sendJson(res, flow.state === DEVICE_LOGIN_STATES.POLICY_BLOCKED ? 403 : 502, {
          error: flow.error || "device code login unavailable",
        });
      }
      bindPinnedShardLoginId(shard, flow.loginId);
      return sendJson(res, 200, {
        ok: true,
        deviceAuthId: flow.loginId,
        userCode: flow.userCode,
        verificationUri: flow.verificationUrl,
        verificationUriComplete: flow.verificationUrl,
        expiresInSec: flow.remainingSec,
        intervalSec: 5,
      });
    } catch (err) {
      unpinShardForLogin({ shard });
      throw err;
    }
  }

  if (p === "/api/codex/login/device/poll" && req.method === "GET") {
    const id = String(u.searchParams.get("id") || "").trim();
    const prevState = getDeviceCodeLoginState(id)?.state;
    const { client } = resolveClientForLoginId(id) || (await resolveAuthClient());
    const flow = await pollDeviceCodeLogin(id, { client });
    if (isTerminalDeviceState(flow.state)) unpinShardForLogin({ loginId: id });
    if (flow.state === DEVICE_LOGIN_STATES.SUCCESS && prevState !== DEVICE_LOGIN_STATES.SUCCESS) onCodexAuthMutated(true);
    return sendJson(res, 200, {
      status: mapDeviceStateToPollStatus(flow.state),
      intervalSec: 5,
      accountLabel: flow.accountLabel || "",
      networkDegraded: !!flow.networkDegraded,
      ...(flow.error ? { error: flow.error } : {}),
    });
  }

  if (p === "/api/codex/login/device/cancel" && req.method === "POST") {
    const body = await readJsonObj(req, res);
    if (!body) return;
    const id = String(body.deviceAuthId || body.loginId || "").trim();
    const { client } = resolveClientForLoginId(id) || (await resolveAuthClient());
    await cancelDeviceCodeLogin(id, { client });
    if (id) unpinShardForLogin({ loginId: id });
    else unpinShardForLogin({ all: true });
    return sendJson(res, 200, { ok: true, message: "cancelled" });
  }

  if (p === "/api/codex/provider/save" && req.method === "POST") return handleCodexProviderSave(req, res);
  if (p === "/api/codex/provider/test" && req.method === "POST") return handleCodexProviderTest(req, res);
  if (p === "/api/codex/provider/models" && req.method === "POST") return handleCodexProviderModels(req, res);

  if (p === "/api/codex/session/recover" && req.method === "POST") {
    const body = await readJsonObj(req, res);
    if (!body) return;
    const sid = String(body.sessionId || body.id || "").trim();
    const mode = String(body.mode || "auto").trim() || "auto";
    const needLock = Boolean(sid && mode !== "new_session");
    if (needLock && (runOfSession(sid) || isHistoryTxLocked(sid) || isSessionMutating(sid) || poolPort().hasIdleBurst?.(sid) || !tryLockSessionMutating(sid))) {
      return sendJson(res, 409, { ok: false, error: "busy", message: tz("这个会话正在生成中。") });
    }
    const abortCtrl = new AbortController();
    const onClose = () => { if (!res.writableFinished) abortCtrl.abort(); };
    res.once?.("close", onClose);
    req.once("aborted", onClose);
    try {
      const out = await recoverOversizedCodexSession({
        sessionId: sid, mode, cwd: body.cwd || "", providerId: body.providerId || body.provider || "", model: body.model || "", signal: abortCtrl.signal,
      });
      const st = out.cancelled ? 499 : (out.ok ? 200 : (out.error === "invalid_session_id" ? 400 : (out.error === "session_not_found" ? 404 : 422)));
      return sendJson(res, st, out);
    } finally { if (needLock) unlockSessionMutating(sid); res.off?.("close", onClose); req.off("aborted", onClose); }
  }

  if (p === "/api/codex/install" && req.method === "POST") {
    const body = await readJsonObj(req, res);
    if (!body) return;
    const force = body.force === true;
    const rawBase = typeof body.releaseBase === "string" ? body.releaseBase.trim() : "";
    let releaseBase = DEFAULT_CODEX_RELEASE_BASE;
    let allowLoopback = false;
    if (rawBase) {
      let parsed;
      try { parsed = new URL(rawBase); } catch {
        /* 非法 releaseBase 拒绝执行 */
        return sendJson(res, 400, { ok: false, error: "invalid releaseBase" });
      }
      const isTestLoopback = process.env.CCAPP_TEST === "1" && LOOPBACK_HOSTS.has(parsed.hostname.toLowerCase());
      const isOfficial = parsed.protocol === "https:" && parsed.hostname.toLowerCase() === "github.com"
        && parsed.pathname.startsWith("/chenshi723/codex-android-16k/");
      if (!isOfficial && !isTestLoopback) {
        return sendJson(res, 403, { ok: false, error: "untrusted codex releaseBase" });
      }
      releaseBase = rawBase;
      allowLoopback = isTestLoopback;
    }
    if (!force && isCodexInstalled() && verifyCodexBinarySeal().ok) {
      const state = readCodexInstallState();
      return sendJson(res, 200, {
        ok: true,
        alreadyInstalled: true,
        phase: "committed",
        generationId: state?.generationId || "",
        version: state?.version || "",
        binPath: codexBinaryPath(),
        retryable: false,
        message: "already installed",
      });
    }
    if (activeInstallPromise) {
      return sendJson(res, 409, { ok: false, errorCode: "busy", retryable: true, error: "codex install already in progress" });
    }
    try {
      const testPubKey = allowLoopback && process.env.CCAPP_TEST === "1" && process.env.CCAPP_CODEX_PUBKEY_PEM
        ? process.env.CCAPP_CODEX_PUBKEY_PEM
        : "";
      const publicKeyPem = !allowLoopback ? CODEX_MANIFEST_PUBKEY_PEM : (testPubKey || undefined);
      const probes = createCodexInstallProbes({ ...(publicKeyPem ? { publicKeyPem } : {}) });
      activeInstallPromise = installCodexBinary({ releaseBase, allowLoopback, force, ...probes, ...(publicKeyPem ? { publicKeyPem } : {}) });
      const installed = await activeInstallPromise;
      return sendJson(res, 200, {
        ok: true,
        alreadyInstalled: Boolean(installed.alreadyInstalled),
        operationId: installed.operationId || "",
        phase: installed.phase || "committed",
        generationId: installed.generationId || "",
        version: installed.version,
        binPath: installed.binPath,
        mode: installed.mode,
        bytesBin: installed.bytesBin,
        retryable: false,
        message: installed.alreadyInstalled ? "already installed" : "installed",
      });
    } catch (err) {
      const code = err?.code ? String(err.code) : "";
      const busy = code === "ERR_INSTALL_LOCK_BUSY";
      const retryable = busy || code === "ERR_IDLE_TIMEOUT" || !code || code === "ERR_COORDINATOR_LOST";
      return sendJson(res, busy ? 409 : 502, {
        ok: false,
        ...(code ? { errorCode: busy ? "busy" : code } : {}),
        retryable,
        error: redactSecrets(String(err?.message || "codex install failed")),
      });
    } finally {
      activeInstallPromise = null;
    }
  }

  // Codex 引擎下未匹配的 /api/login/* 明确返回 404，禁止穿透到 AGY routeLogin
  if (isCodexLoginCompat) {
    return sendJson(res, 404, { error: "unknown codex login route" });
  }

  return NEXT;
}
