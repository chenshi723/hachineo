// ─────────────────────────────────────────────────────────────────────
//  engine-agy-adapter.mjs —— Antigravity (agy / ACP) 引擎端口适配器（L2）
//
//  将现有 acp* / agy-* / openaicompat* / teamwork-guard 实现装配为
//  engine-port.mjs 声明的 7 组标准端口，使非引擎业务层与 server.mjs
//  零直接依赖任何 agy/acp 内部文件。
// ─────────────────────────────────────────────────────────────────────
import { CFG, LAST_LANG, log, tz } from "./config.mjs";
import { PROVIDER, acpAuthType, keyOf, providerById } from "./providers.mjs";
import { agyCmd, agyEnv, claudeBlocked, isGeminiApiKey, killTree, syncAgySettings, syncAgyToolSummary } from "./claude.mjs";
import {
  agyAddMcp,
  agyDisableMcp,
  agyEditMcp,
  agyEnableMcp,
  agyEngineExtraSessionSizes,
  agyEngineJunkRoots,
  agyEngineJunkUnits,
  agyEngineProgramEntries,
  agyForgetMcp,
  agyGetInstalledCliInfo,
  agyGetMcp,
  agyInstallCliUpdate,
  agyIsCliReady,
  agyListMcp,
  agyListPlugins,
  agyListToggleableSkillDirs,
  agyPluginOp,
  agyRecheckCliIntegrity,
  agyReconcileCli,
  agyRemoveMcp,
  agySetSkillMode,
  agySkillOverrides,
  agyTermKeyMaterial,
  agyToggleComponentSkill,
  fetchAgyCliVersions,
  formatAgyLoginCommand,
  resetAgyPluginStateFlight,
} from "./agy-ext-ops.mjs";
import { sessProvider } from "./session-pins.mjs";
import {
  ACP_PROTOCOL_VERSION,
  abortAcpIdleBurst,
  acpActiveOriginRuns,
  acpPoolSessionForPid,
  closeAcpSession,
  createAcpClient,
  getAcpIdleRuns,
  getAcpPoolBg,
  getLiveAcpAgentIds,
  getLiveAcpAgentRecords,
  hasAcpIdleBurst,
  isAcpToolAllowed,
  isAcpToolDisallowed,
  onAcpIdleSettled,
  releaseAcpIdleGate,
  runAcpTurn,
  setAcpPoolPermMode,
  stopAcpBgTask,
  withAgySettingsLock,
} from "./acp.mjs";
import { ACP_POOL, evictAcpSessionForLogout, isAcpClientDead } from "./acp-pool.mjs";
import { hasAgySessionFiles, listAgyCredentialFiles } from "./agy-creds.mjs";
import {
  advanceAgyBrainToEof,
  bindQuotaRefreshPort,
  flushAgyUsageState,
  getAgyClaudeTurns,
  hasBrainTranscript,
  importBrainHistory,
  isCapacityBlocked,
  isQuotaRefreshPortBound,
  prepareBrainImport,
  recordAgyClaudeTurns,
  recordRpcFallbackUsage,
  recoverPendingBrainJournal,
  registerBrainParent,
  resolveUsageModel,
  scanAgyBrain,
  scanAgyBrainConv,
  scheduleAgyBrainFollowup,
  startAgyUsage,
} from "./agy-usage.mjs";
import {
  DEFAULT_OPENAI_MAX_CONCURRENCY,
  MAX_OPENAI_MAX_CONCURRENCY,
  MIN_OPENAI_MAX_CONCURRENCY,
  OPENAI_MODEL_RE,
  chatUrl,
  closeOpenAiIngress,
  ensureOpenAiIngress,
  modelsUrlOf,
  normalizeBase,
  normalizeMaxConcurrency,
  openAiIngressFor,
  parseMaxConcurrency,
  redactKey,
  updateOpenAiConcurrency,
  updateOpenAiModels,
} from "./openaicompat.mjs";
import { cleanupLegacyTeamworkGuards } from "./teamwork-guard.mjs";
import { bindEnginePorts, isEnginePortsBound } from "./engine-port.mjs";

async function forkAgySession(opts = {}) {
  const sessionId = String(opts.sessionId || "").trim();
  if (!sessionId) throw new Error(tz("会话号不合法。"));
  const cwd = opts.cwd || CFG.workspace || CFG.home;
  const deadline = Date.now() + Math.max(5000, Math.min(32000, Number(opts.timeoutMs) || 28000));
  const rem = (cap) => Math.max(1500, Math.min(cap, deadline - Date.now()));

  // 热池直连快路径：必须排他占槽（busy=true）且避开活跃 idleBurst / idleRun，防止并发对话借走或驱逐
  const pooled = ACP_POOL.get(sessionId);
  if (pooled && !pooled.busy && !pooled.idleBurstActive && !pooled.idleRun
      && !pooled.evicted && !pooled.forceCloseOnRelease && !isAcpClientDead(pooled.client)) {
    pooled.busy = true;
    try {
      const res = await pooled.client.request("session/fork", { sessionId, cwd, mcpServers: [] }, rem(20000));
      const newId = String(res?.sessionId || "").trim();
      if (newId) return { sessionId: newId, acpForked: true, engineForked: true, truncatedOnEngine: false };
    } catch (err) {
      // 仅当常驻子进程中途退出时降级走冷启动；正常协议错误直接透传，不重复冷启浪费时间
      if (!isAcpClientDead(pooled.client)) throw err;
      log(`[fork] 常驻 ACP 客户端已断开，改走冷启动分叉 (${sessionId.slice(0, 8)}): ${err?.message || err}`);
    } finally {
      pooled.busy = false;
      pooled.lastUsed = Date.now();
    }
  }

  // 冷启动路径：先过二进制封签与会话钉选厂商解析，再按 acp-handshake.mjs 同口径认证并调用 session/fork
  const blocked = await claudeBlocked();
  if (blocked) throw new Error(blocked);
  const [bin] = agyCmd();
  if (!bin) throw new Error(tz("Antigravity CLI 路径不可用"));

  const P = (opts.providerId && providerById(opts.providerId)) || sessProvider(sessionId) || PROVIDER;
  const rawKey = keyOf(P);
  let openAiIngress = null;
  if (P?.protocol === "openai") {
    openAiIngress = await ensureOpenAiIngress(P, opts.effort || "", { model: opts.model || "" });
    if (!openAiIngress) throw new Error(tz("OpenAI 兼容接口还没准备好"));
  }
  const authType = acpAuthType(P);
  const apiKey = openAiIngress ? openAiIngress.key : (isGeminiApiKey(P, rawKey) ? rawKey : "");

  let client = null;
  try {
    return await withAgySettingsLock(async () => {
      const syncRes = syncAgySettings(P, rawKey);
      if (syncRes && typeof syncRes === "object" && (syncRes.error || syncRes.ok === false)) {
        const err = new Error(String(syncRes.error || syncRes.message || "syncAgySettings failed"));
        err.code = "ACP_SETTINGS_SYNC_FAILED";
        throw err;
      }
      const env = agyEnv({ provider: P, model: opts.model || "", effort: opts.effort || "", sync: false });
      client = createAcpClient({
        bin,
        args: ["acp"],
        cwd,
        env,
        onRequest: async () => ({ outcome: { outcome: "cancelled" } }),
      });
      const initRes = await client.request("initialize", {
        protocolVersion: ACP_PROTOCOL_VERSION,
        clientCapabilities: { fs: { readTextFile: false, writeTextFile: false }, terminal: false },
        clientInfo: { name: "hachineo", version: process.env.CCAPP_APP_VERSION || "0.1.0" },
      }, rem(12000));
      const authMethods = Array.isArray(initRes?.authMethods) ? initRes.authMethods : [];
      const isVendorApiKey = typeof authType === "string" && authType !== "gemini-api-key" && /-api-key$/.test(authType);
      if (authType && !isVendorApiKey && authMethods.length && !authMethods.some((m) => m.id === authType)) {
        const declared = authMethods.map((m) => m.id).filter(Boolean).join(", ") || "(无)";
        throw new Error(`[agy-acp] agent 未声明认证方式 ${authType}（已声明：${declared}）`);
      }
      if (authType && !isVendorApiKey && authMethods.some((m) => m.id === authType)) {
        const authParams = { methodId: authType };
        if (authType === "gemini-api-key" && apiKey) {
          authParams._meta = { "api-key": apiKey };
        }
        try {
          await client.request("authenticate", authParams, rem(10000));
        } catch (e) {
          if (!/already (authenticated|authorized|logged in|signed in)|authentication (not required|not needed)|not required|not needed/i.test(String(e?.message || ""))) {
            throw e;
          }
        }
      }
      const res = await client.request("session/fork", { sessionId, cwd, mcpServers: [] }, rem(15000));
      const newId = String(res?.sessionId || "").trim();
      if (!newId) throw new Error(tz("agent 未返回新会话号"));
      return { sessionId: newId, acpForked: true, engineForked: true, truncatedOnEngine: false };
    });
  } finally {
    if (client) {
      try { client.close(); } catch { /* 关闭临时 ACP 客户端失败可忽略 */ }
      if (client.child) {
        try { killTree(client.child); } catch { /* 清理临时子进程失败可忽略 */ }
      }
    }
  }
}

export const AGY_ENGINE_PORTS = Object.freeze({
  name: "agy",
  turn: Object.freeze({
    runTurn: runAcpTurn,
    abortIdleBurst: abortAcpIdleBurst,
    poolSessionForPid: acpPoolSessionForPid,
    stopBgTask: stopAcpBgTask,
    activeOriginRuns: acpActiveOriginRuns,
    releaseIdleGate: releaseAcpIdleGate,
    isToolAllowed: isAcpToolAllowed,
    isToolDisallowed: isAcpToolDisallowed,
    handleSlashCommand: async () => ({ handled: false }),
  }),
  pool: Object.freeze({
    closeSession: closeAcpSession,
    hasIdleBurst: hasAcpIdleBurst,
    getIdleRuns: getAcpIdleRuns,
    getPoolBg: getAcpPoolBg,
    onIdleSettled: onAcpIdleSettled,
    setPoolPermMode: setAcpPoolPermMode,
    getLiveAgentIds: getLiveAcpAgentIds,
    getLiveAgentRecords: getLiveAcpAgentRecords,
    getPool: () => ACP_POOL,
    evictSessionForLogout: evictAcpSessionForLogout,
    forkSession: forkAgySession,
    getEngineEpoch: () => 1,
    listPlugins: agyListPlugins,
    pluginOp: agyPluginOp,
    resetPluginStateFlight: resetAgyPluginStateFlight,
    listMcp: agyListMcp,
    getMcp: agyGetMcp,
    addMcp: agyAddMcp,
    editMcp: agyEditMcp,
    removeMcp: agyRemoveMcp,
    disableMcp: agyDisableMcp,
    enableMcp: agyEnableMcp,
    forgetMcp: agyForgetMcp,
    reloadMcpServers: async () => ({ ok: true, reloaded: 0 }),
    currentExtRevision: () => "",
    skillOverrides: agySkillOverrides,
    setSkillMode: agySetSkillMode,
    toggleComponentSkill: agyToggleComponentSkill,
    listExtraDiscoveredSkills: () => [],
    listToggleableSkillDirs: agyListToggleableSkillDirs,
  }),
  auth: Object.freeze({
    hasSessionFiles: hasAgySessionFiles,
    listCredentialFiles: listAgyCredentialFiles,
    listModels: async () => null,
    clearModelCache: () => {},
    syncApiCredentials: () => true,
    listApiCredentials: () => [],
    formatLoginCommand: formatAgyLoginCommand,
    termKeyMaterial: agyTermKeyMaterial,
    onProviderSwitched: async () => {},
  }),
  usage: Object.freeze({
    flushUsageState: flushAgyUsageState,
    hasBrainTranscript,
    recordRpcFallbackUsage,
    registerBrainParent,
    resolveUsageModel,
    scanBrain: scanAgyBrain,
    scanBrainConv: scanAgyBrainConv,
    scheduleBrainFollowup: scheduleAgyBrainFollowup,
    advanceBrainToEof: advanceAgyBrainToEof,
    getClaudeTurns: getAgyClaudeTurns,
    importBrainHistory,
    isCapacityBlocked,
    prepareBrainImport,
    recordClaudeTurns: recordAgyClaudeTurns,
    recoverPendingBrainJournal,
    bindQuotaRefreshPort,
    isQuotaRefreshPortBound,
    startUsageSync: startAgyUsage,
  }),
  proxy: Object.freeze({
    ensureIngress: ensureOpenAiIngress,
    ingressFor: openAiIngressFor,
    closeIngress: closeOpenAiIngress,
    updateConcurrency: updateOpenAiConcurrency,
    updateModels: updateOpenAiModels,
    chatUrl,
    modelsUrlOf,
    normalizeBase,
    normalizeMaxConcurrency,
    parseMaxConcurrency,
    redactKey,
    prepareTermSpawnEnv: async ({ env }) => env,
    defaultMaxConcurrency: DEFAULT_OPENAI_MAX_CONCURRENCY,
    minMaxConcurrency: MIN_OPENAI_MAX_CONCURRENCY,
    maxMaxConcurrency: MAX_OPENAI_MAX_CONCURRENCY,
    modelRe: OPENAI_MODEL_RE,
  }),
  title: Object.freeze({
    createClient: createAcpClient,
    withSettingsLock: withAgySettingsLock,
    protocolVersion: ACP_PROTOCOL_VERSION,
  }),
  housekeep: Object.freeze({
    cleanupLegacyGuards: cleanupLegacyTeamworkGuards,
    getInstalledCliInfo: agyGetInstalledCliInfo,
    installCliUpdate: agyInstallCliUpdate,
    recheckCliIntegrity: agyRecheckCliIntegrity,
    fetchCliVersions: fetchAgyCliVersions,
    isCliReady: agyIsCliReady,
    syncSettings: ({ provider, key, lang } = {}) => {
      const p = provider ?? PROVIDER;
      const r = syncAgySettings(p, key ?? keyOf(p));
      syncAgyToolSummary(lang ?? LAST_LANG);
      return r;
    },
    reconcileCli: agyReconcileCli,
    engineJunkRoots: agyEngineJunkRoots,
    engineJunkUnits: agyEngineJunkUnits,
    engineExtraSessionSizes: agyEngineExtraSessionSizes,
    engineProgramEntries: agyEngineProgramEntries,
    engineExtraSessionCleanupPaths: () => [],
    archiveBeforePurge: async () => ({ ok: true, skipped: true }),
  }),
});

export function bindAgyEnginePorts() {
  if (!isEnginePortsBound()) {
    bindEnginePorts(AGY_ENGINE_PORTS);
  }
}
