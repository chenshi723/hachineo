import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawn } from "node:child_process";
import { CFG } from "../gw/config.mjs";
import {
  closeAllAcpClients,
  killAcpChild,
  killBgChildTree,
  listDescendantPids,
  readAcpTaskDescriptions,
  readTaskLogTail,
  runAcpTurn,
  scanAcpTaskLogs,
  shouldOpenIdleBurst,
  stopAcpBgTask,
  translateAcpUpdate,
} from "../gw/acp.mjs";

const tmpDir = fs.mkdtempSync(path.join(CFG.workspace, "bg-obs-"));
after(() => {
  closeAllAcpClients();
  fs.rmSync(tmpDir, { recursive: true, force: true });
});

function isAlive(pid) {
  try { process.kill(pid, 0); return true; } catch (e) { return e?.code === "EPERM"; }
}

async function waitDead(pid, ms = 4000) {
  const t0 = Date.now();
  while (Date.now() - t0 < ms) {
    if (!isAlive(pid)) return true;
    await new Promise((r) => setTimeout(r, 40));
  }
  return !isAlive(pid);
}

test("readTaskLogTail：大日志只读尾部并折叠 \\r 进度条覆盖行", () => {
  const f = path.join(tmpDir, "task-1.log");
  const lines = [
    "line-0",
    "Receiving objects:  10% (1/10)\rReceiving objects:  50% (5/10)\rReceiving objects: 100% (10/10), done.",
    "Resolving deltas: 0%\rResolving deltas: 100%, done.",
  ];
  fs.writeFileSync(f, lines.join("\n"));
  const tail = readTaskLogTail(f, 4096);
  assert.match(tail, /Receiving objects: 100% \(10\/10\), done\./);
  assert.doesNotMatch(tail, /10% \(1\/10\)/);
  assert.match(tail, /Resolving deltas: 100%, done\./);
});

test("translateAcpUpdate：非终态 tool_call_update 含后台任务信封时立即登记 bgTasks 并透出 status=background", () => {
  const bg = new Map();
  const evs = [];
  const state = {
    sessionId: "sess-nonterm",
    cwd: tmpDir,
    text: "",
    thinking: "",
    tools: new Map(),
    knownToolIds: new Set(),
    usage: null,
    promptSent: true,
    permMode: "bypassPermissions",
    onBgAdd: (t) => bg.set(t.id, t),
    onBgRemove: (id) => bg.delete(id),
    onBgClearTasks: () => {},
    onCommands: () => {},
  };
  translateAcpUpdate({
    update: {
      sessionUpdate: "tool_call",
      toolCallId: "tc-bg-1",
      title: "git log -S foo",
      rawInput: { CommandLine: "git log -S foo", toolSummary: "Scan history" },
      status: "in_progress",
    },
  }, state, (e) => evs.push(e));
  translateAcpUpdate({
    update: {
      sessionUpdate: "tool_call_update",
      toolCallId: "tc-bg-1",
      status: "in_progress",
      rawOutput: "Tool is running as a background task with task id: sess-nonterm/task-2911\nTask logs are available at: file:///tmp/task-2911.log\nLog output:\nfetching...",
    },
  }, state, (e) => evs.push(e));
  assert.equal(bg.size, 1);
  assert.equal(bg.get("sess-nonterm/task-2911")?.logPath, "/tmp/task-2911.log");
  assert.equal(bg.get("sess-nonterm/task-2911")?.toolId, "tc-bg-1");
  const upd = evs.find((e) => e.type === "tool_update" && e.id === "tc-bg-1");
  assert.ok(upd);
  assert.equal(upd.status, "background");
  assert.equal(upd.bgTaskId, "sess-nonterm/task-2911");
});

test("复现 20:16 案发现场：静默后台化 run_command（不发 completed/content）自动探测 task-2911.log、推尾部输出与 phase=bg、并靠活跃进展续期不误杀", { timeout: 15000 }, async () => {
  const brainDir = path.join(tmpDir, "brain-live");
  const sid = "sess-scene-2911";
  const taskDir = path.join(brainDir, sid, ".system_generated", "tasks");
  fs.mkdirSync(taskDir, { recursive: true });
  const taskLog = path.join(taskDir, "task-2911.log");

  const mockBin = path.join(tmpDir, "mock-agy-scene.mjs");
  fs.writeFileSync(mockBin, `
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const logPath = ${JSON.stringify(taskLog)};
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid)} } });
  if (msg.method === "session/prompt") {
    // 发起一个 run_command（永不发 completed，直到后面才收尾），模拟 agy 1.5.13 静默转后台
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
      sessionUpdate: "tool_call",
      toolCallId: "call_slow_2911",
      title: "git log -S AGENTS.local.md",
      rawInput: { CommandLine: "git log -S AGENTS.local.md", WaitMsBeforeAsync: 10000, toolSummary: "Scan AGENTS history" },
      status: "in_progress",
    } } });
    // 同时发过渡文字（之后全程无 JSON-RPC 帧超过 idleTimeoutMs=280ms，全靠 task-2911.log 持续增长续期）
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
      sessionUpdate: "agent_message_chunk",
      content: { type: "text", text: "等待扫描收尾。" },
    } } });
    let step = 0;
    const iv = setInterval(() => {
      step++;
      fs.appendFileSync(logPath, "Receiving objects: " + (step * 10) + "%\\rReceiving objects: " + (step * 10 + 5) + "%\\n");
      if (step >= 6) {
        clearInterval(iv);
        send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
          sessionUpdate: "tool_call_update",
          toolCallId: "call_slow_2911",
          status: "completed",
          rawOutput: "Command exited with code 0.\\n\\nCommand output:\\ndone",
        } } });
        send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
      }
    }, 90);
  }
});
`, { mode: 0o755 });

  const evs = [];
  const bgSnapshots = [];
  const run = { id: "r-scene", bgList: [], bgTasks: 0 };
  const res = await runAcpTurn({
    bin: process.execPath,
    args: [mockBin],
    cwd: tmpDir,
    env: { ...process.env },
    prompt: "inspect repo",
    run,
    emit: (e) => evs.push(e),
    onBgChange: (list) => bgSnapshots.push(list.map((x) => ({ ...x }))),
    brainDir,
    activeBgPollMs: 60,
    idleTimeoutMs: 280,
    keepAlive: false,
  });

  assert.equal(res.ok, true, `活跃写入 task-2911.log 的长任务不应被 idleTimeoutMs 误杀: ${res.error || ""}`);
  assert.ok(bgSnapshots.some((l) => l.some((x) => x.id === `${sid}/task-2911` && x.bytes > 0)), "进行中应自动把 task-2911 登记进 bgList 并带实时字节数");
  const bgUpd = evs.find((e) => e.type === "tool_update" && e.id === "call_slow_2911" && e.status === "background");
  assert.ok(bgUpd, "应向前端卡片推 status=background 与日志尾部");
  assert.match(String(bgUpd.output || ""), /Receiving objects:/);
  assert.equal(run.bgList.length, 0, "后台命令正常退出后应自动从 bgList 摘除，不留幽灵条");
});

test("shouldOpenIdleBurst 与取消后迟到旧工具帧：不触发 0 字幻影 idleBurst", { timeout: 15000 }, async () => {
  const wakeKinds = new Set(["tool_call", "tool_call_update", "agent_message_chunk", "text_delta", "agent_message"]);
  const fakeEntry = { knownToolIds: new Set(["call-old-1"]), replayMessageIds: new Set(["msg-old"]) };
  assert.equal(shouldOpenIdleBurst("tool_call_update", { toolCallId: "call-old-1", status: "cancelled" }, fakeEntry, wakeKinds), false);
  assert.equal(shouldOpenIdleBurst("agent_message_chunk", { content: { type: "text", text: "" } }, fakeEntry, wakeKinds), false);
  assert.equal(shouldOpenIdleBurst("agent_message_chunk", { messageId: "msg-old", content: { type: "text", text: "hi" } }, fakeEntry, wakeKinds), false);
  assert.equal(shouldOpenIdleBurst("agent_message_chunk", { content: { type: "text", text: "real wake" } }, fakeEntry, wakeKinds), true);
  assert.equal(shouldOpenIdleBurst("tool_call", { toolCallId: "call-new-2" }, fakeEntry, wakeKinds), true);
});

test("在途后台 shell 子进程全部退出但 session/prompt 静默超 inflightStallWarnMs：发出停滞告警 note", { timeout: 15000 }, async () => {
  const brainDir = path.join(tmpDir, "brain-stall");
  const sid = "sess-stall-warn";
  const taskDir = path.join(brainDir, sid, ".system_generated", "tasks");
  fs.mkdirSync(taskDir, { recursive: true });
  const mockBin = path.join(tmpDir, "mock-agy-stall.mjs");
  fs.writeFileSync(mockBin, `
import readline from "node:readline";
import { spawn } from "node:child_process";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid)} } });
  if (msg.method === "session/prompt") {
    const child = spawn(process.execPath, ["-e", "setTimeout(()=>{}, 80)"], { stdio: "ignore" });
    setTimeout(() => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
        sessionUpdate: "tool_call", toolCallId: "tc-st", title: "run_command",
        rawInput: { CommandLine: "echo hi" }, status: "completed",
        rawOutput: "Tool is running as a background task with task id: ${sid}/task-55",
      } } });
    }, 20);
    setTimeout(() => send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } }), 450);
    void child;
  }
});
`, { mode: 0o755 });

  const evs = [];
  const res = await runAcpTurn({
    bin: process.execPath,
    args: [mockBin],
    cwd: tmpDir,
    env: { ...process.env },
    prompt: "stall check",
    run: { id: "r-stall", bgList: [], bgTasks: 0 },
    emit: (e) => evs.push(e),
    brainDir,
    activeBgPollMs: 50,
    inflightStallWarnMs: 120,
    probeBgShell: () => ({ active: false, reason: "gone" }),
    keepAlive: false,
  });
  assert.equal(res.ok, true);
  assert.ok(evs.some((e) => e.type === "note" && e.key === "acp-bg-stalled"), "子进程已退且静默超阈值应发 acp-bg-stalled 提示");
});

test("killBgChildTree 安全边界与 killAcpChild 回收独立进程组（detached）孙进程", { timeout: 15000 }, async () => {
  const grandPidFile = path.join(tmpDir, "grand.pid");
  const parent = spawn(process.execPath, ["-e", `
    const fs = require("node:fs");
    const { spawn } = require("node:child_process");
    // 故意用 detached:true 让孙进程另开独立进程组（模拟 setsid 的后台命令）
    const g = spawn(process.execPath, ["-e", "setInterval(()=>{}, 1000)"], { detached: true, stdio: "ignore" });
    fs.writeFileSync(${JSON.stringify(grandPidFile)}, String(g.pid));
    setInterval(()=>{}, 1000);
  `], { detached: true, stdio: "ignore" });
  const t0 = Date.now();
  while (!fs.existsSync(grandPidFile) && Date.now() - t0 < 3000) await new Promise((r) => setTimeout(r, 30));
  const grandPid = Number(fs.readFileSync(grandPidFile, "utf8").trim());
  assert.ok(grandPid > 0 && isAlive(grandPid), "独立进程组孙进程应已启动");
  assert.ok(listDescendantPids(parent.pid).includes(grandPid), "listDescendantPids 应顺着 /proc 找到独立进程组孙进程");

  // 1. 拒绝杀父进程自身或错误的 startTicks
  assert.equal(killBgChildTree(parent.pid, `${parent.pid}:0`), false);
  assert.equal(killBgChildTree(parent.pid, `${grandPid}:999999999999`), false);
  assert.equal(isAlive(grandPid), true, "错误 startTicks 不得误杀孙进程");

  // 2. killAcpChild 必须连同独立进程组的孙进程一起回收
  killAcpChild(parent, 200);
  assert.equal(await waitDead(parent.pid), true, "父进程应被终止");
  assert.equal(await waitDead(grandPid), true, "另开进程组的孙进程也必须被整树回收，不留孤儿");
});

test("scanAcpTaskLogs 过滤陈旧日志并按任务号排序", () => {
  const bd = path.join(tmpDir, "brain-scan");
  const sid = "sess-scan";
  const dir = path.join(bd, sid, ".system_generated", "tasks");
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(path.join(dir, "task-12.log"), "b");
  fs.writeFileSync(path.join(dir, "task-3.log"), "a");
  fs.writeFileSync(path.join(dir, "other.txt"), "x");
  const found = scanAcpTaskLogs(sid, bd, Date.now() - 5000);
  assert.deepEqual(found.map((x) => x.shortId), ["task-3", "task-12"]);
});

test("并发多条 run_command + 历史残留 task 日志：按 transcript Task Description 精准匹配且绝不串绑前景命令，manage_task 短 ID kill 补发 sub_done(stopped)", { timeout: 15000 }, async () => {
  const brainDir = path.join(tmpDir, "brain-conc");
  const sid = "sess-conc-2912";
  const taskDir = path.join(brainDir, sid, ".system_generated", "tasks");
  const logDir = path.join(brainDir, sid, ".system_generated", "logs");
  fs.mkdirSync(taskDir, { recursive: true });
  fs.mkdirSync(logDir, { recursive: true });
  // 历史轮次已存在的旧日志：即使在本轮期间发生写入，也不得绑给本轮新工具卡
  const oldLog = path.join(taskDir, "task-100.log");
  fs.writeFileSync(oldLog, "old-turn\n");

  const trFile = path.join(logDir, "transcript.jsonl");
  fs.writeFileSync(trFile, JSON.stringify({
    step_index: 2912,
    source: "MODEL",
    type: "GENERIC",
    status: "RUNNING",
    content: `Created At: now\nTool is running as a background task with task id: ${sid}/task-2912\nTask Description: git log --all --graph\nTask logs are available at: file://${path.join(taskDir, "task-2912.log")}\nLog output:\nscanning`,
  }) + "\n");
  const descMap = readAcpTaskDescriptions(sid, brainDir);
  assert.equal(descMap.get("task-2912"), "git log --all --graph");

  const mockBin = path.join(tmpDir, "mock-agy-conc.mjs");
  fs.writeFileSync(mockBin, `
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const oldLog = ${JSON.stringify(oldLog)};
const bgLog = ${JSON.stringify(path.join(taskDir, "task-2912.log"))};
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid)} } });
  if (msg.method === "session/prompt") {
    // 工具 1：前景快命令（WaitMsBeforeAsync=10000，排在前面）
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
      sessionUpdate: "tool_call", toolCallId: "tc-fg-fast", title: "echo fast",
      rawInput: { CommandLine: "echo fast", WaitMsBeforeAsync: 10000 }, status: "in_progress",
    } } });
    // 工具 2：真正转后台的慢命令（排在第二个）
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
      sessionUpdate: "tool_call", toolCallId: "tc-bg-real", title: "git log --all --graph",
      rawInput: { CommandLine: "git log --all --graph", WaitMsBeforeAsync: 10000 }, status: "in_progress",
    } } });
    fs.appendFileSync(oldLog, "more-old\\n");
    fs.writeFileSync(bgLog, "commit 1\\ncommit 2\\n");
    setTimeout(() => {
      // 前景快命令先同步完成，不得误摘 tc-bg-real 的后台任务
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
        sessionUpdate: "tool_call_update", toolCallId: "tc-fg-fast", status: "completed",
        rawOutput: "Command exited with code 0.\\n\\nCommand output:\\nfast",
      } } });
    }, 140);
    setTimeout(() => {
      // 模型随后调用 manage_task(Action=kill, TaskId="task-2912" 短 ID) 终止后台命令
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
        sessionUpdate: "tool_call", toolCallId: "tc-kill-short", title: "Run manage_task",
        rawInput: { Action: "kill", TaskId: "task-2912" }, status: "completed",
        rawOutput: "Killed task-2912",
      } } });
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
        sessionUpdate: "tool_call_update", toolCallId: "tc-bg-real", status: "completed",
        rawOutput: "Tool is running as a background task with task id: ${sid}/task-2912",
      } } });
      setTimeout(() => {
        send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
          sessionUpdate: "tool_call", toolCallId: "tc-kill-2", title: "Run manage_task",
          rawInput: { Action: "kill", TaskId: "task-2912" }, status: "completed",
          rawOutput: "Killed task-2912",
        } } });
        send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
      }, 60);
    }, 280);
  }
});
`, { mode: 0o755 });

  const evs = [];
  const run = { id: "r-conc", bgList: [], bgTasks: 0 };
  const res = await runAcpTurn({
    bin: process.execPath,
    args: [mockBin],
    cwd: tmpDir,
    env: { ...process.env },
    prompt: "concurrent check",
    run,
    emit: (e) => evs.push(e),
    brainDir,
    activeBgPollMs: 50,
    keepAlive: false,
  });
  assert.equal(res.ok, true);
  assert.equal(evs.some((e) => e.type === "tool_update" && e.id === "tc-fg-fast" && e.status === "background"), false, "前景命令绝不能被串绑为 background");
  assert.equal(evs.some((e) => e.type === "tool_update" && e.id === "tc-bg-real" && e.status === "background"), true, "后台命令应被精准绑定到 task-2912.log");
  assert.equal(evs.some((e) => e.type === "sub_done" && e.parent === "tc-bg-real" && e.status === "stopped"), true, "短 ID kill 应精准摘除并向 tc-bg-real 发 sub_done(stopped)");
  assert.equal(run.bgList.length, 0);
  void stopAcpBgTask;
});

test("同轮前步已完工摘除的 task-2288 日志绝不重进 freshLogs 劫持后续长命令（复现 04:46 现场四重防线 1/3）", { timeout: 15000 }, async () => {
  const brainDir = path.join(tmpDir, "brain-hijack-retired");
  const sid = "sess-hijack-2288";
  const taskDir = path.join(brainDir, sid, ".system_generated", "tasks");
  const logDir = path.join(brainDir, sid, ".system_generated", "logs");
  fs.mkdirSync(taskDir, { recursive: true });
  fs.mkdirSync(logDir, { recursive: true });
  const trFile = path.join(logDir, "transcript.jsonl");
  const oldTaskLog = path.join(taskDir, "task-2288.log");
  const newTaskLog = path.join(taskDir, "task-2319.log");

  const mockBin = path.join(tmpDir, "mock-agy-hijack-2288.mjs");
  fs.writeFileSync(mockBin, `
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const trFile = ${JSON.stringify(trFile)};
const oldLog = ${JSON.stringify(oldTaskLog)};
const newLog = ${JSON.stringify(newTaskLog)};
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid)} } });
  if (msg.method === "session/prompt") {
    // 1) 轮次前半段：task-2288 先后台化并绑定到 tc-1，随后正常退出（Command exited -> 清 tool.bgTaskId 并删 bgTasks）
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
      sessionUpdate: "tool_call", toolCallId: "tc-1", title: "node targeted.mjs",
      rawInput: { CommandLine: "node targeted.mjs", WaitMsBeforeAsync: 50, toolSummary: "TARGETED GW TESTS" }, status: "in_progress",
    } } });
    fs.appendFileSync(trFile, JSON.stringify({
      source: "MODEL", type: "GENERIC", status: "RUNNING",
      content: "Tool is running as a background task with task id: ${sid}/task-2288\\nTask Description: node targeted.mjs\\nTask logs are available at: file://" + oldLog,
    }) + "\\n");
    fs.writeFileSync(oldLog, "old targeted log output\\n");

    setTimeout(() => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
        sessionUpdate: "tool_call_update", toolCallId: "tc-1", status: "completed",
        rawOutput: "Command exited with code 0.\\n\\nCommand output:\\npass",
      } } });
      // 2) 同轮随后发起新命令 tc-2（WaitMsBeforeAsync=60），在 task-2319.log 出现前已越过 WaitMsBeforeAsync 阈值
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
        sessionUpdate: "tool_call", toolCallId: "tc-2", title: "node full-suite.mjs",
        rawInput: { CommandLine: "node full-suite.mjs", WaitMsBeforeAsync: 60, toolSummary: "FULL GATEWAY TEST SUITE" }, status: "in_progress",
      } } });
      setTimeout(() => {
        fs.appendFileSync(trFile, JSON.stringify({
          source: "MODEL", type: "GENERIC", status: "RUNNING",
          content: "Tool is running as a background task with task id: ${sid}/task-2319\\nTask Description: node full-suite.mjs\\nTask logs are available at: file://" + newLog,
        }) + "\\n");
        fs.writeFileSync(newLog, "real full suite running\\n");
        setTimeout(() => {
          send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
            sessionUpdate: "tool_call_update", toolCallId: "tc-2", status: "completed",
            rawOutput: "Command exited with code 0.\\n\\nCommand output:\\nall 1901 pass",
          } } });
          send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
        }, 120);
      }, 140);
    }, 90);
  }
});
`, { mode: 0o755 });

  const evs = [];
  const res = await runAcpTurn({
    bin: process.execPath,
    args: [mockBin],
    cwd: tmpDir,
    env: { ...process.env },
    prompt: "hijack regression",
    run: { id: "r-hijack-2288", bgList: [], bgTasks: 0 },
    emit: (e) => evs.push(e),
    brainDir,
    activeBgPollMs: 30,
    keepAlive: false,
  });
  assert.equal(res.ok, true);
  assert.equal(
    evs.some((e) => e.type === "tool_update" && e.id === "tc-2" && (String(e.bgTaskId || "").includes("task-2288") || String(e.output || "").includes("old targeted log"))),
    false,
    "已退出的 task-2288 日志绝不可劫持后续新工具卡 tc-2"
  );
  assert.equal(
    evs.some((e) => e.type === "tool_update" && e.id === "tc-2" && e.bgTaskId === `${sid}/task-2319` && /real full suite/.test(String(e.output || ""))),
    true,
    "tc-2 只能绑定到真正属于自己的 task-2319.log"
  );
});

test("wantDesc 失配绝不落入 pickDue 盲绑，且晚到无 wantDesc 日志受 mtimeMs >= startedAt - 2000 守卫（防线 2/3）", { timeout: 15000 }, async () => {
  // (a) 未被绑定就先收尾的 task-3001（<2s 窗口内），wantDesc 明确不匹配 tc-new，绝不可借 pickDue 盲绑
  const bdA = path.join(tmpDir, "brain-wantdesc-strict");
  const sidA = "sess-strict-3001";
  fs.mkdirSync(path.join(bdA, sidA, ".system_generated", "tasks"), { recursive: true });
  fs.mkdirSync(path.join(bdA, sidA, ".system_generated", "logs"), { recursive: true });
  const trA = path.join(bdA, sidA, ".system_generated", "logs", "transcript.jsonl");
  const log3001 = path.join(bdA, sidA, ".system_generated", "tasks", "task-3001.log");

  const mockA = path.join(tmpDir, "mock-strict-wantdesc.mjs");
  fs.writeFileSync(mockA, `
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sidA)} } });
  if (msg.method === "session/prompt") {
    fs.writeFileSync(${JSON.stringify(trA)}, JSON.stringify({
      source: "MODEL", type: "GENERIC", status: "RUNNING",
      content: "Tool is running as a background task with task id: ${sidA}/task-3001\\nTask Description: echo old-finished\\nTask logs are available at: file://" + ${JSON.stringify(log3001)},
    }) + "\\n");
    fs.writeFileSync(${JSON.stringify(log3001)}, "stale log from earlier unrecorded command\\n");
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sidA)}, update: {
      sessionUpdate: "tool_call", toolCallId: "tc-new", title: "sleep 30 && echo current",
      rawInput: { CommandLine: "sleep 30 && echo current", WaitMsBeforeAsync: 40 }, status: "in_progress",
    } } });
    setTimeout(() => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sidA)}, update: {
        sessionUpdate: "tool_call_update", toolCallId: "tc-new", status: "completed", rawOutput: "Command exited with code 0.",
      } } });
      send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    }, 180);
  }
});
`, { mode: 0o755 });

  const evsA = [];
  const resA = await runAcpTurn({
    bin: process.execPath,
    args: [mockA],
    cwd: tmpDir,
    env: { ...process.env },
    prompt: "strict wantDesc check",
    run: { id: "r-strict-a", bgList: [], bgTasks: 0 },
    emit: (e) => evsA.push(e),
    brainDir: bdA,
    activeBgPollMs: 30,
    keepAlive: false,
  });
  assert.equal(resA.ok, true);
  assert.equal(
    evsA.some((e) => e.type === "tool_update" && e.id === "tc-new" && e.status === "background"),
    false,
    "wantDesc 已知且不匹配时，必须跳过而非落入 pickDue 盲绑"
  );

  // (b) mtimeMs < startedAt - 2000 时间下界守卫（即使无 wantDesc，超过启动前 2s 的死日志也严禁绑定）
  const bdB = path.join(tmpDir, "brain-time-guard");
  const sidB = "sess-time-3002";
  fs.mkdirSync(path.join(bdB, sidB, ".system_generated", "tasks"), { recursive: true });
  const log3002 = path.join(bdB, sidB, ".system_generated", "tasks", "task-3002.log");
  const mockB = path.join(tmpDir, "mock-time-guard.mjs");
  fs.writeFileSync(mockB, `
import fs from "node:fs";
import readline from "node:readline";
const rl = readline.createInterface({ input: process.stdin });
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sidB)} } });
  if (msg.method === "session/prompt") {
    // 在轮次开始后落盘一份遗留死日志，2.3s 后才发起新工具 tc-later
    fs.writeFileSync(${JSON.stringify(log3002)}, "dead mid-turn log without wantDesc\\n");
    setTimeout(() => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sidB)}, update: {
        sessionUpdate: "tool_call", toolCallId: "tc-later", title: "echo fresh command",
        rawInput: { CommandLine: "echo fresh command", WaitMsBeforeAsync: 40 }, status: "in_progress",
      } } });
      setTimeout(() => {
        send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sidB)}, update: {
          sessionUpdate: "tool_call_update", toolCallId: "tc-later", status: "completed", rawOutput: "Command exited with code 0.",
        } } });
        send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
      }, 150);
    }, 2300);
  }
});
`, { mode: 0o755 });

  const evsB = [];
  const resB = await runAcpTurn({
    bin: process.execPath,
    args: [mockB],
    cwd: tmpDir,
    env: { ...process.env },
    prompt: "time guard check",
    run: { id: "r-time-b", bgList: [], bgTasks: 0 },
    emit: (e) => evsB.push(e),
    brainDir: bdB,
    activeBgPollMs: 40,
    keepAlive: false,
  });
  assert.equal(resB.ok, true);
  assert.equal(
    evsB.some((e) => e.type === "tool_update" && e.id === "tc-later" && e.status === "background"),
    false,
    "早于工具卡 startedAt - 2000ms 的旧日志即使无 wantDesc 也绝不可被绑定"
  );
});

test("两阶段匹配先完成 wantDesc 精确绑定，再让无 wantDesc 日志走兜底，防止 task-10 抢走属于 task-11 的工具卡（防线 4）", { timeout: 15000 }, async () => {
  const brainDir = path.join(tmpDir, "brain-two-phase");
  const sid = "sess-two-phase-1011";
  const taskDir = path.join(brainDir, sid, ".system_generated", "tasks");
  const logDir = path.join(brainDir, sid, ".system_generated", "logs");
  fs.mkdirSync(taskDir, { recursive: true });
  fs.mkdirSync(logDir, { recursive: true });
  const trFile = path.join(logDir, "transcript.jsonl");
  const log10 = path.join(taskDir, "task-10.log");
  const log11 = path.join(taskDir, "task-11.log");

  const mockBin = path.join(tmpDir, "mock-two-phase.mjs");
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
    // tc-beta dueAt 更早（WaitMsBeforeAsync=40）；tc-alpha dueAt 稍晚（WaitMsBeforeAsync=90）
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
      sessionUpdate: "tool_call", toolCallId: "tc-beta", title: "node beta.mjs",
      rawInput: { CommandLine: "node beta.mjs", WaitMsBeforeAsync: 40 }, status: "in_progress",
    } } });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
      sessionUpdate: "tool_call", toolCallId: "tc-alpha", title: "node alpha.mjs",
      rawInput: { CommandLine: "node alpha.mjs", WaitMsBeforeAsync: 90 }, status: "in_progress",
    } } });
    // 待两张卡都跨过 WaitMsBeforeAsync 后同时落盘：步号靠前的 task-10 无 wantDesc，步号靠后的 task-11 有精确 wantDesc="node beta.mjs"
    setTimeout(() => {
      fs.writeFileSync(${JSON.stringify(trFile)}, JSON.stringify({
        source: "MODEL", type: "GENERIC", status: "RUNNING",
        content: "Tool is running as a background task with task id: ${sid}/task-11\\nTask Description: node beta.mjs\\nTask logs are available at: file://" + ${JSON.stringify(log11)},
      }) + "\\n");
      fs.writeFileSync(${JSON.stringify(log10)}, "alpha real output\\n");
      fs.writeFileSync(${JSON.stringify(log11)}, "beta real output\\n");
      setTimeout(() => {
        send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
          sessionUpdate: "tool_call_update", toolCallId: "tc-beta", status: "completed", rawOutput: "Command exited with code 0.",
        } } });
        send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: {
          sessionUpdate: "tool_call_update", toolCallId: "tc-alpha", status: "completed", rawOutput: "Command exited with code 0.",
        } } });
        send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
      }, 150);
    }, 110);
  }
});
`, { mode: 0o755 });

  const evs = [];
  const res = await runAcpTurn({
    bin: process.execPath,
    args: [mockBin],
    cwd: tmpDir,
    env: { ...process.env },
    prompt: "two phase check",
    run: { id: "r-two-phase", bgList: [], bgTasks: 0 },
    emit: (e) => evs.push(e),
    brainDir,
    activeBgPollMs: 30,
    keepAlive: false,
  });
  assert.equal(res.ok, true);
  assert.equal(
    evs.some((e) => e.type === "tool_update" && e.id === "tc-beta" && e.bgTaskId === `${sid}/task-11` && /beta real output/.test(String(e.output || ""))),
    true,
    "Pass 1 必须先把 task-11 精准匹配给 tc-beta"
  );
  assert.equal(
    evs.some((e) => e.type === "tool_update" && e.id === "tc-alpha" && e.bgTaskId === `${sid}/task-10` && /alpha real output/.test(String(e.output || ""))),
    true,
    "Pass 2 随后将无 wantDesc 的 task-10 唯一兜底给剩余的 tc-alpha，绝不互抢"
  );
});
