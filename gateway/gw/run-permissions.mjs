// ── 运行期权限卡与 ACP 权限交互单写模块（无 queue/sessions/projects/sessmodel 依赖） ──
// 独占起进程前确认卡（askCard / askProjectTrust）与 ACP 工具权限请求处理（createAcpPermissionHandler），
// 保证每张卡片与每条权限请求至多结算一次、超时/取消/迟到应答互斥不重发。
import crypto from "node:crypto";
import { log, permModeAction } from "./config.mjs";
import { BOOT } from "./bus.mjs";
import { safeMode } from "./claude.mjs";
import { turnPort } from "./engine-port.mjs";
import { evaluatePeerToolCall, recordPeerDenied } from "./peer-bridge-policy.mjs";

// 权限确认等多久没人答就按拒绝收掉（0.6.9 审计 P1-4）。测试可用 CCAPP_PERM_WAIT_MS 改短
export const PERM_WAIT_MS = Number(process.env.CCAPP_PERM_WAIT_MS) > 0 ? Number(process.env.CCAPP_PERM_WAIT_MS) : 30 * 60e3;

// 必须由人回答的工具：全部放行也照问（问题、计划审批）
// 敏感操作「这一轮已允许」的范围：所有 device:* 操作与 hasAlways===false 均禁止写入本轮缓存（逐次确认）；
// 密钥、会自动执行的文件，批准一次只放行同一个工具对同一个目标，不能一把解锁同类所有文件（0.6.9 审计 199 11-07）
export const guardKey = (p) => `${p.tool}\0${p.guard.cat}\0${p.guard.what}`;
const canCacheGuard = (guard, isHumanCheckpoint, hasAlways) => Boolean(guard && !isHumanCheckpoint && hasAlways !== false && !/^device:/.test(String(guard.cat || "")));
const permRank = (m) => ({ bypassPermissions: 4, auto: 3, acceptEdits: 2, default: 1, dontAsk: 0, plan: 0 }[m] ?? 1);
export const isPermDowngrade = (prev, next) => permRank(next) < permRank(prev) || (next !== prev && permRank(next) === 0);
export function revokeRunApprovals(r) {
  r.guardOk?.clear();
  r._policyEpoch = (r._policyEpoch || 0) + 1;
  try { r.cancelPerms?.(); } catch { /* 降权或安全模式撤权时单卡取消失败由策略代号兜底 */ }
}
export const HUMAN_TOOLS = new Set([
  "AskUserQuestion", "ask_question", "ExitPlanMode", "exit_plan_mode",
  "item/tool/requestUserInput", "mcpServer/elicitation/request", "item/permissions/requestApproval",
]);

// 待批的写文件请求给界面看的样子：要写的内容几 MB 时，每次 state / hello 和事件回放里都是整份（实测 2 MB 输入 → 4 MB 事件，
// 几次广播就挤掉 32 MB 的回放环，0.6.9 审计 195-B.4）。只截文件内容这几个字段（卡片本来也只显示前几十行），
// 命令、路径不截：批的是什么必须看全。批准时网关照旧用 claude 发来的原样（run.perms 里存的是全的）
const PERM_FIELD_MAX = 64 << 10;
const CUT_FIELDS = ["content", "old_string", "new_string", "new_source", "Content", "CodeContent", "Target", "Replacement", "TargetContent", "ReplacementContent"];
const cutStr = (s) => (typeof s === "string" && s.length > PERM_FIELD_MAX ? s.slice(0, PERM_FIELD_MAX) : s);

export function permView(p) {
  const i = p && p.input;
  const hasOversizedArr = (Array.isArray(i?.edits) && i.edits.length > 50)
    || (Array.isArray(i?.Edits) && i.Edits.length > 50)
    || (Array.isArray(i?.ReplacementChunks) && i.ReplacementChunks.length > 50);
  if (!i || typeof i !== "object" || (!hasOversizedArr && JSON.stringify(i).length <= PERM_FIELD_MAX)) return p;
  const out = { ...i }, cut = {};
  for (const k of CUT_FIELDS) if (typeof out[k] === "string" && out[k].length > PERM_FIELD_MAX) { cut[k] = { chars: out[k].length, lines: out[k].split("\n").length }; out[k] = cutStr(out[k]); }
  if (Array.isArray(out.edits)) out.edits = out.edits.slice(0, 50).map((e) => (e && typeof e === "object" ? { ...e, old_string: cutStr(e.old_string), new_string: cutStr(e.new_string) } : e));
  if (Array.isArray(out.Edits)) out.Edits = out.Edits.slice(0, 50).map((e) => {
    if (!e || typeof e !== "object") return e;
    const x = { ...e };
    for (const k of ["Target", "Replacement", "TargetContent", "ReplacementContent", "old_string", "new_string"]) if (x[k] !== undefined) x[k] = cutStr(x[k]);
    return x;
  });
  if (Array.isArray(out.ReplacementChunks)) out.ReplacementChunks = out.ReplacementChunks.slice(0, 50).map((e) => (e && typeof e === "object" ? { ...e, TargetContent: cutStr(e.TargetContent), ReplacementContent: cutStr(e.ReplacementContent) } : e));
  return { ...p, input: out, ...(Object.keys(cut).length ? { inputCut: cut } : {}) };
}

/** 起进程前的确认卡超时（#171）：没人答时这一轮占着 RUNS 挡住重启网关；单测可用 askCard(..., { timeoutMs }) 覆盖 */
export const CARD = { timeout: 10 * 60e3 };

/** 起进程前要用户点头的卡片（项目配置、用户级配置）：允许 → true；拒绝 → false；停止或超时 → null（记 why: card） */
export function askCard(run, emit, { key, tool, input, guard, what, yes, no, timeoutMs = CARD.timeout }, port) {
  if (!run || run.aborted || run.ended) return Promise.resolve(null);
  return new Promise((resolve) => {
    const waitMs = Number(timeoutMs) > 0 ? Number(timeoutMs) : CARD.timeout;
    const id = `ccapp-${key}-` + run.id;
    const p = { id, tool, input, suggestions: [], at: Date.now(), runId: run.id, sessionId: run.sessionId || null, guard };
    let settled = false;
    const done = (v) => {
      if (settled || !run.perms?.delete(id)) return;
      settled = true;
      clearTimeout(timer);
      run.readyAbort = null;
      run.answerPerm = null;
      port.publishState();
      resolve(v);
    };
    const timer = setTimeout(() => {
      if (settled || !run.perms?.has(id)) return;
      log(`${port.runTag(run)} ⏹ ${what}：${Math.round(waitMs / 60e3)} 分钟没人确认，这一轮停下`);
      port.holdLane(run);
      run.aborted = true;
      const cur = port.getInterrupted();
      port.setInterrupted([
        ...cur.filter((e) => e.id !== run.id),
        {
          id: run.id,
          sessionId: run.sessionId || null,
          text: String(run.text || "").slice(0, 64 << 10),
          ...(String(run.text || "").length > 64 << 10 ? { textCut: true } : {}),
          ...(run.req && Object.keys(run.req).length ? { req: run.req } : {}),
          startedAt: run.startedAt,
          at: Date.now(),
          why: "card",
        },
      ]);   // 同运行标记（195-AA.5）
      emit({ type: "perm_resolved", id, behavior: "cancel" });
      done(null);
    }, waitMs);
    timer.unref?.();
    run.perms = new Map([[id, p]]);
    run.readyAbort = new AbortController();
    run.readyAbort.signal.addEventListener("abort", () => {
      if (settled || !run.perms?.has(id)) return;
      emit({ type: "perm_resolved", id, behavior: "cancel" });
      done(null);
    });
    run.answerPerm = (pid, a) => {
      if (settled || pid !== id || !run.perms?.has(id)) return false;
      const allow = a.behavior === "allow";
      log(`${allow ? yes : no} ${what}${a.interrupt ? "（并停止）" : ""}`);
      emit({ type: "perm_resolved", id, behavior: allow ? "allow" : "deny", interrupt: !!a.interrupt });
      if (a.interrupt) {
        port.holdLane(run);
        run.aborted = true;
      }
      done(allow);
      return true;
    };
    log(`⏸ 等确认 ${what}`);
    emit({ type: "perm_request", ...p });
    port.publishState();
  });
}

export function askProjectTrust(run, cwd, proj, emit, port) {
  return askCard(run, emit, {
    key: "proj",
    tool: "ProjectConfig",
    input: { dir: cwd, risks: proj.risks, ...(proj.uncertain ? { uncertain: true } : {}) },
    guard: { cat: "project", what: cwd },
    what: `项目配置 ${proj.risks.length} 项`,
    yes: "✓ 允许",
    no: "✗ 不加载",
  }, port);
}

/** 构造 ACP 回合的工具权限审批回调：每条权限请求独占单次结算闩、超时与取消器。 */
export function createAcpPermissionHandler({ run, emit, allowed, disallowed, port, waitMs = PERM_WAIT_MS }) {
  return async ({ tool, rawName, rawTitle, kind, toolCallId, input, hasAlways, guard, serverEpoch, isHumanCheckpoint = false, reason = "", supportsAnswers = false, validateAnswers = null, requestId = null }) => {
    if (run?.peer) {
      const isHumanPeer = HUMAN_TOOLS.has(tool) || Boolean(isHumanCheckpoint);
      if (guard || isHumanPeer) {
        recordPeerDenied(run, { callId: toolCallId, tool: isHumanPeer ? "unknown" : "shell", reason: "guard_rejected" });
        return { behavior: "deny" };
      }
      const verdict = evaluatePeerToolCall(run.peer.policy, {
        kind, toolName: tool || rawName || "", input, projectRoot: run.peer.policy?.projectRoot || "",
      });
      if (!verdict.allow) {
        recordPeerDenied(run, { callId: toolCallId, tool: verdict.toolCategory, reason: verdict.reason });
        return { behavior: "deny" };
      }
      return { behavior: "allow" };
    }
    if (turnPort().isToolDisallowed(tool, kind, disallowed) || (rawName && turnPort().isToolDisallowed(rawName, kind, disallowed))) {
      (run.denied ||= []).push(tool);
      return { behavior: "deny" };
    }
    if (run.aborted || run.ended) {
      return { behavior: "deny", interrupt: true };
    }
    const isHuman = HUMAN_TOOLS.has(tool) || Boolean(isHumanCheckpoint);
    if (run.unattended || run.auto) {
      if (!guard && !isHuman) {
        if (run.auto === "bg" && !safeMode() && !allowed.length && !disallowed.length && run.permMode === "bypassPermissions") return { behavior: "allow" };
        if (run.unattended && allowed.length && (turnPort().isToolAllowed(tool, kind, allowed) || (rawName && turnPort().isToolAllowed(rawName, kind, allowed)))) {
          return { behavior: "allow" };
        }
      }
      if (run.unattended) (run.denied ||= []).push(tool);
      return { behavior: "deny" };
    }
    if (canCacheGuard(guard, isHumanCheckpoint, hasAlways) && run.guardOk?.has(guardKey({ tool, guard }))) {
      log(`✓ 敏感操作本轮已允许过，放行 ACP ${tool} ${guard.cat || ""}`);
      return { behavior: "allow" };
    }
    return new Promise((resolve) => {
      const id = "acp-perm-" + crypto.randomBytes(6).toString("hex");
      const reqKey = requestId != null && String(requestId).trim() ? String(requestId).trim() : "";
      const allowAlways = Boolean(hasAlways) && !isHumanCheckpoint;
      const suggestions = allowAlways ? [{ type: "addRules", rules: [{ toolName: tool }] }] : [];
      const permCwd = String(input?.cwd || input?.dir || input?.workingDirectory || "").trim();
      const permReason = String(reason || input?.reason || input?.description || "").trim();
      const normPermTool = (s) => String(s || "").trim().toLowerCase().replace(/^run\s+/i, "").replace(/\(.*\)$/, "").trim();
      const isQuestionTool = [tool, rawName, rawTitle].some((n) => {
        const k = normPermTool(n);
        return k === "askuserquestion" || k === "ask_question";
      });
      const p = {
        id,
        tool,
        toolUseId: toolCallId || undefined,
        input: input || {},
        ...(guard ? { guard } : {}),
        ...(serverEpoch != null ? { serverEpoch } : {}),
        ...(serverEpoch != null && BOOT ? { bootId: BOOT } : {}),
        hasAlways: allowAlways,
        ...(isHumanCheckpoint ? { isHumanCheckpoint: true } : {}),
        ...(permCwd ? { cwd: permCwd } : {}),
        ...(permReason ? { reason: permReason } : {}),
        ...(isQuestionTool && !supportsAnswers ? { answersUnsupported: true } : {}),
        suggestions,
        at: Date.now(),
        runId: run.id,
        sessionId: run.sessionId || null,
      };
      if (typeof validateAnswers === "function") {
        Object.defineProperty(p, "validateAnswers", { value: validateAnswers, enumerable: false, configurable: true });
      }
      run.perms = run.perms || new Map();
      const resolvedIds = (run._codexResolvedReqIds ||= new Set());
      if (reqKey && resolvedIds.has(reqKey)) {
        log(`${port.runTag(run)} ⏹ 审批在注册前已被服务端收口：${tool}`);
        emit({ type: "perm_resolved", id, behavior: "cancel", remote: true });
        return resolve({ behavior: "deny", cancelled: true });
      }
      let settled = false;
      const done = (v) => {
        if (settled || !run.perms?.delete(id)) return;
        settled = true;
        clearTimeout(timer);
        run._acpPermCancelers?.delete(cancelPerm);
        if (reqKey && run._codexReqCancelers?.get(reqKey) === cancelRemote) run._codexReqCancelers.delete(reqKey);
        if (!run.perms.size) run.answerPerm = null;
        port.publishState();
        resolve(v);
      };
      const timer = setTimeout(() => {
        if (settled || !run.perms?.has(id)) return;
        log(`${port.runTag(run)} ⏹ ACP 权限确认超时：${tool}`);
        emit({ type: "perm_resolved", id, behavior: "deny", expired: true });
        done({ behavior: "deny" });
      }, waitMs);
      timer.unref?.();
      const cancelPerm = (opts = {}) => {
        if (settled || !run.perms?.has(id)) return;
        const doInterrupt = opts?.interrupt !== false;
        log(`${port.runTag(run)} ⏹ ACP 权限确认已${doInterrupt ? "中断" : "取消"}：${tool}`);
        emit({ type: "perm_resolved", id, behavior: doInterrupt ? "deny" : "cancel", ...(doInterrupt ? { interrupt: true } : {}) });
        done({ behavior: "deny", ...(doInterrupt ? { interrupt: true } : { cancelled: true }) });
      };
      const cancelRemote = () => {
        if (settled || !run.perms?.has(id)) return;
        log(`${port.runTag(run)} ⏹ 服务端已收口待决审批：${tool}`);
        emit({ type: "perm_resolved", id, behavior: "cancel", remote: true });
        done({ behavior: "deny", cancelled: true });
      };
      run.perms.set(id, p);
      (run._acpPermCancelers ||= new Set()).add(cancelPerm);
      if (reqKey) {
        (run._codexReqCancelers ||= new Map()).set(reqKey, cancelRemote);
        run.resolveCodexRequestId = (rid) => {
          const rk = String(rid);
          resolvedIds.add(rk);
          if (resolvedIds.size > 512) resolvedIds.delete(resolvedIds.values().next().value);
          const fn = run._codexReqCancelers?.get(rk);
          if (!fn) return false;
          fn();
          return true;
        };
      }
      run.cancelPerms = (opts = {}) => {
        const nextOpts = { interrupt: opts?.interrupt !== false };
        for (const fn of [...(run._acpPermCancelers || [])]) {
          try { fn(nextOpts); } catch { /* 单个权限取消器异常不影响其余待决卡收口 */ }
        }
      };
      const prevAnswer = run.answerPerm;
      run.answerPerm = (pid, a) => {
        if (pid !== id || !run.perms?.has(id)) return prevAnswer ? prevAnswer(pid, a) : false;
        if (settled) return false;
        const allow = a.behavior === "allow";
        const hasAnswers = !!(a?.answers && typeof a.answers === "object" && !Array.isArray(a.answers) && Object.keys(a.answers).length > 0);
        if (p.answersUnsupported && allow && hasAnswers) return false;
        if (allow && typeof p.validateAnswers === "function" && p.validateAnswers({ answers: a?.answers, content: a?.content })) return false;
        const effectiveAlways = (p.isHumanCheckpoint || p.hasAlways === false) ? false : !!a.always;
        log(`${allow ? "✓ 允许" : "✗ 拒绝"} ACP 工具 ${tool}${effectiveAlways ? "（始终）" : ""}${a.interrupt ? "（并停止）" : ""}`);
        run._acpPermCancelers?.delete(cancelPerm);
        emit({ type: "perm_resolved", id, behavior: allow ? "allow" : "deny", always: effectiveAlways, interrupt: !!a.interrupt });
        if (allow && canCacheGuard(p.guard, p.isHumanCheckpoint, p.hasAlways)) (run.guardOk ||= new Set()).add(guardKey(p));
        if (a.interrupt) {
          port.holdLane(run);
          run.aborted = true;
        }
        const act = permModeAction(allow ? "allow" : "deny", a.mode, run.permMode);
        if (act === "global") port.setPermMode(a.mode);
        else if (act === "run") run.setMode?.(a.mode);
        done({
          behavior: allow ? "allow" : "deny",
          always: effectiveAlways,
          interrupt: !!a.interrupt,
          answers: a.answers,
          ...(a.action !== undefined ? { action: a.action } : {}),
          ...(a.content !== undefined ? { content: a.content } : {}),
          ...(a.permissions !== undefined ? { permissions: a.permissions } : {}),
          ...(a.scope !== undefined ? { scope: a.scope } : {}),
        });
        if (a.interrupt) port.abortRun(run, { hold: true, userStopped: true });
        return true;
      };
      log(`⏸ 等确认 ACP 工具 ${tool}`);
      emit({ type: "perm_request", ...port.permView(p) });
      port.publishState();
    });
  };
}
