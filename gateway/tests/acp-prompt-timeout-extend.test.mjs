// 验证 ACP session/prompt 超时续期与多层级子代理编排器（teamwork）防提前判闲/误杀回归
process.env.CCAPP_ACP_PROMPT_TIMEOUT_MS = "500";
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { CFG } from "../gw/config.mjs";

const { runAcpTurn, closeAllAcpClients } = await import("../gw/acp.mjs");
const { collectPendingChildConvs, scanSubagentChildConvs, statDescendantTranscriptActivity } = await import("../gw/acp-bgtasks.mjs");
const { isSubagentTranscriptIdle, statBgTaskLogs } = await import("../gw/acp-subagents.mjs");
const { translateAcpUpdate } = await import("../gw/acp-events.mjs");

function makeChildWorkMock(dir) {
  const script = path.join(dir, "mock-agy-child-work");
  fs.writeFileSync(script, `#!${process.execPath}
const readline = require("node:readline");
const { spawn } = require("node:child_process");
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const t = line.trim();
  if (!t) return;
  let msg; try { msg = JSON.parse(t); } catch { return; }
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true }, authMethods: [] } });
  if (msg.method === "authenticate") return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: "agy-sess-child-work", models: { currentModelId: "gemini-4-neon" } } });
  if (msg.method === "session/set_config_option" || msg.method === "session/set_mode") return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  if (msg.method === "session/prompt") {
    // 模拟 bgTasks 为空但在途有未决 run_command 工具且非 daemon 子进程仍在跑（超默认 500ms 超时窗口），结束后才回包
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "agy-sess-child-work", update: { sessionUpdate: "tool_call", toolCallId: "tc-long-1", title: "run_command", rawInput: { CommandLine: "node test" } } } });
    const kid = spawn(process.execPath, ["-e", "setTimeout(() => {}, 1100)"], { stdio: "ignore" });
    kid.on("exit", () => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "agy-sess-child-work", update: { sessionUpdate: "tool_call_update", toolCallId: "tc-long-1", status: "completed", rawOutput: "ok" } } });
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "agy-sess-child-work", update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "child-done" } } } });
      send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    });
  }
});
`, { mode: 0o755 });
  return script;
}

function makeDaemonHangMock(dir) {
  const script = path.join(dir, "mock-agy-daemon-hang");
  fs.writeFileSync(script, `#!${process.execPath}
const readline = require("node:readline");
const { spawn } = require("node:child_process");
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
// 启动时即存在的常驻子进程（模拟 stdio MCP 守护子进程，应被基线快照记入 daemonChildKeys）
const mcp = spawn(process.execPath, ["-e", "setInterval(() => {}, 60000)"], { stdio: "ignore" });
const cleanup = () => { try { mcp.kill("SIGKILL"); } catch {} process.exit(0); };
process.on("SIGTERM", cleanup);
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", cleanup);
rl.on("line", (line) => {
  const t = line.trim();
  if (!t) return;
  let msg; try { msg = JSON.parse(t); } catch { return; }
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true }, authMethods: [] } });
  if (msg.method === "authenticate") return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: "agy-sess-daemon-hang", models: { currentModelId: "gemini-4-neon" } } });
  if (msg.method === "session/set_config_option" || msg.method === "session/set_mode") return send({ jsonrpc: "2.0", id: msg.id, result: { ok: true } });
  if (msg.method === "session/prompt") {
    // 即使挂着未决工具卡，但仅存在启动前常驻 MCP 守护子进程（无新建工作子进程）的真正假死也必须超时
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: "agy-sess-daemon-hang", update: { sessionUpdate: "tool_call", toolCallId: "tc-hang-1", title: "run_command", rawInput: { CommandLine: "hang" } } } });
    return;
  }
});
`, { mode: 0o755 });
  return script;
}

test("shouldExtend: bgTasks 为空但在途未决工具有活跃非 daemon 子进程时自动续期不误杀", { timeout: 15000 }, async () => {
  const tmp = fs.mkdtempSync(path.join(CFG.home, "acp-ext-child-"));
  const mockBin = makeChildWorkMock(tmp);
  try {
    const r = await runAcpTurn({
      bin: process.execPath,
      args: [mockBin],
      cwd: CFG.workspace,
      env: process.env,
      prompt: "run long child",
      run: { id: "r-ext-child", bgList: [], bgTasks: 0 },
      emit: () => {},
      keepAlive: false,
    });
    assert.equal(r.ok, true, `预期自动续期成功，实际 error=${r.error}`);
    assert.equal(r.resultText, "child-done");
  } finally {
    closeAllAcpClients();
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("shouldExtend: 仅存在启动前常驻 MCP 子进程的假死仍按默认超时失败，不被绕过", { timeout: 15000 }, async () => {
  const tmp = fs.mkdtempSync(path.join(CFG.home, "acp-ext-hang-"));
  const mockBin = makeDaemonHangMock(tmp);
  try {
    const t0 = Date.now();
    const r = await runAcpTurn({
      bin: process.execPath,
      args: [mockBin],
      cwd: CFG.workspace,
      env: process.env,
      prompt: "hang with daemon",
      run: { id: "r-ext-hang", bgList: [], bgTasks: 0 },
      emit: () => {},
      keepAlive: false,
    });
    const dt = Date.now() - t0;
    assert.equal(r.ok, false);
    assert.match(String(r.error || ""), /timeout/i);
    assert.ok(dt < 6000, `假死应在超时内退出，实际 ${dt}ms`);
  } finally {
    closeAllAcpClients();
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("isSubagentTranscriptIdle: 发消息给 peer/子代理或仍有在跑孙代理时不得提前判闲，全部完工后正常结算", () => {
  const brain = fs.mkdtempSync(path.join(CFG.home, "acp-sub-hier-"));
  const parentSid = "11111111-1111-4111-8111-111111111111";
  const teamConv = "22222222-2222-4222-8222-222222222222";
  const workerA = "33333333-3333-4333-8333-333333333333";
  const workerB = "44444444-4444-4444-8444-444444444444";
  const writeTr = (conv, lines) => {
    const p = path.join(brain, conv, ".system_generated", "logs", "transcript.jsonl");
    fs.mkdirSync(path.dirname(p), { recursive: true });
    fs.writeFileSync(p, lines.map((x) => JSON.stringify(x)).join("\n") + "\n");
    return p;
  };
  try {
    const now = Date.now();

    // 1. 子代理给 peer/子代理发 send_message 并附非空回复文本，即使静默 >3s 也不得误结
    const peerMsgTr = writeTr("55555555-5555-4555-8555-555555555555", [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} prompt=go` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "send_message", args: { Recipient: workerA, Message: "please build M2" } }] },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "已派活给子代理，等待结果。", timestamp: new Date(now - 10000).toISOString(), tool_calls: [] },
    ]);
    assert.equal(isSubagentTranscriptIdle(peerMsgTr, parentSid, null, { now, quietMs: 3000 }), false);

    // 2. 多层级编排器：Turn 1 派 workerA & workerB；Turn 2 workerA 回报后编排器发进度给父会话，但 workerB 仍在跑
    writeTr(workerA, [
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "A done", timestamp: new Date(now - 10000).toISOString(), tool_calls: [] },
    ]);
    writeTr(workerB, [
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "run_command", args: { CommandLine: "node scripts/test.mjs" } }] },
    ]);
    const teamSteps = [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} prompt=start` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "invoke_subagent", args: { Role: "Worker A" } }, { name: "invoke_subagent", args: { Role: "Worker B" } }] },
      { source: "TOOL", type: "TOOL_RESPONSE", content: `Created the following subagent:\n{"conversationId":"${workerA}","logAbsoluteUri":"file:///x"}\n{"conversationId":"${workerB}","logAbsoluteUri":"file:///y"}` },
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${workerA} content=M1 done` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "send_message", args: { Recipient: parentSid, Message: "M1 已完成，继续等 M2" } }] },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "已向父会话汇报进度，继续等待 workerB。", timestamp: new Date(now - 10000).toISOString(), tool_calls: [] },
    ];
    assert.deepEqual(collectPendingChildConvs(teamSteps, teamSteps.length - 1, teamConv, parentSid).sort(), [workerA, workerB].sort());
    const teamTr = writeTr(teamConv, teamSteps);
    assert.equal(
      isSubagentTranscriptIdle(teamTr, parentSid, new Set([teamConv]), { convId: teamConv, now, quietMs: 3000 }),
      false,
      "workerB 仍在执行时，编排器不得被提前判闲移除 bgTasks",
    );

    // 3. workerB 完工后，编排器应立即正常结算（绝不死锁）
    writeTr(workerB, [
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "B done", timestamp: new Date(now - 10000).toISOString(), tool_calls: [] },
    ]);
    assert.equal(
      isSubagentTranscriptIdle(teamTr, parentSid, new Set([teamConv]), { convId: teamConv, now, quietMs: 3000 }),
      true,
      "所有孙代理完工后应正常结算",
    );

    // 4. manage_subagents(kill) 清理已中止的孙代理，不阻塞结算
    const killSteps = [
      ...teamSteps.slice(0, 3),
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "manage_subagents", args: { Action: "kill", ConversationIds: [workerA, workerB] } }] },
    ];
    assert.deepEqual(collectPendingChildConvs(killSteps, killSteps.length - 1, teamConv, parentSid), []);
  } finally {
    fs.rmSync(brain, { recursive: true, force: true });
  }
});

test("三层编排器（>64KB 转录本 + 中间进度消息 + 跨轮后台 task）绝不提前判闲，且孙代理写入能刷新活跃度", () => {
  const brain = fs.mkdtempSync(path.join(CFG.home, "acp-sub-deep-"));
  const parentSid = "10101010-1111-4111-8111-111111111111";
  const teamConv = "20202020-2222-4222-8222-222222222222";
  const orchConv = "30303030-3333-4333-8333-333333333333";
  const leafConv = "40404040-4444-4444-8444-444444444444";
  const writeTr = (conv, lines) => {
    const p = path.join(brain, conv, ".system_generated", "logs", "transcript.jsonl");
    fs.mkdirSync(path.dirname(p), { recursive: true });
    fs.writeFileSync(p, lines.map((x) => JSON.stringify(x)).join("\n") + "\n");
    return p;
  };
  try {
    const now = Date.now();
    const pad = "P".repeat(72 * 1024); // 超过 readTranscriptTail 的 64KB 尾窗

    // Leaf worker 仍在活跃执行命令
    const leafTr = writeTr(leafConv, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${orchConv} content=do M4-b` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "run_command", args: { CommandLine: "node scripts/test.mjs" } }] },
    ]);
    // Orchestrator >72KB，早先派了 leafConv，随后向 teamwork 发了一条中间进度消息
    const orchTr = writeTr(orchConv, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${teamConv} content=orchestrate` },
      { source: "TOOL", type: "TOOL_RESPONSE", content: `Created the following subagent:\n{"conversationId":"${leafConv}","logAbsoluteUri":"file:///leaf"}` },
      { source: "MODEL", type: "GENERIC", content: pad },
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${teamConv} content=status?` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "send_message", args: { Recipient: teamConv, Message: "M4-b 进行中" } }] },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "已汇报中间进度", timestamp: new Date(now - 10000).toISOString(), tool_calls: [] },
    ]);
    // Teamwork >72KB，早先派了 orchConv，随后收到 orchConv 的进度消息且早先曾向 parent 汇报过一次
    const teamTr = writeTr(teamConv, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=start teamwork` },
      { source: "TOOL", type: "TOOL_RESPONSE", content: `Created the following subagent:\n{"conversationId":"${orchConv}","logAbsoluteUri":"file:///orch"}` },
      { source: "MODEL", type: "GENERIC", content: pad },
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${orchConv} content=M4-b 进行中` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "收到阶段进度，继续等。", timestamp: new Date(now - 10000).toISOString(), tool_calls: [] },
    ]);

    assert.deepEqual(scanSubagentChildConvs(teamTr, teamConv, parentSid).childConvs, [orchConv]);
    assert.deepEqual(scanSubagentChildConvs(orchTr, orchConv, teamConv).childConvs, [leafConv]);
    assert.equal(
      isSubagentTranscriptIdle(teamTr, parentSid, new Set([teamConv]), { convId: teamConv, now, quietMs: 3000 }),
      false,
      "超过 64KB 且收到下级进度消息时，只要孙代理仍在干活就绝不得提前判闲",
    );

    // 孙代理写入新日志应通过 statBgTaskLogs 刷新顶层 teamwork 条目的 bytes 与 progressed，防止超时器误杀
    const bgTasks = new Map([["ag_team", { id: "ag_team", type: "agent", desc: "teamwork", logPath: teamTr, observable: false, lastActiveAt: 0 }]]);
    const acpAgents = new Map([["ag_team", { id: "ag_team", convId: teamConv, status: "running", logPath: teamTr }]]);
    const r1 = statBgTaskLogs({ bgTasks, acpAgents, activeSessionId: parentSid, brainDir: brain, now });
    assert.equal(r1.changed, true);
    const bytesBefore = bgTasks.get("ag_team").bytes;
    fs.appendFileSync(leafTr, JSON.stringify({ source: "MODEL", type: "GENERIC", content: "editing 56 files..." }) + "\n");
    const desc = statDescendantTranscriptActivity(teamTr, teamConv, parentSid);
    assert.ok(desc.extraBytes > 0);
    const r2 = statBgTaskLogs({ bgTasks, acpAgents, activeSessionId: parentSid, brainDir: brain, now: now + 2000 });
    assert.equal(r2.progressed, true, "孙代理继续写盘应刷新顶层 progressed");
    assert.ok(bgTasks.get("ag_team").bytes > bytesBefore);

    // 孙代理与编排器均真正完工后应立即正常结算
    writeTr(leafConv, [
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "all done", timestamp: new Date(now - 10000).toISOString(), tool_calls: [] },
    ]);
    assert.equal(
      isSubagentTranscriptIdle(teamTr, parentSid, new Set([teamConv]), { convId: teamConv, now, quietMs: 3000 }),
      true,
      "整棵后代树全部完工后应正常结算",
    );

    // 跨轮后台 task：Turn 1 启了 task-7，Turn 2 收到父查询并回进度，在 task-7 未收 finished 前不得判闲
    const wfSubConv = "50505050-5555-4555-8555-555555555555";
    const wfTr = writeTr(wfSubConv, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=run workflow` },
      { source: "MODEL", type: "GENERIC", content: `Created At: 1\nTool is running as a background task with task id: ${wfSubConv}/task-7\nTask Description: full suite` },
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=status?` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "send_message", args: { Recipient: parentSid, Message: "还在跑 task-7" } }] },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "已回报进度", timestamp: new Date(now - 10000).toISOString(), tool_calls: [] },
    ]);
    assert.equal(isSubagentTranscriptIdle(wfTr, parentSid, new Set([wfSubConv]), { convId: wfSubConv, now, quietMs: 3000 }), false);
    fs.appendFileSync(wfTr, [
      JSON.stringify({ source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${wfSubConv}/task-7 content=Task id "${wfSubConv}/task-7" finished with result:\nOK` }),
      JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "task-7 已完成", timestamp: new Date(now - 10000).toISOString(), tool_calls: [] }),
    ].join("\n") + "\n");
    assert.equal(isSubagentTranscriptIdle(wfTr, parentSid, new Set([wfSubConv]), { convId: wfSubConv, now, quietMs: 3000 }), true);
  } finally {
    fs.rmSync(brain, { recursive: true, force: true });
  }
});

test("acp-events send_message 给冷重启后不在 acpAgents 中的既有子代理 UUID 发消息时应重建并挂回 bgTasks", () => {
  const subConv = "66666666-6666-4666-8666-666666666666";
  const subLog = path.join(CFG.home, ".gemini", "antigravity-cli", "brain", subConv, ".system_generated", "logs", "transcript.jsonl");
  fs.mkdirSync(path.dirname(subLog), { recursive: true });
  fs.writeFileSync(subLog, JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "old" }) + "\n");
  try {
    const bg = new Map();
    const evs = [];
    const state = {
      text: "", thinking: "", tools: new Map(), knownToolIds: new Set(),
      usage: null, promptSent: true, permMode: "default", cwd: CFG.workspace, sessionId: "sess-cold-resume",
      onBgAdd: (t) => bg.set(t.id, t),
      onBgRemove: (id) => bg.delete(id),
    };
    const emit = (e) => evs.push(e);
    translateAcpUpdate(
      { sessionUpdate: "tool_call", toolCallId: "tc-send-1", title: "send_message", rawInput: { Recipient: subConv, Message: "继续干活" } },
      state, emit,
    );
    translateAcpUpdate(
      { sessionUpdate: "tool_call_update", toolCallId: "tc-send-1", status: "completed", rawOutput: "Message sent" },
      state, emit,
    );
    assert.equal(bg.has(subConv), true, "应重建并挂入 bgTasks");
    assert.equal(bg.get(subConv).logPath, subLog);
    assert.equal(state.acpAgents.get(subConv)?.status, "running");
    assert.ok(state.acpAgents.get(subConv)?.resumedAt > 0);
    assert.ok(evs.some((e) => e.type === "ag" && e.k === "resume" && e.id === subConv));
  } finally {
    fs.rmSync(path.join(CFG.home, ".gemini", "antigravity-cli", "brain", subConv), { recursive: true, force: true });
  }
});
