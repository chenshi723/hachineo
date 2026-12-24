// ─────────────────────────────────────────────────────────────────────
//  codex-turn-approval.mjs —— Codex 回合审批分发、路径/凭据守卫与工具规则（L1）
//
//  覆盖：
//    · 工具白/黑名单（含 Bash(git *) 等作用域规则与非作用域严控）
//    · mapCodexGuardMode（acceptEdits 仅自动放行工作区内 ApplyPatch，绝不自动执行构建命令）
//    · buildForbiddenRoots（始终保护 ~/.codex、~/.gateway-token、.ssh 等敏感路径）
//    · addDirs 多工作区根授权与 fail-closed 补丁路径校验
//    · item/commandExecution、item/fileChange（#66955 missingDiff 禁 acceptForSession）、
//      item/mcpToolCall、requestUserInput、mcpServer/elicitation 统一审批与 serverEpoch 校验
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { CFG, log } from "./config.mjs";
import { verifyPatchTargetFailClosed } from "./codex-guard.mjs";
import {
  canonicalizeShortAliasesInText, expandShellBraceView, foldShellDotDot, isDotDot,
  normShellPathToken, stripBenignReadOnlyArgs, stripReadOnlySearchPatterns, stripSafeHeredocBodies,
} from "./codex-guard-shell.mjs";
import {
  ANDROID_DATA_PREFIX_RE, ANDROID_INTERNAL_ANYWHERE_RE, ANDROID_INTERNAL_NORM_RE,
  ANDROID_SENSITIVE_SEG_RE, BYPASS_INTERP_RE, CODEX_HOME_VAR_SRC, CREDENTIAL_JSON_FILES_SRC,
  OTHER_PKG_PATH_RE, OWN_PRIV_FILES_SRC, OWN_PRIV_STORAGE_DIRS_SRC, WRITE_OP_RE,
  canonicalizeAndroidShortAlias, expandAndroidDataAliases, formatCommandArgv, hasSensitiveWrite,
  isOwnAppTmpPath, isOwnAppUsrPath, isOwnTmpAncestor, isOwnTrustedRuntimeExe,
  isOwnUsrReadOrEnvSafeInCommand, isPureReadOnlyBypassCommand, isRuntimeExeSafeInCommand,
  isSafeReadOnlyCommandForOwnWs, maskBypassSafeReadOnlyConfigs, maskSafeDiagReadInBypassCommand,
  maskSafeDiagZipInBypassCommand, normalizeAndroidAliasToRoot, stripHarmlessRedirects,
} from "./codex-guard-rules.mjs";
import { filterLeafForbiddenRoots, isDeviceMcpServerConfig, matchesBypassPrivateBlacklist } from "./codex-guard-bypass-redline.mjs";
import {
  buildForbiddenRoots, createApprovalStatsTracker, isCodexToolAllowed, isCodexToolDisallowed,
  isFileChangeTombstoned, isUnderRoot, mapCodexGuardMode, matchCodexToolRule, normalizeAddDirs,
  resolveOwnPkgs, verifyBypassPathTarget,
} from "./codex-turn-approval-payload.mjs";
import { isProtectedDeviceOrScreenMcp, isYoloCtrlActive } from "./codex-yolo-ctrl.mjs";
import { decideCommandApproval } from "./codex-approval-command.mjs";
import { decidePatchApproval, decidePermissionsApproval } from "./codex-approval-patch.mjs";
import { decideElicitationApproval, decideMcpToolApproval, decideUserInputApproval } from "./codex-approval-mcp.mjs";
import { zoneOf } from "./pathguard.mjs";
import { recordPeerDenied } from "./peer-bridge-policy.mjs";

const peerToolCatForMethod = (method) => {
  if (method === "item/commandExecution/requestApproval") return "shell";
  if (method === "item/fileChange/requestApproval") return "patch";
  if (method === "item/mcpToolCall/requestApproval" || method === "mcpServer/elicitation/request") return "mcp";
  return "unknown";
};

export { buildForbiddenRoots, isCodexToolAllowed, isCodexToolDisallowed, isUnderRoot, mapCodexGuardMode, matchCodexToolRule, normalizeAddDirs };

function isDangerFullAccessSandbox(val) {
  if (typeof val === "string") return val === "danger-full-access" || val === "dangerFullAccess";
  if (val && typeof val === "object") {
    const t = String(val.type || val.mode || "").trim();
    return t === "danger-full-access" || t === "dangerFullAccess";
  }
  return false;
}

/** 严格核验 thread/start、thread/resume、thread/fork 回显的审批/复核/沙箱/目录策略，缺失或不匹配一律拒绝 */
export function verifyCodexPolicyEcho(res, expectedCwd = "") {
  const policy = res?.approvalPolicy ?? res?.thread?.approvalPolicy;
  const reviewer = res?.approvalsReviewer ?? res?.thread?.approvalsReviewer;
  const sandbox = res?.sandbox ?? res?.sandboxPolicy ?? res?.thread?.sandbox ?? res?.thread?.sandboxPolicy;
  const cwd = res?.cwd ?? res?.thread?.cwd;
  if (policy !== "untrusted") return { ok: false, reason: `approvalPolicy=${policy ?? "missing"}` };
  if (reviewer !== "user") return { ok: false, reason: `approvalsReviewer=${reviewer ?? "missing"}` };
  if (!isDangerFullAccessSandbox(sandbox)) return { ok: false, reason: `sandbox=${typeof sandbox === "object" ? JSON.stringify(sandbox) : (sandbox ?? "missing")}` };
  if (expectedCwd) {
    if (typeof cwd !== "string" || !cwd.trim()) return { ok: false, reason: "cwd=missing" };
    if (path.resolve(cwd) !== path.resolve(expectedCwd)) return { ok: false, reason: `cwd=${cwd}` };
  }
  return { ok: true, reason: "" };
}

// ── 2. 路径校验与私有凭据目标检测 ───────────────────────────────────

const HARD_PATCH_FAIL_RE = /^(?:SENSITIVE_REPO_TARGET_BLOCKED|APP_PRIVATE_STORAGE_BLOCKED|SENSITIVE_SYSTEM_OR_APP_DIR_BLOCKED|SYMLINK_COMPONENT_BLOCKED|DOTDOT_SEGMENT_FORBIDDEN)/;

export function verifyAuthorizedPatchTarget(target, cwd, addDirs = [], forbiddenRoots = [], { allowPrivateZone = false } = {}) {
  const roots = [cwd, ...(Array.isArray(addDirs) ? addDirs : [])].filter((r) => typeof r === "string" && r.trim());
  const rawTarget = typeof target === "string" ? target : "";
  const hasDotDot = rawTarget.replace(/\\/g, "/").split("/").includes("..");
  let lastFail = { ok: false, reason: "INVALID_WORKSPACE_ROOT" };
  for (const root of roots) {
    let probeTarget = rawTarget;
    if (probeTarget && !hasDotDot && path.isAbsolute(probeTarget)) {
      const resRoot = path.resolve(root);
      let realRoot = resRoot;
      try { realRoot = fs.realpathSync.native(resRoot); } catch { /* 尚未建目录回落 resolve */ }
      const resTarget = path.resolve(probeTarget);
      const aliasedTarget = normalizeAndroidAliasToRoot(resTarget, realRoot);
      const matchUnder = (base, cand) => {
        const pfx = base.endsWith(path.sep) ? base : base + path.sep;
        return cand === base || cand.startsWith(pfx);
      };
      if (matchUnder(resRoot, resTarget)) probeTarget = path.relative(resRoot, resTarget) || ".";
      else if (matchUnder(realRoot, aliasedTarget)) probeTarget = path.relative(realRoot, aliasedTarget) || ".";
    }
    const check = verifyPatchTargetFailClosed(probeTarget, root, forbiddenRoots);
    if (check.ok && (allowPrivateZone || zoneOf(check.canonicalPath) !== "private")) return check;
    if (!check.ok && HARD_PATCH_FAIL_RE.test(String(check.reason || ""))) return check;
    lastFail = check.ok ? { ok: false, reason: "PRIVATE_ZONE" } : check;
  }
  return lastFail;
}

const PRIVATE_CREDS_RE = new RegExp(`(?:${CODEX_HOME_VAR_SRC}|\\/\\.codex(?:\\/|$|\\s)|\\/\\.codnexture(?:\\/|$|\\s)|\\.gateway-token\\b|${CREDENTIAL_JSON_FILES_SRC}|(?:\\/data\\/(?:user(?:_de)?\\/\\d+|data)\\/[^/\\s"'\`;|&<>()]+\\/(?:${OWN_PRIV_STORAGE_DIRS_SRC})|\\/shared_prefs|(?:\\.\\.\\/)+databases)(?:\\/|$)|\\/${OWN_PRIV_FILES_SRC}(?:\\/|$|\\s))`, "i");

export function targetsPrivateCreds(cmd, forbiddenRoots, opts = {}) {
  const raw = stripSafeHeredocBodies(Array.isArray(cmd) ? formatCommandArgv(cmd) : String(cmd || ""));
  if (!raw) return false;
  const isBypass = Boolean(opts.isBypass);
  const isCommand = opts.isCommand !== false;
  const probeRaw = isBypass ? (isCommand ? stripBenignReadOnlyArgs(raw) : raw) : stripReadOnlySearchPatterns(raw);
  const canonRaw = canonicalizeShortAliasesInText(probeRaw);
  const norm = canonicalizeShortAliasesInText(normShellPathToken(probeRaw));
  const folded = (canonRaw.includes("..") || norm.includes("..")) ? foldShellDotDot(canonRaw) : norm;
  const { text: braceRaw } = expandShellBraceView(normShellPathToken(probeRaw));
  const brace = braceRaw ? canonicalizeShortAliasesInText(braceRaw) : "";
  const foldedBrace = brace && brace.includes("..") ? foldShellDotDot(brace) : "";
  const ownPkgs = resolveOwnPkgs(opts);
  const rawViews = [...new Set([probeRaw, canonRaw, norm, folded, brace, foldedBrace].filter(Boolean))];
  if (isBypass) {
    const isBypassPureRo = isCommand && isPureReadOnlyBypassCommand(raw, ownPkgs);
    const hasSensWr = isCommand && hasSensitiveWrite(raw, ownPkgs, { allowDiagZipBuilder: true });
    const cleanRaw = stripHarmlessRedirects(raw), cleanNorm = stripHarmlessRedirects(normShellPathToken(raw));
    const forceMutating = Boolean(opts.forceMutating);
    const hasMutatingOp = forceMutating || hasSensWr || (isCommand && !isBypassPureRo && (WRITE_OP_RE.test(cleanRaw) || WRITE_OP_RE.test(cleanNorm) || BYPASS_INTERP_RE.test(cleanRaw) || BYPASS_INTERP_RE.test(cleanNorm)));
    const maskDiag = (s) => (!isCommand ? s : (isBypassPureRo
      ? maskBypassSafeReadOnlyConfigs(s, ownPkgs)
      : (!hasSensWr ? maskSafeDiagZipInBypassCommand(raw, maskSafeDiagReadInBypassCommand(raw, s, ownPkgs), ownPkgs) : s)));
    return Boolean(matchesBypassPrivateBlacklist([...new Set(rawViews.map(maskDiag))], {
      ownPkgs, leafForbiddenRoots: filterLeafForbiddenRoots(forbiddenRoots, ownPkgs), hasMutatingOp, isBypassPureRo, isCommand, forceMutating,
    }));
  }
  const isReadOnlyCmd = isSafeReadOnlyCommandForOwnWs(raw, ownPkgs);
  const normalizeSafeWs = (list) => {
    const out = new Set();
    for (const w of list) {
      if (typeof w !== "string" || !w.trim() || isDotDot(w)) continue;
      const cn = canonicalizeAndroidShortAlias(w.trim().replace(/\\/g, "/"));
      if (!/^\/data\/(?:user(?:_de)?\/\d+|data)\/[^/]+\/files\/home\/[^/]+(?:\/|$)/.test(cn)) continue;
      if (ANDROID_INTERNAL_NORM_RE.test(cn) || ANDROID_SENSITIVE_SEG_RE.test(cn)) continue;
      for (const a of expandAndroidDataAliases(cn)) out.add(a);
    }
    return [...out];
  };
  const ownWsFallback = String(opts.fallbackWorkspace || process.env.CCAPP_WORKSPACE || CFG.workspace || "").trim();
  const safeWsRoots = normalizeSafeWs([
    opts.workspaceRoot, opts.cwd,
    ...(Array.isArray(opts.addDirs) ? opts.addDirs : []),
    ...(isReadOnlyCmd && ownWsFallback ? [ownWsFallback] : []),
  ]);
  const maskAndroidPath = (m) => {
    const rest = m.replace(/^\/data\/(?:user(?:_de)?\/\d+|data)\//i, "");
    if (isDotDot(m) || /\s(?:\/|~|\$|\.\.?\/)/.test(m) || (/\s/.test(m) && /[$`]/.test(m)) || rest === m || /(?:^|[\s"'=:,;|&<>()@}])\/data\//i.test(rest) || ANDROID_DATA_PREFIX_RE.test(rest)) return m;
    if (ANDROID_SENSITIVE_SEG_RE.test(m) || PRIVATE_CREDS_RE.test(m)) return m;
    if (isOwnAppTmpPath(m, ownPkgs)) return "OWN_TMP";
    if (isOwnTrustedRuntimeExe(m, ownPkgs) && isRuntimeExeSafeInCommand(raw, m)) return "OWN_RT_BIN";
    const cm = canonicalizeAndroidShortAlias(m);
    if (isOwnAppUsrPath(m, ownPkgs) && (!/\s/.test(m) || /\/files\/usr\/share\//i.test(cm)) && isOwnUsrReadOrEnvSafeInCommand(raw, m, ownPkgs)) return "OWN_USR";
    if (!ANDROID_INTERNAL_NORM_RE.test(cm) && safeWsRoots.some((w) => cm === w || cm.startsWith(`${w}/`))) return "OWN_WS";
    return m;
  };
  const ANDROID_DATA_TOKEN_RE = /\/data\/(?:user\/\d+|data)\/[^\s"'`;|&<>(),:=\\]+/g;
  const ANDROID_DATA_QUOTED_RE = /(?<=')\/data\/(?:user\/\d+|data)\/[^'`\\\r\n;|<>():]+(?=')|(?<=")\/data\/(?:user\/\d+|data)\/[^"`\\\r\n;|<>():]+(?=")/g;
  const maskAndroidInText = (t) => t.replace(ANDROID_DATA_QUOTED_RE, (m) => { const r = maskAndroidPath(m); return r !== m ? r : m.replace(ANDROID_DATA_TOKEN_RE, maskAndroidPath); }).replace(ANDROID_DATA_TOKEN_RE, maskAndroidPath);
  const spaceWsRes = safeWsRoots
    .filter((w) => /\s/.test(w))
    .sort((a, b) => b.length - a.length)
    .map((w) => new RegExp(`${w.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}(?:/[^"'\\x60;|&<>()\\r\\n]*)?`, "g"));
  const maskSpaceWs = (s) => {
    let cur = s;
    for (let pass = 0; pass < 32; pass++) {
      let next = cur;
      for (const re of spaceWsRes) {
        next = next.replace(re, (m) => {
          const cut = m.search(/\s+(?:\/|~|\.\.?\/|\$|\.|--?[A-Za-z][A-Za-z0-9_-]*=)/);
          const head = cut >= 0 ? m.slice(0, cut) : m, tail = cut >= 0 ? m.slice(cut) : "";
          if (isDotDot(head) || ANDROID_SENSITIVE_SEG_RE.test(head) || ANDROID_INTERNAL_NORM_RE.test(head) || ANDROID_INTERNAL_ANYWHERE_RE.test(head)) return m;
          return `OWN_WS${tail}`;
        });
      }
      if (next === cur) break;
      cur = next;
    }
    return cur;
  };
  const maskOwnSafe = (s) => {
    if (!ownPkgs.size && !safeWsRoots.length) return s;
    const trimmed = s.trim();
    if (!/[\n\r;()'`":]/.test(trimmed) && /^\/data\/(?:user\/\d+|data)\//.test(trimmed)) {
      const rep = maskAndroidPath(trimmed);
      if (rep !== trimmed) return rep;
    }
    return maskAndroidInText(maskSpaceWs(s));
  };
  const maskedViews = [...new Set(rawViews.map(maskOwnSafe))];
  for (const s of maskedViews) {
    if (PRIVATE_CREDS_RE.test(s) || ANDROID_INTERNAL_NORM_RE.test(s.trim()) || ANDROID_INTERNAL_ANYWHERE_RE.test(s)) return true;
    OTHER_PKG_PATH_RE.lastIndex = 0;
    for (let m; (m = OTHER_PKG_PATH_RE.exec(s)) !== null;) if (!ownPkgs.has(m[1].toLowerCase())) return true;
  }
  for (const r of forbiddenRoots || []) {
    if (!r || typeof r !== "string" || r.length <= 8) continue;
    const normR = canonicalizeShortAliasesInText(normShellPathToken(r.replace(/\\/g, "/")).replace(/\/+$/, ""));
    const normAliases = expandAndroidDataAliases(normR), aliasR = normAliases.find((a) => a !== normR) || "";
    const maskable = isOwnTmpAncestor(normR, ownPkgs) || safeWsRoots.some((w) => normAliases.some((na) => w !== na && w.startsWith(`${na}/`)));
    for (const s of maskable ? maskedViews : rawViews) {
      if (s.includes(r) || (normR.length > 8 && s.includes(normR)) || (aliasR.length > 8 && s.includes(aliasR))) return true;
    }
  }
  return false;
}

// ── 3. 统一双向审批分发器 ────────────────────────────────────────────

export function makeApprovalDispatcher({
  shard, boundEpoch, evState, cwd, addDirs = [], forbiddenRoots = [],
  allowedTools = [], disallowedTools = [], mcpServers = null, getPermMode, getNoGuardBypass = null, run, askPermission,
  missingDiffWaitMs = 200, isKnownThread = null, getActiveTurnId = null, isTurnTerminated = null, isTurnCompleted = null, yoloCtrl = undefined,
}) {
  const isYoloCtrl = isYoloCtrlActive(yoloCtrl);
  const tracker = createApprovalStatsTracker(log, evState);
  const deviceMcpServers = new Set(), screenOrDeviceMcpServers = new Set();
  if (mcpServers && typeof mcpServers === "object") {
    for (const [name, cfg] of Object.entries(mcpServers)) {
      const low = String(name).trim().toLowerCase();
      if (isDeviceMcpServerConfig(name, cfg)) deviceMcpServers.add(low);
      if (isProtectedDeviceOrScreenMcp(name, cfg)) screenOrDeviceMcpServers.add(low);
    }
  }
  const PERM_RANK = new Map([
    ["bypassPermissions", 4],
    ["auto", 3],
    ["acceptEdits", 2],
    ["default", 1],
    ["dontAsk", 0],
    ["plan", 0],
  ]);
  const permRank = (m) => PERM_RANK.get(m) ?? 1;
  const isDowngraded = (prev, next) => permRank(next) < permRank(prev) || (next !== prev && permRank(next) === 0);
  const askWithEpoch = async (payload, requestId = null) => {
    if (typeof askPermission !== "function" || shard.epoch !== boundEpoch || run?.aborted || run?.ended) return null;
    const startPolicyEpoch = Number(run?._policyEpoch || 0);
    const startMode = getPermMode();
    shard.pendingApprovalCount++;
    try {
      const dec = await askPermission({ ...payload, serverEpoch: boundEpoch, ...(requestId != null ? { requestId: String(requestId) } : {}) });
      if (shard.epoch !== boundEpoch || run?.aborted || run?.ended) return null;
      if (Number(run?._policyEpoch || 0) !== startPolicyEpoch || isDowngraded(startMode, getPermMode())) return null;
      return dec;
    } finally {
      shard.pendingApprovalCount = Math.max(0, shard.pendingApprovalCount - 1);
    }
  };

  // 交互式 bypass 下补丁/读权限采用黑名单路径校验；非 bypass 维持严格工作区白名单
  const verifyPatchOrBypassTarget = (target, allowBypassExtra, { requireAbs = false } = {}) => {
    const rawT = typeof target === "string" ? target.trim().replace(/\\/g, "/") : "";
    if ((allowBypassExtra || requireAbs) && (!rawT || rawT.startsWith("~") || rawT.includes("$") || (requireAbs && !rawT.startsWith("/")))) {
      return { ok: false, reason: "INVALID_OR_UNEXPANDED_PATH" };
    }
    const effForb = allowBypassExtra ? filterLeafForbiddenRoots(forbiddenRoots, resolveOwnPkgs({ cwd, addDirs })) : forbiddenRoots;
    const check = verifyAuthorizedPatchTarget(target, cwd, addDirs, effForb);
    if (check.ok || !allowBypassExtra || HARD_PATCH_FAIL_RE.test(String(check.reason || ""))) return check;
    return verifyBypassPathTarget(target, { cwd, addDirs, forbiddenRoots, isRead: false, requireAbs });
  };
  const verifyBypassReadTarget = (target) => verifyBypassPathTarget(target, { cwd, addDirs, forbiddenRoots, isRead: true, requireAbs: true });

  const HANDLERS = new Map([
    ["item/commandExecution/requestApproval", decideCommandApproval],
    ["item/fileChange/requestApproval", decidePatchApproval],
    ["item/mcpToolCall/requestApproval", decideMcpToolApproval],
    ["item/tool/requestUserInput", decideUserInputApproval],
    ["mcpServer/elicitation/request", decideElicitationApproval],
    ["item/permissions/requestApproval", decidePermissionsApproval],
  ]);

  return async (method, params, requestId = null) => {
    const startedAt = Date.now();
    const initialMode = getPermMode();
    const initialPolicyEpoch = Number(run?._policyEpoch || 0);
    const reqKey = requestId != null ? String(requestId) : "";
    const reqThreadId = params?.threadId != null && String(params.threadId) !== "" ? String(params.threadId) : "";
    const reqTurnId = params?.turnId != null && String(params.turnId) !== "" ? String(params.turnId) : "";
    const mode = initialMode;
    const denyResultFor = () => {
      if (method === "item/tool/requestUserInput") return { answers: {}, cancelled: true };
      if (method === "mcpServer/elicitation/request") return { action: "decline" };
      if (method === "item/permissions/requestApproval") return { permissions: {} };
      return { decision: "decline" };
    };
    const isAllowResponse = (res, outcome) => (
      outcome === "auto_allow" || outcome === "prompt_allow"
      || res?.decision === "accept" || res?.action === "accept"
      || (method === "item/permissions/requestApproval" && res?.permissions && Object.keys(res.permissions).length > 0)
      || (method === "item/tool/requestUserInput" && res && !res.cancelled)
    );
    const commitDenyReason = () => {
      if (shard.epoch !== boundEpoch) return "epoch_mismatch";
      if (run?.ended || run?.aborted) return "run_ended";
      if (typeof isTurnTerminated === "function" && isTurnTerminated()) return "turn_terminated";
      if (reqKey && run?._codexResolvedReqIds?.has?.(reqKey)) return "request_resolved";
      if (Number(run?._policyEpoch || 0) !== initialPolicyEpoch) return "policy_epoch_changed";
      const liveMode = getPermMode();
      if (isDowngraded(initialMode, liveMode)) return liveMode === "plan" ? "plan_mode" : "mode_downgraded";
      if (reqThreadId && evState?.threadId) {
        const threadOk = typeof isKnownThread === "function" ? isKnownThread(reqThreadId) : (reqThreadId === evState.threadId);
        if (!threadOk) return "thread_mismatch";
      }
      if (reqTurnId) {
        const effTid = reqThreadId || evState?.threadId || "";
        if (typeof isTurnCompleted === "function" && isTurnCompleted(effTid, reqTurnId)) return "turn_completed";
        const expectedTurn = typeof getActiveTurnId === "function"
          ? String(getActiveTurnId(effTid) || "")
          : (!reqThreadId || !evState?.threadId || reqThreadId === evState.threadId ? String(evState?.turnId || "") : "");
        if (expectedTurn && reqTurnId !== expectedTurn) return "turn_mismatch";
      }
      if (method === "item/fileChange/requestApproval" && isFileChangeTombstoned(params, evState)) return "item_completed";
      return "";
    };
    const finish = (res, outcome, reason, key = "") => {
      let finalRes = res, finalOutcome = outcome, finalReason = reason;
      if (!finalRes || typeof finalRes !== "object" || Array.isArray(finalRes)) {
        finalRes = denyResultFor();
        finalOutcome = "deny";
        finalReason = finalReason || "invalid_decision_response";
      } else if (isAllowResponse(finalRes, finalOutcome)) {
        const denied = commitDenyReason();
        if (denied) { finalRes = denyResultFor(); finalOutcome = "deny"; finalReason = denied; }
      }
      tracker.record({ method: String(method || "unknown"), mode: getPermMode(), key, outcome: finalOutcome, reason: finalReason, startedAt });
      if (run?.peer && finalOutcome === "deny") {
        recordPeerDenied(run, {
          callId: String(params?.itemId || reqKey || ""),
          tool: peerToolCatForMethod(method),
          reason: finalReason || "policy_denied",
        });
      }
      return finalRes;
    };

    const entryDeny = commitDenyReason();
    let decision;
    if (entryDeny) {
      decision = { kind: "deny", response: denyResultFor(), outcome: "deny", reason: entryDeny };
    } else {
      const handler = HANDLERS.get(method);
      if (typeof handler !== "function") {
        log(`[codex-turn] 拒绝未识别的审批请求: ${String(method || "unknown").slice(0, 120)}`);
        decision = { kind: "deny", response: { decision: "decline" }, outcome: "deny", reason: "unrecognized_method" };
      } else {
        const isBypass = mode === "bypassPermissions";
        const isDontAsk = mode === "dontAsk";
        const isNonInteractive = Boolean(run?.unattended || run?.sched || (run?.auto && run.auto !== "bg"));
        const isYoloCtrlBypass = Boolean(isYoloCtrl && isBypass && !isNonInteractive);
        const isNoGuardNow = (m) => Boolean(!isNonInteractive && typeof askPermission === "function" && m === "bypassPermissions" && typeof getNoGuardBypass === "function" && getNoGuardBypass());
        const hasAllowedList = Array.isArray(allowedTools) && allowedTools.length > 0;
        const ctx = {
          method, params, requestId, mode, cwd, addDirs, forbiddenRoots,
          allowedTools, disallowedTools, hasAllowedList,
          isBypass, isDontAsk, isNonInteractive, isYoloCtrl, isYoloCtrlBypass,
          isNoGuard: isNoGuardNow(mode), isNoGuardNow, getPermMode,
          hasAskPermission: typeof askPermission === "function",
          evState, missingDiffWaitMs,
          deviceMcpServers, screenOrDeviceMcpServers,
          askWithEpoch, getCommitDenyReason: commitDenyReason,
          targetsPrivateCreds, verifyPatchOrBypassTarget, verifyBypassReadTarget,
          peerPolicy: run?.peer?.policy || null,
        };
        decision = await handler(ctx);
        if (decision?.kind === "ask") {
          const dec = await askWithEpoch(decision.promptPayload, requestId);
          const resolved = decision.onDecision(dec);
          decision = { ...resolved, key: resolved.key ?? decision.key ?? "" };
        }
      }
    }
    return finish(decision?.response, decision?.outcome, decision?.reason, decision?.key || "");
  };
}
