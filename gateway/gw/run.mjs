import crypto from "node:crypto";
import fs from "node:fs";
import { CFG, LAST_LANG, log, tz } from "./config.mjs";
import { SETTINGS } from "./settings-store.mjs";
import { acpAuthType, isLegacyRetiredProvider, keyOf } from "./providers.mjs";
import { currentModelInfo, safeModePerm } from "./claude.mjs";
import { getEngineName, housekeepPort, turnPort } from "./engine-port.mjs";
import { defaultProviderId, engineProfile } from "./engine-catalog.mjs";
import { getHostBrief } from "./host-brief.mjs";
import { RUNS, isSessionMutating, rememberSession, runList, runOfSession, upsertSessionRecord } from "./runs.mjs";
import { NEXT, readJsonObj, sendJson } from "./http.mjs";
import { clearIncomplete, markIncomplete } from "./incomplete.mjs";
import { bindQueueRunPort, queueRuntimePort } from "./queue.mjs";
import { LOCAL_CMD_RE, handleLocalCommand } from "./modelcmd.mjs";
import { latestContextTokens } from "./transcript.mjs";
import { autoTitle } from "./autotitle.mjs";
import { findSessionFile } from "./sessions.mjs";
import { projectById, projectDefaults, projectOfDir } from "./projects.mjs";
import { cwdForItem, projectDefaultsForItem, setSessModel } from "./sessmodel.mjs";
import { buildRunRecord, detectLostProvider, pickProviderIntent, resolveExecIntent } from "./run-intent.mjs";
import { CARD, askCard as askCardWithPort, createAcpPermissionHandler } from "./run-permissions.mjs";
import { collectAddDirs, prepareAcpTurnInput, prepareRun } from "./run-prepare.mjs";
import {
  acpAutoCompactLine, autocompactImmediateApplies, clearAcpTurnMarkers as clearAcpTurnMarkersWithPort,
  createTurnUsageSettler, feedAcpWindow, forgetAutoCompactState, settleAcpTurn,
} from "./run-settle.mjs";
import { noteManaged } from "./sessmanaged.mjs";
import { ucAfterRun } from "./userconf.mjs";
import { localAddr, witnessMac } from "./access.mjs";
import { isHistoryTxLocked } from "./session-history-tx.mjs";
import { CODEX_SLASH_RE, UI_SESSION_CMD_RE, handleCodexSlashCommand } from "./run-slash.mjs";
import { hasAnyPriorRunProc } from "./leftover.mjs";
import { acquireSessionOutboundLease, bindSessionOutboundLease, forgetSessionOutboundLease, isPeerInboundAuthValid, releaseOutboundLease } from "./peer-auth.mjs";
import { revokePeerConversationBySessionId, validatePeerConversationForRun } from "./peer-sessions.mjs";

function livePeerProject(projectId) {
  const proj = projectId ? projectById(projectId) : null;
  if (!proj || typeof proj.path !== "string" || !proj.path.trim()) return null;
  try {
    const root = fs.realpathSync(proj.path);
    const st = fs.statSync(root);
    return st.isDirectory() ? { root, dev: st.dev, ino: st.ino } : null;
  } catch { /* 项目路径不可读时按变更拒绝 */ return null; }
}

export { CARD, acpAutoCompactLine, autocompactImmediateApplies, collectAddDirs, feedAcpWindow, prepareAcpTurnInput };

export function forgetRunSessionState(sid) {
  if (!sid) return;
  forgetAutoCompactState(sid);
  PRIV_TOK.delete(sid);
  forgetSessionOutboundLease(sid);
}

// ── 跑一轮（与 HTTP 请求脱钩；每轮按 task -> pin -> session -> project -> global 选定厂商） ──
const PRIV_TOK = new Map();
function privToken(run) {
  if (run.unattended) return "";
  const tok = (run.sessionId && PRIV_TOK.get(run.sessionId)) || crypto.randomBytes(16).toString("hex");
  if (run.sessionId) PRIV_TOK.set(run.sessionId, tok);
  if (PRIV_TOK.size > 500) PRIV_TOK.delete(PRIV_TOK.keys().next().value);
  return tok;
}

/**
 * 给应用作证（Priv.java chainToken）：发起特权请求的进程往上数，碰到一个看不见的祖先 anc（不可转储的 claude 或网关自己，
 * 见 android/native/nodump.c），它下面那个看得见的是 top。应用读不了它们的环境，来问网关：这是不是我起的哪一轮 claude、口令是什么。
 *   anc 是网关自己：top 得是某一轮的直接子进程（claude 本身，或套在外面的 seccomp 监督器）
 *   anc 是别的：得是某一轮的 claude（直接子进程，或监督器下面那个）
 */
export function privWitness(anc, top) {
  for (const run of RUNS.values()) {
    const c = run.child;
    if (!c || !c.pid || !run.privTok || c.exitCode !== null || c.signalCode !== null) continue;
    if (anc === process.pid ? top === c.pid : anc === c.pid || (run.claudePid > 0 && anc === run.claudePid)) return run.privTok;
  }
  // C-01：ACP 常驻池（如 idleBurst 后台推送期间）通过池内子进程查回该会话的特权口令
  const poolSid = turnPort().poolSessionForPid(anc, top);
  if (poolSid && PRIV_TOK.has(poolSid)) return PRIV_TOK.get(poolSid);
  return "";
}

export function pickProvider(item) {
  // 跟的那条被撤销了也照样接上车道上首条跑出来的会话（#120-1），不然会另起一个会话
  const sid0 = queueRuntimePort.sidForItem(item);
  return pickProviderIntent(item, { sid0, pdef0: projectDefaultsForItem(item, sid0) });
}

/** 这条消息按现在的设置新起一轮会用哪家、哪个模型、哪个思考强度（由 run-intent.mjs 与 queue 共用）。 */
export function execIntent(item, ctx) {
  return resolveExecIntent(item, ctx || pickProvider(item));
}

// 一轮结束：比一比运行期间改了哪些用户级配置（见 userconf.mjs）。头一轮开跑时才挂
let ucHooked = false;
const ensureUcHook = () => {
  if (!ucHooked) {
    ucHooked = true;
    queueRuntimePort.addEndHook((r) => ucAfterRun(r));
    queueRuntimePort.addEndHook((r) => releaseOutboundLease(r.id));
  }
};

const runPort = Object.freeze({ ...queueRuntimePort, ensureUcHook });
const finishLocalRun = (run, fields) => { if (!fields?.aborted && !run.aborted && run.sessionId) clearIncomplete(run.sessionId); return runPort.endRun(run, fields); };

/** 起进程前要用户点头的卡片（项目配置、用户级配置）：委托 run-permissions.mjs 单写实现。 */
export function askCard(run, emit, opts) {
  return askCardWithPort(run, emit, opts, runPort);
}

/** 日志里怎么称呼一条用户消息：诊断包承诺不含消息内容，提问只记字数，斜杠命令只记命令名（FIND-046）。
 *  以前记前 60 字，原生打包虽然会抹掉整行，但日志文件本身已经把正文写进去了。 */
export function promptLogLine(message, isCmd) {
  const s = String(message || "").trim();
  return isCmd ? `命令 ${s.split(/\s+/)[0].slice(0, 24)}` : `提问（${s.length} 字）`;
}

/** 这一轮本该用的那家已经不在了：返回说明（不在就不跑），否则 ""（统一委托 run-intent.mjs）。 */
export function lostProvider(item, sid0, pdef0) {
  return detectLostProvider(item, sid0, pdef0);
}

/** ACP 新会话拿到会话号时记账（B6）：
 *  记 RUN_SESSIONS（经队列同步命令）、受管会话（防归入杂项）、首轮模型钉选 pin（防次轮掉回全局默认）、
 *  与 SESSIONS 内存集（防首轮落盘前排队消息被 pump 误判已删）。 */
export function noteAcpInit(run, sessionId, item = null) {
  if (!run || !sessionId) return;
  run.sessionId = sessionId;
  if (!run.peer) noteManaged(sessionId);
  runPort.bindRunSession(run, sessionId);
  if (run.privTok && !PRIV_TOK.has(sessionId)) PRIV_TOK.set(sessionId, run.privTok);
  if (!run.peer && run.peerOutboundLeaseId) bindSessionOutboundLease(run.id, sessionId);
  if (!run.peer) markIncomplete(sessionId, run.id);
  for (const e of run.log || []) if (e.type === "run_start" && !e.sessionId) e.sessionId = sessionId;
  rememberSession(sessionId);
  if (!run.peer && item?.pin && !run.pinSaved) {
    run.pinSaved = true;
    let pin = item.pin;
    if (pin.provider && isLegacyRetiredProvider(pin.provider)) {
      pin = { ...pin, provider: defaultProviderId(getEngineName()), model: pin.model != null ? "" : null };
    }
    setSessModel(sessionId, pin, item.projectId);
  }
  const initTitle = run.peer
    ? `[联动] ${run.peer.mode === "review" ? "只读复核" : "纯文本讨论"}`
    : String(run.text || "").slice(0, 60);
  upsertSessionRecord(sessionId, { id: sessionId, title: initTitle, createdAt: Date.now() }, { ifMissing: true });
  runPort.saveRunMark();
  runPort.publishState();
}

/** ACP 回合走到结果时清「未完成」标记（B7）：委托 run-settle.mjs，经队列运行端口清理中断记录。 */
export function clearAcpTurnMarkers(run, acpRes) {
  return clearAcpTurnMarkersWithPort(run, acpRes, { clearInterrupted: runPort.clearInterrupted });
}

export async function startRun(item) {
  const { sid0, pdef0, P } = pickProvider(item);
  const KEY = keyOf(P);
  const run = buildRunRecord(item, { sessionId: sid0, providerId: P.id, startedAt: Date.now() });
  // 进程起来之前（拉模型、问设备工具、读建档提示都要等）用户改权限模式：先记下来，起进程时按最新的那个启动；
  // 起来后由下面真的 setMode 接手（审查 v0.5.20 02-001：以前这段时间收紧会被开头读的旧模式盖掉，新进程照样全部放行）
  run.setMode = (mode) => { mode = safeModePerm(mode); run.permMode = mode; return true; };
  runPort.registerRunSlot(run, item);    // 首次 await 前同步占槽，由队列独占 RUNS/RUN_LANE/RUN_SESSIONS 写权
  const emit = (ev) => runPort.runEmit(run, ev);

  if (run.sessionId && isHistoryTxLocked(run.sessionId)) {
    emit({ type: "error", code: "HISTORY_TX_RECONCILING", message: tz("该会话有未确认的历史撤回正在对账中，请先完成对账再继续发送。") });
    return finishLocalRun(run, { failed: true, resultText: "", durationMs: 0, costUsd: 0 });
  }
  if (run.sessionId && isSessionMutating(run.sessionId)) {
    emit({ type: "error", code: "SESSION_BUSY", message: tz("这个会话正在生成中。") });
    return finishLocalRun(run, { failed: true, resultText: "", durationMs: 0, costUsd: 0 });
  }

  const message = run.text;
  if (run.peer) {
    const authOk = isPeerInboundAuthValid({ principalId: run.peer.principalId, epoch: run.peer.credentialEpoch, authDomainId: run.peer.authDomainId });
    const conv = authOk ? validatePeerConversationForRun(run.peer, {
      fallbackProject: run.peer.mode === "review" ? livePeerProject(run.peer.projectId) : null,
      expectedCwd: item.cwd || "", checkBudget: true, checkEmptyChatDir: run.peer.mode === "chat",
    }) : { ok: false, reason: "peer_auth_revoked" };
    if (!conv.ok) {
      return finishLocalRun(run, { failed: true, error: conv.reason || "peer_auth_revoked", resultText: "", durationMs: 0, costUsd: 0 });
    }
  }
  if (!run.peer && run.sessionId) revokePeerConversationBySessionId(run.sessionId, "local_takeover");
  const local = run.peer ? null : message.trim().match(LOCAL_CMD_RE);
  if (local) {
    local[1] = local[1].toLowerCase();   // /MODEL 也是网关的（复核 v067b-4）
    log(`⌘ 本地命令 /${local[1]}`);   // 参数不记：诊断包说了不含消息内容（审查 v0.5.20 08-001）
    return handleLocalCommand(local[1], (local[2] || "").trim(),
      async (text, cmd, meta) => {
        // 先读取当前上下文再释放 RUNS 槽位，避免 await 期间 pump() 抢先放出后续排队消息并丢失执行 Pin（Meta-Rule C）
        // 仅当 /autocompact 成功设了具体数值阈值时才按与 run 后自动压缩同一口径（acpAutoCompactLine）判断是否立即压缩（P1-13）
        let acLine = null;
        if ((cmd === "autocompact" || local[1] === "autocompact") && meta?.autoCompactSet) {
          const ei = execIntent(item, { sid0, pdef0, P });
          const win = Number(currentModelInfo(ei.model, P).context_window) || 0;
          acLine = acpAutoCompactLine(win, P);
        }
        let curCtx = 0;
        if (acLine && run.sessionId && autocompactImmediateApplies(P)) {
          try {
            const sf = findSessionFile(run.sessionId);
            curCtx = sf ? await latestContextTokens(sf.file) : 0;
          } catch { /* 读取上下文失败时按 0 跳过自动压缩 */ }
        }
        const stillOwned = RUNS.get(run.id) === run;
        const resEnd = finishLocalRun(run, { localCommand: cmd || local[1], resultText: text, durationMs: 0, costUsd: 0 });
        if (acLine && stillOwned && !run.aborted && curCtx >= acLine) {
          log(`🗜 /autocompact 立即触发压缩：会话 ${run.sessionId.slice(0, 8)} 当前 ${curCtx} ≥ 压缩线 ${acLine}`);
          runPort.enqueue({
            message: "/compact",
            sessionId: run.sessionId,
            auto: "autocompact",
            front: true,
            internal: true,
            preCompactCtx: curCtx,
            provider: P.id,
            permissionMode: run.permMode || item.permissionMode || SETTINGS.permissionMode,
            projectId: item.projectId || null,
          });
        }
        return resEnd;
      }, run.sessionId, () => run.aborted);
  }

  const uiSessionCmd = run.peer ? null : message.trim().match(UI_SESSION_CMD_RE);
  if (uiSessionCmd) {
    const cmd = uiSessionCmd[1].toLowerCase();
    log(`⌘ 本地会话命令 /${cmd}（兜底拦截）`);
    const resultText = cmd === "clear"
      ? "当前为客户端会话指令 /clear：请在界面输入栏直接发送 /clear 以清空当前对话并重置上下文（未发送给模型）。"
      : "当前为客户端会话指令 /new：请在界面输入栏直接发送 /new 以保留当前对话并开启新对话（未发送给模型）。";
    return finishLocalRun(run, { localCommand: cmd, resultText, durationMs: 0, costUsd: 0 });
  }

  let forcePlanMode = false;
  const slashOut = run.peer ? null : await turnPort().handleSlashCommand({
    message, run, item, sid0, pdef0, P, KEY, emit, execIntent, finishLocalRun, runPort,
    dispatch: handleCodexSlashCommand,
  });
  if (slashOut?.handled) return slashOut.result;
  if (slashOut?.overrideText) run.text = slashOut.overrideText;
  if (slashOut?.forcePlanMode) { forcePlanMode = true; run.permMode = "plan"; }

  const sfile = () => resolveRunSessionFile(run);
  const prepRes = await prepareRun({
    item,
    run,
    sid0,
    pdef0,
    P,
    KEY,
    emit,
    sfile,
    cwdOfItem: cwdForItem,
    projectDefaultsForCwd: (it, cwd) => projectDefaults(it.projectId ? projectById(it.projectId) : projectOfDir(cwd)),
    issuePrivToken: () => privToken(run),
    acpAutoCompactLine,
    port: runPort,
  });
  if (prepRes.status !== "ready") {
    if (prepRes.status !== "stopped" && !run.aborted && run.sessionId) clearIncomplete(run.sessionId);
    return runPort.endRun(run, prepRes.endFields || {});
  }
  const {
    cliBin, cwd, model, effort, permMode, trusted, logDir, diffDir, rawPrompt,
    allowed, disallowed, addDirsList,
    acpMcpServers, openAiIngress, acpEnv, tBoot, displayMsg, acpPrompt,
    isSlashCmd, hasIntegNote, acpImages, acpMedia, giveBackList, restoreNoteBatch,
  } = prepRes.data;
  if (run.peer) {
    const authOk = isPeerInboundAuthValid({ principalId: run.peer.principalId, epoch: run.peer.credentialEpoch, authDomainId: run.peer.authDomainId });
    const conv = authOk ? validatePeerConversationForRun(run.peer, {
      fallbackProject: run.peer.mode === "review" ? livePeerProject(run.peer.projectId) : null,
      expectedCwd: cwd || "", checkBudget: true, checkEmptyChatDir: run.peer.mode === "chat",
    }) : { ok: false, reason: "peer_auth_revoked" };
    if (!conv.ok) {
      return finishLocalRun(run, { failed: true, error: conv.reason || "peer_auth_revoked", resultText: "", durationMs: 0, costUsd: 0 });
    }
    acpEnv.HACHINEO_PEER_DEPTH = "1";
    delete acpEnv.CCAPP_PEER_OUTBOUND_TICKET;
    delete acpEnv.CCAPP_PEER_OUTBOUND_CAP;
  } else if (!run.unattended && !run.auto) {
    const activeRuns = new Map([...RUNS].map(([k, r]) => [String(k), r.childStart ?? null]));
    try {
      for (const [rid, t0] of (turnPort()?.activeOriginRuns?.() || [])) {
        if (!activeRuns.has(rid) || activeRuns.get(rid) == null || (t0 != null && +t0 < +activeRuns.get(rid))) activeRuns.set(rid, t0);
      }
    } catch { /* 测试未装配引擎端口时仅检查 RUNS */ }
    const lease = acquireSessionOutboundLease({
      runId: run.id, sessionId: run.sessionId || "", rotateSecret: hasAnyPriorRunProc(activeRuns),
    });
    if (lease) {
      run.peerOutboundLeaseId = lease.leaseId;
      acpEnv.CCAPP_PEER_OUTBOUND_TICKET = lease.ticket;
      acpEnv.CCAPP_PEER_OUTBOUND_CAP = "1";
    }
  } else {
    delete acpEnv.CCAPP_PEER_OUTBOUND_TICKET;
    delete acpEnv.CCAPP_PEER_OUTBOUND_CAP;
  }
  const { runTag } = runPort;
  if (item.timeoutMs > 0) {
    run.limitTimer = setTimeout(() => {
      run.timedOut = true;
      log(`${runTag(run)} ⏱ 超过时长上限 ${Math.round(item.timeoutMs / 60000)} 分钟，停止`);
      runPort.abortRun(run);
    }, item.timeoutMs);
  }
  // ACP init 事件一到就记账（B6）：别等整轮跑完才有会话号，首轮进行中跟发的消息要靠它续进同一会话
  const hadAcpSid = !!run.sessionId;
  const acpEmit = (ev) => {
    if (ev?.type === "init" && ev.sessionId) noteAcpInit(run, ev.sessionId, item);
    if (ev?.type === "perm_mode" && ev.mode) run.permMode = ev.mode;
    if (ev?.type === "tool_use" || (ev?.type === "tool_update" && ev.input && Object.keys(ev.input).length)) {
      run.paths?.feed({ type: "assistant", message: { content: [{ type: "tool_use", name: ev.name, input: ev.input }] } });
    } else if (ev?.type === "text_delta" && ev.text) {
      run.paths?.feedDelta(ev.text);
    }
    emit(ev);
  };
  log(`▶ [ACP] ${runTag(run)} ${promptLogLine(displayMsg, isSlashCmd)}  ${run.sessionId ? `(续 ${String(run.sessionId).slice(0, 8)})` : "(新会话)"}  [model=${model || "默认"} effort=${effort || "默认"} perm=${permMode}${run.auto ? ` auto=${run.auto}` : ""}]`);
  const settleTurnUsage = createTurnUsageSettler({ run, P, model, message });

  const prof = engineProfile(getEngineName());
  let acpRes = null;
  try {
    acpRes = await turnPort().runTurn({
      bin: cliBin,
      cwd,
      env: acpEnv,
      providerId: P.id,
      providerLogin: !!P.login,
      prompt: acpPrompt,
      displayPrompt: displayMsg,
      rawPrompt,
      trusted,
      logDir,
      diffDir,
      planMode: run.peer ? false : Boolean(forcePlanMode || permMode === "plan"),
      images: run.peer ? [] : acpImages,
      media: run.peer ? [] : acpMedia,
      prepareInject: run.peer ? null : (it) => {
        const raw = String(it?.message || "");
        if (!raw.trim()) return null;
        const p = prepareAcpTurnInput(raw, {
          cwd,
          sessionId: run.sessionId,
          unattended: !!(run.unattended || it?.unattended),
          isSlashCmd: null,
          integ: null,
          P,
          tmpDir: acpEnv.TMPDIR,
          env: acpEnv,
          syncOnly: true,
          deferImages: true,
        });
        if (p.isSlashCmd || !String(p.acpPrompt || "").trim()) {
          restoreNoteBatch(p.back);
          return null;
        }
        if (p.back) giveBackList.push(p.back);
        return {
          displayText: p.displayMsg,
          promptText: p.acpPrompt,
          isSlashCmd: p.isSlashCmd,
          images: p.images,
          resolveImages: p.resolveImages || null,
          media: p.media,
          restoreNotes: p.back ? () => {
            const idx = giveBackList.indexOf(p.back);
            if (idx >= 0) giveBackList.splice(idx, 1);
            restoreNoteBatch(p.back);
          } : null,
        };
      },
      sessionId: run.sessionId,
      model,
      // OpenAI 兼容接口：界面显示用户配置的上游模型名与思考强度，但发给 agy 的模型/思考开关留空
      // （agy 的 ACP 只认自带模型 ID 与档位，实际模型与 reasoning_effort 由本机转发层按 per-effort 密钥替换注入），
      // 且不采信 agy 报出的默认 Gemini 窗口。
      agentModel: P.protocol === "openai" ? "" : model,
      agentEffort: P.protocol === "openai" ? "" : effort,
      ignoreAgentWindow: P.protocol === "openai",
      effort,
      permMode,
      authType: acpAuthType(P),
      apiKey: openAiIngress ? openAiIngress.key : (KEY || ""),
      mcpServers: acpMcpServers,
      addDirs: addDirsList,
      extraEnv: P.extraEnv || null,
      extraModels: P.protocol === "openai" ? null : (P.extraModels || null),
      systemPromptAppend: (!run.peer || run.peer.mode !== "chat") && prof.supportsHostBriefSystemAppend
        ? getHostBrief({
            engine: prof.engine,
            locale: LAST_LANG,
            workspace: CFG.workspace,
            sharedDir: process.env.CCAPP_SHARED || prof.sharedDirDefault,
            includeRuntimeSkillHint: true,
          }).text
        : "",
      syncSettings: () => housekeepPort().syncSettings({ provider: P, key: KEY, lang: LAST_LANG }),
      disallowedTools: disallowed,
      allowedTools: allowed,
      run,
      emit: acpEmit,
      onBgChange: () => runPort.publishState(),
      onBgWake: ({ sessionId: sid, tasks }) => {
        if (!sid || runOfSession(sid)) return;
        // P0-02：无人值守 / Peer 联动不走后台补唤醒，避免脱离预算、超时与工具白名单隔离
        if (run.peer || run.unattended) {
          log(`[agy-acp idle] 无人值守轮次跳过后台补唤醒（${String(sid).slice(0, 8)}）`);
          return;
        }
        if (runPort.hasQueuedForSession(sid)) return;
        const ids = (tasks || []).map((t) => String(t.id || "").split("/").pop()).filter(Boolean).join(", ");
        const wakeMsg = `<task-notification>Background shell task completed${ids ? ` (${ids})` : ""}. Please inspect the task result and continue.</task-notification>`;
        // P0-02：唤醒时动态按当前生效的全局/项目权限与安全模式收敛（取更严者），不沿用过期 bypassPermissions，并继承受限字段
        const livePdef = projectDefaults(item.projectId ? projectById(item.projectId) : projectOfDir(cwd));
        const livePerm = safeModePerm(livePdef.perm || SETTINGS.permissionMode || "default");
        const origPerm = safeModePerm(run.permMode || permMode || "default");
        const rank = { dontAsk: 0, plan: 1, default: 2, acceptEdits: 3, auto: 4, bypassPermissions: 5 };
        const wakePerm = (rank[livePerm] ?? 2) <= (rank[origPerm] ?? 2) ? livePerm : origPerm;
        runPort.enqueue({
          message: wakeMsg,
          sessionId: sid,
          auto: "bg",
          internal: true,
          cwd,
          provider: P.id,
          model: model || null,
          effort: effort || null,
          permissionMode: wakePerm,
          projectId: item.projectId || null,
          ...(allowed.length ? { allowedTools: [...allowed] } : {}),
          ...(disallowed.length ? { disallowedTools: [...disallowed] } : {}),
          ...(item.timeoutMs > 0 ? { timeoutMs: item.timeoutMs } : {}),
        });
      },
      onSessionFileReady: (sid) => {
        if (!run.peer && !hadAcpSid && !run.fileSeen && sid) {
          run.fileSeen = true;
          emit({ type: "session_created", sessionId: sid, runId: run.id, cwd: run.cwd });
        }
      },
      timeoutMs: item.timeoutMs || 0,
      askPermission: createAcpPermissionHandler({ run, emit, allowed, disallowed, port: runPort }),
    });
    return await settleAcpTurn({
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
      port: runPort,
    });
  } finally {
    releaseOutboundLease(run.id);
    await settleTurnUsage(acpRes);
  }
}

export function resolveRunSessionFile(run) {
  return run?.sessionId ? (findSessionFile(String(run.sessionId), run.cwd)?.file || null) : null;
}

// ── 路由：/api/perm/answer /api/perm/mode /api/task/stop /api/abort ──
export async function routeRun(req, res, u, p) {
  // ── 给应用作证：特权请求来自哪一轮 claude（见 privWitness）。应答带签名，应用按启动随机数派生的钥匙核 ──
  if (req.method === "GET" && p === "/api/priv/witness") {
    const n = String(u.searchParams.get("n") || ""), anc = +u.searchParams.get("anc"), top = +u.searchParams.get("top");
    if (!/^[0-9a-f]{32}$/.test(n) || !(anc > 1) || !(top > 1)) return sendJson(res, 400, { error: "bad request" });
    const tok = privWitness(anc, top);
    return sendJson(res, 200, { tok, mac: witnessMac(n, anc, top, tok, localAddr(req)) });
  }
  // ── 权限确认：回答 claude 的 can_use_tool ──
  if (req.method === "POST" && p === "/api/perm/answer") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    // 不带 runId（通知里的「拒绝」）就按请求号找它属于哪一轮
    const run = b.runId ? RUNS.get(String(b.runId)) || null : runList().find((r) => r.perms && r.perms.has(String(b.id || ""))) || null;
    if (!run || !run.answerPerm) return sendJson(res, 409, { error: "gone", message: tz("这一轮已经结束了") });
    const perm = run.perms?.get(String(b.id || ""));
    if (perm?.serverEpoch != null && b.serverEpoch !== undefined && b.serverEpoch !== null) {
      const gotEpoch = Number(b.serverEpoch);
      const expectedEpoch = Number(perm.serverEpoch);
      if (!Number.isFinite(gotEpoch) || (Number.isFinite(expectedEpoch) && gotEpoch !== expectedEpoch)) {
        return sendJson(res, 409, { ok: false, error: "stale_epoch", expectedEpoch, gotEpoch, message: tz("这一轮已经结束了") });
      }
    }
    const rawDecision = typeof b.decision === "string" ? b.decision.trim() : "";
    const rawAction = typeof b.action === "string" ? b.action.trim() : "";
    let behavior = "deny";
    if (typeof b.behavior === "string" && b.behavior.trim()) {
      behavior = b.behavior.trim() === "allow" ? "allow" : "deny";
    } else if (rawDecision) {
      behavior = (rawDecision === "allow" || rawDecision === "allow_always" || rawDecision === "accept" || rawDecision === "acceptForSession") ? "allow" : "deny";
    } else if (rawAction) {
      behavior = rawAction === "accept" ? "allow" : "deny";
    }
    const always = (perm?.isHumanCheckpoint || perm?.hasAlways === false) ? false : Boolean(b.always || rawDecision === "allow_always" || rawDecision === "acceptForSession");
    const hasAnswers = !!(b.answers && typeof b.answers === "object" && !Array.isArray(b.answers) && Object.keys(b.answers).length > 0);
    if (perm?.answersUnsupported && behavior === "allow" && hasAnswers) {
      return sendJson(res, 422, {
        ok: false,
        error: "answers_unsupported",
        message: tz("当前 ACP 权限通道不支持回传提问答案，请只确认是否允许调用，或在对话中直接回复。"),
      });
    }
    if (behavior === "allow" && typeof perm?.validateAnswers === "function") {
      const missingMsg = perm.validateAnswers({ answers: b.answers, content: b.content });
      if (missingMsg) {
        return sendJson(res, 422, {
          ok: false,
          error: "invalid_answers",
          message: missingMsg,
        });
      }
    }
    if (!run.answerPerm(String(b.id || ""), {
      behavior,
      message: b.message, interrupt: !!b.interrupt, always,
      answers: b.answers, mode: b.mode ? String(b.mode) : null,
      ...(rawAction ? { action: rawAction } : {}),
      ...(b.content !== undefined ? { content: b.content } : {}),
      ...(b.permissions && typeof b.permissions === "object" && !Array.isArray(b.permissions) ? { permissions: b.permissions } : {}),
      ...(typeof b.scope === "string" && b.scope ? { scope: b.scope } : {}),
    })) return sendJson(res, 409, { error: "gone", message: tz("这项已经回答过了") });
    return sendJson(res, 200, { ok: true });
  }
  if (req.method === "POST" && p === "/api/perm/mode") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const r = runPort.setPermMode(String(b.mode || ""));
    if (!r) return sendJson(res, 400, { error: "bad mode" });
    // mode 是实际生效的（安全模式下可能被退回 default），wanted 是用户选的；saved=false 时这次切换重启后会丢（195-A.6）
    return sendJson(res, 200, { ok: true, mode: r.mode, wanted: SETTINGS.permissionMode, saved: r.saved, live: RUNS.size > 0 });
  }
  if (req.method === "POST" && p === "/api/task/stop") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    const run = RUNS.get(String(b.runId || ""));
    if (run && run.stopTask && run.stopTask(String(b.taskId || ""))) {
      log(`■ 停后台任务 ${String(b.taskId).slice(0, 12)}`);
      return sendJson(res, 200, { ok: true });
    }
    // ACP 常驻池里空闲挂着的后台任务：直接按 sessionId 取消并刷新状态
    if (b.sessionId && turnPort().stopBgTask(String(b.sessionId), String(b.taskId || ""))) {
      runPort.publishState();
      log(`■ 停 ACP 后台任务 ${String(b.taskId || "").slice(0, 12)}`);
      return sendJson(res, 200, { ok: true });
    }
    return sendJson(res, 409, { error: "gone", message: tz("这个后台任务已经结束了") });
  }
  if (req.method === "POST" && p === "/api/abort") {
    const b = await readJsonObj(req, res);
    if (!b) return;
    if (b.clearQueue) runPort.clearQueue();
    // 带 id 只停那一轮；不带 id（旧前端）停掉全部（含正在进行中的 ACP idleBurst，不短路）
    const stop = (run) => runPort.abortRun(run, { userStopped: true });
    let killed = false;
    if (b.id) {
      killed = stop(RUNS.get(String(b.id))) || turnPort().abortIdleBurst(String(b.id));
    } else {
      const kRuns = runList().map(stop).some(Boolean);
      const kIdle = turnPort().abortIdleBurst();
      killed = kRuns || kIdle;
    }
    if (b.clearQueue) runPort.publishState();
    return sendJson(res, 200, { ok: true, killed });
  }
  return NEXT;
}

/** 供组装端（server.mjs）同步注入到 queue.mjs 的运行执行器端口。 */
export const runQueuePort = Object.freeze({ startRun, forgetRunSessionState });
// run.mjs 加载后向 queue 同步装配执行器端口（单向 run -> queue，server.mjs 亦显式复核装配）
bindQueueRunPort(runQueuePort);

