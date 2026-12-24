// ── 每个会话自己的模型与思考强度解算与 HTTP 路由（存储、迁移与防抖归 session-pins.mjs 单写）──
// 全局设置（SETTINGS.model / effort，设置页里改）是默认值；会话里在输入栏面板单独选过，才记一条它自己的，
// 没选过的会话一直跟着全局默认走（全局改了它也跟着变）。各会话按各自的模型并行跑（run.mjs 每轮按自己的模型起 claude）。
// 还没会话号的新会话：前端把选的值随第一条消息带来（/api/chat 的 pin），拿到会话号时记上。
// 接口（provider）也按会话：单独选过模型（含 "" = 接口默认）的会话钉在记下的那家，全局切了接口它也照旧用那家；
// 只选过思考强度的（model 为 null）模型和接口都跟着全局默认。记下的那家被删了，这条就当没有。
import { tz } from "./config.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { PROVIDER, isSelectableProvider, providerById, resolveOpenAiModel } from "./providers.mjs";
import { SETTINGS } from "./settings-store.mjs";
import { cachedModels, effectiveAutoCompact, effectiveCompactLines, effortLevelsOf, fetchModels, normEffort, providerList, withWindows } from "./models.mjs";
import { projectById, projectDefaults, projectOfDir } from "./projects.mjs";
import { findSessionFile, peekSession } from "./sessions.mjs";
import { resolveRunCwd } from "./run-intent.mjs";
import { publish } from "./bus.mjs";
import {
  clearSessModel,
  commitSessionPinTx,
  flushSessModel,
  forgetSessModel,
  migrateHiddenSessionPins,
  patchSessionPin,
  peekSessionPin,
  sessLostProvider,
  sessModel,
  sessProvider,
} from "./session-pins.mjs";

export {
  clearSessModel,
  flushSessModel,
  forgetSessModel,
  migrateHiddenSessionPins,
  peekSessionPin,
  sessLostProvider,
  sessModel,
  sessProvider,
};

function isOpenAiProv(p) {
  return !!(p && p.protocol === "openai");
}

/** 记下（只改给了的字段）。model 为 "" 表示「接口默认」，也是一种选择。
 *  没指明接口时沿用这个会话现在真跑的那家（钉过的那家 → 项目默认 → 全局生效的），再交给 session-pins.mjs 单写落盘。 */
export function setSessModel(sid, patch, projectId) {
  if (!sid) return;
  patchSessionPin(sid, patch, effectiveModel(sid, projectId).provider);
}
/** 同步解析本轮工作目录（缺失目录返回 { lost }，不触碰 queue）。 */
export function cwdForItem(item, sessionId) {
  return resolveRunCwd(item, sessionId, {
    findSessionCwd: (sid) => {
      const f = findSessionFile(String(sid));
      return f ? peekSession(f.file).cwd : null;
    },
    projectPathById: (id) => projectById(id)?.path || null,
  });
}

/** 同步解析本轮项目默认配置（供 queue / run / sched 共用，不新增跨层边）。 */
export function projectDefaultsForItem(item, sid0) {
  if (item?.projectId) return projectDefaults(projectById(item.projectId));
  const cwd = cwdForItem(item, sid0);
  return projectDefaults(projectOfDir(typeof cwd === "string" ? cwd : null));
}

/** 这个会话所在的项目（按会话当初的目录找）；新会话由前端给项目号 */
function projectFor(sid, projectId) {
  if (projectId) return projectById(projectId);
  if (!sid) return null;
  try { const f = findSessionFile(String(sid)); const c = f && peekSession(f.file).cwd; return c ? projectOfDir(c) : null; } catch { return null; }
}
/** 界面上显示的「这个会话现在用什么」，和 run.mjs 开跑时的取值顺序一致：
 *  会话钉的 → 项目默认（项目指定了接口就用那家，模型名是给那家的）→ 全局默认。
 *  over：新会话还没会话号，前端暂存的选择 { provider, model, effort }。
 *  effortRun：真跑时的思考强度 —— 跟来的档位那家模型不支持时，换成它支持的（标签上显示这个） */
export function effectiveModel(sid, projectId, over) {
  let r = sessModel(sid), pending = false;
  if (over && (over.provider || over.model != null || over.effort != null)) {
    pending = true;
    const p = over.provider && providerById(over.provider);
    // 没给厂商：和 run.mjs 的 pickProvider 一样往下落（项目默认 → 全局），不能先按全局那家解释（审查 B18）
    r = { model: over.model != null ? over.model : p ? "" : null, effort: over.effort != null ? over.effort : null, provider: p ? p.id : null };
  }
  const pin = r && r.model != null;
  const pdef = projectDefaults(projectFor(sid, projectId));
  // 存下的记录没写厂商按全局（同 sessProvider）；新会话暂存的没写厂商才往下落
  const pp = (pin && (r.provider || !pending) && providerById(r.provider)) || (pdef.provider && providerById(pdef.provider)) || PROVIDER;
  let model = pin ? r.model
    : (pp.id === (pdef.provider || PROVIDER.id) ? pdef.model : "") || (pp.id === PROVIDER.id ? SETTINGS.model || "" : "");
  // OpenAI 兼容接口：已配置模型按选定值生效，空值或未配置/异家模型回落到 pp.defaultModel
  if (isOpenAiProv(pp)) model = resolveOpenAiModel(pp, model);
  const effort = (r && r.effort != null ? r.effort : pdef.effort || SETTINGS.effort) || "";
  let effortRun = effort;
  if (effort) {
    // 只认同名（和 /api/models、currentModelInfo 一致，#82）：清单里没有这个型号就不拿第一项的档位表去校验
    const want = model || pp.defaultModel, list = cachedModels(pp), mi = (want ? list.find((m) => m.id === want) : list[0]) || {};
    if (!effortLevelsOf(mi, pp).includes(effort)) effortRun = normEffort(mi, effort, pp) || "";
  }
  const inhPp = (pdef.provider && providerById(pdef.provider)) || PROVIDER;
  let inhModel = (inhPp.id === (pdef.provider || PROVIDER.id) ? pdef.model : "") || (inhPp.id === PROVIDER.id ? SETTINGS.model || "" : "");
  if (isOpenAiProv(inhPp)) inhModel = resolveOpenAiModel(inhPp, inhModel);
  const inhEffort = (pdef.effort || SETTINGS.effort) || "";
  let inhEffortRun = inhEffort;
  if (inhEffort) {
    const want = inhModel || inhPp.defaultModel, list = cachedModels(inhPp), mi = (want ? list.find((m) => m.id === want) : list[0]) || {};
    if (!effortLevelsOf(mi, inhPp).includes(inhEffort)) inhEffortRun = normEffort(mi, inhEffort, inhPp) || "";
  }
  return { model, effort, effortRun, provider: pp.id, ownProvider: pp.id !== PROVIDER.id, own: !!r,
    defaultModel: pp.defaultModel || null,
    inherited: { provider: inhPp.id, model: inhModel, defaultModel: inhPp.defaultModel || null, effort: inhEffort, effortRun: inhEffortRun },
    rec: r ? { model: r.model, effort: r.effort, provider: r.provider } : null };   // 原样的记录：null 的字段是「跟随默认」
}

// ── 路由：/api/session-model ──
//   GET  ?id=会话号 / ?project=&provider=&model=&effort=（新会话） → { model, effort, effortRun, provider, own, rec }
//   POST { id, model?, effort?, provider? } → 记到这个会话上（不动全局默认）；只给 provider = 换家、用它的默认模型
//   POST { id, reset: true }             → 清掉，回到跟随全局默认
export async function routeSessModel(req, res, u, p) {
  if (p !== "/api/session-model") return NEXT;
  if (req.method === "GET") {
    const q = (k) => (u.searchParams.has(k) ? u.searchParams.get(k) : null);
    return sendJson(res, 200, effectiveModel(q("id") || "", q("project"), { provider: q("provider"), model: q("model"), effort: q("effort") }));
  }
  if (req.method === "POST") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const patch = {};
    if (typeof b.model === "string") patch.model = b.model.trim().slice(0, 200);
    if (typeof b.effort === "string") patch.effort = b.effort.trim().slice(0, 20);
    if (!b.id) return sendJson(res, 400, { error: "id" });
    if (typeof b.provider === "string" && b.provider) {
      if (!isSelectableProvider(b.provider)) return sendJson(res, 400, { error: "provider" });
      patch.provider = b.provider;
    }
    const ok = commitSessionPinTx(() => {
      if (b.reset) clearSessModel(String(b.id));
      else setSessModel(String(b.id), patch);
    });
    if (!ok) return sendJson(res, 500, { ok: false, error: "write_failed", message: tz("没保存上：存储满了或没有权限") });
    const eff = effectiveModel(String(b.id));
    publish({ type: "session_model", sessionId: String(b.id), model: eff.model, effort: eff.effort, provider: eff.provider });
    return sendJson(res, 200, { ok: true, ...eff });
  }
  return NEXT;
}

// ── 路由：/api/models（与会话模型解算并置，避免 models.mjs 反向依赖 sessmodel.mjs）──
export async function routeModels(req, res, u, p) {
  // ── 按会话 / 浏览厂商返回现役模型清单（正式版 4 预设 + 开发版 openai 调试桥）──
  if (req.method === "GET" && p === "/api/models") {
    // ?sid=：按这个会话记下的接口 / 模型 / 档位回（0.3.16 起每个会话各用各的）；不给就是全局默认
    // ?model= / ?effort= / ?provider=：还没会话号的新会话在面板里先选了（前端暂存，随第一条消息带走），按选的回
    // ?browse=接口：面板里点开别的接口看它的模型（只换清单，current 仍是这个会话的）
    const sid = u.searchParams.get("sid") || "", q = (k) => (u.searchParams.has(k) ? u.searchParams.get(k) : null);
    const now = effectiveModel(sid, q("project"), { provider: q("provider"), model: q("model"), effort: q("effort") });
    const pp = providerById(now.provider) || PROVIDER;
    const bp = (u.searchParams.get("browse") && providerById(u.searchParams.get("browse"))) || pp;
    const ms = withWindows(await fetchModels(u.searchParams.get("refresh") === "1", bp, { guess: true }), bp);
    const own = withWindows(bp === pp ? ms : cachedModels(pp), pp);
    // 只认同名：指定了（或那家有默认型号）却不在清单里，能力和窗口就是不知道，别借第一项的（#82，和 currentModelInfo 一致）
    const want = now.model || pp.defaultModel;
    const cur = (want ? own.find((m) => m.id === want) : own[0]) || {};
    const lines = effectiveCompactLines(Number(cur.context_window) || 0, pp);
    return sendJson(res, 200, {
      models: ms,
      current: now.model || null,
      // 给前端判"这家用不用得着挑模型"：官方账户不挑就是用它的默认
      provider: pp.id,                       // 这个会话用的那家
      listProvider: bp.id,                   // models 是哪家的
      globalProvider: PROVIDER.id,
      providers: providerList(),
      nativeModels: !!bp.nativeModels,
      defaultModel: bp.defaultModel || (bp.nativeModels && ms.find((m) => m.isDefault)?.id) || null,
      effort: now.effortRun || null,          // 真跑时的档位（跟来的档位那家不支持时已换过）
      effortLevels: effortLevelsOf(cur, pp),
      // 原生厂商（Google OAuth / Gemini 官方）及 OpenAI 兼容桥 / Codex 中转站的默认档位不由网关硬编码
      effortDefault: (cur.effort && cur.effort.default_level) || (pp.nativeModels || pp.protocol === "openai" || pp.protocol === "codex-relay" ? null : "high"),
      // 真实窗口 —— 前端用量条和门限都按它算，不写死
      contextWindow: Number(cur.context_window) || 0,
      maxOutputTokens: Number(cur.max_output_tokens) || 0,
      autoCompactWindow: effectiveAutoCompact(),
      // 真正生效的压缩线：设得比模型窗口还大时，claude 按窗口来（不知道窗口的第三方型号按 200k 算），
      // 界面别把 528k 当成压缩线报（#67）。设置页的输入框仍显示 autoCompactWindow。
      // MIG-3：ACP 模式下按 ACP 默认线（原生厂商也给八成线），与触发侧一致；acpMode 供前端滑块区分口径。
      compactLine: lines.compactLine,
      // 没设、由网关给了默认线（第三方型号）：设置页的滑块按它画，别再说「交给 claude」
      compactDefault: lines.compactDefault,
      acpMode: lines.acpMode,
    });
  }
  return NEXT;
}
