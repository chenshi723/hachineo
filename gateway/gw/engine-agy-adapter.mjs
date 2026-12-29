// ─────────────────────────────────────────────────────────────────────
//  engine-agy-adapter.mjs —— Antigravity (agy / ACP) 引擎端口适配器（L2）
//
//  将现有 acp* / agy-* / openaicompat* / teamwork-guard 实现装配为
//  engine-port.mjs 声明的 7 组标准端口，使非引擎业务层与 server.mjs
//  零直接依赖任何 agy/acp 内部文件。
// ─────────────────────────────────────────────────────────────────────
import { LAST_LANG } from "./config.mjs";
import { PROVIDER, keyOf } from "./providers.mjs";
import { syncAgySettings, syncAgyToolSummary } from "./claude.mjs";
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
  agyListExtraDiscoveredSkills,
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
import { ACP_POOL, evictAcpPoolForExtChange, evictAcpSessionForLogout } from "./acp-pool.mjs";
import { readAcpAgentSteps } from "./acp-agent-steps.mjs";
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
    readAgentSteps: readAcpAgentSteps,
    getPool: () => ACP_POOL,
    evictSessionForLogout: evictAcpSessionForLogout,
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
    reloadMcpServers: async () => {
      const r = evictAcpPoolForExtChange({ reason: "ext_changed" });
      return { ok: true, reloaded: r.closed, deferred: r.deferred };
    },
    currentExtRevision: () => "",
    skillOverrides: agySkillOverrides,
    setSkillMode: agySetSkillMode,
    toggleComponentSkill: agyToggleComponentSkill,
    listExtraDiscoveredSkills: agyListExtraDiscoveredSkills,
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
