// P1-01 ~ P1-05 回归测试：增量扫描续扫与大单行、大尾帧与 !last 安全门禁、send_message 重派基线、
// 非父 send_message 与祖先回环防死锁、30 分钟超时续期收紧（懒启动 MCP / IsDaemon / 活跃后代与构建）
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawn } from "node:child_process";
import { CFG } from "../gw/config.mjs";
import { runAcpTurn, closeAcpSession, closeAllAcpClients } from "../gw/acp.mjs";
import { scanSubagentChildConvs } from "../gw/acp-bgtasks.mjs";
import { isSubagentTranscriptIdle, reconcileFinishedSubagents } from "../gw/acp-subagents.mjs";
import { translateAcpUpdate } from "../gw/acp-events.mjs";
import { readSubtreeCpuTicks, readTranscriptTail } from "../gw/acp-proc.mjs";
import { createTurnBgController } from "../gw/acp-turn-bg.mjs";

test.after(() => { closeAllAcpClients(); });

function writeTranscript(brainDir, convId, lines) {
  const lp = path.join(brainDir, convId, ".system_generated", "logs", "transcript.jsonl");
  fs.mkdirSync(path.dirname(lp), { recursive: true });
  fs.writeFileSync(lp, lines.map((x) => (typeof x === "string" ? x : JSON.stringify(x))).join("\n") + "\n");
  return lp;
}

// ── P1-01: 增量转录本扫描器（>16MB 续扫至 EOF + >512KB / >4MB 单行不丢） ──
test("P1-01: 17MB 转录本未扫完绝不命中完成缓存，续扫至 EOF 发现孙代理；>512KB 与 >4MB 单行不丢标记", () => {
  const brain = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-p101-"));
  const parentSid = "11111111-1111-4111-8111-111111111101";
  const orchConv = "22222222-2222-4222-8222-222222222201";
  const grandConv = "33333333-3333-4333-8333-333333333301";
  const bigChild1 = "44444444-4444-4444-8444-444444444401";
  const bigChild2 = "55555555-5555-4555-8555-555555555501";
  const now = Date.now();
  try {
    // 1) 17MB 转录本（34 × 512KB）：孙代理派发记录在文件最末尾
    writeTranscript(brain, grandConv, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${orchConv} content=work` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "run_command", args: { CommandLine: "sleep 10" } }] },
    ]);
    const orchLog = path.join(brain, orchConv, ".system_generated", "logs", "transcript.jsonl");
    fs.mkdirSync(path.dirname(orchLog), { recursive: true });
    const fd = fs.openSync(orchLog, "w");
    try {
      fs.writeSync(fd, JSON.stringify({ source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=go` }) + "\n");
      const padLine = JSON.stringify({ source: "MODEL", type: "GENERIC", content: "X".repeat(64 * 1024) }) + "\n";
      for (let i = 0; i < 275; i++) fs.writeSync(fd, padLine); // ~17.6 MiB (> 32 * 512 KiB)
      fs.writeSync(fd, JSON.stringify({
        source: "TOOL", type: "TOOL_RESPONSE",
        content: `Created the following subagent:\n{"conversationId":"${grandConv}","logAbsoluteUri":"file://${path.join(brain, grandConv, ".system_generated", "logs", "transcript.jsonl")}"}`,
      }) + "\n");
      fs.writeSync(fd, JSON.stringify({ source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=status?` }) + "\n");
      fs.writeSync(fd, JSON.stringify({
        source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE",
        content: "已汇报进度", timestamp: new Date(now - 10000).toISOString(), tool_calls: [],
      }) + "\n");
    } finally {
      fs.closeSync(fd);
    }
    assert.ok(fs.statSync(orchLog).size > 17 * 1024 * 1024);

    // 第 1 拍扫描：受 32 块上限未到 EOF，必须标 incomplete=true 且绝不标为完成缓存
    const s1 = scanSubagentChildConvs(orchLog, orchConv, parentSid);
    assert.equal(s1.incomplete, true, "17MB 首拍未扫到 EOF 必须返回 incomplete=true");
    // 第 2 拍续扫：从 16MB 断点继续扫到 EOF，发现末尾孙代理
    const s2 = scanSubagentChildConvs(orchLog, orchConv, parentSid);
    assert.equal(s2.incomplete, false, "续扫至 EOF 后 incomplete 应为 false");
    assert.ok(s2.childConvs.includes(grandConv), "续扫至 EOF 必须发现末尾派出的孙代理");
    // 孙代理在跑时不可判闲
    assert.equal(isSubagentTranscriptIdle(orchLog, parentSid, new Set([orchConv]), { convId: orchConv, now, quietMs: 3000 }), false);
    // 另建一份全新 17MB 转录本直接测 isSubagentTranscriptIdle：首拍 incomplete=true 判 false，二拍续扫到 EOF 见活跃孙代理仍判 false
    const orchConvFresh = "22222222-2222-4222-8222-222222222291";
    const orchLogFresh = path.join(brain, orchConvFresh, ".system_generated", "logs", "transcript.jsonl");
    fs.mkdirSync(path.dirname(orchLogFresh), { recursive: true });
    fs.copyFileSync(orchLog, orchLogFresh);
    assert.equal(isSubagentTranscriptIdle(orchLogFresh, parentSid, new Set([orchConvFresh]), { convId: orchConvFresh, now, quietMs: 3000 }), false, "17MB 首拍未扫完绝不可判闲");
    assert.equal(isSubagentTranscriptIdle(orchLogFresh, parentSid, new Set([orchConvFresh]), { convId: orchConvFresh, now, quietMs: 3000 }), false, "17MB 二拍续扫发现活跃孙代理仍不可判闲");
    // 孙代理完工后两份均正常判闲
    writeTranscript(brain, grandConv, [
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "grand done", timestamp: new Date(now - 10000).toISOString(), tool_calls: [] },
    ]);
    assert.equal(isSubagentTranscriptIdle(orchLog, parentSid, new Set([orchConv]), { convId: orchConv, now, quietMs: 3000 }), true);
    assert.equal(isSubagentTranscriptIdle(orchLogFresh, parentSid, new Set([orchConvFresh]), { convId: orchConvFresh, now, quietMs: 3000 }), true);

    // 2) >512KB 单行（~700KB）：同时覆盖子代理创建与 task-7 完工清理
    const bigLineConv = "66666666-6666-4666-8666-666666666601";
    const bigLog = writeTranscript(brain, bigLineConv, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=start` },
      { source: "MODEL", type: "GENERIC", content: `Created At: 1\nTool is running as a background task with task id: ${bigLineConv}/task-7\nTask Description: build` },
      { source: "TOOL", type: "TOOL_RESPONSE", content: `Created the following subagent:\n{"conversationId":"${bigChild1}","logAbsoluteUri":"file:///x"}\n` + "Y".repeat(700 * 1024) },
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${bigLineConv}/task-7 content=Task id "${bigLineConv}/task-7" finished with result:\n` + "Z".repeat(700 * 1024) },
    ]);
    const bigScan = scanSubagentChildConvs(bigLog, bigLineConv, parentSid);
    assert.equal(bigScan.incomplete, false);
    assert.ok(bigScan.childConvs.includes(bigChild1), ">512KB 单行中的 conversationId 不得被丢弃");
    assert.deepEqual(bigScan.pendingBgTasks, [], ">512KB 单行中的 task-7 finished 必须清掉 pendingBgTasks");

    // 3) >4MB 巨型单行（~4.5MB）：首尾 32KB 窗口扫描捕获子代理与 task-9 完成标记
    const hugeConv = "77777777-7777-4777-8777-777777777701";
    const hugePad = "H".repeat(4.5 * 1024 * 1024);
    const hugeLog = writeTranscript(brain, hugeConv, [
      { source: "MODEL", type: "GENERIC", content: `Created At: 1\nTool is running as a background task with task id: ${hugeConv}/task-9\nTask Description: huge` },
      { source: "TOOL", type: "TOOL_RESPONSE", content: `Created the following subagent:\n{"conversationId":"${bigChild2}","logAbsoluteUri":"file:///h"}\n${hugePad}` },
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${hugeConv}/task-9 content=${hugePad}\nTask id "${hugeConv}/task-9" finished with result: OK` },
    ]);
    const hugeScan = scanSubagentChildConvs(hugeLog, hugeConv, parentSid);
    assert.equal(hugeScan.incomplete, false);
    assert.ok(hugeScan.childConvs.includes(bigChild2), ">4MB 巨行头部 conversationId 必须被捕获");
    assert.deepEqual(hugeScan.pendingBgTasks, [], ">4MB 巨行尾部 task-9 finished 必须清掉 pendingBgTasks");
  } finally {
    fs.rmSync(brain, { recursive: true, force: true });
  }
});

// ── P1-02: 大尾帧扩窗、!last 守门与未写完半行拦截 ──
test("P1-02: 80KB DONE+CHECKPOINT、>256KB/>2MB 尾帧在活跃孙代理下绝不误结、尾部半行拦截", () => {
  const brain = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-p102-"));
  const parentSid = "11111111-1111-4111-8111-111111111102";
  const subA = "22222222-2222-4222-8222-222222222202";
  const subB = "33333333-3333-4333-8333-333333333302";
  const subC = "44444444-4444-4444-8444-444444444402";
  const grandActive = "55555555-5555-4555-8555-555555555502";
  const now = Date.now();
  try {
    // (a) 80KB PLANNER_RESPONSE(DONE) + 500B CHECKPOINT -> 自动扩窗到 256KB 并正确判闲
    const logA = writeTranscript(brain, subA, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=summarize` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "报告：" + "A".repeat(80 * 1024), timestamp: new Date(now - 10000).toISOString(), tool_calls: [] },
      { source: "SYSTEM", type: "CHECKPOINT", status: "DONE", content: "C".repeat(450) },
    ]);
    assert.equal(isSubagentTranscriptIdle(logA, parentSid, null, { convId: subA, now, quietMs: 3000 }), true);

    // (b) >256KB 与 >2MB 尾帧 + reportedConvs + >3s 静默 + 活跃孙代理 -> 均必须返回 false
    writeTranscript(brain, grandActive, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${subB} content=run` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "run_command", args: { CommandLine: "npm test" } }] },
    ]);
    const oldTime = new Date(now - 10000);
    // 300KB 尾帧（落入 256KB..2MB 扩窗区间）
    const logB300 = writeTranscript(brain, subB, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=orch` },
      { source: "TOOL", type: "TOOL_RESPONSE", content: `Created the following subagent:\n{"conversationId":"${grandActive}","logAbsoluteUri":"file:///g"}` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "中期汇报：" + "M".repeat(300 * 1024), timestamp: oldTime.toISOString(), tool_calls: [] },
    ]);
    fs.utimesSync(logB300, oldTime, oldTime);
    assert.equal(
      isSubagentTranscriptIdle(logB300, parentSid, new Set([subB]), { convId: subB, now, quietMs: 3000 }),
      false,
      "300KB 大尾帧在孙代理仍在跑时绝不可误结",
    );

    // >2MB 尾帧（触发 !last 兜底路径）：同样必须先查扫描器与孙代理，绝不可绕过！
    const subHugeTail = "66666666-6666-4666-8666-666666666602";
    const logHuge = writeTranscript(brain, subHugeTail, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=orch` },
      { source: "TOOL", type: "TOOL_RESPONSE", content: `Created the following subagent:\n{"conversationId":"${grandActive}","logAbsoluteUri":"file:///g"}` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "超大报告：" + "B".repeat(2.2 * 1024 * 1024), timestamp: oldTime.toISOString(), tool_calls: [] },
    ]);
    fs.utimesSync(logHuge, oldTime, oldTime);
    assert.equal(
      isSubagentTranscriptIdle(logHuge, parentSid, new Set([subHugeTail]), { convId: subHugeTail, now, quietMs: 3000 }),
      false,
      "!last 兜底必须先校验孙代理活性，有活跃孙代理时返回 false",
    );
    // 孙代理完工后，>2MB !last 兜底方允许收敛
    writeTranscript(brain, grandActive, [
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "grand finished", timestamp: oldTime.toISOString(), tool_calls: [] },
    ]);
    assert.equal(
      isSubagentTranscriptIdle(logHuge, parentSid, new Set([subHugeTail]), { convId: subHugeTail, now, quietMs: 3000 }),
      true,
      "孙代理完工且满足 reportedConvs+quietMs 后 !last 应安全收敛",
    );

    // (c) 旧 DONE 后追加未写完的半行 JSON -> hasIncompleteTail=true，返回 false；补全后按真实语义判断
    const logC = writeTranscript(brain, subC, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=go` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "old done", timestamp: oldTime.toISOString(), tool_calls: [] },
    ]);
    const partialLine = '{"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","tool_calls":[{"name":"run_command"';
    fs.appendFileSync(logC, partialLine);
    assert.equal(readTranscriptTail(logC).hasIncompleteTail, true);
    assert.equal(
      isSubagentTranscriptIdle(logC, parentSid, new Set([subC]), { convId: subC, now, quietMs: 3000 }),
      false,
      "旧 DONE 后出现未落盘半行 JSON 时绝不可信旧 DONE 判闲",
    );
    // 补全为带 tool_calls 的完整行 -> 仍不可判闲
    fs.appendFileSync(logC, ',"args":{"CommandLine":"echo 1"}}]}\n');
    assert.equal(readTranscriptTail(logC).hasIncompleteTail, false);
    assert.equal(isSubagentTranscriptIdle(logC, parentSid, new Set([subC]), { convId: subC, now, quietMs: 3000 }), false);
    // 再落盘最终 DONE -> 正常判闲
    fs.appendFileSync(logC, JSON.stringify({
      source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "new done", timestamp: oldTime.toISOString(), tool_calls: [],
    }) + "\n");
    assert.equal(isSubagentTranscriptIdle(logC, parentSid, new Set([subC]), { convId: subC, now, quietMs: 3000 }), true);
  } finally {
    fs.rmSync(brain, { recursive: true, force: true });
  }
});

// ── P1-03: send_message 重派基线（start 抓基线、自定义 brainDir、自发防护、孙代理重派时间戳） ──
test("P1-03: send_message start 快照防快完工死锁、自定义 brainDir、清陈旧基线、自发防护与孙代理重派拦截", () => {
  const customBrain = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-p103-brain-"));
  const parentSid = "11111111-1111-4111-8111-111111111103";
  const subConv = "22222222-2222-4222-8222-222222222203";
  const missingConv = "33333333-3333-4333-8333-333333333303";
  const orchConv = "44444444-4444-4444-8444-444444444403";
  const grandConv = "55555555-5555-4555-8555-555555555503";
  try {
    const t0 = Date.now() - 20_000;
    const subLog = writeTranscript(customBrain, subConv, [
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "round 1", timestamp: new Date(t0).toISOString(), tool_calls: [] },
    ]);
    const oldDate = new Date(t0);
    fs.utimesSync(subLog, oldDate, oldDate);

    const bg = new Map();
    const evs = [];
    const state = {
      text: "", thinking: "", tools: new Map(), knownToolIds: new Set(),
      usage: null, promptSent: true, permMode: "default", cwd: customBrain,
      brainDir: customBrain, sessionId: parentSid,
      onBgAdd: (t) => bg.set(t.id, t),
      onBgRemove: (id) => bg.delete(id),
    };
    const emit = (e) => evs.push(e);

    // (a)+(b) 在自定义 brainDir 下：tool_call(start) 无 Recipient，首个 tool_call_update 带 Recipient 抓取基线，
    // 随后子代理在 send_message completed 之前就快速写完新一轮 DONE！
    translateAcpUpdate({
      sessionUpdate: "tool_call", toolCallId: "sm-fast-1", title: "send_message", rawInput: {}, status: "in_progress",
    }, state, emit);
    translateAcpUpdate({
      sessionUpdate: "tool_call_update", toolCallId: "sm-fast-1", status: "in_progress",
      rawInput: { Recipient: subConv, Message: "round 2 fast" },
    }, state, emit);
    const toolRec = state.tools.get("sm-fast-1");
    assert.ok(toolRec._resumeBaseline, "首次带 Recipient 的 update 必须立即抓取 _resumeBaseline");
    assert.equal(toolRec._resumeBaseline.logPath, subLog, "必须使用 state.brainDir 而非硬编码 CFG.home");
    const sizeBeforeFast = fs.statSync(subLog).size;
    assert.equal(toolRec._resumeBaseline.size, sizeBeforeFast);

    // 子代理在 send_message done 之前就快速完成第 2 轮并落盘！
    const tFastDone = Date.now() + 100;
    fs.appendFileSync(subLog, JSON.stringify({
      source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: new Date(tFastDone - 50).toISOString(),
      content: `[Message] sender=${parentSid} content=round 2 fast`,
    }) + "\n" + JSON.stringify({
      source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE",
      tool_calls: [{ name: "send_message", args: { Recipient: parentSid, Message: "done fast" } }],
    }) + "\n" + JSON.stringify({
      source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE",
      content: "round 2 complete", timestamp: new Date(tFastDone).toISOString(), tool_calls: [],
    }) + "\n");

    translateAcpUpdate({
      sessionUpdate: "tool_call_update", toolCallId: "sm-fast-1", status: "completed", rawOutput: "Message sent",
    }, state, emit);
    const rec = state.acpAgents.get(subConv);
    assert.equal(rec.logPath, subLog);
    assert.equal(rec.resumedSize, sizeBeforeFast, "done 必须提交 start/update 抓取的旧基线而非完工后的新体积");

    // 立即对账必须收敛为 idle=true（无死锁）
    const settled = reconcileFinishedSubagents({
      agents: state.acpAgents, bgTasks: bg, poolScope: "test", sessionId: parentSid,
      cwd: customBrain, reportedConvs: new Set(), brainDir: customBrain, now: tFastDone + 100, emitAg: emit,
    });
    assert.equal(settled, true, "快完工子代理必须正常收敛，不可因 done 晚抓基线永久死锁");
    assert.equal(rec.status, "done");

    // stat 失败时必须显式清掉旧 resumedSize / resumedMtimeMs
    state.acpAgents.set(missingConv, {
      id: missingConv, convId: missingConv, name: "stale", kind: "agent", status: "done",
      resumedSize: 999999, resumedMtimeMs: Date.now() + 999999,
    });
    state.acpAgentsByConv.set(missingConv, missingConv);
    translateAcpUpdate({
      sessionUpdate: "tool_call", toolCallId: "sm-miss-1", title: "send_message",
      rawInput: { Recipient: missingConv, Message: "ping" }, status: "completed", rawOutput: "ok",
    }, state, emit);
    assert.equal(state.acpAgents.get(missingConv).resumedSize, -1);
    assert.equal(state.acpAgents.get(missingConv).resumedMtimeMs, 0);

    // 自发消息防护（Recipient === state.sessionId 不得把主会话自己当子代理挂入 bgTasks）
    translateAcpUpdate({
      sessionUpdate: "tool_call", toolCallId: "sm-self-1", title: "send_message",
      rawInput: { Recipient: parentSid, Message: "self note" }, status: "completed", rawOutput: "ok",
    }, state, emit);
    assert.equal(state.acpAgents.has(parentSid), false, "不得把主会话自身建为子代理");
    assert.equal(bg.has(parentSid), false);

    // (c) 孙代理重派：孙代理保留旧 DONE（T1），编排器在 T2 发 send_message 重派 -> 必须返回 false 直到 T3 新 DONE
    const t1 = Date.now() - 20_000;
    const t2 = Date.now() - 10_000;
    const t3 = Date.now() - 5_000;
    const grandLog = writeTranscript(customBrain, grandConv, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${orchConv} content=round 1` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "old round 1", timestamp: new Date(t1).toISOString(), tool_calls: [] },
    ]);
    const orchLog = writeTranscript(customBrain, orchConv, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=redispatch` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(t2).toISOString(), tool_calls: [{ name: "send_message", args: { Recipient: grandConv, Message: "do round 2" } }] },
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${parentSid} content=status?` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "waiting for round 2", timestamp: new Date(t2 + 1000).toISOString(), tool_calls: [] },
    ]);
    assert.equal(
      isSubagentTranscriptIdle(orchLog, parentSid, new Set([orchConv]), { convId: orchConv, now: Date.now(), quietMs: 3000 }),
      false,
      "孙代理仅有重派前旧 DONE（T1 < T2）时，编排器不得误判闲置",
    );
    fs.appendFileSync(grandLog, JSON.stringify({
      source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: new Date(t2 + 500).toISOString(), content: `[Message] sender=${orchConv} content=do round 2`,
    }) + "\n" + JSON.stringify({
      source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "round 2 done", timestamp: new Date(t3).toISOString(), tool_calls: [],
    }) + "\n");
    assert.equal(
      isSubagentTranscriptIdle(orchLog, parentSid, new Set([orchConv]), { convId: orchConv, now: Date.now(), quietMs: 3000 }),
      true,
      "孙代理落盘 T3>=T2 新 DONE 后，编排器应立即收敛为 idle=true",
    );
  } finally {
    fs.rmSync(customBrain, { recursive: true, force: true });
  }
});

// ── P1-04: 非父 peer send_message 收敛与 P->A->B->P 祖先回环防死锁 ──
test("P1-04: peer send_message 在对端完工后收敛、invoke_subagent 同轮收敛与 P->A->B->P 无祖先死锁", () => {
  const brain = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-p104-"));
  const rootP = "11111111-1111-4111-8111-111111111104";
  const agentA = "22222222-2222-4222-8222-222222222204";
  const peerB = "33333333-3333-4333-8333-333333333304";
  const spawnedC = "44444444-4444-4444-8444-444444444404";
  const now = Date.now();
  const tMsg = now - 15_000;
  const tOld = now - 25_000;
  const tDone = now - 8_000;
  try {
    // 根会话 P 仍处于活跃执行态（绝不可被 B -> P 递归查到而死锁！）
    writeTranscript(brain, rootP, [
      { source: "USER_EXPLICIT", type: "USER_INPUT", content: "run team" },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "IN_PROGRESS", tool_calls: [{ name: "invoke_subagent", args: { Role: "A" } }] },
    ]);

    // (a) A 给 peer B 发 send_message；B 尚未落盘 -> false；B 仅有旧 DONE -> false；B 完工 -> true
    const logA = writeTranscript(brain, agentA, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${rootP} content=coordinate` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(tMsg).toISOString(), tool_calls: [{ name: "send_message", args: { Recipient: peerB, Message: "finish step" } }] },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "已转交 peer B", timestamp: new Date(tDone).toISOString(), tool_calls: [] },
    ]);
    assert.equal(isSubagentTranscriptIdle(logA, rootP, null, { convId: agentA, now, quietMs: 3000 }), false, "peer B 尚未落盘时必须返回 false");

    const logB = writeTranscript(brain, peerB, [
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "stale B", timestamp: new Date(tOld).toISOString(), tool_calls: [] },
    ]);
    assert.equal(isSubagentTranscriptIdle(logA, rootP, null, { convId: agentA, now, quietMs: 3000 }), false, "peer B 仅停在旧 DONE 时必须返回 false");

    // (b) P -> A -> B -> P：B 给活跃根会话 P 发回消息后交卷 DONE，A 必须顺利收敛为 true（无祖先回环死锁）
    fs.appendFileSync(logB, [
      JSON.stringify({ source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: new Date(tMsg + 100).toISOString(), content: `[Message] sender=${agentA} content=finish step` }),
      JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(tDone - 1000).toISOString(), tool_calls: [{ name: "send_message", args: { Recipient: rootP, Message: "direct report to root P" } }] }),
      JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "已直接向 P 交卷", timestamp: new Date(tDone).toISOString(), tool_calls: [] }),
    ].join("\n") + "\n");
    assert.equal(
      isSubagentTranscriptIdle(logA, rootP, null, { convId: agentA, now, quietMs: 3000 }),
      true,
      "P->A->B->P 中 B 向活跃根 P 汇报完工后，A 必须无死锁收敛为 true",
    );

    // (c) 同轮 invoke_subagent：带 TOOL_RESPONSE conversationId 且子代理完工 -> 允许收敛；无 TOOL_RESPONSE -> 保持 false
    const invConv = "55555555-5555-4555-8555-555555555504";
    const invLog = writeTranscript(brain, invConv, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${rootP} content=spawn` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "invoke_subagent", args: { Role: "C" } }] },
      { source: "TOOL", type: "TOOL_RESPONSE", content: `Created the following subagent:\n{"conversationId":"${spawnedC}","logAbsoluteUri":"file:///c"}` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "spawned C", timestamp: new Date(tDone).toISOString(), tool_calls: [] },
    ]);
    assert.equal(isSubagentTranscriptIdle(invLog, rootP, null, { convId: invConv, now, quietMs: 3000 }), false, "C 未落盘时不可判闲");
    writeTranscript(brain, spawnedC, [
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "C done", timestamp: new Date(tDone).toISOString(), tool_calls: [] },
    ]);
    assert.equal(isSubagentTranscriptIdle(invLog, rootP, null, { convId: invConv, now, quietMs: 3000 }), true, "C 完工后同轮 invoke_subagent 可正常收敛");
  } finally {
    fs.rmSync(brain, { recursive: true, force: true });
  }
});

// ── P1-05: 收紧 30 分钟超时续期（懒 MCP / IsDaemon / 休眠子进程超时；活跃孙代理与 CPU 构建正常续期） ──
test("P1-05(a): 同轮与复用 Turn 2 的懒启动 MCP 常驻子进程绝不帮假死工具续期", { timeout: 20000 }, async () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-p105a-"));
  const sidSame = "11111111-1111-4111-8111-111111111105";
  const sidReuse = "22222222-2222-4222-8222-222222222205";

  // 场景 1：同轮先完成 MCP 工具（懒起常驻子进程），紧接着 run_command 假死
  const mockSameTurn = path.join(tmp, "mock-lazy-same.mjs");
  fs.writeFileSync(mockSameTurn, `
import readline from "node:readline";
import { spawn } from "node:child_process";
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
let lazyMcp = null;
const cleanup = () => { try { lazyMcp?.kill("SIGKILL"); } catch {} process.exit(0); };
process.on("SIGTERM", cleanup);
const rl = readline.createInterface({ input: process.stdin });
rl.on("close", cleanup);
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true } } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sidSame)} } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/prompt") {
    const s = msg.params.sessionId;
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call", toolCallId: "mcp-1", title: "mcp__demo__ping", rawInput: {} } } });
    lazyMcp = spawn(process.execPath, ["-e", "setInterval(() => {}, 60000)"], { stdio: "ignore" });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call_update", toolCallId: "mcp-1", status: "completed", rawOutput: "pong" } } });
    // 紧接着发起假死的 run_command（无新工作子进程）
    setTimeout(() => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call", toolCallId: "hang-1", title: "run_command", rawInput: { CommandLine: "hang" } } } });
    }, 30);
  }
});
`, { mode: 0o755 });

  // 场景 2：Turn 1 懒起 MCP 子进程并正常结束入池，Turn 2 复用常驻进程后在工具中假死
  const mockReuseTurn = path.join(tmp, "mock-lazy-reuse.mjs");
  fs.writeFileSync(mockReuseTurn, `
import readline from "node:readline";
import { spawn } from "node:child_process";
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
let lazyMcp = null, turn = 0;
const cleanup = () => { try { lazyMcp?.kill("SIGKILL"); } catch {} process.exit(0); };
process.on("SIGTERM", cleanup);
const rl = readline.createInterface({ input: process.stdin });
rl.on("close", cleanup);
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true } } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sidReuse)} } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/prompt") {
    turn++;
    const s = msg.params.sessionId;
    if (turn === 1) {
      lazyMcp = spawn(process.execPath, ["-e", "setInterval(() => {}, 60000)"], { stdio: "ignore" });
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "turn1-ok" } } } });
      return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    }
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call", toolCallId: "hang-2", title: "run_command", rawInput: { CommandLine: "hang2" } } } });
  }
});
`, { mode: 0o755 });

  try {
    const t0 = Date.now();
    const r1 = await runAcpTurn({
      bin: process.execPath, args: [mockSameTurn], cwd: tmp, env: process.env,
      prompt: "same turn lazy mcp", run: { id: "r-p105-same", bgList: [], bgTasks: 0 },
      emit: () => {}, idleTimeoutMs: 400, activeBgPollMs: 100, keepAlive: false,
    });
    const dt1 = Date.now() - t0;
    assert.equal(r1.ok, false);
    assert.match(String(r1.error || ""), /timeout/i);
    assert.ok(dt1 < 1200, `同轮懒 MCP 不应触发续期，实际耗时 ${dt1}ms`);

    const r2a = await runAcpTurn({
      bin: process.execPath, args: [mockReuseTurn], cwd: tmp, env: process.env,
      prompt: "turn 1", run: { id: "r-p105-t1", bgList: [], bgTasks: 0 },
      emit: () => {}, idleTimeoutMs: 400, keepAlive: true,
    });
    assert.equal(r2a.ok, true);
    const t2 = Date.now();
    const r2b = await runAcpTurn({
      bin: process.execPath, args: [mockReuseTurn], cwd: tmp, env: process.env,
      sessionId: sidReuse, prompt: "turn 2 hang", run: { id: "r-p105-t2", bgList: [], bgTasks: 0 },
      emit: () => {}, idleTimeoutMs: 400, keepAlive: true,
    });
    const dt2 = Date.now() - t2;
    assert.equal(r2b.ok, false);
    assert.match(String(r2b.error || ""), /timeout/i);
    assert.ok(dt2 < 1200, `复用 Turn 2 的遗留懒 MCP 不应触发续期，实际耗时 ${dt2}ms`);
  } finally {
    closeAcpSession(sidReuse, { immediate: true });
    closeAllAcpClients();
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("P1-05(b): IsDaemon 后台任务与休眠假死子进程均必须在有限窗口内超时", { timeout: 20000 }, async () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-p105b-"));
  const brainDir = path.join(tmp, "brain");
  const sidDaemon = "33333333-3333-4333-8333-333333333305";
  const daemonLog = path.join(brainDir, sidDaemon, ".system_generated", "tasks", "task-1.log");
  fs.mkdirSync(path.dirname(daemonLog), { recursive: true });
  fs.writeFileSync(daemonLog, "daemon boot\n");

  const mockDaemon = path.join(tmp, "mock-daemon-hang.mjs");
  fs.writeFileSync(mockDaemon, `
import fs from "node:fs";
import readline from "node:readline";
import { spawn } from "node:child_process";
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
let kid = null, logTimer = null;
const cleanup = () => { if (logTimer) clearInterval(logTimer); try { kid?.kill("SIGKILL"); } catch {} process.exit(0); };
process.on("SIGTERM", cleanup);
const rl = readline.createInterface({ input: process.stdin });
rl.on("close", cleanup);
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sidDaemon)} } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/prompt") {
    const s = msg.params.sessionId;
    kid = spawn(process.execPath, ["-e", "setInterval(() => {}, 60000)"], { stdio: "ignore" });
    logTimer = setInterval(() => { try { fs.appendFileSync(${JSON.stringify(daemonLog)}, "tick\\n"); } catch {} }, 80);
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call", toolCallId: "dm-1", title: "run_command", rawInput: { CommandLine: "node server.js", IsDaemon: true } } } });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call_update", toolCallId: "dm-1", status: "completed", rawOutput: "Tool is running as a background task.\\nTaskId: " + s + "/task-1\\nTask logs are available at: " + ${JSON.stringify(daemonLog)} } } });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call", toolCallId: "cron-1", title: "schedule", rawInput: { CronExpression: "*/5 * * * *", Prompt: "poll" }, status: "completed", rawOutput: "TaskId: " + s + "/task-2" } } });
    setTimeout(() => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call", toolCallId: "hang-dm", title: "read_file", rawInput: { Path: "/tmp/x" } } } });
    }, 30);
  }
});
`, { mode: 0o755 });

  // 休眠假死子进程：挂着未决 run_command 且子进程完全 0 CPU 休眠，应在基线 + 1 次宽限后超时（绝不拖满 6h）
  const mockSleepHang = path.join(tmp, "mock-sleep-hang.mjs");
  fs.writeFileSync(mockSleepHang, `
import readline from "node:readline";
import { spawn } from "node:child_process";
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
let kid = null;
const cleanup = () => { try { kid?.kill("SIGKILL"); } catch {} process.exit(0); };
process.on("SIGTERM", cleanup);
const rl = readline.createInterface({ input: process.stdin });
rl.on("close", cleanup);
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: "44444444-4444-4444-8444-444444444405" } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/prompt") {
    const s = msg.params.sessionId;
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call", toolCallId: "slp-1", title: "run_command", rawInput: { CommandLine: "sleep 999" } } } });
    kid = spawn(process.execPath, ["-e", "setInterval(() => {}, 60000)"], { stdio: "ignore" });
  }
});
`, { mode: 0o755 });

  try {
    const t0 = Date.now();
    const rDm = await runAcpTurn({
      bin: process.execPath, args: [mockDaemon], cwd: tmp, env: process.env,
      prompt: "daemon + hang", run: { id: "r-p105-dm", bgList: [], bgTasks: 0 },
      brainDir, emit: () => {}, idleTimeoutMs: 400, activeBgPollMs: 80, keepAlive: false,
    });
    const dtDm = Date.now() - t0;
    assert.equal(rDm.ok, false);
    assert.match(String(rDm.error || ""), /timeout/i);
    assert.ok(dtDm < 1200, `IsDaemon 后台服务（含持续写日志）不得为假死续期，实际 ${dtDm}ms`);

    const t1 = Date.now();
    const rSlp = await runAcpTurn({
      bin: process.execPath, args: [mockSleepHang], cwd: tmp, env: process.env,
      prompt: "sleep hang", run: { id: "r-p105-slp", bgList: [], bgTasks: 0 },
      emit: () => {}, idleTimeoutMs: 350, activeBgPollMs: 100, keepAlive: false,
    });
    const dtSlp = Date.now() - t1;
    assert.equal(rSlp.ok, false);
    assert.match(String(rSlp.error || ""), /timeout/i);
    assert.ok(dtSlp < 2500, `0 CPU 休眠子进程至多宽限 1 窗后必须超时，实际 ${dtSlp}ms`);
  } finally {
    closeAllAcpClients();
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("P1-05(c): 真实活跃孙代理转录本推进与活跃 CPU 构建子进程均正常续期完成", { timeout: 20000 }, async () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-p105c-"));
  const brainDir = path.join(tmp, "brain");
  const sidGrand = "55555555-5555-4555-8555-555555555505";
  const subConv = "66666666-6666-4666-8666-666666666605";
  const leafConv = "77777777-7777-4777-8777-777777777705";
  const leafLog = writeTranscript(brainDir, leafConv, [
    { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${subConv} content=deep work` },
  ]);
  const subLog = writeTranscript(brainDir, subConv, [
    { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${sidGrand} content=orchestrate` },
    { source: "TOOL", type: "TOOL_RESPONSE", content: `Created the following subagent:\n{"conversationId":"${leafConv}","logAbsoluteUri":"file://${leafLog}"}` },
  ]);

  // 1) 活跃孙代理：父 prompt 静默 1300ms（> 3 × 350ms），期间孙代理持续写盘 -> 必须自动续期并成功结束
  const mockGrand = path.join(tmp, "mock-grand-active.mjs");
  fs.writeFileSync(mockGrand, `
import fs from "node:fs";
import readline from "node:readline";
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sidGrand)} } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/prompt") {
    const s = msg.params.sessionId;
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call", toolCallId: "ag-1", title: "invoke_subagent", rawInput: { Role: "Orch", TypeName: "research", Prompt: "go" } } } });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call_update", toolCallId: "ag-1", status: "completed", rawOutput: JSON.stringify({ conversationId: ${JSON.stringify(subConv)}, logAbsoluteUri: "file://" + ${JSON.stringify(subLog)} }) } } });
    let ticks = 0;
    const iv = setInterval(() => {
      ticks++;
      fs.appendFileSync(${JSON.stringify(leafLog)}, JSON.stringify({ source: "MODEL", type: "GENERIC", content: "step-" + ticks }) + "\\n");
      if (ticks >= 8) {
        clearInterval(iv);
        send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "grand-ok" } } } });
        send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
      }
    }, 160);
  }
});
`, { mode: 0o755 });

  // 2) 真实 CPU 活跃构建子进程：运行 ~1350ms（超过 3 × 320ms），持续消耗 CPU -> 跨多窗自动续期成功
  const mockBuild = path.join(tmp, "mock-cpu-build.mjs");
  fs.writeFileSync(mockBuild, `
import readline from "node:readline";
import { spawn } from "node:child_process";
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
let kid = null;
const cleanup = () => { try { kid?.kill("SIGKILL"); } catch {} process.exit(0); };
process.on("SIGTERM", cleanup);
const rl = readline.createInterface({ input: process.stdin });
rl.on("close", cleanup);
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: "88888888-8888-4888-8888-888888888805" } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/prompt") {
    const s = msg.params.sessionId;
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call", toolCallId: "bld-1", title: "run_command", rawInput: { CommandLine: "node build.js" } } } });
    kid = spawn(process.execPath, ["-e", "const end = Date.now() + 1350; let acc = 0; while (Date.now() < end) { for (let i = 0; i < 50000; i++) acc += Math.imul(i, 31); } if (acc === -1) console.log(acc);"], { stdio: "ignore" });
    kid.on("exit", () => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call_update", toolCallId: "bld-1", status: "completed", rawOutput: "built" } } });
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "build-ok" } } } });
      send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    });
  }
});
`, { mode: 0o755 });

  try {
    assert.ok(readSubtreeCpuTicks(process.pid) >= 0, "readSubtreeCpuTicks 应能读取当前进程树 CPU 滴答");

    const rGrand = await runAcpTurn({
      bin: process.execPath, args: [mockGrand], cwd: tmp, env: process.env,
      prompt: "wait grandchild", run: { id: "r-p105-grand", bgList: [], bgTasks: 0 },
      brainDir, emit: () => {}, idleTimeoutMs: 350, activeBgPollMs: 80, keepAlive: false,
    });
    assert.equal(rGrand.ok, true, `活跃孙代理应持续续期成功，实际 error=${rGrand.error}`);
    assert.equal(rGrand.resultText, "grand-ok");

    const rBuild = await runAcpTurn({
      bin: process.execPath, args: [mockBuild], cwd: tmp, env: process.env,
      prompt: "cpu build", run: { id: "r-p105-build", bgList: [], bgTasks: 0 },
      emit: () => {}, idleTimeoutMs: 320, activeBgPollMs: 100, keepAlive: false,
    });
    assert.equal(rBuild.ok, true, `真实 CPU 构建子进程应跨多窗续期成功，实际 error=${rBuild.error}`);
    assert.equal(rBuild.resultText, "build-ok");
  } finally {
    closeAllAcpClients();
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

// ── MUST-FIX #4 & MINOR #4: 2-tier 编排器等待孙代理回信不被抢跑误结 + 静默交付窗 + 报错 invoke_subagent 不死锁 ──
test("MUST-FIX #4 & MINOR #4: P->A->B->A->P 在 A 消化 B 回复前绝不判闲；子代理刚完工提供真实 quietMs 窗；报错 invoke_subagent 不死锁", () => {
  const brain = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-mf4-"));
  const rootP = "11111111-1111-4111-8111-111111111144";
  const agentA = "22222222-2222-4222-8222-222222222244";
  const grandB = "33333333-3333-4333-8333-333333333344";
  const agentA2 = "44444444-4444-4444-8444-444444444444";
  const grandB2 = "55555555-5555-4555-8555-555555555544";
  const agentA3 = "66666666-6666-4666-8666-666666666644";
  const agentA4 = "77777777-7777-4777-8777-777777777744";
  const t0 = Date.now() - 30_000;
  try {
    // 1) 2-tier orchestrator P -> A -> B -> A -> P:
    //    t=1s: A 派发 B 并落盘 DONE("Waiting for B")
    const logA = writeTranscript(brain, agentA, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: new Date(t0 + 500).toISOString(), content: `[Message] sender=${rootP} content=orchestrate` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(t0 + 900).toISOString(), tool_calls: [{ name: "invoke_subagent", args: { Role: "Worker B" } }] },
      { source: "TOOL", type: "TOOL_RESPONSE", created_at: new Date(t0 + 950).toISOString(), content: `Created the following subagent:\n{"conversationId":"${grandB}","logAbsoluteUri":"file://${path.join(brain, grandB, ".system_generated", "logs", "transcript.jsonl")}"}` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "Waiting for B", timestamp: new Date(t0 + 1000).toISOString(), tool_calls: [] },
    ]);
    fs.utimesSync(logA, new Date(t0 + 1000), new Date(t0 + 1000));

    //    t=10s: B 完工，向 A 发 send_message 并落盘 DONE
    const logB = writeTranscript(brain, grandB, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: new Date(t0 + 1100).toISOString(), content: `[Message] sender=${agentA} content=do task` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(t0 + 9950).toISOString(), tool_calls: [{ name: "send_message", args: { Recipient: agentA, Message: "B finished with results" } }] },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "Reported to A", timestamp: new Date(t0 + 10_000).toISOString(), tool_calls: [] },
    ]);
    fs.utimesSync(logB, new Date(t0 + 10_000), new Date(t0 + 10_000));

    assert.equal(scanSubagentChildConvs(logB, grandB, agentA).lastReplyToParentTs, t0 + 9950, "scanSubagentChildConvs 必须记录子代理发往父代理的最后时间戳");
    //    t=10.2s 以及 t=15s（A 尚未醒来消化 B 回复）：绝不可提前判闲！
    assert.equal(
      isSubagentTranscriptIdle(logA, rootP, null, { convId: agentA, now: t0 + 10_200, quietMs: 3000 }),
      false,
      "t=10.2s B 刚回复 A、A 尚未读取前绝不可提前关闭 A",
    );
    assert.equal(
      isSubagentTranscriptIdle(logA, rootP, null, { convId: agentA, now: t0 + 15_000, quietMs: 3000 }),
      false,
      "t=15s 即使距 B 完工已超 quietMs，只要 A 尚未消化 B 的回复就必须保持 false",
    );
    assert.equal(
      isSubagentTranscriptIdle(logA, rootP, new Set([agentA]), { convId: agentA, now: t0 + 15_000, quietMs: 3000 }),
      false,
      "即便 A 早先发过中间进度（命中 reportedConvs），B 在 A 末帧之后新发回信仍必须拦住防误结",
    );

    //    t=16s: A 被唤醒，读取 [Message] sender=B，向 P 发最终汇报并写 DONE -> 立刻收敛为 true
    fs.appendFileSync(logA, [
      JSON.stringify({ source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: new Date(t0 + 15_500).toISOString(), content: `[Message] sender=${grandB} content=B finished with results` }),
      JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(t0 + 15_900).toISOString(), tool_calls: [{ name: "send_message", args: { Recipient: rootP, Message: "Final report from A" } }] }),
      JSON.stringify({ source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "All done and reported to P", timestamp: new Date(t0 + 16_000).toISOString(), tool_calls: [] }),
    ].join("\n") + "\n");
    fs.utimesSync(logA, new Date(t0 + 16_000), new Date(t0 + 16_000));
    assert.equal(
      isSubagentTranscriptIdle(logA, rootP, null, { convId: agentA, now: t0 + 16_100, quietMs: 3000 }),
      true,
      "t=16s A 消化 B 回复并向 P 交卷后应正常收敛为 true",
    );

    // 2) 真实 quietMs 交付窗：B2 在 t=10s 完工并直报 P（未回信 A2），A2 停在 t=1s 时在 t=10.2s 仍获完整 3s 交付宽限窗
    const logA2 = writeTranscript(brain, agentA2, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: new Date(t0 + 500).toISOString(), content: `[Message] sender=${rootP} content=delegate` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(t0 + 900).toISOString(), tool_calls: [{ name: "invoke_subagent", args: { Role: "Worker B2" } }] },
      { source: "TOOL", type: "TOOL_RESPONSE", created_at: new Date(t0 + 950).toISOString(), content: `Created the following subagent:\n{"conversationId":"${grandB2}","logAbsoluteUri":"file:///b2"}` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "Delegated to B2", timestamp: new Date(t0 + 1000).toISOString(), tool_calls: [] },
    ]);
    writeTranscript(brain, grandB2, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", created_at: new Date(t0 + 1100).toISOString(), content: `[Message] sender=${agentA2} content=work` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", timestamp: new Date(t0 + 9950).toISOString(), tool_calls: [{ name: "send_message", args: { Recipient: rootP, Message: "Direct report to P" } }] },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "Done", timestamp: new Date(t0 + 10_000).toISOString(), tool_calls: [] },
    ]);
    assert.equal(
      isSubagentTranscriptIdle(logA2, rootP, null, { convId: agentA2, now: t0 + 10_200, quietMs: 3000 }),
      false,
      "B2 在 t=10s 刚完工时，不得用 A2 陈旧的 t=1s 时间戳 0ms 瞬关，必须给足 quietMs 交付窗",
    );
    assert.equal(
      isSubagentTranscriptIdle(logA2, rootP, null, { convId: agentA2, now: t0 + 13_500, quietMs: 3000 }),
      true,
      "经过 B2 完工后的真实 quietMs 交付窗（t=13.5s）后，A2 应安全收敛为 true",
    );

    // 3) MINOR #4：invoke_subagent 工具报错（TOOL_RESPONSE 无 conversationId）且 A3 已向父汇报 -> 不永久死锁
    const logA3 = writeTranscript(brain, agentA3, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${rootP} content=spawn` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ id: "inv-err-1", name: "invoke_subagent", args: { TypeName: "nonexistent", Prompt: "go" } }] },
      { source: "TOOL", type: "TOOL_RESPONSE", tool_call_id: "inv-err-1", is_error: true, content: "Error: unknown subagent type" },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "send_message", args: { Recipient: rootP, Message: "Spawn failed with tool error" } }] },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "已回报失败", timestamp: new Date(t0 + 10_000).toISOString(), tool_calls: [] },
    ]);
    assert.equal(
      isSubagentTranscriptIdle(logA3, rootP, null, { convId: agentA3, now: t0 + 16_000, quietMs: 3000 }),
      true,
      "MINOR #4：报错的 invoke_subagent 且已向父汇报不得因 turnInvokeCount > turnSpawnedAll.size 永久死锁",
    );

    // 对照：invoke_subagent 没有报错 TOOL_RESPONSE（尚未返回结果）时，即使先发过 send_message(P) 仍必须判 false
    const logA4 = writeTranscript(brain, agentA4, [
      { source: "SYSTEM", type: "SYSTEM_MESSAGE", content: `[Message] sender=${rootP} content=spawn` },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ name: "send_message", args: { Recipient: rootP, Message: "progress" } }] },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", tool_calls: [{ id: "inv-pend-1", name: "invoke_subagent", args: { TypeName: "research", Prompt: "go" } }] },
      { source: "MODEL", type: "PLANNER_RESPONSE", status: "DONE", content: "waiting", timestamp: new Date(t0 + 10_000).toISOString(), tool_calls: [] },
    ]);
    assert.equal(
      isSubagentTranscriptIdle(logA4, rootP, new Set([agentA4]), { convId: agentA4, now: t0 + 16_000, quietMs: 3000 }),
      false,
      "无报错 TOOL_RESPONSE 的未决 invoke_subagent 仍必须阻断判闲",
    );
  } finally {
    fs.rmSync(brain, { recursive: true, force: true });
  }
});

// ── MUST-FIX #5: 活跃子代理在跑 & 并发 [read_file, run_command] fork 竞态下绝不误将工作子进程升级为 daemon ──
test("MUST-FIX #5: 活跃 agent 子代理运行中及 read_file 完工遇并发 fork 竞态绝不把工作子进程误归入 daemonChildKeys", { timeout: 20000 }, async () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "hachineo-mf5-"));
  // 1) 轻量父子进程夹具：fakeAgy 生出一个存活子进程，验证 createTurnBgController 的 daemonChildKeys 精准守门
  const helperScript = path.join(tmp, "fake-agy-parent.mjs");
  fs.writeFileSync(helperScript, `
import { spawn } from "node:child_process";
const kid = spawn(process.execPath, ["-e", "setInterval(() => {}, 60000)"], { stdio: "ignore" });
process.stdout.write(String(kid.pid) + "\\n");
const cleanup = () => { try { kid.kill("SIGKILL"); } catch {} process.exit(0); };
process.on("SIGTERM", cleanup);
process.on("SIGINT", cleanup);
setInterval(() => {}, 60000);
`, { mode: 0o755 });

  let fakeAgy = null;
  let ctrl = null;
  try {
    fakeAgy = spawn(process.execPath, [helperScript], { stdio: ["ignore", "pipe", "ignore"] });
    const kidPid = await new Promise((resolve, reject) => {
      let buf = "";
      const timer = setTimeout(() => reject(new Error("fakeAgy kid spawn timeout")), 5000);
      fakeAgy.stdout.on("data", (d) => {
        buf += d.toString("utf8");
        const m = /^(\d+)\r?\n/.exec(buf);
        if (m) { clearTimeout(timer); resolve(Number(m[1])); }
      });
      fakeAgy.on("exit", (code) => { clearTimeout(timer); reject(new Error("fakeAgy exited early: " + code)); });
    });
    assert.ok(kidPid > 0);

    const makeCtx = () => {
      const ctx = {
        turnScope: "test-mf5",
        activeSessionId: "11111111-1111-4111-8111-111111111155",
        cwd: tmp, brainDir: tmp,
        client: { child: { pid: fakeAgy.pid }, closed: false },
        bgTasks: new Map(),
        retiredTaskIds: new Set(),
        knownChildKeys: new Set(),
        daemonChildKeys: new Set(),
        turnNudgedBgTasks: new Set(),
        subagentScanCursor: { offset: 0, discovered: new Map() },
        activeBgPollMs: 50,
        inflightStallWarnMs: 0,
        emit: () => {},
        onBgChange: () => {},
        state: {
          promptSent: true,
          tools: new Map(),
          acpAgents: new Map(),
          acpAgentsByConv: new Map(),
          acpAgentDirs: new Map(),
          reportedAgentConvs: new Set(),
          reportedFinishedTasks: new Map(),
        },
      };
      return ctx;
    };

    // (a1) bgTasks 中存在活跃 type: "agent" 子代理时，主代理完成任何工具（包括 MCP 工具）绝不晋升子进程到 daemonChildKeys
    const ctxAgBg = makeCtx();
    ctxAgBg.bgTasks.set("ag-sub-1", { id: "ag-sub-1", type: "agent", desc: "worker", startedAt: Date.now() });
    const mcpTool = { id: "t-mcp-1", name: "mcp__demo__ping", kind: "mcp", input: {}, output: "pong", done: true };
    ctxAgBg.state.tools.set(mcpTool.id, mcpTool);
    const ctrlAgBg = createTurnBgController(ctxAgBg);
    ctrlAgBg.createBgStateCallbacks().onToolSettled(mcpTool);
    assert.equal(ctxAgBg.daemonChildKeys.size, 0, "bgTasks 有活跃 type=agent 子代理时绝不可将子进程晋升为 daemon");

    // (a2) 即使 bgTasks 为空但 acpAgents 仍有 status==="running" 子代理，同样绝不晋升
    const ctxAgMap = makeCtx();
    ctxAgMap.state.acpAgents.set("ag-sub-2", { id: "ag-sub-2", status: "running", kind: "agent" });
    ctxAgMap.state.tools.set(mcpTool.id, mcpTool);
    const ctrlAgMap = createTurnBgController(ctxAgMap);
    ctrlAgMap.createBgStateCallbacks().onToolSettled(mcpTool);
    assert.equal(ctxAgMap.daemonChildKeys.size, 0, "acpAgents 有 running 子代理时绝不可将子进程晋升为 daemon");

    // (b1) 并发 [read_file, run_command] fork 竞态：read_file 完成时 run_command 已 fork 子进程但 tool_call 尚未到达
    const ctxRace = makeCtx();
    const readTool = { id: "t-read-1", name: "read_file", kind: "read", input: { Path: "/tmp/a" }, output: "ok", done: true };
    ctxRace.state.tools.set(readTool.id, readTool);
    ctrl = createTurnBgController(ctxRace);
    const cbsRace = ctrl.createBgStateCallbacks();
    cbsRace.onToolSettled(readTool);
    assert.equal(ctxRace.daemonChildKeys.size, 0, "read_file 等非 MCP 工具完工不得立刻将新 fork 子进程归入 daemonChildKeys");
    ctrl.startActiveBgWatch();
    await new Promise((r) => setTimeout(r, 220));
    assert.equal(ctxRace.daemonChildKeys.size, 0, "未满 2s 静默期时 pollActiveBg 也不得提前将并发 fork 子进程归入 daemonChildKeys");
    // 随后 run_command tool_call 到达（进入 pending）-> 继续保持 0 daemon
    ctxRace.state.tools.set("t-cmd-1", { id: "t-cmd-1", name: "run_command", kind: "execute", input: { CommandLine: "build" }, output: "", done: false });
    await new Promise((r) => setTimeout(r, 150));
    assert.equal(ctxRace.daemonChildKeys.size, 0, "并发 run_command 到达后其子进程必须保持非 daemon 状态");
    ctrl.clearActiveBgWatch();
    ctrl = null;

    // (c) 对照：无任何 pending 工具且无任何活跃 agent/shell/workflow 时，MCP 工具完工仍立即晋升懒启动 MCP 子进程
    const ctxMcpIdle = makeCtx();
    ctxMcpIdle.state.tools.set(mcpTool.id, mcpTool);
    const ctrlMcpIdle = createTurnBgController(ctxMcpIdle);
    ctrlMcpIdle.createBgStateCallbacks().onToolSettled(mcpTool);
    assert.ok([...ctxMcpIdle.daemonChildKeys].some((k) => k.startsWith(`${kidPid}:`)), "真正空闲时的 MCP 工具完工应晋升懒启动 MCP 子进程");

    // (b2) 端到端 runAcpTurn 验证：并发 [read_file, run_command] 在 read_file 完工前已 fork CPU 子进程，
    //      50ms 后才上报 run_command tool_call -> 不被误标 daemon，跨多窗续期成功！
    const mockParallel = path.join(tmp, "mock-parallel-fork-race.mjs");
    fs.writeFileSync(mockParallel, `
import readline from "node:readline";
import { spawn } from "node:child_process";
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
let kid = null;
const cleanup = () => { try { kid?.kill("SIGKILL"); } catch {} process.exit(0); };
process.on("SIGTERM", cleanup);
const rl = readline.createInterface({ input: process.stdin });
rl.on("close", cleanup);
rl.on("line", (line) => {
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: "22222222-2222-4222-8222-222222222255" } });
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/prompt") {
    const s = msg.params.sessionId;
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call", toolCallId: "rf-1", title: "read_file", kind: "read", rawInput: { Path: "/tmp/x" } } } });
    // 并发 run_command 的 OS 子进程先于 tool_call 通知完成 fork()
    kid = spawn(process.execPath, ["-e", "const end = Date.now() + 1350; let acc = 0; while (Date.now() < end) { for (let i = 0; i < 50000; i++) acc += Math.imul(i, 31); } if (acc === -1) console.log(acc);"], { stdio: "ignore" });
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call_update", toolCallId: "rf-1", status: "completed", rawOutput: "file content" } } });
    setTimeout(() => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call", toolCallId: "rc-1", title: "run_command", kind: "execute", rawInput: { CommandLine: "node build.js" } } } });
    }, 50);
    kid.on("exit", () => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "tool_call_update", toolCallId: "rc-1", status: "completed", rawOutput: "built" } } });
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: s, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "parallel-ok" } } } });
      send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    });
  }
});
`, { mode: 0o755 });
    const rPar = await runAcpTurn({
      bin: process.execPath, args: [mockParallel], cwd: tmp, env: process.env,
      prompt: "parallel read + build", run: { id: "r-mf5-par", bgList: [], bgTasks: 0 },
      emit: () => {}, idleTimeoutMs: 320, activeBgPollMs: 80, keepAlive: false,
    });
    assert.equal(rPar.ok, true, `并发 [read_file, run_command] fork 竞态下不得误标 daemon 导致假超时，实际 error=${rPar.error}`);
    assert.equal(rPar.resultText, "parallel-ok");
  } finally {
    ctrl?.clearActiveBgWatch();
    try { fakeAgy?.kill("SIGTERM"); } catch { /* 子进程可能已退出 */ }
    closeAllAcpClients();
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
