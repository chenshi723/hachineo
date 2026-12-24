// R-57 回归：queue 同步执行器端口注入、彻底切断 queue->run、run-settle 单次终态计量与最后开 idle 门
import "../gw/config.mjs";
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { createTurnUsageSettler, settleAcpTurn } from "../gw/run-settle.mjs";
import {
  END_HOOKS,
  QUEUE,
  abortRun,
  endRun,
  registerRunSlot,
} from "../gw/queue.mjs";
import { RUNS } from "../gw/runs.mjs";
import { onPublish } from "../gw/bus.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const GW_URL = new URL("../gw/", import.meta.url).href;

function runIsolated(code) {
  const home = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "r57-isolated-")));
  const runtimeEnv = Object.fromEntries(Object.entries(process.env).filter(([k]) => /^(?:LD_|ANDROID_|TERMUX_)/.test(k)));
  const env = {
    ...runtimeEnv,
    HOME: home,
    CCAPP_HOME: home,
    CCAPP_TEST: "1",
    CCAPP_TMP: home,
    TMPDIR: home,
    TZ: "UTC",
    CCAPP_WORKSPACE: path.join(home, "workspace"),
    CCAPP_RUNTIME: path.join(home, "runtime"),
    CCAPP_PREFIX: path.join(home, "prefix"),
  };
  fs.mkdirSync(env.CCAPP_WORKSPACE, { recursive: true });
  try {
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", code], {
      cwd: home,
      env,
      encoding: "utf8",
      timeout: 15_000,
    });
    assert.ifError(r.error);
    assert.equal(r.status, 0, r.stderr || r.stdout || String(r.signal));
    return r.stdout.trim();
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
}

test("R-57.1: 独立导入 queue.mjs 时未装配执行器端口保守暂缓泵出，不丢队项，绑定后立刻同步运行并联动 TRASH_HOOKS", () => {
  const out = runIsolated(`
    import assert from "node:assert/strict";
    const Q = await import(${JSON.stringify(GW_URL + "queue.mjs")});
    const { RUNS, TRASH_HOOKS } = await import(${JSON.stringify(GW_URL + "runs.mjs")});
    (await import(${JSON.stringify(GW_URL + "engine-agy-adapter.mjs")})).bindAgyEnginePorts();

    assert.equal(Q.isQueueRunPortBound(), false, "仅导入 queue.mjs 时执行器端口必须未装配");
    assert.throws(() => Q.bindQueueRunPort({}), TypeError);
    assert.throws(() => Q.bindQueueRunPort({ startRun: () => {}, forgetRunSessionState: 123 }), TypeError);

    // 未装配时 enqueue/pump 保守保留队列项，绝不静默丢失或假装启动
    const item = Q.enqueue({ message: "wait for executor port" });
    assert.equal(RUNS.size, 0);
    assert.deepEqual(Q.QUEUE.map((q) => q.id), [item.id]);

    // 同步绑定假执行器端口：pump 同步占槽且 TRASH_HOOKS 调用 forgetRunSessionState
    const started = [];
    const forgotten = [];
    Q.bindQueueRunPort({
      startRun: (it) => {
        started.push(it.id);
        Q.registerRunSlot({ id: it.id, text: it.message, sessionId: null, startedAt: Date.now(), log: [] }, it);
        return Promise.resolve();
      },
      forgetRunSessionState: (sid) => { forgotten.push(sid); },
    });
    assert.equal(Q.isQueueRunPortBound(), true);
    Q.pump();
    assert.deepEqual(started, [item.id]);
    assert.equal(RUNS.has(item.id), true);
    assert.equal(Q.QUEUE.length, 0);

    // 解绑后复核
    for (const h of TRASH_HOOKS) h("sid-trash-r57");
    assert.deepEqual(forgotten, ["sid-trash-r57"]);
    Q.endRun(RUNS.get(item.id), { durationMs: 0 });
    Q.bindQueueRunPort(null);
    assert.equal(Q.isQueueRunPortBound(), false);
    console.log("OK");
  `);
  assert.equal(out.split("\n").pop(), "OK");
});

test("R-57.2: 独立导入 run.mjs 自动单向绑定执行器端口，可直接驱动 enqueue + 本地命令收尾", () => {
  const out = runIsolated(`
    import assert from "node:assert/strict";
    const Q = await import(${JSON.stringify(GW_URL + "queue.mjs")});
    assert.equal(Q.isQueueRunPortBound(), false);
    const R = await import(${JSON.stringify(GW_URL + "run.mjs")});
    const { RUNS } = await import(${JSON.stringify(GW_URL + "runs.mjs")});
    const { onPublish } = await import(${JSON.stringify(GW_URL + "bus.mjs")});
    (await import(${JSON.stringify(GW_URL + "engine-agy-adapter.mjs")})).bindAgyEnginePorts();

    assert.equal(Q.isQueueRunPortBound(), true, "加载 run.mjs 后必须自动同步绑定执行器端口");
    assert.equal(typeof R.runQueuePort.startRun, "function");
    const ends = [];
    const off = onPublish((e) => { if (e.type === "run_end") ends.push(e); });
    const item = Q.enqueue({ message: "/model" });
    for (let i = 0; i < 20; i++) {
      await new Promise((r) => setImmediate(r));
      if (ends.some((e) => e.runId === item.id)) break;
    }
    off();
    assert.equal(ends.filter((e) => e.runId === item.id).length, 1);
    assert.equal(RUNS.has(item.id), false);
    console.log("OK");
  `);
  assert.equal(out.split("\n").pop(), "OK");
});

test("R-57.3: createTurnUsageSettler 先置 _usageSettled 闩再 await，brain 与 RPC 严格互斥，finally 并发重入零双计", async () => {
  // 场景 A：brain 模式 — 并发调用 + finally 再调用均只计费一次，绝不走 RPC 回落
  let resolveScan;
  const scanGate = new Promise((r) => { resolveScan = r; });
  const calls = [];
  const runBrain = { id: "r57-u-brain", sessionId: "sid-u-brain", auto: null };
  const P = { id: "antigravity", login: true, protocol: "gemini" };
  const settler = createTurnUsageSettler({
    run: runBrain,
    P,
    model: "gemini-3.8-flash",
    message: "hello",
    deps: {
      acpPool: new Map(),
      resolveUsageModel: (m) => m,
      registerBrainParent: () => {},
      hasBrainTranscript: () => true,
      usageIsPrompt: () => true,
      usageAdd: (...a) => calls.push(["usageAdd", a]),
      scanAgyBrain: async () => { calls.push(["scanStart"]); await scanGate; calls.push(["scanEnd"]); },
      scheduleAgyBrainFollowup: () => calls.push(["followup"]),
      recordRpcFallbackUsage: () => calls.push(["rpcFallback"]),
      flushUsage: () => calls.push(["flushUsage"]),
      flushBill: () => calls.push(["flushBill"]),
      flushAgyUsageState: () => calls.push(["flushAgy"]),
      refreshAgyQuotaSoon: () => calls.push(["quota"]),
    },
  });

  const p1 = settler({ ok: true, toolCount: 2, usage: { input_tokens: 100, output_tokens: 50 } });
  assert.equal(runBrain._usageSettled, true, "必须在首次 await 前同步置位 _usageSettled");
  // 在 scanAgyBrain 仍未返回时并发二次调用
  const p2 = settler({ ok: true, toolCount: 2, usage: { input_tokens: 100, output_tokens: 50 } });
  assert.equal(await p2, false, "并发重入必须立即短路返回 false");
  resolveScan();
  assert.equal(await p1, true);
  // 模拟 finally 第三次调用
  assert.equal(await settler({ ok: true }), false, "finally 重入必须返回 false");
  assert.equal(calls.filter((c) => c[0] === "usageAdd").length, 1);
  assert.equal(calls.filter((c) => c[0] === "scanStart").length, 1);
  assert.equal(calls.filter((c) => c[0] === "rpcFallback").length, 0, "有 brain 记录时严禁走 RPC 回落");
  assert.equal(calls.filter((c) => c[0] === "flushUsage").length, 1);

  // 场景 B：无 brain 时仅走 RPC 回落，不扫 brain
  const rpcCalls = [];
  const runRpc = { id: "r57-u-rpc", sessionId: "sid-u-rpc", auto: null };
  const rpcSettler = createTurnUsageSettler({
    run: runRpc,
    P: { id: "gemini-key", login: false, protocol: "gemini" },
    model: "gemini-3.8-pro",
    message: "hello",
    deps: {
      acpPool: new Map(),
      resolveUsageModel: (m) => m,
      registerBrainParent: () => {},
      hasBrainTranscript: () => false,
      usageIsPrompt: () => true,
      usageAdd: () => rpcCalls.push("usageAdd"),
      scanAgyBrain: async () => rpcCalls.push("scanAgyBrain"),
      scheduleAgyBrainFollowup: () => rpcCalls.push("followup"),
      recordRpcFallbackUsage: (arg) => rpcCalls.push(["rpcFallback", arg.iTok, arg.oTok, arg.cTok]),
      flushUsage: () => rpcCalls.push("flushUsage"),
      flushBill: () => rpcCalls.push("flushBill"),
      flushAgyUsageState: () => rpcCalls.push("flushAgy"),
      refreshAgyQuotaSoon: () => rpcCalls.push("quota"),
    },
  });
  assert.equal(await rpcSettler({ ok: true, usage: { input_tokens: 10, cache_read_input_tokens: 20, output_tokens: 5 } }), true);
  assert.equal(await rpcSettler({ ok: true }), false);
  assert.deepEqual(rpcCalls.filter((x) => Array.isArray(x)), [["rpcFallback", 30, 5, 20]]);
  assert.equal(rpcCalls.includes("scanAgyBrain"), false);
  assert.equal(rpcCalls.includes("quota"), false);
});

test("R-57.4: settleAcpTurn 严守 封签 → 清标记 → 窗口学习 → endRun → 最后开 idle 门 顺序，OpenAI 不套 agy 窗口", async () => {
  const trace = [];
  const run = { id: "r57-order", sessionId: "sid-r57-order", cwd: "/tmp", ended: false, aborted: false, intrPending: true, auto: null, sched: null };
  let endPayload = null;
  await settleAcpTurn({
    run,
    item: { id: run.id, projectId: null },
    acpRes: { ok: true, resultText: "done", durationMs: 42, model: "gemini-3.8-flash", usage: { context_tokens: 50000, context_window: 1048576 } },
    P: { id: "antigravity", protocol: "gemini", nativeModels: true },
    model: "gemini-3.8-flash",
    effort: "high",
    cwd: "/tmp",
    permMode: "default",
    message: "hi",
    isSlashCmd: false,
    hasIntegNote: false,
    tBoot: Date.now() - 10,
    hadAcpSid: true,
    sfile: () => "/tmp/sid-r57-order.jsonl",
    settleTurnUsage: async () => { trace.push("settleTurnUsage"); },
    noteAcpInit: () => { trace.push("noteAcpInit"); },
    emit: () => {},
    autoTitle: () => { trace.push("autoTitle"); },
    port: {
      runTag: () => "[r57-order]",
      clearInterrupted: () => { trace.push("clearInterrupted"); },
      endRun: (r, fields) => { trace.push("endRun"); r.ended = true; endPayload = fields; return "end-ok"; },
      idleArm: () => { trace.push("idleArm"); },
      enqueue: () => { trace.push("enqueue"); },
    },
    deps: {
      settlePathNote: () => { trace.push("settlePathNote"); },
      sealSessionAsync: async () => { trace.push("sealSessionAsync"); },
      currentModelInfo: () => ({ context_window: 0 }),
      feedAcpWindow: () => { trace.push("feedAcpWindow"); return true; },
      releaseAcpIdleGate: () => { trace.push("releaseAcpIdleGate"); },
      acpAutoCompactLine: () => 800000,
      settings: { permissionMode: "default" },
    },
  });
  assert.deepEqual(trace, [
    "settleTurnUsage",
    "settlePathNote",
    "sealSessionAsync",
    "clearInterrupted",
    "feedAcpWindow",
    "autoTitle",
    "endRun",
    "releaseAcpIdleGate",
    "idleArm",
  ]);
  assert.equal(endPayload.usage.context_window, 1048576);

  // OpenAI 协议不得调用 feedAcpWindow，且未知上游窗口时不保留 agy 报出的默认窗口
  let fedOpenAi = false;
  let openAiEndPayload = null;
  const runOai = { id: "r57-oai", sessionId: "sid-r57-oai", cwd: "/tmp", ended: false, aborted: false };
  await settleAcpTurn({
    run: runOai,
    item: { id: runOai.id },
    acpRes: { ok: true, resultText: "ok", usage: { context_tokens: 1000, context_window: 1048576 } },
    P: { id: "openai", protocol: "openai" },
    model: "gpt-4o",
    effort: "",
    cwd: "/tmp",
    permMode: "default",
    message: "hi",
    isSlashCmd: false,
    hasIntegNote: false,
    tBoot: Date.now(),
    hadAcpSid: true,
    sfile: () => null,
    settleTurnUsage: async () => {},
    noteAcpInit: () => {},
    emit: () => {},
    autoTitle: () => {},
    port: {
      runTag: () => "[r57-oai]",
      clearInterrupted: () => {},
      endRun: (r, fields) => { r.ended = true; openAiEndPayload = fields; },
      idleArm: () => {},
      enqueue: () => {},
    },
    deps: {
      settlePathNote: () => {},
      sealSessionAsync: async () => {},
      currentModelInfo: () => ({ context_window: 0 }),
      feedAcpWindow: () => { fedOpenAi = true; },
      releaseAcpIdleGate: () => {},
      acpAutoCompactLine: () => null,
      settings: { permissionMode: "default" },
    },
  });
  assert.equal(fedOpenAi, false, "OpenAI 不得把 agy 默认窗口喂给 learnWindow");
  assert.equal("context_window" in openAiEndPayload.usage, false);
});

test("R-57.5: 结算等待期间若已被 forceEnd 终结，绝不重复 endRun、不起标题也不再入队", async () => {
  const calls = [];
  const run = { id: "r57-raced", sessionId: "sid-r57-raced", cwd: "/tmp", ended: false, aborted: false };
  await settleAcpTurn({
    run,
    item: { id: run.id },
    acpRes: { ok: true, resultText: "late", usage: { context_tokens: 900000, context_window: 1000000 } },
    P: { id: "antigravity", protocol: "gemini" },
    model: "gemini-3.8-flash",
    effort: "",
    cwd: "/tmp",
    permMode: "default",
    message: "hi",
    isSlashCmd: false,
    hasIntegNote: false,
    tBoot: Date.now(),
    hadAcpSid: true,
    sfile: () => null,
    settleTurnUsage: async () => { calls.push("usage"); },
    noteAcpInit: () => { calls.push("noteInit"); },
    emit: () => { calls.push("emit"); },
    autoTitle: () => { calls.push("autoTitle"); },
    port: {
      runTag: () => "[r57-raced]",
      clearInterrupted: () => { calls.push("clearInterrupted"); },
      endRun: () => { calls.push("endRun"); },
      idleArm: () => { calls.push("idleArm"); },
      enqueue: () => { calls.push("enqueue"); },
    },
    deps: {
      settlePathNote: () => { calls.push("settlePathNote"); },
      sealSessionAsync: async () => {
        calls.push("sealSessionAsync");
        // 模拟封签期间 forceEnd 已经提前终结本轮
        run.ended = true;
      },
      currentModelInfo: () => ({ context_window: 1000000 }),
      feedAcpWindow: () => { calls.push("feedAcpWindow"); },
      releaseAcpIdleGate: () => { calls.push("releaseAcpIdleGate"); },
      acpAutoCompactLine: () => 500000,
      settings: { permissionMode: "default" },
    },
  });
  assert.deepEqual(calls, ["usage", "settlePathNote", "sealSessionAsync"]);
});

test("R-57.6: 队列独占终态只结一次，且 hold:false 退休不挂起同车道待发项", () => {
  const hookHits = [];
  const hook = (r) => { if (r.id === "r57-once") hookHits.push(r.id); };
  END_HOOKS.push(hook);
  const events = [];
  const off = onPublish((e) => { if (e.runId === "r57-once" && e.type === "run_end") events.push(e); });
  try {
    const run = { id: "r57-once", text: "hi", sessionId: "sid-r57-once", startedAt: Date.now(), log: [], preSpawn: false, idle: true };
    registerRunSlot(run, { id: run.id, sessionId: run.sessionId });
    const queued = { id: "r57-follow", sessionId: run.sessionId, message: "next", held: false };
    QUEUE.push(queued);

    // hold:false 退休不挂起同车道待发项
    abortRun(run, { hold: false });
    assert.equal(run.retired, true);
    assert.equal(queued.held, false);

    // 连续两次 endRun 只发一次 run_end、只跑一次 END_HOOKS
    endRun(run, { durationMs: 1 });
    endRun(run, { durationMs: 2 });
    assert.equal(events.length, 1);
    assert.equal(hookHits.length, 1);
    assert.equal(RUNS.has(run.id), false);
  } finally {
    off();
    QUEUE.length = 0;
    const idx = END_HOOKS.indexOf(hook);
    if (idx >= 0) END_HOOKS.splice(idx, 1);
  }
});
