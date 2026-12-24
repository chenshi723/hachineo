// ─────────────────────────────────────────────────────────────────────
//  codex-login-flow.mjs —— ChatGPT Device Code / Browser OAuth 登录状态机（L1）
//
//  覆盖：
//    1. Device Code 与 Browser OAuth 双模式全生命周期单活 + 跨模式单飞
//    2. 单调时钟防休眠倒计时漂移、await 前后代际/终态不可逆校验
//    3. account/login/completed 通知处理、轮询、取消与测试清理
// ─────────────────────────────────────────────────────────────────────
import { redactSecrets } from "./codex-guard.mjs";

export const DEVICE_LOGIN_STATES = Object.freeze({
  IDLE: "Idle",
  REQUESTING: "RequestingCode",
  AWAITING_VERIFY: "AwaitingVerify",
  SUCCESS: "Success",
  EXPIRED: "Expired",
  CANCELLED: "Cancelled",
  POLICY_BLOCKED: "PolicyBlocked",
  FATAL_ERROR: "FatalError",
});

const DEFAULT_DEVICE_TTL_SEC = 900;
const ACTIVE_LOGINS = new Map(); // loginId -> flow state
let loginGeneration = 0;
let inflightLoginStart = null; // { gen, flowType, promise }

const isTerminalLoginState = (st) => (
  st !== DEVICE_LOGIN_STATES.AWAITING_VERIFY && st !== DEVICE_LOGIN_STATES.REQUESTING
);

const monotonicNowMs = () => Number(process.hrtime.bigint() / 1_000_000n);

function snapshotFlow(flow, nowMs = monotonicNowMs()) {
  if (!flow) return null;
  const remainingSec = flow.state === DEVICE_LOGIN_STATES.AWAITING_VERIFY
    ? Math.max(0, Math.floor((flow.deadlineMonoMs - nowMs) / 1000))
    : 0;
  return {
    loginId: flow.loginId,
    flowType: flow.flowType || "device",
    state: flow.state,
    userCode: flow.userCode || null,
    authUrl: flow.authUrl || null,
    verificationUrl: flow.verificationUrl || flow.authUrl || null,
    accountLabel: flow.accountLabel || "",
    remainingSec,
    networkDegraded: !!flow.networkDegraded,
    error: flow.error || null,
  };
}

async function startCodexLoginFlow(flowType, { client, ttlSec = DEFAULT_DEVICE_TTL_SEC, nowFn = monotonicNowMs, forceNew = false } = {}) {
  const isDevice = flowType === "device";
  if (!client || typeof client.accountLoginStart !== "function") {
    throw new TypeError(`${isDevice ? "startDeviceCodeLogin" : "startBrowserOAuthLogin"} requires a codex client with accountLoginStart`);
  }
  const gen = loginGeneration;
  if (inflightLoginStart && inflightLoginStart.gen === gen) {
    if (inflightLoginStart.flowType === flowType && !forceNew) return inflightLoginStart.promise;
    try { await inflightLoginStart.promise; } catch { /* 前一模式失败继续新模式 */ }
  }
  const existing = getActiveCodexLogin();
  if (existing && existing.flowType === flowType && !forceNew) return existing;
  if (existing) await cancelDeviceCodeLogin(existing.loginId, { client });
  const startGen = loginGeneration;
  const run = (async () => {
    try {
      const res = await client.accountLoginStart({ type: isDevice ? "chatgptDeviceCode" : "chatgpt" });
      const loginId = String(res?.loginId || "").trim();
      const userCode = isDevice ? String(res?.userCode || "").trim() : "";
      const rawUrl = isDevice ? (res?.verificationUrl || res?.verificationUri) : (res?.authUrl || res?.verificationUrl || res?.verificationUri);
      const url = String(rawUrl || "").trim();
      if (startGen !== loginGeneration) {
        if (loginId && typeof client.accountLoginCancel === "function") {
          Promise.resolve(client.accountLoginCancel({ loginId })).catch(() => { /* 取消已过期登录忽略 */ });
        }
        return { loginId: loginId || null, flowType, state: DEVICE_LOGIN_STATES.CANCELLED, userCode: null, authUrl: null, verificationUrl: null, accountLabel: "", remainingSec: 0, networkDegraded: false, error: "Login flow cancelled during start" };
      }
      if (!loginId || !url || (isDevice && !userCode)) {
        throw Object.assign(new Error(`Invalid ${isDevice ? "chatgptDeviceCode" : "chatgpt OAuth"} response from codex app-server`), { code: "CODEX_LOGIN_BAD_RESPONSE" });
      }
      const expiresSec = isDevice ? (Number(res?.expiresInSec ?? res?.expiresIn ?? ttlSec) || DEFAULT_DEVICE_TTL_SEC) : (Number(ttlSec) || DEFAULT_DEVICE_TTL_SEC);
      const now = nowFn();
      const flow = {
        loginId, generation: startGen, flowType, state: DEVICE_LOGIN_STATES.AWAITING_VERIFY,
        userCode: isDevice ? userCode : null, authUrl: isDevice ? null : url, verificationUrl: url, accountLabel: "",
        deadlineMonoMs: now + Math.max(isDevice ? 30 : 60, expiresSec) * 1000, networkDegraded: false, error: null, nowFn,
      };
      ACTIVE_LOGINS.set(loginId, flow);
      return snapshotFlow(flow, now);
    } catch (err) {
      const code = Number(err?.code), msg = redactSecrets(String(err?.message || err || "login failed"));
      const st = (code === -32600 || /policy|blocked|disabled/i.test(msg)) ? DEVICE_LOGIN_STATES.POLICY_BLOCKED : DEVICE_LOGIN_STATES.FATAL_ERROR;
      return { loginId: null, flowType, state: st, userCode: null, authUrl: null, verificationUrl: null, accountLabel: "", remainingSec: 0, networkDegraded: false, error: msg };
    } finally {
      if (inflightLoginStart?.promise === run) inflightLoginStart = null;
    }
  })();
  inflightLoginStart = { gen: startGen, flowType, promise: run };
  return run;
}

/** 启动 ChatGPT Device Code 登录流（全生命周期单活 + 跨模式单飞 + await 前锁代际） */
export function startDeviceCodeLogin(opts = {}) {
  return startCodexLoginFlow("device", opts);
}

/** 启动 ChatGPT 浏览器 OAuth 登录流（全生命周期单活 + 跨模式单飞 + await 前锁代际） */
export function startBrowserOAuthLogin(opts = {}) {
  return startCodexLoginFlow("oauth", opts);
}

/** 获取当前进行中（未结束）的登录流快照 */
export function getActiveCodexLogin() {
  for (const flow of [...ACTIVE_LOGINS.values()].reverse()) {
    if (flow.state === DEVICE_LOGIN_STATES.AWAITING_VERIFY || flow.state === DEVICE_LOGIN_STATES.REQUESTING) {
      const snap = snapshotFlow(flow, flow.nowFn());
      if (snap.remainingSec > 0) return snap;
      flow.state = DEVICE_LOGIN_STATES.EXPIRED;
    }
  }
  return null;
}

/** 处理服务端推送的 account/login/completed 通知（严格按 loginId、generation 与单调截止时间匹配，终态不可逆） */
export function handleLoginCompletedNotification(params = {}) {
  const loginId = String(params?.loginId || params?.id || "").trim();
  if (!loginId) return null;
  const flow = ACTIVE_LOGINS.get(loginId);
  if (!flow) return null;
  const now = flow.nowFn();
  // 单终态不可翻转：Cancelled / Expired / Success / FatalError / PolicyBlocked 或跨代迟到事件一律忽略状态修改
  if (flow.generation !== loginGeneration || isTerminalLoginState(flow.state)) {
    return { ...snapshotFlow(flow, now), accepted: false };
  }
  if (now >= flow.deadlineMonoMs) {
    flow.state = DEVICE_LOGIN_STATES.EXPIRED;
    flow.networkDegraded = false;
    return { ...snapshotFlow(flow, now), accepted: false };
  }
  if (params?.success) {
    flow.state = DEVICE_LOGIN_STATES.SUCCESS;
    flow.networkDegraded = false;
    flow.error = null;
    if (typeof params?.email === "string" && params.email.trim()) flow.accountLabel = params.email.trim();
  } else {
    flow.state = DEVICE_LOGIN_STATES.FATAL_ERROR;
    flow.error = redactSecrets(String(params?.error || "Login failed"));
  }
  return { ...snapshotFlow(flow, now), accepted: true };
}

/** 轮询 Device Code 登录状态（防休眠倒计时漂移 + await 后复核代际/截止时间/终态，防取消或过期后翻转回 Success） */
export async function pollDeviceCodeLogin(loginId, { client = null, nowFn = null } = {}) {
  const id = String(loginId || "").trim();
  const flow = ACTIVE_LOGINS.get(id);
  if (!flow) {
    return { loginId: id || null, state: DEVICE_LOGIN_STATES.IDLE, userCode: null, verificationUrl: null, remainingSec: 0, networkDegraded: false, error: null };
  }
  const clock = nowFn || flow.nowFn;
  const now = clock();
  if (flow.generation !== loginGeneration || flow.state !== DEVICE_LOGIN_STATES.AWAITING_VERIFY) {
    return snapshotFlow(flow, now);
  }
  if (now >= flow.deadlineMonoMs) {
    flow.state = DEVICE_LOGIN_STATES.EXPIRED;
    return snapshotFlow(flow, now);
  }
  const startGen = flow.generation;
  if (client && typeof client.accountRead === "function") {
    try {
      const acct = await client.accountRead({});
      const afterNow = clock();
      // await 期间可能已被 cancel / clear / 跨代重置或超过单调截止时间：严禁翻转终态
      if (startGen !== loginGeneration || ACTIVE_LOGINS.get(id) !== flow || isTerminalLoginState(flow.state)) {
        return snapshotFlow(flow, afterNow);
      }
      if (afterNow >= flow.deadlineMonoMs) {
        flow.state = DEVICE_LOGIN_STATES.EXPIRED;
        flow.networkDegraded = false;
        return snapshotFlow(flow, afterNow);
      }
      flow.networkDegraded = false;
      if (acct?.account && acct.account.type === "chatgpt") {
        flow.state = DEVICE_LOGIN_STATES.SUCCESS;
        flow.error = null;
        flow.accountLabel = String(acct.account.email || acct.account.planType || "ChatGPT").trim();
      }
    } catch {
      const afterNow = clock();
      if (startGen !== loginGeneration || ACTIVE_LOGINS.get(id) !== flow || isTerminalLoginState(flow.state)) {
        return snapshotFlow(flow, afterNow);
      }
      if (afterNow >= flow.deadlineMonoMs) {
        flow.state = DEVICE_LOGIN_STATES.EXPIRED;
        flow.networkDegraded = false;
        return snapshotFlow(flow, afterNow);
      }
      flow.networkDegraded = true;
    }
  }
  return snapshotFlow(flow, clock());
}

/** 取消进行中的 Device Code 登录流（先本地封锁终态再异步通知服务端，防取消期间迟到成功事件翻转状态） */
export async function cancelDeviceCodeLogin(loginId, { client = null } = {}) {
  const id = String(loginId || "").trim();
  const flow = ACTIVE_LOGINS.get(id);
  if (flow && !isTerminalLoginState(flow.state)) {
    flow.state = DEVICE_LOGIN_STATES.CANCELLED;
    flow.networkDegraded = false;
  }
  if (client && id && typeof client.accountLoginCancel === "function") {
    try { await client.accountLoginCancel({ loginId: id }); }
    catch { /* 服务端已自动清理或超时时忽略取消错误 */ }
  }
  if (flow) {
    return snapshotFlow(flow, flow.nowFn());
  }
  return { loginId: id || null, state: DEVICE_LOGIN_STATES.CANCELLED, userCode: null, verificationUrl: null, remainingSec: 0, networkDegraded: false, error: null };
}

export function getDeviceCodeLoginState(loginId) {
  const flow = ACTIVE_LOGINS.get(String(loginId || "").trim());
  return flow ? snapshotFlow(flow, flow.nowFn()) : null;
}

export function clearDeviceCodeLoginFlows() {
  loginGeneration += 1;
  inflightLoginStart = null;
  ACTIVE_LOGINS.clear();
}
