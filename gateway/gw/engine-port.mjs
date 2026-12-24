// ─────────────────────────────────────────────────────────────────────
//  engine-port.mjs —— 网关引擎抽象端口注册表（L0 零出边，fail-closed）
//
//  收口非引擎业务模块与 server.mjs 对具体引擎实现（agy/acp/openaicompat/codex）
//  的全部调用。由组装端 server.mjs 在挂路由前同步调用 bindEnginePorts() 注入，
//  并经 isEnginePortsBound() 做 fail-closed 启动断言。
//
//  7 组端口：
//    1. turn      轮次执行、空闲冲刷中止、后台任务停止、工具权限判定与斜杠命令
//    2. pool      常驻池会话生命周期、活跃子代理、空闲运行态、登出驱逐与插件/MCP/技能管理
//    3. auth      引擎会话/凭据探测与同步、模型列表缓存、登录命令、终端密钥与厂商切换通知
//    4. usage     用量账本与后台同步、Brain 导入、额度刷新端口装配
//    5. proxy     本地兼容转发层入口管理、地址/并发校验、脱敏与终端启动环境准备
//    6. title     自动标题独立客户端与配置锁
//    7. housekeep 遗留守卫清理、CLI 安装更新与完整性对账、引擎垃圾/会话清理与归档
// ─────────────────────────────────────────────────────────────────────

export const DEFAULT_PROXY_MAX_CONCURRENCY = 6;
export const MIN_PROXY_MAX_CONCURRENCY = 1;
export const MAX_PROXY_MAX_CONCURRENCY = 16;
export const PROXY_MODEL_RE = /^(?!.*:\/\/)[A-Za-z0-9_][A-Za-z0-9_.:/@+-]{0,199}$/;

const PORT_SPEC = {
  turn: [
    "runTurn",
    "abortIdleBurst",
    "poolSessionForPid",
    "stopBgTask",
    "activeOriginRuns",
    "releaseIdleGate",
    "isToolAllowed",
    "isToolDisallowed",
    "handleSlashCommand",
  ],
  pool: [
    "closeSession",
    "hasIdleBurst",
    "getIdleRuns",
    "getPoolBg",
    "onIdleSettled",
    "setPoolPermMode",
    "getLiveAgentIds",
    "getLiveAgentRecords",
    "getPool",
    "evictSessionForLogout",
    "listPlugins",
    "pluginOp",
    "listMcp",
    "getMcp",
    "addMcp",
    "editMcp",
    "removeMcp",
    "disableMcp",
    "enableMcp",
    "forgetMcp",
    "reloadMcpServers",
    "currentExtRevision",
    "skillOverrides",
    "setSkillMode",
    "toggleComponentSkill",
    "listExtraDiscoveredSkills",
    "listToggleableSkillDirs",
  ],
  auth: [
    "hasSessionFiles",
    "listCredentialFiles",
    "syncApiCredentials",
    "listApiCredentials",
    "listModels",
    "clearModelCache",
    "formatLoginCommand",
    "termKeyMaterial",
    "onProviderSwitched",
  ],
  usage: [
    "flushUsageState",
    "hasBrainTranscript",
    "recordRpcFallbackUsage",
    "registerBrainParent",
    "resolveUsageModel",
    "scanBrain",
    "scanBrainConv",
    "scheduleBrainFollowup",
    "advanceBrainToEof",
    "getClaudeTurns",
    "importBrainHistory",
    "prepareBrainImport",
    "recordClaudeTurns",
    "recoverPendingBrainJournal",
    "bindQuotaRefreshPort",
    "isQuotaRefreshPortBound",
    "startUsageSync",
  ],
  proxy: [
    "ensureIngress",
    "ingressFor",
    "closeIngress",
    "updateConcurrency",
    "updateModels",
    "chatUrl",
    "modelsUrlOf",
    "normalizeBase",
    "normalizeMaxConcurrency",
    "parseMaxConcurrency",
    "redactKey",
    "prepareTermSpawnEnv",
  ],
  title: [
    "createClient",
    "withSettingsLock",
  ],
  housekeep: [
    "cleanupLegacyGuards",
    "getInstalledCliInfo",
    "installCliUpdate",
    "recheckCliIntegrity",
    "fetchCliVersions",
    "isCliReady",
    "syncSettings",
    "reconcileCli",
    "engineJunkRoots",
    "engineJunkUnits",
    "engineExtraSessionSizes",
    "engineProgramEntries",
    "engineExtraSessionCleanupPaths",
    "archiveBeforePurge",
  ],
};

let boundPorts = null;
const IDLE_SETTLED_LISTENERS = new Set();
let replayedForBind = null;

function enginePortError(msg, code, status) {
  return Object.assign(new Error(msg), { code, status });
}

function validatePorts(ports) {
  if (!ports || typeof ports !== "object") {
    throw new TypeError("engine ports must be an object or null");
  }
  if (typeof ports.name !== "string" || !ports.name.trim()) {
    throw new TypeError("engine ports must specify non-empty name");
  }
  for (const [group, fns] of Object.entries(PORT_SPEC)) {
    const g = ports[group];
    if (!g || typeof g !== "object") {
      throw new TypeError(`engine ports missing group: ${group}`);
    }
    for (const fnName of fns) {
      if (typeof g[fnName] !== "function") {
        throw new TypeError(`engine ports.${group}.${fnName} must be a function`);
      }
    }
  }
  const { proxy, title } = ports;
  if (!Number.isInteger(proxy.defaultMaxConcurrency) || !Number.isInteger(proxy.minMaxConcurrency) || !Number.isInteger(proxy.maxMaxConcurrency)) {
    throw new TypeError("engine ports.proxy concurrency bounds must be integers");
  }
  if (!(proxy.modelRe instanceof RegExp)) {
    throw new TypeError("engine ports.proxy.modelRe must be a RegExp");
  }
  if (title.protocolVersion == null) {
    throw new TypeError("engine ports.title.protocolVersion is required");
  }
}

/** 同步绑定全部 7 组引擎端口；传 null 解绑（仅用于隔离测试）。重复绑定拒绝（500）。 */
export function bindEnginePorts(ports) {
  if (ports === null) {
    boundPorts = null;
    replayedForBind = null;
    return;
  }
  validatePorts(ports);
  if (boundPorts !== null) {
    throw enginePortError("engine ports already bound", "ENGINE_PORTS_ALREADY_BOUND", 500);
  }
  boundPorts = ports;
  replayedForBind = new WeakSet();
  for (const fn of IDLE_SETTLED_LISTENERS) {
    replayedForBind.add(fn);
    boundPorts.pool.onIdleSettled(fn);
  }
}

export function isEnginePortsBound() {
  return boundPorts !== null;
}

export function getEngineName() {
  return boundPorts ? boundPorts.name : null;
}

export function requireEnginePorts() {
  if (!boundPorts) {
    throw enginePortError("engine ports not bound", "ENGINE_PORTS_UNBOUND", 503);
  }
  return boundPorts;
}

export const turnPort = () => requireEnginePorts().turn;
export const poolPort = () => requireEnginePorts().pool;
export const authPort = () => requireEnginePorts().auth;
export const usagePort = () => requireEnginePorts().usage;
export const proxyPort = () => requireEnginePorts().proxy;
export const titlePort = () => requireEnginePorts().title;
export const housekeepPort = () => requireEnginePorts().housekeep;

/** 启动期 fail-closed 端口完整性断言：核验引擎已绑定、引擎名有效及全部 7 组端口就绪 */
export function assertRuntimePortsBound() {
  if (!isEnginePortsBound()) {
    throw enginePortError("engine ports not bound", "ENGINE_PORTS_UNBOUND", 503);
  }
  const name = getEngineName();
  if (typeof name !== "string" || !name.trim()) {
    throw enginePortError("engine name not bound", "ENGINE_PORTS_UNBOUND", 503);
  }
  for (const getter of [turnPort, poolPort, authPort, usagePort, proxyPort, titlePort, housekeepPort]) {
    const group = getter();
    if (!group || typeof group !== "object") {
      throw enginePortError("engine port group missing", "ENGINE_PORTS_UNBOUND", 503);
    }
  }
  validatePorts(boundPorts);
  return true;
}

/**
 * 订阅池空闲冲刷完成信号：支持模块顶层求值期登记（如 queue.mjs），
 * 在 bindEnginePorts() 同步装配时自动重放给底层引擎且去重。
 */
export function onEngineIdleSettled(fn) {
  if (typeof fn !== "function") {
    throw new TypeError("idle settled listener must be a function");
  }
  IDLE_SETTLED_LISTENERS.add(fn);
  if (boundPorts && replayedForBind && !replayedForBind.has(fn)) {
    replayedForBind.add(fn);
    boundPorts.pool.onIdleSettled(fn);
  }
}

/** 供 login.mjs 保持既有命名导出契约的薄委托（运行期仍严格 fail-closed 经 authPort()）。 */
export const hasEngineSessionFiles = (...args) => authPort().hasSessionFiles(...args);
export const listEngineCredentialFiles = (...args) => authPort().listCredentialFiles(...args);
/** 可选官方模型拉取与缓存失效端口（Codex 走 app-server model/list；未实现返回 null） */
export const listEngineModels = (...args) => (
  typeof boundPorts?.auth?.listModels === "function" ? boundPorts.auth.listModels(...args) : Promise.resolve(null)
);
export const clearEngineModelCache = () => {
  if (typeof boundPorts?.auth?.clearModelCache === "function") boundPorts.auth.clearModelCache();
};

/**
 * 纯无状态并发上限解析/规范化：已装配引擎时委托 proxyPort()，
 * 在模块顶层求值期（如 providers.mjs 启动 loadProviders）尚未装配前走等价纯数值校验。
 */
export function parseProxyMaxConcurrency(raw) {
  if (boundPorts) return boundPorts.proxy.parseMaxConcurrency(raw);
  let n;
  if (typeof raw === "number") {
    n = raw;
  } else if (typeof raw === "string") {
    const t = raw.trim();
    if (!/^\d+$/.test(t)) return null;
    n = Number(t);
  } else {
    return null;
  }
  if (!Number.isInteger(n) || n < MIN_PROXY_MAX_CONCURRENCY || n > MAX_PROXY_MAX_CONCURRENCY) {
    return null;
  }
  return n;
}

export function normalizeProxyMaxConcurrency(raw) {
  if (boundPorts) return boundPorts.proxy.normalizeMaxConcurrency(raw);
  return parseProxyMaxConcurrency(raw) ?? DEFAULT_PROXY_MAX_CONCURRENCY;
}
