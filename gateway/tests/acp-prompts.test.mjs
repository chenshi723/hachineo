// R-71 回归：提示发送组独立模块（串行发出、并发乱序响应、按 cid 独立结算、首错排空与超时残留销毁）
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { CFG } from "../gw/config.mjs";
import { runAcpTurn, closeAllAcpClients } from "../gw/acp.mjs";
import { ACP_POOL, closeAcpSession } from "../gw/acp-pool.mjs";
import { createAcpPromptGroup, mergePromptUsage } from "../gw/acp-prompts.mjs";

const tmpRoot = fs.mkdtempSync(path.join(CFG.workspace, "acp-prompts-"));
after(() => {
  closeAllAcpClients();
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* 清理临时目录失败可忽略 */ }
});

function writeMockScript(name, body) {
  const file = path.join(tmpRoot, name);
  fs.writeFileSync(file, `#!${process.execPath}\n${body}`, { mode: 0o755 });
  return file;
}

test("R-71 串行发出且第二发先于第一回、响应乱序累计与按 cid 独立结算", async () => {
  const sentOrder = [];
  const resolvers = new Map();
  let releaseFirstImages;
  const firstImagesGate = new Promise((r) => { releaseFirstImages = r; });

  const fakeClient = {
    closed: false,
    request(method, params) {
      assert.equal(method, "session/prompt");
      const text = params.prompt[0].text;
      sentOrder.push(text);
      return new Promise((resolve, reject) => {
        resolvers.set(text, { resolve, reject });
      });
    },
  };

  const group = createAcpPromptGroup({
    client: fakeClient,
    sessionId: "sess-prompt-order",
    promptTimeoutCfg: { timeoutMs: 5000 },
  });

  // 1. 第一发卡在异步图片解析，第二发随后入队：第二发绝不可抢在第一发之前发出
  group.enqueue({
    text: "first",
    resolveImages: async () => {
      await firstImagesGate;
      return [];
    },
    cid: null,
  });
  const ok2 = group.tryInject({
    item: { message: "second", cid: "cid-2" },
  });
  const ok3 = group.tryInject({
    item: { message: "third", cid: "cid-3" },
  });
  assert.equal(ok2, true);
  assert.equal(ok3, true);

  await new Promise((r) => setTimeout(r, 20));
  assert.deepEqual(sentOrder, [], "第一发尚未完成 dispatch 前，第二/三发必须串行等待发出");

  // 2. 放行第一发图片解析：第一发发出后立刻释放发送链，第二发和第三发在第一发尚未返回响应前就应发出！
  releaseFirstImages();
  await new Promise((r) => setTimeout(r, 25));
  assert.deepEqual(sentOrder, ["first", "second", "third"], "第二/三发必须在第一发响应返回前按顺序串行发出");
  assert.equal(group.inFlightCount, 3, "三条请求响应并发在途");

  // 3. 故意乱序返回响应：second -> third -> first
  const waitP = group.waitAll();
  resolvers.get("second").resolve({
    stopReason: "end_turn",
    usage: { input_tokens: 200, cache_read_input_tokens: 50, output_tokens: 30, context_tokens: 250 },
  });
  await new Promise((r) => setTimeout(r, 10));
  resolvers.get("third").resolve({
    stopReason: "end_turn",
    usage: { input_tokens: 50, cache_read_input_tokens: 10, output_tokens: 15, context_tokens: 320 },
  });
  await new Promise((r) => setTimeout(r, 10));
  resolvers.get("first").resolve({
    stopReason: "end_turn",
    usage: { input_tokens: 100, cache_read_input_tokens: 40, output_tokens: 20, context_tokens: 140 },
  });

  const mergedRes = await waitP;
  assert.equal(mergedRes.stopReason, "end_turn");
  assert.equal(mergedRes.usage.input_tokens, 350, "乱序响应的累加字段必须精确汇总");
  assert.equal(mergedRes.usage.cache_read_input_tokens, 100);
  assert.equal(mergedRes.usage.output_tokens, 65);
  assert.deepEqual(group.getOutcomesObject(), {
    "cid-2": "delivered",
    "cid-3": "delivered",
  });
  assert.equal(group.closed, true);
});

test("R-71 首错关闭入口、只发一次 cancel、排空期内分别结算 delivered 与 rejected", async () => {
  const resolvers = new Map();
  let cancelCount = 0;
  let closeCount = 0;
  let stragglersCalled = false;

  const fakeClient = {
    closed: false,
    request(method, params) {
      const text = params.prompt[0].text;
      return new Promise((resolve, reject) => {
        resolvers.set(text, { resolve, reject });
      });
    },
  };

  const group = createAcpPromptGroup({
    client: fakeClient,
    sessionId: "sess-first-err",
    promptTimeoutCfg: { timeoutMs: 5000 },
    injectDrainTimeoutMs: 200,
    sendCancelOnce: () => { cancelCount++; },
    onClose: () => { closeCount++; },
    onStragglers: () => { stragglersCalled = true; },
  });

  group.enqueue({ text: "p1", cid: null });
  assert.equal(group.tryInject({ item: { message: "p2", cid: "cid-ok" } }), true);
  assert.equal(group.tryInject({ item: { message: "p3", cid: "cid-rej" } }), true);
  await new Promise((r) => setTimeout(r, 20));

  const waitP = group.waitAll();
  // 第一发率先抛错（首错）
  resolvers.get("p1").reject(new Error("primary prompt boom"));
  await new Promise((r) => setTimeout(r, 15));

  // 首错发生后入口立即关闭，新插话被拒收
  assert.equal(group.closed, true);
  assert.equal(group.tryInject({ item: { message: "p4", cid: "cid-late" } }), false);
  assert.equal(cancelCount, 1, "首错应通知 cancel");

  // 排空期内 p2 成功、p3 拒绝
  resolvers.get("p2").resolve({ stopReason: "end_turn" });
  resolvers.get("p3").reject(new Error("p3 cancelled"));

  await assert.rejects(() => waitP, /primary prompt boom/);
  assert.equal(stragglersCalled, false, "排空期内全部结算不应判定为残留超时");
  assert.ok(closeCount >= 1);
  assert.deepEqual(group.getOutcomesObject(), {
    "cid-ok": "delivered",
    "cid-rej": "rejected",
  });
});

test("R-71 超时残留：排空超时后未决 cid 结算为 unknown 并回调强制销毁不归池", async () => {
  // 1. 隔离单测：验证排空限时边界与 unknown / onStragglers
  const resolvers = new Map();
  let stragglers = 0;
  const fakeClient = {
    closed: false,
    request(method, params) {
      const text = params.prompt[0].text;
      return new Promise((resolve, reject) => {
        resolvers.set(text, { resolve, reject });
      });
    },
  };
  const group = createAcpPromptGroup({
    client: fakeClient,
    sessionId: "sess-drain-timeout",
    promptTimeoutCfg: { timeoutMs: 5000 },
    injectDrainTimeoutMs: 60,
    onStragglers: () => { stragglers++; },
  });

  group.enqueue({ text: "main", cid: null });
  assert.equal(group.tryInject({ item: { message: "hang", cid: "cid-hang" } }), true);
  await new Promise((r) => setTimeout(r, 20));

  const t0 = Date.now();
  // Node 22 下纯内存 mock 仅剩 unref 排空定时器会提前退出事件循环，保活直至 waitAll 结算
  const keepAlive = setTimeout(() => {}, 2000);
  try {
    const waitP = group.waitAll();
    resolvers.get("main").reject(new Error("main failed"));
    await assert.rejects(() => waitP, /main failed/);
  } finally {
    clearTimeout(keepAlive);
  }
  const dt = Date.now() - t0;

  assert.ok(dt >= 45 && dt < 1500, `排空应在配置超时附近结束，实际 ${dt}ms`);
  assert.equal(stragglers, 1, "超时仍有残留请求必须触发 onStragglers");
  assert.deepEqual(group.getOutcomesObject(), { "cid-hang": "unknown" });

  // 2. 端到端 mock：首错 + 残留超时，即使 keepAlive: true 也必须强制销毁不归池
  const sid = `prompts-straggler-${crypto.randomUUID()}`;
  const script = writeMockScript("mock-straggler.cjs", `
const readline = require("node:readline");
const send = (o) => process.stdout.write(JSON.stringify(o) + "\\n");
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
let promptN = 0;
let firstId = null;
rl.on("close", () => process.exit(0));
rl.on("line", (line) => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") return send({ jsonrpc: "2.0", id: msg.id, result: { protocolVersion: 1, agentCapabilities: { sessionCapabilities: { resume: {} } } } });
  if (msg.method === "session/resume" || msg.method === "session/new") {
    return send({ jsonrpc: "2.0", id: msg.id, result: { sessionId: ${JSON.stringify(sid)}, models: { currentModelId: "gemini-4-neon" } } });
  }
  if (msg.method === "session/set_mode" || msg.method === "session/set_config_option") {
    return send({ jsonrpc: "2.0", id: msg.id, result: {} });
  }
  if (msg.method === "session/prompt") {
    promptN++;
    if (promptN === 1) {
      firstId = msg.id;
      return;
    }
    // 收到第二发注入后立刻让第一发报错，同时第二发故意永不回包触发排空超时
    send({ jsonrpc: "2.0", id: firstId, error: { code: -32000, message: "first prompt error" } });
    return;
  }
});
`);

  const run = { id: "r-straggler", bgList: [], bgTasks: 0 };
  let injected = false;
  const res = await runAcpTurn({
    bin: process.execPath,
    args: [script],
    cwd: tmpRoot,
    env: { ...process.env },
    sessionId: sid,
    prompt: "第一发",
    run,
    injectDrainTimeoutMs: 80,
    keepAlive: true,
    emit: (ev) => {
      if (!injected && ev.type === "phase" && ev.phase === "wait") {
        injected = true;
        setTimeout(() => {
          run.inject?.({ message: "第二发卡死", cid: "cid-e2e-hang" });
        }, 25);
      }
    },
  });

  assert.equal(res.ok, false);
  assert.match(String(res.error || ""), /first prompt error/);
  assert.deepEqual(res.injectOutcomes, { "cid-e2e-hang": "unknown" });
  assert.deepEqual(run.injectOutcomes, { "cid-e2e-hang": "unknown" });
  assert.equal(ACP_POOL.has(sid), false, "存在排空超时残留的进程必须强制销毁不归池");
  closeAcpSession(sid, { immediate: true });
});

test("R-71 权限待决拒收插话 + 媒体块 -32602 剥离重试 + mergePromptUsage 边界", async () => {
  let permPending = true;
  const reqPayloads = [];
  let callN = 0;
  const fakeClient = {
    closed: false,
    request(method, params) {
      reqPayloads.push(params.prompt);
      callN++;
      if (callN === 1) {
        return Promise.reject(Object.assign(new Error("invalid params"), { code: -32602 }));
      }
      return Promise.resolve({ stopReason: "end_turn", usage: { input_tokens: 10, output_tokens: 5 } });
    },
  };

  const group = createAcpPromptGroup({
    client: fakeClient,
    sessionId: "sess-perm-media",
    promptCaps: { audio: true },
    promptTimeoutCfg: { timeoutMs: 5000 },
    canAcceptInject: () => !permPending,
  });

  assert.equal(group.tryInject({ item: { message: "blocked by perm", cid: "c1" } }), false, "权限待决期间不得受理新插话");
  permPending = false;
  assert.equal(group.tryInject({ item: { message: "/compact", cid: "c-slash" } }), false, "slash 命令不得走普通注入");

  group.enqueue({
    text: "with audio",
    media: [{ kind: "audio", data: "AAAA", mimeType: "audio/mp3" }],
    cid: null,
  });
  const res = await group.waitAll();
  assert.equal(res.stopReason, "end_turn");
  assert.equal(reqPayloads.length, 2, "媒体块被 -32602 拒绝后应剥离媒体重试一次");
  assert.equal(reqPayloads[0].length, 2);
  assert.equal(reqPayloads[1].length, 1);

  assert.deepEqual(mergePromptUsage(null, { input_tokens: 12 }), { input_tokens: 12 });
  assert.deepEqual(mergePromptUsage({ input_tokens: 12 }, null), { input_tokens: 12 });
});
