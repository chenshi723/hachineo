// 回归：新版 agy CLI 子代理 transcript 多行头部（step_index=0 SYSTEM_SDK + step_index=1 [Message]）绑定与观测
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG } from "../gw/config.mjs";
import { readChildTranscriptHeader } from "../gw/acp-store.mjs";
import { discoverSubagentBindings, statBgTaskLogs } from "../gw/acp-subagents.mjs";
import { readAcpAgentSteps } from "../gw/acp-agent-steps.mjs";

const tmpRoot = fs.mkdtempSync(path.join(CFG.workspace, "acp-sub-hdr-"));
after(() => {
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

function writeJsonl(file, items) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, items.map((x) => (typeof x === "string" ? x : JSON.stringify(x))).join("\n") + "\n", "utf8");
}

test("readChildTranscriptHeader：跳过首行 SYSTEM_SDK 提醒并在次行提取 sender/prompt，兼容单行/非 JSON/超 64KB 头部并阻止主会话误匹配", () => {
  const parentSid = crypto.randomUUID();
  const childSid = crypto.randomUUID();
  const nowIso = new Date().toISOString();

  // 1. 新版 agy CLI：第 1 行 step_index=0 SYSTEM_SDK（无 sender=），第 2 行 step_index=1 [Message]
  const multiLog = path.join(tmpRoot, "multi.jsonl");
  writeJsonl(multiLog, [
    { step_index: 0, source: "SYSTEM_SDK", type: "SYSTEM_MESSAGE", created_at: nowIso, content: "Periodic system reminder: check sender=deadbeef docs carefully" },
    { step_index: 1, source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: nowIso, content: `The following is a <SYSTEM_MESSAGE>\n<SYSTEM_MESSAGE>\n[Message] timestamp=${nowIso} sender=${parentSid} priority=HIGH content=Fix the timeout bug thoroughly\n</SYSTEM_MESSAGE>` },
    { step_index: 2, source: "MODEL", type: "PLANNER_RESPONSE", status: "RUNNING", content: "Working..." },
  ]);
  const hMulti = readChildTranscriptHeader(multiLog);
  assert.ok(hMulti);
  assert.equal(hMulti.sender, parentSid.toLowerCase());
  assert.equal(hMulti.prompt, "Fix the timeout bug thoroughly");
  assert.ok(hMulti.createdAt > 0);

  // 2. 兼容旧版单行 JSON
  const singleLog = path.join(tmpRoot, "single.jsonl");
  writeJsonl(singleLog, [
    { source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: nowIso, content: `[Message] timestamp=${nowIso} sender=${parentSid} content=legacy single line` },
  ]);
  const hSingle = readChildTranscriptHeader(singleLog);
  assert.equal(hSingle?.sender, parentSid.toLowerCase());
  assert.equal(hSingle?.prompt, "legacy single line");

  // 3. 兼容非 JSON 夹具
  const rawLog = path.join(tmpRoot, "raw.jsonl");
  writeJsonl(rawLog, [
    "# plain preamble without sender",
    `[Message] timestamp=${nowIso} sender=${parentSid} content=raw fixture prompt`,
  ]);
  const hRaw = readChildTranscriptHeader(rawLog);
  assert.equal(hRaw?.sender, parentSid.toLowerCase());
  assert.equal(hRaw?.prompt, "raw fixture prompt");

  // 4. 首行 SYSTEM_SDK 超 64KB 时自适应扩读至 256KB 仍命中第 2 行 [Message]
  const bigHeadLog = path.join(tmpRoot, "bighead.jsonl");
  writeJsonl(bigHeadLog, [
    { step_index: 0, source: "SYSTEM_SDK", type: "SYSTEM_MESSAGE", created_at: nowIso, content: "R".repeat(72 * 1024) },
    { step_index: 1, source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: nowIso, content: `[Message] timestamp=${nowIso} sender=${parentSid} content=after 72kb reminder` },
  ]);
  const hBig = readChildTranscriptHeader(bigHeadLog);
  assert.equal(hBig?.sender, parentSid.toLowerCase());
  assert.equal(hBig?.prompt, "after 72kb reminder");

  // 5. 防主会话误匹配：首行 USER_INPUT 后即便出现子代理回报的 [Message] sender=<child>，也不得当成父会话头
  const mainLog = path.join(tmpRoot, "main.jsonl");
  writeJsonl(mainLog, [
    { step_index: 0, source: "USER_EXPLICIT", type: "USER_INPUT", created_at: nowIso, content: "Run subagent" },
    { step_index: 1, source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "Spawned" },
    { step_index: 2, source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: nowIso, content: `[Message] timestamp=${nowIso} sender=${childSid} content=subagent done` },
  ]);
  const hMain = readChildTranscriptHeader(mainLog);
  assert.equal(hMain?.sender || "", "", "主会话不得把后续子代理回报的 sender 误当成父会话 ID");

  // 6. 超 256KB 截断的 SYSTEM_SDK 行（无 [Message]）即使内含 sender= 也不得误提取为父会话
  const hugeSdkLog = path.join(tmpRoot, "huge-sdk.jsonl");
  writeJsonl(hugeSdkLog, [
    { step_index: 0, source: "SYSTEM_SDK", type: "SYSTEM_MESSAGE", content: `reminder sender=deadbeef1234 ${"X".repeat(270 * 1024)}` },
  ]);
  const hHuge = readChildTranscriptHeader(hugeSdkLog);
  assert.equal(hHuge?.sender || "", "", "超 256KB 截断的 SYSTEM_SDK 行不得误提取 sender");
  assert.ok((hHuge?.createdAt || 0) > 0, "无行内时间戳时应回落文件时间戳");
});

test("discoverSubagentBindings + statBgTaskLogs + readAcpAgentSteps：多行 SYSTEM_SDK 子代理正确绑定并观测活性，不再触发 30 分钟误杀", async () => {
  const brainDir = path.join(tmpRoot, "brain");
  const parentSid = crypto.randomUUID();
  const childConv = crypto.randomUUID();
  const t0 = Date.now();
  const nowIso = new Date(t0).toISOString();

  const parentLog = path.join(brainDir, parentSid, ".system_generated", "logs", "transcript.jsonl");
  const childLog = path.join(brainDir, childConv, ".system_generated", "logs", "transcript.jsonl");

  writeJsonl(parentLog, [
    {
      step_index: 1,
      type: "TOOL_RESULT",
      created_at: nowIso,
      content: `Created the following subagent:\n{"conversationId":"${childConv}","role":"worker","logAbsoluteUri":"file://${childLog}"}`,
    },
  ]);
  writeJsonl(childLog, [
    { step_index: 0, source: "SYSTEM_SDK", type: "SYSTEM_MESSAGE", created_at: nowIso, content: "System reminder preamble" },
    { step_index: 1, source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: nowIso, content: `<SYSTEM_MESSAGE>\n[Message] timestamp=${nowIso} sender=${parentSid} priority=HIGH content=Audit long running task\n</SYSTEM_MESSAGE>` },
    { step_index: 2, source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "Inspecting codebase..." },
  ]);

  const agents = new Map([
    ["ag-1", { id: "ag-1", name: "worker", status: "running", prompt: "Audit long running task", startedAt: t0 - 1000, convId: null, logPath: null }],
  ]);
  const byConv = new Map();
  const bgTasks = new Map([
    ["ag-1", { id: "ag-1", type: "agent", desc: "worker", startedAt: t0 - 1000, lastActiveAt: t0 - 1000, observable: false, bytes: null, logPath: null }],
  ]);
  const cursor = { offset: 0, discovered: new Map() };

  const bound = discoverSubagentBindings({ sessionId: parentSid, brainDir, agents, byConv, bgTasks, cursor });
  assert.equal(bound, true, "含首行 SYSTEM_SDK 的子代理必须绑定成功");
  assert.equal(agents.get("ag-1").convId, childConv);
  assert.equal(agents.get("ag-1").logPath, childLog);
  assert.equal(byConv.get(childConv), "ag-1");
  assert.equal(bgTasks.get("ag-1").logPath, childLog);

  // 观测首次 stat，确认 observable=true 且记录字节数
  const s1 = statBgTaskLogs({ bgTasks, acpAgents: agents, activeSessionId: parentSid, brainDir, now: t0 + 1000 });
  assert.equal(bgTasks.get("ag-1").observable, true);
  assert.ok(bgTasks.get("ag-1").bytes > 0);
  assert.equal(s1.changed, true);

  // 子代理持续写入新步骤 -> statBgTaskLogs 必须观测到 progressed=true（从而续期 ACP_DEFAULT_PROMPT_TIMEOUT_MS）
  fs.appendFileSync(childLog, JSON.stringify({ step_index: 3, source: "MODEL", type: "PLANNER_RESPONSE", status: "RUNNING", content: "Still making progress on step 3" }) + "\n");
  const s2 = statBgTaskLogs({ bgTasks, acpAgents: agents, activeSessionId: parentSid, brainDir, now: t0 + 5000 });
  assert.equal(s2.progressed, true, "子代理写入新步骤后必须判定为 progressed=true");

  // 同步验证 acp-agent-steps.mjs 即使无 subagents/*.json 元数据，也能仅凭多行头部 sender 校验解析该子代理步骤
  const stepsRes = await readAcpAgentSteps({
    sessionId: parentSid,
    toolId: childConv,
    cwd: tmpRoot,
    brainDir,
  });
  assert.ok(Array.isArray(stepsRes.items) && stepsRes.items.length > 0, "readAcpAgentSteps 应解析出多行头部子代理步骤");
  assert.equal(stepsRes.items[0]?.text, "Inspecting codebase...");
});
