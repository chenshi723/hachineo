import fs from "node:fs";
import path from "node:path";
import { CFG, PATHS, log, tz } from "./config.mjs";
import { dropModelCache, execAgyModelsShared, isLoginMode, loggedInKnown, noteLoggedIn, parseAgyModelsOutput } from "./models.mjs";
import { hasEngineSessionFiles as hasAgySessionFiles, listEngineCredentialFiles as listAgyCredentialFiles, poolPort } from "./engine-port.mjs";
export { hasAgySessionFiles, listAgyCredentialFiles };
import { agyEnv } from "./claude.mjs";
import { RUNS } from "./runs.mjs";
import { PROVIDER, keyOf, providerById } from "./providers.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { publish } from "./bus.mjs";
import { writeAtomic } from "./statefile.mjs";
import {
  isAccountIneligibleText,
  isVerificationRequiredText,
  loginBrowserEnv,
  parseAgyQuotaJsonWithEmail,
  pickVerifyUrl,
  verificationErrorLine,
} from "./login-parse.mjs";
import { createLoginSessionController } from "./login-oauth.mjs";
import { AGY_QUOTA_ACTIVE_THROTTLE_MS, createAgyQuotaController } from "./login-quota.mjs";

export { isAccountIneligibleText, isVerificationRequiredText, loginBrowserEnv, pickVerifyUrl };
export { AGY_QUOTA_ACTIVE_THROTTLE_MS };

// ── Google Antigravity 账户登录（OAuth 全程由官方 agy CLI 完成；网关只转递地址与授权码，不碰凭据）──
function agyBin() {
  return PATHS.agy;
}

function authEnv(enterprise = false) {
  // 探针/登录用的环境：只组装变量，不同步 settings.json —— 查登录态是只读操作，
  // 同步会删掉当前 API Key 模式的 modelProvider/customModelsConfig（A4）。
  // 真切到订阅模式时，由下一轮真跑（run.mjs 的 agyEnv，默认同步）再翻转配置。
  const env = agyEnv({ provider: { id: enterprise ? "antigravity-enterprise" : "antigravity", login: true, nativeModels: true }, sync: false });
  delete env.GEMINI_API_KEY;
  delete env.GOOGLE_GEMINI_BASE_URL;
  return env;
}

// 凭据文件探测已抽到 ./agy-creds.mjs（login.mjs 与 models.mjs 同口径，reg-models F-3）：
// listAgyCredentialFiles / hasAgySessionFiles 由 engine-port 转发，本文件原样 re-export（见文件头）。
export let AUTH_CACHE = null;
let AUTH_GOOD = null;   // 最后一次问出结果的状态
let AUTH_INFLIGHT = null;
let VERIFY_GEN = 0;     // 外部 Verification Required 单调代数：防止并发在途 authStatus 晚返回时洗白待验证态
let AUTH_BG_T = null;

const TIER_FILE = path.join(CFG.home, ".cache", "hachineo-tier.json");
const AUTH_FILE = path.join(CFG.home, ".cache", "hachineo-auth.json");
const LOGIN_METHOD_FILE = path.join(CFG.home, ".cache", "hachineo-login-method.json");

function unlinkIgnoreMissing(filePath, label) {
  try {
    fs.unlinkSync(filePath);
  } catch (err) {
    if (err?.code !== "ENOENT") log(`[login] 清理${label}失败（${err?.code || err?.message}）`);
  }
}

function readAuthDisk() {
  try {
    const j = JSON.parse(fs.readFileSync(AUTH_FILE, "utf8"));
    if (j && j.v && typeof j.v === "object" && j.v.loggedIn === true) return j.v;
  } catch (err) {
    if (err?.code !== "ENOENT") log(`[login] 读取登录态缓存失败（${err?.code || err?.message}）`);
  }
  return null;
}

function writeAuthDisk(v) {
  try {
    if (!v || !v.loggedIn) { unlinkIgnoreMissing(AUTH_FILE, "登录态缓存"); return; }
    fs.mkdirSync(path.dirname(AUTH_FILE), { recursive: true });
    writeAtomic(AUTH_FILE, JSON.stringify({ at: Date.now(), v }), { mode: 0o600 });
  } catch (err) {
    log(`[login] 写入登录态缓存失败（${err?.code || err?.message}）`);
  }
}

function clearAuthDisk() {
  unlinkIgnoreMissing(AUTH_FILE, "登录态缓存");
}

let AUTH_TIER = (() => {
  try { const j = JSON.parse(fs.readFileSync(TIER_FILE, "utf8")); return typeof j?.name === "string" && j.name ? j.name : null; }
  catch { return null; }
})();

// 上一次经网关登录用的方式（personal / enterprise），落盘保存、退出登录时清除。
// authStatus 不再一律报 oauth-personal：企业登录后报 oauth-business（A12）。
let LAST_LOGIN_METHOD = (() => {
  try { const j = JSON.parse(fs.readFileSync(LOGIN_METHOD_FILE, "utf8")); return j?.method === "enterprise" ? "enterprise" : "personal"; }
  catch { return "personal"; }
})();

function noteLoginMethod(method) {
  LAST_LOGIN_METHOD = method === "enterprise" ? "enterprise" : "personal";
  try {
    fs.mkdirSync(path.dirname(LOGIN_METHOD_FILE), { recursive: true });
    writeAtomic(LOGIN_METHOD_FILE, JSON.stringify({ method: LAST_LOGIN_METHOD, at: Date.now() }), { mode: 0o600 });
  } catch (err) {
    log(`[login] 写入登录方式缓存失败（${err?.code || err?.message}）`);
  }
}
function loginAuthMethod() { return LAST_LOGIN_METHOD === "enterprise" ? "oauth-business" : "oauth-personal"; }

const loginSession = createLoginSessionController({
  agyBin,
  authEnv,
  onLoginMethod: noteLoginMethod,
  onVerificationRequired: (raw) => noteVerificationRequired(raw),
});

const quotaCtrl = createAgyQuotaController({
  agyBin,
  authEnv,
  getAuthEmail: () => AUTH_CACHE?.v?.email || null,
  onVerificationRequired: (raw) => noteVerificationRequired(raw),
});

export function parseAgyQuotaJson(rawUsage, rawCredits = null, now = Date.now()) {
  return parseAgyQuotaJsonWithEmail(rawUsage, rawCredits, now, AUTH_CACHE?.v?.email || null);
}

export function fetchAgyQuota(force = false) {
  return quotaCtrl.fetchAgyQuota(force);
}

export function refreshAgyQuotaSoon() {
  return quotaCtrl.refreshAgyQuotaSoon();
}

export function refreshAgyQuotaIfDue(now = Date.now()) {
  return quotaCtrl.refreshAgyQuotaIfDue(now);
}

/** 记录从 agy acp 会话响应 `_meta.antigravity.tier` 拿到的订阅档位（如 Google AI Ultra） */
export function noteAuthTier(tier) {
  const name = typeof tier === "string" ? tier.trim() : String(tier?.name || "").trim();
  if (!name || name === AUTH_TIER) return;
  AUTH_TIER = name;
  try {
    fs.mkdirSync(path.dirname(TIER_FILE), { recursive: true });
    writeAtomic(TIER_FILE, JSON.stringify({ name, at: Date.now() }), { mode: 0o600 });
  } catch (err) {
    log(`[login] 写入订阅档位缓存失败（${err?.code || err?.message}）`);
  }
  if (AUTH_CACHE?.v?.loggedIn) AUTH_CACHE.v.plan = name;
  if (AUTH_GOOD?.loggedIn) AUTH_GOOD.plan = name;
  publish({ type: "quota" });
}

/** 记录外部路径（登录输出、额度查询或 ACP 模型调用）观测到的 Google Verification Required 状态，防止回落误判为已登录 */
export function noteVerificationRequired(rawMsg = "") {
  VERIFY_GEN++;
  const verifyUrl = pickVerifyUrl(rawMsg) || AUTH_CACHE?.v?.verifyUrl || AUTH_GOOD?.verifyUrl || null;
  const prevEmail = AUTH_CACHE?.v?.email || AUTH_GOOD?.email || null;
  const v = {
    loggedIn: false,
    verificationRequired: true,
    verifyUrl,
    authMethod: loginAuthMethod(),
    email: prevEmail,
    org: null,
    plan: AUTH_TIER,
    error: verificationErrorLine(rawMsg),
  };
  AUTH_CACHE = { at: Date.now(), v };
  AUTH_GOOD = v;
  clearAuthDisk();
  noteLoggedIn(false);
  publish({ type: "quota" });
  return v;
}

/** `agy models` 的输出必须真像一份模型清单才算登录：至少一行是“模型 id + 显示名”，
 *  且 id 像模型 id（含数字与 -/.，不含冒号）。帮助文本/警告行即使 exit 0 也不算（A2）。 */
function looksLikeModelList(out) {
  let list = [];
  try { list = parseAgyModelsOutput(out); } catch { return false; }
  return list.some((m) => /^[A-Za-z0-9][A-Za-z0-9._-]*$/.test(m?.id || "") && /[0-9]/.test(m.id) && /[-.]/.test(m.id));
}

function execAgyModels(bin, env) {
  return execAgyModelsShared(bin, env || authEnv(), { timeoutMs: 10000, shared: !env });
}

export async function authStatus(force) {
  if (!force && AUTH_CACHE && Date.now() - AUTH_CACHE.at < 30000) return AUTH_CACHE.v;
  if (!force && AUTH_INFLIGHT) return AUTH_INFLIGHT;
  const bin = agyBin();
  if (!fs.existsSync(bin)) {
    const v = { loggedIn: false, authMethod: "none", email: null, org: null, plan: null, unknown: true, error: "Antigravity CLI (agy) 未安装" };
    AUTH_CACHE = { at: Date.now(), v };
    return v;
  }

  // API Key 模式：探针必须带 key 才能问出模型（A13）。authEnv() 会删 GEMINI_API_KEY，
  // 只适合 OAuth 探针；生效厂商是 API Key 模式、且它自己配了 key（apiKey / apiKeyEnv）
  // 时，用该厂商的 agyEnv 探。只认厂商自己的 key 来源，不拿别的厂商回落的 key 来探。
  const keyProv = PROVIDER;
  const isKeyMode = !!(keyProv && !keyProv.login && keyProv.protocol !== "openai" && (keyProv.authType === "gemini-api-key" || keyProv.authStyle === "gemini-api-key"));
  const apiKey = isKeyMode && (keyProv.apiKey || keyProv.apiKeyEnv) ? (keyOf(keyProv) || null) : null;

  // 冷启动 SWR：非强刷、内存尚无缓存且本地存在 OAuth 凭据文件时，秒回上次落盘结果或凭据推断，
  // 后台异步复核 `agy models`，避免首屏请求被 6s+ 的子进程冷启动堵住连接池。
  if (!force && !AUTH_CACHE && !apiKey && hasAgySessionFiles()) {
    const cached = readAuthDisk();
    const v = cached
      ? { ...cached, plan: cached.plan || AUTH_TIER }
      : { loggedIn: true, authMethod: loginAuthMethod(), email: null, org: null, plan: AUTH_TIER };
    AUTH_CACHE = { at: Date.now(), v };
    AUTH_GOOD = v;
    noteLoggedIn(true);
    if (!AUTH_BG_T) {
      AUTH_BG_T = setTimeout(() => {
        AUTH_BG_T = null;
        authStatus(true).catch((err) => log(`[login] 后台复核登录态失败（${err?.message || err}）`));
      }, 1500);
      AUTH_BG_T.unref?.();
    }
    return v;
  }

  const verifyGenAtStart = VERIFY_GEN;
  const run = (async () => {
    const r = await execAgyModels(bin, apiKey ? agyEnv({ provider: keyProv, sync: false }) : undefined);
    const out = `${r.stdout || ""}\n${r.stderr || ""}`.trim();
    // 未登录的文案先认（不赌退出码：实测 1.5.13 是 exit 1，别的版本可能不同）
    if (/please sign in|sign in to view/i.test(out)) {
      const v = { loggedIn: false, authMethod: "none", email: null, org: null, plan: null };
      AUTH_CACHE = { at: Date.now(), v }; AUTH_GOOD = v;
      if (!apiKey) clearAuthDisk();
      noteLoggedIn(false);
      return v;
    }
    // 有效模型清单优先于 stderr 警告：避免偶发告警把已成功列模型的登录态覆写为待验证
    if (r.status === 0 && out && looksLikeModelList(out)) {
      // 在途期间若并发额度/ACP 路径观测到 Google Verification Required，不得被旧探针结果洗白
      if (!apiKey && VERIFY_GEN !== verifyGenAtStart && AUTH_CACHE?.v?.verificationRequired) {
        return AUTH_CACHE.v;
      }
      // 邮箱只从“账号信息”行认，别从帮助文本/文档链接里捡（A2）
      const acctLine = out.split("\n").find((l) => /account|signed.?in|email|user|profile/i.test(l));
      const em = acctLine ? acctLine.match(/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/) : null;
      const v = { loggedIn: true, authMethod: apiKey ? "gemini-api-key" : loginAuthMethod(), email: em ? em[0] : null, org: null, plan: AUTH_TIER };
      AUTH_CACHE = { at: Date.now(), v }; AUTH_GOOD = v;
      if (loginSession.isVerificationRequired()) loginSession.clearVerification();
      if (!apiKey) writeAuthDisk(v);
      noteLoggedIn(true);
      return v;
    }
    // Issue #3：Google 触发额外安全验证（Verification Required）时不得回落到 hasAgySessionFiles() 误判为已登录
    if (isVerificationRequiredText(out)) {
      const v = { loggedIn: false, verificationRequired: true, verifyUrl: pickVerifyUrl(out) || null, authMethod: apiKey ? "gemini-api-key" : loginAuthMethod(), email: null, org: null, plan: AUTH_TIER, error: verificationErrorLine(out) };
      AUTH_CACHE = { at: Date.now(), v }; AUTH_GOOD = v;
      if (!apiKey) clearAuthDisk();
      noteLoggedIn(false);
      return v;
    }
    // 若已知账号正处于 Google Verification Required 待验证态，且本次探测仍未拿到有效模型清单，不得被本地凭据文件回落洗白为已登录
    if (!apiKey && (loginSession.isVerificationRequired() || AUTH_GOOD?.verificationRequired)) {
      const v = { loggedIn: false, verificationRequired: true, verifyUrl: pickVerifyUrl(out) || loginSession.verifyUrl() || AUTH_GOOD?.verifyUrl || null, authMethod: loginAuthMethod(), email: AUTH_GOOD?.email || null, org: null, plan: AUTH_TIER, error: AUTH_GOOD?.error || verificationErrorLine(loginSession.output() || out) };
      AUTH_CACHE = { at: Date.now(), v }; AUTH_GOOD = v;
      clearAuthDisk();
      noteLoggedIn(false);
      return v;
    }
    // 凭据文件回落：探测问不出结果时，有本地凭据文件就算登录
    if (hasAgySessionFiles()) {
      const v = { loggedIn: true, authMethod: loginAuthMethod(), email: AUTH_GOOD?.email || null, org: null, plan: AUTH_TIER };
      AUTH_CACHE = { at: Date.now(), v }; AUTH_GOOD = v;
      noteLoggedIn(true);
      return v;
    }
    // 问不出结果（起不来、超时、网络错）：不能当成「未登录」—— 有上次问出的就沿用并标旧，
    // 没有就标「不知道」，把原因带给界面（#102 04-010）
    if (!/not logged in|not authenticated/i.test(out)) {
      const error = String(out).split("\n").pop().slice(0, 300) || "exit " + r.status;
      const v = AUTH_GOOD ? { ...AUTH_GOOD, stale: true, error } : { loggedIn: false, authMethod: "none", email: null, org: null, plan: null, unknown: true, error };
      AUTH_CACHE = { at: Date.now(), v };
      return v;
    }
    const v = { loggedIn: false, authMethod: "none", email: null, org: null, plan: null };
    AUTH_CACHE = { at: Date.now(), v }; AUTH_GOOD = v;
    noteLoggedIn(false);
    return v;
  })().finally(() => { if (AUTH_INFLIGHT === run) AUTH_INFLIGHT = null; });
  AUTH_INFLIGHT = run;
  return run;
}

async function logoutAcpSessions() {
  const evicted = [];
  for (const [sid, entry] of [...poolPort().getPool().entries()]) {
    if (!entry) continue;
    if (!entry.authType || entry.authType === "oauth-personal" || entry.authType === "oauth-business") {
      const resEvict = poolPort().evictSessionForLogout(sid);
      if (resEvict) evicted.push(resEvict);
    }
  }
  await Promise.all(evicted.map(async ({ entry, finalize }) => {
    if (entry.canLogout && entry.client && !entry.client.closed) {
      await Promise.resolve()
        .then(() => entry.client.request("logout", {}, 1000))
        .catch((err) => { log(`[login] 登出常驻 ACP RPC 失败，继续销毁进程（${err?.message || err}）`); })
        .finally(() => finalize());
    } else {
      finalize();
    }
  }));
}

async function handleLoginStatus(res, u) {
  const need = loginSession.consumeDoneReport();
  // reg-models F-1（R9）：只在登录态由假变真时清一次模型缓存；首探（was=null）不清。
  const wasLoggedIn = loggedInKnown();
  const refreshParam = u.searchParams.get("refresh");
  const refresh = refreshParam === "1";
  const refreshQuotaOnly = refreshParam === "quota";
  const knownVerificationRequired = !!(loginSession.isVerificationRequired() || AUTH_CACHE?.v?.verificationRequired || AUTH_GOOD?.verificationRequired);
  const knownLoggedIn = !knownVerificationRequired && !!(AUTH_CACHE?.v?.loggedIn || AUTH_GOOD?.loggedIn || hasAgySessionFiles());
  let st;
  let agyLimits = null;
  if (refreshQuotaOnly && !need && knownLoggedIn) {
    // 纯额度刷新快路径：已确认登录时不再额外拉起 6s 的 `agy models`，直接强刷官方额度
    const cached = AUTH_CACHE?.v?.loggedIn ? AUTH_CACHE.v : (AUTH_GOOD?.loggedIn ? AUTH_GOOD : readAuthDisk());
    st = cached
      ? { ...cached, plan: cached.plan || AUTH_TIER }
      : { loggedIn: true, authMethod: loginAuthMethod(), email: null, org: null, plan: AUTH_TIER };
    agyLimits = await fetchAgyQuota(true).catch(() => quotaCtrl.getCached());
    if (AUTH_CACHE?.v?.verificationRequired) { st = AUTH_CACHE.v; agyLimits = null; }
  } else if ((refresh || need) && knownLoggedIn) {
    // 完整刷新在已登录态下并发执行 authStatus 与 fetchAgyQuota，避免两段串行累计 ~16–18s
    const [authRes, quotaRes] = await Promise.all([
      authStatus(true),
      fetchAgyQuota(true).catch(() => quotaCtrl.getCached()),
    ]);
    st = AUTH_CACHE?.v?.verificationRequired ? AUTH_CACHE.v : authRes;
    if (st.loggedIn && wasLoggedIn === false) dropModelCache();
    agyLimits = st.loggedIn ? quotaRes : null;
  } else {
    st = await authStatus(need || refresh || refreshQuotaOnly);
    if (st.loggedIn && wasLoggedIn === false) dropModelCache();
    if (st.loggedIn) {
      if (refresh || need || refreshQuotaOnly) {
        agyLimits = await fetchAgyQuota(true).catch(() => quotaCtrl.getCached());
        if (AUTH_CACHE?.v?.verificationRequired) { st = AUTH_CACHE.v; agyLimits = null; }
      } else {
        agyLimits = quotaCtrl.getCached();
        quotaCtrl.scheduleBackgroundRefresh();
      }
    }
  }
  return sendJson(res, 200, {
    ...st,
    ...loginSession.readStatusFields(),
    limits: st.loggedIn ? agyLimits : null,
  });
}

async function handleLogout(res) {
  if ([...RUNS.values()].some((r) => !r.ended && isLoginMode(providerById(r.provider) || undefined))) {
    return sendJson(res, 409, { error: "busy", message: tz("这一轮还在生成，等它跑完再退出登录。") });
  }
  await logoutAcpSessions();
  // 删本地凭据文件（与 hasAgySessionFiles 同一口径，三个目录递归删凭据特征文件，MIG-14），然后重探一次验证是不是真的退出了
  let deleted = 0;
  for (const fp of listAgyCredentialFiles()) {
    try {
      if (!fs.statSync(fp).isFile()) continue;
      fs.rmSync(fp);
      deleted++;
    } catch (err) {
      if (err?.code !== "ENOENT") log(`[login] 删除凭据文件失败（${err?.code || err?.message}）`);
    }
  }
  loginSession.clearVerification();
  AUTH_CACHE = null; AUTH_GOOD = null; AUTH_TIER = null;
  quotaCtrl.reset();
  clearAuthDisk();
  unlinkIgnoreMissing(TIER_FILE, "订阅档位缓存");
  unlinkIgnoreMissing(LOGIN_METHOD_FILE, "登录方式缓存");
  LAST_LOGIN_METHOD = "personal";
  noteLoggedIn(false);
  const v = await authStatus(true);   // 重探：真退了才算数
  if (v.loggedIn) {
    return sendJson(res, 200, { ok: false, message: tz("本地凭据已清但探测仍显示已登录（凭据可能存在别处）。请在应用内终端跑一次 agy，执行 /logout。") });
  }
  // reg-models F-1：退出成功也清一次模型缓存，否则旧账户的 live 清单再粘 10 分钟。
  dropModelCache();
  return sendJson(res, 200, { ok: true, message: deleted ? tz("已退出 Google 账户登录。") : tz("本来就没有本地登录凭据。") });
}

// ── 路由：/api/login/start /api/login/status /api/login/code /api/login/cancel /api/login/logout ──
export async function routeLogin(req, res, u, p) {
  if (req.method === "POST" && p === "/api/login/start") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    return sendJson(res, 200, await loginSession.start(b.method || "personal"));
  }
  if (req.method === "GET" && p === "/api/login/status") {
    return handleLoginStatus(res, u);
  }
  if (req.method === "POST" && p === "/api/login/code") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    return sendJson(res, 200, await loginSession.submitCode(b.code));
  }
  if (req.method === "POST" && p === "/api/login/cancel") {
    loginSession.cancel();
    AUTH_CACHE = null; AUTH_GOOD = null; clearAuthDisk();   // 取消登录后别在 30 秒缓存里继续显旧的登录态
    return sendJson(res, 200, { ok: true });
  }
  if (req.method === "POST" && p === "/api/login/logout") {
    return handleLogout(res);
  }
  return NEXT;
}
