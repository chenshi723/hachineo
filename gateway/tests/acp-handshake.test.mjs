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
  negotiateAcpSessionConfig,
  validateAcpModelSelection,
} from "../gw/acp-handshake.mjs";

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
