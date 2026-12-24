// ─────────────────────────────────────────────────────────────────────
//  codex-approval-mcp.mjs —— Codex MCP 工具、用户输入与 Elicitation 审批领域处理器（L1）
// ─────────────────────────────────────────────────────────────────────
import {
  extractMcpToolApprovalFromElicitation, isCodexToolDisallowed, judgeMcpToolCallGuard,
  matchCodexToolRule, normalizeElicitationPayload, normalizeMcpArguments,
  normalizeUserInputAnswers, normalizeUserInputPayload,
} from "./codex-turn-approval-payload.mjs";
import { decideBypassOrYoloMcp, isProtectedMcpCall } from "./codex-yolo-ctrl.mjs";

async function decideMcpToolCall(ctx, {
  server, tool, mcpToolName, args, rawFallback, toolCallId, input, annotations = null,
  allowSessionGrant, defaultReason, formatResponse,
}) {
  const {
    requestId, mode, cwd, addDirs, forbiddenRoots, allowedTools, disallowedTools,
    hasAllowedList, isBypass, isNoGuard, isYoloCtrl, isNonInteractive, isDontAsk,
    deviceMcpServers, screenOrDeviceMcpServers, askWithEpoch, targetsPrivateCreds, peerPolicy = null,
  } = ctx;

  if (peerPolicy) {
    return { kind: "deny", response: formatResponse(false), outcome: "deny", reason: "peer_mcp_denied", key: mcpToolName };
  }

  if (isCodexToolDisallowed(mcpToolName, "mcp", disallowedTools)
    || matchCodexToolRule(mcpToolName, "mcp", disallowedTools)
    || matchCodexToolRule(tool, "mcp", disallowedTools)) {
    return { kind: "deny", response: formatResponse(false), outcome: "deny", reason: "disallowed_tool", key: mcpToolName };
  }

  const rawSrv = String(server || "").trim().toLowerCase();
  const normSrv = rawSrv.replace(/^mcp__/, "");
  const isDeviceServer = normSrv === "device" || normSrv === "droidhand"
    || /^dh_(?:act|observe|batch|manage)$/i.test(String(tool || ""))
    || deviceMcpServers.has(rawSrv) || deviceMcpServers.has(normSrv);

  if (isNoGuard || (isYoloCtrl && isBypass && !isNonInteractive)) {
    const res = await decideBypassOrYoloMcp({
      server, tool, mcpToolName, toolCallId, input, requestId,
      isDeviceServer, screenOrDeviceSet: screenOrDeviceMcpServers,
      isNoGuard, isNonInteractive, isDontAsk, askWithEpoch,
    });
    const outcome = res.prompted ? (res.allow ? "prompt_allow" : "prompt_decline") : (res.allow ? "auto_allow" : "deny");
    return { kind: res.allow ? "allow" : "deny", response: formatResponse(res.allow), outcome, reason: res.reason || defaultReason, key: mcpToolName };
  }

  const isBypassReadOnly = Boolean(isBypass && !isDeviceServer && annotations?.readOnlyHint === true && annotations?.destructiveHint !== true);
  const hit = judgeMcpToolCallGuard(
    server, tool, args, forbiddenRoots, rawFallback,
    (cand, roots) => targetsPrivateCreds(cand, roots, { workspaceRoot: cwd, cwd, addDirs, isBypass, isCommand: false, forceMutating: !isBypassReadOnly }),
    { isDeviceServer, isReadOnly: isBypassReadOnly },
  ) || (normSrv === "droidhand" ? { cat: "device:droidhand", what: mcpToolName } : null)
    || (isProtectedMcpCall(server, tool, isDeviceServer, screenOrDeviceMcpServers)
      && !(normSrv === "device" && (tool === "device_status" || tool === "open"))
      ? { cat: "device:control", what: mcpToolName } : null);

  if (hit) {
    if (isNonInteractive || isDontAsk) {
      return { kind: "deny", response: formatResponse(false), outcome: "deny", reason: hit.cat || "mcp_guard", key: mcpToolName };
    }
    return {
      kind: "ask",
      key: mcpToolName,
      promptPayload: {
        tool: mcpToolName, rawName: tool, kind: "mcp", toolCallId, input,
        guard: { cat: hit.cat, what: hit.what, risk: "high" },
        hasAlways: false, isHumanCheckpoint: true,
      },
      onDecision: (dec) => {
        const allow = dec?.behavior === "allow";
        return { kind: allow ? "allow" : "deny", response: formatResponse(allow), outcome: allow ? "prompt_allow" : "prompt_decline", reason: hit.cat || "mcp_guard" };
      },
    };
  }

  const allowedByList = hasAllowedList
    && (matchCodexToolRule(mcpToolName, "mcp", allowedTools) || matchCodexToolRule(tool, "mcp", allowedTools));
  if (isNonInteractive || isDontAsk) {
    return {
      kind: allowedByList ? "allow" : "deny",
      response: formatResponse(allowedByList),
      outcome: allowedByList ? "auto_allow" : "deny",
      reason: allowedByList ? "allowed_list" : "noninteractive",
      key: mcpToolName,
    };
  }

  const isSafeAutoReadOnly = !isDeviceServer && mode === "auto"
    && annotations?.readOnlyHint === true && annotations?.destructiveHint !== true;
  if (isBypass || allowedByList || isSafeAutoReadOnly) {
    return {
      kind: "allow",
      response: formatResponse(true),
      outcome: "auto_allow",
      reason: isBypass ? "bypass" : (allowedByList ? "allowed_list" : "auto_ro_mcp"),
      key: mcpToolName,
    };
  }

  return {
    kind: "ask",
    key: mcpToolName,
    promptPayload: {
      tool: mcpToolName, rawName: tool, kind: "mcp", toolCallId, input,
      hasAlways: allowSessionGrant,
      ...(allowSessionGrant ? {} : { isHumanCheckpoint: false }),
    },
    onDecision: (dec) => {
      const allow = dec?.behavior === "allow";
      return { kind: allow ? "allow" : "deny", response: formatResponse(allow), outcome: allow ? "prompt_allow" : "prompt_decline", reason: "mode_prompt" };
    },
  };
}

export async function decideMcpToolApproval(ctx) {
  const { params } = ctx;
  const server = String(params?.server || params?.serverName || "server").trim() || "server";
  const tool = String(params?.tool || params?.toolName || "tool").trim() || "tool";
  const mcpToolName = `mcp:${server}/${tool}`;
  const { args, rawFallback } = normalizeMcpArguments(params?.arguments);
  return decideMcpToolCall(ctx, {
    server, tool, mcpToolName, args, rawFallback,
    toolCallId: String(params?.itemId || ""),
    input: { server, tool, arguments: args, reason: String(params?.reason || "") },
    annotations: params?.annotations && typeof params.annotations === "object" ? params.annotations : null,
    allowSessionGrant: true,
    defaultReason: "mcp_tool",
    formatResponse: (allow) => ({ decision: allow ? "accept" : "decline" }),
  });
}

export async function decideUserInputApproval({ method, params, isNonInteractive, isDontAsk, peerPolicy = null }) {
  if (peerPolicy) {
    return { kind: "deny", response: { answers: {}, cancelled: true }, outcome: "deny", reason: "peer_interactive_denied" };
  }
  if (isNonInteractive || isDontAsk) {
    return { kind: "deny", response: { answers: {}, cancelled: true }, outcome: "deny", reason: "noninteractive" };
  }
  const norm = normalizeUserInputPayload(params);
  return {
    kind: "ask",
    promptPayload: { tool: method, kind: "interactive", input: norm, isHumanCheckpoint: true, hasAlways: false },
    onDecision: (dec) => {
      if (dec?.behavior !== "allow") {
        return { kind: "deny", response: { answers: {}, cancelled: true }, outcome: "prompt_decline", reason: "user_input" };
      }
      return { kind: "allow", response: { answers: normalizeUserInputAnswers(dec.answers, norm.questions) }, outcome: "prompt_allow", reason: "user_input" };
    },
  };
}

export async function decideElicitationApproval(ctx) {
  const { method, params, isNonInteractive, isDontAsk, peerPolicy = null } = ctx;
  if (peerPolicy) {
    return { kind: "deny", response: { action: "decline" }, outcome: "deny", reason: "peer_mcp_denied" };
  }
  const mcpAppr = extractMcpToolApprovalFromElicitation(params);
  if (mcpAppr) {
    const { server, tool, mcpToolName, args, rawFallback, description, title, message, annotations } = mcpAppr;
    return decideMcpToolCall(ctx, {
      server, tool, mcpToolName, args, rawFallback,
      toolCallId: String(params?.itemId || ""),
      input: { server, tool, arguments: args, description, title, reason: message || description },
      annotations,
      allowSessionGrant: false,
      defaultReason: "mcp_elicitation",
      formatResponse: (allow) => (allow ? { action: "accept", content: {} } : { action: "decline" }),
    });
  }
  if (isNonInteractive || isDontAsk) {
    return { kind: "deny", response: { action: "decline" }, outcome: "deny", reason: "noninteractive" };
  }
  const norm = normalizeElicitationPayload(params);
  return {
    kind: "ask",
    promptPayload: { tool: method, kind: "interactive", input: norm, isHumanCheckpoint: true, hasAlways: false },
    onDecision: (dec) => {
      if (dec?.behavior !== "allow") {
        return { kind: "deny", response: { action: "decline" }, outcome: "prompt_decline", reason: "elicitation" };
      }
      return { kind: "allow", response: { action: "accept", content: dec.answers || dec.content || {} }, outcome: "prompt_allow", reason: "elicitation" };
    },
  };
}
