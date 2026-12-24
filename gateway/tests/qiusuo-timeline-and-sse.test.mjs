import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";
import { fileURLToPath } from "node:url";

import { CFG, PATHS } from "../gw/config.mjs";
import { RUNS } from "../gw/runs.mjs";
import { publish } from "../gw/bus.mjs";
import { runEmit } from "../gw/queue.mjs";
import { appendAgMarkSegment, emitToolResult, translateAcpUpdate } from "../gw/acp-events.mjs";
import { persistAcpAssistantOnly, persistAcpTurn } from "../gw/acp-store.mjs";
import { reconcileFinishedSubagents } from "../gw/acp-subagents.mjs";
import { latestContextTokens, latestTurnStats, readSessionPage, transcriptItems } from "../gw/transcript.mjs";
import { buildNativeSessionPage, highlightCode, loadUiBlocksSandbox, routeNative } from "../gw/native.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");

function makeMockRes() {
  const ee = new EventEmitter();
  let status = 200;
  let headers = {};
  const chunks = [];
  return Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    socket: { setNoDelay() {} },
    writeHead(code, h = {}) { status = code; headers = h; },
    setHeader(k, v) { headers[k.toLowerCase()] = v; },
    write(chunk) { chunks.push(Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk)); return true; },
    end(chunk) { if (chunk) this.write(chunk); this.writableEnded = true; ee.emit("close"); },
    destroy() { this.destroyed = true; ee.emit("close"); },
    get statusCode() { return status; },
    json() { return JSON.parse(chunks.join("")); },
    sseEvents() {
      const evs = [];
      for (const frame of chunks.join("").split("\n\n")) {
        const lines = frame.split("\n");
        let id = null, data = null;
        for (const l of lines) {
          if (l.startsWith("id: ")) id = l.slice(4);
          else if (l.startsWith("data: ")) data = l.slice(6);
        }
        if (data) {
          try { evs.push({ id, ev: JSON.parse(data) }); } catch {}
        }
      }
      return evs;
    },
  });
}

function makeMockReq(method, urlPath) {
  const req = Readable.from([]);
  req.method = method;
  req.url = urlPath;
  req.headers = {};
  return req;
}

test("ACP 交错时间线：[thinking1, tool1, text1, thinking2, tool2, ag_mark, text2] 按真实顺序落盘、parentUuid 串联并兼容历史拍平格式", async () => {
  const sid = "qiusuo-timeline-" + crypto.randomUUID().slice(0, 8);
  const state = {
    text: "",
    thinking: "",
    tools: new Map(),
    segments: [],
    knownToolIds: new Set(),
    usage: null,
    promptSent: true,
    cwd: CFG.workspace,
    sessionId: sid,
  };
  const emitted = [];
  const emit = (e) => emitted.push(e);

  // 1) thinking1 -> tool1 -> text1 -> thinking2 -> tool2 -> ag_mark -> text2
  translateAcpUpdate({ update: { sessionUpdate: "agent_thought_chunk", content: { type: "text", text: "思考一" } } }, state, emit);
  translateAcpUpdate({ update: { sessionUpdate: "agent_thought_chunk", content: { type: "text", text: "续写" } } }, state, emit);
  translateAcpUpdate({ update: { sessionUpdate: "tool_call", toolCallId: "t1", name: "read_file", rawInput: { Path: "/tmp/one.txt" }, status: "in_progress" } }, state, emit);
  translateAcpUpdate({ update: { sessionUpdate: "tool_call_update", toolCallId: "t1", status: "completed", rawOutput: "content-one" } }, state, emit);
  translateAcpUpdate({ update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "中间结论。" } } }, state, emit);
  translateAcpUpdate({ update: { sessionUpdate: "agent_thought", messageId: "th-2", content: { type: "text", text: "思考二" } } }, state, emit);
  translateAcpUpdate({ update: { sessionUpdate: "tool_call", toolCallId: "t2", name: "send_message", rawInput: { Recipient: "coder", Message: "请修复" }, status: "in_progress" } }, state, emit);
  translateAcpUpdate({ update: { sessionUpdate: "tool_call_update", toolCallId: "t2", status: "completed", rawOutput: "sent" } }, state, emit);
  appendAgMarkSegment(state, { type: "ag", k: "done", name: "Coder", by: "main", status: "done" });
  translateAcpUpdate({ update: { sessionUpdate: "agent_message", messageId: "m-final", content: { type: "text", text: "最终回复。" } } }, state, emit);

  assert.deepEqual(
    state.segments.map((s) => s.type),
    ["thinking", "tool_use", "text", "thinking", "tool_use", "ag_mark", "text"],
  );
  assert.equal(state.segments[0].thinking, "思考一续写");
  assert.equal(state.text, "中间结论。最终回复。");

  const usage = { input_tokens: 100, output_tokens: 7200, cache_read_input_tokens: 400, context_tokens: 18500 };
  persistAcpTurn({
    cwd: CFG.workspace,
    sessionId: sid,
    userText: "请按步骤排查",
    assistantText: state.text,
    thinking: state.thinking,
    tools: [...state.tools.values()],
    segments: state.segments,
    model: "gemini-4-neon",
    usage,
    durationMs: 2551000, // 42m 31s
  });

  const encDir = path.join(PATHS.projects, String(fs.realpathSync(CFG.workspace)).replace(/[^A-Za-z0-9]/g, "-"));
  const file = path.join(encDir, `${sid}.jsonl`);
  assert.ok(fs.existsSync(file));

  try {
    const rawLines = fs.readFileSync(file, "utf8").trim().split("\n").map((l) => JSON.parse(l));
    // user, asst[think1, t1], user[tr1], asst[text1], asst[think2, t2], user[tr2], asst[ag_mark, text2]
    assert.equal(rawLines.length, 7);
    for (let i = 1; i < rawLines.length; i++) {
      assert.equal(rawLines[i].parentUuid, rawLines[i - 1].uuid, `第 ${i} 行 parentUuid 必须串联前一行 uuid`);
    }
    assert.equal(rawLines[rawLines.length - 1].durationMs, 2551000);
    assert.equal(rawLines[rawLines.length - 1].message.usage.output_tokens, 7200);
    assert.equal(rawLines[rawLines.length - 2].type, "user");
    assert.equal(rawLines[rawLines.length - 2].message.content[0].type, "tool_result");

    const stats = await latestTurnStats(file);
    assert.deepEqual(stats, { durationMs: 2551000, outputTokens: 7200 });
    assert.equal(await latestContextTokens(file), 18500);

    const pageData = await readSessionPage(file, { limit: 40 });
    const roles = pageData.items.map((it) => it.role);
    assert.deepEqual(roles, [
      "user", "thinking", "tool_use", "tool_result", "assistant",
      "thinking", "tool_use", "tool_result", "ag_mark", "assistant",
    ]);

    const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
    const conv = mod.itemsToBlocks(pageData.items, { pageKey: "p0", mergeProse: true, cwd: CFG.workspace });
    const types = [...conv.blocks].map((b) => b.type);
    assert.deepEqual(types, [
      "msg_header", "paragraph", "msg_footer",
      "msg_header", "tool_group", "paragraph", "tool_group", "ag_mark", "paragraph", "msg_footer",
    ]);
    const asstHead = conv.blocks.find((b) => b.type === "msg_header" && b.role === "assistant");
    assert.equal(asstHead.badge, "用时 42m 31s");
    const agBlock = conv.blocks.find((b) => b.type === "ag_mark");
    assert.equal(agBlock.name, "Coder");
    assert.equal(agBlock.status, "done");
    assert.equal(agBlock.text, "← Coder 完成");

    // 验证 persistAcpAssistantOnly 也支持 segments，且无 segments 时兼容历史拍平路径
    const sidIdle = "qiusuo-idle-" + crypto.randomUUID().slice(0, 8);
    const idleFile = path.join(encDir, `${sidIdle}.jsonl`);
    persistAcpAssistantOnly({
      cwd: CFG.workspace,
      sessionId: sidIdle,
      assistantText: "唤醒回报",
      thinking: "",
      tools: [],
      segments: [{ type: "ag_mark", name: "Watcher", status: "done", text: "← Watcher 完成" }, { type: "text", text: "唤醒回报" }],
      model: "gemini-4-neon",
      usage: { output_tokens: 42, context_tokens: 5000 },
      durationMs: 3200,
    });
    const idleStats = await latestTurnStats(idleFile);
    assert.deepEqual(idleStats, { durationMs: 3200, outputTokens: 42 });
    fs.rmSync(idleFile, { force: true });

    // 验证传统无 segments 拍平调用回退仍然可用
    const sidLegacy = "qiusuo-legacy-" + crypto.randomUUID().slice(0, 8);
    const legacyFile = path.join(encDir, `${sidLegacy}.jsonl`);
    persistAcpTurn({
      cwd: CFG.workspace,
      sessionId: sidLegacy,
      userText: "旧版提问",
      assistantText: "旧版回答",
      thinking: "旧版思考",
      tools: [{ id: "lt1", name: "read_file", input: { Path: "/tmp/old" }, output: "old-ok", isError: false, cancelled: false }],
      model: "gemini-4-neon",
      usage: { context_tokens: 1234, output_tokens: 56 },
    });
    const legacyPage = await readSessionPage(legacyFile, { limit: 20 });
    assert.deepEqual(legacyPage.items.map((it) => it.role), ["user", "thinking", "tool_use", "tool_result", "assistant"]);
    fs.rmSync(legacyFile, { force: true });
  } finally {
    fs.rmSync(file, { force: true });
  }
});

test("native.mjs PASSTHROUGH_TYPES 透传 ag/quota/billing/run_tokens，且 /api/native/session/:id 返回完整上下文与末轮统计", async () => {
  const projDir = path.join(PATHS.projects, "test-qiusuo-sse");
  fs.mkdirSync(projDir, { recursive: true });
  const sid = "qiusuo-sse-1";
  const file = path.join(projDir, `${sid}.jsonl`);
  fs.writeFileSync(file, [
    JSON.stringify({ type: "user", uuid: "u-q1", cwd: CFG.workspace, message: { role: "user", content: "测试元数据" } }),
    JSON.stringify({
      type: "assistant", uuid: "a-q1", durationMs: 45120,
      message: {
        role: "assistant", id: "m-q1",
        content: [{ type: "text", text: "完成" }],
        usage: { context_tokens: 24680, output_tokens: 1357 },
      },
    }),
  ].join("\n") + "\n");

  const run = {
    id: "r_qs_sse", sessionId: sid, cwd: CFG.workspace, text: "实时运行",
    startedAt: Date.now(), log: [], ended: false, pend: null, pendTimer: null,
  };
  RUNS.set(run.id, run);
  const sseRes = makeMockRes();

  try {
    const rq = makeMockReq("GET", `/api/native/session/${sid}`);
    const rs = makeMockRes();
    await routeNative(rq, rs, new URL(`http://127.0.0.1/api/native/session/${sid}`), `/api/native/session/${sid}`);
    assert.equal(rs.statusCode, 200);
    const sess = rs.json();
    assert.equal(sess.contextTokens, 24680);
    assert.equal(typeof sess.contextWindow, "number");
    assert.equal(typeof sess.compactLine, "number");
    assert.equal(sess.lastRunDurationMs, 45120);
    assert.equal(sess.lastRunOutputTokens, 1357);

    // 验证 ?before=... 不带 contextTokens
    const oldUrl = `/api/native/session/${sid}?before=${encodeURIComponent(sess.cursor)}`;
    const rqOld = makeMockReq("GET", oldUrl);
    const rsOld = makeMockRes();
    await routeNative(rqOld, rsOld, new URL(`http://127.0.0.1${oldUrl}`), `/api/native/session/${sid}`);
    assert.equal(Object.hasOwn(rsOld.json(), "contextTokens"), false);

    // 连接 /api/native/events
    const evUrl = `/api/native/events?focus=${sid}&since=${encodeURIComponent(`${sess.busBoot}.${sess.busSeq}`)}`;
    await routeNative(makeMockReq("GET", evUrl), sseRes, new URL(`http://127.0.0.1${evUrl}`), "/api/native/events");

    runEmit(run, { type: "run_start", text: "实时运行", startedAt: Date.now() - 5000 });
    runEmit(run, { type: "run_tokens", out: 888 });
    runEmit(run, { type: "ag", k: "done", id: "ag_1", name: "Scout", by: "main", status: "done", at: Date.now() });
    runEmit(run, { type: "run_end", aborted: false, at: Date.now() });
    RUNS.delete(run.id);

    // post-run_end 的 quota / billing / ag(无 runId 与带 stale runId) 均必须透传且不鬼影重启 msg_header
    publish({ type: "quota" });
    publish({ type: "billing" });
    publish({ type: "ag", sessionId: sid, k: "done", id: "ag_post_1", name: "PostAgent", by: "main", status: "done", at: Date.now() });
    publish({ type: "ag", runId: run.id, sessionId: sid, k: "done", id: "ag_post_2", name: "StaleRunAgent", by: "main", status: "done", at: Date.now() });

    const evs = sseRes.sseEvents().map((x) => x.ev);
    assert.ok(evs.some((e) => e.type === "run_tokens" && e.out === 888), "应透传 run_tokens");
    assert.ok(evs.some((e) => e.type === "quota"), "应透传 quota");
    assert.ok(evs.some((e) => e.type === "billing"), "应透传 billing");
    assert.ok(evs.some((e) => e.type === "ag" && e.k === "done" && e.name === "Scout" && e.by === "main"), "应透传活跃轮 ag:done");
    assert.ok(evs.some((e) => e.type === "ag" && e.k === "done" && e.name === "PostAgent"), "应透传 run_end 后的 ag:done");
    assert.ok(evs.some((e) => e.type === "ag" && e.k === "done" && e.name === "StaleRunAgent"), "应透传带 stale runId 的 ag:done");

    const ghostHeaders = evs.filter((e) => e.type === "patch_blocks" && e.blocks?.some((b) => b.type === "msg_header" && b.streaming === true));
    assert.equal(ghostHeaders.length, 1, "run_end 后带 runId 的 ag 事件不得重建第二条 streaming msg_header");
  } finally {
    if (run.pendTimer) clearTimeout(run.pendTimer);
    RUNS.delete(run.id);
    sseRes.destroy();
    fs.rmSync(file, { force: true });
    fs.rmSync(projDir, { recursive: true, force: true });
  }
});

test("acp-subagents reconcileFinishedSubagents 发射的 ag:done 包含 name 与 by", () => {
  const agents = new Map([
    ["ag-tool-1", { id: "ag-tool-1", convId: "11111111-1111-1111-1111-111111111111", name: "CodeReviewer", by: "main", status: "running", startedAt: Date.now() - 2000 }],
  ]);
  const reported = new Set(["11111111-1111-1111-1111-111111111111"]);
  const emitted = [];
  const changed = reconcileFinishedSubagents({
    agents,
    bgTasks: new Map(),
    poolScope: "test",
    sessionId: "sess-rec-1",
    cwd: "",
    reportedConvs: reported,
    emitAg: (e) => emitted.push(e),
    brainDir: path.join(CFG.home, "nonexistent-brain"),
  });
  assert.equal(changed, true);
  assert.equal(emitted.length, 1);
  assert.equal(emitted[0].k, "done");
  assert.equal(emitted[0].name, "CodeReviewer");
  assert.equal(emitted[0].by, "main");
});

test("ui-blocks.js：耗时计算、text_delta 结束 thinking、fmtChars、summarizeToolInput 与 ag_mark", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });

  assert.equal(mod.fmtChars(9300), "9.3k 字");
  assert.equal(mod.fmtChars(558), "558 字");
  assert.equal(mod.fmtChars(228), "228 字");

  const cwdUser = "/data/user/0/ha.chi.neo/files/home/workspace/HachiNeo";
  assert.equal(
    mod.summarizeToolInput("read_file", { Path: "/data/data/ha.chi.neo/files/home/workspace/HachiNeo/gateway/gw/native.mjs", StartLine: 10, EndLine: 25 }, cwdUser),
    "gateway/gw/native.mjs:10-25",
  );
  assert.equal(
    mod.summarizeToolInput("send_message", { Recipient: "84eed2aa-26ef-46f9-9863-f4e238ce8ec6", Message: "请检查状态" }, cwdUser),
    "→ 84eed2aa-26e · 请检查状态",
  );
  assert.equal(
    mod.summarizeToolInput("invoke_subagent", { Role: "Codebase Researcher", Prompt: "查找 SSE 事件" }, cwdUser),
    "Codebase Researcher · 查找 SSE 事件",
  );
  assert.equal(
    mod.summarizeToolInput("manage_task", { Action: "status", TaskId: "task-3" }, cwdUser),
    "status task-3",
  );
  assert.equal(
    mod.summarizeToolInput("schedule", { Prompt: "提醒检查", DurationSeconds: 30 }, cwdUser),
    "30s · 提醒检查",
  );

  // 流式：thinking_delta -> text_delta 自动将 thinking 置为 done，ag:done 发出 ag_mark，run_end 计算用时
  const t0 = 1_700_000_000_000;
  const st = mod.createLiveTurnState("r_ui", "s_ui", 1, { mergeProse: true, compactToolPatches: true, cwd: cwdUser });
  let doc = { schemaEpoch: 1, blocks: [] };
  const patches = [];
  const push = (ev) => {
    for (const p of mod.reduceLiveEvent(st, ev)) {
      patches.push(p);
      doc = mod.applyNativePatch(doc, p);
    }
  };
  push({ type: "run_start", runId: "r_ui", sessionId: "s_ui", startedAt: t0 });
  push({ type: "thinking_delta", runId: "r_ui", sessionId: "s_ui", text: "A".repeat(9300) });
  push({ type: "text_delta", runId: "r_ui", sessionId: "s_ui", text: "第一句回复" });
  push({ type: "ag", runId: "r_ui", sessionId: "s_ui", k: "done", id: "ag1", name: "Verifier", by: "main", status: "done" });
  push({ type: "run_end", runId: "r_ui", sessionId: "s_ui", at: t0 + 2551000, aborted: false });

  const tg = doc.blocks.find((b) => b.type === "tool_group");
  assert.equal(tg.status, "done");
  assert.equal(tg.items[0].status, "done", "text_delta 必须把在跑 thinking 置为 done");
  assert.equal(tg.items[0].summary, "9.3k 字");

  const agMark = doc.blocks.find((b) => b.type === "ag_mark");
  assert.ok(agMark);
  assert.equal(agMark.name, "Verifier");
  assert.equal(agMark.status, "done");
  assert.equal(agMark.text, "← Verifier 完成");
  assert.ok(agMark.blockId && agMark.msgId);

  const head = doc.blocks.find((b) => b.type === "msg_header");
  assert.equal(head.badge, "用时 42m 31s");
});
