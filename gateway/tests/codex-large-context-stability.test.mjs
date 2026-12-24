import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import v8 from "node:v8";
import vm from "node:vm";
import zlib from "node:zlib";
import { EventEmitter } from "node:events";
import { Readable } from "node:stream";
import { after, beforeEach, test } from "node:test";

const tmpBase = process.env.CCAPP_TMP || process.env.TMPDIR || os.tmpdir();
fs.mkdirSync(tmpBase, { recursive: true });
const tmpRoot = fs.mkdtempSync(path.join(tmpBase, "codex-lc-"));
if (process.env.CCAPP_TEST !== "1") {
  process.env.CCAPP_TEST = "1";
  process.env.CCAPP_HOME = tmpRoot;
  process.env.CCAPP_WORKSPACE = path.join(tmpRoot, "ws");
  process.env.CCAPP_RUNTIME = path.join(tmpRoot, "rt");
  process.env.CCAPP_DATA_DIR = path.join(tmpRoot, "data");
  for (const d of [process.env.CCAPP_WORKSPACE, process.env.CCAPP_RUNTIME, process.env.CCAPP_DATA_DIR]) {
    fs.mkdirSync(d, { recursive: true });
  }
}

const { CFG } = await import("../gw/config.mjs");
const { bindEnginePorts } = await import("../gw/engine-port.mjs");
const { CODEX_ENGINE_PORTS, routeCodex } = await import("../gw/engine-codex-adapter.mjs");
const { createCodexProxyServer, closeCodexIngress, clearResponsesFallbackCache } = await import("../gw/codex-proxy.mjs");
const {
  DEFAULT_MAX_BODY_BYTES,
  DEFAULT_MAX_COMPACT_BODY_BYTES,
  classifyCodex413Error,
  clearProxy413Ledger,
  createByteBudget,
  lookupLastProxyRequestBytes,
  lookupRecentProxy413,
  recordProxy413Rejection,
} = await import("../gw/codex-proxy-budget.mjs");
const {
  _resetSessionVolumeForTest,
  evaluateContextVolumeGovernance,
  noteSessionCompactedVolume,
  recordMeasuredProxyVolume,
  recordTurnInputVolume,
} = await import("../gw/codex-context-volume.mjs");
const { shouldPromptCompactAdapter, withCodexThreadClient } = await import("../gw/codex-adapter-ops.mjs");
const { createCodexPool } = await import("../gw/codex-pool.mjs");
const { createCodexEventState, translateCodexNotification } = await import("../gw/codex-events.mjs");
const { runCodexTurn } = await import("../gw/codex-turn.mjs");
const { settleAcpTurn, forgetAutoCompactState } = await import("../gw/run-settle.mjs");
const { inspectCodexSessionForRecovery, recoverOversizedCodexSession } = await import("../gw/codex-recovery.mjs");
const { codexSessionFile, persistCodexTurn } = await import("../gw/codex-store.mjs");
const { resolveEffectiveEffort, prepareCodexTurnContext } = await import("../gw/codex-turn-inputs.mjs");
const { routeNative, _resetNativeForTest } = await import("../gw/native.mjs");
const { bindBusQueuePort, publish } = await import("../gw/bus.mjs");

const TEST_KEY = "sk-lc-test-1234567890abcdef";
const activeServers = new Set();

function trackServer(srv) {
  activeServers.add(srv);
  return srv;
}

async function startHttpServer(handler) {
  const srv = http.createServer(handler);
  trackServer(srv);
  await new Promise((resolve) => srv.listen(0, "127.0.0.1", resolve));
  const addr = srv.address();
  return { server: srv, port: addr.port, baseUrl: `http://127.0.0.1:${addr.port}` };
}

async function closeServerSafe(srv) {
  if (!srv) return;
  activeServers.delete(srv);
  await new Promise((resolve) => {
    try { srv.close(() => resolve()); } catch { resolve(); }
  });
}

function makeFakeImageDataUrl(approxBase64Bytes, seedByte = 65) {
  const body = Buffer.alloc(approxBase64Bytes, seedByte).toString("ascii");
  return `data:image/png;base64,${body}`;
}

function buildInputWithNImages(count, perImageB64Len, text = "analyze screenshots") {
  const items = [];
  for (let i = 0; i < count; i++) {
    items.push({ type: "input_image", image_url: makeFakeImageDataUrl(perImageB64Len, 65 + (i % 26)) });
  }
  items.push({ type: "message", role: "user", content: text });
  return items;
}

function buildResponsesPayload(inputItems, model = "gpt-5.4") {
  return { model, stream: false, input: inputItems };
}

async function httpPost(url, bodyOrChunks, { token = "", headers = {}, timeoutMs = 60_000, signal = null } = {}) {
  const u = new URL(url);
  return await new Promise((resolve, reject) => {
    let settled = false;
    const done = (fn, v) => {
      if (settled) return;
      settled = true;
      fn(v);
    };
    const req = http.request({
      host: u.hostname,
      port: Number(u.port),
      path: u.pathname + u.search,
      method: "POST",
      headers: {
        "content-type": "application/json",
        ...(token ? { authorization: `Bearer ${token}` } : {}),
        ...headers,
      },
      timeout: timeoutMs,
    }, (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => {
        const buf = Buffer.concat(chunks);
        let json = null;
        try { json = JSON.parse(buf.toString("utf8")); } catch { /* 非 JSON */ }
        done(resolve, { status: res.statusCode, headers: res.headers, raw: buf, json });
      });
      res.on("error", (e) => done(reject, e));
    });
    req.on("error", (e) => done(reject, e));
    if (signal) {
      if (signal.aborted) {
        req.destroy(new Error("aborted"));
        return;
      }
      signal.addEventListener("abort", () => req.destroy(new Error("aborted")), { once: true });
    }
    if (Array.isArray(bodyOrChunks)) {
      (async () => {
        try {
          for (const chunk of bodyOrChunks) {
            if (req.destroyed || settled) break;
            if (!req.write(chunk)) {
              await new Promise((r) => {
                const fin = () => { req.off("drain", fin); req.off("close", fin); req.off("error", fin); r(); };
                req.once("drain", fin); req.once("close", fin); req.once("error", fin);
              });
            }
          }
          if (!req.destroyed && !settled) req.end();
        } catch (e) {
          done(reject, e);
        }
      })();
    } else {
      req.end(bodyOrChunks);
    }
  });
}

let cachedGc = typeof globalThis.gc === "function" ? globalThis.gc : null;
function forceGc() {
  if (!cachedGc) {
    try {
      v8.setFlagsFromString("--expose_gc");
      cachedGc = vm.runInNewContext("gc");
    } catch { /* 运行时不支持动态触发 GC 时跳过 */ }
  }
  if (typeof cachedGc === "function") cachedGc();
}

function captureMem() {
  const m = process.memoryUsage();
  return {
    rss: m.rss,
    heapUsed: m.heapUsed,
    external: m.external,
    arrayBuffers: m.arrayBuffers,
  };
}

function makeSyntheticUpstream({ onResponses, onChat, onCompact, forceStatus413 = false } = {}) {
  let upstreamRequestCount = 0;
  let lastRequestBytes = 0;
  let sawInputImage = false;
  return {
    getStats: () => ({ upstreamRequestCount, lastRequestBytes, sawInputImage }),
    resetStats: () => { upstreamRequestCount = 0; lastRequestBytes = 0; sawInputImage = false; },
    handler: (req, res) => {
      upstreamRequestCount++;
      const chunks = [];
      req.on("data", (c) => chunks.push(c));
      req.on("end", () => {
        const raw = Buffer.concat(chunks);
        lastRequestBytes = raw.length;
        const txt = raw.toString("utf8");
        sawInputImage = txt.includes("data:image/png;base64,");
        if (forceStatus413) {
          res.writeHead(413, { "content-type": "application/json" });
          res.end(JSON.stringify({ error: { message: "upstream 413 payload too large", type: "invalid_request_error", code: "payload_too_large" } }));
          return;
        }
        let body = {};
        try { body = JSON.parse(txt); } catch { /* ignore */ }
        if (req.url?.includes("/responses/compact")) {
          if (onCompact) return onCompact(req, res, body, raw.length);
          res.writeHead(200, { "content-type": "application/json" });
          res.end(JSON.stringify({ id: "cmp_1", object: "response.compaction", output: [{ type: "compaction", encrypted_content: "sum" }] }));
          return;
        }
        if (req.url?.includes("/chat/completions")) {
          if (onChat) return onChat(req, res, body, raw.length);
          res.writeHead(200, { "content-type": "application/json" });
          res.end(JSON.stringify({
            id: "chat_1",
            object: "chat.completion",
            model: body.model || "gpt-5.4",
            choices: [{ index: 0, message: { role: "assistant", content: "ok-chat" }, finish_reason: "stop" }],
            usage: { prompt_tokens: 120, completion_tokens: 12, total_tokens: 132 },
          }));
          return;
        }
        if (onResponses) return onResponses(req, res, body, raw.length);
        res.writeHead(200, { "content-type": "application/json" });
        res.end(JSON.stringify({
          id: "resp_1",
          object: "response",
          status: "completed",
          model: body.model || "gpt-5.4",
          output: [{ type: "message", role: "assistant", content: [{ type: "output_text", text: "ok-responses" }] }],
          usage: { input_tokens: 120, output_tokens: 12, total_tokens: 132 },
        }));
      });
    },
  };
}

beforeEach(() => {
  _resetSessionVolumeForTest();
  clearProxy413Ledger();
  clearResponsesFallbackCache();
  _resetNativeForTest();
});

after(async () => {
  await closeCodexIngress();
  for (const s of [...activeServers]) await closeServerSafe(s);
  bindEnginePorts(null);
  try { fs.rmSync(tmpRoot, { recursive: true, force: true }); } catch { /* ignore */ }
});

test("L01: 32 MiB 边界、64 MiB 默认放行、与 maxBodyBytes+1B 精准 413", async () => {
  const up = makeSyntheticUpstream();
  const srv = await startHttpServer(up.handler);
  const proxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "responses",
    allowLoopback: true,
    maxBodyBytes: 64 * 1024 * 1024,
  });
  try {
    assert.equal(DEFAULT_MAX_BODY_BYTES, 64 * 1024 * 1024);
    assert.equal(DEFAULT_MAX_COMPACT_BODY_BYTES, 128 * 1024 * 1024);

    // 32 MiB + 64B payload -> must pass under 64 MiB limit
    const payload32m = JSON.stringify({
      model: "gpt-5.4",
      stream: false,
      input: [{ type: "input_text", text: "x".repeat(32 * 1024 * 1024 + 64) }],
    });
    const r1 = await httpPost(`${proxy.baseUrl}/responses`, Buffer.from(payload32m), { token: proxy.token });
    assert.equal(r1.status, 200);
    assert.equal(up.getStats().upstreamRequestCount, 1);

    // Custom small limit exact boundary test (maxBodyBytes + 1B -> 413)
    const p2 = await createCodexProxyServer({
      baseUrl: srv.baseUrl,
      apiKey: TEST_KEY,
      wireApi: "responses",
      allowLoopback: true,
      maxBodyBytes: 64 * 1024,
    });
    try {
      const exactBody = Buffer.from(JSON.stringify({ model: "gpt-5.4", stream: false, input: "a".repeat(64 * 1024 - 45) }));
      assert.equal(exactBody.length, 64 * 1024);
      const okExact = await httpPost(`${p2.baseUrl}/responses`, exactBody, { token: p2.token });
      assert.equal(okExact.status, 200);

      const overBody = Buffer.concat([exactBody, Buffer.from(" ")]);
      assert.equal(overBody.length, 64 * 1024 + 1);
      const rej = await httpPost(`${p2.baseUrl}/responses`, overBody, { token: p2.token });
      assert.equal(rej.status, 413);
      assert.equal(rej.json?.error?.code, "payload_too_large");
      assert.equal(rej.json?.error?.source, "local_proxy");
    } finally {
      await p2.close();
    }
  } finally {
    await proxy.close();
    await closeServerSafe(srv.server);
  }
});

test("L02: 无 Content-Length 的 chunked 流在 maxBodyBytes+1B 精准拦截返回 413", async () => {
  const up = makeSyntheticUpstream();
  const srv = await startHttpServer(up.handler);
  const proxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "responses",
    allowLoopback: true,
    maxBodyBytes: 128 * 1024,
  });
  try {
    const c1 = Buffer.from('{"model":"gpt-5.4","stream":false,"input":"');
    const fill = Buffer.alloc(128 * 1024, 97); // "a" * 128KiB -> total > 128 KiB
    const c2 = Buffer.from('"}');
    const r = await httpPost(`${proxy.baseUrl}/responses`, [c1, fill, c2], {
      token: proxy.token,
      headers: { "transfer-encoding": "chunked" },
    });
    assert.equal(r.status, 413);
    assert.equal(r.json?.error?.code, "payload_too_large");
    assert.equal(up.getStats().upstreamRequestCount, 0);
  } finally {
    await proxy.close();
    await closeServerSafe(srv.server);
  }
});

test("L03: gzip/deflate 解压后超过 maxBodyBytes / maxCompactBodyBytes 返回 413", async () => {
  const up = makeSyntheticUpstream();
  const srv = await startHttpServer(up.handler);
  const proxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "responses",
    allowLoopback: true,
    maxBodyBytes: 64 * 1024,
    maxCompactBodyBytes: 96 * 1024,
  });
  try {
    const bigRaw = Buffer.from(JSON.stringify({ model: "gpt-5.4", stream: false, input: "z".repeat(80 * 1024) }));
    const gz = zlib.gzipSync(bigRaw);
    assert.ok(gz.length < 64 * 1024, "compressed size fits under 64KiB while raw exceeds 64KiB");
    const r1 = await httpPost(`${proxy.baseUrl}/responses`, gz, {
      token: proxy.token,
      headers: { "content-encoding": "gzip" },
    });
    assert.equal(r1.status, 413);
    assert.equal(r1.json?.error?.code, "payload_too_large");
    assert.equal(up.getStats().upstreamRequestCount, 0);

    // Same 80 KiB raw under /responses/compact (96 KiB limit) -> allowed; 110 KiB deflate -> 413
    const rCompactOk = await httpPost(`${proxy.baseUrl}/responses/compact`, gz, {
      token: proxy.token,
      headers: { "content-encoding": "gzip" },
    });
    assert.equal(rCompactOk.status, 200);

    const tooBigCompact = Buffer.from(JSON.stringify({ model: "gpt-5.4", input: "q".repeat(110 * 1024) }));
    const df = zlib.deflateSync(tooBigCompact);
    const rCompactFail = await httpPost(`${proxy.baseUrl}/responses/compact`, df, {
      token: proxy.token,
      headers: { "content-encoding": "deflate" },
    });
    assert.equal(rCompactFail.status, 413);
  } finally {
    await proxy.close();
    await closeServerSafe(srv.server);
  }
});

test("L04: 71 张合成图片 ~61 MB Base64 历史全链路放行且体积/内存可测", async () => {
  const up = makeSyntheticUpstream();
  const srv = await startHttpServer(up.handler);
  const proxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "responses",
    allowLoopback: true,
    maxBodyBytes: 64 * 1024 * 1024,
  });
  try {
    // 71 images * 900_000 Base64 chars each ~= 63.9 MB (>60 MiB & <64 MiB) JSON request body
    const items = buildInputWithNImages(71, 900_000, "summarize these 71 screenshots");
    const bodyBuf = Buffer.from(JSON.stringify(buildResponsesPayload(items)));
    assert.ok(bodyBuf.length > 60 * 1024 * 1024 && bodyBuf.length < 64 * 1024 * 1024, `expected ~61MiB got ${bodyBuf.length}`);
    const memBefore = captureMem();
    const res = await httpPost(`${proxy.baseUrl}/responses`, bodyBuf, { token: proxy.token });
    const memPeak = captureMem();
    assert.equal(res.status, 200);
    assert.equal(up.getStats().upstreamRequestCount, 1);
    const measuredProxyBytes = lookupLastProxyRequestBytes(proxy.port);
    assert.equal(measuredProxyBytes, bodyBuf.length);

    // Also record volume telemetry for this session
    const sid = `l04-session-${Date.now()}`;
    const volRec = recordTurnInputVolume(sid, items.slice(0, 71).map((x) => ({ type: "image", url: x.image_url })));
    recordMeasuredProxyVolume(sid, measuredProxyBytes);
    const gov = evaluateContextVolumeGovernance({ sessionId: sid, maxBodyBytes: 64 * 1024 * 1024 });
    assert.equal(gov.imageCount, 71);
    assert.equal(gov.measuredBytes, bodyBuf.length);
    assert.equal(gov.volumeTrigger, true);

    console.log("[L04_TELEMETRY]", JSON.stringify({
      requestBytes: bodyBuf.length,
      imageCount: volRec.imageCount,
      imageBytes: volRec.imageBytes,
      upstreamRequestCount: up.getStats().upstreamRequestCount,
      memBefore,
      memPeak,
    }));
  } finally {
    await proxy.close();
    await closeServerSafe(srv.server);
  }
});

test("L05: 高 Token 纯文本长会话（~400K tokens 小字节）不误触发请求体积压缩", () => {
  const sid = "l05-pure-text";
  const st = recordTurnInputVolume(sid, [{ type: "text", text: "a".repeat(256 * 1024) }]);
  assert.equal(st.imageCount, 0);
  const res = shouldPromptCompactAdapter({
    sessionId: sid,
    contextUsed: 400_000,
    totalTokens: 400_000,
    contextWindow: 1_050_000,
    threshold: 0.8,
  });
  assert.equal(res.volumeWarn, false);
  assert.equal(res.volumeTrigger, false);
  assert.equal(res.shouldCompact, false);
  assert.equal(res.reason, "none");
});

test("L06: ~40% Token (320K/800K) + 大量图片逼近上限时触发预警与体积驱动自动压缩且受冷却保护不风暴", async () => {
  const sid = "l06-volume-trigger";
  // 1) Warn zone (~65% of 64 MiB -> ~42 MiB with 35 MiB images)
  recordTurnInputVolume(sid, buildInputWithNImages(10, 4_200_000).map((x) => (
    x.type === "input_image" ? { type: "image", url: x.image_url } : { type: "text", text: "hi" }
  )));
  const warnChk = shouldPromptCompactAdapter({
    sessionId: sid,
    contextUsed: 320_000,
    totalTokens: 320_000,
    contextWindow: 800_000,
    threshold: 0.8,
  });
  assert.equal(warnChk.volumeWarn, true);
  assert.equal(warnChk.volumeTrigger, false);

  // 2) Trigger zone (~81% of 64 MiB -> ~52 MiB)
  recordTurnInputVolume(sid, buildInputWithNImages(3, 3_600_000).map((x) => (
    x.type === "input_image" ? { type: "image", url: x.image_url } : { type: "text", text: "more" }
  )));
  const trigChk = shouldPromptCompactAdapter({
    sessionId: sid,
    contextUsed: 320_000,
    totalTokens: 320_000,
    contextWindow: 800_000,
    threshold: 0.8,
  });
  assert.equal(trigChk.volumeTrigger, true);
  assert.equal(trigChk.shouldCompact, true);
  assert.equal(trigChk.reason, "request_volume");

  // 3) settleAcpTurn triggers /compact independently even when codexOwnsAutoCompact=true
  const emitted = [];
  const enqueued = [];
  const testSettings = { autoCompactWindow: 800_000, permissionMode: "default" };
  const runObj = { id: "r-l06-1", sessionId: sid, permMode: "default" };
  const settleOpts = {
    run: runObj,
    acpRes: { ok: true, resultText: "done", usage: { context_tokens: 320_000, context_window: 800_000 } },
    model: "gpt-5.4",
    P: { id: "codex-relay", group: "codex", protocol: "codex-relay" },
    message: "next step",
    cwd: CFG.workspace,
    item: {},
    settings: testSettings,
    permMode: "default",
    tBoot: Date.now() - 10,
    settleTurnUsage: async () => {},
    autoTitle: () => {},
    emit: (e) => emitted.push(e),
    port: {
      runTag: () => "[codex]",
      endRun: () => ({}),
      idleArm: () => {},
      enqueue: (q) => enqueued.push(q),
    },
    deps: {
      feedWindow: () => {},
      compactLine: () => 640_000,
      releaseIdleGate: () => {},
      shouldPromptCompact: (a) => shouldPromptCompactAdapter(a),
    },
  };
  await new Promise((r) => setTimeout(r, 10));
  bindEnginePorts(CODEX_ENGINE_PORTS);
  try {
    await settleAcpTurn(settleOpts);
    assert.equal(enqueued.length, 1);
    assert.equal(enqueued[0].message, "/compact");
    assert.ok(emitted.some((e) => e.type === "compact_recommended" && e.reason === "request_volume"));

    // Cooldown prevents storm on immediate second turn without >=4MiB jump
    const runObj2 = { id: "r-l06-2", sessionId: sid, permMode: "default" };
    await settleAcpTurn({ ...settleOpts, run: runObj2 });
    assert.equal(enqueued.length, 1, "cooldown prevents repeat autocompact storm");
  } finally {
    bindEnginePorts(null);
    forgetAutoCompactState(sid);
  }
});

test("L07: 普通请求超限后仍可通过更大上限的 /v1/responses/compact 成功脱敏压缩；双方均超限也能体面拦截", async () => {
  const up = makeSyntheticUpstream({
    onCompact: (_req, res, body) => {
      // Proxy forwards responses compact JSON cleanly
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ id: "c_l07", object: "response.compaction", output: [] }));
    },
  });
  const srv = await startHttpServer(up.handler);
  const proxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "chat",
    allowLoopback: true,
    maxBodyBytes: 64 * 1024,
    maxCompactBodyBytes: 256 * 1024,
  });
  try {
    const bigImages = buildInputWithNImages(4, 24 * 1024, "big turn");
    const normalReq = Buffer.from(JSON.stringify(buildResponsesPayload(bigImages)));
    assert.ok(normalReq.length > 64 * 1024 && normalReq.length < 256 * 1024);

    // Normal turn blocked at 64 KiB
    const normalRes = await httpPost(`${proxy.baseUrl}/responses`, normalReq, { token: proxy.token });
    assert.equal(normalRes.status, 413);
    assert.equal(up.getStats().upstreamRequestCount, 0);

    // /responses/compact succeeds under 256 KiB limit AND strips base64 before sending to chat upstream!
    const compactRes = await httpPost(`${proxy.baseUrl}/responses/compact`, normalReq, { token: proxy.token });
    assert.equal(compactRes.status, 200);
    assert.equal(up.getStats().upstreamRequestCount, 1);
    assert.equal(up.getStats().sawInputImage, false, "compact stripped inline base64 images before upstream chat");

    // Exceeding compact limit (>256 KiB) fails cleanly with 413 without hang
    const hugeReq = Buffer.from(JSON.stringify(buildResponsesPayload(buildInputWithNImages(12, 24 * 1024, "too huge"))));
    const compactHuge = await httpPost(`${proxy.baseUrl}/responses/compact`, hugeReq, { token: proxy.token });
    assert.equal(compactHuge.status, 413);
    assert.equal(compactHuge.json?.error?.code, "payload_too_large");
  } finally {
    await proxy.close();
    await closeServerSafe(srv.server);
  }
});

test("L08: 已有超大历史会话非破坏性分级恢复（Tier-1 原地压缩 & Tier-2 继承摘要新会话）及路由端点", async () => {
  const sid1 = "l08-tier1-" + crypto.randomBytes(4).toString("hex");
  const sid2 = "l08-tier2-" + crypto.randomBytes(4).toString("hex");
  const fakeImg = makeFakeImageDataUrl(4096);
  persistCodexTurn({
    cwd: CFG.workspace,
    sessionId: sid1,
    userText: `Inspect diagram ${fakeImg} and fix parser.mjs`,
    assistantText: "Updated parser.mjs",
    model: "gpt-5.4",
    engineThreadId: sid1,
  });
  persistCodexTurn({
    cwd: CFG.workspace,
    sessionId: sid2,
    userText: `Check 2 images ${fakeImg} ${fakeImg} and keep codex-events.mjs <= 600`,
    assistantText: "Kept line limit and tested invariants.",
    model: "gpt-5.4",
    engineThreadId: sid2,
  });
  const origFile2 = codexSessionFile(CFG.workspace, sid2);
  const origContent2 = fs.readFileSync(origFile2, "utf8");

  // Pre-inspection extracts metadata read-only without inline base64
  const insp = await inspectCodexSessionForRecovery(sid2);
  assert.equal(insp.found, true);
  assert.equal(insp.imageCount, 2);
  assert.ok(!JSON.stringify(insp).includes("AAA"), "base64 payload must be scrubbed from inspection");

  // Tier 1: simulated runtime compact succeeds
  const tier1 = await recoverOversizedCodexSession({
    sessionId: sid1,
    mode: "auto",
    cwd: CFG.workspace,
    client: {
      threadResume: async () => ({ thread: { id: sid1 }, cwd: CFG.workspace, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: { type: "danger-full-access" } }),
      threadCompact: async () => ({ ok: true, compacted: true }),
      request: async () => ({}),
      on: () => {},
      off: () => {},
    },
  });
  assert.equal(tier1.ok, true);
  assert.equal(tier1.recoveredKind, "in_place_compacted");
  assert.equal(tier1.originalSessionId, sid1);

  // Tier 2: compact returns 413 -> falls back to new session with threadStart rollout & inherited summary
  const tier2 = await recoverOversizedCodexSession({
    sessionId: sid2,
    mode: "auto",
    cwd: CFG.workspace,
    client: {
      threadResume: async () => ({ thread: { id: sid2 }, cwd: CFG.workspace, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: { type: "danger-full-access" } }),
      threadCompact: async () => { throw new Error("HTTP 413 Payload Too Large"); },
      threadStart: async () => ({ thread: { id: "new-rollout-" + crypto.randomBytes(4).toString("hex") }, cwd: CFG.workspace, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: { type: "danger-full-access" } }),
      request: async () => ({}),
      on: () => {},
      off: () => {},
    },
  });
  assert.equal(tier2.ok, true);
  assert.equal(tier2.recoveredKind, "inherited_new_session");
  assert.notEqual(tier2.newSessionId, sid2);
  assert.equal(tier2.rolloutInitialized, true);
  assert.equal(tier2.preservedOriginal, true);
  assert.equal(fs.readFileSync(origFile2, "utf8"), origContent2, "original JSONL + images 100% untouched");
  assert.ok(fs.existsSync(codexSessionFile(CFG.workspace, tier2.newSessionId)), "new session JSONL created");

  // Also test HTTP route POST /api/codex/session/recover (mode=new_session)
  bindEnginePorts(CODEX_ENGINE_PORTS);
  try {
    const req = Readable.from([Buffer.from(JSON.stringify({ sessionId: sid2, mode: "new_session", cwd: CFG.workspace }))]);
    req.method = "POST";
    req.url = "/api/codex/session/recover";
    req.headers = {};
    let st = 200;
    const chunks = [];
    const res = {
      writeHead: (c) => { st = c; },
      setHeader: () => {},
      write: (d) => chunks.push(String(d)),
      end: (d) => { if (d) chunks.push(String(d)); },
    };
    const u = new URL("http://127.0.0.1:9894/api/codex/session/recover");
    await routeCodex(req, res, u, u.pathname);
    const body = JSON.parse(chunks.join(""));
    assert.equal(st, 200);
    assert.equal(body.ok, true);
    assert.equal(body.recoveredKind, "inherited_new_session");
  } finally {
    bindEnginePorts(null);
  }
});

test("L09: custom-responses 直通与 custom-chat 转换均遵守分限、预读预算与 413 规范错误", async () => {
  const up = makeSyntheticUpstream();
  const srv = await startHttpServer(up.handler);
  for (const wireApi of ["responses", "chat"]) {
    const proxy = await createCodexProxyServer({
      baseUrl: srv.baseUrl,
      apiKey: TEST_KEY,
      wireApi,
      allowLoopback: true,
      maxBodyBytes: 64 * 1024,
    });
    try {
      const okPayload = Buffer.from(JSON.stringify(buildResponsesPayload([{ type: "message", role: "user", content: "hello" }])));
      const okRes = await httpPost(`${proxy.baseUrl}/responses`, okPayload, { token: proxy.token });
      assert.equal(okRes.status, 200, `${wireApi} small ok`);

      const bigPayload = Buffer.from(JSON.stringify(buildResponsesPayload(buildInputWithNImages(4, 24 * 1024))));
      const rejRes = await httpPost(`${proxy.baseUrl}/responses`, bigPayload, { token: proxy.token });
      assert.equal(rejRes.status, 413, `${wireApi} large rejected`);
      assert.equal(rejRes.json?.error?.code, "payload_too_large");
    } finally {
      await proxy.close();
    }
  }
  await closeServerSafe(srv.server);
});

test("L10: official-oauth 与 official-key 官方直连路径不受自定义代理限流策略改写", async () => {
  assert.equal(typeof resolveEffectiveEffort, "function");
  const oauthCtx = await prepareCodexTurnContext({
    cwd: CFG.workspace,
    providerId: "codex-chatgpt",
    providerLogin: true,
    model: "gpt-5.4",
  });
  assert.notEqual(oauthCtx.ok, false);
  assert.equal(oauthCtx.proxyPort, 0);
  assert.equal(oauthCtx.effClientOptions?.env?.CODEX_RELAY_KEY, undefined);

  const apiKeyCtx = await prepareCodexTurnContext({
    cwd: CFG.workspace,
    providerId: "codex-openai",
    providerLogin: false,
    apiKey: "sk-official-test",
    model: "gpt-5.4",
  });
  assert.notEqual(apiKeyCtx.ok, false);
  assert.equal(apiKeyCtx.proxyPort, 0);
  assert.equal(apiKeyCtx.effClientOptions?.env?.OPENAI_API_KEY, "sk-official-test");
  assert.equal(apiKeyCtx.effClientOptions?.env?.CODEX_RELAY_KEY, undefined);
});

test("L11: 上游返回 HTTP 413 时输出结构化不可重试错误且不污染 fallback/effort 缓存，不触发 1/5..5/5 重连", async () => {
  const up = makeSyntheticUpstream({ forceStatus413: true });
  const srv = await startHttpServer(up.handler);
  const proxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "responses",
    fallbackToChatOn404: true,
    allowLoopback: true,
    maxBodyBytes: 64 * 1024 * 1024,
  });
  try {
    const reqBuf = Buffer.from(JSON.stringify(buildResponsesPayload(buildInputWithNImages(1, 2048))));
    const res = await httpPost(`${proxy.baseUrl}/responses`, reqBuf, { token: proxy.token });
    assert.equal(res.status, 413);
    assert.equal(res.json?.error?.code, "payload_too_large");
    assert.equal(res.json?.error?.source, "upstream_413");
    // Proxy recorded recent 413 for correlation; second call does not get downgraded to /chat
    const rec = lookupRecentProxy413({ port: proxy.port });
    assert.ok(rec);
    assert.equal(rec.source, "upstream_413");

    const res2 = await httpPost(`${proxy.baseUrl}/responses`, reqBuf, { token: proxy.token });
    assert.equal(res2.status, 413);
    assert.equal(up.getStats().upstreamRequestCount, 2, "413 never triggers fallback-to-chat pollution");

    // Verify runCodexTurn / codex-events correlate EPIPE/error and abort immediately without blind retries 2..5
    const emitted = [];
    const evState = createCodexEventState({ proxyPort: proxy.port, providerId: "codex-relay" });
    translateCodexNotification("error", {
      willRetry: true,
      error: { message: "stream error: connection closed before message completed (EPIPE)" },
    }, evState, (e) => emitted.push(e));
    assert.ok(evState.payloadTooLargeError, "correlated proxy 413 + EPIPE");
    assert.equal(emitted[0].type, "error");
    assert.equal(emitted[0].code, "CODEX_PAYLOAD_TOO_LARGE");
    assert.equal(emitted[0].willRetry, false);

    // Also test native SSE translation emits structured payload_too_large & volume_warning without modifying PASSTHROUGH_TYPES
    bindBusQueuePort({ flushPending: () => {}, replayableRuns: () => [], snapshot: () => ({ runs: [], queue: [] }) });
    const reqEv = new EventEmitter();
    reqEv.method = "GET";
    reqEv.url = "/api/native/events";
    reqEv.headers = {};
    const sseFrames = [];
    const sseRes = Object.assign(new EventEmitter(), {
      destroyed: false,
      writableEnded: false,
      writableFinished: false,
      writeHead: () => {},
      setHeader: () => {},
      write: (d) => { sseFrames.push(String(d)); return true; },
      end: () => { sseRes.writableEnded = true; sseRes.writableFinished = true; },
    });
    try {
      const ssePromise = routeNative(reqEv, sseRes, new URL("http://127.0.0.1:9894/api/native/events"), "/api/native/events");
      await new Promise((r) => setTimeout(r, 40));
      publish({
        type: "error",
        sessionId: "s-l11",
        runId: "r-l11",
        code: "CODEX_PAYLOAD_TOO_LARGE",
        kind: "payload_too_large",
        source: "upstream_413",
        limitBytes: 64 * 1024 * 1024,
        actualBytes: 70 * 1024 * 1024,
        recoveryAvailable: true,
        message: "payload limit hit",
      });
      publish({
        type: "volume_warning",
        sessionId: "s-l11",
        runId: "r-l11",
        estimatedBytes: 45 * 1024 * 1024,
        limitBytes: 64 * 1024 * 1024,
        ratio: 0.70,
        imageCount: 40,
        imageBytes: 42 * 1024 * 1024,
        message: "volume warn",
      });
      await new Promise((r) => setTimeout(r, 40));
      const fake413 = classifyCodex413Error({ error: { message: "HTTP 413 Payload Too Large" } });
      assert.equal(fake413.is413, true);
      sseRes.destroyed = true;
      reqEv.emit("close");
      await Promise.race([ssePromise, new Promise((r) => setTimeout(r, 50))]);
      const joined = sseFrames.join("");
      assert.ok(joined.includes('"type":"hello"'), "sse hello sent");
      assert.ok(joined.includes('"type":"payload_too_large"'), "payload_too_large forwarded via SSE");
      assert.ok(joined.includes('"type":"volume_warning"'), "volume_warning forwarded via SSE");
    } finally {
      bindBusQueuePort(null);
    }
  } finally {
    await proxy.close();
    await closeServerSafe(srv.server);
  }
});

test("L12: 本地代理主动拦截超限 413 时 upstreamRequestCount === 0", async () => {
  const up = makeSyntheticUpstream();
  const srv = await startHttpServer(up.handler);
  const proxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "responses",
    allowLoopback: true,
    maxBodyBytes: 32 * 1024,
  });
  try {
    const big = Buffer.from(JSON.stringify(buildResponsesPayload(buildInputWithNImages(3, 20 * 1024))));
    const res = await httpPost(`${proxy.baseUrl}/responses`, big, { token: proxy.token });
    assert.equal(res.status, 413);
    assert.equal(up.getStats().upstreamRequestCount, 0);
  } finally {
    await proxy.close();
    await closeServerSafe(srv.server);
  }
});

test("L13: 并发大请求在全局字节预算下排队不炸内存，且客户端取消立即释放并发槽与字节预算", async () => {
  let activeUp = 0;
  let releaseAll;
  const holdGate = new Promise((r) => { releaseAll = r; });
  let gatedOnce = false;
  const up = makeSyntheticUpstream({
    onResponses: async (_req, res, body) => {
      activeUp++;
      if (!gatedOnce) {
        gatedOnce = true;
        await holdGate;
      }
      activeUp--;
      res.writeHead(200, { "content-type": "application/json" });
      res.end(JSON.stringify({ id: "r_l13", object: "response", status: "completed", model: body.model, output: [] }));
    },
  });
  const srv = await startHttpServer(up.handler);
  const budget = createByteBudget(400 * 1024); // 400 KiB global in-flight budget
  const proxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "responses",
    allowLoopback: true,
    maxBodyBytes: 300 * 1024,
    maxInflightBytes: 400 * 1024,
    byteBudget: budget,
  });
  try {
    const buf220k = Buffer.from(JSON.stringify(buildResponsesPayload([{ type: "input_text", text: "x".repeat(220 * 1024) }])));
    const p1 = httpPost(`${proxy.baseUrl}/responses`, buf220k, { token: proxy.token });
    await new Promise((r) => setTimeout(r, 40));
    // First 220K occupies > half of 400K budget -> second 220K queues in budget.acquire
    const ac2 = new AbortController();
    const p2 = httpPost(`${proxy.baseUrl}/responses`, buf220k, { token: proxy.token, signal: ac2.signal }).catch((e) => ({ aborted: true, err: e }));
    await new Promise((r) => setTimeout(r, 30));
    assert.ok(budget.stats().usedBytes <= 400 * 1024);

    // Abort p2 while queued, then release p1 -> budget must drain cleanly to 0
    ac2.abort();
    releaseAll();
    const [r1, r2] = await Promise.all([p1, p2]);
    assert.equal(r1.status, 200);
    assert.equal(r2.aborted, true);
    await new Promise((r) => setTimeout(r, 30));
    const snap = budget.stats();
    console.log("[L13_TELEMETRY]", JSON.stringify(snap));
    assert.equal(snap.usedBytes, 0);
    assert.equal(snap.queued, 0);
  } finally {
    await proxy.close();
    await closeServerSafe(srv.server);
  }
});

test("L14: 压缩成功后后续轮次体积重置，不再重复发送历史图片体量", async () => {
  const up = makeSyntheticUpstream();
  const srv = await startHttpServer(up.handler);
  const proxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "responses",
    allowLoopback: true,
  });
  try {
    const sid = "l14-post-compact";
    const heavyItems = buildInputWithNImages(13, 4_500_000).map((x) => (
      x.type === "input_image" ? { type: "image", url: x.image_url } : { type: "text", text: "heavy" }
    ));
    recordTurnInputVolume(sid, heavyItems);
    const beforeGov = evaluateContextVolumeGovernance({ sessionId: sid });
    assert.ok(beforeGov.imageCount === 13 && beforeGov.volumeTrigger === true);

    noteSessionCompactedVolume(sid);
    recordTurnInputVolume(sid, [{ type: "text", text: "follow up without old images" }]);
    const followUpBuf = Buffer.from(JSON.stringify(buildResponsesPayload([{ type: "message", role: "user", content: "follow up" }])));
    const res = await httpPost(`${proxy.baseUrl}/responses`, followUpBuf, { token: proxy.token });
    assert.equal(res.status, 200);
    assert.equal(up.getStats().sawInputImage, false);
    assert.ok(up.getStats().lastRequestBytes < 1024);

    const afterGov = evaluateContextVolumeGovernance({ sessionId: sid });
    assert.equal(afterGov.imageCount, 0);
    assert.equal(afterGov.volumeTrigger, false);
  } finally {
    await proxy.close();
    await closeServerSafe(srv.server);
  }
});

test("L15: 压缩或恢复失败、取消或重启后原会话文件/消息/图片完整保留", async () => {
  const sid = "l15-preserve-" + crypto.randomBytes(4).toString("hex");
  const img = makeFakeImageDataUrl(2048);
  persistCodexTurn({
    cwd: CFG.workspace,
    sessionId: sid,
    userText: `keep this image ${img}`,
    assistantText: "kept safely",
    model: "gpt-5.4",
    engineThreadId: sid,
  });
  const filePath = codexSessionFile(CFG.workspace, sid);
  const originalRaw = fs.readFileSync(filePath, "utf8");

  // 1) mode=compact fails when runtime refuses compact -> original intact
  const failCompact = await recoverOversizedCodexSession({
    sessionId: sid,
    mode: "compact",
    cwd: CFG.workspace,
    client: {
      threadResume: async () => ({ thread: { id: sid }, cwd: CFG.workspace, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: { type: "danger-full-access" } }),
      threadCompact: async () => { throw new Error("413 on compact"); },
      request: async () => ({}),
      on: () => {},
      off: () => {},
    },
  });
  assert.equal(failCompact.ok, false);
  assert.equal(failCompact.preservedOriginal, true);
  assert.equal(fs.readFileSync(filePath, "utf8"), originalRaw);

  // 2) aborted recovery -> cancelled & original intact
  const ac = new AbortController();
  ac.abort();
  const abortedRes = await recoverOversizedCodexSession({ sessionId: sid, mode: "new_session", signal: ac.signal });
  assert.equal(abortedRes.ok, false);
  assert.equal(abortedRes.cancelled, true);
  assert.equal(fs.readFileSync(filePath, "utf8"), originalRaw);
});

test("L16: 真正 5xx/瞬断仍保持原有可重试语义（不误杀为 413）", () => {
  recordProxy413Rejection({ port: 44444, source: "local_proxy", limitBytes: 64 * 1024 * 1024, actualBytes: 65 * 1024 * 1024 });
  const emitted = [];
  const state = createCodexEventState({ proxyPort: 44445, providerId: "codex-relay" });
  // Port 44445 has NO 413 -> transient 502 error stays willRetry=true
  translateCodexNotification("error", {
    willRetry: true,
    error: { message: "HTTP 502 Bad Gateway upstream connection reset" },
  }, state, (e) => emitted.push(e));
  assert.equal(state.payloadTooLargeError, null);
  assert.equal(emitted.length, 1);
  assert.equal(emitted[0].willRetry, true);
  assert.equal(emitted[0].code, undefined);
});

test("L17: 晚到 413、切会话与多自定义中转档互不串味", () => {
  recordProxy413Rejection({ port: 50001, providerId: "relay-a", source: "local_proxy", limitBytes: 64e6, actualBytes: 70e6 });
  // Different port/provider does not misattribute relay-a's 413
  assert.equal(lookupRecentProxy413({ port: 50002, providerId: "relay-b" }), null);

  // Per-session volume state isolation
  recordTurnInputVolume("l17-sess-a", [{ type: "image", url: makeFakeImageDataUrl(50 * 1024 * 1024) }]);
  recordTurnInputVolume("l17-sess-b", [{ type: "text", text: "clean text turn" }]);
  assert.equal(evaluateContextVolumeGovernance({ sessionId: "l17-sess-a" }).volumeTrigger, true);
  assert.equal(evaluateContextVolumeGovernance({ sessionId: "l17-sess-b" }).volumeTrigger, false);
});

test("L18: 连续大载荷轮次峰值与请求后内存回落可测且无持续增长泄漏", async () => {
  const up = makeSyntheticUpstream();
  const srv = await startHttpServer(up.handler);
  const proxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "responses",
    allowLoopback: true,
    maxBodyBytes: 64 * 1024 * 1024,
  });
  try {
    const bigTurn = Buffer.from(JSON.stringify(buildResponsesPayload(buildInputWithNImages(12, 1024 * 1024))));
    const snaps = [];
    for (let i = 0; i < 3; i++) {
      const r = await httpPost(`${proxy.baseUrl}/responses`, bigTurn, { token: proxy.token });
      assert.equal(r.status, 200);
      await new Promise((resolve) => setImmediate(resolve));
      forceGc();
      snaps.push(captureMem());
    }
    console.log("[L18_TELEMETRY]", JSON.stringify({ payloadBytes: bigTurn.length, snaps }));
    // Verify no unbounded step growth (turn 3 vs turn 1 stays bounded well under +48 MiB)
    assert.ok(snaps[2].heapUsed - snaps[0].heapUsed < 48 * 1024 * 1024);
  } finally {
    await proxy.close();
    await closeServerSafe(srv.server);
  }
});

test("L19: 现有 SSRF BlockList、本地 Bearer Token 鉴权与非回环拦截回归保持绿灯", async () => {
  const up = makeSyntheticUpstream();
  const srv = await startHttpServer(up.handler);
  // 1) SSRF block when allowLoopback=false
  const strictProxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "responses",
    allowLoopback: false,
  });
  try {
    // Missing/wrong bearer token -> 401
    const unauth = await httpPost(`${strictProxy.baseUrl}/responses`, Buffer.from('{"model":"gpt-5.4","input":"x"}'), { token: "wrong" });
    assert.equal(unauth.status, 401);

    // Valid token -> SSRF blocked on loopback
    const ssrf = await httpPost(`${strictProxy.baseUrl}/responses`, Buffer.from('{"model":"gpt-5.4","input":"x"}'), { token: strictProxy.token });
    assert.ok(ssrf.status === 403 || ssrf.status === 502);
    assert.equal(up.getStats().upstreamRequestCount, 0);
  } finally {
    await strictProxy.close();
    await closeServerSafe(srv.server);
  }
});

test("L20: runCodexTurn 遇到代理 413 关联错误立即失败停止（不继续第 2..5 次盲目重连）且不污染压缩用量状态机", async () => {
  const port = 55123;
  recordProxy413Rejection({ port, providerId: "codex-relay", source: "local_proxy", limitBytes: 64 * 1024 * 1024, actualBytes: 68 * 1024 * 1024 });
  const events = [];
  let interruptCalled = 0;
  let turnStartCount = 0;
  const fakeClient = {
    pid: 99999,
    closed: false,
    isAlive: () => true,
    on: (fn) => { fakeClient._onNotif = fn; },
    off: () => { fakeClient._onNotif = null; },
    onServerRequest: () => {},
    offServerRequest: () => {},
    getHandlers: () => fakeClient._handlers || {},
    setHandlers: (h) => { fakeClient._handlers = h; },
    threadStart: async () => ({ thread: { id: "thr-l20" }, cwd: CFG.workspace, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: { type: "danger-full-access" } }),
    threadResume: async () => ({ thread: { id: "thr-l20" }, cwd: CFG.workspace, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: { type: "danger-full-access" } }),
    turnStart: async () => {
      turnStartCount++;
      setTimeout(() => {
        fakeClient._handlers?.onNotification?.("error", {
          threadId: "thr-l20",
          turnId: "turn-l20",
          willRetry: true,
          error: { message: "Broken pipe (os error 32)" },
        });
      }, 15);
      return { turn: { id: "turn-l20" } };
    },
    turnInterrupt: async () => { interruptCalled++; },
  };
  const l20Home = path.join(tmpRoot, "shard-l20");
  const l20Sq = path.join(tmpRoot, "shard-l20-sq");
  fs.mkdirSync(l20Home, { recursive: true });
  fs.mkdirSync(l20Sq, { recursive: true });
  const fakePool = {
    shardsBaseDir: tmpRoot,
    sessions: new Map(),
    bindSession: () => {},
    acquireShard: async () => ({
      id: "s0",
      key: "k-l20",
      epoch: 1,
      authIdentity: "custom:codex-relay",
      dirs: { codexHome: l20Home, codexSqliteHome: l20Sq },
      client: fakeClient,
      proxy: { port, baseUrl: `http://127.0.0.1:${port}`, token: "t", env: () => ({}) },
      threadUsageTotals: new Map(),
      releaseCount: 0,
    }),
    releaseShard: () => {},
    closeShardEntry: () => {},
    killRunChildren: () => {},
    getDaemonPids: () => new Set(),
  };
  const res = await runCodexTurn({
    sessionId: null,
    cwd: CFG.workspace,
    prompt: "trigger 413 stop",
    model: "gpt-5.4",
    providerId: "codex-relay",
    providerConfig: { id: "codex-relay", baseUrl: `http://127.0.0.1:${port}/v1`, wireApi: "responses" },
    emit: (e) => events.push(e),
    pool: fakePool,
  });
  assert.equal(turnStartCount, 1);
  assert.equal(res.ok, false);
  assert.equal(res.errorCode, "CODEX_PAYLOAD_TOO_LARGE");
  assert.equal(res.payloadTooLarge?.kind, "payload_too_large");
  assert.ok(interruptCalled >= 1);
  assert.ok(events.some((e) => e.type === "error" && e.code === "CODEX_PAYLOAD_TOO_LARGE" && e.willRetry === false));
});

test("L21 (P0-1): current.path 在 prepareCodexTurnContext 与 acquireShard 之间切换时 runCodexTurn 与 withCodexThreadClient 仍钉死并租用 genA", async () => {
  const codexRoot = path.join(CFG.home, ".codnexture");
  const curFile = path.join(codexRoot, "current.path");
  const leasesDir = path.join(codexRoot, "state", "leases");
  const genA = "a".repeat(64);
  const genB = "b".repeat(64);
  const binA = path.join(codexRoot, "versions", genA, "bin", "codex");
  const binB = path.join(codexRoot, "versions", genB, "bin", "codex");
  for (const bin of [binA, binB]) {
    fs.mkdirSync(path.dirname(bin), { recursive: true });
    fs.writeFileSync(bin, Buffer.from("#!/bin/sh\nexit 0\n"), { mode: 0o755 });
  }
  const genDirA = path.join(codexRoot, "versions", genA);
  const genDirB = path.join(codexRoot, "versions", genB);
  fs.writeFileSync(path.join(genDirA, "receipt.json"), JSON.stringify({ generationId: genA, version: "0.178.0", state: "verified" }));
  fs.writeFileSync(path.join(genDirB, "receipt.json"), JSON.stringify({ generationId: genB, version: "0.179.0", state: "verified" }));

  const makeMockClient = (opts) => {
    let handlers = {};
    let alive = true;
    const cl = {
      pid: 77777,
      closed: false,
      isAlive: () => alive,
      initialize: async () => {},
      on: () => {},
      off: () => {},
      onExit: () => {},
      onServerRequest: () => {},
      offServerRequest: () => {},
      getHandlers: () => handlers,
      setHandlers: (h) => { handlers = h || {}; },
      threadStart: async () => ({ thread: { id: "thr-p01" }, cwd: CFG.workspace, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: { type: "danger-full-access" } }),
      threadResume: async ({ threadId }) => ({ thread: { id: threadId || "thr-p01" }, cwd: CFG.workspace, approvalPolicy: "untrusted", approvalsReviewer: "user", sandbox: { type: "danger-full-access" } }),
      turnStart: async () => {
        setTimeout(() => {
          handlers.onNotification?.("turn/completed", { threadId: "thr-p01", turn: { id: "turn-p01", status: "completed" } });
        }, 5);
        return { turn: { id: "turn-p01" } };
      },
      turnInterrupt: async () => {},
      close: () => { alive = false; cl.closed = true; },
      _codexBin: opts.codexBin,
    };
    return cl;
  };

  try {
    // 1) runCodexTurn across concurrent genA -> genB swap
    fs.writeFileSync(curFile, genA);
    const pool1 = createCodexPool({ shardsBaseDir: path.join(tmpRoot, "p01-shards-1"), clientFactory: makeMockClient });
    let captured1 = null;
    const wrappedPool1 = Object.create(pool1);
    wrappedPool1.acquireShard = async (opts) => {
      captured1 = opts;
      fs.writeFileSync(curFile, genB); // simulate concurrent upgrade swap right before acquireShard!
      return await pool1.acquireShard(opts);
    };
    const r1 = await runCodexTurn({
      sessionId: null,
      cwd: CFG.workspace,
      prompt: "pin genA",
      model: "gpt-5.4",
      providerId: "codex-openai",
      apiKey: "sk-p01-test",
      pool: wrappedPool1,
    });
    assert.equal(r1.ok, true);
    assert.equal(captured1?.generationId, genA, "runCodexTurn must pass pinned genA generationId");
    assert.equal(captured1?.clientOptions?.codexBin, binA, "runCodexTurn pinned binary must stay genA");
    const leased1 = [...pool1.shards.values()];
    assert.equal(leased1.length, 1);
    assert.equal(leased1[0].generationId, genA, "shard must record genA despite current.path swapped to genB");
    assert.equal(leased1[0].genLease?.generationId, genA, "generation lease must pin genA");
    assert.ok(fs.existsSync(leasesDir), "lease directory written");
    await pool1.closeAll?.({ immediate: true });

    // 2) withCodexThreadClient across concurrent genA -> genB swap
    fs.writeFileSync(curFile, genA);
    const pool2 = createCodexPool({ shardsBaseDir: path.join(tmpRoot, "p01-shards-2"), clientFactory: makeMockClient });
    let captured2 = null;
    let seenGen2 = "";
    const wrappedPool2 = Object.create(pool2);
    wrappedPool2.acquireShard = async (opts) => {
      captured2 = opts;
      fs.writeFileSync(curFile, genB); // swap before pool acquires shard
      return await pool2.acquireShard(opts);
    };
    await withCodexThreadClient({
      threadId: "thr-p01-2",
      cwd: CFG.workspace,
      providerId: "codex-openai",
      apiKey: "sk-p01-test",
      model: "gpt-5.4",
      pool: wrappedPool2,
      skipResume: true,
    }, async (_client, shard) => {
      seenGen2 = shard.generationId;
    });
    assert.equal(captured2?.generationId, genA, "withCodexThreadClient must pass pinned genA generationId");
    assert.equal(captured2?.clientOptions?.codexBin, binA);
    assert.equal(seenGen2, genA, "shard must pin genA lease across current.path swap");
    await pool2.closeAll?.({ immediate: true });
  } finally {
    try { fs.rmSync(codexRoot, { recursive: true, force: true }); } catch { /* ignore cleanup */ }
  }
});

test("L22: 自定义 opts.byteBudget 小于 opts.maxBodyBytes 时 budget.acquire 拒绝返回规范 413 而非 502", async () => {
  const up = makeSyntheticUpstream();
  const srv = await startHttpServer(up.handler);
  const tinyBudget = createByteBudget(1024);
  const proxy = await createCodexProxyServer({
    baseUrl: srv.baseUrl,
    apiKey: TEST_KEY,
    wireApi: "responses",
    allowLoopback: true,
    maxBodyBytes: 64 * 1024,
    byteBudget: tinyBudget,
  });
  try {
    const req2k = Buffer.from(JSON.stringify(buildResponsesPayload([{ type: "input_text", text: "z".repeat(2048) }])));
    const res = await httpPost(`${proxy.baseUrl}/responses`, req2k, { token: proxy.token });
    assert.equal(res.status, 413);
    assert.equal(res.json?.error?.code, "payload_too_large");
    assert.equal(res.json?.error?.source, "local_proxy");
    assert.equal(res.json?.error?.limitBytes, 1024);
    assert.equal(up.getStats().upstreamRequestCount, 0);
  } finally {
    await proxy.close();
    await closeServerSafe(srv.server);
  }
});
