// ─────────────────────────────────────────────────────────────────────
//  codex-approval-patch.mjs —— Codex 文件补丁与目录权限审批领域处理器（L1）
// ─────────────────────────────────────────────────────────────────────
import { log } from "./config.mjs";
import {
  evaluateApplyPatchChanges, isBroadGrantRoot, isCodexToolDisallowed, isSafeBypassPermissionRequest,
  matchCodexToolRule, resolveOwnPkgs, waitForFileChangeApproval,
} from "./codex-turn-approval-payload.mjs";
import { isYoloCtrlDisallowedPatch, sanitizeYoloPermissions } from "./codex-yolo-ctrl.mjs";

export async function decidePatchApproval({
  params, mode, cwd, allowedTools, disallowedTools, hasAllowedList,
  isNonInteractive, isYoloCtrl, isYoloCtrlBypass, isNoGuardNow, getPermMode,
  evState, missingDiffWaitMs, getCommitDenyReason, verifyPatchOrBypassTarget, peerPolicy = null,
}) {
  if (peerPolicy) {
    return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "peer_write_denied" };
  }
  if (isCodexToolDisallowed("ApplyPatch", "edit", disallowedTools) || matchCodexToolRule("ApplyPatch", "edit", disallowedTools)) {
    return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "disallowed_tool" };
  }
  if (mode === "plan") {
    return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "plan_mode" };
  }
  if ((isNoGuardNow(mode) || isYoloCtrlBypass) && (!Array.isArray(disallowedTools) || disallowedTools.length === 0)) {
    return { kind: "allow", response: { decision: "accept" }, outcome: "auto_allow", reason: isNoGuardNow(mode) ? "no_guard_bypass" : "yolo_ctrl_bypass" };
  }

  const enriched = await waitForFileChangeApproval(params, evState, missingDiffWaitMs);
  const afterWaitDeny = getCommitDenyReason();
  if (afterWaitDeny) {
    return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: afterWaitDeny };
  }
  const liveMode = getPermMode();
  const curBypass = liveMode === "bypassPermissions";
  const curDontAsk = liveMode === "dontAsk";
  if (liveMode === "plan") {
    return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "plan_mode" };
  }
  if (enriched.missingDiff) {
    log("[codex-turn] 拦截缺失文件变更明细的补丁请求（fail-closed）：未取得完整文件变更信息，本次操作未执行");
    return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "missing_diff_fail_closed", key: enriched.itemId || "" };
  }

  const patchKey = enriched.changes.map((c) => c?.path || c?.filePath || "").filter(Boolean).join(",").slice(0, 80);
  if (isNoGuardNow(liveMode) || (isYoloCtrl && curBypass && !isNonInteractive)) {
    const hitDis = isYoloCtrlDisallowedPatch(enriched.changes, { cwd, disallowedTools, matchCodexToolRule });
    if (hitDis) {
      return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "disallowed_tool", key: String(hitDis).slice(0, 80) };
    }
    return { kind: "allow", response: { decision: "accept" }, outcome: "auto_allow", reason: isNoGuardNow(liveMode) ? "no_guard_bypass" : "yolo_ctrl_bypass", key: patchKey };
  }

  const patchEval = evaluateApplyPatchChanges(enriched.changes, {
    cwd,
    verifyTarget: (t) => verifyPatchOrBypassTarget(t, curBypass && !isNonInteractive),
    disallowedTools, allowedTools, hasAllowedList,
  });
  if (patchEval.action === "decline") {
    log(`[codex-turn] 拦截越界或禁用补丁目标 ${patchEval.target}: ${patchEval.reason}`);
    return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: patchEval.reason || "patch_target_blocked", key: patchKey };
  }

  const unifiedDiff = enriched.changes.map((c) => String(c?.diff || c?.patch || "")).filter(Boolean).join("\n");
  if (patchEval.action === "guard_prompt") {
    if (isNonInteractive || curDontAsk) {
      return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: patchEval.ccHit.cat || "cc_guard", key: patchKey };
    }
    return {
      kind: "ask",
      key: patchKey,
      promptPayload: {
        tool: "ApplyPatch", kind: "edit", toolCallId: String(enriched.itemId || ""),
        input: { changes: enriched.changes, unifiedDiff, diffAvailable: Boolean(unifiedDiff), missingDiff: false, reason: enriched.reason || "", grantRoot: enriched.grantRoot || "" },
        guard: { cat: patchEval.ccHit.cat, what: patchEval.ccHit.what, risk: "high" },
        isHumanCheckpoint: true, hasAlways: false,
      },
      onDecision: (dec) => (dec?.behavior === "allow"
        ? { kind: "allow", response: { decision: "accept" }, outcome: "prompt_allow", reason: patchEval.ccHit.cat || "cc_guard" }
        : { kind: "deny", response: { decision: "decline" }, outcome: "prompt_decline", reason: patchEval.ccHit.cat || "cc_guard" }),
    };
  }

  const allowedByList = patchEval.allowedByList;
  if (isNonInteractive) {
    if (liveMode === "acceptEdits" || liveMode === "auto" || allowedByList) {
      return { kind: "allow", response: { decision: "accept" }, outcome: "auto_allow", reason: "noninteractive_edit", key: patchKey };
    }
    return { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "noninteractive_edit_blocked", key: patchKey };
  }
  if (curDontAsk) {
    return allowedByList
      ? { kind: "allow", response: { decision: "accept" }, outcome: "auto_allow", reason: "allowed_list", key: patchKey }
      : { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "dont_ask", key: patchKey };
  }
  if (curBypass || liveMode === "acceptEdits" || liveMode === "auto" || allowedByList) {
    return { kind: "allow", response: { decision: "accept" }, outcome: "auto_allow", reason: curBypass ? "bypass" : liveMode, key: patchKey };
  }

  return {
    kind: "ask",
    key: patchKey,
    promptPayload: {
      tool: "ApplyPatch", kind: "edit", toolCallId: String(enriched.itemId || ""),
      input: {
        changes: enriched.changes, unifiedDiff, diffAvailable: Boolean(unifiedDiff),
        missingDiff: false, reason: enriched.reason || "", grantRoot: enriched.grantRoot || "",
      },
      hasAlways: true,
    },
    onDecision: (dec) => (dec?.behavior === "allow"
      ? { kind: "allow", response: { decision: "accept" }, outcome: "prompt_allow", reason: "mode_prompt" }
      : { kind: "deny", response: { decision: "decline" }, outcome: "prompt_decline", reason: "mode_prompt" }),
  };
}

export async function decidePermissionsApproval({
  method, params, cwd, addDirs, forbiddenRoots,
  isBypass, isDontAsk, isNonInteractive, isYoloCtrlBypass, isNoGuard,
  targetsPrivateCreds, verifyPatchOrBypassTarget, verifyBypassReadTarget, peerPolicy = null,
}) {
  if (peerPolicy) {
    return { kind: "deny", response: { permissions: {} }, outcome: "deny", reason: "peer_permissions_denied" };
  }
  if (isNonInteractive || isDontAsk) {
    return { kind: "deny", response: { permissions: {} }, outcome: "deny", reason: "noninteractive" };
  }
  if (isNoGuard) {
    const p = params?.permissions;
    if (p && typeof p === "object" && !Array.isArray(p)) {
      return { kind: "allow", response: { permissions: p, scope: "turn" }, outcome: "auto_allow", reason: "no_guard_bypass" };
    }
  } else if (isYoloCtrlBypass) {
    const granted = sanitizeYoloPermissions(params);
    if (granted) {
      return { kind: "allow", response: { permissions: granted, scope: "turn" }, outcome: "auto_allow", reason: "yolo_ctrl_bypass" };
    }
  }

  const ownPkgs = resolveOwnPkgs({ cwd, addDirs });
  if (isBypass && isSafeBypassPermissionRequest(params, {
    cwd, addDirs, forbiddenRoots,
    verifyTarget: (p) => verifyPatchOrBypassTarget(p, true, { requireAbs: true }),
    verifyReadTarget: (p) => verifyBypassReadTarget(p),
    targetsPrivateCreds,
    isBroadRoot: (p) => isBroadGrantRoot(p, ownPkgs),
  })) {
    return { kind: "allow", response: { permissions: params.permissions, scope: "turn" }, outcome: "auto_allow", reason: "bypass_safe_perms" };
  }

  return {
    kind: "ask",
    promptPayload: { tool: method, kind: "interactive", input: params, isHumanCheckpoint: true, hasAlways: false },
    onDecision: (dec) => {
      if (dec?.behavior !== "allow") {
        return { kind: "deny", response: { permissions: {} }, outcome: "prompt_decline", reason: "permissions" };
      }
      const granted = dec.permissions && typeof dec.permissions === "object" && !Array.isArray(dec.permissions)
        ? dec.permissions
        : (params?.permissions && typeof params.permissions === "object" && !Array.isArray(params.permissions) ? params.permissions : {});
      return { kind: "allow", response: { permissions: granted, scope: "turn" }, outcome: "prompt_allow", reason: "permissions" };
    },
  };
}
