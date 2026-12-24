// R-147：Gateway ↔ Android 路由与动作双向契约校验（含 §2.1 例外台账、主机操作子集与正反例）
// 1) 自动从 gateway/server.mjs 接线的所有 gateway/gw/*.mjs 路由处理器提取归一化 (method, template)；
// 2) 自动从 android/java/ha/chi/neo/** 提取全部客户端与宿主请求 (method, template)、动态动作白名单与容器虚拟路径；
// 3) 双向对账：缺失对端、错 HTTP 方法、漏登记动态后缀、未登记虚拟路径、未识别/未归属表达式、陈旧例外一律失败；
// 4) 按 FINAL-ROADMAP §2.1 核验 6 分派前缀、15 动态动作、4+N 非直调例外与反向差集（/api/document、GET /api/git/identity）；
// 5) 单验主机操作子集（devside.mjs 4 GET + 23 POST = 27 ⊆ Priv.java 42 case；device-mcp 13 工具 == DeviceTools 13）。
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, "../..");

// ── 词法注释剥离与括号配平（正确跳过字符串 / 字符字面量 / JS 正则与模板插值）──

const JS_REGEX_BEFORE_KW = new Set([
  "return", "throw", "case", "delete", "void", "typeof", "in", "instanceof", "new", "of", "await", "yield", "else", "do",
]);

function skipJsRegex(src, start) {
  let i = start + 1, inClass = false;
  while (i < src.length) {
    const c = src[i];
    if (c === "\\") { i += (i + 1 < src.length && src[i + 1] !== "\n") ? 2 : 1; continue; }
    if (c === "[" && !inClass) { inClass = true; i++; continue; }
    if (c === "]" && inClass) { inClass = false; i++; continue; }
    if (c === "/" && !inClass) { i++; break; }
    if (c === "\n") break;
    i++;
  }
  while (i < src.length && /[a-zA-Z]/.test(src[i])) i++;
  return i;
}

function isJsRegexStart(src, slashIdx) {
  let j = slashIdx - 1;
  while (j >= 0 && (src[j] === " " || src[j] === "\t" || src[j] === "\r" || src[j] === "\n")) j--;
  if (j < 0) return true;
  const prev = src[j];
  if ("([{:;,=!?&|+-*%^~<>".includes(prev)) return true;
  if (/[A-Za-z0-9_$]/.test(prev)) {
    let k = j;
    while (k >= 0 && /[A-Za-z0-9_$]/.test(src[k])) k--;
    const word = src.slice(k + 1, j + 1);
    return JS_REGEX_BEFORE_KW.has(word);
  }
  return false;
}

function stripCommentsPreserveStrings(src, { isJs = false } = {}) {
  let out = "";
  const tplStack = [];
  for (let i = 0; i < src.length; ) {
    const c = src[i], d = src[i + 1];
    if (c === "/" && d === "/") {
      while (i < src.length && src[i] !== "\n") { out += " "; i++; }
      continue;
    }
    if (c === "/" && d === "*") {
      out += "  "; i += 2;
      while (i < src.length && !(src[i] === "*" && src[i + 1] === "/")) {
        out += src[i] === "\n" ? "\n" : " ";
        i++;
      }
      if (i < src.length) { out += "  "; i += 2; }
      continue;
    }
    if (isJs && c === "/" && isJsRegexStart(out, out.length)) {
      const end = skipJsRegex(src, i);
      out += src.slice(i, end);
      i = end;
      continue;
    }
    if (!isJs && c === '"' && src[i + 1] === '"' && src[i + 2] === '"') {
      out += '"""'; i += 3;
      while (i < src.length && !(src[i] === '"' && src[i + 1] === '"' && src[i + 2] === '"')) {
        if (src[i] === "\\") { out += src[i] + (src[i + 1] || ""); i += 2; continue; }
        out += src[i++];
      }
      if (i < src.length) { out += '"""'; i += 3; }
      continue;
    }
    if (c === '"' || c === "'") {
      const q = c;
      out += q; i++;
      while (i < src.length && src[i] !== q) {
        if (src[i] === "\\") { out += src[i] + (src[i + 1] || ""); i += 2; continue; }
        out += src[i++];
      }
      if (i < src.length) out += src[i++];
      continue;
    }
    if (isJs && c === "`") {
      out += "`"; i++;
      while (i < src.length) {
        if (src[i] === "\\") { out += src[i] + (src[i + 1] || ""); i += 2; continue; }
        if (src[i] === "`") { out += "`"; i++; break; }
        if (src[i] === "$" && src[i + 1] === "{") { out += "${"; i += 2; tplStack.push(0); break; }
        out += src[i++];
      }
      continue;
    }
    if (isJs && tplStack.length > 0) {
      if (c === "{") { tplStack[tplStack.length - 1]++; out += c; i++; continue; }
      if (c === "}") {
        if (tplStack[tplStack.length - 1] === 0) {
          tplStack.pop();
          out += "}"; i++;
          while (i < src.length) {
            if (src[i] === "\\") { out += src[i] + (src[i + 1] || ""); i += 2; continue; }
            if (src[i] === "`") { out += "`"; i++; break; }
            if (src[i] === "$" && src[i + 1] === "{") { out += "${"; i += 2; tplStack.push(0); break; }
            out += src[i++];
          }
          continue;
        }
        tplStack[tplStack.length - 1]--;
      }
    }
    out += src[i++];
  }
  return out;
}

function extractBraceBlock(code, openIdx, { isJs = false } = {}) {
  if (openIdx < 0 || code[openIdx] !== "{") throw new Error("expected '{'");
  let depth = 0;
  const tplStack = [];
  for (let i = openIdx; i < code.length; i++) {
    const c = code[i];
    if (isJs && c === "/" && code[i + 1] !== "/" && code[i + 1] !== "*" && isJsRegexStart(code, i)) {
      i = skipJsRegex(code, i) - 1;
      continue;
    }
    if (c === '"' || c === "'") {
      const q = c; i++;
      while (i < code.length && code[i] !== q) {
        if (code[i] === "\\") i += 2;
        else i++;
      }
      continue;
    }
    if (isJs && c === "`") {
      i++;
      while (i < code.length) {
        if (code[i] === "\\") { i += 2; continue; }
        if (code[i] === "`") break;
        if (code[i] === "$" && code[i + 1] === "{") { tplStack.push(0); i++; break; }
        i++;
      }
      continue;
    }
    if (isJs && tplStack.length > 0) {
      if (c === "{") { tplStack[tplStack.length - 1]++; continue; }
      if (c === "}") {
        if (tplStack[tplStack.length - 1] === 0) {
          tplStack.pop();
          i++;
          while (i < code.length) {
            if (code[i] === "\\") { i += 2; continue; }
            if (code[i] === "`") break;
            if (code[i] === "$" && code[i + 1] === "{") { tplStack.push(0); i++; break; }
            i++;
          }
          continue;
        }
        tplStack[tplStack.length - 1]--;
        continue;
      }
    }
    if (c === "{") depth++;
    else if (c === "}") {
      depth--;
      if (depth === 0) return code.slice(openIdx, i + 1);
    }
  }
  throw new Error("unterminated brace block");
}

function extractParenContent(code, openIdx) {
  if (openIdx < 0 || code[openIdx] !== "(") throw new Error("expected '('");
  let depth = 0;
  for (let i = openIdx; i < code.length; i++) {
    const c = code[i];
    if (c === '"' || c === "'" || c === "`") {
      const q = c; i++;
      while (i < code.length && code[i] !== q) {
        if (code[i] === "\\") i += 2;
        else i++;
      }
      continue;
    }
    if (c === "(") depth++;
    else if (c === ")") {
      depth--;
      if (depth === 0) return { content: code.slice(openIdx + 1, i), endIdx: i };
    }
  }
  throw new Error("unterminated paren");
}

function splitTopLevelArgs(argStr) {
  const args = [];
  let cur = "", paren = 0, brace = 0, bracket = 0;
  for (let i = 0; i < argStr.length; i++) {
    const c = argStr[i];
    if (c === '"' || c === "'" || c === "`") {
      const q = c; cur += q; i++;
      while (i < argStr.length && argStr[i] !== q) {
        if (argStr[i] === "\\") { cur += argStr[i] + (argStr[i + 1] || ""); i += 2; continue; }
        cur += argStr[i++];
      }
      if (i < argStr.length) cur += argStr[i];
      continue;
    }
    if (c === "(") paren++;
    else if (c === ")") paren--;
    else if (c === "{") brace++;
    else if (c === "}") brace--;
    else if (c === "[") bracket++;
    else if (c === "]") bracket--;
    else if (c === "," && paren === 0 && brace === 0 && bracket === 0) {
      args.push(cur.trim());
      cur = "";
      continue;
    }
    cur += c;
  }
  if (cur.trim()) args.push(cur.trim());
  return args;
}

function stripQuery(p) {
  const q = p.indexOf("?");
  return q >= 0 ? p.slice(0, q) : p;
}

function routeKey(method, template) {
  return `${method.toUpperCase()} ${template}`;
}

function walkFiles(dir, ext, out = []) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walkFiles(full, ext, out);
    else if (entry.name.endsWith(ext)) out.push(full);
  }
  return out.sort();
}

function relPosix(abs) {
  return path.relative(REPO, abs).replace(/\\/g, "/");
}

// ── §2.1 结构化例外台账（按 FINAL-ROADMAP.md §2.1 & S2-09 建账）──────────────

/** 6 个分派族前缀（不要求前缀自身可单独请求，必须拥有具体子路由）。 */
const DISPATCH_FAMILY_PREFIXES = [
  { prefix: "/api/app", owner: "gateway/gw/devside.mjs", reason: "宿主操作分派族（/api/app/<op>）" },
  { prefix: "/api/arc", owner: "gateway/gw/archiver.mjs", reason: "归档操作分派族（/api/arc/<op>）" },
  { prefix: "/api/ext", owner: "gateway/gw/extensions.mjs", reason: "扩展/插件/技能/MCP 分派族（/api/ext/*）" },
  { prefix: "/api/native", owner: "gateway/gw/native.mjs", reason: "原生分页与增量事件分派族（/api/native/*）" },
  { prefix: "/api/pdf", owner: "gateway/gw/pdf-tools.mjs", reason: "PDF 工具箱分派族（/api/pdf/*）" },
  { prefix: "/api/queue", owner: "gateway/gw/queue.mjs", reason: "排队操作分派族（/api/queue/<act>）" },
];

/** §2.1 核实的 15 个动态动作拼接端点（必须双端精确重合，不得落入网关独有差集）。 */
const DYNAMIC_ACTION_ENDPOINTS_15 = [
  "POST /api/components/install",
  "POST /api/components/cancel",
  "POST /api/devkit/modules/install",
  "POST /api/devkit/modules/cancel",
  "POST /api/devkit/modules/remove",
  "POST /api/ext/mcp/enable",
  "POST /api/ext/mcp/disable",
  "POST /api/ext/mcp/forget",
  "POST /api/ext/mcp/remove",
  "POST /api/gh/login",
  "POST /api/gh/logout",
  "POST /api/gh/switch",
  "POST /api/gh/cancel",
  "GET /api/term/list",
  "POST /api/term/new",
];

const VALID_GW_ONLY_CATEGORIES = new Set([
  "verify_only",
  "compat_snapshot",
  "pending_native_chain",
  "retirement_candidate",
  "gateway_extra_action",
]);

const VALID_ANDROID_ONLY_CATEGORIES = new Set([
  "compat_404_fallback",
  "container_virtual_path",
]);

/** 网关已暴露但现役 Android 客户端未直接请求的端点台账（每项含分类、负责人、理由、复核条件）。 */
const GATEWAY_ONLY_EXCEPTIONS = [
  {
    method: "GET",
    template: "/api/bus/ping",
    category: "verify_only",
    owner: "gateway/gw/bus.mjs",
    reason: "仅验证消费者（verify/diff/driver_bus.mjs、verify/pbt/node/queue-bus-sched.pbt.mjs、formal/BusReplay.lean）用于事件总线保活与模型对账",
    reviewCondition: "verify/diff 与 verify/pbt 均下线或迁离 /api/bus/ping 后复核",
  },
  {
    method: "GET",
    template: "/api/state",
    category: "compat_snapshot",
    owner: "gateway/gw/bus.mjs",
    reason: "保留共享快照与兼容性（gateway/tests/sse-stall-catchup.test.mjs 消费）；原生端主走 /api/native/events hello 快照",
    reviewCondition: "确认无外部脚本或测试依赖直读 /api/state 且过 Q2 兼容窗口后再评",
  },
  {
    method: "POST",
    template: "/api/tamper/ack",
    category: "pending_native_chain",
    owner: "gateway/gw/bus.mjs + ui/shell",
    reason: "tamper.mjs 与 queue.mjs 仍在生产链产出待确认项，待按 §2.1 补齐原生显示/去重/确认/重连责任链，不直删",
    reviewCondition: "原生端接入 tamper 提示确认链后转为双端命中，或经正式退役审批后移除",
  },
  {
    method: "POST",
    template: "/api/ext/plugins/install",
    category: "retirement_candidate",
    owner: "gateway/gw/extensions.mjs",
    reason: "NativeExtClient.pluginAction 仅开放 enable/disable/uninstall；§2.1 唯一普通产品退役候选，须过 Q2 兼容窗口",
    reviewCondition: "按 R-158 / Q2 公告后满两稳定版且确认无外部插件安装工作流时移除",
  },
  {
    method: "POST",
    template: "/api/usage/csv",
    category: "retirement_candidate",
    owner: "gateway/gw/usage.mjs",
    reason: "§2.1 与 S2-19 单核动态 op；Android UsagePageView 当前走客户端本地导出 CSV，保留待确认无外部动态 op 消费者",
    reviewCondition: "按 R-158 / Q2 确认无外部消费者后决定退役",
  },
  {
    method: "POST",
    template: "/api/queue/edit",
    category: "gateway_extra_action",
    owner: "gateway/gw/queue.mjs",
    reason: "队列排期项编辑动作由网关 queue.mjs 提供并受 queue 测试回归守护，现役 Android NativeActionClient 仅开放 promote/remove/clear",
    reviewCondition: "原生队列面板接入就地编辑后转为双端命中，或按 R-158 / Q2 评估退役",
  },
  {
    method: "POST",
    template: "/api/term/:id/rename",
    category: "gateway_extra_action",
    owner: "gateway/gw/terminal.mjs",
    reason: "终端重命名动作由 terminal.mjs 路由提供，现役 Android TerminalGatewayClient 仅调用 list/new/stream/in/resize/kill",
    reviewCondition: "终端面板接入标签重命名后转为双端命中，或按 R-158 / Q2 评估退役",
  },
  {
    method: "POST",
    template: "/api/app/share_file",
    category: "gateway_extra_action",
    owner: "gateway/gw/devside.mjs",
    reason: "devside.mjs 31 个 /api/app/* 开放集之一（受 formal/AccessAuth.lean、review1101.test.mjs 与 Priv.java 守护）；现役原生分享改走 NativePathRouteHelper 本地拉取 /api/file 后交宿主 Share",
    reviewCondition: "保持与 AccessAuth.lean / devside.mjs 31 项契约同步，若未来按 Q2 退役需同步更新形式化模型与测试",
  },
  {
    method: "POST",
    template: "/api/app/private_backup",
    category: "gateway_extra_action",
    owner: "gateway/gw/devside.mjs + PrivateBackup.java",
    reason: "HachiNeo 加密私有数据备份与恢复的网关入口（受 private-backup.test.mjs 回归守护）；现役纯原生排障页 TroubleBackupCard 直接经 NativeHostBridge.requestPrivateBackup 唤起原生界面，密码与 SAF 句柄不经网关",
    reviewCondition: "保持与 Priv.java private_backup 门禁与 private-backup.test.mjs 同步",
  },
  {
    method: "POST",
    template: "/api/codex/provider/models",
    category: "gateway_extra_action",
    owner: "gateway/gw/codex-routes.mjs",
    reason: "Codex 自定义中转站 /v1/models 直连探测端点（受 codex-e2e-integration.test.mjs 守护）；Android CodexRelayCard 复用统一 ProviderFetchModelsHelper -> POST /api/providers/fetch-models",
    reviewCondition: "若 Android 端改为直调 /api/codex/provider/models 时移除本例外转为双端命中",
  },
  {
    method: "POST",
    template: "/api/ext/mcp/reload",
    category: "gateway_extra_action",
    owner: "gateway/gw/extensions.mjs",
    reason: "Codex MCP 配置手动热重载端点（增删改停用 MCP 已在服务端自动触发 reloadMcpServers，另保留显式触发入口并受 codex-ecosystem-extensions-ops.test.mjs 守护）",
    reviewCondition: "若 Android 扩展页新增显式「重载 MCP」按钮调用本路由时移除本例外转为双端命中",
  },
  {
    method: "GET",
    template: "/api/peer/proof",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-bridge.mjs",
    reason: "双端网关直连联动（Peer Bridge）入站挑战探活端点，仅由对端网关 peer-admin.mjs 直连调用（受 peer-bridge.test.mjs 守护），不由 Android UI 直接请求",
    reviewCondition: "若 Android 原生端接入直连联动管理或协议合并升级时复核",
  },
  {
    method: "GET",
    template: "/api/peer/health",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-bridge.mjs",
    reason: "双端网关直连联动入站最小健康视图，仅由对端网关经 HMAC 验签调用（受 peer-bridge.test.mjs 守护）",
    reviewCondition: "若 Android 原生端改为直读对端健康状态或协议调整时复核",
  },
  {
    method: "POST",
    template: "/api/peer/tasks",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-bridge.mjs",
    reason: "双端网关直连联动入站任务提交端点，仅接受对端网关 HMAC 请求（受 peer-bridge.test.mjs 守护）",
    reviewCondition: "若联动协议升级或下线时复核",
  },
  {
    method: "GET",
    template: "/api/peer/task",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-bridge.mjs",
    reason: "双端网关直连联动入站单任务状态与分页结果查询端点，仅接受对端网关 HMAC 请求（受 peer-bridge.test.mjs 守护）",
    reviewCondition: "若联动协议升级或下线时复核",
  },
  {
    method: "POST",
    template: "/api/peer/abort",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-bridge.mjs",
    reason: "双端网关直连联动入站任务取消端点，仅接受对端网关 HMAC 请求（受 peer-bridge.test.mjs 守护）",
    reviewCondition: "若联动协议升级或下线时复核",
  },
  {
    method: "GET",
    template: "/api/peer-admin/status",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-admin.mjs",
    reason: "双端联动本机管理状态查询端点，供独立 CLI cc-peer 经宿主凭据调用（受 peer-bridge.test.mjs 守护），原生设置页尚未接入",
    reviewCondition: "原生设置页接入双端联动管理面板后转为双端命中",
  },
  {
    method: "POST",
    template: "/api/peer-admin/init",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-admin.mjs",
    reason: "双端联动入站初始化端点，供独立 CLI cc-peer 经宿主凭据调用（严禁 AI 票据，受 peer-bridge.test.mjs 守护）",
    reviewCondition: "原生设置页接入双端联动管理面板后转为双端命中",
  },
  {
    method: "POST",
    template: "/api/peer-admin/rotate",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-admin.mjs",
    reason: "双端联动入站密钥轮换端点，供独立 CLI cc-peer 经宿主凭据调用（严禁 AI 票据，受 peer-bridge.test.mjs 守护）",
    reviewCondition: "原生设置页接入双端联动管理面板后转为双端命中",
  },
  {
    method: "POST",
    template: "/api/peer-admin/disable",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-admin.mjs",
    reason: "双端联动关闭入站/清理配对端点，供独立 CLI cc-peer 经宿主凭据调用（严禁 AI 票据，受 peer-bridge.test.mjs 守护）",
    reviewCondition: "原生设置页接入双端联动管理面板后转为双端命中",
  },
  {
    method: "POST",
    template: "/api/peer-admin/pair",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-admin.mjs",
    reason: "双端联动出站配对登记端点，供独立 CLI cc-peer 经宿主凭据调用（严禁 AI 票据，受 peer-bridge.test.mjs 守护）",
    reviewCondition: "原生设置页接入双端联动管理面板后转为双端命中",
  },
  {
    method: "POST",
    template: "/api/peer-admin/unpair",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-admin.mjs",
    reason: "双端联动出站解除配对端点，供独立 CLI cc-peer 经宿主凭据调用（严禁 AI 票据，受 peer-bridge.test.mjs 守护）",
    reviewCondition: "原生设置页接入双端联动管理面板后转为双端命中",
  },
  {
    method: "POST",
    template: "/api/peer-admin/call",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-admin.mjs",
    reason: "双端联动受控出站代理发起任务端点，供 cc-peer（宿主凭据或一次性 X-CC-Peer-Ticket）调用（受 peer-bridge.test.mjs 守护）",
    reviewCondition: "若原生端直接提供跨端对话按钮并调用本路由时转为双端命中",
  },
  {
    method: "GET",
    template: "/api/peer-admin/task",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-admin.mjs",
    reason: "双端联动受控出站代理查询任务端点，供 cc-peer 调用（受 peer-bridge.test.mjs 守护）",
    reviewCondition: "若原生端直接展示联动任务进度并调用本路由时转为双端命中",
  },
  {
    method: "POST",
    template: "/api/peer-admin/abort",
    category: "gateway_extra_action",
    owner: "gateway/gw/peer-admin.mjs",
    reason: "双端联动受控出站代理取消任务端点，供 cc-peer 调用（受 peer-bridge.test.mjs 守护）",
    reviewCondition: "若原生端直接提供取消联动任务按钮并调用本路由时转为双端命中",
  },
];

/** Android 侧声明/请求但网关不直接提供对应方法路由的例外台账。 */
const ANDROID_ONLY_EXCEPTIONS = [
  {
    method: "GET",
    template: "/api/git/identity",
    category: "compat_404_fallback",
    owner: "android/java/ha/chi/neo/ui/net/WorkspaceGitClient.java",
    reason: "§2.1 裁定：WorkspaceGitClient.fetchIdentity 在缺身份时 GET 遇 404 回退空表单，git.mjs 仅实现 POST 写入，保留回退不虚构读回",
    reviewCondition: "若网关后续新增 GET /api/git/identity 或客户端改为直接开空表单时同步移除本例外",
  },
  {
    method: "VIRTUAL",
    template: "/api/document",
    category: "container_virtual_path",
    owner: "android/java/ha/chi/neo/ui/web/DocumentToolPanel.java",
    reason: "§2.1 裁定：DocumentToolPanel 绑定当前文件的 ToolWebPane 容器拦截虚拟路径，绝不发往网关",
    reviewCondition: "仅当 DocumentToolPanel 变更虚拟拦截路径名时同步更新",
  },
];

// ── Gateway 路由自动提取器 ───────────────────────────────────────────────────

/** 从 gateway/server.mjs 解析 ROUTES 数组所依赖的全部网关路由模块（含一级本地路由委托）。 */
function discoverGatewayRouteFiles(rootDir) {
  const serverPath = path.join(rootDir, "gateway/server.mjs");
  const serverSrc = stripCommentsPreserveStrings(fs.readFileSync(serverPath, "utf8"), { isJs: true });
  const importMap = new Map();
  for (const m of serverSrc.matchAll(/import\s+\{([^}]+)\}\s+from\s+["'](\.\/gw\/[^"']+)["']/g)) {
    const modRel = "gateway/" + m[2].slice(2);
    for (const rawName of m[1].split(",")) {
      const clean = rawName.trim().split(/\s+as\s+/).pop().trim();
      if (clean) importMap.set(clean, modRel);
    }
  }
  for (const m of serverSrc.matchAll(/const\s+\{([^}]+)\}\s*=[^;]*?\bimport\(\s*["'](\.\/gw\/[^"']+)["']\s*\)/g)) {
    const modRel = "gateway/" + m[2].slice(2);
    for (const rawName of m[1].split(",")) {
      const clean = rawName.trim().split(/:\s*/).pop().trim();
      if (clean) importMap.set(clean, modRel);
    }
  }
  const routesMatch = /const\s+ROUTES\s*=\s*\[([^\]]+)\]/s.exec(serverSrc);
  assert.ok(routesMatch, "gateway/server.mjs 应定义 ROUTES 数组");
  const files = new Set();
  for (const item of routesMatch[1].split(",")) {
    const fnName = item.trim().replace(/\(.*$/, "").trim();
    if (!fnName) continue;
    const modRel = importMap.get(fnName);
    assert.ok(modRel, `gateway/server.mjs ROUTES 中的 ${fnName} 未匹配到 ./gw/* 导入`);
    files.add(modRel);
  }
  // 追踪路由模块内的本地路由委托（如 components.mjs → handleGh from "./gh-auth.mjs"）
  for (const rel of [...files]) {
    const src = stripCommentsPreserveStrings(fs.readFileSync(path.join(rootDir, rel), "utf8"), { isJs: true });
    for (const dm of src.matchAll(/import\s+\{([^}]+)\}\s+from\s+["'](\.\/[^"']+\.mjs)["']/g)) {
      if (/\b(handle|route)[A-Z]\w*/.test(dm[1])) {
        const depRel = path.posix.join(path.posix.dirname(rel), dm[2].slice(2));
        if (fs.existsSync(path.join(rootDir, depRel))) files.add(depRel);
      }
    }
  }
  return [...files].sort();
}

function extractRouteFunctions(cleanSrc) {
  const fns = [];
  const re = /(?:export\s+)?(?:async\s+)?function\s+((?:route|handle)[A-Z]\w*|commandRoutes)\s*\([^)]*\)\s*\{/g;
  for (const m of cleanSrc.matchAll(re)) {
    const openIdx = m.index + m[0].length - 1;
    const body = extractBraceBlock(cleanSrc, openIdx, { isJs: true });
    fns.push({ name: m[1], body, start: m.index, end: openIdx + body.length });
  }
  return fns;
}

/** 从单个网关模块源码提取路由（纯函数，可用于离线反例测试）。 */
export function extractGatewayRoutesFromCode(fileLabel, rawSrc) {
  const clean = stripCommentsPreserveStrings(rawSrc, { isJs: true });
  const routes = [];
  const prefixes = new Set();
  const unrecognized = [];
  const accountedLiterals = new Set();

  const addRoute = (method, template, via) => {
    const norm = stripQuery(template);
    routes.push({ method: method.toUpperCase(), template: norm, source: fileLabel, via });
  };

  const fns = extractRouteFunctions(clean);
  for (const fn of fns) {
    const body = fn.body;

    // 检测动态不可解析的路由拼接表达式：如 p.startsWith("/api/" + x)、p === `/api/${x}` 等
    for (const dyn of body.matchAll(/\bp\s*(?:===|!==|\.startsWith\s*\()\s*(?:["']\/api\/[^"']*["']\s*\+|`\/api\/[^`]*\$\{)/g)) {
      unrecognized.push({ source: fileLabel, fn: fn.name, expr: dyn[0].trim(), reason: "dynamic route expression in gateway handler" });
    }
    for (const dyn2 of body.matchAll(/\bp\s*\.match\s*\(\s*new\s+RegExp\s*\(/g)) {
      unrecognized.push({ source: fileLabel, fn: fn.name, expr: dyn2[0].trim(), reason: "dynamic RegExp route matcher in gateway handler" });
    }

    // 1. 记录顶层前缀门卫（用于分派族识别与未归属复查）
    for (const pm of body.matchAll(/p\.startsWith\(\s*["'](\/api\/[^"']+)["']\s*\)/g)) {
      prefixes.add(pm[1].replace(/\/$/, ""));
      accountedLiterals.add(pm[1]);
    }

    // 2. 精确方法 + 路径匹配：if (req.method === "M" && p === "/api/...") 或反向
    for (const m of body.matchAll(/req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*&&\s*p\s*===\s*["'](\/api\/[^"']+)["']/g)) {
      addRoute(m[1], m[2], "method&&path");
      accountedLiterals.add(m[2]);
    }
    for (const m of body.matchAll(/p\s*===\s*["'](\/api\/[^"']+)["']\s*&&\s*req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']/g)) {
      addRoute(m[2], m[1], "path&&method");
      accountedLiterals.add(m[1]);
    }
    // 复合多路径：req.method === "POST" && (p === "/api/a" || p === "/api/b")
    for (const m of body.matchAll(/req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*&&\s*\(([^)]+)\)/g)) {
      for (const pm of m[2].matchAll(/p\s*===\s*["'](\/api\/[^"']+)["']/g)) {
        addRoute(m[1], pm[1], "method&&(path||path)");
        accountedLiterals.add(pm[1]);
      }
    }
    // 负向门卫：if (p !== "/api/..." || req.method !== "GET") return NEXT;
    for (const m of body.matchAll(/if\s*\(\s*p\s*!==\s*["'](\/api\/[^"']+)["']\s*\|\|\s*req\.method\s*!==\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*\)\s*return\s+NEXT/g)) {
      addRoute(m[2], m[1], "guard-path-method");
      accountedLiterals.add(m[1]);
    }
    // 负向多路径门卫（commands.mjs）：if (req.method !== "POST" || (p !== "/api/a" && p !== "/api/b")) return NEXT;
    for (const m of body.matchAll(/if\s*\(\s*req\.method\s*!==\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*\|\|\s*\(([^)]+)\)\s*\)\s*return\s+NEXT/g)) {
      for (const pm of m[2].matchAll(/p\s*!==\s*["'](\/api\/[^"']+)["']/g)) {
        addRoute(m[1], pm[1], "guard-method-paths");
        accountedLiterals.add(pm[1]);
      }
    }

    // 3. 路径作用域块：if (p === "/api/...") { ... if (req.method === "M") ... }
    for (const m of body.matchAll(/if\s*\(\s*p\s*===\s*["'](\/api\/[^"']+)["']\s*\)\s*\{/g)) {
      const openIdx = m.index + m[0].length - 1;
      const block = extractBraceBlock(body, openIdx, { isJs: true });
      let found = 0;
      for (const mm of block.matchAll(/req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']/g)) {
        addRoute(mm[1], m[1], "path-block");
        found++;
      }
      // 块内负向方法检查：if (req.method !== "POST") return NEXT;
      for (const mm of block.matchAll(/req\.method\s*!==\s*["'](GET|POST|PUT|PATCH|DELETE)["']/g)) {
        addRoute(mm[1], m[1], "path-block-neg");
        found++;
      }
      if (found > 0) accountedLiterals.add(m[1]);
    }

    // 4. 函数级单路径门卫：if (p !== "/api/...") return NEXT; 之后直接判断 req.method === "M"
    const singlePathGuard = /if\s*\(\s*p\s*!==\s*["'](\/api\/[^"']+)["']\s*\)\s*return\s+NEXT/.exec(body);
    if (singlePathGuard) {
      const afterGuard = body.slice(singlePathGuard.index + singlePathGuard[0].length);
      for (const mm of afterGuard.matchAll(/req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']/g)) {
        addRoute(mm[1], singlePathGuard[1], "fn-path-guard");
        accountedLiterals.add(singlePathGuard[1]);
      }
    }

    // 5. 函数级方法门卫：if (req.method !== "POST") return ...; 之后的精确 p === "/api/..." 与对象表 { "/api/...": ... }[p]
    for (const mg of body.matchAll(/if\s*\(\s*req\.method\s*!==\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*\)\s*return\b/g)) {
      // 跳过已在 path-block 内部的局部方法门卫
      const before = body.slice(0, mg.index);
      let depth = 0;
      for (const ch of before) {
        if (ch === "{") depth++;
        else if (ch === "}") depth--;
      }
      if (depth !== 1) continue;
      const method = mg[1];
      const tail = body.slice(mg.index + mg[0].length);
      for (const pm of tail.matchAll(/if\s*\(\s*p\s*===\s*["'](\/api\/[^"']+)["']\s*\)/g)) {
        addRoute(method, pm[1], "method-guard+path");
        accountedLiterals.add(pm[1]);
      }
      // 对象分派表：{ "/api/gh/logout": ..., "/api/gh/switch": ... }[p]
      for (const om of tail.matchAll(/\{([^{}]*["']\/api\/[^}]+)\}\s*\[\s*p\s*\]/g)) {
        for (const km of om[1].matchAll(/["'](\/api\/[^"']+)["']\s*:/g)) {
          addRoute(method, km[1], "method-guard+map");
          accountedLiterals.add(km[1]);
        }
      }
    }

    // 6. 正则与参数化模板路由
    // 6a) 静态前缀 + 枚举后缀正则：p.match(/^\/api\/ext\/plugins\/(uninstall|enable|disable)$/)
    for (const rm of body.matchAll(/p\.match\(\s*\/\^\\\/api\\\/([a-z0-9_-]+(?:\\\/[a-z0-9_-]+)*)\\\/\(([a-z0-9_|]+)\)\$\/\s*\)/g)) {
      const base = "/api/" + rm[1].replace(/\\\//g, "/");
      const alts = rm[2].split("|");
      const after = body.slice(rm.index, rm.index + 240);
      const meth = /req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']/.exec(after);
      if (meth) {
        for (const alt of alts) addRoute(meth[1], `${base}/${alt}`, "regex-enum");
      } else {
        unrecognized.push({ source: fileLabel, fn: fn.name, expr: rm[0], reason: "regex enum route missing method" });
      }
    }

    // 6b) 字体文件模板：/^\/api\/fonts\/file\/([0-9a-f]{12})$/.exec(p)
    for (const rm of body.matchAll(/\/\^\\\/api\\\/fonts\\\/file\\\/\([^)]+\)\$\/\.exec\(\s*p\s*\)/g)) {
      const after = body.slice(rm.index, rm.index + 200);
      const meth = /req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']/.exec(after);
      if (meth) addRoute(meth[1], "/api/fonts/file/:id", "regex-param");
    }

    // 6c) 会话移动模板：p.match(/^\/api\/sessions\/([^/]+)\/move$/)
    for (const rm of body.matchAll(/p\.match\(\s*\/\^\\\/api\\\/sessions\\\/\(\[\^\/\]\+\)\\\/move\$\/\s*\)/g)) {
      const after = body.slice(rm.index, rm.index + 200);
      const meth = /req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']/.exec(after);
      if (meth) addRoute(meth[1], "/api/sessions/:id/move", "regex-param");
    }

    // 6d) 带可选子路径模板（projects / sched）：p.match(/^\/api\/(projects|sched)\/([^/]+)(\/[a-z]+)?$/)
    for (const rm of body.matchAll(/p\.match\(\s*\/\^\\\/api\\\/([a-z0-9-]+)\\\/\(\[\^\/\]\+\)\(\\\/[^)]+\)\?\$\/\s*\)/g)) {
      const family = rm[1];
      const tail = body.slice(rm.index);
      for (const m0 of tail.matchAll(/if\s*\(\s*!sub\s*&&\s*req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*\)/g)) {
        addRoute(m0[1], `/api/${family}/:id`, "regex-sub-root");
      }
      for (const ms of tail.matchAll(/if\s*\(\s*sub\s*===\s*["'](\/[a-z-]+)["']\s*&&\s*req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*\)/g)) {
        addRoute(ms[2], `/api/${family}/:id${ms[1]}`, "regex-sub-inline");
      }
      for (const mb of tail.matchAll(/if\s*\(\s*sub\s*===\s*["'](\/[a-z-]+)["']\s*\)\s*\{/g)) {
        const subBlock = extractBraceBlock(tail, mb.index + mb[0].length - 1, { isJs: true });
        for (const mm of subBlock.matchAll(/req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']/g)) {
          addRoute(mm[1], `/api/${family}/:id${mb[1]}`, "regex-sub-block");
        }
        for (const mm of subBlock.matchAll(/req\.method\s*!==\s*["'](GET|POST|PUT|PATCH|DELETE)["']/g)) {
          addRoute(mm[1], `/api/${family}/:id${mb[1]}`, "regex-sub-block-neg");
        }
      }
    }

    // 6e) 终端带 ID 枚举模板：p.match(/^\/api\/term\/([0-9a-z]+)\/(stream|in|resize|kill|rename)$/)
    for (const rm of body.matchAll(/p\.match\(\s*\/\^\\\/api\\\/term\\\/\([^)]+\)\\\/\(([a-z|]+)\)\$\/\s*\)/g)) {
      const tail = body.slice(rm.index);
      const getOps = new Set();
      for (const gm of tail.matchAll(/req\.method\s*===\s*["']GET["']\s*&&\s*op\s*===\s*["']([a-z]+)["']/g)) {
        getOps.add(gm[1]);
        addRoute("GET", `/api/term/:id/${gm[1]}`, "regex-term-get");
      }
      const postGuard = /if\s*\(\s*req\.method\s*!==\s*["']POST["']\s*\)\s*return/.exec(tail);
      if (postGuard) {
        const postTail = tail.slice(postGuard.index);
        for (const pm of postTail.matchAll(/if\s*\(\s*op\s*===\s*["']([a-z]+)["']\s*\)/g)) {
          addRoute("POST", `/api/term/:id/${pm[1]}`, "regex-term-post");
        }
      }
    }

    // 6f) 原生会话分页前缀：req.method === "GET" && p.startsWith("/api/native/session/")
    for (const nm of body.matchAll(/req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*&&\s*p\.startsWith\(\s*["'](\/api\/native\/session\/)["']\s*\)/g)) {
      addRoute(nm[1], "/api/native/session/:id", "prefix-param");
      accountedLiterals.add(nm[2]);
    }

    // 6g) 单会话动作分派：if (p.startsWith("/api/session/")) { ... action ... }
    for (const sm of body.matchAll(/if\s*\(\s*p\.startsWith\(\s*["']\/api\/session\/["']\s*\)\s*\)\s*\{/g)) {
      const block = extractBraceBlock(body, sm.index + sm[0].length - 1, { isJs: true });
      accountedLiterals.add("/api/session/");
      for (const m0 of block.matchAll(/req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*&&\s*!action\b/g)) {
        addRoute(m0[1], "/api/session/:id", "session-root");
      }
      for (const ma of block.matchAll(/req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*&&\s*action\s*===\s*["']([a-z0-9_-]+)["']/g)) {
        addRoute(ma[1], `/api/session/:id/${ma[2]}`, "session-action");
      }
      for (const mo of block.matchAll(/req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*&&\s*\(([^)]*action\s*===[^)]*)\)/g)) {
        for (const a of mo[2].matchAll(/action\s*===\s*["']([a-z0-9_-]+)["']/g)) {
          addRoute(mo[1], `/api/session/:id/${a[1]}`, "session-action-or");
        }
      }
    }

    // 7. 前缀 + 动态 op/act 分派族
    // 7a) /api/app/* (devside.mjs: APP_GET_OPS / APP_POST_OPS)
    for (const am of body.matchAll(/if\s*\(\s*p\.startsWith\(\s*["']\/api\/app\/["']\s*\)\s*\)\s*\{/g)) {
      const block = extractBraceBlock(body, am.index + am[0].length - 1, { isJs: true });
      accountedLiterals.add("/api/app/");
      const getMatch = /const\s+APP_GET_OPS\s*=\s*new\s+Set\s*\(\s*\[([\s\S]*?)\]\s*\)/.exec(block);
      const postMatch = /const\s+APP_POST_OPS\s*=\s*new\s+Set\s*\(\s*\[([\s\S]*?)\]\s*\)/.exec(block);
      if (getMatch) {
        for (const op of getMatch[1].matchAll(/["']([^"']+)["']/g)) addRoute("GET", `/api/app/${op[1]}`, "app-get-set");
      }
      if (postMatch) {
        for (const op of postMatch[1].matchAll(/["']([^"']+)["']/g)) addRoute("POST", `/api/app/${op[1]}`, "app-post-set");
      }
    }

    // 7b) /api/usage/* 和 /api/queue/*：if (req.method === "POST" && p.startsWith("/api/(usage|queue)/")) { ... op/act ... }
    for (const um of body.matchAll(/if\s*\(\s*req\.method\s*===\s*["'](GET|POST|PUT|PATCH|DELETE)["']\s*&&\s*p\.startsWith\(\s*["'](\/api\/(?:usage|queue)\/)["']\s*\)\s*\)\s*\{/g)) {
      const method = um[1], pref = um[2];
      const block = extractBraceBlock(body, um.index + um[0].length - 1, { isJs: true });
      accountedLiterals.add(pref);
      for (const om of block.matchAll(/\b(?:op|act)\s*===\s*["']([a-z0-9_-]+)["']/g)) {
        addRoute(method, `${pref}${om[1]}`, "prefix-op-dispatch");
      }
    }

    // 7c) /api/git/* (git.mjs: handleGit)
    if (fn.name === "handleGit" && /const\s+act\s*=\s*p\.slice\(\s*["']\/api\/git\/["']\.length\s*\)/.test(body)) {
      accountedLiterals.add("/api/git/");
      const postSplit = /if\s*\(\s*req\.method\s*!==\s*["']POST["']\s*\)\s*return\b/.exec(body);
      assert.ok(postSplit, "handleGit 应保留 POST 分界门卫");
      const getPart = body.slice(0, postSplit.index);
      const postPart = body.slice(postSplit.index + postSplit[0].length);
      for (const gm of getPart.matchAll(/if\s*\(([^)]*\bact\s*===[^)]*)\)/g)) {
        const cond = gm[1];
        const isPost = /req\.method\s*===\s*["']POST["']/.test(cond);
        for (const a of cond.matchAll(/\bact\s*===\s*["']([a-z0-9_-]+)["']/g)) {
          addRoute(isPost ? "POST" : "GET", `/api/git/${a[1]}`, "git-dispatch");
        }
      }
      for (const pm of postPart.matchAll(/if\s*\(([^)]*\bact\s*===[^)]*)\)/g)) {
        for (const a of pm[1].matchAll(/\bact\s*===\s*["']([a-z0-9_-]+)["']/g)) {
          addRoute("POST", `/api/git/${a[1]}`, "git-dispatch-post");
        }
      }
    }

    // 8. 兜底未归属检查：函数内任何用于路由判定的 "/api/..." 字面量必须已被上方解析归属
    for (const check of body.matchAll(/\bp\s*(?:===|!==|\.startsWith\s*\()\s*["'](\/api\/[^"']+)["']/g)) {
      const lit = check[1];
      const base = stripQuery(lit);
      const isPrefix = base.endsWith("/") || prefixes.has(base);
      const matched = accountedLiterals.has(lit) || routes.some((r) => r.template === base) || isPrefix;
      if (!matched) {
        unrecognized.push({ source: fileLabel, fn: fn.name, expr: check[0].trim(), reason: `unattributed route check for ${lit}` });
      }
    }
  }

  // 去重保留来源
  const dedup = new Map();
  for (const r of routes) {
    const k = routeKey(r.method, r.template);
    if (!dedup.has(k)) dedup.set(k, r);
  }
  return { routes: [...dedup.values()], prefixes: [...prefixes].sort(), unrecognized };
}

export function extractGatewayRoutesFromRepo(rootDir = REPO) {
  const routeFiles = discoverGatewayRouteFiles(rootDir);
  // 同时验证 gateway/gw/ 中没有未被 server.mjs 接线的新 route* 导出
  const allGwFiles = walkFiles(path.join(rootDir, "gateway/gw"), ".mjs").map((f) => path.relative(rootDir, f).replace(/\\/g, "/"));
  const wiredSet = new Set(routeFiles);
  const unwired = [];
  for (const rel of allGwFiles) {
    if (wiredSet.has(rel)) continue;
    const clean = stripCommentsPreserveStrings(fs.readFileSync(path.join(rootDir, rel), "utf8"), { isJs: true });
    const m = /export\s+(?:async\s+)?function\s+(route[A-Z]\w*)\b/.exec(clean);
    if (m) unwired.push(`${rel}:${m[1]}`);
  }
  const allRoutes = new Map();
  const allPrefixes = new Set();
  const allUnrecognized = [];
  for (const rel of routeFiles) {
    const src = fs.readFileSync(path.join(rootDir, rel), "utf8");
    const res = extractGatewayRoutesFromCode(rel, src);
    for (const r of res.routes) {
      const k = routeKey(r.method, r.template);
      if (!allRoutes.has(k)) allRoutes.set(k, r);
    }
    for (const p of res.prefixes) allPrefixes.add(p);
    allUnrecognized.push(...res.unrecognized);
  }
  return {
    routeFiles,
    unwired,
    routes: [...allRoutes.values()].sort((a, b) => routeKey(a.method, a.template).localeCompare(routeKey(b.method, b.template))),
    prefixes: [...allPrefixes].sort(),
    unrecognized: allUnrecognized,
  };
}

// ── Android 路由与动作自动提取器 ─────────────────────────────────────────────

/** 解析 Java 路径表达式，归一化为模板（支持静态字面量、参数拼接、StringBuilder、已知构造器与动态动作白名单）。 */
function resolveAndroidPathExpr(expr, { fileLabel, methodBody, localPaths, builderPaths, constPrefixes, unrecognized }) {
  const e = expr.trim();
  // 1. 直接字面量："/api/..."
  if (/^"\/api\/[^"]*"$/.test(e)) {
    return [stripQuery(e.slice(1, -1))];
  }
  // 2. 三元表达式：cond ? a : b
  const tern = findTopLevelTernary(e);
  if (tern) {
    const a = resolveAndroidPathExpr(tern.thenExpr, { fileLabel, methodBody, localPaths, builderPaths, constPrefixes, unrecognized });
    const b = resolveAndroidPathExpr(tern.elseExpr, { fileLabel, methodBody, localPaths, builderPaths, constPrefixes, unrecognized });
    return [...new Set([...a, ...b])];
  }
  // 3. 括号包裹：(expr)
  if (e.startsWith("(") && e.endsWith(")")) {
    const inner = extractParenContent(e, 0);
    if (inner.endIdx === e.length - 1) {
      return resolveAndroidPathExpr(inner.content, { fileLabel, methodBody, localPaths, builderPaths, constPrefixes, unrecognized });
    }
  }
  // 4. 局部变量名（如 path / q / reqPath / endpoint）
  if (/^[A-Za-z_][A-Za-z0-9_]*$/.test(e)) {
    if (localPaths.has(e)) return localPaths.get(e);
    return [];
  }
  // 5. localVar.toString()（StringBuilder）
  const sbMatch = /^([A-Za-z_][A-Za-z0-9_]*)\.toString\(\)$/.exec(e);
  if (sbMatch && localPaths.has(sbMatch[1])) {
    return localPaths.get(sbMatch[1]);
  }
  // 6. 已知路径构造器调用（WorkspaceFiles.*Request / build*Url / cliVersionsPath / buildModelsCatalogPath）
  for (const [callRe, template] of builderPaths) {
    if (callRe.test(e)) return [template];
  }
  // 7. 常量前缀 + 字面量（如 PREFIX + "list" / PREFIX + "new"）
  const prefLit = /^([A-Z_][A-Z0-9_]*)\s*\+\s*"([^"]+)"$/.exec(e);
  if (prefLit && constPrefixes.has(prefLit[1])) {
    return [stripQuery(constPrefixes.get(prefLit[1]) + prefLit[2])];
  }
  // 8. TerminalGatewayClient 的 path(id, "in"|"resize"|"kill"|"stream")
  const termPathCall = /^path\s*\(\s*[^,]+,\s*"([a-z]+)"\s*\)$/.exec(e);
  if (termPathCall && constPrefixes.get("PREFIX") === "/api/term/") {
    return [`/api/term/:id/${termPathCall[1]}`];
  }
  // 9. 字符串拼接表达式：以 "/api/..." 开头的 "+" 链
  if (e.startsWith('"/api/')) {
    const parts = splitTopLevelPlus(e);
    const first = parts[0].slice(1, -1);
    // 9a) 带查询参数拼接："/api/foo?x=" + ...
    if (first.includes("?")) {
      return [stripQuery(first)];
    }
    // 9b) 路径参数模板拼接：
    //     "/api/session/" + Uri.encode(id) + "/pin"
    //     "/api/projects/" + enc(id) + (withDir ? "?withDir=1" : "")
    //     "/api/fonts/file/" + id
    if (parts.length >= 2) {
      const second = parts[1].trim();
      const rest = parts.slice(2).map((x) => x.trim());
      const isParamExpr = /^(?:Uri\.encode|URLEncoder\.encode|enc|encodeQueryParam)\s*\(/.test(second)
        || (first === "/api/fonts/file/" && /^[a-zA-Z_][a-zA-Z0-9_]*$/.test(second));
      if (isParamExpr) {
        let suffix = "";
        for (const r of rest) {
          if (/^"\/[a-z0-9_-]+(\?.*)?"$/.test(r)) {
            const inner = r.slice(1, -1);
            suffix += stripQuery(inner);
            if (inner.includes("?")) break;
          } else if (/^"\?/.test(r) || /\?[^"]*"/.test(r)) {
            // 进入查询串尾部，后续拼接均为 query 参数
            break;
          } else {
            unrecognized.push({ source: fileLabel, expr: e, reason: "unrecognized tail in parameterized Android route" });
            return [];
          }
        }
        const base = first.endsWith("/") ? first.slice(0, -1) : first;
        return [`${base}/:id${suffix}`];
      }
      // 9c) 动态动作后缀拼接："/api/components/" + action（必须在当前方法体内存在显式白名单守卫！）
      if (parts.length === 2 && first.endsWith("/") && /^[a-zA-Z_][a-zA-Z0-9_]*$/.test(second)) {
        const allowlist = extractJavaGuardAllowlist(methodBody, second);
        if (allowlist.length > 0) {
          return allowlist.map((s) => `${first}${s}`);
        }
        unrecognized.push({
          source: fileLabel,
          expr: e,
          reason: `unguarded dynamic action suffix '+ ${second}' without explicit literal allowlist`,
        });
        return [];
      }
    }
  }
  unrecognized.push({ source: fileLabel, expr: e, reason: "unrecognized Android route expression" });
  return [];
}

function findTopLevelTernary(expr) {
  let paren = 0, qIdx = -1;
  for (let i = 0; i < expr.length; i++) {
    const c = expr[i];
    if (c === '"') {
      i++;
      while (i < expr.length && expr[i] !== '"') { if (expr[i] === "\\") i += 2; else i++; }
      continue;
    }
    if (c === "(") paren++;
    else if (c === ")") paren--;
    else if (paren === 0 && c === "?" && qIdx === -1) qIdx = i;
    else if (paren === 0 && c === ":" && qIdx !== -1) {
      return { cond: expr.slice(0, qIdx).trim(), thenExpr: expr.slice(qIdx + 1, i).trim(), elseExpr: expr.slice(i + 1).trim() };
    }
  }
  return null;
}

function splitTopLevelPlus(expr) {
  const parts = [];
  let cur = "", paren = 0;
  for (let i = 0; i < expr.length; i++) {
    const c = expr[i];
    if (c === '"') {
      cur += c; i++;
      while (i < expr.length && expr[i] !== '"') {
        if (expr[i] === "\\") { cur += expr[i] + (expr[i + 1] || ""); i += 2; continue; }
        cur += expr[i++];
      }
      if (i < expr.length) cur += expr[i];
      continue;
    }
    if (c === "(") paren++;
    else if (c === ")") paren--;
    else if (c === "+" && paren === 0) {
      parts.push(cur.trim());
      cur = "";
      continue;
    }
    cur += c;
  }
  if (cur.trim()) parts.push(cur.trim());
  return parts;
}

/** 从方法体中提取形如 `!"install".equals(action) && !"cancel".equals(action)` 或 `Set.of(...).contains(action)` 的显式动作白名单。 */
function extractJavaGuardAllowlist(methodBody, varName) {
  const allowed = [];
  const eqRe = new RegExp(`!"([a-z0-9_-]+)"\\.equals\\(\\s*${varName}\\s*\\)`, "g");
  for (const m of methodBody.matchAll(eqRe)) allowed.push(m[1]);
  const eqRe2 = new RegExp(`!${varName}\\.equals\\(\\s*"([a-z0-9_-]+)"\\s*\\)`, "g");
  for (const m of methodBody.matchAll(eqRe2)) allowed.push(m[1]);
  const setRe = new RegExp(`Set\\.of\\(([^)]+)\\)\\.contains\\(\\s*${varName}\\s*\\)`);
  const sm = setRe.exec(methodBody);
  if (sm) {
    for (const s of sm[1].matchAll(/"([a-z0-9_-]+)"/g)) allowed.push(s[1]);
  }
  return [...new Set(allowed)];
}

/** 切分 Java 类体中的方法（粗粒度但括号配平准确），用于局部作用域变量与白名单提取。 */
function extractJavaMethods(cleanJava) {
  const methods = [];
  const re = /(?:public|private|protected|static|final|synchronized|\s)+\b[\w<>\[\],.? ]+\s+([a-zA-Z_][a-zA-Z0-9_]*)\s*\([^;{}]*\)\s*(?:throws\s+[\w.,\s]+)?\{/g;
  for (const m of cleanJava.matchAll(re)) {
    const name = m[1];
    if (["if", "for", "while", "switch", "catch", "try", "synchronized"].includes(name)) continue;
    const openIdx = m.index + m[0].length - 1;
    let body;
    try { body = extractBraceBlock(cleanJava, openIdx); } catch { continue; }
    methods.push({ name, body, start: m.index, end: openIdx + body.length });
  }
  return methods;
}

const KNOWN_BUILDER_PATHS = [
  [/^WorkspaceFiles\.listRequest\s*\(/, "/api/files"],
  [/^WorkspaceFiles\.fileRequest\s*\(/, "/api/file"],
  [/^WorkspaceFiles\.newFileRequest\s*\(/, "/api/file/new"],
  [/^WorkspaceFiles\.mkdirRequest\s*\(/, "/api/file/mkdir"],
  [/^WorkspaceFiles\.renameRequest\s*\(/, "/api/file/rename"],
  [/^WorkspaceFiles\.deleteRequest\s*\(/, "/api/file/delete"],
  [/^WorkspaceFiles\.diffRequest\s*\(/, "/api/git/diff"],
  [/^file\.statRequest\s*\(/, "/api/file/stat"],
  [/^file\.fileRequest\s*\(/, "/api/file"],
  [/^buildStatUrl\s*\(/, "/api/file/stat"],
  [/^buildFileUrl\s*\(/, "/api/file"],
  [/^buildSaveUrl\s*\(/, "/api/file/save"],
  [/^buildGitDiffUrl\s*\(/, "/api/git/diff"],
  [/^cliVersionsPath\s*\(/, "/api/claude/versions"],
  [/^ComposerCodec\.buildModelsCatalogPath\s*\(/, "/api/models"],
  [/^buildLoginStatusPath\s*\(/, "/api/login/status"],
  [/^buildBillingPath\s*\(/, "/api/billing"],
  [/^buildModelsPath\s*\(/, "/api/models"],
  [/^buildCapabilitiesPath\s*\(/, "/api/capabilities"],
  [/^buildDevicePollPath\s*\(/, "/api/codex/login/device/poll"],
];

/** 从单个 Android Java 文件源码提取 HTTP 请求、容器虚拟路径与未归属 /api/ 表达式（纯函数，可用于反例测试）。 */
export function extractAndroidRoutesFromCode(fileLabel, rawSrc) {
  const clean = stripCommentsPreserveStrings(rawSrc, { isJs: false });
  const routes = [];
  const virtualPaths = [];
  const unrecognized = [];
  const accountedApiLines = new Set();

  const addRoute = (method, template, via) => {
    routes.push({ method: method.toUpperCase(), template: stripQuery(template), source: fileLabel, via });
  };

  // 提取类级常量前缀（如 private static final String PREFIX = "/api/term/"; DATA = "/api/document";）
  const constPrefixes = new Map();
  for (const cm of clean.matchAll(/\b([A-Z_][A-Z0-9_]*)\s*=\s*"(\/api\/[^"]+)"/g)) {
    constPrefixes.set(cm[1], cm[2]);
  }

  // 检测容器虚拟路径声明：ToolWebPane.Policy.DOCUMENT + DATA = "/api/..."
  if (/ToolWebPane\.Policy\.DOCUMENT/.test(clean) || /WebResourceResponse\s+read\s*\(/.test(clean)) {
    for (const [k, v] of constPrefixes.entries()) {
      if (v.startsWith("/api/")) {
        virtualPaths.push({ method: "VIRTUAL", template: stripQuery(v), source: fileLabel, constName: k });
      }
    }
    // 也扫描类体中未通过常量的容器虚拟路径拦截（例如 if (!"/api/foo".equals(path)) return ToolWebPane.response(...)）
    for (const vm of clean.matchAll(/if\s*\(\s*!"(\/api\/[^"]+)"\.equals\(\s*path\s*\)\s*\)\s*return\s+ToolWebPane\.response/g)) {
      virtualPaths.push({ method: "VIRTUAL", template: stripQuery(vm[1]), source: fileLabel, constName: "inline" });
    }
  }

  // SettingsCoreClient.ALLOWED_PRIV_ENDPOINTS 白名单集合 -> 供 privAction POST 派发
  const allowSetMatch = /ALLOWED_PRIV_ENDPOINTS\s*=\s*Set\.of\s*\(([^)]+)\)/.exec(clean);
  if (allowSetMatch && /postJsonWithAutoRefresh\s*\(\s*ctx\s*,\s*endpoint\b/.test(clean)) {
    for (const ep of allowSetMatch[1].matchAll(/"(\/api\/[^"]+)"/g)) {
      addRoute("POST", ep[1], "priv-endpoint-allowlist");
    }
  }

  // DocumentToolPanel: client.stream(source.request(), ...) -> 实际消费 ToolDocument.fileRequest() (/api/file) 与 convertedRequest() (/api/office/pdf)
  if (/client\.stream\s*\(\s*source\.request\(\)/.test(clean) && /file\.fileRequest\(\)/.test(clean) && /layout\.converted\(\)/.test(clean)) {
    addRoute("GET", "/api/file", "document-stream");
    addRoute("GET", "/api/office/pdf", "document-stream-converted");
  }

  // NativeSseClient: openGateway("GET", path.toString(), null) where path = new StringBuilder("/api/native/events")
  const methods = extractJavaMethods(clean);

  for (const m of methods) {
    const body = m.body;
    // 收集方法内局部路径变量绑定：String path = ...; / StringBuilder path = new StringBuilder("/api/...");
    const localPaths = new Map();
    for (const sb of body.matchAll(/StringBuilder\s+([a-zA-Z_][a-zA-Z0-9_]*)\s*=\s*new\s+StringBuilder\s*\(\s*"(\/api\/[^"]+)"\s*\)/g)) {
      let base = stripQuery(sb[2]);
      if (base.endsWith("/")) base = base + ":id";
      localPaths.set(sb[1], [base]);
    }
    for (const lv of body.matchAll(/\bString\s+([a-zA-Z_][a-zA-Z0-9_]*)\s*=\s*([^;]+);/g)) {
      const varName = lv[1], rhs = lv[2].trim();
      // 跳过直接 HTTP 调用的响应体赋值（如 String raw = postJson("/api/arc/create", ...)）
      if (/^(?:postJson|json|request|getGit|rawGet|postOp|postSimple)\s*\(/.test(rhs)) continue;
      if (rhs.includes("/api/") || KNOWN_BUILDER_PATHS.some(([re]) => re.test(rhs)) || /^path\s*\(/.test(rhs)) {
        const resolved = resolveAndroidPathExpr(rhs, {
          fileLabel, methodBody: body, localPaths, builderPaths: KNOWN_BUILDER_PATHS, constPrefixes, unrecognized,
        });
        if (resolved.length) localPaths.set(varName, resolved);
      }
    }

    // 工具：扫描方法体中的指定调用模式
    const scanCall = (callRe, extractSpec) => {
      for (const cm of body.matchAll(callRe)) {
        const openParenIdx = cm.index + cm[0].length - 1;
        let parsed;
        try { parsed = extractParenContent(body, openParenIdx); } catch { continue; }
        const args = splitTopLevelArgs(parsed.content);
        const spec = extractSpec(cm, args);
        if (!spec) continue;
        const { method, pathExpr, via } = spec;
        if (!method || !pathExpr) continue;
        // 跳过纯转发形参（如 openGateway(method, path, bytes) 的通用包装方法内部）
        if (pathExpr === "path" && !localPaths.has("path")) continue;
        if (pathExpr === "endpoint" && allowSetMatch) continue;
        if (pathExpr === "reqPath" && !localPaths.has("reqPath")) continue;
        const resolved = resolveAndroidPathExpr(pathExpr, {
          fileLabel, methodBody: body, localPaths, builderPaths: KNOWN_BUILDER_PATHS, constPrefixes, unrecognized,
        });
        for (const tpl of resolved) addRoute(method, tpl, via);
      }
    };

    // A) DevBridgeClient.*WithAutoRefresh / postStreamWithSha256（含 DevBridgeClient 类内无限定自调）
    const bridgeRe = fileLabel.endsWith("DevBridgeClient.java")
      ? /(?:DevBridgeClient\.)?\b(getJsonWithAutoRefresh|postJsonWithAutoRefresh|putJsonWithAutoRefresh|patchJsonWithAutoRefresh|deleteWithAutoRefresh|deleteJsonWithAutoRefresh|postBytesWithAutoRefresh|postStreamWithSha256)\s*\(/g
      : /\bDevBridgeClient\.(getJsonWithAutoRefresh|postJsonWithAutoRefresh|putJsonWithAutoRefresh|patchJsonWithAutoRefresh|deleteWithAutoRefresh|deleteJsonWithAutoRefresh|postBytesWithAutoRefresh|postStreamWithSha256)\s*\(/g;
    scanCall(bridgeRe, (cm, args) => {
      const fnName = cm[1];
      if (!args[1] || /^[a-z]+$/.test(args[1]) && !localPaths.has(args[1])) return null;
      const method = fnName.startsWith("get") ? "GET"
        : fnName.startsWith("put") ? "PUT"
        : fnName.startsWith("patch") ? "PATCH"
        : fnName.startsWith("delete") ? "DELETE"
        : "POST";
      return { method, pathExpr: args[1], via: `DevBridgeClient.${fnName}` };
    });

    // B) Env.gateway(path) 或 Env.gateway(method, path, ...)
    scanCall(/\bEnv\.gateway\s*\(/g, (_cm, args) => {
      if (args.length === 1) return { method: "GET", pathExpr: args[0], via: "Env.gateway(GET)" };
      if (args.length >= 2 && /^"(GET|POST|PUT|PATCH|DELETE)"$/.test(args[0])) {
        return { method: args[0].slice(1, -1), pathExpr: args[1], via: "Env.gateway(method)" };
      }
      return null;
    });

    // C) NativeHostBridge.openGateway / openGatewayWithBodySha / connectionOpener.open
    scanCall(/\b(?:NativeHostBridge\.openGateway|NativeHostBridge\.openGatewayWithBodySha|connectionOpener\.open)\s*\(/g, (cm, args) => {
      if (args.length >= 2 && /^"(GET|POST|PUT|PATCH|DELETE)"$/.test(args[0])) {
        return { method: args[0].slice(1, -1), pathExpr: args[1], via: cm[0].replace(/\($/, "").trim() };
      }
      return null;
    });

    // D) 内部 GET 辅助包装（NativeChatClient / UserFontSync / NativePathRouteHelper / NativeSaveAsHelper）
    scanCall(/\b(fetchPagePath|doGetBytes|openFontConn|streamFromGateway|openConn)\s*\(/g, (cm, args) => {
      const idx = cm[1] === "fetchPagePath" ? 1 : 0;
      if (!args[idx]) return null;
      return { method: "GET", pathExpr: args[idx], via: cm[1] };
    });

    // E) WorkspaceFileClient 内部方法：json(p) / request(p, ...) / postJson(p, ...) / postJsonReply(p, ...) / postMutation(p)
    if (fileLabel.endsWith("WorkspaceFileClient.java")) {
      scanCall(/(?<![.\w])(json|request|postJson|postJsonReply|postMutation)\s*\(/g, (cm, args) => {
        const fnName = cm[1];
        if (!args.length) return null;
        if (args[0] === "path" && !localPaths.has("path")) return null;
        return { method: fnName.startsWith("post") ? "POST" : "GET", pathExpr: args[0], via: `WorkspaceFileClient.${fnName}` };
      });
    }

    // F) WorkspaceGitClient 内部方法：getGit / rawGet / postOp / postSimple
    if (fileLabel.endsWith("WorkspaceGitClient.java")) {
      scanCall(/(?<![.\w])(getGit|rawGet|postOp|postSimple)\s*\(/g, (cm, args) => {
        const fnName = cm[1];
        const method = fnName.startsWith("post") ? "POST" : "GET";
        const pathArg = fnName === "postSimple" ? args[1] : args[0];
        if (!pathArg || pathArg === "path" && !localPaths.has("path")) return null;
        return { method, pathExpr: pathArg, via: `WorkspaceGitClient.${fnName}` };
      });
    }

    // G) TerminalGatewayClient 内部方法：json(method, path, ...) / request(method, path, ...) / streamOnce(path, ...)
    if (fileLabel.endsWith("TerminalGatewayClient.java")) {
      scanCall(/(?<![.\w])(json|request)\s*\(/g, (cm, args) => {
        if (args.length >= 2 && /^"(GET|POST|PUT|PATCH|DELETE)"$/.test(args[0])) {
          return { method: args[0].slice(1, -1), pathExpr: args[1], via: `TerminalGatewayClient.${cm[1]}` };
        }
        return null;
      });
      scanCall(/(?<![.\w])streamOnce\s*\(/g, (_cm, args) => {
        return { method: "GET", pathExpr: args[0], via: "TerminalGatewayClient.stream" };
      });
    }

    // H) PdfToolboxPanel / BrowserPreviewController / DocumentToolPanel / PdfFileChooser
    scanCall(/\b(?:binding|job|gateway)\.json\s*\(/g, (_cm, args) => {
      if (args.length >= 2 && /^"(GET|POST|PUT|PATCH|DELETE)"$/.test(args[0])) {
        return { method: args[0].slice(1, -1), pathExpr: args[1], via: "ToolGatewayClient.json" };
      }
      return null;
    });
    if (fileLabel.endsWith("PdfToolboxPanel.java")) {
      scanCall(/(?<![.\w])request\s*\(/g, (_cm, args) => {
        if (args.length >= 2 && /^"(GET|POST|PUT|PATCH|DELETE)"$/.test(args[0])) {
          return { method: args[0].slice(1, -1), pathExpr: args[1], via: "PdfToolboxPanel.request" };
        }
        return null;
      });
    }

    // I) NativeSseClient.openSse / buildSsePath：使用 StringBuilder("/api/native/events")
    if (fileLabel.endsWith("NativeSseClient.java") && localPaths.has("path")) {
      for (const p of localPaths.get("path")) addRoute("GET", p, "NativeSseClient");
    }
  }

  // 全文件未归属 /api/ 字符串检查：确保任意可执行代码中的 "/api/..." 字面量都有明确归属
  const lines = clean.split("\n");
  const knownRoutesOrBuilders = new Set([
    ...routes.map((r) => r.template),
    ...virtualPaths.map((v) => v.template),
  ]);
  for (let idx = 0; idx < lines.length; idx++) {
    const line = lines[idx];
    if (!line.includes('"/api/')) continue;
    // 合法非 HTTP 上下文：UI 变更通知、前缀判断、超时/路由比较、日志、路径构造器文件自身、Shizuku 按钮传入白名单
    const isNonHttpContext =
      /\b(?:onDataMutated|onMutated|runOp)\s*\(/.test(line)
      || /\.startsWith\s*\(\s*"\/api\//.test(line)
      || /"\/api\/[^"]*"\.equals\s*\(/.test(line)
      || /\.equals\s*\(\s*"\/api\//.test(line)
      || /\bLog\.[a-z]\s*\(/.test(line)
      || /\b(?:runPrivOp|postPriv)\s*\(\s*"\/api\//.test(line)
      || /\b(?:WorkspaceFiles|ToolDocument|ComposerCodec|WorkspaceDirPolicy|WorkspaceViewerClient|SettingsOpsClient|SettingsProviderClient)\.java$/.test(fileLabel)
      || /ALLOWED_PRIV_ENDPOINTS|private\s+static\s+final\s+String\s+(?:PREFIX|ENTRY|DATA)\b/.test(line);
    if (isNonHttpContext) {
      accountedApiLines.add(idx + 1);
      continue;
    }
    for (const lm of line.matchAll(/"(\/api\/[^"]*)"/g)) {
      const lit = stripQuery(lm[1]);
      if (lit === "/api/") continue;
      const prefixBase = lit.endsWith("/") ? lit.slice(0, -1) : lit;
      const hit = knownRoutesOrBuilders.has(lit)
        || [...knownRoutesOrBuilders].some((t) => t === prefixBase || t.startsWith(prefixBase + "/"));
      if (!hit) {
        unrecognized.push({
          source: `${fileLabel}:${idx + 1}`,
          expr: lm[0],
          reason: `unattributed /api/ literal in Android code (${lit})`,
        });
      }
    }
  }

  // 去重
  const dedup = new Map();
  for (const r of routes) {
    const k = routeKey(r.method, r.template);
    if (!dedup.has(k)) dedup.set(k, r);
  }
  const dedupVirt = new Map();
  for (const v of virtualPaths) {
    const k = routeKey(v.method, v.template);
    if (!dedupVirt.has(k)) dedupVirt.set(k, v);
  }
  return { routes: [...dedup.values()], virtualPaths: [...dedupVirt.values()], unrecognized };
}

export function extractAndroidRoutesFromRepo(rootDir = REPO) {
  const javaFiles = walkFiles(path.join(rootDir, "android/java/ha/chi/neo"), ".java");
  const allRoutes = new Map();
  const allVirtual = new Map();
  const allUnrecognized = [];
  for (const abs of javaFiles) {
    const rel = path.relative(rootDir, abs).replace(/\\/g, "/");
    const src = fs.readFileSync(abs, "utf8");
    const res = extractAndroidRoutesFromCode(rel, src);
    for (const r of res.routes) {
      const k = routeKey(r.method, r.template);
      if (!allRoutes.has(k)) allRoutes.set(k, r);
    }
    for (const v of res.virtualPaths) {
      const k = routeKey(v.method, v.template);
      if (!allVirtual.has(k)) allVirtual.set(k, v);
    }
    allUnrecognized.push(...res.unrecognized);
  }
  return {
    scannedFiles: javaFiles.length,
    routes: [...allRoutes.values()].sort((a, b) => routeKey(a.method, a.template).localeCompare(routeKey(b.method, b.template))),
    virtualPaths: [...allVirtual.values()].sort((a, b) => a.template.localeCompare(b.template)),
    unrecognized: allUnrecognized,
  };
}

// ── 双向对账与例外台账核验引擎（纯函数，支持注入合成反例）────────────────────

export function reconcileRouteContract({
  gatewayRoutes,
  gatewayPrefixes = [],
  gatewayUnrecognized = [],
  androidRoutes,
  androidVirtualPaths = [],
  androidUnrecognized = [],
  gatewayOnlyExceptions = GATEWAY_ONLY_EXCEPTIONS,
  androidOnlyExceptions = ANDROID_ONLY_EXCEPTIONS,
  dispatchPrefixes = DISPATCH_FAMILY_PREFIXES,
}) {
  const errors = [];

  // 1. 校验例外台账结构完整性
  const gwExMap = new Map();
  for (const ex of gatewayOnlyExceptions) {
    if (!ex.method || !ex.template || !VALID_GW_ONLY_CATEGORIES.has(ex.category) || !ex.owner || !ex.reason || !ex.reviewCondition) {
      errors.push(`invalid GATEWAY_ONLY_EXCEPTIONS entry: ${JSON.stringify(ex)}`);
      continue;
    }
    const k = routeKey(ex.method, ex.template);
    if (gwExMap.has(k)) errors.push(`duplicate GATEWAY_ONLY_EXCEPTIONS entry: ${k}`);
    gwExMap.set(k, ex);
  }

  const anExMap = new Map();
  for (const ex of androidOnlyExceptions) {
    if (!ex.method || !ex.template || !VALID_ANDROID_ONLY_CATEGORIES.has(ex.category) || !ex.owner || !ex.reason || !ex.reviewCondition) {
      errors.push(`invalid ANDROID_ONLY_EXCEPTIONS entry: ${JSON.stringify(ex)}`);
      continue;
    }
    const k = routeKey(ex.method, ex.template);
    if (anExMap.has(k)) errors.push(`duplicate ANDROID_ONLY_EXCEPTIONS entry: ${k}`);
    anExMap.set(k, ex);
  }

  // 2. 未识别 / 未归属表达式必红
  for (const u of gatewayUnrecognized) {
    errors.push(`[gateway-unrecognized] ${u.source}${u.fn ? ":" + u.fn : ""} -> ${u.expr} (${u.reason})`);
  }
  for (const u of androidUnrecognized) {
    errors.push(`[android-unrecognized] ${u.source} -> ${u.expr} (${u.reason})`);
  }

  const gwMap = new Map(gatewayRoutes.map((r) => [routeKey(r.method, r.template), r]));
  const anMap = new Map(androidRoutes.map((r) => [routeKey(r.method, r.template), r]));
  const gwByTemplate = new Map();
  for (const r of gatewayRoutes) {
    if (!gwByTemplate.has(r.template)) gwByTemplate.set(r.template, new Set());
    gwByTemplate.get(r.template).add(r.method);
  }
  const anByTemplate = new Map();
  for (const r of androidRoutes) {
    if (!anByTemplate.has(r.template)) anByTemplate.set(r.template, new Set());
    anByTemplate.get(r.template).add(r.method);
  }

  const matched = [];
  const methodMismatches = [];
  const missingInAndroid = [];
  const missingInGateway = [];
  const unregisteredVirtualPaths = [];

  // 3. Gateway → Android 核验
  for (const [k, r] of gwMap) {
    if (anMap.has(k)) {
      matched.push(k);
      continue;
    }
    if (gwExMap.has(k)) continue;
    if (anByTemplate.has(r.template)) {
      const msg = `[method-mismatch] Gateway exposes ${k} (${r.source}), but Android only calls ${[...anByTemplate.get(r.template)].join("/")} ${r.template}`;
      methodMismatches.push(msg);
      errors.push(msg);
    } else {
      const msg = `[gateway-only-unregistered] ${k} (${r.source}) has no Android caller and is not in GATEWAY_ONLY_EXCEPTIONS`;
      missingInAndroid.push(msg);
      errors.push(msg);
    }
  }

  // 4. Android → Gateway 核验
  for (const [k, r] of anMap) {
    if (gwMap.has(k)) continue;
    if (anExMap.has(k)) continue;
    if (gwByTemplate.has(r.template)) {
      const msg = `[method-mismatch] Android calls ${k} (${r.source}), but Gateway only serves ${[...gwByTemplate.get(r.template)].join("/")} ${r.template}`;
      methodMismatches.push(msg);
      errors.push(msg);
    } else {
      const msg = `[android-only-unregistered] ${k} (${r.source}) is missing on Gateway and not in ANDROID_ONLY_EXCEPTIONS`;
      missingInGateway.push(msg);
      errors.push(msg);
    }
  }

  // 5. 容器虚拟路径核验（未登记必红）
  const virtSet = new Set();
  for (const v of androidVirtualPaths) {
    const k = routeKey(v.method, v.template);
    virtSet.add(k);
    if (!anExMap.has(k) || anExMap.get(k).category !== "container_virtual_path") {
      const msg = `[virtual-path-unregistered] ${k} (${v.source}) is not registered as container_virtual_path in ANDROID_ONLY_EXCEPTIONS`;
      unregisteredVirtualPaths.push(msg);
      errors.push(msg);
    }
  }

  // 6. 禁止陈旧例外（已命中对端或已不存在）
  for (const [k] of gwExMap) {
    if (!gwMap.has(k)) errors.push(`[stale-gateway-exception] ${k} is in GATEWAY_ONLY_EXCEPTIONS but no longer exists on Gateway`);
    if (anMap.has(k)) errors.push(`[stale-gateway-exception] ${k} is now called by Android; remove from GATEWAY_ONLY_EXCEPTIONS`);
  }
  for (const [k, ex] of anExMap) {
    if (ex.category === "container_virtual_path") {
      if (!virtSet.has(k)) errors.push(`[stale-virtual-exception] ${k} is in ANDROID_ONLY_EXCEPTIONS but not found in Android`);
    } else {
      if (!anMap.has(k)) errors.push(`[stale-android-exception] ${k} is in ANDROID_ONLY_EXCEPTIONS but no longer called by Android`);
      if (gwMap.has(k)) errors.push(`[stale-android-exception] ${k} is now served by Gateway; remove from ANDROID_ONLY_EXCEPTIONS`);
    }
  }

  // 7. 分派族前缀核验（6 个前缀必须有具体子路由，且前缀本身不是独立路由）
  for (const dp of dispatchPrefixes) {
    const hasChild = gatewayRoutes.some((r) => r.template.startsWith(dp.prefix + "/"));
    if (!hasChild) errors.push(`[dispatch-prefix-empty] ${dp.prefix} has no concrete child routes on Gateway`);
    if (gwByTemplate.has(dp.prefix)) errors.push(`[dispatch-prefix-standalone] ${dp.prefix} is exposed as a standalone route; remove from DISPATCH_FAMILY_PREFIXES`);
  }

  return {
    ok: errors.length === 0,
    errors,
    matchedCount: matched.length,
    gatewayCount: gwMap.size,
    androidCount: anMap.size,
    virtualCount: virtSet.size,
    methodMismatches,
    missingInAndroid,
    missingInGateway,
    unregisteredVirtualPaths,
    gatewayPrefixes,
  };
}

// ── 主机操作子集单验（devside.mjs ⊆ Priv.java；device-mcp 13 == DeviceTools 13）──

function extractSwitchCaseStrings(javaCode, methodSigRe) {
  const m = methodSigRe.exec(javaCode);
  if (!m) throw new Error(`method not found: ${methodSigRe}`);
  const methodBody = extractBraceBlock(javaCode, javaCode.indexOf("{", m.index + m[0].length - 1));
  const swIdx = methodBody.indexOf("switch (op)");
  if (swIdx < 0) throw new Error("switch (op) not found");
  const swBlock = extractBraceBlock(methodBody, methodBody.indexOf("{", swIdx));
  const cases = [];
  let depth = 0;
  for (let i = 0; i < swBlock.length; i++) {
    const c = swBlock[i];
    if (c === '"' || c === "'") {
      const q = c; i++;
      while (i < swBlock.length && swBlock[i] !== q) { if (swBlock[i] === "\\") i += 2; else i++; }
      continue;
    }
    if (c === "{") { depth++; continue; }
    if (c === "}") { depth--; continue; }
    if (depth === 1 && swBlock.startsWith("case", i) && !/[A-Za-z0-9_$]/.test(swBlock[i - 1] || "") && /\s/.test(swBlock[i + 4] || "")) {
      let j = i + 4;
      while (j < swBlock.length && swBlock[j] !== ":") {
        if (swBlock[j] === '"') {
          let k = j + 1, s = "";
          while (k < swBlock.length && swBlock[k] !== '"') {
            if (swBlock[k] === "\\") { s += swBlock[k + 1] || ""; k += 2; }
            else s += swBlock[k++];
          }
          cases.push(s);
          j = k + 1;
        } else j++;
      }
      i = j;
    }
  }
  return cases;
}

export function validateHostOpSubset({ devsideSrc, privSrc, devMcpSrc, devToolsSrc }) {
  const errors = [];
  const devClean = stripCommentsPreserveStrings(devsideSrc, { isJs: true });
  const privClean = stripCommentsPreserveStrings(privSrc, { isJs: false });

  const getMatch = /const\s+APP_GET_OPS\s*=\s*new\s+Set\s*\(\s*\[([\s\S]*?)\]\s*\)/.exec(devClean);
  const postMatch = /const\s+APP_POST_OPS\s*=\s*new\s+Set\s*\(\s*\[([\s\S]*?)\]\s*\)/.exec(devClean);
  const fieldsMatch = /const\s+APP_FIELDS\s*=\s*\{/.exec(devClean);
  if (!getMatch || !postMatch || !fieldsMatch) {
    return { ok: false, errors: ["devside.mjs missing APP_GET_OPS / APP_POST_OPS / APP_FIELDS"] };
  }

  const getOps = [...getMatch[1].matchAll(/["']([^"']+)["']/g)].map((x) => x[1]);
  const postOps = [...postMatch[1].matchAll(/["']([^"']+)["']/g)].map((x) => x[1]);
  const fieldsBlock = extractBraceBlock(devClean, fieldsMatch.index + fieldsMatch[0].length - 1, { isJs: true });
  const fieldOps = [];
  let fDepth = 0;
  for (let i = 0; i < fieldsBlock.length; i++) {
    const c = fieldsBlock[i];
    if (c === '"' || c === "'") {
      const q = c; i++;
      while (i < fieldsBlock.length && fieldsBlock[i] !== q) { if (fieldsBlock[i] === "\\") i += 2; else i++; }
      continue;
    }
    if (c === "{") { fDepth++; continue; }
    if (c === "}") { fDepth--; continue; }
    if (fDepth === 1) {
      const km = /^([A-Za-z0-9_]+)\s*:/.exec(fieldsBlock.slice(i));
      if (km && !/[A-Za-z0-9_$]/.test(fieldsBlock[i - 1] || "")) {
        fieldOps.push(km[1]);
        i += km[0].length - 1;
      }
    }
  }

  if (new Set(getOps).size !== getOps.length) errors.push("duplicate op in APP_GET_OPS");
  if (new Set(postOps).size !== postOps.length) errors.push("duplicate op in APP_POST_OPS");
  for (const op of getOps) {
    if (postOps.includes(op)) errors.push(`op ${op} appears in both APP_GET_OPS and APP_POST_OPS`);
  }
  for (const op of fieldOps) {
    if (!postOps.includes(op)) errors.push(`APP_FIELDS.${op} is not in APP_POST_OPS`);
  }

  const privCases = extractSwitchCaseStrings(privClean, /\bstatic\s+void\s+dispatch\s*\(/);
  if (new Set(privCases).size !== privCases.length) errors.push("duplicate case in Priv.dispatch");
  const privSet = new Set(privCases);

  const exposed = [...getOps, ...postOps];
  for (const op of exposed) {
    if (!privSet.has(op)) errors.push(`devside.mjs exposes /api/app/${op} which is missing from Priv.dispatch`);
  }

  let mcpTools = [];
  let javaTools = [];
  if (devMcpSrc != null && devToolsSrc != null) {
    const mcpClean = stripCommentsPreserveStrings(devMcpSrc, { isJs: true });
    const dtClean = stripCommentsPreserveStrings(devToolsSrc, { isJs: false });
    const tm = /const\s+TOOLS\s*=\s*\{/.exec(mcpClean);
    if (!tm) {
      errors.push("device-mcp.mjs missing TOOLS");
    } else {
      const tb = extractBraceBlock(mcpClean, tm.index + tm[0].length - 1, { isJs: true });
      let d = 0;
      for (let i = 0; i < tb.length; i++) {
        const c = tb[i];
        if (c === '"' || c === "'") {
          const q = c; i++;
          while (i < tb.length && tb[i] !== q) { if (tb[i] === "\\") i += 2; else i++; }
          continue;
        }
        if (c === "{") { d++; continue; }
        if (c === "}") { d--; continue; }
        if (d === 1) {
          const km = /^([A-Za-z0-9_]+)\s*:/.exec(tb.slice(i));
          if (km && !/[A-Za-z0-9_$]/.test(tb[i - 1] || "")) { mcpTools.push(km[1]); i += km[0].length - 1; }
        }
      }
    }
    const basicM = /BASIC\s*=\s*\{([^}]+)\}/.exec(dtClean);
    const screenM = /SCREEN\s*=\s*\{([^}]+)\}/.exec(dtClean);
    if (!basicM || !screenM) {
      errors.push("DeviceTools.java missing BASIC / SCREEN");
    } else {
      javaTools = [
        ...[...basicM[1].matchAll(/"([^"]+)"/g)].map((x) => x[1]),
        ...[...screenM[1].matchAll(/"([^"]+)"/g)].map((x) => x[1]),
      ];
    }
    const mcpSorted = [...mcpTools].sort();
    const javaSorted = [...javaTools].sort();
    if (JSON.stringify(mcpSorted) !== JSON.stringify(javaSorted)) {
      errors.push(`device-mcp.mjs tools [${mcpSorted}] !== DeviceTools.java [${javaSorted}]`);
    }
  }

  return {
    ok: errors.length === 0,
    errors,
    getCount: getOps.length,
    postCount: postOps.length,
    privCount: privCases.length,
    hostOnlyCount: privCases.length - exposed.length,
    mcpToolCount: mcpTools.length,
  };
}

// ── 真实仓库双向契约测试 ─────────────────────────────────────────────────────

test("Gateway ↔ Android 路由与动作全量双向对账通过（含 §2.1 前缀/动态动作/例外台账）", () => {
  const gw = extractGatewayRoutesFromRepo(REPO);
  const an = extractAndroidRoutesFromRepo(REPO);

  assert.deepEqual(gw.unwired, [], `存在未被 gateway/server.mjs 接线的路由导出: ${gw.unwired.join(", ")}`);
  assert.ok(gw.routes.length >= 130, `Gateway 提取路由数过低（可能漏扫）: ${gw.routes.length}`);
  assert.ok(an.routes.length >= 120, `Android 提取请求数过低（可能漏扫）: ${an.routes.length}`);

  const res = reconcileRouteContract({
    gatewayRoutes: gw.routes,
    gatewayPrefixes: gw.prefixes,
    gatewayUnrecognized: gw.unrecognized,
    androidRoutes: an.routes,
    androidVirtualPaths: an.virtualPaths,
    androidUnrecognized: an.unrecognized,
  });

  assert.equal(res.ok, true, `双向路由契约存在差异：\n${res.errors.join("\n")}`);

  // §2.1 核验：15 个动态动作拼接端点全部在双端精确重合
  const gwSet = new Set(gw.routes.map((r) => routeKey(r.method, r.template)));
  const anSet = new Set(an.routes.map((r) => routeKey(r.method, r.template)));
  for (const ep of DYNAMIC_ACTION_ENDPOINTS_15) {
    assert.ok(gwSet.has(ep), `§2.1 动态动作 ${ep} 应在 Gateway 存在`);
    assert.ok(anSet.has(ep), `§2.1 动态动作 ${ep} 应在 Android 经白名单动态拼接命中`);
  }

  // §2.1 核验：6 个分派族前缀均被网关路由处理器实际覆盖
  for (const dp of DISPATCH_FAMILY_PREFIXES) {
    assert.ok(
      gw.routes.some((r) => r.template.startsWith(dp.prefix + "/")),
      `§2.1 分派族前缀 ${dp.prefix} 应存在子路由`
    );
  }

  // §2.1 核验：/api/document 仅作为容器虚拟路径，绝不在 Gateway 暴露
  assert.ok(an.virtualPaths.some((v) => v.template === "/api/document"), "DocumentToolPanel 容器虚拟路径 /api/document 应被提取");
  assert.ok(!gw.routes.some((r) => r.template === "/api/document"), "/api/document 是容器虚拟路径，不应出现在 Gateway 路由中");

  // §2.1 核验：GET /api/git/identity 为 404 兼容回退，POST /api/git/identity 双端重合
  assert.ok(anSet.has("GET /api/git/identity") && !gwSet.has("GET /api/git/identity"));
  assert.ok(anSet.has("POST /api/git/identity") && gwSet.has("POST /api/git/identity"));

  // §2.1 核验：Notify.java 仍在消费 GET /api/events（不可随旧 SPA 撤掉）
  assert.ok(anSet.has("GET /api/events") && gwSet.has("GET /api/events"), "GET /api/events 必须由 Notify.java 与 bus.mjs 双端保留");

  // 额外核验：DeviceShizukuCard 及其拆分协同类通过 runPrivOp/postPriv 传入的每个字面量均 ∈ SettingsCoreClient.ALLOWED_PRIV_ENDPOINTS 且为 Gateway POST 路由
  const settingsDir = path.join(REPO, "android/java/ha/chi/neo/ui/settings");
  const shzFiles = fs.readdirSync(settingsDir)
    .filter((f) => /^DeviceShizuku.*\.java$/.test(f))
    .sort();
  assert.ok(shzFiles.includes("DeviceShizukuCard.java"), "DeviceShizukuCard.java 应存在");
  const shzCard = shzFiles
    .map((f) => stripCommentsPreserveStrings(fs.readFileSync(path.join(settingsDir, f), "utf8"), { isJs: false }))
    .join("\n");
  const coreClient = stripCommentsPreserveStrings(
    fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/ui/net/SettingsCoreClient.java"), "utf8"),
    { isJs: false }
  );
  const allowMatch = /ALLOWED_PRIV_ENDPOINTS\s*=\s*Set\.of\s*\(([^)]+)\)/.exec(coreClient);
  assert.ok(allowMatch, "SettingsCoreClient.ALLOWED_PRIV_ENDPOINTS 应存在");
  const allowSet = new Set([...allowMatch[1].matchAll(/"(\/api\/[^"]+)"/g)].map((m) => m[1]));
  const cardCalls = [...shzCard.matchAll(/\b(?:runPrivOp|postPriv)\s*\(\s*"(\/api\/[^"]+)"/g)].map((m) => m[1]);
  assert.ok(cardCalls.length >= 8, `DeviceShizukuCard 应调用 ≥8 个 priv/shz 端点，实际 ${cardCalls.length}`);
  for (const ep of cardCalls) {
    assert.ok(allowSet.has(ep), `DeviceShizukuCard 调用 ${ep} 未在 SettingsCoreClient.ALLOWED_PRIV_ENDPOINTS 登记`);
    assert.ok(gwSet.has(`POST ${ep}`), `DeviceShizukuCard 调用 POST ${ep} 在 Gateway 缺失`);
  }
});

test("主机操作子集单验：devside.mjs (4 GET + 27 POST = 31) ⊆ Priv.java (46 case) 且 device-mcp 13 == DeviceTools 13", () => {
  const res = validateHostOpSubset({
    devsideSrc: fs.readFileSync(path.join(REPO, "gateway/gw/devside.mjs"), "utf8"),
    privSrc: fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/Priv.java"), "utf8"),
    devMcpSrc: fs.readFileSync(path.join(REPO, "android/assets/bin/device-mcp.mjs"), "utf8"),
    devToolsSrc: fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/DeviceTools.java"), "utf8"),
  });
  assert.equal(res.ok, true, `主机操作子集校验失败：\n${res.errors.join("\n")}`);
  assert.equal(res.getCount, 4);
  assert.equal(res.postCount, 27);
  assert.equal(res.privCount, 46);
  assert.equal(res.hostOnlyCount, 15);
  assert.equal(res.mcpToolCount, 13);
});

// ── 反例测试（每类契约破损必红）──────────────────────────────────────────────

test("反例 1：错 HTTP 方法必红（Android 发 POST 到仅 GET 网关路由 / 反之）", () => {
  const gw = extractGatewayRoutesFromCode("fake-gw.mjs", `
    export async function routeFake(req, res, u, p) {
      if (req.method === "GET" && p === "/api/status") return 1;
      if (req.method === "POST" && p === "/api/chat") return 1;
      return null;
    }
  `);
  const an = extractAndroidRoutesFromCode("FakeClient.java", `
    class FakeClient {
      void bad(Context ctx) {
        DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/status", Map.of(), 5000);
        DevBridgeClient.getJsonWithAutoRefresh(ctx, "/api/chat", 5000);
      }
    }
  `);
  const res = reconcileRouteContract({
    gatewayRoutes: gw.routes,
    androidRoutes: an.routes,
    gatewayOnlyExceptions: [],
    androidOnlyExceptions: [],
    dispatchPrefixes: [],
  });
  assert.equal(res.ok, false, "错 HTTP 方法必须失败");
  assert.ok(res.methodMismatches.some((m) => m.includes("/api/status")), `应报 /api/status 方法错配: ${res.errors}`);
  assert.ok(res.methodMismatches.some((m) => m.includes("/api/chat")), `应报 /api/chat 方法错配: ${res.errors}`);
});

test("反例 2：漏登记动态后缀必红（Gateway 新增未配对动态 op 或 Android 扩展未登记后缀）", () => {
  // 2a) Gateway /api/usage/* 新增 op === "export2" 但未配对也未登记例外
  const gw = extractGatewayRoutesFromCode("usage.mjs", `
    export async function routeUsage(req, res, u, p) {
      if (req.method === "POST" && p.startsWith("/api/usage/")) {
        const op = p.slice(11);
        if (op === "set") return 1;
        if (op === "export2") return 1;
      }
      return null;
    }
  `);
  const an = extractAndroidRoutesFromCode("NativeUsageClient.java", `
    class NativeUsageClient {
      void call(Context ctx) {
        DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/usage/set", Map.of(), 5000);
      }
    }
  `);
  const resA = reconcileRouteContract({
    gatewayRoutes: gw.routes,
    androidRoutes: an.routes,
    gatewayOnlyExceptions: [],
    androidOnlyExceptions: [],
    dispatchPrefixes: [],
  });
  assert.equal(resA.ok, false, "Gateway 新增未登记动态后缀必须失败");
  assert.ok(resA.missingInAndroid.some((m) => m.includes("POST /api/usage/export2")), `应报漏登记动态后缀: ${resA.errors}`);

  // 2b) Android 动态动作白名单加入 "rollback"，但 Gateway 未实现 /api/components/rollback
  const gwB = extractGatewayRoutesFromCode("components.mjs", `
    async function handleComponents(req, res, p, u) {
      if (req.method !== "POST") return 1;
      if (p === "/api/components/install") return 1;
      if (p === "/api/components/cancel") return 1;
    }
  `);
  const anB = extractAndroidRoutesFromCode("NativeExtClient.java", `
    class NativeExtClient {
      void componentAction(Context ctx, String action) {
        if (!"install".equals(action) && !"cancel".equals(action) && !"rollback".equals(action)) return;
        DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/components/" + action, Map.of(), 5000);
      }
    }
  `);
  const resB = reconcileRouteContract({
    gatewayRoutes: gwB.routes,
    androidRoutes: anB.routes,
    gatewayOnlyExceptions: [],
    androidOnlyExceptions: [],
    dispatchPrefixes: [],
  });
  assert.equal(resB.ok, false, "Android 白名单多出未实现动态后缀必须失败");
  assert.ok(resB.missingInGateway.some((m) => m.includes("POST /api/components/rollback")), `应报 /api/components/rollback 缺失: ${resB.errors}`);
});

test("反例 3：未登记容器虚拟路径必红", () => {
  const an = extractAndroidRoutesFromCode("CustomToolPanel.java", `
    class CustomToolPanel {
      private static final String ENTRY = "/custom.html", DATA = "/api/unregistered-virtual";
      void open() {
        new ToolWebPane(ctx, ENTRY, ASSETS, assets, (p, r) -> read(p), null, null, ToolWebPane.Policy.DOCUMENT);
      }
    }
  `);
  assert.ok(an.virtualPaths.some((v) => v.template === "/api/unregistered-virtual"), "应自动提取容器虚拟路径");
  const res = reconcileRouteContract({
    gatewayRoutes: [],
    androidRoutes: an.routes,
    androidVirtualPaths: an.virtualPaths,
    gatewayOnlyExceptions: [],
    androidOnlyExceptions: [],
    dispatchPrefixes: [],
  });
  assert.equal(res.ok, false, "未登记虚拟路径必须失败");
  assert.ok(res.unregisteredVirtualPaths.some((m) => m.includes("/api/unregistered-virtual")), `应报未登记虚拟路径: ${res.errors}`);
});

test("反例 4：未识别/未归属路由表达式必红（Gateway 动态拼接 + Android 无白名单后缀 + Android 孤立 /api/ 字面量）", () => {
  // 4a) Gateway 动态拼接 p.startsWith("/api/" + dyn) 与模板字面量
  const gwDyn = extractGatewayRoutesFromCode("bad-gw.mjs", `
    export async function routeBad(req, res, u, p) {
      if (p.startsWith("/api/" + dynPrefix)) return 1;
      if (p === \`/api/\${dynName}\`) return 1;
      return null;
    }
  `);
  assert.ok(gwDyn.unrecognized.length >= 2, `Gateway 动态路由表达式必须被标为未识别: ${JSON.stringify(gwDyn.unrecognized)}`);

  // 4b) Android 无白名单守卫的动态后缀拼接 "/api/foo/" + action
  const anDyn = extractAndroidRoutesFromCode("BadClient.java", `
    class BadClient {
      void call(Context ctx, String action) {
        DevBridgeClient.postJsonWithAutoRefresh(ctx, "/api/foo/" + action, Map.of(), 5000);
      }
    }
  `);
  assert.ok(anDyn.unrecognized.length >= 1, `Android 无白名单动态后缀必须标为未识别: ${JSON.stringify(anDyn.unrecognized)}`);

  // 4c) Android 出现未归属的 /api/mystery 字面量
  const anStray = extractAndroidRoutesFromCode("StrayClient.java", `
    class StrayClient {
      String mystery() { return "/api/mystery/untracked"; }
    }
  `);
  assert.ok(anStray.unrecognized.length >= 1, `Android 未归属 /api/ 字面量必须标为未识别: ${JSON.stringify(anStray.unrecognized)}`);

  const res = reconcileRouteContract({
    gatewayRoutes: gwDyn.routes,
    gatewayUnrecognized: gwDyn.unrecognized,
    androidRoutes: [...anDyn.routes, ...anStray.routes],
    androidUnrecognized: [...anDyn.unrecognized, ...anStray.unrecognized],
    gatewayOnlyExceptions: [],
    androidOnlyExceptions: [],
    dispatchPrefixes: [],
  });
  assert.equal(res.ok, false, "存在未识别/未归属路由表达式必须失败");
  assert.ok(res.errors.some((e) => e.includes("[gateway-unrecognized]")));
  assert.ok(res.errors.some((e) => e.includes("[android-unrecognized]")));
});

test("反例 5：主机操作子集越界与陈旧例外必红", () => {
  const realPriv = fs.readFileSync(path.join(REPO, "android/java/ha/chi/neo/Priv.java"), "utf8");
  const badDevside = `
    export async function routeDevside(req, res, u, p) {
      if (p.startsWith("/api/app/")) {
        const APP_GET_OPS = new Set(["upd_status", "rogue_unlisted_op"]);
        const APP_POST_OPS = new Set(["upd_status"]);
        const APP_FIELDS = { unknown_field_op: {} };
      }
    }
  `;
  const hostRes = validateHostOpSubset({ devsideSrc: badDevside, privSrc: realPriv });
  assert.equal(hostRes.ok, false, "主机操作子集越界/重叠加未注册字段必须失败");
  assert.ok(hostRes.errors.some((e) => e.includes("rogue_unlisted_op")));
  assert.ok(hostRes.errors.some((e) => e.includes("both APP_GET_OPS and APP_POST_OPS")));
  assert.ok(hostRes.errors.some((e) => e.includes("APP_FIELDS.unknown_field_op")));

  // 陈旧例外：已被 Android 消费的路由仍留在 GATEWAY_ONLY_EXCEPTIONS 必红
  const staleRes = reconcileRouteContract({
    gatewayRoutes: [{ method: "GET", template: "/api/status", source: "caps.mjs" }],
    androidRoutes: [{ method: "GET", template: "/api/status", source: "MainActivity.java" }],
    gatewayOnlyExceptions: [{
      method: "GET",
      template: "/api/status",
      category: "compat_snapshot",
      owner: "test",
      reason: "stale",
      reviewCondition: "now",
    }],
    androidOnlyExceptions: [],
    dispatchPrefixes: [],
  });
  assert.equal(staleRes.ok, false, "陈旧例外必须失败");
  assert.ok(staleRes.errors.some((e) => e.includes("[stale-gateway-exception]")));
});
