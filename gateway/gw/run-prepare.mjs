// ── 开跑准备流水线（无 queue/sessions/projects/sessmodel 依赖） ──
// 承接 startRun 中本地命令短路之后的全部异步准备阶段：厂商与 CLI 核验、用户/项目确认、
// 模型清单与设备工具、会话封签拍底、OpenAI 转发桥与多模态/注记输入组装。
// 约束：
//   - 每次 await 恢复后在继续副作用前强制复查 run 身份（RUNS.get(run.id) === run）与停止标志（!aborted && !ended）；
//   - 不直接删 RUNS 或调用 endRun，返回显式结果 { status: "ready" | "stopped" | "failed" | "handled", ... }；
//   - 一次性提示归还（giveNotesBack）带单次闩，最多退回一次。
import fs from "node:fs";
import path from "node:path";
import { CFG, HERE, LAST_LANG, PATHS, log, tr, tz } from "./config.mjs";
import { SETTINGS, capList, settingsDiskCheck } from "./settings-store.mjs";
import { PERM_MODES, PROVIDER, hasAcpKeyChannel, providersDiskCheck } from "./providers.mjs";
import { effortLevelsOf, fetchModels, modelsCached, normEffort } from "./models.mjs";
import { agyEnv, currentModelInfo, safeMode, safeModePerm } from "./claude.mjs";
import { getEngineName, proxyPort, turnPort } from "./engine-port.mjs";
import { expandCustomCommand } from "./commands.mjs";
import { RUNS } from "./runs.mjs";
import { deviceMcpAcpServer, privCall } from "./usage.mjs";
import { takeAgentNote, putAgentNote, onShared, privateAgentsBase } from "./agents.mjs";
import { imageRefs, inlineImages, inlineImagesSync, wantsInline } from "./inlineimg.mjs";
import { prepareMediaRefs } from "./inlinemedia.mjs";
import { pathWatch, putHistorySyncNote, putPathNote, takeHistorySyncNote, takePathNote } from "./pathnote.mjs";
import { tamperNote, tamperRecord, tamperRetell } from "./tamper.mjs";
import { SPOOF_NOTE, checkSessionAsync, integrityNote, neutralizeMarkers, spoofNote } from "./integrity.mjs";
import { projectRisks, projectTrusted, trustProject } from "./projtrust.mjs";
import { checkAppFiles } from "./appfiles.mjs";
import { pathBlocked } from "./files.mjs";
import { holdsPrivate } from "./pathguard.mjs";
import { ucBeforeRun, ucKeep, ucPending, ucPutNote, ucRevert, ucSetRevertNote, ucTakeNote } from "./userconf.mjs";
import { keepProcs, killProcs, leftoverProcs, nowTicks } from "./leftover.mjs";
import { detectLostProvider, resolveExecIntent } from "./run-intent.mjs";
import { askCard, askProjectTrust } from "./run-permissions.mjs";
import { PEER_LIMITS } from "./peer-bridge-policy.mjs";

const PEER_MANDATORY_CHAT_DENY = Object.freeze([
  "Bash", "run_command", "Read", "read_file", "Write", "write_file",
  "Edit", "edit_file", "MultiEdit", "NotebookEdit", "apply_patch",
  "Glob", "Grep", "LS", "list_dir", "find_by_name", "grep_search",
]);
const PEER_MANDATORY_REVIEW_DENY = Object.freeze([
  "Write", "write_file", "Edit", "edit_file", "MultiEdit", "NotebookEdit", "apply_patch",
]);

/** 核查本轮身份仍在 RUNS 槽位内且未被中止或结束。 */
export function isRunStillActive(run) {
  return !!(run && !run.aborted && !run.ended && RUNS.get(run.id) === run);
}

/** 构造通过安全过滤与总长上限控制后的附加目录列表（Peer 轮次绝不继承宿主/全局附加目录） */
export function collectAddDirs(cwd, item, P) {
  if (item?.peer) return [];
  const dirs = new Set();
  if (fs.existsSync(CFG.workspace) && cwd !== CFG.workspace) dirs.add(CFG.workspace);
  if (process.env.CCAPP_SHARED && fs.existsSync(process.env.CCAPP_SHARED)) dirs.add(process.env.CCAPP_SHARED);
  // 附加目录同样不许是应用私有目录、或装着它的上级（按目录身份判，别名也认得；0.6.9 审计 P0-1）
  const addOk = (d) => { try { const r = fs.realpathSync(d); return !pathBlocked(r) && !holdsPrivate(r, { workspace: false }); } catch { return false; } };
  for (const d of SETTINGS.addDirs || []) if (addOk(d)) dirs.add(d); else if (d) log(`附加目录 ${d} 不存在或在应用私有目录里，没加`);
  for (const d of item?.addDirs || []) if (typeof d === "string" && addOk(d)) dirs.add(d);
  if (onShared(cwd)) { const b = privateAgentsBase(cwd); try { fs.mkdirSync(b, { recursive: true }); dirs.add(b); } catch { /* 创建私有目录失败时降级跳过 */ } }
  const out = [];
  let dirLen = 0;
  for (const d of dirs) {
    if ((dirLen += d.length) > 24576) { log(`--add-dir 太多，从 ${d} 起没加`); break; }
    out.push(d);
  }
  return out;
}

function appendAcpNotes(acpPrompt, { sessionId, cwd, unattended, spoofNote = "", integNote = "", back }) {
  back.path = takePathNote(sessionId);
  back.hist = takeHistorySyncNote(sessionId);
  const tamperN = unattended ? "" : tamperNote(back.tamper, getEngineName());
  const ucN = back.uc = unattended ? "" : ucTakeNote();
  const agentN = takeAgentNote(cwd, sessionId);
  if (agentN) back.agent.push(agentN);
  const notes = [spoofNote, tamperN, ucN, integNote, back.hist, back.path, agentN].filter(Boolean);
  return notes.length ? `${acpPrompt}\n\n<system-reminder>\n${notes.join("\n\n")}\n</system-reminder>` : acpPrompt;
}

/** 构造 ACP 回合（含首轮与 mid-turn inject）输入：脱敏、展开常用指令、提取附图/媒体（在追加 <system-reminder> 之前）、拼接注记 */
export function prepareAcpTurnInput(rawMessage, {
  cwd = "", sessionId = null, unattended = false, isSlashCmd: initSlash = null,
  integ = null, P = PROVIDER, tmpDir = "", env = process.env, syncOnly = false, deferImages = false, auto = false,
  peerPureData = false,
} = {}) {
  const msg = String(rawMessage ?? "");
  if (peerPureData) {
    // Peer 入站消息一律视作纯文本数据：禁止展开常用指令、禁止读取/消费会话注记、禁止扫描本地图片/媒体
    const cleanMsg = neutralizeMarkers(msg);
    return syncOnly
      ? { displayMsg: cleanMsg, acpPrompt: cleanMsg, isSlashCmd: false, hasIntegNote: false, images: [], media: [], back: { tamper: [], path: "", hist: "", uc: "", agent: [] } }
      : Promise.resolve({ displayMsg: cleanMsg, acpPrompt: cleanMsg, isSlashCmd: false, hasIntegNote: false, images: [], media: [], back: { tamper: [], path: "", hist: "", uc: "", agent: [] } });
  }
  let displayMsg = msg;
  let acpPrompt = msg;
  let isSlashCmd = initSlash ?? msg.trim().startsWith("/");
  let integNote = isSlashCmd ? "" : integrityNote(integ);
  let isSpoofed = false;
  const back = { tamper: [], path: "", hist: "", uc: "", agent: [] };
  if (!auto) {
    const cleanMsg = neutralizeMarkers(msg);
    isSpoofed = cleanMsg !== msg;
    displayMsg = cleanMsg;
    const cmdExp = safeMode() ? { expanded: false, text: cleanMsg } : expandCustomCommand(cleanMsg, cwd);
    if (cmdExp.expanded) {
      log(`⌘ 展开常用指令 /${cmdExp.name}`);
      isSlashCmd = false;
      integNote = integrityNote(integ);
      if (!cmdExp.builtin) {
        const safeExp = neutralizeMarkers(cmdExp.text);
        if (safeExp !== cmdExp.text) isSpoofed = true;
        acpPrompt = safeExp;
      } else {
        acpPrompt = cmdExp.text;
      }
    } else {
      acpPrompt = cmdExp.text;
    }
  }
  const finalize = (images, media, resolveImages = undefined) => {
    if (!auto && !isSlashCmd) {
      acpPrompt = appendAcpNotes(acpPrompt, { sessionId, cwd, unattended, spoofNote: isSpoofed ? (spoofNote() || SPOOF_NOTE) : "", integNote, back });
    }
    return {
      displayMsg, acpPrompt, isSlashCmd, hasIntegNote: !auto && !isSlashCmd && !!integNote, images, media, back,
      ...(resolveImages !== undefined ? { resolveImages } : {}),
    };
  };
  const isOpenAi = String(P?.protocol || "").trim().toLowerCase() === "openai";
  const allowMedia = !isSlashCmd && !isOpenAi;
  if (syncOnly) {
    let images = [];
    let resolveImages;
    if (deferImages) {
      // 在 appendAcpNotes 追加 <system-reminder> 之前捕获纯净用户输入，绝不从提醒文本提取图片
      const rawPrompt = acpPrompt;
      resolveImages = !isSlashCmd && wantsInline(P) && imageRefs(rawPrompt).length > 0
        ? ({ signal } = {}) => inlineImages(rawPrompt, P, { tmpDir, env, signal }).catch(() => [])
        : null;
    } else {
      images = !isSlashCmd && wantsInline(P) ? inlineImagesSync(acpPrompt, P) : [];
    }
    let media = [];
    if (allowMedia) { try { media = prepareMediaRefs(acpPrompt); } catch { /* 媒体解析失败降级文本 */ } }
    return finalize(images, media, resolveImages);
  }
  const imgP = !isSlashCmd && wantsInline(P)
    ? inlineImages(acpPrompt, P, { tmpDir, env }).catch(() => [])
    : Promise.resolve([]);
  let media = [];
  if (allowMedia) { try { media = prepareMediaRefs(acpPrompt); } catch { /* 媒体解析失败降级文本 */ } }
  return imgP.then((images) => finalize(images, media));
}

/** 构造单次退回一次性提醒的闭包（带双闩：批量仅退一次，且单批只允许还原一次）。 */
export function createNotesRestorer(run, giveBackList) {
  let returned = false;
  const restoreNoteBatch = (b) => {
    if (!b || b._restored) return false;
    b._restored = true;
    let restored = false;
    if (b.tamper?.length) { tamperRetell(b.tamper); restored = true; }
    if (b.path) { putPathNote(run.sessionId, b.path); restored = true; }
    if (b.hist) { putHistorySyncNote(run.sessionId, b.hist); restored = true; }
    if (b.uc) { ucPutNote(b.uc); restored = true; }
    if (b.agent?.length) { putAgentNote(run.cwd, run.sessionId, b.agent.join("\n")); restored = true; }
    return restored;
  };
  const giveNotesBack = () => {
    if (returned) return false;
    returned = true;
    run.giveNotesBack = null;
    let restored = false;
    for (const b of giveBackList) if (restoreNoteBatch(b)) restored = true;
    giveBackList.length = 0;
    if (restored) log("这一轮没送到模型：提醒放回去，下一轮再带");
    return restored;
  };
  run.giveNotesBack = giveNotesBack;
  return { restoreNoteBatch, giveNotesBack };
}

function activeRunStarts(excludeRunId) {
  const active = new Map([...RUNS].filter(([k]) => k !== excludeRunId).map(([k, r]) => [String(k), r.childStart ?? null]));
  for (const [rid, t0] of turnPort().activeOriginRuns()) {
    if (!active.has(rid) || active.get(rid) == null || (t0 != null && +t0 < +active.get(rid))) active.set(rid, t0);
  }
  return active;
}

async function checkUcAndLeftovers(run, emit, port, deps) {
  const ucPendingFn = deps.ucPending || ucPending;
  const leftoverProcsFn = deps.leftoverProcs || leftoverProcs;
  const askCardFn = deps.askCard || askCard;
  const ucKeepFn = deps.ucKeep || ucKeep;
  const keepProcsFn = deps.keepProcs || keepProcs;
  const ucRevertFn = deps.ucRevert || ucRevert;
  const killProcsFn = deps.killProcs || killProcs;
  const ucSetRevertNoteFn = deps.ucSetRevertNote || ucSetRevertNote;

  // agy 直接读取全部用户级配置（不再经 sealPrepare / --setting-sources "" 隔离），发行版亦须全量核查 userconf
  const ucp = ucPendingFn(null);
  if (ucp?.error) {
    const msg = tr(LAST_LANG, tz("核查用户级配置失败，这一轮没有启动：{msg}", { msg: ucp.message || "I/O" }));
    log(`⚠️ [用户配置] 扫描异常，拦截本轮：${ucp.message || "I/O"}`);
    emit({ type: "error", message: msg });
    return { status: "failed", endFields: { failed: true, finalText: msg, ...(run.peer ? { peerErrorCode: "peer_userconf_pending" } : {}) } };
  }
  const procs = leftoverProcsFn(activeRunStarts(run.id));
  if (!ucp && !procs.length) return null;
  const codexUc = getEngineName() === "codex";
  if (run.unattended || run.auto) {
    const msg = codexUc
      ? tz("Codex 的用户级配置有改动还没确认，或者之前的对话留下了后台进程，这次没有运行。打开 Codnexture 发一条消息，在弹出的卡片里确认后再试。")
      : tz("Antigravity CLI 的用户级配置有改动还没确认，或者之前的对话留下了后台进程，这次没有运行。打开 HachiNeo 发一条消息，在弹出的卡片里确认后再试。");
    const peerErrorCode = ucp ? "peer_userconf_pending" : "peer_background_process_pending";
    log(`⏭ 用户级配置 / 留下的进程没确认，${run.auto ? "空闲压缩" : "无人值守的这一轮"}不跑`);
    if (!run.auto) emit({ type: "error", message: tr(LAST_LANG, msg) });
    return run.auto
      ? { status: "handled", endFields: { durationMs: 0 } }
      : { status: "failed", endFields: { failed: true, finalText: msg, ...(run.peer ? { peerErrorCode } : {}) } };
  }
  const ok = await askCardFn(run, emit, {
    key: "uc",
    tool: "UserConfig",
    input: { first: !!ucp?.first, changes: ucp?.changes || [], procs },
    guard: { cat: "userconf", what: codexUc ? "~/.codex" : "~/.gemini" },
    what: `用户级配置 ${ucp?.rels.length || 0} 项、留下的进程 ${procs.length} 个`,
    yes: "✓ 保留",
    no: "✗ 撤销",
  }, port);
  // 等待卡片期间若本轮已结束或槽位身份已变化，不得继续执行保留/撤销副作用
  if (run.ended || RUNS.get(run.id) !== run) {
    log("⏹ 等用户级配置确认时停止");
    return { status: "stopped", endFields: { durationMs: 0 } };
  }
  if (ok && !run.aborted) {
    const stale = ucp ? ucKeepFn(ucp.rels, ucp.ticket) : [];
    keepProcsFn(procs);
    if (stale.length) {
      emit({ type: "error", message: tr(LAST_LANG, tz("用户级配置在确认之后又被改了，这一轮没有启动：{list}。再发一条消息，在弹出的卡片里确认。", { list: stale.slice(0, 6).join(", ") })) });
      return { status: "failed", endFields: { failed: true } };
    }
  } else if (ok === false) {
    const r = ucp ? ucRevertFn(ucp.rels) : { failed: [] };
    if (procs.length) killProcsFn(procs);
    ucSetRevertNoteFn(ucp?.rels, procs.length);
    if (r.failed.length && !run.aborted) {
      emit({ type: "error", message: tr(LAST_LANG, tz("有 {n} 项没法还原（确认时没留副本，或者副本也被改了），这一轮没有运行：{list}", { n: r.failed.length, list: r.failed.slice(0, 6).join(", ") })) });
      return { status: "failed", endFields: { failed: true } };
    }
  }
  if (!isRunStillActive(run)) {
    log("⏹ 等用户级配置确认时停止");
    return { status: "stopped", endFields: { durationMs: 0 } };
  }
  return null;
}

function prepareUc(run, emit, port, deps) {
  port.ensureUcHook();
  const ucBeforeRunFn = deps.ucBeforeRun || ucBeforeRun;
  const drift = ucBeforeRunFn(run, null);
  if (drift.length) {
    emit({ type: "error", message: tr(LAST_LANG, tz("用户级配置在确认之后又被改了，这一轮没有启动：{list}。再发一条消息，在弹出的卡片里确认。", { list: drift.slice(0, 6).join(", ") })) });
    return { status: "failed", endFields: { failed: true } };
  }
  return null;
}

/** 执行开跑前的全部门禁、确认与输入准备；返回 { status: "ready", data } 或显式终态指令。 */
export async function prepareRun({ item, run, sid0, pdef0, P, KEY, emit, sfile, cwdOfItem, projectDefaultsForCwd, issuePrivToken, acpAutoCompactLine, port, deps = {} }) {
  const message = run.text;
  const lost = detectLostProvider(item, sid0, pdef0);
  if (lost) {
    log(`${port.runTag(run)} ⛔ 这一轮要用的接口不在了，没有启动（不退回全局默认）`);
    emit({ type: "error", message: tr(LAST_LANG, lost) });
    return { status: "failed", endFields: { failed: true } };
  }
  const isCodex = getEngineName() === "codex";
  if (!isCodex && !KEY && !P.login) {
    emit({ type: "error", message: tr(LAST_LANG, tz("未配置 API 密钥。请在设置里填入 {name} 的密钥。", { name: P.label || P.id })) });
    return { status: "failed", endFields: { failed: true } };
  }
  // MIG-9（rem-C2 方案 b）：无 key 通道的第三方厂商在发消息前就拦截，别等模型调用才报 agy 原文错。
  if (!isCodex && KEY && !hasAcpKeyChannel(P)) {
    emit({ type: "error", message: tr(LAST_LANG, tz("该接口在 Antigravity 下暂不支持：需配置 protocol:\"gemini\"（Gemini 协议端点），或改用 Google 登录。")) });
    return { status: "failed", endFields: { failed: true } };
  }
  const codexInst = isCodex ? await import("./install-codex.mjs") : null;
  const agySeal = !isCodex && (!deps.claudeSeal || !deps.sealStillValid) ? await import("./claudeseal.mjs") : null;
  const codexGen = isCodex
    ? codexInst.resolveCodexGeneration({ home: CFG.home, ...(deps.cliBin !== undefined ? { binPath: deps.cliBin } : {}) })
    : null;
  const cliBin = deps.cliBin !== undefined ? deps.cliBin : (isCodex ? (codexGen?.binaryPath || "") : PATHS.agy);
  const existsFn = deps.existsSync || fs.existsSync;
  if (!cliBin || !existsFn(cliBin)) {
    const missMsg = isCodex
      ? tz("Codex CLI 未安装。请重启应用或到设置中下载安装 Codex CLI。")
      : tz("Antigravity CLI (agy) 未安装。到 设置 → 更新 里点「安装」即可。");
    emit({ type: "error", message: tr(LAST_LANG, missMsg) });
    return { status: "failed", endFields: { failed: true, ...(run.peer ? { peerErrorCode: "peer_engine_not_ready" } : {}) } };
  }
  if (!isRunStillActive(run)) return { status: "stopped", endFields: {} };

  const cwd0 = cwdOfItem(item, run.sessionId);
  if (typeof cwd0 !== "string") {
    const msg = tz("工作目录 {dir} 不在了（被删、改名或存储卡拔出了），这一轮没有运行。把目录放回去，或者到项目设置里改路径后再发。", { dir: cwd0.lost });
    log(`${port.runTag(run)} ⛔ 工作目录不在了：${cwd0.lost}`);
    emit({ type: "error", message: tr(LAST_LANG, msg) });
    return { status: "failed", endFields: { failed: true, finalText: msg } };
  }
  const cwd = cwd0;
  run.cwd = cwd;
  const pdef = projectDefaultsForCwd(item, cwd);
  if (!item.permissionMode && pdef.perm) item.permissionMode = pdef.perm;
  // 模型 / 思考强度的取值顺序见 run-intent.mjs（与队列判断能否复用空闲进程用的是同一份）
  let { model, effort } = resolveExecIntent(item, { sid0, pdef0: pdef, P });
  // 这一轮起跑时的执行配置：后台轮次还留着进程时，队列据此判断下一条消息能不能自动塞进来（#120-2）
  run.exec = { provider: P.id, model: model || "", effort: effort || "" };
  let permMode = String(run.permMode || item.permissionMode || SETTINGS.permissionMode || "default").trim();
  if (!PERM_MODES.includes(permMode)) permMode = "default";
  // 安全模式下钩子全不跑（敏感操作再确认也没了），不问人的几档退回 default
  if (safeModePerm(permMode) !== permMode) { log(`安全模式：权限模式 ${permMode} → default`); permMode = safeModePerm(permMode); }
  run.permMode = permMode;

  // ── HachiNeo: Antigravity CLI (`agy acp`) JSON-RPC 2.0 通道 ──
  const isCmd = run.peer ? false : message.trim().startsWith("/");
  checkAppFiles();
  for (const [f, chk] of [["ccapp-settings.json", settingsDiskCheck], ["ccapp-providers.json", providersDiskCheck]]) {
    if (chk()) tamperRecord("runtime", [f]);
  }
  if (!isCodex) {
    const claudeSealFn = deps.claudeSeal || agySeal.claudeSeal;
    const seal = await claudeSealFn(cliBin);
    if (!isRunStillActive(run)) { log("⏹ 核验 Antigravity CLI 时停止"); return { status: "stopped", endFields: { durationMs: 0 } }; }
    if (seal.ok === false) {
      const msg = tr(LAST_LANG, tz("Antigravity CLI 程序和官方签名清单对不上，可能被改过，这一轮没有启动。到 设置 → 更新 里重新安装后再试。"));
      emit({ type: "error", message: msg });
      return { status: "failed", endFields: { failed: true, finalText: msg } };
    }
  } else {
    const codexSealFn = deps.codexSeal || codexInst.verifyCodexBinarySeal;
    const deployed = fs.existsSync(path.join(HERE, "FILES"));
    const managedBin = codexInst.codexBinaryPath({ home: CFG.home });
    const hasInstallState = !!codexGen?.receipt;
    const allowUnsealedOverride = !deps.codexSeal && !deployed && !hasInstallState
      && codexGen?.source !== "generation" && !codexGen?.corruptPointer
      && (process.env.CCAPP_TEST === "1" || Boolean(process.env.CCAPP_CODEX_BIN) || (Boolean(managedBin) && path.resolve(cliBin) !== path.resolve(managedBin)));
    const seal = await codexSealFn({ binPath: cliBin, home: CFG.home, ...(allowUnsealedOverride ? { allowUnsealedOverride: true } : {}) });
    if (!isRunStillActive(run)) { log("⏹ 核验 Codex CLI 时停止"); return { status: "stopped", endFields: { durationMs: 0 } }; }
    if (seal?.ok === false) {
      log(`${port.runTag(run)} ⚠️ [Codex CLI 核验] 安装封签不通过（${seal.reason || "seal_mismatch"}），停掉这一轮`);
      tamperRecord("codex", ["codex: " + (seal.reason || "seal_mismatch")]);
      const msg = tr(LAST_LANG, tz("Codex CLI 程序和本地安装封签对不上，可能被改过，这一轮没有启动。到 设置 → 更新 里重新安装后再试。"));
      emit({ type: "error", message: msg });
      return { status: "failed", endFields: { failed: true, finalText: msg } };
    }
  }
  const ucStop = await checkUcAndLeftovers(run, emit, port, deps);
  if (ucStop) return ucStop;

  // agy 直接读取工作区 .claude/ 与 .gemini/ 配置（无 --setting-sources "" 隔离），发行版亦必须做项目风险核验
  // Peer chat 模式使用应用私有隔离空目录，跳过无意义的项目风险扫描；review 模式仍严格执行风险检查
  const projectRisksFn = deps.projectRisks || projectRisks;
  const projectTrustedFn = deps.projectTrusted || projectTrusted;
  const trustProjectFn = deps.trustProject || trustProject;
  const askProjectTrustFn = deps.askProjectTrust || askProjectTrust;
  const proj = run.peer?.mode === "chat" ? null : projectRisksFn(cwd);
  let trusted = run.peer?.mode === "chat" ? false : true;
  if (proj && (proj.uncertain || !projectTrustedFn(cwd, proj.fp))) {
    const ok = run.unattended || run.auto ? false : await askProjectTrustFn(run, cwd, proj, emit, port);
    if (!isRunStillActive(run)) { log("⏹ 等项目配置确认时停止"); return { status: "stopped", endFields: { durationMs: 0 } }; }
    if (ok) {
      // P0-09 TOCTOU 复核：用户确认期间若项目风险文件发生变更，必须 Fail-Closed 拦截本轮，绝不写入信任缓存
      const freshProj = projectRisksFn(cwd);
      if (freshProj && (freshProj.fp !== proj.fp || Boolean(freshProj.uncertain) !== Boolean(proj.uncertain))) {
        trusted = false;
        log(`⚠️ [ACP] 项目配置在等待确认期间已变更（${proj.fp} → ${freshProj.fp}），拦截本轮`);
        const msg = tr(LAST_LANG, tz("这个项目带有会自动运行的配置，尚未信任，这一轮没有启动。"));
        emit({ type: "error", message: msg });
        return { status: "failed", endFields: { failed: true, finalText: msg } };
      }
      // 扫描触及条目/深度预算上限（uncertain）时，仅放行本轮，禁止写入永久自动信任缓存
      if (freshProj && !freshProj.uncertain) trustProjectFn(cwd, freshProj.fp);
      trusted = true;
    } else {
      trusted = false;
      log(`⚠️ [ACP] 项目级自动配置未获信任（${run.unattended || run.auto ? "无人值守" : "用户未同意"}，${proj.risks.length} 项），拦截本轮`);
      const msg = tr(LAST_LANG, tz("这个项目带有会自动运行的配置，尚未信任，这一轮没有启动。"));
      emit({ type: "error", message: msg });
      const peerErrorCode = proj.uncertain ? "peer_project_scan_uncertain" : "peer_project_untrusted";
      return { status: "failed", endFields: { failed: true, finalText: msg, ...(run.peer ? { peerErrorCode } : {}) } };
    }
  }
  // 只有在通过二进制封签、用户级配置与项目风险三道门禁之后，才允许拉模型清单（可能拉起 agy models）
  {
    const fetchModelsFn = deps.fetchModels || fetchModels;
    const known = modelsCached(P) || Number(currentModelInfo(model, P).context_window) > 0;
    if (P.id !== PROVIDER.id || !known) await fetchModelsFn(false, P).catch((e) => log(`[run] 拉取模型清单失败：${e?.message || e}`));
    else fetchModelsFn(false, P).catch((e) => log(`[run] 后台刷新模型清单失败：${e?.message || e}`));
    if (!isRunStillActive(run)) { log("⏹ 拉模型清单时停止"); return { status: "stopped", endFields: { durationMs: 0 } }; }
    if (effort) {
      const mi = currentModelInfo(model, P);
      if (!effortLevelsOf(mi, P).includes(effort)) effort = normEffort(mi, effort, P) || "";
    }
    run.exec = { provider: P.id, model: model || "", effort: effort || "" };
  }
  let allowed;
  let disallowed;
  if (run.peer) {
    // Peer 轮次绝不继承全局 SETTINGS.allowedTools；强制禁止项若被 capList 截断直接 fail-closed
    allowed = [];
    const mandatory = run.peer.mode === "chat" ? PEER_MANDATORY_CHAT_DENY : PEER_MANDATORY_REVIEW_DENY;
    const mergedDeny = [...mandatory, ...(Array.isArray(SETTINGS.disallowedTools) ? SETTINGS.disallowedTools : []), ...(Array.isArray(item.disallowedTools) ? item.disallowedTools : [])];
    disallowed = capList(mergedDeny, 400, 512, 8192);
    if (!mandatory.every((t) => disallowed.includes(t))) {
      return { status: "failed", endFields: { failed: true, peerErrorCode: "peer_policy_truncated", finalText: "Peer policy could not be applied" } };
    }
  } else {
    allowed = capList([...(SETTINGS.allowedTools || []), ...(Array.isArray(item.allowedTools) ? item.allowedTools : [])], 400, 512, 8192);
    disallowed = capList([...(SETTINGS.disallowedTools || []), ...(Array.isArray(item.disallowedTools) ? item.disallowedTools : [])], 400, 512, 8192);
  }
  const addDirsList = run.peer ? [] : collectAddDirs(cwd, item, P);

  // C-01 + P0-03：内置设备工具接入 ACP mcpServers（安全模式或 Peer 轮次暂停注入）
  const acpMcpServers = [];
  if (!safeMode() && !run.peer) {
    const devMcpFn = deps.deviceMcpAcpServer || deviceMcpAcpServer;
    const privCallFn = deps.privCall || privCall;
    const devMcpEntry = devMcpFn(process.env);
    if (devMcpEntry && (await privCallFn({ op: "dev_status" }, 3000)).on) acpMcpServers.push(devMcpEntry);
  }
  if (!isRunStillActive(run)) { log("⏹ 查设备工具时停止"); return { status: "stopped", endFields: { durationMs: 0 } }; }

  const ucDrift = prepareUc(run, emit, port, deps);
  if (ucDrift) return ucDrift;
  // 起进程紧前单次全文件扫描同时核验封签并拍底，避免重复 4× SHA-256 哈希与重复 saveRunMark
  const checkSessionFn = deps.checkSessionAsync || checkSessionAsync;
  const sf = sfile();
  const { flag: integ, anchor } = await checkSessionFn(run.sessionId, sf, { withAnchor: true });
  if (!isRunStillActive(run)) { log("⏹ 起进程前已停止"); return { status: "stopped", endFields: { durationMs: 0 } }; }
  run.sealBase = run.sessionId ? { sid: run.sessionId, ...(anchor || {}) } : null;
  if (run.sealBase) port.saveRunMark();

  const tBoot = Date.now();
  run.tBoot = tBoot;
  run.turnStartTicks = nowTicks();
  run.paths = pathWatch();
  run.bgList = [];
  run.bgTasks = 0;
  run.stopTask = (taskId) => {
    const dropped = run.dropAcpBg ? run.dropAcpBg(taskId) : false;
    const ok = dropped || turnPort().stopBgTask(run.sessionId, taskId);
    if (!taskId) {
      run.bgList = [];
    } else {
      const sid = String(taskId);
      const matchId = (v) => v && (String(v) === sid || (!sid.includes("/") && String(v).endsWith("/" + sid)));
      run.bgList = (run.bgList || []).filter((x) => !matchId(x?.id) && !matchId(x?.taskId));
    }
    run.bgTasks = run.bgList.length;
    port.publishState();
    return ok;
  };
  emit({ type: "phase", phase: "boot" });

  // OpenAI 兼容接口：起本机 Gemini→OpenAI 转发层，agy 只连回环地址。
  // 转发层起不来（地址/Key 缺失）时这一轮直接失败，不让 agy 退回登录态乱发。
  let openAiIngress = null;
  if (P.protocol === "openai") {
    const ensureIngressFn = deps.ensureOpenAiIngress || proxyPort().ensureIngress;
    try {
      openAiIngress = await ensureIngressFn(P, effort, { model });
      if (!openAiIngress) throw new Error("bridge closed");
    } catch (e) {
      if (!isRunStillActive(run)) { log("⏹ 起本机转发时停止"); return { status: "stopped", endFields: { durationMs: 0 } }; }
      const msg = tr(LAST_LANG, tz("OpenAI 兼容接口还没准备好：{msg}", { msg: String(e?.message || e) }));
      log(`${port.runTag(run)} ⛔ ${msg}`);
      emit({ type: "error", message: msg });
      return { status: "failed", endFields: { failed: true, finalText: msg } };
    }
    if (!isRunStillActive(run)) { log("⏹ 起本机转发时停止"); return { status: "stopped", endFields: { durationMs: 0 } }; }
  }
  // C-05 + C-01：仅组环境（sync:false），冷启动时在 ACP 串行锁内同步 settings.json，同时透传特权会话口令
  const acLineEnv = acpAutoCompactLine(Number(currentModelInfo(model, P).context_window) || 0, P);
  const acpEnv = {
    ...agyEnv({ model, effort, provider: P, sync: false }),
    CCAPP_RUN_ID: String(run.id),
    CCAPP_GW_PORT: String(CFG.port),
    CCAPP_GW_PID: String(process.pid),
    CCAPP_UI_LANG: LAST_LANG,
    ...(!isCodex && acLineEnv > 0 ? { AGY_CLI_AUTO_COMPACT_OVERRIDE: String(acLineEnv) } : {}),
    ...((run.privTok = issuePrivToken()) ? { CCAPP_PRIV_SESS: run.privTok } : {}),
  };
  // C-01 + W3-F4：非内部唤醒的用户输入先经 neutralizeMarkers 脱敏；自定义常用指令（commands/*.md）展开后视为普通自然语言提示词，
  // 走完整多模态附图/媒体（在追加 <system-reminder> 之前）、<system-reminder> 附注与首轮自动标题管线（原生 /compact、/plan 保持干净）
  const giveBackList = [];
  const prepareTurnInputFn = deps.prepareAcpTurnInput || prepareAcpTurnInput;
  const prep = await prepareTurnInputFn(message, {
    cwd, sessionId: run.sessionId, unattended: run.unattended, isSlashCmd: isCmd,
    integ, P, tmpDir: acpEnv.TMPDIR, env: acpEnv, syncOnly: false, auto: !!run.auto, peerPureData: Boolean(run.peer),
  });
  const { displayMsg, acpPrompt, isSlashCmd, hasIntegNote, images: acpImages, media: acpMedia, back: initBack } = prep;
  if (!run.auto && !isSlashCmd && initBack) giveBackList.push(initBack);
  const { restoreNoteBatch, giveNotesBack } = createNotesRestorer(run, giveBackList);
  // 等待用户配置/项目信任/图片等异步步骤期间，用户可能已停止或收紧权限模式：启动前统一复核（对齐 Claude 分支）
  if (!isRunStillActive(run)) {
    giveNotesBack();
    log("⏹ 起进程前已停止");
    return { status: "stopped", endFields: { durationMs: 0 } };
  }
  if (run.permMode !== permMode && PERM_MODES.includes(run.permMode)) {
    run.permMode = safeModePerm(run.permMode);
    log(`权限模式在起进程前改了：${permMode} → ${run.permMode}`);
    permMode = run.permMode;
  }
  if (!isCodex) {
    const sealStillValidFn = deps.sealStillValid || agySeal.sealStillValid;
    if (!sealStillValidFn(cliBin)) {
      giveNotesBack();
      log(`${port.runTag(run)} ⚠️ [Antigravity CLI 核验] 核过之后程序文件又变了，停掉这一轮`);
      tamperRecord("agy", ["agy: changed right after it was verified"]);
      const msg = tr(LAST_LANG, tz("Antigravity CLI 程序和官方签名清单对不上，可能被改过，这一轮没有启动。到 设置 → 更新 里重新安装后再试。"));
      emit({ type: "error", message: msg });
      return { status: "failed", endFields: { failed: true, finalText: msg } };
    }
  } else {
    const codexStillValidFn = deps.codexSealStillValid || codexInst.codexSealStillValid;
    if (!codexStillValidFn({ binPath: cliBin, home: CFG.home })) {
      giveNotesBack();
      log(`${port.runTag(run)} ⚠️ [Codex CLI 核验] 核过之后程序文件又变了，停掉这一轮`);
      tamperRecord("codex", ["codex: changed right after it was verified"]);
      const msg = tr(LAST_LANG, tz("Codex CLI 程序和本地安装封签对不上，可能被改过，这一轮没有启动。到 设置 → 更新 里重新安装后再试。"));
      emit({ type: "error", message: msg });
      return { status: "failed", endFields: { failed: true, finalText: msg } };
    }
  }
  if (!isRunStillActive(run)) {
    giveNotesBack();
    log("⏹ 起进程前已停止");
    return { status: "stopped", endFields: { durationMs: 0 } };
  }
  let logDir = "";
  let diffDir = "";
  if (isCodex) {
    const safeArtId = String(run.sessionId || run.id || "run").replace(/[^A-Za-z0-9._-]/g, "_").slice(0, 120) || "run";
    const artBase = path.join(CFG.home, ".cache", "codex-artifacts", safeArtId);
    logDir = path.join(artBase, "logs");
    diffDir = path.join(artBase, "diffs");
  }
  return {
    status: "ready",
    data: {
      cliBin, codexGeneration: codexGen, cwd, model, effort, permMode, trusted, logDir, diffDir,
      rawPrompt: message, allowed, disallowed, addDirsList, acpMcpServers, openAiIngress, acpEnv, tBoot,
      displayMsg, acpPrompt, isSlashCmd, hasIntegNote, acpImages, acpMedia, giveBackList, restoreNoteBatch, giveNotesBack,
    },
  };
}
