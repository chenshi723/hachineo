// 全链路后台任务 / 子代理 / 静默判定 深度审计回归测试（P0-1~P0-12 & P1 行为级验证）
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";

import { CFG } from "../gw/config.mjs";
import {
  closeAcpSession,
  closeAllAcpClients,
  discoverSubagentBindings,
  getAcpPoolBg,
  getLiveAcpAgentIds,
  getLiveAcpAgentRecords,
  isSubagentTranscriptIdle,
  readAcpTaskDescriptions,
  runAcpTurn,
  stopAcpBgTask,
  translateAcpUpdate,
} from "../gw/acp.mjs";
import { readAgentIndex } from "../gw/agents.mjs";
import { BOOT, bindBusQueuePort, onPublish, publish, routeBus } from "../gw/bus.mjs";
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [], snapshot: () => ({ runs: [], queue: [] }) });

const waitFor = async (fn, ms = 6000, step = 40) => {
  const end = Date.now() + ms;
  while (Date.now() < end) {
    if (fn()) return true;
    await new Promise((r) => setTimeout(r, step));
  }
  return !!fn();
};

test.after(() => { closeAllAcpClients(); });

// ── 1. P0-1 & P0-2：discoverSubagentBindings 增量单行不丢 + 半行不裂 + 冷启防劫持旧子代理 ──
test("P0-1 & P0-2：discoverSubagentBindings 增量追加单行 100% 绑定且不劫持历史已完工子代理", () => {
  const brainDir = fs.mkdtempSync(path.join(CFG.home, "audit-disc-"));
  const parentSid = "a1000001-1111-2222-3333-444444444444";
  const oldConv = "b1000000-1111-2222-3333-444444444440";
  const c1 = "b1000001-1111-2222-3333-444444444441";
  const c2 = "b1000002-1111-2222-3333-444444444442";
  const pLog = path.join(brainDir, parentSid, ".system_generated", "logs", "transcript.jsonl");
  fs.mkdirSync(path.dirname(pLog), { recursive: true });
  const mkChild = (cid, prompt, createdIso, done = false) => {
    const lp = path.join(brainDir, cid, ".system_generated", "logs", "transcript.jsonl");
    fs.mkdirSync(path.dirname(lp), { recursive: true });
    const lines = [
      JSON.stringify({ source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: createdIso, content: `[Message] timestamp=${createdIso} sender=${parentSid} content=${prompt}\n</SYSTEM_MESSAGE>` }),
    ];
    if (done) {
      lines.push(JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", created_at: createdIso, content: "old finished" }));
    }
    fs.writeFileSync(lp, lines.join("\n") + "\n");
    return lp;
  };
  const now = Date.now();
  const oldIso = new Date(now - 300_000).toISOString();
  const curIso = new Date(now).toISOString();
  const oldLp = mkChild(oldConv, "legacy work", oldIso, true);
  // 初始父日志只有旧轮次已完工子代理 + 一条普通消息
  fs.writeFileSync(pLog, [
    JSON.stringify({ source: "MODEL", type: "GENERIC", created_at: oldIso, content: `Created the following subagent:\n{"conversationId":"${oldConv}","logAbsoluteUri":"file://${oldLp}"}` }),
    JSON.stringify({ source: "USER_EXPLICIT", type: "USER_INPUT", created_at: curIso, content: "start wave" }),
  ].join("\n") + "\n");

  const cursor = { offset: 0, discovered: new Map() };
  const agents = new Map();
  const byConv = new Map();
  const bgTasks = new Map();

  // 先挂入新子代理 sub-1（它的 transcript 还没写进父日志）：绝不能被劫持绑到 5 分钟前的 oldConv！
  agents.set("sub-1", { id: "sub-1", convId: null, logPath: null, name: "Auditor 1", prompt: "audit part 1", status: "running", startedAt: now });
  bgTasks.set("sub-1", { id: "sub-1", type: "agent", desc: "Auditor 1", startedAt: now, observable: false, lastActiveAt: 0 });
  discoverSubagentBindings({ sessionId: parentSid, brainDir, agents, byConv, bgTasks, cursor });
  assert.equal(agents.get("sub-1").convId, null, "P0-2：绝不能把新派子代理劫持绑到 5 分钟前的历史旧子代理");
  assert.ok(cursor.offset > 0, "此时 cur.offset 已经 > 0，进入后续增量读模式");

  // 增量追加单条换行结尾记录（此前 rawLines.slice(1) 会 100% 吞掉！）
  const lp1 = mkChild(c1, "audit part 1", curIso, false);
  fs.appendFileSync(pLog, JSON.stringify({
    source: "MODEL", type: "GENERIC", created_at: curIso,
    content: `Created the following subagent:\n{"conversationId":"${c1}","logAbsoluteUri":"file://${lp1}"}`,
  }) + "\n");
  const bound1 = discoverSubagentBindings({ sessionId: parentSid, brainDir, agents, byConv, bgTasks, cursor });
  assert.equal(bound1, true, "P0-1：cur.offset > 0 后增量追加的单行新子代理必须被 100% 发现");
  assert.equal(agents.get("sub-1").convId, c1);
  assert.equal(bgTasks.get("sub-1").logPath, lp1);

  // 模拟半写入行（不含结尾 \n）→ 下拍补全换行后必须完整绑定，不撕裂丢失
  const lp2 = mkChild(c2, "audit part 2", curIso, false);
  agents.set("sub-2", { id: "sub-2", convId: null, logPath: null, name: "Auditor 2", prompt: "audit part 2", status: "running", startedAt: now });
  bgTasks.set("sub-2", { id: "sub-2", type: "agent", desc: "Auditor 2", startedAt: now, observable: false, lastActiveAt: 0 });
  const line2 = JSON.stringify({
    source: "MODEL", type: "GENERIC", created_at: curIso,
    content: `Created the following subagent:\n{"conversationId":"${c2}","logAbsoluteUri":"file://${lp2}"}`,
  });
  const half = Math.floor(line2.length / 2);
  fs.appendFileSync(pLog, line2.slice(0, half));
  discoverSubagentBindings({ sessionId: parentSid, brainDir, agents, byConv, bgTasks, cursor });
  assert.equal(agents.get("sub-2").convId, null, "半写入行尚未换行时不推进 offset");
  fs.appendFileSync(pLog, line2.slice(half) + "\n");
  const bound2 = discoverSubagentBindings({ sessionId: parentSid, brainDir, agents, byConv, bgTasks, cursor });
  assert.equal(bound2, true, "补齐半写入行后下一拍必须成功绑定");
  assert.equal(agents.get("sub-2").convId, c2);
});

// ── 2. P0-3：长轮次在途期间（session/prompt 未结束），子代理交卷后 2s 内立即收口 ──
test("P0-3：pollActiveBg 在长轮次未结束时实时对账已完工子代理（同步清底栏 + 发 ag:done + 写 report.md）", async () => {
  const tmp = fs.mkdtempSync(path.join(CFG.home, "audit-inflight-"));
  const brainDir = path.join(tmp, "brain");
  const sid = "a2000001-1111-2222-3333-444444444444";
  const subConv = "b2000001-1111-2222-3333-444444444441";
  const pLog = path.join(brainDir, sid, ".system_generated", "logs", "transcript.jsonl");
  const cLog = path.join(brainDir, subConv, ".system_generated", "logs", "transcript.jsonl");
  fs.mkdirSync(path.dirname(pLog), { recursive: true });
  fs.mkdirSync(path.dirname(cLog), { recursive: true });
  const nowIso = new Date().toISOString();
  fs.writeFileSync(cLog, JSON.stringify({
    source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: nowIso,
    content: `[Message] timestamp=${nowIso} sender=${sid} content=scout repo`,
  }) + "\n");
  // 父日志在 session/prompt 前只有旧用户消息（P0-2 冷启基线会定位到此 EOF）；子代理创建记录在 invoke_subagent 时追加写入
  fs.writeFileSync(pLog, JSON.stringify({
    source: "USER_EXPLICIT", type: "USER_INPUT", created_at: nowIso, content: "old turn",
  }) + "\n");

  const mockBin = path.join(tmp, "mock-long-turn.mjs");
  fs.writeFileSync(mockBin, `
import readline from "node:readline";
import fs from "node:fs";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid)} } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/prompt") {
    const s = msg.params.sessionId;
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: {
      sessionUpdate: "tool_call", toolCallId: "call_scout_1", title: "Run invoke_subagent",
      rawInput: { Role: "Wave1 Codebase Scout", TypeName: "research", Prompt: "scout repo" }, status: "in_progress",
    } } });
    fs.appendFileSync(${JSON.stringify(pLog)}, JSON.stringify({
      source: "MODEL", type: "GENERIC", created_at: new Date().toISOString(),
      content: "Created the following subagent:\\n" + JSON.stringify({ conversationId: ${JSON.stringify(subConv)}, logAbsoluteUri: "file://" + ${JSON.stringify(cLog)} }),
    }) + "\\n");
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: {
      sessionUpdate: "tool_call_update", toolCallId: "call_scout_1", status: "completed", rawOutput: "",
    } } });
    // 250ms 后子代理交卷，但父 session/prompt 故意保持打开 1400ms（模拟 15 分钟长轮次）
    setTimeout(() => {
      const doneIso = new Date().toISOString();
      fs.appendFileSync(${JSON.stringify(cLog)},
        JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", created_at: doneIso,
          tool_calls: [{ name: "send_message", args: { Recipient: JSON.stringify(${JSON.stringify(sid)}), Message: JSON.stringify("# 摸底报告\\n全仓清单已完成") } }] }) + "\\n" +
        JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", created_at: doneIso, content: "已完成波次 1 只读摸底" }) + "\\n");
    }, 250);
    setTimeout(() => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "全部完成" } } } });
      send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    }, 1600);
  }
});
`, { mode: 0o755 });

  const evs = [];
  let promptDone = false;
  let settledMidTurn = false;
  let bgZeroMidTurn = false;
  const run = { id: "r-inflight-1", bgList: [], bgTasks: 0 };
  const p = runAcpTurn({
    bin: process.execPath, args: [mockBin], cwd: tmp, env: { ...process.env },
    prompt: "开始长轮次", run, brainDir, activeBgPollMs: 120, keepAlive: false,
    emit: (ev) => {
      evs.push(ev);
      if (ev.type === "ag" && ev.k === "done" && ev.id === "call_scout_1" && !promptDone) settledMidTurn = true;
    },
    onBgChange: (list) => {
      if (settledMidTurn && !promptDone && list.length === 0) bgZeroMidTurn = true;
    },
  });
  const okMid = await waitFor(() => settledMidTurn && bgZeroMidTurn, 1300, 30);
  assert.equal(okMid, true, "子代理交卷后必须在 session/prompt 返回之前就完成 ag:done 与 bgList 清零");
  const res = await p;
  promptDone = true;
  assert.equal(res.ok, true);
  const doneEv = evs.find((e) => e.type === "ag" && e.k === "done" && e.id === "call_scout_1");
  assert.ok(doneEv, "应发出 ag:done");
  assert.match(doneEv.why, /已完成波次 1 只读摸底/, "应从子代理尾帧提取真实摘要而非死写「已完成」");
  assert.ok(doneEv.file && fs.existsSync(doneEv.file), "应写入真实 report.md 并通过 ag:done.file 带出");
  const book = readAgentIndex(tmp, sid);
  assert.ok(book.some((r) => r.k === "done" && r.id === "call_scout_1" && r.status === "done" && r.file), "联络簿应记录 done 与 report.md");
});

// ── 3. P0-4 & P0-5：isSubagentTranscriptIdle 四重真机修复 + send_message resume 防旧尾帧误结 ──
test("P0-4 & P0-5：读代码不误触发 hasAsyncPending、48KB 大帧、CHECKPOINT 尾帧、reportedConvs 守门与 resume 空窗", () => {
  const dir = fs.mkdtempSync(path.join(CFG.home, "audit-idle-"));
  const parentSid = "a3000001-1111-2222-3333-444444444444";
  const subConv = "b3000001-1111-2222-3333-444444444441";
  const now = Date.now();

  // (a) 子代理 read_file / PLANNER_RESPONSE 里引用了 "Tool is running as a background task" 绝不触发 hasAsyncPending 假阳性
  const fCode = path.join(dir, "code-read.jsonl");
  fs.writeFileSync(fCode, [
    JSON.stringify({ source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=audit` }),
    JSON.stringify({ source: "MODEL", type: "GENERIC", status: "DONE", content: `Created At: 1\nCompleted At: 2\nShowing lines 1-20 of acp.mjs\nTool is running as a background task with task id: x/task-1` }),
    JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "send_message", args: { Recipient: JSON.stringify(parentSid), Message: JSON.stringify("found Tool is running as a background task") } }] }),
    JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(now - 5000).toISOString(), content: "审计完毕" }),
  ].join("\n") + "\n");
  assert.equal(isSubagentTranscriptIdle(fCode, parentSid, null, { now }), true, "读代码/报告包含后台任务字样不得误阻塞结算");

  // (b) 真实后台命令信封（Created At + Tool is running...）即便同时有 reportedConvs 也不得误结
  const fRealBg = path.join(dir, "real-bg.jsonl");
  fs.writeFileSync(fRealBg, [
    JSON.stringify({ source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=build` }),
    JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "send_message", args: { Recipient: parentSid, Message: "progress" } }] }),
    JSON.stringify({ source: "MODEL", type: "GENERIC", status: "RUNNING", content: "Created At: 2026-11-29T02:00:00+08:00\nTool is running as a background task with task id: sub/task-9" }),
    JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(now - 10000).toISOString(), content: "等待构建" }),
  ].join("\n") + "\n");
  assert.equal(isSubagentTranscriptIdle(fRealBg, parentSid, new Set([subConv]), { convId: subConv, now }), false, "hasAsyncPending 必须拦截 reportedConvs 抢跑误结");

  // (c) 末帧 48KB 超大 PLANNER_RESPONSE（>32KB）+ 尾部 SYSTEM/CHECKPOINT 自动压缩帧 → 仍必须正确判闲
  const fBigCk = path.join(dir, "big-checkpoint.jsonl");
  fs.writeFileSync(fBigCk, [
    JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(now - 5000).toISOString(), content: "汇总报告：" + "A".repeat(48000) }),
    JSON.stringify({ source: "SYSTEM", type: "CHECKPOINT", status: "DONE", created_at: new Date(now - 4000).toISOString(), content: "compacted" }),
  ].join("\n") + "\n");
  assert.equal(isSubagentTranscriptIdle(fBigCk, parentSid, null, { now, quietMs: 3000 }), true, "48KB 末帧与尾部 CHECKPOINT 压缩帧不得阻断结算");

  // (d) P0-5：send_message resume 空窗保护（未写入新一轮前绝不认旧尾帧；写入新轮后正常判闲）
  const st1 = fs.statSync(fCode);
  assert.equal(
    isSubagentTranscriptIdle(fCode, parentSid, null, { now: now + 1000, resumedAt: now, resumedSize: st1.size, resumedMtimeMs: st1.mtimeMs }),
    false,
    "P0-5：刚 resume 后文件未增长、尾帧仍属上一轮时绝不得瞬间误结",
  );
  fs.appendFileSync(fCode, [
    JSON.stringify({ source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: new Date(now + 2000).toISOString(), content: `[Message] sender=${parentSid} content=round 2` }),
    JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(now + 3000).toISOString(), content: "第二轮完成" }),
  ].join("\n") + "\n");
  assert.equal(
    isSubagentTranscriptIdle(fCode, parentSid, null, { now: now + 7000, quietMs: 3000, resumedAt: now, resumedSize: st1.size, resumedMtimeMs: st1.mtimeMs }),
    true,
    "P0-5：第二轮写入新尾帧并静默后应正常判闲",
  );
});

// ── 4. P0-8, P0-9, P1-3, P1-4, P1-5：workflow / cancel / TimerCondition / schedule \b / 多行描述 ──
test("P0-8, P0-9, P1-3, P1-4, P1-5：workflow 不劫持父 UUID、取消不加回、多行 Task Description 与 schedule 词边界", () => {
  const dir = fs.mkdtempSync(path.join(CFG.home, "audit-tools-"));
  const parentSid = "a4000001-1111-2222-3333-444444444444";
  const subConv = "b4000001-1111-2222-3333-444444444441";
  const bg = new Map();
  const evs = [];
  const state = {
    text: "", thinking: "", tools: new Map(), knownToolIds: new Set(),
    usage: null, promptSent: true, permMode: "default", cwd: dir, sessionId: parentSid,
    onBgAdd: (t) => bg.set(t.id, t),
    onBgRemove: (id) => { bg.delete(id); },
  };
  const emit = (e) => evs.push(e);

  // (a) P0-8：run_workflow 返回 parentSid/task-7 不得把 parentSid 抓成 convId，且不被 manage_subagents(list=empty) 误杀
  translateAcpUpdate({ sessionUpdate: "tool_call", toolCallId: "wf-1", title: "Run run_workflow", rawInput: { Description: "fan out", Script: "print(1)" }, status: "in_progress" }, state, emit);
  translateAcpUpdate({ sessionUpdate: "tool_call_update", toolCallId: "wf-1", status: "completed", rawOutput: `Tool is running as a background task.\nTaskId: ${parentSid}/task-7\nTask logs are available at: /tmp/task-7.log` }, state, emit);
  assert.equal(state.acpAgents.get("wf-1").convId, null, "P0-8：run_workflow 严禁把 parentSid 抓成 convId");
  assert.equal(state.acpAgents.get("wf-1").taskId, `${parentSid}/task-7`, "P0-8：run_workflow 必须提取 taskId");
  translateAcpUpdate({ sessionUpdate: "tool_call", toolCallId: "ms-list", title: "manage_subagents", rawInput: { Action: "list" }, status: "completed", rawOutput: "No active direct subagents." }, state, emit);
  assert.equal(state.acpAgents.get("wf-1").status, "running", "P0-8：manage_subagents(list) 为空时绝不能误杀 run_workflow");

  // (b) P0-9：取消的 run_command / IsDaemon 不得 fall-through 重挂回 bg；取消的 invoke_subagent 标 stopped 而非 done
  translateAcpUpdate({ sessionUpdate: "tool_call", toolCallId: "cmd-cancel", title: "run_command", rawInput: { CommandLine: "npm run dev", IsDaemon: true }, status: "in_progress" }, state, emit);
  translateAcpUpdate({ sessionUpdate: "tool_call_update", toolCallId: "cmd-cancel", status: "cancelled", rawOutput: "Tool is running as a background task with task id: task-99" }, state, emit);
  assert.equal(bg.has("task-99"), false, "P0-9：已取消的 run_command/IsDaemon 绝不可重挂回 bgTasks");
  assert.equal(bg.has("cmd-cancel"), false);

  translateAcpUpdate({ sessionUpdate: "tool_call", toolCallId: "sub-cancel", title: "Run invoke_subagent", rawInput: { Role: "Aborted Scout", TypeName: "research", Prompt: "p" }, status: "in_progress" }, state, emit);
  translateAcpUpdate({ sessionUpdate: "tool_call_update", toolCallId: "sub-cancel", status: "cancelled", rawOutput: "（已中断）" }, state, emit);
  assert.equal(state.acpAgents.get("sub-cancel").status, "stopped", "P0-9：取消的子代理必须标 stopped 而非 done");
  assert.ok(evs.some((e) => e.type === "ag" && e.k === "done" && e.id === "sub-cancel" && e.status === "stopped"));

  // (c) P1-4：schedule 文案含 "valid timer" 时不得抓到 "timer" 作 tid；MaxIterations cron 标 finiteCron
  translateAcpUpdate({ sessionUpdate: "tool_call", toolCallId: "sc-word", title: "schedule", rawInput: { CronExpression: "*/5 * * * *", MaxIterations: 3, Prompt: "check" }, status: "completed", rawOutput: "Scheduled valid timer for you." }, state, emit);
  assert.equal(bg.has("timer"), false, "P1-4：schedule id 正则加词边界后绝不得把 valid 里的 id 抓成 timer");
  assert.equal(bg.get("sc-word")?.finiteCron, true, "P1-4：带 MaxIterations 的 cron 应标 finiteCron 避免永久钉死 GC");

  // (d) P1-5：readAcpTaskDescriptions 完整提取多行 CommandLine 的 Task Description
  const pLog = path.join(dir, parentSid, ".system_generated", "logs", "transcript.jsonl");
  fs.mkdirSync(path.dirname(pLog), { recursive: true });
  const multiCmd = "node -e '\nconsole.log(1)\nconsole.log(2)\n'";
  fs.writeFileSync(pLog, JSON.stringify({
    source: "MODEL", type: "GENERIC",
    content: `Created At: 1\nTool is running as a background task with task id: ${parentSid}/task-42\nTask Description: ${multiCmd}\nTask logs are available at: /tmp/task-42.log`,
  }) + "\n");
  const descMap = readAcpTaskDescriptions(parentSid, dir);
  assert.equal(descMap.get("task-42"), multiCmd, "P1-5：多行 Task Description 必须完整提取不被首行截断");
  void subConv;
});

// ── 5. P0-6, P0-10, P0-11, P1-1, P1-2：flushIdle 防误杀 + live ACP agents API + closeAcpSession 对称收口 ──
test("P0-6, P0-10, P0-11, P1-1：flushIdle 不误杀真日志在跑子代理，idleBurst 推 state，getLiveAcpAgentIds 与 closeAcpSession 闭环", async () => {
  const tmp = fs.mkdtempSync(path.join(CFG.home, "audit-pool-"));
  const brainDir = path.join(tmp, "brain");
  const sid = "a5000001-1111-2222-3333-444444444444";
  const subConv = "b5000001-1111-2222-3333-444444444441";
  const cLog = path.join(brainDir, subConv, ".system_generated", "logs", "transcript.jsonl");
  fs.mkdirSync(path.dirname(cLog), { recursive: true });
  // 子代理日志仍在进行中（IN_PROGRESS）
  fs.writeFileSync(cLog, JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "IN_PROGRESS", content: "working..." }) + "\n");

  const mockBin = path.join(tmp, "mock-flush-guard.mjs");
  fs.writeFileSync(mockBin, `
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid)} } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/prompt") {
    const s = msg.params.sessionId;
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: {
      sessionUpdate: "tool_call", toolCallId: "sub-live-1", title: "Run invoke_subagent",
      rawInput: { Role: "Deep Worker", TypeName: "research", Prompt: "deep" }, status: "in_progress",
    } } });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: {
      sessionUpdate: "tool_call_update", toolCallId: "sub-live-1", status: "completed",
      rawOutput: JSON.stringify({ conversationId: ${JSON.stringify(subConv)}, logAbsoluteUri: "file://" + ${JSON.stringify(cLog)} }),
    } } });
    send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    // 100ms 后发一条无关空闲唤醒文本（此时 sub-live-1 真实 transcript 仍在跑，绝不可被 nonDaemon===1 误杀！）
    setTimeout(() => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: {
        sessionUpdate: "agent_message_chunk", content: { type: "text", text: "收到进度汇报，继续等待 Deep Worker" },
      } } });
    }, 100);
  }
});
`, { mode: 0o755 });

  let bgChangeCount = 0;
  const busEvs = [];
  const off = onPublish((e) => busEvs.push(e));
  try {
    const res = await runAcpTurn({
      bin: process.execPath, args: [mockBin], cwd: tmp, env: { ...process.env },
      prompt: "start worker", run: { id: "r-p06", bgList: [], bgTasks: 0 }, brainDir, keepAlive: true,
      emit: () => {},
      onBgChange: () => { bgChangeCount++; },
    });
    assert.equal(res.ok, true);
    assert.equal(getLiveAcpAgentIds(sid).has("sub-live-1"), true, "P0-10：getLiveAcpAgentIds 必须返回池中存活 ACP 子代理");
    assert.equal(getLiveAcpAgentRecords(sid)[0]?.k, "spawn", "P0-10：getLiveAcpAgentRecords 必须返回标准 k:'spawn' 记录");

    const beforeBurstChanges = bgChangeCount;
    // 等 idleBurst 触发并 1500ms flushIdle 结束
    assert.ok(await waitFor(() => busEvs.some((e) => e.type === "run_end" && e.sessionId === sid), 3000), "idleBurst 应正常结束");
    assert.ok(bgChangeCount >= beforeBurstChanges + 2, "P0-11：idleBurst 启动与 flushIdle 收尾均必须回调 onBgChange/publishState");
    assert.equal(getAcpPoolBg(sid).length, 1, "P0-6：有真实未完工 transcript 的子代理绝不可被 flushIdle nonDaemon===1 误杀");
    assert.equal(getLiveAcpAgentIds(sid).has("sub-live-1"), true);

    // P1-1：closeAcpSession 销毁池进程时必须对称收口 ag:done(stopped)、写 index.jsonl 并刷新 onBgChange([])
    busEvs.length = 0;
    const beforeClose = bgChangeCount;
    closeAcpSession(sid);
    assert.ok(busEvs.some((e) => e.type === "ag" && e.k === "done" && e.id === "sub-live-1" && e.status === "stopped"), "P1-1：closeAcpSession 必须发出 ag:done(stopped)");
    assert.ok(bgChangeCount > beforeClose, "P1-1：closeAcpSession 必须回调 onBgChange 刷空前端 acpBg");
    assert.ok(readAgentIndex(tmp, sid).some((r) => r.k === "done" && r.id === "sub-live-1" && r.status === "stopped"), "P1-1：closeAcpSession 必须写回 index.jsonl");
    assert.equal(getLiveAcpAgentIds(sid).size, 0);
  } finally {
    off();
    closeAcpSession(sid);
  }
});

// ── 6. P0-12：SSE resume 补播过滤历史 state 快照，避免把最新 hello 快照倒流回旧状态 ──
test("P0-12：/api/events?since= 续传补播跳过环形缓冲里的旧 state 事件", async () => {
  let stateBody = "";
  const stateRes = {
    writeHead() {},
    end(b) { stateBody = String(b || ""); },
  };
  await routeBus({ method: "GET", headers: {} }, stateRes, new URL("http://127.0.0.1/api/state"), "/api/state");
  const startSeq = JSON.parse(stateBody).busSeq;
  publish({ type: "state", run: { id: "stale-idle-run" }, runs: [{ id: "stale-idle-run" }], acpBg: { s1: [{ id: "expired-timer" }] } });
  publish({ type: "text_delta", runId: "r-x", text: "fresh chunk" });
  const chunks = [];
  let onClose = null;
  const res = {
    destroyed: false,
    headersSent: false,
    socket: { setNoDelay() {} },
    writeHead() { this.headersSent = true; },
    write(chunk) { chunks.push(String(chunk)); return true; },
    on() {},
    destroy() { this.destroyed = true; },
  };
  const req = { method: "GET", headers: {}, on(ev, fn) { if (ev === "close") onClose = fn; } };
  const u = new URL(`http://127.0.0.1/api/events?since=${BOOT}.${startSeq}`);
  await routeBus(req, res, u, "/api/events");
  await new Promise((r) => setTimeout(r, 30));
  res.destroyed = true;
  if (onClose) onClose();
  const full = chunks.join("");
  const dataLines = full.split("\n").filter((l) => l.startsWith("data: ")).map((l) => JSON.parse(l.slice(6)));
  assert.equal(dataLines[0]?.type, "hello");
  assert.equal(dataLines[0]?.resume, true);
  assert.equal(dataLines.some((e) => e.type === "state"), false, "P0-12：resume 补播流中绝不可再重放旧 state 事件覆盖最新 hello");
  assert.equal(dataLines.some((e) => e.type === "text_delta" && e.text === "fresh chunk"), true, "非 state 增量事件照常补发");
});
