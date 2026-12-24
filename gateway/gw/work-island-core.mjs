// ── 工作岛核心：事件 → 脱敏状态文案 → 完成判定 ─────────────────────────────
// 纯逻辑，不碰进程、不读设置、不订阅总线；方便单元测试。
// 外面的 work-island.mjs 负责把它接到真实总线与 runs 上。
//
// 设计要点：
//  · 普通更新最多 1.5 秒一次，只保留最后一条；到时补发最后那条。
//  · 紧急态（perm_request / ask_question / AskUserQuestion / perm_resolved / error）
//    绕过 1.5 秒节流立刻推送，且待确认/待回答期间不被普通事件覆写（规避 #88/#97）。
//  · 支持单轮多权限计数（pendingPerms Map）与并行多会话优先级（有待确认优先，其次保活当前活跃轮）。
//  · 适配 HachiNeo ACP 事件流：phase(boot/wait/bg/think/text/tool/retry)、thinking_delta、
//    text_delta、update_steps(steps)、tasks、ag(spawn/resume)、session_created。
//  · 失败轮次（error / run_end.failed）结束时维持红色出错态，绝不翻绿报「任务完成」。
//  · 跳过空闲自动压缩（auto === "idle"），保留正常轮次与后台子代理唤醒（auto === "bg"）。
//  · 严格脱敏：工具表用 null 原型防原型链泄露，绝不转发路径、命令、错误原文、子任务描述或 MCP 工具名。
//  · 清单进度在同一轮内持续保留（直到清空或结束），让分段进度条稳定显示不闪烁。

const nullMap = (o) => Object.assign(Object.create(null), o);

const ZH_TOOLS = nullMap({
  Bash: "执行命令", Read: "读文件", Write: "写文件", Edit: "改文件", Glob: "找文件", Grep: "搜代码",
  WebSearch: "查资料", WebFetch: "读网页", Task: "子任务", Agent: "子任务", TodoWrite: "整理清单", NotebookEdit: "改笔记",
  TaskCreate: "整理清单", TaskUpdate: "整理清单", TaskList: "整理清单", TaskGet: "整理清单", Skill: "调用技能", KillShell: "收尾命令",
  AskUserQuestion: "等你回答", run_command: "执行命令", run_shell: "执行命令", read_file: "读文件", view_file: "读文件", list_dir: "列目录",
  write_file: "写文件", edit_file: "改文件", replace_file_content: "改文件", multi_replace_file_content: "改文件",
  find_by_name: "找文件", grep_search: "搜代码", search_web: "查资料", read_url_content: "读网页",
  invoke_subagent: "子任务", run_workflow: "子任务", send_message: "发消息", manage_task: "后台任务", manage_subagents: "子任务",
  schedule: "定时任务", ask_question: "等你回答", update_steps: "整理清单",
  ApplyPatch: "改文件", apply_patch: "改文件", FileChange: "改文件", file_change: "改文件",
  ImageView: "看图片", Sleep: "等待", ImageGeneration: "生成图片", McpTool: "调用扩展", SubAgent: "子任务", collab_agent: "子任务",
  "item/tool/requestUserInput": "等你回答", "mcpServer/elicitation/request": "等你填写", "item/permissions/requestApproval": "等你确认",
});

const EN_TOOL_NAMES = nullMap({
  Bash: "a command", Read: "a file", Write: "a file", Edit: "a file", Glob: "files", Grep: "code",
  WebSearch: "the web", WebFetch: "a page", Task: "a subtask", Agent: "a subtask", TodoWrite: "the list",
  TaskCreate: "the list", TaskUpdate: "the list", TaskList: "the list", TaskGet: "the list", NotebookEdit: "a notebook",
  Skill: "a skill", KillShell: "a command", AskUserQuestion: "a question", run_command: "a command", run_shell: "a command",
  read_file: "a file", view_file: "a file", list_dir: "a folder", write_file: "a file", edit_file: "a file",
  replace_file_content: "a file", multi_replace_file_content: "a file", find_by_name: "files", grep_search: "code",
  search_web: "the web", read_url_content: "a page", invoke_subagent: "a subtask", run_workflow: "a subtask",
  send_message: "a message", manage_task: "a task", manage_subagents: "a subtask", schedule: "a schedule",
  ask_question: "a question", update_steps: "the list",
  ApplyPatch: "a file", apply_patch: "a file", FileChange: "a file", file_change: "a file",
  ImageView: "an image", Sleep: "a pause", ImageGeneration: "an image", McpTool: "a tool", SubAgent: "a subtask", collab_agent: "a subtask",
  "item/tool/requestUserInput": "a question", "mcpServer/elicitation/request": "a form", "item/permissions/requestApproval": "permission",
});

const EN_TOOL_TITLES = nullMap({
  Bash: "Running", Read: "Reading", Write: "Writing", Edit: "Editing", Glob: "Finding", Grep: "Searching",
  WebSearch: "Searching", WebFetch: "Reading", Task: "Subtask", Agent: "Subtask", TodoWrite: "Updating list",
  TaskCreate: "Updating list", TaskUpdate: "Updating list", TaskList: "Updating list", TaskGet: "Updating list",
  NotebookEdit: "Editing", Skill: "Skill", KillShell: "Stopping", AskUserQuestion: "Question", run_command: "Running", run_shell: "Running",
  read_file: "Reading", view_file: "Reading", list_dir: "Listing", write_file: "Writing", edit_file: "Editing",
  replace_file_content: "Editing", multi_replace_file_content: "Editing", find_by_name: "Finding", grep_search: "Searching",
  search_web: "Searching", read_url_content: "Reading", invoke_subagent: "Subtask", run_workflow: "Subtask", send_message: "Messaging",
  manage_task: "Managing task", manage_subagents: "Subtask", schedule: "Scheduling", ask_question: "Question", update_steps: "Updating list",
  ApplyPatch: "Editing", apply_patch: "Editing", FileChange: "Editing", file_change: "Editing",
  ImageView: "Viewing", Sleep: "Waiting", ImageGeneration: "Generating", McpTool: "Using a tool", SubAgent: "Subtask", collab_agent: "Subtask",
  "item/tool/requestUserInput": "Question", "mcpServer/elicitation/request": "Waiting", "item/permissions/requestApproval": "Waiting",
});

const TOOL_STATE = nullMap({
  Bash: "running", KillShell: "running", run_command: "running", run_shell: "running", manage_task: "running",
  Read: "reading", Glob: "reading", Grep: "reading", read_file: "reading", view_file: "reading", list_dir: "reading", find_by_name: "reading", grep_search: "reading", ImageView: "reading",
  Write: "writing", Edit: "writing", NotebookEdit: "writing", write_file: "writing", edit_file: "writing", replace_file_content: "writing", multi_replace_file_content: "writing",
  ApplyPatch: "writing", apply_patch: "writing", FileChange: "writing", file_change: "writing", ImageGeneration: "writing",
  WebSearch: "searching", WebFetch: "searching", search_web: "searching", read_url_content: "searching",
  Task: "subtask", Agent: "subtask", invoke_subagent: "subtask", run_workflow: "subtask", manage_subagents: "subtask", SubAgent: "subtask", collab_agent: "subtask",
  Skill: "working", send_message: "working", Sleep: "working", McpTool: "working", schedule: "planning",
  ask_question: "waiting", AskUserQuestion: "waiting", "item/tool/requestUserInput": "waiting",
  "mcpServer/elicitation/request": "waiting", "item/permissions/requestApproval": "waiting",
  TaskCreate: "planning", TaskUpdate: "planning", TaskList: "planning", TaskGet: "planning", update_steps: "planning",
});

const lookup = (map, k) => (typeof k === "string" && Object.hasOwn(map, k) ? map[k] : "");
const toolState = (name) => lookup(TOOL_STATE, name) || "working";
const isQuestionTool = (name) => name === "ask_question" || name === "AskUserQuestion" || name === "item/tool/requestUserInput";
const NON_FATAL_ERROR_KINDS = new Set(["steer_failed", "store_write_failed", "perm_mode_switch_failed"]);
const isNonFatalError = (ev) => !!(ev && (ev.recoverable === true || NON_FATAL_ERROR_KINDS.has(ev.kind)));

const ZH = {
  working: "正在干活", done: "任务完成", waiting: "等你确认", askQuestion: "等你回答问题",
  boot: "正在准备…", start: "正在处理…", wait: "等模型回复…", think: "正在想…", text: "正在写回复…",
  plan: "制定计划…", resume: "继续…", compact: "整理上下文…", sub: "子任务…",
  tool: (n) => (n ? `用 ${n}…` : "调用工具…"),
  perm: (n) => (n ? `需要你确认：${n}` : "需要你确认"),
  bg: (n) => (n > 1 ? `后台任务还在跑（${n} 个）…` : "后台任务还在跑…"),
  error: "出错了", errorText: "这一轮出错了", retryText: "正在重连重试…", aborted: "已中止",
  idleTitle: "工作岛", idleText: "在后台等下一轮", took: (s) => `用时 ${s}`,
  titleBoot: "准备中", titleWait: "等模型", titleThink: "思考中", titleText: "写回复", titlePlan: "制定计划",
  titleRetry: "重试中", titleCompact: "整理上下文", titleSub: "子任务", titleBg: "后台任务", titleError: "出错了",
  todoTitle: "整理清单", todo: (d, t) => `清单 ${d}/${t}`,
  toolName: (n) => lookup(ZH_TOOLS, n), toolTitle: (n) => lookup(ZH_TOOLS, n) || "调用工具",
};

const EN = {
  working: "Working", done: "Done", waiting: "Waiting for you", askQuestion: "Waiting for your answer",
  boot: "Starting…", start: "Processing…", wait: "Waiting for the model…", think: "Thinking…", text: "Writing…",
  plan: "Planning…", resume: "Continuing…", compact: "Compacting context…", sub: "Subtask…",
  tool: (n) => (n ? `Using ${n}…` : "Using a tool…"),
  perm: (n) => (n ? `Waiting for approval: ${n}` : "Waiting for approval"),
  bg: (n) => (n > 1 ? `Background tasks running (${n})…` : "Background task still running…"),
  error: "Error", errorText: "This run hit an error", retryText: "Retrying connection…", aborted: "aborted",
  idleTitle: "Work Island", idleText: "Waiting for the next run", took: (s) => `Took ${s}`,
  titleBoot: "Starting", titleWait: "Waiting", titleThink: "Thinking", titleText: "Writing", titlePlan: "Planning",
  titleRetry: "Retrying", titleCompact: "Compacting", titleSub: "Subtask", titleBg: "Background", titleError: "Error",
  todoTitle: "Updating list", todo: (d, t) => `List ${d}/${t}`,
  toolName: (n) => lookup(EN_TOOL_NAMES, n), toolTitle: (n) => lookup(EN_TOOL_TITLES, n) || "Using a tool",
};

function humanDuration(sec, zh) {
  if (zh) return sec < 60 ? `${sec} 秒` : `${Math.floor(sec / 60)} 分 ${sec % 60} 秒`;
  return sec < 60 ? `${sec}s` : `${Math.floor(sec / 60)}m ${sec % 60}s`;
}

const countDone = (list) => list.filter((t) => t && (t.status === "completed" || t.status === "done")).length;

/** TodoWrite / update_steps 的清单进度：{ title, text, state, extra }；不是清单工具或空表返回 null */
function todoProgress(ev, l) {
  const todos = ev && ev.input && Array.isArray(ev.input.todos) ? ev.input.todos
    : (ev && ev.name === "update_steps" && ev.input && Array.isArray(ev.input.steps) ? ev.input.steps : null);
  if (!todos || !todos.length) return null;
  const total = todos.length;
  const done = countDone(todos);
  return { title: l.todoTitle, text: l.todo(done, total), state: "planning", extra: { todoDone: done, todoTotal: total } };
}

function isIdleAuto(run) {
  return !!(run && run.auto === "idle");
}

function runIdOf(run) {
  return (run && (run.id || run.runId)) || "";
}

function extractPermEntries(run) {
  const out = [];
  if (!run || !run.perms) return out;
  if (run.perms instanceof Map) {
    for (const [k, v] of run.perms.entries()) {
      out.push([String(k || (v && v.id) || out.length), String((v && (v.tool || v.name)) || "")]);
    }
  } else if (Array.isArray(run.perms)) {
    for (let i = 0; i < run.perms.length; i++) {
      const p = run.perms[i];
      if (!p) continue;
      out.push([String(p.id || i), String(p.tool || p.name || "")]);
    }
  }
  return out;
}

function permCount(run) {
  if (!run || !run.perms) return 0;
  if (typeof run.perms.size === "number") return run.perms.size;
  return Array.isArray(run.perms) ? run.perms.length : 0;
}

/** 从候选活跃轮次中选出最值得上岛的一轮：有待确认优先（同当前活跃轮优先），其次保活当前活跃轮不乱跳，最后取首轮。 */
export function pickUserRun(candidates, currentId) {
  const list = (candidates || []).filter((r) => r && !r.ended && !isIdleAuto(r));
  if (!list.length) return null;
  const withPerm = list.filter((r) => permCount(r) > 0);
  const pool = withPerm.length ? withPerm : list;
  return (currentId && pool.find((r) => runIdOf(r) === currentId)) || pool[0];
}

/** 统一工作岛帧字段投影：hello 快照与实时推送共用唯一字段规范（IDLE 仍可实时发送，但调用方不得留入快照） */
export function projectWorkIslandFrame(action, title, text, since, state, extra, sessionId = "") {
  const frame = {
    action: action || "",
    title: title || "",
    text: text || "",
    since: since || 0,
    state: state || "",
    sessionId: sessionId || "",
  };
  if (extra && Number.isInteger(extra.todoTotal) && extra.todoTotal > 0) {
    frame.todoDone = extra.todoDone || 0;
    frame.todoTotal = extra.todoTotal;
  }
  return frame;
}

/**
 * @param {object} opts
 * @param {(frame:object)=>void} [opts.onFrame]     接收已投影工作岛帧（实时发送优先入口）
 * @param {(frame:object)=>void} [opts.onFrameSync] 同步停止时接收已投影 IDLE 帧
 * @param {(action:string,title:string,text:string,since:number,state:string,extra?:object,meta?:object)=>void} [opts.send]
 * @param {(action:string,title:string,text:string,since:number,state:string,extra?:object,meta?:object)=>void} [opts.sendSync]
 * @param {()=>Array} [opts.runs]     读活跃轮次（含 ACP 后台唤醒）
 * @param {()=>string} [opts.lang]    最近界面语言
 * @param {()=>number} [opts.clock]   当前时间（测试可替换）
 * @param {number} [opts.graceMs]     收工宽限，默认 3000
 * @param {number} [opts.idleMs]      完成后收起，默认 8000
 * @param {number} [opts.throttleMs]  更新最小间隔，默认 1500
 */
export function createWorkIsland(opts = {}) {
  const onFrame = typeof opts.onFrame === "function" ? opts.onFrame : null;
  const onFrameSync = typeof opts.onFrameSync === "function" ? opts.onFrameSync : onFrame;
  const send = opts.send || (() => {});
  const sendSync = opts.sendSync || send;
  const runs = opts.runs || (() => []);
  const lang = opts.lang || (() => "zh");
  const clock = opts.clock || Date.now;
  const graceMs = opts.graceMs ?? 3000;
  const idleMs = opts.idleMs ?? 8000;
  const throttleMs = opts.throttleMs ?? 1500;

  const L = () => (String(lang() || "zh").startsWith("zh") ? ZH : EN);
  const liveRuns = () => (runs() || []).filter((r) => r && !r.ended && !isIdleAuto(r));

  let active = null;        // { id, sessionId, startedAt, last, pendingPerms: Map, waitingQuestion, todo, failed }
  let shown = false;        // 岛上还挂着东西（干活中，或「任务完成/出错了」还没收起）
  let lastFrame = null;     // 最新一帧快照：给内置宿主重连 /api/events?notify=1 时在 hello 里立即同步
  let doneTimer = null;
  let idleTimer = null;
  let lastSent = 0;
  let pending = null;       // 节流时保留的最后一条
  let pendingTimer = null;
  let anonPermSeq = 0;

  const isWaiting = () => !!(active && (active.pendingPerms.size > 0 || active.waitingQuestion));

  const firstPermTool = () => {
    if (!active || !active.pendingPerms.size) return "";
    for (const tool of active.pendingPerms.values()) if (tool) return tool;
    return "";
  };
  const permText = (tool) => (isQuestionTool(tool) ? L().askQuestion : L().perm(L().toolName(tool)));

  const emitFrame = (sync, action, title, text, since, state, extra, meta) => {
    const sid = (meta && meta.sessionId) || (active && active.sessionId) || "";
    const frame = projectWorkIslandFrame(action, title, text, since, state, extra, sid);
    lastFrame = action === "IDLE" ? null : frame;
    const frameSink = sync ? onFrameSync : onFrame;
    if (frameSink) {
      try { frameSink({ ...frame }); } catch { /* 忽略工作岛帧回调异常 */ }
      return;
    }
    const legacySink = sync ? sendSync : send;
    try { legacySink(action, title, text, since, state, extra, sid ? { sessionId: sid } : undefined); } catch { /* 忽略工作岛发送回调异常 */ }
  };
  const emit = (action, title, text, since, state, extra, meta) => emitFrame(false, action, title, text, since, state, extra, meta);
  const emitSync = (action, title, text, since, state, extra, meta) => emitFrame(true, action, title, text, since, state, extra, meta);

  function clearPending() {
    if (pendingTimer) { clearTimeout(pendingTimer); pendingTimer = null; }
    pending = null;
  }

  function clearLifecycleTimers() {
    if (doneTimer) { clearTimeout(doneTimer); doneTimer = null; }
    if (idleTimer) { clearTimeout(idleTimer); idleTimer = null; }
  }

  function patchSessionId(sid, onlyUpdate = false) {
    if (!sid || !active || active.sessionId) return;
    active.sessionId = sid;
    if (lastFrame && !lastFrame.sessionId && (!onlyUpdate || lastFrame.action === "UPDATE")) {
      lastFrame = { ...lastFrame, sessionId: sid };
    }
  }

  function sendUpdate(title, text, since, state, extra, urgent = false) {
    const t = clock();
    if (urgent || t - lastSent >= throttleMs) {
      clearPending();
      lastSent = t;
      shown = true;
      emit("UPDATE", title, text, since, state, extra);
      return;
    }
    pending = { title, text, since, state, extra };
    if (pendingTimer) return;
    pendingTimer = setTimeout(() => {
      pendingTimer = null;
      if (!active || !pending) { pending = null; return; }
      const p = pending;
      pending = null;
      lastSent = clock();
      shown = true;
      emit("UPDATE", p.title, p.text, p.since, p.state, p.extra);
    }, Math.max(0, throttleMs - (t - lastSent)));
  }

  function update(text, title, state, extra, optsUpdate) {
    if (!active) return;
    const urgent = !!(optsUpdate && optsUpdate.urgent);
    const effExtra = extra !== undefined ? extra : (active.todo || undefined);
    const t = title || L().working;
    const x = text || "";
    const st = state || "working";
    const progress = effExtra && effExtra.todoTotal ? `|${effExtra.todoDone}/${effExtra.todoTotal}` : "";
    const key = t + "|" + x + "|" + st + progress;
    if (key === active.last) return;
    active.last = key;
    sendUpdate(t, x, active.startedAt, st, effExtra, urgent);
  }

  function syncPermsFromRun(run) {
    if (!active || !run || !("perms" in run)) return;
    const entries = extractPermEntries(run);
    const next = new Map();
    for (const [k, tool] of entries) {
      // 保留先前经 perm_request 记下的工具名
      next.set(k, tool || active.pendingPerms.get(k) || "");
    }
    active.pendingPerms = next;
  }

  function start(run, text) {
    if (isIdleAuto(run)) return;
    const rid = runIdOf(run);
    const sid = (run && typeof run.sessionId === "string") ? run.sessionId : "";
    if (active) {
      let switched = false;
      if (rid && !active.id) {
        // 首次 run_start 没带 id，后续 state 补全 id：原地绑定，不丢进度
        active.id = rid;
        patchSessionId(sid);
      } else if (rid && rid !== active.id) {
        active = { id: rid, sessionId: sid, startedAt: Number(run.startedAt) || clock(), last: "", pendingPerms: new Map(), waitingQuestion: false, todo: null, failed: false };
        switched = true;
      } else {
        patchSessionId(sid, true);
      }
      syncPermsFromRun(run);
      if (active.pendingPerms.size > 0) {
        update(permText(firstPermTool()), L().waiting, "waiting", undefined, { urgent: true });
      } else if (text) {
        update(text);
      } else if (switched) {
        update(L().start, L().working, "working");
      }
      return;
    }
    clearPending();
    clearLifecycleTimers();
    active = { id: rid, sessionId: sid, startedAt: Number(run && run.startedAt) || clock(), last: "", pendingPerms: new Map(), waitingQuestion: false, todo: null, failed: false };
    syncPermsFromRun(run);
    if (active.pendingPerms.size > 0) {
      update(permText(firstPermTool()), L().waiting, "waiting", undefined, { urgent: true });
    } else {
      update(text || L().start, L().working, "working");
    }
  }

  function finish(reason, failed = false) {
    if (!active) return;
    const ms = Math.max(0, clock() - active.startedAt);
    const doneSid = active.sessionId || "";
    const doneTodo = active.todo ? { todoDone: active.todo.todoDone, todoTotal: active.todo.todoTotal } : undefined;
    const isErr = !!(failed || active.failed);
    active = null;
    clearPending();
    if (doneTimer) clearTimeout(doneTimer);
    doneTimer = setTimeout(() => {
      doneTimer = null;
      if (active) return;
      const live = liveRuns();
      if (live.length) { start(pickUserRun(live, "")); return; }   // 宽限期内又跑起来了
      const sec = Math.round(ms / 1000);
      const human = humanDuration(sec, L() === ZH);
      shown = true;
      if (isErr && !reason) {
        emit("DONE", L().titleError, `${L().errorText} · ${L().took(human)}`, 0, "error", doneTodo, doneSid ? { sessionId: doneSid } : undefined);
      } else {
        const text = L().took(human) + (reason ? ` · ${reason}` : "");
        emit("DONE", L().done, text, 0, "done", doneTodo, doneSid ? { sessionId: doneSid } : undefined);
      }
      if (idleTimer) clearTimeout(idleTimer);
      idleTimer = setTimeout(() => {
        idleTimer = null;
        if (!active) { shown = false; emit("IDLE", L().idleTitle, L().idleText, 0, "idle"); }
      }, idleMs);
    }, graceMs);
  }

  function handleEvent(ev) {
    if (!ev || !ev.type) return;
    const otherRun = !!(ev.runId && active && active.id && ev.runId !== active.id);
    switch (ev.type) {
      case "run_start":
        if (isIdleAuto(ev)) break;
        // 已有活跃轮且当前轮正在等待确认时，不被另一轮 run_start 抢走等待提示
        if (active && isWaiting() && runIdOf(ev) && active.id && runIdOf(ev) !== active.id) break;
        start(ev);
        break;
      case "session_created":
        if (!active || otherRun) break;
        if (typeof ev.sessionId === "string" && ev.sessionId) patchSessionId(ev.sessionId);
        break;
      case "state": {
        const list = Array.isArray(ev.runs) ? ev.runs : (ev.run ? [ev.run] : []);
        const picked = pickUserRun(list, active ? active.id : "");
        if (picked) start(picked);
        else if (active && !liveRuns().length) finish("", active.failed);
        break;
      }
      case "run_busy":
        if (otherRun || isWaiting() || (active && active.failed)) break;
        update(L().resume, L().working, "working");
        break;
      case "phase":
        if (otherRun || isWaiting() || (active && active.failed)) break;
        if (ev.phase === "boot") update(L().boot, L().titleBoot, "thinking");
        else if (ev.phase === "wait") update(L().wait, L().titleWait, "thinking");
        else if (ev.phase === "think") update(L().think, L().titleThink, "thinking");
        else if (ev.phase === "text") update(L().text, L().titleText, "writing");
        else if (ev.phase === "tool") update(L().tool(L().toolName(ev.name)), L().toolTitle(ev.name), toolState(ev.name));
        else if (ev.phase === "retry") update(L().wait, L().titleRetry, "thinking");
        else if (ev.phase === "bg") update(L().bg(Math.max(1, Math.floor(Number(ev.count) || 1))), L().titleBg, "working");
        break;
      case "thinking_delta":
        if (otherRun || !active || isWaiting() || active.failed) break;
        update(L().think, L().titleThink, "thinking");
        break;
      case "delta":
      case "text_delta":
        if (otherRun || !active || isWaiting() || active.failed) break;
        update(L().text, L().titleText, "writing");
        break;
      case "plan_delta":
        if (otherRun || !active || isWaiting() || active.failed) break;
        update(L().plan, L().titlePlan, "planning");
        break;
      case "tool_use": {
        if (otherRun || !active) break;
        if (isQuestionTool(ev.name)) {
          active.waitingQuestion = true;
          update(L().askQuestion, L().waiting, "waiting", undefined, { urgent: true });
          break;
        }
        if (active.pendingPerms.size > 0 || active.failed) break;
        // 新的非提问工具开始，说明上一题已被用户回答
        active.waitingQuestion = false;
        const todo = todoProgress(ev, L());
        if (todo) {
          active.todo = todo.extra;
          update(todo.text, todo.title, todo.state, todo.extra);
        } else {
          update(L().tool(L().toolName(ev.name)), L().toolTitle(ev.name), toolState(ev.name));
        }
        break;
      }
      case "tool_update":
        if (otherRun || !active) break;
        if (isQuestionTool(ev.name) && active.waitingQuestion && ev.status && ev.status !== "running" && ev.status !== "pending") {
          active.waitingQuestion = false;
          if (active.pendingPerms.size === 0 && !active.failed) update(L().resume, L().working, "working", undefined, { urgent: true });
        }
        break;
      case "tasks":
      case "plan_steps": {
        if (!active) break;
        const evSid = ev.sessionId || ev.threadId || "";
        if (otherRun || (evSid && active.sessionId && evSid !== active.sessionId)) break;
        const list = ev.type === "plan_steps"
          ? (Array.isArray(ev.plan) ? ev.plan : (Array.isArray(ev.steps) ? ev.steps : null))
          : (Array.isArray(ev.tasks) ? ev.tasks : null);
        if (!list || !list.length) { active.todo = null; break; }
        const total = list.length, done = countDone(list), extra = { todoDone: done, todoTotal: total };
        active.todo = extra;
        if (isWaiting() || active.failed) break;
        update(L().todo(done, total), L().todoTitle, "planning", extra);
        break;
      }
      case "perm_request": {
        const reqRid = ev.runId || "";
        if (!active || (reqRid && active.id && reqRid !== active.id)) {
          const live = liveRuns();
          const target = reqRid ? live.find((r) => runIdOf(r) === reqRid) : live[0];
          if (target) start(target);
          else if (reqRid) start({ id: reqRid, sessionId: ev.sessionId || "", startedAt: clock() });
          else if (!active) break;
        }
        if (typeof ev.sessionId === "string" && ev.sessionId && (!reqRid || !active.id || reqRid === active.id)) {
          active.sessionId = ev.sessionId;
        }
        const pid = ev.id != null && String(ev.id) !== "" ? String(ev.id) : `_anon_${++anonPermSeq}`;
        const tool = String(ev.tool || ev.name || "");
        active.pendingPerms.set(pid, tool);
        update(permText(tool), L().waiting, "waiting", undefined, { urgent: true });
        break;
      }
      case "perm_resolved": {
        if (!active) break;
        const pid = ev.id != null && String(ev.id) !== "" ? String(ev.id) : "";
        if (otherRun && (!pid || !active.pendingPerms.has(pid))) break;
        if (pid) {
          active.pendingPerms.delete(pid);
        } else if (active.pendingPerms.size > 0) {
          const firstKey = active.pendingPerms.keys().next().value;
          active.pendingPerms.delete(firstKey);
        }
        active.waitingQuestion = false;
        if (active.pendingPerms.size > 0) {
          update(permText(firstPermTool()), L().waiting, "waiting", undefined, { urgent: true });
        } else if (!active.failed) {
          update(L().resume, L().working, "working", undefined, { urgent: true });
        }
        break;
      }
      case "compacting":
        if (otherRun || isWaiting() || (active && active.failed)) break;
        update(L().compact, L().titleCompact, "thinking");
        break;
      case "compact": {
        if (otherRun || isWaiting() || (active && active.failed)) break;
        const cst = String(ev.status || "").toLowerCase();
        if (cst === "completed" || cst === "done") update(L().resume, L().working, "working");
        else update(L().compact, L().titleCompact, "thinking");
        break;
      }
      case "context_compacted":
        if (otherRun || isWaiting() || (active && active.failed)) break;
        update(L().resume, L().working, "working");
        break;
      case "ag":
        if (otherRun || isWaiting() || (active && active.failed)) break;
        if (ev.k === "spawn" || ev.k === "resume") update(L().sub, L().titleSub, "subtask");
        break;
      case "sub_progress":
        if (otherRun || isWaiting() || (active && active.failed)) break;
        update(L().sub, L().titleSub, "subtask");
        break;
      case "run_idle":
        if (otherRun || isWaiting() || (active && active.failed)) break;
        if (ev.bg > 0) update(L().bg(Math.max(1, Math.floor(Number(ev.bg) || 1))), L().titleBg, "working");
        break;
      case "error":
        if (otherRun || !active) break;
        if (ev.willRetry) {
          if (!isWaiting() && !active.failed) update(L().retryText, L().titleRetry, "thinking");
          break;
        }
        if (isNonFatalError(ev)) break;
        active.failed = true;
        update(L().errorText, L().titleError, "error", undefined, { urgent: true });
        break;
      case "run_end": {
        if (!active) break;
        const endRid = ev.runId || "";
        if (endRid && active.id && endRid !== active.id) break;
        const remaining = liveRuns().filter((r) => !endRid || runIdOf(r) !== endRid);
        if (remaining.length) {
          start(pickUserRun(remaining, ""));
          break;
        }
        const isFailed = !!(active.failed || ev.failed || ev.isError || ev.error);
        finish(ev.aborted ? L().aborted : "", isFailed);
        break;
      }
    }
  }

  // force：用户关开关 / 网关退出 / 启动清理时，即使这一进程里没显示过东西，也发一次 IDLE 把残留卡片收掉
  function stop(sync = false, force = false) {
    const had = active || shown;
    active = null;
    shown = false;
    clearPending();
    clearLifecycleTimers();
    if (had || force) {
      const fn = sync ? emitSync : emit;
      fn("IDLE", L().idleTitle, L().idleText, 0, "idle");
    }
  }

  return {
    handleEvent,
    start,
    stop,
    snapshot: () => (lastFrame ? { ...lastFrame } : null),
    get active() { return active; },
  };
}
