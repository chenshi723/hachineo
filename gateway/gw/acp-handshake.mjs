// ─────────────────────────────────────────────────────────────────────
//  acp-handshake.mjs —— ACP 冷启动握手、模型/思考强度/模式协商与 load 重放屏障
//
//  不持有回合写权：绝不直接读写 run、state 或池表，只返回协商结果或触发受限回调，
//  由 acp.mjs 统一推进阶段并将 client 立即登记到回合租约以支持中途取消。
// ─────────────────────────────────────────────────────────────────────
import { log, tz } from "./config.mjs";
import { ACP_PROTOCOL_VERSION, createAcpClient, poolKey, withAgySettingsLock } from "./acp-client.mjs";

const defaultSleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** Per-client 权限模式同步状态机：单客户端串行化 RPC，按单调 seq 拦截乱序/过期完成与拒绝 */
export const acpPermRank = (m) => ({ bypassPermissions: 4, auto: 3, acceptEdits: 2, default: 1, dontAsk: 0, plan: 0 }[m] ?? 1);
export const isAcpPermDowngrade = (prev, next) => acpPermRank(next) < acpPermRank(prev) || (next !== prev && acpPermRank(next) === 0);

export function createPermSync(appliedMode = null, dirty = false) {
  return { seq: 0, dirty: Boolean(dirty), appliedMode: appliedMode || null, lastSentMode: appliedMode || null, inFlight: null };
}

export function mirrorPermSyncToEntry(ps, entry) {
  if (!entry || !ps) return;
  entry.permSync = ps;
  entry.appliedPermMode = ps.appliedMode;
  entry.permSyncDirty = ps.dirty;
}

export function ensureEntryPermSync(entry) {
  if (!entry) return createPermSync(null, false);
  if (!entry.permSync) {
    entry.permSync = createPermSync(entry.appliedPermMode ?? null, Boolean(entry.permSyncDirty));
  }
  return entry.permSync;
}

export async function waitPermSync(ps) {
  while (ps?.inFlight) {
    const cur = ps.inFlight;
    await cur.then(() => null, () => null);
    if (ps.inFlight === cur) break;
  }
}

export function dispatchPermSync({
  ps,
  entry = null,
  targetMode,
  shouldSend = null,
  sendRpc,
  canCommit = null,
  onCommit = null,
  onError = null,
}) {
  const seq = ++ps.seq;
  ps.dirty = true;
  if (entry) entry.permSyncDirty = true;

  const prev = ps.inFlight;
  let runPromise;
  const exec = async () => {
    try {
      if (typeof shouldSend === "function" && !shouldSend(seq)) return false;
      const rpcP = sendRpc();
      ps.lastSentMode = targetMode;
      await rpcP;
      if (seq !== ps.seq) return false;
      if (typeof canCommit === "function" && !canCommit(seq)) return false;
      ps.appliedMode = targetMode;
      ps.dirty = false;
      if (entry) {
        entry.appliedPermMode = targetMode;
        entry.permSyncDirty = false;
      }
      onCommit?.(targetMode, seq);
      return true;
    } catch (err) {
      if (seq === ps.seq) {
        ps.dirty = true;
        if (entry) entry.permSyncDirty = true;
        onError?.(err, seq);
      }
      return false;
    }
  };
  runPromise = (prev ? prev.then(exec, exec) : exec()).then(
    (ok) => { if (ps.inFlight === runPromise) ps.inFlight = null; return ok; },
    () => { if (ps.inFlight === runPromise) ps.inFlight = null; return false; },
  );
  ps.inFlight = runPromise;
  return runPromise;
}

export function buildEffectiveAgyArgs({ args, isDefaultAgyArgs, useSkipPermsFlag, extraDirs = [] }) {
  if (!isDefaultAgyArgs) return args;
  return [
    ...args,
    ...(useSkipPermsFlag && !args.includes("--dangerously-skip-permissions") ? ["--dangerously-skip-permissions"] : []),
    ...extraDirs.filter((d) => !args.some((a) => a === `--add-dir=${d}`)).map((d) => `--add-dir=${d}`),
  ];
}

function buildSessionMeta({ mcpServers, systemPromptAppend, supportsSysPromptAppend, env = null }) {
  const antigravity = {};
  const lazyVal = env?.CCAPP_DEVICE_MCP_LAZY ?? process.env.CCAPP_DEVICE_MCP_LAZY;
  if (Array.isArray(mcpServers) && mcpServers.some((s) => s?.name === "device") && lazyVal !== "1") {
    antigravity.eagerMcpServers = ["device"];
  }
  if (supportsSysPromptAppend && typeof systemPromptAppend === "string" && systemPromptAppend.length > 0) {
    antigravity.systemPrompt = { append: systemPromptAppend };
  }
  return Object.keys(antigravity).length ? { _meta: { antigravity } } : {};
}

const ACP_TRANSPORT_ERR_CODES = new Set([
  "ETIMEDOUT", "ECONNRESET", "ECONNREFUSED", "ENETUNREACH", "EHOSTUNREACH",
  "EAI_AGAIN", "ENOTFOUND", "EPIPE", "ECONNABORTED", "ESOCKETTIMEDOUT",
]);

const ACP_TRANSPORT_ERR_RE = new RegExp(
  [
    "TLS handshake timeout|context deadline exceeded|Client\\.Timeout exceeded|i\\/o timeout",
    "connection reset by peer|connection refused|network is unreachable|no route to host",
    "unexpected EOF|broken pipe|dial tcp|lookup [^\\s]+: no such host|proxyconnect|socks connect",
    "http2:.*connection|remote error: tls|\\bx509:|loadCodeAssist|fetchAvailableModels",
    "\\b(?:ECONNRESET|ECONNREFUSED|ENETUNREACH|EHOSTUNREACH|ETIMEDOUT|EAI_AGAIN|ENOTFOUND|EPIPE)\\b",
    "\\b(?:http(?:\\s+status)?|status(?:\\s+code)?|error|code)\\s*[:=]?\\s*(?:502|503|504)(?![0-9])|\\b(?:Service Unavailable|Bad Gateway|Gateway Timeout)\\b",
    "\\bcode\\s*=\\s*(?:Unavailable|DeadlineExceeded)\\b",
  ].join("|"),
  "i",
);

/** 判断 ACP RPC 错误是否属于上游网络/TLS/传输故障（此时串联 90s session/load 只会重复卡死，应快速失败） */
export function isAcpTransportOrUpstreamErr(err) {
  if (!err) return false;
  if (typeof err.code === "string" && ACP_TRANSPORT_ERR_CODES.has(err.code.toUpperCase())) return true;
  const parts = [typeof err === "string" ? err : (err.message || "")];
  if (err.data !== undefined && err.data !== null) {
    if (typeof err.data === "string") parts.push(err.data);
    else {
      try { parts.push(JSON.stringify(err.data)); }
      catch { parts.push(String(err.data)); }
    }
  }
  return ACP_TRANSPORT_ERR_RE.test(parts.join(" "));
}

/**
 * 冷启动 ACP 会话：
 * 仅在 AGY_SETTINGS_LOCK 内完成 syncSettings → 安全模式与 poolKey 重算 → spawn（同步回调 onClientCreated）→ initialize，
 * 随后立即放锁，在锁外执行可能涉及慢网络的 authenticate 与 session/resume|load|new，避免单会话弱网队头阻塞无关会话。
 */
export async function coldStartAcpSession({
  bin, args, cwd, env, requestedSessionId = null, model = "", permMode = "default", getPermMode = null,
  authType = "", apiKey = "", mcpServers = [], extraDirs = [], extraEnv = null, extraModels = null,
  syncSettings = null, systemPromptAppend = "",
  isDefaultAgyArgs = false, restrictMode = false, hasDisallowed = false, restrictedRun = false,
  resumeTimeoutMs = 45000, loadTimeoutMs = 90000,
  isAborted = () => false,
  isSafeMode = () => false,
  abortSignal = null,
  makeHandlers,
  onClientCreated = null,
  onPermClamped = null,
  onAgentVersion = null,
  onSessionCreated = null,
  onSessionSwitched = null,
  onTier = null,
  createClient = createAcpClient,
  withSettingsLock = withAgySettingsLock,
}) {
  const bootLocked = async () => {
    if (isAborted()) throw new Error("aborted before spawn");
    if (typeof syncSettings === "function") {
      const syncRes = await syncSettings();
      if (syncRes === false || (syncRes && typeof syncRes === "object" && (syncRes.error || syncRes.ok === false))) {
        const why = typeof syncRes?.error === "string" && syncRes.error
          ? syncRes.error
          : (typeof syncRes?.message === "string" && syncRes.message ? syncRes.message : "syncSettings failed");
        const err = new Error(`[agy-acp] syncSettings failed: ${why}`);
        err.code = "ACP_SETTINGS_SYNC_FAILED";
        throw err;
      }
    }
    if (isAborted()) throw new Error("aborted before spawn");

    // TLA-P1-1：等 withAgySettingsLock / syncSettings 期间安全模式或用户手动降权可能已生效，spawn 前一刻重读实时权限重算旗标与 poolKey
    let curPermMode = typeof getPermMode === "function" ? (getPermMode() || permMode) : permMode;
    const safeNow = Boolean(isSafeMode());
    if (safeNow && (curPermMode === "bypassPermissions" || curPermMode === "acceptEdits" || curPermMode === "auto")) {
      curPermMode = "default";
      onPermClamped?.("default");
    }
    const useSkipPermsFlag = isDefaultAgyArgs && !safeNow && curPermMode === "bypassPermissions"
      && !restrictMode && !hasDisallowed && !restrictedRun;
    const effectiveArgs = buildEffectiveAgyArgs({ args, isDefaultAgyArgs, useSkipPermsFlag, extraDirs });
    const pKey = poolKey({
      bin, args: effectiveArgs, cwd, authType, apiKey, env, extraEnv, extraModels,
      addDirs: extraDirs, mcpServers, safeMode: safeNow, systemPromptAppend,
    });

    const client = createClient({
      bin,
      args: effectiveArgs,
      cwd,
      env,
      ...makeHandlers(),
    });
    // 获得 client 后立即同步交还回合登记租约与取消句柄，绝不推迟到握手结束
    onClientCreated?.({ client, permMode: curPermMode, useSkipPermsFlag, effectiveArgs, pKey });

    // 1. initialize（本地进程启动并读完 settings.json 后即放锁，对齐 autotitle.mjs）
    const initRes = await client.request("initialize", {
      protocolVersion: ACP_PROTOCOL_VERSION,
      clientCapabilities: { fs: { readTextFile: false, writeTextFile: false }, terminal: false, elicitation: { form: {} } },
      clientInfo: { name: "hachineo", version: process.env.CCAPP_APP_VERSION || "0.1.0" },
    }, 30000);
    if (initRes?.agentInfo?.version) {
      onAgentVersion?.(String(initRes.agentInfo.version));
    }
    return { client, initRes, curPermMode, useSkipPermsFlag, effectiveArgs, pKey };
  };

  const { client, initRes, curPermMode, useSkipPermsFlag, effectiveArgs, pKey } = typeof syncSettings === "function"
    ? await withSettingsLock(bootLocked, { signal: abortSignal })
    : await bootLocked();

  if (isAborted()) throw new Error("aborted");

  // 2. authenticate（锁外执行，避免 OAuth 刷新等网络耗时阻塞无关会话冷启）
  const authMethods = Array.isArray(initRes?.authMethods) ? initRes.authMethods : [];
  const isVendorApiKey = typeof authType === "string" && authType !== "gemini-api-key" && /-api-key$/.test(authType);
  if (isVendorApiKey) {
    log(`[agy-acp] ${authType}：非 ACP 官方认证方法，跳过 authenticate（agy 无通用第三方 bearer 通道，见 rem-C2；仅 protocol:"gemini" 的厂商经 agyEnv/settings 交 key）`);
  }
  if (authType && !isVendorApiKey && authMethods.length && !authMethods.some((m) => m.id === authType)) {
    const declared = authMethods.map((m) => m.id).filter(Boolean).join(", ") || "(无)";
    throw new Error(`[agy-acp] agent 未声明认证方式 ${authType}（已声明：${declared}），无法按该方式认证`);
  }
  if (authType && !isVendorApiKey && authMethods.some((m) => m.id === authType)) {
    const authParams = { methodId: authType };
    if (authType === "gemini-api-key" && apiKey) {
      authParams._meta = { "api-key": apiKey };
    }
    try {
      await client.request("authenticate", authParams, 20000);
    } catch (e) {
      if (/already (authenticated|authorized|logged in|signed in)|authentication (not required|not needed)/i.test(e.message || "")) {
        log(`[agy-acp] authenticate(${authType})：已认证过，继续`);
      } else {
        throw new Error(`[agy-acp] authenticate(${authType}) 失败：${e.message}`);
      }
    }
  }

  if (isAborted()) throw new Error("aborted");

  // 3. 优先 session/resume（无历史重放），其次回落 session/load，最后 session/new
  const caps = initRes?.agentCapabilities || {};
  const promptCapabilities = caps.promptCapabilities || null;
  const canClose = Boolean(caps.sessionCapabilities?.close || caps.session_capabilities?.close);
  const canLogout = Boolean(caps.auth?.logout);
  const supportsSysPromptAppend = Boolean(caps._meta?.antigravity?.systemPrompt?.append);
  const appliedSysAppend = (supportsSysPromptAppend && typeof systemPromptAppend === "string" && systemPromptAppend.length > 0)
    ? systemPromptAppend
    : "";
  const sessionMetaParam = buildSessionMeta({ mcpServers, systemPromptAppend, supportsSysPromptAppend, env });
  const canResume = !!(caps.sessionCapabilities?.resume || caps.session_capabilities?.resume);
  const canLoad = !!(caps.loadSession || caps.load_session || caps.sessionCapabilities?.load || caps.session_capabilities?.load);
  // agy 1.5.13 的 BuildInitializeResult 未声明 sessionCapabilities.additionalDirectories，
  // 但其 sessionWorkspaceDirs 实际读取 NewSessionParams.AdditionalDirs（否则 /sdcard/hachineo 等附加目录会被当成越界目录拦截）。
  const extraDirParam = extraDirs.length ? { additionalDirectories: extraDirs } : {};
  let sessRes = null;
  let resumeErr = null;
  let resumeFastFail = false;
  let loadErr = null;
  let usedLoad = false;
  let activeSessionId = requestedSessionId;
  if (requestedSessionId && canResume) {
    try {
      sessRes = await client.request("session/resume", {
        sessionId: requestedSessionId,
        cwd,
        mcpServers,
        ...extraDirParam,
        ...sessionMetaParam,
      }, resumeTimeoutMs);
    } catch (e) {
      resumeErr = e;
      if (isAborted()) throw new Error("aborted");
      resumeFastFail = Boolean(client.closed || isAcpTransportOrUpstreamErr(e));
      if (resumeFastFail) {
        const whyTag = e?.code === "ETIMEDOUT" ? "超时" : (client.closed ? "连接已断开" : "上游网络/传输异常");
        log(`[agy-acp] session/resume ${whyTag}，跳过 session/load 快速失败: ${e.message}`);
      } else {
        log(`[agy-acp] session/resume 失败，尝试 session/load: ${e.message}`);
      }
    }
  }
  if (!sessRes && requestedSessionId && canLoad && !client.closed && !resumeFastFail) {
    try {
      sessRes = await client.request("session/load", {
        sessionId: requestedSessionId,
        cwd,
        mcpServers,
        ...extraDirParam,
        ...sessionMetaParam,
      }, loadTimeoutMs);
      usedLoad = true;
    } catch (e) {
      loadErr = e;
      if (isAborted()) throw new Error("aborted");
      log(`[agy-acp] session/load 失败（保留原会话号不静默新建）: ${e.message}`);
    }
  }
  if (!sessRes && requestedSessionId && (canResume || canLoad)) {
    if (isAborted()) throw new Error("aborted");
    const why = loadErr?.message || resumeErr?.message || "恢复会话失败";
    const err = new Error(tz("无法恢复原会话（{why}），已保留当前会话未新建，请重试或手动开启新对话", { why }));
    const errCode = loadErr?.code || resumeErr?.code;
    if (typeof errCode === "string" && ACP_TRANSPORT_ERR_CODES.has(errCode.toUpperCase())) err.code = errCode;
    throw err;
  }
  if (!sessRes) {
    sessRes = await client.request("session/new", {
      cwd,
      mcpServers,
      ...extraDirParam,
      ...sessionMetaParam,
    }, 30000);
    if (!sessRes?.sessionId) throw new Error(tz("新建会话失败：Agent 没有返回会话号，请重试"));
    activeSessionId = sessRes.sessionId;
    onSessionCreated?.(activeSessionId);
  }

  let sessionSwitched = false;
  if (requestedSessionId && activeSessionId && activeSessionId !== requestedSessionId) {
    sessionSwitched = true;
    onSessionSwitched?.({
      type: "note",
      key: "acp-session-switched",
      text: tz("旧会话无法恢复（Agent 不支持恢复或恢复失败），已新建会话继续。本轮写进了新会话，旧会话的历史仍保留在本地记录中。"),
    });
  }

  const sessModels = sessRes?.models || null;
  const sessModes = sessRes?.modes || null;
  const sessConfig = Array.isArray(sessRes?.configOptions) ? sessRes.configOptions : null;
  const activeModel = model || sessModels?.currentModelId || "antigravity";
  const tier = sessRes?._meta?.antigravity?.tier || null;
  if (tier?.name) onTier?.(tier);

  return {
    client,
    activeSessionId,
    sessionSwitched,
    usedLoad,
    sessModels,
    sessModes,
    sessConfig,
    activeModel,
    promptCapabilities,
    canClose,
    canLogout,
    supportsSysPromptAppend,
    appliedSysAppend,
    permMode: curPermMode,
    useSkipPermsFlag,
    effectiveArgs,
    pKey,
  };
}

/**
 * C6 前置校验（必须在 emit({ type: "init" }) 之前）：
 * agent 明确列出可用模型且不含目标模型时立刻拒绝，避免 init 宣称已切到不存在的模型。
 */
export function validateAcpModelSelection({ model = "", agentModel = null, reused = false, poolModel = null, sessModels = null, sessConfig = null }) {
  const switchModel = agentModel == null ? model : agentModel;
  const cfgModelOpts = sessConfig?.find((c) => c.id === "model")?.options;
  const availModels = sessModels?.availableModels;
  const modelListsDeclared = (Array.isArray(cfgModelOpts) && cfgModelOpts.length > 0)
    || (Array.isArray(availModels) && availModels.length > 0);
  const modelOffered = !modelListsDeclared
    || (Array.isArray(cfgModelOpts) && cfgModelOpts.some((o) => o.value === switchModel || o.id === switchModel))
    || (Array.isArray(availModels) && availModels.some((m) => m.modelId === switchModel || m.id === switchModel));
  const modelSwitchNeeded = !!(switchModel && (!reused || poolModel !== model));
  if (modelSwitchNeeded && !modelOffered) {
    const offered = [
      ...(Array.isArray(availModels) ? availModels.map((m) => m.modelId || m.id).filter(Boolean) : []),
      ...(Array.isArray(cfgModelOpts) ? cfgModelOpts.map((o) => o.value || o.id).filter(Boolean) : []),
    ];
    throw new Error(`[agy-acp] agent 不提供模型 ${switchModel}（可用：${[...new Set(offered)].join(", ") || "(无)"}），无法切换`);
  }
  const coldNoModels = !reused && !modelListsDeclared && !sessModels?.currentModelId;
  const activeModel = model || sessModels?.currentModelId || "antigravity";
  return { switchModel, modelListsDeclared, modelSwitchNeeded, coldNoModels, activeModel };
}

function isMissingModelConfigRes(res) {
  if (!res || typeof res !== "object" || !Object.hasOwn(res, "configOptions")) return false;
  if (!Array.isArray(res.configOptions) || res.configOptions.length === 0) return true;
  const mCfg = res.configOptions.find((c) => c?.id === "model");
  if (!mCfg) return true;
  if (Array.isArray(mCfg.options) && mCfg.options.length === 0) return true;
  return false;
}

function isModelConfigUnavailableErr(err) {
  return /failed to get model config|no model configuration|loadCodeAssist|fetchAvailableModels|TLS handshake timeout|model infos from API server/i
    .test(String(err?.message || err || ""));
}

/**
 * 会话配置协商：模型切换（含冷启动缺模型短等重试）、思考强度（仅记确认生效值）、
 * 受限权限模式 fail-closed 收紧与 session/load 历史重放排空屏障。
 */
export async function negotiateAcpSessionConfig({
  client,
  sessionId,
  reused = false,
  poolModel = null,
  poolEffort = null,
  model = "",
  switchModel = "",
  modelSwitchNeeded = false,
  coldNoModels = false,
  switchEffort = "",
  wantServerMode = "",
  getWantServerMode = null,
  effectivePermMode = "default",
  permSyncDirty = false,
  waitPendingPermSync = null,
  getEffectivePermMode = null,
  isPermSyncDirty = null,
  restrictMode = false,
  isSafeMode = null,
  sessConfig = null,
  usedLoad = false,
  modelRetryDelayMs = 1500,
  isAborted = () => false,
  applyMode,
  getReplaySeenAt = () => 0,
  emitNote = null,
  onModelMissingFail = null,
  onRestrictModeFail = null,
  sleep = defaultSleep,
  now = () => Date.now(),
}) {
  let curConfig = sessConfig;
  let modelApplied = null;
  let effortApplied = null;

  // 4a. 模型切换与冷启动缺模型重试（MIG-6 / 7.2）
  if (modelSwitchNeeded) {
    const trySetModel = async () => {
      const res = await client.request("session/set_config_option", {
        sessionId,
        configId: "model",
        value: switchModel,
      }, 10000);
      if (isMissingModelConfigRes(res)) {
        return { ok: false, missingConfig: true, err: null, res };
      }
      if (Array.isArray(res?.configOptions) && res.configOptions.length > 0) {
        curConfig = res.configOptions;
      }
      return { ok: true, missingConfig: false, err: null, res };
    };
    let modelRes;
    try {
      modelRes = await trySetModel();
    } catch (e) {
      modelRes = { ok: false, missingConfig: coldNoModels || isModelConfigUnavailableErr(e), err: e, res: null };
    }
    if (!modelRes.ok && modelRes.missingConfig) {
      if (isAborted()) throw new Error("aborted");
      const delayMs = Math.max(0, Number(modelRetryDelayMs) || 0);
      if (delayMs > 0) {
        log(`[agy-acp] 模型列表尚未就绪，${delayMs}ms 后重试切换到 ${switchModel}`);
        const waitUntil = now() + delayMs;
        while (now() < waitUntil) {
          if (isAborted()) throw new Error("aborted");
          await sleep(Math.min(100, Math.max(10, waitUntil - now())));
        }
      }
      if (isAborted()) throw new Error("aborted");
      try {
        modelRes = await trySetModel();
      } catch (e) {
        modelRes = { ok: false, missingConfig: coldNoModels || isModelConfigUnavailableErr(e), err: e, res: null };
      }
    }
    if (modelRes.ok) {
      modelApplied = switchModel;
    } else if (modelRes.missingConfig) {
      onModelMissingFail?.();
      const why = modelRes.err ? String(modelRes.err?.message || modelRes.err) : "agent 返回空模型列表";
      throw new Error(`[agy-acp] 未能拉取可用模型列表，无法切换到 ${switchModel}（可能是冷启动网络或 TLS 超时），请重试：${why}`);
    } else {
      emitNote?.({
        type: "note",
        key: "acp-model-rejected",
        text: tz("模型「{model}」设置被 agent 拒绝（{msg}），已按默认跑。", { model: switchModel, msg: String(modelRes.err?.message || modelRes.err) }),
      });
    }
  } else if (switchModel && reused && poolModel === model) {
    modelApplied = switchModel;
  }

  // 4b. 思考强度 thought_level（只记确认生效值，不支持或被拒均留 null 供下轮重试）
  if (switchEffort && (!reused || poolEffort !== switchEffort)) {
    const effOpts = curConfig?.find((c) => c.id === "thought_level")?.options;
    if (Array.isArray(effOpts) && !effOpts.some((o) => o.value === switchEffort)) {
      emitNote?.({
        type: "note",
        key: "acp-effort-unsupported",
        text: tz("该模型不支持思考强度「{effort}」，已按默认跑。", { effort: switchEffort }),
      });
    } else {
      try {
        const effRes = await client.request("session/set_config_option", {
          sessionId,
          configId: "thought_level",
          value: switchEffort,
        }, 10000);
        if (Array.isArray(effRes?.configOptions) && effRes.configOptions.length > 0) {
          curConfig = effRes.configOptions;
        }
        const missingEffCfg = !!(effRes && typeof effRes === "object" && Object.hasOwn(effRes, "configOptions")
          && (!Array.isArray(effRes.configOptions) || !effRes.configOptions.some((c) => c?.id === "thought_level")));
        if (!missingEffCfg) effortApplied = switchEffort;
      } catch (e) {
        emitNote?.({
          type: "note",
          key: "acp-effort-rejected",
          text: tz("思考强度「{effort}」设置被 agent 拒绝（{msg}），已按默认跑。", { effort: switchEffort, msg: String(e?.message || e) }),
        });
      }
    }
  } else if (switchEffort && reused && poolEffort === switchEffort) {
    effortApplied = switchEffort;
  }

  // 4c. 服务端权限模式同步（先排空在途权限同步，再动态读取目标权限与实态；restrictMode/safeMode 下未确认必须 fail-closed 中止本轮）
  const readWantMode = () => (typeof getWantServerMode === "function" ? getWantServerMode() : wantServerMode);
  const mustFailClosed = () => Boolean(restrictMode || (typeof isSafeMode === "function" && isSafeMode()));
  const syncServerPermMode = async (forceCheckOnly = false) => {
    for (let pass = 0; pass < 3; pass++) {
      await waitPendingPermSync?.();
      if (isAborted()) throw new Error("aborted");
      const curWant = readWantMode();
      const liveAppliedMode = typeof getEffectivePermMode === "function" ? getEffectivePermMode() : effectivePermMode;
      const livePermDirty = typeof isPermSyncDirty === "function" ? Boolean(isPermSyncDirty()) : Boolean(permSyncDirty);
      const alreadySynced = (reused || forceCheckOnly) && liveAppliedMode === curWant && !livePermDirty;
      if (!curWant || alreadySynced) return;
      const modeOk = await applyMode(curWant);
      await waitPendingPermSync?.();
      if (isAborted()) throw new Error("aborted");
      const nextWant = readWantMode();
      const hasLiveGetters = typeof getEffectivePermMode === "function";
      const postApplied = hasLiveGetters ? getEffectivePermMode() : (modeOk ? curWant : null);
      const postDirty = typeof isPermSyncDirty === "function" ? Boolean(isPermSyncDirty()) : false;
      const confirmed = nextWant === curWant && (hasLiveGetters ? (postApplied === nextWant && !postDirty) : Boolean(modeOk));
      if (confirmed) return;
      if (nextWant !== curWant && pass < 2) continue;
      if (mustFailClosed()) {
        onRestrictModeFail?.();
        throw new Error(restrictMode
          ? "failed to restrict server permission mode for disallowedTools"
          : "failed to enforce safe-mode server permission mode");
      }
      return;
    }
  };
  await syncServerPermMode(false);

  // 4d. session/load 回落重放排空屏障（B3）：至少等 600ms，期间有重放按 200ms 静默顺延，上限 1500ms
  if (usedLoad) {
    const drainStart = now();
    const waitEnd = drainStart + 1500;
    while (now() < waitEnd) {
      if (isAborted()) throw new Error("aborted");
      const quietMs = now() - getReplaySeenAt();
      if (now() - drainStart >= 600 && quietMs >= 200) break;
      await sleep(60);
    }
    await syncServerPermMode(true);
  }

  return { sessConfig: curConfig, modelApplied, effortApplied };
}
