// ─────────────────────────────────────────────────────────────────────
//  codex-approval-command.mjs —— Codex 命令执行审批领域处理器（L1）
// ─────────────────────────────────────────────────────────────────────
import { log } from "./config.mjs";
import { inspectCommand, redactSecrets, toPermissionGuard } from "./codex-guard.mjs";
import { unwrapSingleShellEnvelope } from "./codex-guard-shell.mjs";
import { formatCommandArgv, normalizeTrustedRuntimeCommand } from "./codex-guard-rules.mjs";
import {
  extractWriteStdinPayload, isCodexToolDisallowed, mapCodexGuardMode, matchCodexToolRule,
} from "./codex-turn-approval-payload.mjs";
import { decideBypassOrYoloCommand } from "./codex-yolo-ctrl.mjs";
import { evaluatePeerToolCall, verifyPeerCommandPaths } from "./peer-bridge-policy.mjs";

export async function decideCommandApproval({
  params, requestId, mode, cwd, addDirs, forbiddenRoots,
  allowedTools, disallowedTools, hasAllowedList,
  isBypass, isDontAsk, isNonInteractive, isYoloCtrlBypass, isNoGuard,
  hasAskPermission, askWithEpoch, targetsPrivateCreds, peerPolicy = null,
}) {
  const rawCmd = Array.isArray(params?.command) ? formatCommandArgv(params.command) : String(params?.command || "");
  const cmdKey = redactSecrets(rawCmd).replace(/\s+/g, " ").slice(0, 80);
  const cmd = normalizeTrustedRuntimeCommand(Array.isArray(params?.command) ? params.command : rawCmd, { workspaceRoot: cwd, addDirs });
  const unwrappedCmd = unwrapSingleShellEnvelope(cmd, Array.isArray(params?.command) ? params.command : null);
  const rawExecCwd = params?.cwd;
  const cmdCwd = String((typeof rawExecCwd === "string" ? rawExecCwd : "") || cwd || "");
  // 严禁把模型可控的 params.cwd 喂入白名单；以受信任 cwd/addDirs/forbiddenRoots 校验原始 execCwd（非交互仅剥离受信任运行时外壳，严禁剥离裸 bash -c）
  const cmdInspectOpts = {
    workspaceRoot: cwd, addDirs, execCwd: rawExecCwd, forbiddenRoots,
    unwrapShellEnvelope: !isNonInteractive || Boolean(cmd !== rawCmd && unwrappedCmd),
  };
  const wsIn = params?.kind === "writeStdin"
    ? extractWriteStdinPayload(rawCmd, Array.isArray(params?.command) ? params.command : null)
    : null;
  const wsText = wsIn?.text && wsIn.text.trim() ? wsIn.text : "";

  if (isCodexToolDisallowed("Bash", "execute", disallowedTools)
    || matchCodexToolRule("Bash", "execute", disallowedTools, { command: cmd })
    || (unwrappedCmd && matchCodexToolRule("Bash", "execute", disallowedTools, { command: unwrappedCmd }))
    || (wsText && matchCodexToolRule("Bash", "execute", disallowedTools, { command: wsText }))) {
    return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "disallowed_tool", key: cmdKey };
  }

  if (params?.kind === "writeStdin") {
    if (isNonInteractive || isDontAsk || mode === "plan") {
      return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "write_stdin_mode_blocked", key: cmdKey };
    }
    if (wsIn?.valid && wsIn.isControlSignal) {
      if (isBypass || mode === "auto") {
        return { kind: "allow", response: { decision: "accept" }, outcome: "auto_allow", reason: "write_stdin_ctrl", key: cmdKey };
      }
      return {
        kind: "ask",
        key: cmdKey,
        promptPayload: {
          tool: "Bash", kind: "execute", toolCallId: String(params?.itemId || ""),
          input: { command: rawCmd, cwd: cmdCwd, reason: params?.reason || "终端中断信号" },
          isHumanCheckpoint: false, hasAlways: false,
        },
        onDecision: (dec) => (dec?.behavior === "allow"
          ? { kind: "allow", response: { decision: "accept" }, outcome: "prompt_allow", reason: "write_stdin_ctrl" }
          : { kind: "deny", response: { decision: "decline" }, outcome: "prompt_decline", reason: "write_stdin_ctrl" }),
      };
    }
  }

  const isHuman = params?.kind === "humanCommand";
  const mappedMode = mapCodexGuardMode(mode);
  const guardMode = isNonInteractive && mappedMode === "bypass" ? "auto" : mappedMode;
  const inspectTarget = params?.kind === "writeStdin" ? (wsText || rawCmd) : (Array.isArray(params?.command) ? params.command : rawCmd);
  const guard = inspectCommand(inspectTarget, { ...cmdInspectOpts, mode: guardMode, isHumanCheckpoint: isHuman });
  const y = await decideBypassOrYoloCommand({
    guard, isHuman, cmd, unwrappedCmd, wsText, rawCmd, cmdCwd, params, requestId,
    isNoGuard, isYoloCtrlBypass, isNonInteractive, isDontAsk, askWithEpoch, toPermissionGuard, redactSecrets, log,
  });
  if (y) {
    return { kind: y.decision === "accept" ? "allow" : "deny", response: { decision: y.decision }, outcome: y.outcome, reason: y.reason, key: cmdKey };
  }

  if (guard.decision === "deny") {
    log(`[codex-turn] 守卫拒绝命令 (${guard.cat} / ${(guard.reasons || []).join(",")}): ${redactSecrets(rawCmd).replace(/\s+/g, " ").slice(0, 120)}`);
    return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: guard.cat || "guard_deny", key: cmdKey };
  }

  const permGuard = toPermissionGuard(guard);
  const privOpts = { workspaceRoot: cwd, addDirs, isBypass: guardMode === "bypass" };
  const cmdMatchesAllowed = () => matchCodexToolRule("Bash", "execute", allowedTools, { command: cmd })
    || Boolean(unwrappedCmd && matchCodexToolRule("Bash", "execute", allowedTools, { command: unwrappedCmd }));

  if (peerPolicy) {
    if (params?.kind === "writeStdin" || permGuard || isHuman) {
      return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: params?.kind === "writeStdin" ? "peer_write_stdin_blocked" : (permGuard?.cat || "human_checkpoint"), key: cmdKey };
    }
    if (targetsPrivateCreds(cmd, forbiddenRoots, privOpts) || (wsText && targetsPrivateCreds(wsText, forbiddenRoots, privOpts)) || (params?.cwd && targetsPrivateCreds(cmdCwd, forbiddenRoots, privOpts))) {
      return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "private_creds", key: cmdKey };
    }
    const peerRoot = peerPolicy.projectRoot || cwd;
    const peerCmd = unwrappedCmd || cmd;
    const peerRes = evaluatePeerToolCall(peerPolicy, {
      kind: "command",
      toolName: "Bash",
      command: peerCmd,
      projectRoot: peerRoot,
    });
    if (!peerRes.allow) {
      return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: peerRes.reason, key: cmdKey };
    }
    if (!verifyPeerCommandPaths(peerCmd, rawExecCwd, peerRoot)) {
      return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "peer_path_outside_project", key: cmdKey };
    }
    return { kind: "allow", response: { decision: "accept" }, outcome: "auto_allow", reason: peerRes.reason, key: cmdKey };
  }

  if (guardMode !== "bypass" && (targetsPrivateCreds(cmd, forbiddenRoots, privOpts) || (wsText && targetsPrivateCreds(wsText, forbiddenRoots, privOpts)) || (params?.cwd && targetsPrivateCreds(cmdCwd, forbiddenRoots, privOpts)))) {
    if (isNonInteractive || isDontAsk) {
      return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "private_creds", key: cmdKey };
    }
    return {
      kind: "ask",
      key: cmdKey,
      promptPayload: {
        tool: "Bash", kind: "execute", toolCallId: String(params?.itemId || ""),
        input: { command: rawCmd, cwd: cmdCwd, reason: params?.reason || "涉及应用私有凭据目录" },
        guard: permGuard || { cat: "secret:private_creds", what: rawCmd.slice(0, 80), risk: "high" },
        isHumanCheckpoint: true, hasAlways: false,
      },
      onDecision: (dec) => (dec?.behavior === "allow"
        ? { kind: "allow", response: { decision: "accept" }, outcome: "prompt_allow", reason: "private_creds" }
        : { kind: "deny", response: { decision: "decline" }, outcome: "prompt_decline", reason: "private_creds" }),
    };
  }

  if (isNonInteractive) {
    if (hasAllowedList) {
      if (permGuard || isHuman) {
        return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: permGuard?.cat || "human_checkpoint", key: cmdKey };
      }
      return cmdMatchesAllowed()
        ? { kind: "allow", response: { decision: "accept" }, outcome: "auto_allow", reason: "allowed_list", key: cmdKey }
        : { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "not_in_allowed_list", key: cmdKey };
    }
    if (!isDontAsk && hasAskPermission) {
      return {
        kind: "ask",
        key: cmdKey,
        promptPayload: {
          tool: "Bash", kind: "execute", toolCallId: String(params?.itemId || ""),
          input: { command: rawCmd, cwd: cmdCwd, reason: params?.reason || "" },
          guard: permGuard, isHumanCheckpoint: Boolean(isHuman || permGuard), hasAlways: false,
        },
        onDecision: (dec) => {
          if (permGuard || isHuman) {
            return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: permGuard?.cat || "human_checkpoint" };
          }
          return dec?.behavior === "allow"
            ? { kind: "allow", response: { decision: "accept" }, outcome: "prompt_allow", reason: "noninteractive_cb" }
            : { kind: "deny", response: { decision: "decline" }, outcome: "prompt_decline", reason: "noninteractive_cb" };
        },
      };
    }
    if (permGuard || isHuman) {
      return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: permGuard?.cat || "human_checkpoint", key: cmdKey };
    }
    if (mode === "acceptEdits" || mode === "auto") {
      const projCheck = inspectCommand(Array.isArray(params?.command) ? params.command : rawCmd, { ...cmdInspectOpts, mode: "auto", isHumanCheckpoint: false });
      return (projCheck.decision === "allow" && !toPermissionGuard(projCheck))
        ? { kind: "allow", response: { decision: "accept" }, outcome: "auto_allow", reason: "noninteractive_auto", key: cmdKey }
        : { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "noninteractive_auto_block", key: cmdKey };
    }
    const roCheck = inspectCommand(Array.isArray(params?.command) ? params.command : rawCmd, { ...cmdInspectOpts, mode: "plan", isHumanCheckpoint: false });
    return (roCheck.decision === "allow" && !toPermissionGuard(roCheck))
      ? { kind: "allow", response: { decision: "accept" }, outcome: "auto_allow", reason: "noninteractive_ro", key: cmdKey }
      : { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "noninteractive_ro_block", key: cmdKey };
  }

  if (!isHuman && !permGuard && (guard.decision === "allow" || (hasAllowedList && cmdMatchesAllowed()))) {
    return { kind: "allow", response: { decision: "accept" }, outcome: "auto_allow", reason: guard.decision === "allow" ? "guard_allow" : "allowed_list", key: cmdKey };
  }
  if (isDontAsk) {
    return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: permGuard?.cat || "dont_ask", key: cmdKey };
  }

  const promptReason = permGuard?.cat || (isHuman ? "human_checkpoint" : (guard.reasons?.[0] || "mode_prompt"));
  return {
    kind: "ask",
    key: cmdKey,
    promptPayload: {
      tool: "Bash", kind: "execute", toolCallId: String(params?.itemId || ""),
      input: { command: rawCmd, cwd: cmdCwd, reason: params?.reason || "" },
      guard: permGuard, isHumanCheckpoint: Boolean(isHuman || permGuard), hasAlways: guard.allowSessionGrant,
    },
    onDecision: (dec) => (dec?.behavior === "allow"
      ? { kind: "allow", response: { decision: "accept" }, outcome: "prompt_allow", reason: promptReason }
      : { kind: "deny", response: { decision: "decline" }, outcome: "prompt_decline", reason: promptReason }),
  };
}
