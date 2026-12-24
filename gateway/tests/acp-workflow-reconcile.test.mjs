import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import os from "node:os";
import vm from "node:vm";

import { CFG } from "../gw/config.mjs";
import {
  closeAcpSession,
  closeAllAcpClients,
  discoverSubagentBindings,
  getAcpPoolBg,
  isSubagentTranscriptIdle,
  runAcpTurn,
} from "../gw/acp.mjs";
import { captureSubagentSenders } from "../gw/acp-events.mjs";
import { reconcileFinishedSubagents } from "../gw/acp-subagents.mjs";
import { classifyWorkflowRawOutput, parseTaskFinishEvents } from "../gw/acp-workflows.mjs";

const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-wf-reconcile-"));
const waitFor = async (fn, ms = 4000, step = 25) => {
  const t0 = Date.now();
  while (Date.now() - t0 < ms) {
    if (fn()) return true;
    await new Promise((r) => setTimeout(r, step));
  }
  return Boolean(fn());
};

test.after(() => {
  try { closeAllAcpClients({ immediate: true }); } catch { /* 清理忽略 */ }
  try { fs.rmSync(tmpDir, { recursive: true, force: true }); } catch { /* 清理忽略 */ }
});

test("classifyWorkflowRawOutput 与 parseTaskFinishEvents：仅审信封头、不误伤正文 async/running 与 still-running 提醒", () => {
  const sid = "46c11a26-7513-4de4-87ff-fe5d4c77d546";
  assert.equal(classifyWorkflowRawOutput("").state, "empty");
  assert.equal(
    classifyWorkflowRawOutput(`Created At: 2026-12-14T12:07:30+08:00\nCompleted At: 2026-12-14T12:07:32+08:00\nWorkflow "搜索 async 目录" completed.\nOutput:\nasync background running task-123 conversationId`).state,
    "sync_done",
  );
  const bgCls = classifyWorkflowRawOutput(`Created At: 1\nTool is running as a background task with task id: ${sid}/task-225\nTask logs are available at: file:///tmp/task-225.log`);
  assert.equal(bgCls.state, "bg");
  assert.equal(bgCls.taskId, `${sid}/task-225`);
  assert.equal(bgCls.logPath, "/tmp/task-225.log");

  // still running 提醒与 cron 绝不被解析为完成
  const stillMsg = `[Message] timestamp=2026-12-14T03:10:00Z sender=${sid}/task-225 priority=MESSAGE_PRIORITY_HIGH content=Background command is still running after 60s: build`;
  assert.deepEqual(parseTaskFinishEvents(stillMsg), []);

  const doneMsg = `[Message] timestamp=2026-12-14T03:13:28Z sender=${sid}/task-225 priority=MESSAGE_PRIORITY_HIGH content=Task id "${sid}/task-225" finished with result:\nDuration: 10s\nWorkflow "编译全部宿主" completed.\nOutput:\nOK`;
  const doneEvs = parseTaskFinishEvents(doneMsg);
  assert.equal(doneEvs.length, 1);
  assert.equal(doneEvs[0].shortId, "task-225");
  assert.equal(doneEvs[0].status, "done");

  const cancelMsg = `[Message] timestamp=2026-12-14T03:14:00Z sender=${sid}/task-226 priority=MESSAGE_PRIORITY_LOW content=Task id "${sid}/task-226" was canceled with result:\nTool execution was canceled`;
  const cancelEvs = parseTaskFinishEvents(cancelMsg);
  assert.equal(cancelEvs.length, 1);
  assert.equal(cancelEvs[0].shortId, "task-226");
  assert.equal(cancelEvs[0].status, "stopped");

  // captureSubagentSenders 不得把 sender=<parentSid>/task-225 里的 parentSid 污染进 reportedAgentConvs
  const holder = {};
  captureSubagentSenders(doneMsg, holder, { resetAfter: true, msgId: "m-task-1" });
  assert.equal(Boolean(holder.reportedAgentConvs?.has(sid)), false, "sender=<sid>/task-N 绝不得把 parentSid 塞进 reportedAgentConvs");
  assert.equal(holder.reportedFinishedTasks?.get("task-225")?.status, "done");
});

test("同步 run_workflow（WaitMsBeforeAsync>0 + ACP 空 rawOutput）绝不残留幽灵 bgTasks，也不产生孤儿 spawn", { timeout: 15000 }, async () => {
  const brainDir = path.join(tmpDir, "brain-sync-wf");
  const sid = "46c11a26-7513-4de4-87ff-fe5d4c77d546";
  const logDir = path.join(brainDir, sid, ".system_generated", "logs");
  fs.mkdirSync(logDir, { recursive: true });
  const trPath = path.join(logDir, "transcript.jsonl");
  const cwdDir = path.join(tmpDir, "cwd-sync-wf");
  fs.mkdirSync(cwdDir, { recursive: true });

  const mockBin = path.join(tmpDir, "mock-agy-sync-wf.mjs");
  fs.writeFileSync(mockBin, `
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid)} } });
  if (msg.method === "session/prompt") {
    const descs = ["查找工作区调研文档", "检索今日生成的文档", "搜索 async 与 scratch 目录"];
    descs.forEach((desc, idx) => {
      const id = "call_sync_" + idx;
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
        sessionUpdate: "tool_call", toolCallId: id, title: "run_workflow",
        rawInput: { Description: desc, Script: "print('ok')", WaitMsBeforeAsync: 8000 }, status: "in_progress",
      } } });
      const nowIso = new Date().toISOString();
      fs.appendFileSync(${JSON.stringify(trPath)}, JSON.stringify({
        step_index: idx + 10, source: "MODEL", type: "GENERIC", status: "DONE", created_at: nowIso,
        content: "Created At: " + nowIso + "\\nCompleted At: " + nowIso + "\\nWorkflow \\"" + desc + "\\" completed.\\nOutput:\\nasync running ok " + idx,
      }) + "\\n");
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
        sessionUpdate: "tool_call_update", toolCallId: id, status: "completed", rawOutput: "",
      } } });
    });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
      sessionUpdate: "agent_message_chunk", content: { type: "text", text: "全部排查完毕。" },
    } } });
    send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`, { mode: 0o755 });

  const evs = [];
  try {
    const res = await runAcpTurn({
      bin: process.execPath,
      args: [mockBin],
      cwd: cwdDir,
      env: { ...process.env },
      prompt: "查文档",
      run: { id: "r-sync-wf", bgList: [], bgTasks: 0 },
      emit: (e) => evs.push(e),
      brainDir,
      activeBgPollMs: 40,
      keepAlive: true,
    });
    assert.equal(res.ok, true, res.error || "");
    assert.deepEqual(getAcpPoolBg(sid), [], "同步完成的 3 个 run_workflow 绝不可残留进 bgTasks");
    const toolResults = evs.filter((e) => e.type === "tool_result");
    assert.equal(toolResults.length, 3);
    assert.equal(toolResults.some((e) => e.isBgLaunch), false, "同步 run_workflow 不得带 isBgLaunch: true");
    assert.ok(toolResults[0].text.includes("Workflow \"查找工作区调研文档\" completed."), "应从 transcript 补齐真实输出预览");
    assert.equal(evs.some((e) => e.type === "ag" && e.k === "spawn"), false, "同步 run_workflow 不应刷出多余的 ag:spawn");
    assert.equal(fs.existsSync(path.join(cwdDir, ".cccodroid", "agents", sid.slice(0, 8))), false, "同步 run_workflow 不应在联络簿建孤儿目录");
  } finally {
    closeAcpSession(sid, { immediate: true });
  }
});

test("真后台 run_workflow（含 attachBgTail 覆盖与空 rawOutput）不提前误结，收到 finished 通知后立即收口", { timeout: 15000 }, async () => {
  const brainDir = path.join(tmpDir, "brain-async-wf");
  const sid = "c404be79-ba11-4d5d-9cd1-dc6f70deb23f";
  const logDir = path.join(brainDir, sid, ".system_generated", "logs");
  const taskDir = path.join(brainDir, sid, ".system_generated", "tasks");
  fs.mkdirSync(logDir, { recursive: true });
  fs.mkdirSync(taskDir, { recursive: true });
  const trPath = path.join(logDir, "transcript.jsonl");
  const taskLog = path.join(taskDir, "task-252.log");
  const cwdDir = path.join(tmpDir, "cwd-async-wf");
  fs.mkdirSync(cwdDir, { recursive: true });

  const mockBin = path.join(tmpDir, "mock-agy-async-wf.mjs");
  fs.writeFileSync(mockBin, `
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid)} } });
  if (msg.method === "session/prompt") {
    const desc = "重新打包 HachiNeo APK";
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
      sessionUpdate: "tool_call", toolCallId: "wf_bg_252", title: "run_workflow",
      rawInput: { Description: desc, Script: "build()", WaitMsBeforeAsync: 80 }, status: "in_progress",
    } } });
    setTimeout(() => {
      const nowIso = new Date().toISOString();
      fs.writeFileSync(${JSON.stringify(taskLog)}, "- 开始构建 dist/hachineo-36.apk\\nOutput:\\nbuilding...\\n");
      fs.appendFileSync(${JSON.stringify(trPath)}, JSON.stringify({
        step_index: 252, source: "MODEL", type: "GENERIC", status: "DONE", created_at: nowIso,
        content: "Created At: " + nowIso + "\\nTool is running as a background task with task id: ${sid}/task-252\\nTask Description: " + desc + "\\nTask logs are available at: file://" + ${JSON.stringify(taskLog)},
      }) + "\\n");
    }, 50);
    setTimeout(() => {
      // 模拟真实 agy acp：tool_call_update(completed) 带空 rawOutput，此时 pollActiveBg 已绑定 task-252.log 并读了 _bgTail
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
        sessionUpdate: "tool_call_update", toolCallId: "wf_bg_252", status: "completed", rawOutput: "",
      } } });
      send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
      // 入池 120ms 后发「still running」提醒（不得误结），260ms 后发真正 finished 通知（必须立即收口）
      setTimeout(() => {
        send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
          sessionUpdate: "user_message", messageId: "um-still",
          content: { type: "text", text: "[Message] timestamp=" + new Date().toISOString() + " sender=${sid}/task-252 priority=MESSAGE_PRIORITY_HIGH content=Background command is still running after 60s: " + desc },
        } } });
      }, 120);
      setTimeout(() => {
        send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
          sessionUpdate: "user_message", messageId: "um-done",
          content: { type: "text", text: "[Message] timestamp=" + new Date().toISOString() + " sender=${sid}/task-252 priority=MESSAGE_PRIORITY_HIGH content=Task id \\"${sid}/task-252\\" finished with result:\\nDuration: 41s\\nWorkflow \\"" + desc + "\\" completed.\\nOutput:\\nAPK OK" },
        } } });
      }, 260);
    }, 180);
  }
});
`, { mode: 0o755 });

  const evs = [];
  try {
    const res = await runAcpTurn({
      bin: process.execPath,
      args: [mockBin],
      cwd: cwdDir,
      env: { ...process.env },
      prompt: "打包",
      run: { id: "r-async-wf", bgList: [], bgTasks: 0 },
      emit: (e) => evs.push(e),
      brainDir,
      activeBgPollMs: 40,
      keepAlive: true,
    });
    assert.equal(res.ok, true, res.error || "");
    const bgRightAfterTurn = getAcpPoolBg(sid);
    assert.equal(bgRightAfterTurn.length, 1, `真后台 workflow 在 attachBgTail 之后也必须保持在 bgTasks，实得: ${JSON.stringify(bgRightAfterTurn)}`);
    assert.equal(bgRightAfterTurn[0].id, "wf_bg_252");
    assert.equal(bgRightAfterTurn[0].taskId, `${sid}/task-252`);
    assert.equal(bgRightAfterTurn[0].observable, true);
    assert.equal(evs.find((e) => e.type === "tool_result" && e.id === "wf_bg_252")?.isBgLaunch, true);

    // 等 170ms：已收到 still running 提醒但未收到 finished，仍应留在 bgTasks
    await new Promise((r) => setTimeout(r, 170));
    assert.equal(getAcpPoolBg(sid).length, 1, "still running 提醒绝不得误结在跑 workflow");

    // 收到 finished user_message 后应立即从 bgTasks 摘除
    const cleared = await waitFor(() => getAcpPoolBg(sid).length === 0, 2000);
    assert.equal(cleared, true, "收到 Task id finished with result 后后台 workflow 必须立即收口");
  } finally {
    closeAcpSession(sid, { immediate: true });
  }
});

test("reconcileFinishedSubagents 经 transcript 兜底结算后台 workflow 与 shell，且 isSubagentTranscriptIdle 不被同步 run_workflow 阻塞", () => {
  const brainDir = path.join(tmpDir, "brain-reconcile-unit");
  const sid = "e4df8e3a-4b08-4ee4-b9c7-a5a632f3d4a1";
  const logDir = path.join(brainDir, sid, ".system_generated", "logs");
  fs.mkdirSync(logDir, { recursive: true });
  const trPath = path.join(logDir, "transcript.jsonl");
  const now = Date.now();
  const iso = new Date(now).toISOString();
  fs.writeFileSync(trPath, [
    JSON.stringify({ step_index: 1, source: "MODEL", type: "GENERIC", status: "DONE", created_at: iso, content: `Created At: ${iso}\nTool is running as a background task with task id: ${sid}/task-767\nTask Description: 渲染宣传海报\nTask logs are available at: file:///tmp/task-767.log` }),
    JSON.stringify({ step_index: 2, source: "SYSTEM", type: "SYSTEM_MESSAGE", status: "DONE", created_at: iso, content: `[Message] timestamp=${iso} sender=${sid}/task-767 priority=MESSAGE_PRIORITY_HIGH content=Task id "${sid}/task-767" finished with result:\nDuration: 5s\nWorkflow "渲染宣传海报" completed.\nOutput:\nOK` }),
    JSON.stringify({ step_index: 3, source: "SYSTEM", type: "SYSTEM_MESSAGE", status: "DONE", created_at: iso, content: `[Message] timestamp=${iso} sender=${sid}/task-800 priority=MESSAGE_PRIORITY_HIGH content=Task id "${sid}/task-800" finished with result:\nCommand exited with code 0.` }),
  ].join("\n") + "\n");

  const agents = new Map([["wf_767", { id: "wf_767", kind: "workflow", name: "渲染宣传海报", prompt: "渲染宣传海报", by: "main", status: "running", convId: null, logPath: null, startedAt: now - 1000 }]]);
  const bgTasks = new Map([
    ["wf_767", { id: "wf_767", type: "workflow", desc: "渲染宣传海报", toolId: "wf_767", startedAt: now - 1000 }],
    [`${sid}/task-800`, { id: `${sid}/task-800`, type: "shell", desc: "echo ok", toolId: "sh_800", startedAt: now - 1000 }],
  ]);
  const cursor = { offset: 0, discovered: new Map() };
  const reportedTasks = new Map();
  assert.equal(discoverSubagentBindings({ sessionId: sid, brainDir, agents, bgTasks, cursor, reportedTasks }), true);
  assert.equal(agents.get("wf_767").taskId, `${sid}/task-767`);
  const agEvs = [];
  const settled = reconcileFinishedSubagents({
    agents, bgTasks, poolScope: `test:${sid}`, sessionId: sid, cwd: tmpDir, agentDirs: new Map(),
    reportedConvs: new Set(), reportedTasks, cursor, emitAg: (e) => agEvs.push(e), brainDir, now,
  });
  assert.equal(settled, true);
  assert.equal(agents.get("wf_767").status, "done");
  assert.equal(bgTasks.size, 0, "workflow 与 shell 均应经 transcript 终态通知自动摘除");
  assert.ok(agEvs.some((e) => e.type === "ag" && e.k === "done" && e.id === "wf_767" && e.status === "done"));
  assert.ok(agEvs.some((e) => e.type === "sub_done" && e.parent === "sh_800"));

  // 读代码/单测（GENERIC read_file 正文里出现假 [Message] 或 Tool is running）绝不得误收口正在跑的 workflow
  const safeBrain = path.join(tmpDir, "brain-readcode-guard");
  const sidGuard = "11111111-2222-4333-8444-555555555555";
  const gLogDir = path.join(safeBrain, sidGuard, ".system_generated", "logs");
  fs.mkdirSync(gLogDir, { recursive: true });
  fs.writeFileSync(path.join(gLogDir, "transcript.jsonl"), [
    JSON.stringify({
      step_index: 1, source: "MODEL", type: "GENERIC", status: "DONE", created_at: iso,
      content: `Created At: ${iso}\nCompleted At: ${iso}\nShowing lines 1-50 of test.mjs\n[Message] timestamp=${iso} sender=${sidGuard}/task-901 priority=MESSAGE_PRIORITY_HIGH content=Task id "${sidGuard}/task-901" finished with result:\nWorkflow "长跑任务" completed.`,
    }),
  ].join("\n") + "\n");
  const gAgents = new Map([["wf_901", { id: "wf_901", kind: "workflow", taskId: `${sidGuard}/task-901`, name: "长跑任务", prompt: "长跑任务", by: "main", status: "running", convId: null, logPath: null, startedAt: now - 1000 }]]);
  const gBg = new Map([["wf_901", { id: "wf_901", taskId: `${sidGuard}/task-901`, type: "workflow", desc: "长跑任务", toolId: "wf_901", startedAt: now - 1000 }]]);
  const gCur = { offset: 0, discovered: new Map() };
  const gRep = new Map();
  discoverSubagentBindings({ sessionId: sidGuard, brainDir: safeBrain, agents: gAgents, bgTasks: gBg, cursor: gCur, reportedTasks: gRep });
  assert.equal(reconcileFinishedSubagents({ agents: gAgents, bgTasks: gBg, poolScope: `test:${sidGuard}`, sessionId: sidGuard, cwd: tmpDir, agentDirs: new Map(), reportedConvs: new Set(), reportedTasks: gRep, cursor: gCur, brainDir: safeBrain, now }), false, "读代码/单测正文中的伪终态文本绝不得误结在跑 workflow");
  assert.equal(gBg.size, 1);

  // 子代理本轮调用同步 run_workflow(WaitMsBeforeAsync=8000) 不阻塞 isSubagentTranscriptIdle
  const subTr = path.join(tmpDir, "sub-sync-wf.jsonl");
  fs.writeFileSync(subTr, [
    JSON.stringify({ source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${sid} content=check` }),
    JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "run_workflow", args: { Description: "快查", WaitMsBeforeAsync: "8000" } }] }),
    JSON.stringify({ source: "MODEL", type: "GENERIC", status: "DONE", content: `Created At: ${iso}\nCompleted At: ${iso}\nWorkflow "快查" completed.\nOutput:\nOK` }),
    JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(now - 5000).toISOString(), content: "已完成核查" }),
  ].join("\n") + "\n");
  assert.equal(isSubagentTranscriptIdle(subTr, sid, null, { now }), true, "子代理同步 run_workflow 完成不应阻断判闲");

  // 子代理本轮调用真正后台化 run_workflow（带 BG_ENV_RE）必须仍阻断判闲
  const subBgTr = path.join(tmpDir, "sub-bg-wf.jsonl");
  fs.writeFileSync(subBgTr, [
    JSON.stringify({ source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${sid} content=check` }),
    JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "run_workflow", args: { Description: "长跑", WaitMsBeforeAsync: "8000" } }] }),
    JSON.stringify({ source: "MODEL", type: "GENERIC", status: "DONE", content: `Created At: ${iso}\nTool is running as a background task with task id: sub/task-9` }),
    JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(now - 5000).toISOString(), content: "已转后台" }),
  ].join("\n") + "\n");
  assert.equal(isSubagentTranscriptIdle(subBgTr, sid, null, { now }), false, "子代理真后台 run_workflow 仍必须阻断判闲");
});

test("ui-blocks.js：WaitMsBeforeAsync>0 的空结果/同步完成 run_workflow 判 done，活跃 bgList 仍判 background", () => {
  const src = fs.readFileSync(path.join(path.dirname(new URL(import.meta.url).pathname), "../gw/ui-blocks.js"), "utf8");
  const mod = { exports: {} };
  vm.runInNewContext(src, { module: mod, exports: mod.exports, console, Date, Math, JSON, RegExp, Object, Array, String, Number, Boolean, parseInt, parseFloat, isNaN, isFinite });
  const ui = mod.exports;

  assert.equal(ui.isAsyncAgentResult("run_workflow", {}, "   ", true), true, "缺省 WaitMsBeforeAsync=0 空结果仍保持 true");
  assert.equal(ui.isAsyncAgentResult("run_workflow", { WaitMsBeforeAsync: 0 }, "", true), true);
  assert.equal(ui.isAsyncAgentResult("run_workflow", { WaitMsBeforeAsync: 8000 }, "", true), false, "WaitMsBeforeAsync>0 空结果不再误判后台");
  assert.equal(ui.isAsyncAgentResult("run_workflow", { WaitMsBeforeAsync: 8000 }, 'Workflow "搜索 async" completed.\nOutput:\nasync background', true), false);
  assert.equal(ui.isAsyncAgentResult("run_workflow", { WaitMsBeforeAsync: 10000 }, "Tool is running as a background task.\nTaskId: s/task-1", true), true);

  // itemsToBlocks 回放：WaitMsBeforeAsync>0 空结果若不在 bgList 中应为 done；若仍在 bgList 中应为 background
  const items = [
    { role: "tool_use", id: "wf_sync_1", name: "run_workflow", input: { Description: "查文档", WaitMsBeforeAsync: 8000 } },
    { role: "tool_result", id: "wf_sync_1", ok: true, text: "" },
    { role: "tool_use", id: "wf_bg_2", name: "run_workflow", input: { Description: "长构建", WaitMsBeforeAsync: 10000 } },
    { role: "tool_result", id: "wf_bg_2", ok: true, text: "" },
  ];
  const conv = ui.itemsToBlocks(items, { live: true, bgList: [{ id: "wf_bg_2", toolId: "wf_bg_2", type: "workflow" }] });
  const tg = conv.blocks.find((b) => b.type === "tool_group");
  assert.equal(tg.items[0].status, "done");
  assert.equal(tg.items[1].status, "background");
});
