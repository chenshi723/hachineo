import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { test, after } from "node:test";
import assert from "node:assert/strict";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const GW_DIR = path.resolve(HERE, "..", "gw");
const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "oai-teamwork-test-"));
const tmpWs = path.join(tmpHome, "ws");
fs.mkdirSync(tmpWs, { recursive: true });
process.env.CCAPP_TEST = "1";
process.env.CCAPP_HOME = tmpHome;
process.env.CCAPP_WORKSPACE = tmpWs;

const { CFG } = await import("../gw/config.mjs");
const { _setSealed } = await import("../gw/edition.mjs");
_setSealed(false);
const {
  DEFAULT_OPENAI_MAX_CONCURRENCY,
  closeOpenAiIngress,
  createBridgeLimiter,
  ensureOpenAiIngress,
  getOpenAiBridgeStats,
  normalizeMaxConcurrency,
  openAiIngressFor,
  parseMaxConcurrency,
  updateOpenAiConcurrency,
} = await import("../gw/openaicompat.mjs");
const { RUNS, registerAcpIdleBurstForProvider } = await import("../gw/runs.mjs");
const { providerById, upsertProvider } = await import("../gw/providers.mjs");
const { agyEnv } = await import("../gw/claude.mjs");
const { prepareAcpTurnInput } = await import("../gw/run.mjs");
const {
  RECURSION_GUARD_PLUGIN,
  TEAMWORK_COMPAT_PLUGIN,
  cleanupLegacyTeamworkGuards,
} = await import("../gw/teamwork-guard.mjs");
(await import("../gw/engine-agy-adapter.mjs")).bindAgyEnginePorts();

// openaicompat.mjs 的排队超时与冷却定时器是 unref 的；Node 22 的 node:test 看到事件环变空会把待决异步测试判成 cancelledByParent。
const keepAlive = setInterval(() => {}, 1000);
after(() => {
  clearInterval(keepAlive);
  closeOpenAiIngress();
  try { fs.rmSync(tmpHome, { recursive: true, force: true }); } catch {}
});

async function startUpstream(handler) {
  const srv = http.createServer(handler);
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  const { port } = srv.address();
  return {
    baseUrl: `http://127.0.0.1:${port}/v1`,
    close: () => new Promise((ok) => {
      try { srv.closeAllConnections?.(); } catch {}
      srv.close(() => ok());
    }),
  };
}

function readReqBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", (c) => chunks.push(c));
    req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    req.on("error", reject);
  });
}

// ── 1. createBridgeLimiter 调度器核心契约 ───────────────────────────────
test("createBridgeLimiter: 默认参数、Pre-Read 准入闸门、并发读体上限、热更新、取消/超时与关闭零泄露", async () => {
  assert.equal(DEFAULT_OPENAI_MAX_CONCURRENCY, 6);
  assert.equal(normalizeMaxConcurrency(undefined), 6);
  assert.equal(normalizeMaxConcurrency(0), 6);
  assert.equal(normalizeMaxConcurrency(17), 6);
  assert.equal(normalizeMaxConcurrency(1), 1);
  assert.equal(normalizeMaxConcurrency(16), 16);
  assert.equal(normalizeMaxConcurrency(true), 6);
  assert.equal(normalizeMaxConcurrency(false), 6);
  assert.equal(normalizeMaxConcurrency([8]), 6);
  assert.equal(normalizeMaxConcurrency(" 10 "), 10);
  assert.equal(parseMaxConcurrency(true), null);
  assert.equal(parseMaxConcurrency([4]), null);
  assert.equal(parseMaxConcurrency(" 12 "), 12);

  const def = createBridgeLimiter();
  assert.equal(def.stats().maxActive, 6);
  assert.equal(def.stats().maxQueue, 24);
  assert.equal(def.stats().maxQueueBytes, 48 * 1024 * 1024);
  assert.equal(def.stats().queueTimeoutMs, 90_000);
  def.close();

  // Pre-Read 闸门：并发读体上限 (maxActive + 4)、队满、字节预算
  const lim = createBridgeLimiter({ maxActive: 1, maxQueue: 2, maxQueueBytes: 1000, queueTimeoutMs: 120 });
  const r1 = await lim.acquire({ bytes: 100, priority: 0 });
  assert.equal(lim.stats().active, 1);

  // 排队 1 条（600 bytes）后，Pre-Read 检测到 600 + 500 > 1000 立即快拒 429
  const q1 = lim.acquire({ bytes: 600, priority: 1 });
  assert.equal(lim.stats().queued, 1);
  assert.equal(lim.stats().queuedBytes, 600);
  assert.throws(() => lim.enterRead(500), (e) => e.status === 429);

  // 允许在预算内进入 Pre-Read（300 bytes），同 tick 再来第 2 条读体将超队满 (1 queued + 1 readingQueued >= 2) 直接 429
  const leave1 = lim.enterRead(300);
  assert.throws(() => lim.enterRead(50), (e) => e.status === 429);
  leave1();
  leave1(); // 幂等
  assert.equal(lim.stats().reading, 0);

  // 客户端断连（signal.abort）同步摘除 waiter 并归零对应 queuedBytes
  const ac = new AbortController();
  const qAbort = lim.acquire({ bytes: 200, priority: 1, signal: ac.signal });
  assert.equal(lim.stats().queued, 2);
  assert.equal(lim.stats().queuedBytes, 800);
  ac.abort();
  await assert.rejects(qAbort, /aborted/);
  assert.equal(lim.stats().queued, 1);
  assert.equal(lim.stats().queuedBytes, 600);

  // 排队超时（queueTimeoutMs=120）返回 504 并清理 queuedBytes
  await assert.rejects(q1, (e) => e.status === 504);
  assert.equal(lim.stats().queued, 0);
  assert.equal(lim.stats().queuedBytes, 0);

  // 原地热更新 setMaxActive 调大时立即放行排队请求
  const qWake = lim.acquire({ bytes: 100, priority: 1 });
  assert.equal(lim.stats().queued, 1);
  lim.setMaxActive(2);
  const r2 = await qWake;
  assert.equal(lim.stats().active, 2);
  assert.equal(lim.stats().queued, 0);

  // 调小 maxActive 不掐断在途，只延迟后续排队
  lim.setMaxActive(1);
  const qHold = lim.acquire({ bytes: 100, priority: 0 });
  assert.equal(lim.stats().queued, 1);
  r2(); // active 2 -> 1，仍等于 maxActive=1，不放行
  assert.equal(lim.stats().active, 1);
  assert.equal(lim.stats().queued, 1);
  r1(); // active 1 -> 0，立即放行 qHold
  const r3 = await qHold;
  assert.equal(lim.stats().active, 1);
  assert.equal(lim.stats().queued, 0);

  // close() 立即清理所有排队 waiter
  const qClose = lim.acquire({ bytes: 250, priority: 1 });
  assert.equal(lim.stats().queued, 1);
  lim.close();
  await assert.rejects(qClose, (e) => e.status === 503);
  assert.equal(lim.stats().queued, 0);
  assert.equal(lim.stats().queuedBytes, 0);
  r3();

  // 并发读体上限：maxActive=1 -> maxReaders=5
  const limReaders = createBridgeLimiter({ maxActive: 1, maxQueue: 20, maxQueueBytes: 100_000 });
  const leaves = [];
  for (let i = 0; i < 5; i++) leaves.push(limReaders.enterRead(10));
  assert.throws(() => limReaders.enterRead(10), (e) => e.status === 429);
  for (const fn of leaves) fn();
  assert.equal(limReaders.stats().reading, 0);
  limReaders.close();
});

test("createBridgeLimiter: 主会话优先 + 连续 2 次高优防饥饿 + 429/503 错峰退避封顶与 200 归零", async () => {
  // 1) 主会话优先与 2:1 防饥饿
  const lim = createBridgeLimiter({ maxActive: 1, maxQueue: 16 });
  const hold = await lim.acquire({ priority: 0 });
  const order = [];
  const pN1 = lim.acquire({ priority: 1 }).then((rel) => { order.push("N1"); return rel; });
  const pN2 = lim.acquire({ priority: 1 }).then((rel) => { order.push("N2"); return rel; });
  const pH1 = lim.acquire({ priority: 0 }).then((rel) => { order.push("H1"); return rel; });
  const pH2 = lim.acquire({ priority: 0 }).then((rel) => { order.push("H2"); return rel; });
  const pH3 = lim.acquire({ priority: 0 }).then((rel) => { order.push("H3"); return rel; });

  hold();
  const r1 = await pH1; r1();
  const r2 = await pH2; r2();
  const r3 = await pN1; r3(); // 连续 2 次高优后强制放行常规队首防饥饿
  const r4 = await pH3; r4();
  const r5 = await pN2; r5();
  assert.deepEqual(order, ["H1", "H2", "N1", "H3", "N2"]);
  lim.close();

  // 2) 429/503 冷却退避：500..2000ms、连续失败封顶 5000ms、任意 200 归零
  let fakeNow = 10_000;
  let fakeRand = 0;
  const coolLim = createBridgeLimiter({
    maxActive: 2,
    now: () => fakeNow,
    rand: () => fakeRand,
  });
  const d1Min = coolLim.noteUpstreamThrottle(); // k=1, rand=0 -> 500
  assert.equal(d1Min, 500);
  coolLim.noteUpstreamSuccess();
  assert.equal(coolLim.stats().consecutiveThrottles, 0);
  assert.equal(coolLim.stats().cooldownUntil, 0);

  fakeRand = 1;
  const d1Max = coolLim.noteUpstreamThrottle(); // k=1, rand=1 -> 2000
  assert.equal(d1Max, 2000);
  const d2 = coolLim.noteUpstreamThrottle(); // k=2 -> 1000+1500=2500
  assert.equal(d2, 2500);
  const d3 = coolLim.noteUpstreamThrottle(); // k=3 -> 2000+1500=3500
  assert.equal(d3, 3500);
  const d4 = coolLim.noteUpstreamThrottle(); // k=4 -> min(5000, 4000+1500)=5000
  assert.equal(d4, 5000);
  const d5 = coolLim.noteUpstreamThrottle(); // 封顶 5000
  assert.equal(d5, 5000);
  coolLim.noteUpstreamSuccess();
  assert.equal(coolLim.stats().consecutiveThrottles, 0);
  assert.equal(coolLim.stats().cooldownUntil, 0);
  coolLim.close();
});

// ── 2. openaicompat.mjs HTTP 排队、取消、超时、防饥饿与协议修补 ─────────
test("openaicompat.mjs HTTP 集成：并发排队零 429、客户端断连清理、排队超时返回 504 JSON 与 429 冷却", async () => {
  let inFlight = 0;
  let peak = 0;
  let mode = "slow";
  let throttleFirst = true;
  const arrivals = [];
  const up = await startUpstream(async (req, res) => {
    const body = JSON.parse(await readReqBody(req));
    const tag = body.messages.at(-1)?.content || "";
    arrivals.push({ tag, at: Date.now() });
    inFlight++;
    peak = Math.max(peak, inFlight);
    try {
      if (mode === "throttle" && throttleFirst) {
        throttleFirst = false;
        res.writeHead(429, { "content-type": "application/json" });
        res.end(JSON.stringify({ error: { message: "rate limited" } }));
        return;
      }
      const delay = mode === "hold" ? 260 : 50;
      await new Promise((r) => setTimeout(r, delay));
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: `ok:${tag}` }, finish_reason: "stop" }] }));
    } finally {
      inFlight--;
    }
  });
  try {
    const p = { id: "openai", protocol: "openai", baseUrl: up.baseUrl, apiKey: "sk-queue-http-1234", defaultModel: "gpt-4o", maxConcurrency: 2 };
    const ing = await ensureOpenAiIngress(p, "", {
      limiterOpts: { maxQueue: 8, maxQueueBytes: 256 * 1024, queueTimeoutMs: 180, cooldownBaseMs: 80, cooldownMaxJitterMs: 100, cooldownCapMs: 200 },
    });

    const fire = (text, extra = {}) => fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      signal: extra.signal,
      body: JSON.stringify({
        ...(extra.subagent ? { systemInstruction: { parts: [{ text: "<subagent_reminder>child</subagent_reminder>" }] } } : {}),
        contents: [{ role: "user", parts: [{ text }] }],
      }),
    });

    // 1) 6 路并发在 maxActive=2 下排队全部 200，峰值严格 <= 2
    mode = "slow";
    const rAll = await Promise.all([1, 2, 3, 4, 5, 6].map((i) => fire(`req-${i}`)));
    for (const r of rAll) assert.equal(r.status, 200);
    assert.ok(peak <= 2, `上游峰值并发不得超过 maxActive=2，实际=${peak}`);
    const st1 = getOpenAiBridgeStats();
    assert.equal(st1.active, 0);
    assert.equal(st1.queued, 0);
    assert.equal(st1.queuedBytes, 0);

    // 2) 排队期间不提前写 200 头，超时准确吐 504 DEADLINE_EXCEEDED JSON；客户端断连同步扣减 queuedBytes
    mode = "hold";
    const hold1 = fire("hold-1");
    const hold2 = fire("hold-2");
    await new Promise((r) => setTimeout(r, 25));
    const ac = new AbortController();
    const cancelP = fire("cancel-me", { signal: ac.signal, subagent: true }).catch(() => null);
    const timeoutP = fire("timeout-me", { subagent: true });
    await new Promise((r) => setTimeout(r, 25));
    ac.abort();
    await cancelP;
    const rTimeout = await timeoutP;
    assert.equal(rTimeout.status, 504);
    const jTimeout = await rTimeout.json();
    assert.equal(jTimeout.error.status, "DEADLINE_EXCEEDED");
    assert.equal((await hold1).status, 200);
    assert.equal((await hold2).status, 200);
    const st2 = getOpenAiBridgeStats();
    assert.equal(st2.active, 0);
    assert.equal(st2.queued, 0);
    assert.equal(st2.queuedBytes, 0);

    // 3) Pre-Read 准入闸门（HTTP 层）：队满或 Content-Length 超出 maxQueueBytes 在进 readJson 前直接快拒 429，不打上游
    mode = "hold";
    arrivals.length = 0;
    const ingSmall = await ensureOpenAiIngress(
      { ...p, defaultModel: "gpt-4o-small-gate" },
      "",
      { limiterOpts: { maxQueue: 1, maxQueueBytes: 512, queueTimeoutMs: 500 } },
    );
    const smallHold1 = fetch(`${ingSmall.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ingSmall.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "s1" }] }] }),
    });
    const smallHold2 = fetch(`${ingSmall.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ingSmall.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text: "s2" }] }] }),
    });
    await new Promise((r) => setTimeout(r, 25));
    const bigPayload = JSON.stringify({ contents: [{ role: "user", parts: [{ text: "x".repeat(900) }] }] });
    const rPreReject = await fetch(`${ingSmall.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ingSmall.key, "content-type": "application/json" },
      body: bigPayload,
    });
    assert.equal(rPreReject.status, 429, "超队列字节预算的请求应在 Pre-Read 阶段直接返回 429");
    assert.equal((await smallHold1).status, 200);
    assert.equal((await smallHold2).status, 200);
    assert.equal(arrivals.length, 2, "Pre-Read 快拒的请求不得抵达上游");

    // 4) 上游 429 触发冷却，随后 200 立即归零冷却状态
    const ingCool = await ensureOpenAiIngress(p, "", {
      limiterOpts: { maxQueue: 8, maxQueueBytes: 256 * 1024, queueTimeoutMs: 500, cooldownBaseMs: 80, cooldownMaxJitterMs: 100, cooldownCapMs: 200 },
    });
    const fireCool = (text) => fetch(`${ingCool.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ingCool.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text }] }] }),
    });
    mode = "throttle";
    arrivals.length = 0;
    const r429 = await fireCool("hit-429");
    assert.equal(r429.status, 429);
    const tAfter429 = Date.now();
    const rAfterCool = await fireCool("after-cool");
    assert.equal(rAfterCool.status, 200);
    const secondArrival = arrivals.find((a) => a.tag === "after-cool");
    assert.ok(secondArrival && secondArrival.at - tAfter429 >= 65, "429 后应经共享冷却再发往上游");
    assert.equal(getOpenAiBridgeStats().consecutiveThrottles, 0);
    // 5) Transfer-Encoding: chunked（无 Content-Length）：队字节已满时 Pre-Read 直接 429；超预算 chunked 进 acquire 返回 429；读体中途断连不泄露 reading/queuedBytes
    mode = "hold";
    arrivals.length = 0;
    const ingChunk = await ensureOpenAiIngress(
      { ...p, defaultModel: "gpt-4o-chunk-gate", maxConcurrency: 1 },
      "",
      { limiterOpts: { maxQueue: 4, maxQueueBytes: 400, queueTimeoutMs: 500 } },
    );
    const postRaw = (text) => fetch(`${ingChunk.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ingChunk.key, "content-type": "application/json" },
      body: JSON.stringify({ contents: [{ role: "user", parts: [{ text }] }] }),
    });
    const sendChunked = (payloadStr, { abortMidway = false } = {}) => new Promise((resolve, reject) => {
      const u = new URL(`${ingChunk.url}/v1beta/models/gemini:generateContent`);
      const req = http.request({
        hostname: u.hostname,
        port: u.port,
        path: u.pathname,
        method: "POST",
        headers: {
          "x-goog-api-key": ingChunk.key,
          "content-type": "application/json",
          "transfer-encoding": "chunked",
        },
      }, (res) => {
        const cs = [];
        res.on("data", (c) => cs.push(c));
        res.on("end", () => resolve({ status: res.statusCode, body: Buffer.concat(cs).toString("utf8") }));
      });
      req.on("error", (err) => {
        if (abortMidway) resolve({ aborted: true, err });
        else reject(err);
      });
      if (abortMidway) {
        req.write(payloadStr.slice(0, 24));
        setTimeout(() => req.destroy(), 20);
      } else {
        req.write(payloadStr.slice(0, 32));
        req.end(payloadStr.slice(32));
      }
    });

    const chHold = postRaw("chunk-hold");
    await new Promise((r) => setTimeout(r, 25));
    // 中途断连的 chunked 请求不得造成 reading / queuedBytes 漂移
    const midAbort = await sendChunked(JSON.stringify({ contents: [{ role: "user", parts: [{ text: "mid-abort" }] }] }), { abortMidway: true });
    assert.equal(midAbort.aborted, true);
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(getOpenAiBridgeStats().reading, 0, "chunked 中途断连后 reading 应归零");

    // 无 Content-Length 的超预算 chunked 请求在 acquire 阶段被 429 拒绝且不打上游
    const bigChunk = await sendChunked(JSON.stringify({ contents: [{ role: "user", parts: [{ text: "c".repeat(600) }] }] }));
    assert.equal(bigChunk.status, 429);

    // 当 queuedBytes 已占满 maxQueueBytes（queuedBytes === 400）时，chunked(estBytes=0) 也在 Pre-Read 即刻 429
    const limSat = createBridgeLimiter({ maxActive: 1, maxQueue: 4, maxQueueBytes: 400 });
    const satHold = await limSat.acquire({ bytes: 100 });
    const satQ = limSat.acquire({ bytes: 400 });
    assert.throws(() => limSat.enterRead(0), (e) => e.status === 429, "队列字节预算已占满时 estBytes=0 也应在 Pre-Read 快拒 429");
    limSat.close();
    await assert.rejects(satQ, (e) => e.status === 503);
    satHold();

    assert.equal((await chHold).status, 200);
    assert.equal(arrivals.length, 1, "chunked 超预算与断连请求均不得抵达上游");
    const stEnd = getOpenAiBridgeStats();
    assert.equal(stEnd.active, 0);
    assert.equal(stEnd.reading, 0);
    assert.equal(stEnd.queued, 0);
    assert.equal(stEnd.queuedBytes, 0);
  } finally {
    closeOpenAiIngress();
    await up.close();
  }
});

test("openaicompat.mjs 协议修补：纯 thoughtSignature 跳过、fileData 仍报 400、交错 tool 结果顺延与 max_tokens 超限降级", async () => {
  const captured = [];
  let mode = "ok";
  const up = await startUpstream(async (req, res) => {
    const body = JSON.parse(await readReqBody(req));
    captured.push(body);
    if (mode === "cap_range" && body.max_tokens > 8192) {
      res.writeHead(400, { "content-type": "application/json" });
      return res.end(JSON.stringify({ error: { message: "Invalid max_tokens value, the valid range of max_tokens is [1, 8192]" } }));
    }
    if (mode === "cap_mct") {
      if ("max_tokens" in body) {
        res.writeHead(400, { "content-type": "application/json" });
        return res.end(JSON.stringify({ error: { message: "Unsupported parameter: 'max_tokens'. Use 'max_completion_tokens' instead." } }));
      }
      if (body.max_completion_tokens > 16384) {
        res.writeHead(400, { "content-type": "application/json" });
        return res.end(JSON.stringify({ error: { message: "Invalid 'max_completion_tokens': must be <= 16384, got 65535" } }));
      }
    }
    if (mode === "cap_omit" && "max_tokens" in body) {
      res.writeHead(400, { "content-type": "application/json" });
      return res.end(JSON.stringify({ error: { message: "max_tokens is too large for this model" } }));
    }
    if (mode === "cap_between" && body.max_tokens > 8192) {
      res.writeHead(400, { "content-type": "application/json" });
      return res.end(JSON.stringify({ error: { message: "Invalid max_tokens: must be between 1 and 8192" } }));
    }
    if (mode === "cap_max_of" && body.max_tokens > 8192) {
      res.writeHead(400, { "content-type": "application/json" });
      return res.end(JSON.stringify({ error: { message: "max_tokens: 65535 is greater than the maximum of 8192" } }));
    }
    if (mode === "cap_zh" && body.max_tokens > 4096) {
      res.writeHead(400, { "content-type": "application/json" });
      return res.end(JSON.stringify({ error: { message: "max_tokens 超过最大限制 4096" } }));
    }
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "ok" }, finish_reason: "stop" }] }));
  });
  try {
    const p = { id: "openai", protocol: "openai", baseUrl: up.baseUrl, apiKey: "sk-compat-patch-1234", defaultModel: "gpt-4o" };
    const ing = await ensureOpenAiIngress(p);
    const post = (payload) => fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify(payload),
    });

    // 1) 纯 thoughtSignature / thought_signature 空块跳过，但 fileData（即便带 thoughtSignature）仍报 400
    captured.length = 0;
    const rSig = await post({
      contents: [
        { role: "user", parts: [{ text: "hi" }] },
        { role: "model", parts: [{ thoughtSignature: "sig-camel" }, { thought_signature: "sig-snake" }, { text: "reply" }] },
        { role: "user", parts: [{ text: "next" }] },
      ],
    });
    assert.equal(rSig.status, 200);
    assert.equal(captured[0].messages[1].content, "reply");

    const rFileData = await post({
      contents: [{ role: "user", parts: [{ fileData: { mimeType: "application/pdf", fileUri: "gs://b/a.pdf" }, thoughtSignature: "sig" }] }],
    });
    assert.equal(rFileData.status, 400, "fileData 必须继续返回 HTTP 400");

    // role:"model" 的 functionResponse 附带纯 thoughtSignature 占位块不得误判为 assistant 报 400
    captured.length = 0;
    const rRespWithSig = await post({
      contents: [
        { role: "user", parts: [{ text: "call" }] },
        { role: "model", parts: [{ functionCall: { id: "cs1", name: "read_file", args: {} } }] },
        { role: "model", parts: [{ functionResponse: { id: "cs1", name: "read_file", response: { ok: 1 } } }, { thoughtSignature: "sig-tail" }] },
      ],
    });
    assert.equal(rRespWithSig.status, 200);
    assert.equal(captured[0].messages[2].role, "tool");
    assert.equal(captured[0].messages[2].tool_call_id, "cs1");

    // 2) 并行工具结果与 <SYSTEM_MESSAGE> 交错（同帧 + 跨帧）：顺延至全部 tool 消息之后合并发出
    captured.length = 0;
    const rInterleaved = await post({
      contents: [
        { role: "user", parts: [{ text: "go" }] },
        {
          role: "model",
          parts: [
            { functionCall: { id: "c1", name: "read_file", args: { path: "a" } } },
            { functionCall: { id: "c2", name: "read_file", args: { path: "b" } } },
          ],
        },
        {
          role: "user",
          parts: [
            { functionResponse: { id: "c1", name: "read_file", response: { ok: 1 } } },
            { text: "<SYSTEM_MESSAGE>subagent-1 finished</SYSTEM_MESSAGE>" },
          ],
        },
        { role: "user", parts: [{ text: "<SYSTEM_MESSAGE>subagent-2 finished</SYSTEM_MESSAGE>" }] },
        { role: "model", parts: [{ functionResponse: { id: "c2", name: "read_file", response: { ok: 2 } } }] },
      ],
    });
    assert.equal(rInterleaved.status, 200);
    const msgs = captured[0].messages;
    assert.equal(msgs[2].role, "tool");
    assert.equal(msgs[2].tool_call_id, "c1");
    assert.equal(msgs[3].role, "tool");
    assert.equal(msgs[3].tool_call_id, "c2");
    assert.equal(msgs[4].role, "user");
    assert.ok(msgs[4].content.includes("subagent-1 finished"));
    assert.ok(msgs[4].content.includes("subagent-2 finished"));

    // 末帧同时携带最后一条 functionResponse 与文本时，与前面顺延的文本用换行分隔而非粘连
    captured.length = 0;
    const rInterleavedFinal = await post({
      contents: [
        { role: "user", parts: [{ text: "go" }] },
        {
          role: "model",
          parts: [
            { functionCall: { id: "f1", name: "read_file", args: {} } },
            { functionCall: { id: "f2", name: "read_file", args: {} } },
          ],
        },
        {
          role: "user",
          parts: [
            { functionResponse: { id: "f1", name: "read_file", response: { ok: 1 } } },
            { text: "<SYSTEM_MESSAGE>m1</SYSTEM_MESSAGE>" },
          ],
        },
        {
          role: "user",
          parts: [
            { functionResponse: { id: "f2", name: "read_file", response: { ok: 2 } } },
            { text: "<SYSTEM_MESSAGE>m2</SYSTEM_MESSAGE>" },
          ],
        },
      ],
    });
    assert.equal(rInterleavedFinal.status, 200);
    assert.equal(captured[0].messages[4].content, "<SYSTEM_MESSAGE>m1</SYSTEM_MESSAGE>\n<SYSTEM_MESSAGE>m2</SYSTEM_MESSAGE>");

    // 缺失 tool result 仍返回 400
    const rMissing = await post({
      contents: [
        { role: "user", parts: [{ text: "go" }] },
        { role: "model", parts: [{ functionCall: { id: "c1", name: "read_file", args: {} } }] },
        { role: "user", parts: [{ text: "no tool result" }] },
      ],
    });
    assert.equal(rMissing.status, 400);

    // 3) max_tokens / max_completion_tokens 超限 400 自动降级
    mode = "cap_range";
    captured.length = 0;
    const rCap1 = await post({ generationConfig: { maxOutputTokens: 65535 }, contents: [{ role: "user", parts: [{ text: "hi" }] }] });
    assert.equal(rCap1.status, 200);
    assert.equal(captured.length, 2);
    assert.equal(captured[1].max_tokens, 8192);

    mode = "cap_mct";
    captured.length = 0;
    const rCap2 = await post({ generationConfig: { maxOutputTokens: 65535 }, contents: [{ role: "user", parts: [{ text: "hi" }] }] });
    assert.equal(rCap2.status, 200);
    assert.equal(captured.length, 3);
    assert.equal(captured[2].max_completion_tokens, 16384);
    assert.equal("max_tokens" in captured[2], false);

    mode = "cap_omit";
    captured.length = 0;
    const rCap3 = await post({ generationConfig: { maxOutputTokens: 65535 }, contents: [{ role: "user", parts: [{ text: "hi" }] }] });
    assert.equal(rCap3.status, 200);
    assert.equal(captured.length, 2);
    assert.equal("max_tokens" in captured[1], false);

    mode = "cap_between";
    captured.length = 0;
    const rCap4 = await post({ generationConfig: { maxOutputTokens: 65535 }, contents: [{ role: "user", parts: [{ text: "hi" }] }] });
    assert.equal(rCap4.status, 200);
    assert.equal(captured.length, 2);
    assert.equal(captured[1].max_tokens, 8192);

    mode = "cap_max_of";
    captured.length = 0;
    const rCap5 = await post({ generationConfig: { maxOutputTokens: 65535 }, contents: [{ role: "user", parts: [{ text: "hi" }] }] });
    assert.equal(rCap5.status, 200);
    assert.equal(captured.length, 2);
    assert.equal(captured[1].max_tokens, 8192);

    mode = "cap_zh";
    captured.length = 0;
    const rCap6 = await post({ generationConfig: { maxOutputTokens: 65535 }, contents: [{ role: "user", parts: [{ text: "hi" }] }] });
    assert.equal(rCap6.status, 200);
    assert.equal(captured.length, 2);
    assert.equal(captured[1].max_tokens, 4096);
  } finally {
    closeOpenAiIngress();
    await up.close();
  }
});

test("openaicompat.mjs 工具声明原样透传（不再做团队/防套娃裁剪）且保留 allowedFunctionNames 校验", async () => {
  const captured = [];
  const up = await startUpstream(async (req, res) => {
    captured.push(JSON.parse(await readReqBody(req)));
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "ok" }, finish_reason: "stop" }] }));
  });
  const baseTools = [
    {
      functionDeclarations: [
        { name: "read_file" },
        { name: "run_workflow" },
        { name: "invoke_subagent" },
        { name: "define_subagent" },
        { name: "manage_subagents" },
        { name: "swarm" },
      ],
    },
  ];
  try {
    const p = { id: "openai", protocol: "openai", baseUrl: up.baseUrl, apiKey: "sk-pass-12345678", defaultModel: "gpt-4o" };
    const ing = await ensureOpenAiIngress(p);
    const post = (payload) => fetch(`${ing.url}/v1beta/models/gemini:generateContent`, {
      method: "POST",
      headers: { "x-goog-api-key": ing.key, "content-type": "application/json" },
      body: JSON.stringify(payload),
    });
    const toolNames = (idx) => (captured[idx]?.tools || []).map((t) => t.function.name);

    captured.length = 0;
    assert.equal((await post({ tools: baseTools, contents: [{ role: "user", parts: [{ text: "hello" }] }] })).status, 200);
    assert.deepEqual(toolNames(0), ["read_file", "run_workflow", "invoke_subagent", "define_subagent", "manage_subagents", "swarm"]);

    captured.length = 0;
    assert.equal((await post({
      systemInstruction: { parts: [{ text: "<subagent_reminder>sub</subagent_reminder>" }] },
      tools: baseTools,
      contents: [{ role: "user", parts: [{ text: "do slice" }] }],
    })).status, 200);
    assert.deepEqual(toolNames(0), ["read_file", "run_workflow", "invoke_subagent", "define_subagent", "manage_subagents", "swarm"]);

    const rBadAllow = await post({
      tools: baseTools,
      toolConfig: { functionCallingConfig: { mode: "ANY", allowedFunctionNames: ["not_declared"] } },
      contents: [{ role: "user", parts: [{ text: "hi" }] }],
    });
    assert.equal(rBadAllow.status, 400);
  } finally {
    closeOpenAiIngress();
    await up.close();
  }
});

// ── 3. 开发版 providers.mjs maxConcurrency 热更新零 409 与纯净 agyEnv ──
test("开发版 providers.mjs maxConcurrency 默认 6、范围校验、原地热更新零 409 且 agyEnv 不再注入团队守卫变量", async () => {
  const up = await startUpstream((req, res) => {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "ok" }, finish_reason: "stop" }] }));
  });
  try {
    assert.equal(providerById("openai").maxConcurrency, 6);
    const saved = upsertProvider("openai", { baseUrl: up.baseUrl, defaultModel: "gpt-4o", apiKey: "sk-hot-conc-12345678" });
    assert.equal(saved.ok, true);
    assert.equal(saved.provider.maxConcurrency, 6);
    assert.equal("allowWorkflow" in saved.provider, false);

    for (const bad of [0, -1, 17, 2.5, "abc", true, false, [4], {}]) {
      const r = upsertProvider("openai", { maxConcurrency: bad });
      assert.equal(r.error, "bad_max_concurrency", `maxConcurrency=${JSON.stringify(bad)} 应拒绝`);
    }
    const rStrNum = upsertProvider("openai", { maxConcurrency: " 9 " });
    assert.equal(rStrNum.ok, true);
    assert.equal(rStrNum.provider.maxConcurrency, 9);
    const rBlankReset = upsertProvider("openai", { maxConcurrency: "   " });
    assert.equal(rBlankReset.ok, true);
    assert.equal(rBlankReset.provider.maxConcurrency, 6);

    const p0 = providerById("openai");
    const ing0 = await ensureOpenAiIngress(p0);
    assert.equal(getOpenAiBridgeStats().maxActive, 6);

    RUNS.set("hot-conc-run", { id: "hot-conc-run", provider: "openai", ended: false });
    registerAcpIdleBurstForProvider((pid) => pid === "openai");
    try {
      const rHot = upsertProvider("openai", { maxConcurrency: 12 });
      assert.equal(rHot.ok, true);
      assert.equal(rHot.status, undefined);
      assert.equal(rHot.provider.maxConcurrency, 12);
      assert.equal(getOpenAiBridgeStats().maxActive, 12);
      const ingAfter = openAiIngressFor(providerById("openai"));
      assert.equal(ingAfter?.port, ing0.port, "改并发不得重建本地桥端口");
      assert.equal(ingAfter?.key, ing0.key, "改并发不得换发本地一次性密钥");

      const rReset = upsertProvider("openai", { maxConcurrency: "" });
      assert.equal(rReset.ok, true);
      assert.equal(rReset.provider.maxConcurrency, 6);
      assert.equal(getOpenAiBridgeStats().maxActive, 6);

      const rModelBusy = upsertProvider("openai", { defaultModel: "gpt-4.1" });
      assert.equal(rModelBusy.status, 409);
    } finally {
      registerAcpIdleBurstForProvider(null);
      RUNS.delete("hot-conc-run");
    }

    const pOpenAi = providerById("openai");
    const envOai = agyEnv({ provider: pOpenAi, sync: false });
    assert.equal(envOai.AGY_CLI_MODEL_API_MAX_RETRIES, "3");
    assert.equal(envOai.CCAPP_PROTOCOL, undefined);
    assert.equal(envOai.CCAPP_MANAGED_PLUGINS_VER, undefined);
    assert.equal(envOai.CCAPP_OPENAI_ALLOW_WORKFLOW, undefined);

    const envOaiCustom = agyEnv({ provider: { ...pOpenAi, extraEnv: { AGY_CLI_MODEL_API_MAX_RETRIES: "5" } }, sync: false });
    assert.equal(envOaiCustom.AGY_CLI_MODEL_API_MAX_RETRIES, "5");
  } finally {
    closeOpenAiIngress();
    upsertProvider("openai", { clearKey: true });
    await up.close();
  }
});

test("openaicompat.mjs CCAPP_OPENAI_MAX_CONCURRENCY 环境变量覆盖与防御性 sig 校验", async () => {
  const up = await startUpstream((req, res) => {
    res.writeHead(200, { "content-type": "application/json" });
    res.end(JSON.stringify({ choices: [{ index: 0, message: { role: "assistant", content: "ok" }, finish_reason: "stop" }] }));
  });
  const prevEnv = process.env.CCAPP_OPENAI_MAX_CONCURRENCY;
  try {
    const pA = { id: "openai", protocol: "openai", baseUrl: up.baseUrl, apiKey: "sk-sig-a-12345678", defaultModel: "gpt-4o", maxConcurrency: 10 };
    const pOtherModel = { ...pA, defaultModel: "gpt-4.1" };
    const pOtherKey = { ...pA, apiKey: "sk-sig-b-87654321" };
    const pOtherUrl = { ...pA, baseUrl: "http://127.0.0.1:1/v1" };
    const pGemini = { id: "gemini-key", protocol: "gemini", apiKey: "AIza-1234" };
    const pBroken = { id: "openai", protocol: "openai", baseUrl: "not-a-url", apiKey: "", defaultModel: "" };

    process.env.CCAPP_OPENAI_MAX_CONCURRENCY = "3";
    const ingEnv = await ensureOpenAiIngress(pA);
    assert.equal(getOpenAiBridgeStats().maxActive, 3, "CCAPP_OPENAI_MAX_CONCURRENCY 应覆盖 p.maxConcurrency");

    const rEnvUpdate = updateOpenAiConcurrency(12, pA);
    assert.equal(rEnvUpdate.updated, true);
    assert.equal(rEnvUpdate.maxActive, 3);
    assert.equal(getOpenAiBridgeStats().maxActive, 3);

    for (const badEnv of ["0", "17", "abc", ""]) {
      process.env.CCAPP_OPENAI_MAX_CONCURRENCY = badEnv;
      const ingSync = await ensureOpenAiIngress(pA);
      assert.equal(ingSync.port, ingEnv.port, "仅改并发不重建桥");
      assert.equal(getOpenAiBridgeStats().maxActive, 10, `无效 CCAPP_OPENAI_MAX_CONCURRENCY=${JSON.stringify(badEnv)} 应回退 p.maxConcurrency=10`);
    }
    delete process.env.CCAPP_OPENAI_MAX_CONCURRENCY;

    for (const mismatch of [pOtherModel, pOtherKey, pOtherUrl, pGemini, pBroken, null]) {
      const rC = updateOpenAiConcurrency(2, mismatch);
      assert.equal(rC.updated, false, "不匹配的 p 不得热更新并发上限");
      assert.equal(getOpenAiBridgeStats().maxActive, 10);
    }

    const rMatchC = updateOpenAiConcurrency(7, pA);
    assert.equal(rMatchC.updated, true);
    assert.equal(rMatchC.maxActive, 7);
    assert.equal(getOpenAiBridgeStats().maxActive, 7);

    assert.equal(updateOpenAiConcurrency(5).updated, true);
    assert.equal(getOpenAiBridgeStats().maxActive, 5);

    const saved = upsertProvider("openai", { baseUrl: up.baseUrl, defaultModel: "gpt-4.1-mini", apiKey: "sk-prov-other-1234", maxConcurrency: 4 });
    assert.equal(saved.ok, true);
    await ensureOpenAiIngress(pA);
    assert.equal(getOpenAiBridgeStats().maxActive, 10);
    const rUp = upsertProvider("openai", { maxConcurrency: 2 });
    assert.equal(rUp.ok, true);
    assert.equal(getOpenAiBridgeStats().maxActive, 10, "providers.mjs 更新不匹配端点时不得误改当前运行中入口的并发");
  } finally {
    if (prevEnv === undefined) delete process.env.CCAPP_OPENAI_MAX_CONCURRENCY;
    else process.env.CCAPP_OPENAI_MAX_CONCURRENCY = prevEnv;
    closeOpenAiIngress();
    upsertProvider("openai", { clearKey: true });
    await up.close();
  }
});

// ── 4. 升级自动卸载旧版托管团队/防套娃插件与 hooks.json 自管条目 ──────
test("cleanupLegacyTeamworkGuards: 卸载旧插件/缓存、精准摘除自管钩子并保留用户配置、空壳删文件、幂等、禁软链与防误删", () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "hm-guard-clean-"));
  try {
    const cfgDir = path.join(home, ".gemini", "config");
    const pluginsDir = path.join(cfgDir, "plugins");
    const twDir = path.join(pluginsDir, TEAMWORK_COMPAT_PLUGIN);
    const rgDir = path.join(pluginsDir, RECURSION_GUARD_PLUGIN);
    const userPlugDir = path.join(pluginsDir, "my-custom-plugin");
    const cacheDir = path.join(home, ".cache", RECURSION_GUARD_PLUGIN);
    const hooksPath = path.join(cfgDir, "hooks.json");

    fs.mkdirSync(path.join(twDir, "agents"), { recursive: true });
    fs.mkdirSync(path.join(twDir, "rules"), { recursive: true });
    fs.writeFileSync(path.join(twDir, "plugin.json"), JSON.stringify({ name: TEAMWORK_COMPAT_PLUGIN, managedBy: "HachiNeo" }));
    fs.writeFileSync(path.join(twDir, "rules", "AGENTS.md"), "# legacy rule");

    fs.mkdirSync(rgDir, { recursive: true });
    fs.writeFileSync(path.join(rgDir, "plugin.json"), JSON.stringify({ name: RECURSION_GUARD_PLUGIN, managedBy: "HachiNeo" }));
    fs.writeFileSync(path.join(rgDir, "guard.mjs"), "// legacy guard");

    fs.mkdirSync(userPlugDir, { recursive: true });
    fs.writeFileSync(path.join(userPlugDir, "plugin.json"), JSON.stringify({ name: "my-custom-plugin" }));

    fs.mkdirSync(cacheDir, { recursive: true });
    fs.writeFileSync(path.join(cacheDir, "budget.json"), "{}");

    // 预置混合用户钩子与 HachiNeo 自管钩子
    fs.writeFileSync(hooksPath, JSON.stringify({
      customTop: "keep-me",
      hooks: {
        PreToolUse: [
          { matcher: "run_command", hooks: [{ type: "command", command: "echo user-hook" }] },
          {
            matcher: "run_workflow|invoke_subagent|define_subagent|swarm",
            hooks: [{ type: "command", command: `node '${path.join(rgDir, "guard.mjs")}'`, timeout: 10 }],
            _managedBy: "HachiNeo",
            _managedId: RECURSION_GUARD_PLUGIN,
          },
        ],
        PostToolUse: [{ matcher: "*", hooks: [{ type: "command", command: "echo post" }] }],
      },
    }, null, 2));

    const r1 = cleanupLegacyTeamworkGuards(home);
    assert.equal(r1.changed, true);
    assert.deepEqual(r1.removedPlugins.sort(), [RECURSION_GUARD_PLUGIN, TEAMWORK_COMPAT_PLUGIN]);
    assert.equal(r1.hooksRemoved, 1);
    assert.equal(r1.hooksDeleted, false);
    assert.equal(r1.cacheRemoved, true);
    assert.equal(fs.existsSync(twDir), false);
    assert.equal(fs.existsSync(rgDir), false);
    assert.equal(fs.existsSync(cacheDir), false);
    assert.equal(fs.existsSync(userPlugDir), true, "用户自有插件绝不能删");

    const hooksAfter = JSON.parse(fs.readFileSync(hooksPath, "utf8"));
    assert.equal(hooksAfter.customTop, "keep-me");
    assert.equal(hooksAfter.hooks.PreToolUse.length, 1);
    assert.equal(hooksAfter.hooks.PreToolUse[0].matcher, "run_command");
    assert.equal(hooksAfter.hooks.PostToolUse.length, 1);

    // 二次运行严格幂等
    const r2 = cleanupLegacyTeamworkGuards(home);
    assert.equal(r2.changed, false);
    assert.equal(r2.hooksRemoved, 0);

    // 仅含 HachiNeo 自管条目的 hooks.json 摘除后直接删掉空壳文件
    fs.writeFileSync(hooksPath, JSON.stringify({
      hooks: {
        PreToolUse: [
          {
            matcher: "run_workflow",
            hooks: [{ type: "command", command: `node ${rgDir}/guard.mjs` }],
            _managedBy: "HachiNeo",
            _managedId: RECURSION_GUARD_PLUGIN,
          },
        ],
      },
    }));
    const rEmpty = cleanupLegacyTeamworkGuards(home);
    assert.equal(rEmpty.changed, true);
    assert.equal(rEmpty.hooksDeleted, true);
    assert.equal(fs.existsSync(hooksPath), false, "摘空后的 hooks.json 应删除不留空壳");

    // 坏 JSON 的 hooks.json 绝不覆盖
    const badRaw = "{ broken json";
    fs.writeFileSync(hooksPath, badRaw);
    const rBad = cleanupLegacyTeamworkGuards(home);
    assert.equal(rBad.changed, false);
    assert.equal(rBad.skipped?.hooks, "bad-json");
    assert.equal(fs.readFileSync(hooksPath, "utf8"), badRaw);

    // 非自管同名插件目录绝不删除
    fs.mkdirSync(twDir, { recursive: true });
    fs.writeFileSync(path.join(twDir, "plugin.json"), JSON.stringify({ name: TEAMWORK_COMPAT_PLUGIN }));
    const rUnm = cleanupLegacyTeamworkGuards(home);
    assert.equal(rUnm.skipped?.[TEAMWORK_COMPAT_PLUGIN], "unmanaged");
    assert.equal(fs.existsSync(twDir), true);

    // 符号链接目标绝不跟随删除
    const victimDir = fs.mkdtempSync(path.join(os.tmpdir(), "hm-victim-"));
    try {
      fs.writeFileSync(path.join(victimDir, "plugin.json"), JSON.stringify({ name: RECURSION_GUARD_PLUGIN, managedBy: "HachiNeo" }));
      fs.symlinkSync(victimDir, rgDir);
      const rSym = cleanupLegacyTeamworkGuards(home);
      assert.equal(rSym.skipped?.[RECURSION_GUARD_PLUGIN], "symlink");
      assert.equal(fs.existsSync(path.join(victimDir, "plugin.json")), true, "绝不能顺着软链删目标");
    } finally {
      fs.rmSync(victimDir, { recursive: true, force: true });
    }
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});

// ── 5. /teamwork 与 /boost 全模式 100% 原样透传（不再注入兼容提示词） ──
test("prepareAcpTurnInput: OAuth / Gemini Key / 开发版 OpenAI 下 /teamwork 与 /boost 均原样透传不展开", () => {
  const providers = [
    { id: "antigravity", login: true, authType: "oauth-personal" },
    { id: "gemini-key", authType: "gemini-api-key", authStyle: "gemini-api-key", apiKey: "AIza-test-key" },
    { id: "openai", protocol: "openai", baseUrl: "http://127.0.0.1:9/v1", apiKey: "sk-12345678", defaultModel: "gpt-4o" },
  ];
  for (const P of providers) {
    for (const cmd of ["/teamwork 拆分模块并行审计", "/boost 验证这个结论"]) {
      const prep = prepareAcpTurnInput(cmd, { cwd: tmpWs, P, syncOnly: true });
      assert.equal(prep.isSlashCmd, true, `${P.id} 下 ${cmd} 应保持斜杠命令透传`);
      assert.equal(prep.acpPrompt, cmd, `${P.id} 下不得改写为兼容提示词`);
      assert.equal(prep.note, undefined, `${P.id} 下不得附加 compatNote`);
    }
  }
});

// ── 6. 正式发行版（默认 SEALED = true）端到端封口与老用户升级全链路清理 ──
test("正式发行版默认 SEALED=true：老用户升级自动清理旧 openai 配置/密钥/会话/项目/定时任务与旧托管插件，并硬拒所有 openai 入口", () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "hm-sealed-upgrade-"));
  const ws = path.join(home, "ws");
  try {
    fs.mkdirSync(ws, { recursive: true });
    fs.mkdirSync(path.join(home, ".cache"), { recursive: true });
    fs.writeFileSync(path.join(home, ".cache", "ccapp-key-openai"), "sk-old-cache");
    fs.writeFileSync(path.join(home, ".cache", "ccapp-key-term-openai"), "sk-old-term");

    // 预置旧版配置：active=openai、带旧 OpenAI Key、另留一家有效 gemini-custom
    fs.writeFileSync(path.join(home, "ccapp-providers.json"), JSON.stringify({
      active: "openai",
      providers: {
        openai: {
          protocol: "openai",
          baseUrl: "https://api.openai.com/v1",
          apiKey: "sk-legacy-secret-12345678",
          defaultModel: "gpt-4o",
          extraModels: [{ id: "o3-mini", contextWindow: 200000 }],
          allowWorkflow: true,
        },
        "gemini-custom": {
          protocol: "gemini",
          baseUrl: "https://proxy.example.com",
          apiKey: "AIza-keep-me",
          defaultModel: "gemini-3.8-flash",
        },
      },
    }, null, 2));

    fs.writeFileSync(path.join(home, "ccapp-settings.json"), JSON.stringify({
      provider: "openai",
      model: "gpt-4o",
      effort: "high",
      titleModel: "o3-mini",
    }));

    fs.writeFileSync(path.join(home, "ccapp-session-models.json"), JSON.stringify({
      "sess-old-oai": { provider: "openai", model: "gpt-4o", effort: "high", at: 1000 },
      "sess-keep-agy": { provider: "antigravity", model: "gemini-4-neon", effort: "high", at: 2000 },
    }));

    fs.writeFileSync(path.join(home, "ccapp-projects.json"), JSON.stringify([
      { id: "proj-1", name: "P1", path: ws, provider: "openai", model: "gpt-4o" },
    ]));

    fs.writeFileSync(path.join(home, "ccapp-sched.json"), JSON.stringify({
      tasks: [
        { id: "task-1", name: "T1", cwd: ws, prompt: "hi", on: false, provider: "openai", model: "gpt-4o" },
      ],
    }));

    // 预置旧版托管插件与 hooks.json
    const cfgDir = path.join(home, ".gemini", "config");
    const twDir = path.join(cfgDir, "plugins", TEAMWORK_COMPAT_PLUGIN);
    const rgDir = path.join(cfgDir, "plugins", RECURSION_GUARD_PLUGIN);
    fs.mkdirSync(twDir, { recursive: true });
    fs.mkdirSync(rgDir, { recursive: true });
    fs.writeFileSync(path.join(twDir, "plugin.json"), JSON.stringify({ name: TEAMWORK_COMPAT_PLUGIN, managedBy: "HachiNeo" }));
    fs.writeFileSync(path.join(rgDir, "plugin.json"), JSON.stringify({ name: RECURSION_GUARD_PLUGIN, managedBy: "HachiNeo" }));
    fs.writeFileSync(path.join(cfgDir, "hooks.json"), JSON.stringify({
      hooks: {
        PreToolUse: [
          { matcher: "run_command", hooks: [{ type: "command", command: "echo user" }] },
          { matcher: "run_workflow", hooks: [{ type: "command", command: "node guard.mjs" }], _managedBy: "HachiNeo", _managedId: RECURSION_GUARD_PLUGIN },
        ],
      },
    }));

    const probe = `
      import assert from "node:assert/strict";
      import fs from "node:fs";
      import path from "node:path";
      import { Readable } from "node:stream";
      const gw = ${JSON.stringify(GW_DIR)};
      const { sealed } = await import(path.join(gw, "edition.mjs"));
      const prov = await import(path.join(gw, "providers.mjs"));
      const { SETTINGS } = await import(path.join(gw, "settings-store.mjs"));
      const { routeSettings } = await import(path.join(gw, "settings.mjs"));
      const { sessModel } = await import(path.join(gw, "sessmodel.mjs"));
      const { projectById, projectDefaults } = await import(path.join(gw, "projects.mjs"));
      const { migrateHiddenTaskPins } = await import(path.join(gw, "sched.mjs"));
      const { ensureOpenAiIngress, openAiIngressFor } = await import(path.join(gw, "openaicompat.mjs"));
      const { cleanupLegacyTeamworkGuards } = await import(path.join(gw, "teamwork-guard.mjs"));
  (await import(path.join(gw, "engine-agy-adapter.mjs"))).bindAgyEnginePorts();

      assert.equal(sealed(), true, "默认必须是正式发行版 SEALED=true");
      assert.equal(prov.isOpenAiDevEnabled(), false);
      assert.equal(prov.isLegacyRetiredProvider("openai"), true);
      assert.equal(prov.PROVIDER.id, "antigravity");
      assert.equal(prov.PROVIDER_MIGRATED_FROM, "openai");
      assert.equal(prov.providerById("openai"), null);
      assert.equal(prov.isSelectableProvider("openai"), false);

      // 磁盘 ccapp-providers.json 已自动迁回 antigravity 且彻底删掉 openai 密钥与配置，保留 gemini-custom
      const diskProv = JSON.parse(fs.readFileSync(path.join(process.env.CCAPP_HOME, "ccapp-providers.json"), "utf8"));
      assert.equal(diskProv.active, "antigravity");
      assert.equal(diskProv.providers.openai, undefined, "旧 openai 配置与密钥必须从磁盘清除");
      assert.equal(diskProv.providers["gemini-custom"]?.apiKey, "AIza-keep-me", "有效 gemini-custom 必须保留");
      assert.equal(fs.existsSync(path.join(process.env.CCAPP_HOME, ".cache", "ccapp-key-openai")), false);
      assert.equal(fs.existsSync(path.join(process.env.CCAPP_HOME, ".cache", "ccapp-key-term-openai")), false);

      // 全局设置、会话钉选、项目、定时任务全部自动迁移
      assert.equal(SETTINGS.provider, null);
      assert.equal(SETTINGS.model, null);
      assert.equal(SETTINGS.titleModel, null);

      const sOld = sessModel("sess-old-oai");
      assert.equal(sOld?.provider, "antigravity");
      assert.equal(sOld?.model, "");
      const sKeep = sessModel("sess-keep-agy");
      assert.equal(sKeep?.provider, "antigravity");
      assert.equal(sKeep?.model, "gemini-4-neon");

      const p1 = projectById("proj-1");
      const p1Def = projectDefaults(p1);
      assert.equal(p1Def.provider, "antigravity");
      assert.equal(p1Def.model, undefined);
      assert.equal(p1?.provider, "antigravity");
      assert.equal(p1?.model, "");

      const movedTasks = migrateHiddenTaskPins();
      assert.deepEqual(movedTasks, ["task-1"]);
      const diskSched = JSON.parse(fs.readFileSync(path.join(process.env.CCAPP_HOME, "ccapp-sched.json"), "utf8"));
      assert.equal(diskSched.tasks[0]?.provider, "antigravity");
      assert.equal(diskSched.tasks[0]?.model, "");

      // API 与转发桥全部硬拒绝
      async function callRoute(fn, method, url, body) {
        const raw = body == null ? "" : JSON.stringify(body);
        const req = Readable.from(raw ? [Buffer.from(raw)] : []);
        req.method = method;
        req.url = url;
        req.headers = { "content-type": "application/json" };
        let status = 0, out = "";
        const res = {
          writeHead(s) { status = s; },
          end(b) { out += b ? String(b) : ""; },
          setHeader() {},
        };
        await fn(req, res, new URL("http://127.0.0.2" + url), url);
        return { status, json: out ? JSON.parse(out) : null };
      }

      const rList = await callRoute(prov.routeProviders, "GET", "/api/providers");
      assert.equal(rList.status, 200);
      assert.equal(rList.json.migratedFrom, "openai");
      assert.equal(rList.json.providers.some((x) => x.id === "openai"), false);

      const rSave = await callRoute(prov.routeProviders, "POST", "/api/providers/save", {
        id: "openai", baseUrl: "http://127.0.0.1:9/v1", apiKey: "sk-denied-1234", defaultModel: "gpt-4o",
      });
      assert.equal(rSave.status, 400);
      assert.equal(rSave.json.error, "unknown_provider");

      const rSet = await callRoute(routeSettings, "POST", "/api/settings", { provider: "openai" });
      assert.equal(rSet.status, 400);
      assert.equal(rSet.json.error, "retired_provider_in_agy_only");

      assert.equal((await prov.testProvider("openai")).ok, false);
      assert.equal((await prov.fetchProviderModels({ id: "openai", baseUrl: "http://127.0.0.1:9/v1", apiKey: "sk-denied" })).ok, false);
      assert.equal(openAiIngressFor({ protocol: "openai", baseUrl: "http://127.0.0.1:9/v1", apiKey: "sk-denied", defaultModel: "gpt-4o" }), null);
      await assert.rejects(
        () => ensureOpenAiIngress({ protocol: "openai", baseUrl: "http://127.0.0.1:9/v1", apiKey: "sk-denied", defaultModel: "gpt-4o" }),
        /disabled in release builds/i,
      );

      // 升级清理旧托管插件与 hooks.json
      const cl = cleanupLegacyTeamworkGuards(process.env.CCAPP_HOME);
      assert.equal(cl.changed, true);
      assert.equal(cl.hooksRemoved, 1);
      assert.equal(fs.existsSync(path.join(process.env.CCAPP_HOME, ".gemini", "config", "plugins", "hachineo-teamwork-compat")), false);
      assert.equal(fs.existsSync(path.join(process.env.CCAPP_HOME, ".gemini", "config", "plugins", "hachineo-recursion-guard")), false);
      const hk = JSON.parse(fs.readFileSync(path.join(process.env.CCAPP_HOME, ".gemini", "config", "hooks.json"), "utf8"));
      assert.equal(hk.hooks.PreToolUse.length, 1);
      assert.equal(hk.hooks.PreToolUse[0].matcher, "run_command");
      console.log("SEALED_UPGRADE_OK");
    `;

    const out = execFileSync(process.execPath, ["--input-type=module", "-e", probe], {
      env: { ...process.env, CCAPP_TEST: "1", CCAPP_HOME: home, CCAPP_WORKSPACE: ws },
      encoding: "utf8",
      timeout: 20000,
    });
    assert.match(out, /SEALED_UPGRADE_OK/);
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
});
