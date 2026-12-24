// ── 运行意图同步预测与条目规范化（无 queue/sessions/projects/sessmodel 依赖的纯/只读模块） ──
// 供 queue.mjs、run.mjs、sched.mjs 与 sessmodel.mjs 共用，保证入队预检、插话复用判等、
// 定时任务许可核对与实际开跑使用同一套解析规则：
//   显式任务 (item.provider) → 新会话首条 pin → 会话钉选 → 项目默认 → 全局生效
import fs from "node:fs";
import crypto from "node:crypto";
import { CFG, tz } from "./config.mjs";
import { SETTINGS } from "./settings-store.mjs";
import { PROVIDER, isLegacyRetiredProvider, keyOf, providerById, resolveOpenAiModel } from "./providers.mjs";
import { cachedModels, effortLevelsOf, normEffort } from "./models.mjs";
import { SAFE_EFFORT_RE, normalizeEffortToken } from "./model-capabilities.mjs";
import { currentModelInfo } from "./claude.mjs";
import { authPort, getEngineName, isEnginePortsBound } from "./engine-port.mjs";
import { defaultProviderId, engineProfile } from "./engine-catalog.mjs";
import { sessLostProvider, sessModel, sessProvider } from "./session-pins.mjs";

const defaultIsDir = (d) => {
  try { return fs.statSync(d).isDirectory(); } catch { return false; }
};
const defaultExists = (d) => {
  try { return fs.existsSync(d); } catch { return false; }
};

/** 这一轮在哪个目录跑：显式指定 → 接着的会话当初的 cwd（--resume 只在同一 cwd 下找得到）→ 项目目录 → 工作区。
 *  指定目录不在（被删、改名、存储卡拔出）时返回 `{ lost }`，绝不悄悄落回工作区。 */
export function resolveRunCwd(item, sessionId, {
  findSessionCwd = null,
  projectPathById = null,
  isDir = defaultIsDir,
  exists = defaultExists,
  workspace = CFG.workspace,
  home = CFG.home,
} = {}) {
  if (item?.cwd) return isDir(item.cwd) ? item.cwd : { lost: item.cwd };
  if (sessionId && typeof findSessionCwd === "function") {
    const c = findSessionCwd(String(sessionId));
    if (c) return isDir(c) ? c : { lost: c };
  }
  if (item?.projectId && typeof projectPathById === "function") {
    const p = projectPathById(item.projectId);
    if (p) return isDir(p) ? p : { lost: p };
  }
  return exists(workspace) ? workspace : home;
}

/** 同步解析本轮厂商（不依赖 queue）：调用方传入已算好的 sid0 与项目默认快照 pdef0。
 *  顺序：显式任务 → 首 pin → 会话钉选（仅 model != null）→ 项目默认 → 全局生效。
 *  历史已下线预设/自定义厂商（deepseek / local / anthropic / custom-* 等）折回 antigravity。 */
export function pickProviderIntent(item, {
  sid0 = null,
  pdef0 = {},
  sessRec = undefined,
  sessProv = undefined,
  resolveProvider = providerById,
  isRetired = isLegacyRetiredProvider,
  globalProvider = PROVIDER,
} = {}) {
  const rec0 = sessRec !== undefined ? sessRec : sessModel(sid0);
  const resolveItemProv = (id) => (isRetired(id) ? resolveProvider(defaultProviderId(getEngineName())) : (id && resolveProvider(id)));
  const resolvedSessProv = () => {
    if (sessProv !== undefined) return sessProv;
    if (sessRec === undefined) return sessProvider(sid0);
    return (rec0 && rec0.model != null && resolveProvider(rec0.provider)) || globalProvider;
  };
  const fallbackProv = () => (sessProv !== undefined ? sessProv : (sessRec === undefined ? sessProvider(sid0) : globalProvider));
  const P = resolveItemProv(item?.provider)
    || resolveItemProv(item?.pin && item.pin.provider)
    || (rec0 && rec0.model != null ? resolvedSessProv() : null)
    || resolveItemProv(pdef0 && pdef0.provider)
    || fallbackProv();
  return { sid0, pdef0: pdef0 || {}, P };
}

/** 这条消息按当前设置新起一轮会用哪家、哪个模型、哪个思考强度（queue 复用核对与 startRun 共用）。
 *  顺序：本次请求指定（定时任务）→ 新会话首条 pin → 会话单独选过 → 项目默认 → 全局默认 → 厂商默认。 */
export function resolveExecIntent(item, ctx = {}, opts = {}) {
  const {
    settings = SETTINGS,
    globalProvider = PROVIDER,
    cfgModel = CFG.model,
    resolveProvider = providerById,
    isRetired = isLegacyRetiredProvider,
    resolveOpenAi = resolveOpenAiModel,
    modelInfo = currentModelInfo,
    effortLevels = effortLevelsOf,
    normalizeEffort = normEffort,
    sessRec = undefined,
    sessProv = undefined,
  } = opts;
  const base = ctx && ctx.P
    ? ctx
    : pickProviderIntent(item, {
      ...(ctx || {}),
      ...(sessRec !== undefined ? { sessRec } : {}),
      ...(sessProv !== undefined ? { sessProv } : {}),
      resolveProvider,
      isRetired,
      globalProvider,
    });
  const { sid0 = null, pdef0 = {}, P } = base;
  const own0 = sessRec !== undefined
    ? sessRec
    : (ctx && ctx.sessRec !== undefined ? ctx.sessRec : sessModel(sid0));
  const pin = (item && item.pin) || {};
  const itemProvRetired = !!(item?.provider && isRetired(item.provider));
  const pinProvRetired = !!(pin.provider && isRetired(pin.provider));
  const own = own0 && (own0.model == null || own0.provider === P.id) ? own0 : null;
  const itemM = itemProvRetired ? "" : item?.model;
  const ownM = pin.model != null ? (pinProvRetired ? "" : pin.model) : own && own.model != null ? own.model : null;
  const ownE = pin.effort != null ? (pinProvRetired ? "" : pin.effort) : own && own.effort != null ? own.effort : null;
  let effort = item?.effort || (ownE != null ? ownE : (pdef0 && pdef0.effort) || settings.effort) || "";
  const fallM = (P.id === ((pdef0 && pdef0.provider) || globalProvider.id) ? (pdef0 && pdef0.model) : "")
    || (P.id === globalProvider.id ? settings.model : "");
  let model = (itemM || (ownM != null ? ownM : fallM) || P.defaultModel || (P.explicit ? "" : cfgModel) || "").trim();
  if (P.protocol === "openai") model = resolveOpenAi(P, model);
  if (P.nativeModels && model) {
    const knownInCat = cachedModels(P).some((m) => m?.id === model);
    if (!knownInCat && !/^(gemini-|claude-|gpt-|o[134](?:-|$)|codex-|opus|sonnet|haiku|fable|auto|default|best)/i.test(model)) model = "";
  }
  model = model.replace(/[\x00-\x1f\x7f]/g, "").slice(0, 200);
  effort = normalizeEffortToken(effort);
  if (effort && !SAFE_EFFORT_RE.test(effort)) effort = "";
  if (effort) {
    const mi = modelInfo(model, P);
    const supported = effortLevels(mi, P);
    if (!supported.includes(effort)) {
      effort = effort === "persistent" ? "" : (normalizeEffort(mi, effort, P) || "");
    }
  }
  return { sid0, pdef0, P, model, effort };
}

/** 这一轮本该用的那家已经不在了：返回说明（不在就不跑），否则 ""。
 *  区分合法退役预设（自动折回 antigravity，不报错）与未知/已删接口 ID（拦截）。 */
export function detectLostProvider(item, sid0, pdef0, {
  sessLost = undefined,
  sessRec = undefined,
  resolveProvider = providerById,
  isRetired = isLegacyRetiredProvider,
} = {}) {
  const gone = (id) => typeof id === "string" && id && !isRetired(id) && !resolveProvider(id);
  if (item?.provider) return gone(item.provider) ? tz("指定的接口「{id}」不存在，这一轮没有发出去。", { id: item.provider }) : "";
  if (item?.pin && item.pin.provider) return gone(item.pin.provider) ? tz("指定的接口「{id}」不存在，这一轮没有发出去。", { id: item.pin.provider }) : "";
  const s = sessLost !== undefined ? sessLost : sessLostProvider(sid0);
  if (s) return tz("这个会话原来用的接口「{id}」已经删掉了，这一轮没有发出去。在模型面板里换一家再发。", { id: s });
  const sm = sessRec !== undefined ? sessRec : sessModel(sid0);
  if (sm && sm.model != null) return "";
  if (pdef0 && gone(pdef0.provider)) return tz("项目默认的接口「{id}」已经删掉了，这一轮没有发出去。到项目设置里重新选个接口。", { id: pdef0.provider });
  return "";
}

/** 聊天消息长度上限（UTF-16 码元）与会话/跟随标识合法性校验（供 /api/chat 与编辑队列共用）。 */
export const MSG_MAX = 2000000;
export const SID_OK = /^[A-Za-z0-9_-]{1,80}$/;

/** /api/chat 幂等键校验与请求内容摘要（FIND-048/036）。 */
export const chatIdemKey = (v) => (typeof v === "string" && /^[A-Za-z0-9_-]{8,64}$/.test(v) ? v : null);
export const chatIdemHash = (b) => {
  const payload = typeof b === "string" ? b : JSON.stringify([
    String(b.message ?? ""),
    b.sessionId ? String(b.sessionId) : "",
    b.follow ? String(b.follow) : "",
    b.projectId ? String(b.projectId) : "",
    b.mode ? String(b.mode) : "",
  ]);
  return crypto.createHash("sha256").update(payload).digest("hex").slice(0, 32);
};

/** 构造 /api/chat 预检用的轻量探针条目（与 enqueue 保持同一 pin/session 规则）。 */
export function buildChatProbe(b) {
  return {
    sessionId: b.sessionId ? String(b.sessionId) : null,
    follow: b.follow || null,
    projectId: b.projectId ? String(b.projectId) : null,
    pin: !b.sessionId && b.pin && typeof b.pin.provider === "string" ? { provider: b.pin.provider } : null,
  };
}

/** 校验 /api/chat 厂商可用性、密钥、队列容量与字段边界；通过返回 null，拦截返回 `{ status, body }`。 */
export function validateChatRequest(b, { probe, pk, queueLength, keyOfProvider = keyOf } = {}) {
  const q0 = probe || buildChatProbe(b);
  const bp = pk.P;
  const lost = detectLostProvider(q0, pk.sid0, pk.pdef0);
  if (lost) return { status: 409, body: { error: "provider_gone", message: lost } };
  const prof = engineProfile(getEngineName());
  const hasCodexCred = prof.isCodex && isEnginePortsBound() && Boolean(authPort().hasApiCredentials?.({ providerId: bp.id }));
  if (!keyOfProvider(bp) && !hasCodexCred && !bp.login && !prof.slashNoKeyRe.test(String(b.message).trim())) {
    return {
      status: 503,
      body: {
        error: "no_api_key",
        message: tz("「{name}」还没填 Key。到 设置 → 接口 里填好保存，或换一个接口。", { name: bp.label || bp.id }),
      },
    };
  }
  if (queueLength >= 50) return { status: 429, body: { error: "queue_full", message: tz("排队的消息太多了。") } };
  if (String(b.message).length > MSG_MAX) {
    return { status: 413, body: { error: "too_long", message: tz("这条消息太长了（超过 200 万字），改成文件发吧。") } };
  }
  for (const k of ["sessionId", "follow"]) {
    if (b[k] != null && b[k] !== "" && !SID_OK.test(String(b[k]))) {
      return { status: 400, body: { error: "bad " + k } };
    }
  }
  return null;
}

/** 比对已有轮次起跑时的执行配置与新消息当前预测是否完全一致（#120-2）。 */
export function sameExecIntent(runExec, intent) {
  if (!runExec || !intent || !intent.P) return false;
  return intent.P.id === runExec.provider && intent.model === runExec.model && intent.effort === runExec.effort;
}

/** 规范化入队条目（前端 /api/chat 不允许设 internal 专属字段）。 */
export function buildQueuedItem(body, { id, at = Date.now(), capStrList } = {}) {
  return {
    id,
    message: String(body.message || ""),
    sessionId: body.sessionId ? String(body.sessionId) : null,
    follow: body.follow ? String(body.follow) : null,
    cid: body.cid ? String(body.cid).slice(0, 64) : null,
    model: typeof body.model === "string" ? body.model.slice(0, 200) : null,
    pin: !body.sessionId && body.pin && typeof body.pin === "object"
      ? Object.fromEntries(["model", "effort", "provider"].filter((k) => typeof body.pin[k] === "string").map((k) => [k, body.pin[k].slice(0, 200)]))
      : null,
    permissionMode: typeof body.permissionMode === "string" ? body.permissionMode.slice(0, 40) : null,
    addDirs: capStrList ? capStrList(body.addDirs, 64, 4096, 16384) : [],
    projectId: body.projectId ? String(body.projectId).slice(0, 100) : null,
    at,
    ...(body.internal ? {
      cwd: body.cwd || null,
      effort: body.effort || null,
      provider: body.provider || null,
      sched: body.sched || null,
      unattended: !!body.unattended,
      allowedTools: body.allowedTools || null,
      disallowedTools: body.disallowedTools || null,
      timeoutMs: body.timeoutMs || 0,
      limitCost: +body.limitCost || 0,
      preCompactCtx: Number(body.preCompactCtx) || 0,
      peer: body.peer && typeof body.peer === "object" ? Object.freeze({ ...body.peer }) : null,
    } : {}),
    ...(body.auto ? { auto: body.auto } : {}),
  };
}

/** 构造开跑初始运行记录（同步占槽前由 startRun 构造，不含副作用）。 */
export function buildRunRecord(item, { sessionId = null, providerId, startedAt = Date.now() } = {}) {
  return {
    id: item.id,
    text: item.message,
    sessionId,
    follow: item.follow,
    cid: item.cid,
    auto: item.auto || null,
    preCompactCtx: Number(item.preCompactCtx) || 0,
    startedAt,
    lastEvAt: startedAt,
    child: null,
    aborted: false,
    ended: false,
    preSpawn: true,
    provider: providerId,
    log: [],
    pend: null,
    pendTimer: null,
    lastDeltaFlushAt: 0,
    sched: item.sched || null,
    unattended: !!item.unattended,
    peer: item.peer || null,
    peerDenied: [],
    peerDeniedSeen: new Set(),
    peerDeniedTotal: 0,
    peerDeniedTruncated: false,
    req: Object.fromEntries(Object.entries({
      projectId: item.projectId,
      pin: item.pin,
      model: item.model,
      permissionMode: item.permissionMode,
      addDirs: item.addDirs && item.addDirs.length ? item.addDirs : null,
    }).filter(([, v]) => v != null)),
  };
}
