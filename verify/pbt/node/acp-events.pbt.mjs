/**
 * Property-Based Stateful Testing for gateway/gw/acp-events.mjs (1,358 lines)
 * Must be executed with CCAPP_TEST=1 and an isolated CCAPP_HOME inside scratch dir.
 */
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { Rng, SuiteReport, categoryOf, parseCliArgs, shrinkSync } from "./pbt-core.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "../../../gateway/gw");

const acpEvents = await import(pathToFileURL(path.join(GW_DIR, "acp-events.mjs")).href);
const acpProc = await import(pathToFileURL(path.join(GW_DIR, "acp-proc.mjs")).href);

const {
  acpTextOf,
  mergeToolOutput,
  pickAcpAllowOption,
  isAcpAllowAlwaysOpt,
  isAcpRejectOpt,
  shouldOpenIdleBurst,
  mapAcpModeToUi,
  mapUiModeToAcp,
  extractAcpUsage,
  classifyAcpTool,
  resolveAcpToolName,
  emitToolResult,
  translateAcpUpdate,
  captureSubagentSenders,
  isAcpToolDisallowed,
  isAcpToolAllowed,
  acpToGuardInput,
} = acpEvents;

const { TOOL_OUT_MAX } = acpProc;
const TOOL_MEM_OUT_MAX = 256 << 10;

const UUIDS = [
  "11111111-1111-4111-8111-111111111111",
  "22222222-2222-4222-8222-222222222222",
  "33333333-3333-4333-8333-333333333333",
];

function makeFreshState(sessionId = "sess-main-001") {
  const bg = new Map();
  return {
    sessionId,
    cwd: "", // keep empty to avoid touching real filesystem during rapid 15k step loops (separate test covers fs)
    promptSent: false,
    reusedNoReplay: false,
    text: "",
    thinking: "",
    segText: "",
    segThinking: "",
    segments: [],
    tools: new Map(),
    knownToolIds: new Set(),
    stoppedBgToolIds: new Set(),
    permMode: "default",
    isCompact: false,
    sawCompacted: false,
    ignoreAgentWindow: false,
    usage: null,
    _bg: bg,
    onBgAdd(item) { if (item?.id) bg.set(item.id, item); },
    onBgRemove(id) { bg.delete(id); },
    onBgClearTasks() { bg.clear(); },
    onBgReconcileTasks() {},
    onTaskRetire() {},
    onCommands() {},
  };
}

function genContent(rng) {
  const k = rng.nextInt(8);
  switch (k) {
    case 0: return rng.pick(["hello ", "world", "delta\nline2", "", "A", "BC", "hello world"]);
    case 1: return { text: rng.pick(["chunk1", "chunk2", "foo bar", ""]) };
    case 2: return [{ type: "text", text: "p1" }, { type: "text", text: "p2" }];
    case 3: return { type: "diff", path: "/a/b.js", oldText: "old1\nold2", newText: "new1\nnew2" };
    case 4: return { type: "terminal", terminalId: "term-1" };
    case 5: return { stdout: "ok out", stderr: rng.bool() ? "warn" : "" };
    case 6: return { content: { text: "nested" } };
    default: return rng.pick([42, true, null, undefined, { output: "raw-out" }]);
  }
}

function genStep(rng, stepIdx, msgIds, toolIds) {
  const r = rng.nextInt(100);
  if (r < 4) return { op: "setPromptSent", value: true };
  if (r < 6) return { op: "setReusedNoReplay", value: rng.bool() };
  if (r < 8) return { op: "setPermMode", value: rng.pick(["default", "acceptEdits", "bypassPermissions"]) };
  if (r < 11) {
    return {
      op: "frame",
      params: { sessionId: "other-session-999", update: { sessionUpdate: "agent_message_chunk", content: "leak!" } },
    };
  }
  if (r < 24) {
    return {
      op: "frame",
      params: {
        sessionId: "sess-main-001",
        update: {
          sessionUpdate: rng.pick(["agent_message_chunk", "text_delta"]),
          ...(rng.chance(0.7) ? { messageId: rng.pick(msgIds) } : {}),
          content: genContent(rng),
        },
      },
    };
  }
  if (r < 34) {
    return {
      op: "frame",
      params: {
        sessionId: "sess-main-001",
        update: {
          sessionUpdate: "agent_message",
          ...(rng.chance(0.75) ? { messageId: rng.pick(msgIds) } : {}),
          content: rng.pick(["hello ", "hello world", "chunk1chunk2", "fresh segment", ""]),
        },
      },
    };
  }
  if (r < 44) {
    return {
      op: "frame",
      params: {
        sessionId: "sess-main-001",
        update: {
          sessionUpdate: rng.pick(["agent_thought_chunk", "thinking_delta", "agent_thought"]),
          ...(rng.chance(0.7) ? { messageId: rng.pick(msgIds) } : {}),
          content: rng.pick(["think1", "think1think2", "deep thought", ""]),
        },
      },
    };
  }
  if (r < 62) {
    const tid = rng.pick(toolIds);
    const tKind = rng.nextInt(7);
    let title = "Run bash", kind = "execute", rawInput = { CommandLine: "echo hi" };
    if (tKind === 1) { title = "Run invoke_subagent"; kind = "other"; rawInput = { TypeName: "worker", Prompt: "check", Role: "worker-" + (stepIdx % 3) }; }
    else if (tKind === 2) { title = "Run run_workflow"; kind = "other"; rawInput = { Script: "wf.js", Description: "wf" }; }
    else if (tKind === 3) { title = "Run send_message"; kind = "other"; rawInput = { Recipient: rng.pick(UUIDS), Message: "go" }; }
    else if (tKind === 4) { title = "Run manage_subagents"; kind = "other"; rawInput = { Action: rng.pick(["kill_all", "kill", "list"]), ConversationIds: [rng.pick(UUIDS)] }; }
    else if (tKind === 5) { title = "Run schedule"; kind = "other"; rawInput = rng.bool() ? { CronExpression: "*/5 * * * *", Prompt: "ping" } : { DurationSeconds: 10, Prompt: "wait" }; }
    else if (tKind === 6) { title = "read_file"; kind = "read"; rawInput = { Path: "/a.txt" }; }
    const status = rng.pick(["pending", "in_progress", "completed", "failed", "cancelled", undefined]);
    return {
      op: "frame",
      params: {
        sessionId: "sess-main-001",
        update: {
          sessionUpdate: "tool_call",
          toolCallId: tid,
          title,
          kind,
          rawInput: rng.chance(0.2) ? {} : rawInput,
          ...(status ? { status } : {}),
          ...(status === "completed" || status === "failed" ? { rawOutput: genToolOutput(rng, tKind) } : {}),
        },
      },
    };
  }
  if (r < 84) {
    const tid = rng.pick(toolIds);
    const status = rng.pick([undefined, "in_progress", "completed", "failed", "error", "cancelled", "canceled"]);
    const out = rng.chance(0.75) ? genToolOutput(rng, rng.nextInt(6)) : undefined;
    return {
      op: "frame",
      params: {
        sessionId: "sess-main-001",
        update: {
          sessionUpdate: "tool_call_update",
          toolCallId: tid,
          ...(rng.chance(0.25) ? { title: rng.pick(["Run invoke_subagent", "Run run_command", "edit_file"]) } : {}),
          ...(rng.chance(0.25) ? { rawInput: rng.pick([{ CommandLine: "sleep 5", IsDaemon: true }, { TypeName: "w", Prompt: "p" }, { Action: "kill_all" }]) } : {}),
          ...(status ? { status } : {}),
          ...(out !== undefined ? { rawOutput: out } : {}),
        },
      },
    };
  }
  if (r < 88) {
    return {
      op: "frame",
      params: {
        sessionId: "sess-main-001",
        update: {
          sessionUpdate: "plan",
          entries: [
            { content: "step 1", status: "completed" },
            { title: "step 2", status: "in_progress" },
          ],
        },
      },
    };
  }
  if (r < 92) {
    return {
      op: "frame",
      params: {
        sessionId: "sess-main-001",
        update: {
          sessionUpdate: "usage_update",
          used: rng.pick([0, 12000, 50000]),
          size: rng.pick([0, 200000]),
          outputTokens: rng.pick([0, 100, 400]),
        },
      },
    };
  }
  if (r < 95) {
    return {
      op: "frame",
      params: {
        sessionId: "sess-main-001",
        update: {
          sessionUpdate: rng.pick(["current_mode_update", "compaction_update", "notice"]),
          currentModeId: rng.pick(["default", "accept-edits", "plan", "bypassPermissions"]),
          status: rng.pick(["running", "completed"]),
          postTokens: rng.pick([0, 8000]),
          message: "notice " + stepIdx,
        },
      },
    };
  }
  const u = rng.pick(UUIDS);
  const fullEnv = `[Message] timestamp=2026 sender=${u} content=done`;
  const split = rng.range(5, fullEnv.length - 5);
  return {
    op: "frame",
    params: {
      sessionId: "sess-main-001",
      update: {
        sessionUpdate: rng.pick(["user_message", "user_message_chunk"]),
        messageId: rng.pick(msgIds),
        content: rng.bool() ? fullEnv : (rng.bool() ? fullEnv.slice(0, split) : fullEnv.slice(split)),
      },
    },
  };
}

function genToolOutput(rng, kindHint) {
  const k = kindHint % 6;
  if (k === 1) return rng.pick(["", `{"conversationId":"${rng.pick(UUIDS)}"}`, "Foreground conclusion: all checks passed."]);
  if (k === 2) return rng.pick(["TaskId: wf/task-1\nTask logs are available at: /nonexistent/wf.log", "Workflow done."]);
  if (k === 4) return rng.pick(["No active direct subagents.", JSON.stringify([{ conversationId: UUIDS[0], state: "completed", role: "worker-0" }])]);
  if (k === 0) return rng.pick(["Tool is running as a background task.\nTaskId: task-7\n", "Command exited with code 0\nCommand output:\nok", "Tool execution was canceled"]);
  return rng.pick(["ok", "part1\npart2", "part2\npart3", "a".repeat(300)]);
}

function runStatefulSession(steps, onlyCategory) {
  const state = makeFreshState("sess-main-001");
  const emitted = [];
  const replayMsgIdsSeen = new Set();
  const replayToolIdsSeen = new Set();
  const toolUseCount = new Map();
  const toolResultCount = new Map();
  const toolDoneStatus = new Map();
  const agSpawnCount = new Map();
  const workflowAgentIds = new Set();
  const emit = (ev) => emitted.push(ev);

  const checkCat = (msg) => {
    if (!onlyCategory || categoryOf(msg) === onlyCategory) return msg;
    return null;
  };

  try {
    for (let i = 0; i < steps.length; i++) {
      const s = steps[i];
      if (s.op === "setPromptSent") {
        state.promptSent = s.value;
        continue;
      }
      if (s.op === "setReusedNoReplay") {
        state.reusedNoReplay = s.value;
        continue;
      }
      if (s.op === "setPermMode") {
        state.permMode = s.value;
        continue;
      }
      const prevEmitLen = emitted.length;
      const p = s.params;
      const upd = p?.update || p || {};
      const kind = upd.sessionUpdate || upd.type || "";
      const isWrongSession = p?.sessionId && p.sessionId !== state.sessionId;

      if (!isWrongSession && state.promptSent === false && !state.reusedNoReplay) {
        if ((kind === "agent_message" || kind === "agent_message_chunk" || kind === "agent_thought" || kind === "agent_thought_chunk") && upd.messageId) {
          replayMsgIdsSeen.add(String(upd.messageId));
        }
        if ((kind === "tool_call" || kind === "tool_call_update") && (upd.toolCallId || upd.id)) {
          replayToolIdsSeen.add(String(upd.toolCallId || upd.id));
        }
      }

      // Snapshot already-finished tool segments before this step to detect post-done corruption
      const preDoneSegs = new Map();
      for (const seg of state.segments) {
        if (seg.type === "tool_use" && seg.result) {
          preDoneSegs.set(seg.id, { status: seg.status, result: seg.result });
        }
      }

      translateAcpUpdate(p, state, emit);

      const newEvents = emitted.slice(prevEmitLen);

      // 1. Wrong session isolation
      if (isWrongSession && newEvents.length > 0) {
        const hit = checkCat(`wrong_session_leaked :: step=${i} emitted=${newEvents[0].type}`);
        if (hit) return hit;
      }

      // 2. Validate every newly emitted event
      for (const ev of newEvents) {
        if (!ev || typeof ev !== "object" || typeof ev.type !== "string" || !ev.type) {
          const hit = checkCat(`emitted_event_corrupted :: step=${i} ev=${JSON.stringify(ev)}`);
          if (hit) return hit;
        }
        if (ev.type === "text_delta" || ev.type === "thinking_delta") {
          if (typeof ev.text !== "string" || ev.text.length === 0) {
            const hit = checkCat(`emitted_empty_delta :: step=${i} type=${ev.type}`);
            if (hit) return hit;
          }
          if (upd.messageId && replayMsgIdsSeen.has(String(upd.messageId))) {
            const hit = checkCat(`replay_msg_leaked :: step=${i} msgId=${upd.messageId}`);
            if (hit) return hit;
          }
        }
        if (ev.type === "tool_use") {
          if (replayToolIdsSeen.has(ev.id)) {
            const hit = checkCat(`replay_tool_leaked :: step=${i} id=${ev.id}`);
            if (hit) return hit;
          }
          const c = (toolUseCount.get(ev.id) || 0) + 1;
          toolUseCount.set(ev.id, c);
          if (c > 1) {
            const hit = checkCat(`duplicate_tool_use :: step=${i} id=${ev.id}`);
            if (hit) return hit;
          }
        }
        if (ev.type === "tool_update") {
          if (!toolUseCount.has(ev.id)) {
            const hit = checkCat(`tool_update_without_tool_use :: step=${i} id=${ev.id}`);
            if (hit) return hit;
          }
          if (toolResultCount.has(ev.id)) {
            const hit = checkCat(`tool_update_after_tool_result :: step=${i} id=${ev.id}`);
            if (hit) return hit;
          }
          if (typeof ev.output === "string" && ev.output.length > TOOL_OUT_MAX) {
            const hit = checkCat(`memory_bound_exceeded :: step=${i} tool_update.output=${ev.output.length}`);
            if (hit) return hit;
          }
        }
        if (ev.type === "tool_result") {
          if (!toolUseCount.has(ev.id)) {
            const hit = checkCat(`tool_result_without_tool_use :: step=${i} id=${ev.id}`);
            if (hit) return hit;
          }
          if (ev.ok !== !ev.is_error) {
            const hit = checkCat(`emitted_event_corrupted :: step=${i} tool_result ok=${ev.ok} is_error=${ev.is_error}`);
            if (hit) return hit;
          }
          if (typeof ev.text === "string" && ev.text.length > TOOL_OUT_MAX + 32) {
            const hit = checkCat(`memory_bound_exceeded :: step=${i} tool_result.text=${ev.text.length}`);
            if (hit) return hit;
          }
          const prevRes = toolResultCount.get(ev.id) || 0;
          const prevSt = toolDoneStatus.get(ev.id);
          const nextSt = ev.cancelled ? "cancelled" : ev.is_error ? "error" : "done";
          // Allow only the intentional secondary failed->cancelled correction (P2-8); flag duplicate non-cancel re-emission!
          if (prevRes >= 1 && !(prevSt === "error" && nextSt === "cancelled")) {
            const hit = checkCat(`duplicate_tool_result_non_cancel :: step=${i} id=${ev.id} prev=${prevSt} next=${nextSt}`);
            if (hit) return hit;
          }
          toolResultCount.set(ev.id, prevRes + 1);
          toolDoneStatus.set(ev.id, nextSt);
        }
        if (ev.type === "ag" && ev.k === "spawn") {
          const c = (agSpawnCount.get(ev.id) || 0) + 1;
          agSpawnCount.set(ev.id, c);
          if (c > 1) {
            const hit = checkCat(`subagent_duplicate_spawn :: step=${i} id=${ev.id}`);
            if (hit) return hit;
          }
          const rec = state.acpAgents?.get(ev.id);
          if (rec?.kind === "workflow") workflowAgentIds.add(ev.id);
        }
        if (ev.type === "ag" && ev.k === "done") {
          const curToolRec = (kind === "tool_call_update" || kind === "tool_call") && (upd.toolCallId || upd.id)
            ? state.tools.get(String(upd.toolCallId || upd.id))
            : null;
          const isManageSubagentsCall = curToolRec && classifyAcpTool(curToolRec.name, curToolRec.input, curToolRec.output) === "manage_subagents";
          if (workflowAgentIds.has(ev.id) && isManageSubagentsCall) {
            const hit = checkCat(`subagent_workflow_killed_by_manage_subagents :: step=${i} id=${ev.id}`);
            if (hit) return hit;
          }
        }
        if (ev.type === "note" && typeof ev.text === "string" && ev.text.length > 1200) {
          const hit = checkCat(`memory_bound_exceeded :: step=${i} note.text=${ev.text.length}`);
          if (hit) return hit;
        }
        if (ev.type === "usage") {
          if ((ev.contextTokens !== undefined && !Number.isFinite(ev.contextTokens))
            || (ev.outputTokens !== undefined && !Number.isFinite(ev.outputTokens))) {
            const hit = checkCat(`emitted_event_corrupted :: step=${i} usage NaN`);
            if (hit) return hit;
          }
        }
      }

      // 3. Text & thinking exact accounting
      const emittedText = emitted.filter((e) => e.type === "text_delta").map((e) => e.text).join("");
      const segTextAll = state.segments.filter((x) => x.type === "text").map((x) => x.text).join("");
      if (state.text !== emittedText || segTextAll !== state.text) {
        const hit = checkCat(`text_accounting_mismatch :: step=${i} state=${state.text.length} emit=${emittedText.length} seg=${segTextAll.length}`);
        if (hit) return hit;
      }
      const emittedThink = emitted.filter((e) => e.type === "thinking_delta").map((e) => e.text).join("");
      const segThinkAll = state.segments.filter((x) => x.type === "thinking").map((x) => x.thinking).join("");
      if (state.thinking !== emittedThink || segThinkAll !== state.thinking) {
        const hit = checkCat(`thinking_accounting_mismatch :: step=${i} state=${state.thinking.length} emit=${emittedThink.length} seg=${segThinkAll.length}`);
        if (hit) return hit;
      }

      // 4. Finished tool segment must NOT have its status reverted back to pending/in_progress by late frames
      for (const seg of state.segments) {
        if (seg.type === "tool_use" && preDoneSegs.has(seg.id)) {
          if (seg.status === "pending" || seg.status === "in_progress") {
            const hit = checkCat(`done_tool_segment_reverted :: step=${i} id=${seg.id} prev=${preDoneSegs.get(seg.id).status} now=${seg.status}`);
            if (hit) return hit;
          }
        }
      }

      // 5. Memory bounds
      for (const rec of state.tools.values()) {
        if (typeof rec.output === "string" && rec.output.length > TOOL_MEM_OUT_MAX) {
          const hit = checkCat(`memory_bound_exceeded :: step=${i} tool.output=${rec.output.length}`);
          if (hit) return hit;
        }
      }
      if (state._userMsgTail && state._userMsgTail.length > 512) {
        const hit = checkCat(`memory_bound_exceeded :: step=${i} _userMsgTail=${state._userMsgTail.length}`);
        if (hit) return hit;
      }
    }
    return null;
  } catch (ex) {
    const msg = `uncaught_throw_${ex?.name || "Error"} :: ${ex?.message || ex}`;
    return checkCat(msg);
  }
}

function fmtStep(s) {
  if (s.op !== "frame") return `${s.op}(${JSON.stringify(s.value)})`;
  const u = s.params?.update || s.params;
  return `frame(sid=${s.params?.sessionId}, kind=${u?.sessionUpdate || u?.type}, id=${u?.toolCallId || u?.messageId || "-"}, st=${u?.status || "-"}, extra=${JSON.stringify({ title: u?.title, rawInput: u?.rawInput, content: u?.content, rawOutput: u?.rawOutput }).slice(0, 140)})`;
}

function testTranslateStateful(report, baseSeed, trials, stepsPerTrial) {
  const propName = "translateAcpUpdate_stateful";
  const categories = [
    "wrong_session_leaked",
    "emitted_event_corrupted",
    "emitted_empty_delta",
    "replay_msg_leaked",
    "replay_tool_leaked",
    "duplicate_tool_use",
    "tool_update_without_tool_use",
    "tool_update_after_tool_result",
    "tool_result_without_tool_use",
    "duplicate_tool_result_non_cancel",
    "done_tool_segment_reverted",
    "subagent_duplicate_spawn",
    "subagent_workflow_killed_by_manage_subagents",
    "text_accounting_mismatch",
    "thinking_accounting_mismatch",
    "memory_bound_exceeded",
  ];
  const msgIds = ["m1", "m2", "m3"];
  const toolIds = ["tc1", "tc2", "tc3", "tc4"];
  let totalSteps = 0;

  for (let t = 0; t < trials; t++) {
    const seed = baseSeed + t;
    const rng = new Rng(seed);
    const steps = [];
    // Start with short replay phase then flip promptSent=true
    const replayLen = rng.range(0, 5);
    for (let i = 0; i < replayLen; i++) steps.push(genStep(rng, i, msgIds, toolIds));
    steps.push({ op: "setPromptSent", value: true });
    for (let i = replayLen + 1; i < stepsPerTrial; i++) steps.push(genStep(rng, i, msgIds, toolIds));
    totalSteps += steps.length;

    const anyErr = runStatefulSession(steps, null);
    if (anyErr && categoryOf(anyErr).startsWith("uncaught_throw")) {
      const cat = categoryOf(anyErr);
      const key = `${propName}:${cat}`;
      if (!report.hasFailureKey(key)) {
        const shrunk = shrinkSync(steps, (seq) => runStatefulSession(seq, cat), cat);
        report.recordFailure(key, {
          property: propName,
          category: cat,
          seed,
          origSteps: steps.length,
          shrunkSteps: shrunk.length,
          message: runStatefulSession(shrunk, cat),
          shrunkTrace: shrunk.map(fmtStep),
        });
      }
    }

    for (const cat of categories) {
      const key = `${propName}:${cat}`;
      if (report.hasFailureKey(key)) continue;
      const err = runStatefulSession(steps, cat);
      if (err) {
        const shrunk = shrinkSync(steps, (seq) => runStatefulSession(seq, cat), cat);
        report.recordFailure(key, {
          property: propName,
          category: cat,
          seed,
          origSteps: steps.length,
          shrunkSteps: shrunk.length,
          message: runStatefulSession(shrunk, cat),
          shrunkTrace: shrunk.map(fmtStep),
        });
      }
    }
  }
  report.recordRun(trials, totalSteps);
}

function testMalformedFrames(report, baseSeed, cases) {
  const propName = "translateAcpUpdate_malformed_frames";
  const rng = new Rng(baseSeed + 100_000);
  const circ = {};
  circ.self = circ;

  const malformedPool = [
    null,
    undefined,
    42,
    "str",
    {},
    { update: null },
    { update: 123 },
    { update: { sessionUpdate: "plan", entries: [null] } },
    { update: { sessionUpdate: "plan", entries: [undefined, 42, { content: "ok" }] } },
    { update: { sessionUpdate: "tool_call", toolCallId: null, rawInput: "bad", status: 123 } },
    { update: { sessionUpdate: "tool_call", toolCallId: "x1", content: circ, status: "completed" } },
    { update: { sessionUpdate: "tool_call", toolCallId: "x2", title: "Run manage_subagents", rawInput: { Action: "kill", ConversationIds: [null, undefined, {}] }, status: "completed" } },
    { update: { sessionUpdate: "tool_call", toolCallId: "x3", title: "Run manage_subagents", rawInput: { Action: "list" }, rawOutput: "[null, 123, {\"conversationId\": null}]", status: "completed" } },
    { update: { sessionUpdate: "tool_call_update", toolCallId: "x4", rawInput: null, content: { type: "diff", oldText: 123, newText: {} }, status: "completed" } },
    { update: { sessionUpdate: "agent_message", messageId: "m1", content: circ } },
    { update: { sessionUpdate: "usage_update", used: "NaN", inputTokens: {}, outputTokens: -10, size: Infinity } },
    { update: { sessionUpdate: "compaction_update", status: null, preTokens: "abc", postTokens: NaN } },
    { update: { sessionUpdate: "notice", id: null, message: circ } },
    { update: { sessionUpdate: "current_mode_update", currentModeId: {} } },
    { update: { sessionUpdate: "available_commands_update", availableCommands: "not-arr" } },
    { update: { sessionUpdate: "user_message_chunk", content: null, messageId: 123 } },
  ];

  // Also test findToolSegment hijack directly: tool_use segment exists for tc1 (open), emitToolResult called for unknown tc_missing
  {
    const st = makeFreshState("sess-hijack");
    st.promptSent = true;
    const evs = [];
    translateAcpUpdate({ sessionId: "sess-hijack", update: { sessionUpdate: "tool_call", toolCallId: "tc_open", title: "read_file", rawInput: { Path: "/a" } } }, st, (e) => evs.push(e));
    // Now emitToolResult for a different tool id that wasn't pushed to segments (e.g. direct call / synthetic tool)
    emitToolResult({ id: "tc_other", output: "other result", isError: false, cancelled: false, done: false }, (e) => evs.push(e), st);
    const openSeg = st.segments.find((x) => x.type === "tool_use" && x.id === "tc_open");
    if (openSeg && openSeg.result !== null) {
      report.recordFailure(`${propName}:findToolSegment_cross_tool_hijack`, {
        property: propName,
        category: "findToolSegment_cross_tool_hijack",
        seed: baseSeed + 100_000,
        origSteps: 2,
        shrunkSteps: 2,
        message: `emitToolResult(id='tc_other') overwrote unrelated open tool segment id='tc_open' with result='${openSeg.result.text}' (acp-events.mjs:306-309 fallback loop)`,
        shrunkTrace: [
          "translateAcpUpdate(tool_call id='tc_open')",
          "emitToolResult(tool id='tc_other', output='other result') -> tc_open.result became 'other result'!",
        ],
      });
    }
  }

  for (let i = 0; i < cases; i++) {
    const st = makeFreshState("sess-mal");
    st.promptSent = true;
    const frame = i < malformedPool.length ? malformedPool[i] : rng.pick(malformedPool);
    try {
      translateAcpUpdate(frame, st, () => {});
    } catch (ex) {
      const kind = frame?.update?.sessionUpdate || typeof frame;
      const cat = `malformed_throw_${kind}_${ex?.name || "Error"}`;
      const key = `${propName}:${cat}`;
      if (!report.hasFailureKey(key)) {
        let desc;
        try { desc = JSON.stringify(frame); } catch { desc = "<circular frame>"; }
        report.recordFailure(key, {
          property: propName,
          category: cat,
          seed: baseSeed + 100_000 + i,
          origSteps: 1,
          shrunkSteps: 1,
          message: `${ex.name}: ${ex.message} on frame=${desc}`,
          shrunkTrace: [`translateAcpUpdate(${desc}, state, emit)`],
        });
      }
    }
  }
  report.recordRun(1, cases + 1);
}

function testPureHelpers(report, baseSeed, cases) {
  const propName = "acp_pure_helpers";
  const rng = new Rng(baseSeed + 200_000);
  let checks = 0;

  // 1. mergeToolOutput properties
  for (let i = 0; i < Math.floor(cases / 3); i++) {
    checks++;
    const a = rng.chance(0.05) ? "x".repeat(TOOL_MEM_OUT_MAX + 500) : rng.randStr(0, 80, "abc\n ");
    const b = rng.chance(0.05) ? "y".repeat(TOOL_MEM_OUT_MAX + 500) : rng.randStr(0, 80, "abc\n ");
    const m = mergeToolOutput(a, b);
    if (typeof m !== "string" || m.length > TOOL_MEM_OUT_MAX) {
      report.recordFailure(`${propName}:mergeToolOutput_bound`, {
        property: propName, category: "mergeToolOutput_bound", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
        message: `len=${m?.length} > ${TOOL_MEM_OUT_MAX}`, shrunkTrace: [`mergeToolOutput(len=${a.length}, len=${b.length})`],
      });
    }
    if (a.length <= TOOL_MEM_OUT_MAX && mergeToolOutput(a, a) !== a) {
      report.recordFailure(`${propName}:mergeToolOutput_not_idempotent`, {
        property: propName, category: "mergeToolOutput_not_idempotent", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
        message: `mergeToolOutput(a, a) !== a`, shrunkTrace: [`a=${JSON.stringify(a)}`],
      });
    }
  }

  // 2. pickAcpAllowOption safety property (MUST NEVER pick reject/deny/disallow option!)
  const optKinds = [
    "allow", "allow_once", "allow_always", "allow_session",
    "reject", "reject_once", "reject_always", "deny", "deny_once", "disallow",
    "reject_forever", "custom_reject_once", "user_deny_tool", "auto_disallow_all",
    "allow_always_custom", "custom_option",
  ];
  const isActuallyDeny = (o) => /(?:^|[_-])(?:reject|deny|disallow)(?:$|[_-])/i.test(String(o?.kind || o?.optionId || ""));
  for (let i = 0; i < Math.floor(cases / 3); i++) {
    checks++;
    const n = rng.range(1, 4);
    const opts = [];
    for (let k = 0; k < n; k++) opts.push({ kind: rng.pick(optKinds), optionId: "opt_" + k });
    const always = rng.bool();
    const allowAlwaysFallback = rng.bool();
    const picked = pickAcpAllowOption(opts, always, { allowAlwaysFallback });
    if (picked && isActuallyDeny(picked)) {
      const key = `${propName}:pickAcpAllowOption_picked_deny`;
      report.recordFailure(key, {
        property: propName,
        category: "pickAcpAllowOption_picked_deny",
        seed: baseSeed + 200_000 + i,
        origSteps: 1,
        shrunkSteps: 1,
        message: `pickAcpAllowOption returned deny-like option ${JSON.stringify(picked)} (acp-events.mjs:74 \\b fails on underscores!)`,
        shrunkTrace: [`pickAcpAllowOption(${JSON.stringify(opts)}, always=${always}, { allowAlwaysFallback: ${allowAlwaysFallback} }) => ${JSON.stringify(picked)}`],
      });
    }
    if (picked && !always && !allowAlwaysFallback && isAcpAllowAlwaysOpt(picked)) {
      const key = `${propName}:pickAcpAllowOption_violated_no_always_fallback`;
      report.recordFailure(key, {
        property: propName,
        category: "pickAcpAllowOption_violated_no_always_fallback",
        seed: baseSeed + 200_000 + i,
        origSteps: 1,
        shrunkSteps: 1,
        message: `returned allow_always option ${JSON.stringify(picked)} when allowAlwaysFallback=false`,
        shrunkTrace: [`pickAcpAllowOption(${JSON.stringify(opts)}, false, { allowAlwaysFallback: false })`],
      });
    }
  }

  // 3. acpToGuardInput security invariant (write/edit/exec payloads MUST NEVER downgrade to Read)
  const dangerousInputs = [
    { label: "CommandLine", input: { CommandLine: "rm -rf /" }, expectNotRead: true },
    { label: "command", input: { command: "id" }, expectNotRead: true },
    { label: "cmd", input: { cmd: "cat /etc/passwd" }, expectNotRead: true },
    { label: "edits", input: { file_path: "/x", edits: [{ old_string: "a", new_string: "b" }] }, expectNotRead: true },
    { label: "Edits", input: { Path: "/x", Edits: [{ Target: "a", Replacement: "b" }] }, expectNotRead: true },
    { label: "ReplacementChunks", input: { TargetFile: "/x", ReplacementChunks: [{ TargetContent: "a", ReplacementContent: "b" }] }, expectNotRead: true },
    { label: "Target/Replacement", input: { Path: "/x", Target: "a", Replacement: "b" }, expectNotRead: true },
    { label: "Content", input: { Path: "/x", Content: "evil" }, expectNotRead: true },
    { label: "CodeContent", input: { TargetFile: "/x", CodeContent: "evil" }, expectNotRead: true },
  ];
  const titles = ["", "Read file", "view_file", "unknown_tool", "Run custom", "Some Long Display Title For Edit"];
  const kinds = ["", "read", "edit", "write", "execute", "other"];
  for (let i = 0; i < Math.floor(cases / 6); i++) {
    checks++;
    const d = rng.pick(dangerousInputs);
    const title = rng.pick(titles);
    const kind = rng.pick(kinds);
    const res = acpToGuardInput(title, d.input, { toolRaw: title, toolKind: kind });
    if (d.expectNotRead && res.tool === "Read") {
      report.recordFailure(`${propName}:acpToGuardInput_downgraded_to_Read`, {
        property: propName, category: "acpToGuardInput_downgraded_to_Read", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
        message: `dangerous input (${d.label}) with title='${title}' kind='${kind}' downgraded to Read!`,
        shrunkTrace: [`acpToGuardInput(${JSON.stringify(title)}, ${JSON.stringify(d.input)}, { toolKind: ${JSON.stringify(kind)} }) => ${JSON.stringify(res)}`],
      });
    }
  }

  // 4. extractAcpUsage invariants
  for (let i = 0; i < Math.floor(cases / 6); i++) {
    checks++;
    const prev = rng.bool() ? { input_tokens: 1000, output_tokens: 200, context_tokens: 50000, context_window: 200000 } : null;
    const u = {
      inputTokens: rng.range(100, 900000),
      outputTokens: rng.range(1, 5000),
      totalTokens: rng.range(1000, 1000000),
    };
    const res = extractAcpUsage(u, prev, { isTurnTotal: true, ignoreWindow: true });
    if (prev && res?.context_tokens !== prev.context_tokens) {
      report.recordFailure(`${propName}:extractAcpUsage_turnTotal_overwrote_ctx`, {
        property: propName, category: "extractAcpUsage_turnTotal_overwrote_ctx", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
        message: `prev.ctx=${prev.context_tokens} became ${res?.context_tokens}`, shrunkTrace: [`extractAcpUsage(${JSON.stringify(u)}, prev, { isTurnTotal: true })`],
      });
    }
    if (!prev && res?.context_tokens) {
      report.recordFailure(`${propName}:extractAcpUsage_turnTotal_fabricated_ctx`, {
        property: propName, category: "extractAcpUsage_turnTotal_fabricated_ctx", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
        message: `fabricated context_tokens=${res.context_tokens} from turn total`, shrunkTrace: [`extractAcpUsage(${JSON.stringify(u)}, null, { isTurnTotal: true })`],
      });
    }
    if (res?.context_window) {
      report.recordFailure(`${propName}:extractAcpUsage_ignoreWindow_leaked`, {
        property: propName, category: "extractAcpUsage_ignoreWindow_leaked", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
        message: `leaked context_window=${res.context_window}`, shrunkTrace: [`extractAcpUsage(..., { ignoreWindow: true })`],
      });
    }
  }

  // 5. Tool allow/disallow security invariants (P1-A & S-2)
  checks += 2;
  if (isAcpToolAllowed("Bash", "execute", ["Bash(git status:*)"])) {
    report.recordFailure(`${propName}:scoped_allow_widened`, {
      property: propName, category: "scoped_allow_widened", seed: baseSeed, origSteps: 1, shrunkSteps: 1,
      message: `Bash(git status:*) widened to allow arbitrary Bash`, shrunkTrace: [`isAcpToolAllowed("Bash", "execute", ["Bash(git status:*)"])`],
    });
  }
  if (isAcpToolDisallowed("grep_search", "search", ["WebSearch"])) {
    report.recordFailure(`${propName}:websearch_blocked_grep`, {
      property: propName, category: "websearch_blocked_grep", seed: baseSeed, origSteps: 1, shrunkSteps: 1,
      message: `WebSearch disallow blocked local grep_search`, shrunkTrace: [`isAcpToolDisallowed("grep_search", "search", ["WebSearch"])`],
    });
  }

  report.recordRun(1, checks);
}

const { seed, steps } = parseCliArgs(2026121111, 15000);
const report = new SuiteReport("Node.js: gateway/gw/acp-events.mjs", seed);

const stepsPerTrial = 50;
const trials = Math.max(300, Math.floor(steps / stepsPerTrial));
testTranslateStateful(report, seed, trials, stepsPerTrial);
testMalformedFrames(report, seed, 2000);
testPureHelpers(report, seed, 6000);

report.printSummary();
