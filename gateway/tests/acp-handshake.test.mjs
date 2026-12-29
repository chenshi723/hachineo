// R-70 回归：冷启动握手独立模块、等锁提前取消与锁覆盖、load 重放屏障、拒切模型、effort 重试与受限模式 fail-closed
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG } from "../gw/config.mjs";
import { runAcpTurn, closeAllAcpClients, withAgySettingsLock } from "../gw/acp.mjs";
import { ACP_POOL, closeAcpSession } from "../gw/acp-pool.mjs";
import {
  coldStartAcpSession,
  isAcpTransportOrUpstreamErr,
  negotiateAcpSessionConfig,
  validateAcpModelSelection,
} from "../gw/acp-handshake.mjs";
import { settleAcpTurn } from "../gw/run-settle.mjs";
import { RUNS } from "../gw/runs.mjs";
import { INTERRUPTED, QUEUE, abortRun, endRun, holdLane, registerRunSlot, setInterrupted, snapshot } from "../gw/queue.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const tmpRoot = fs.mkdtempSync(path.join(CFG.workspace, "acp-handshake-"));
after(() => {
  closeAllAcpClients();
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

function writeMockScript(name, body) {
  const file = path.join(tmpRoot, name);
  fs.writeFileSync(file, `#!${process.execPath}\n${body}`, { mode: 0o755 });
  return file;
}

test("R-70 等锁取消：等待 withAgySettingsLock 期间取消立即返回且绝不破坏前任锁覆盖与后续排队", async () => {
  const sidB = `hs-lock-b-${crypto.randomUUID()}`;
  const order = [];
  let releaseA;
  const lockAHeld = new Promise((r) => { releaseA = r; });
  let aEntered;
  const aEnteredP = new Promise((r) => { aEntered = r; });

  // 任务 A 占住全局 AGY_SETTINGS_LOCK
  const taskA = withAgySettingsLock(async () => {
    order.push("A:enter");
    aEntered();
    await lockAHeld;
    order.push("A:leave");
    return "A-ok";
  });
  await aEnteredP;

  // 任务 B 进入 runAcpTurn 冷启等待 AGY_SETTINGS_LOCK
  let bSyncCalls = 0;
  let bSpawnCalls = 0;
  const scriptB = writeMockScript("mock-should-not-spawn.cjs", `
const fs = require("node:fs");
fs.writeFileSync(${JSON.stringify(path.join(tmpRoot, "b-spawned.flag"))}, "1");
process.exit(0);
`);
  const runB = { id: "r-hs-lock-b", bgList: [], bgTasks: 0 };
  const tStart = Date.now();
  const taskB = runAcpTurn({
    bin: process.execPath,
    args: [scriptB],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sidB,
    prompt: "会被等锁取消",
    syncSettings: async () => { bSyncCalls++; },
    run: runB,
    keepAlive: false,
    emit: () => {},
  });

  // 任务 C 排在任务 B 之后等待同一把启动锁
  let cEntered = false;
  const taskC = withAgySettingsLock(async () => {
    cEntered = true;
    order.push("C:enter");
    return "C-ok";
  });

  // 等待微任务让 B 挂上 runB.cancelAcp 并排入锁队列
  await new Promise((r) => setTimeout(r, 25));
  assert.equal(cEntered, false, "A 未放锁时 C 绝不可抢先进入");

  // 在 A 仍持有锁期间取消 B：B 必须立刻返回，不等 A 放锁
  runB.aborted = true;
  runB.cancelAcp?.();
  const resB = await taskB;
  const dtB = Date.now() - tStart;

  assert.equal(resB.ok, false);
  assert.match(String(resB.error || ""), /aborted before spawn/i);
  assert.ok(dtB < 1000, `等锁取消应立即返回，不应等待前任持锁结束，实际 ${dtB}ms`);
  assert.equal(bSyncCalls, 0, "等锁取消不得执行 syncSettings");
  assert.equal(fs.existsSync(path.join(tmpRoot, "b-spawned.flag")), false, "等锁取消不得派生子进程");
  assert.equal(bSpawnCalls, 0);
  assert.equal(cEntered, false, "B 提前取消后，A 仍未放锁，C 必须继续等待 A 完成");

  // 释放 A 后，C 才应按顺序获得锁并完成
  releaseA();
  assert.equal(await taskA, "A-ok");
  assert.equal(await taskC, "C-ok");
  assert.deepEqual(order, ["A:enter", "A:leave", "C:enter"], "锁链顺序必须严格保序无断裂");
});

test("R-70 load 回放屏障：session/load 后迟到重放被隔离且屏障内取消立即中止", async () => {
  // 1. 隔离单测：虚拟时钟验证至少 600ms + 200ms 静默期顺延，且重放期间取消立即中止
  let fakeNow = 1000;
  let lastReplay = 0;
  const sleeps = [];
  const resWait = await negotiateAcpSessionConfig({
    client: { request: async () => ({}) },
    sessionId: "sess-load-clock",
    usedLoad: true,
    wantServerMode: "",
    isAborted: () => false,
    applyMode: async () => true,
    getReplaySeenAt: () => lastReplay,
    now: () => fakeNow,
    sleep: async (ms) => {
      sleeps.push(ms);
      fakeNow += ms;
      // 第 480ms 收到一条迟到重放，应把放行时间顺延至 480 + 200 = 680ms 以后
      if (fakeNow === 1480) lastReplay = fakeNow;
    },
  });
  assert.equal(resWait.modelApplied, null);
  assert.ok(fakeNow - 1000 >= 680, `存在 480ms 迟到重放时应顺延至少到 680ms，实际 ${fakeNow - 1000}ms`);
  assert.ok(sleeps.length > 0);

  // 2. 屏障期间被取消：立刻抛出 aborted，不等满 600ms
  let aborted = false;
  let fakeNow2 = 2000;
  await assert.rejects(
    () => negotiateAcpSessionConfig({
      client: { request: async () => ({}) },
      sessionId: "sess-load-abort",
      usedLoad: true,
      wantServerMode: "",
      isAborted: () => aborted,
      applyMode: async () => true,
      getReplaySeenAt: () => 0,
      now: () => fakeNow2,
      sleep: async (ms) => {
        fakeNow2 += ms;
        aborted = true;
      },
    }),
    /aborted/,
  );
  assert.ok(fakeNow2 - 2000 < 200, "重放屏障中取消应立即中止");

  // 3. 端到端 mock：session/load 后 300ms 才到的历史重放不得混入本轮正文
  const sid = `hs-load-${crypto.randomUUID()}`;
  const script = writeMockScript("mock-load-replay.cjs", `
const readline = require("node:readline");
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true } } });
  }
  if (msg.method === "session/load") {
    send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: msg.params.sessionId, models: { currentModelId: "gemini-4-neon" } } });
    setTimeout(() => {
      send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: msg.params.sessionId, update: { sessionUpdate: "agent_message", messageId: "old-1", content: { type: "text", text: "历史重放噪音" } } } });
    }, 280);
    return;
  }
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") {
    return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  }
  if (msg.method === "session/prompt") {
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: msg.params.sessionId, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "干净本轮正文" } } } });
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`);

  const r = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sid,
    prompt: "继续会话",
    run: { id: "r-hs-load", bgList: [], bgTasks: 0 },
    keepAlive: false,
    emit: () => {},
  });
  assert.equal(r.ok, true, r.error || "");
  assert.equal(r.resultText, "干净本轮正文");
});

test("R-70 拒切模型：清单不含所选模型在 init 前失败；set_config_option 一般拒绝发 note 且不记入池", async () => {
  // 1. 明确声明可用列表不含目标模型：validateAcpModelSelection 抛错，在 init 前阻断
  assert.throws(
    () => validateAcpModelSelection({
      model: "nonexistent-model",
      sessModels: { currentModelId: "gemini-4-neon", availableModels: [{ modelId: "gemini-4-neon" }] },
    }),
    /agent 不提供模型 nonexistent-model/,
  );

  // 2. 端到端验证：清单不含目标模型时，不发 init、不发 prompt
  const sid1 = `hs-reject-list-${crypto.randomUUID()}`;
  const log1 = path.join(tmpRoot, "reject-list.log");
  fs.writeFileSync(log1, "");
  const script1 = writeMockScript("mock-model-list.cjs", `
const fs = require("node:fs");
const readline = require("node:readline");
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  fs.appendFileSync(${JSON.stringify(log1)}, (msg.method || "") + "\\n");
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: {} } });
  if (msg.method === "session/new") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid1)}, models: { currentModelId: "gemini-3.8-flash", availableModels: [{ modelId: "gemini-3.8-flash" }] } } });
  }
  if (msg.method === "session/prompt") return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
});
`);
  const evs1 = [];
  const r1 = await runAcpTurn({
    bin: process.execPath,
    args: [script1],
    cwd: tmpRoot,
    env: { ...process.env },
    prompt: "切不存在的模型",
    model: "gemini-4-neon",
    run: { id: "r-hs-m1", bgList: [], bgTasks: 0 },
    keepAlive: false,
    emit: (e) => evs1.push(e),
  });
  assert.equal(r1.ok, false);
  assert.match(String(r1.error || ""), /agent 不提供模型 gemini-4-neon/);
  assert.equal(evs1.some((e) => e.type === "init"), false, "模型不在清单里时必须在 emit(init) 之前失败");
  assert.equal(fs.readFileSync(log1, "utf8").includes("session/prompt"), false);

  // 3. 端到端验证：agent 拒绝 set_config_option(model)（非缺配置错误）发 note 且不记为已生效，下轮会重试
  const sid2 = `hs-reject-rpc-${crypto.randomUUID()}`;
  const log2 = path.join(tmpRoot, "reject-rpc.log");
  fs.writeFileSync(log2, "");
  const script2 = writeMockScript("mock-model-reject-rpc.cjs", `
const fs = require("node:fs");
const readline = require("node:readline");
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
let calls = 0;
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  if (msg.method === "session/resume" || msg.method === "session/new") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid2)}, models: { currentModelId: "gemini-3.8-flash" } } });
  }
  if (msg.method === "session/set_mode") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/set_config_option" && msg.params.configId === "model") {
    calls++;
    fs.appendFileSync(${JSON.stringify(log2)}, "model-try-" + calls + "\\n");
    if (calls === 1) return send({ jsonrpc: "2.0", id: msg.id, error: { code: -32602, message: "policy rejected" } });
    return send({ jsonrpc: "2.0", id: msg.id, result: { configOptions: [{ id: "model", currentValue: msg.params.value, options: [{ value: msg.params.value }] }] } });
  }
  if (msg.method === "session/prompt") {
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid2)}, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "ok" } } } });
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`);
  const evs2 = [];
  const r2a = await runAcpTurn({
    bin: process.execPath,
    args: [script2],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sid2,
    prompt: "首轮拒切模型",
    model: "gemini-4-neon",
    run: { id: "r-hs-m2a", bgList: [], bgTasks: 0 },
    keepAlive: true,
    emit: (e) => evs2.push(e),
  });
  assert.equal(r2a.ok, true, r2a.error || "");
  assert.ok(evs2.some((e) => e.type === "note" && e.key === "acp-model-rejected"));
  assert.notEqual(ACP_POOL.get(sid2)?.model, "gemini-4-neon", "被拒的模型不得记为池中已生效");

  const r2b = await runAcpTurn({
    bin: process.execPath,
    args: [script2],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sid2,
    prompt: "次轮重试切模型",
    model: "gemini-4-neon",
    run: { id: "r-hs-m2b", bgList: [], bgTasks: 0 },
    keepAlive: true,
    emit: () => {},
  });
  assert.equal(r2b.ok, true, r2b.error || "");
  assert.equal(r2b.reused, true);
  assert.equal(ACP_POOL.get(sid2)?.model, "gemini-4-neon", "次轮重试成功后应记为已生效");
  assert.deepEqual(fs.readFileSync(log2, "utf8").trim().split("\n"), ["model-try-1", "model-try-2"]);
  closeAcpSession(sid2, { immediate: true });
});

test("R-70 effort 重试：首轮被拒不记确认值、次轮复用自动重发、确认后第三轮不再重发", async () => {
  const sid = `hs-effort-${crypto.randomUUID()}`;
  const logFile = path.join(tmpRoot, "effort-retry.log");
  fs.writeFileSync(logFile, "");

  const script = writeMockScript("mock-effort-retry.cjs", `
const fs = require("node:fs");
const readline = require("node:readline");
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
let effCalls = 0;
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  if (msg.method === "session/resume" || msg.method === "session/new") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid)}, models: { currentModelId: "gemini-4-neon" } } });
  }
  if (msg.method === "session/set_mode") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  if (msg.method === "session/set_config_option") {
    if (msg.params.configId === "model") return send({ jsonrpc: "2.0", id: msg.id, result: {} });
    if (msg.params.configId === "thought_level") {
      effCalls++;
      fs.appendFileSync(${JSON.stringify(logFile)}, "effort-" + effCalls + "=" + msg.params.value + "\\n");
      if (effCalls === 1) {
        return send({ jsonrpc: "2.0", id: msg.id, error: { code: -32000, message: "transient busy" } });
      }
      return send({
        jsonrpc: "2.0",
        id: msg.id,
        result: {
          configOptions: [{ id: "thought_level", currentValue: msg.params.value, options: [{ value: "high" }, { value: "xhigh" }] }],
        },
      });
    }
  }
  if (msg.method === "session/prompt") {
    send({ jsonrpc: "2.0", method: "session/update", params: { sessionId: ${JSON.stringify(sid)}, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "ok" } } } });
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`);

  const evs1 = [];
  const r1 = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sid,
    prompt: "r1",
    model: "gemini-4-neon",
    effort: "xhigh",
    run: { id: "r-hs-e1", bgList: [], bgTasks: 0 },
    keepAlive: true,
    emit: (e) => evs1.push(e),
  });
  assert.equal(r1.ok, true, r1.error || "");
  assert.ok(evs1.some((e) => e.type === "note" && e.key === "acp-effort-rejected"));
  assert.equal(ACP_POOL.get(sid)?.effort, null, "effort 被拒时池里不得记为已生效");

  const r2 = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sid,
    prompt: "r2",
    model: "gemini-4-neon",
    effort: "xhigh",
    run: { id: "r-hs-e2", bgList: [], bgTasks: 0 },
    keepAlive: true,
    emit: () => {},
  });
  assert.equal(r2.ok, true, r2.error || "");
  assert.equal(r2.reused, true);
  assert.equal(ACP_POOL.get(sid)?.effort, "xhigh", "次轮确认后池里应记录确认生效值");

  const r3 = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sid,
    prompt: "r3",
    model: "gemini-4-neon",
    effort: "xhigh",
    run: { id: "r-hs-e3", bgList: [], bgTasks: 0 },
    keepAlive: true,
    emit: () => {},
  });
  assert.equal(r3.ok, true, r3.error || "");
  assert.equal(r3.reused, true);
  assert.deepEqual(
    fs.readFileSync(logFile, "utf8").trim().split("\n"),
    ["effort-1=xhigh", "effort-2=xhigh"],
    "首轮被拒后次轮重试成功，第三轮已确认生效不再重复下发",
  );
  closeAcpSession(sid, { immediate: true });
});

test("R-70 握手不持回合写权：spawn 后同步交还提前取消句柄，受限模式切模失败 fail-closed", async () => {
  // 1. coldStartAcpSession 在 initialize 发出前即同步回调 onClientCreated，允许外部立即取消
  let registeredClient = null;
  let initAborted = false;
  let rejectInit = null;
  const fakeClient = {
    closed: false,
    child: null,
    close() {
      this.closed = true;
      rejectInit?.(new Error("ACP client closed"));
    },
    request(method) {
      if (method === "initialize") {
        assert.equal(registeredClient, fakeClient, "发出 initialize 之前必须已同步登记 client 供提前取消");
        return new Promise((_, reject) => {
          rejectInit = reject;
          queueMicrotask(() => {
            initAborted = true;
            registeredClient.close();
          });
        });
      }
      return Promise.resolve({});
    },
  };

  await assert.rejects(
    () => coldStartAcpSession({
      bin: "fake-agy",
      args: ["acp"],
      cwd: tmpRoot,
      env: {},
      isDefaultAgyArgs: true,
      isAborted: () => initAborted,
      makeHandlers: () => ({}),
      createClient: () => fakeClient,
      onClientCreated: ({ client }) => { registeredClient = client; },
    }),
    /ACP client closed/,
  );
  assert.equal(fakeClient.closed, true);

  // 2. restrictMode 切模式失败：调用 onRestrictModeFail 并 fail-closed 抛错
  let destroyed = false;
  await assert.rejects(
    () => negotiateAcpSessionConfig({
      client: { request: async () => ({}) },
      sessionId: "sess-restrict-fail",
      wantServerMode: "default",
      effectivePermMode: "acceptEdits",
      restrictMode: true,
      applyMode: async () => false,
      onRestrictModeFail: () => { destroyed = true; },
    }),
    /failed to restrict server permission mode for disallowedTools/,
  );
  assert.equal(destroyed, true, "受限模式收紧失败必须触发 fail-closed 销毁回调");
});

test("session/resume 超时、进程断开或主动取消时快速失败且不串联 session/load（正常 RPC 拒绝仍回落）", async () => {
  const initCaps = {
    protocolVersion: 1,
    agentCapabilities: { loadSession: true, sessionCapabilities: { resume: {}, load: {} } },
  };

  // 1. ETIMEDOUT：不得再在同一卡死进程上串联 session/load，并保留 ETIMEDOUT code
  const calls1 = [];
  const fakeTimeoutClient = {
    closed: false,
    child: { pid: 1001, once() {} },
    request(method) {
      calls1.push(method);
      if (method === "initialize") return Promise.resolve(initCaps);
      if (method === "session/resume") {
        return Promise.reject(Object.assign(new Error("ACP request timeout: session/resume"), { code: "ETIMEDOUT" }));
      }
      return Promise.resolve({ sessionId: "should-not-load" });
    },
  };
  await assert.rejects(
    () => coldStartAcpSession({
      bin: "fake-agy", args: ["acp"], cwd: tmpRoot, env: {},
      requestedSessionId: "sess-resume-timeout",
      resumeTimeoutMs: 50, loadTimeoutMs: 5000,
      makeHandlers: () => ({}), createClient: () => fakeTimeoutClient,
    }),
    (err) => err?.code === "ETIMEDOUT" && /ACP request timeout: session\/resume/.test(err.message),
  );
  assert.deepEqual(calls1, ["initialize", "session/resume"], "session/resume 超时后绝不可再调用 session/load");

  // 2. 进程已关闭（client.closed=true）：不得再调 session/load 覆盖真实退出原因
  const calls2 = [];
  const fakeDeadClient = {
    closed: false,
    child: { pid: 1002, once() {} },
    request(method) {
      calls2.push(method);
      if (method === "initialize") return Promise.resolve(initCaps);
      if (method === "session/resume") {
        this.closed = true;
        return Promise.reject(new Error("agy acp exited with code 1"));
      }
      return Promise.reject(new Error("ACP process already closed"));
    },
  };
  await assert.rejects(
    () => coldStartAcpSession({
      bin: "fake-agy", args: ["acp"], cwd: tmpRoot, env: {},
      requestedSessionId: "sess-resume-dead",
      makeHandlers: () => ({}), createClient: () => fakeDeadClient,
    }),
    /agy acp exited with code 1/,
  );
  assert.deepEqual(calls2, ["initialize", "session/resume"], "进程断开时不得再用 session/load 覆盖原报错");

  // 3. 用户主动取消（isAborted=true）：立刻抛 aborted，不调 session/load
  const calls3 = [];
  let aborted3 = false;
  const fakeAbortClient = {
    closed: false,
    child: { pid: 1003, once() {} },
    request(method) {
      calls3.push(method);
      if (method === "initialize") return Promise.resolve(initCaps);
      if (method === "session/resume") {
        aborted3 = true;
        this.closed = true;
        return Promise.reject(new Error("ACP client closed"));
      }
      return Promise.resolve({ sessionId: "should-not-load" });
    },
  };
  await assert.rejects(
    () => coldStartAcpSession({
      bin: "fake-agy", args: ["acp"], cwd: tmpRoot, env: {},
      requestedSessionId: "sess-resume-abort",
      isAborted: () => aborted3,
      makeHandlers: () => ({}), createClient: () => fakeAbortClient,
    }),
    /^Error: aborted$/,
  );
  assert.deepEqual(calls3, ["initialize", "session/resume"], "主动取消后不得再调 session/load");

  // 4. 正常 JSON-RPC 报错（未超时、进程未断、未取消）：仍正常回落到 session/load
  const calls4 = [];
  const fakeFallbackClient = {
    closed: false,
    child: { pid: 1004, once() {} },
    request(method) {
      calls4.push(method);
      if (method === "initialize") return Promise.resolve(initCaps);
      if (method === "session/resume") return Promise.reject(Object.assign(new Error("method rejected"), { code: -32000 }));
      if (method === "session/load") return Promise.resolve({ sessionId: "sess-resume-fallback", models: { currentModelId: "gemini-4-neon" } });
      return Promise.resolve({});
    },
  };
  const okRes = await coldStartAcpSession({
    bin: "fake-agy", args: ["acp"], cwd: tmpRoot, env: {},
    requestedSessionId: "sess-resume-fallback",
    makeHandlers: () => ({}), createClient: () => fakeFallbackClient,
  });
  assert.equal(okRes.usedLoad, true);
  assert.equal(okRes.activeSessionId, "sess-resume-fallback");
  assert.deepEqual(calls4, ["initialize", "session/resume", "session/load"]);
});

test("session/resume 上游网络/TLS/503 RPC 错误快速失败不串联 90s session/load，普通 RPC 错误（含 sess-503 名称）仍回落", async () => {
  const initCaps = {
    protocolVersion: 1,
    agentCapabilities: { loadSession: true, sessionCapabilities: { resume: {}, load: {} } },
  };
  const fastFailSamples = [
    Object.assign(new Error("Post https://cloudcode-pa.googleapis.com: net/http: TLS handshake timeout"), { code: -32603 }),
    Object.assign(new Error("context deadline exceeded"), { code: -32603 }),
    Object.assign(new Error("read tcp 10.0.0.2:51234->142.250.0.1:443: connection reset by peer"), { code: -32000 }),
    Object.assign(new Error("unexpected EOF"), { code: -32603 }),
    Object.assign(new Error("dial tcp 142.250.0.1:443: connect: network is unreachable"), { code: -32603 }),
    Object.assign(new Error("loadCodeAssist failed: googleapi: Error 503: Service Unavailable"), { code: -32603 }),
    Object.assign(new Error("upstream HTTP 502 from proxy"), { code: -32603 }),
    Object.assign(new Error("upstream status code: 504"), { code: -32603 }),
    Object.assign(new Error("upstream transport failed"), { code: "ECONNRESET" }),
    Object.assign(new Error("connect failed"), { code: "ECONNREFUSED" }),
    Object.assign(new Error("route missing"), { code: "ENETUNREACH" }),
  ];

  for (const err of fastFailSamples) {
    assert.equal(isAcpTransportOrUpstreamErr(err), true, `应识别为上游网络/传输错误: ${err.message}`);
    const calls = [];
    const client = {
      closed: false,
      child: { pid: 1100, once() {} },
      request(method) {
        calls.push(method);
        if (method === "initialize") return Promise.resolve(initCaps);
        if (method === "session/resume") return Promise.reject(err);
        return Promise.resolve({ sessionId: "should-not-load" });
      },
    };
    await assert.rejects(
      () => coldStartAcpSession({
        bin: "fake-agy", args: ["acp"], cwd: tmpRoot, env: {},
        requestedSessionId: "sess-net-err",
        makeHandlers: () => ({}), createClient: () => client,
      }),
      /无法恢复原会话/,
    );
    assert.deepEqual(calls, ["initialize", "session/resume"], `网络错误「${err.message}」不得再串联 session/load`);
  }

  // 非网络 RPC 错误（含会话名/普通数字 502/503/504）不得误判为网络错，必须继续回落 session/load
  const nonNetErrs = [
    Object.assign(new Error("Method not found"), { code: -32601 }),
    Object.assign(new Error("session sess-503-abc not found in memory"), { code: -32000 }),
    Object.assign(new Error("syntax error at line 502"), { code: -32000 }),
    Object.assign(new Error("truncated 503 bytes in payload"), { code: -32000 }),
    Object.assign(new Error("step 504 failed validation"), { code: -32000 }),
  ];
  for (const err of nonNetErrs) {
    assert.equal(isAcpTransportOrUpstreamErr(err), false, `普通 RPC 错误不得误判: ${err.message}`);
    const calls = [];
    const client = {
      closed: false,
      child: { pid: 1101, once() {} },
      request(method) {
        calls.push(method);
        if (method === "initialize") return Promise.resolve(initCaps);
        if (method === "session/resume") return Promise.reject(err);
        if (method === "session/load") return Promise.resolve({ sessionId: "sess-fallback-ok" });
        return Promise.resolve({});
      },
    };
    const out = await coldStartAcpSession({
      bin: "fake-agy", args: ["acp"], cwd: tmpRoot, env: {},
      requestedSessionId: "sess-fallback-ok",
      makeHandlers: () => ({}), createClient: () => client,
    });
    assert.equal(out.usedLoad, true);
    assert.deepEqual(calls, ["initialize", "session/resume", "session/load"]);
  }
});

test("AGY_SETTINGS_LOCK 缩界：单会话卡在慢网络 session/resume 时不阻塞无关并发会话冷启，sync+initialize 仍严格互斥", async () => {
  const initCaps = {
    protocolVersion: 1,
    agentCapabilities: { sessionCapabilities: { resume: {} } },
  };
  let releaseResumeA;
  const resumeAHeld = new Promise((r) => { releaseResumeA = r; });
  let resumeAStarted;
  const resumeAStartedP = new Promise((r) => { resumeAStarted = r; });
  const events = [];

  const clientA = {
    closed: false,
    child: { pid: 1201, once() {} },
    request(method) {
      events.push("A:" + method);
      if (method === "initialize") return new Promise((r) => setTimeout(() => r(initCaps), 30));
      if (method === "session/resume") {
        resumeAStarted();
        return resumeAHeld.then(() => ({ sessionId: "sess-slow-a" }));
      }
      return Promise.resolve({});
    },
  };
  const clientB = {
    closed: false,
    child: { pid: 1202, once() {} },
    request(method) {
      events.push("B:" + method);
      if (method === "initialize") return Promise.resolve(initCaps);
      if (method === "session/new") return Promise.resolve({ sessionId: "sess-fast-b" });
      return Promise.resolve({});
    },
  };

  const pA = coldStartAcpSession({
    bin: "fake-agy", args: ["acp"], cwd: tmpRoot, env: {},
    requestedSessionId: "sess-slow-a",
    syncSettings: async () => { events.push("A:sync"); },
    makeHandlers: () => ({}), createClient: () => clientA,
  });

  // 等 A 进入慢网络 session/resume（此时 A 已完成 sync + initialize）
  await resumeAStartedP;

  // B 在 A 仍卡在 session/resume 期间发起冷启（带 syncSettings）：必须立刻完成，不等 A
  const tB0 = Date.now();
  const resB = await coldStartAcpSession({
    bin: "fake-agy", args: ["acp"], cwd: tmpRoot, env: {},
    requestedSessionId: null,
    syncSettings: async () => { events.push("B:sync"); },
    makeHandlers: () => ({}), createClient: () => clientB,
  });
  const dtB = Date.now() - tB0;
  assert.equal(resB.activeSessionId, "sess-fast-b");
  assert.ok(dtB < 500, `A 卡在 session/resume 时 B 不得被锁阻塞，实际耗时 ${dtB}ms`);

  releaseResumeA();
  const resA = await pA;
  assert.equal(resA.activeSessionId, "sess-slow-a");
  assert.ok(events.indexOf("A:sync") < events.indexOf("A:initialize"));
  assert.ok(events.indexOf("A:initialize") < events.indexOf("B:sync"));
  assert.ok(events.indexOf("B:sync") < events.indexOf("B:initialize"));
});

test("握手/pre-prompt 阶段失败保留用户消息到 INTERRUPTED（unstarted=true 触发重发卡）并挂起同车道排队消息，绝不吞消息", async () => {
  setInterrupted([]);
  QUEUE.length = 0;

  // 1. 端到端 mock：session/resume 报 TLS handshake timeout，在 promptSent 之前失败
  const sid = `hs-swallow-${crypto.randomUUID()}`;
  const failScript = writeMockScript("mock-resume-tls-fail.cjs", `
const readline = require("node:readline");
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { loadSession: true, sessionCapabilities: { resume: {}, load: {} } } } });
  }
  if (msg.method === "session/resume") {
    return send({ jsonrpc: "2.0", id: msg.id, error: { code: -32603, message: "TLS handshake timeout" } });
  }
});
`);

  const run = {
    id: `r-swallow-${Date.now()}`,
    text: "请帮我检查这段网络恢复逻辑不要丢消息",
    sessionId: sid,
    startedAt: Date.now(),
    aborted: false,
    ended: false,
    bgList: [],
    bgTasks: 0,
    req: { projectId: "proj-1", pin: { provider: "agy", model: "gemini-4-neon" } },
    log: [],
  };
  registerRunSlot(run, { id: run.id, sessionId: sid });
  // 同车道排入一条后续消息，验证握手失败时会被挂起而非抢跑
  const followQ = { id: "q-follow-1", sessionId: sid, lane: "s:" + sid, message: "第二条排队消息", held: false };
  QUEUE.push(followQ);

  const acpRes = await runAcpTurn({
    bin: process.execPath,
    args: [failScript],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sid,
    prompt: run.text,
    run,
    keepAlive: false,
    emit: () => {},
  });
  assert.equal(acpRes.ok, false);
  assert.equal(acpRes.promptSent, false, "握手阶段失败必须明确回报 promptSent=false");

  await settleAcpTurn({
    run,
    item: { id: run.id, sessionId: sid, projectId: "proj-1" },
    acpRes,
    P: { id: "agy", protocol: "acp" },
    model: "gemini-4-neon",
    effort: "",
    cwd: tmpRoot,
    permMode: "default",
    message: run.text,
    isSlashCmd: false,
    hasIntegNote: false,
    tBoot: run.startedAt,
    hadAcpSid: true,
    sfile: () => null,
    settleTurnUsage: async () => {},
    noteAcpInit: () => {},
    emit: () => {},
    autoTitle: () => {},
    port: {
      runTag: () => "[test]",
      clearInterrupted: () => true,
      getInterrupted: () => INTERRUPTED,
      setInterrupted,
      holdLane,
      endRun,
      idleArm: () => {},
      enqueue: () => {},
    },
    deps: {
      sealSessionAsync: async () => {},
      releaseAcpIdleGate: () => {},
    },
  });

  assert.equal(RUNS.has(run.id), false, "endRun 后 RUNS 已释放");
  assert.equal(followQ.held, true, "同车道后续排队消息应挂起，避免乱序抢跑");
  const snap = snapshot();
  const savedIntr = snap.interrupted.find((e) => e.id === run.id);
  assert.ok(savedIntr, "pre-prompt 握手失败必须将用户消息保存到 INTERRUPTED 以显示重发卡");
  assert.equal(savedIntr.sessionId, sid);
  assert.equal(savedIntr.text, run.text);
  assert.equal(savedIntr.unstarted, true);
  assert.equal(savedIntr.why, "unstarted");
  assert.deepEqual(savedIntr.req, run.req);

  // 2. 负例：/compact 或 auto/peer 轮次失败不得生成用户重发卡
  setInterrupted([]);
  QUEUE.length = 0;
  const runAuto = { id: "r-auto-fail", text: "/compact", sessionId: sid, auto: "autocompact", startedAt: Date.now(), aborted: false, ended: false, log: [] };
  registerRunSlot(runAuto, { id: runAuto.id, sessionId: sid });
  await settleAcpTurn({
    run: runAuto,
    item: { id: runAuto.id, sessionId: sid },
    acpRes: { ok: false, promptSent: false, sessionId: sid, error: "TLS handshake timeout" },
    P: { id: "agy", protocol: "acp" },
    model: "gemini-4-neon",
    effort: "",
    cwd: tmpRoot,
    permMode: "default",
    message: "/compact",
    isSlashCmd: true,
    hasIntegNote: false,
    tBoot: runAuto.startedAt,
    hadAcpSid: true,
    sfile: () => null,
    settleTurnUsage: async () => {},
    noteAcpInit: () => {},
    emit: () => {},
    autoTitle: () => {},
    port: {
      runTag: () => "[test]",
      clearInterrupted: () => true,
      getInterrupted: () => INTERRUPTED,
      setInterrupted,
      holdLane,
      endRun,
      idleArm: () => {},
      enqueue: () => {},
    },
    deps: { sealSessionAsync: async () => {}, releaseAcpIdleGate: () => {} },
  });
  assert.equal(INTERRUPTED.length, 0, "自动压缩/内部轮次失败不得生成用户重发卡");

  // 3. 新建会话（hadAcpSid=false 且无落盘 transcript）即使 session/new 返回了幽灵 sessionId，
  //    在 promptSent 前失败仍须记 sessionId=null，确保新对话页（curSid=""）可见重发卡并恢复 req
  setInterrupted([]);
  QUEUE.length = 0;
  const ghostSid = `hs-ghost-${crypto.randomUUID()}`;
  const runNew = {
    id: `r-new-ghost-${Date.now()}`,
    text: "全新对话里还没发出去就被网络打断的问题",
    sessionId: ghostSid,
    startedAt: Date.now(),
    aborted: false,
    ended: false,
    fileSeen: false,
    req: { projectId: "proj-new", pin: { provider: "agy", model: "gemini-4-neon" } },
    log: [],
  };
  registerRunSlot(runNew, { id: runNew.id, sessionId: null });
  await settleAcpTurn({
    run: runNew,
    item: { id: runNew.id, sessionId: null, projectId: "proj-new" },
    acpRes: { ok: false, promptSent: false, sessionId: ghostSid, error: "failed to get model config" },
    P: { id: "agy", protocol: "acp" },
    model: "gemini-4-neon",
    effort: "",
    cwd: tmpRoot,
    permMode: "default",
    message: runNew.text,
    isSlashCmd: false,
    hasIntegNote: false,
    tBoot: runNew.startedAt,
    hadAcpSid: false,
    sfile: () => null,
    settleTurnUsage: async () => {},
    noteAcpInit: () => {},
    emit: () => {},
    autoTitle: () => {},
    port: {
      runTag: () => "[test]",
      clearInterrupted: () => true,
      getInterrupted: () => INTERRUPTED,
      setInterrupted,
      holdLane,
      endRun,
      idleArm: () => {},
      enqueue: () => {},
    },
    deps: { sealSessionAsync: async () => {}, releaseAcpIdleGate: () => {} },
  });
  const ghostIntr = snapshot().interrupted.find((e) => e.id === runNew.id);
  assert.ok(ghostIntr, "新建会话幽灵 sessionId 阶段失败仍应保留重发卡");
  assert.equal(ghostIntr.sessionId, null, "未落盘的新建会话必须记 sessionId=null 才能命中前端新建会话页");
  assert.equal(ghostIntr.unstarted, true);
  assert.deepEqual(ghostIntr.req, runNew.req);
  setInterrupted([]);
});

test("abortRun 在 preSpawn 等锁期立即触发 cancelAcp 唤醒 withAgySettingsLock 并保留用户手停消息，循环 data 不抛异常", async () => {
  // 1. isAcpTransportOrUpstreamErr 对循环引用 err.data 安全降级不抛错
  const circ = {};
  circ.self = circ;
  assert.equal(isAcpTransportOrUpstreamErr({ message: "TLS handshake timeout", data: circ }), true);
  assert.equal(isAcpTransportOrUpstreamErr({ message: "session not found", data: circ }), false);

  // 2. 真实 abortRun({ hold: true, userStopped: true }) 在 preSpawn 等锁期必须立刻中止 handshakeAbortCtrl 并写 INTERRUPTED
  setInterrupted([]);
  QUEUE.length = 0;
  let releaseA;
  const lockAHeld = new Promise((r) => { releaseA = r; });
  let aEntered;
  const aEnteredP = new Promise((r) => { aEntered = r; });
  const taskA = withAgySettingsLock(async () => {
    aEntered();
    await lockAHeld;
    return "A-done";
  });
  await aEnteredP;

  let bSyncCalls = 0;
  const runB = {
    id: `r-prespawn-abort-${Date.now()}`,
    text: "等锁期间点停止也不应该吞掉这句话",
    sessionId: null,
    startedAt: Date.now(),
    aborted: false,
    ended: false,
    preSpawn: true,
    child: null,
    bgList: [],
    bgTasks: 0,
    req: { projectId: "proj-lock" },
    log: [],
  };
  registerRunSlot(runB, { id: runB.id, sessionId: null });
  const t0 = Date.now();
  const taskB = runAcpTurn({
    bin: process.execPath,
    args: ["-e", "process.exit(0)"],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: null,
    prompt: runB.text,
    syncSettings: async () => { bSyncCalls++; },
    run: runB,
    keepAlive: false,
    emit: () => {},
  });

  const taskC = withAgySettingsLock(async () => "C-done");
  await new Promise((r) => setTimeout(r, 25));
  assert.equal(runB.preSpawn, true, "等待 settings 锁期间仍处于 preSpawn=true");
  assert.equal(typeof runB.cancelAcp, "function", "应已挂好 cancelAcp");

  // 通过真实队列 abortRun 停止（而非单测直调 runB.cancelAcp）
  const stopped = abortRun(runB, { hold: true, userStopped: true });
  assert.equal(stopped, true);
  const resB = await taskB;
  const dt = Date.now() - t0;

  assert.equal(resB.ok, false);
  assert.match(String(resB.error || ""), /aborted before spawn/i);
  assert.ok(dt < 1000, `abortRun 在 preSpawn 等锁期必须立即唤醒 withAgySettingsLock，实际耗时 ${dt}ms`);
  assert.equal(bSyncCalls, 0, "等锁中止不得执行 syncSettings");
  const intr = snapshot().interrupted.find((e) => e.id === runB.id);
  assert.ok(intr, "preSpawn 等锁期手停必须保留未发出消息到 INTERRUPTED");
  assert.equal(intr.text, runB.text);
  assert.equal(intr.unstarted, true);
  assert.equal(intr.why, "unstarted");
  assert.equal(intr.sessionId, null);

  releaseA();
  assert.equal(await taskA, "A-done");
  assert.equal(await taskC, "C-done");
  setInterrupted([]);

  // 3. preSpawn 尚未绑定 cancelAcp（如 prepareRun / Codex acquireShard 等待期）被用户手停时同样保留未发出消息
  const runPrep = {
    id: `r-prespawn-prep-${Date.now()}`,
    text: "起进程准备期手停也不应该丢消息",
    sessionId: null,
    startedAt: Date.now(),
    aborted: false,
    ended: false,
    preSpawn: true,
    child: null,
    req: { projectId: "proj-prep" },
    log: [],
  };
  registerRunSlot(runPrep, { id: runPrep.id, sessionId: null });
  assert.equal(abortRun(runPrep, { hold: true, userStopped: true }), true);
  const prepIntr = snapshot().interrupted.find((e) => e.id === runPrep.id);
  assert.ok(prepIntr, "prepareRun/acquireShard 等未绑 cancelAcp 的 preSpawn 期手停同样须保留重发卡");
  assert.equal(prepIntr.text, runPrep.text);
  assert.equal(prepIntr.unstarted, true);
  assert.equal(prepIntr.sessionId, null);
  setInterrupted([]);
});
