// R-69 回归：回合一次性租约、acp-pool 对象身份校验、持久化一次性门闩与终结器互斥二选一
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG, PATHS } from "../gw/config.mjs";
import { onPublish } from "../gw/bus.mjs";
import { runAcpTurn, closeAllAcpClients } from "../gw/acp.mjs";
import {
  ACP_POOL,
  borrowAcpPoolEntry,
  closeAcpSession,
  destroyAcpClientByIdentity,
  inspectAcpPoolSlot,
} from "../gw/acp-pool.mjs";

const tmpRoot = fs.mkdtempSync(path.join(CFG.workspace, "acp-turn-lease-"));
after(() => {
  closeAllAcpClients();
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

function writeMockScript(name, body) {
  const file = path.join(tmpRoot, name);
  fs.writeFileSync(file, `#!${process.execPath}\n${body}`, { mode: 0o755 });
  return file;
}

const jsonlOf = (cwd, sid) => path.join(
  PATHS.projects,
  String(cwd).replace(/[^A-Za-z0-9]/g, "-"),
  `${sid}.jsonl`,
);

function readJsonlRecords(file) {
  if (!fs.existsSync(file)) return [];
  return fs.readFileSync(file, "utf8").trim().split("\n").filter(Boolean).map((l) => JSON.parse(l));
}

async function waitUntil(pred, timeoutMs = 4000, stepMs = 20) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (pred()) return true;
    await new Promise((r) => setTimeout(r, stepMs));
  }
  return Boolean(pred());
}

test("R-69 池对象身份校验：按旧 entry/client 销毁绝不误关同 sid 的新进程", () => {
  const sid = `lease-id-${crypto.randomUUID()}`;
  const closedList = [];
  const makeFakeClient = (name) => ({
    name,
    closed: false,
    child: null,
    close() {
      this.closed = true;
      closedList.push(name);
    },
    notify() {},
    request() { return Promise.resolve({}); },
  });

  const clientOld = makeFakeClient("old");
  const clientNew = makeFakeClient("new");
  const entryOld = { sessionId: sid, client: clientOld, key: "k", busy: false };
  const entryNew = { sessionId: sid, client: clientNew, key: "k", busy: false };

  ACP_POOL.set(sid, entryNew);
  try {
    // 1. 传旧 entry/client 给 closeAcpSession：身份不匹配，拒绝误关新进程
    assert.equal(closeAcpSession(sid, { expectedEntry: entryOld, expectedClient: clientOld, immediate: true }), false);
    assert.equal(ACP_POOL.get(sid), entryNew, "池中同 sid 新进程不得被旧身份摘除");
    assert.equal(clientNew.closed, false, "新客户端不得被关闭");

    // 2. 按身份销毁旧 client：仅关闭 clientOld，保留池中 entryNew
    assert.equal(destroyAcpClientByIdentity({ client: clientOld, sessionId: sid, entry: entryOld, immediate: true }), true);
    assert.equal(clientOld.closed, true, "旧客户端自身应被关闭");
    assert.equal(ACP_POOL.get(sid), entryNew, "销毁旧客户端不得误删池中新条目");
    assert.equal(clientNew.closed, false, "新客户端必须保持存活");

    // 3. inspectAcpPoolSlot 识别他者占位与 busy 冲突
    entryNew.busy = true;
    const slot = inspectAcpPoolSlot(sid, entryOld);
    assert.equal(slot.prevBeforePool, entryNew);
    assert.equal(slot.prevOtherBusy, true);
    entryNew.busy = false;

    // 4. 传匹配身份销毁新进程：正常移池并关闭
    assert.equal(destroyAcpClientByIdentity({ client: clientNew, sessionId: sid, entry: entryNew, immediate: true }), true);
    assert.equal(ACP_POOL.has(sid), false);
    assert.equal(clientNew.closed, true);
    assert.deepEqual(closedList, ["old", "new"]);
  } finally {
    ACP_POOL.delete(sid);
  }
});

test("R-69 强停 → 晚响应 → finally：落盘尝试至多一次且严格走销毁不归池", async () => {
  const sid = `lease-force-${crypto.randomUUID()}`;
  const logFile = path.join(tmpRoot, "force-late.log");
  fs.writeFileSync(logFile, "");

  const script = writeMockScript("mock-force-late.cjs", `
const fs = require("node:fs");
const readline = require("node:readline");
const logFile = ${JSON.stringify(logFile)};
const sid = ${JSON.stringify(sid)};
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
let pendingPromptId = null;
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const t = line.trim();
  if (!t) return;
  const msg = JSON.parse(t);
  fs.appendFileSync(logFile, (msg.method || "resp") + "\\n");
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  }
  if (msg.method === "session/new" || msg.method === "session/resume") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: sid, models: { currentModelId: "gemini-4-neon" } } });
  }
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") {
    return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  }
  if (msg.method === "session/prompt") {
    pendingPromptId = msg.id;
    send({
      jsonrpc: "2.0",
      method: "session/update",
      params: { sessionId: sid, update: { sessionUpdate: "tool_call", toolCallId: "tc-force-1", title: "run_command", rawInput: { CommandLine: "sleep 30" }, status: "in_progress" } },
    });
    send({
      jsonrpc: "2.0",
      method: "session/update",
      params: { sessionId: sid, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "强停前的半截正文" } } },
    });
    // 故意在稍后发送晚到正常响应，模拟强停后晚响应竞态
    setTimeout(() => {
      if (pendingPromptId != null) {
        send({ jsonrpc: "2.0", id: pendingPromptId, result: { stopReason: "end_turn" } });
      }
    }, 60);
    return;
  }
});
`);

  const events = [];
  const run = { id: "r-force-late", bgList: [], bgTasks: 0, startedAt: Date.now() };
  let forceTriggered = false;

  const res = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sid,
    prompt: "测试强停与晚响应竞态",
    run,
    keepAlive: true,
    emit: (ev) => {
      events.push(ev);
      // 收到半截正文后立即强停：forceFinish 先同步落盘一次并销毁客户端
      if (!forceTriggered && ev.type === "text_delta" && String(ev.text || "").includes("强停前的半截正文")) {
        forceTriggered = true;
        run.aborted = true;
        run.forceFinish?.();
        // 二次调用 forceFinish 也必须严格幂等（不二次落盘）
        run.forceFinish?.();
      }
    },
  });

  assert.equal(forceTriggered, true, "应触发 forceFinish");
  assert.equal(res.ok, false, "强停销毁后回合应失败返回");
  assert.equal(ACP_POOL.has(sid), false, "强停后租约必须走销毁而非归还进池");
  assert.equal(run.forceFinish, null, "finally 必须清理 run.forceFinish 句柄");
  assert.equal(run.cancelAcp, null, "finally 必须清理 run.cancelAcp 句柄");

  // 验证 .jsonl 落盘严格只执行一次（tool_use 与 text 块及 interrupted 标记均仅出现 1 次，绝不双写）
  const recs = readJsonlRecords(jsonlOf(tmpRoot, sid));
  const assistantRecs = recs.filter((r) => r.type === "assistant");
  const textHits = assistantRecs.flatMap((r) => r.message?.content || []).filter((b) => b.type === "text" && b.text === "强停前的半截正文");
  const toolHits = assistantRecs.flatMap((r) => r.message?.content || []).filter((b) => b.type === "tool_use" && b.id === "tc-force-1");
  const interruptedHits = assistantRecs.filter((r) => r.interrupted === true);
  assert.equal(textHits.length, 1, `正文块应只落盘 1 次，实际=${textHits.length}`);
  assert.equal(toolHits.length, 1, `tool_use 块应只落盘 1 次，实际=${toolHits.length}`);
  assert.equal(interruptedHits.length, 1, `interrupted 终态标记应只落盘 1 次，实际=${interruptedHits.length}`);
  // 未完成工具的收口 tool_result 也仅补发 1 次
  const toolResEvents = events.filter((e) => e.type === "tool_result" && e.id === "tc-force-1");
  assert.equal(toolResEvents.length, 1, `未完成工具收口应仅一次，实际=${toolResEvents.length}`);
  assert.equal(toolResEvents[0].cancelled, true);
});

test("R-69 借回碰未完 idleBurst：先取消并同步按 aborted 收口，再换 handlers 且共享同一 bgTasks Map", async () => {
  const sid = `lease-burst-${crypto.randomUUID()}`;
  const logFile = path.join(tmpRoot, "borrow-burst.log");
  fs.writeFileSync(logFile, "");

  const script = writeMockScript("mock-borrow-burst.cjs", `
const fs = require("node:fs");
const readline = require("node:readline");
const logFile = ${JSON.stringify(logFile)};
const sid = ${JSON.stringify(sid)};
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
let promptCount = 0;
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const t = line.trim();
  if (!t) return;
  const msg = JSON.parse(t);
  fs.appendFileSync(logFile, (msg.method || "resp") + "\\n");
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  }
  if (msg.method === "session/new" || msg.method === "session/resume") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: sid, models: { currentModelId: "gemini-4-neon" } } });
  }
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") {
    return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  }
  if (msg.method === "session/cancel") return;
  if (msg.method === "session/prompt") {
    promptCount++;
    const n = promptCount;
    send({
      jsonrpc: "2.0",
      method: "session/update",
      params: { sessionId: sid, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "round-" + n } } },
    });
    send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
    if (n === 1) {
      // 第一轮入池后，立刻模拟后台持续输出开启未完 idleBurst（不发结束，等第二轮借回打断）
      setTimeout(() => {
        send({
          jsonrpc: "2.0",
          method: "session/update",
          params: { sessionId: sid, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "idle-burst-partial" } } },
        });
      }, 40);
    }
  }
});
`);

  const pubEvents = [];
  const offPub = onPublish((ev) => {
    if (ev?.sessionId === sid) pubEvents.push(ev);
  });
  try {
    // 1. 第一轮冷启并入池
    const r1 = await runAcpTurn({
      bin: process.execPath,
      args: [script],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sid,
      prompt: "第一轮",
      run: { id: "r-burst-1", bgList: [], bgTasks: 0 },
      keepAlive: true,
      emit: () => {},
    });
    assert.equal(r1.ok, true, r1.error || "");
    assert.equal(r1.reused, false);

    const pooled = ACP_POOL.get(sid);
    assert.ok(pooled, "第一轮结束后应入池");
    // 写入一条后台任务并记住原始 Map 引用，验证借回共享同一 Map（禁止克隆）
    const origBgMap = pooled.bgTasks;
    origBgMap.set("task-shared-1", { id: "task-shared-1", type: "daemon", desc: "shared bg", startedAt: Date.now() });

    // 2. 等待未完 idleBurst 激活
    const burstStarted = await waitUntil(() => pooled.idleBurstActive === true && !!pooled.idleRun, 3000);
    assert.equal(burstStarted, true, "空闲期应进入未完 idleBurst");

    // 3. 在 burst 尚未自然收口前立即发起第二轮借回
    const run2 = { id: "r-burst-2", bgList: [], bgTasks: 0 };
    const r2 = await runAcpTurn({
      bin: process.execPath,
      args: [script],
      cwd: tmpRoot,
      env: { ...process.env },
      sessionId: sid,
      prompt: "第二轮借回",
      run: run2,
      keepAlive: true,
      emit: () => {},
    });

    assert.equal(r2.ok, true, r2.error || "");
    assert.equal(r2.reused, true, "借回未完 idleBurst 应复用同一常驻进程");
    assert.equal(r2.resultText, "round-2", "新回合不应混入旧 idleBurst 内容");

    const methods = fs.readFileSync(logFile, "utf8").trim().split("\n").filter(Boolean);
    assert.equal(methods.filter((m) => m === "initialize").length, 1, "复用不应重新 initialize");
    assert.ok(methods.includes("session/cancel"), "借回碰未完 idleBurst 必须先发 session/cancel");
    assert.ok(pubEvents.some((e) => e.type === "run_end"), "借回碰未完 idleBurst 必须同步收口并广播 run_end");
    assert.equal(ACP_POOL.get(sid)?.bgTasks, origBgMap, "借回必须共享同一 bgTasks Map 引用，禁止克隆");
    assert.ok(run2.bgList.some((x) => x.id === "task-shared-1"), "第二轮应实时看到共享的后台任务");
  } finally {
    offPub();
    closeAcpSession(sid, { immediate: true });
  }
});

test("R-69 复用失败转冷启：flushIdle 期间被驱逐/失活时回落冷启并成功完成", async () => {
  const sid = `lease-fallback-${crypto.randomUUID()}`;
  const logFile = path.join(tmpRoot, "fallback-cold.log");
  fs.writeFileSync(logFile, "");

  const script = writeMockScript("mock-fallback-cold.cjs", `
const fs = require("node:fs");
const readline = require("node:readline");
const logFile = ${JSON.stringify(logFile)};
const sid = ${JSON.stringify(sid)};
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  const t = line.trim();
  if (!t) return;
  const msg = JSON.parse(t);
  fs.appendFileSync(logFile, (msg.method || "resp") + "\\n");
  if (msg.method === "initialize") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  }
  if (msg.method === "session/new" || msg.method === "session/resume") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: sid, models: { currentModelId: "gemini-4-neon" } } });
  }
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") {
    return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  }
  if (msg.method === "session/prompt") {
    send({
      jsonrpc: "2.0",
      method: "session/update",
      params: { sessionId: sid, update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "cold-recovered" } } },
    });
    return send({ jsonrpc: "2.0", id: msg.id, result: { stopReason: "end_turn" } });
  }
});
`);

  // 先跑一轮拿到真实 pKey 并入池
  const r1 = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sid,
    prompt: "首轮",
    run: { id: "r-fb-1", bgList: [], bgTasks: 0 },
    keepAlive: true,
    emit: () => {},
  });
  assert.equal(r1.ok, true, r1.error || "");
  const pooled1 = ACP_POOL.get(sid);
  assert.ok(pooled1);

  // 场景 A：直接在 borrowAcpPoolEntry 阶段模拟 flushIdle 触发了条目被驱逐
  const realFlush = pooled1.flushIdle;
  pooled1.flushIdle = (...a) => {
    realFlush?.(...a);
    pooled1.evicted = true;
  };
  const borrowRes = borrowAcpPoolEntry(sid, pooled1.key);
  assert.equal(borrowRes.reused, false, "flushIdle 期间被驱逐的条目不得被借出复用");
  assert.equal(borrowRes.entry, null);
  assert.equal(ACP_POOL.has(sid), false, "失效条目应按对象身份被移池");

  // 场景 B：重新塞入一个在 flushIdle 期间自毁的假条目，验证 runAcpTurn 自动回落冷启并成功
  let fakeClosed = false;
  const dyingEntry = {
    sessionId: sid,
    key: pooled1.key,
    busy: false,
    client: {
      closed: false,
      child: null,
      close() { this.closed = true; fakeClosed = true; },
      notify() {},
    },
    flushIdle() {
      this.client.close();
    },
  };
  ACP_POOL.set(sid, dyingEntry);

  const r2 = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sid,
    prompt: "转冷启第二轮",
    run: { id: "r-fb-2", bgList: [], bgTasks: 0 },
    keepAlive: true,
    emit: () => {},
  });
  assert.equal(fakeClosed, true);
  assert.equal(r2.ok, true, r2.error || "");
  assert.equal(r2.reused, false, "复用检查失败应无缝转冷启");
  assert.equal(r2.resultText, "cold-recovered");
  assert.ok(ACP_POOL.has(sid) && ACP_POOL.get(sid) !== dyingEntry, "冷启成功后的新进程应重新入池");

  const methods = fs.readFileSync(logFile, "utf8").trim().split("\n").filter(Boolean);
  assert.equal(methods.filter((m) => m === "initialize").length, 2, "首轮 + 转冷启共 2 次 initialize");
  closeAcpSession(sid, { immediate: true });
});

test("R-69 极端竞态：forceFinish 同步落盘后晚响应抢先 resolve 进正常路径 → persistLatch 挡二次落盘且租约不可逆销毁", async () => {
  const sid = `lease-late-resolve-${crypto.randomUUID()}`;
  const { poolKey } = await import("../gw/acp.mjs");
  const { safeMode } = await import("../gw/claude.mjs");

  const args = ["custom-fake"];
  const env = { ...process.env };
  const key = poolKey({
    bin: process.execPath,
    args,
    cwd: tmpRoot,
    authType: "",
    apiKey: "",
    env,
    extraEnv: null,
    extraModels: null,
    addDirs: [],
    mcpServers: [],
    safeMode: safeMode(),
  });

  let handlers = null;
  let closeCalls = 0;
  let resolvePrompt = null;
  const fakeClient = {
    closed: false,
    child: null,
    setHandlers(h) { handlers = h; },
    notify() {},
    close() {
      closeCalls++;
      // 模拟关闭竞态：在置 closed 之前，晚响应恰好已入队 resolve
      const r = resolvePrompt;
      resolvePrompt = null;
      this.closed = true;
      r?.({ stopReason: "end_turn" });
    },
    request(method) {
      if (method === "session/set_mode" || method === "session/set_config_option") {
        return Promise.resolve({ ok: true });
      }
      if (method === "session/prompt") {
        return new Promise((resolve) => {
          resolvePrompt = resolve;
          queueMicrotask(() => {
            handlers?.onNotification?.("session/update", {
              sessionId: sid,
              update: { sessionUpdate: "agent_message_chunk", content: { type: "text", text: "竞态晚响应正文" } },
            });
          });
        });
      }
      return Promise.resolve({});
    },
  };

  ACP_POOL.set(sid, {
    sessionId: sid,
    client: fakeClient,
    key,
    busy: false,
    knownToolIds: new Set(),
    bgTasks: new Map(),
    appliedPermMode: "default",
    permMode: "default",
    models: { currentModelId: "gemini-4-neon" },
    modes: { currentModeId: "default", availableModes: [{ id: "default" }] },
    originRunId: "orig-late-1",
    originStart: 0,
  });

  const run = { id: "r-late-resolve", bgList: [], bgTasks: 0, startedAt: Date.now() };
  let forceCalled = false;
  try {
    const res = await runAcpTurn({
      bin: process.execPath,
      args,
      cwd: tmpRoot,
      env,
      sessionId: sid,
      prompt: "测试强停后晚响应进正常路径",
      run,
      keepAlive: true,
      emit: (ev) => {
        if (!forceCalled && ev.type === "text_delta" && String(ev.text || "").includes("竞态晚响应正文")) {
          forceCalled = true;
          run.aborted = true;
          // 同步落盘 1 次，并锁死租约禁止归池；close() 同时触发晚响应 resolve 走入正常返回分支
          run.forceFinish?.();
        }
      },
    });
    assert.equal(forceCalled, true);
    assert.equal(res.ok, true, "晚响应抢先 resolve 后走完正常返回");
    assert.equal(closeCalls, 1, "客户端只应被销毁一次");
    assert.equal(ACP_POOL.has(sid), false, "forceFinish 锁死后即使正常返回也不得重新入池");

    const recs = readJsonlRecords(jsonlOf(tmpRoot, sid));
    const assistantRecs = recs.filter((r) => r.type === "assistant");
    assert.equal(assistantRecs.length, 1, `正常路径 persistCompleted 必须被持久化门闩拦截，实际 assistant 条数=${assistantRecs.length}`);
  } finally {
    ACP_POOL.delete(sid);
  }
});
