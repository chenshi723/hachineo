// ─────────────────────────────────────────────────────────────────────
//  acp-tools.mjs —— ACP 工具分类、文本提取、权限映射、用量与守卫适配（L0 零内部依赖）
// ─────────────────────────────────────────────────────────────────────

/** 从 ACP content / rawOutput / diff 块提取可读文本 */
export function acpTextOf(content, depth = 0) {
  if (content == null || depth > 6) return "";
  if (typeof content === "string") return content;
  if (typeof content === "number" || typeof content === "boolean") return String(content);
  if (Array.isArray(content)) return content.map((x) => acpTextOf(x, depth + 1)).filter(Boolean).join("\n");
  if (typeof content === "object") {
    if (content.type === "diff") {
      const head = content.path ? `--- ${content.path}\n` : "";
      const oldS = typeof content.oldText === "string" ? content.oldText : "";
      const newS = typeof content.newText === "string" ? content.newText : "";
      const parts = [];
      if (oldS) parts.push(oldS.split("\n").slice(0, 40).map((l) => "- " + l).join("\n"));
      if (newS) parts.push(newS.split("\n").slice(0, 40).map((l) => "+ " + l).join("\n"));
      return head + parts.join("\n");
    }
    if (content.type === "terminal" && content.terminalId) {
      return `[terminal ${content.terminalId}]`;
    }
    if (typeof content.text === "string") return content.text;
    if (content.content !== undefined) return acpTextOf(content.content, depth + 1);
    if (typeof content.output === "string") return content.output;
    if (typeof content.stdout === "string" || typeof content.stderr === "string") {
      return [content.stdout, content.stderr].filter(Boolean).join("\n");
    }
    if (typeof content.message === "string") return content.message;
    if (typeof content.result === "string") return content.result;
    // 兜底结构化对象（如 rawOutput 是纯 JSON）
    try {
      const s = JSON.stringify(content, null, 2);
      if (s && s !== "{}") return s.length > 8000 ? s.slice(0, 8000) + "\n…" : s;
    } catch { /* 不可序列化对象回退空串 */ }
  }
  return "";
}

const TOOL_MEM_OUT_MAX = 256 << 10; // 工具单条内存缓冲封顶 256 KB，防无限增长（P1-11）
const MERGE_OVERLAP_MAX = 4096;     // 重叠扫描最大 4 KB，杜绝 O(N²) 卡死事件循环（P1-11）

/** 合并工具输出：兼容增量追加与全量覆盖两种更新方式。
 *  重叠增量（next 的前缀与 prev 的后缀重叠，如 abc + bcd）只补新尾巴，不拼重复（MIG-20 + P1-11）。 */
export function mergeToolOutput(prev, next) {
  if (!next) return prev || "";
  if (!prev) return next.length > TOOL_MEM_OUT_MAX ? next.slice(-TOOL_MEM_OUT_MAX) : next;
  if (next === prev || prev.endsWith(next)) return prev;
  if (next.startsWith(prev)) return next.length > TOOL_MEM_OUT_MAX ? next.slice(-TOOL_MEM_OUT_MAX) : next;
  let merged = null;
  const max = Math.min(prev.length, next.length, MERGE_OVERLAP_MAX);
  for (let n = max; n > 0; n--) {
    if (prev.endsWith(next.slice(0, n))) { merged = prev + next.slice(n); break; }
  }
  if (merged == null) merged = prev + (prev.endsWith("\n") ? "" : "\n") + next;
  return merged.length > TOOL_MEM_OUT_MAX ? merged.slice(-TOOL_MEM_OUT_MAX) : merged;
}

/** 权限选项按 kind/optionId 精确匹配（MIG-21 + C-02）：
 *  disallow/reject/deny 永不被当允许项；
 *  always=true 优先 allow_always/allow_session；always=false 优先 allow_once/allow，
 *  若选项中仅有 allow_always/allow_session（或明确 allow 类且非 reject/disallow）则兜底返回，避免权限卡失配。 */
const acpOptKind = (o) => String(o?.kind || o?.optionId || "").trim().toLowerCase();
const isAcpAllowOpt = (o) => /^(allow_once|allow)$/.test(acpOptKind(o));
export const isAcpAllowAlwaysOpt = (o) => /^(allow_always|allow_session)$/.test(acpOptKind(o));
export const isAcpRejectOpt = (o) => /^(reject_once|reject_always|reject|deny|deny_once|deny_always|disallow|disallow_once|disallow_always)$/.test(acpOptKind(o));
const isAcpDenyishOpt = (o) => isAcpRejectOpt(o) || /(?:^|[^a-z])(?:reject|deny|disallow)(?:$|[^a-z])/.test(acpOptKind(o));
const isAcpAllowishOpt = (o) => !isAcpDenyishOpt(o) && /(?:^|[_-])allow(?:$|[_-])/.test(acpOptKind(o));

export function pickAcpAllowOption(options, always = false, { allowAlwaysFallback = true } = {}) {
  const list = Array.isArray(options) ? options : [];
  if (always) {
    const hitAlways = list.find(isAcpAllowAlwaysOpt);
    if (hitAlways) return hitAlways;
  }
  const allow = list.find(isAcpAllowOpt);
  if (allow) return allow;
  if (always || allowAlwaysFallback) {
    const fallbackAlways = list.find(isAcpAllowAlwaysOpt);
    if (fallbackAlways) return fallbackAlways;
  }
  const allowish = list.find((o) => isAcpAllowishOpt(o) && (always || allowAlwaysFallback || !isAcpAllowAlwaysOpt(o)));
  if (allowish) return allowish;
  const first = list[0];
  if (!first || isAcpDenyishOpt(first)) return undefined;
  if (!always && !allowAlwaysFallback && isAcpAllowAlwaysOpt(first)) return undefined;
  return first;
}

/** 预判空闲期到来的 session/update 是否会产生实质内容（防取消后的迟到旧工具帧或空文本触发 0 字幻影 idleBurst） */
export function shouldOpenIdleBurst(kind, upd, entry, idleWakeKinds) {
  if (!idleWakeKinds?.has(kind)) return false;
  if (kind === "tool_call" || kind === "tool_call_update") {
    const tid = String(upd?.toolCallId || upd?.id || "");
    if (!tid) return false;
    if (entry?.knownToolIds?.has(tid)) return false;
    return true;
  }
  if (kind === "agent_message" || kind === "agent_message_chunk" || kind === "text_delta"
    || kind === "agent_thought" || kind === "agent_thought_chunk" || kind === "thinking_delta") {
    const mid = upd?.messageId ? String(upd.messageId) : "";
    if (mid && entry?.replayMessageIds?.has(mid)) return false;
    const txt = acpTextOf(upd?.content ?? upd?.summary ?? upd?.text);
    return txt.length > 0;
  }
  return true;
}

/** 将 ACP 模式名映射为前端识别的权限模式 */
export function mapAcpModeToUi(mode) {
  const m = String(mode || "").trim();
  if (!m) return "";
  if (/bypass|yolo|auto_approve|always/i.test(m)) return "bypassPermissions";
  if (/accept[-_ ]?edit|auto[-_ ]?edit/i.test(m)) return "acceptEdits";
  if (/plan/i.test(m)) return "plan";
  if (/auto/i.test(m)) return "auto";
  if (/default|ask|review/i.test(m)) return "default";
  return m;
}

export function mapUiModeToAcp(permMode, availableModes) {
  const ids = Array.isArray(availableModes) ? availableModes.map((m) => String(m?.id || m?.value || "")).filter(Boolean) : [];
  const pick = (...candidates) => {
    if (!ids.length) return candidates[0];
    for (const c of candidates) if (ids.includes(c)) return c;
    return "";
  };
  switch (permMode) {
    case "bypassPermissions":
      // agy acp 1.5.13 声明的模式是 default / accept-edits / plan：没有服务端 bypassPermissions 时
      // 优先切到 accept-edits 减少写文件往返，其余命令权限由 onRequest 自动放行
      return pick("bypassPermissions", "yolo", "auto_approve", "accept-edits", "acceptEdits", "default");
    case "acceptEdits":
      return pick("accept-edits", "acceptEdits", "default");
    case "plan":
      return pick("plan", "default");
    case "auto":
      return pick("auto", "accept-edits", "acceptEdits", "default");
    default:
      return pick("default");
  }
}

/** 解析 ACP 用量对象（兼容 usage_update 单步快照与 session/prompt 整轮累计 usage） */
export function extractAcpUsage(u, prev = null, { isTurnTotal = false, ignoreWindow = false } = {}) {
  if (!u || typeof u !== "object") return prev;
  const inp = Number(u.inputTokens ?? u.promptTokens ?? u.input_tokens ?? 0) || 0;
  const cached = Number(u.cachedReadTokens ?? u.cacheReadTokens ?? u.cache_read_input_tokens ?? 0) || 0;
  const out = Number(u.outputTokens ?? u.completionTokens ?? u.output_tokens ?? 0) || 0;
  const total = Number(u.totalTokens ?? u.total_tokens ?? 0) || 0;
  const hasUsed = u.used !== undefined || u.contextTokens !== undefined || u.context_tokens !== undefined;
  const used = hasUsed ? (Number(u.used ?? u.contextTokens ?? u.context_tokens ?? 0) || 0) : -1;
  const win = ignoreWindow ? 0 : (Number(u.size ?? u.contextWindow ?? u.context_window ?? 0) || 0);
  const prevWin = ignoreWindow ? 0 : (Number(prev?.context_window || 0) || 0);
  const nextWin = win > 0 ? win : prevWin;

  // promptRes.usage 是整轮所有工具调用的累加和，绝不能覆盖 usage_update 报出的单步真实上下文占用
  let ctx = prev?.context_tokens || 0;
  if (used > 0) {
    ctx = used;
  } else if (!hasUsed && !isTurnTotal && inp + cached > 0) {
    ctx = inp + cached;
  } else if (!hasUsed && !isTurnTotal && total > out) {
    ctx = total - out;
  }
  // C16：全程无 usage_update 时，整轮累计值（inputTokens/totalTokens）只是“这一轮一共用了多少”，
  // 不是“当前上下文占了多少”——不得把它冒充成单步 context_tokens。没有单步依据时就留空，
  // 由调用方按“未知”处理，而不是拿累计值去画上下文条、比自动压缩线。

  if (ctx <= 0 && out <= 0 && inp <= 0 && nextWin <= 0) return prev;
  return {
    input_tokens: inp || prev?.input_tokens || 0,
    ...(cached > 0 ? { cache_read_input_tokens: cached } : (prev?.cache_read_input_tokens ? { cache_read_input_tokens: prev.cache_read_input_tokens } : {})),
    output_tokens: out || prev?.output_tokens || 0,
    ...(ctx > 0 ? { context_tokens: ctx } : {}),
    ...(nextWin > 0 ? { context_window: nextWin } : {}),
  };
}

/** 识别 agy 原生工具规范名：真实 agy acp 的 tool_call.title 常带 "Run " 前缀（如 "Run invoke_subagent"），
 *  且 run_command 的 title 直接是命令行原文；先剥 "run " 前缀，再按 rawInput 字段兜底识别。 */
export function classifyAcpTool(rawName, input, output = "") {
  const norm = String(rawName || "").trim().toLowerCase().replace(/^run\s+/, "");
  const mKnown = /^(invoke_subagent|run_workflow|send_message|manage_subagents|run_command|manage_task|schedule)(?:\s+|$)/.exec(norm);
  if (mKnown) {
    return mKnown[1];
  }
  const inp = input && typeof input === "object" ? input : {};
  if (typeof inp.TypeName === "string" && typeof inp.Prompt === "string") return "invoke_subagent";
  if (typeof inp.Script === "string" || typeof inp.ScriptPath === "string") return "run_workflow";
  if (typeof inp.Recipient === "string" && typeof inp.Message === "string") return "send_message";
  if (typeof inp.Action === "string" && Array.isArray(inp.ConversationIds)) return "manage_subagents";
  if (typeof inp.TaskId === "string" && typeof inp.Action === "string") return "manage_task";
  if (typeof inp.Action === "string" && /^(status|send_input)$/i.test(inp.Action)) return "manage_task";
  const out = String(output || "");
  if (/^No background tasks are currently running\./m.test(out)) return "manage_task";
  if (typeof inp.Action === "string") {
    const la = inp.Action.toLowerCase();
    if (la === "kill_all") return "manage_subagents";
    if (la === "list") {
      if (/\bTaskId\b|\btask-\d+\b/i.test(out)) return "manage_task";
      if (/no active (?:direct )?subagents?|conversationId/i.test(out)) return "manage_subagents";
      return "";
    }
    if (la === "kill") return "manage_subagents";
  }
  if (typeof inp.CommandLine === "string") return "run_command";
  if (typeof inp.CronExpression === "string" || typeof inp.DurationSeconds === "number") return "schedule";
  if (/^Tool is running (?:as a background task|in the background)\b/m.test(out)) return "run_command";
  return "";
}

/** 将 ACP tool_call / tool_call_update 的 title/name/kind/rawInput 归一为简短工具名：
 *  agy acp 常把完整命令行或 "Run <tool>" 放进 upd.title，保留简短阶段标题，其余归一为规范工具名。 */
export function resolveAcpToolName(upd, input) {
  const inp = input && typeof input === "object" ? input : {};
  const rawName = String(upd?.name || "").trim();
  if (rawName && !/[\r\n]/.test(rawName) && rawName !== inp.CommandLine && rawName !== inp.command) {
    return rawName;
  }
  const title = String(upd?.title || "").trim();
  const kind = String(upd?.kind || "").trim();
  const classified = classifyAcpTool(title, inp);
  if (classified) {
    const lower = title.toLowerCase();
    if (title && !/[\r\n]/.test(title) && title.length <= 48
      && (lower === classified || (lower.startsWith(classified) && /^\s+\([^)]+\)$/.test(title.slice(classified.length))))) {
      return title;
    }
    return classified;
  }
  const runTitle = /^run\s+([A-Za-z0-9_.:-]+)$/i.exec(title);
  if (runTitle) return runTitle[1];
  const fileTarget = typeof inp.Path === "string" && inp.Path.trim() ? inp.Path.trim()
    : (typeof inp.TargetFile === "string" && inp.TargetFile.trim() ? inp.TargetFile.trim()
      : (typeof inp.file_path === "string" && inp.file_path.trim() ? inp.file_path.trim() : ""));
  if (fileTarget) {
    if ((Array.isArray(inp.ReplacementChunks) && inp.ReplacementChunks.length) || (Array.isArray(inp.edits) && inp.edits.length)) return "multi_replace_file_content";
    if (Array.isArray(inp.Edits) && inp.Edits.length) return "edit_file";
    if (Array.isArray(inp.ReplacementChunks) || Array.isArray(inp.edits)) return "multi_replace_file_content";
    if (Array.isArray(inp.Edits)) return "edit_file";
    if (inp.Target !== undefined || inp.Replacement !== undefined || inp.TargetContent !== undefined || inp.ReplacementContent !== undefined || inp.old_string !== undefined || inp.new_string !== undefined) return "edit_file";
    if (inp.Content !== undefined || inp.CodeContent !== undefined || inp.content !== undefined || inp.Overwrite !== undefined) return "write_file";
    const lk = kind.toLowerCase();
    if (lk === "write") return "write_file";
    if (lk === "edit") return "edit_file";
    if (lk === "read" || /^read\b/i.test(title) || !title || /[\r\n]/.test(title) || title.length > 40) return "read_file";
  }
  if (typeof inp.query === "string" && !inp.url && (!title || /\s/.test(title) || title.length > 40)) return "search_web";
  if (Array.isArray(inp.questions) && (!title || /\s/.test(title) || title.length > 40)) return "ask_question";
  if (Array.isArray(inp.steps) && (!title || /\s/.test(title) || title.length > 40)) return "update_steps";
  if (title && !/[\r\n]/.test(title) && title.length <= 40 && title !== inp.CommandLine && title !== inp.command) {
    if (!/\s/.test(title) || /^[a-z0-9_.-]+(?:\s+\([^)]+\))$/i.test(title)) return title;
  }
  if (typeof inp.CommandLine === "string") return "run_command";
  if (typeof inp.command === "string") return "Bash";
  if (Array.isArray(inp.Edits)) return "edit_file";
  if (kind) {
    const k = kind.toLowerCase();
    if (k === "execute") return "run_command";
    if (k === "read") return "read_file";
    if (k === "edit") return "edit_file";
    return kind;
  }
  return title || "Tool";
}

/** 识别 agy 1.5.13 将取消步骤（CORTEX_STEP_STATUS_CANCELED=6）映射为 status="failed" 时的固定文面 */
export function isAcpCanceledToolOutput(text) {
  const s = String(text || "").trim();
  return /^(?:Tool execution was canceled\b|Command was terminated by signal or canceled\.)/m.test(s);
}

const ACP_TOOL_WRITE_EDIT = new Set(["edit", "write", "multiedit", "notebookedit", "write_file", "edit_file", "replace_file_content", "multi_replace_file_content", "write file", "edit file", "replace file"]);
const ACP_TOOL_EXEC = new Set(["bash", "powershell", "run_command", "run_shell", "run command", "run shell"]);
const ACP_TOOL_WEB_FETCH = new Set(["webfetch", "web_fetch", "read_url_content", "fetch_url", "web fetch", "read url content"]);
const ACP_TOOL_WEB_SEARCH = new Set(["websearch", "web_search", "search_web", "web search", "search web"]);

export function acpToolGroups(name, kind) {
  const g = new Set();
  const n = String(name || "").trim().toLowerCase();
  const k = String(kind || "").trim().toLowerCase();
  const base = n.replace(/\(.*\)$/, "").trim();
  if (base) g.add(base);
  if (n) g.add(n);
  if (k) g.add(k);
  if (ACP_TOOL_WRITE_EDIT.has(base) || /^(?:write|edit|replace)\s+file/i.test(base) || k === "edit" || k === "write") g.add("__write_edit__");
  if (ACP_TOOL_EXEC.has(base) || /^run\s+(?:command|shell)/i.test(base) || k === "execute") g.add("__exec__");
  if (ACP_TOOL_WEB_FETCH.has(base) || k === "fetch") g.add("__web_fetch__");
  // 注意：不把 kind==="search" 归入 __web_search__，避免禁用 WebSearch 时误伤本地 grep_search/find_by_name（S-2）
  if (ACP_TOOL_WEB_SEARCH.has(base)) g.add("__web_search__");
  return g;
}

export function isAcpToolDisallowed(toolName, toolKind, disallowedTools) {
  if (!Array.isArray(disallowedTools) || !disallowedTools.length) return false;
  const target = acpToolGroups(toolName, toolKind);
  for (const raw of disallowedTools) {
    const rule = acpToolGroups(raw, "");
    for (const tok of rule) {
      if (target.has(tok)) return true;
    }
  }
  return false;
}

export function isAcpToolAllowed(toolName, toolKind, allowedTools) {
  if (!Array.isArray(allowedTools) || !allowedTools.length) return false;
  const target = acpToolGroups(toolName, toolKind);
  for (const raw of allowedTools) {
    const s = String(raw || "").trim();
    // P1-A：带括号作用域规则（如 Bash(git status:*)、Edit(docs/**)）在 ACP 下无法按参数安全匹配，一律跳过不放宽为整类放行
    if (!s || s.includes("(")) continue;
    const rule = acpToolGroups(s, "");
    for (const tok of rule) {
      if (target.has(tok)) return true;
    }
  }
  return false;
}

const ACP_HUMAN_TOOL_NAMES = new Set(["askuserquestion", "ask_question", "exitplanmode", "exit_plan_mode"]);
const normAcpTool = (raw) => String(raw || "").trim().toLowerCase().replace(/^run\s+/, "").replace(/\(.*\)$/, "").trim();
export const isAcpHumanTool = (...names) => names.some((raw) => ACP_HUMAN_TOOL_NAMES.has(normAcpTool(raw)));
const ACP_DEVICE_TOOL_RE = /^(?:mcp__?(?:device|droidhand)__?|mcp:(?:device|droidhand)\/|(?:device|droidhand)\/|dh_(?:act|observe|batch|manage)$)/i;
export const isAcpDeviceTool = (...names) => names.some((raw) => { const n = normAcpTool(raw); return Boolean(n && ACP_DEVICE_TOOL_RE.test(n)); });
const ACP_MCP_TOOL_RE = /^(?:mcp__|mcp_|mcp:|list_resources$|read_resource$)/i;
export const isAcpMcpTool = (t) => Boolean(t && !classifyAcpTool(t.name, t.input, t.output) && !acpToolGroups(t.name, t.kind).has("__exec__") && (String(t.kind || "").trim().toLowerCase() === "mcp" || [t.name, t.rawName, t.rawTitle].some((r) => { const n = normAcpTool(r); return Boolean(n && (ACP_MCP_TOOL_RE.test(n) || ACP_DEVICE_TOOL_RE.test(n))); })));

/** 将 ACP 工具名与 rawInput 适配为 cc-guard（judge）期望的 Claude 工具形状（2.1） */
export function acpToGuardInput(toolTitle, tcInput, { toolRaw = "", toolKind = "" } = {}) {
  const inp = tcInput && typeof tcInput === "object" ? tcInput : {};
  const rawStr = String(toolRaw || "").trim();
  const titleStr = String(toolTitle || "").trim();
  if (/^mcp__device__/.test(rawStr)) return { tool: rawStr, input: inp };
  if (/^mcp__device__/.test(titleStr)) return { tool: titleStr, input: inp };
  const norm = (s) => String(s || "").trim().toLowerCase().replace(/^run\s+/, "").replace(/\(.*\)$/, "").trim();
  const n = norm(titleStr) || norm(rawStr);
  const k = String(toolKind || "").trim().toLowerCase();

  const filePath = inp.file_path ?? inp.TargetFile ?? inp.Path ?? inp.AbsolutePath ?? inp.path ?? "";
  const searchPath = inp.SearchPath ?? inp.SearchDirectory ?? inp.DirectoryPath ?? inp.path ?? inp.Path ?? inp.file_path ?? "";

  if (ACP_TOOL_EXEC.has(n) || /^run\s+(?:command|shell)/i.test(n) || k === "execute"
    || typeof inp.CommandLine === "string" || typeof inp.command === "string" || typeof inp.cmd === "string") {
    return { tool: "Bash", input: { command: inp.CommandLine ?? inp.command ?? inp.cmd ?? "" } };
  }
  // 优先按真实载荷结构判定写/改工具，避免展示用 toolTitle 丢弃 ReplacementChunks/edits 或把长标题写入降级为 Read
  if (Array.isArray(inp.edits) || Array.isArray(inp.Edits) || Array.isArray(inp.ReplacementChunks) || n === "multi_replace_file_content" || n === "multiedit") {
    const edits = Array.isArray(inp.edits) && inp.edits.length
      ? inp.edits
      : (Array.isArray(inp.Edits) && inp.Edits.length
        ? inp.Edits.map((c) => ({
            old_string: c?.Target ?? c?.TargetContent ?? c?.old_string ?? "",
            new_string: c?.Replacement ?? c?.ReplacementContent ?? c?.new_string ?? "",
          }))
        : (Array.isArray(inp.ReplacementChunks) && inp.ReplacementChunks.length
          ? inp.ReplacementChunks.map((c) => ({
              old_string: c?.TargetContent ?? c?.Target ?? "",
              new_string: c?.ReplacementContent ?? c?.Replacement ?? "",
            }))
          : []));
    return { tool: "MultiEdit", input: { file_path: filePath, edits } };
  }
  if (n === "notebookedit") {
    return {
      tool: "NotebookEdit",
      input: {
        notebook_path: inp.notebook_path ?? filePath,
        new_source: inp.new_source ?? inp.Content ?? inp.content ?? "",
      },
    };
  }
  if (inp.ReplacementContent !== undefined || inp.Replacement !== undefined || inp.new_string !== undefined
    || inp.TargetContent !== undefined || inp.Target !== undefined || inp.old_string !== undefined
    || n === "edit_file" || n === "replace_file_content" || n === "edit file" || n === "replace file" || n === "edit") {
    return {
      tool: "Edit",
      input: {
        file_path: filePath,
        old_string: inp.TargetContent ?? inp.Target ?? inp.old_string ?? "",
        new_string: inp.ReplacementContent ?? inp.Replacement ?? inp.new_string ?? "",
      },
    };
  }
  if (inp.CodeContent !== undefined || inp.Content !== undefined || inp.content !== undefined
    || n === "write_file" || n === "write file" || n === "write" || n === "write_to_file" || k === "write") {
    return { tool: "Write", input: { file_path: filePath, content: inp.CodeContent ?? inp.Content ?? inp.content ?? "" } };
  }
  if (k === "edit") {
    return { tool: "Edit", input: { file_path: filePath, old_string: "", new_string: "" } };
  }
  if (n === "read_file" || n === "read file" || n === "read" || n === "view_file" || n === "view_file_outline" || n === "view_code_item" || /^read\b/i.test(n)) {
    return { tool: "Read", input: { file_path: filePath } };
  }
  if (n === "grep_search" || n === "grep") {
    return { tool: "Grep", input: { path: searchPath, pattern: inp.Query ?? inp.query ?? inp.Pattern ?? inp.pattern ?? "" } };
  }
  if (n === "find_by_name" || n === "list_dir" || n === "glob") {
    return { tool: "Glob", input: { path: searchPath, pattern: inp.Pattern ?? inp.pattern ?? "", glob: inp.glob ?? "" } };
  }
  return {
    tool: "Read",
    input: {
      file_path: filePath,
      path: searchPath,
      pattern: inp.Query ?? inp.query ?? inp.Pattern ?? inp.pattern ?? "",
      glob: inp.glob ?? "",
    },
  };
}

export function ensureTurnSegments(state) {
  if (!state) return [];
  if (!Array.isArray(state.segments)) state.segments = [];
  return state.segments;
}

export function pushThinkingSegment(state, text) {
  if (!state || !text) return;
  const segs = ensureTurnSegments(state);
  const last = segs[segs.length - 1];
  if (last && last.type === "thinking") last.thinking += text;
  else segs.push({ type: "thinking", thinking: text });
}

export function pushTextSegment(state, text) {
  if (!state || !text) return;
  const segs = ensureTurnSegments(state);
  const last = segs[segs.length - 1];
  if (last && last.type === "text") last.text += text;
  else segs.push({ type: "text", text });
}

function findToolSegment(state, id) {
  if (!state || !Array.isArray(state.segments)) return null;
  for (let i = state.segments.length - 1; i >= 0; i--) {
    const s = state.segments[i];
    if (s && s.type === "tool_use" && s.id === id) return s;
  }
  return null;
}

export function pushToolSegment(state, rec) {
  if (!state || !rec) return;
  const segs = ensureTurnSegments(state);
  segs.push({
    type: "tool_use",
    id: rec.id,
    name: rec.name,
    input: rec.input && typeof rec.input === "object" ? { ...rec.input } : {},
    status: rec.status || "pending",
    result: null,
    _startedAt: rec.startedAt || Date.now(),
  });
}

export function patchToolSegmentMeta(state, rec) {
  if (!state || !rec) return;
  const seg = findToolSegment(state, rec.id);
  if (!seg) return;
  seg.name = rec.name;
  seg.input = rec.input && typeof rec.input === "object" ? { ...rec.input } : {};
  if (rec.status) seg.status = rec.status;
}

export function patchToolSegmentResult(state, tool, maxOut = 20000) {
  if (!state || !tool) return;
  const seg = findToolSegment(state, tool.id);
  if (!seg) return;
  const isCancelled = !!tool.cancelled;
  const isErr = !isCancelled && !!tool.isError;
  seg.status = isCancelled ? "cancelled" : isErr ? "error" : "done";
  if (seg._startedAt) seg._elapsedMs = Math.max(0, Date.now() - seg._startedAt);
  seg.result = {
    text: String(tool.output || "").slice(0, maxOut),
    is_error: isErr,
    ...(isCancelled ? { cancelled: true } : {}),
  };
}

export function appendAgMarkSegment(state, ev) {
  if (!state || !state.promptSent || !ev || ev.type !== "ag" || ev.k !== "done") return;
  if (ev.by && ev.by !== "main") return;
  const name = String(ev.name || ev.id || "agent");
  const status = (ev.status === "failed" || ev.status === "error") ? "error" : (ev.status === "stopped" ? "stopped" : "done");
  const label = status === "error" ? "失败" : status === "stopped" ? "已停止" : "完成";
  const text = String(ev.text || `← ${name} ${label}`);
  const segs = ensureTurnSegments(state);
  segs.push({ type: "ag_mark", name, status, text });
}
