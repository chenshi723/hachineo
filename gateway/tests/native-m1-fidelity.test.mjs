import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { EventEmitter } from "node:events";
import { fileURLToPath } from "node:url";

import { bindBusQueuePort, publish } from "../gw/bus.mjs";
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [], snapshot: () => ({ runs: [], queue: [] }) });
import { acpSessionFile, persistAcpAssistantOnly, persistAcpTurn } from "../gw/acp-store.mjs";
import { readSessionPage, transcriptItems } from "../gw/transcript.mjs";
import { highlightCode, loadUiBlocksSandbox, routeNative, applyExtraToolResultsInPlace } from "../gw/native.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");

function makeSseRes() {
  const ee = new EventEmitter();
  const chunks = [];
  return Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    socket: { setNoDelay() {} },
    writeHead() {},
    setHeader() {},
    write(chunk) { chunks.push(Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk)); return true; },
    end(chunk) { if (chunk) this.write(chunk); this.writableEnded = true; ee.emit("close"); },
    destroy() { this.destroyed = true; ee.emit("close"); },
    sseEvents() {
      const evs = [];
      for (const frame of chunks.join("").split("\n\n")) {
        for (const l of frame.split("\n")) {
          if (l.startsWith("data:")) {
            try { evs.push(JSON.parse(l.slice(5).trim())); } catch {}
          }
        }
      }
      return evs;
    },
  });
}

function runLive(mod, events, opts = {}) {
  const st = mod.createLiveTurnState("r_m1", "s_m1", 1, { mergeProse: true, compactToolPatches: true, ...opts });
  let doc = { schemaEpoch: 1, blocks: [] };
  const patches = [];
  for (const ev of events) {
    for (const p of mod.reduceLiveEvent(st, ev)) {
      patches.push(p);
      doc = mod.applyNativePatch(doc, p);
    }
  }
  return { st, doc, patches };
}

test("M1：displayToolName、summarizeToolInput 与 summarizeGroupTitle 全量对齐", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const cwd = "/data/user/0/ha.chi.neo/files/home/workspace/HachiNeo";

  assert.equal(mod.displayToolName("run read_file (gateway/gw/native.mjs)", {}), "read_file");
  assert.equal(mod.displayToolName("default_api:edit_file", {}), "edit_file");
  assert.equal(mod.displayToolName("", { Recipient: "peer-1", Message: "hi" }), "send_message");
  assert.equal(mod.displayToolName("", { TypeName: "self", Prompt: "inspect" }), "invoke_subagent");

  assert.equal(
    mod.summarizeToolInput("ask_question", { questions: [{ question: "选择哪种方案？" }, { question: "补充说明" }] }, cwd),
    "选择哪种方案？ (+1)",
  );
  assert.equal(
    mod.summarizeToolInput("update_steps", { Steps: [{ Status: "done" }, { Status: "in_progress" }, { Status: "done" }] }, cwd),
    "2/3",
  );
  assert.equal(
    mod.summarizeToolInput("run_command", { CommandLine: "ls -la", description: "列出目录" }, cwd),
    "列出目录",
  );
  assert.equal(
    mod.summarizeToolInput("custom_tool", { ScriptPath: `${cwd}/scripts/test.mjs` }, cwd),
    "scripts/test.mjs",
  );
  assert.equal(
    mod.summarizeToolInput("custom_tool", { foo: 123 }, cwd),
    "{\"foo\":123}",
  );

  // toolCount <= 1 保持“思考 · 1 个步骤”和单步 summary
  const single = mod.summarizeGroupTitle([
    { kind: "thinking", status: "done", name: "思考过程", summary: "120 字" },
    { kind: "tool", status: "done", name: "read_file", summary: "a.js" },
  ]);
  assert.equal(single.title, "思考 · 1 个步骤");
  assert.equal(single.summary, "a.js");
  assert.equal(single.status, "done");

  // toolCount >= 2 汇总分类计数 + 状态优先级
  const multi = mod.summarizeGroupTitle([
    { kind: "thinking", status: "done", name: "思考过程", summary: "50 字" },
    { kind: "tool", status: "done", name: "read_file", summary: "a.js" },
    { kind: "tool", status: "done", name: "edit_file", summary: "b.js" },
    { kind: "tool", status: "done", name: "run_command", summary: "npm test" },
    { kind: "tool", status: "done", name: "search_web", summary: "q" },
    { kind: "tool", status: "done", name: "ask_question", summary: "q?" },
  ]);
  assert.equal(multi.title, "思考 · 5 个步骤");
  assert.equal(multi.summary, "读取 1 个文件 · 修改 1 个文件 · 运行 1 条命令 · 搜索 1 次 · 其他 1 步");

  assert.equal(mod.summarizeGroupTitle([
    { kind: "thinking", status: "done", name: "思考过程" },
    { kind: "tool", status: "cancelled", name: "read_file" },
  ]).status, "cancelled");
  assert.equal(mod.summarizeGroupTitle([
    { kind: "tool", status: "background", name: "invoke_subagent" },
    { kind: "tool", status: "error", name: "read_file" },
  ]).status, "background");
  assert.equal(mod.summarizeGroupTitle([
    { kind: "tool", status: "interrupted", name: "run_command" },
  ]).status, "interrupted");
  assert.equal(mod.summarizeGroupTitle([
    { kind: "tool", status: "unknown", name: "run_command" },
  ]).status, "unknown");
});

test("M1：thinking 累计长度不被分段 thinking 覆盖、discard_partial 修剪尾字与思考", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const chunkA = "A".repeat(2500);
  const { doc } = runLive(mod, [
    { type: "run_start", runId: "r_th", sessionId: "s_m1" },
    { type: "thinking_delta", text: chunkA },
    // 非全量分段 thinking 到达时，prevLen(2500) 不得被 tChunk.length(50) 覆盖
    { type: "thinking", text: "B".repeat(50) },
    { type: "discard_partial", think: 50 },
    { type: "text_delta", text: "Hello world!" },
    { type: "discard_partial", text: 6 },
    { type: "run_end", aborted: false },
  ]);

  const tg = doc.blocks.find((b) => b.type === "tool_group");
  assert.equal(tg.items[0].summary, "2.5k 字");
  const para = doc.blocks.find((b) => b.type === "paragraph");
  assert.equal(para.text, "Hello");
});

test("M1：异步 invoke_subagent / bg shell background 生命周期、ag:done 连续合并与 SSE 透传门控", async () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const { doc } = runLive(mod, [
    { type: "run_start", runId: "r_bg", sessionId: "s_m1" },
    { type: "tool_use", id: "tu_ag1", name: "invoke_subagent", input: { Role: "Verifier", Prompt: "run check" } },
    { type: "tool_result", id: "tu_ag1", ok: true, text: "Subagent launched in background. ConversationId: conv-111" },
    { type: "tool_use", id: "tu_sh1", name: "run_command", input: { CommandLine: "npm run dev", IsDaemon: true } },
    { type: "tool_result", id: "tu_sh1", ok: true, text: "Command is still running in background" },
    { type: "run_end", aborted: false },
  ]);

  const tgAfterEnd = doc.blocks.find((b) => b.type === "tool_group");
  assert.equal(tgAfterEnd.status, "background");
  assert.equal(tgAfterEnd.items[0].status, "background", "run_end 不得覆盖 background 工具状态");
  assert.equal(tgAfterEnd.items[1].status, "background");

  // 活轮次内 sub_progress / sub_done / bg_done / ag:done 与连续 ag_mark 合并
  const { doc: docLiveDone } = runLive(mod, [
    { type: "run_start", runId: "r_bg2", sessionId: "s_m1" },
    { type: "tool_use", id: "tu_ag2", name: "invoke_subagent", input: { Role: "Researcher", Prompt: "scan" } },
    { type: "tool_result", id: "tu_ag2", ok: true, text: "ConversationId: conv-222" },
    { type: "sub_progress", id: "conv-222", summary: "正在分析第 3 个文件" },
    { type: "ag", k: "done", id: "conv-222", name: "Researcher", by: "main", status: "done" },
    { type: "ag", k: "done", id: "conv-333", name: "Reviewer", by: "main", status: "done" },
    { type: "run_end", aborted: false },
  ]);
  const tg2 = docLiveDone.blocks.find((b) => b.type === "tool_group");
  assert.equal(tg2.items[0].status, "done");
  assert.equal(tg2.items[0].summary, "正在分析第 3 个文件");
  const agMarks = docLiveDone.blocks.filter((b) => b.type === "ag_mark");
  assert.equal(agMarks.length, 1, "连续两条 ag_mark 必须合并为一条");
  assert.equal(agMarks[0].text, "← Researcher 完成 · ← Reviewer 完成");

  // 回放：!live 时未闭环工具标 unknown；有活跃 agents/bgList 保持 background
  const replay = mod.itemsToBlocks([
    { role: "tool_use", id: "t_unres", name: "read_file", input: { Path: "a.js" } },
    { role: "tool_use", id: "t_ag", name: "invoke_subagent", input: { Role: "Worker", Prompt: "bg" } },
    { role: "tool_result", id: "t_ag", ok: true, text: "ConversationId: ag-live-1" },
  ], { pageKey: "p0", live: false, agents: [{ id: "ag-live-1", status: "running" }] });
  const rtg = replay.blocks.find((b) => b.type === "tool_group");
  assert.equal(rtg.items[0].status, "unknown");
  assert.equal(rtg.items[1].status, "background");
  assert.equal(rtg.status, "background");

  // SSE：sub_done / bg_done 进 PASSTHROUGH_TYPES 并在 liveRuns 已结束后不再复活 ghost msg_header
  const req = new EventEmitter();
  req.method = "GET";
  req.url = "/api/native/events";
  req.headers = {};
  const res = makeSseRes();
  await routeNative(req, res, new URL("http://localhost/api/native/events"), "/api/native/events");
  publish({ type: "run_start", runId: "r_sse_bg", sessionId: "s_sse_bg" });
  publish({ type: "run_end", runId: "r_sse_bg", sessionId: "s_sse_bg", aborted: false });
  publish({ type: "sub_done", runId: "r_sse_bg", sessionId: "s_sse_bg", id: "ag-x", status: "done" });
  publish({ type: "bg_done", runId: "r_sse_bg", sessionId: "s_sse_bg", id: "bg-x", ok: true });
  await new Promise((r) => setTimeout(r, 80));
  const evs = res.sseEvents();
  res.destroy();
  assert.ok(evs.some((e) => e.type === "sub_done"), "sub_done 必须通过 SSE 透传");
  assert.ok(evs.some((e) => e.type === "bg_done"), "bg_done 必须通过 SSE 透传");
  const headers = evs.filter((e) => e.type === "patch_blocks").flatMap((e) => e.blocks).filter((b) => b.type === "msg_header");
  assert.equal(headers.length, 1, "run_end 后到达的 sub_done/bg_done 不得再生成第二条 ghost header");
});

test("M1：compacted/hook_ctx 独立 note、run_start auto/sys、run_idle/busy、perm_resolved 与 run_end 中断状态", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const { doc } = runLive(mod, [
    { type: "run_start", runId: "r_m1_c", sessionId: "s_m1", text: "/compact" },
    { type: "run_idle", runId: "r_m1_c" },
    { type: "run_busy", runId: "r_m1_c" },
    { type: "hook_ctx", event: "UserPromptSubmit", text: "12345" },
    { type: "compacted", pre: 450543, post: 3599, approx: true },
    { type: "perm_request", id: "p1", tool: "run_command", input: { CommandLine: "rm -rf x" } },
    { type: "perm_resolved", id: "p1", behavior: "allow", always: true },
    { type: "perm_request", id: "p2", tool: "run_command", input: { CommandLine: "echo hi" } },
    { type: "run_end", aborted: true, durationMs: 2100 },
  ]);

  const head = doc.blocks.find((b) => b.type === "msg_header" && b.role !== "user");
  assert.equal(head.label, "命令");
  assert.equal(head.badge, "用时 2.1s");
  assert.equal(doc.blocks.some((b) => b.type === "tool_group"), false, "hook_ctx 不得折叠进 tool_group");
  const notes = doc.blocks.filter((b) => b.type === "note");
  assert.equal(notes.find((n) => n.kind === "hookctx")?.text, "钩子（UserPromptSubmit）往这一轮的上下文里加了 5 字");
  assert.equal(notes.find((n) => n.kind === "compact")?.text, "上下文已压缩：450,543 → ~3,599 tokens");
  assert.equal(notes.find((n) => n.kind === "incomplete")?.text, "已中断");

  const p1 = doc.blocks.find((b) => b.permId === "p1");
  const p2 = doc.blocks.find((b) => b.permId === "p2");
  assert.equal(p1.decision, "allow_always");
  assert.equal(p2.decision, "stopped");
  assert.equal(p2.resolved, true);

  const foot = doc.blocks.find((b) => b.type === "msg_footer");
  assert.equal(foot.meta, "", "已中断轮次应由独立 note 展示，msg_footer.meta 保持为空");

  // retired 中断不产生已中断 note；空正常轮次显示（无输出）；ev.auto="bg" 不产生 user 气泡
  const retired = runLive(mod, [
    { type: "run_start", runId: "r_ret", sessionId: "s_m1", auto: "bg", text: "后台任务已完成" },
    { type: "run_end", aborted: true, retired: true },
  ]);
  assert.equal(retired.doc.blocks.some((b) => b.type === "msg_header" && b.role === "user"), false);
  assert.equal(retired.doc.blocks.some((b) => b.kind === "incomplete"), false);

  const emptyNormal = runLive(mod, [
    { type: "run_start", runId: "r_empty", sessionId: "s_m1" },
    { type: "run_end", aborted: false },
  ]);
  assert.equal(emptyNormal.doc.blocks.find((b) => b.type === "paragraph")?.text, "（无输出）");
});

test("M1：ACP 空中断回合落盘保留、压缩通知与 transcript/itemsToBlocks 回放还原", async () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const tmpCwd = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-m1-"));
  const sid = "sess-m1-replay";
  try {
    persistAcpTurn({
      cwd: tmpCwd,
      sessionId: sid,
      userText: "请执行长任务",
      assistantText: "",
      thinking: "",
      tools: [],
      segments: [],
      durationMs: 3200,
      interrupted: true,
    });
    persistAcpAssistantOnly({
      cwd: tmpCwd,
      sessionId: sid,
      assistantText: "上下文已压缩：180,000 → ~22,000 tokens",
      thinking: "",
      tools: [],
      segments: [],
      durationMs: 400,
      compactNotice: true,
    });
    const file = acpSessionFile(tmpCwd, sid);
    const page = await readSessionPage(file, { limit: 50 });
    const conv = mod.itemsToBlocks(page.items, { pageKey: "p0", mergeProse: true });

    const asstHead = conv.blocks.find((b) => b.type === "msg_header" && b.role === "assistant");
    assert.ok(asstHead, "空输出中断回合重放后仍保留 assistant msg_header");
    assert.equal(asstHead.badge, "用时 3.2s");
    const incNote = conv.blocks.find((b) => b.type === "note" && b.kind === "incomplete");
    assert.equal(incNote?.text, "已中断");
    const cmpNote = conv.blocks.find((b) => b.type === "note" && b.kind === "compact");
    assert.equal(cmpNote?.text, "上下文已压缩：180,000 → ~22,000 tokens");
  } finally {
    fs.rmSync(tmpCwd, { recursive: true, force: true });
  }
});

test("M1 回归：isAsyncAgentResult 空结果、isBgLaunch、!subEnded、compacted estimated=~ 与 lookahead 保留 background", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });

  // 1. isAsyncAgentResult: invoke_subagent / run_workflow 空结果返回 true
  assert.equal(mod.isAsyncAgentResult("invoke_subagent", { Role: "Worker" }, "", true), true);
  assert.equal(mod.isAsyncAgentResult("run_workflow", {}, "   ", true), true);
  assert.equal(mod.isAsyncAgentResult("invoke_subagent", {}, "logAbsoluteUri: /tmp/a.log", true), true);
  assert.equal(mod.isAsyncAgentResult("invoke_subagent", {}, "", false), false);

  // 2a. invoke_subagent 空 tool_result -> background；ev.isBgLaunch: true + text: "" -> background
  const { doc: bgDoc } = runLive(mod, [
    { type: "run_start", runId: "r_reg_1", sessionId: "s_m1" },
    { type: "tool_use", id: "t_empty_sub", name: "invoke_subagent", input: { Role: "Worker", Prompt: "go" } },
    { type: "tool_result", id: "t_empty_sub", ok: true, text: "" },
    { type: "tool_use", id: "t_flag_bg", name: "bash", input: { CommandLine: "sleep 10" } },
    { type: "tool_result", id: "t_flag_bg", ok: true, text: "", isBgLaunch: true },
    { type: "run_end", aborted: false },
  ]);
  const tgReg = bgDoc.blocks.find((b) => b.type === "tool_group");
  assert.equal(tgReg.items[0].status, "background", "invoke_subagent 空 tool_result 必须保持 background");
  assert.equal(tgReg.items[1].status, "background", "ev.isBgLaunch: true + text: '' 必须保持 background");
  assert.equal(tgReg.status, "background");

  // 2b. sub_done 先于 tool_result 到达（!tMeta.subEnded 防回退为 background）
  const { doc: subEndedDoc } = runLive(mod, [
    { type: "run_start", runId: "r_reg_2", sessionId: "s_m1" },
    { type: "tool_use", id: "t_early_done", name: "invoke_subagent", input: { Role: "Worker", Prompt: "go" } },
    { type: "sub_done", id: "t_early_done", toolId: "t_early_done", ok: true, text: "done" },
    { type: "tool_result", id: "t_early_done", ok: true, text: "" },
    { type: "run_end", aborted: false },
  ]);
  const tgEarly = subEndedDoc.blocks.find((b) => b.type === "tool_group");
  assert.equal(tgEarly.items[0].status, "done", "sub_done 已结束时后续 tool_result 不得把状态改回 background");

  // 3. compacting + compacted 原地替换（同一次压缩只保留 1 条 note，且 ev.estimated: true 必须带 "~"）
  const { doc: cmpDoc } = runLive(mod, [
    { type: "run_start", runId: "r_reg_3", sessionId: "s_m1", text: "/compact" },
    { type: "compacting" },
    { type: "compacting" },
    { type: "compacted", pre: 180000, post: 22000, estimated: true },
    { type: "run_end", aborted: false },
  ]);
  const cmpNotes = cmpDoc.blocks.filter((b) => b.type === "note" && b.kind === "compact");
  assert.equal(cmpNotes.length, 1, "compacting -> compacted 必须原地覆写，不得堆出两条压缩提示");
  assert.equal(cmpNotes[0]?.text, "上下文已压缩：180,000 → ~22,000 tokens");

  // 4. applyExtraToolResultsInPlace lookahead 保留 background，且受 agents ledger 约束
  const lookBlocks1 = mod.itemsToBlocks([
    { role: "tool_use", id: "t_lk_sub", name: "invoke_subagent", input: { Role: "W", Prompt: "x" } },
    { role: "tool_use", id: "t_lk_bg", name: "run_command", input: { CommandLine: "npm start" } },
  ], { pageKey: "p_lk", live: false }).blocks;
  applyExtraToolResultsInPlace(lookBlocks1, {
    t_lk_sub: { ok: true, text: "" },
    t_lk_bg: { ok: true, text: "", isBgLaunch: true },
  }, mod);
  const tgLk1 = lookBlocks1.find((b) => b.type === "tool_group");
  assert.equal(tgLk1.items[0].status, "background", "lookahead 对 invoke_subagent 空结果应保留 background");
  assert.equal(tgLk1.items[1].status, "background", "lookahead 对 isBgLaunch 应保留 background");
  assert.equal(tgLk1.status, "background");

  const lookBlocks2 = mod.itemsToBlocks([
    { role: "tool_use", id: "t_lk_done", name: "invoke_subagent", input: { Role: "W", Prompt: "x" } },
  ], { pageKey: "p_lk2", live: false }).blocks;
  applyExtraToolResultsInPlace(lookBlocks2, {
    t_lk_done: { ok: true, text: "ConversationId: ag-finished" },
  }, mod, { agents: [{ id: "ag-finished", status: "done" }] });
  const tgLk2 = lookBlocks2.find((b) => b.type === "tool_group");
  assert.equal(tgLk2.items[0].status, "done", "lookahead 查到 agents 已完成时应转为 done");

  // 5. 回归：同步退出的 shell 命令正文含「后台运行」/ background task 不得误判为 background
  const syncGrepBlocks = mod.itemsToBlocks([
    { role: "tool_use", id: "t_sync_grep", name: "run_command", input: { CommandLine: "grep 后台运行 a.java" } },
    { role: "tool_result", id: "t_sync_grep", ok: true, text: "Command exited with code 0.\n\nCommand output:\nif (\"background\".equals(s)) return \"○ 后台运行\";\nrunning in the background" },
  ], { pageKey: "p_sync_grep", live: true }).blocks;
  const tgSync = syncGrepBlocks.find((b) => b.type === "tool_group");
  assert.equal(tgSync.items[0].status, "done", "已同步退出的 grep 输出含「后台运行」不得误判为 background");
  assert.equal(tgSync.status, "done");
});
