import { describe, it, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1") {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-events-test-")));
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = path.join(ownTmp, "home");
  process.env.CCAPP_WORKSPACE = path.join(ownTmp, "work");
  fs.mkdirSync(process.env.CCAPP_HOME, { recursive: true });
  fs.mkdirSync(process.env.CCAPP_WORKSPACE, { recursive: true });
}

const {
  CMD_MEM_CAP_BYTES,
  THREAD_ITEM_TYPES,
  applyOutputBackpressure,
  createCodexEventState,
  createFrameBatcher,
  degradeDiffPayload,
  enrichFileChangeApproval,
  translateCodexNotification,
  translateThreadItem,
} = await import("../gw/codex-events.mjs");

after(() => {
  if (ownTmp) {
    try { fs.rmSync(ownTmp, { recursive: true, force: true }); } catch { /* 清理测试目录失败可忽略 */ }
  }
});

describe("codex-events.mjs (L1)", () => {
  it("maps all 19 ThreadItem variants cleanly without error", () => {
    assert.equal(THREAD_ITEM_TYPES.length, 19);
    const state = createCodexEventState({ threadId: "thr_1" });
    const events = [];
    const emit = (e) => events.push(e);

    const samples = [
      { type: "userMessage", id: "i1", content: [{ type: "text", text: "hi" }] },
      { type: "hookPrompt", id: "i2", fragments: [{ text: "hook" }] },
      { type: "agentMessage", id: "i3", text: "hello world" },
      { type: "functionCallOutput", id: "i4", name: "fn1", output: "ok" },
      { type: "plan", id: "i5", text: "1. step" },
      { type: "reasoning", id: "i6", summary: ["thinking..."], content: [] },
      { type: "commandExecution", id: "i7", command: "ls", cwd: "/w", status: "completed", aggregatedOutput: "a.txt" },
      { type: "fileChange", id: "i8", changes: [{ path: "a.js", diff: "+x" }], status: "completed" },
      { type: "mcpToolCall", id: "i9", server: "dev", tool: "ping", arguments: {}, result: "pong", status: "completed" },
      { type: "dynamicToolCall", id: "i10", namespace: "ns", tool: "run", arguments: {}, contentItems: ["ok"], success: true },
      { type: "collabAgentToolCall", id: "i11", tool: "spawn_agent", senderThreadId: "thr_1", receiverThreadIds: ["thr_2"], status: "completed" },
      { type: "subAgentActivity", id: "i12", agentThreadId: "thr_2", kind: "working", model: "gpt-5.5" },
      { type: "webSearch", id: "i13", query: "codex", results: ["r1"] },
      { type: "imageView", id: "i14", path: "/a.png" },
      { type: "sleep", id: "i15", durationMs: 500 },
      { type: "imageGeneration", id: "i16", revisedPrompt: "cat", savedPath: "/cat.png", status: "completed" },
      { type: "enteredReviewMode", id: "i17", review: "pr-1" },
      { type: "exitedReviewMode", id: "i18", review: "pr-1" },
      { type: "contextCompaction", id: "i19" },
    ];

    for (const item of samples) {
      assert.equal(translateThreadItem("started", item, state, emit), true, `started ${item.type}`);
      assert.equal(translateThreadItem("completed", item, state, emit), true, `completed ${item.type}`);
    }
    assert.equal(state.text, "hello world");
    assert.equal(state.thinking, "thinking...");
    assert.equal(state.sawCompacted, true);
    assert.equal(state.reviewMode, false);
    assert.ok(events.some((e) => e.type === "ag" && e.k === "spawn"));
    assert.ok(events.some((e) => e.type === "ag" && e.k === "activity"));
    assert.ok(events.some((e) => e.type === "compact" && e.status === "completed"));
  });

  it("enriches #66955 item/fileChange/requestApproval from prior item/started cache and fails closed if missing", () => {
    const state = createCodexEventState({ threadId: "thr_fc" });
    const events = [];
    translateCodexNotification("item/started", {
      threadId: "thr_fc",
      turnId: "turn_1",
      item: { type: "fileChange", id: "fc_1", changes: [{ path: "target.txt", diff: "-OLD\n+NEW" }], status: "inProgress" },
    }, state, (e) => events.push(e));

    const enriched = enrichFileChangeApproval({ threadId: "thr_fc", turnId: "turn_1", itemId: "fc_1", reason: "edit" }, state);
    assert.equal(enriched.missingDiff, false);
    assert.equal(enriched.diffEnriched, true);
    assert.equal(enriched.changes.length, 1);
    assert.equal(enriched.changes[0].path, "target.txt");

    const missing = enrichFileChangeApproval({ threadId: "thr_fc", turnId: "turn_1", itemId: "fc_unknown" }, state);
    assert.equal(missing.missingDiff, true);
    assert.equal(missing.changes.length, 0);
  });

  it("batches consecutive deltas under 144Hz budget and bypasses/flushes immediately for control events", async () => {
    const emitted = [];
    const batcher = createFrameBatcher((e) => emitted.push(e), { windowMs: 12 });
    try {
      batcher.push({ type: "text_delta", itemId: "m1", text: "Hello " });
      batcher.push({ type: "text_delta", itemId: "m1", text: "World" });
      assert.equal(emitted.length, 0);
      // Control event flushes buffered deltas BEFORE emitting control event
      batcher.push({ type: "turn_done", turnId: "t1", status: "completed" });
      assert.equal(emitted.length, 2);
      assert.equal(emitted[0].type, "text_delta");
      assert.equal(emitted[0].text, "Hello World");
      assert.equal(emitted[1].type, "turn_done");

      // Timer-based flush test
      batcher.push({ type: "thinking_delta", itemId: "r1", text: "A" });
      batcher.push({ type: "thinking_delta", itemId: "r1", text: "B" });
      await new Promise((r) => setTimeout(r, 30));
      assert.equal(emitted.length, 3);
      assert.equal(emitted[2].text, "AB");
    } finally {
      batcher.dispose();
    }
  });

  it("applies 3-tier backpressure for large command output and large diffs", () => {
    const tmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "codex-bp-")));
    try {
      const rec = { id: "cmd_1", output: "", totalBytes: 0, degraded: false };
      const chunk = "0123456789abcdef".repeat(4096); // 64KB
      applyOutputBackpressure(rec, chunk, { logDir: tmp, threadId: "thr_bp" });
      const bp = applyOutputBackpressure(rec, chunk, { logDir: tmp, threadId: "thr_bp" });
      assert.equal(bp.degraded, true);
      assert.ok(bp.omittedBytes > 0);
      assert.ok(bp.output.length <= CMD_MEM_CAP_BYTES + 128);
      assert.ok(bp.logFilePath && fs.existsSync(bp.logFilePath));

      // Diff Tier 1 (<500 lines)
      const d1 = degradeDiffPayload("diff --git a/a.js b/a.js\n+line1\n-line0\n");
      assert.equal(d1.tier, 1);
      assert.equal(d1.mode, "full");

      // Diff Tier 2 (500-3000 lines)
      const d2Text = "diff --git a/b.js b/b.js\n" + "+x\n".repeat(600);
      const d2 = degradeDiffPayload(d2Text);
      assert.equal(d2.tier, 2);
      assert.equal(d2.mode, "collapsed_summary");
      assert.equal(d2.diff, null);
      assert.equal(d2.files[0].added, 600);

      // Diff Tier 3 (>3000 lines)
      const d3Text = "diff --git a/c.js b/c.js\n" + "+y\n".repeat(3200);
      const d3 = degradeDiffPayload(d3Text, { diffDir: tmp, turnId: "turn_big" });
      assert.equal(d3.tier, 3);
      assert.equal(d3.mode, "indexed_spill");
      assert.ok(d3.patchFilePath && fs.existsSync(d3.patchFilePath));
    } finally {
      fs.rmSync(tmp, { recursive: true, force: true });
    }
  });

  it("drops leaked codex/event/* and rawResponseItem/* notifications and counts them", () => {
    const leaks = [];
    const state = createCodexEventState({ threadId: "thr_1", onLegacyLeak: (m) => leaks.push(m) });
    const events = [];
    assert.equal(translateCodexNotification("codex/event/agent_message", { msg: "dup" }, state, (e) => events.push(e)), false);
    assert.equal(translateCodexNotification("rawResponseItem/completed", { item: {} }, state, (e) => events.push(e)), false);
    assert.equal(state.droppedLegacyCount, 2);
    assert.deepEqual(leaks, ["codex/event/agent_message", "rawResponseItem/completed"]);
    assert.equal(events.length, 0);
  });

  it("handles empty-summary reasoning lifecycle cleanly without ugly blank text", () => {
    const state = createCodexEventState({ threadId: "thr_r" });
    const events = [];
    const emit = (e) => events.push(e);

    // Case 1: reasoning starts and completes with empty summary -> running marker then discard_partial
    translateCodexNotification("item/started", { item: { type: "reasoning", id: "rs_empty", summary: [], content: [] } }, state, emit);
    assert.deepEqual(events[0], { type: "thinking", itemId: "rs_empty", text: "", status: "running" });
    translateCodexNotification("item/completed", { item: { type: "reasoning", id: "rs_empty", summary: [], content: [] } }, state, emit);
    assert.deepEqual(events[1], { type: "discard_partial", think: true, itemId: "rs_empty", emptyOnly: true });
    assert.equal(state.thinking, "");

    // Case 2: reasoning starts empty, receives summaryTextDelta, then completes -> NO discard_partial
    events.length = 0;
    translateCodexNotification("item/started", { item: { type: "reasoning", id: "rs_live", summary: [], content: [] } }, state, emit);
    translateCodexNotification("item/reasoning/summaryTextDelta", { itemId: "rs_live", delta: "Analyzing..." }, state, emit);
    translateCodexNotification("item/completed", { item: { type: "reasoning", id: "rs_live", summary: ["Analyzing..."], content: [] } }, state, emit);
    assert.equal(events[0].type, "thinking");
    assert.equal(events[1].type, "thinking_delta");
    assert.equal(events[1].text, "Analyzing...");
    assert.equal(events.some((e) => e.type === "discard_partial"), false);
    assert.equal(state.thinking, "Analyzing...");
  });

  it("distinguishes functionCallOutput started vs completed and preserves real error status", () => {
    const state = createCodexEventState({ threadId: "thr_fn" });
    const events = [];
    const emit = (e) => events.push(e);

    translateThreadItem("started", { type: "functionCallOutput", id: "fn_1", name: "lookup", arguments: { q: "x" } }, state, emit);
    assert.equal(events.length, 1);
    assert.equal(events[0].type, "tool_use");
    assert.equal(events[0].kind, "function");
    assert.equal(events[0].name, "lookup");

    translateThreadItem("completed", { type: "functionCallOutput", id: "fn_1", name: "lookup", isError: true, output: "boom" }, state, emit);
    assert.equal(events.length, 2);
    assert.equal(events[1].type, "tool_result");
    assert.equal(events[1].ok, false);
    assert.equal(events[1].is_error, true);
    assert.equal(events[1].text, "boom");

    translateThreadItem("completed", { type: "functionCallOutput", id: "fn_2", name: "fetch", status: "failed", output: "404" }, state, emit);
    const fn2Res = events.find((e) => e.type === "tool_result" && e.id === "fn_2");
    assert.equal(fn2Res.ok, false);
    assert.equal(fn2Res.is_error, true);
  });

  it("surfaces warning, configWarning, thread/status/changed, autoApprovalReview, and handles unknown methods safely", () => {
    const state = createCodexEventState({ threadId: "thr_n" });
    const events = [];
    const emit = (e) => events.push(e);

    assert.equal(translateCodexNotification("warning", { message: "quota low" }, state, emit), true);
    assert.equal(translateCodexNotification("configWarning", { summary: "bad key", details: "foo" }, state, emit), true);
    assert.equal(translateCodexNotification("thread/status/changed", { status: { type: "waitingOnApproval", activeFlags: ["waitingOnApproval"] } }, state, emit), true);
    assert.equal(translateCodexNotification("thread/status/changed", { status: { type: "systemError", message: "backend crashed" } }, state, emit), true);
    assert.equal(translateCodexNotification("item/autoApprovalReview/started", { itemId: "cmd_1" }, state, emit), true);
    assert.equal(translateCodexNotification("item/futureUnrecognized", { foo: 1 }, state, emit), false);

    const notes = events.filter((e) => e.type === "note" && e.kind === "warning");
    assert.equal(notes.length, 3);
    assert.match(notes[0].message, /quota low/);
    assert.match(notes[1].message, /bad key \(foo\)/);
    assert.match(notes[2].message, /backend crashed/);
  });

  it("splits leading <think>/<thinking>/<thought> tags with whitespace trim and never splits prose or fenced code", () => {
    const state = createCodexEventState({ threadId: "thr_think" });
    const events = [];
    const emit = (e) => events.push(e);

    for (const chunk of [
      "  \n<th",
      "ink>step 1 ",
      "step 2</th",
      "ink>\n<thinking>step 3</thinking>\r\n\r\n",
      "Answer: 1 < 2 <THINK>literal</THINK>\n```js\nconst t = \"<thought>code</thought>\";\n```",
    ]) {
      translateCodexNotification("item/agentMessage/delta", { itemId: "m1", delta: chunk }, state, emit);
    }
    translateCodexNotification("item/completed", {
      item: {
        type: "agentMessage",
        id: "m1",
        text: "  \n<think>step 1 step 2</think>\n<thinking>step 3</thinking>\r\n\r\nAnswer: 1 < 2 <THINK>literal</THINK>\n```js\nconst t = \"<thought>code</thought>\";\n```",
      },
    }, state, emit);

    assert.equal(state.thinking, "step 1 step 2step 3");
    assert.equal(state.text, 'Answer: 1 < 2 <THINK>literal</THINK>\n```js\nconst t = "<thought>code</thought>";\n```');

    // Message starting with partial tag prefix flushes safely on completion
    const stPartial = createCodexEventState({ threadId: "thr_p" });
    translateCodexNotification("item/agentMessage/delta", { itemId: "m2", delta: "<thi" }, stPartial, () => {});
    translateCodexNotification("item/completed", { item: { type: "agentMessage", id: "m2", text: "<thi" } }, stPartial, () => {});
    assert.equal(stPartial.thinking, "");
    assert.equal(stPartial.text, "<thi");
  });

  it("handles item/reasoning/summaryPartAdded paragraph breaks and quiet v2 codex 0.178.0 notifications", () => {
    const state = createCodexEventState({ threadId: "thr_v2" });
    const events = [];
    const emit = (e) => events.push(e);

    assert.equal(translateCodexNotification("item/reasoning/summaryPartAdded", { itemId: "r1", summaryIndex: 0 }, state, emit), true);
    translateCodexNotification("item/reasoning/summaryTextDelta", { itemId: "r1", delta: "First part" }, state, emit);
    assert.equal(translateCodexNotification("item/reasoning/summaryPartAdded", { itemId: "r1", summaryIndex: 1 }, state, emit), true);
    translateCodexNotification("item/reasoning/summaryTextDelta", { itemId: "r1", delta: "Second part" }, state, emit);
    assert.equal(state.thinking, "First part\n\nSecond part");

    for (const quietMethod of [
      "item/fileChange/outputDelta",
      "item/commandExecution/terminalInteraction",
      "thread/started",
      "thread/compacted",
      "thread/closed",
      "thread/name/updated",
      "serverRequest/resolved",
    ]) {
      assert.equal(translateCodexNotification(quietMethod, { threadId: "thr_v2", itemId: "x1" }, state, emit), true, `${quietMethod} should be handled quietly`);
    }
    assert.equal(state.sawCompacted, true);
  });

  it("suppresses synthetic modelContextWindow for custom/relay turns and prefers knownContextWindow", () => {
    const payload = {
      tokenUsage: {
        last: { inputTokens: 1000, cachedInputTokens: 0, outputTokens: 200, reasoningOutputTokens: 0, totalTokens: 1200 },
        total: { inputTokens: 1000, cachedInputTokens: 0, outputTokens: 200, reasoningOutputTokens: 0, totalTokens: 1200 },
        modelContextWindow: 190000,
      },
    };

    const stSuppress = createCodexEventState({ threadId: "t1", suppressReportedContextWindow: true, knownContextWindow: 0 });
    const ev1 = [];
    translateCodexNotification("thread/tokenUsage/updated", payload, stSuppress, (e) => ev1.push(e));
    assert.equal(stSuppress.usage.context_window, undefined);
    assert.equal(ev1[0].contextWindow, undefined);

    const stKnown = createCodexEventState({ threadId: "t2", suppressReportedContextWindow: true, knownContextWindow: 1_000_000 });
    const ev2 = [];
    translateCodexNotification("thread/tokenUsage/updated", payload, stKnown, (e) => ev2.push(e));
    assert.equal(stKnown.usage.context_window, 1_000_000);
    assert.equal(ev2[0].contextWindow, 1_000_000);
  });

  it("enforces P1-3 compact usage invariants (ABCC, ABCLL, ABCA, ABCUB, ABCT, ABCX, ABCD)", () => {
    const usageA = {
      last: { totalTokens: 150000, inputTokens: 149300, outputTokens: 700, cachedInputTokens: 0, reasoningOutputTokens: 0 },
      total: { totalTokens: 220000, inputTokens: 210000, outputTokens: 10000, cachedInputTokens: 0, reasoningOutputTokens: 0 },
    };
    const recomputeB = {
      last: { totalTokens: 3200, inputTokens: 0, outputTokens: 0, cachedInputTokens: 0, reasoningOutputTokens: 0 },
      total: { totalTokens: 220000, inputTokens: 210000, outputTokens: 10000, cachedInputTokens: 0, reasoningOutputTokens: 0 },
    };

    const st = createCodexEventState({ threadId: "thr_p13" });
    const evs = [];
    const emit = (e) => evs.push(e);

    translateCodexNotification("turn/started", { threadId: "thr_p13", turn: { id: "t_cur" } }, st, emit);
    translateCodexNotification("item/started", { threadId: "thr_p13", turnId: "t_cur", item: { id: "c1", type: "contextCompaction" } }, st, emit);
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_p13", turnId: "t_cur", tokenUsage: usageA }, st, emit);
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_p13", turnId: "t_cur", tokenUsage: recomputeB }, st, emit);
    translateCodexNotification("item/completed", { threadId: "thr_p13", turnId: "t_cur", item: { id: "c1", type: "contextCompaction" } }, st, emit);

    // ABCC + ABCLL: duplicate item/completed and duplicate thread/compacted do not reset or double-emit
    translateCodexNotification("item/completed", { threadId: "thr_p13", turnId: "t_cur", item: { id: "c1", type: "contextCompaction" } }, st, emit);
    translateCodexNotification("thread/compacted", { threadId: "thr_p13", turnId: "t_cur" }, st, emit);
    translateCodexNotification("thread/compacted", { threadId: "thr_p13", turnId: "t_cur" }, st, emit);
    assert.equal(evs.filter((e) => e.type === "compact" && e.status === "completed").length, 1);
    assert.equal(st.usage.context_tokens, 3200);
    assert.equal(st.usage.context_estimated, true);

    // ABCA + ABCT + ABCX: replay A, cumulative-only total, wrong-turn, and wrong-thread never mutate state.usage
    const evsBeforeNoise = evs.length;
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_p13", turnId: "t_cur", tokenUsage: usageA }, st, emit);
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_p13", turnId: "t_cur", tokenUsage: { total: { totalTokens: 220000 } } }, st, emit);
    assert.equal(translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_p13", turnId: "t_old", tokenUsage: usageA }, st, emit), false);
    assert.equal(translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_other", turnId: "t_cur", tokenUsage: usageA }, st, emit), false);
    assert.equal(translateCodexNotification("thread/compacted", { threadId: "thr_p13", turnId: "t_old" }, st, emit), false);
    assert.equal(evs.length, evsBeforeNoise);
    assert.equal(st.usage.context_tokens, 3200);

    // ABCD: thread/compacted with explicit postTokens=3711 emits live usage sync while keeping completions at 1
    translateCodexNotification("thread/compacted", { threadId: "thr_p13", turnId: "t_cur", postTokens: 3711 }, st, emit);
    assert.equal(evs.filter((e) => e.type === "compact" && e.status === "completed").length, 1);
    assert.equal(st.usage.context_tokens, 3711);
    assert.equal(Boolean(st.usage.context_estimated), false);
    const lastEv = evs[evs.length - 1];
    assert.equal(lastEv.type, "usage");
    assert.equal(lastEv.contextTokens, 3711);
    assert.equal(Boolean(lastEv.estimated), false);

    // ABCUB: late recompute after actual(3711 or 3500) never downgrades actual
    translateCodexNotification("thread/tokenUsage/updated", { threadId: "thr_p13", turnId: "t_cur", tokenUsage: recomputeB }, st, emit);
    assert.equal(st.usage.context_tokens, 3711);
    assert.equal(Boolean(st.usage.context_estimated), false);

    // Normal turn without last never falls back to total.totalTokens
    const stNoLast = createCodexEventState({ threadId: "thr_nolast" });
    const evNoLast = [];
    translateCodexNotification("thread/tokenUsage/updated", {
      threadId: "thr_nolast",
      tokenUsage: { total: { totalTokens: 220000, inputTokens: 210000, outputTokens: 10000 } },
    }, stNoLast, (e) => evNoLast.push(e));
    assert.equal(stNoLast.usage.context_tokens, undefined);
    assert.equal(evNoLast[0].contextTokens, undefined);
  });
});
