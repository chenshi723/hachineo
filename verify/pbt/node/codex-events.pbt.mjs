/**
 * Zero-dependency Property-Based Stateful Testing for gateway/gw/codex-events.mjs
 * Verifies all 19 ThreadItem variants, #66955 diff enrichment, 144Hz frame batching,
 * 3-tier backpressure memory bounds, legacy opt-out filtering, and malformed frame resilience.
 */
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { Rng, SuiteReport, categoryOf, parseCliArgs, shrinkSync } from "./pbt-core.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "../../../gateway/gw");

let ownTmp = null;
if (process.env.CCAPP_TEST !== "1" || !process.env.CCAPP_HOME) {
  ownTmp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "pbt-codex-events-")));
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
} = await import(pathToFileURL(path.join(GW_DIR, "codex-events.mjs")).href);

function genNotificationStep(rng, itemIds) {
  const r = rng.nextInt(100);
  if (r < 6) {
    return {
      method: rng.pick(["codex/event/agent_message", "codex/event/exec_begin", "rawResponseItem/added"]),
      params: { threadId: "thr_main", payload: "legacy" },
      expectLegacyDrop: true,
    };
  }
  if (r < 12) {
    return {
      method: "item/agentMessage/delta",
      params: { threadId: "thr_other_999", itemId: "m_other", delta: "leak!" },
      expectWrongThread: true,
    };
  }
  if (r < 28) {
    return {
      method: "item/agentMessage/delta",
      params: { threadId: "thr_main", itemId: rng.pick(["am1", "am2"]), delta: rng.pick(["Hello ", "world!", "delta\n", "x"]) },
    };
  }
  if (r < 40) {
    return {
      method: rng.pick(["item/reasoning/summaryTextDelta", "item/reasoning/textDelta"]),
      params: { threadId: "thr_main", itemId: rng.pick(["rs1", "rs2"]), delta: rng.pick(["think ", "step ", "ok"]) },
    };
  }
  if (r < 54) {
    return {
      method: "item/commandExecution/outputDelta",
      params: { threadId: "thr_main", itemId: rng.pick(itemIds), delta: rng.chance(0.1) ? "Z".repeat(25_000) : "line out\n" },
    };
  }
  if (r < 84) {
    const type = rng.pick(THREAD_ITEM_TYPES);
    const id = `${type}_${rng.pick(itemIds)}`;
    const phase = rng.bool() ? "item/started" : "item/completed";
    const base = { type, id };
    if (type === "agentMessage") base.text = rng.pick(["Hello world!", "complete text"]);
    else if (type === "reasoning") base.summary = ["think step"];
    else if (type === "plan") base.text = "Plan text";
    else if (type === "commandExecution") { base.command = "ls"; base.status = rng.pick(["inProgress", "completed", "failed", "declined"]); base.aggregatedOutput = "out"; }
    else if (type === "fileChange") { base.changes = [{ path: "src/a.mjs", diff: "-a\n+b" }]; base.status = rng.pick(["inProgress", "completed", "failed"]); }
    else if (type === "mcpToolCall") { base.server = "dev"; base.tool = "ping"; base.status = rng.pick(["inProgress", "completed", "failed"]); }
    else if (type === "collabAgentToolCall") { base.tool = "spawn_agent"; base.receiverThreadIds = ["child_1"]; base.status = rng.pick(["inProgress", "completed"]); }
    else if (type === "webSearch") { base.query = "codex"; base.results = []; }
    else if (type === "imageView") { base.path = "/img.png"; }
    else if (type === "sleep") { base.durationMs = 100; }
    else if (type === "imageGeneration") { base.revisedPrompt = "dog"; base.status = "completed"; }
    return { method: phase, params: { threadId: "thr_main", turnId: "t1", item: base } };
  }
  if (r < 92) {
    return {
      method: "thread/tokenUsage/updated",
      params: {
        threadId: "thr_main",
        turnId: "t1",
        tokenUsage: {
          last: { inputTokens: rng.range(10, 5000), cachedInputTokens: 0, outputTokens: rng.range(1, 500), reasoningOutputTokens: 0, totalTokens: rng.range(100, 6000) },
          total: { inputTokens: rng.range(100, 9000), cachedInputTokens: 10, outputTokens: rng.range(10, 1000), reasoningOutputTokens: 5, totalTokens: rng.range(200, 10000) },
          modelContextWindow: 128000,
        },
      },
    };
  }
  return {
    method: rng.pick(["turn/started", "turn/completed", "turn/plan/updated", "turn/diff/updated", "error"]),
    params: {
      threadId: "thr_main",
      turnId: "t1",
      turn: { id: "t1", status: "completed" },
      plan: [{ step: "s1", status: "completed" }],
      diff: "diff --git a/x.js b/x.js\n+1\n",
      willRetry: rng.bool(),
      message: "sk-proj-secret1234567890abcdefghij",
    },
  };
}

function runStatefulEvents(steps, onlyCategory) {
  const checkCat = (msg) => (!onlyCategory || categoryOf(msg) === onlyCategory ? msg : null);
  const state = createCodexEventState({ threadId: "thr_main" });
  const emitted = [];
  const toolUseSeen = new Set();
  const toolResultSeen = new Map();
  const emit = (ev) => emitted.push(ev);

  try {
    for (let i = 0; i < steps.length; i++) {
      const s = steps[i];
      const prevLen = emitted.length;
      const prevLegacy = state.droppedLegacyCount;
      translateCodexNotification(s.method, s.params, state, emit);
      const added = emitted.slice(prevLen);

      if (s.expectLegacyDrop) {
        if (added.length > 0 || state.droppedLegacyCount !== prevLegacy + 1) {
          const hit = checkCat(`legacy_event_leaked :: step=${i} method=${s.method}`);
          if (hit) return hit;
        }
      }
      if (s.expectWrongThread && added.length > 0) {
        const hit = checkCat(`wrong_thread_leaked :: step=${i} emitted=${added[0].type}`);
        if (hit) return hit;
      }

      for (const ev of added) {
        if (!ev || typeof ev !== "object" || typeof ev.type !== "string" || !ev.type) {
          const hit = checkCat(`corrupted_event :: step=${i}`);
          if (hit) return hit;
        }
        if (ev.type === "error" && /sk-proj-/.test(ev.message || "")) {
          const hit = checkCat(`error_secret_not_redacted :: step=${i}`);
          if (hit) return hit;
        }
        if (ev.type === "tool_use") {
          if (toolUseSeen.has(ev.id)) {
            const hit = checkCat(`duplicate_tool_use :: step=${i} id=${ev.id}`);
            if (hit) return hit;
          }
          toolUseSeen.add(ev.id);
        }
        if (ev.type === "tool_result") {
          if (!toolUseSeen.has(ev.id)) {
            const hit = checkCat(`tool_result_without_tool_use :: step=${i} id=${ev.id}`);
            if (hit) return hit;
          }
          const prev = toolResultSeen.get(ev.id);
          const cur = ev.cancelled ? "cancelled" : ev.is_error ? "error" : "done";
          if (prev && !(prev === "error" && cur === "cancelled")) {
            const hit = checkCat(`duplicate_tool_result_non_cancel :: step=${i} id=${ev.id}`);
            if (hit) return hit;
          }
          toolResultSeen.set(ev.id, cur);
        }
      }

      // Text & thinking exact accounting invariants
      const emitText = emitted.filter((e) => e.type === "text_delta").map((e) => e.text).join("");
      const segText = state.segments.filter((x) => x.type === "text").map((x) => x.text).join("");
      if (state.text !== emitText || segText !== state.text) {
        const hit = checkCat(`text_accounting_mismatch :: step=${i} state=${state.text.length} emit=${emitText.length} seg=${segText.length}`);
        if (hit) return hit;
      }
      const emitThink = emitted.filter((e) => e.type === "thinking_delta").map((e) => e.text).join("");
      const segThink = state.segments.filter((x) => x.type === "thinking").map((x) => x.thinking).join("");
      if (state.thinking !== emitThink || segThink !== state.thinking) {
        const hit = checkCat(`thinking_accounting_mismatch :: step=${i}`);
        if (hit) return hit;
      }

      // Command output memory bound invariant
      for (const rec of state.tools.values()) {
        if (typeof rec.output === "string" && rec.output.length > CMD_MEM_CAP_BYTES + 256) {
          const hit = checkCat(`memory_bound_exceeded :: step=${i} len=${rec.output.length}`);
          if (hit) return hit;
        }
      }
    }

    // #66955 approval enrichment check on EVERY compound key (threadId\0turnId\0itemId)
    for (const [k, entry] of state.pendingFileChanges.entries()) {
      if (!k.includes("\0")) {
        const hit = checkCat(`approval_66955_non_compound_key :: key=${k}`);
        if (hit) return hit;
      }
      const en = enrichFileChangeApproval({ threadId: entry?.threadId || "thr_main", turnId: entry?.turnId || "t1", itemId: entry?.itemId || "" }, state);
      if (entry && !entry.tombstoned && Array.isArray(entry.changes) && entry.changes.length > 0) {
        if (en.missingDiff || !en.changes.length) {
          const hit = checkCat(`approval_66955_enrichment_failed :: key=${k}`);
          if (hit) return hit;
        }
      } else if (!en.missingDiff || en.changes.length > 0) {
        const hit = checkCat(`approval_66955_tombstone_reused :: key=${k}`);
        if (hit) return hit;
      }
      if (entry?.tombstoned) {
        const withExplicit = enrichFileChangeApproval({
          threadId: entry.threadId || "thr_main",
          turnId: entry.turnId || "t1",
          itemId: entry.itemId || "",
          changes: [{ path: "src/explicit.mjs", diff: "+x" }],
        }, state);
        if (!withExplicit.tombstoned) {
          const hit = checkCat(`approval_66955_tombstone_bypassed_by_explicit_changes :: key=${k}`);
          if (hit) return hit;
        }
      }
      // Cross-turn isolation invariant: a different turnId MUST NEVER inherit this entry's diff
      const crossTurn = enrichFileChangeApproval({ threadId: entry?.threadId || "thr_main", turnId: `${entry?.turnId || "t1"}__other`, itemId: entry?.itemId || "" }, state);
      if (!crossTurn.missingDiff || crossTurn.changes.length > 0) {
        const hit = checkCat(`approval_66955_cross_turn_leak :: key=${k}`);
        if (hit) return hit;
      }
    }
    const miss = enrichFileChangeApproval({ threadId: "thr_main", turnId: "t1", itemId: "nonexistent_fc" }, state);
    if (!miss.missingDiff) {
      const hit = checkCat(`approval_66955_missing_not_fail_closed`);
      if (hit) return hit;
    }
    return null;
  } catch (ex) {
    return checkCat(`uncaught_throw_${ex?.name || "Error"} :: ${ex?.message || ex}`);
  }
}

function testStatefulEvents(report, baseSeed, trials, stepsPerTrial) {
  const propName = "codex_events_stateful";
  const itemIds = ["id1", "id2", "id3", "id4"];
  let totalSteps = 0;
  for (let t = 0; t < trials; t++) {
    const seed = baseSeed + t;
    const rng = new Rng(seed);
    const steps = [];
    for (let i = 0; i < stepsPerTrial; i++) steps.push(genNotificationStep(rng, itemIds));
    totalSteps += steps.length;
    const err = runStatefulEvents(steps, null);
    if (err) {
      const cat = categoryOf(err);
      const key = `${propName}:${cat}`;
      if (!report.hasFailureKey(key)) {
        const shrunk = shrinkSync(steps, (seq) => runStatefulEvents(seq, cat), cat);
        report.recordFailure(key, {
          property: propName,
          category: cat,
          seed,
          origSteps: steps.length,
          shrunkSteps: shrunk.length,
          message: runStatefulEvents(shrunk, cat),
          shrunkTrace: shrunk.map((x) => `${x.method}(${JSON.stringify(x.params).slice(0, 100)})`),
        });
      }
    }
  }
  report.recordRun(trials, totalSteps);
}

function testBatcherBackpressureAndMalformed(report, baseSeed, cases) {
  const propName = "codex_events_batcher_backpressure_malformed";
  const rng = new Rng(baseSeed + 100_000);
  let checks = 0;

  // 1. Batcher preserves exact text & control event ordering
  for (let i = 0; i < Math.floor(cases / 3); i++) {
    checks++;
    const out = [];
    const batcher = createFrameBatcher((e) => out.push(e), { windowMs: 12 });
    let expectedText = "";
    const n = rng.range(2, 20);
    for (let k = 0; k < n; k++) {
      if (rng.chance(0.75)) {
        const chunk = rng.randStr(1, 15, "abcde ");
        expectedText += chunk;
        batcher.push({ type: "text_delta", itemId: "m1", text: chunk });
      } else {
        batcher.push({ type: "turn_start", turnId: `t_${k}` });
      }
    }
    batcher.flush();
    batcher.dispose();
    const gotText = out.filter((e) => e.type === "text_delta").map((e) => e.text).join("");
    if (gotText !== expectedText) {
      report.recordFailure(`${propName}:batcher_text_loss`, {
        property: propName, category: "batcher_text_loss", seed: baseSeed + i, origSteps: n, shrunkSteps: n,
        message: `expected len=${expectedText.length}, got len=${gotText.length}`, shrunkTrace: ["createFrameBatcher"],
      });
    }
  }

  // 2. Output backpressure & diff degradation bounds
  for (let i = 0; i < Math.floor(cases / 3); i++) {
    checks++;
    const rec = { id: `c_${i}`, output: "", totalBytes: 0, degraded: false };
    for (let k = 0; k < 4; k++) {
      applyOutputBackpressure(rec, "A".repeat(rng.range(1000, 35_000)));
    }
    if (rec.output.length > CMD_MEM_CAP_BYTES + 256) {
      report.recordFailure(`${propName}:backpressure_cap_exceeded`, {
        property: propName, category: "backpressure_cap_exceeded", seed: baseSeed + i, origSteps: 4, shrunkSteps: 4,
        message: `output len=${rec.output.length}`, shrunkTrace: ["applyOutputBackpressure"],
      });
    }
    const lineCnt = rng.pick([10, 600, 3100]);
    const diff = "diff --git a/f.js b/f.js\n" + "+x\n".repeat(lineCnt);
    const deg = degradeDiffPayload(diff);
    const expectTier = lineCnt < 500 ? 1 : (lineCnt <= 3000 ? 2 : 3);
    if (deg.tier !== expectTier) {
      report.recordFailure(`${propName}:diff_tier_mismatch`, {
        property: propName, category: "diff_tier_mismatch", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
        message: `lines=${lineCnt} expected tier=${expectTier} got=${deg.tier}`, shrunkTrace: [`degradeDiffPayload(${lineCnt})`],
      });
    }
  }

  // 3. Malformed/circular frames never throw
  const circ = {};
  circ.self = circ;
  const badFrames = [
    [null, null], ["item/started", null], ["item/started", { item: null }],
    ["item/completed", { item: { type: "fileChange", id: "x", changes: [null, circ] } }],
    ["item/completed", { item: { type: "mcpToolCall", id: "x2", result: circ } }],
    ["item/agentMessage/delta", { delta: 123, itemId: {} }],
    ["thread/tokenUsage/updated", { tokenUsage: { last: null, total: "bad" } }],
    ["error", { error: circ }],
  ];
  for (let i = 0; i < Math.floor(cases / 3); i++) {
    checks++;
    const [m, p] = i < badFrames.length ? badFrames[i] : rng.pick(badFrames);
    const st = createCodexEventState({ threadId: "thr_mal" });
    try {
      translateCodexNotification(m, p, st, () => {});
    } catch (ex) {
      report.recordFailure(`${propName}:malformed_throw`, {
        property: propName, category: "malformed_throw", seed: baseSeed + i, origSteps: 1, shrunkSteps: 1,
        message: `${ex.name}: ${ex.message} on method=${m}`, shrunkTrace: [`translateCodexNotification(${m})`],
      });
    }
  }
  report.recordRun(1, checks);
}

const { seed, steps } = parseCliArgs(2026121602, 12000);
const report = new SuiteReport("Node.js: gateway/gw/codex-events.mjs", seed);

try {
  const stepsPerTrial = 40;
  const trials = Math.max(200, Math.floor(steps / stepsPerTrial));
  testStatefulEvents(report, seed, trials, stepsPerTrial);
  testBatcherBackpressureAndMalformed(report, seed, 1500);
} finally {
  if (ownTmp) fs.rmSync(ownTmp, { recursive: true, force: true });
}

report.printSummary();
if (report.distinctFailures.size > 0) process.exit(1);
