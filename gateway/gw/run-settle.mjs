// ── ACP 回合终态计量与收尾调度（无 queue/sessions/projects/sessmodel/run 依赖） ──
// 独占单轮计量闩（run._usageSettled 先置后 await，brain 与 RPC 回落互斥）、
// 封签、标记清理、窗口学习与自动压缩/空闲压缩决策；
// 终态提交（RUNS 释放、run_end、状态广播、pump 唤醒）统一委托队列的 port.endRun，绝不自行删 RUNS。
import { log } from "./config.mjs";
import { SETTINGS } from "./settings-store.mjs";
import { flushBill, getBillLastBrainBatchId, noteTokenDelta, setBillLastBrainBatchId } from "./providers.mjs";
import { splitUsageTokens } from "./usage-jsonl.mjs";
import { compactLineOf, defaultAcpCompactLine, effectiveAutoCompact, learnWindow } from "./models.mjs";
import { currentModelInfo, safeModePerm } from "./claude.mjs";
import { getEngineName, poolPort, turnPort, usagePort } from "./engine-port.mjs";
import { engineProfile, isCodexCustomId } from "./engine-catalog.mjs";
import { refreshAgyQuotaSoon } from "./login.mjs";
import { clearIncomplete } from "./incomplete.mjs";
import { RUN_MARK_TEXT_KEEP } from "./queue-plan.mjs";
import { flushUsage, usageAdd, usageIsPrompt } from "./usage.mjs";
import { settlePathNote } from "./pathnote.mjs";
import { sealSessionAsync } from "./integrity.mjs";
import { summarizePeerDenied } from "./peer-bridge-policy.mjs";

const permRank = (m) => ({ bypassPermissions: 4, auto: 3, acceptEdits: 2, default: 1, dontAsk: 0, plan: 0 }[m] ?? 1);
function clampAutoCompactPerm(runMode, settingsMode, fallbackMode, itemPermMode) {
  const ceilingMode = itemPermMode || settingsMode || "";
  const curCeiling = ceilingMode ? safeModePerm(ceilingMode) : "";
  const candidate = safeModePerm(runMode || curCeiling || fallbackMode || "default");
  if (!curCeiling) return candidate;
  return permRank(candidate) > permRank(curCeiling) ? curCeiling : candidate;
}

// ACP 网关级自动压缩防抖记录：sessionId -> { at, post }，避免连续死循环压缩
const ACP_AUTOCOMPACT = new Map();

export function noteAcpAutoCompact(sid, rec) {
  if (!sid) return;
  ACP_AUTOCOMPACT.delete(sid);
  ACP_AUTOCOMPACT.set(sid, rec);
  if (ACP_AUTOCOMPACT.size > 500) ACP_AUTOCOMPACT.delete(ACP_AUTOCOMPACT.keys().next().value);
}

export function forgetAutoCompactState(sid) {
  if (!sid) return;
  ACP_AUTOCOMPACT.delete(sid);
}

/** ACP 回合走到结果时清「未完成」标记（B7）：用户主动停止（aborted）的不清，留着给「继续」卡。 */
export function clearAcpTurnMarkers(run, acpRes, { clearInterrupted } = {}) {
  const sid = run?.sessionId || acpRes?.sessionId;
  if (!sid || run?.aborted) return;
  clearIncomplete(sid);
  if (acpRes?.ok && run?.intrPending) {
    run.intrPending = false;
    clearInterrupted?.(sid);
  }
}

/** ACP 轮后自动压缩线（C9-2）：与 models.mjs 的 compactLineOf / effectiveCompactLines 同口径，
 * 用户显式设的线超过已知模型窗口时按窗口截断，未知窗口保留用户值，未设则按窗口八成默认线。 */
export function acpAutoCompactLine(ctxWin, p) {
  return compactLineOf(effectiveAutoCompact(), ctxWin, p, true) ?? defaultAcpCompactLine(ctxWin, p);
}

/** /autocompact 设线后“立即触发”适用的厂商：纯 agy 模式下全部适用 */
export function autocompactImmediateApplies(P) {
  return !!P;
}

/** C5-2：把 ACP 轮的 usage_update.size（即 acpRes.usage.context_window）喂给 learnWindow。
 * 纯 agy 模式下这是唯一的窗口学习来源——不喂，解析时记 0 的窗口永远纠正不了，
 * 上下文条与自动压缩线就一直按未知窗口算。 */
export function feedAcpWindow({ model: modelId, contextWindow, provider }) {
  const win = Number(contextWindow) || 0;
  const id = String(modelId || "").trim();
  if (!win || !id) return false;
  // MIG-2：返回 learnWindow 是否真的写入——守卫拒掉时不得谎报 true。
  return learnWindow({ modelUsage: { [id]: { contextWindow: win, maxOutputTokens: 0 } } }, provider);
}

/** 构造独占单轮计量闩的计量器：先置 run._usageSettled 再 await，brain 与 RPC 互斥，finally 重入不重复计费。 */
export function createTurnUsageSettler({ run, P, model, message, deps = {} }) {
  const pool = deps.acpPool || poolPort().getPool();
  const resolveModelFn = deps.resolveUsageModel || usagePort().resolveUsageModel;
  const registerParentFn = deps.registerBrainParent || usagePort().registerBrainParent;
  const hasBrainFn = deps.hasBrainTranscript || usagePort().hasBrainTranscript;
  const usageIsPromptFn = deps.usageIsPrompt || usageIsPrompt;
  const usageAddFn = deps.usageAdd || usageAdd;
  const scanBrainFn = deps.scanAgyBrain || usagePort().scanBrain;
  const scheduleFollowupFn = deps.scheduleAgyBrainFollowup || usagePort().scheduleBrainFollowup;
  const recordRpcFn = deps.recordRpcFallbackUsage || usagePort().recordRpcFallbackUsage;
  const flushUsageFn = deps.flushUsage || flushUsage;
  const flushBillFn = deps.flushBill || flushBill;
  const noteTokenDeltaFn = deps.noteTokenDelta || noteTokenDelta;
  const getBillBatchFn = deps.getBillLastBrainBatchId || getBillLastBrainBatchId;
  const setBillBatchFn = deps.setBillLastBatchId || setBillLastBrainBatchId;
  const flushAgyFn = deps.flushAgyUsageState || usagePort().flushUsageState;
  const refreshQuotaFn = deps.refreshAgyQuotaSoon || refreshAgyQuotaSoon;

  return async function settleTurnUsage(resObj) {
    if (run._usageSettled) return false;
    run._usageSettled = true;
    const sid = run.sessionId || resObj?.sessionId || null;
    const isExplicitModelProvider = P.protocol === "openai"
      || P.protocol === "codex-relay"
      || P.id === "codex-openai"
      || isCodexCustomId(P.id)
      || P.id === "codex-relay";
    const openAiModel = isExplicitModelProvider ? String(model || P.defaultModel || "").trim() : "";
    const prof = engineProfile(getEngineName());
    const normModel = resolveModelFn(resObj?.model || model || prof.defaultFallbackModel, P.id, openAiModel);

    const linkedSubagents = [];
    const seenSub = new Set();
    const sidLower = sid ? String(sid).toLowerCase() : "";
    const addSub = (cid) => {
      if (!cid || typeof cid !== "string") return;
      const s = cid.trim();
      const sl = s.toLowerCase();
      if (!s || sl === sidLower || seenSub.has(sl)) return;
      seenSub.add(sl);
      linkedSubagents.push(s);
      if (sid) registerParentFn(s, sid);
    };
    for (const c of resObj?.subagentConvIds || []) addSub(c);
    for (const c of run.acpSubagentConvs || []) addSub(c);
    if (sid) {
      const pooled = pool.get(sid);
      if (pooled) {
        for (const rec of pooled.acpAgents?.values() || []) addSub(rec?.convId);
        for (const c of pooled.reportedAgentConvs || []) addSub(c);
      }
    }

    const focusConvs = [sid, ...linkedSubagents].filter(Boolean);
    const activeProviderMap = {};
    const activeModelMap = openAiModel ? {} : null;
    for (const cid of focusConvs) {
      activeProviderMap[cid] = P.id;
      if (activeModelMap) activeModelMap[cid] = openAiModel;
    }

    const hasBrain = !!(sid && hasBrainFn(sid));
    const sp = splitUsageTokens(resObj?.usage);
    const cTok = sp.cache;
    const iTok = sp.totalIn;
    const oTok = sp.out;
    // 启动前中止、抛异常未返回结果或握手失败且未产生任何 token/工具消耗时，不误记 1 条提问
    if ((!resObj || resObj.promptSent === false) && iTok + oTok + cTok <= 0 && !(resObj?.toolCount > 0)) return false;

    const d = {};
    if (!run.auto && usageIsPromptFn(message)) d.m = 1;
    if (resObj?.ok) d.t = 1;
    if ((resObj?.toolCount || 0) > 0) d.tl = resObj.toolCount;

    if (hasBrain) {
      if (Object.keys(d).length) {
        usageAddFn(d, sid, normModel);
      }
      const billOpts = {
        billAdd: noteTokenDeltaFn,
        billLastBatchId: getBillBatchFn(),
        setBillLastBatchId: setBillBatchFn,
      };
      await scanBrainFn({ focusConvs, activeProviderMap, ...(activeModelMap ? { activeModelMap } : {}), ...billOpts });
      scheduleFollowupFn(focusConvs, { activeProviderMap, ...(activeModelMap ? { activeModelMap } : {}), ...billOpts });
    } else {
      recordRpcFn({
        convId: sid,
        rootSid: sid,
        turnId: (resObj?.turnId && String(resObj.turnId).trim()) || `run:${run.id || Date.now()}`,
        providerId: P.id,
        providerMeta: { protocol: P.protocol, authType: P.authType, baseUrl: P.baseUrl, custom: !!P.custom },
        model: normModel,
        iTok,
        oTok,
        cTok,
        extraUsage: d,
        billAdd: noteTokenDeltaFn,
      });
    }

    flushUsageFn(true);
    flushBillFn(true);
    flushAgyFn(true);

    if (P?.login && prof.hasQuotaRefresh) refreshQuotaFn();
    return true;
  };
}

/** ACP 轮次结束后的完整结算流水线：
 *  回退未送达提醒 → 迟到 init 补记 → 单次计量 → 封签 → 清标记 → 窗口学习 → 自动起标题
 *  → 队列独占 endRun → 放行 idle 门闸 → 自动压缩或空闲压缩挂起。 */
export async function settleAcpTurn({
  run,
  item,
  acpRes,
  P,
  model,
  effort,
  cwd,
  permMode,
  message,
  isSlashCmd,
  hasIntegNote,
  tBoot,
  hadAcpSid,
  sfile,
  settleTurnUsage,
  noteAcpInit,
  emit,
  autoTitle,
  port,
  deps = {},
}) {
  const { runTag } = port;
  const settlePathNoteFn = deps.settlePathNote || settlePathNote;
  const sealSessionFn = deps.sealSessionAsync || sealSessionAsync;
  const modelInfoFn = deps.currentModelInfo || currentModelInfo;
  const feedWindowFn = deps.feedAcpWindow || feedAcpWindow;
  const releaseIdleGateFn = deps.releaseAcpIdleGate || turnPort().releaseIdleGate;
  const compactLineFn = deps.acpAutoCompactLine || acpAutoCompactLine;
  const settings = deps.settings || SETTINGS;

  if (acpRes.timedOut) run.timedOut = true;
  if (!acpRes.ok && (!run.aborted || (!acpRes.toolCount && !acpRes.resultText))) {
    run.giveNotesBack?.();
  } else {
    run.giveNotesBack = null;
  }
  const peerReset = Boolean(run.peer && (run.peerConversationReset || acpRes.peerConversationReset || acpRes.sessionSwitched || (acpRes.switchedFrom && run.peer.expectResume)));
  if (!run.ended && acpRes.sessionId && !peerReset) {
    noteAcpInit(run, acpRes.sessionId, item);
    if (!hadAcpSid && !run.fileSeen && sfile()) {
      run.fileSeen = true;
      emit({ type: "session_created", sessionId: run.sessionId, runId: run.id, cwd: run.cwd });
    }
  }
  await settleTurnUsage(acpRes);
  if (run.ended) return;
  if (!isSlashCmd && !run.peer && acpRes.ok && !run.aborted) {
    settlePathNoteFn(run.sessionId, run.paths);
  }
  if (run.sessionId) {
    try {
      await sealSessionFn(run.sessionId, sfile(), {
        clear: !!hasIntegNote && acpRes.ok && !run.aborted,
        base: run.sealBase?.sid === run.sessionId && run.sealBase.hash ? run.sealBase : null,
      });
    } catch (e) {
      log(`${runTag(run)} [封签] ${e.message}`);
    }
  }
  if (run.ended) return;
  clearAcpTurnMarkers(run, acpRes, { clearInterrupted: port.clearInterrupted });   // ACP 回合走到结果：清「未完成」标记与中断卡（B7）
  const isCompactMsg = /^\/compact(?:\s|$)/i.test(String(message || "").trim());
  // 握手或会话配置阶段在 promptSent 之前失败/中断时，用户消息尚未落盘到 transcript.jsonl：
  // 必须写入 INTERRUPTED（unstarted=true 触发前端「重发」卡）并挂起同车道排队消息，防止弱网/断流吞掉用户输入。
  const preserveUnstarted = Boolean(
    !acpRes.ok
    && acpRes.promptSent === false
    && !run.peer
    && !run.auto
    && !run.unattended
    && !run.retired
    && (!run.aborted || run.timedOut || run.userStopped)
    && !isCompactMsg
    && String(run.text || "").trim()
    && typeof port?.getInterrupted === "function"
    && typeof port?.setInterrupted === "function",
  );
  if (preserveUnstarted) {
    port.holdLane?.(run);
    // 全新对话若仅在 session/new 拿到幽灵 sessionId 就于 promptSent 前失败（未落盘 transcript 也未发 session_created），
    // 前端仍停留在新建会话页（curSid=""），此处必须记 sessionId=null 才能命中重发卡并恢复项目/模型绑定。
    const sid = (hadAcpSid || run.fileSeen || sfile()) ? (run.sessionId || null) : null;
    const rawText = String(run.text || "");
    const curIntr = port.getInterrupted();
    port.setInterrupted([
      ...(Array.isArray(curIntr) ? curIntr : []).filter((e) => e.id !== run.id && !(sid && e.sessionId === sid)),
      {
        id: run.id,
        sessionId: sid,
        text: rawText.slice(0, RUN_MARK_TEXT_KEEP),
        ...(rawText.length > RUN_MARK_TEXT_KEEP ? { textCut: true } : {}),
        ...(run.req && Object.keys(run.req).length ? { req: run.req } : {}),
        startedAt: run.startedAt,
        at: Date.now(),
        unstarted: true,
        why: "unstarted",
      },
    ]);
  }
  const isForeignRelayProto = P.protocol === "openai" || P.protocol === "codex-relay";
  const cfgWin = Number(modelInfoFn(model, P).context_window) || 0;
  const reportedWin = Number(acpRes.usage?.context_window ?? acpRes.usage?.contextWindow) || 0;
  const ctxWin = isForeignRelayProto
    ? cfgWin
    : (reportedWin || cfgWin || 0);
  // C5-2 + RED-NEW-10：把本轮学到的窗口喂给 learnWindow（OpenAI 与 codex-relay 跳过，避免合成/默认窗口污染全局 WINDOWS）
  if (ctxWin > 0 && !isForeignRelayProto) feedWindowFn({ model: acpRes.model || model, contextWindow: ctxWin, provider: P });
  let usageOut = acpRes.usage ? { ...acpRes.usage } : undefined;
  if (usageOut) {
    if (ctxWin > 0) usageOut.context_window = ctxWin;
    else if (isForeignRelayProto) delete usageOut.context_window;
  }
  // C-01 + W3-F4：首轮正常答完后在后台自动起标题（Peer 联动轮次跳过，由 peer-bridge 统一加 [联动] 标题）
  if (!isSlashCmd && !run.auto && !run.peer && acpRes.ok && !run.aborted && run.sessionId) {
    autoTitle(run.sessionId, P, model);
  }
  const peerEnd = run.peer ? {
    ...summarizePeerDenied(run),
    timedOut: Boolean(run.timedOut),
    peerConversationReset: peerReset,
    peerToolViolation: Boolean(run.peerToolViolation),
  } : null;
  const engineInterrupted = Boolean(!run.aborted && !run.timedOut && (acpRes.interrupted || acpRes.stopReason === "cancelled" || acpRes.stopReason === "canceled"));
  const endRes = port.endRun(run, {
    failed: !acpRes.ok && !run.aborted,
    ...(engineInterrupted ? { interrupted: true } : {}),
    resultText: acpRes.resultText || "",
    durationMs: acpRes.durationMs || (Date.now() - tBoot),
    costUsd: 0,
    ...(usageOut ? { usage: usageOut } : {}),
    ...(peerEnd ? { peerSummary: peerEnd } : {}),
  });
  // TLA-P1-2：endRun 完成后放行该会话的空闲唤醒队列，确保 idleBurst 绝不与 settleTurnUsage/sealSessionAsync/endRun 重叠
  if (run.sessionId) releaseIdleGateFn(run.sessionId);
  // ACP 网关级自动压缩与 80% 上下文压缩建议事件（agy 不读取 CLAUDE_CODE_AUTO_COMPACT_WINDOW，由网关按用户设定的压缩线自动发 /compact）
  const usedCtx = Number(usageOut?.context_tokens ?? usageOut?.contextUsed) || 0;
  const codexOwnsAutoCompact = Boolean(P && (P.group === "codex" || P.protocol === "codex-relay"));
  if (acpRes.ok && !run.aborted && !run.unattended && !run.peer && run.sessionId) {
    if (isCompactMsg || run.auto === "autocompact" || run.auto === "idle") {
      noteAcpAutoCompact(run.sessionId, { at: Date.now(), post: usedCtx });
    } else if (acpRes.sawCompacted) {
      noteAcpAutoCompact(run.sessionId, { at: Date.now(), post: usedCtx });
      if (!codexOwnsAutoCompact && usedCtx > 0) port.idleArm(run.sessionId, { mainCtx: usedCtx, cache1h: true });
    } else if (!run.auto || run.auto === "bg") {
      let portCompactCheck = null;
      try { portCompactCheck = usagePort()?.shouldPromptCompact; } catch { /* 端口未绑定时退回本地 80% 判定 */ }
      const compactFn = deps.shouldPromptCompact || portCompactCheck;
      const compactCheck = typeof compactFn === "function"
        ? compactFn({ sessionId: run.sessionId, contextUsed: usedCtx, totalTokens: usedCtx, contextWindow: ctxWin, threshold: 0.8 })
        : { shouldCompact: ctxWin > 0 && usedCtx / ctxWin >= 0.8, ratio: ctxWin > 0 ? usedCtx / ctxWin : 0, threshold: 0.8 };
      if (compactCheck?.volumeWarn && !compactCheck?.volumeTrigger) {
        emit({
          type: "volume_warning",
          sessionId: run.sessionId,
          runId: run.id,
          estimatedBytes: Number(compactCheck.estimatedBytes) || 0,
          limitBytes: Number(compactCheck.limitBytes) || 0,
          ratio: Number(compactCheck.volumeRatio ?? compactCheck.ratio) || 0,
          imageCount: Number(compactCheck.imageCount) || 0,
          imageBytes: Number(compactCheck.imageBytes) || 0,
          message: "当前会话附件图片或请求体积较大，接近单次请求容量上限，建议及时压缩上下文。",
        });
      }
      if (compactCheck?.shouldCompact) {
        emit({
          type: "compact_recommended",
          sessionId: run.sessionId,
          runId: run.id,
          contextUsed: usedCtx,
          contextWindow: ctxWin,
          ratio: compactCheck.ratio,
          threshold: compactCheck.threshold ?? 0.8,
          ...(compactCheck.volumeTrigger ? { reason: "request_volume", estimatedBytes: compactCheck.estimatedBytes, limitBytes: compactCheck.limitBytes } : {}),
        });
      }
      // /plan、/boost、/grill-me 与自定义斜杠指令同样会消耗大量上下文，跑完超线后应照常触发自动压缩
      // Codex 引擎（无论是否手设压缩线）由自身原生管理 token 自动压缩，不与网关 80% token 线双触发（N10）；
      // 但请求体积触发（多图片 40% token 即逼近 HTTP 体上限）独立评估，因为引擎 token 线感知不到内联图片字节体积
      const acLine = codexOwnsAutoCompact ? null : compactLineFn(ctxWin, P);   // C9-2：未设线时按 ACP 默认线（窗口八成），不是没有线
      const volumeTrigger = Boolean(compactCheck?.volumeTrigger);
      const tokenTrigger = Boolean(acLine && usedCtx >= acLine);
      const autoCompactOff = /^(1|true)$/i.test(process.env.DISABLE_COMPACT || "") || /^(1|true)$/i.test(process.env.DISABLE_AUTO_COMPACT || "");
      const prevAc = ACP_AUTOCOMPACT.get(run.sessionId);
      const cooled = !prevAc || (Date.now() - prevAc.at > 60000) || (usedCtx > (prevAc.post || 0) + 10000)
        || (volumeTrigger && (Number(compactCheck?.estimatedBytes) || 0) > (prevAc.postBytes || 0) + 4 * 1024 * 1024);
      if (!autoCompactOff && (tokenTrigger || volumeTrigger) && cooled) {
        const reasonTag = volumeTrigger && !tokenTrigger ? `请求体积 ${Math.round((compactCheck.estimatedBytes || 0) / 1048576)}MiB` : `上下文 ${usedCtx} ≥ 压缩线 ${acLine}`;
        log(`🗜 ACP 自动压缩触发：会话 ${run.sessionId.slice(0, 8)} ${reasonTag}`);
        noteAcpAutoCompact(run.sessionId, { at: Date.now(), post: usedCtx, postBytes: Number(compactCheck?.estimatedBytes) || 0 });
        // 沿用本轮执行上下文并插至队首，保证命中常驻 ACP_POOL 进程且排在同会话后续排队消息之前
        port.enqueue({
          message: "/compact",
          sessionId: run.sessionId,
          auto: "autocompact",
          front: true,
          internal: true,
          preCompactCtx: usedCtx,
          cwd,
          provider: P.id,
          model: model || null,
          effort: effort || null,
          permissionMode: clampAutoCompactPerm(run.permMode, settings.permissionMode, permMode, item?.permissionMode),
          projectId: item.projectId || null,
        });
      } else if (!codexOwnsAutoCompact && usedCtx > 0) {
        port.idleArm(run.sessionId, { mainCtx: usedCtx, cache1h: true });
      }
    }
  }
  return endRes;
}
