// native-agents-and-lifecycle.test.mjs —— 第五批行为与故障注入测试：
// 1. 原生历史页代理索引 cwd 传递与 spawn -> resume -> done/失败终态折叠（native-page-helpers + ui-blocks + buildNativeSessionPage）
// 2. sched-store 未绑定 fireHandler 时的退避重排与 sched-hooks 幂等注册/卸载
// 3. native-sandbox 热重载监听器异常隔离与 native-events dispose() 释放
// 4. agy-usage stateCapacityBlocked 熔断保留与可操作恢复提示
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { EventEmitter } from "node:events";
import { fileURLToPath } from "node:url";

import { bindBusQueuePort } from "../gw/bus.mjs";
bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [], snapshot: () => ({ runs: [], queue: [] }) });

import { bindEnginePorts, isEnginePortsBound } from "../gw/engine-port.mjs";
import { AGY_ENGINE_PORTS } from "../gw/engine-agy-adapter.mjs";
if (!isEnginePortsBound()) bindEnginePorts(AGY_ENGINE_PORTS);

import { acpAgentSpawn, acpAgentMsg, acpAgentMsgOk, acpAgentDone, acpAgentResume } from "../gw/agents.mjs";
import {
  applyExtraToolResultsInPlace,
  foldAgentStates,
  loadSessionLedgers,
} from "../gw/native-page-helpers.mjs";
import {
  buildNativeSessionPage,
  highlightCode,
  loadUiBlocksSandbox,
} from "../gw/native.mjs";
import {
  _resetSandboxForTest,
  maybeHotReload,
  onSandboxReload,
} from "../gw/native-sandbox.mjs";
import { createNativeEventsHandler } from "../gw/native-events.mjs";
import {
  DB,
  RETRY,
  cancelRetry,
  scheduleRetry,
  setFireHandler,
} from "../gw/sched-store.mjs";
import { installSchedHooks } from "../gw/sched-hooks.mjs";
import { END_HOOKS, RECOVER_HOOKS, START_GUARDS } from "../gw/queue.mjs";
import { TRASH_HOOKS } from "../gw/runs.mjs";
import { setCapacityBlocked, isCapacityBlocked } from "../gw/agy-usage-store.mjs";
import { routeUsage } from "../gw/usage.mjs";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UI_BLOCKS_SRC = fs.readFileSync(path.join(HERE, "..", "gw", "ui-blocks.js"), "utf8");

function makeSseRes({ throwOnWrite = false } = {}) {
  const ee = new EventEmitter();
  const chunks = [];
  return Object.assign(ee, {
    destroyed: false,
    writableEnded: false,
    writableLength: 0,
    statusCode: 0,
    socket: { setNoDelay() {} },
    writeHead(code) { this.statusCode = code; },
    setHeader() {},
    write(chunk) {
      if (throwOnWrite) throw new Error("simulated broken sse stream");
      chunks.push(Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk));
      return true;
    },
    end(chunk) {
      if (chunk && !throwOnWrite) this.write(chunk);
      this.writableEnded = true;
      ee.emit("close");
    },
    destroy() {
      this.destroyed = true;
      ee.emit("close");
    },
    sseEvents() {
      const evs = [];
      for (const frame of chunks.join("").split("\n\n")) {
        for (const l of frame.split("\n")) {
          if (l.startsWith("data:")) {
            try { evs.push(JSON.parse(l.slice(5).trim())); } catch { /* 跳过非 JSON 行 */ }
          }
        }
      }
      return evs;
    },
  });
}

function makeJsonRes() {
  let status = 0;
  let body = "";
  return {
    headers: {},
    writeHead(s, h) { status = s; this.headers = h || {}; },
    setHeader(k, v) { this.headers[k] = v; },
    end(chunk) { if (chunk) body += Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk); },
    json() { return { status, data: JSON.parse(body || "{}") }; },
  };
}

function makeJsonReq(method, urlStr, bodyObj = null) {
  const ee = new EventEmitter();
  ee.method = method;
  ee.url = urlStr;
  ee.headers = { "content-type": "application/json" };
  if (bodyObj !== null) {
    queueMicrotask(() => {
      ee.emit("data", Buffer.from(JSON.stringify(bodyObj)));
      ee.emit("end");
    });
  }
  return ee;
}

test("1. foldAgentStates、loadSessionLedgers(sid, cwd) 与 ui-blocks 正确顺序折叠 spawn→resume→done/失败终态", async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "native-agent-fold-"));
  const sid = "sess1234-5678-90ab-cdef-1234567890ab";
  try {
    // 1) 写入真实 index.jsonl（spawn -> msg -> msg_ok -> done(failed) / spawn -> done(done) -> resume -> done(failed) / spawn -> done(done) -> resume / spawn -> done(stopped)）
    const d1 = acpAgentSpawn(tmpDir, sid, { id: "t_fail", name: "FailWorker", prompt: "do work" });
    acpAgentMsg(tmpDir, sid, { mid: "m1", from: "main", to: "t_fail", why: "check", body: "ping" });
    acpAgentMsgOk(tmpDir, sid, { mid: "m1", ok: true, err: "" });
    acpAgentDone(tmpDir, sid, { id: "t_fail", dir: d1, name: "FailWorker", status: "failed", why: "exit 1", report: "err" });

    const d2 = acpAgentSpawn(tmpDir, sid, { id: "t_res_fail", name: "ResumeFail", prompt: "step 1" });
    acpAgentDone(tmpDir, sid, { id: "t_res_fail", dir: d2, name: "ResumeFail", status: "done", why: "ok1", report: "r1" });
    acpAgentResume(tmpDir, sid, { id: "t_res_fail" });
    acpAgentDone(tmpDir, sid, { id: "t_res_fail", dir: d2, name: "ResumeFail", status: "error", why: "boom2", report: "r2" });

    const d3 = acpAgentSpawn(tmpDir, sid, { id: "t_res_run", name: "ResumeRun", prompt: "step 1" });
    acpAgentDone(tmpDir, sid, { id: "t_res_run", dir: d3, name: "ResumeRun", status: "done", why: "ok1", report: "r1" });
    acpAgentResume(tmpDir, sid, { id: "t_res_run" });

    const d4 = acpAgentSpawn(tmpDir, sid, { id: "t_stop", name: "StopWorker", prompt: "stop" });
    acpAgentDone(tmpDir, sid, { id: "t_stop", dir: d4, name: "StopWorker", status: "stopped", why: "cancelled", report: "" });

    // 未传 cwd 时返回空；传 cwd 后读到真实 index.jsonl 并折叠出 4 条准确终态
    const emptyLedger = loadSessionLedgers(sid, "");
    assert.equal(emptyLedger.agents.length, 0, "缺 cwd 不得误把 sid 当路径读");

    const ledger = loadSessionLedgers(sid, tmpDir);
    assert.equal(ledger.agents.length, 4);
    const byId = Object.fromEntries(ledger.agents.map((a) => [a.id, a]));
    assert.equal(byId.t_fail.status, "failed");
    assert.equal(byId.t_fail.toolId, "t_fail", "done 记录不含 tool 字段时必须继承 spawn 的 toolId");
    assert.equal(byId.t_res_fail.status, "error");
    assert.equal(byId.t_res_run.status, "running");
    assert.equal(byId.t_stop.status, "stopped");

    // 2) 直接喂原始事件流（未预折叠）给 ui-blocks.js itemsToBlocks，确认顺序折叠而非首次匹配即 break
    const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
    const rawEvents = [
      { k: "spawn", id: "t_fail", tool: "t_fail" },
      { k: "msg", mid: "m1", from: "main", to: "t_fail" },
      { k: "done", id: "t_fail", status: "failed" },
      { k: "spawn", id: "t_res_fail", tool: "t_res_fail" },
      { k: "done", id: "t_res_fail", status: "done" },
      { k: "resume", id: "t_res_fail" },
      { k: "done", id: "t_res_fail", status: "error" },
      { k: "spawn", id: "t_res_run", tool: "t_res_run" },
      { k: "done", id: "t_res_run", status: "done" },
      { k: "resume", id: "t_res_run" },
      { k: "spawn", id: "t_stop", tool: "t_stop" },
      { k: "done", id: "t_stop", status: "stopped" },
    ];
    const items = [
      { role: "tool_use", id: "t_fail", name: "invoke_subagent", input: { Role: "FailWorker", Prompt: "x" } },
      { role: "tool_result", id: "t_fail", ok: true, text: "launched async" },
      { role: "tool_use", id: "t_res_fail", name: "invoke_subagent", input: { Role: "ResumeFail", Prompt: "x" } },
      { role: "tool_result", id: "t_res_fail", ok: true, text: "launched async" },
      { role: "tool_use", id: "t_res_run", name: "invoke_subagent", input: { Role: "ResumeRun", Prompt: "x" } },
      { role: "tool_result", id: "t_res_run", ok: true, text: "launched async" },
      { role: "tool_use", id: "t_stop", name: "invoke_subagent", input: { Role: "StopWorker", Prompt: "x" } },
      { role: "tool_result", id: "t_stop", ok: true, text: "launched async" },
    ];
    const conv = mod.itemsToBlocks(items, { pageKey: "p0", live: false, agents: rawEvents });
    const tg = conv.blocks.find((b) => b.type === "tool_group");
    assert.ok(tg, "必须产出 tool_group");
    const statusById = Object.fromEntries(tg.items.map((it) => [it.id, it.status]));
    assert.equal(statusById.t_fail, "error", "spawn->done(failed) 不得被首次匹配误判成 background/done");
    assert.equal(statusById.t_res_fail, "error", "spawn->done->resume->done(error) 必须显示 error");
    assert.equal(statusById.t_res_run, "background", "spawn->done->resume 必须回到 background");
    assert.equal(statusById.t_stop, "cancelled", "spawn->done(stopped) 必须显示 cancelled");

    // 3) 跨页回填 applyExtraToolResultsInPlace 也遵循折叠语义
    const lookBlocks = mod.itemsToBlocks([
      { role: "tool_use", id: "t_res_fail", name: "invoke_subagent", input: { Role: "ResumeFail", Prompt: "x" } },
    ], { pageKey: "p_look", live: false }).blocks;
    applyExtraToolResultsInPlace(lookBlocks, {
      t_res_fail: { ok: true, text: "launched async" },
    }, mod, { agents: rawEvents });
    const ltg = lookBlocks.find((b) => b.type === "tool_group");
    assert.equal(ltg.items[0].status, "error", "跨页回填必须识别折叠后的最终失败态");

    // 4) 端到端 buildNativeSessionPage：验证补传 cwd 后历史页真实读取磁盘 index.jsonl 并标出失败终态
    const tf = path.join(tmpDir, `${sid}.jsonl`);
    const lines = [
      JSON.stringify({ type: "user", uuid: "u1", timestamp: "2026-12-22T01:00:00.000Z", cwd: tmpDir, message: { role: "user", content: "run agents" } }),
      JSON.stringify({
        type: "assistant", uuid: "a1", timestamp: "2026-12-22T01:00:01.000Z",
        message: {
          role: "assistant",
          content: [
            { type: "tool_use", id: "t_fail", name: "invoke_subagent", input: { Role: "FailWorker", Prompt: "do work" } },
            { type: "tool_use", id: "t_res_fail", name: "invoke_subagent", input: { Role: "ResumeFail", Prompt: "step 1" } },
          ],
        },
      }),
      JSON.stringify({
        type: "user", uuid: "u2", timestamp: "2026-12-22T01:00:02.000Z",
        message: {
          role: "user",
          content: [
            { type: "tool_result", tool_use_id: "t_fail", content: "started" },
            { type: "tool_result", tool_use_id: "t_res_fail", content: "started" },
          ],
        },
      }),
    ];
    fs.writeFileSync(tf, lines.join("\n") + "\n", "utf8");
    const page = await buildNativeSessionPage(tf, { id: sid, cwd: tmpDir, live: false });
    const ptg = page.blocks.find((b) => b.type === "tool_group");
    assert.ok(ptg, "buildNativeSessionPage 应包含工具组");
    const pageStatuses = Object.fromEntries(ptg.items.map((it) => [it.id, it.status]));
    assert.equal(pageStatuses.t_fail, "error", "buildNativeSessionPage 必须通过 cwd 读取 index.jsonl 并标 error");
    assert.equal(pageStatuses.t_res_fail, "error", "buildNativeSessionPage 必须识别 resume 后再次失败的 error");

    // 5) foldAgentStates 对预折叠对象的兼容性
    assert.deepEqual(
      foldAgentStates([{ id: "ag-pre", convId: "c-1", status: "running" }]),
      [{ id: "ag-pre", toolId: "", conversationId: "c-1", status: "running" }]
    );
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("2. sched-store 未绑定 fireHandler 时退避重排不丢收据，sched-hooks 幂等注册且可干净卸载", async () => {
  assert.throws(() => setFireHandler("invalid"), TypeError);

  const tid = "test-sched-unbound-retry";
  const task = { id: tid, name: "UnboundRetry", on: true, freq: { kind: "daily", time: "09:00" }, nextAt: Date.now() + 60_000 };
  DB.tasks.push(task);
  setFireHandler(null);
  try {
    scheduleRetry(tid, 1, 20);
    assert.ok(DB.retries.some((r) => r.taskId === tid), "排入重试后应有落盘收据");
    assert.ok(RETRY.has(tid), "排入重试后应挂有定时器");

    // 等待 20ms 到期触发：此时 fireHandler 仍为 null，不得静默丢失定时器并搁浅收据
    await new Promise((r) => setTimeout(r, 80));
    assert.ok(DB.retries.some((r) => r.taskId === tid), "fireHandler 未绑定时必须保留重试收据");
    assert.ok(RETRY.has(tid), "fireHandler 未绑定时必须退避重排定时器，不得静默搁浅");
  } finally {
    cancelRetry(tid);
    const idx = DB.tasks.indexOf(task);
    if (idx >= 0) DB.tasks.splice(idx, 1);
  }

  // installSchedHooks 幂等性与卸载能力
  const baseLens = [START_GUARDS.length, RECOVER_HOOKS.length, TRASH_HOOKS.length, END_HOOKS.length];
  const running = new Map();
  const u1 = installSchedHooks({ RUNNING: running, pickTaskProvider: () => ({ P: null }) });
  assert.deepEqual(
    [START_GUARDS.length, RECOVER_HOOKS.length, TRASH_HOOKS.length, END_HOOKS.length],
    baseLens.map((n) => n + 1),
    "首次注册应各挂载 1 个钩子"
  );
  const u2 = installSchedHooks({ RUNNING: running, pickTaskProvider: () => ({ P: null }) });
  assert.deepEqual(
    [START_GUARDS.length, RECOVER_HOOKS.length, TRASH_HOOKS.length, END_HOOKS.length],
    baseLens.map((n) => n + 1),
    "重复调用 installSchedHooks 必须幂等（先卸载旧钩子再挂新钩子，不得重复叠加）"
  );
  u1(); // 旧 uninstall 已被幂等失效，不影响 u2
  assert.deepEqual(
    [START_GUARDS.length, RECOVER_HOOKS.length, TRASH_HOOKS.length, END_HOOKS.length],
    baseLens.map((n) => n + 1)
  );
  u2();
  assert.deepEqual(
    [START_GUARDS.length, RECOVER_HOOKS.length, TRASH_HOOKS.length, END_HOOKS.length],
    baseLens,
    "调用 uninstall() 必须完整移除全部 4 组钩子"
  );
  u2(); // 再次调用 uninstall 必须幂等无副作用
  assert.deepEqual(
    [START_GUARDS.length, RECOVER_HOOKS.length, TRASH_HOOKS.length, END_HOOKS.length],
    baseLens
  );
});

test("3. native-sandbox 热重载监听器异常隔离与 native-events dispose() 彻底释放", async () => {
  const tmpWs = fs.mkdtempSync(path.join(os.tmpdir(), "native-hotreload-"));
  const wsUiBlocks = path.join(tmpWs, "ui-blocks.js");
  fs.writeFileSync(wsUiBlocks, UI_BLOCKS_SRC, "utf8");
  _resetSandboxForTest();

  const seenEpochs = [];
  const offBad = onSandboxReload(() => { throw new Error("bad listener boom"); });
  const offGood = onSandboxReload((ep) => seenEpochs.push(ep));

  const handler = createNativeEventsHandler({
    passthroughTypes: new Set(["state"]),
    gatedLiveTypes: new Set(),
    blockBaselineTypes: new Set(["delta"]),
  });
  const reqBad = new EventEmitter();
  reqBad.method = "GET"; reqBad.url = "/api/native/events"; reqBad.headers = {};
  const resBad = makeSseRes({ throwOnWrite: true });

  const reqGood = new EventEmitter();
  reqGood.method = "GET"; reqGood.url = "/api/native/events"; reqGood.headers = {};
  const resGood = makeSseRes();

  try {
    // 连接两条 SSE 流：一条写异常流、一条正常流
    await handler.handleNativeEventsRoute(reqGood, resGood, new URL("http://localhost/api/native/events"), "/api/native/events");
    // 挂入一条写时会抛错的流（先让初始重放走完，再开启 throwOnWrite 模拟后续写断流）
    const reqFlaky = new EventEmitter();
    reqFlaky.method = "GET"; reqFlaky.url = "/api/native/events"; reqFlaky.headers = {};
    let failWrite = false;
    const resFlaky = makeSseRes();
    const origWrite = resFlaky.write.bind(resFlaky);
    resFlaky.write = (chunk) => {
      if (failWrite) throw new Error("broken pipe during reset_live");
      return origWrite(chunk);
    };
    await handler.handleNativeEventsRoute(reqFlaky, resFlaky, new URL("http://localhost/api/native/events"), "/api/native/events");
    failWrite = true;

    // 触发热重载：坏监听器抛错不得把 reloaded 翻为 false，且好监听器和正常 SSE 流都必须收到 reset_live
    const r1 = maybeHotReload({ workspace: tmpWs, withDevBridge: true, force: true });
    assert.equal(r1.reloaded, true, "单个监听器抛错不得掩盖热重载成功状态");
    assert.equal(r1.schemaEpoch, 2);
    assert.equal(r1.listenerErrors?.length, 1, "应记录被隔离的监听器错误");
    assert.deepEqual(seenEpochs, [2], "后续正常监听器必须继续收到通知");
    assert.ok(
      resGood.sseEvents().some((e) => e.type === "reset_live" && e.schemaEpoch === 2),
      "坏流异常不得阻断其他正常流收到 reset_live"
    );

    // dispose() 后退订热重载监听并清理全部流；再次热重载不再向已释放流写入
    const countBefore = resGood.sseEvents().length;
    handler.dispose();
    handler.dispose(); // 幂等
    const future = new Date(Date.now() + 5000);
    fs.utimesSync(wsUiBlocks, future, future);
    const r2 = maybeHotReload({ workspace: tmpWs, withDevBridge: true, force: true });
    assert.equal(r2.reloaded, true);
    assert.equal(r2.schemaEpoch, 3);
    assert.deepEqual(seenEpochs, [2, 3]);
    assert.equal(resGood.sseEvents().length, countBefore, "dispose() 后已释放的 handler 不得再接收或广播 reset_live");

    // dispose() 后新连入的请求必须直接返回 503，不得继续挂接孤儿流
    const reqAfter = new EventEmitter();
    reqAfter.method = "GET"; reqAfter.url = "/api/native/events"; reqAfter.headers = {};
    const resAfter = makeSseRes();
    await handler.handleNativeEventsRoute(reqAfter, resAfter, new URL("http://localhost/api/native/events"), "/api/native/events");
    assert.equal(resAfter.statusCode, 503);
    assert.equal(resAfter.writableEnded, true);
  } finally {
    offBad();
    offGood();
    handler.dispose();
    resBad.destroy();
    resGood.destroy();
    _resetSandboxForTest();
    fs.rmSync(tmpWs, { recursive: true, force: true });
  }
});

test("4. agy-usage stateCapacityBlocked 保持熔断不自动解除，并返回明确原因与恢复引导", async () => {
  const prev = isCapacityBlocked();
  setCapacityBlocked(true);
  try {
    // GET /api/usage 暴露 capacityBlocked 状态与恢复指引
    const getRes = makeJsonRes();
    await routeUsage(makeJsonReq("GET", "/api/usage"), getRes, new URL("http://localhost/api/usage"), "/api/usage");
    const getOut = getRes.json();
    assert.equal(getOut.status, 200);
    assert.equal(getOut.data.capacityBlocked, true, "GET /api/usage 应显式暴露 capacityBlocked");
    assert.match(String(getOut.data.capacityBlockedMessage || ""), /容量保护.*清空使用统计/);
    assert.equal(isCapacityBlocked(), true, "读取状态不得自动解除熔断");

    // POST /api/usage/import 保持失败并返回明确容量保护提示（不得误报成权限不足）
    const impRes = makeJsonRes();
    await routeUsage(makeJsonReq("POST", "/api/usage/import", {}), impRes, new URL("http://localhost/api/usage/import"), "/api/usage/import");
    const impOut = impRes.json();
    assert.equal(impOut.status, 500);
    assert.equal(impOut.data.ok, false);
    assert.equal(impOut.data.error, "capacity_blocked");
    assert.equal(impOut.data.capacityBlocked, true);
    assert.match(String(impOut.data.message || ""), /容量保护.*清空使用统计/);
    assert.doesNotMatch(String(impOut.data.message || ""), /没有权限/);
    assert.equal(isCapacityBlocked(), true, "重复补算不得自动解除容量保护熔断");
  } finally {
    setCapacityBlocked(prev);
  }
});

test("5. 精确 toolId 匹配优先于短 id 子串匹配，且 agents.mjs 写盘失败真实输出限频诊断日志", () => {
  const mod = loadUiBlocksSandbox(UI_BLOCKS_SRC, { hl: highlightCode });
  const agents = [
    { k: "spawn", id: "ag-alpha", tool: "toolu_exact_fail" },
    { k: "done", id: "ag-alpha", status: "failed" },
    { k: "spawn", id: "1", tool: "toolu_other_ok" },
    { k: "done", id: "1", status: "done" },
  ];
  const items = [
    { role: "user", text: "go" },
    { role: "tool_use", id: "toolu_exact_fail", name: "invoke_subagent", input: { TypeName: "worker", Prompt: "x" } },
    { role: "tool_result", id: "toolu_exact_fail", ok: true, text: "Spawned async agent ag-alpha (step 1)" },
  ];
  const conv = mod.itemsToBlocks(items, { pageKey: "p_exact", cwd: "/tmp", live: false, agents, bgList: [] });
  const tg = conv.blocks.find((b) => b.type === "tool_group");
  assert.equal(tg.items[0].status, "error", "精确匹配 toolId 的失败状态绝不能被后续短 id='1' 子串覆盖为 done");

  const blocks2 = [{
    type: "tool_group",
    status: "running",
    items: [{ kind: "tool", id: "toolu_exact_fail", name: "invoke_subagent", status: "running", inputPreview: "{}", outputPreview: "" }],
  }];
  applyExtraToolResultsInPlace(
    blocks2,
    { toolu_exact_fail: { ok: true, text: "Spawned async agent ag-alpha (step 1)", cancelled: false } },
    mod,
    { live: false, agents, bgList: [] },
  );
  assert.equal(blocks2[0].items[0].status, "error", "跨页回填同样必须优先按精确 toolId 匹配");

  // 真实 I/O 失败注入：agents.mjs 内部不得再静默吞掉 EACCES，且 30 次连续写盘失败必须限频为 1 条诊断日志
  const agentsUrl = path.resolve(HERE, "../gw/agents.mjs");
  const tmpDir = fs.mkdtempSync(path.join(process.env.CCAPP_TMP || os.tmpdir(), "agents-io-err-"));
  const logFile = path.join(tmpDir, "agents.log");
  const script = `
    import fs from "node:fs";
    import { acpAgentMsg } from ${JSON.stringify("file://" + agentsUrl)};
    const origAppend = fs.appendFileSync;
    fs.appendFileSync = (p, ...rest) => {
      if (String(p).endsWith("index.jsonl")) throw Object.assign(new Error("EACCES disk"), { code: "EACCES" });
      return origAppend.call(fs, p, ...rest);
    };
    for (let i = 0; i < 30; i++) {
      acpAgentMsg(${JSON.stringify(tmpDir)}, "sess-rate-1", { mid: "m-" + i, from: "main", to: "sub", why: "hi", body: "hi" });
    }
    fs.appendFileSync = origAppend;
  `;
  const env = { ...process.env, CCAPP_LOG: logFile };
  delete env.CCAPP_TEST;
  delete env.NODE_TEST_CONTEXT;
  try {
    const res = spawnSync(process.execPath, ["--input-type=module", "-e", script], { env, encoding: "utf8", timeout: 10000 });
    assert.equal(res.status, 0, res.stderr);
    const lines = fs.readFileSync(logFile, "utf8").trim().split("\n").filter(Boolean);
    assert.equal(lines.length, 1, `30 次连续写盘失败应按窗口限频为 1 条诊断日志，实际=${JSON.stringify(lines)}`);
    assert.match(lines[0], /子代理联络簿 msg 写盘失败.*EACCES/);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
