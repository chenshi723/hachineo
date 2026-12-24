// ─────────────────────────────────────────────────────────────────────
//  codex-yolo-ctrl.mjs —— 敏感设备/屏幕防线与受控放行审批辅助（L1）
//
//  职责：
//    · 统一识别 device / droidhand / shizuku / 屏幕操控 / 无障碍 / 剪贴板 MCP 与工具
//    · 提供 ApplyPatch 作用域禁用规则、权限请求白名单过滤与 Bash 直调设备 CLI 拦截
// ─────────────────────────────────────────────────────────────────────
import fs from "node:fs";
import path from "node:path";
import { collectShellSegments, findShellCommandOperand } from "./codex-guard-shell.mjs";
import { expandAndroidDataAliases } from "./codex-guard-rules.mjs";
import { isDeviceMcpServerConfig } from "./codex-guard-bypass-redline.mjs";

const PROT_SERVER_SUBSTR_RE = /(?:droidhand|shizuku|uiautomator|ui[-_\s]?automator|accessibility|a11y|clipboard|scrcpy|screen[-_\s]?control|android[-_\s]?ui|phone[-_\s]?control|termux[-_\s]?api)/i;
const PROT_SERVER_WORD_CI_RE = /(?:^|[^a-z])(?:device|adb|rish)(?=$|[^a-z])/i;
const PROT_SERVER_CAMEL_RE = /(?:^|[a-z])(?:Device|Adb|Rish)(?=$|[^a-z])/;
const PROT_CFG_RE = /(?:device-mcp\.mjs|droidhand|CCAPP_PRIV_SOCK|\.priv\.sock|shizuku|uiautomator|accessibility|clipboard|scrcpy|(?:^|[\\/\s"'])(?:rish|adb)(?=$|[\\/\s"']))/i;
const PROT_TOOL_NORM_RE = /(?:^|_)(?:dh_(?:act|batch|observe|manage)|screen|screenshot|screencap|scrcpy|clipboard|shizuku|adb|rish|ui_automator|uiautomator|accessibility|a11y|input_(?:tap|swipe|text|key)|share_file|open_app|launch_app|app_list|device_status)(?:$|_)/;
const DIRECT_DEVICE_CLI_HEAD_RE = /^(?:droidhand(?:\.py)?|rish|shizuku|priv|adb|uiautomator|screencap|scrcpy|termux-clipboard-(?:get|set)|termux-open(?:-url)?|termux-notification|termux-share|termux-toast|termux-telephony-call|termux-sms-send)$/;
const DIRECT_DEVICE_AM_SUB_RE = /^(?:start|start-activity|startservice|start-service|start-foreground-service|broadcast|instrument|force-stop|kill|profile|dumpheap)$/;
const DIRECT_DEVICE_SCRIPT_RE = /(?:^|\/)(?:droidhand(?:-mcp)?(?:\.(?:py|mjs|js))?|droidhand_lib(?:\.[a-z0-9_]+)?|device-mcp\.mjs|rish)$/i;
const INLINE_DEVICE_CLI_RE = /(?:^|[^a-z0-9_.-])(?:droidhand(?:\.py|-mcp\.mjs)?|droidhand_lib(?:\.[a-z0-9_]+)?|device-mcp\.mjs|shizuku|priv|adb|rish|uiautomator|screencap|scrcpy|CCAPP_PRIV_SOCK|\.priv\.sock|termux-(?:clipboard-(?:get|set)|open(?:-url)?|notification|share|toast|telephony-call|sms-send)|am\s+(?:start(?:-activity|-service|-foreground-service)?|startservice|broadcast|instrument|force-stop|kill|profile|dumpheap)|input\s+(?:tap|swipe|text|keyevent|roll|draganddrop|motionevent|keyboard|touchscreen))(?=$|[^a-z0-9_.-])/i;
const SCRIPT_RUNNER_RE = /^(?:python3?(?:\.\d+)?|node|nodejs|bun|deno)$/;
const INLINE_SHELL_RUNNER_RE = /^(?:sh|bash|zsh|dash|ash|mksh|ksh|csh)$/;
const RAW_SOCKET_CLI_RE = /^(?:curl|nc|ncat|socat)$/;
const PRIV_SOCK_ARG_RE = /\.priv\.sock|CCAPP_PRIV_SOCK/i;
const ALLOWED_PERM_KEYS = new Set(["fileSystem", "file_system", "network"]);

/** 开源版生产环境始终关闭受控放行覆写，仅在 CCAPP_TEST=1 单测中允许显式覆盖演练分发路径 */
export function isYoloCtrlActive(testOverride = undefined) {
  return process.env.CCAPP_TEST === "1" && testOverride === true;
}

/** 识别一切设备/Shizuku/屏幕操控/DroidHand/无障碍/剪贴板 MCP 服务器（供 buildSafeConfigToml 与审批分发共用） */
export function isProtectedDeviceOrScreenMcp(name, cfg = null) {
  if (isDeviceMcpServerConfig(name, cfg)) return true;
  const rawName = String(name || "").trim();
  const stripped = rawName.replace(/^mcp__/i, "");
  if (PROT_SERVER_SUBSTR_RE.test(stripped) || PROT_SERVER_WORD_CI_RE.test(stripped) || PROT_SERVER_CAMEL_RE.test(stripped)) return true;
  if (!cfg || typeof cfg !== "object") return false;
  const parts = [cfg.command, cfg.url, cfg.cwd, ...(Array.isArray(cfg.args) ? cfg.args : [])];
  if (parts.some((p) => typeof p === "string" && PROT_CFG_RE.test(p))) return true;
  const envVars = cfg.envVars || cfg.env_vars;
  if (Array.isArray(envVars) && envVars.some((k) => PROT_CFG_RE.test(String(k || "")))) return true;
  if (Array.isArray(cfg.env)) {
    if (cfg.env.some((e) => PROT_CFG_RE.test(String(e?.name || "")) || PROT_CFG_RE.test(String(e?.value || "")))) return true;
  } else if (cfg.env && typeof cfg.env === "object") {
    for (const [k, v] of Object.entries(cfg.env)) {
      if (PROT_CFG_RE.test(String(k)) || PROT_CFG_RE.test(String(v ?? ""))) return true;
    }
  }
  return false;
}

/** 归一化并识别敏感设备/屏幕操控/剪贴板/Shizuku MCP 工具名（兼容驼峰、连字符与 mcp__srv__ 前缀） */
export function isProtectedDeviceOrScreenTool(tool) {
  const raw = String(tool || "").trim();
  if (!raw) return false;
  const stripped = raw.replace(/^mcp__.+?__/i, "");
  const norm = stripped
    .replace(/([a-z0-9])([A-Z])/g, "$1_$2")
    .replace(/[-\s.:/]+/g, "_")
    .toLowerCase();
  return PROT_TOOL_NORM_RE.test(norm);
}

/** 强管控放行与无守卫模式共用的受保护设备/屏幕 MCP 判定 */
export function isProtectedMcpCall(server, tool, isDeviceServer, screenOrDeviceSet) {
  const rawSrv = String(server || "").trim().toLowerCase();
  const normSrv = rawSrv.replace(/^mcp__/, "");
  return Boolean(
    isDeviceServer
    || screenOrDeviceSet?.has(rawSrv)
    || screenOrDeviceSet?.has(normSrv)
    || isProtectedDeviceOrScreenMcp(server)
    || isProtectedDeviceOrScreenTool(tool),
  );
}

/** 强管控放行版硬拒类别（灾难破坏、混淆嵌套、非法命令、远端管道执行） */
export function isYoloCtrlHardDenyGuard(guard) {
  return Boolean(
    guard?.decision === "deny"
    && (guard.cat === "codex:hard_deny" || guard.cat === "codex:obfuscation" || guard.cat === "codex:invalid" || guard.cat === "codex:rce"),
  );
}

/** 强管控放行 / 无守卫模式下统一判定 MCP 调用：非交互一律拒绝；无守卫交互式零弹窗直通（含设备/屏幕 MCP）；强管控放行（无守卫关）下受保护设备/屏幕 MCP 逐次人工确认 */
export async function decideBypassOrYoloMcp({
  server, tool, mcpToolName, toolCallId, input, requestId, isDeviceServer, screenOrDeviceSet,
  isNoGuard = false, isNonInteractive = false, isDontAsk = false, askWithEpoch,
}) {
  if (isNonInteractive || isDontAsk) {
    const why = isProtectedMcpCall(server, tool, isDeviceServer, screenOrDeviceSet) ? "device:control" : "noninteractive";
    return { allow: false, session: false, prompted: false, reason: why };
  }
  if (isNoGuard) {
    return { allow: true, session: false, prompted: false, reason: "no_guard_bypass" };
  }
  if (isProtectedMcpCall(server, tool, isDeviceServer, screenOrDeviceSet)) {
    const dec = await askWithEpoch({
      tool: mcpToolName, rawName: tool, kind: "mcp", toolCallId, input,
      guard: { cat: "device:control", what: `${server}/${tool}`.slice(0, 80), risk: "high" },
      hasAlways: false, isHumanCheckpoint: true,
    }, requestId);
    return { allow: dec?.behavior === "allow", session: false, prompted: true, reason: "device:control" };
  }
  return { allow: true, session: false, prompted: false, reason: "yolo_ctrl_bypass" };
}

/** 统一命令行裁决：交互式无守卫放行零弹窗直通（覆盖硬拒/设备 CLI/humanCommand）；无守卫关闭时强管控保留硬拒与设备 CLI/humanCommand 人工确认 */
export async function decideBypassOrYoloCommand({
  guard, isHuman = false, cmd = "", unwrappedCmd = "", wsText = "", rawCmd = "", cmdCwd = "",
  params = null, requestId = null, isNoGuard = false, isYoloCtrlBypass = false,
  isNonInteractive = false, isDontAsk = false, askWithEpoch, toPermissionGuard, redactSecrets, log,
}) {
  if (isNoGuard && !isNonInteractive && !isDontAsk) {
    return { decision: "accept", outcome: "auto_allow", reason: "no_guard_bypass" };
  }
  const isDeviceCli = isDirectDeviceCliInvocation(cmd)
    || Boolean(unwrappedCmd && isDirectDeviceCliInvocation(unwrappedCmd))
    || Boolean(wsText && isDirectDeviceCliInvocation(wsText));
  if (isYoloCtrlBypass && isYoloCtrlHardDenyGuard(guard)) {
    log?.(`[codex-turn] 强管控放行版硬拦截高危指令 (${guard.cat}): ${redactSecrets(rawCmd).replace(/\s+/g, " ").slice(0, 120)}`);
    return { decision: "decline", outcome: "deny", reason: guard.cat };
  }
  if (isDeviceCli || ((isNoGuard || isYoloCtrlBypass) && isHuman)) {
    const whyCat = isDeviceCli ? "device:control" : "human_checkpoint";
    if (isNonInteractive || isDontAsk) {
      return { decision: "decline", outcome: "deny", reason: whyCat };
    }
    const dec = await askWithEpoch({
      tool: "Bash", kind: "execute", toolCallId: String(params?.itemId || ""),
      input: { command: rawCmd, cwd: cmdCwd, reason: params?.reason || (isDeviceCli ? "涉及设备/屏幕/Shizuku 控制命令行" : "需人工确认的命令") },
      guard: isDeviceCli ? { cat: "device:control", what: rawCmd.slice(0, 80), risk: "high" } : toPermissionGuard(guard),
      isHumanCheckpoint: true, hasAlways: false,
    }, requestId);
    return dec?.behavior === "allow"
      ? { decision: "accept", outcome: "prompt_allow", reason: whyCat }
      : { decision: "decline", outcome: "prompt_decline", reason: whyCat };
  }
  if (isNonInteractive || isDontAsk) return null;
  if (isYoloCtrlBypass) return { decision: "accept", outcome: "auto_allow", reason: "yolo_ctrl_bypass" };
  return null;
}

/** 强管控模式下校验 ApplyPatch 作用域禁用规则（覆盖 path/filePath/movePath 与相对/规范/Android 别名展开） */
export function isYoloCtrlDisallowedPatch(changes, { cwd = "", disallowedTools = [], matchCodexToolRule } = {}) {
  if (!Array.isArray(disallowedTools) || !disallowedTools.length || typeof matchCodexToolRule !== "function") return false;
  const normCwd = String(cwd || "").trim().replace(/\\/g, "/").replace(/\/+$/, "");
  const cwdBases = new Set(normCwd ? expandAndroidDataAliases(normCwd) : []);
  if (normCwd) {
    try {
      const realCwd = fs.realpathSync.native(normCwd).replace(/\\/g, "/").replace(/\/+$/, "");
      for (const a of expandAndroidDataAliases(realCwd)) cwdBases.add(a);
    } catch { /* 目录尚未创建时回落词法 cwd */ }
  }
  for (const ch of Array.isArray(changes) ? changes : []) {
    const targets = [...new Set([
      ch?.path, ch?.filePath, ch?.kind?.movePath, ch?.kind?.move_path, ch?.movePath, ch?.move_path,
    ].filter((x) => typeof x === "string" && x.trim().length > 0))];
    for (const rawT of targets) {
      const cleaned = rawT.trim().replace(/\\/g, "/");
      const resolved = normCwd && !path.isAbsolute(cleaned) ? path.resolve(normCwd, cleaned).replace(/\\/g, "/") : cleaned;
      let canonical = resolved;
      try { canonical = fs.realpathSync.native(resolved).replace(/\\/g, "/"); } catch { /* 目标尚未落盘 */ }
      const cands = new Set();
      for (const p of [cleaned, resolved, canonical, ...expandAndroidDataAliases(resolved), ...expandAndroidDataAliases(canonical)]) {
        if (!p) continue;
        cands.add(p);
        if (p.startsWith("./")) cands.add(p.slice(2));
        for (const base of cwdBases) {
          if (p === base || p.startsWith(`${base}/`)) {
            const rel = p.slice(base.length).replace(/^\/+/, "");
            if (rel) { cands.add(rel); cands.add(`./${rel}`); }
          }
        }
      }
      if ([...cands].some((fp) => matchCodexToolRule("ApplyPatch", "edit", disallowedTools, { filePath: fp }))) {
        return rawT;
      }
    }
  }
  return false;
}

/** 过滤 item/permissions/requestApproval 载荷：拒绝数组与未识别顶层键 */
export function sanitizeYoloPermissions(params) {
  const src = params?.permissions;
  if (!src || typeof src !== "object" || Array.isArray(src)) return null;
  const out = {};
  for (const [k, v] of Object.entries(src)) {
    if (!ALLOWED_PERM_KEYS.has(k)) return null;
    out[k] = v;
  }
  return out;
}

/** 识别经 Bash 直接执行 DroidHand / device-mcp / Shizuku(rish) / adb / 截屏注入 / 私有套接字 CLI（含内联脚本，不误伤 bash -c 内 cat/rg/grep 读源码） */
export function isDirectDeviceCliInvocation(rawCmd, depth = 0) {
  const s = String(rawCmd || "").trim();
  if (!s) return false;
  for (const { headBase, args } of collectShellSegments(s)) {
    if (!headBase) continue;
    if (headBase === "__depth_overflow__") return true;
    if (DIRECT_DEVICE_CLI_HEAD_RE.test(headBase) || DIRECT_DEVICE_SCRIPT_RE.test(headBase)) return true;
    if (headBase === "am" && args.length > 0 && DIRECT_DEVICE_AM_SUB_RE.test(String(args[0] || "").toLowerCase())) {
      return true;
    }
    if (headBase === "input" && args.length > 0 && /^(?:tap|swipe|text|keyevent|roll|draganddrop|motionevent|keyboard|touchscreen)$/.test(String(args[0] || "").toLowerCase())) {
      return true;
    }
    if (RAW_SOCKET_CLI_RE.test(headBase)) {
      if (args.some((a) => PRIV_SOCK_ARG_RE.test(String(a || "")))) return true;
      continue;
    }
    if (INLINE_SHELL_RUNNER_RE.test(headBase)) {
      const opIdx = findShellCommandOperand(args, 0);
      if (opIdx >= 0) {
        if (depth >= 3 || isDirectDeviceCliInvocation(args[opIdx], depth + 1)) return true;
        continue;
      }
      let k = 0;
      while (k < args.length) {
        const a = args[k];
        if (a === "--" || a === "-") { k++; break; }
        if (a === "-o" || a === "+o" || a === "-O" || a === "+O" || a === "--rcfile" || a === "--init-file") { k += 2; continue; }
        if (/^[+-][A-Za-z0-9]+$/.test(a)) { k += /[oO]$/.test(a) ? 2 : 1; continue; }
        if (a.startsWith("--")) { k++; continue; }
        break;
      }
      if (k < args.length && DIRECT_DEVICE_SCRIPT_RE.test(String(args[k]).replace(/\\/g, "/"))) return true;
      continue;
    }
    if (SCRIPT_RUNNER_RE.test(headBase)) {
      for (let i = 0; i < args.length; i++) {
        const a = args[i];
        if (!a) continue;
        if (a === "-c" || a === "-e" || a === "--eval") {
          const code = i + 1 < args.length ? String(args[i + 1] || "") : "";
          if (code && INLINE_DEVICE_CLI_RE.test(code)) return true;
          break;
        }
        if (a.startsWith("--eval=")) {
          if (INLINE_DEVICE_CLI_RE.test(a.slice(7))) return true;
          break;
        }
        if (a === "-m" && i + 1 < args.length) {
          if (DIRECT_DEVICE_SCRIPT_RE.test(String(args[i + 1]).replace(/\\/g, "/"))) return true;
          break;
        }
        if (a.startsWith("-")) continue;
        if (DIRECT_DEVICE_SCRIPT_RE.test(a.replace(/\\/g, "/"))) return true;
        break;
      }
    }
  }
  return false;
}
