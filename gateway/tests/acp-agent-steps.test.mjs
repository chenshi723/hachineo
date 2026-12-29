// acp-agent-steps.test.mjs —— Antigravity / ACP 子代理执行步骤按需读取与 /api/session/:id/agent 路由回归
import "../gw/config.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { EventEmitter } from "node:events";

import { bindBusQueuePort } from "../gw/bus.mjs";
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [], snapshot: () => ({ runs: [], queue: [] }) });

import { bindEnginePorts, isEnginePortsBound } from "../gw/engine-port.mjs";
import { AGY_ENGINE_PORTS } from "../gw/engine-agy-adapter.mjs";
if (!isEnginePortsBound()) bindEnginePorts(AGY_ENGINE_PORTS);

import { CFG, PATHS } from "../gw/config.mjs";
import { acpAgentDone, acpAgentSpawn } from "../gw/agents.mjs";
import { ACP_POOL } from "../gw/acp-pool.mjs";
import { parseAgySubagentTranscript, readAcpAgentSteps } from "../gw/acp-agent-steps.mjs";
import { routeSessions } from "../gw/sessions.mjs";

function writeJsonl(filePath, rows) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true });
  fs.writeFileSync(filePath, rows.map((r) => JSON.stringify(r)).join("\n") + "\n");
}

function makeBrainFixture(brainDir, parentSid, subConvId, { role, typeName = "image-generator", prompt, createdAt = "2026-12-25T10:51:19Z", steps }) {
  const subMetaDir = path.join(brainDir, parentSid, ".system_generated", "subagents");
  fs.mkdirSync(subMetaDir, { recursive: true });
  fs.writeFileSync(path.join(subMetaDir, `${subConvId}.json`), JSON.stringify({
    conversationId: subConvId,
    subagentDescriptor: { typeName, role },
    state: "SUBAGENT_STATE_ALIVE",
  }));
  const logPath = path.join(brainDir, subConvId, ".system_generated", "logs", "transcript.jsonl");
  const rows = [
    {
      step_index: 0,
      source: "SYSTEM",
      type: "SYSTEM_MESSAGE",
      status: "DONE",
      created_at: createdAt,
      content: `<SYSTEM_MESSAGE>\n[Message] timestamp=${createdAt} sender=${parentSid} content=${prompt}\n</SYSTEM_MESSAGE>`,
    },
    ...steps,
  ];
  writeJsonl(logPath, rows);
  return logPath;
}

function makeHttpRes() {
  let status = 0;
  let raw = "";
  return {
    writeHead(s) { status = s; },
    setHeader() {},
    end(b) { if (b) raw += Buffer.isBuffer(b) ? b.toString("utf8") : String(b); },
    result() { return { status, data: JSON.parse(raw || "{}") }; },
  };
}

function makeHttpReq(method, urlStr) {
  const ee = new EventEmitter();
  ee.method = method;
  ee.url = urlStr;
  ee.headers = {};
  return ee;
}

test("1. parseAgySubagentTranscript 解包参数、清洗时间信封、识别报错与取消，并支持尾部截断去孤儿", () => {
  const dir = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "agy-steps-parse-"));
  try {
    const logPath = path.join(dir, "transcript.jsonl");
    writeJsonl(logPath, [
      { step_index: 0, source: "SYSTEM", type: "SYSTEM_MESSAGE", status: "DONE", content: "initial" },
      { step_index: 1, source: "SYSTEM", type: "CHECKPOINT", status: "DONE" },
      {
        step_index: 2,
        source: "MODEL",
        type: "PLANNER_RESPONSE",
        status: "DONE",
        tool_calls: [{ name: "generate_image", args: { AspectRatio: '"3:4"', ImageName: '"anime4c_cheap_ad"', DryRun: "true" } }],
      },
      {
        step_index: 3,
        source: "MODEL",
        type: "GENERIC",
        status: "ERROR",
        error: "HTTP 503 No capacity",
        content: "Created At: 2026-12-25T18:51:25+08:00\nCompleted At: 2026-12-25T18:51:28+08:00\nEncountered error: HTTP 503 No capacity",
      },
      {
        step_index: 4,
        source: "MODEL",
        type: "PLANNER_RESPONSE",
        status: "DONE",
        tool_calls: [{ name: "send_message", args: { Recipient: '"a62a5007"', Message: '"failed 503"' } }],
      },
      {
        step_index: 5,
        source: "MODEL",
        type: "GENERIC",
        status: "CANCELLED",
        content: "Created At: 2026-12-25T18:51:30+08:00\nCancelled by user",
      },
      {
        step_index: 6,
        source: "MODEL",
        type: "PLANNER_RESPONSE",
        status: "DONE",
        content: "Reported the capacity error to the caller.",
      },
    ]);

    const full = parseAgySubagentTranscript(logPath, { limit: 100 });
    assert.equal(full.more, false);
    assert.equal(full.items.length, 5);
    assert.equal(full.items[0].role, "tool_use");
    assert.equal(full.items[0].name, "generate_image");
    assert.deepEqual(full.items[0].input, { AspectRatio: "3:4", ImageName: "anime4c_cheap_ad", DryRun: true });
    assert.equal(full.items[1].role, "tool_result");
    assert.equal(full.items[1].ok, false);
    assert.ok(!full.items[1].text.includes("Created At:"));
    assert.match(full.items[1].text, /HTTP 503 No capacity/);
    assert.equal(full.items[2].name, "send_message");
    assert.equal(full.items[2].input.Recipient, "a62a5007");
    assert.equal(full.items[3].ok, false);
    assert.equal(full.items[3].cancelled, true);
    assert.equal(full.items[4].role, "assistant");
    assert.equal(full.items[4].text, "Reported the capacity error to the caller.");

    // 尾部截断 limit=2 时，切片落在 [tool_result(step 5), assistant(step 6)]，头部孤儿 tool_result 必须被剔除
    const tailed = parseAgySubagentTranscript(logPath, { limit: 2 });
    assert.equal(tailed.more, true);
    assert.equal(tailed.items.length, 1);
    assert.equal(tailed.items[0].role, "assistant");
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("2. 历史已完工会话（index.jsonl 不含 convId）通过 subagents/*.json + brief.md 消歧定位正确转录本", async () => {
  const work = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "agy-steps-hist-"));
  const brainDir = path.join(work, "brain");
  const cwd = path.join(work, "proj");
  fs.mkdirSync(cwd, { recursive: true });
  const parentSid = crypto.randomUUID();
  const convA = crypto.randomUUID();
  const convB = crypto.randomUUID();
  try {
    makeBrainFixture(brainDir, parentSid, convA, {
      role: "Duplicate Artist",
      prompt: "Draw picture alpha for comic panel 1",
      createdAt: "2026-12-25T10:50:00Z",
      steps: [
        { step_index: 1, source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "alpha finished" },
      ],
    });
    makeBrainFixture(brainDir, parentSid, convB, {
      role: "Duplicate Artist",
      prompt: "Draw picture beta for comic panel 4",
      createdAt: "2026-12-25T10:52:00Z",
      steps: [
        { step_index: 1, source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "generate_image", args: { ImageName: '"panel_4"' } }] },
        { step_index: 2, source: "MODEL", type: "GENERIC", status: "DONE", content: "Created At: x\nSaved /tmp/panel_4.png" },
      ],
    });

    const dA = acpAgentSpawn(cwd, parentSid, { id: "call_dup_a", name: "Duplicate Artist", prompt: "Draw picture alpha for comic panel 1" });
    acpAgentDone(cwd, parentSid, { id: "call_dup_a", dir: dA, name: "Duplicate Artist", status: "done", why: "alpha finished", report: "alpha" });
    const dB = acpAgentSpawn(cwd, parentSid, { id: "call_dup_b", name: "Duplicate Artist", prompt: "Draw picture beta for comic panel 4" });
    acpAgentDone(cwd, parentSid, { id: "call_dup_b", dir: dB, name: "Duplicate Artist", status: "done", why: "beta finished", report: "beta" });

    const rA = await readAcpAgentSteps({ sessionId: parentSid, toolId: "call_dup_a", cwd, brainDir });
    const rB = await readAcpAgentSteps({ sessionId: parentSid, toolId: "call_dup_b", cwd, brainDir });
    assert.equal(rA.items.length, 1);
    assert.equal(rA.items[0].text, "alpha finished");
    assert.equal(rB.items.length, 2);
    assert.equal(rB.items[0].input.ImageName, "panel_4");
    assert.equal(rB.items[1].text, "Saved /tmp/panel_4.png");
  } finally {
    fs.rmSync(work, { recursive: true, force: true });
  }
});

test("3. 持久化 convId、活池内存与 workflow taskLog 路径均直达解析，并拦截目录穿越/跨会话读取", async () => {
  const work = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "agy-steps-live-"));
  const brainDir = path.join(work, "brain");
  const cwd = path.join(work, "proj");
  fs.mkdirSync(cwd, { recursive: true });
  const parentSid = crypto.randomUUID();
  const otherSid = crypto.randomUUID();
  const persistedConv = crypto.randomUUID();
  const liveConv = crypto.randomUUID();
  const foreignConv = crypto.randomUUID();
  try {
    // 持久化 convId 路径
    const pLog = makeBrainFixture(brainDir, parentSid, persistedConv, {
      role: "Persisted Worker",
      prompt: "run persisted",
      steps: [{ step_index: 1, source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "persisted ok" }],
    });
    const d1 = acpAgentSpawn(cwd, parentSid, { id: "call_persisted", name: "Persisted Worker", prompt: "run persisted" });
    acpAgentDone(cwd, parentSid, {
      id: "call_persisted", dir: d1, name: "Persisted Worker", status: "done",
      why: "ok", report: "persisted ok", convId: persistedConv, logPath: pLog,
    });
    const rPersist = await readAcpAgentSteps({ sessionId: parentSid, toolId: "call_persisted", cwd, brainDir });
    assert.equal(rPersist.items[0]?.text, "persisted ok");

    // 活池内存绑定 + workflow task.log
    const liveLog = makeBrainFixture(brainDir, parentSid, liveConv, {
      role: "Live Worker",
      prompt: "run live",
      steps: [{ step_index: 1, source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "live ok" }],
    });
    const wfLog = path.join(brainDir, parentSid, ".system_generated", "tasks", "task-7.log");
    fs.mkdirSync(path.dirname(wfLog), { recursive: true });
    fs.writeFileSync(wfLog, "workflow step 1 ok\nworkflow done\n");

    // 越界软链逃逸测试
    const outsideSecret = path.join(work, "secret.jsonl");
    writeJsonl(outsideSecret, [{ step_index: 1, source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "SECRET" }]);
    const escapeLink = path.join(brainDir, parentSid, ".system_generated", "tasks", "escape.log");
    fs.symlinkSync(outsideSecret, escapeLink);

    // 跨会话外人 UUID 测试
    makeBrainFixture(brainDir, otherSid, foreignConv, {
      role: "Foreign",
      prompt: "other session",
      steps: [{ step_index: 1, source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "FOREIGN_SECRET" }],
    });

    ACP_POOL.set(parentSid, {
      client: { closed: false },
      cwd,
      acpAgents: new Map([
        ["call_live", { id: "call_live", name: "Live Worker", convId: liveConv, logPath: liveLog, status: "running" }],
        ["call_wf", { id: "call_wf", name: "WF", kind: "workflow", logPath: wfLog, status: "running" }],
        ["call_escape", { id: "call_escape", name: "Bad", logPath: escapeLink, status: "running" }],
      ]),
    });
    try {
      const rLive = await readAcpAgentSteps({ sessionId: parentSid, toolId: "call_live", brainDir });
      assert.equal(rLive.items[0]?.text, "live ok");

      const rWf = await readAcpAgentSteps({ sessionId: parentSid, toolId: "call_wf", brainDir });
      assert.match(rWf.items[0]?.text || "", /workflow done/);

      const rEsc = await readAcpAgentSteps({ sessionId: parentSid, toolId: "call_escape", brainDir });
      assert.equal(rEsc.items.length, 0, "指向 brainDir 之外的软链必须被拦截");

      const rForeign = await readAcpAgentSteps({ sessionId: parentSid, toolId: foreignConv, cwd, brainDir });
      assert.equal(rForeign.items.length, 0, "不可跨父会话读取其它会话的子代理 UUID");
    } finally {
      ACP_POOL.delete(parentSid);
    }
  } finally {
    fs.rmSync(work, { recursive: true, force: true });
  }
});

test("4. GET /api/session/:id/agent 端到端路由：打通历史镜像会话与未落盘活会话的 ACP 子代理步骤", async () => {
  const brainDir = path.join(CFG.home, ".gemini", "antigravity-cli", "brain");
  const cwd = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "agy-steps-route-"));
  const sid = crypto.randomUUID();
  const subConv = crypto.randomUUID();
  const liveSid = crypto.randomUUID();
  const liveSubConv = crypto.randomUUID();
  const projDir = path.join(PATHS.projects, "-test-acp-agent-route");
  fs.mkdirSync(projDir, { recursive: true });
  const sessFile = path.join(projDir, `${sid}.jsonl`);
  try {
    // A) 已落盘镜像会话（未建 Claude subagents/*.meta.json，只有 Antigravity brain + index.jsonl）
    writeJsonl(sessFile, [
      { type: "user", sessionId: sid, uuid: crypto.randomUUID(), cwd, timestamp: new Date().toISOString(), message: { role: "user", content: "go" } },
    ]);
    makeBrainFixture(brainDir, sid, subConv, {
      role: "Bridge Artist 4C Solo",
      prompt: "Generate anime4c_cheap_ad",
      steps: [
        { step_index: 1, source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "generate_image", args: { ImageName: '"anime4c_cheap_ad"' } }] },
        { step_index: 2, source: "MODEL", type: "GENERIC", status: "ERROR", error: "HTTP 503 No capacity", content: "Created At: now\nHTTP 503 No capacity" },
      ],
    });
    const d = acpAgentSpawn(cwd, sid, { id: "call_4c_solo", name: "Bridge Artist 4C Solo", prompt: "Generate anime4c_cheap_ad" });
    acpAgentDone(cwd, sid, { id: "call_4c_solo", dir: d, name: "Bridge Artist 4C Solo", status: "done", why: "503", report: "503" });

    const u1 = new URL(`/api/session/${sid}/agent?tool=call_4c_solo`, "http://127.0.0.1");
    const res1 = makeHttpRes();
    await routeSessions(makeHttpReq("GET", u1.pathname + u1.search), res1, u1, u1.pathname);
    const out1 = res1.result();
    assert.equal(out1.status, 200);
    assert.equal(out1.data.items.length, 2);
    assert.equal(out1.data.items[0].name, "generate_image");
    assert.equal(out1.data.items[0].input.ImageName, "anime4c_cheap_ad");
    assert.equal(out1.data.items[1].ok, false);

    // B) 尚未落盘镜像 JSONL 的活会话（仅在 ACP_POOL 中）
    const liveLog = makeBrainFixture(brainDir, liveSid, liveSubConv, {
      role: "Brand New Live Sub",
      prompt: "inspect",
      steps: [{ step_index: 1, source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "still working" }],
    });
    ACP_POOL.set(liveSid, {
      client: { closed: false },
      cwd,
      acpAgents: new Map([
        ["call_brand_new", { id: "call_brand_new", name: "Brand New Live Sub", convId: liveSubConv, logPath: liveLog, status: "running" }],
      ]),
    });
    try {
      const u2 = new URL(`/api/session/${liveSid}/agent?tool=call_brand_new`, "http://127.0.0.1");
      const res2 = makeHttpRes();
      await routeSessions(makeHttpReq("GET", u2.pathname + u2.search), res2, u2, u2.pathname);
      const out2 = res2.result();
      assert.equal(out2.status, 200);
      assert.equal(out2.data.items.length, 1);
      assert.equal(out2.data.items[0].text, "still working");
    } finally {
      ACP_POOL.delete(liveSid);
    }
  } finally {
    fs.rmSync(sessFile, { force: true });
    fs.rmSync(path.join(brainDir, sid), { recursive: true, force: true });
    fs.rmSync(path.join(brainDir, subConv), { recursive: true, force: true });
    fs.rmSync(path.join(brainDir, liveSid), { recursive: true, force: true });
    fs.rmSync(path.join(brainDir, liveSubConv), { recursive: true, force: true });
    fs.rmSync(cwd, { recursive: true, force: true });
  }
});
